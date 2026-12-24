package me.rerere.rikkahub.ui.components.context

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.*
import me.rerere.rikkahub.data.ai.coreassistant.CoreRepeat
import me.rerere.rikkahub.data.ai.coreassistant.CoreTaskDraft
import me.rerere.rikkahub.data.ai.coreassistant.CoreTaskKind
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.CardGroupIcon
import me.rerere.rikkahub.ui.components.ui.ConnectedChoiceButtons
import me.rerere.rikkahub.ui.components.ui.ConnectedChoiceLabel
import me.rerere.rikkahub.ui.components.ui.switchItem
import me.rerere.rikkahub.ui.context.LocalSettings
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.uuid.Uuid

internal val CoreTaskKind.icon
    get() = when (this) {
        CoreTaskKind.Agent -> HugeIcons.AiBrain01
        CoreTaskKind.Question -> HugeIcons.BubbleChatQuestion
        CoreTaskKind.Message -> HugeIcons.Message01
    }

private val CoreTaskKind.label
    get() = when (this) {
        CoreTaskKind.Agent -> "处理工作"
        CoreTaskKind.Question -> "主动提问"
        CoreTaskKind.Message -> "发消息"
    }

internal val CoreRepeat.label
    get() = when (this) {
        CoreRepeat.Once -> "仅一次"
        CoreRepeat.Daily -> "每天"
        CoreRepeat.Weekdays -> "工作日"
        CoreRepeat.Weekly -> "每周"
        CoreRepeat.Interval -> "心跳"
    }

internal val CoreTaskDraft.destination
    get() = if (targetId == null) "独立对话" else targetLabel.ifBlank { "指定会话" }

@Composable
internal fun TaskTargetPicker(onDismiss: () -> Unit, onSelect: (Uuid, String) -> Unit) {
    val settings = LocalSettings.current
    // This picker has no source conversation to exclude.
    ContextConversationPicker(
        title = "选择接收会话",
        excludedId = remember { Uuid.random() },
        onDismiss = onDismiss,
    ) { chat ->
        val owner = settings.getAssistantById(chat.assistantId)?.name?.ifBlank { "默认助手" } ?: "已删除的助手"
        onSelect(chat.id, "$owner · " + chat.title.ifBlank { "未命名会话" })
    }
}

private data class TaskExample(val title: String, val kind: CoreTaskKind, val summary: String, val create: (String, CoreTaskKind) -> CoreTaskDraft)

private val examples = listOf(
    TaskExample("进度跟进", CoreTaskKind.Question, "先问我进展，收到答复后再给建议") { title, kind ->
        CoreTaskDraft(
            title = title,
            kind = kind,
            prompt = "今天的计划进展如何？",
            options = listOf("已完成", "还在进行", "遇到困难"),
            afterReply = "根据我的回答，给一个具体、简短的下一步建议。",
        )
    },
    TaskExample("每日复盘", CoreTaskKind.Agent, "每晚 20:00 整理这段对话中的进展") { title, kind ->
        CoreTaskDraft(
            title = title,
            kind = kind,
            prompt = "根据本对话里的记录，总结今天的进展，列出明天最重要的一件事。没有记录时先问我。",
            repeat = CoreRepeat.Daily,
            at = nextEvening(),
        )
    },
    TaskExample("休息提醒", CoreTaskKind.Message, "约半小时后发一条消息，不调用模型") { title, kind ->
        CoreTaskDraft(
            title = title,
            kind = kind,
            prompt = "起来伸个懒腰，喝口水吧。",
            at = System.currentTimeMillis() + 30 * 60_000,
        )
    },
)

@Composable
internal fun TaskExamples(onSelect: (CoreTaskDraft) -> Unit) {
    CardGroup(title = { Text("从示例开始") }) {
        examples.forEach { example ->
            item(
                onClick = { onSelect(example.create(example.title, example.kind)) },
                leadingContent = { CardGroupIcon(example.kind.icon) },
                headlineContent = { Text(example.title) },
                supportingContent = { Text(example.summary) },
                trailingContent = { Icon(HugeIcons.ArrowRight01, null) },
            )
        }
    }
}

private fun nextEvening(): Long {
    val zone = ZoneId.systemDefault()
    val now = LocalDateTime.now(zone)
    val evening = now.toLocalDate().atTime(20, 0)
    return (if (now < evening) evening else evening.plusDays(1)).atZone(zone).toInstant().toEpochMilli()
}

