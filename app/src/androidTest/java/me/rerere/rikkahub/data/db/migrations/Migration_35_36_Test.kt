package me.rerere.rikkahub.data.db.migrations

import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.requery.android.database.sqlite.RequerySQLiteOpenHelperFactory
import me.rerere.rikkahub.data.db.AppDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class Migration_35_36_Test {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @get:Rule
    val helper = MigrationTestHelper(instrumentation, AppDatabase::class.java, emptyList(), RequerySQLiteOpenHelperFactory())

    @Test
    fun addsOptionalTavernHeaderWithoutRewritingConversationFieldsOrSelectedPath() {
        val name = "tavern-migration-35-36"
        val fields = "id, assistant_id, title, nodes, create_at, update_at, suggestions, is_pinned, " +
            "custom_system_prompt, mode_injection_ids, lorebook_ids, workspace_cwd, folder_id, config"
        val values = listOf<Any?>(
            "sample-chat", "sample-assistant", "Existing title", "[]", 1000L, 2000L, "[\"Continue\"]", 1,
            "Existing instructions", "[\"mode\"]", "[\"book\"]", "/workspace/project", "sample-folder",
            "{\"enableWebSearch\":true}",
        )
        try {
            helper.createDatabase(name, 35).use { db ->
                db.execSQL(
                    "INSERT INTO ConversationEntity ($fields) VALUES (" + values.joinToString { "?" } + ")",
                    values.toTypedArray(),
                )
                db.execSQL("INSERT INTO message_node VALUES ('node', 'sample-chat', 0, '[{\"role\":\"user\"}]', 0)")
                db.execSQL("INSERT INTO conversation_path VALUES ('tip', 'sample-chat', NULL, 'node', 'version', 'Original', 'USER')")
                db.execSQL("INSERT INTO conversation_branch VALUES ('branch', 'sample-chat', 'tip', 1)")
            }
            helper.runMigrationsAndValidate(name, 36, true).use { db ->
                db.query("SELECT $fields, tavern_header FROM ConversationEntity WHERE id = 'sample-chat'").use { cursor ->
                    assertTrue(cursor.moveToFirst())
                    values.forEachIndexed { index, expected -> assertEquals(expected.toString(), cursor.getString(index)) }
                    assertTrue(cursor.isNull(values.size))
                }
                db.query(
                    "SELECT node.messages, path.message_id, branch.active FROM conversation_branch branch " +
                        "JOIN conversation_path path ON path.id = branch.tip_id " +
                        "JOIN message_node node ON node.id = path.node_id WHERE branch.id = 'branch'"
                ).use { cursor ->
                    assertTrue(cursor.moveToFirst())
                    assertEquals("[{\"role\":\"user\"}]", cursor.getString(0))
                    assertEquals("version", cursor.getString(1))
                    assertEquals(1, cursor.getInt(2))
                }
            }
        } finally {
            instrumentation.targetContext.deleteDatabase(name)
        }
    }
}
