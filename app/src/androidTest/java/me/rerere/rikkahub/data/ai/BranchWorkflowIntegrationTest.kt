package me.rerere.rikkahub.data.ai

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.diffRequests
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.ContextInsertionPosition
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
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class BranchWorkflowIntegrationTest {
    @Test
    fun draftCommitAndReadOnlyComparisonUseTheCapturedToolSteps() = runBlocking {
        val koin = GlobalContext.get()
        val settings = koin.get<SettingsStore>()
        settings.awaitLoaded()
        val repository = koin.get<ConversationRepository>()
        val chat = koin.get<ChatService>()
        LoopbackProvider(completion("Original reply", 40)).use { server ->
            val model = Model(modelId = "fixture", abilities = listOf(ModelAbility.TOOL))
            val provider = ProviderSetting.OpenAI(name = "Branch fixture", models = listOf(model), baseUrl = server.baseUrl)
            val assistant = Assistant(
                name = "Branch fixture",
                chatModelId = model.id,
                streamOutput = false,
                localTools = listOf(LocalToolOption.AskUser, LocalToolOption.JavascriptEngine),
            )
            settings.update { it.copy(providers = it.providers + provider, assistants = it.assistants + assistant) }
            val firstBatch = Uuid.random()
            val color = question("color", "Pick the route", "Blue", "Green", "Blue", firstBatch)
            val sibling = UIMessagePart.Tool(
                toolCallId = "cached",
                toolName = "eval_javascript",
                input = """{"code":"throw new Error('historical execution')"}""",
                output = listOf(UIMessagePart.Text("cached value")),
                toolBatchId = firstBatch,
            )
            val later = question("city", "Next question", "Winter", "Summer", "Custom answer", Uuid.random())
            val original = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(color, sibling, later))
            val detached = UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(question("saved", "Detached reply", "North", "South", "North", Uuid.random())),
            )
            val anchor = MessageNode(messages = listOf(original, detached))
            val shared = UIMessage.assistant("Shared reply")
            val conversation = Conversation.ofId(
                Uuid.random(),
                assistantId = assistant.id,
                messages = listOf(MessageNode.of(UIMessage.user("First prompt")), MessageNode.of(shared),
                    MessageNode.of(UIMessage.user("Branch prompt")), anchor),
            )
            try {
                repository.insertConversation(conversation)
                suspend fun awaitEnd() {
                    withTimeout(10_000) { chat.getGenerationJobStateFlow(conversation.id).first { it == null } }
                }

                val originalGate = chat.previewContextRequest(conversation.id, original.id, 2, continueAfter = true)
                val originalPreview = withTimeout(10_000) { originalGate.preview.filterNotNull().first() }
                assertEquals(listOf(listOf("color", "cached"), listOf("city")), calls(originalPreview.body))
                originalGate.confirm(originalPreview.body)
                assertEquals(originalPreview.body, server.bodies.poll(10, TimeUnit.SECONDS))
                awaitEnd()
                val tail = UIMessage.user("Existing subsequent turn")
                chat.insertContextMessages(conversation.id, ContextInsertionPosition.End, listOf(tail))
                val baseline = repository.getConversationById(conversation.id)!!
                val baselineTree = repository.getConversationTree(conversation.id)
                val baselineRequests = chat.contextRequestStore.observe(conversation.id).first()
                assertEquals(original.id.toString(), baselineRequests.single().responseMessageId)

                val draft = chat.previewContextRequest(conversation.id, original.id, 0, continueAfter = true, branchOnConfirm = true)
                val ready = withTimeout(10_000) { draft.preview.filterNotNull().first() }
                assertEquals(listOf(listOf("color", "cached")), calls(ready.body))
                assertTrue(ready.body.contains("cached value"))
                assertFalse(ready.body.contains("Existing subsequent turn"))
                assertTrue(server.bodies.isEmpty())
                assertEquals(baseline, repository.getConversationById(conversation.id))
                assertEquals(baselineTree, repository.getConversationTree(conversation.id))
                draft.cancel()
                awaitEnd()
                assertEquals(baseline, repository.getConversationById(conversation.id))
                assertEquals(baselineTree, repository.getConversationTree(conversation.id))
                assertEquals(baselineRequests, chat.contextRequestStore.observe(conversation.id).first())
                assertTrue(server.bodies.isEmpty())

                server.response = completion("Short branch reply", 24)
                val confirmed = chat.previewContextRequest(conversation.id, original.id, 0, continueAfter = true, branchOnConfirm = true)
                val preview = withTimeout(10_000) { confirmed.preview.filterNotNull().first() }
                assertEquals(ready.body, preview.body)
                confirmed.confirm(preview.body)
                assertEquals(preview.body, server.bodies.poll(10, TimeUnit.SECONDS))
                awaitEnd()
                val branches = repository.getConversationTree(conversation.id).branches
                assertEquals(2, branches.size)
                val first = branches.single { !it.active }
                val second = branches.single { it.active }
                val revised = repository.getConversationById(conversation.id)!!.currentMessages.last()
                assertNotEquals(original.id, revised.id)
                assertEquals(listOf(color, sibling), revised.getTools())
                assertEquals("Short branch reply", revised.parts.filterIsInstance<UIMessagePart.Text>().last().text)
                assertEquals(baseline.currentMessages, repository.getBranchConversation(conversation.id, first.id)!!.currentMessages)

                val entries = repository.getConversationQuestions(conversation.id)
                val originalQuestion = entries.single { it.matches("custom ANSWER") }
                assertTrue(originalQuestion.matches("winter"))
                assertTrue(originalQuestion.matches("next question"))
                assertEquals(original.id, originalQuestion.messageId)
                assertEquals(2, originalQuestion.partIndex)
                assertFalse(originalQuestion.active)
                assertTrue(originalQuestion.canLocate)
                assertEquals(listOf(original.id, revised.id).toSet(), entries.filter { it.matches("Pick the route") }.map { it.messageId }.toSet())
                val savedVersion = entries.single { it.matches("Detached reply") }
                assertEquals(detached.id, savedVersion.messageId)
                assertFalse(savedVersion.canLocate)

                val comparison = repository.compareBranches(conversation.id, first.id, second.id)
                assertEquals(setOf(original.id.toString()), comparison.first.replies.keys)
                assertEquals(setOf(revised.id.toString()), comparison.second.replies.keys)
                assertEquals(listOf("Blue", "Custom answer"), comparison.first.decisions.map { it.answer })
                assertEquals(listOf("Blue"), comparison.second.decisions.map { it.answer })
                val priorRequest = comparison.first.requests.single()
                val newRequest = comparison.second.requests.single()
                assertEquals(original.id.toString(), priorRequest.responseMessageId)
                assertEquals(revised.id.toString(), newRequest.responseMessageId)
                assertEquals("completed", newRequest.generationStatus)
                val firstCapture = chat.contextRequestStore.body(priorRequest.id)
                val secondCapture = chat.contextRequestStore.body(newRequest.id)
                assertEquals(originalPreview.body, firstCapture)
                assertEquals(preview.body, secondCapture)
                assertTrue(diffRequests(firstCapture, secondCapture).any { it.path.startsWith("/messages/") })
                val priorReply = JsonInstant.decodeFromString<UIMessage>(chat.contextRequestStore.response(priorRequest.runId))
                val newReply = JsonInstant.decodeFromString<UIMessage>(chat.contextRequestStore.response(newRequest.runId))
                assertEquals(40, priorReply.usage?.promptTokens)
                assertEquals(24, newReply.usage?.promptTokens)
                assertEquals(second.id, repository.getConversationTree(conversation.id).branches.single { it.active }.id)
                assertTrue(server.bodies.isEmpty())

                val located = chat.revealBranchMessage(conversation.id, originalQuestion.nodeId, originalQuestion.messageId)
                assertEquals(baseline.currentMessages, located.currentMessages)
                assertEquals(first.id, repository.getConversationTree(conversation.id).branches.single { it.active }.id)
                assertTrue(server.bodies.isEmpty())
            } finally {
                chat.stopGeneration(conversation.id)
                chat.deleteConversation(conversation.id)
                settings.update { it.copy(providers = it.providers.filterNot { item -> item.id == provider.id },
                    assistants = it.assistants.filterNot { item -> item.id == assistant.id }) }
            }
        }
    }

    private fun calls(body: String): List<List<String>> =
        JsonInstant.parseToJsonElement(body).jsonObject.getValue("messages").jsonArray
            .mapNotNull { it.jsonObject["tool_calls"]?.jsonArray }
            .map { batch -> batch.map { it.jsonObject.getValue("id").jsonPrimitive.content } }

    private fun question(
        id: String, prompt: String, first: String, second: String, chosen: String, batch: Uuid,
    ) = UIMessagePart.Tool(
        toolCallId = id,
        toolName = "ask_user",
        input = """{"questions":[{"id":"$id","question":"$prompt","options":["$first","$second"],"selection_type":"single"}]}""",
        output = listOf(UIMessagePart.Text("""{"answers":{"$id":"$chosen"}}""")),
        toolBatchId = batch,
    )

    private fun completion(text: String, input: Int) =
        """{"id":"fixture-completion","model":"fixture","choices":[{"index":0,"message":{"role":"assistant","content":"$text"},"finish_reason":"stop"}],"usage":{"prompt_tokens":$input,"completion_tokens":5,"total_tokens":${input + 5}}}"""
}