@Composable
internal fun ColumnScope.CoreTaskEditor(
    initial: CoreTaskDraft,
    editing: Boolean,
    busy: Boolean,
    error: String?,
    onBack: () -> Unit,
    onSave: (CoreTaskDraft) -> Unit,
) {
    var draft by remember { mutableStateOf(initial) }
    var choices by remember { mutableStateOf(initial.options.joinToString("\n")) }
    var interval by remember { mutableStateOf(initial.intervalMinutes.toString()) }
    var pickTarget by remember { mutableStateOf(false) }
    var now by remember { mutableStateOf(!editing && initial.repeat == CoreRepeat.Once && initial.at <= System.currentTimeMillis()) }
    var validation by remember { mutableStateOf<String?>(null) }
    val scroll = rememberScrollState()
    val focus = LocalFocusManager.current
    val question = draft.kind == CoreTaskKind.Question
    val directed = draft.targetId != null
    val heartbeat = draft.repeat == CoreRepeat.Interval
    if (pickTarget) {
        TaskTargetPicker(onDismiss = { pickTarget = false }) { id, label ->
            pickTarget = false
            draft = draft.copy(targetId = id, targetLabel = label)
            validation = null
        }
    }
    fun save() {
        focus.clearFocus()
        val clock = System.currentTimeMillis()
        val instant = now && (draft.repeat == CoreRepeat.Once || heartbeat)
        val minutes = interval.toIntOrNull() ?: 0
        validation = when {
            !directed && draft.title.isBlank() -> "请填写任务名称"
            draft.prompt.isBlank() -> "请填写任务内容"
            heartbeat && minutes < 1 -> "心跳间隔至少为 1 分钟"
            !instant && draft.at <= clock -> "请选择未来的日期和时间"
            draft.repeat == CoreRepeat.Weekdays && draft.at.local().dayOfWeek.value > 5 -> "工作日任务请从周一至周五开始"
            else -> null
        }
        if (validation != null) return
        onSave(
            draft.copy(
                title = draft.title.ifBlank {
                    if (draft.writeWithCore) "主动联系 · " + draft.destination
                    else draft.prompt.trim().lineSequence().first().take(24).dropLastWhile { it.isHighSurrogate() }
                },
                at = if (instant) clock else draft.at,
                options = choices.lines(),
                intervalMinutes = if (heartbeat) minutes else draft.intervalMinutes,
            )
        )
    }
    Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack, enabled = !busy) { Icon(HugeIcons.ArrowLeft01, "返回主动任务") }
        Column(Modifier.weight(1f)) {
            Text(if (directed) "发往其他会话" else if (editing) "编辑任务" else "新建任务", style = MaterialTheme.typography.titleLargeEmphasized)
            Text(
                when {
                    heartbeat -> "每 $interval 分钟 · " + if (now) "立即开始" else draft.at.local().format(DateTimeFormatter.ofPattern("M月d日 HH:mm"))
                    now -> if (directed && !draft.writeWithCore) "仅发送一次" else "保存后立即执行"
                    else -> draft.repeat.label + " · " + draft.at.local().format(DateTimeFormatter.ofPattern("M月d日 HH:mm"))
                },
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Button(onClick = ::save, enabled = !busy) {
            Text(when {
                now && heartbeat -> "开始心跳"
                now && draft.writeWithCore -> "立即撰写"
                now && directed -> "立即发送"
                else -> "保存任务"
            })
        }
    }
    (validation ?: error)?.let { Text(it, Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.error) }
    Column(
        modifier = Modifier.weight(1f).fillMaxWidth().imePadding().verticalScroll(scroll).padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val destinationColors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)
        CardGroup {
            item(
                onClick = { focus.clearFocus(); pickTarget = true },
                colors = destinationColors,
                leadingContent = { Icon(HugeIcons.Forward02, null, tint = MaterialTheme.colorScheme.primary) },
                headlineContent = {
                    Text(draft.destination, style = MaterialTheme.typography.titleSmallEmphasized)
                },
                supportingContent = { Text(if (directed) "点按更换接收会话" else "点按发往其他会话") },
                trailingContent = {
                    if (directed) {
                        TextButton(onClick = { draft = draft.copy(targetId = null, targetLabel = "", writeWithCore = false) }) { Text("独立对话") }
                    } else Icon(HugeIcons.ArrowRight01, null)
                },
            )
        }
        if (!editing && !directed && initial.title.isEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                examples.forEach { example ->
                    SuggestionChip(
                        enabled = draft.title.isEmpty() && draft.prompt.isEmpty() && choices.isEmpty() && draft.afterReply.isEmpty(),
                        onClick = {
                            draft = example.create(example.title, example.kind).copy(background = draft.background)
                            choices = draft.options.joinToString("\n")
                            now = draft.at <= System.currentTimeMillis()
                            validation = null
                        },
                        label = { Text(example.title) },
                    )
                }
            }
        }
        ConnectedChoiceButtons(
            options = CoreTaskKind.entries,
            selected = draft.kind,
            onSelect = { draft = draft.copy(kind = it, writeWithCore = draft.writeWithCore && it != CoreTaskKind.Agent) },
        ) { kind, selected -> ConnectedChoiceLabel(kind.label, selected, kind.icon) }
        if (directed && draft.kind != CoreTaskKind.Agent) {
            ConnectedChoiceButtons(
                options = listOf(false, true),
                selected = draft.writeWithCore,
                onSelect = { draft = draft.copy(writeWithCore = it) },
            ) { compose, selected -> ConnectedChoiceLabel(if (compose) "核心助手撰写" else "固定原文", selected) }
        }
        Text(
            if (draft.writeWithCore) {
                "核心助手按提示词决定是否联系，只把写好的" + (if (question) "问题" else "正文") +
                    "自动发给对方。" + (if (question) "回复会带回核心助手。" else "") + "每次撰写会调用模型。"
            } else if (directed) when (draft.kind) {
                CoreTaskKind.Agent -> "交给对方助手，使用该会话的上下文和模型处理，可能产生费用。"
                CoreTaskKind.Question -> "在对方会话中提问。你回复后由该会话的助手继续，可能产生模型费用。"
                CoreTaskKind.Message -> "只在对方会话中原样留言，不调用模型。"
            } else when (draft.kind) {
                CoreTaskKind.Agent -> "到时调用模型处理，可能产生费用。"
                CoreTaskKind.Question -> "先发送问题，等你回复后再调用模型，可能产生费用。"
                CoreTaskKind.Message -> "到时原样发送消息，不调用模型。"
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val titleField: @Composable () -> Unit = {
            OutlinedTextField(
                value = draft.title,
                onValueChange = { draft = draft.copy(title = it); validation = null },
                singleLine = true,
                label = { Text(if (directed) "任务名称（可选）" else "任务名称") },
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
            )
        }
        if (!directed) titleField()
        OutlinedTextField(
            value = draft.prompt,
            onValueChange = { draft = draft.copy(prompt = it); validation = null },
            label = {
                Text(
                    if (draft.writeWithCore) "给核心助手的提示词" else when (draft.kind) {
                        CoreTaskKind.Agent -> "要处理的工作"
                        CoreTaskKind.Question -> "要问的问题"
                        CoreTaskKind.Message -> "消息内容"
                    }
                )
            },
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            placeholder = if (draft.writeWithCore) {
                { Text(if (question) "根据上次的回复追问一件事。没有新进展就别打扰。" else "结合最近的进度，写一句今天最有用的提醒。") }
            } else null,
            minLines = if (draft.writeWithCore) 3 else 2, maxLines = 6,
        )
        if (question) {
            OutlinedTextField(
                value = choices,
                onValueChange = { choices = it },
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
                label = { Text("回复选项（可选，每行一个）") },
                maxLines = 6,
            )
            OutlinedTextField(
                value = draft.afterReply,
                onValueChange = { draft = draft.copy(afterReply = it) },
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
                label = { Text("收到答复后做什么（可选）") },
                minLines = 2, maxLines = 6,
            )
        }
        if (directed) titleField()
        TaskSchedule(
            repeat = draft.repeat,
            at = draft.at,
            now = now,
            interval = interval,
            onIntervalChange = { interval = it; validation = null },
            onChange = { repeat, at, immediately ->
                focus.clearFocus()
                draft = draft.copy(at = at, repeat = repeat)
                now = immediately
                validation = null
            },
        )
        CardGroup {
            if (draft.writeWithCore) {
                switchItem(
                    checked = draft.writingTools,
                    onCheckedChange = { draft = draft.copy(writingTools = it) },
                    headlineContent = { Text("撰写时使用工具") },
                    supportingContent = {
                        Text(
                            if (draft.writingTools) "可查找会话和资料，模型输入会更长。"
                            else "只参考提示词、记忆和这项任务的历史，节省输入。"
                        )
                    },
                )
            }
            switchItem(
                checked = draft.background,
                onCheckedChange = { draft = draft.copy(background = it) },
                headlineContent = { Text("允许后台运行") },
                supportingContent = {
                    Text(
                        if (draft.background) "允许 Android 在后台触发，执行时间可能延迟。"
                        else "只在前台执行。错过时间后，下次回到前台补发一次。"
                    )
                },
            )
        }
        Text(
            (if (editing) "保存后会重新安排这项任务。" else "") + "按设备当地时间安排。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(16.dp))
    }
}

private fun Long.local() = Instant.ofEpochMilli(this).atZone(ZoneId.systemDefault()).toLocalDateTime()
private fun LocalDateTime.millis() = atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

@Composable
private fun TaskSchedule(
    repeat: CoreRepeat,
    at: Long,
    now: Boolean,
    interval: String,
    onIntervalChange: (String) -> Unit,
    onChange: (CoreRepeat, Long, Boolean) -> Unit,
) {
    val time = at.local()
    var datePicker by remember { mutableStateOf(false) }
    var timePicker by remember { mutableStateOf(false) }
    fun schedule(cycle: CoreRepeat) {
        if (now && (cycle == CoreRepeat.Interval || cycle == CoreRepeat.Once) && cycle != repeat) {
            onChange(cycle, at, true)
            return
        }
        val current = LocalDateTime.now()
        var next = if (now || time <= current) current.plusMinutes(30).withSecond(0).withNano(0) else time
        if (cycle == CoreRepeat.Weekdays) {
            while (next.dayOfWeek.value > 5) next = next.plusDays(1)
        }
        onChange(cycle, next.millis(), false)
    }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("执行时间", style = MaterialTheme.typography.titleSmallEmphasized, color = MaterialTheme.colorScheme.primary)
        ConnectedChoiceButtons(
            options = CoreRepeat.entries,
            selected = repeat,
            onSelect = ::schedule,
        ) { cycle, selected -> ConnectedChoiceLabel(cycle.label, selected) }
        if (repeat == CoreRepeat.Interval) {
            OutlinedTextField(
                value = interval,
                onValueChange = { input ->
                    if (input.isEmpty() || (input.all { it in '0'..'9' } && input.toIntOrNull() != null)) {
                        onIntervalChange(input)
                    }
                },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
                label = { Text("心跳间隔（分钟）") },
                supportingText = { Text("至少 1 分钟。每次心跳都会重复任务，频繁调用模型会增加费用。") },
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
            )
        }
        if (repeat == CoreRepeat.Once || repeat == CoreRepeat.Interval) {
            ConnectedChoiceButtons(
                options = listOf(true, false),
                selected = now,
                onSelect = { if (it) onChange(repeat, at, true) else schedule(repeat) },
            ) { immediate, selected -> ConnectedChoiceLabel(if (immediate) "现在" else "自定时间", selected) }
        }
        if (!now) {
            CardGroup {
                item(
                    onClick = { datePicker = true },
                    leadingContent = { CardGroupIcon(HugeIcons.Calendar03) },
                    headlineContent = { Text(if (repeat == CoreRepeat.Once) "日期" else "开始日期") },
                    trailingContent = { Text(time.format(DateTimeFormatter.ofPattern("yyyy-MM-dd E"))) },
                )
                item(
                    onClick = { timePicker = true },
                    leadingContent = { CardGroupIcon(HugeIcons.Clock01) },
                    headlineContent = { Text("时间") },
                    trailingContent = { Text(time.format(DateTimeFormatter.ofPattern("HH:mm"))) },
                )
            }
        }
    }
    if (datePicker) {
        // Material date pickers represent a calendar day as midnight UTC.
        val state = rememberDatePickerState(time.toLocalDate().atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli())
        DatePickerDialog(
            onDismissRequest = { datePicker = false },
            confirmButton = {
                TextButton(
                    enabled = state.selectedDateMillis != null,
                    onClick = {
                        val day = Instant.ofEpochMilli(requireNotNull(state.selectedDateMillis)).atZone(ZoneOffset.UTC).toLocalDate()
                        onChange(repeat, day.atTime(time.toLocalTime()).millis(), false)
                        datePicker = false
                    },
                ) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { datePicker = false }) { Text("取消") } },
        ) { DatePicker(state) }
    }
    if (timePicker) {
        val state = rememberTimePickerState(time.hour, time.minute, is24Hour = true)
        AlertDialog(
            onDismissRequest = { timePicker = false },
            title = { Text("时间") },
            text = { TimeInput(state) },
            confirmButton = {
                TextButton(
                    onClick = {
                        onChange(repeat, time.toLocalDate().atTime(state.hour, state.minute).millis(), false)
                        timePicker = false
                    },
                ) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { timePicker = false }) { Text("取消") } },
        )
    }
}
