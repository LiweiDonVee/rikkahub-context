package me.rerere.rikkahub.data.repository

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import me.rerere.ai.context.ContextSelection
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.ContextRequestStore
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.AppDatabaseFactory
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationConfig
import me.rerere.rikkahub.data.model.FavoriteMeta
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.NodeFavoriteTarget
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class ConversationRepositoryLoneSurrogateTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val scope = AppScope()
    private lateinit var directory: File
    private lateinit var database: AppDatabase
    private lateinit var repository: ConversationRepository

    @Before
    fun setUp() {
        directory = Files.createTempDirectory(context.cacheDir.toPath(), "lone-surrogate-test-").toFile()
        open()
    }

    @After
    fun tearDown() {
        scope.cancel()
        database.close()
        directory.deleteRecursively()
    }

    @Test
    fun legacyRepairPreservesVersionsBranchesAndSearch() = runBlocking {
        val root = MessageNode.of(UIMessage.user("fixture root"))
        val legacy = UIMessage.assistant("legacyrepairtoken 🐢, turtle and 👜 with a \"\uFFFD\" tail")
        val alternate = UIMessage.assistant("fixture active version 👜")
        val versions = MessageNode(messages = listOf(legacy, alternate))
        val previousTip = MessageNode.of(UIMessage.user("fixture inactive tail"))
        val activeTip = MessageNode.of(UIMessage.user("fixture active tail"))
        val source = Conversation.ofId(Uuid.random(), messages = listOf(root, versions, previousTip))
        repository.insertConversation(source)
        val selected = repository.createConversationBranch(source.id, alternate.id)
        repository.updateConversation(selected.copy(messageNodes = selected.messageNodes + activeTip), selected)

        val tree = repository.getConversationTree(source.id)
        val oldBranch = tree.branches.single { !it.active }
        val activeBranch = tree.branches.single { it.active }
        val oldText = legacy.toText().replace('\uFFFD', '\uD83D')
        val oldMessages = listOf(legacy.copy(parts = listOf(UIMessagePart.Text(oldText))), alternate)
        writeLegacyMessages(versions, JsonInstant.encodeToString(oldMessages))
        val sqliteText = storedMessages(versions)
        assertTrue(sqliteText.contains("👜\" tail"))
        assertFalse(runCatching { JsonInstant.decodeFromString<List<UIMessage>>(sqliteText) }.isSuccess)

        val unreadable = MessageNode.of(UIMessage.user("fixture unreadable"))
        val bad = Conversation.ofId(Uuid.random(), messages = listOf(unreadable))
        repository.insertConversation(bad)
        writeLegacyMessages(unreadable, "unreadable fixture JSON")
        val goodMessage = UIMessage.user("unrelatedsearchtoken")
        repository.insertConversation(Conversation.ofId(Uuid.random(), messages = listOf(MessageNode.of(goodMessage))))

        database.close()
        open()

        val active = checkNotNull(repository.getConversationById(source.id))
        assertEquals(
            listOf(root.currentMessage.id, alternate.id, activeTip.currentMessage.id),
            active.currentMessages.map { it.id }
        )
        val previous = checkNotNull(repository.getBranchConversation(source.id, oldBranch.id))
        assertEquals(listOf(root.id, versions.id, previousTip.id), previous.messageNodes.map { it.id })
        assertEquals(
            listOf(root.currentMessage.id, legacy.id, previousTip.currentMessage.id),
            previous.currentMessages.map { it.id }
        )
        assertEquals(listOf(legacy, alternate), previous.messageNodes[1].messages)
        assertEquals(
            legacy.toText(),
            repository.switchConversationBranch(source.id, oldBranch.id).currentMessages[1].toText()
        )
        repository.switchConversationBranch(source.id, activeBranch.id)
        assertEquals(tree, repository.getConversationTree(source.id))

        val failure = runCatching { repository.getConversationById(bad.id) }.exceptionOrNull()
        assertTrue(failure is SerializationException)
        assertEquals("Could not decode stored JSON", failure?.message)
        repository.rebuildAllIndexes()
        assertEquals(legacy.id.toString(), repository.searchMessages("legacyrepairtoken").single().messageId)
        assertEquals(goodMessage.id.toString(), repository.searchMessages("unrelatedsearchtoken").single().messageId)
        assertEquals(tree, repository.getConversationTree(source.id))
        assertEquals(sqliteText, storedMessages(versions))
        assertEquals("unreadable fixture JSON", storedMessages(unreadable))
    }

    @Test
    fun writesCleanTextAndMetadataWithoutReindexingUnchangedMessages() = runBlocking {
        val text = "a\uD83Db \"quoted\" 🐢 👜 \uDC00"
        val expected = "a\uFFFDb \"quoted\" 🐢 👜 \uFFFD"
        val message = UIMessage.user(text)
        val node = MessageNode.of(message)
        val config = ConversationConfig(enabledSkills = setOf("skill\uD83D", "valid 👜"))
        val input = Conversation.ofId(
            Uuid.random(),
            messages = listOf(node, MessageNode.of(UIMessage.user("index sentinel"))),
        ).copy(config = config, chatSuggestions = listOf("suggestion \uD83D"))
        repository.insertConversation(input)
        val initial = checkNotNull(repository.getConversationById(input.id))
        assertEquals(expected, initial.currentMessages.first().toText())
        assertEquals(listOf("suggestion \uFFFD"), initial.chatSuggestions)
        assertEquals(setOf("skill\uFFFD", "valid 👜"), initial.config?.enabledSkills)

        val before = indexRowids()
        repository.updateConversation(input)
        assertEquals(before, indexRowids())

        repository.updateConversationConfig(input.copy(config = config.copy(enabledSkills = setOf("updated\uD83D"))))
        repository.updateChatSuggestions(input.id, listOf("next \"\uD83D\" 👜"))
        val updated = checkNotNull(repository.getConversationById(input.id))
        assertEquals(listOf("next \"\uFFFD\" 👜"), updated.chatSuggestions)
        assertEquals(setOf("updated\uFFFD"), updated.config?.enabledSkills)

        val favorites = FavoriteRepository(database.favoriteDao())
        val favorite = favorites.addNodeFavorite(NodeFavoriteTarget(input.id, "Title 🐢", node.id, node))
        val saved = checkNotNull(favorites.getByRefKey(favorite.refKey))
        assertEquals(expected, NodeFavoriteAdapter.decodeMeta(saved)?.previewText)
        assertEquals("Title 🐢", NodeFavoriteAdapter.decodeMeta(saved)?.title)

        val id = input.id.toString()
        database.conversationDao().updateChatSuggestions(
            id,
            JsonInstant.encodeToString(listOf("old 👜", "legacy \uD83D"))
        )
        database.conversationDao().updateConfig(
            id,
            JsonInstant.encodeToString(config),
            "[]",
            "[]",
            "",
        )
        val repaired = checkNotNull(repository.getConversationById(input.id))
        assertEquals(listOf("old 👜", "legacy \uFFFD"), repaired.chatSuggestions)
        assertEquals(setOf("skill\uFFFD", "valid 👜"), repaired.config?.enabledSkills)
        favorites.upsert(saved.copy(metaJson = JsonInstant.encodeToString(FavoriteMeta(previewText = "old 🐢 \uD83D"))))
        assertEquals(
            "old 🐢 \uFFFD",
            NodeFavoriteAdapter.decodeMeta(checkNotNull(favorites.getByRefKey(saved.refKey)))?.previewText
        )
    }

    @Test
    fun requestAndReplyArchivesPreserveAnEmojiAcrossTheChunkBoundary() = runBlocking {
        val chunkLength = 64 * 1024
        val conversationId = Uuid.random()
        val runId = Uuid.random()
        val dao = database.contextRequestDao()
        val store = ContextRequestStore(dao)
        val reply = UIMessage.assistant("")
        repository.insertConversation(Conversation.ofId(conversationId))

        val prefix = "{\"model\":\"fixture\",\"input\":\""
        val requestBody = prefix + "x".repeat(chunkLength - 1 - prefix.length) + "🐢 tail\"}"
        val control = store.control(
            conversationId,
            runId,
            reply.id,
            "fixture",
            emptyList(),
            ContextSelection(),
            emptyList()
        )
        assertEquals(requestBody, control.prepare("openai_responses", "http://127.0.0.1/v1/responses", requestBody))
        val request = store.observe(conversationId).first().single()
        val digest = MessageDigest.getInstance("SHA-256").digest(requestBody.toByteArray(Charsets.UTF_8))
        assertEquals(digest.joinToString("") { "%02x".format(it) }, request.bodySha256)
        assertEquals(requestBody, store.body(request.id))
        assertEquals(chunkLength - 1, dao.bodyChunks(request.id).first().length)

        val textMarker = "\"text\":\""
        val textStart = JsonInstant.encodeToString(reply).indexOf(textMarker) + textMarker.length
        assertTrue(textStart >= textMarker.length)
        val replyWithText = reply.copy(
            parts = listOf(UIMessagePart.Text("x".repeat(chunkLength - 1 - textStart) + "👜 tail"))
        )
        store.finish(runId, conversationId, "completed", replyWithText)
        assertEquals(JsonInstant.encodeToString(replyWithText), store.response(runId.toString()))
        assertEquals(chunkLength - 1, dao.responseChunks(runId.toString()).first().length)
    }

    private fun open() {
        database = AppDatabaseFactory.create(context, File(directory, "db").path)
        repository = ConversationRepository(
            conversationDAO = database.conversationDao(),
            messageNodeDAO = database.messageNodeDao(),
            favoriteDAO = database.favoriteDao(),
            database = database,
            filesManager = FilesManager(context, FilesRepository(database.managedFileDao()), scope),
            messageFtsManager = MessageFtsManager(database),
            appScope = scope,
        )
    }

    private fun writeLegacyMessages(node: MessageNode, json: String) {
        database.openHelper.writableDatabase.execSQL(
            "UPDATE message_node SET messages = ? WHERE id = ?",
            arrayOf(json, node.id.toString()),
        )
    }

    private suspend fun storedMessages(node: MessageNode): String =
        database.messageNodeDao().getByIds(listOf(node.id.toString())).single().messages

    private fun indexRowids(): List<Long> =
        database.openHelper.readableDatabase.query("SELECT fts_rowid FROM message_fts_rowid ORDER BY fts_rowid").use {
            buildList { while (it.moveToNext()) add(it.getLong(0)) }
        }
}
