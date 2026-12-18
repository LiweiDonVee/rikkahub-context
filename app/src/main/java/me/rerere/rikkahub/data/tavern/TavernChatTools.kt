package me.rerere.rikkahub.data.tavern

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.TavernLegacyToolFloor
import me.rerere.ai.ui.TavernMessageSource
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.MessageNode
import kotlin.uuid.Uuid

private const val CALL_FIELDS = "tavern_call_fields"
private const val RESULT_FIELDS = "tavern_result_fields"
private const val RESULT_INDEX = "tavern_result_index"
private const val LEGACY_FIELDS = "tavern_legacy_fields"

internal fun readTavernChatRecords(
    records: Iterator<JsonObject>,
    readNode: (JsonObject, Int) -> MessageNode,
): List<MessageNode> {
    val nodes = mutableListOf<MessageNode>()
    val owners = mutableListOf<TavernToolOwner>()
    val pendingById = mutableMapOf<String, TavernPendingCall>()
    var previousRow: JsonObject? = null
    var index = 0
    while (records.hasNext()) {
        val row = records.next()
        val role = row.tavernRole()
        val calls = row.arr("tool_calls").orEmpty()
        val legacy = row.obj("extra")?.get("tool_invocations")
        require(
            "tool_calls" !in row || row.arr("tool_calls") != null
        ) { invalidTools(index, "tool_calls must be an array") }

        if (role == MessageRole.TOOL) {
            require(calls.isEmpty() && (legacy == null || legacy == JsonArray(emptyList()))) {
                invalidTools(index, "a tool result cannot also contain calls")
            }
            val id = row.str("tool_call_id")?.takeIf { it.isNotBlank() }
            val tool = id?.let(pendingById::remove)
            requireNotNull(tool) { invalidTools(index, "result needs exactly one preceding call") }
            val result = requireNotNull(row.str("mes")) { invalidTools(index, "result needs text") }
            tool.owner.tools[tool.position] = UIMessagePart.Tool(
                toolCallId = requireNotNull(id),
                toolName = tool.name,
                input = tool.parameters,
                output = listOf(UIMessagePart.Text(result)),
                metadata = buildJsonObject {
                    put(CALL_FIELDS, JsonObject(tool.raw - setOf("id", "name", "parameters")))
                    put(RESULT_FIELDS, JsonObject(row - setOf("mes", "tool_call_id")))
                    put(RESULT_INDEX, index)
                },
                toolBatchId = tool.owner.batchId,
            )
        } else if (legacy != null && legacy != JsonArray(emptyList())) {
            require(
                calls.isEmpty() && row.tavernExcluded() && row.primitive("is_user")?.booleanOrNull == false
            ) { invalidTools(index, "legacy invocations require a system record") }
            val invocations =
                requireNotNull(legacy as? JsonArray) { invalidTools(index, "legacy invocations must be an array") }
            val tools = readTavernLegacyTools(invocations, index)
            val standalone = previousRow == null || previousRow.tavernRole() != MessageRole.ASSISTANT ||
                previousRow.tavernExcluded() || "tool_calls" in previousRow
            if (standalone) {
                val assistant = JsonObject(row - setOf("role", "mes", "extra") + ("is_system" to JsonPrimitive(false)))
                nodes.add(readNode(assistant, index))
            }
            val owner = nodes.last()
            val floor = JsonObject(row + ("extra" to JsonObject(row.obj("extra").orEmpty() - "tool_invocations")))
            val message = owner.currentMessage
            nodes[nodes.lastIndex] = owner.replaceSelected(
                tools,
                requireNotNull(
                    message.tavernSource
                ).copy(legacyToolFloor = TavernLegacyToolFloor(index, floor, standalone)),
            )
        } else {
            nodes.add(readNode(row, index))
            if (calls.isNotEmpty()) {
                require(role == MessageRole.ASSISTANT) { invalidTools(index, "calls require an assistant record") }
                val owner = TavernToolOwner(nodes.lastIndex, index, MutableList(calls.size) { null })
                owners.add(owner)
                calls.forEachIndexed { position, value ->
                    val raw = requireNotNull(value as? JsonObject) { invalidTools(index, "invalid assistant call") }
                    val id = raw.requiredToolText("id", index)
                    val call =
                        TavernPendingCall(
                            owner,
                            position,
                            raw.requiredToolText("name", index),
                            raw.requiredToolText("parameters", index),
                            raw
                        )
                    require(
                        pendingById.putIfAbsent(id, call) == null
                    ) { invalidTools(index, "duplicate unresolved call ID") }
                }
            }
        }
        previousRow = row
        index++
    }
    require(pendingById.isEmpty()) {
        invalidTools(pendingById.values.first().owner.recordIndex, "call has no matching result")
    }
    owners.forEach { owner ->
        val node = nodes[owner.nodeIndex]
        nodes[owner.nodeIndex] =
            node.replaceSelected(owner.tools.map { requireNotNull(it) }, node.currentMessage.tavernSource)
    }
    return nodes
}

