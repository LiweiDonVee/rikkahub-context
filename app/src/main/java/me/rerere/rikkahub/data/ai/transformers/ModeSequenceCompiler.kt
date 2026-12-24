package me.rerere.rikkahub.data.ai.transformers

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.PromptInjection
import me.rerere.rikkahub.data.model.modeSequenceError
import me.rerere.rikkahub.data.model.renderModeParts
import java.util.UUID
import kotlin.uuid.Uuid

private val contextVariable = Regex("""\{\{\s*(last_user|last_assistant)\s*\}\}""", RegexOption.IGNORE_CASE)

internal fun UIMessage.isUserRequest() =
    !isSynthetic && !isContextCheckpoint && role == MessageRole.USER && !isNoticeOnly

private fun UIMessage.modeText() = parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }

/** Resolves every mode against the same selected history, before any synthetic rows are inserted. */
internal class ModeSequenceCompiler(private val history: List<UIMessage>) {
    private val userIndex by lazy { history.indexOfLast { it.isUserRequest() } }
    private val user by lazy { history.getOrNull(userIndex) }
    private val userText by lazy { user?.modeText().orEmpty() }

    // During tool follow-ups a new assistant row follows the request. Do not fold
    // that in-progress answer into a prefix that was sent before it existed.
    private val assistantText by lazy {
        val end = if (userIndex < 0) history.size else userIndex
        history.subList(0, end).lastOrNull {
            !it.isSynthetic && !it.isContextCheckpoint && it.role == MessageRole.ASSISTANT &&
                it.parts.any { part -> part is UIMessagePart.Text }
        }?.modeText().orEmpty()
    }
    private val occupied by lazy {
        buildSet {
            for (row in history) {
                for (part in row.parts) {
                    when (part) {
                        is UIMessagePart.Tool -> add(part.toolCallId)
                        is UIMessagePart.ServerTool -> add(part.toolCallId)
                        else -> Unit
                    }
                }
            }
        }.toMutableSet()
    }

    private fun expand(text: String): String {
        if ("{{" !in text) return text
        return contextVariable.replace(text) {
            if (it.groupValues[1].equals("last_user", ignoreCase = true)) userText else assistantText
        }
    }

    // Substitute in string values, never in serialized JSON or property names. A quote,
    // newline or a JSON-looking user message must stay inside its original string.
    private fun substitute(node: JsonElement): JsonElement = when (node) {
        is JsonObject -> JsonObject(node.mapValues { substitute(it.value) })
        is JsonArray -> JsonArray(node.map(::substitute))
        is JsonPrimitive -> if (node.isString) JsonPrimitive(expand(node.content)) else node
    }

    private fun expandJson(value: String): String {
        if (!contextVariable.containsMatchIn(value)) return value
        // Tool arguments are validated objects. Search results can also be custom plain text.
        val parsed = runCatching { Json.parseToJsonElement(value) }.getOrNull()
        return if (parsed is JsonObject || parsed is JsonArray) substitute(parsed).toString() else expand(value)
    }

    private fun callId(mode: Uuid, row: Int, part: Int): String {
        // Keep the prefix stable when the next agent step reassembles this turn.
        var attempt = 0
        while (true) {
            val key = "$mode:${user?.id}:$row:$part:${attempt++}"
            val id = "call_" + UUID.nameUUIDFromBytes(key.toByteArray()).toString().replace("-", "").take(26)
            if (occupied.add(id)) return id
        }
    }

    fun compile(mode: PromptInjection.ModeInjection): List<UIMessage> {
        modeSequenceError(mode.sequence)?.let { error("模式「${mode.name}」· $it") }
        return mode.sequence.mapIndexed { rowIndex, row ->
            val parts = row.renderModeParts(
                callId = { callId(mode.id, rowIndex, it) },
                expand = ::expand,
                expandJson = ::expandJson,
            )
            UIMessage(role = row.role, parts = parts, isSynthetic = true)
        }
    }
}
