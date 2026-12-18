package me.rerere.rikkahub.data.tavern

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkahub.data.model.TavernProfile
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.Base64

data class TavernCardImport(
    val profile: TavernProfile,
    val image: ByteArray? = null,
    val imageMimeType: String? = null,
    val charxSource: ByteArray? = null,
)

object TavernProfileCodec {
    private val prettyJson = Json { prettyPrint = true }
    private val emptyArray = JsonArray(emptyList())
    private val emptyObject = JsonObject(emptyMap())

    // Only portable prompt, template, and sampling settings go into a shared preset file.
    private val portablePresetFields = setOf(
        "name", "prompts", "prompt_order", "temperature", "frequency_penalty", "presence_penalty",
        "top_p", "top_k", "top_a", "min_p", "repetition_penalty", "openai_max_context",
        "openai_max_tokens", "seed", "wrap_in_quotes", "names_behavior", "send_if_empty",
        "impersonation_prompt", "new_chat_prompt", "new_group_chat_prompt",
        "new_example_chat_prompt", "continue_nudge_prompt", "wi_format", "scenario_format",
        "personality_format", "group_nudge_prompt", "stream_openai", "squash_system_messages",
        "reasoning_effort", "verbosity", "strip_examples", "pin_examples",
        "temp_openai", "top_p_openai", "max_tokens", "max_length", "max_new_tokens",
        "max_context", "truncation_length", "freq_pen_openai", "pres_pen_openai", "top_k_openai", "min_p_openai",
        "repetition_penalty_openai", "rep_pen", "stream", "stop", "stop_sequences", "stopping_strings",
        "custom_stopping_strings", "prefer_character_prompt", "prefer_character_jailbreak",
        "function_calling", "strip_old_tool_calls",
    )

    private val portableWorldFields = setOf(
        "world_info_depth", "world_info_min_activations", "world_info_min_activations_depth_max",
        "world_info_max_recursion_steps", "world_info_budget", "world_info_budget_cap", "world_info_include_names",
        "world_info_recursive", "world_info_case_sensitive", "world_info_match_whole_words",
        "world_info_use_group_scoring", "world_info_character_strategy",
    )

    fun newCard(name: String): TavernProfile = TavernProfile(
        card = JsonObject(
            mapOf(
                "spec" to JsonPrimitive(CARD_V3),
                "spec_version" to JsonPrimitive("3.0"),
                "data" to JsonObject(
                    listOf(
                        "description", "personality", "scenario", "first_mes", "mes_example",
                        "creator_notes", "system_prompt", "post_history_instructions", "creator",
                        "character_version",
                    ).associateWith<String, JsonElement> { JsonPrimitive("") } + mapOf(
                        "name" to JsonPrimitive(name.ifBlank { "Character" }),
                        "alternate_greetings" to emptyArray,
                        "group_only_greetings" to emptyArray,
                        "tags" to emptyArray,
                        "extensions" to emptyObject,
                    ),
                ),
            ),
        ),
    )

    fun cardData(profile: TavernProfile): JsonObject =
        profile.card["data"] as? JsonObject ?: error("Tavern character card is missing its data object.")

    fun greetings(profile: TavernProfile): List<String> {
        val data = cardData(profile)
        val alternates = (data["alternate_greetings"] as? JsonArray).orEmpty()
        return (listOfNotNull(data["first_mes"]) + alternates).mapNotNull {
            it.tavernString()?.takeIf(String::isNotBlank)
        }
    }

    fun readJson(text: String): JsonObject {
        require(text.length <= MAX_TAVERN_DOCUMENT_BYTES) { "Tavern JSON document is too large." }
        val element = try {
            Json.parseToJsonElement(text.removePrefix("\uFEFF"))
        } catch (_: SerializationException) {
            throw IllegalArgumentException("Invalid Tavern JSON document.")
        }
        return element as? JsonObject ?: throw IllegalArgumentException("Expected a Tavern JSON object.")
    }

    fun readJsonText(input: InputStream): String = input.readTavernBytes(MAX_TAVERN_DOCUMENT_BYTES).tavernUtf8()

    fun readCarrierBytes(input: InputStream): ByteArray = input.readTavernBytes(MAX_TAVERN_FILE_BYTES)

    fun writeJson(document: JsonObject): String = prettyJson.encodeToString(JsonObject.serializer(), document)

    fun parseCard(text: String): TavernProfile = validateCard(readJson(text))

    internal fun validateCard(document: JsonObject): TavernProfile {
        require(document["spec"].tavernString() in setOf(CARD_V2, CARD_V3)) {
            "Expected a V2 or V3 Tavern character card."
        }
        val profile = TavernProfile(document)
        require(cardData(profile)["name"].tavernString() != null) {
            "Tavern character card is missing its name."
        }
        return profile
    }

