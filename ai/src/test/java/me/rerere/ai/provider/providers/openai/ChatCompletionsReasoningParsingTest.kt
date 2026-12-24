package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.jsonObject
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.ui.OpenRouterReasoningMetadata
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.ai.util.KeyRoulette
import me.rerere.ai.util.json
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatCompletionsReasoningParsingTest {
    private val api = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())

    private fun ChatCompletionsStreamDecoder.delta(message: String) =
        accept(SseEvent(data = """{"choices":[{"delta":$message}]}""")).chunks

    private fun assertParts(message: String, vararg expected: String) {
        val full = api.parseMessage(json.parseToJsonElement(message).jsonObject)
        val streamed = ChatCompletionsStreamDecoder().delta(message)
        assertEquals(expected.toList(), streamed.mapNotNull {
            when (it) {
                is StreamChunk.ReasoningDelta -> "r:" + it.text
                is StreamChunk.TextDelta -> "t:" + it.text
                is StreamChunk.ToolCallStart -> "tool:" + it.id
                else -> null
            }
        })
        assertEquals(expected.toList(), full.parts.map {
            when (it) {
                is UIMessagePart.Reasoning -> "r:" + it.reasoning
                is UIMessagePart.Text -> "t:" + it.text
                is UIMessagePart.Tool -> "tool:" + it.toolCallId
                else -> error("Unexpected part")
            }
        })
    }

    @Test
    fun emptyPrimaryFallsBackWithoutTrimmingOrDuplicatingAliases() {
        assertParts("""{"reasoning_content":"","reasoning":" why ","content":" ok "}""", "r: why ", "t: ok ")
        assertParts("""{"reasoning_content":" ","reasoning":"fallback"}""", "r: ")
        assertParts(
            """{"reasoning_content":"a","reasoning":"a","reasoning_details":[{"type":"reasoning.text","text":"a"}],"content":[{"type":"reasoning","text":"a"},{"type":"text","text":"b"}]}""",
            "r:a", "t:b",
        )
    }

    @Test
    fun distinctStructuredBlocksSurviveAlongsideNativeReasoning() {
        assertParts(
            """{"reasoning_content":"plan","content":[{"type":"thinking","thinking":"detail"},{"type":"text","text":"answer"}]}""",
            "r:plan", "r:detail", "t:answer",
        )
        assertParts(
            """{"content":[{"type":"reasoning_text","text":"detail"},{"type":"output_text","text":"answer"}]}""",
            "r:detail", "t:answer",
        )
    }

    @Test
    fun mixedBlocksKeepOrderAndIgnoreUnknownData() {
        assertParts(
            """{"content":[{"type":"text","text":" first "},{"type":"reasoning","text":"a "},{"type":"thinking","thinking":"b"},{"type":"unknown","text":"hidden"},{"type":"text","text":"\nlast"}]}""",
            "t: first ", "r:a b", "t:\nlast",
        )
    }

    @Test
    fun detailsOnlyToolTurnKeepsSignatureAndSkipsOpaqueFields() {
        val message = """{"content":null,"reasoning_details":[{"type":"reasoning.text","text":" a","signature":"sig"},{"type":"reasoning.encrypted","data":"opaque","text":"hidden"},{"type":"unknown","text":"hidden"}],"tool_calls":[{"id":"call1","type":"function","function":{"name":"go","arguments":"{}"}}]}"""
        val payload = json.parseToJsonElement(message).jsonObject
        val part = api.parseMessage(payload).parts.filterIsInstance<UIMessagePart.Reasoning>().single()
        assertEquals(payload["reasoning_details"], part.metadataAs<OpenRouterReasoningMetadata>()?.reasoningDetails)
        assertEquals(part.metadata, ChatCompletionsStreamDecoder().delta(message).filterIsInstance<StreamChunk.ReasoningDelta>().single().metadata)
        assertParts(message, "r: a", "tool:call1")
    }

    @Test
    fun summaryOnlyAndOpaqueOnly() {
        assertParts("""{"reasoning_details":[{"type":"reasoning.summary","summary":"brief"}]}""", "r:brief")
        assertParts("""{"reasoning_details":[{"type":"reasoning.encrypted","data":"opaque"}]}""", "r:")
    }

    @Test
    fun streamedDetailsDisplayOnlyNewTextAndPreserveCumulativeMetadata() {
        val decoder = ChatCompletionsStreamDecoder()
        val deltas = listOf(
            """{"reasoning_details":[{"type":"reasoning.text","index":0,"text":"a"}]}""",
            """{"reasoning_details":[{"index":0,"text":" b"}]}""",
            """{"reasoning_details":[{"index":0,"signature":"sig"}]}""",
        ).flatMap { decoder.delta(it) }.filterIsInstance<StreamChunk.ReasoningDelta>()
        assertEquals(listOf("a", " b", ""), deltas.map { it.text })
        val full = """{"reasoning_details":[{"type":"reasoning.text","index":0,"text":"a b","signature":"sig"}]}"""
        assertEquals(api.parseMessage(json.parseToJsonElement(full).jsonObject).parts.single().metadata, deltas.last().metadata)
    }
}
