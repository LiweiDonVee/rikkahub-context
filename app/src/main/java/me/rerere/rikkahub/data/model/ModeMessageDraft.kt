package me.rerere.rikkahub.data.model

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.context.webSearchFields
import me.rerere.ai.context.withUserReasoning
import me.rerere.ai.context.withWebSearchValues
import me.rerere.ai.provider.providers.openai.toOpenAIServerTool
import me.rerere.ai.ui.ServerToolMetadata
import me.rerere.ai.ui.ServerToolProtocol
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.ai.ui.toMetadata
import kotlin.uuid.Uuid

/** The editor owns transient message, batch and call IDs. Keep all placeholders literal. */
internal fun ModeMessage.toEditorMessage() = UIMessage(
    role = role,
    parts = renderModeParts(callId = { Uuid.random().toString() }),
)

internal fun UIMessage.toModeMessage() = ModeMessage(
    role = role,
    parts = parts.mapIndexed { index, part ->
        if (part is UIMessagePart.ServerTool) return@mapIndexed part.toModeSearch()
        if (part !is UIMessagePart.Tool) return@mapIndexed part.toModeContent()
        val previous = parts.getOrNull(index - 1) as? UIMessagePart.Tool
        val results = part.output.map { it.toModeContent(keepSkill = part.toolName == "use_skill") }
        val single = results.singleOrNull()?.takeIf { it.kind == ModePartKind.TEXT }
        ModePart(
            kind = ModePartKind.TOOL,
            toolName = part.toolName,
            arguments = part.input,
            // Adjacent legacy calls without batch IDs share one step, just as in toolStepIndices.
            parallel = previous != null && previous.toolBatchId == part.toolBatchId,
            result = single?.text.orEmpty(),
            resultParts = if (single == null) results else emptyList(),
            skillName = single?.skillName,
            skillPath = single?.skillPath,
        )
    },
)

private fun UIMessagePart.ServerTool.toModeSearch(): ModePart {
    require(isFinished && toolName == "web_search") { "模式仅支持已结束的服务端网页搜索" }
    val raw = requireNotNull(metadataAs<ServerToolMetadata>()) { "缺少服务端搜索协议记录" }
    val call = requireNotNull(raw.call)
    val cleaned = when (raw.protocol) {
        ServerToolProtocol.OPENAI_RESPONSES -> {
            val keys = setOf("type", "status", "action", "query", "queries", "sources", "output", "result", "error")
            val item = JsonObject(call.filterKeys { it in keys })
            val action = item["action"] as? JsonObject
            val fields = action ?: item
            // DeepSeek Responses may also embed the original ID in queries or an open_page URL.
            val clean = JsonObject(fields.mapValues { (key, value) ->
                when {
                    key == "queries" && value is JsonArray -> JsonArray(value.filterNot {
                        it is JsonPrimitive && it.content.startsWith("ws_call_id=")
                    })
                    key == "url" && value is JsonPrimitive && value.isString ->
                        JsonPrimitive(value.content.substringBefore("#ws_call_id="))
                    else -> value
                }
            })
            raw.copy(call = if (action == null) clean else JsonObject(item + ("action" to clean)))
        }
        ServerToolProtocol.ANTHROPIC_MESSAGES -> {
            val result = requireNotNull(raw.result) { "缺少服务端搜索结果" }
            require(call["id"] != null && call["id"] == result["tool_use_id"]) { "服务端搜索结果与调用不匹配" }
            // Streamed calls may have an empty initial input. Use the same final input as ClaudeProvider.
            raw.copy(
                call = buildJsonObject {
                    put("type", call.getValue("type"))
                    put("name", call.getValue("name"))
                    put("input", input ?: call.getValue("input"))
                    (call["caller"] as? JsonObject)?.takeIf { it["type"] == JsonPrimitive("direct") }?.let {
                        put("caller", buildJsonObject { put("type", "direct") })
                    }
                },
                result = JsonObject(result.filterKeys { it in setOf("type", "content", "is_error") }),
            )
        }
        else -> error("模式仅支持 Responses 或 Claude 的服务端搜索")
    }
    return ModePart(kind = ModePartKind.SERVER_SEARCH, serverSearch = cleaned)
}

