package me.rerere.rikkahub.data.ai.coreassistant

import kotlinx.coroutines.flow.first
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.uuid.Uuid

@Serializable
internal data class FollowupArgs(
    val action: String,
    val id: String? = null,
    val title: String? = null,
    val kind: String? = null,
    val prompt: String? = null,
    val at: String? = null,
    @SerialName("in_minutes") val minutes: Int? = null,
    val repeat: String? = null,
    val thread: String? = null,
    @SerialName("conversation_id") val conversationId: String? = null,
    val background: Boolean = false,
    @SerialName("compose") val writeWithCore: Boolean = false,
    @SerialName("writing_tools") val writingTools: Boolean = false,
    @SerialName("interval_minutes") val intervalMinutes: Int? = null,
    val options: List<String>? = null,
    @SerialName("after_reply") val afterReply: String? = null,
) {
    fun draft(now: Long, zone: ZoneId): CoreTaskDraft {
        require(action == "create" && id == null) { "新建时无需提供任务编号" }
        require(thread == null || thread == "new" || thread == "here") { "请选择 new 或 here" }
        require(thread == null || conversationId == null) { "thread 与 conversation_id 不能同时提供" }
        require(if (repeat == "interval") (intervalMinutes ?: 0) >= 1 else intervalMinutes == null) {
            "仅 interval 需要 interval_minutes，最少 1 分钟"
        }
        require((at == null) != (minutes == null)) { "请提供 at 或 in_minutes，二选一" }
        val absolute = at
        val time = if (absolute != null) {
            val local = requireNotNull(runCatching { LocalDateTime.parse(absolute.replace(' ', 'T')) }.getOrNull()) {
                "请指定设备本地日期时间 yyyy-MM-dd HH:mm"
            }
            require(zone.rules.getValidOffsets(local).size == 1) { "请指定明确的本地时间 yyyy-MM-dd HH:mm" }
            local.atZone(zone).toInstant().toEpochMilli()
        } else {
            require(minutes != null && minutes > 0) { "in_minutes 必须是正整数" }
            now + minutes * 60_000L
        }
        require(time > now) { "请指定未来的时间" }
        val type = CoreTaskKind.entries.singleOrNull { it.name.lowercase() == kind }
        require(type != null) { "请指定 message、question 或 agent" }
        require(type == CoreTaskKind.Question || (options.isNullOrEmpty() && afterReply.isNullOrBlank())) {
            "仅 question 支持选项和回复后指令"
        }
        val listed = if (type == CoreTaskKind.Question && !writeWithCore && options.isNullOrEmpty()) {
            listedQuestion(prompt.orEmpty())
        } else {
            null
        }
        return CoreTaskDraft(
            title = title.orEmpty(),
            prompt = listed?.text ?: prompt.orEmpty(),
            kind = type,
            at = time,
            repeat = CoreRepeat.entries.singleOrNull { it.name.lowercase() == (repeat ?: "once") }
                ?: error("未知的重复方式"),
            options = listed?.options ?: options.orEmpty(),
            afterReply = afterReply.orEmpty(),
            targetId = conversationId?.let { Uuid.parse(it) },
            background = background,
            writeWithCore = writeWithCore,
            writingTools = writingTools,
            intervalMinutes = intervalMinutes ?: 30,
        ).normalized()
    }
}

internal fun CoreTask.followupInfo() = buildJsonObject {
    put("id", id.toString())
    put("title", draft.title)
    put("kind", draft.kind.name.lowercase())
    put("repeat", draft.repeat.name.lowercase())
    put("status", status.name)
    put("background", draft.background)
    if (draft.writeWithCore) {
        put("compose", true)
        put("writing_tools", draft.writingTools)
    }
    if (draft.repeat == CoreRepeat.Interval) put("interval_minutes", draft.intervalMinutes)
    draft.targetId?.let { put("conversation_id", it.toString()) }
    if (status == CoreTaskStatus.Scheduled) {
        put(
            "next_at",
            Instant.ofEpochMilli(nextAt).atZone(ZoneId.of(zone)).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        )
    }
}

internal fun followupNeedsApproval(args: JsonObject) = args["action"] != JsonPrimitive("list")

internal fun coreFollowupTool(manager: CoreTaskManager, conversationId: Uuid): Tool = coreTool(
    "rikka_followup",
    "管理未来主动联系。list 只列任务摘要；其余操作需要用户确认。" +
        "create 必填 title、kind、prompt 及 at 或 in_minutes。默认新会话、一次。仅用户明确要求在此对话时用 here。" +
        "消息按原文发送，提问在用户回答后调用模型，agent 到时调用模型，模型可能计费。",
    buildJsonObject {
        put("action", coreField(choices = listOf("list", "create", "pause", "resume", "remove")))
        put("id", coreField("暂停、恢复或移除时填 list 返回的任务 UUID。移除不删除原对话"))
        put("title", coreField("任务名称"))
        put("kind", coreField("原文消息、提问、模型处理", choices = listOf("message", "question", "agent")))
        put("prompt", coreField("要发的原文、问题或交给模型的工作指令"))
        put("at", coreField("设备本地未来日期时间 yyyy-MM-dd HH:mm，与 in_minutes 二选一"))
        put("in_minutes", coreField("确认多少分钟后执行，正整数", "integer"))
        put("repeat", coreField("默认一次，工作日按周一至周五", choices = listOf("once", "daily", "weekdays", "weekly", "interval")))
        put("interval_minutes", coreField("仅 interval 必填，间隔至少 1 分钟", "integer"))
        put("conversation_id", coreField("已有目标会话 UUID，先用 rikka_find 查询。与 thread 互斥。默认执行及回复仅在目标会话中进行"))
        put(
            "compose",
            coreField("仅给指定会话发 message 或 question 可用。用户要动态撰写时为 true，按 prompt 决定是否联系并自动发出正文，回答带回核心助手。每次调用模型", "boolean")
        )
        put("writing_tools", coreField("仅 compose 有效。默认撰写只参考提示词、记忆和任务历史，需要调用工具查询资料时设 true", "boolean"))
        put("background", coreField("默认 false 前台执行，仅明确要求后台时设 true", "boolean"))
        put("thread", coreField("new 独立对话，here 当前对话当前分支", choices = listOf("new", "here")))
        put("options", coreField("仅提问：单选题必须用此数组逐项提供答案，prompt 只写题干或撰写要求。自由回答则省略", "array"))
        put("after_reply", coreField("仅提问：收到答复后交给模型的指令"))
    },
    required = listOf("action"),
    needsApproval = ::followupNeedsApproval,
) { raw ->
    val args = Json.decodeFromJsonElement<FollowupArgs>(raw)
    when (args.action) {
        "list" -> buildJsonObject {
            put("tasks", JsonArray(manager.tasks.first().map { it.followupInfo() }))
        }
        "create" -> {
            val draft = args.draft(System.currentTimeMillis(), ZoneId.systemDefault())
            manager.save(draft, here = conversationId.takeIf { args.thread == "here" }).followupInfo()
        }
        else -> {
            val id = Uuid.parse(requireNotNull(args.id) { "需要任务编号" })
            when (args.action) {
                "pause" -> manager.pause(id)
                "resume" -> manager.resume(id)
                "remove" -> manager.remove(id)
                else -> error("未知的任务操作")
            }
            buildJsonObject {
                put("id", id.toString())
                put("action", args.action)
                put("ok", true)
            }
        }
    }
}
