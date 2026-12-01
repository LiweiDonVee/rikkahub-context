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
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.local.AskUserReply
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.ai.tools.local.askUserAnswer
import me.rerere.rikkahub.data.ai.tools.local.askUserQuestions
import me.rerere.rikkahub.data.datastore.SettingsStore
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
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class AskUserReanswerIntegrationTest {
    @Test
    fun reanswerSavesAnIsolatedBranchAndSendsOnlyTheConfirmedContinuation() = runBlocking {
        val koin = GlobalContext.get()
        val settings = koin.get<SettingsStore>()
        settings.awaitLoaded()
        val repo = koin.get<ConversationRepository>()
        val chat = koin.get<ChatService>()
        val wireReply = """{"id":"fixture-completion","model":"fixture","choices":[{"index":0,"message":{"role":"assistant","content":"Green continuation."},"finish_reason":"stop"}]}"""
        LoopbackProvider(wireReply).use { server ->
            val model = Model(modelId = "fixture", abilities = listOf(ModelAbility.TOOL))
            val provider = ProviderSetting.OpenAI(name = "Ask-user fixture", models = listOf(model), baseUrl = server.baseUrl)
            val assistant = Assistant(
                name = "Ask-user fixture",
                chatModelId = model.id,
                streamOutput = false,
                localTools = listOf(LocalToolOption.AskUser, LocalToolOption.JavascriptEngine),
            )
            settings.update { it.copy(providers = it.providers + provider, assistants = it.assistants + assistant) }
            val oldAnswer = """{"answers":{"color":"Blue"}}"""
            val question = UIMessagePart.Tool(
                toolCallId = "call_question",
                toolName = "ask_user",
                input = """{"questions":[{"id":"color","question":"Choose a color","options":["Blue","Green"],"selection_type":"single"}]}""",
                output = listOf(UIMessagePart.Text(oldAnswer)),
                approvalState = ToolApprovalState.Answered(oldAnswer),
            )
            val sibling = UIMessagePart.Tool(
                toolCallId = "call_cached",
                toolName = "eval_javascript",
                input = """{"code":"throw new Error('should not run again')"}""",
                output = listOf(UIMessagePart.Text("cached result")),
            )
            val original = UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text("Question prefix"), question, sibling, UIMessagePart.Text("Blue continuation.")),
            )
            val tail = UIMessage.user("Existing next turn")
            val conversation = Conversation.ofId(
                Uuid.random(),
                assistantId = assistant.id,
                messages = listOf(UIMessage.user("Help me choose"), original, tail).map { MessageNode.of(it) },
            ).copy(title = "Replay fixture")
            try {
                repo.insertConversation(conversation)
                val answer = question.askUserQuestions().askUserAnswer(mapOf("color" to AskUserReply(text = "Green")))
                val revised = chat.reanswerAskUser(conversation.id, original.id, 1, question, answer)
                assertNotEquals(original.id, revised.id)
                assertEquals(3, revised.parts.size)
                assertEquals(sibling, revised.parts.last())
                val replaced = revised.getTools().first()
                assertEquals(question.toolCallId, replaced.toolCallId)
                assertEquals(answer, replaced.approvalState)
                assertEquals(listOf(UIMessagePart.Text(answer.answer)), replaced.output)
                assertTrue(server.bodies.isEmpty())
                assertTrue(chat.contextRequestStore.observe(conversation.id).first().isEmpty())

                val branches = repo.getConversationTree(conversation.id).branches
                assertEquals(2, branches.size)
                val old = branches.single { !it.active }
                assertEquals(conversation.currentMessages, repo.getBranchConversation(conversation.id, old.id)!!.currentMessages)
                assertEquals(2, repo.getConversationById(conversation.id)!!.currentMessages.size)
                val stale = runCatching { chat.reanswerAskUser(conversation.id, original.id, 1, question, answer) }
                assertTrue(stale.isFailure)
                assertEquals(2, repo.getConversationTree(conversation.id).branches.size)

                val cancelled = chat.previewContextRequest(conversation.id, revised.id, 1, continueAfter = true)
                withTimeout(10_000) { cancelled.preview.filterNotNull().first() }
                cancelled.cancel()
                withTimeout(10_000) { chat.getGenerationJobStateFlow(conversation.id).first { it == null } }
                assertTrue(server.bodies.isEmpty())

                val gate = chat.previewContextRequest(conversation.id, revised.id, 1, continueAfter = true)
                val preview = withTimeout(10_000) { gate.preview.filterNotNull().first() }
                assertTrue(server.bodies.isEmpty())
                val messages = JsonInstant.parseToJsonElement(preview.body).jsonObject.getValue("messages").jsonArray
                val results = messages.map { it.jsonObject }.filter { it["role"]?.jsonPrimitive?.content == "tool" }
                    .associate { it.getValue("tool_call_id").jsonPrimitive.content to it.getValue("content").jsonPrimitive.content }
                assertEquals(mapOf("call_question" to answer.answer, "call_cached" to "cached result"), results)
                assertFalse(preview.body.contains("Blue continuation."))
                assertFalse(preview.body.contains("Existing next turn"))

                gate.confirm(preview.body)
                assertEquals(preview.body, server.bodies.poll(10, TimeUnit.SECONDS))
                withTimeout(10_000) { chat.getGenerationJobStateFlow(conversation.id).first { it == null } }
                val continued = repo.getConversationById(conversation.id)!!.currentMessages.last()
                assertEquals(revised.id, continued.id)
                assertTrue(continued.toText().contains("Green continuation."))
                assertTrue(server.bodies.isEmpty())
                assertEquals(conversation.currentMessages, chat.switchConversationBranch(conversation.id, old.id).currentMessages)
            } finally {
                chat.stopGeneration(conversation.id)
                chat.deleteConversation(conversation.id)
                settings.update { it.copy(providers = it.providers.filterNot { item -> item.id == provider.id },
                    assistants = it.assistants.filterNot { item -> item.id == assistant.id }) }
            }
        }
    }
}
