package me.rerere.rikkahub.data.tavern

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import me.rerere.ai.core.MessageRole

data class TavernGenerationSettings(
    val temperature: Float? = null,
    val topP: Float? = null,
    val maxTokens: Int? = null,
    val maxContext: Int? = null,
    val frequencyPenalty: Float? = null,
    val presencePenalty: Float? = null,
    val topK: Int? = null,
    val minP: Float? = null,
    val repetitionPenalty: Float? = null,
    val stream: Boolean? = null,
    val seed: Int? = null,
    val stopSequences: List<String> = emptyList(),
    val functionCalling: Boolean? = null,
    val stripOldToolCalls: Boolean = false,
)

internal enum class TavernInjectionPosition { RELATIVE, AT_DEPTH, ATTACH }

internal data class TavernPresetPrompt(
    val identifier: String,
    val content: String,
    val role: MessageRole,
    val position: TavernInjectionPosition,
    val depth: Int,
    val order: Int,
    val attachRole: MessageRole?,
    val attachIndex: Int,
    val attachAtStart: Boolean,
    val forbidOverrides: Boolean,
    val marker: Boolean,
    val hasFields: Boolean,
)

internal class TavernPreset(raw: JsonObject?) {
    val document: JsonObject = raw?.tavernObject("data")?.takeIf { "prompts" in it || "prompt_order" in it }
        ?: raw ?: JsonObject(emptyMap())

    private val promptDefinitions = document.tavernObjects("prompts").mapNotNull { prompt ->
        prompt.tavernString("identifier")?.let { it to prompt }
    }.toMap()

    private val rawOrder = (document["prompt_order"] as? JsonArray).orEmpty()
    private val wrappedOrder = rawOrder.indices.filter { index ->
        (rawOrder[index] as? JsonObject)?.containsKey("order") == true
    }
    val promptOrderIndex: Int? =
        wrappedOrder.firstOrNull { (rawOrder[it] as JsonObject).tavernInt("character_id") == 100001 }
            ?: wrappedOrder.firstOrNull { (rawOrder[it] as JsonObject).tavernInt("character_id") == 100000 }
            ?: wrappedOrder.firstOrNull()
    val promptOrder: List<JsonObject> = promptOrderIndex?.let { (rawOrder[it] as JsonObject).tavernObjects("order") }
        ?: rawOrder.filterIsInstance<JsonObject>()

    fun entries(generationType: String): List<TavernPresetPrompt> {
        val identifiers = if (promptOrder.isEmpty()) {
            defaultOrder
        } else {
            val enabled = promptOrder.mapNotNull { entry ->
                entry.tavernString("identifier")?.takeIf { entry.tavernBool("enabled") != false }
            }
            val referenced = promptOrder.mapNotNull { it.tavernString("identifier") }.toSet()
            enabled + generatedMarkers.filterNot { it in referenced }
        }
        return identifiers.distinct().mapNotNull { id ->
            if (id in agentMarkers) return@mapNotNull null
            val definition = promptDefinitions[id]
            if (id !in defaultOrder && id != "enhanceDefinitions" && definition == null) return@mapNotNull null
            val triggers = definition?.tavernStrings("injection_trigger").orEmpty()
            if (triggers.isNotEmpty() && generationType !in triggers) return@mapNotNull null
            val roleName = definition?.tavernString("role")
            val role = MessageRole.fromValueOrNull(roleName)
            TavernPresetPrompt(
                identifier = id,
                content = definition?.tavernString("content") ?: defaultContent[id].orEmpty(),
                role = role ?: MessageRole.SYSTEM,
                position = when (definition?.tavernInt("injection_position")) {
                    1 -> TavernInjectionPosition.AT_DEPTH
                    2 -> TavernInjectionPosition.ATTACH
                    else -> TavernInjectionPosition.RELATIVE
                },
                depth = (definition?.tavernInt("injection_depth") ?: 4).coerceAtLeast(0),
                order = definition?.tavernInt("injection_order") ?: 100,
                attachRole = MessageRole.fromValueOrNull(definition?.tavernString("attach_role")),
                attachIndex = definition?.tavernInt("attach_index") ?: 1,
                attachAtStart = definition?.tavernString("attach_side") == "start",
                forbidOverrides = definition?.tavernBool("forbid_overrides") == true,
                marker = definition?.tavernBool("marker") == true,
                hasFields = definition?.tavernObject("fields")?.isNotEmpty() == true ||
                    role == MessageRole.TOOL || (roleName != null && role == null),
            )
        }
    }

