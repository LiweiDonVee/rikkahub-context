package me.rerere.rikkahub.data.ai

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.context.withUserReasoning
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.renderRequestBody
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class RawWireRoundTripTest {
    @Test
    fun everyChatAdapterCanReimportItsOwnBody() = runBlocking {
        val manager = GlobalContext.get().get<ProviderManager>()
        val params = TextGenerationParams(
            model = Model(modelId = "round-trip", abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING)),
            includeHistoryReasoning = true,
        )
        val batch = Uuid.random()
        val ids = listOf("alpha", "beta")
        val thought = "Check stored totals"
        val source = listOf(
            UIMessage.system("Local ledger"),
            UIMessage.user("First request"),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Reasoning(thought).withUserReasoning(thought)) + ids.map { key ->
                    UIMessagePart.Tool(
                        toolCallId = "call_$key",
                        toolName = "lookup",
                        input = """{"key":"$key"}""",
                        output = listOf(UIMessagePart.Text("saved_$key")),
                        toolBatchId = batch,
                    )
                },
            ),
            UIMessage.assistant("Two entries"),
            UIMessage.user("Next request"),
        )
        val failures = mutableListOf<String>()
        for (provider in listOf(
            ProviderSetting.OpenAI(),
            ProviderSetting.OpenAI(useResponseApi = true),
            ProviderSetting.Claude(promptCaching = true),
            ProviderSetting.Google(),
            ProviderSetting.Google(useInteractionsApi = true),
            ProviderSetting.ChatGPT(),
            ProviderSetting.Grok(),
        )) {
            val first = manager.renderRequestBody(provider, source, params, stream = false)
            val label = "${provider.javaClass.simpleName}/${first.protocol}"
            try {
                val parsed = parseRawRequest(first.body)
                val tools = parsed.messages.flatMap { it.getTools() }
                assertEquals(
                    ids,
                    tools.map { Json.parseToJsonElement(it.input).jsonObject.getValue("key").jsonPrimitive.content }
                )
                assertEquals(2, tools.map { it.toolCallId }.distinct().size)
                assertTrue(tools.all { it.isExecuted && it.toolName == "lookup" })
                assertTrue(tools.zip(ids).all { (tool, key) ->
                    tool.output.filterIsInstance<UIMessagePart.Text>().any { it.text.contains("saved_$key") }
                })
                val next = manager.renderRequestBody(provider, parsed.messages, params, stream = false)
                for (marker in listOf(
                    "Local ledger",
                    "First request",
                    "Two entries",
                    "Next request",
                    "saved_alpha",
                    "saved_beta",
                    thought
                )) {
                    if (marker != thought || first.body.contains(marker)) {
                        assertTrue("missing $marker", next.body.contains(marker))
                    }
                }
            } catch (e: Exception) {
                failures += "$label ${e.message}"
            } catch (e: AssertionError) {
                failures += "$label ${e.message}"
            }
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }
}
