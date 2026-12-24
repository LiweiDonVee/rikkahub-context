package me.rerere.rikkahub.data.ai

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import me.rerere.ai.context.withUserReasoning
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ServerToolMetadata
import me.rerere.ai.ui.ServerToolProtocol
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import kotlin.uuid.Uuid

private fun JsonElement?.stringOrNull() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonElement?.string() = requireNotNull(stringOrNull()) { "消息字段应为字符串" }
private fun JsonElement?.obj() = requireNotNull(this as? JsonObject) { "消息或内容块应为对象" }
private fun JsonElement?.items() = (this as? JsonArray)?.map { it.obj() } ?: listOf(obj())
private fun JsonObject.token(key: String) = this[key].string().also { require(it.isNotBlank()) { "名称或标识不能为空" } }
private fun JsonObject.flag(key: String) = this[key]?.let {
    requireNotNull((it as? JsonPrimitive)?.takeUnless { p -> p.isString }?.booleanOrNull) { "标记应为布尔值" }
} ?: false

private fun JsonObject.checkFields(vararg fields: String) {
    require(keys.all { it in fields }) { "消息含有不支持的字段，请检查后再导入" }
}

private val interactionSteps = setOf("user_input", "model_output", "thought", "function_result")
private fun String.isServerBlock() = endsWith("_tool_use") || endsWith("_tool_result")
private val claudeTypes = setOf("thinking", "redacted_thinking", "tool_use", "tool_result", "server_tool_use")

internal fun parseOtherRequest(root: JsonElement): RawRequestImport? {
    val body = root as? JsonObject ?: JsonObject(emptyMap())
    require(listOf("contents", "messages", "input").count { it in body } <= 1) { "无法确定唯一的消息来源" }
    val entries = when (root) {
        is JsonArray -> root
        is JsonObject -> (root["messages"] ?: root["input"] ?: root["contents"] ?: root).let {
            it as? JsonArray ?: listOf(it)
        }
        else -> return null
    }.filterIsInstance<JsonObject>()
    val reader = OtherRequestReader()
    return when {
        "contents" in body || entries.any { "parts" in it } -> {
            require("systemInstruction" !in body || "system_instruction" !in body) { "存在多个系统提示" }
            reader.gemini(body["systemInstruction"] ?: body["system_instruction"], body["contents"] ?: root)
        }
        ("input" in body && "system_instruction" in body) || entries.any {
            it["type"].stringOrNull() in interactionSteps || it["role"].stringOrNull() == "model" ||
                (it["type"].stringOrNull() == "function_call" && "id" in it && "call_id" !in it)
        } -> reader.interactions(body["system_instruction"], body["input"] ?: root)
        ("messages" in body && "system" in body) || entries.any { entry ->
            (entry["content"] as? JsonArray)?.any isClaude@{
                val block = it as? JsonObject ?: return@isClaude false
                val type = block["type"].stringOrNull()
                (type in claudeTypes && block["thinking"] !is JsonArray) || type?.isServerBlock() == true ||
                    "source" in block || "cache_control" in block
            } == true
        } -> reader.claude(body["system"], body["messages"] ?: root)
        else -> null
    }
}

/** Calls stay private until the whole batch has a unique, completed set of results. */
private class OtherRequestReader {
    private val messages = mutableListOf<UIMessage>()
    private val warnings = linkedSetOf<String>()
    private val assistant = mutableListOf<UIMessagePart>()
    private val usedIds = mutableSetOf<String>()
    private val calls = mutableListOf<Call>()
    private val callsById = mutableMapOf<String, Call>()
    private val callsByName = mutableMapOf<String, Call?>()
    private var matched = 0
    private data class Call(
        val name: String,
        val args: JsonObject,
        var output: List<UIMessagePart>? = null,
    )

    private fun call(id: String?, name: String, args: JsonObject) {
        require(matched == 0) { "前一批工具结果尚未配齐" }
        require(id == null || usedIds.add(id)) { "工具调用标识重复" }
        val call = Call(name, args)
        calls.add(call)
        if (id != null) callsById[id] = call
        callsByName[name] = if (name in callsByName) null else call
    }

    private fun result(id: String?, name: String?, output: List<UIMessagePart>) {
        val call = if (id != null) callsById[id] else name?.let { callsByName[it] }
        require(call != null && call.output == null && (name == null || name == call.name)) {
            "工具结果缺少唯一匹配的调用，或结果重复"
        }
        require(output.isNotEmpty()) { "工具结果不能为空" }
        call.output = output
        matched++
        if (matched == calls.size) {
            val batch = Uuid.random()
            calls.mapTo(assistant) {
                UIMessagePart.Tool(
                    "ctx_${Uuid.random()}",
                    it.name,
                    it.args.toString(),
                    it.output.orEmpty(),
                    toolBatchId = batch
                )
            }
            calls.clear()
            callsById.clear()
            callsByName.clear()
            matched = 0
            flushAssistant()
        }
    }

