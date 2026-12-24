package me.rerere.rikkahub.ui.pages.extensions

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import me.rerere.ai.context.webSearchFields
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ServerToolProtocol
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.ui.components.context.RequestDraft
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.tools.local.ASK_USER_TOOL_NAME
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.InjectionPosition
import me.rerere.rikkahub.data.model.ModeMessage
import me.rerere.rikkahub.data.model.ModePart
import me.rerere.rikkahub.data.model.ModePartKind
import me.rerere.rikkahub.data.model.PromptInjection
import me.rerere.rikkahub.data.model.assistantOnly
import me.rerere.rikkahub.data.model.modeSequenceError
import me.rerere.rikkahub.data.model.renderServerSearch
import me.rerere.rikkahub.data.model.toEditorMessage
import me.rerere.rikkahub.data.model.toModeMessage
import me.rerere.rikkahub.ui.components.context.ContextPicker
import me.rerere.rikkahub.ui.components.context.MessagePartsEditor
import me.rerere.rikkahub.ui.components.context.skillDisplayPath
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.ConnectedChoiceButtons
import me.rerere.rikkahub.ui.components.ui.ConnectedChoiceLabel
import org.koin.compose.koinInject

internal fun modeExample() = listOf(
    ModeMessage(parts = listOf(
        ModePart(kind = ModePartKind.REASONING, text = "先查阅馆藏和开放时间，再回答用户。"),
        ModePart(
            kind = ModePartKind.TOOL,
            toolName = "lookup_catalog",
            arguments = """{"query":"{{last_user}}"}""",
            result = "示例书目在二楼阅览室。"
        ),
        ModePart(
            kind = ModePartKind.TOOL,
            toolName = "lookup_hours",
            arguments = """{"room":"二楼阅览室"}""",
            result = "今日开放至 18:00。",
            parallel = true
        )
    ))
)

@Composable
internal fun ModeExampleButton(onClick: () -> Unit) {
    CardGroup {
        item(
            onClick = onClick,
            supportingContent = { Text("在最新用户消息后插入助手思考和两组并行工具记录，可继续编辑。") }
        ) { Text("填入思考与工具示例") }
    }
}

private val roles = listOf(MessageRole.ASSISTANT, MessageRole.USER, MessageRole.SYSTEM)

private val MessageRole.label get() = when (this) {
    MessageRole.ASSISTANT -> "助手"
    MessageRole.USER -> "用户"
    MessageRole.SYSTEM -> "系统"
    MessageRole.TOOL -> "工具"
}

private val ModePartKind.label get() = when (this) {
    ModePartKind.TEXT -> "正文"
    ModePartKind.REASONING -> "思考"
    ModePartKind.TOOL -> "工具"
    ModePartKind.SERVER_SEARCH -> "服务端网页搜索"
    ModePartKind.IMAGE -> "图片"
    ModePartKind.VIDEO -> "视频"
    ModePartKind.AUDIO -> "音频"
    ModePartKind.DOCUMENT -> "文档"
}

// Hold the source rows until the shared workbench accepts the edit. Cancel changes nothing.
internal class ModeEdit(
    val rows: List<ModeMessage>,
    val index: Int,
    val part: Int = -1,
    val picker: ContextPicker? = null,
) {
    private val row = rows[index]
    val message = row.toEditorMessage().let {
        // A blank inline text field is a placeholder, just like the empty insertion workbench.
        // Keep it only when a specific row (e.g. type conversion) was targeted.
        if (part < 0 && row.parts == listOf(ModePart())) it.copy(parts = emptyList()) else it
    }
}

// Files are copied by the message editor, one step before the outer mode is committed.
// Discard only new copies that were never used, never a file from another conversation.
internal class ModeDraftFiles {
    val created = mutableListOf<android.net.Uri>()