    fun updateCard(profile: TavernProfile, changes: Map<String, JsonElement>): TavernProfile {
        val card = JsonObject(profile.card + ("data" to JsonObject(cardData(profile) + changes)))
        validateCard(card)
        return profile.copy(card = card)
    }

    fun parseWorldBook(text: String): JsonObject {
        val document = readJson(text)
        val book = if (document["spec"].tavernString() == "lorebook_v3") {
            document["data"] as? JsonObject
        } else {
            document
        }
        val entries = when (val value = book?.get("entries")) {
            is JsonArray -> value
            is JsonObject -> value.values
            else -> throw IllegalArgumentException("Tavern world book is missing its entries.")
        }
        require(entries.all { it is JsonObject }) { "Tavern world book entries must be JSON objects." }
        return document
    }

    fun parsePreset(text: String): JsonObject {
        val document = readJson(text)
        val body = presetBody(document)
        require(body["prompts"] is JsonArray || body["prompt_order"] is JsonArray) {
            "Expected a Tavern Chat Completion preset with prompts or prompt order."
        }
        return document
    }

    fun exportPreset(document: JsonObject): String = writeJson(portablePreset(document))

    internal fun portablePreset(document: JsonObject): JsonObject {
        val fields = presetBody(document).filterKeys(portablePresetFields::contains).toMutableMap()
        document["name"]?.let { fields.putIfAbsent("name", it) }
        fields.putAll(document.filterKeys(portableWorldFields::contains))
        (document["world_info_settings"] as? JsonObject)?.let { settings ->
            fields["world_info_settings"] = JsonObject(settings.filterKeys(portableWorldFields::contains))
        }
        return JsonObject(fields)
    }

    private fun presetBody(document: JsonObject): JsonObject =
        (document["data"] as? JsonObject)?.takeIf { "prompts" in it || "prompt_order" in it } ?: document

    fun parsePersona(text: String): JsonObject = parsePersonas(text).singleOrNull()
        ?: throw IllegalArgumentException("Choose a Persona from this backup.")

    fun parsePersonas(text: String): List<JsonObject> {
        val document = readJson(text)
        val names = document["personas"] as? JsonObject
        val descriptions = document["persona_descriptions"] as? JsonObject
        if (names == null && descriptions == null) {
            require(document["name"].tavernString() != null || isPersonaDescription(document["description"])) {
                "Expected a Tavern Persona or a Persona backup."
            }
            return listOf(document)
        }

        val ids = names.orEmpty().keys + descriptions.orEmpty().keys
        val preferred = document["default_persona"].tavernString()?.takeIf(ids::contains)
        val personas = (listOfNotNull(preferred) + ids.filterNot { it == preferred }).mapNotNull { id ->
            val name = names?.get(id).tavernString()
            val description = descriptions?.get(id)?.takeIf(::isPersonaDescription)
            if (name == null && description == null) return@mapNotNull null
            JsonObject(buildMap {
                put("name", JsonPrimitive(name ?: "[Unnamed Persona]"))
                if (description != null) put("description", description)
            })
        }
        require(personas.isNotEmpty()) { "The Tavern Persona backup is empty." }
        return personas
    }

    private fun isPersonaDescription(value: JsonElement?): Boolean =
        value is JsonObject || value.tavernString() != null

    fun importPersonas(input: InputStream): List<JsonObject> {
        val source = input.buffered()
        val prefix = peek(source)
        val text = if (TavernPng.isPng(prefix)) {
            val image = source.readTavernBytes(MAX_TAVERN_FILE_BYTES)
            TavernPng.text(image, listOf("persona")).firstOrNull()?.second
                ?: throw IllegalArgumentException("PNG has no Tavern Persona metadata.")
        } else {
            source.readTavernBytes(MAX_TAVERN_DOCUMENT_BYTES).tavernUtf8()
        }
        return parsePersonas(text)
    }

    fun importCard(input: InputStream): TavernCardImport {
        val source = input.buffered()
        val prefix = peek(source)
        return when {
            TavernPng.isPng(prefix) -> {
                val image = source.readTavernBytes(MAX_TAVERN_FILE_BYTES)
                TavernCardImport(readPngCard(image).second, image, "image/png")
            }

            TavernCharx.isZip(prefix) -> TavernCharx.importCard(
                source.readTavernBytes(MAX_TAVERN_FILE_BYTES),
            )

            else -> {
                val profile = parseCard(source.readTavernBytes(MAX_TAVERN_DOCUMENT_BYTES).tavernUtf8())
                val image = inlineRaster(mainIcon(cardData(profile))?.get("uri").tavernString())
                TavernCardImport(profile, image, image?.let(::rasterMimeType))
            }
        }
    }

    fun exportJson(profile: TavernProfile): String = writeJson(validateCard(profile.card).card)