    private fun flushAssistant() {
        require(calls.isEmpty()) { "工具调用缺少对应结果" }
        if (assistant.isNotEmpty()) {
            messages.add(UIMessage(role = MessageRole.ASSISTANT, parts = assistant.toList()))
            assistant.clear()
        }
    }

    private fun add(role: MessageRole, parts: List<UIMessagePart>) {
        require(calls.isEmpty()) { "工具批次中混入了其他内容" }
        require(parts.isNotEmpty()) { "消息内容不能为空" }
        if (role == MessageRole.ASSISTANT) {
            assistant.addAll(parts)
        } else {
            flushAssistant()
            messages.add(UIMessage(role = role, parts = parts))
        }
    }

    private fun finish(format: String): RawRequestImport {
        flushAssistant()
        require(messages.isNotEmpty() && messages.all { it.isValidToUpload() }) { "未找到消息，或存在空白消息" }
        return RawRequestImport(format, messages, warnings.toList())
    }

    private fun reasoning(text: String): UIMessagePart.Reasoning {
        require(text.isNotBlank()) { "无法导入没有可见文本的思考块" }
        return UIMessagePart.Reasoning(text).withUserReasoning(text)
    }

    private fun skipSignature() {
        warnings.add("仅导入可见内容，不沿用原请求的思考签名")
    }

    private fun skipOpaqueThought() {
        warnings.add("已跳过无可见内容的加密思考或签名块")
    }

    private fun media(kind: String, uri: String?, data: String?, mime: String?): UIMessagePart {
        require((uri == null) != (data == null)) { "媒体需有唯一的地址或数据" }
        // encodeBase64(false) also returns HTTP image URLs unchanged in the Claude/Gemini adapters.
        val reference = uri ?: data?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
        val url = rawMediaUrl(reference ?: "data:$mime;base64,$data", allowInlineImage = kind == "image")
        warnings.add("媒体只保留引用或内联图片，后续发送取决于目标服务支持")
        return when (kind) {
            "image" -> UIMessagePart.Image(url)
            "audio" -> UIMessagePart.Audio(url)
            "video" -> UIMessagePart.Video(url)
            else -> throw IllegalArgumentException("不支持此媒体类型")
        }
    }

    private fun content(value: JsonElement?, claude: Boolean): List<UIMessagePart> =
        value.stringOrNull()?.let { listOf(UIMessagePart.Text(it)) } ?: value.items().map { block ->
            when (val type = block.token("type")) {
                "text" -> {
                    block.checkFields("type", "text", "cache_control")
                    UIMessagePart.Text(block["text"].string())
                }
                "image", "video", "audio" -> if (claude) {
                    block.checkFields("type", "source", "cache_control")
                    val source = block["source"].obj()
                    source.checkFields("type", "url", "data", "media_type")
                    require(source.token("type") == if ("url" in source) "url" else "base64") { "不支持此媒体来源" }
                    media(type, source["url"]?.string(), source["data"]?.string(), source["media_type"]?.string())
                } else {
                    block.checkFields("type", "uri", "data", "mime_type")
                    media(type, block["uri"]?.string(), block["data"]?.string(), block["mime_type"]?.string())
                }
                else -> throw IllegalArgumentException("不支持此消息内容块")
            }
        }

    private fun system(parts: List<UIMessagePart>) {
        require(parts.all { it is UIMessagePart.Text }) { "系统提示只支持文本" }
        add(MessageRole.SYSTEM, parts)
    }