    fun keep(sequence: List<ModeMessage>) {
        if (created.isEmpty()) return
        val used = buildSet {
            for (row in sequence) for (part in row.parts) {
                add(part.url)
                part.resultParts.forEach { add(it.url) }
            }
        }
        created.removeAll { it.toString() in used }
    }
}

@Composable
internal fun rememberModeDraftFiles(): ModeDraftFiles {
    val files: FilesManager = koinInject()
    val scope: AppScope = koinInject()
    val draft = remember { ModeDraftFiles() }
    DisposableEffect(draft) {
        onDispose {
            val unused = draft.created.toList()
            if (unused.isNotEmpty()) scope.launch(Dispatchers.IO) { files.deleteChatFiles(unused) }
        }
    }
    return draft
}

@Composable
internal fun ModeMessageWorkbench(
    edit: ModeEdit,
    source: ModeToolSource,
    files: ModeDraftFiles,
    onDismiss: () -> Unit,
    onUpdate: (List<ModeMessage>) -> Unit,
    requestDraft: (UIMessage) -> RequestDraft,
) {
    val messages = remember(edit) {
        edit.rows.mapIndexed { i, row -> if (i == edit.index) edit.message else row.toEditorMessage() }
    }
    val history = remember(source, edit) { source.history + messages }
    MessagePartsEditor(
        message = edit.message,
        title = "编辑模式消息",
        isMode = true,
        requestDraft = requestDraft,
        isNew = edit.message.parts.isEmpty(),
        allowRoleChange = true,
        initialPicker = edit.picker,
        initialPartIndex = edit.part,
        loadTools = source.loadTools,
        enabledSkills = source.enabledSkills,
        toolHistory = history,
        adjustmentContext = { draft -> messages.mapIndexed { i, row -> if (i == edit.index) draft else row } },
        onDismiss = onDismiss,
        onCreatedFiles = { files.created.addAll(it) },
        onSave = { edited, _ ->
            val row = edited.toModeMessage()
            modeSequenceError(listOf(row))?.let { error(it) }
            onUpdate(edit.rows.toMutableList().apply { set(edit.index, row) })
        },
    )
}

