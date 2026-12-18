package me.rerere.rikkahub.data.tavern

import me.rerere.ai.context.ContextExclusion
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

internal data class TavernToolHistory(
    val messages: List<UIMessage>,
    val exclusions: List<ContextExclusion> = emptyList(),
)

private const val HISTORICAL_TOOL_REASON = "Tavern preset omitted a historical tool turn"

/** Projects the selected request history against the latest real user turn before Context reordering. */
@Suppress("DEPRECATION")
internal fun projectTavernToolHistory(selected: List<UIMessage>, turnHistory: List<UIMessage>): TavernToolHistory {
    val latestUserIndex = turnHistory.indexOfLast { it.role == MessageRole.USER && it.isTavernDepthAnchor() }
    if (latestUserIndex <= 0) return TavernToolHistory(selected)
    val latestUser = turnHistory[latestUserIndex].tavernSource
    val historicalIds = turnHistory.take(latestUserIndex).mapTo(hashSetOf()) { it.id }
    val exclusions = mutableListOf<ContextExclusion>()
    val projected = selected.mapNotNull { message ->
        if (message.id !in historicalIds) return@mapNotNull message
        val id = message.id.toString()
        if (message.role == MessageRole.TOOL) {
            exclusions += ContextExclusion(id, reason = HISTORICAL_TOOL_REASON)
            return@mapNotNull null
        }
        if (message.role != MessageRole.ASSISTANT) return@mapNotNull message
        val toolBoundary = message.parts.indexOfLast { part ->
            part is UIMessagePart.Tool || part is UIMessagePart.ToolCall || part is UIMessagePart.ToolResult
        }
        if (toolBoundary < 0) return@mapNotNull message
        val importedSource = message.tavernSource
        if (latestUser != null && importedSource?.origin == latestUser.origin &&
            !message.contextState.manualToolExecution &&
            message.getTools().any { tool ->
                (tool.metadata?.tavernInt("tavern_result_index") ?: -1) >=
                    latestUser.recordIndex
            }
        ) {
            return@mapNotNull message
        }

        // Rikka stores several provider assistant steps in one message. A step that owns tool calls
        // includes the content before its calls. The tail after the last tool is a plain reply.
        val tail = message.parts.drop(toolBoundary + 1)
        if (tail.isEmpty()) {
            exclusions += ContextExclusion(id, reason = HISTORICAL_TOOL_REASON)
            null
        } else {
            (0..toolBoundary).forEach { partIndex ->
                exclusions += ContextExclusion(id, partIndex, HISTORICAL_TOOL_REASON)
            }
            message.copy(parts = tail)
        }
    }
    return TavernToolHistory(projected, exclusions)
}
