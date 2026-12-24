package me.rerere.rikkahub.ui.components.message.tools

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.CalendarAdd01
import me.rerere.rikkahub.data.ai.coreassistant.CoreRepeat
import me.rerere.rikkahub.data.ai.coreassistant.CoreTaskDraft
import me.rerere.rikkahub.data.ai.coreassistant.CoreTaskKind
import me.rerere.rikkahub.data.ai.coreassistant.CoreTaskManager
import me.rerere.rikkahub.data.ai.coreassistant.FollowupArgs
import me.rerere.rikkahub.data.ai.coreassistant.firstTime
import me.rerere.rikkahub.data.ai.coreassistant.nextAfter
import me.rerere.rikkahub.ui.components.context.icon
import me.rerere.rikkahub.ui.components.context.label
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.CardGroupIcon
import org.koin.compose.koinInject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal object CoreFollowupToolUI : ToolUIRenderer {
    override val toolName = "rikka_followup"

    override fun icon(context: ToolUIContext) = HugeIcons.CalendarAdd01

    @Composable
    override fun title(context: ToolUIContext) = when (context.arguments.getStringContent("action")) {
        "list" -> "查看主动任务"
        "create" -> "安排主动联系"
        "pause" -> "暂停主动任务"
        "resume" -> "恢复主动任务"
        "remove" -> "移除主动任务"
        else -> "主动任务"
    }

    override fun hasSummary(context: ToolUIContext) = true

    @Composable
    override fun Summary(context: ToolUIContext) = Details(context, false)

    @Composable
    override fun Preview(context: ToolUIContext, onDismissRequest: () -> Unit) {
        Column(
            Modifier.fillMaxHeight(0.8f).padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(title(context), style = MaterialTheme.typography.headlineSmall)
            Details(context, true)
        }
    }

    @Composable
    private fun Details(context: ToolUIContext, full: Boolean) {
        val args = remember(context.arguments) {
            runCatching { Json.decodeFromJsonElement<FollowupArgs>(context.arguments) }.getOrNull()
        }
        val error = context.content.getStringContent("error")
        if (error != null) Text(error.lineSequence().first().substringAfter("] "), color = MaterialTheme.colorScheme.error)
        if (args == null) {
            Text(if (context.loading) "正在准备任务" else "请检查任务参数")
            return
        }
        when (args.action) {
            "list" -> {
                val rows = (context.content as? JsonObject)?.get("tasks") as? JsonArray ?: return
                Text("共 ${rows.size} 项任务")
                if (full) CardGroup {
                    rows.forEach { row ->
                        item(
                            headlineContent = { Text(row.getStringContent("title").orEmpty()) },
                            supportingContent = {
                                Text(listOfNotNull(
                                    statusLabel(row.getStringContent("status")),
                                    row.getStringContent("next_at")?.replace('T', ' '),
                                    row.getStringContent("id"),
                                ).joinToString("\n"))
                            },
                        )
                    }
                }
            }
            "create" -> {
                val zone = ZoneId.systemDefault()
                val now = if (context.tool.isExecuted) 0L else System.currentTimeMillis()
                val draft = runCatching { args.draft(now, zone) }.getOrElse {
                    Text(it.message.orEmpty(), color = MaterialTheme.colorScheme.error)
                    return
                }
                val time = context.content.getStringContent("next_at")?.let { encoded ->
                    runCatching { localStamp(Instant.parse(encoded).toEpochMilli(), zone) }.getOrDefault(encoded)
                } ?: args.minutes?.let { "确认后 $it 分钟" }
                    ?: localStamp(draft.firstTime(now, zone), zone)
                val target = when {
                    draft.targetId != null -> contactTargetLabel(checkNotNull(draft.targetId), !draft.writeWithCore && draft.kind != CoreTaskKind.Message)
                    args.thread == "here" -> "当前对话的当前分支"
                    else -> "新建独立对话"
                }
                if (!full && context.tool.isExecuted && error == null && context.content.getStringContent("id") != null) {
                    Text(draft.title, style = MaterialTheme.typography.titleSmallEmphasized)
                    Text("已安排 · $time", color = MaterialTheme.colorScheme.primary)
                    Text(target, style = MaterialTheme.typography.bodyMedium)
                } else {
                    TaskCard(draft, time, target, showCost = true)
                }
            }
            else -> {
                if (context.tool.isPending) {
                    val tasks by koinInject<CoreTaskManager>().tasks.collectAsStateWithLifecycle(emptyList())
                    val task = remember(tasks, args.id) {
                        tasks.find { it.id.toString().equals(args.id, ignoreCase = true) }
                    }
                    if (task != null) {
                        val zone = ZoneId.of(task.zone)
                        val now = System.currentTimeMillis()
                        val stamp = if (args.action == "resume" && task.nextAt <= now) {
                            task.draft.nextAfter(now, zone)?.let { localStamp(it, zone) } ?: "恢复后立即执行"
                        } else {
                            localStamp(task.nextAt.takeIf { it > 0 } ?: task.draft.at, zone)
                        }
                        val target = task.draft.targetId?.let {
                            contactTargetLabel(it, !task.draft.writeWithCore && task.draft.kind != CoreTaskKind.Message)
                        } ?: "独立对话"
                        TaskCard(task.draft, stamp, target, showCost = args.action == "resume")
                    }
                }
                Text("任务编号 · " + (args.id ?: "未指定"), style = MaterialTheme.typography.bodySmall)
                if (args.action == "remove") Text("保留已有对话和待处理内容，不会自动答复或批准。")
                if (context.content.getStringContent("ok") == "true") Text("已执行")
            }
        }
    }

    @Composable
    private fun TaskCard(draft: CoreTaskDraft, time: String, target: String, showCost: Boolean) {
        val mode = if (draft.background) "允许后台执行" else "仅前台执行"
        val frequency = if (draft.repeat == CoreRepeat.Interval) "每 ${draft.intervalMinutes} 分钟" else draft.repeat.label
        val kind = if (draft.writeWithCore) "核心助手撰写" + (if (draft.kind == CoreTaskKind.Question) "问题" else "留言") else when (draft.kind) {
            CoreTaskKind.Message -> "发送原文"
            CoreTaskKind.Question -> "主动提问"
            CoreTaskKind.Agent -> "交给模型处理"
        }
        CardGroup {
            item(
                leadingContent = { CardGroupIcon(draft.kind.icon) },
                headlineContent = { Text(draft.title) },
                supportingContent = { Text("$kind · $frequency · $mode\n$time\n$target") },
            )
            item(
                headlineContent = { Text(draft.prompt) },
                supportingContent = {
                    Column {
                        if (draft.writeWithCore) {
                            Text(if (draft.writingTools) "撰写时可使用工具" else "撰写时不使用工具")
                        }
                        if (draft.kind == CoreTaskKind.Question) {
                            Text(
                                when {
                                    draft.options.isNotEmpty() -> "单选 · " + draft.options.joinToString(" / ")
                                    draft.writeWithCore -> "默认自由回答"
                                    else -> "自由回答"
                                },
                            )
                        }
                        if (draft.afterReply.isNotBlank()) Text("答复后 · ${draft.afterReply}")
                        if (showCost) Text(
                            if (draft.writeWithCore) {
                                "每次触发时由核心助手调用模型决定是否联系，自动向指定会话发送正文，可能产生费用。" +
                                    (if (draft.kind == CoreTaskKind.Question) "答复带回核心助手继续处理。" else "")
                            } else when (draft.kind) {
                                CoreTaskKind.Message -> "到时直接发消息，不调用模型。"
                                CoreTaskKind.Question -> "在目标会话收到答复后由该会话的模型继续处理，可能产生费用。"
                                CoreTaskKind.Agent -> "每次触发都在目标会话调用其模型，可能产生费用。"
                            },
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                },
            )
        }
    }

    private fun localStamp(at: Long, zone: ZoneId) =
        Instant.ofEpochMilli(at).atZone(zone).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm VV"))

    private fun statusLabel(status: String?) = when (status) {
        "Scheduled" -> "已安排"
        "Running" -> "执行中"
        "WaitingReply" -> "待回复"
        "WaitingApproval" -> "待确认"
        "Completed" -> "已完成"
        "Paused" -> "已暂停"
        "Failed" -> "执行失败"
        else -> status
    }
}