@Composable
internal fun ModeSequenceEditor(
    sequence: List<ModeMessage>,
    onOpen: (ModeEdit) -> Unit,
    onChange: (List<ModeMessage>) -> Unit,
) {
    Text(
        "只发送下方序列。工具与结果作为已完成的历史记录，不会执行。正文、思考、结果和 JSON 字符串可用 {{last_user}} 和 {{last_assistant}}。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    sequence.forEachIndexed { index, message ->
        fun update(value: ModeMessage) = onChange(sequence.toMutableList().apply { set(index, value) })
        fun updateParts(parts: List<ModePart>) {
            val normalized = parts.mapIndexed { i, part ->
                if (part.parallel && parts.getOrNull(i - 1)?.kind != ModePartKind.TOOL) {
                    part.copy(parallel = false)
                } else part
            }
            update(message.copy(parts = normalized.ifEmpty { listOf(ModePart()) }))
        }
        CardGroup(title = { Text("消息 ${index + 1} · ${message.role.label}") }) {
            formItem {
                if (message.parts.none { it.kind.assistantOnly } ||
                    message.role != MessageRole.ASSISTANT
                ) {
                    ConnectedChoiceButtons(
                        options = roles,
                        selected = message.role,
                        onSelect = { update(message.copy(role = it)) }
                    ) { role, selected -> ConnectedChoiceLabel(role.label, selected) }
                } else {
                    Text("含思考或工具的消息仅限助手", style = MaterialTheme.typography.bodySmall)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilledTonalButton(onClick = { onOpen(ModeEdit(sequence, index)) }) { Text("编辑内容") }
                    if (message.parts.size > 1) {
                        TextButton(onClick = { onOpen(ModeEdit(sequence, index, picker = ContextPicker.Order)) }) { Text("排序") }
                    }
                }
                SequenceActions(sequence, index) { onChange(it.ifEmpty { listOf(ModeMessage()) }) }
            }
            message.parts.forEachIndexed { i, part ->
                formItem {
                    Text("${i + 1} · ${part.kind.label}", style = MaterialTheme.typography.titleSmallEmphasized)
                    PartFields(part, message.parts.getOrNull(i - 1)?.kind == ModePartKind.TOOL, open = { picker ->
                        onOpen(ModeEdit(sequence, index, i, picker))
                    }) {
                        updateParts(message.parts.toMutableList().apply { set(i, it) })
                    }
                    SequenceActions(message.parts, i, ::updateParts)
                }
            }
            formItem {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    fun add(kind: ModePartKind) {
                        val parts = message.parts.takeUnless { it == listOf(ModePart()) }.orEmpty()
                        updateParts(parts + ModePart(kind = kind))
                    }
                    TextButton(onClick = { add(ModePartKind.TEXT) }) { Text("＋正文") }
                    if (message.role == MessageRole.ASSISTANT) {
                        TextButton(onClick = { add(ModePartKind.REASONING) }) { Text("＋思考") }
                        FilledTonalButton(onClick = { onOpen(ModeEdit(sequence, index, picker = ContextPicker.Tool)) }) {
                            Text("＋工具")
                        }
                        TextButton(onClick = { onOpen(ModeEdit(sequence, index, picker = ContextPicker.Skill)) }) {
                            Text("Skill 与参考资料")
                        }
                        TextButton(onClick = { onOpen(ModeEdit(sequence, index, picker = ContextPicker.NewSearch)) }) {
                            Text("网页搜索")
                        }
                    }
                }
            }
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        roles.forEach { role ->
            FilledTonalButton(onClick = { onChange(sequence + ModeMessage(role = role)) }) {
                Text("＋${role.label}")
            }
        }
    }
}

@Composable
private fun <T> SequenceActions(values: List<T>, index: Int, onChange: (List<T>) -> Unit) {
    fun edit(action: MutableList<T>.() -> Unit) = onChange(values.toMutableList().apply(action))
    FlowRow {
        TextButton(enabled = index > 0, onClick = { edit { add(index - 1, removeAt(index)) } }) { Text("上移") }
        TextButton(enabled = index < values.lastIndex, onClick = { edit { add(index + 1, removeAt(index)) } }) { Text("下移") }
        TextButton(onClick = { edit { add(index + 1, values[index]) } }) { Text("复制") }
        TextButton(onClick = { edit { removeAt(index) } }) {
            Text(if (values.size == 1) "清空" else "移除", color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun PartFields(
    part: ModePart,
    followsTool: Boolean,
    open: (ContextPicker?) -> Unit,
    onChange: (ModePart) -> Unit,
) {
    if (part.kind == ModePartKind.SERVER_SEARCH) {
        val fields = remember(part) { part.searchFields() }
        Text(part.summary(), maxLines = 5)
        if (fields.isNotEmpty()) {
            FilledTonalButton(onClick = { open(ContextPicker.Search) }) { Text("编辑网页搜索") }
        }
        return
    }
    if (part.kind != ModePartKind.TOOL) {
        if (part.kind == ModePartKind.TEXT || part.kind == ModePartKind.REASONING) {
            key(part.kind) {
                ModeField(part.kind.label, part.text) { onChange(part.copy(text = it)) }
            }
        } else {
            Text(part.summary())
        }
        TextButton(onClick = { open(ContextPicker.Type) }) { Text("更改类型") }
        return
    }
    val skill = skillDisplayPath(part.toolName, part.arguments)
    val search = part.toolName == "search_web"
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        FilledTonalButton(onClick = { open(ContextPicker.Tool) }) { Text("选择已授权工具") }
        if (skill != null) TextButton(onClick = { open(ContextPicker.Skill) }) { Text("选择 Skill 与资料") }
        if (search) TextButton(onClick = { open(ContextPicker.Search) }) { Text("编辑网页搜索") }
        if (part.toolName == ASK_USER_TOOL_NAME && part.resultParts.isEmpty()) {
            TextButton(onClick = { open(ContextPicker.Answer) }) { Text("重新回答") }
        }
        TextButton(onClick = { open(null) }) { Text("编辑调用和结果") }
        TextButton(onClick = { open(ContextPicker.Type) }) { Text("更改类型") }
    }
    if (skill != null || search || part.resultParts.isNotEmpty()) {
        Text(skill ?: part.toolName, style = MaterialTheme.typography.titleSmall)
        if (skill == null) Text(part.arguments, maxLines = 3)
        Text(part.resultSummary(), maxLines = 4, color = MaterialTheme.colorScheme.onSurfaceVariant)
    } else {
        ModeField("工具名称", part.toolName, singleLine = true) { onChange(part.copy(toolName = it)) }
        ModeField("参数（JSON 对象）", part.arguments) { onChange(part.copy(arguments = it)) }
        ModeField("配对结果", part.result) { onChange(part.copy(result = it)) }
    }
    if (followsTool) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("与前一个工具并行", modifier = Modifier.weight(1f))
            Switch(checked = part.parallel, onCheckedChange = { onChange(part.copy(parallel = it)) })
        }
    }
}

@Composable
private fun ModeField(label: String, value: String, singleLine: Boolean = false, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = singleLine,
        maxLines = if (singleLine) 1 else 8,
        modifier = Modifier.fillMaxWidth()
    )
}

