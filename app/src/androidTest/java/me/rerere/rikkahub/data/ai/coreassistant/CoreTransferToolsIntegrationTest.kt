package me.rerere.rikkahub.data.ai.coreassistant

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.ContextInsertionPosition
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.ChatService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class CoreTransferToolsIntegrationTest {
    @Test
    fun copyAcrossInactivePathsAndMoveFromActivePathPreserveHistory() = runBlocking {
        val koin = GlobalContext.get()
        val repo = koin.get<ConversationRepository>()
        val service = koin.get<ChatService>()
        val store = koin.get<SettingsStore>()
        val assistant = Assistant(name = "Synthetic transfer")
        val transfer = coreTransferTool(service, repo, Uuid.random())
        assertEquals("rikka_transfer", transfer.name)
        val batch = Uuid.random()
        fun completed(key: String, result: String) = UIMessagePart.Tool(
            toolCallId = "old-$key",
            toolName = "synthetic_lookup",
            input = """{"key":"$key"}""",
            output = listOf(UIMessagePart.Text(result)),
            toolBatchId = batch,
        )
        val calls = listOf(completed("a", "first value"), completed("b", "second value"))
        val root = UIMessage.assistant("Source root")
        val question = UIMessage.user("Selected question")
        val reply = UIMessage(role = MessageRole.ASSISTANT, parts = calls)
        val moving = UIMessage.user("Only on active source")
        val tail = UIMessage.assistant("Keep this tail")
        val start = UIMessage.assistant("Target root")
        val anchor = UIMessage.user("Target anchor")
        val end = UIMessage.assistant("Target end")
        fun fixture(vararg messages: UIMessage) = Conversation(
            assistantId = assistant.id,
            messageNodes = messages.map { MessageNode.of(it) },
        )
        val source = fixture(root, question, reply, UIMessage.user("Do not copy"))
        val target = fixture(start, anchor, end)
        suspend fun path(id: Uuid, branch: String) =
            requireNotNull(repo.getBranchConversation(id, branch)).currentMessages
        suspend fun active(id: Uuid) = requireNotNull(repo.getConversationById(id)).currentMessages
        suspend fun snapshot(id: Uuid) = repo.getConversationTree(id).let { tree ->
            Triple(tree, repo.getConversationById(id), tree.branches.associate { it.id to path(id, it.id) })
        }
        store.update { it.copy(assistants = it.assistants + assistant) }
        try {
            repo.insertConversation(source)
            repo.insertConversation(target)
            service.createConversationBranch(source.id, root.id)
            service.insertContextMessages(source.id, ContextInsertionPosition.End, listOf(moving, tail))
            service.createConversationBranch(target.id, start.id)
            val sources = repo.getConversationTree(source.id).branches
            val targets = repo.getConversationTree(target.id).branches
            val copyFrom = sources.single { !it.active }.id
            val moveFrom = sources.single { it.active }.id
            val destination = targets.single { !it.active }.id
            val sibling = targets.single { it.active }.id
            val initialSource = snapshot(source.id)
            val siblingBefore = path(target.id, sibling)
            val sourceBefore = path(source.id, moveFrom)
            val untouched = path(source.id, copyFrom)
            suspend fun execute(
                action: String,
                from: String,
                ids: List<Uuid>,
                before: Uuid? = null,
                after: Uuid? = null,
                range: Boolean = false,
                entire: Boolean = false,
            ) {
                val args = buildJsonObject {
                    put("action", action)
                    put("source_id", source.id.toString())
                    put("target_id", target.id.toString())
                    put("source_branch_id", from)
                    put("target_branch_id", destination)
                    if (range) {
                        put("first_message_id", ids.first().toString())
                        put("last_message_id", ids.last().toString())
                    } else if (ids.isNotEmpty()) {
                        put("message_ids", buildJsonArray { ids.forEach { add(it.toString()) } })
                    }
                    if (entire) put("entire_branch", true)
                    if (before != null) put("before_message_id", before.toString())
                    if (after != null) put("after_message_id", after.toString())
                }
                assertTrue(transfer.needsApproval(args))
                transfer.execute(args)
            }

            // A stale anchor must not activate a destination or create a backup branch.
            val initialTarget = snapshot(target.id)
            assertTrue(runCatching { execute("move", moveFrom, listOf(moving.id), after = Uuid.random()) }.isFailure)
            assertEquals(initialSource, snapshot(source.id))
            assertTrue(runCatching { execute("move", copyFrom, listOf(reply.id, question.id), range = true) }.isFailure)
            assertTrue(runCatching { execute("move", copyFrom, emptyList()) }.isFailure)
            assertTrue(runCatching { execute("move", copyFrom, listOf(reply.id), entire = true) }.isFailure)
            assertEquals(initialSource, snapshot(source.id))
            assertEquals(initialTarget, snapshot(target.id))

            execute("copy", copyFrom, listOf(question.id, reply.id), before = anchor.id, range = true)
            assertEquals(initialSource, snapshot(source.id))
            assertEquals(siblingBefore, path(target.id, sibling))
            val copied = path(target.id, destination)
            assertEquals(5, copied.size)
            assertEquals(start.id, copied.first().id)
            assertEquals(listOf(anchor.id, end.id), copied.takeLast(2).map { it.id })
            assertEquals(question.parts, copied[1].parts)
            assertNotEquals(question.id, copied[1].id)
            assertEquals(MessageRole.ASSISTANT, copied[2].role)
            assertNotEquals(reply.id, copied[2].id)
            val tools = copied[2].parts.map { it as UIMessagePart.Tool }
            assertEquals(2, tools.map { it.toolCallId }.distinct().size)
            assertTrue(tools.all { it.isExecuted && it.toolCallId !in calls.map { old -> old.toolCallId } })
            assertEquals(
                calls.map { Triple(it.toolName, it.input, it.output) },
                tools.map { Triple(it.toolName, it.input, it.output) }
            )

            execute("move", moveFrom, listOf(moving.id), after = anchor.id)
            val after = repo.getConversationTree(source.id).branches
            assertEquals(sources.size + 1, after.size)
            assertTrue(after.single { it.active }.id !in sources.map { it.id })
            assertEquals(sourceBefore, path(source.id, moveFrom))
            assertEquals(untouched, path(source.id, copyFrom))
            assertEquals(listOf(root.id, tail.id), active(source.id).map { it.id })
            assertEquals(siblingBefore, path(target.id, sibling))
            val moved = path(target.id, destination)
            assertEquals(copied.size + 1, moved.size)
            assertEquals(copied.dropLast(1), moved.dropLast(2))
            assertEquals(moving.parts, moved[moved.lastIndex - 1].parts)
            assertEquals(end.id, moved.last().id)

            // The retained prefix is shared by all three original paths. Editing the active one
            // must not rewrite the copy source or the pre-move recovery branch.
            val edit = coreContextTools(service, repo, Uuid.random()).single()
            val revise = buildJsonObject {
                put("conversation_id", source.id.toString())
                put("branch_id", after.single { it.active }.id)
                put("message_id", root.id.toString())
                put("action", "replace_text")
                put("part_index", 0)
                put("text", "Updated root")
            }
            val receipt = (edit.execute(revise).single() as UIMessagePart.Text).text
            val changed = active(source.id).first()
            assertEquals("Updated root", changed.toText())
            assertNotEquals(root.id, changed.id)
            assertTrue(receipt.contains(changed.id.toString()))
            assertEquals(root.parts, changed.contextState.originalParts)
            assertEquals(sourceBefore, path(source.id, moveFrom))
            assertEquals(untouched, path(source.id, copyFrom))
            assertTrue(runCatching { edit.execute(revise) }.isFailure)
            assertEquals(changed, active(source.id).first())

            val lastBranch = after.single { it.active }.id
            val remaining = path(source.id, lastBranch)
            execute("move", lastBranch, emptyList(), entire = true)
            assertTrue(active(source.id).isEmpty())
            assertEquals(remaining, path(source.id, lastBranch))
            assertEquals(remaining.map { it.parts }, path(target.id, destination).drop(moved.size).map { it.parts })
            assertEquals(siblingBefore, path(target.id, sibling))
        } finally {
            service.deleteConversation(source.id)
            service.deleteConversation(target.id)
            store.update { it.copy(assistants = it.assistants.filterNot { item -> item.id == assistant.id }) }
        }
    }
}
