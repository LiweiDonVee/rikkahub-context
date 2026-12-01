package me.rerere.rikkahub.data.ai

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.createConversationTools
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.ContextInsertionPosition
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.bindConfig
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.SessionActivity
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class UpstreamSessionIntegrationTest {
    private val koin get() = GlobalContext.get()
    private val repo get() = koin.get<ConversationRepository>()
    private val chat get() = koin.get<ChatService>()

    @Test fun backgroundCompressionOnlyWritesTheSelectedBranch() = runBlocking {
        val release = CountDownLatch(1)
        LoopbackProvider(completion("Fixture compressed summary"), writeBody = { out, body ->
            if (release.await(30, TimeUnit.SECONDS)) out.write(body)
        }).use { server ->
            withAssistant(server) { assistant ->
                val (target, previousPath) = seedBranch(assistant)
                val other = Conversation.ofId(Uuid.random(), assistantId = assistant.id, messages = listOf(
                    MessageNode.of(UIMessage.user("A different conversation")),
                )).copy(title = "Other compression fixture")
                repo.insertConversation(other.bindConfig(koin.get<SettingsStore>().awaitLoaded()))
                try {
                    val before = repo.getConversationById(target.id)!!.messageNodes
                    val unrelated = repo.getConversationById(other.id)
                    val oldPath = repo.getBranchConversation(target.id, previousPath)!!.messageNodes
                    chat.compressConversation(target.id, "Fixture summary").getOrThrow()
                    val body = receive(server)
                    assertTrue(body.contains("Selected fixture reply"))
                    assertFalse(body.contains("Archived fixture reply"))
                    assertEquals(SessionActivity.Compressing, chat.getActivityFlow(target.id).first())
                    chat.initializeConversation(other.id)
                    assertEquals(unrelated, repo.getConversationById(other.id))
                    assertTrue(runCatching { chat.switchConversationBranch(target.id, previousPath) }.isFailure)
                    release.countDown()
                    awaitFinished(target.id)
                    val after = repo.getConversationById(target.id)!!.messageNodes
                    assertEquals(before, after.dropLast(1))
                    assertTrue(after.last().currentMessage.isContextCheckpoint)
                    assertEquals("Fixture compressed summary", after.last().currentMessage.toText())
                    assertEquals(oldPath, repo.getBranchConversation(target.id, previousPath)!!.messageNodes)
                    assertEquals(unrelated, repo.getConversationById(other.id))
                } finally {
                    release.countDown()
                    chat.deleteConversation(target.id)
                    chat.deleteConversation(other.id)
                }
            }
        }
    }

    @Test fun completedToolAlreadyExistsInRoomWhileTheNextRequestIsHeld() = runBlocking {
        val firstRelease = CountDownLatch(1)
        val secondRelease = CountDownLatch(1)
        val call = """{"id":"tool","model":"fixture","choices":[{"message":{"role":"assistant","tool_calls":[{"id":"call_clock","type":"function","function":{"name":"get_time_info","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}"""
        lateinit var server: LoopbackProvider
        server = LoopbackProvider(call, writeBody = { out, body ->
            if (firstRelease.count != 0L) {
                if (firstRelease.await(50, TimeUnit.SECONDS)) {
                    server.response = completion("Fixture tool finished")
                    out.write(body)
                }
            } else if (secondRelease.await(30, TimeUnit.SECONDS)) {
                out.write(body)
            }
        })
        server.use {
            withAssistant(server) { assistant ->
                val (target, previousPath) = seedBranch(assistant)
                val oldPath = repo.getBranchConversation(target.id, previousPath)!!.messageNodes
                try {
                    chat.sendMessage(target.id, listOf(UIMessagePart.Text("Run the fixture clock")))
                    assertTrue(receive(server).contains("Run the fixture clock"))
                    // Cross the production 30-second checkpoint interval before a completed tool is emitted.
                    delay(31_000)
                    firstRelease.countDown()
                    val followUp = receive(server)
                    assertTrue(followUp.contains("timestamp_ms"))
                    val checkpoint = withTimeout(10_000) {
                        var saved = repo.getConversationById(target.id)?.currentMessages?.lastOrNull()
                        while (saved?.getTools()?.singleOrNull()?.isExecuted != true) {
                            delay(50)
                            saved = repo.getConversationById(target.id)?.currentMessages?.lastOrNull()
                        }
                        checkNotNull(saved)
                    }
                    val tool = checkpoint.getTools().single()
                    assertEquals("call_clock", tool.toolCallId)
                    assertTrue(tool.output.filterIsInstance<UIMessagePart.Text>().single().text.contains("timestamp_ms"))
                    assertEquals(oldPath, repo.getBranchConversation(target.id, previousPath)!!.messageNodes)
                    secondRelease.countDown()
                    awaitFinished(target.id)
                    val reply = repo.getConversationById(target.id)!!.currentMessages.last()
                    assertEquals(checkpoint.id, reply.id)
                    assertTrue(reply.toText().contains("Fixture tool finished"))
                    assertEquals(oldPath, repo.getBranchConversation(target.id, previousPath)!!.messageNodes)
                } finally {
                    firstRelease.countDown()
                    secondRelease.countDown()
                    chat.deleteConversation(target.id)
                }
            }
        }
    }

    @Test fun conversationSearchOnlyReturnsTheCurrentAssistantsMessages() = runBlocking {
        val marker = "nebulaacceptance"
        val conversations = List(2) { index ->
            Conversation.ofId(
                Uuid.random(),
                assistantId = Uuid.random(),
                messages = listOf(MessageNode.of(UIMessage.user("$marker fixture $index"))),
            ).copy(title = "Search isolation fixture $index")
        }
        try {
            conversations.forEach { repo.insertConversation(it) }
            for (conversation in conversations) {
                val tool = createConversationTools(repo, conversation.assistantId).single { it.name == "conversation_search" }
                val result = tool.execute(buildJsonObject { put("query", marker) }).filterIsInstance<UIMessagePart.Text>().single()
                val ids = JsonInstant.parseToJsonElement(result.text).jsonArray.map {
                    it.jsonObject.getValue("conversation_id").jsonPrimitive.content
                }
                assertEquals(listOf(conversation.id.toString()), ids)
            }
        } finally {
            conversations.forEach { chat.deleteConversation(it.id) }
        }
    }

    private suspend fun withAssistant(server: LoopbackProvider, run: suspend (Assistant) -> Unit) {
        val settings = koin.get<SettingsStore>()
        val before = settings.awaitLoaded()
        val model = Model(modelId = "fixture", abilities = listOf(ModelAbility.TOOL))
        val provider = ProviderSetting.OpenAI(name = "Upstream fixture", models = listOf(model), baseUrl = server.baseUrl, apiKey = "fixture")
        val assistant = Assistant(name = "Upstream fixture", chatModelId = model.id, streamOutput = false,
            localTools = listOf(LocalToolOption.TimeInfo))
        settings.update {
            it.copy(providers = it.providers + provider, assistants = it.assistants + assistant,
                enableAutoTitle = false, enableSuggestion = false, enableAutoCompress = false)
        }
        try {
            run(assistant)
        } finally {
            settings.update {
                it.copy(assistantId = before.assistantId, providers = it.providers.filterNot { entry -> entry.id == provider.id },
                    assistants = it.assistants.filterNot { entry -> entry.id == assistant.id },
                    enableAutoTitle = before.enableAutoTitle, enableSuggestion = before.enableSuggestion,
                    enableAutoCompress = before.enableAutoCompress)
            }
        }
    }

    private suspend fun seedBranch(assistant: Assistant): Pair<Conversation, String> {
        val shared = UIMessage.user("Shared fixture question")
        val target = Conversation.ofId(Uuid.random(), assistantId = assistant.id, messages = listOf(
            MessageNode.of(shared), MessageNode.of(UIMessage.assistant("Archived fixture reply")),
        )).copy(title = "Upstream branch fixture")
        repo.insertConversation(target)
        chat.createConversationBranch(target.id, shared.id)
        chat.insertContextMessages(target.id, ContextInsertionPosition.End, listOf(UIMessage.assistant("Selected fixture reply")))
        return target to repo.getConversationTree(target.id).branches.single { !it.active }.id
    }

    private suspend fun receive(server: LoopbackProvider): String = requireNotNull(
        withContext(Dispatchers.IO) { server.bodies.poll(15, TimeUnit.SECONDS) }
    ) { "The local provider was not called" }

    private suspend fun awaitFinished(id: Uuid) {
        withTimeout(15_000) { chat.getGenerationJobStateFlow(id).first { it == null } }
    }

    private fun completion(content: String): String =
        """{"id":"reply","model":"fixture","choices":[{"message":{"role":"assistant","content":"$content"},"finish_reason":"stop"}]}"""
}
