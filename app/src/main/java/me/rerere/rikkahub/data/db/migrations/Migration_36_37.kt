package me.rerere.rikkahub.data.db.migrations

import android.util.Log
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.db.DatabaseMigrationTracker
import me.rerere.rikkahub.data.model.conversationPreview
import me.rerere.rikkahub.utils.decodeSqliteJsonOrNull
import me.rerere.rikkahub.utils.replaceLoneSurrogates

private const val TAG = "Migration_36_37"

// 往前最多看几个节点找有文字的消息；再往前还找不到就留空，下次保存会话时会重新计算
private const val LOOKBACK_NODES = 8

/**
 * 会话表新增 preview 列（最后一条消息摘要），并给已有会话补上。
 *
 * 之后每次保存会话都会重新计算，这里只处理升级前就存在的会话。
 * 每个会话只按 (conversation_id, node_index) 索引倒序取最后几个节点，不读整段对话。
 */
val Migration_36_37 = object : Migration(36, 37) {
    override fun migrate(db: SupportSQLiteDatabase) {
        Log.i(TAG, "migrate: start migrate from 36 to 37 (conversation preview)")
        DatabaseMigrationTracker.onMigrationStart(36, 37)
        try {
            // Upstream 35 already has preview, but lacks the fork's context and branch tables.
            createContextAndBranchTables(db)
            if (db.query("PRAGMA table_info(ConversationEntity)").use { cursor ->
                    val name = cursor.getColumnIndexOrThrow("name")
                    generateSequence { if (cursor.moveToNext()) cursor.getString(name) else null }.any { it == "preview" }
                }) return
            db.execSQL("ALTER TABLE `ConversationEntity` ADD COLUMN `preview` TEXT NOT NULL DEFAULT ''")

            val ids = db.query("SELECT id FROM ConversationEntity").use { cursor ->
                buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
            }
            var filled = 0
            ids.forEach { id ->
                val preview = runCatching { previewOf(db, id) }
                    .onFailure { Log.w(TAG, "Preview unavailable (${it.javaClass.simpleName})") }
                    .getOrNull()
                    .orEmpty()
                if (preview.isNotEmpty()) {
                    db.execSQL("UPDATE ConversationEntity SET preview = ? WHERE id = ?", arrayOf(preview, id))
                    filled++
                }
            }
            Log.i(TAG, "migrate: migrate from 36 to 37 success ($filled/${ids.size} previews)")
        } finally {
            DatabaseMigrationTracker.onMigrationEnd()
        }
    }

    private fun previewOf(db: SupportSQLiteDatabase, conversationId: String): String {
        // A fork can have newer messages on a different branch. Follow just the active
        // ancestry and the exact message version referenced by each link.
        val branch = db.query(
            "SELECT tip_id FROM conversation_branch WHERE conversation_id = ? AND active = 1 LIMIT 1",
            arrayOf(conversationId),
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0).orEmpty() else null }
        val rows = if (branch == null) {
            db.query(
                "SELECT messages, select_index, NULL FROM message_node WHERE conversation_id = ? " +
                    "ORDER BY node_index DESC LIMIT $LOOKBACK_NODES",
                arrayOf(conversationId),
            )
        } else {
            db.query(
                """
                WITH RECURSIVE path(id, depth) AS (
                    SELECT ?, 0
                    UNION ALL
                    SELECT p.parent_id, depth + 1 FROM path JOIN conversation_path p ON p.id = path.id
                    WHERE p.conversation_id = ? AND p.parent_id IS NOT NULL AND depth + 1 < $LOOKBACK_NODES
                )
                SELECT n.messages, n.select_index, p.message_id FROM path
                JOIN conversation_path p ON p.id = path.id
                JOIN message_node n ON n.id = p.node_id AND n.conversation_id = p.conversation_id
                WHERE p.conversation_id = ? ORDER BY depth
                """.trimIndent(),
                arrayOf(branch, conversationId, conversationId),
            )
        }
        return rows.use { cursor ->
            val messages = sequence {
                while (cursor.moveToNext()) {
                    val versions = decodeSqliteJsonOrNull<List<UIMessage>>(cursor.getString(0)) ?: continue
                    val message = if (cursor.isNull(2)) versions.getOrNull(cursor.getInt(1))
                    else versions.find { it.id.toString() == cursor.getString(2) }
                    if (message != null) yield(message)
                }
            }
            conversationPreview(messages).replaceLoneSurrogates()
        }
    }
}