    // The adapter can restore block indices only within a contiguous run of server tools.
    private fun claudeServerTools(items: List<JsonObject>, role: MessageRole): Map<Int, UIMessagePart.ServerTool> {
        val pending = mutableMapOf<String, Int>()
        val paired = mutableMapOf<Int, UIMessagePart.ServerTool>()
        for ((index, block) in items.withIndex()) {
            val type = block.token("type")
            if (!type.isServerBlock()) {
                require(pending.isEmpty()) { "服务端工具调用与结果之间混入其他内容" }
                continue
            }
            require(role == MessageRole.ASSISTANT) { "服务端工具应属于助手" }
            if (type.endsWith("_tool_use")) {
                val id = block.token("id")
                require(usedIds.add(id)) { "工具调用标识重复" }
                pending[id] = index
                continue
            }
            val id = block.token("tool_use_id")
            val start = requireNotNull(pending.remove(id)) { "服务端工具结果缺少对应调用或结果重复" }
            val call = items[start]
            val name = call.token("name")
            val source = call.token("type")
            val expected = if (source ==
                "server_tool_use") {
                "${name}_tool_result"
            } else {
                source.removeSuffix("_use") + "_result"
            }
            require(type == expected) { "服务端工具调用与结果类型不匹配" }
            val output = requireNotNull(block["content"]?.takeUnless { it == JsonNull }) { "服务端工具结果缺少内容" }
            val failed = (output as? JsonObject)?.get("type").stringOrNull()?.endsWith("_error") == true ||
                block.flag("is_error")
            paired[start] = UIMessagePart.ServerTool(
                toolCallId = id,
                toolName = name,
                input = call["input"].obj(),
                output = output,
                status = if (failed) ServerToolStatus.FAILED else ServerToolStatus.COMPLETED,
                metadata = ServerToolMetadata(
                    protocol = ServerToolProtocol.ANTHROPIC_MESSAGES,
                    call = call,
                    callIndex = start,
                    result = block,
                    resultIndex = index,
                ).toMetadata(),
            )
        }
        require(pending.isEmpty()) { "服务端工具调用缺少对应结果" }
        return paired
    }

    fun claude(prompt: JsonElement?, value: JsonElement): RawRequestImport {
        prompt?.let { system(content(it, true)) }
        for (entry in value.items()) {
            entry.checkFields("role", "content")
            val role = when (entry.token("role")) {
                "assistant" -> MessageRole.ASSISTANT
                "user" -> MessageRole.USER
                else -> throw IllegalArgumentException("Claude 消息角色无效")
            }
            if (role == MessageRole.ASSISTANT) flushAssistant()
            val blocks = entry["content"]
            if (blocks is JsonPrimitive) {
                add(role, content(blocks, true))
            } else {
                val parts = mutableListOf<UIMessagePart>()
                val items = blocks.items()
                require(items.isNotEmpty()) { "Claude 消息不能为空" }
                val serverTools = claudeServerTools(items, role)
                for ((index, block) in items.withIndex()) {
                    val type = block.token("type")
                    if (type.isServerBlock()) {
                        serverTools[index]?.let { add(role, listOf(it)) }
                        continue
                    }
                    when (type) {
                        "tool_use" -> {
                            block.checkFields("type", "id", "name", "input", "cache_control")
                            require(role == MessageRole.ASSISTANT) { "工具调用应属于助手" }
                            call(block.token("id"), block.token("name"), block["input"].obj())
                        }
                        "tool_result" -> {
                            block.checkFields("type", "tool_use_id", "content", "is_error", "cache_control")
                            require(role == MessageRole.USER && parts.isEmpty()) { "工具结果应位于用户消息开头" }
                            val output = content(block["content"], true)
                            if (block.flag("is_error")) warnings.add("已保留工具错误内容，未保留 is_error 标记")
                            result(block.token("tool_use_id"), null, output)
                        }
                        "redacted_thinking" -> {
                            block.checkFields("type", "data", "cache_control")
                            require(role == MessageRole.ASSISTANT) { "思考应属于助手" }
                            block.token("data")
                            skipOpaqueThought()
                        }
                        "thinking" -> {
                            block.checkFields("type", "thinking", "signature", "cache_control")
                            require(role == MessageRole.ASSISTANT) { "思考应属于助手" }
                            val text = block["thinking"]?.string().orEmpty()
                            if ("signature" in block && text.isBlank()) {
                                skipOpaqueThought()
                                continue
                            }
                            if ("signature" in block) skipSignature()
                            add(role, listOf(reasoning(text)))
                        }
                        else -> {
                            val plain = content(block, true)
                            if (role == MessageRole.ASSISTANT) add(role, plain) else parts.addAll(plain)
                        }
                    }
                }
                if (parts.isNotEmpty()) add(role, parts)
            }
            if (calls.isEmpty()) flushAssistant()
        }
        return finish("Claude Messages")
    }

    private fun googlePart(part: JsonObject, model: Boolean): UIMessagePart {
        part.checkFields("text", "thought", "thoughtSignature", "inlineData", "fileData")
        if ("thoughtSignature" in part) skipSignature()
        require(listOf("text", "inlineData", "fileData").count { it in part } == 1) { "Gemini 内容块无效" }
        if (part.flag("thought")) {
            require(model) { "思考应属于模型" }
            return reasoning(part["text"].string())
        }
        part["text"]?.let { return UIMessagePart.Text(it.string()) }
        val file = (part["inlineData"] ?: part["fileData"]).obj()
        file.checkFields("mimeType", "data", "fileUri", "displayName")
        val mime = file.token("mimeType")
        return media(mime.substringBefore('/'), file["fileUri"]?.string(), file["data"]?.string(), mime)
    }

