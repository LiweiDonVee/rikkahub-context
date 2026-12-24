package me.rerere.rikkahub.data.ai.transformers

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Instant

class ThinkTagTransformerTest {
    private val now = Instant.parse("2026-08-20T00:00:00Z")

    @Test
    fun `think tag at start should be converted to reasoning`() {
        val result = transform("<think>reason</think>answer")

        assertEquals("reason", result.parts.filterIsInstance<UIMessagePart.Reasoning>().single().reasoning)
        assertEquals("answer", result.parts.filterIsInstance<UIMessagePart.Text>().single().text)
        assertEquals(now, result.parts.filterIsInstance<UIMessagePart.Reasoning>().single().finishedAt)
    }

    @Test
    fun `think tag in visible answer should be preserved`() {
        val text = "The literal `<think>` tag should stay visible."

        assertEquals(listOf(UIMessagePart.Text(text)), transform(text).parts)
    }

    @Test
    fun `native reasoning should prevent fallback tag parsing`() {
        val nativeReasoning = UIMessagePart.Reasoning("native reasoning")
        val text = UIMessagePart.Text("answer mentions <think> without a closing tag")
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(nativeReasoning, text),
        )

        val result = listOf(message).transformThinkTags(now, generationFinished = true).single()

        assertEquals(listOf(nativeReasoning, text), result.parts)
    }

    @Test
    fun `later think tags should remain visible`() {
        val result = transform("<think>reason</think>answer <think>literal")

        assertEquals("reason", result.parts.filterIsInstance<UIMessagePart.Reasoning>().single().reasoning)
        assertEquals("answer <think>literal", result.parts.filterIsInstance<UIMessagePart.Text>().single().text)
    }

    @Test
    fun `think tag in a later text part should be preserved`() {
        val parts = listOf(
            UIMessagePart.Text("visible answer"),
            UIMessagePart.Text("<think>literal"),
        )
        val message = UIMessage(role = MessageRole.ASSISTANT, parts = parts)

        val result = listOf(message).transformThinkTags(now, generationFinished = true).single()

        assertEquals(parts, result.parts)
    }

    @Test
    fun `unclosed prefix tag should remain unfinished while streaming`() {
        val message = UIMessage.assistant("<think>reason in progress")

        val result = listOf(message).transformThinkTags(now, generationFinished = false).single()

        assertEquals("reason in progress", result.parts.filterIsInstance<UIMessagePart.Reasoning>().single().reasoning)
        assertNull(result.parts.filterIsInstance<UIMessagePart.Reasoning>().single().finishedAt)
    }

    @Test
    fun `generation finish should close reasoning created by visual transform`() {
        val message = UIMessage.assistant("<think>reason in progress")
        val visualResult = listOf(message).transformThinkTags(now, generationFinished = false)

        val finishedResult = visualResult.transformThinkTags(now, generationFinished = true).single()

        assertEquals(now, finishedResult.parts.filterIsInstance<UIMessagePart.Reasoning>().single().finishedAt)
    }

    @Test
    fun mixedNativeAndTaggedPartsAreParsedExactlyOnce() {
        val metadata = buildJsonObject { put("signature", JsonPrimitive("opaque")) }
        val native = UIMessagePart.Reasoning("native", metadata = metadata)
        val raw = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                native,
                UIMessagePart.Text("\uFEFF  <Th"),
                UIMessagePart.Text("InK>native</ThInK>\n<Thinking>extra</thin"),
                UIMessagePart.Text("king>answer", metadata),
            ),
        )
        val parsed = listOf(raw).transformThinkTags(now, generationFinished = true).single()
        assertSame(native, parsed.parts.first())
        assertEquals(listOf("native", "extra"), parsed.thoughts())
        assertEquals(
            listOf(UIMessagePart.Text("answer", metadata)),
            parsed.parts.filterIsInstance<UIMessagePart.Text>()
        )
        assertEquals(parsed, listOf(parsed).transformThinkTags(now, generationFinished = true).single())
    }

    @Test
    fun streamingNeverDisplaysPartialTagMarkers() {
        val input = "<think>plan</think>reply"
        for (end in 1..input.length) {
            val frame = listOf(UIMessage.assistant(input.take(end))).transformThinkTags(now, false).single()
            assertTrue(frame.parts.filterIsInstance<UIMessagePart.Text>().all { it.text in "reply" })
            assertTrue(frame.thoughts().all { it in "plan" })
        }
        assertEquals("<thi", transform("<thi").toText())
    }

    @Test
    fun closingOnlySeparatorsAndRepeatedBlocks() {
        val result = transform("plan\n</think>\nanswer")
        assertEquals(listOf("plan"), result.thoughts())
        assertEquals("answer", result.toText().trim())
        assertEquals(listOf("one", "two"), transform("<think>one</think>\n<think>two</think>A").thoughts())
        assertEquals("answer", transform("</think>answer").toText().trim())
        assertEquals(listOf("plan"), transform("plan</think>answer").thoughts())
    }

    @Test
    fun codeAndLiteralMentionsAreNotControlTags() {
        for (body in listOf(
            "Use </think> in documentation.",
            "The final tag is </think>",
            "The final tag is </think>\nFollowed by a newline.",
            "A <thing> example.",
            "An example <think>example</think> remains visible.",
            "Example:\n```xml\n</think>\n```",
            "Here is `</think>`\nanswer",
            "\\</think>answer",
            "Here is my plan.\n\nFinal answer",
        )) {
            assertEquals(body, transform(body).toText())
        }
        assertEquals(
            listOf("keep `</think>` as a literal"),
            transform("<think>keep `</think>` as a literal</think>A").thoughts()
        )
    }

    @Test
    fun repeatedWrapperAtTheBoundaryDoesNotLeak() {
        val result = transform("<think><think>inner</think></think>body")
        assertEquals(listOf("inner"), result.thoughts())
        assertEquals("body", result.toText().trim())
        val unwrapped = transform("<think>inner</think></think>body")
        assertEquals(listOf("inner"), unwrapped.thoughts())
        assertEquals("body", unwrapped.toText().trim())
    }

    @Test
    fun noParsingAcrossToolOrOtherRoles() {
        val tool = UIMessagePart.Tool("id", "name", "{}")
        val raw = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("<think>first"), tool, UIMessagePart.Text("second</think>answer")),
        )
        val result = listOf(raw).transformThinkTags(now, true).single()
        assertEquals(listOf("first"), result.thoughts())
        assertSame(tool, result.parts.first { it is UIMessagePart.Tool })
        assertEquals("second</think>answer", (result.parts.last() as UIMessagePart.Text).text)
        val user = UIMessage.user("<think>literal</think>")
        assertSame(user, listOf(user).transformThinkTags(now, true).single())
    }

    private fun UIMessage.thoughts() = parts.filterIsInstance<UIMessagePart.Reasoning>().map { it.reasoning }

    private fun transform(text: String): UIMessage {
        val message = UIMessage.assistant(text)
        return listOf(message).transformThinkTags(now, generationFinished = true).single()
    }
}
