package me.rerere.rikkahub.data.ai.coreassistant

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

private const val PLAN_TOOL = "rikka_plan"

@Serializable
internal data class CorePlanStep(val title: String, val prompt: String)

@Serializable
internal data class CorePlan(val steps: List<CorePlanStep>, val current: Int) {
    val completed: Boolean get() = current == 0

    init {
        require(steps.size in 1..12 && current in 0..steps.size)
        require(steps.all {
            it.title.isNotBlank() && it.title.length <= 80 && it.prompt.isNotBlank() &&
                it.prompt.length <= 500
        })
    }
}

internal fun corePlanTool(): Tool = coreTool(
    PLAN_TOOL,
    "公开本轮多步工作计划，不写私密推理。首次和每次调整都重发完整 steps 和 current。" +
        "根据工具结果或 ask_user 回复重排、推进，全部完成填 0。可直接用其他工具或答复。" +
        "仅记录计划，不执行步骤、不改变权限和永久设置。",
    buildJsonObject {
        put("steps", buildJsonObject {
            put("type", "array")
            put("description", "每次按执行顺序重发全部步骤（1 到 12 步），含已完成步骤")
            put("items", buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    put("title", coreField("公开步骤标题，1 到 80 字"))
                    put("prompt", coreField("本步要做什么、如何验证，1 到 500 字，可随观察更新"))
                })
                put("required", buildJsonArray {
                    add("title")
                    add("prompt")
                })
                put("additionalProperties", false)
            })
        })
        put("current", coreField("当前步骤编号，从 1 开始，之前的已完成。全部完成填 0", "integer"))
    },
    required = listOf("steps", "current"),
) { args ->
    val plan = parsePlan(args)
    if (plan == null) {
        buildJsonObject {
            put("error", "请重发完整 steps（1 到 12 项，非空 title ≤80 字、prompt ≤500 字）及 current（1 到步骤数，全完成为 0）")
        }
    } else {
        plan.receipt()
    }
}

private fun parsePlan(args: JsonObject): CorePlan? =
    runCatching { Json.decodeFromJsonElement<CorePlan>(args) }.getOrNull()

private fun CorePlan.receipt(guidance: String? = null) = buildJsonObject {
    put("current", current)
    put("completed", completed)
    if (!completed) put("step", Json.encodeToJsonElement(steps[current - 1]))
    if (guidance != null) put("guidance", guidance)
}

// AgentLoop appends tool batches (including resumed approvals) to one assistant message.
internal fun corePlanCandidates(message: UIMessage): Sequence<IndexedValue<UIMessagePart.Tool>> = sequence {
    if (message.role != MessageRole.ASSISTANT || message.contextState.excluded || message.isSynthetic) return@sequence
    for (index in message.parts.indices.reversed()) {
        val part = message.parts[index]
        if (part is UIMessagePart.Notice) break
        if (index in message.contextState.excludedParts || part !is UIMessagePart.Tool ||
            part.toolName != PLAN_TOOL) {
            continue
        }
        if (part.approvalState != ToolApprovalState.Auto && part.approvalState != ToolApprovalState.Approved) continue
        if (part.output.singleOrNull() is UIMessagePart.Text) yield(IndexedValue(index, part))
    }
}

internal fun Sequence<IndexedValue<UIMessagePart.Tool>>.verifiedCorePlans(): Sequence<Pair<Int, CorePlan>> =
    mapNotNull { (index, part) ->
        val result = (part.output.singleOrNull() as? UIMessagePart.Text)?.text ?: return@mapNotNull null
        val plan = parsePlan(part.inputAsJson() as? JsonObject ?: return@mapNotNull null) ?: return@mapNotNull null
        if (result == plan.receipt().toString()) index to plan else null
    }

internal fun corePlanUpdates(message: UIMessage) = corePlanCandidates(message).verifiedCorePlans()

internal fun currentCorePlan(message: UIMessage): CorePlan? = corePlanUpdates(message).firstOrNull()?.second

// Keep the guidance in the active tool's own result. A trailing assistant text part
// becomes a prefilled answer on some endpoints, which can end the turn before ask_user.
internal data class CorePlanPrompt(val source: UIMessagePart.Tool, val receipt: String) {
    fun applyTo(message: UIMessage): UIMessage = message.copy(parts = message.parts.map { part ->
        if (part == source) source.copy(output = listOf(UIMessagePart.Text(receipt))) else part
    })
}

internal fun corePlanPrompt(messages: List<UIMessage>): CorePlanPrompt? {
    val message = messages.lastOrNull() ?: return null
    val (index, plan) = corePlanUpdates(message).firstOrNull() ?: return null
    if (plan.completed) return null
    val observed = (index + 1 until message.parts.size).any { i ->
        val part = message.parts[i]
        i !in message.contextState.excludedParts && part is UIMessagePart.Tool && part.isExecuted
    }
    val guidance = buildString {
        append("助手本轮公开计划，第 ${plan.current}/${plan.steps.size} 步。以用户要求为准，不新增权限。")
        if (observed) append("已有新的工具反馈或用户答复，先核对结果，避免重复操作。")
        append("现在执行本步。需要在本会话选择时，单独调用带 options 的 ask_user 等用户作答。用 rikka_plan 重发完整计划以调整或推进，完成时 current=0。")
    }
    return CorePlanPrompt(message.parts[index] as UIMessagePart.Tool, plan.receipt(guidance).toString())
}