    private fun googleOutput(response: JsonObject): List<UIMessagePart> = buildList {
        val body = response["response"].obj()
        val media = response["parts"]?.items().orEmpty()
        val text = body["result"].stringOrNull()
        if (text != null && body.size == 1) {
            add(UIMessagePart.Text(text))
        } else if (body.isNotEmpty() || media.isEmpty()) {
            warnings.add("结构化工具结果已保留为 JSON 文本")
            add(UIMessagePart.Text(body.toString()))
        }
        media.forEach { add(googlePart(it, false)) }
    }

    fun gemini(prompt: JsonElement?, value: JsonElement): RawRequestImport {
        prompt?.let {
            if (it is JsonPrimitive) {
                system(listOf(UIMessagePart.Text(it.string())))
            } else {
                it.obj().checkFields("role", "parts")
                system(it.obj()["parts"].items().map { part -> googlePart(part, false) })
            }
        }
        for (entry in value.items()) {
            entry.checkFields("role", "parts")
            val model = when (entry["role"]?.string()) {
                "model" -> true
                null, "user", "function" -> false
                else -> throw IllegalArgumentException("Gemini 消息角色无效")
            }
            if (model) flushAssistant()
            val parts = mutableListOf<UIMessagePart>()
            val items = entry["parts"].items()
            require(items.isNotEmpty()) { "Gemini 消息不能为空" }
            for (part in items) {
                when {
                    "functionCall" in part -> {
                        require(model) { "工具调用应属于模型" }
                        part.checkFields("functionCall", "thoughtSignature")
                        if ("thoughtSignature" in part) skipSignature()
                        val fn = part["functionCall"].obj()
                        fn.checkFields("id", "name", "args")
                        call(
                            fn["id"]?.let { fn.token("id") },
                            fn.token("name"),
                            fn["args"]?.obj() ?: JsonObject(emptyMap())
                        )
                    }
                    "functionResponse" in part -> {
                        require(!model && parts.isEmpty()) { "工具结果应位于用户消息开头" }
                        part.checkFields("functionResponse")
                        val fn = part["functionResponse"].obj()
                        fn.checkFields("id", "name", "response", "parts")
                        result(fn["id"]?.let { fn.token("id") }, fn.token("name"), googleOutput(fn))
                    }
                    model && "thoughtSignature" in part &&
                        part.keys.all { it in setOf("text", "thought", "thoughtSignature") } &&
                        part["text"]?.string().isNullOrBlank() -> skipOpaqueThought()
                    model -> add(MessageRole.ASSISTANT, listOf(googlePart(part, true)))
                    else -> parts.add(googlePart(part, false))
                }
            }
            if (parts.isNotEmpty()) add(MessageRole.USER, parts)
            if (calls.isEmpty()) flushAssistant()
        }
        return finish("Gemini generateContent")
    }

    fun interactions(prompt: JsonElement?, value: JsonElement): RawRequestImport {
        prompt?.let { system(content(it, false)) }
        if (value is JsonPrimitive) {
            add(MessageRole.USER, content(value, false))
        } else {
            for (step in value.items()) {
                when (step["type"]?.string()) {
                    "user_input", "model_output", null -> {
                        step.checkFields("type", "role", "content")
                        require("type" !in step || "role" !in step) { "Interactions 步骤同时指定了类型和角色" }
                        val role = when (step["type"]?.string() ?: step.token("role")) {
                            "user_input", "user" -> MessageRole.USER
                            "model_output", "model" -> MessageRole.ASSISTANT
                            else -> throw IllegalArgumentException("Interactions 消息角色无效")
                        }
                        add(role, content(step["content"], false))
                        if (role == MessageRole.ASSISTANT) flushAssistant()
                    }
                    "thought" -> {
                        step.checkFields("type", "signature", "summary")
                        val text = step["summary"]?.let { content(it, false) }.orEmpty().joinToString("\n") {
                            require(it is UIMessagePart.Text) { "思考摘要只支持文本" }
                            it.text
                        }
                        if ("signature" in step && text.isBlank()) {
                            skipOpaqueThought()
                            continue
                        }
                        if ("signature" in step) skipSignature()
                        add(MessageRole.ASSISTANT, listOf(reasoning(text)))
                    }
                    "function_call" -> {
                        step.checkFields("type", "id", "name", "arguments", "signature")
                        if ("signature" in step) skipSignature()
                        call(step.token("id"), step.token("name"), step["arguments"].obj())
                    }
                    "function_result" -> {
                        step.checkFields("type", "call_id", "name", "result")
                        result(step.token("call_id"), step["name"]?.string(), content(step["result"], false))
                    }
                    else -> throw IllegalArgumentException("不支持此 Interactions 步骤")
                }
            }
        }
        return finish("Google Interactions")
    }
}