internal fun ModePart.renderServerSearch(id: String): UIMessagePart.ServerTool {
    val raw = requireNotNull(serverSearch)
    val call = requireNotNull(raw.call)
    require("id" !in call && "call_id" !in call)
    val numbered = JsonObject(call + ("id" to JsonPrimitive(id)))
    return when (raw.protocol) {
        ServerToolProtocol.OPENAI_RESPONSES -> {
            require(call["type"] == JsonPrimitive("web_search_call") && raw.result == null)
            numbered.toOpenAIServerTool().also { require(it.isFinished) }
        }
        ServerToolProtocol.ANTHROPIC_MESSAGES -> {
            require(call["type"] == JsonPrimitive("server_tool_use") && call["name"] == JsonPrimitive("web_search"))
            val result = requireNotNull(raw.result)
            require(result["type"] == JsonPrimitive("web_search_tool_result") && "tool_use_id" !in result)
            val content = requireNotNull(result["content"]?.takeUnless { it == JsonNull })
            val failed = result["is_error"] == JsonPrimitive(true) ||
                (content as? JsonObject)?.get("type") == JsonPrimitive("web_search_tool_result_error")
            UIMessagePart.ServerTool(
                toolCallId = id,
                toolName = "web_search",
                input = call.getValue("input") as JsonObject,
                output = content,
                status = if (failed) ServerToolStatus.FAILED else ServerToolStatus.COMPLETED,
                metadata = raw.copy(
                    call = numbered,
                    result = JsonObject(result + ("tool_use_id" to JsonPrimitive(id))),
                ).toMetadata(),
            )
        }
        else -> error("不支持此服务端搜索协议")
    }
}

private fun UIMessagePart.toModeContent(keepSkill: Boolean = false): ModePart {
    fun marker(key: String) = if (keepSkill) {
        (metadata?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
    } else {
        null
    }
    val content = when (this) {
        is UIMessagePart.Text -> ModePart(
            text = text,
            skillName = marker("context_skill_name"),
            skillPath = marker("context_skill_path"),
        )
        is UIMessagePart.Reasoning -> ModePart(ModePartKind.REASONING, text = reasoning)
        is UIMessagePart.Image -> ModePart(ModePartKind.IMAGE, url = url)
        is UIMessagePart.Audio -> ModePart(ModePartKind.AUDIO, url = url)
        is UIMessagePart.Video -> ModePart(ModePartKind.VIDEO, url = url)
        is UIMessagePart.Document -> ModePart(ModePartKind.DOCUMENT, url = url, fileName = fileName, mime = mime)
        else -> error("模式只支持正文、思考、附件及带结果的本地工具调用")
    }
    content.attachmentError()?.let { error(it) }
    return content
}

/** Editing and sending use the same call/result boundaries. Only the compiler expands variables. */
internal fun ModeMessage.renderModeParts(
    callId: (Int) -> String,
    expand: (String) -> String = { it },
    expandJson: (String) -> String = { it },
): List<UIMessagePart> {
    var batch: Uuid? = null
    var previousSearchIndex: Int? = null
    return parts.mapIndexed { index, part ->
        if (part.kind != ModePartKind.SERVER_SEARCH) previousSearchIndex = null
        if (part.kind == ModePartKind.SERVER_SEARCH) {
            // A copied or reordered Claude block must not sort itself back to its old position.
            // One unset index makes the adapter use current call order for this contiguous run.
            val raw = requireNotNull(part.serverSearch)
            val previous = previousSearchIndex
            previousSearchIndex = raw.callIndex
            val current = if (previous != null && (raw.callIndex ?: -1) <= previous) {
                part.copy(serverSearch = raw.copy(callIndex = null, resultIndex = null))
            } else {
                part
            }
            val search = current.renderServerSearch(callId(index))
            // Only replace visible fields. Opaque provider data must remain untouched.
            return@mapIndexed search.withWebSearchValues(search.webSearchFields().map { expand(it.value) })
        }
        if (part.kind != ModePartKind.TOOL) return@mapIndexed part.renderContent(expand)
        if (!part.parallel || batch == null) batch = Uuid.random()
        val resultText = if (part.toolName == "search_web" || part.toolName == "ask_user") expandJson else expand
        // An empty output list signals an executable call. Even a blank authored result
        // must therefore contain a text part, both in the editor and on the wire.
        val output = if (part.resultParts.isEmpty()) {
            listOf(part.renderText(resultText(part.result)))
        } else {
            part.resultParts.map { it.renderContent(resultText) }
        }
        UIMessagePart.Tool(
            toolCallId = callId(index),
            toolName = part.toolName,
            input = expandJson(part.arguments),
            output = output,
            toolBatchId = batch,
        )
    }
}

private fun ModePart.renderText(value: String): UIMessagePart.Text {
    val markers = if (skillName != null || skillPath != null) {
        buildJsonObject {
            skillName?.let { put("context_skill_name", it) }
            skillPath?.let { put("context_skill_path", it) }
        }
    } else {
        null
    }
    return UIMessagePart.Text(value, metadata = markers)
}

private fun ModePart.renderContent(expand: (String) -> String): UIMessagePart = when (kind) {
    ModePartKind.TEXT -> renderText(expand(text))
    ModePartKind.REASONING -> expand(text).let { UIMessagePart.Reasoning(it).withUserReasoning(it) }
    ModePartKind.IMAGE -> UIMessagePart.Image(url)
    ModePartKind.AUDIO -> UIMessagePart.Audio(url)
    ModePartKind.VIDEO -> UIMessagePart.Video(url)
    ModePartKind.DOCUMENT -> UIMessagePart.Document(url, fileName, mime)
    ModePartKind.TOOL, ModePartKind.SERVER_SEARCH -> error("工具结果不能嵌套工具调用")
}
