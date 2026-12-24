package me.rerere.rikkahub.ui.components.context

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.selection.SelectionContainer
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.*
import me.rerere.rikkahub.data.skills.SkillManager
import me.rerere.rikkahub.data.skills.SkillMetadata
import me.rerere.rikkahub.data.skills.contextReferencePaths
import me.rerere.rikkahub.data.skills.contextSkillResult
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.CardGroupIcon
import me.rerere.rikkahub.utils.JsonInstant
import org.koin.compose.koinInject

// The destination owns call IDs and execution state. A selection contributes content only.
internal data class ToolContent(
    val name: String,
    val input: String,
    val output: List<UIMessagePart> = emptyList(),
) {
    val canReuseResult get() = output.isNotEmpty() && output.all { it is UIMessagePart.Text }
}

@Composable
private fun PickerSearch(value: String, hint: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value, onChange, Modifier.fillMaxWidth().padding(horizontal = 16.dp), singleLine = true,
        shape = MaterialTheme.shapes.extraLarge, placeholder = { Text(hint) },
        leadingIcon = { Icon(HugeIcons.Search01, null) },
        trailingIcon = if (value.isEmpty()) null else ({
            IconButton(onClick = { onChange("") }) { Icon(HugeIcons.Cancel01, "清空搜索") }
        }),
    )
}

@Composable
private fun PickerHeader(title: String, onClose: () -> Unit, back: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (back != null) IconButton(onClick = back) { Icon(HugeIcons.ArrowLeft01, "返回上一步") }
        Text(title, Modifier.padding(start = 8.dp).weight(1f), style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        IconButton(onClick = onClose) { Icon(HugeIcons.Cancel01, "关闭选择器") }
    }
}

