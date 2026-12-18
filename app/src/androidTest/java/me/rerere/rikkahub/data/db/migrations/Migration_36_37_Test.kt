package me.rerere.rikkahub.data.db.migrations

import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.requery.android.database.sqlite.RequerySQLiteOpenHelperFactory
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class Migration_36_37_Test {
    private val testDb = "migration-36-37-test"

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
        emptyList(),
        RequerySQLiteOpenHelperFactory(),
    )

    @Test
    fun fillsPreviewOfExistingConversations() {
        helper.createDatabase(testDb, 36).apply {
            listOf("normal", "broken", "empty", "branched").forEach { id ->
                execSQL(
                    "INSERT INTO ConversationEntity (id, assistant_id, title, nodes, create_at, update_at) " +
                        "VALUES (?, 'assistant', 'Test', '[]', 1000, 1000)",
                    arrayOf<Any?>(id),
                )
            }
            fun node(conversationId: String, index: Int, messages: String, selectIndex: Int = 0) = execSQL(
                "INSERT INTO message_node (id, conversation_id, node_index, messages, select_index) " +
                    "VALUES (?, ?, ?, ?, ?)",
                arrayOf<Any?>("$conversationId-$index", conversationId, index, messages, selectIndex),
            )
            // 最后一个节点有两个分支，选中的是第二个
            node("normal", 0, JsonInstant.encodeToString(listOf(UIMessage.user("你好"))))
            node(
                "normal",
                1,
                JsonInstant.encodeToString(listOf(UIMessage.assistant("旧回复"), UIMessage.assistant("**新**回复"))),
                selectIndex = 1,
            )
            // 最后一个节点解析不了时往前找，迁移本身不能失败
            node("broken", 0, JsonInstant.encodeToString(listOf(UIMessage.user("还能读到的消息"))))
            node("broken", 1, "[{not json")
            val selected = UIMessage.assistant("Active branch")
            node("branched", 0, JsonInstant.encodeToString(listOf(UIMessage.assistant("Other version"), selected)))
            node("branched", 1, JsonInstant.encodeToString(listOf(UIMessage.assistant("Inactive tip"))))
            execSQL("INSERT INTO conversation_branch VALUES ('branch', 'branched', 'tip', 1)")
            execSQL("INSERT INTO conversation_path VALUES ('tip','branched',NULL,'branched-0',?,'','ASSISTANT')",
                arrayOf(selected.id.toString()))
            execSQL("UPDATE ConversationEntity SET tavern_header = '{}' WHERE id = 'branched'")
            close()
        }

        // 同时校验迁移后的表结构与 37 的 schema 一致
        val db = helper.runMigrationsAndValidate(testDb, 37, true, Migration_36_37)
        val previews = db.query("SELECT id, preview FROM ConversationEntity").use { cursor ->
            buildMap { while (cursor.moveToNext()) put(cursor.getString(0), cursor.getString(1)) }
        }
        assertEquals(mapOf("normal" to "新回复", "broken" to "还能读到的消息", "empty" to "", "branched" to "Active branch"), previews)
        db.query("SELECT tavern_header FROM ConversationEntity WHERE id = 'branched'").use {
            check(it.moveToFirst())
            assertEquals("{}", it.getString(0))
        }
        db.close()
    }

    @Test
    fun upstream35WithPreviewCanBeRestoredAlongsideFork35() {
        val name = "upstream-35-37"
        // The original upstream schema is 34 plus preview. It never had the fork's branch tables.
        helper.createDatabase(name, 34).use { db ->
            db.execSQL("ALTER TABLE ConversationEntity ADD COLUMN preview TEXT NOT NULL DEFAULT ''")
            db.execSQL("INSERT INTO ConversationEntity (id, title, nodes, create_at, update_at, preview) " +
                "VALUES ('upstream', 'title', '[]', 1, 2, 'Existing preview')")
            db.version = 35
        }
        helper.runMigrationsAndValidate(name, 37, true, Migration_36_37).use { db ->
            db.query("SELECT preview, tavern_header FROM ConversationEntity WHERE id = 'upstream'").use {
                check(it.moveToFirst())
                assertEquals("Existing preview", it.getString(0))
                check(it.isNull(1))
            }
        }
    }
}
