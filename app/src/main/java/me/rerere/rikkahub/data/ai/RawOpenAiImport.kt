package me.rerere.rikkahub.data.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.context.withUserReasoning
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.providers.openai.isOpenAIServerToolCall
import me.rerere.ai.provider.providers.openai.toOpenAIServerTool
import me.rerere.ai.ui.ReasoningType
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlin.uuid.Uuid

internal fun parseOpenAiRequest(root: JsonElement) = OpenAiReader().read(root)

private fun JsonElement.obj() = requireNotNull(this as? JsonObject) { "消息、内容块和工具调用必须是对象" }

private fun JsonElement.string(): String {
    require(this is JsonPrimitive && isString) { "消息字段应为字符串" }
    return content
}

private fun JsonObject.field(key: String) = get(key)?.takeUnless { it == JsonNull }?.string()

private fun JsonObject.required(key: String) = requireNotNull(field(key)?.takeIf { it.isNotBlank() }) {
    "缺少有效的 $key 字段"
}

private class OpenAiReader {
    private val messages = mutableListOf<UIMessage>()
    private val warnings = linkedSetOf<String>()
    private val pending = linkedMapOf<String, UIMessagePart.Tool>()
    private val received = mutableSetOf<String>()
    private val prefix = mutableListOf<UIMessagePart>()
    private var responses = false
    private var chat = false
    private var skippedEncrypted = 0

    fun read(root: JsonElement): RawRequestImport {
        val items = when {
            root is JsonArray -> root
            root is JsonObject && "messages" in root ->
                requireNotNull(root["messages"] as? JsonArray) { "messages 应为数组" }
            root is JsonObject && "input" in root && "type" !in root && "role" !in root -> {
                responses = true
                root.field("instructions")?.takeIf(String::isNotBlank)?.let {
                    emit(MessageRole.SYSTEM, listOf(UIMessagePart.Text(it)))
                }
                if ("previous_response_id" in root || "conversation" in root) {
                    warnings += "未读取服务端历史，仅导入粘贴的内容。"
                }
                when (val input = root.getValue("input")) {
                    is JsonArray -> input
                    is JsonObject -> listOf(input)
                    else -> {
                        emit(MessageRole.USER, listOf(UIMessagePart.Text(input.string())))
                        emptyList()
                    }
                }
            }
            else -> listOf(root)
        }
        for (item in items) accept(item.obj())
        require(pending.isEmpty()) { "工具调用缺少对应结果，请同时粘贴整组调用和结果" }
        flushPrefix()
        val format = when {
            responses -> "OpenAI Responses"
            chat -> "Chat Completions"
            else -> "通用消息"
        }
        return RawRequestImport(format, messages, warnings.toList())
    }

    private fun emit(role: MessageRole, parts: List<UIMessagePart>) {
        val message = UIMessage(role = role, parts = parts)
        require(message.isValidToUpload()) { "消息为空或没有可导入的内容" }
        messages += message
    }

    private fun flushPrefix() {
        if (prefix.isNotEmpty()) {
            emit(MessageRole.ASSISTANT, prefix.toList())
            prefix.clear()
        }
    }

    private fun JsonObject.checkFields(vararg allowed: String) {
        if (keys.any { it !in allowed }) warnings += "消息含额外字段或协议元数据，仅导入可识别的内容。"
    }

    private fun accept(item: JsonObject) {
        val type = item.field("type")
        val role = item.field("role")
        when {
            role == "tool" -> {
                chat = true
                item.checkFields("role", "tool_call_id", "content", "name")
                result(item.required("tool_call_id"), item["content"], item.field("name"))
            }
            type == "function_call_output" -> {
                responses = true
                item.checkFields("type", "call_id", "output")
                result(item.required("call_id"), item["output"], null)
            }
            type == "function_call" || (type == "function" && "function" in item) -> {
                require(role == null || role == "assistant") { "工具调用角色不正确" }
                require(received.isEmpty()) { "前一批工具结果不完整" }
                call(item, type == "function_call")
            }
            type != null && isOpenAIServerToolCall(type) -> {
                require(role == null && pending.isEmpty()) { "服务端工具不能混入本地调用批次或角色消息" }
                item.required("id")
                item.required("status")
                val tool = item.toOpenAIServerTool()
                require(tool.isFinished) { "仅可导入已结束的服务端工具记录" }
                responses = true
                prefix += tool
            }
            else -> {
                require(pending.isEmpty()) { "工具结果不完整或调用与结果之间夹有其他消息" }
                if (role != null || "tool_calls" in item || "reasoning_content" in item || "reasoning_details" in item) {
                    require(type == null || type == "message") { "不支持此消息类型" }
                    message(item, role ?: "assistant")
                } else {
                    when (type) {
                        "reasoning", "reasoning_text", "summary_text", "thinking", "reasoning.text", "reasoning.summary", "reasoning.encrypted" ->
                            prefix += reasoning(item)
                        "output_text" -> {
                            prefix += block(item)
                            flushPrefix()
                        }
                        "input_text", "input_image", "image_url", "text", "video_url", "audio_url" -> {
                            flushPrefix()
                            warnings += "无角色的输入内容按用户消息导入。"
                            emit(MessageRole.USER, listOf(block(item)))
                        }
                        else -> throw IllegalArgumentException("无法识别消息类型，请粘贴请求、消息或已配对的工具记录")
                    }
                }
            }
        }
    }

