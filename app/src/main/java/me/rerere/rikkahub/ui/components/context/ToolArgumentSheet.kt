package me.rerere.rikkahub.ui.components.context

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.ui.components.ui.CardGroup

@Composable
internal fun ToolArgumentSheet(
    tool: Tool,
    initialJson: String,
    onDismiss: () -> Unit,
    onApply: (String) -> Unit,
) {
    val schema = remember(tool) { runCatching { tool.parameters() as? InputSchema.Obj }.getOrNull() }
    val original = remember(initialJson) {
        runCatching { Json.parseToJsonElement(initialJson.ifBlank { "{}" }) as? JsonObject }.getOrNull()
    }
    val edits = remember(tool, initialJson) { mutableStateMapOf<String, String?>() }
    var error by remember(tool, initialJson) { mutableStateOf<String?>(null) }
    ContextSheet(onDismiss) {
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onDismiss) { Text("取消") }
            Text("填写参数", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            FilledTonalButton(
                enabled = original != null && schema != null,
                onClick = {
                    if (original != null && schema != null) {
                        runCatching { mergeToolArguments(schema, original, edits) }
                            .onFailure { error = it.message }
                            .onSuccess { onApply(it.toString()) }
                    }
                },
            ) { Text("应用参数") }
        }
        error?.let { Text(it, Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.error) }
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(tool.name, style = MaterialTheme.typography.titleSmallEmphasized)
            when {
                original == null -> Text("原参数不是有效的 JSON 对象，请返回手写修改。")
                schema == null -> Text("工具未提供参数定义，请返回手写。")
                schema.properties.isEmpty() -> Text("此工具没有声明参数。")
                else -> {
                    val extra = original.keys - schema.properties.keys
                    if (extra.isNotEmpty()) Text("保留其他参数：${extra.joinToString()}")
                    CardGroup {
                        schema.properties.forEach { (name, definition) ->
                            formItem {
                                val field = ArgumentField(definition)
                                val value = if (name in edits) edits[name] else original[name]?.let(field::display)
                                ArgumentInput(name, field, name in schema.required.orEmpty(), value) {
                                    edits[name] = it
                                    error = null
                                }
                            }
                        }
                    }
                }
            }
            TextButton(onClick = onDismiss) { Text("返回手写 JSON") }
        }
    }
}

@Composable
private fun ArgumentInput(
    name: String,
    field: ArgumentField,
    required: Boolean,
    value: String?,
    update: (String?) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(name, Modifier.weight(1f), style = MaterialTheme.typography.titleSmallEmphasized)
        if (required) Text("必填", color = MaterialTheme.colorScheme.primary)
        if (value != null) TextButton(onClick = { update(null) }) { Text("移除") }
    }
    field.description?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    if (field.options.isEmpty()) {
        OutlinedTextField(
            value = value.orEmpty(),
            onValueChange = update,
            modifier = Modifier.fillMaxWidth(),
            label = { Text("$name · ${field.label}") },
            maxLines = 6,
        )
    } else {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            field.options.forEach { option ->
                FilterChip(
                    selected = value == option.toString(),
                    onClick = { update(option.toString()) },
                    label = { Text((option as? JsonPrimitive)?.content ?: option.toString()) },
                )
            }
        }
        if (value != null && field.options.none { it.toString() == value }) Text("原值：$value")
    }
}

private class ArgumentField(definition: JsonElement) {
    private val spec = definition as? JsonObject
    private val type = (spec?.get("type") as? JsonPrimitive)?.content
    val description = (spec?.get("description") as? JsonPrimitive)?.content
    val options: List<JsonElement> = spec?.get("enum") as? JsonArray
        ?: if (type == "boolean") listOf(JsonPrimitive(true), JsonPrimitive(false)) else emptyList()
    val label = when (type) {
        "string" -> "文本"
        "integer" -> "整数"
        "number" -> "数字"
        "array" -> "JSON 数组"
        "object" -> "JSON 对象"
        else -> "JSON"
    }

    fun display(value: JsonElement): String =
        if (type == "string" && options.isEmpty() && value is JsonPrimitive && value.isString) {
            value.content
        } else {
            value.toString()
        }

    fun parse(name: String, text: String): JsonElement {
        if (type == "string" && options.isEmpty()) return JsonPrimitive(text)
        val value = runCatching { Json.parseToJsonElement(text) }.getOrNull()
        require(value != null) { "$name 需要有效的$label" }
        val valid = when (type) {
            "integer" -> value is JsonPrimitive && !value.isString && integer.matches(value.content)
            "number" -> value is JsonPrimitive && !value.isString && number.matches(value.content)
            "array" -> value is JsonArray
            "object" -> value is JsonObject
            "boolean" -> value is JsonPrimitive && !value.isString && value.booleanOrNull != null
            "string" -> value is JsonPrimitive && value.isString
            else -> true
        }
        require(valid && (options.isEmpty() || value in options)) { "$name 的值不符合参数定义（$label）" }
        return value
    }

    companion object {
        private val integer = Regex("-?(0|[1-9][0-9]*)")
        private val number = Regex("-?(0|[1-9][0-9]*)([.][0-9]+)?([eE][+-]?[0-9]+)?")
    }
}

// An absent edit keeps the original JSON value verbatim. A null edit explicitly removes the key.
internal fun mergeToolArguments(
    schema: InputSchema.Obj,
    original: JsonObject,
    edits: Map<String, String?>,
): JsonObject {
    val result = original.toMutableMap()
    edits.forEach { (name, text) ->
        if (text == null) result.remove(name)
        else result[name] = ArgumentField(schema.properties.getValue(name)).parse(name, text)
    }
    schema.required.orEmpty().forEach { require(it in result) { "请填写必填参数 $it" } }
    return JsonObject(result)
}
