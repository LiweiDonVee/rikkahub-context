package me.rerere.rikkahub.data.ai.coreassistant

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import kotlin.uuid.Uuid

// This ID owns one memory workspace across new chats, backup restores and model changes.
internal val CORE_ASSISTANT_ID = Uuid.parse("6e86689a-e1d6-4e53-b103-6ab06604b4b7")

internal fun coreField(
    description: String = "",
    type: String = "string",
    choices: List<String> = emptyList(),
): JsonObject = buildJsonObject {
    put("type", type)
    if (description.isNotEmpty()) put("description", description)
    if (choices.isNotEmpty()) put("enum", buildJsonArray { choices.forEach { add(it) } })
    if (type == "array") put("items", buildJsonObject { put("type", "string") })
}

internal fun coreTool(
    name: String,
    description: String,
    properties: JsonObject,
    required: List<String> = emptyList(),
    needsApproval: (JsonObject) -> Boolean = { false },
    execute: suspend (JsonObject) -> JsonElement,
): Tool = Tool(
    name = name,
    description = description,
    parameters = { InputSchema.Obj(properties, required) },
    needsApproval = { args -> args !is JsonObject || runCatching { needsApproval(args) }.getOrDefault(true) },
    execute = { args -> listOf(UIMessagePart.Text(execute(args.jsonObject).toString())) },
)