    private fun message(item: JsonObject, role: String) {
        val skippedBefore = skippedEncrypted
        val target = when (role) {
            "assistant" -> MessageRole.ASSISTANT
            "user" -> MessageRole.USER
            "system" -> MessageRole.SYSTEM
            "developer" -> {
                warnings += "developer 指令按系统消息导入。"
                MessageRole.SYSTEM
            }
            else -> throw IllegalArgumentException("不支持该消息角色")
        }
        val parts = mutableListOf<UIMessagePart>()
        if (target == MessageRole.ASSISTANT) {
            item.checkFields("role", "type", "content", "reasoning", "reasoning_content", "reasoning_details", "tool_calls")
            parts += prefix
            prefix.clear()
            item["reasoning_details"]?.takeUnless { it == JsonNull }?.let { details ->
                require(details is JsonArray) { "reasoning_details 应为数组" }
                details.forEach { parts += reasoning(it.obj()) }
            }
            for (key in listOf("reasoning_content", "reasoning")) {
                item.field(key)?.takeIf(String::isNotBlank)?.let { parts += thought(it) }
            }
        } else {
            flushPrefix()
            require("tool_calls" !in item && "function_call" !in item) { "工具调用只能位于助手消息" }
            item.checkFields("role", "type", "content")
        }
        item["content"]?.takeUnless { it == JsonNull }?.let { parts += content(it) }
        require(target == MessageRole.ASSISTANT || parts.none { it is UIMessagePart.Reasoning }) {
            "只有助手消息可包含思考"
        }
        require("function_call" !in item) { "不支持没有调用 ID 的旧版 function_call" }
        val calls = item["tool_calls"]?.takeUnless { it == JsonNull }
        require(calls == null || calls is JsonArray) { "tool_calls 应为数组" }
        val batch = calls.orEmpty()
        val skipped = target == MessageRole.ASSISTANT && skippedEncrypted > skippedBefore
        if (batch.isNotEmpty() || skipped) {
            // Empty assistant content is a wire placeholder. Empty tool output is a real result.
            parts.removeAll { it is UIMessagePart.Text && it.text.isEmpty() }
        }
        if (batch.isNotEmpty()) {
            prefix += parts
            batch.forEach { call(it.obj(), false) }
        } else if (!skipped || parts.isNotEmpty()) {
            emit(target, parts)
        }
    }

    private fun call(item: JsonObject, response: Boolean) {
        val function: JsonObject
        val id: String
        if (response) {
            responses = true
            item.checkFields("type", "call_id", "name", "arguments")
            id = item.required("call_id")
            function = item
        } else {
            chat = true
            require(item.field("type") in listOf(null, "function")) { "不支持此工具类型" }
            item.checkFields("type", "id", "function")
            id = item.required("id")
            function = requireNotNull(item["function"] as? JsonObject) { "缺少工具定义" }
            function.checkFields("name", "arguments")
        }
        require(id !in pending) { "同批工具调用 ID 重复" }
        val args = requireNotNull(function["arguments"]) { "缺少工具参数" }
        val input = if (args is JsonObject) args.toString() else args.string()
        require(Json.parseToJsonElement(input) is JsonObject) { "工具参数必须是 JSON 对象" }
        pending[id] = UIMessagePart.Tool(
            toolCallId = "ctx_${Uuid.random()}",
            toolName = function.required("name"),
            input = input,
            toolBatchId = pending.values.firstOrNull()?.toolBatchId ?: Uuid.random(),
        )
    }

