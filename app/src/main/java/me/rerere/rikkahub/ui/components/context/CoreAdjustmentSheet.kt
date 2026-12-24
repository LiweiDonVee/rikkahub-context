package me.rerere.rikkahub.ui.components.context

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.ModelType
import me.rerere.ai.ui.UIMessage
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.*
import me.rerere.rikkahub.data.ai.ChatRequestFactory
import me.rerere.rikkahub.data.ai.coreassistant.CORE_ASSISTANT_ID
import me.rerere.rikkahub.data.ai.coreassistant.CoreAdjustment
import me.rerere.rikkahub.data.ai.coreassistant.CoreAdjustmentField
import me.rerere.rikkahub.data.ai.coreassistant.CoreAdjustmentTarget
import me.rerere.rikkahub.data.ai.coreassistant.enableCoreAssistant
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.ui.components.ai.ModelListSheet
import me.rerere.rikkahub.ui.components.ai.rememberModelListState
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.CardGroupIcon
import me.rerere.rikkahub.ui.context.LocalSettings
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

@Composable
internal fun CoreAdjustmentSheet(
    messages: List<UIMessage>,
    focusedMessageId: Uuid,
    initialTargets: List<CoreAdjustmentTarget>,
    draftMode: Boolean = false,
    onApply: suspend (Map<CoreAdjustmentField, String>) -> Unit,
    onDismiss: () -> Unit,
) {
    val store = koinInject<SettingsStore>()
    val factory = koinInject<ChatRequestFactory>()
    val scope = rememberCoroutineScope()
    val settings = LocalSettings.current
    val core = settings.getAssistantById(CORE_ASSISTANT_ID)
    val enabled = settings.coreAssistant.enabled && core != null
    var modelId by remember { mutableStateOf<Uuid?>(null) }
    val models = rememberModelListState(modelId ?: core?.chatModelId ?: settings.chatModelId, settings.providers, ModelType.CHAT)
    val model = models.currentModel
    var targets by remember { mutableStateOf(initialTargets) }
    var picking by remember { mutableStateOf(targets.isEmpty()) }
    var instruction by remember { mutableStateOf("") }
    var preview by remember { mutableStateOf(false) }
    var suggestions by remember { mutableStateOf(emptyMap<CoreAdjustmentTarget, String>()) }
    var ignored by remember { mutableStateOf(emptySet<CoreAdjustmentTarget>()) }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var request by remember { mutableStateOf<Job?>(null) }
    val running = request != null
    val edits = targets.count { !it.referenceOnly }
    val accepted = remember(suggestions, ignored) {
        suggestions.filter { (target, value) -> target !in ignored && value != target.value }
    }
    val indices = remember(messages) { messages.withIndex().associate { it.value.id to it.index } }
    fun title(target: CoreAdjustmentTarget): String {
        val position = indices.getValue(target.field.messageId)
        val label = contextRoleLabel(messages[position].role)
        val what = target.field.label + if (target.partial) " · 选区" else ""
        return if (draftMode && target.field.messageId == focusedMessageId) "草稿 · " + what else "第 " + (position + 1) + " 条 · " + label + " · " + what
    }
    fun close() {
        if (saving) return
        request?.cancel()
        onDismiss()
    }
    fun generate() {
        val id = model?.id ?: return
        if (running || saving || instruction.isBlank() || edits == 0) return
        error = null
        val task = CoreAdjustment(targets)
        val prompt = instruction
        val previous = accepted
        request = scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val input = task.prompt(messages, prompt, previous)
                    val reply = factory.suggestContextAdjustment(store.awaitLoaded(), id, input)
                    task.readSuggestions(reply)
                }
                ensureActive()
                suggestions = (previous + result).filter { (target, value) -> target.value != value }
                ignored = emptySet()
                preview = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: "暂时无法生成建议，请重试"
            } finally {
                request = null
            }
        }
    }
    fun apply() {
        if (running || saving || accepted.isEmpty()) return
        saving = true
        error = null
        scope.launch {
            try {
                onApply(accepted.entries.associate { (target, value) -> target.field to target.replaceWith(value) })
                onDismiss()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: "应用修改失败，请检查原消息"
            } finally {
                saving = false
            }
        }
    }
    fun leavePicker() {
        if (targets.isEmpty()) close() else picking = false
    }
    ContextSheet(onDismiss = { if (picking) leavePicker() else close() }) {
        if (picking) {
            CoreAdjustmentScope(messages, focusedMessageId, targets, draftMode, onConfirm = { next ->
                if (next != targets) {
                    targets = next
                    suggestions = emptyMap()
                    ignored = emptySet()
                    error = null
                }
                picking = false
            }, onDismiss = ::leavePicker)
            return@ContextSheet
        }
        BackHandler(enabled = !saving) { close() }
        Column(Modifier.fillMaxSize().imePadding()) {
            Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = ::close, enabled = !saving) { Icon(HugeIcons.Cancel01, "取消调整") }
                Column(Modifier.weight(1f)) {
                    Text(if (preview) "预览修改" else "核心助手调整", style = MaterialTheme.typography.titleLargeEmphasized)
                    Text(
                        if (preview) {
                            if (draftMode) "只回填编辑器，仍可撤销" else "仅保存到当前分支"
                        } else if (draftMode) "编辑草稿 · 可选前文作参考" else "当前分支 · 先预览再保存",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                when {
                    running -> TextButton(onClick = { request?.cancel() }) { Text("停止") }
                    preview -> Button(onClick = ::apply, enabled = accepted.isNotEmpty() && !saving) {
                        Text((if (draftMode) "采纳到草稿" else "保存修改") + " · " + accepted.size)
                    }
                    enabled -> Button(onClick = ::generate, enabled = instruction.isNotBlank() && edits > 0 && model != null && !saving) {
                        Text("生成建议")
                    }
                }
            }
            if (running || saving) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (running) Text("正在生成建议…", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.primary)
            error?.let {
                Text(it, Modifier.padding(horizontal = 20.dp, vertical = 8.dp), color = MaterialTheme.colorScheme.error,
                    maxLines = 5, overflow = TextOverflow.Ellipsis)
            }
            if (preview) {
                LazyColumn(
                    modifier = Modifier.weight(1f), contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    item {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    if (suggestions.isEmpty()) "没有需要修改的内容" else "可直接改写建议或取消勾选",
                                    style = MaterialTheme.typography.titleSmallEmphasized,
                                )
                                Text(instruction, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                            }
                            FilledTonalButton(onClick = {
                                preview = false
                                error = null
                                instruction = ""
                            }, enabled = !saving) { Text("继续调整") }
                        }
                    }
                    itemsIndexed(suggestions.keys.toList()) { index, target ->
                        AdjustmentPreview(
                            index = index, title = title(target), before = target.value, after = suggestions.getValue(target),
                            checked = target !in ignored, enabled = !saving,
                            onToggle = { ignored = if (it) ignored - target else ignored + target },
                            onChange = { suggestions = suggestions + (target to it) },
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    item {
                        CardGroup {
                            item(
                                leadingContent = { CardGroupIcon(HugeIcons.AiBrain01) },
                                headlineContent = { Text("选择范围") },
                                supportingContent = { Text("要改 $edits 项 · 只作参考 " + (targets.size - edits) + " 项") },
                                trailingContent = { Icon(HugeIcons.ArrowRight01, null) },
                                onClick = { if (!running && !saving) picking = true },
                            )
                            item(
                                leadingContent = { CardGroupIcon(HugeIcons.Sparkles) },
                                headlineContent = {
                                    Text(model?.displayName?.ifBlank { model.modelId } ?: "选择模型", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                },
                                supportingContent = { Text(if (modelId == null) "核心助手模型 · 点按可切换" else "仅本次调整使用") },
                                trailingContent = { Icon(HugeIcons.ArrowRight01, null) },
                                onClick = { if (!running && !saving) models.open() },
                            )
                        }
                    }
                    if (!enabled) item {
                        CardGroup {
                            item(
                                headlineContent = { Text("启用核心助手") },
                                supportingContent = { Text("保留当前会话和草稿，启用后可在这里生成建议。") },
                                trailingContent = { Icon(HugeIcons.ArrowRight01, null) },
                                onClick = {
                                    if (!saving) {
                                        saving = true
                                        scope.launch {
                                            try {
                                                store.update { it.enableCoreAssistant(it.coreAssistant, select = false) }
                                                error = null
                                            } catch (e: CancellationException) {
                                                throw e
                                            } catch (e: Exception) {
                                                error = e.message ?: "启用失败，请重试"
                                            } finally {
                                                saving = false
                                            }
                                        }
                                    }
                                },
                            )
                        }
                    }
                    item {
                        OutlinedTextField(
                            value = instruction, onValueChange = { instruction = it }, enabled = !running && !saving,
                            modifier = Modifier.fillMaxWidth().testTag("coreAdjustmentInstruction"),
                            shape = MaterialTheme.shapes.large, minLines = 3, maxLines = 7,
                            label = { Text(if (suggestions.isEmpty()) "想怎么调整？" else "在已选建议上继续调整") },
                            placeholder = { Text("例如，删掉重复描述，保留人名和时间") },
                        )
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("精简表述" to "精简重复表述，保留关键信息。", "修正错字" to "只修正错字和标点，保留原来的语气。", "统一称呼" to "结合参考内容统一人物称呼，不改动其他信息。").forEach { (label, text) ->
                                SuggestionChip(onClick = {
                                    instruction = if (instruction.isBlank()) text else instruction.trimEnd() + "\n" + text
                                }, label = { Text(label) }, enabled = !running && !saving)
                            }
                        }
                        if (suggestions.isNotEmpty()) {
                            TextButton(onClick = { preview = true; error = null }, enabled = !running) { Text("返回上次建议") }
                        }
                    }
                    item {
                        Text("本次提供的内容", style = MaterialTheme.typography.titleSmallEmphasized)
                        Text(
                            "仅发送所选片段和调整要求，沿用核心助手的提示词、注入及已启用的个人资料和偏好记忆。不会运行工具。",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    itemsIndexed(targets) { _, target ->
                        var expanded by remember(target) { mutableStateOf(false) }
                        Surface(
                            onClick = { expanded = !expanded },
                            shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth(),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                        ) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    (if (target.referenceOnly) "参考" else "要改") + " · " + title(target),
                                    style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
                                )
                                Text((accepted[target] ?: target.value).ifBlank { "空内容" },
                                    maxLines = if (expanded) Int.MAX_VALUE else 4, overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            }
        }
    }
    ModelListSheet(models) { modelId = it.id }
}

@Composable
private fun AdjustmentPreview(
    index: Int,
    title: String,
    before: String,
    after: String,
    checked: Boolean,
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
    onChange: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var full by remember { mutableStateOf(false) }
    Surface(color = colors.surfaceContainer, shape = MaterialTheme.shapes.extraLarge, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = MaterialTheme.typography.titleSmallEmphasized, modifier = Modifier.weight(1f))
                Checkbox(checked, onToggle, enabled = enabled, modifier = Modifier.testTag("coreAdjustmentCheck$index"))
            }
            Text("原文", style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
            TextButton(onClick = { full = !full }, contentPadding = PaddingValues(0.dp)) {
                Text(before.ifEmpty { "空内容" }, Modifier.fillMaxWidth(), style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant, maxLines = if (full) Int.MAX_VALUE else 4, overflow = TextOverflow.Ellipsis)
            }
            OutlinedTextField(
                value = after, onValueChange = onChange, enabled = enabled && checked, minLines = 2, maxLines = 10,
                modifier = Modifier.fillMaxWidth().testTag("coreAdjustmentPreview$index"),
                shape = MaterialTheme.shapes.large, label = { Text("修改建议") },
            )
        }
    }
}
