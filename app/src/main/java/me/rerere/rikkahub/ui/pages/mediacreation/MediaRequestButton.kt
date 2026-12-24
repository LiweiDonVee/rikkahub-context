package me.rerere.rikkahub.ui.pages.mediacreation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.provider.ParsedRequestBody
import me.rerere.ai.provider.SanitizedRequest
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Code
import me.rerere.rikkahub.data.model.MediaCreationDraft
import me.rerere.rikkahub.data.model.MediaCreationModelSelection
import me.rerere.rikkahub.data.model.MediaCreationParams
import me.rerere.rikkahub.data.model.RawMediaDraft
import me.rerere.rikkahub.data.model.parseRawMediaDraft
import me.rerere.rikkahub.service.MediaCreationService
import me.rerere.rikkahub.ui.components.context.ContextSheet
import me.rerere.rikkahub.ui.components.context.RequestBodyView
import me.rerere.rikkahub.ui.components.ui.ConnectedChoiceButtons
import me.rerere.rikkahub.ui.components.ui.ConnectedChoiceLabel
import okhttp3.MultipartBody
import okhttp3.RequestBody
import okio.Buffer
import org.koin.compose.koinInject

private data class MediaBody(val request: SanitizedRequest, val multipart: Boolean)

private fun RequestBody.utf8() = Buffer().use { buffer ->
    writeTo(buffer)
    buffer.readUtf8()
}

/** Multipart boundaries and temporary file names change at submission. Never read file parts as text. */
private fun RequestBody.review(): MediaBody {
    val text = if (this is MultipartBody) {
        val fields = linkedMapOf<String, MutableList<JsonElement>>()
        val fieldName = Regex("""(?:^|;\s*)name="([^"]+)"""")
        for (part in parts) {
            val disposition = part.headers?.get("Content-Disposition").orEmpty()
            val name = requireNotNull(fieldName.find(disposition)).groupValues[1]
            val element = if (disposition.contains("filename=", ignoreCase = true)) {
                buildJsonObject {
                    put("type", part.body.contentType().toString())
                    put("bytes", part.body.contentLength())
                }
            } else {
                JsonPrimitive(part.body.utf8())
            }
            fields.getOrPut(name) { mutableListOf() }.add(element)
        }
        JsonObject(fields.mapValues { (_, values) -> values.singleOrNull() ?: JsonArray(values) }).toString()
    } else utf8()
    return MediaBody(ParsedRequestBody(text).sanitized(), this is MultipartBody)
}

@Composable
internal fun MediaRequestButton(
    selection: MediaCreationModelSelection,
    params: MediaCreationParams,
    hasAssets: Boolean,
    draft: () -> MediaCreationDraft,
    onApply: (RawMediaDraft) -> Unit,
) {
    var open by remember(selection.model.id) { mutableStateOf(false) }
    IconButton(onClick = { open = true }) { Icon(HugeIcons.Code, "媒体请求 JSON") }
    if (!open) return
    val service: MediaCreationService = koinInject()
    val scope = rememberCoroutineScope()
    var importing by remember { mutableStateOf(false) }
    var source by remember { mutableStateOf("") }
    var parsed by remember { mutableStateOf<RawMediaDraft?>(null) }
    var parsing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var body by remember { mutableStateOf<MediaBody?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        if (hasAssets && selection.capabilities.requiresRemoteInputs) {
            notice = "此接口需要先上传素材才能获得请求中的链接。预览没有上传文件，可直接导入参数。"
            return@LaunchedEffect
        }
        try {
            val current = draft().copy(params = params)
            body = withContext(Dispatchers.IO) { service.previewBody(selection, current).review() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            notice = "暂时无法构建请求，请检查提示词、参数和素材。也可以直接导入 JSON。"
        }
    }
    fun parse() {
        val raw = source
        error = null
        parsing = true
        scope.launch {
            try {
                val result = withContext(Dispatchers.Default) {
                    parseRawMediaDraft(raw, params, selection, hasAssets)
                }
                if (source == raw) parsed = result
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalArgumentException) {
                error = e.message
            } catch (_: Exception) {
                error = "无法读取请求参数，请检查 JSON。"
            } finally {
                parsing = false
            }
        }
    }
    ContextSheet(onDismiss = { open = false }) {
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { open = false }) { Icon(HugeIcons.Cancel01, "关闭媒体请求") }
            Text("媒体请求", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            val ready = parsed
            if (importing && ready == null) {
                FilledTonalButton(enabled = !parsing && source.isNotBlank(), onClick = ::parse) { Text("预览导入") }
            } else if (importing && ready != null) {
                FilledTonalButton(onClick = {
                    onApply(ready)
                    open = false
                }) { Text("应用到草稿") }
            }
        }
        ConnectedChoiceButtons(listOf(false, true), importing, onSelect = { importing = it }) { value, active ->
            ConnectedChoiceLabel(if (value) "导入原始请求" else "查看请求", active)
        }
        Column(
            Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(16.dp).imePadding(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                "${selection.providerName} · ${selection.model.modelId}",
                style = MaterialTheme.typography.titleSmallEmphasized,
                color = MaterialTheme.colorScheme.primary,
            )
            val ready = parsed
            val shown = body
            when {
                importing && ready == null -> {
                    Text("只应用当前模型支持的提示词和生成参数，保留本机素材、模型和接口。")
                    if (parsing) LinearProgressIndicator(Modifier.fillMaxWidth())
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    RequestBodyView(source, readOnly = false, onChange = { source = it; error = null }, fileLabel = "media-request")
                }
                importing && ready != null -> {
                    TextButton(onClick = { parsed = null }) { Text("返回编辑") }
                    Text("提示词", style = MaterialTheme.typography.titleSmallEmphasized)
                    Text(ready.prompt ?: "保留当前提示词")
                    Text("生成参数", style = MaterialTheme.typography.titleSmallEmphasized)
                    Text(ready.params.summary(selection.model.kind).joinToString(" · ").ifEmpty { "按模型默认设置" })
                    for (warning in ready.warnings) Text(warning, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                shown != null -> {
                    Text(if (shown.multipart) {
                        "multipart/form-data · 表单摘要。文件仅展示类型和字节数，未上传。"
                    } else "首个生成请求的正文。预览不会提交生成任务。")
                    if (shown.request.redactedPaths.isNotEmpty()) Text("已隐藏认证字段。")
                    RequestBodyView(
                        shown.request.body,
                        readOnly = true,
                        onChange = {},
                        startRaw = true,
                        fileLabel = if (shown.multipart) "media-form" else "media-request",
                        readOnlyLabel = if (shown.multipart) "表单字段" else "原始正文",
                    )
                    TextButton(onClick = { source = shown.request.body; parsed = null; error = null; importing = true }) {
                        Text("用此正文导入")
                    }
                }
                notice != null -> Text(notice.orEmpty())
                else -> LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        }
    }
}
