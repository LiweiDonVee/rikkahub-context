package me.rerere.rikkahub.ui.components.context

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.rikkahub.data.ai.RawRequestImport
import me.rerere.rikkahub.data.ai.parseRawRequest
import me.rerere.rikkahub.ui.components.ui.CardGroup
import kotlin.uuid.Uuid

/** Only parsed messages can cross the boundary into the editor. No model, headers or tool permissions. */
@Composable
internal fun RawRequestImportSheet(
    action: String,
    destination: String,
    onDismiss: () -> Unit,
    initialBody: String = "",
    single: Boolean = false,
    allowedRoles: Set<MessageRole> = setOf(MessageRole.USER, MessageRole.ASSISTANT, MessageRole.SYSTEM),
    extraAction: String? = null,
    onExtra: (suspend (List<UIMessage>) -> Unit)? = null,
    targetControl: (@Composable () -> Unit)? = null,
    onApply: suspend (List<UIMessage>) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var body by remember { mutableStateOf(initialBody) }
    var preview by remember { mutableStateOf<RawRequestImport?>(null) }
    var selected by remember { mutableStateOf(emptySet<Uuid>()) }
    var error by remember { mutableStateOf<String?>(null) }
    var working by remember { mutableStateOf(false) }

    fun perform(block: suspend () -> Unit) {
        if (working) return
        error = null
        working = true
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalArgumentException) {
                error = e.message ?: "无法读取这些消息"
            } catch (e: IllegalStateException) {
                error = e.message ?: "无法应用，请检查导入内容"
            } catch (_: Exception) {
                error = "未能导入，请检查内容和目标位置"
            } finally {
                working = false
            }
        }
    }
    fun parse() {
        val source = body
        perform {
            val result = withContext(Dispatchers.Default) { parseRawRequest(source.removePrefix("\uFEFF")) }
            if (source != body) return@perform
            val candidates = result.messages.filter { it.role in allowedRoles }
            selected = if (single) setOfNotNull(candidates.singleOrNull()?.id) else candidates.mapTo(mutableSetOf()) { it.id }
            preview = result
        }
    }

    ContextSheet(onDismiss = { if (!working) onDismiss() }) {
        val content = preview
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(enabled = !working, onClick = onDismiss) { Icon(HugeIcons.Cancel01, "取消导入") }
            Text(if (content == null) "导入原始请求" else "确认导入", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            if (content == null) FilledTonalButton(enabled = !working && body.isNotBlank(), onClick = ::parse) {
                Text("预览导入")
            } else TextButton(enabled = !working, onClick = { preview = null; error = null }) { Text("返回编辑") }
        }
        if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (content == null) {
            Column(
                Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).imePadding(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(destination, style = MaterialTheme.typography.titleSmallEmphasized, color = MaterialTheme.colorScheme.primary)
                Text(
                    "支持完整请求体、消息数组、单条消息和成组的调用与结果。可粘贴 JSON 或打开文件。",
                    style = MaterialTheme.typography.bodyMedium,
                )
                RequestBodyView(body, readOnly = false, onChange = { body = it; error = null })
                Text(
                    "可识别 Chat Completions、Responses、Claude、Gemini 和 Interactions。只在本机解析，不执行工具。请勿粘贴密钥。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
            }
        } else {
            val candidates = remember(content, allowedRoles) { content.messages.filter { it.role in allowedRoles } }
            val chosen = remember(selected, content) { content.messages.filter { it.id in selected } }
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(destination, style = MaterialTheme.typography.titleSmallEmphasized, color = MaterialTheme.colorScheme.primary)
                if (!working) targetControl?.invoke()
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("${content.format} · 已选 ${chosen.size} / ${content.messages.size} 条", modifier = Modifier.weight(1f))
                    if (!single && candidates.size > 1) {
                        val all = candidates.size == selected.size
                        TextButton(enabled = !working, onClick = {
                            selected = if (all) emptySet() else candidates.mapTo(mutableSetOf()) { it.id }
                        }) { Text(if (all) "全不选" else "全选") }
                    }
                }
                if (candidates.size < content.messages.size || (single && candidates.size > 1)) {
                    val roleNames = allowedRoles.joinToString("、", transform = ::contextRoleLabel)
                    Text("此处可选" + (if (single) "一条" else "多条") + "消息，支持$roleNames。", style = MaterialTheme.typography.bodySmall)
                }
            }
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (content.warnings.isNotEmpty()) item {
                    Text(content.warnings.joinToString("\n"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                itemsIndexed(content.messages, key = { _, m -> m.id }) { index, row ->
                    val checked = row.id in selected
                    val selectable = row.role in allowedRoles
                    val summary = remember(row) { importSummary(row) }
                    CardGroup {
                        item(
                            onClick = if (!selectable || working) null else ({
                                error = null
                                selected = when {
                                    single -> setOf(row.id)
                                    checked -> selected - row.id
                                    else -> selected + row.id
                                }
                            }),
                            leadingContent = {
                                if (single) RadioButton(selected = checked, onClick = null, enabled = selectable)
                                else Checkbox(checked = checked, onCheckedChange = null, enabled = selectable)
                            },
                            headlineContent = {
                                Text("${index + 1} · ${contextRoleLabel(row.role)} · ${row.parts.size} 项", style = MaterialTheme.typography.titleSmall)
                            },
                            supportingContent = { Text(summary, maxLines = 18, overflow = TextOverflow.Ellipsis) },
                        )
                    }
                }
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.End,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (extraAction != null && onExtra != null) TextButton(
                    enabled = !working && chosen.isNotEmpty(),
                    onClick = { perform { onExtra(chosen) } },
                ) { Text(extraAction) }
                Button(enabled = !working && chosen.isNotEmpty(), onClick = { perform { onApply(chosen) } }) {
                    Text(action)
                }
            }
        }
        error?.let {
            Text(it, Modifier.fillMaxWidth().padding(16.dp).imePadding(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

private fun importSummary(row: UIMessage) = buildString {
    fun add(part: UIMessagePart) {
        when (part) {
            is UIMessagePart.Tool -> {
                appendLine("调用 · ${part.toolName} ${part.input.take(240)}")
                part.output.forEach { result ->
                    append("结果 · ")
                    if (result is UIMessagePart.Text) appendLine(result.text.take(320)) else add(result)
                }
            }
            is UIMessagePart.Text -> appendLine(part.text.take(600))
            is UIMessagePart.Reasoning -> appendLine("思考 · ${part.reasoning.take(320)}")
            is UIMessagePart.Document -> appendLine("文档 · ${part.fileName}")
            else -> appendLine(contextPartLabel(part))
        }
    }
    for (part in row.parts) {
        if (length >= 2048) { appendLine("…"); break }
        add(part)
    }
}.trimEnd()