    private fun result(id: String, output: JsonElement?, name: String?) {
        val tool = requireNotNull(pending[id]) { "工具结果没有匹配的调用" }
        require(name == null || name == tool.toolName) { "调用与结果的工具名不一致" }
        require(received.add(id)) { "同一调用有多条工具结果" }
        val parts = when (output) {
            null, JsonNull -> throw IllegalArgumentException("工具结果缺少内容")
            is JsonObject -> listOf(UIMessagePart.Text(output.toString()))
            else -> content(output)
        }
        require(parts.isNotEmpty() && parts.all { it is UIMessagePart.Text || it is UIMessagePart.Image }) {
            "工具结果应包含文本或图片"
        }
        pending[id] = tool.copy(output = parts)
        if (received.size == pending.size) {
            if (received.toList() != pending.keys.toList()) warnings += "工具结果已按调用 ID 配对并按调用顺序排列。"
            emit(MessageRole.ASSISTANT, prefix + pending.values)
            pending.clear()
            received.clear()
            prefix.clear()
        }
    }

    private fun content(value: JsonElement): List<UIMessagePart> = when (value) {
        is JsonArray -> value.flatMap {
            val part = it.obj()
            when (part.field("type")) {
                "reasoning", "reasoning_text", "summary_text", "thinking" -> reasoning(part)
                else -> listOf(block(part))
            }
        }
        else -> listOf(UIMessagePart.Text(value.string()))
    }

    private fun block(part: JsonObject): UIMessagePart {
        return when (val type = part.required("type")) {
            "input_text", "output_text", "text" -> {
                part.checkFields("type", "text")
                UIMessagePart.Text(requireNotNull(part.field("text")) { "文本块缺少 text" })
            }
            "input_image", "image_url", "video_url", "audio_url" -> {
                val key = if (type == "input_image") "image_url" else type
                part.checkFields("type", key)
                val value = requireNotNull(part[key]) { "缺少媒体地址" }
                val url = if (value is JsonObject) {
                    value.checkFields("url")
                    value.required("url")
                } else value.string()
                warnings += "媒体按引用导入，实际发送取决于目标模型与协议支持。"
                when (key) {
                    "video_url" -> UIMessagePart.Video(rawMediaUrl(url))
                    "audio_url" -> UIMessagePart.Audio(rawMediaUrl(url))
                    else -> UIMessagePart.Image(rawMediaUrl(url, allowInlineImage = true))
                }
            }
            else -> throw IllegalArgumentException("不支持此消息内容块")
        }
    }

    private fun thought(text: String, summary: Boolean = false): UIMessagePart.Reasoning {
        val kind = if (summary) ReasoningType.SUMMARY_TEXT else ReasoningType.REASONING_TEXT
        return UIMessagePart.Reasoning(text, reasoningType = kind).withUserReasoning(text)
    }

    private fun reasoning(part: JsonObject): List<UIMessagePart.Reasoning> = buildList {
        when (val type = part.required("type")) {
            "reasoning" -> {
                responses = true
                part.checkFields("type", "summary", "content", "text", "encrypted_content")
                val encrypted = part.field("encrypted_content")?.isNotBlank() == true
                for (key in listOf("summary", "content")) {
                    val value = part[key] ?: continue
                    if (value == JsonNull) continue
                    val summary = key == "summary"
                    if (value is JsonArray) {
                        for (entry in value) {
                            val chunk = entry.obj()
                            chunk.checkFields("type", "text")
                            val expected = if (summary) "summary_text" else "reasoning_text"
                            require(chunk.field("type") in listOf(null, expected, "text")) { "未知思考内容类型" }
                            add(thought(chunk.required("text"), summary))
                        }
                    } else add(thought(value.string(), summary))
                }
                part.field("text")?.let { add(thought(it)) }
                require(isNotEmpty() || encrypted) { "没有可读的思考内容，无法导入空思考" }
                if (isEmpty()) skipEncrypted()
                else if (encrypted) warnings += "仅保留可见思考，不导入加密推理状态。"
            }
            "thinking" -> {
                part.checkFields("type", "thinking")
                val value = requireNotNull(part["thinking"]) { "缺少思考内容" }
                if (value is JsonArray) {
                    value.forEach {
                        val chunk = it.obj()
                        chunk.checkFields("type", "text")
                        require(chunk.field("type") == "text") { "未知思考块" }
                        add(thought(chunk.required("text")))
                    }
                } else add(thought(value.string()))
            }
            "reasoning.summary" -> {
                part.checkFields("type", "summary")
                add(thought(part.required("summary"), true))
            }
            "reasoning_text", "reasoning.text", "summary_text" -> {
                part.checkFields("type", "text")
                add(thought(part.required("text"), type == "summary_text"))
            }
            "reasoning.encrypted" -> {
                part.required("data")
                skipEncrypted()
            }
            else -> throw IllegalArgumentException("不支持此思考类型")
        }
    }

    private fun skipEncrypted() {
        skippedEncrypted++
        warnings += "已跳过仅含加密推理的记录，没有可导入的明文思考。"
    }
}
