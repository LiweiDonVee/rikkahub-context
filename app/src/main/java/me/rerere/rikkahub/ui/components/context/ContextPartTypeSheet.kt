package me.rerere.rikkahub.ui.components.context

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.context.hasOpaqueState
import me.rerere.ai.context.withUserReasoning
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.uuid.Uuid

private enum class ContentKind(val title: String, val file: Boolean = false) {
    Text("正文"), Thought("思考"), Tool("工具调用"),
    Image("图片", true), Video("视频", true), Audio("音频", true), Document("文档", true)
}

private fun UIMessagePart.contentKind() = when (this) {
    is UIMessagePart.Text -> ContentKind.Text
    is UIMessagePart.Reasoning -> ContentKind.Thought
    is UIMessagePart.Tool -> ContentKind.Tool
    is UIMessagePart.Image -> ContentKind.Image
    is UIMessagePart.Audio -> ContentKind.Audio
    is UIMessagePart.Video -> ContentKind.Video
    is UIMessagePart.Document -> ContentKind.Document
    else -> null
}

// Project visible content only. Provider signatures and execution state never become prompt text.
internal fun UIMessagePart.editableValue(): String = when (this) {
    is UIMessagePart.Text -> text
    is UIMessagePart.Reasoning -> reasoning
    is UIMessagePart.Image -> url
    is UIMessagePart.Audio -> url
    is UIMessagePart.Video -> url
    is UIMessagePart.Document -> url
    is UIMessagePart.Tool -> output.joinToString("\n") { it.editableValue() }
    is UIMessagePart.ServerTool -> output?.toString() ?: input?.toString().orEmpty()
    is UIMessagePart.Notice -> text
    else -> contextPartPreview(this)
}

@Composable
internal fun ContextPartTypeSheet(
    source: UIMessagePart,
    loadTools: suspend () -> List<Tool>,
    isMode: Boolean,
    onDismiss: () -> Unit,
    onApply: (UIMessagePart) -> Unit,
) {
    val kind = source.contentKind()
    val tool = source as? UIMessagePart.Tool
    val raw = remember(source) { source.editableValue() }
    val address = raw.trim()
    val canUseAddress = kind?.file == true || (kind in listOf(ContentKind.Thought, ContentKind.Text) &&
        address.substringBefore(':').lowercase() in setOf("https", "http", "content", "file", "data") &&
        ':' in address && '\n' !in address)
    val options = ContentKind.entries.filter { it != kind && (!it.file || canUseAddress) }
    var target by remember(source) { mutableStateOf(options.first()) }
    var extract by remember { mutableStateOf(if (tool?.isExecuted == true) "只取结果" else "完整调用") }
    var name by remember { mutableStateOf("") }
    var choosingName by remember { mutableStateOf(false) }
    val asArguments = remember(raw) { runCatching { JsonInstant.parseToJsonElement(raw) is JsonObject }.getOrDefault(false) }
    var useArguments by remember { mutableStateOf(asArguments) }
    val text = remember(source, extract) {
        when {
            tool == null -> raw
            extract == "只取参数" -> tool.input
            extract == "只取结果" -> raw
            else -> listOf(tool.toolName, tool.input, raw).filter { it.isNotEmpty() }.joinToString("\n")
        }
    }
    val converted = remember(target, text, name, useArguments) {
        when (target) {
            ContentKind.Text -> UIMessagePart.Text(text)
            ContentKind.Thought -> UIMessagePart.Reasoning(text).withUserReasoning(text)
            ContentKind.Tool -> UIMessagePart.Tool(
                toolCallId = Uuid.random().toString(),
                toolName = name.trim(),
                input = if (useArguments) text else "{}",
                output = if (useArguments) emptyList() else listOf(UIMessagePart.Text(text)),
            )
            ContentKind.Image -> UIMessagePart.Image(address)
            ContentKind.Audio -> UIMessagePart.Audio(address)
            ContentKind.Video -> UIMessagePart.Video(address)
            ContentKind.Document -> UIMessagePart.Document(
                address, address.substringBefore('?').substringBefore('#').substringAfterLast('/').take(160).ifBlank { "附件" },
                "application/octet-stream",
            )
        }
    }
    ContextSheet(onDismiss) {
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onDismiss) { Text("取消") }
            Text("更改类型", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            FilledTonalButton(
                enabled = target != ContentKind.Tool || name.isNotBlank(),
                onClick = { onApply(converted) },
            ) { Text("应用转换") }
        }
        Column(
            Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("将「" + contextPartLabel(source) + "」转为", style = MaterialTheme.typography.titleMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                options.forEach { option ->
                    FilterChip(selected = target == option, onClick = { target = option }, label = { Text(option.title) })
                }
            }
            if (tool != null) {
                Text("提取内容", style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOfNotNull("只取结果".takeIf { tool.isExecuted }, "只取参数", "完整调用").forEach { choice ->
                        FilterChip(selected = extract == choice, onClick = { extract = choice }, label = { Text(choice) })
                    }
                }
                Text("转换后这一项只保留预览文字，调用与结果不再作为工具发送。", style = MaterialTheme.typography.bodySmall)
            }
            if (target == ContentKind.Tool) {
                FilledTonalButton(onClick = { choosingName = true }) { Text("选择已授权工具") }
                OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("工具名称") })
                if (asArguments) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = useArguments, onClick = { useArguments = true }, label = { Text("作为参数") })
                    FilterChip(selected = !useArguments, onClick = { useArguments = false }, label = { Text("作为结果") })
                }
                Text(when {
                    !useArguments -> "原内容作为工具结果，参数可在编辑页继续填写。"
                    isMode -> "原内容作为调用参数，可继续填写结果。模式不会运行工具。"
                    else -> "创建待执行的调用。保存不会运行工具。"
                }, style = MaterialTheme.typography.bodySmall)
            }
            if (target.file || kind?.file == true) {
                Text(if (target.file) "沿用文件地址，仅更改消息中的类型，不转换文件格式。" else "提取文件地址，不读取文件正文。", style = MaterialTheme.typography.bodySmall)
            }
            if (hasOpaqueState(source)) Text("转换后不携带原协议签名或执行状态。", style = MaterialTheme.typography.bodySmall)
            CardGroup {
                formItem(headlineContent = { Text("转换预览") }) {
                    SelectionContainer { Text(contextPartPreview(converted).ifEmpty { "（空内容）" }, style = MaterialTheme.typography.bodyMedium) }
                }
            }
        }
    }
    if (choosingName) ContextToolPicker(
        loadTools = loadTools,
        onClose = { choosingName = false },
        onSelect = { name = it; choosingName = false },
    )
}
