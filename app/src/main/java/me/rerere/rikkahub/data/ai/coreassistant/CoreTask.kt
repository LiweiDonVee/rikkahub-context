package me.rerere.rikkahub.data.ai.coreassistant

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.local.ASK_USER_TOOL_NAME
import me.rerere.rikkahub.data.model.Conversation
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.uuid.Uuid

@Serializable
internal enum class CoreTaskKind { Agent, Question, Message }

@Serializable
internal enum class CoreRepeat { Once, Daily, Weekdays, Weekly, Interval }

@Serializable
internal enum class CoreTaskStatus { Scheduled, Running, WaitingReply, WaitingApproval, Completed, Paused, Failed }

@Serializable
internal data class CoreTaskDraft(
    val title: String,
    val prompt: String,
    val kind: CoreTaskKind = CoreTaskKind.Agent,
    val at: Long = System.currentTimeMillis(),
    val repeat: CoreRepeat = CoreRepeat.Once,
    val options: List<String> = emptyList(),
    val afterReply: String = "",
    val targetId: Uuid? = null,
    val targetLabel: String = "",
    val background: Boolean = false,
    val intervalMinutes: Int = 30,
    val writeWithCore: Boolean = false,
    val writingTools: Boolean = false,
) {
    fun normalized(): CoreTaskDraft {
        require(title.isNotBlank() && prompt.isNotBlank()) { "请填写任务名称和内容" }
        require(at > 0) { "请指定开始时间" }
        require(repeat != CoreRepeat.Interval || intervalMinutes > 0) { "心跳间隔至少为 1 分钟" }
        require(!writeWithCore || (targetId != null && kind != CoreTaskKind.Agent)) {
            "按提示词撰写仅适用于发给指定会话的消息或提问"
        }
        val question = kind == CoreTaskKind.Question
        return copy(
            title = title.trim(),
            writingTools = writeWithCore && writingTools,
            options = if (question) options.map { it.trim() }.filter { it.isNotEmpty() }.distinct() else emptyList(),
            afterReply = if (question) afterReply.trim() else "",
        )
    }
}

@Serializable
internal data class CorePeer(val id: Uuid, val title: String, val assistantId: Uuid, val branchId: String?) {
    fun matches(other: CorePeer?) = other != null && id == other.id &&
        assistantId == other.assistantId && branchId == other.branchId
}

// Kept only while an asynchronous reply is still in transit.
@Serializable
internal data class CoreReturn(val from: CorePeer, val body: String, val display: String = "")

@Serializable
internal data class CoreTask(
    val id: Uuid = Uuid.random(),
    val draft: CoreTaskDraft,
    val status: CoreTaskStatus = CoreTaskStatus.Scheduled,
    val conversationId: Uuid? = null,
    val dedicatedId: Uuid = id,
    val nextAt: Long = draft.at,
    val detail: String = "",
    val lastAt: Long? = null,
    // A writing attempt (including a silent one) is not a delivery.
    val lastSentAt: Long? = null,
    val branchId: String? = null,
    val recipient: Uuid = CORE_ASSISTANT_ID,
    val origin: CorePeer? = null,
    val relay: CoreReturn? = null,
    // A writing task uses its own core conversation, then sends one public result to a fixed destination.
    val destination: CorePeer? = null,
    val outbound: String? = null,
    val occurrence: Uuid = Uuid.random(),
    val pending: Set<String> = emptySet(),
    val owner: Uuid? = null,
    val zone: String = ZoneId.systemDefault().id,
) {
    val waiting get() = status == CoreTaskStatus.WaitingReply || status == CoreTaskStatus.WaitingApproval
    val chatId get() = conversationId ?: dedicatedId
    val writing get() = draft.writeWithCore && origin == null && relay == null
    val kind get() = if (writing || relay != null) CoreTaskKind.Agent else draft.kind
    val publicText get() = if (draft.writeWithCore) checkNotNull(outbound) else draft.prompt
    val workName get() = "core-contact/$id/$occurrence"
    fun scheduled(at: Long, note: String = "") = copy(
        nextAt = at, occurrence = Uuid.random(), status = CoreTaskStatus.Scheduled, pending = emptySet(), detail = note,
    )
}