@Composable
internal fun ModeSequencePreview(
    injection: PromptInjection.ModeInjection,
    position: String,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("注入顺序") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                val suffix = if (injection.position == InjectionPosition.AT_DEPTH) " · ${injection.injectDepth}" else ""
                Text(position + suffix, color = MaterialTheme.colorScheme.primary)
                injection.sequence.forEachIndexed { index, message ->
                    Text("${index + 1} · ${message.role.label}", style = MaterialTheme.typography.titleSmallEmphasized)
                    Text(previewParts(message.parts))
                }
                Text("变量在发送时替换。这里只展示逻辑顺序，实际格式由服务适配器决定。", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("继续编辑") } }
    )
}

private fun ModePart.searchFields() = runCatching { renderServerSearch("preview").webSearchFields() }.getOrDefault(emptyList())

private fun ModePart.summary() = when (kind) {
    ModePartKind.TEXT, ModePartKind.REASONING -> text
    ModePartKind.SERVER_SEARCH -> buildString {
        append(if (serverSearch?.protocol == ServerToolProtocol.ANTHROPIC_MESSAGES) "Claude" else "Responses")
        append(" · 仅同协议回放")
        searchFields().forEach { append("\n${it.label} · ${it.value}") }
    }
    ModePartKind.DOCUMENT -> fileName
    else -> "${kind.label} · ${url.substringAfterLast('/')}"
}

private fun ModePart.resultSummary() = if (resultParts.isEmpty()) result.ifEmpty { "（空结果）" }
else resultParts.joinToString("\n") { it.summary() }

internal fun previewParts(parts: List<ModePart>) = buildString {
    var i = 0
    while (i < parts.size) {
        val part = parts[i]
        if (part.kind != ModePartKind.TOOL) {
            appendLine("${part.kind.label} · ${part.summary()}")
            i++
            continue
        }
        val start = i++
        while (i < parts.size && parts[i].kind == ModePartKind.TOOL && parts[i].parallel) i++
        if (i - start > 1) appendLine("并行调用 × ${i - start}")
        for (j in start until i) appendLine("调用 ${j + 1} · ${parts[j].toolName} ${parts[j].arguments}")
        for (j in start until i) appendLine("结果 ${j + 1} · ${parts[j].resultSummary()}")
    }
}.trimEnd()
