package me.rerere.rikkahub.data.tavern

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.rerere.ai.context.ContextExclusion
import me.rerere.ai.context.ContextSelection
import me.rerere.ai.context.ContextSource
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.io.ByteArrayOutputStream
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class TavernProjectRequestsIntegrationTest {
    @Test
    fun remapsPhysicalRequestsAndOneToolReplyInTheSameChatTransaction() = runBlocking {
        val koin = GlobalContext.get()
        val chat = koin.get<ChatService>()
        val repository = koin.get<ConversationRepository>()
        val store = chat.contextRequestStore
        val prompt = UIMessage.user("List stops")
        val archived = UIMessage.assistant("Two historical results").let {
            it.copy(parts = it.parts + listOf(
                UIMessagePart.Tool("call_alpha", "lookup", """{"id":1}""", listOf(UIMessagePart.Text("north"))),
                UIMessagePart.Tool("call_beta", "lookup", """{"id":2}""", listOf(UIMessagePart.Text("south"))),
            ))
        }
        val visible = archived.copy(parts = listOf(UIMessagePart.Text("Edited after request")))
        val source = Conversation(
            assistantId = DEFAULT_ASSISTANT_ID,
            title = "Archived tools",
            messageNodes = listOf(MessageNode.of(prompt), MessageNode.of(visible)),
        )
        val run = Uuid.random()
        var imported: Uuid? = null

        try {
            repository.insertConversation(source)
            val controller = store.control(
                source.id,
                run,
                visible.id,
                "synthetic",
                messages = listOf(prompt),
                selection = ContextSelection(messageOrder = listOf(prompt.id.toString())),
                exclusions = listOf(ContextExclusion(visible.id.toString(), 0, "Fixture exclusion")),
            )
            controller.prepare(
                "openai_responses",
                "https://project.invalid/v1/responses",
                """{"model":"synthetic","input":"List stops"}""",
            )
            controller.prepare(
                "openai_responses",
                "https://project.invalid/v1/responses",
                """{"model":"synthetic","input":[
                    {"type":"function_call","name":"lookup","call_id":"call_alpha","arguments":"{\"id\":1}"},
                    {"type":"function_call","name":"lookup","call_id":"call_beta","arguments":"{\"id\":2}"},
                    {"type":"function_call_output","call_id":"call_alpha","output":"north"},
                    {"type":"function_call_output","call_id":"call_beta","output":"south"}]}""",
            )
            val sourceRows = store.observe(source.id).first()
            store.dao.transport(sourceRows.first().id, "response_headers_received", increment = 2, code = 200)
            store.finish(run, source.id, "completed", archived)
            val originals = store.observe(source.id).first().associateBy { it.bodySha256 }

            val (archive, requests) = repository.readTavernProjectArchive(source.id)
            val bytes = ByteArrayOutputStream().also { out ->
                TavernProjectCodec.write(out, archive, Assistant(name = "Synthetic"), requests) { null }
            }.toByteArray()
            val project = TavernProjectCodec.read(bytes.inputStream()) { _, _ -> error("Unexpected attachment") }
            var messageIds = emptyMap<Uuid, Uuid>()
            val (restored, tree) = project.archive.newChat(DEFAULT_ASSISTANT_ID, onMessageIds = { messageIds = it })
            val receipts = checkNotNull(project.requests).prepareRestore(project.archive, restored, messageIds)

            val failed = restored.copy(id = Uuid.random())
            assertTrue(runCatching { repository.insertTavernArchive(failed, tree, requests = receipts) }.isFailure)
            assertFalse(repository.existsConversationById(failed.id))
            assertTrue(store.observe(failed.id).first().isEmpty())

            repository.insertTavernArchive(restored, tree, requests = receipts)
            imported = restored.id
            val loaded = checkNotNull(repository.getConversationById(restored.id))
            assertEquals("Edited after request", loaded.currentMessages.last().toText())
            val restoredRows = store.observe(restored.id).first()
            assertEquals(2, restoredRows.size)
            val freshRun = restoredRows.map { it.runId }.distinct().single()
            assertNotEquals(run.toString(), freshRun)
            for (row in restoredRows) {
                val original = originals.getValue(row.bodySha256)
                assertNotEquals(original.id, row.id)
                assertEquals(original.transportStatus, row.transportStatus)
                assertEquals(original.generationStatus, row.generationStatus)
                assertEquals(original.attempts, row.attempts)
                assertEquals(original.responseCode, row.responseCode)
                assertEquals(store.body(original.id), store.body(row.id))
                assertEquals(loaded.currentMessages.last().id.toString(), row.responseMessageId)
                val attribution = JsonInstant.decodeFromString<List<ContextSource>>(row.sources).single()
                assertEquals(restored.id.toString(), attribution.conversationId)
                assertEquals(loaded.currentMessages.first().id.toString(), attribution.messageId)
            }
            val saved = JsonInstant.decodeFromString<UIMessage>(store.response(freshRun))
            assertEquals(loaded.currentMessages.last().id, saved.id)
            assertEquals("Two historical results", saved.parts.filterIsInstance<UIMessagePart.Text>().single().text)
            assertEquals(listOf("call_alpha", "call_beta"), saved.getTools().map { it.toolCallId })
            assertEquals(listOf("""{"id":1}""", """{"id":2}"""), saved.getTools().map { it.input })
            assertEquals(
                listOf("north", "south"),
                saved.getTools().map { (it.output.single() as UIMessagePart.Text).text }
            )
            assertTrue(saved.getTools().all { it.isExecuted && !it.canResumeExecution })
            assertEquals(originals, store.observe(source.id).first().associateBy { it.bodySha256 })
        } finally {
            imported?.let { chat.deleteConversation(it) }
            chat.deleteConversation(source.id)
        }
    }
}