// Anchor to the selected local clock, even when a job runs late or a day has 23 or 25 hours.
internal fun CoreTaskDraft.nextAfter(now: Long, zone: ZoneId): Long? {
    if (repeat == CoreRepeat.Once) return null
    if (repeat == CoreRepeat.Interval) {
        require(intervalMinutes > 0)
        val period = intervalMinutes * 60_000L
        return if (at > now) at else at + ((now - at) / period + 1) * period
    }
    val start = Instant.ofEpochMilli(at).atZone(zone)
    fun eligible(day: LocalDate) = when (repeat) {
        CoreRepeat.Weekdays -> day.dayOfWeek !in setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)
        CoreRepeat.Weekly -> day.dayOfWeek == start.dayOfWeek
        else -> true
    }
    var date = maxOf(start.toLocalDate(), Instant.ofEpochMilli(now).atZone(zone).toLocalDate())
    while (true) {
        if (eligible(date)) {
            val next = date.atTime(start.toLocalTime()).atZone(zone).toInstant().toEpochMilli()
            if (next > now) return next
        }
        date = date.plusDays(1)
    }
}

internal fun CoreTaskDraft.firstTime(now: Long, zone: ZoneId): Long {
    if (repeat == CoreRepeat.Once || repeat == CoreRepeat.Interval) return maxOf(now, at)
    // A tap on "now" can be a few milliseconds behind the clock by the time it reaches storage.
    return maxOf(now, checkNotNull(nextAfter(now - 60_000L, zone)))
}

internal const val CORE_QUIET = "本次无需打扰"
internal const val CORE_DELEGATION_PREFIX = "来自核心助手的委托，请在本会话中处理并直接回答。回答将交给发起方。\n"

internal val UIMessagePart.Tool.isContactQuestion: Boolean
    get() = toolName == ASK_USER_TOOL_NAME && metadata?.containsKey("core_task") == true &&
        metadata?.containsKey("core_occurrence") == true

// Preserve the literal message in storage. Text-only transports drop part metadata, so carry
// the same sender label as the conversation UI when this note later becomes model context.
internal fun UIMessage.withCoreNoteLabel(): UIMessage {
    if (role != MessageRole.ASSISTANT) return this
    val first = parts.firstOrNull() as? UIMessagePart.Text ?: return this
    val metadata = first.metadata ?: return this
    if (metadata["core_contact_kind"] != JsonPrimitive("message") || "core_task" !in metadata) return this
    return copy(parts = listOf(first.copy(text = "【来自核心助手的留言】\n" + first.text)) + parts.drop(1))
}

internal data class ListedQuestion(val text: String, val options: List<String>)

// Only read an explicit menu at the end of a model-generated question. Directly
// supplied options, a user's hand-written question and plain messages take precedence.
private val menuHeading = Regex("""(?im)^[ \t]*(?:选项|options)[ \t]*[:：]""")

internal fun listedQuestion(text: String): ListedQuestion? {
    val heading = menuHeading.findAll(text).lastOrNull() ?: return null
    val question = text.substring(0, heading.range.first).trimEnd()
    if (question.isBlank()) return null
    val menu = text.substring(heading.range.last + 1).trim()
    val choices = if (menu.startsWith("[")) {
        val values = runCatching { Json.decodeFromString<List<String>>(menu) }.getOrNull() ?: return null
        values.map { it.trim() }
    } else {
        menu.lines().map { line ->
            val item = line.trim()
            if (item.length < 3 || item[0] !in "-*•" || !item[1].isWhitespace()) return null
            item.drop(2).trimStart()
        }
    }
    if (choices.size < 2 || choices.any { it.isBlank() } || choices.distinct().size != choices.size) return null
    return ListedQuestion(question, choices)
}

