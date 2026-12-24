package me.rerere.rikkahub.data.ai.transformers

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlin.time.Instant

// Only consume the protocol prefix of the current assistant step. Once the answer starts,
// tags may be literal examples. Never join text across a tool, image or other non-text part.
internal fun List<UIMessage>.transformThinkTags(
    now: Instant,
    generationFinished: Boolean,
): List<UIMessage> = map { message ->
    if (message.role != MessageRole.ASSISTANT) return@map message
    val parts = if (generationFinished) {
        message.parts.map { part ->
            if (part is UIMessagePart.Reasoning && part.finishedAt == null) part.copy(finishedAt = now) else part
        }
    } else {
        message.parts
    }
    val start = parts.indexOfFirst { it is UIMessagePart.Text }
    if (start < 0) return@map if (parts === message.parts) message else message.copy(parts = parts)
    var end = start + 1
    while (end < parts.size && parts[end] is UIMessagePart.Text) end++
    val text = if (end == start + 1) {
        (parts[start] as UIMessagePart.Text).text
    } else {
        parts.subList(start, end).joinToString("") { (it as UIMessagePart.Text).text }
    }
    val prefix = parsePrefix(text, streaming = !generationFinished && end == parts.size)
        ?: return@map if (parts === message.parts) message else message.copy(parts = parts)

    val native = parts.take(start).filterIsInstance<UIMessagePart.Reasoning>()
    val started = message.createdAt.toInstant(TimeZone.currentSystemDefault())
    val output = buildList {
        addAll(parts.subList(0, start))
        for (block in prefix.blocks) {
            // Some relays mirror the same thought in a native field and the text. Keep the original
            // signed part instead of manufacturing another copy with no replay metadata.
            if (block.text.isBlank() || native.any { it.reasoning.trim() == block.text }) continue
            add(UIMessagePart.Reasoning(
                reasoning = block.text,
                createdAt = started,
                finishedAt = if (block.closed || generationFinished) now else null,
            ))
        }
        var consumed = prefix.consumed
        for (index in start until end) {
            val part = parts[index] as UIMessagePart.Text
            val skip = minOf(consumed, part.text.length)
            consumed -= skip
            if (skip < part.text.length || part.metadata != null) add(part.copy(text = part.text.drop(skip)))
        }
        addAll(parts.subList(end, parts.size))
    }
    message.copy(parts = output)
}

private data class ThoughtBlock(val text: String, val closed: Boolean)
private data class ThoughtPrefix(val consumed: Int, val blocks: List<ThoughtBlock>)

private val tagNames = listOf("think", "thinking", "reasoning", "analysis")
private val opening = Regex("""<(${tagNames.joinToString("|")})\s*>""", RegexOption.IGNORE_CASE)
private val closing = Regex("""</(${tagNames.joinToString("|")})\s*>""", RegexOption.IGNORE_CASE)
private val markers = tagNames.flatMap { listOf("<$it>", "</$it>") }
private val longestMarker = markers.maxOf { it.length }

private fun parsePrefix(text: String, streaming: Boolean): ThoughtPrefix? {
    if ('<' !in text) return null
    val blocks = mutableListOf<ThoughtBlock>()
    var consumed = 0
    while (consumed < text.length) {
        var start = consumed
        while (start < text.length && (text[start].isWhitespace() || text[start] == '\uFEFF')) start++
        val opener = opening.matchAt(text, start)
        if (opener == null) {
            // Hold a possible fragment for this preview only. Finish parses the raw step afresh.
            if (streaming && start < text.length && text[start] == '<' && text.length - start < longestMarker &&
                markers.any { it.startsWith(text.substring(start), ignoreCase = true) }
            ) {
                return ThoughtPrefix(text.length, blocks)
            }
            // A relay can wrap an already wrapped block. Only discard extra closing tags
            // right at that boundary, never search through the visible answer again.
            if (consumed != 0) {
                val duplicate = closing.matchAt(text, start) ?: break
                consumed = duplicate.range.last + 1
                continue
            }
            val closer = text.orphanClosingTag(start) ?: return null
            blocks.add(ThoughtBlock(text.substring(start, closer.range.first).trim(), closed = true))
            consumed = closer.range.last + 1
            continue
        }
        var body = opener.range.last + 1
        val name = opener.groupValues[1]
        while (body < text.length && text[body] == '<') {
            val duplicate = opening.matchAt(text, body) ?: break
            if (!name.equals(duplicate.groupValues[1], ignoreCase = true)) break
            body = duplicate.range.last + 1
        }
        val closer = text.findClosingTag(body, name)
        var stop = closer?.range?.first ?: text.length
        if (closer == null && streaming) {
            val partial = text.lastIndexOf('<')
            if (partial >= body && text.length - partial < longestMarker &&
                "</$name>".startsWith(text.substring(partial), ignoreCase = true)
            ) {
                stop = partial
            }
        }
        blocks.add(ThoughtBlock(text.substring(body, stop).trim(), closed = closer != null))
        consumed = closer?.range?.last?.plus(1) ?: text.length
    }
    return if (consumed == 0) null else ThoughtPrefix(consumed, blocks)
}

// A few backends prefill the opening tag outside the response. Accept a bare closing
// separator, but keep prose that quotes a tag, code examples and escaped markup visible.
private fun String.orphanClosingTag(start: Int): MatchResult? {
    val first = indexOf('<', start)
    if (first < 0) return null
    val tag = closing.matchAt(this, first) ?: return null
    if (first == start) return tag
    if (this[first - 1] == '\\' || indexOf('`', start) in start until first ||
        indexOf("~~~", start) in start until first) {
        return null
    }
    val before = this[first - 1]
    val after = getOrNull(tag.range.last + 1)
    val lineStart = lastIndexOf('\n', first - 1) + 1
    if (substring(lineStart, first).isBlank()) return tag
    if (before.isWhitespace()) return null
    return tag.takeIf {
        after == '\n' || after == '\r' || after == null || (before.isLetterOrDigit() && after.isLetterOrDigit())
    }
}

private fun String.findClosingTag(start: Int, name: String): MatchResult? {
    var offset = start
    var code = 0
    while (offset < length) {
        val c = this[offset]
        when {
            c == '\\' -> offset++
            c == '`' -> {
                val first = offset
                while (offset + 1 < length && this[offset + 1] == '`') offset++
                val size = offset - first + 1
                if (code == 0) {
                    code = size
                } else if (size == code) {
                    code = 0
                }
            }
            c == '<' && code == 0 -> {
                val match = closing.matchAt(this, offset)
                if (match != null && name.equals(match.groupValues[1], ignoreCase = true)) return match
            }
        }
        offset++
    }
    return null
}
