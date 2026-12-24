package me.rerere.rikkahub.ui.components.context

import android.content.ClipData
import android.os.PersistableBundle
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ClipboardPaste
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.FloppyDisk
import me.rerere.hugeicons.stroke.FolderOpen

/** No automatic clipboard reads. File transfer carries the full string, including whitespace. */
@Composable
internal fun RequestBodyActions(
    body: String,
    readOnly: Boolean,
    fileLabel: String,
    onLoad: (String) -> Unit,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var working by remember { mutableStateOf(false) }
    fun report(text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
    fun runAction(failure: String, work: suspend () -> Unit) {
        if (working) return
        working = true
        scope.launch {
            try {
                work()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                report(failure)
            } finally {
                working = false
            }
        }
    }
    val load = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && !readOnly) runAction("读取失败，请选择 UTF-8 编码的 JSON 文件") {
            val text = withContext(Dispatchers.IO) {
                checkNotNull(context.contentResolver.openInputStream(uri)).use {
                    java.io.InputStreamReader(it, Charsets.UTF_8.newDecoder()).readText().removePrefix("\uFEFF")
                }
            }
            onLoad(text)
        }
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) runAction("写入失败，请检查保存位置") {
            withContext(Dispatchers.IO) {
                checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).bufferedWriter().use { it.write(body) }
            }
            report("已保存 JSON 文件")
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (!readOnly) {
            IconButton(enabled = !working, onClick = {
                runAction("无法读取剪贴板中的文本") {
                    val text = clipboard.getClipEntry()?.clipData?.getItemAt(0)?.text
                    if (text == null) report("剪贴板中没有文本") else onLoad(text.toString().removePrefix("\uFEFF"))
                }
            }) { Icon(HugeIcons.ClipboardPaste, "粘贴 JSON", Modifier.size(20.dp)) }
            IconButton(enabled = !working, onClick = { load.launch(arrayOf("*/*")) }) {
                Icon(HugeIcons.FolderOpen, "打开 JSON 文件", Modifier.size(20.dp))
            }
        }
        if (body.isNotEmpty()) {
            IconButton(enabled = !working, onClick = {
                runAction("无法复制完整正文，请保存为 JSON 文件") {
                    val clip = ClipData.newPlainText(fileLabel, body)
                    clip.description.extras = PersistableBundle().apply {
                        putBoolean("android.content.extra.IS_SENSITIVE", true)
                    }
                    clipboard.setClipEntry(ClipEntry(clip))
                    report("已复制完整正文")
                }
            }) { Icon(HugeIcons.Copy01, "复制完整正文", Modifier.size(20.dp)) }
            IconButton(enabled = !working, onClick = { save.launch("$fileLabel.json") }) {
                Icon(HugeIcons.FloppyDisk, "保存 JSON 文件", Modifier.size(20.dp))
            }
        }
        if (working) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
    }
}

// Limit the text laid out in one frame, never the body used for parsing, sending, copying or saving.
@Composable
internal fun RequestTextField(body: String, readOnly: Boolean, onChange: (String) -> Unit) {
    val pageSize = 32 * 1024
    var page by remember { mutableIntStateOf(0) }
    val paged = body.length > pageSize
    val pages = (body.length - 1).coerceAtLeast(0) / pageSize + 1
    val current = page.coerceIn(0, pages - 1)
    fun boundary(offset: Int): Int {
        val index = offset.coerceAtMost(body.length)
        return if (index in 1 until body.length && body[index].isLowSurrogate()) index - 1 else index
    }
    val start = boundary(current * pageSize)
    val end = boundary((current + 1) * pageSize)
    val value = if (paged) body.substring(start, end) else body
    if (paged) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(enabled = current > 0, onClick = { page = current - 1 }) { Text("上一段") }
            Text("第 ${current + 1} / $pages 段 · ${body.length} 字符", style = MaterialTheme.typography.labelMedium)
            TextButton(enabled = current + 1 < pages, onClick = { page = current + 1 }) { Text("下一段") }
        }
    }
    key(current) {
        TextField(
            value = value,
            onValueChange = { next -> onChange(if (paged) body.replaceRange(start, end, next) else next) },
            readOnly = readOnly,
            placeholder = { if (!readOnly) Text("粘贴 JSON 或打开文件") },
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            minLines = if (paged) 8 else 12,
            maxLines = 26,
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
        )
    }
}
