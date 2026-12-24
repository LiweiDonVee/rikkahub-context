package me.rerere.ai.agent

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.ReasoningType
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.system.measureNanoTime
import kotlin.time.Instant
import kotlin.uuid.Uuid

class StreamFrameTest {
    private val batch = Uuid.random()
    private val base = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Tool("a", "old", "unchanged")),
    )
    private val first = buildJsonObject { put("signature", "synthetic-A") }
    private val second = buildJsonObject { put("signature", "synthetic-B") }

    @Test
    fun interleavedDeltasMatchDirectHandlerAtEveryPreview() {
        val chunks = listOf(
            StreamChunk.ReasoningDelta("r", "one", first),
            StreamChunk.ReasoningDelta("r", "two", first),
            StreamChunk.ReasoningDelta("r", "three", second, ReasoningType.SUMMARY_TEXT),
            StreamChunk.ReasoningDelta("r", "four", second, ReasoningType.SUMMARY_TEXT),
            StreamChunk.ReasoningEnd("r", first),
            StreamChunk.TextDelta("x", "<thi"),
            StreamChunk.TextDelta("x", "nk>"),
            StreamChunk.TextDelta("x", "plan", first),
            StreamChunk.TextDelta("x", "</think>", first),
            StreamChunk.TextDelta("y", "other"),
            StreamChunk.TextDelta("x", "answer", second),
            StreamChunk.ToolCallStart("a", "tool"),
            StreamChunk.ToolCallStart("b", "other"),
            StreamChunk.ToolCallDelta("a", "Name", "{", first),
            StreamChunk.ToolCallDelta("a", inputDelta = "\"k\""),
            StreamChunk.ToolCallDelta("a", inputDelta = ":"),
            StreamChunk.ToolCallDelta("b", inputDelta = "{"),
            StreamChunk.ToolCallDelta("b", inputDelta = "}"),
            StreamChunk.Usage(TokenUsage(promptTokens = 17, completionTokens = 8)),
            StreamChunk.ToolCallDelta("a", inputDelta = "1", metadata = second),
            StreamChunk.ToolCallDelta("a", inputDelta = "}", metadata = second),
            StreamChunk.ToolCallEnd("a"),
            StreamChunk.ToolCallOutput("a", "done"),
            StreamChunk.ToolCallEnd("b"),
        )
        for (stride in listOf(1, 2, 3, 7, chunks.size)) {
            assertEquals(replay(chunks, stride, false).normalized(), replay(chunks, stride, true).normalized())
        }
    }

    @Test
    fun compareBurstWithDirectHandler() {
        val chunks = buildList {
            repeat(1536) { add(StreamChunk.ReasoningDelta("r", "思考", first)) }
            add(StreamChunk.ReasoningEnd("r"))
            repeat(1536) { add(StreamChunk.TextDelta("x", "text")) }
            add(StreamChunk.ToolCallStart("a", "new"))
            repeat(1536) { add(StreamChunk.ToolCallDelta("a", inputDelta = "42")) }
        }
        val expected = replay(chunks, 32, false).normalized()
        assertEquals(expected, replay(chunks, 32, true).normalized())
        val timings = mapOf(false to mutableListOf<Long>(), true to mutableListOf<Long>())
        repeat(6) { pass ->
            for (buffered in listOf(pass % 2 == 0, pass % 2 != 0)) {
                lateinit var frames: List<UIMessage>
                val elapsed = measureNanoTime { frames = replay(chunks, 32, buffered) }
                assertEquals(expected, frames.normalized())
                timings.getValue(buffered).add(elapsed)
            }
        }
        // Diagnostic only. Do not gate correctness on noisy host timings.
        fun medianUs(buffered: Boolean) = timings.getValue(buffered).sorted().let { (it[2] + it[3]) / 2000 }
        println("StreamFrame chunks=${chunks.size} stride=32 directUs=${medianUs(false)} bufferedUs=${medianUs(true)}")
    }

    private fun replay(chunks: List<StreamChunk>, stride: Int, buffered: Boolean): List<UIMessage> = buildList {
        val handler = StreamChunkHandler(toolBatchId = batch)
        val frame = if (buffered) StreamFrame(base, handler) else null
        var message = base
        chunks.forEachIndexed { index, chunk ->
            if (frame == null) {
                message = handler.handle(listOf(message), chunk).single()
            } else {
                frame.accept(chunk, defer = true)
            }
            if ((index + 1) % stride == 0 || index == chunks.lastIndex) add(frame?.snapshot() ?: message)
        }
    }

    private fun List<UIMessage>.normalized() = map { message ->
        val epoch = Instant.fromEpochMilliseconds(0)
        message.copy(parts = message.parts.map { part ->
            if (part is UIMessagePart.Reasoning) {
                part.copy(createdAt = epoch, finishedAt = part.finishedAt?.let { epoch })
            } else {
                part
            }
        })
    }
}
