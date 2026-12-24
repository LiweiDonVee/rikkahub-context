package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import me.rerere.ai.ui.ReasoningType
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.jsonArrayOrNull
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.common.http.jsonPrimitiveOrNull

private fun JsonElement?.stringValue() = this?.jsonPrimitiveOrNull
    ?.takeIf { it.isString && it.content.isNotEmpty() }?.content

// Mistral nests typed text blocks under thinking. Other providers use a string.
private fun JsonElement?.blockText(): String? = stringValue() ?: this?.jsonArrayOrNull
    ?.mapNotNull { it.jsonObjectOrNull }
    ?.filter { it["type"].stringValue() == "text" }
    ?.joinToString("") { it["text"].stringValue().orEmpty() }
    ?.takeIf { it.isNotEmpty() }

private fun parseBlocks(content: JsonElement?): List<UIMessagePart> = buildList {
    content.stringValue()?.let {
        add(UIMessagePart.Text(it))
        return@buildList
    }
    val buffer = StringBuilder()
    var isReasoning = false
    fun flush() {
        if (buffer.isEmpty()) return
        if (isReasoning) {
            add(UIMessagePart.Reasoning(buffer.toString(), finishedAt = null))
        } else {
            add(UIMessagePart.Text(buffer.toString()))
        }
        buffer.clear()
    }

    for (element in content?.jsonArrayOrNull.orEmpty()) {
        val block = element.jsonObjectOrNull ?: continue
        val type = block["type"].stringValue()
        val text = when (type) {
            "text", "output_text" -> block["text"].stringValue()
            "thinking", "reasoning", "reasoning_text", "reasoning_content" ->
                block[type].blockText() ?: block["text"].stringValue()
            else -> null
        } ?: continue
        val thinking = type != "text" && type != "output_text"
        if (isReasoning != thinking) flush()
        isReasoning = thinking
        buffer.append(text)
    }
    flush()
}

/** Use one representation per frame. Never render the accumulated replay payload as a delta. */
internal fun parseChatCompletionsContent(
    message: JsonObject,
    metadata: JsonObject?,
    detailsByIndex: Map<Int, JsonObject> = emptyMap(),
): List<UIMessagePart> {
    val parts = parseBlocks(message["content"])
    val explicit = message["reasoning_content"].blockText() ?: message["reasoning"].blockText()
    if (explicit == null && metadata == null && message["reasoning_details"] == null) return parts

    val blocks = parts.filterIsInstance<UIMessagePart.Reasoning>()
    if (blocks.isNotEmpty() && (explicit == null || explicit == blocks.joinToString("") { it.reasoning })) {
        // Attach the replay payload once, even if visible text separates two reasoning blocks.
        blocks.first().metadata = metadata
        return parts
    }

    val text = StringBuilder()
    val summary = StringBuilder()
    if (explicit == null) {
        message["reasoning_details"]?.jsonArrayOrNull?.forEachIndexed { fallbackIndex, element ->
            val detail = element.jsonObjectOrNull ?: return@forEachIndexed
            val index = detail["index"]?.jsonPrimitiveOrNull?.intOrNull ?: fallbackIndex
            val type = detail["type"] ?: detailsByIndex[index]?.get("type")
            when (type.stringValue()) {
                "reasoning.text" -> text.append(detail["text"].stringValue().orEmpty())
                "reasoning.summary" -> summary.append(detail["summary"].stringValue().orEmpty())
            }
        }
    }
    val isSummary = explicit == null && text.isEmpty() && summary.isNotEmpty()
    val reasoning = explicit ?: if (isSummary) summary.toString() else text.toString()
    if (reasoning.isEmpty() && metadata == null) return parts
    return buildList {
        add(UIMessagePart.Reasoning(
            reasoning = reasoning,
            finishedAt = null,
            metadata = metadata,
            reasoningType = if (isSummary) ReasoningType.SUMMARY_TEXT else ReasoningType.REASONING_TEXT,
        ))
        // Distinct typed blocks are part of the answer sequence, even when a relay also sends a native field.
        addAll(parts.filterNot { it is UIMessagePart.Reasoning && it.reasoning == explicit })
    }
}
