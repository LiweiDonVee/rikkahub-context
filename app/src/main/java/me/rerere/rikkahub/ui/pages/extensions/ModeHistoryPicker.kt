package me.rerere.rikkahub.ui.pages.extensions

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ModeMessage
import me.rerere.rikkahub.data.model.copyPresetMessageFiles
import me.rerere.rikkahub.data.model.modeSequenceError
import me.rerere.rikkahub.data.model.prepareContextCopy
import me.rerere.rikkahub.data.model.toEditorMessage
import me.rerere.rikkahub.data.model.toModeMessage
import me.rerere.rikkahub.ui.components.context.ContextMessagePicker
import me.rerere.rikkahub.ui.components.context.ContextSheet
import me.rerere.rikkahub.ui.components.context.contextRoleLabel
import me.rerere.rikkahub.ui.components.ui.CardGroup
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

private class ModeImport(val rows: List<ModeMessage>, val omitted: Int)

@Composable
internal fun ModeHistoryPicker(
    chat: Conversation,
    draftFiles: ModeDraftFiles,
    onDismiss: () -> Unit,
    onUse: (List<ModeMessage>) -> Unit,
) {
    val files: FilesManager = koinInject()
    val scope = rememberCoroutineScope()
    var selected by remember { mutableStateOf(emptySet<Uuid>()) }
    var selecting by remember { mutableStateOf(true) }
    if (selecting) {
        ContextMessagePicker(chat, selected, onDismiss) {
            selected = it
            if (it.isNotEmpty()) selecting = false else onDismiss()
        }
        return
    }
    var mode by remember { mutableStateOf("original") }
    var saving by remember { mutableStateOf(false) }
    var failure by remember(mode) { mutableStateOf<String?>(null) }
    var preview by remember(mode) { mutableStateOf<ModeImport?>(null) }
    LaunchedEffect(mode) {
        try {
            preview = withContext(Dispatchers.Default) {
                val content = chat.prepareContextCopy(selected, mode)
                val rows = content.messages.map { it.toModeMessage() }
                modeSequenceError(rows)?.let { error(it) }
                ModeImport(rows, content.omittedToolItems)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = (e.message ?: "无法保留原格式") + "。可选择转普通文本。"
        }
    }
    ContextSheet({ if (!saving) onDismiss() }) {
        Text("预览加入模式的内容", Modifier.padding(16.dp), style = MaterialTheme.typography.titleLarge)
        FlowRow(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("original" to "原样复制", "text" to "转普通文本", "merged" to "合并为用户消息").forEach { (key, label) ->
                FilterChip(mode == key, { mode = key }, label = { Text(label) }, enabled = !saving)
            }
        }
        val snapshot = preview
        LazyColumn(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (snapshot != null) {
                if (snapshot.omitted > 0) item { Text("已略过 ${snapshot.omitted} 项未配对或未结束的工具记录。") }
                if (snapshot.rows.isEmpty()) item { Text("没有可复制的内容") }
                items(snapshot.rows) { row ->
                    CardGroup {
                        item(headlineContent = { Text(contextRoleLabel(row.role)) }, supportingContent = { Text(previewParts(row.parts)) })
                    }
                }
            }
        }
        if (saving || (preview == null && failure == null)) LinearProgressIndicator(Modifier.fillMaxWidth())
        failure?.let { Text(it, Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.error) }
        Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(enabled = !saving, onClick = { selecting = true }) { Text("重新选择") }
            TextButton(enabled = !saving, onClick = onDismiss) { Text("取消") }
            Button(enabled = !saving && !snapshot?.rows.isNullOrEmpty(), onClick = {
                val rows = snapshot?.rows ?: return@Button
                saving = true
                scope.launch {
                    try {
                        onUse(copyModeAttachments(rows, files, draftFiles))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        failure = e.message ?: "复制失败"
                    } finally {
                        saving = false
                    }
                }
            }) { Text("加入模式草稿") }
        }
    }
}

// Copy validated references only after the user accepts the preview.
private suspend fun copyModeAttachments(
    rows: List<ModeMessage>,
    files: FilesManager,
    draft: ModeDraftFiles,
): List<ModeMessage> {
    if (rows.none { row -> row.parts.any { it.url.isNotEmpty() || it.resultParts.any { p -> p.url.isNotEmpty() } } }) {
        return rows
    }
    val staged = mutableListOf<android.net.Uri>()
    try {
        val owned = withContext(Dispatchers.IO) {
            copyPresetMessageFiles(rows.map { it.toEditorMessage() }) { url ->
                val file = files.createChatFilesByContents(listOf(url.toUri())).singleOrNull()
                    ?: error("无法复制附件，请检查原文件或转普通文本")
                staged += file
                file.toString()
            }.map { it.toModeMessage() }
        }
        draft.created.addAll(staged)
        staged.clear()
        return owned
    } finally {
        if (staged.isNotEmpty()) withContext(NonCancellable + Dispatchers.IO) { files.deleteChatFiles(staged) }
    }
}
