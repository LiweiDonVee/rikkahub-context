package me.rerere.rikkahub.ui.components.context

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.context.webSearchFields
import me.rerere.ai.context.withWebSearchValues
import me.rerere.ai.ui.ServerToolMetadata
import me.rerere.ai.ui.ServerToolProtocol
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.*
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.utils.JsonInstant

internal fun UIMessagePart.webSearchSummary(): String? = when (this) {
    is UIMessagePart.Tool -> if (toolName != "search_web") null else {
        val args = runCatching { JsonInstant.parseToJsonElement(input) as? JsonObject }.getOrNull()
        (args?.get("query") as? JsonPrimitive)?.content.orEmpty().ifBlank { "search_web" }
    }
    is UIMessagePart.ServerTool -> if (toolName in setOf("web_search", "search", "google_search", "GOOGLE_SEARCH_WEB")) {
        val fields = webSearchFields()
        if (fields.isEmpty()) null else fields.filterNot { it.isResult }.joinToString(" · ") { it.value }.ifBlank { toolName }
    } else null
    else -> null
}

@Composable
private fun SearchHeader(title: String, onDismiss: () -> Unit, confirm: String, onApply: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = onDismiss) { Text("取消") }
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, maxLines = 1)
        FilledTonalButton(onClick = onApply) { Text(confirm) }
    }
}

@Composable
private fun SearchField(label: String, value: String, min: Int = 1, change: (String) -> Unit) {
    OutlinedTextField(
        value = value, onValueChange = change,
        modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large,
        label = { Text(label) }, minLines = min, maxLines = if (min == 1) 4 else 10,
    )
}

@Composable
private fun SearchStrings(title: String, label: String, entries: List<String>, onChange: (List<String>) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    CardGroup {
        item(
            onClick = { expanded = !expanded },
            headlineContent = { Text(title + " · " + entries.size) },
            trailingContent = { Icon(if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01, null) },
        )
        if (expanded) formItem {
            entries.forEachIndexed { i, entry ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        SearchField(label + " " + (i + 1), entry) {
                            onChange(entries.toMutableList().apply { set(i, it) })
                        }
                    }
                    IconButton(onClick = { onChange(entries.toMutableList().apply { removeAt(i) }) }) {
                        Icon(HugeIcons.Delete01, "移除" + label + (i + 1))
                    }
                }
            }
            TextButton(onClick = { onChange(entries + "") }) { Text("添加" + label) }
        }
    }
}

