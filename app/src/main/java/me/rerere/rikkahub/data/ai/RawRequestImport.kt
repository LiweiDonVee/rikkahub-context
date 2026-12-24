package me.rerere.rikkahub.data.ai

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.provider.ParsedRequestBody
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import java.net.URI

internal data class RawRequestImport(
    val format: String,
    val messages: List<UIMessage>,
    val warnings: List<String> = emptyList(),
)

/** Some editors copy just the top-level instruction field, without the message array. */
private fun JsonElement.withInstructionContainer(): JsonElement {
    if (this !is JsonObject || keys.any { it in setOf("role", "type", "messages", "input", "contents") }) return this
    val fields = listOf("instructions", "system", "systemInstruction", "system_instruction").filter(::containsKey)
    require(fields.size <= 1) { "存在多组不同协议的指令，请选择一组导入" }
    val container = when (fields.singleOrNull()) {
        "instructions" -> "input"
        "system" -> "messages"
        "systemInstruction", "system_instruction" -> "contents"
        else -> return this
    }
    return JsonObject(this + (container to JsonArray(emptyList())))
}

internal fun parseRawRequest(text: String): RawRequestImport = try {
    val warnings = linkedSetOf<String>()
    val parsed = ParsedRequestBody(text)
    val safe = parsed.sanitized()
    val source = if (safe.redactedPaths.isEmpty()) {
        parsed.root
    } else {
        warnings += REDACTED
        Json.parseToJsonElement(safe.body)
    }
    val root = source.withInstructionContainer()
    if (root is JsonObject && "type" !in root && "role" !in root) {
        val containers = listOf("messages", "contents", "input").filter { it in root }
        require(containers.size <= 1) { "存在多个消息列表，无法确定导入来源" }
        val fields =
            setOf("messages", "contents", "input", "instructions", "system", "systemInstruction", "system_instruction")
        if (containers.isNotEmpty() && root.keys.any { it !in fields }) {
            warnings += "仅导入消息和指令，模型、工具定义、请求参数等其他字段不应用到会话。"
        }
    }
    val result = parseOtherRequest(root) ?: parseOpenAiRequest(root)
    require(result.messages.isNotEmpty()) { "没有可导入的消息" }
    val messages = result.messages.map { message ->
        if (message.parts.none { it is UIMessagePart.Tool }) return@map message
        message.copy(
            contextState = message.contextState.copy(manualToolExecution = true),
            parts = message.parts.map partMap@{ part ->
                if (part !is UIMessagePart.Tool) return@partMap part
                require(part.isExecuted) { "缺少工具结果，不能导入待执行调用" }
                part.copy(
                    approvalState = ToolApprovalState.Pending,
                    input = redactEmbeddedJson(part.input, warnings),
                    output = part.output.map {
                        if (it is UIMessagePart.Text) it.copy(text = redactEmbeddedJson(it.text, warnings)) else it
                    },
                )
            },
        )
    }
    result.copy(messages = messages, warnings = (warnings + result.warnings).toList())
} catch (_: SerializationException) {
    // Serialization exceptions can include the original request and secrets.
    throw IllegalArgumentException("请求或工具参数不是有效 JSON，请检查格式")
} catch (_: StackOverflowError) {
    throw IllegalArgumentException("JSON 嵌套层级过深")
}

private const val REDACTED = "检测到敏感字段，已遮盖其值。"

// Chat Completions and Responses often store tool JSON as a JSON-encoded string.
private fun redactEmbeddedJson(value: String, warnings: MutableSet<String>): String {
    val start = value.firstOrNull { !it.isWhitespace() }
    if (start != '{' && start != '[') return value
    val safe = try {
        ParsedRequestBody(value).sanitized()
    } catch (_: SerializationException) {
        return value // A tool can also return arbitrary non-JSON text.
    }
    if (safe.redactedPaths.isNotEmpty()) warnings += REDACTED
    return safe.body
}

private val inlineImage = Regex("data:image/(?:png|jpe?g|webp|gif|bmp|avif|heic|heif);base64,", RegexOption.IGNORE_CASE)
private val credentialKey =
    Regex("(?i)(?:api[-_]?key|key|token|.*[-_]token|auth|authorization|sig|.*signature|password|credential)")

internal fun rawMediaUrl(url: String, allowInlineImage: Boolean = false): String {
    if (allowInlineImage && url.startsWith("data:")) {
        val start = inlineImage.matchAt(url, 0)?.value?.length
        require(start != null && url.length > start) { "仅支持常用图片的 base64 data 地址" }
        val end = url.indexOf('=', start).let { if (it < 0) url.length else it }
        require(
            end > start && (end - start) % 4 != 1 && url.length - end <= 2 &&
                (end == url.length || (url.length - start) % 4 == 0) &&
                (start until end).all {
                    url[it] in "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
                } &&
                (end until url.length).all { url[it] == '=' }
        ) { "图片 base64 格式不正确" }
        return url
    }
    val uri = try {
        URI(url)
    } catch (_: java.net.URISyntaxException) {
        throw IllegalArgumentException("媒体地址格式不正确")
    }
    require(uri.scheme?.lowercase() in setOf("https", "http") && !uri.host.isNullOrEmpty() && uri.userInfo == null) {
        "仅支持不含凭据的 HTTP(S) 媒体地址或内联图片"
    }
    require(uri.query.orEmpty().split('&', ';').none { credentialKey.matches(it.substringBefore('=')) }) {
        "媒体地址含有凭据，请移除后再导入"
    }
    return url
}
