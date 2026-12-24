package me.rerere.ai.provider

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.util.json
import java.net.URI

/** Runs after provider-specific transformations and custom body merging, before authentication/transport. */
fun interface RequestControl {
    suspend fun prepare(protocol: String, endpoint: String, serializedBody: String): String

    /** Network interceptor readback of the exact entity being handed to the transport. */
    fun dispatched(serializedBody: String) = Unit

    fun transportFinished(code: Int?, failureType: String? = null) = Unit
}

suspend fun TextGenerationParams.prepareRequest(protocol: String, endpoint: String, body: JsonObject): String {
    val serialized = json.encodeToString(body)
    val result = requestControl?.prepare(protocol, endpoint, serialized) ?: return serialized
    if (serialized != result) validateRequestEdit(serialized, result)
    // Preserve the exact reviewed bytes. Do not parse and re-serialize after confirmation.
    return result
}

/** Send JSON edits unchanged; the response stream mode must match the selected decoder. */
fun validateRequestEdit(original: String, edited: String) {
    val before = json.parseToJsonElement(original) as? JsonObject ?: error("Original request must be an object")
    if (original == edited) return
    val after = json.parseToJsonElement(edited) as? JsonObject ?: error("Request must be a JSON object")
    require(
        !before.containsKey("stream") || before["stream"] == after["stream"]
    ) { "Change stream mode in conversation settings and rebuild the preview" }
}

@Serializable
data class SanitizedRequest(val body: String, val redactedPaths: List<String>)

private val secretKeys = setOf(
    "authorization", "proxyauthorization", "apikey", "xapikey", "xgoogapikey", "accesstoken",
    "refreshtoken", "clientsecret", "password", "cookie", "setcookie",
)

/** The inspection tree and the exact reviewed bytes always belong to the same body. */
class ParsedRequestBody(private val raw: String) {
    val root: JsonElement = json.parseToJsonElement(raw)

    /** Headers and URL queries are never stored. Only copy containers that contain a redaction. */
    fun sanitized(): SanitizedRequest {
        val redacted = mutableListOf<String>()
        val path = ArrayDeque<Any>()
        fun redact(value: JsonElement): JsonElement = when (value) {
            is JsonObject -> {
                var copy: MutableMap<String, JsonElement>? = null
                for ((key, child) in value) {
                    val lower = key.lowercase()
                    val normalized = if (lower.all(
                            Char::isLetterOrDigit
                        )) {
                        lower
                    } else {
                        lower.filter(Char::isLetterOrDigit)
                    }
                    val secret = normalized in secretKeys
                    if (!secret && child is JsonPrimitive) continue
                    path.addLast(key)
                    val safe = if (secret) {
                        redacted +=
                            path.joinToString("/", prefix = "/") { it.toString().replace("~", "~0").replace("/", "~1") }
                        JsonPrimitive("[REDACTED]")
                    } else {
                        redact(child)
                    }
                    path.removeLast()
                    if (safe !== child) {
                        if (copy == null) copy = value.toMutableMap()
                        copy[key] = safe
                    }
                }
                copy?.let(::JsonObject) ?: value
            }
            is JsonArray -> {
                var copy: MutableList<JsonElement>? = null
                for ((index, child) in value.withIndex()) {
                    if (child is JsonPrimitive) continue
                    path.addLast(index)
                    val safe = redact(child)
                    path.removeLast()
                    if (safe !== child) {
                        if (copy == null) copy = value.toMutableList()
                        copy[index] = safe
                    }
                }
                copy?.let(::JsonArray) ?: value
            }
            else -> value
        }
        val sanitized = redact(root)
        return SanitizedRequest(if (redacted.isEmpty()) raw else sanitized.toString(), redacted)
    }
}

fun sanitizeRequest(body: String): SanitizedRequest = ParsedRequestBody(body).sanitized()

fun sanitizedEndpoint(endpoint: String): String = URI(endpoint).let {
    URI(it.scheme, null, it.host, it.port, it.path, null, null).toString()
}

@Serializable
data class RequestDifference(val path: String, val before: JsonElement? = null, val after: JsonElement? = null)

fun diffRequests(before: String, after: String): List<RequestDifference> {
    val differences = mutableListOf<RequestDifference>()
    fun walk(a: JsonElement?, b: JsonElement?, path: String) {
        if (a == b) return
        when {
            a is JsonObject && b is JsonObject -> (a.keys + b.keys).forEach {
                walk(a[it], b[it], "$path/${it.replace("~", "~0").replace("/", "~1")}")
            }
            a is JsonArray && b is JsonArray -> repeat(maxOf(a.size, b.size)) {
                walk(a.getOrNull(it), b.getOrNull(it), "$path/$it")
            }
            else -> differences += RequestDifference(path.ifEmpty { "/" }, a, b)
        }
    }
    walk(json.parseToJsonElement(before), json.parseToJsonElement(after), "")
    return differences
}
