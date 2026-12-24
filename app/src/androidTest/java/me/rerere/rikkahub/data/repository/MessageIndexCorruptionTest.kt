package me.rerere.rikkahub.data.repository

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.AppDatabaseFactory
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.ContextInsertionPosition
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import kotlin.uuid.Uuid

/** #2479：FTS 索引损坏时不能删掉整个数据库，只重建索引。 */
@RunWith(AndroidJUnit4::class)
class MessageIndexCorruptionTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val indexScope = AppScope()
    private lateinit var directory: File
    private lateinit var databaseFile: File
    private lateinit var database: AppDatabase
    private lateinit var repository: ConversationRepository

    @Before
    fun setUp() {
        directory = Files.createTempDirectory(context.cacheDir.toPath(), "fts-corruption-test-").toFile()
        databaseFile = File(directory, "db")
        database = AppDatabaseFactory.create(context, databaseFile.path)
        repository = ConversationRepository(
            conversationDAO = database.conversationDao(),
            messageNodeDAO = database.messageNodeDao(),
            favoriteDAO = database.favoriteDao(),
            database = database,
            filesManager = FilesManager(context, FilesRepository(database.managedFileDao()), AppScope()),
            messageFtsManager = MessageFtsManager(database),
            appScope = indexScope,
        )
    }

    @After
    fun tearDown() {
        indexScope.cancel()
        database.close()
        directory.deleteRecursively()
    }

    @Test
    fun corruptIndexKeepsDatabaseAndRebuildsIndex() = runBlocking {
        val conversation = Conversation.ofId(
            Uuid.random(),
            messages = listOf(MessageNode.of(UIMessage.user("hello corruption"))),
        )
        repository.insertConversation(conversation)
        assertEquals(1, repository.searchMessages("hello").size)

        // 删掉 FTS5 的索引段（10 是结构记录，之后是段数据），查询时 FTS5 会报 SQLITE_CORRUPT_VTAB
        database.openHelper.writableDatabase.execSQL("DELETE FROM message_fts_data WHERE id > 10")

        assertEquals(emptyList<Any>(), repository.searchMessages("hello"))
        assertTrue("database file must not be deleted", databaseFile.exists())
        assertNotNull(repository.getConversationById(conversation.id))

        // 不手动重建：损坏后自动安排的后台重建应当把索引补回来
        withTimeout(10_000) {
            while (repository.searchMessages("hello").size != 1) delay(50)
        }

        // 索引恢复后，保存会话也能正常更新索引
        repository.updateConversation(
            conversation.copy(messageNodes = listOf(MessageNode.of(UIMessage.user("goodbye corruption"))))
        )
        assertEquals(1, repository.searchMessages("goodbye").size)
    }

    @Test
    fun corruptIndexDuringNestedCopyRetriesWholeTransactionOnce() = runBlocking {
        val root = MessageNode.of(UIMessage.user("rootfixture"))
        val tail = MessageNode.of(UIMessage.assistant("otherbranchfixture"))
        val chat = Conversation.ofId(Uuid.random(), messages = listOf(root, tail))
        repository.insertConversation(chat)
        repository.createConversationBranch(chat.id, root.currentMessage.id)
        val tree = repository.getConversationTree(chat.id)
        val target = tree.branches.single { it.active }
        val other = tree.branches.single { !it.active }

        // Force a real FTS read inside appendNodes, after the new path has been written.
        // The trigger is dropped with the damaged rowid table during recovery.
        val db = database.openHelper.writableDatabase
        db.execSQL("DELETE FROM message_fts_data WHERE id > 10")
        db.execSQL(
            """
            CREATE TRIGGER check_segment BEFORE INSERT ON message_fts_rowid BEGIN
                SELECT count(*) FROM message_fts WHERE message_fts MATCH 'otherbranchfixture';
            END
            """.trimIndent()
        )
        val copied = MessageNode.of(UIMessage.user("copiedfixture"))
        var attempts = 0
        repository.insertContextCopy(chat.id, target.id, ContextInsertionPosition.End, listOf(copied)) {
            attempts++
            it
        }
        assertEquals(2, attempts)
        assertTrue(databaseFile.exists())
        assertEquals(listOf(root.id, copied.id), repository.getConversationById(chat.id)?.messageNodes?.map { it.id })
        assertEquals(
            listOf(root.id, tail.id),
            repository.getBranchConversation(chat.id, other.id)?.messageNodes?.map { it.id }
        )
        withTimeout(10_000) {
            indexScope.coroutineContext[Job]!!.children.forEach { it.join() }
        }
        assertEquals(
            tail.id.toString(),
            repository.searchConversationMessages(chat.id, "otherbranchfixture").single().nodeId
        )
        assertEquals(copied.id.toString(), repository.libraryMessagePage(null, "copiedfixture", 0, 10).single().nodeId)
    }
}
