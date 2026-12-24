package me.rerere.rikkahub.data.ai.coreassistant

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.context.isUserAuthored
import me.rerere.ai.context.webSearchFields
import me.rerere.ai.context.withUserReasoning
import me.rerere.ai.context.withWebSearchValues
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.ui.components.context.SearchWebDraft
import me.rerere.rikkahub.ui.components.context.applyTo
import me.rerere.rikkahub.ui.components.context.searchWebDraft
import kotlin.uuid.Uuid

internal enum class CoreAdjustmentKind { Text, Reasoning, ToolInput, ToolResult, Search }

internal data class CoreAdjustmentField(
    val messageId: Uuid,
    val partIndex: Int,
    val kind: CoreAdjustmentKind,
    val subIndex: Int,
    val label: String,
    val text: String,
)

internal fun UIMessage.adjustmentFields(): List<CoreAdjustmentField> = buildList {
    parts.forEachIndexed { index, part ->
        fun field(kind: CoreAdjustmentKind, label: String, value: String, subIndex: Int = 0) {
            add(CoreAdjustmentField(id, index, kind, subIndex, "片段 ${index + 1} · $label", value))
        }
        when (part) {
            is UIMessagePart.Text -> field(CoreAdjustmentKind.Text, "正文", part.text)
            is UIMessagePart.Reasoning -> if (part.reasoning.isNotBlank() || part.isUserAuthored) {
                field(CoreAdjustmentKind.Reasoning, "思考", part.reasoning)
            }
            is UIMessagePart.Tool -> if (part.isExecuted) {
                val search = part.searchWebDraft()
                if (search != null && search.hasResult) {
                    search.mapFields { n, label, value ->
                        field(CoreAdjustmentKind.Search, "网页搜索 · $label", value, n)
                        value
                    }
                } else {
                    field(CoreAdjustmentKind.ToolInput, "工具参数（JSON 对象）", part.input)
                    part.output.forEachIndexed { n, result ->
                        if (result is UIMessagePart.Text) {
                            field(CoreAdjustmentKind.ToolResult, "工具结果 ${n + 1}", result.text, n)
                        }
                    }
                }
            }
            is UIMessagePart.ServerTool -> part.webSearchFields().forEachIndexed { n, item ->
                val group = item.group?.let { "结果 $it · " }.orEmpty()
                field(CoreAdjustmentKind.Search, "网页搜索 · $group${item.label}", item.value, n)
            }
            else -> Unit
        }
    }
}

// Validate against the entire draft before replacing any value. Indices refer to this
// draft, not to the persisted message's original part order.
internal fun UIMessage.adjustedParts(changes: Map<CoreAdjustmentField, String>): List<UIMessagePart> {
    if (changes.isEmpty()) return parts
    require(adjustmentFields().toSet().containsAll(changes.keys)) { "所选字段已变化，请重新选择" }
    val byPart = changes.entries.filter { it.key.text != it.value }.groupBy { it.key.partIndex }
    return parts.mapIndexed { index, part ->
        val edits = byPart[index] ?: return@mapIndexed part
        val values = edits.associate { (key, value) -> (key.kind to key.subIndex) to value }
        when (part) {
            is UIMessagePart.Text -> part.copy(text = edits.single().value)
            is UIMessagePart.Reasoning -> part.withUserReasoning(edits.single().value)
            is UIMessagePart.Tool -> if (edits.first().key.kind == CoreAdjustmentKind.Search) {
                requireNotNull(part.searchWebDraft()).mapFields { n, _, value ->
                    values[CoreAdjustmentKind.Search to n] ?: value
                }.applyTo(part)
            } else {
                val input = values[CoreAdjustmentKind.ToolInput to 0]
                if (input != null) {
                    require(runCatching { Json.parseToJsonElement(input) is JsonObject }.getOrDefault(false)) {
                        "工具参数必须为 JSON 对象"
                    }
                }
                part.copy(
                    input = input ?: part.input,
                    output = part.output.mapIndexed { n, result ->
                        val text = values[CoreAdjustmentKind.ToolResult to n]
                        if (text != null && result is UIMessagePart.Text) result.copy(text = text) else result
                    },
                )
            }
            is UIMessagePart.ServerTool -> part.withWebSearchValues(
                part.webSearchFields().mapIndexed { n, item -> values[CoreAdjustmentKind.Search to n] ?: item.value }
            )
            else -> error("不支持调整此片段")
        }
    }
}

// Keep the same traversal for listing and applying local search fields. Citation IDs,
// image URLs and unknown JSON keys stay in the original search payload.
private fun SearchWebDraft.mapFields(transform: (Int, String, String) -> String): SearchWebDraft {
    var index = 0
    return copy(
        query = transform(index++, "查询词", query),
        answer = transform(index++, "回答", answer),
        items = items.mapIndexed { n, item ->
            val prefix = "结果 ${n + 1} · "
            item.copy(
                title = transform(index++, prefix + "标题", item.title),
                url = transform(index++, prefix + "链接", item.url),
                text = transform(index++, prefix + "内容", item.text),
                publishedDate = transform(index++, prefix + "发布日期", item.publishedDate),
                highlights = item.highlights.mapIndexed { i, text ->
                    transform(index++, prefix + "摘录 ${i + 1}", text)
                },
            )
        },
    )
}
