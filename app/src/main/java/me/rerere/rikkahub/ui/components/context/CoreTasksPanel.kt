package me.rerere.rikkahub.ui.components.context

import android.Manifest
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import me.rerere.rikkahub.ui.context.LocalSettings
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.*
import me.rerere.rikkahub.data.ai.coreassistant.CoreRepeat
import me.rerere.rikkahub.data.ai.coreassistant.CoreTask
import me.rerere.rikkahub.data.ai.coreassistant.CoreTaskDraft
import me.rerere.rikkahub.data.ai.coreassistant.CoreTaskManager
import me.rerere.rikkahub.data.ai.coreassistant.CoreTaskStatus
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.CardGroupIcon
import me.rerere.rikkahub.ui.components.ui.permission.PermissionStatus
import me.rerere.rikkahub.ui.components.ui.permission.rememberNotificationPermissionState
import org.koin.compose.koinInject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.uuid.Uuid

private val CoreTaskStatus.waiting get() = this == CoreTaskStatus.WaitingReply || this == CoreTaskStatus.WaitingApproval
private val CoreTaskStatus.editable get() = !waiting && this != CoreTaskStatus.Running

private val CoreTaskStatus.label
    get() = when (this) {
        CoreTaskStatus.Scheduled -> "已安排"
        CoreTaskStatus.Running -> "执行中"
        CoreTaskStatus.WaitingReply -> "待回复"
        CoreTaskStatus.WaitingApproval -> "待确认"
        CoreTaskStatus.Completed -> "已完成"
        CoreTaskStatus.Paused -> "已暂停"
        CoreTaskStatus.Failed -> "执行失败"
    }

@Composable
internal fun CorePendingBadge() {
    if (!LocalSettings.current.coreAssistant.enabled) return
    val tasks by koinInject<CoreTaskManager>().tasks.collectAsStateWithLifecycle(emptyList())
    val count = remember(tasks) { tasks.count { it.waiting } }
    if (count > 0) {
        Badge(modifier = Modifier.semantics { contentDescription = "$count 项等待回复或确认" }) {
            Text(if (count > 99) "99+" else count.toString())
        }
    }
}

@Composable
internal fun coreTasksSummary(): String {
    val tasks by koinInject<CoreTaskManager>().tasks.collectAsStateWithLifecycle(emptyList())
    val counts = remember(tasks) { tasks.groupingBy { it.status }.eachCount() }
    return listOf(
        CoreTaskStatus.WaitingReply, CoreTaskStatus.WaitingApproval, CoreTaskStatus.Running,
        CoreTaskStatus.Failed, CoreTaskStatus.Scheduled,
    ).mapNotNull { status -> counts[status]?.let { "$it 项${status.label}" } }
        .take(2).joinToString(" · ").ifEmpty {
            if (tasks.isEmpty()) "安排提醒、提问或定时处理工作" else "查看全部 ${tasks.size} 项任务"
        }
}

private data class TaskEdit(val draft: CoreTaskDraft, val id: Uuid? = null)