internal fun CoreTask.delivery(now: Long): List<UIMessage> {
    val clock = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm E").withZone(ZoneId.of(zone))
    val stamp = clock.format(Instant.ofEpochMilli(now))
    val tag = buildJsonObject {
        put("core_task", id.toString())
        put("core_occurrence", occurrence.toString())
        if (!writing && (draft.targetId != null || relay != null)) {
            put("core_contact_kind", if (relay != null) "return" else draft.kind.name.lowercase())
            val from = relay?.from ?: origin
            if (from != null) {
                put("core_origin_id", from.id.toString())
                put("core_origin_title", from.title)
            }
            if (!draft.writeWithCore) put("core_task_title", draft.title)
            else if (relay != null) put("core_task_title", publicText)
            if (relay != null) put("core_return_display", relay.display)
        }
    }
    val label = if (draft.writeWithCore && !writing && relay == null) "核心助手来信" else draft.title
    val title = if (writing) "按提示词撰写 · " + draft.targetLabel else "主动任务 · " + label
    fun notice(text: String) = UIMessage(
        id = occurrence, role = MessageRole.USER, parts = listOf(UIMessagePart.Notice(title, text, tag)),
    )
    relay?.let { return listOf(notice(it.body)) }
    if (writing) return listOf(notice(buildString {
        val question = draft.kind == CoreTaskKind.Question
        appendLine("按用户的要求为「" + draft.targetLabel + "」主动撰写" + if (question) "一个问题。" else "一条留言。")
        appendLine("用户的要求：")
        appendLine(draft.prompt)
        appendLine()
        appendLine("现在是 $stamp。请以本任务真实的送达记录判断是否已经联系。")
        if (lastSentAt == null) {
            appendLine("送达记录为空。此前没有向对方发过消息，用户的要求不算已发出的提醒。")
        } else {
            appendLine("上一条已成功送达，时间为 " + clock.format(Instant.ofEpochMilli(lastSentAt)) + "。")
        }
        if (question && draft.options.isNotEmpty()) appendLine("系统已附上以下可选答案，无需重复列出：" + draft.options.joinToString("、"))
        appendLine("满足联系条件时，请直接写给对方，只输出正文。应用负责自动送达，不要再调用发送、提问或定时工具。")
        append("只有确认不符合联系条件时，才单独回复「$CORE_QUIET」。")
    }))
    if (draft.kind == CoreTaskKind.Agent && draft.targetId != null) {
        return listOf(notice(if (origin != null) CORE_DELEGATION_PREFIX + draft.prompt else draft.prompt))
    }
    return when (draft.kind) {
        CoreTaskKind.Agent -> listOf(notice(buildString {
            appendLine("这是用户已安排的主动任务「" + draft.title + "」。本次触发时间 " + stamp + "。")
            appendLine("现在直接处理目标，根据实际结果主动发消息。复杂任务用 rikka_plan 安排可见步骤，需要用户作答时调用 ask_user 并等待。")
            appendLine("本次已到执行时间，无需重复创建同一任务。")
            append(draft.prompt)
        }))
        CoreTaskKind.Message -> listOf(
            UIMessage(id = occurrence, role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(publicText, metadata = tag))),
        )
        CoreTaskKind.Question -> {
            val listed = if (draft.writeWithCore && draft.options.isEmpty()) listedQuestion(publicText) else null
            val options = listed?.options ?: draft.options
            val question = buildJsonObject {
                put("id", "reply")
                put("question", listed?.text ?: publicText)
                put("selection_type", if (options.isEmpty()) "text" else "single")
                if (options.isNotEmpty()) put("options", buildJsonArray { options.forEach { add(it) } })
            }
            val call = UIMessagePart.Tool(
                toolCallId = "call_" + occurrence.toString().replace("-", ""),
                toolName = ASK_USER_TOOL_NAME,
                input = buildJsonObject { put("questions", buildJsonArray { add(question) }) }.toString(),
                approvalState = ToolApprovalState.Pending,
                metadata = tag,
            )
            listOf(
                notice(buildString {
                    append("来自核心助手的提问「" + label + "」，触发时间 " + stamp + "。")
                    if (origin != null) {
                        append("答复由来源会话的核心助手处理，本会话不必再作答。")
                    } else {
                        append("根据实际答复继续处理，避免重复提问。")
                        if (draft.afterReply.isNotBlank()) appendLine().append(draft.afterReply)
                    }
                }),
                UIMessage(role = MessageRole.ASSISTANT, parts = listOf(call)),
            )
        }
    }
}

internal fun Conversation.completeContactReply(calls: Set<String>): Conversation {
    val node = messageNodes.lastOrNull { item -> item.currentMessage.getTools().any { it.toolCallId in calls && !it.isExecuted } }
        ?: return this
    val reply = node.currentMessage
    return upsertMessage(node.id, reply.copy(parts = reply.parts.map { part ->
        if (part !is UIMessagePart.Tool || part.toolCallId !in calls || part.isExecuted) return@map part
        val value = (part.approvalState as? ToolApprovalState.Answered)?.answer ?: "用户跳过了这次提问"
        part.copy(output = listOf(UIMessagePart.Text(value)))
    }))
}