private fun readTavernLegacyTools(invocations: JsonArray, index: Int): List<UIMessagePart.Tool> {
    val batch = Uuid.random()
    val ids = mutableSetOf<String>()
    return invocations.map { value ->
        val raw = requireNotNull(value as? JsonObject) { invalidTools(index, "invalid legacy invocation") }
        val id = raw.requiredToolText("id", index)
        require(ids.add(id)) { invalidTools(index, "duplicate legacy call ID") }
        val parameter = requireNotNull(raw["parameters"]) { invalidTools(index, "legacy call needs parameters") }
        val result = raw["result"]
        UIMessagePart.Tool(
            toolCallId = id,
            toolName = raw.requiredToolText("name", index),
            input = parameter.strictString() ?: parameter.toString(),
            output = listOf(UIMessagePart.Text(result.strictString() ?: result?.toString().orEmpty())),
            metadata = buildJsonObject {
                put(LEGACY_FIELDS, raw)
            },
            toolBatchId = batch,
        )
    }
}

private fun MessageNode.replaceSelected(
    tools: List<UIMessagePart.Tool>,
    source: TavernMessageSource?,
): MessageNode = copy(
    messages = messages.mapIndexed { index, message ->
        if (index == selectIndex) message.copy(parts = message.parts + tools, tavernSource = source) else message
    },
)

private fun JsonObject.requiredToolText(key: String, index: Int): String =
    requireNotNull(str(key)?.takeIf { key == "parameters" || it.isNotBlank() }) {
        invalidTools(index, "call needs a $key string")
    }

private fun invalidTools(index: Int, reason: String): String =
    "Invalid Tavern tool history at message " + (index + 1) + ". " + reason.replaceFirstChar(Char::uppercaseChar) + "."

private class TavernToolOwner(
    val nodeIndex: Int,
    val recordIndex: Int,
    val tools: MutableList<UIMessagePart.Tool?>,
) {
    val batchId = Uuid.random()
}

private class TavernPendingCall(
    val owner: TavernToolOwner,
    val position: Int,
    val name: String,
    val parameters: String,
    val raw: JsonObject,
)

internal data class TavernDeferredRow(val index: Int, val row: JsonObject)
internal data class TavernToolRows(val owner: JsonObject, val results: List<TavernDeferredRow>)

internal fun writeTavernCanonicalToolRows(
    owner: JsonObject,
    tools: List<UIMessagePart.Tool>,
): TavernToolRows {
    val ids = mutableSetOf<String>()
    val calls = mutableListOf<JsonObject>()
    val results = tools.map { tool ->
        val id = tool.toolCallId.takeIf { it.isNotBlank() && ids.add(it) } ?: Uuid.random().toString()
        calls.add(buildJsonObject {
            tool.metadata?.obj(CALL_FIELDS)?.forEach { (key, value) -> put(key, value) }
            put("id", id)
            put("name", tool.toolName)
            put("parameters", tool.input)
        })
        val result = buildJsonObject {
            val raw = tool.metadata?.obj(RESULT_FIELDS)
            if (raw == null) {
                put("role", "tool")
                put("name", tool.toolName)
                put("is_user", false)
                put("is_system", true)
                put("error", false)
                owner["send_date"]?.let { put("send_date", it) }
            } else {
                raw.forEach { (key, value) -> put(key, value) }
            }
            put("tool_call_id", id)
            put("mes", tool.tavernResult())
        }
        TavernDeferredRow(tool.metadata?.primitive(RESULT_INDEX)?.intOrNull ?: -1, result)
    }
    return TavernToolRows(JsonObject(owner + ("tool_calls" to JsonArray(calls))), results)
}

internal fun writeTavernLegacyToolFloor(
    record: JsonObject,
    tools: List<UIMessagePart.Tool>,
): JsonObject {
    val invocations = tools.map { tool ->
        val raw = tool.metadata?.obj(LEGACY_FIELDS).orEmpty()
        val arguments = raw["parameters"]?.takeIf { (it.strictString() ?: it.toString()) == tool.input }
            ?: JsonPrimitive(tool.input)
        val result = tool.tavernResult()
        buildJsonObject {
            raw.forEach { (key, value) -> put(key, value) }
            put("id", tool.toolCallId)
            put("name", tool.toolName)
            put("parameters", arguments)
            val original = raw["result"]
            if ((original.strictString() ?: original?.toString().orEmpty()) != result) put("result", result)
        }
    }
    val extra = JsonObject(record.obj("extra").orEmpty() + ("tool_invocations" to JsonArray(invocations)))
    return JsonObject(record + ("extra" to extra))
}

private fun UIMessagePart.Tool.tavernResult(): String =
    output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