    fun exportPng(profile: TavernProfile, originalPng: ByteArray? = null): ByteArray {
        validateCard(profile.card)
        val image = originalPng ?: TavernPng.blank
        val keyword = if (profile.card["spec"].tavernString() == CARD_V3) "ccv3" else "chara"
        val existing = originalPng?.let { runCatching { readPngCard(it) }.getOrNull() }
        if (existing != null && existing.first == keyword && existing.second.card == profile.card) return image
        val payload = Base64.getEncoder().encodeToString(profile.card.tavernJsonBytes())
        return TavernPng.replaceCard(image, keyword, payload)
    }

    fun exportCharx(
        profile: TavernProfile,
        originalCharx: ByteArray? = null,
        cardImage: ByteArray? = null,
    ): ByteArray {
        validateCard(profile.card)
        return TavernCharx.exportCard(profile, originalCharx, cardImage)
    }

    internal fun mainIcon(data: JsonObject): JsonObject? {
        val icons = (data["assets"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            .filter { it["type"].tavernString() == "icon" }
        return icons.firstOrNull { it["name"].tavernString() == "main" } ?: icons.firstOrNull()
    }

    internal fun inlineRaster(uri: String?): ByteArray? {
        if (uri == null || !uri.startsWith("data:image/")) return null
        val separator = uri.indexOf(',')
        if (separator < 0 || !uri.substring(0, separator).endsWith(";base64")) return null
        val image = try {
            decodeTavernBase64(uri.substring(separator + 1), MAX_TAVERN_DOCUMENT_BYTES)
        } catch (_: IllegalArgumentException) {
            return null
        }
        return image.takeIf { rasterMimeType(it) == uri.substringAfter("data:").substringBefore(';') }
    }

    private fun readPngCard(image: ByteArray): Pair<String, TavernProfile> =
        TavernPng.text(image, listOf("ccv3", "chara")).firstNotNullOfOrNull { (keyword, value) ->
            runCatching {
                val profile = parseCard(decodeTavernBase64(value, MAX_TAVERN_DOCUMENT_BYTES).tavernUtf8())
                require(keyword != "ccv3" || profile.card["spec"].tavernString() == CARD_V3)
                keyword to profile
            }.getOrNull()
        } ?: throw IllegalArgumentException("PNG has no readable V2 or V3 Tavern character card.")

    private fun peek(source: InputStream): ByteArray {
        source.mark(8)
        val prefix = ByteArrayOutputStream(8)
        repeat(8) {
            val value = source.read()
            if (value != -1) prefix.write(value)
        }
        source.reset()
        return prefix.toByteArray()
    }
}

internal const val CARD_V2 = "chara_card_v2"
internal const val CARD_V3 = "chara_card_v3"
internal const val MAX_TAVERN_DOCUMENT_BYTES = 16 * 1024 * 1024
internal const val MAX_TAVERN_FILE_BYTES = 64 * 1024 * 1024

internal fun JsonElement?.tavernString(): String? =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun JsonObject.tavernJsonBytes(): ByteArray = toString().encodeToByteArray().also {
    require(it.size <= MAX_TAVERN_DOCUMENT_BYTES) { "Tavern JSON document is too large." }
}

internal fun ByteArray.tavernUtf8(): String = decodeToString(throwOnInvalidSequence = true)

internal fun ByteArray.hasTavernPrefix(prefix: ByteArray, offset: Int = 0): Boolean =
    size - offset >= prefix.size && prefix.indices.all { this[offset + it] == prefix[it] }

internal fun InputStream.readTavernBytes(limit: Int): ByteArray =
    ByteArrayOutputStream().also { copyTavernBytes(it, limit) }.toByteArray()

internal fun InputStream.copyTavernBytes(output: OutputStream?, limit: Int): Int {
    var count = 0
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    while (true) {
        val read = read(buffer)
        if (read == -1) return count
        count += read
        require(count <= limit) { "Tavern file exceeds the supported size." }
        output?.write(buffer, 0, read)
    }
}

internal fun decodeTavernBase64(text: String, limit: Int): ByteArray {
    require(text.length <= (limit + 2) / 3 * 4 + 4096) { "Tavern attachment is too large." }
    val data = Base64.getDecoder().decode(text.filterNot(Char::isWhitespace))
    require(data.size <= limit) { "Tavern attachment is too large." }
    return data
}

internal fun rasterMimeType(bytes: ByteArray): String? = when {
    TavernPng.isPng(bytes) -> "image/png"
    bytes.hasTavernPrefix(byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte())) -> "image/jpeg"
    bytes.hasTavernPrefix("RIFF".encodeToByteArray()) &&
        bytes.hasTavernPrefix("WEBP".encodeToByteArray(), 8) -> "image/webp"
    else -> null
}
