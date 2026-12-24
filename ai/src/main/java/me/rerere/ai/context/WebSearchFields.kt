package me.rerere.ai.context

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.ui.ServerToolMetadata
import me.rerere.ai.ui.ServerToolProtocol
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.ai.ui.toMetadata

data class WebSearchField(
    val label: String,
    val value: String,
    val isResult: Boolean,
    val group: Int? = null,
)

fun UIMessagePart.ServerTool.webSearchFields(): List<WebSearchField> = buildList {
    mapWebSearchFields { field ->
        add(field)
        field.value
    }
}

/** Values follow webSearchFields() order on this exact part. No original metadata is mutated. */
fun UIMessagePart.ServerTool.withWebSearchValues(values: List<String>): UIMessagePart.ServerTool {
    var index = 0
    val edited = mapWebSearchFields {
        require(index < values.size)
        values[index++]
    }
    require(index == values.size)
    return edited
}

// Read the same blocks that each request builder replays. In particular, streamed Claude calls
// may still have an empty original input, whereas Responses replays the entire original item.
private fun UIMessagePart.ServerTool.mapWebSearchFields(
    transform: (WebSearchField) -> String,
): UIMessagePart.ServerTool {
    if (!isFinished) return this
    val raw = metadataAs<ServerToolMetadata>()
    val call = raw?.call
    val result = raw?.result
    val editor = SearchEditor(transform)
    var newCall = call
    var newResult = result
    val newInput: JsonElement?
    val newOutput: JsonElement?
    when (raw?.protocol) {
        ServerToolProtocol.OPENAI_RESPONSES -> {
            if (toolName != "web_search" || call == null) return this
            val action = call["action"]
            val outputKey = if ("output" in call) "output" else "result"
            if (action != null) {
                newInput = editor.input(action)
                newCall = call.replacing("action", newInput)
            } else {
                // Some compatible providers send query fields directly on the item.
                val updated = editor.input(call) as JsonObject
                newCall = updated
                newInput = (input as? JsonObject)?.let { original ->
                    JsonObject(original.mapValues { (key, value) -> updated[key] ?: value })
                } ?: input
            }
            newOutput = editor.results(call[outputKey])
            newCall = newCall.replacing(outputKey, newOutput)
        }
        ServerToolProtocol.ANTHROPIC_MESSAGES -> {
            if (toolName != "web_search") return this
            newInput = editor.input(input ?: call?.get("input"))
            newOutput = editor.results(if (result != null) result["content"] else output)
            newCall = call?.replacing("input", newInput)
            newResult = result?.replacing("content", newOutput)
        }
        ServerToolProtocol.GOOGLE_INTERACTIONS -> {
            if (toolName != "google_search" || call == null || result == null) return this
            newInput = editor.input(call["arguments"])
            newOutput = editor.results(result["result"])
            newCall = call.replacing("arguments", newInput)
            newResult = result.replacing("result", newOutput)
        }
        ServerToolProtocol.GOOGLE_GENERATE_CONTENT -> {
            if (toolName != "GOOGLE_SEARCH_WEB" || call == null || result == null) return this
            val request = call["toolCall"] as? JsonObject ?: return this
            val response = result["toolResponse"] as? JsonObject ?: return this
            newInput = editor.input(request["args"])
            newOutput = editor.results(response["response"])
            newCall = call.replacing("toolCall", request.replacing("args", newInput))
            newResult = result.replacing("toolResponse", response.replacing("response", newOutput))
        }
        ServerToolProtocol.DEEPSEEK_EXPORT -> {
            if (toolName != "search" || output !is JsonObject) return this
            // The importer stores the complete fragment in output, including the original queries.
            val fragment = editor.input(output, includeSources = false) as JsonObject
            newInput = (input as? JsonObject)?.let { original ->
                JsonObject(original.mapValues { (key, value) -> fragment[key] ?: value })
            } ?: input
            newOutput = editor.results(fragment)
        }
        null -> {
            if (toolName != "web_search" || metadata?.containsKey("server_tool_protocol") == true) return this
            newInput = editor.input(input)
            newOutput = editor.results(output)
        }
        else -> return this
    }
    if (!editor.changed) return this
    return copy(
        input = newInput,
        output = newOutput,
        metadata = if (raw == null) {
            metadata
        } else {
            JsonObject(
                metadata.orEmpty() + raw.copy(call = newCall, result = newResult).toMetadata()
            )
        },
    )
}

private fun JsonObject.replacing(key: String, value: JsonElement?): JsonObject =
    if (value == null || this[key] == value) this else JsonObject(this + (key to value))

private class SearchEditor(private val transform: (WebSearchField) -> String) {
    var changed = false
    private var group = 0

    private fun text(value: JsonElement, label: String, number: Int? = null): JsonElement {
        if (value !is JsonPrimitive || !value.isString) return value
        val updated = transform(WebSearchField(label, value.content, number != null, number))
        if (updated == value.content) return value
        changed = true
        return JsonPrimitive(updated)
    }

    fun input(value: JsonElement?, includeSources: Boolean = true): JsonElement? {
        if (value !is JsonObject) return value
        var edited: JsonObject = value
        value["query"]?.let { edited = edited.replacing("query", text(it, "查询词")) }
        (value["queries"] as? JsonArray)?.let { queries ->
            var index = 0
            edited = edited.replacing("queries", JsonArray(queries.map { query ->
                // DeepSeek Responses embeds a call identifier as a trailing pseudo-query.
                if (query is JsonPrimitive && query.content.startsWith("ws_call_id=")) {
                    query
                } else {
                    text(query, "查询词 ${++index}")
                }
            }))
        }
        if (includeSources) value["sources"]?.let { edited = edited.replacing("sources", results(it)) }
        return edited
    }

    fun results(value: JsonElement?): JsonElement? = when (value) {
        is JsonArray -> JsonArray(value.map { results(it) ?: it })
        is JsonObject -> {
            val number by lazy { ++group }
            JsonObject(value.mapValues { (key, item) ->
                when (key) {
                    "title" -> text(item, "标题", number)
                    "url", "uri", "link" -> text(item, "链接", number)
                    "snippet", "description", "summary" -> text(item, "摘要", number)
                    "text", "content", "search_suggestions" ->
                        if (item is JsonPrimitive) text(item, "内容", number) else results(item) ?: item
                    "results", "sources", "items", "web" -> results(item) ?: item
                    else -> item
                }
            })
        }
        is JsonPrimitive -> text(value, "内容", ++group)
        null -> null
    }
}