    fun string(key: String): String? = document.tavernString(key)
    fun flag(key: String): Boolean = document.tavernBool(key) == true
    fun integer(key: String): Int? = document.tavernInt(key)

    fun generationSettings(): TavernGenerationSettings = TavernGenerationSettings(
        temperature = float("temperature", "temp_openai"),
        topP = float("top_p", "top_p_openai"),
        maxTokens = positiveInt("openai_max_tokens", "max_tokens", "max_length", "max_new_tokens"),
        maxContext = positiveInt("openai_max_context", "max_context", "truncation_length"),
        frequencyPenalty = float("frequency_penalty", "freq_pen_openai"),
        presencePenalty = float("presence_penalty", "pres_pen_openai"),
        topK = positiveInt("top_k", "top_k_openai"),
        minP = float("min_p", "min_p_openai"),
        repetitionPenalty = float("repetition_penalty", "repetition_penalty_openai", "rep_pen"),
        stream = document.tavernBool("stream_openai") ?: document.tavernBool("stream"),
        seed = document.tavernInt("seed")?.takeIf { it != -1 },
        functionCalling = document.tavernBool("function_calling"),
        stripOldToolCalls = flag("strip_old_tool_calls"),
        stopSequences = listOf(
            "stop",
            "stop_sequences",
            "stopping_strings",
            "custom_stopping_strings"
        ).firstNotNullOfOrNull { key ->
            val strings = document.tavernStrings(key)
            if (strings.isNotEmpty()) strings else document.tavernString(key)?.let(::parseStringArray)
        }.orEmpty().filter(String::isNotEmpty),
    )

    private fun float(vararg keys: String): Float? = keys.firstNotNullOfOrNull { key ->
        (document[key] as? JsonPrimitive)?.floatOrNull?.takeIf(Float::isFinite)
    }

    private fun positiveInt(vararg keys: String): Int? = keys.firstNotNullOfOrNull { key ->
        document.tavernInt(key)?.takeIf { it > 0 }
    }

    private fun parseStringArray(source: String): List<String>? =
        (runCatching { Json.parseToJsonElement(source) }.getOrNull() as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content }

    companion object {
        val defaultOrder = listOf(
            "main", "worldInfoBefore", "personaDescription", "charDescription", "charPersonality",
            "scenario", "nsfw", "worldInfoAfter", "dialogueExamples", "chatHistory", "jailbreak",
        )
        val generatedMarkers = listOf(
            "worldInfoBefore",
            "worldInfoAfter",
            "charDescription",
            "charPersonality",
            "scenario",
            "personaDescription",
        )
        private val defaultContent = mapOf(
            "main" to "Write {{char}}'s next reply in a fictional chat between {{charIfNotGroup}} and {{user}}.",
            "enhanceDefinitions" to
                "If you have more knowledge of {{char}}, add to the character's lore and personality to enhance them but keep the Character Sheet's definitions absolute.",
        )
        private val agentMarkers = setOf("agentSystemPrompt", "agentTaskPrompt", "agentResults")
    }
}

internal fun JsonObject.tavernObject(key: String): JsonObject? = get(key) as? JsonObject
internal fun JsonObject.tavernString(key: String): String? =
    (get(key) as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.contentOrNull
internal fun JsonObject.tavernInt(key: String): Int? = (get(key) as? JsonPrimitive)?.intOrNull
internal fun JsonObject.tavernBool(key: String): Boolean? = (get(key) as? JsonPrimitive)?.booleanOrNull
internal fun JsonObject.tavernObjects(key: String): List<JsonObject> =
    (get(key) as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
internal fun JsonObject.tavernStrings(key: String): List<String> =
    (get(
        key
    ) as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.contentOrNull }

internal fun JsonObject.tavernRole(key: String): MessageRole =
    MessageRole.fromValueOrNull(tavernString(key)) ?: when (tavernInt(key)) {
        1 -> MessageRole.USER
        2 -> MessageRole.ASSISTANT
        else -> MessageRole.SYSTEM
    }
