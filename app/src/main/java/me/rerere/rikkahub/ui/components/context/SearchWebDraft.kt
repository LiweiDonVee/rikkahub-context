package me.rerere.rikkahub.ui.components.context

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import kotlin.uuid.Uuid

internal data class SearchWebDraft(
    val query: String,
    val answer: String,
    val items: List<SearchWebItem>,
    val images: List<String>,
    val hasResult: Boolean,
)

internal data class SearchWebItem(
    val title: String = "",
    val url: String = "",
    val text: String = "",
    val publishedDate: String = "",
    val highlights: List<String> = emptyList(),
    val id: String = Uuid.random().toString().take(6),
    // Original position survives reordering even when a legacy entry has no citation ID.
    val sourceIndex: Int? = null,
)

private fun JsonElement.stringValue(): String = jsonPrimitive.also { require(it.isString) }.content

private fun JsonObject.optionalString(key: String): String =
    get(key)?.takeUnless { it == JsonNull }?.stringValue().orEmpty()

private fun JsonObject.strings(key: String): List<String> =
    get(key)?.jsonArray?.map { it.stringValue() }.orEmpty()

private fun UIMessagePart.Tool.arguments() = Json.parseToJsonElement(input.ifBlank { "{}" }).jsonObject

private fun UIMessagePart.Tool.searchResult(): JsonObject? {
    if (output.isEmpty()) return null
    val part = requireNotNull(output.singleOrNull() as? UIMessagePart.Text)
    return part.text.takeIf { it.isNotBlank() }?.let { Json.parseToJsonElement(it).jsonObject }
}

internal fun UIMessagePart.Tool.searchWebDraft(): SearchWebDraft? {
    if (toolName != "search_web") return null
    return try {
        val query = arguments()["query"]?.stringValue().orEmpty()
        val result = searchResult()
        val items = result?.let { requireNotNull(it["items"]).jsonArray }.orEmpty()
        SearchWebDraft(
            query = query,
            answer = result?.optionalString("answer").orEmpty(),
            items = items.mapIndexed { index, element ->
                val item = element.jsonObject
                require(item.keys.any { it == "title" || it == "url" || it == "text" })
                item["index"]?.jsonPrimitive?.let {
                    require(!it.isString)
                    it.int
                }
                SearchWebItem(
                    title = item["title"]?.stringValue().orEmpty(),
                    url = item["url"]?.stringValue().orEmpty(),
                    text = item["text"]?.stringValue().orEmpty(),
                    publishedDate = item.optionalString("publishedDate"),
                    highlights = item.strings("highlights"),
                    id = item["id"]?.stringValue().orEmpty(),
                    sourceIndex = index,
                )
            },
            images = result?.strings("images").orEmpty(),
            hasResult = result != null,
        )
    } catch (_: IllegalArgumentException) {
        null // Keep malformed or provider-specific payloads in the generic editor.
    }
}

private fun List<String>.asStringArray() = JsonArray(map { JsonPrimitive(it) })

private fun SearchWebItem.toJson(source: JsonObject?, index: Int?): JsonObject {
    val fields = source.orEmpty().toMutableMap()
    if (source == null || title != source.optionalString("title")) fields["title"] = JsonPrimitive(title)
    if (source == null || url != source.optionalString("url")) fields["url"] = JsonPrimitive(url)
    if (source == null || text != source.optionalString("text")) fields["text"] = JsonPrimitive(text)
    if (source == null) fields["id"] = JsonPrimitive(id)
    if (index != null) fields["index"] = JsonPrimitive(index)
    if (publishedDate != source?.optionalString("publishedDate").orEmpty()) {
        fields["publishedDate"] = JsonPrimitive(publishedDate.ifEmpty { null })
    }
    if (highlights != source?.strings("highlights").orEmpty()) fields["highlights"] = highlights.asStringArray()
    return JsonObject(fields)
}

internal fun SearchWebDraft.applyTo(original: UIMessagePart.Tool): UIMessagePart.Tool {
    val args = original.arguments()
    val input = if (query == args.optionalString("query")) {
        original.input
    } else {
        JsonObject(args + ("query" to JsonPrimitive(query))).toString()
    }

    val result = original.searchResult()
    val output = if (!hasResult) {
        if (result == null) original.output else emptyList()
    } else {
        val oldItems = result?.get("items")?.jsonArray.orEmpty()
        val reindex = items.size != oldItems.size || items.indices.any { items[it].sourceIndex != it }
        val fields = result.orEmpty().toMutableMap()
        fields["items"] = JsonArray(items.mapIndexed { index, item ->
            val source = item.sourceIndex?.let { oldItems[it].jsonObject }
            item.toJson(source, if (reindex) index + 1 else null)
        })
        if (answer != result?.optionalString("answer").orEmpty()) fields["answer"] = JsonPrimitive(answer)
        if (images != result?.strings("images").orEmpty()) fields["images"] = images.asStringArray()
        if (fields == result) {
            original.output
        } else {
            val text = original.output.singleOrNull() as? UIMessagePart.Text
            listOf((text ?: UIMessagePart.Text("")).copy(text = JsonObject(fields).toString()))
        }
    }
    return if (input == original.input && output === original.output) {
        original
    } else {
        original.copy(input = input, output = output)
    }
}
