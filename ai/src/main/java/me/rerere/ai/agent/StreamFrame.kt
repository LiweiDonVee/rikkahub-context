package me.rerere.ai.agent

import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage

// One attempt only. Apply the first delta immediately (it can create a timed reasoning
// part even without Start). Only the following identical-target appends can wait until
// the next snapshot or event boundary. Never buffer usage, tool names or state changes.
internal class StreamFrame(
    private var message: UIMessage,
    private val handler: StreamChunkHandler,
) {
    private var previous: StreamChunk? = null
    private val tail = StringBuilder()

    fun accept(chunk: StreamChunk, defer: Boolean) {
        val last = previous
        if (defer && last != null) {
            val suffix = when {
                chunk is StreamChunk.TextDelta && last is StreamChunk.TextDelta &&
                    chunk.id == last.id && chunk.metadata === last.metadata -> chunk.text
                chunk is StreamChunk.ReasoningDelta && last is StreamChunk.ReasoningDelta &&
                    chunk.id == last.id && chunk.metadata === last.metadata &&
                    chunk.reasoningType == last.reasoningType -> chunk.text
                chunk is StreamChunk.ToolCallDelta && last is StreamChunk.ToolCallDelta &&
                    chunk.id == last.id && chunk.metadata === last.metadata &&
                    chunk.toolNameDelta.isEmpty() && last.toolNameDelta.isEmpty() -> chunk.inputDelta
                else -> null
            }
            if (suffix != null) {
                tail.append(suffix)
                return
            }
        }
        snapshot()
        merge(chunk)
        previous = when (chunk) {
            is StreamChunk.TextDelta, is StreamChunk.ReasoningDelta, is StreamChunk.ToolCallDelta -> chunk
            else -> null
        }
    }

    fun snapshot(): UIMessage {
        if (tail.isNotEmpty()) {
            val delta = when (val last = previous) {
                is StreamChunk.TextDelta -> last.copy(text = tail.toString())
                is StreamChunk.ReasoningDelta -> last.copy(text = tail.toString())
                is StreamChunk.ToolCallDelta -> last.copy(inputDelta = tail.toString())
                else -> error("Missing stream delta")
            }
            merge(delta)
            tail.clear()
        }
        return message
    }

    private fun merge(chunk: StreamChunk) {
        message = handler.handle(listOf(message), chunk).single()
    }
}
