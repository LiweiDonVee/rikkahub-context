package me.rerere.rikkahub.data.ai

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.agent.AgentEvent
import me.rerere.ai.agent.AgentFinishReason
import me.rerere.ai.agent.runAgent
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.InjectionPosition
import me.rerere.rikkahub.data.model.ModeMessage
import me.rerere.rikkahub.data.model.ModePart
import me.rerere.rikkahub.data.model.ModePartKind
import me.rerere.rikkahub.data.model.PromptInjection
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class ModeSequenceWireTest {
    private val question = "choose \"left\"\nthen right"
    private val thought = "authored comparison"
    private val mode = PromptInjection.ModeInjection(
        name = "Wire fixture",
        position = InjectionPosition.AFTER_LAST_USER,
        sequence = listOf(
            ModeMessage(
                parts = listOf(
                    ModePart(ModePartKind.REASONING, text = thought),
                    ModePart(
                        ModePartKind.TOOL,
                        toolName = "probe",
                        arguments = """{"q":"{{last_user}}","slot":1}""",
                        result = "left saved",
                    ),
                    ModePart(
                        ModePartKind.TOOL,
                        toolName = "probe",
                        parallel = true,
                        arguments = """{"slot":2}""",
                        result = "right saved",
                    ),
                ),
            ),
        ),
    )

    @Test
    fun chatCompletionsKeepsAuthoredBatchOnToolContinuation() = verify(responses = false)

    @Test
    fun responsesKeepsAuthoredBatchOnToolContinuation() = verify(responses = true)

    private fun verify(responses: Boolean) = runBlocking(Dispatchers.IO) {
        val call = if (responses) {
            """{"id":"r1","model":"fixture","status":"completed","output":[{"type":"function_call","call_id":"call_live","name":"probe","arguments":"{}"}]}"""
        } else {
            """{"id":"c1","model":"fixture","choices":[{"message":{"role":"assistant","tool_calls":[{"id":"call_live","type":"function","function":{"name":"probe","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}"""
        }
        val done = if (responses) {
            """{"id":"r2","model":"fixture","status":"completed","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"done","annotations":[]}]}]}"""
        } else {
            """{"id":"c2","model":"fixture","choices":[{"message":{"role":"assistant","content":"done"},"finish_reason":"stop"}]}"""
        }
        val index = AtomicInteger()
        LoopbackProvider(done, nextResponse = { if (index.getAndIncrement() == 0) call else done }).use { server ->
            val koin = GlobalContext.get()
            val settings = koin.get<SettingsStore>()
            val service = koin.get<ChatService>()
            val factory = koin.get<ChatRequestFactory>()
            val archive = koin.get<ContextRequestStore>()
            val previous = settings.awaitLoaded().assistantId
            val model = Model(modelId = "fixture", abilities = listOf(ModelAbility.TOOL))
            val provider = ProviderSetting.OpenAI(
                name = "Loopback",
                baseUrl = server.baseUrl,
                models = listOf(model),
                useResponseApi = responses,
                includeHistoryReasoning = false,
            )
            val assistant = Assistant(
                name = "Mode fixture",
                chatModelId = model.id,
                streamOutput = false,
                localTools = emptyList(),
                modeInjectionIds = setOf(mode.id),
            )
            val id = Uuid.random()
            settings.update {
                it.copy(
                    providers = it.providers + provider,
                    assistants = it.assistants + assistant,
                    modeInjections = it.modeInjections + mode,
                )
            }
            service.addConversationReference(id)
            try {
                service.initializeConversation(id, assistant.id)
                service.insertContextMessages(id, null, listOf(
                    UIMessage.user("older"),
                    UIMessage.assistant("prior answer"),
                    UIMessage.user(question),
                ))
                val conversation = requireNotNull(service.getConversation(id))
                val history = conversation.currentMessages
                val before = JsonInstant.encodeToString(history)
                val turn = factory.createContext(settings.awaitLoaded(), conversation)
                assertEquals(provider.id, turn.providerSetting.id)
                assertEquals(server.baseUrl, (turn.providerSetting as ProviderSetting.OpenAI).baseUrl)
                // One real invocation of the very same tool proves the execution counter is active.
                val executed = mutableListOf<JsonObject>()
                val probe = Tool("probe", "Local fixture") { args ->
                    executed.add(args.jsonObject)
                    listOf(UIMessagePart.Text("live result"))
                }
                val (request, hooks) = factory.createAgent(
                    turn.copy(tools = listOf(probe)),
                    history,
                    MutableStateFlow(null)
                )
                val finished = withTimeout(30_000) { runAgent(request, hooks).last() } as AgentEvent.Finished
                assertEquals(AgentFinishReason.Completed, finished.reason)
                assertEquals("done", finished.message.parts.filterIsInstance<UIMessagePart.Text>().last().text)
                assertEquals("call_live", finished.message.getTools().single().toolCallId)
                assertEquals(listOf(buildJsonObject {}), executed)
                assertEquals(before, JsonInstant.encodeToString(history))
                assertEquals(
                    before,
                    JsonInstant.encodeToString(requireNotNull(service.getConversation(id)).currentMessages)
                )

                val bodies = server.bodies.toList()
                assertEquals(2, bodies.size)
                val path = if (responses) "/v1/responses" else "/v1/chat/completions"
                assertTrue(server.requestLines.all { it.startsWith("POST $path ") })
                val records = archive.observe(id).first()
                assertEquals(2, records.size)
                assertEquals(1, records.map { it.runId }.distinct().size)
                val steps = bodies.map { raw ->
                    val hash = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray()).toHexString()
                    val record = records.single { it.bodySha256 == hash }
                    assertEquals(if (responses) "openai_responses" else "openai_chat_completions", record.protocol)
                    assertEquals(1, record.attempts)
                    assertEquals(200, record.responseCode)
                    val root = Json.parseToJsonElement(raw).jsonObject
                    assertEquals(root, Json.parseToJsonElement(archive.body(record.id)))
                    root.getValue(if (responses) "input" else "messages").jsonArray.map { it.jsonObject }
                        .dropWhile { it["role"]?.jsonPrimitive?.content == "system" }
                }
                val first = steps.first()
                val second = steps.last()
                assertEquals(first, second.dropLast(2))
                assertEquals(listOf("user", "assistant", "user"), first.take(3).map { it.string("role") })
                assertEquals(listOf("older", "prior answer", question), first.take(3).map { it.string("content") })
                if (responses) checkResponses(second.drop(3)) else checkChat(second.drop(3))
            } finally {
                service.removeConversationReference(id)
                try {
                    service.deleteConversation(id)
                } finally {
                    settings.update { current ->
                        current.copy(
                            assistantId = if (current.assistantId == assistant.id) previous else current.assistantId,
                            assistants = current.assistants.filterNot { it.id == assistant.id },
                            providers = current.providers.filterNot { it.id == provider.id },
                            modeInjections = current.modeInjections.filterNot { it.id == mode.id },
                        )
                    }
                }
            }
        }
    }

    private fun checkResponses(rows: List<JsonObject>) {
        assertEquals(
            listOf(
                "reasoning",
                "function_call",
                "function_call",
                "function_call_output",
                "function_call_output",
                "function_call",
                "function_call_output"
            ),
            rows.map { it.string("type") },
        )
        val reasoning = rows.first()
        assertFalse("encrypted_content" in reasoning || "id" in reasoning)
        val content = reasoning.getValue("content").jsonArray.single().jsonObject
        assertEquals("reasoning_text", content.string("type"))
        assertEquals(thought, content.string("text"))
        val calls = listOf(rows[1], rows[2], rows[5])
        val outputs = listOf(rows[3], rows[4], rows[6])
        checkCalls(
            calls,
            calls.map { it.string("call_id") },
            outputs.map { it.string("call_id") },
            outputs.map { it.string("output") }
        )
    }

    private fun checkChat(rows: List<JsonObject>) {
        assertEquals(listOf("assistant", "tool", "tool", "assistant", "tool"), rows.map { it.string("role") })
        assertEquals(thought, rows[0].string("reasoning_content"))
        assertFalse("reasoning_content" in rows[3])
        val batch = rows[0].getValue("tool_calls").jsonArray
        assertEquals(2, batch.size)
        val calls = batch.map { it.jsonObject } + rows[3].getValue("tool_calls").jsonArray.single().jsonObject
        val outputs = listOf(rows[1], rows[2], rows[4])
        checkCalls(
            calls.map { it.getValue("function").jsonObject },
            calls.map { it.string("id") },
            outputs.map { it.string("tool_call_id") },
            outputs.map { it.string("content") },
        )
    }

    private fun checkCalls(calls: List<JsonObject>, ids: List<String>, resultIds: List<String>, results: List<String>) {
        assertEquals(3, ids.toSet().size)
        assertTrue(ids.all { it.isNotBlank() })
        assertEquals("call_live", ids.last())
        assertEquals(ids, resultIds)
        assertEquals(listOf("left saved", "right saved", "live result"), results)
        assertEquals(listOf("probe", "probe", "probe"), calls.map { it.string("name") })
        assertEquals(
            listOf(
                buildJsonObject {
                    put("q", question)
                    put("slot", 1)
                },
                buildJsonObject { put("slot", 2) },
                buildJsonObject {},
            ),
            calls.map { Json.parseToJsonElement(it.string("arguments")) },
        )
    }

    private fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content
}
