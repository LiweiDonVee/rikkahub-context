package me.rerere.rikkahub.data.model

import kotlinx.serialization.json.JsonElement
import me.rerere.ai.context.ContextMessageState
import me.rerere.ai.context.ContextSource
import me.rerere.ai.context.contextText
import me.rerere.ai.context.withUserReasoning
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.local.ASK_USER_TOOL_NAME
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.uuid.Uuid

internal data class ContextCopyContent(val messages: List<UIMessage>, val omittedToolItems: Int) {
    // Reserve the destination IDs once. Preview only reads the original attachments.
    val preparedMessages by lazy { messages.map { it.prepareForContextTransfer() } }

    fun materialize(copyFile: (String) -> String) = preparedMessages.map { message ->
        message.copy(parts = message.parts.map { it.mapLocalFileUrls(copyFile) })
    }
}

/** Project the selected history once for both the preview and the eventual write. */
@Suppress("DEPRECATION")
internal fun Conversation.prepareContextCopy(selectedIds: Set<Uuid>, mode: String): ContextCopyContent {
    require(mode in setOf("original", "text", "merged"))
    val timeline = currentMessages
    val selected = timeline.filter { it.id in selectedIds }
    require(selected.isNotEmpty() && selected.size == selectedIds.size) { "选中的来源消息已变化" }
    var omitted = selected.filter { it.role == MessageRole.TOOL }.sumOf { it.parts.size.coerceAtLeast(1) }
    val copies = timeline.mapIndexedNotNull { index, message ->
        if (message.id !in selectedIds || message.role == MessageRole.TOOL) return@mapIndexedNotNull null
        val sources = linkedSetOf(message.id)
        val legacyResults = buildList {
            message.parts.filterIsInstance<UIMessagePart.ToolResult>().forEach { add(message.id to it) }
            if (message.role == MessageRole.ASSISTANT) {
                var following = index + 1
                while (timeline.getOrNull(following)?.role == MessageRole.TOOL) {
                    val result = timeline[following++]
                    if (result.id in selectedIds) {
                        result.parts.filterIsInstance<UIMessagePart.ToolResult>().forEach { add(result.id to it) }
                    }
                }
            }
        }.groupBy { (_, result) -> result.toolCallId to result.toolName }
        val uncompletedCalls = message.parts.mapNotNull {
            when (it) {
                is UIMessagePart.ToolCall -> it.toolCallId to it.toolName
                is UIMessagePart.Tool -> if (!it.isExecuted) it.toolCallId to it.toolName else null
                else -> null
            }
        }.groupingBy { it }.eachCount()

        fun resolve(tool: UIMessagePart.Tool): UIMessagePart.Tool? {
            if (tool.isExecuted) return tool
            val key = tool.toolCallId to tool.toolName
            val match = legacyResults[key]?.singleOrNull()
            if (uncompletedCalls[key] != 1 || match == null) {
                omitted++
                return null
            }
            val (resultMessageId, result) = match
            sources.add(resultMessageId)
            omitted-- // Counted with its legacy TOOL message or inline ToolResult.
            return tool.copy(
                output = listOf(
                    UIMessagePart.Text(JsonInstant.encodeToString(JsonElement.serializer(), result.content))
                )
            )
        }

        val parts = message.parts.mapIndexedNotNull { partIndex, part ->
            when (part) {
                is UIMessagePart.Tool -> resolve(part)
                is UIMessagePart.ToolCall -> resolve(UIMessagePart.Tool(
                    part.toolCallId,
                    part.toolName,
                    part.arguments,
                    approvalState = part.approvalState,
                    metadata = part.metadata,
                ))
                is UIMessagePart.ToolResult -> {
                    omitted++
                    null
                }
                is UIMessagePart.ServerTool -> if (part.isFinished) {
                    part
                } else {
                    omitted++
                    null
                }
                is UIMessagePart.Reasoning -> if (partIndex in
                    message.contextState.invalidOpaqueParts) {
                    part.withUserReasoning(part.reasoning)
                } else {
                    part
                }
                else -> part
            }
        }
        if (parts.isEmpty()) return@mapIndexedNotNull null
        val copiedParts = if (mode ==
            "original") {
            parts
        } else {
            listOf(UIMessagePart.Text(parts.joinToString("\n") { it.contextText() }))
        }
        message.copy(
            parts = copiedParts,
            contextState = ContextMessageState(
                excluded = message.tavernSource != null && message.contextState.excluded,
                manualToolExecution = copiedParts.any { it is UIMessagePart.Tool },
                sources = sources.map {
                    ContextSource(
                        id.toString(),
                        it.toString(),
                        description = "Copied ${message.role}"
                    )
                },
            ),
            usage = null,
            lastUsage = null,
            stepCount = null,
            translation = null,
            isContextCheckpoint = false,
        )
    }
    val messages = if (mode == "merged" && copies.isNotEmpty()) {
        listOf(UIMessage.user(copies.joinToString("\n\n") { "[${it.role}]\n${it.toText()}" }).copy(
            contextState = ContextMessageState(
                excluded = copies.any { it.contextState.excluded },
                sources = copies.flatMap { it.contextState.sources },
            ),
        ))
    } else {
        copies
    }
    return ContextCopyContent(messages, omitted)
}

private fun UIMessage.prepareForContextTransfer(): UIMessage =
    copy(
        id = Uuid.random(),
        contextState = contextState.copy(tavernWorldState = null),
        parts = parts.map { part ->
            if (part is UIMessagePart.Tool) {
                val keepAnswer =
                    part.toolName == ASK_USER_TOOL_NAME && part.approvalState is ToolApprovalState.Answered
                part.copy(
                    toolCallId = "ctx_${Uuid.random()}",
                    approvalState = if (keepAnswer) part.approvalState else ToolApprovalState.Pending,
                )
            } else {
                part
            }
        },
    )
