package me.rerere.rikkahub.ui.pages.assistant.detail

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.ParsedRequestBody
import me.rerere.ai.util.mergeCustomBody
import me.rerere.rikkahub.ui.components.context.ContextSheet
import me.rerere.rikkahub.ui.components.context.RequestBodyView
import me.rerere.rikkahub.ui.components.ui.CardGroup

// These come from the current turn, not from a reusable set of parameters.
private val turnFields = setOf(
    "messages", "input", "contents", "prompt", "model", "stream", "streamoptions",
    "system", "systemprompt", "systeminstruction", "systeminstructions", "instructions",
    "tools", "toolchoice", "toolconfig", "functions", "functioncall", "previousresponseid",
    "conversation", "previousinteractionid", "promptcachekey", "cachedcontent", "headers", "requestheaders", "extraheaders",
)

private fun String.fieldName() = lowercase().filter(Char::isLetterOrDigit)

private val credentialFields = setOf(
    "auth", "authentication", "token", "bearertoken", "idtoken", "authtoken", "xauthtoken",
    "secret", "secretkey", "accesskey", "accesskeyid", "secretaccesskey", "privatekey",
    "credential", "credentials", "sessiontoken", "sessionid", "bearer",
)

private val jsonLiteral = Regex("""true|false|null|-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?""")

private fun JsonElement.containsCredential(key: String = ""): Boolean {
    val name = key.fieldName()
    if (name in credentialFields || name.endsWith("apikey")) return true
    return when (this) {
        is JsonObject -> any { (childKey, value) -> value.containsCredential(childKey) }
        is JsonArray -> any { it.containsCredential() }
        is JsonPrimitive -> {
            // JsonElement can retain bare literals. Don't persist an unquoted string as JSON.
            require(isString || jsonLiteral.matches(content))
            isString && content.trimStart().startsWith("Bearer ", ignoreCase = true)
        }
    }
}

internal class BodyParameters(raw: String, importing: Boolean) {
    val fields: JsonObject
    val skipped: Int

    init {
        val request = ParsedRequestBody(raw)
        val root = request.root as? JsonObject ?: error("Expected a request object")
        // Drop whole parameters, never replace nested credentials with a literal "[REDACTED]".
        val sensitive = request.sanitized().redactedPaths.mapTo(mutableSetOf()) {
            it.removePrefix("/").substringBefore('/').replace("~1", "/").replace("~0", "~")
        }
        fields = JsonObject(root.filter { (key, value) ->
            key.isNotBlank() && key !in sensitive && (!importing || key.fieldName() !in turnFields) &&
                !value.containsCredential(key)
        })
        skipped = root.size - fields.size
    }

    fun merge(existing: List<CustomBody>, selected: Set<String>): List<CustomBody> {
        val pending = fields.filterKeys { it in selected }.toMutableMap()
        return buildList {
            for (body in existing) {
                if (body.key !in selected || body.key !in fields) add(body)
                else pending.remove(body.key)?.let { add(CustomBody(body.key, it)) }
            }
            pending.forEach { (key, value) -> add(CustomBody(key, value)) }
        }
    }
}

private enum class BodyPage { View, Import, Select }

@Composable
internal fun RawBodyParameters(bodies: List<CustomBody>, onUpdate: (List<CustomBody>) -> Unit) {
    var page by remember { mutableStateOf<BodyPage?>(null) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton(onClick = { page = BodyPage.Import }) { Text("从 JSON 导入") }
        TextButton(onClick = { page = BodyPage.View }, enabled = bodies.isNotEmpty()) { Text("查看 JSON") }
    }
    val current = page ?: return
    val close = { page = null }
    ContextSheet(close) {
        var draft by remember { mutableStateOf("") }
        var selection by remember { mutableStateOf(emptySet<String>()) }
        var preview by remember { mutableStateOf<BodyParameters?>(null) }
        var error by remember { mutableStateOf(false) }
        var working by remember { mutableStateOf(false) }
        val scope = rememberCoroutineScope()
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            TextButton(onClick = close) { Text(if (current == BodyPage.View) "关闭" else "取消") }
            when (current) {
                BodyPage.View -> Text("自定义请求体", style = MaterialTheme.typography.titleSmallEmphasized)
                BodyPage.Import -> Button(
                    enabled = !working && draft.isNotBlank(),
                    onClick = {
                        val source = draft
                        working = true
                        scope.launch {
                            try {
                                val parsed = withContext(Dispatchers.Default) {
                                    runCatching { BodyParameters(source, importing = true) }.getOrNull()
                                }
                                if (source == draft) {
                                    preview = parsed
                                    error = parsed == null
                                    if (parsed != null) page = BodyPage.Select
                                }
                            } finally {
                                working = false
                            }
                        }
                    },
                ) { Text(if (working) "正在解析…" else "选择字段") }
                BodyPage.Select -> {
                    TextButton(onClick = { page = BodyPage.Import }) { Text("返回编辑") }
                    Button(
                        enabled = selection.isNotEmpty(),
                        onClick = {
                            onUpdate(checkNotNull(preview).merge(bodies, selection))
                            close()
                        },
                    ) { Text("导入所选") }
                }
            }
        }
        Column(
            Modifier.padding(horizontal = 16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            when (current) {
                BodyPage.View -> {
                    val data = remember(bodies) {
                        runCatching {
                            BodyParameters(JsonObject(emptyMap()).mergeCustomBody(bodies).toString(), importing = false)
                        }.getOrNull()
                    }
                    if (data == null) {
                        Text("请先修正参数中的无效 JSON", color = MaterialTheme.colorScheme.error)
                    } else {
                        if (data.skipped > 0) Text("已隐藏含认证字段的参数（${data.skipped} 项）")
                        RequestBodyView(
                            body = data.fields.toString(),
                            readOnly = true,
                            onChange = {},
                            startRaw = true,
                            fileLabel = "parameters",
                        )
                    }
                }
                BodyPage.Import -> {
                    Text("粘贴请求体 JSON 或打开文件。下一步可选择要保存的参数。")
                    if (error) Text("请输入有效的 JSON 对象", color = MaterialTheme.colorScheme.error)
                    RequestBodyView(
                        body = draft,
                        readOnly = false,
                        onChange = {
                            draft = it
                            error = false
                            selection = emptySet()
                        },
                    )
                }
                BodyPage.Select -> {
                    val data = checkNotNull(preview)
                    if (data.skipped > 0) Text("已跳过对话、请求控制或敏感字段等 ${data.skipped} 项")
                    Text(if (data.fields.isEmpty()) "没有可导入的参数" else "只保存勾选的参数。同名参数将整体替换。")
                    CardGroup {
                        data.fields.forEach { (key, value) ->
                            item(
                                onClick = {
                                    selection = if (key in selection) selection - key else selection + key
                                },
                                leadingContent = { Checkbox(checked = key in selection, onCheckedChange = null) },
                                headlineContent = { Text(key) },
                                supportingContent = {
                                    Text(value.toString(), maxLines = 3, overflow = TextOverflow.Ellipsis)
                                },
                                trailingContent = {
                                    if (bodies.any { it.key == key }) Text("覆盖")
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}