@Composable
internal fun ColumnScope.CoreTasksPanel(
    onBack: () -> Unit,
    onOpen: (Uuid) -> Unit,
    initialDraft: CoreTaskDraft? = null,
) {
    val manager = koinInject<CoreTaskManager>()
    val tasks by manager.tasks.collectAsStateWithLifecycle(emptyList())
    val scope = rememberCoroutineScope()
    val list = rememberLazyListState()
    var edit by remember { mutableStateOf(initialDraft?.let { TaskEdit(it) }) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val permission = rememberNotificationPermissionState()
    fun notificationsEnabled() = NotificationManagerCompat.from(context).areNotificationsEnabled()
    var notifications by remember { mutableStateOf(notificationsEnabled()) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { notifications = notificationsEnabled() }

    fun perform(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                action()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                error = failure.message ?: "操作失败，请稍后重试"
            } finally {
                busy = false
            }
        }
    }

    fun start(draft: CoreTaskDraft, id: Uuid? = null) {
        error = null
        edit = TaskEdit(draft, id)
    }

    val editing = edit
    if (editing != null) {
        fun close() {
            if (!busy) {
                edit = null
                error = null
            }
        }
        BackHandler { close() }
        CoreTaskEditor(editing.draft, editing.id != null, busy, error, ::close) { draft ->
            perform {
                manager.save(draft, editing.id)
                edit = null
                if ((draft.background || draft.at > System.currentTimeMillis() || draft.repeat != CoreRepeat.Once) &&
                    Build.VERSION.SDK_INT >= 33 && permission != null &&
                    permission.permissionStates[Manifest.permission.POST_NOTIFICATIONS] == PermissionStatus.NotRequested
                ) {
                    permission.requestPermissions()
                }
                if (editing.id == null) list.scrollToItem(0)
            }
        }
        return
    }
    Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack) { Icon(HugeIcons.ArrowLeft01, "返回") }
        Text("主动任务", Modifier.weight(1f), style = MaterialTheme.typography.titleLargeEmphasized)
        FilledTonalButton(onClick = { start(CoreTaskDraft("", "")) }, enabled = !busy) {
            Icon(HugeIcons.Add01, null, Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text("新建任务")
        }
    }
    error?.let { Text(it, Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.error) }
    val sorted = remember(tasks) {
        tasks.sortedWith(
            compareBy<CoreTask> {
                when (it.status) {
                    CoreTaskStatus.WaitingReply, CoreTaskStatus.WaitingApproval -> 0
                    CoreTaskStatus.Running -> 1
                    CoreTaskStatus.Failed -> 2
                    CoreTaskStatus.Scheduled -> 3
                    else -> 4
                }
            }.thenBy { if (it.status == CoreTaskStatus.Scheduled) it.nextAt else -(it.lastAt ?: it.draft.at) }
        )
    }
    LazyColumn(
        Modifier.weight(1f).fillMaxWidth(),
        state = list,
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (sorted.isEmpty()) item {
            Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.secondaryContainer) {
                Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(HugeIcons.CalendarAdd01, null, Modifier.size(28.dp))
                    Text("还没有主动任务", style = MaterialTheme.typography.titleMediumEmphasized)
                    Text("选个示例改一改，发往已有会话或使用独立对话。保存后才会安排。", style = MaterialTheme.typography.bodyMedium)
                }
            }
            TaskExamples { start(it) }
        }
        items(sorted, key = { it.id.toString() }) { task ->
            TaskRow(
                task = task,
                onOpen = onOpen,
                onEdit = { start(task.draft.copy(at = task.nextAt.takeIf { it > 0 } ?: task.draft.at), task.id) },
                onPause = { perform { manager.pause(task.id) } },
                onResume = { perform { manager.resume(task.id) } },
                onRun = { perform { manager.runNow(task.id) } },
                onRemove = { perform { manager.remove(task.id) } },
            )
        }
        if (!notifications) item {
            CardGroup {
                item(
                    onClick = {
                        context.startActivity(
                            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                        )
                    },
                    leadingContent = { CardGroupIcon(HugeIcons.Notification01) },
                    headlineContent = { Text("系统通知设置") },
                    supportingContent = { Text("通知未开启，任务仍可保存。请在这里查看进展。") },
                    trailingContent = { Icon(HugeIcons.ArrowRight01, null) },
                )
            }
        }
        item {
            Text(
                "Android 可能延迟执行。处理工作或收到答复后调用模型可能产生费用。",
                Modifier.padding(horizontal = 4.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

private val taskTime = DateTimeFormatter.ofPattern("M月d日 E HH:mm")

@Composable
private fun TaskRow(
    task: CoreTask,
    onOpen: (Uuid) -> Unit,
    onEdit: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onRun: () -> Unit,
    onRemove: () -> Unit,
) {
    val status = task.status
    var menu by remember(status) { mutableStateOf(false) }
    var remove by remember(status) { mutableStateOf(false) }
    var run by remember(status) { mutableStateOf(false) }
    // A pending reply can belong to the returning side of a handoff.
    val chat = if (status.waiting) task.conversationId else task.draft.targetId ?: task.conversationId
    val open: (() -> Unit)? = when {
        chat != null -> ({ onOpen(chat) })
        status.editable -> onEdit
        else -> null
    }
    val color = MaterialTheme.colorScheme
    val background = if (status.waiting) color.surfaceContainerHighest else color.surfaceContainerHigh
    val labelColor = when {
        status == CoreTaskStatus.Failed -> color.error
        else -> color.primary
    }
    Surface(shape = MaterialTheme.shapes.large, color = background) {
        Column {
            ListItem(
                modifier = if (open == null) Modifier else Modifier.clickable(
                    onClickLabel = if (chat != null) "打开任务对话" else "编辑任务",
                    onClick = open,
                ),
                colors = ListItemDefaults.colors(containerColor = background),
                leadingContent = {
                    CardGroupIcon(
                        task.draft.kind.icon,
                        containerColor = if (status.waiting) color.primary else color.secondaryContainer,
                        contentColor = if (status.waiting) color.onPrimary else color.onSecondaryContainer,
                    )
                },
                overlineContent = {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(status.label, color = labelColor, style = MaterialTheme.typography.labelLarge)
                        if (task.draft.writeWithCore) Text("核心助手撰写", style = MaterialTheme.typography.labelMedium)
                        if (task.draft.background) Text("后台", style = MaterialTheme.typography.labelMedium)
                    }
                },
                headlineContent = { Text(task.draft.title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMediumEmphasized) },
                supportingContent = {
                    Column {
                        Text(
                            task.draft.destination,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            color = labelColor,
                        )
                        val at = if (status == CoreTaskStatus.Scheduled) task.nextAt else task.lastAt
                        Text(
                            listOfNotNull(
                                if (task.draft.repeat == CoreRepeat.Interval) "每 ${task.draft.intervalMinutes} 分钟" else task.draft.repeat.label,
                                at?.let { taskTime.format(Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault())) }
                            ).joinToString(" · ")
                        )
                        if (!status.waiting && task.detail.isNotBlank() && task.detail != status.label) {
                            Text(task.detail, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        }
                    }
                },
                trailingContent = {
                    Box {
                        if (status == CoreTaskStatus.Running) {
                            CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                        } else {
                            IconButton(onClick = { menu = true }) { Icon(HugeIcons.MoreVertical, "任务操作") }
                        }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            if (task.draft.writeWithCore) {
                                (task.origin?.id ?: task.conversationId)?.let { writer ->
                                    DropdownMenuItem(text = { Text("查看撰写对话") }, onClick = { menu = false; onOpen(writer) })
                                }
                            }
                            if (status.editable) {
                                DropdownMenuItem(text = { Text("编辑任务") }, onClick = { menu = false; onEdit() })
                                DropdownMenuItem(
                                    text = { Text(if (status == CoreTaskStatus.Failed) "重新发起" else "立即执行") },
                                    onClick = { menu = false; run = true },
                                )
                            }
                            if (status == CoreTaskStatus.Scheduled) {
                                DropdownMenuItem(text = { Text("暂停任务") }, onClick = { menu = false; onPause() })
                            }
                            if (status == CoreTaskStatus.Paused) {
                                DropdownMenuItem(text = { Text("恢复任务") }, onClick = { menu = false; onResume() })
                            }
                            DropdownMenuItem(text = { Text("移除任务", color = color.error) }, onClick = { menu = false; remove = true })
                        }
                    }
                },
            )
            if (chat != null && status.waiting) {
                Button(onClick = { onOpen(chat) }, modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp).fillMaxWidth()) {
                    Text(if (status == CoreTaskStatus.WaitingReply) "去回复" else "去确认")
                }
            }
        }
    }
    if (remove || run) {
        val action = if (remove) "移除任务" else if (status == CoreTaskStatus.Failed) "重新发起" else "立即执行"
        AlertDialog(
            onDismissRequest = { remove = false; run = false },
            title = { Text(action) },
            text = {
                Text(
                    when {
                        remove && status.waiting -> "移除「${task.draft.title}」后，原对话和待处理的内容会保留，不会自动回复或批准。"
                        remove -> "移除「${task.draft.title}」？已有对话会保留。"
                        else -> "立即为「${task.draft.title}」发起新的一轮？此前的操作会保留，调用模型可能产生费用。"
                    }
                )
            },
            confirmButton = { TextButton(onClick = { if (remove) onRemove() else onRun(); remove = false; run = false }) { Text(action) } },
            dismissButton = { TextButton(onClick = { remove = false; run = false }) { Text("取消") } },
        )
    }
}
