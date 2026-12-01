package me.rerere.ai.provider.providers

import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toolStepIndices

/**
 * 消息 parts 按工具边界分组的结果
 * - Content: 普通内容（Text、Image、Reasoning 等）
 * - Tools: 同一次模型请求中的已执行工具，旧消息使用连续的工具
 */
internal sealed class PartGroup {
    data class Content(val parts: List<UIMessagePart>) : PartGroup()
    data class Tools(val tools: List<UIMessagePart.Tool>) : PartGroup()
}

/**
 * 将消息 parts 按工具边界分组
 *
 * 例如 [Text1, Tool1, Tool2, Text2, Tool3] 会分组为:
 * - Content([Text1])
 * - Tools([Tool1, Tool2])
 * - Content([Text2])
 * - Tools([Tool3])
 *
 * 这样可以确保 tool_use/functionCall 后面紧跟 tool_result/functionResponse
 */
internal fun groupPartsByToolBoundary(parts: List<UIMessagePart>): List<PartGroup> {
    val groups = mutableListOf<PartGroup>()
    val currentContent = mutableListOf<UIMessagePart>()
    val currentTools = mutableListOf<UIMessagePart.Tool>()

    fun flushContent() {
        if (currentContent.isNotEmpty()) {
            groups.add(PartGroup.Content(currentContent.toList()))
            currentContent.clear()
        }
    }

    fun flushTools() {
        if (currentTools.isNotEmpty()) {
            groups.add(PartGroup.Tools(currentTools.toList()))
            currentTools.clear()
        }
    }

    var index = 0
    while (index < parts.size) {
        val part = parts[index]
        if (part is UIMessagePart.Tool && part.isExecuted) {
            if (part.toolBatchId == null) {
                flushContent()
                currentTools.add(part)
            } else {
                flushTools()
                val end = parts.toolStepIndices(index).last()
                for (i in index..end) {
                    val member = parts[i]
                    if (member is UIMessagePart.Tool && member.isExecuted) {
                        currentTools.add(member)
                    } else {
                        currentContent.add(member)
                    }
                }
                // Interleaved response content belongs to the same assistant step.
                flushContent()
                flushTools()
                index = end
            }
        } else {
            flushTools()
            currentContent.add(part)
        }
        index++
    }

    flushContent()
    flushTools()
    return groups
}