@Composable
private fun ColumnScope.ToolPreview(
    entries: List<ToolContent>,
    resultOnly: Boolean = false,
    onApply: (List<ToolContent>) -> Unit,
) {
    val withResult = entries.all { it.canReuseResult }
    LazyColumn(
        Modifier.weight(1f).fillMaxWidth(),
        contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text(if (resultOnly) "下方展示原调用。只取这条记录的结果，保留草稿中的工具名和参数。" else "只填入当前草稿，确认保存后才会写入消息。", style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        itemsIndexed(entries) { index, entry ->
            CardGroup {
                item(
                    overlineContent = { Text("调用 ${index + 1} · ${entry.name}") },
                    headlineContent = { SelectionContainer { Text(entry.input) } },
                )
                if (entry.canReuseResult) {
                    entry.output.filterIsInstance<UIMessagePart.Text>().forEach { result ->
                        formItem {
                            val path = (result.metadata?.get("context_skill_path") as? JsonPrimitive)?.content
                            Text("${path ?: "工具结果"} · ${result.text.length} 字符", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.height(8.dp))
                            SelectionContainer { Text(result.text.ifEmpty { "（空文本）" }, style = MaterialTheme.typography.bodyMedium) }
                        }
                    }
                } else {
                    item(headlineContent = { Text(if (entry.output.isEmpty()) "这条记录没有结果" else "结果含附件，可通过跨会话复制保留附件") })
                }
            }
        }
    }
    FlowRow(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
        if (!resultOnly) TextButton(onClick = { onApply(entries.map { it.copy(output = emptyList()) }) }) { Text("只填参数") }
        if (withResult) Button(onClick = { onApply(entries) }) { Text(if (resultOnly) "只填结果" else "填入调用和结果") }
    }
}

@Composable
internal fun ContextToolPicker(
    history: List<UIMessage> = emptyList(),
    resultFor: String? = null,
    loadTools: suspend () -> List<Tool>,
    onClose: () -> Unit,
    onSelect: (String) -> Unit,
    onSkill: () -> Unit = { onSelect("use_skill") },
    // Converting existing text chooses a name only. Keep the original parameters or result.
    onApply: ((List<ToolContent>) -> Unit)? = null,
) {
    var tools by remember { mutableStateOf<List<Tool>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    var previous by remember { mutableStateOf(resultFor != null) }
    var preview by remember { mutableStateOf<ToolContent?>(null) }
    LaunchedEffect(Unit) {
        if (resultFor != null) return@LaunchedEffect
        try {
            tools = withContext(Dispatchers.IO) { loadTools() }.sortedBy { it.name }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.message ?: "读取工具失败" }
    }
    ContextSheet(onClose) {
        val entry = preview
        if (entry != null && onApply != null) {
            PickerHeader("复用已有记录", onClose) { preview = null }
            ToolPreview(listOf(entry), resultOnly = resultFor != null, onApply = onApply)
            return@ContextSheet
        }
        PickerHeader(when {
            resultFor != null -> "选择结果 · $resultFor"
            onApply == null -> "选择工具名称"
            else -> "选择工具"
        }, onClose)
        PickerSearch(query, if (previous) "搜索工具名称、参数或结果" else "搜索工具名称或说明") { query = it }
        if (resultFor == null && onApply != null) FlowRow(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = !previous, onClick = { previous = false }, label = { Text("已授权工具") })
            FilterChip(selected = previous, onClick = { previous = true }, label = { Text("已有记录") })
            TextButton(onClick = { onSelect("") }) { Text("手写调用") }
        }
        val term = query.trim()
        if (previous) {
            val records = remember(history, resultFor) {
                history.asReversed().flatMap { it.getTools().asReversed() }.filter { call ->
                    resultFor == null || (call.toolName == resultFor && call.output.isNotEmpty() && call.output.all { it is UIMessagePart.Text })
                }
            }
            val past = remember(records, term) {
                records.filter { call ->
                    term.isEmpty() || call.toolName.contains(term, true) || call.input.contains(term, true) ||
                        call.output.any { it is UIMessagePart.Text && it.text.contains(term, true) }
                }
            }
            LazyColumn(Modifier.weight(1f).fillMaxWidth().imePadding(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                item { Text(if (resultFor == null) "仅复用当前上下文里的调用内容，不会再次执行。" else "只列出同名工具的文本结果，选取后可继续编辑。", style = MaterialTheme.typography.bodySmall) }
                if (past.isEmpty()) item { Text("没有匹配的调用记录") }
                itemsIndexed(past) { _, call ->
                    CardGroup {
                        item(
                            onClick = { preview = ToolContent(call.toolName, call.input, call.output) },
                            leadingContent = { CardGroupIcon(HugeIcons.Copy01) },
                            headlineContent = { Text(call.toolName) },
                            supportingContent = { Text(call.input.take(120) + "\n" + contextPartPreview(call.output.firstOrNull() ?: UIMessagePart.Text("暂无结果")).take(160), maxLines = 3, overflow = TextOverflow.Ellipsis) },
                            trailingContent = { Icon(HugeIcons.ArrowRight01, null) },
                        )
                    }
                }
            }
        } else {
            val available = tools?.filter {
                it.name.contains(term, true) || it.description.contains(term, true) ||
                    (it.name == "use_skill" && "激活技能与参考资料".contains(term)) ||
                    (it.name == "search_web" && "网页搜索".contains(term))
            }
            LazyColumn(Modifier.weight(1f).fillMaxWidth().imePadding(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (error != null) item { Text(error.orEmpty(), color = MaterialTheme.colorScheme.error) }
                else if (available == null) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                else if (available.isEmpty()) item { Text(if (term.isEmpty()) "当前助手没有已授权的工具" else "没有匹配的工具") }
                itemsIndexed(available.orEmpty()) { _, tool ->
                    val skill = tool.name == "use_skill"
                    CardGroup {
                        item(
                            onClick = { if (skill) onSkill() else onSelect(tool.name) },
                            leadingContent = { CardGroupIcon(if (skill) HugeIcons.MagicWand01 else HugeIcons.Code) },
                            headlineContent = { Text(tool.name) },
                            supportingContent = { Text(if (skill) "激活 Skill 或读取参考资料" else if (tool.name == "search_web") "网页搜索 · 编辑查询和来源" else tool.description, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                            trailingContent = { Icon(HugeIcons.ArrowRight01, null) },
                        )
                    }
                }
            }
        }
    }
}

private const val SKILL_MAIN = "SKILL.md"

internal fun skillDisplayPath(toolName: String, input: String): String? {
    if (toolName != "use_skill") return null
    val args = runCatching { JsonInstant.parseToJsonElement(input) as? JsonObject }.getOrNull() ?: return null
    val name = (args["name"] as? JsonPrimitive)?.content ?: return null
    return name + " / " + ((args["path"] as? JsonPrimitive)?.content ?: SKILL_MAIN)
}

@Composable
internal fun SkillContentPicker(
    enabled: Set<String>,
    initialInput: String?,
    onClose: () -> Unit,
    onApply: (List<ToolContent>) -> Unit,
) {
    val manager: SkillManager = koinInject()
    val initial = remember(initialInput) {
        initialInput?.let { runCatching { JsonInstant.parseToJsonElement(it) as? JsonObject }.getOrNull() }
    }
    var skills by remember(enabled) { mutableStateOf<List<SkillMetadata>?>(null) }
    var active by remember(enabled) { mutableStateOf<SkillMetadata?>(null) }
    var paths by remember(active) { mutableStateOf<List<String>?>(null) }
    var checked by remember(active) { mutableStateOf(emptySet<String>()) }
    var query by remember(active) { mutableStateOf("") }
    var error by remember(active) { mutableStateOf<String?>(null) }
    var preview by remember(active) { mutableStateOf<List<ToolContent>?>(null) }
    var reading by remember(active) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(enabled) {
        try {
            val list = withContext(Dispatchers.IO) { manager.listSkills().filter { it.name in enabled }.sortedBy { it.name } }
            skills = list
            active = list.firstOrNull { it.name == (initial?.get("name") as? JsonPrimitive)?.content }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.message ?: "读取 Skill 列表失败" }
    }
    val skill = active
    LaunchedEffect(skill) {
        if (skill == null) return@LaunchedEffect
        try {
            val files = withContext(Dispatchers.IO) { listOf(SKILL_MAIN) + skill.contextReferencePaths() }
            paths = files
            if (skill.name == (initial?.get("name") as? JsonPrimitive)?.content) {
                val path = (initial?.get("path") as? JsonPrimitive)?.content ?: SKILL_MAIN
                if (path in files) checked = setOf(path)
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.message ?: "读取参考资料失败" }
    }
    ContextSheet(onClose) {
        val selected = preview
        if (selected != null) {
            PickerHeader("预览所选", onClose) { preview = null }
            ToolPreview(selected, onApply = onApply)
            return@ContextSheet
        }
        if (skill == null) {
            PickerHeader("Skill 与参考资料", onClose)
            PickerSearch(query, "搜索已启用的 Skill") { query = it }
        } else {
            PickerHeader(skill.name, onClose) { active = null }
            PickerSearch(query, "搜索文件名或相对路径") { query = it }
        }
        error?.let { Text(it, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error) }
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth().imePadding(),
            contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (skill == null) {
                val matches = skills?.filter { it.name.contains(query.trim(), true) || it.description.contains(query.trim(), true) }
                if (matches == null && error == null) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                if (matches?.isEmpty() == true) item { Text(if (skills.isNullOrEmpty()) "当前未启用 Skill，请先在会话或助手设置中启用。" else "没有匹配的 Skill") }
                itemsIndexed(matches.orEmpty()) { _, option ->
                    CardGroup {
                        item(
                            onClick = { active = option },
                            leadingContent = { CardGroupIcon(HugeIcons.MagicWand01) },
                            headlineContent = { Text(option.name) },
                            overlineContent = { Text(if (option.builtin) "内置" else "我的 Skill") },
                            supportingContent = { Text(option.description, maxLines = 3, overflow = TextOverflow.Ellipsis) },
                            trailingContent = { Icon(HugeIcons.ArrowRight01, null) },
                        )
                    }
                }
            } else {
                val matches = paths?.filter { it.contains(query.trim(), true) }
                if (matches == null && error == null) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                if (matches?.isEmpty() == true) item { Text("没有匹配的文件") }
                itemsIndexed(matches.orEmpty(), key = { _, path -> path }) { _, path ->
                    val marked = path in checked
                    CardGroup {
                        item(
                            onClick = {
                                if (!reading) checked = if (marked) checked - path else checked + path
                            },
                            leadingContent = { Checkbox(marked, onCheckedChange = null) },
                            headlineContent = { Text(path) },
                            supportingContent = { Text(if (path == SKILL_MAIN) "激活技能 · 主说明" else "读取参考资料") },
                        )
                    }
                }
            }
        }
        if (skill != null) {
            Row(Modifier.padding(16.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("已选 ${checked.size} 项", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                Button(enabled = checked.isNotEmpty() && !reading, onClick = {
                    val selection = paths.orEmpty().filter { it in checked }
                    scope.launch {
                        reading = true
                        error = null
                        try {
                            preview = withContext(Dispatchers.IO) {
                                selection.map { path ->
                                    val relative = path.takeUnless { it == SKILL_MAIN }
                                    val args = buildJsonObject {
                                        put("name", skill.name)
                                        if (relative != null) put("path", relative)
                                    }
                                    ToolContent("use_skill", args.toString(), listOf(skill.contextSkillResult(relative)))
                                }
                            }
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { error = e.message ?: "无法读取文件，请重新选择" }
                        finally { reading = false }
                    }
                }) { Text(if (reading) "正在读取…" else "预览所选") }
            }
        }
    }
}
