package me.rerere.rikkahub.ui.components.context

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessage
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.*
import me.rerere.rikkahub.data.ai.coreassistant.CoreAdjustmentField
import me.rerere.rikkahub.data.ai.coreassistant.CoreAdjustmentTarget
import me.rerere.rikkahub.data.ai.coreassistant.adjustmentFields
import me.rerere.rikkahub.data.ai.coreassistant.selectedRange
import me.rerere.rikkahub.ui.components.ui.CardGroup
import kotlin.uuid.Uuid

private class ScopeMessage(val number: Int, val message: UIMessage) {
    val title = "第 ${number} 条 · ${contextRoleLabel(message.role)}"
    // Search payloads can be expensive to decode. Only resolve rows on demand.
    val fields by lazy { message.adjustmentFields() }
}

private class ScopeResults(
    val query: String,
    val rows: List<ScopeMessage>,
    val matchedFields: Map<Uuid, List<CoreAdjustmentField>> = emptyMap(),
)

@Composable
internal fun CoreAdjustmentScope(
    messages: List<UIMessage>,
    focusedMessageId: Uuid,
    selected: List<CoreAdjustmentTarget>,
    draftMode: Boolean,
    onConfirm: (List<CoreAdjustmentTarget>) -> Unit,
    onDismiss: () -> Unit,
) {
    BackHandler(onBack = onDismiss)
    val rows = remember(messages) { messages.mapIndexed { i, message -> ScopeMessage(i + 1, message) } }
    val focus = remember(rows, focusedMessageId) { rows.indexOfFirst { it.message.id == focusedMessageId }.coerceAtLeast(0) }
    val list = rememberLazyListState(initialFirstVisibleItemIndex = focus)
    var expanded by remember(rows, focusedMessageId) { mutableStateOf(setOf(focusedMessageId)) }
    var choices by remember(rows, selected) {
        val initial = selected.associateBy { it.field }
        val ids = selected.mapTo(mutableSetOf()) { it.field.messageId }
        mutableStateOf(rows.filter { it.message.id in ids }.flatMap { it.fields }.mapNotNull(initial::get).associateBy { it.field })
    }
    var picking by remember(rows) { mutableStateOf<CoreAdjustmentField?>(null) }
    var query by remember { mutableStateOf("") }
    val term = query.trim()
    // Publish rows and fields together. Old row actions must disappear as soon as the query changes.
    val result by produceState(ScopeResults("", rows), rows, term) {
        if (term.isEmpty()) {
            value = ScopeResults("", rows)
        } else {
            delay(160)
            value = withContext(Dispatchers.Default) {
                val matches = mutableMapOf<Uuid, List<CoreAdjustmentField>>()
                val filtered = rows.filter { row ->
                    ensureActive()
                    if (row.title.contains(term, ignoreCase = true)) return@filter true
                    val fields = row.fields.filter {
                        it.label.contains(term, ignoreCase = true) || it.text.contains(term, ignoreCase = true)
                    }
                    if (fields.isNotEmpty()) matches[row.message.id] = fields
                    fields.isNotEmpty()
                }
                ScopeResults(term, filtered, matches)
            }
        }
        list.scrollToItem(if (term.isEmpty()) focus else 0)
    }
    val searching = result.query != term
    val visible = if (searching) emptyList() else result.rows
    val edits = choices.values.count { !it.referenceOnly }
    val byMessage = remember(choices) { choices.values.groupBy { it.field.messageId } }
    Column(Modifier.fillMaxSize().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onDismiss) { Icon(HugeIcons.ArrowLeft01, "返回") }
            Column(Modifier.weight(1f)) {
                Text("选择范围", style = MaterialTheme.typography.titleLargeEmphasized)
                Text(
                    if (edits == 0) "参考 ${choices.size} 项 · 至少选一项要改" else "要改 $edits 项 · 参考 ${choices.size - edits} 项",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Button(enabled = edits > 0, onClick = {
                // Emit path and field order regardless of the order of taps or the active filter.
                onConfirm(rows.filter { it.message.id in byMessage }.flatMap { it.fields.mapNotNull(choices::get) })
            }) { Text("确认范围") }
        }
        OutlinedTextField(
            query, { query = it }, Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            placeholder = { Text("搜索消息或字段") }, singleLine = true, shape = MaterialTheme.shapes.extraLarge,
            leadingIcon = { Icon(HugeIcons.Search01, null) },
            trailingIcon = if (query.isEmpty()) null else {
                { IconButton(onClick = { query = "" }) { Icon(HugeIcons.Cancel01, "清空搜索") } }
            },
        )
        if (term.isNotEmpty()) {
            Text(
                if (searching) "正在查找…" else "匹配 " + visible.size + " 条消息",
                modifier = Modifier.padding(start = 20.dp, top = 10.dp),
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(), state = list, contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (!searching && visible.isEmpty()) item { Text("没有匹配的消息") }
            items(visible, key = { it.message.id.toString() }) { row ->
                val id = row.message.id
                val open = id in expanded
                val editable = !draftMode || id == focusedMessageId
                val targets = byMessage[id].orEmpty()
                val editCount = targets.count { !it.referenceOnly }
                val matching = result.matchedFields[id] ?: row.fields
                val preview = remember(row, term) {
                    val hit = if (term.isEmpty()) null else matching.firstNotNullOfOrNull { field ->
                        val position = field.text.indexOf(term, ignoreCase = true)
                        when {
                            position >= 0 -> field.text.substring((position - 25).coerceAtLeast(0), (position + 95).coerceAtMost(field.text.length))
                            field.label.contains(term, ignoreCase = true) -> field.label
                            else -> null
                        }
                    }
                    hit ?: row.fields.firstOrNull { it.text.isNotBlank() }?.text?.take(120)
                }
                CardGroup {
                    item(
                        onClick = { expanded = if (open) expanded - id else expanded + id },
                        headlineContent = {
                            val label = when {
                                !editable -> " · 仅供参考"
                                draftMode -> " · 草稿"
                                id == focusedMessageId -> " · 当前"
                                else -> ""
                            }
                            Text(row.title + label, style = MaterialTheme.typography.titleSmallEmphasized)
                        },
                        supportingContent = {
                            Column {
                                if (targets.isNotEmpty()) Text(
                                    "要改 $editCount 项 · 参考 ${targets.size - editCount} 项",
                                    color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium,
                                )
                                if (!open || row.fields.isEmpty()) Text(
                                    preview ?: if (row.fields.isEmpty()) "没有可选字段" else "空白内容",
                                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                                )
                            }
                        },
                        trailingContent = { Icon(if (open) HugeIcons.ArrowDown01 else HugeIcons.ArrowRight01, if (open) "收起" else "展开") },
                    )
                    if (open && row.fields.isNotEmpty()) {
                        formItem {
                            fun chooseAll(reference: Boolean) {
                                choices = choices + row.fields.associateWith { CoreAdjustmentTarget(it, referenceOnly = reference) }
                            }
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (editable) TextButton(onClick = { chooseAll(false) }) { Text("整条修改") }
                                TextButton(onClick = { chooseAll(true) }) { Text("整条参考") }
                                TextButton(enabled = targets.isNotEmpty(), onClick = {
                                    choices = choices.filterKeys { it.messageId != id }
                                }) { Text("清除") }
                            }
                        }
                        matching.forEachIndexed { index, field ->
                            val target = choices[field]
                            formItem(
                                modifier = Modifier.testTag("adjustmentField-${row.number}-${index + 1}"),
                                headlineContent = { Text(field.label, style = MaterialTheme.typography.titleSmallEmphasized) },
                                supportingContent = {
                                    val snippet = target?.value ?: field.text
                                    Text(snippet.take(200).ifEmpty { "空白" }, maxLines = 3, overflow = TextOverflow.Ellipsis)
                                },
                            ) {
                                fun toggle(reference: Boolean) {
                                    choices = if (target?.referenceOnly == reference) choices - field
                                    else choices + (field to (target ?: CoreAdjustmentTarget(field)).copy(referenceOnly = reference))
                                }
                                val partial = target != null && (target.start != 0 || target.end != field.text.length)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    if (editable) FilterChip(selected = target?.referenceOnly == false, onClick = { toggle(false) }, label = { Text("要改") })
                                    FilterChip(selected = target?.referenceOnly == true, onClick = { toggle(true) }, label = { Text("只作参考") })
                                    if (field.text.isNotEmpty()) TextButton(onClick = { picking = field }) {
                                        Text(if (partial) "调整选区" else "选取文字")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    picking?.let { field ->
        AdjustmentRangeDialog(field, choices[field], editable = !draftMode || field.messageId == focusedMessageId, onDismiss = { picking = null }) {
            choices = choices + (field to it)
            picking = null
        }
    }
}

@Composable
private fun AdjustmentRangeDialog(
    field: CoreAdjustmentField,
    initial: CoreAdjustmentTarget?,
    editable: Boolean,
    onDismiss: () -> Unit,
    onChoose: (CoreAdjustmentTarget) -> Unit,
) {
    var text by remember(field, initial) {
        val selection = initial?.takeIf { it.start != 0 || it.end != field.text.length }?.let { TextRange(it.start, it.end) } ?: TextRange.Zero
        mutableStateOf(TextFieldValue(field.text, selection))
    }
    val range = text.selection
    fun choose(reference: Boolean) {
        onChoose(field.selectedRange(range.min, range.max, reference))
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(field.label, style = MaterialTheme.typography.titleMedium) },
        text = {
            Column {
                OutlinedTextField(
                    value = text, onValueChange = { text = text.copy(selection = it.selection) },
                    modifier = Modifier.fillMaxWidth().weight(1f, fill = false).testTag("adjustmentRangeText"),
                    readOnly = true, minLines = 3, maxLines = 14,
                    supportingText = {
                        Text(if (range.collapsed) "长按并拖动手柄选择文字" else "已选 ${range.length} 个字符")
                    },
                )
                TextButton(onClick = { text = text.copy(selection = TextRange(0, field.text.length)) }) { Text("选取全文") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        confirmButton = {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (editable) TextButton(enabled = !range.collapsed, onClick = { choose(true) }) { Text("只作参考") }
                FilledTonalButton(enabled = !range.collapsed, onClick = { choose(!editable) }) {
                    Text(if (editable) "要改" else "只作参考")
                }
            }
        },
    )
}