@Composable
private fun ResultDetails(
    item: SearchWebItem?,
    onClose: () -> Unit,
    onRemove: () -> Unit,
    onApply: (SearchWebItem) -> Unit,
) {
    var entry by remember { mutableStateOf(item ?: SearchWebItem()) }
    ContextSheet(onClose) {
        SearchHeader(if (item == null) "添加结果" else "编辑结果", onClose, "完成") { onApply(entry) }
        Column(
            Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SearchField("标题", entry.title) { entry = entry.copy(title = it) }
            SearchField("链接", entry.url) { entry = entry.copy(url = it) }
            SearchField("内容摘要", entry.text, 5) { entry = entry.copy(text = it) }
            SearchField("发布日期", entry.publishedDate) { entry = entry.copy(publishedDate = it) }
            SearchStrings("重点摘录", "摘录", entry.highlights) { entry = entry.copy(highlights = it) }
            if (entry.id.isNotBlank()) {
                Text("引用 ID · " + entry.id, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall)
            }
            if (item != null) {
                TextButton(onClick = onRemove, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                    Icon(HugeIcons.Delete01, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("删除这条结果")
                }
            }
        }
    }
}

@Composable
internal fun WebSearchEditor(
    part: UIMessagePart,
    onDismiss: () -> Unit,
    onRaw: () -> Unit,
    onApply: (UIMessagePart) -> Unit,
) {
    if (part is UIMessagePart.ServerTool) {
        ServerSearchEditor(part, onDismiss, onApply)
        return
    }
    val tool = part as UIMessagePart.Tool
    val initial = remember(tool) { tool.searchWebDraft() }
    if (initial == null) {
        AlertDialog(
            onDismissRequest = onDismiss, title = { Text("自定义搜索结果") },
            text = { Text("这条记录使用自定义格式，可在原始内容中编辑参数和结果。") },
            confirmButton = { TextButton(onClick = onRaw) { Text("编辑原始内容") } },
            dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        )
        return
    }
    var draft by remember { mutableStateOf(initial) }
    var editing by remember { mutableStateOf<Int?>(null) }
    var deleted by remember { mutableStateOf<Pair<Int, SearchWebItem>?>(null) }
    var filter by remember { mutableStateOf("") }
    val listState = rememberLazyListState()
    fun move(from: Int, to: Int) {
        if (to !in draft.items.indices) return
        draft = draft.copy(items = draft.items.toMutableList().apply { add(to, removeAt(from)) })
    }
    ContextSheet(onDismiss) {
        SearchHeader("网页搜索", onDismiss, "应用修改") { onApply(draft.applyTo(tool)) }
        LazyColumn(
            state = listState, modifier = Modifier.fillMaxSize().imePadding(),
            contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                SearchField("查询词", draft.query) { draft = draft.copy(query = it) }
                Text("保存只更新上下文，不会联网搜索。", Modifier.padding(top = 8.dp),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            item {
                Row(
                    Modifier.fillMaxWidth().toggleable(draft.hasResult, role = Role.Switch) {
                        draft = draft.copy(hasResult = it)
                    },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("已有搜索结果", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    Switch(draft.hasResult, onCheckedChange = null)
                }
            }
            if (!draft.hasResult) {
                item { Text("仅保存调用参数。打开开关可手动填写结果。", style = MaterialTheme.typography.bodyMedium) }
                return@LazyColumn
            }
            item { SearchField("综合回答", draft.answer, 2) { draft = draft.copy(answer = it) } }
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("来源 · " + draft.items.size, style = MaterialTheme.typography.titleMediumEmphasized, modifier = Modifier.weight(1f))
                    FilledTonalButton(onClick = { editing = draft.items.size }) {
                        Icon(HugeIcons.Add01, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("添加结果")
                    }
                }
            }
            deleted?.let { (position, entry) ->
                item {
                    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.secondaryContainer) {
                        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("已删除来源。正文中指向它的引用会失去链接。", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = {
                                draft = draft.copy(items = draft.items.toMutableList().apply { add(position.coerceAtMost(size), entry) })
                                deleted = null
                            }) { Text("撤销删除") }
                        }
                    }
                }
            }
            if (draft.items.size > 4 || filter.isNotEmpty()) {
                item { SearchField("筛选标题、链接或内容", filter) { filter = it } }
            }
            val term = filter.trim()
            val visible = draft.items.withIndex().filter { (_, entry) ->
                term.isEmpty() || entry.title.contains(term, true) || entry.url.contains(term, true) || entry.text.contains(term, true)
            }
            if (visible.isEmpty()) item {
                Text(if (draft.items.isEmpty()) "还没有来源，可添加一条结果。" else "没有匹配的结果", style = MaterialTheme.typography.bodyMedium)
            }
            itemsIndexed(visible) { _, (index, entry) ->
                val number = index + 1
                CardGroup {
                    item(
                        onClick = { editing = index },
                        overlineContent = { Text("第 " + number + " 条" + if (entry.publishedDate.isBlank()) "" else " · " + entry.publishedDate) },
                        headlineContent = { Text(entry.title.ifBlank { "无标题" }, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                        supportingContent = {
                            Column {
                                if (entry.url.isNotEmpty()) Text(entry.url, color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (entry.text.isNotEmpty()) Text(entry.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        },
                        trailingContent = {
                            if (term.isEmpty() && draft.items.size > 1) Column {
                                IconButton(enabled = index > 0, onClick = { move(index, index - 1) }) {
                                    Icon(HugeIcons.ArrowUp01, "上移第 " + number + " 条")
                                }
                                IconButton(enabled = index < draft.items.lastIndex, onClick = { move(index, index + 1) }) {
                                    Icon(HugeIcons.ArrowDown01, "下移第 " + number + " 条")
                                }
                            } else Icon(HugeIcons.Edit03, null)
                        },
                    )
                }
            }
            item { SearchStrings("图片链接", "图片链接", draft.images) { draft = draft.copy(images = it) } }
        }
    }
    editing?.let { index ->
        ResultDetails(
            item = draft.items.getOrNull(index),
            onClose = { editing = null },
            onRemove = {
                deleted = index to draft.items[index]
                draft = draft.copy(items = draft.items.filterIndexed { i, _ -> i != index })
                editing = null
            },
            onApply = { updated ->
                draft = draft.copy(items = draft.items.toMutableList().apply {
                    if (index == size) add(updated) else set(index, updated)
                })
                filter = ""
                editing = null
            },
        )
    }
}

@Composable
private fun ServerSearchEditor(
    part: UIMessagePart.ServerTool,
    onDismiss: () -> Unit,
    onApply: (UIMessagePart) -> Unit,
) {
    val fields = remember(part) { part.webSearchFields() }
    val values = remember(part) { fields.map { it.value }.toMutableStateList() }
    val imported = remember(part) { part.metadataAs<ServerToolMetadata>()?.protocol == ServerToolProtocol.DEEPSEEK_EXPORT }
    ContextSheet(onDismiss) {
        SearchHeader("网页搜索", onDismiss, "应用修改") { onApply(part.withWebSearchValues(values)) }
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth().imePadding(),
            contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Text(
                    when {
                        imported -> "DeepSeek 导入记录 · 修改仅保存在本地历史中。"
                        fields.none { it.isResult } -> "服务端仅返回了查询信息，没有提供可编辑的结果。"
                        else -> "服务端搜索 · 展示这次调用实际返回的字段。保存不会重新搜索。"
                    },
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium,
                )
            }
            fields.indices.groupBy { fields[it].group }.forEach { (group, indices) ->
                item {
                    CardGroup {
                        formItem(headlineContent = { Text(if (group == null) "查询" else "结果 " + group) }) {
                            indices.forEach { index ->
                                val field = fields[index]
                                SearchField(field.label, values[index], if (field.label in listOf("内容", "摘要")) 3 else 1) {
                                    values[index] = it
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
