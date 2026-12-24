package me.rerere.rikkahub.data.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import me.rerere.mediagen.model.MediaKind
import me.rerere.mediagen.provider.MediaGenerationParameter
import me.rerere.mediagen.provider.MediaGenerationProviderSetting

internal data class RawMediaDraft(
    val prompt: String?,
    val params: MediaCreationParams,
    val warnings: List<String>,
)

private const val IGNORED = "只提取提示词和可编辑的生成参数。模型、接口、认证、工具及其他未映射字段不会导入。"
private const val ASSETS = "请求中的素材、路径和网址不会导入。请在创作区确认或重新选择素材。"
private const val PARTIAL = "仅提取最后一条用户消息的文字，不导入其他消息或非文字内容。"

private val assetKeys = setOf(
    "image", "image[]", "images", "image_url", "image_urls", "image_with_roles", "video_url", "video_urls",
    "audio_url", "audio_urls", "media", "input_references", "frame_images", "inlineData", "fileData", "mask",
)
private val pixels = Regex("""([1-9][0-9]*)\s*[xX*]\s*([1-9][0-9]*)""")
private val ratio = Regex("""[1-9][0-9]*:[1-9][0-9]*|adaptive|auto""")
private val resolution = Regex("""[1-9][0-9]*(?:\.[0-9]+)?[kKpP]|auto""")
private val JsonElement?.text get() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

/** Only descend into the wire containers used by our adapters. Tool arguments and metadata are never prompts. */
private class MediaFields {
    val warnings = linkedSetOf<String>()
    val parameters = linkedMapOf<String, JsonElement>()
    var prompt: String? = null

    private fun addPrompt(value: String?) {
        if (value.isNullOrBlank()) warnings += IGNORED
        else if (prompt != null) warnings += "请求含多组提示词，只采用第一组。"
        else prompt = value
    }

    private fun parts(value: JsonElement?) {
        if (value !is JsonArray) return addPrompt(value.text)
        val lines = value.mapNotNull { part ->
            val item = part as? JsonObject
            when {
                item == null -> null
                item.keys.any { it in assetKeys } -> { warnings += ASSETS; null }
                "type" in item && item["type"].text !in listOf("text", "input_text") -> null
                item["thought"] == JsonPrimitive(true) -> null
                else -> {
                    if (item.keys.any { it != "text" && it != "type" }) warnings += IGNORED
                    item["text"].text
                }
            }
        }
        if (lines.size != value.size) warnings += PARTIAL
        addPrompt(lines.joinToString("\n"))
    }

    private fun messages(value: JsonElement, gemini: Boolean) {
        val messages = value as? JsonArray ?: run { warnings += IGNORED; return }
        val user = messages.filterIsInstance<JsonObject>().lastOrNull {
            it["role"].text == "user" || (gemini && "role" !in it)
        }
        if (user == null || messages.size != 1) warnings += PARTIAL
        if (user != null) {
            val key = if (gemini) "parts" else "content"
            if (user.keys.any { it != "role" && it != key }) warnings += IGNORED
            parts(user[key])
        }
    }

    fun read(body: JsonObject, container: String = "root") {
        for ((key, value) in body) {
            if (container != "root") {
                val allowed = when (container) {
                    "input" -> key in listOf("prompt", "messages", "media")
                    "generationConfig" -> key == "imageConfig"
                    "parameters" -> key in listOf("size", "n", "watermark", "seed", "prompt_extend", "resolution", "ratio", "duration", "audio")
                    else -> key in listOf("aspectRatio", "imageSize", "aspect_ratio", "image_size")
                }
                if (!allowed) {
                    warnings += if (key in assetKeys) ASSETS else IGNORED
                    continue
                }
            }
            when (key) {
                "prompt" -> addPrompt(value.text)
                "content" -> parts(value)
                "messages", "contents" -> messages(value, gemini = key == "contents")
                "input" -> when (value) {
                    is JsonObject -> read(value, key)
                    is JsonArray -> messages(value, gemini = false)
                    else -> addPrompt(value.text)
                }
                "generationConfig", "imageConfig", "image_config", "parameters" ->
                    if (value is JsonObject) read(value, key) else warnings += IGNORED
                in assetKeys -> warnings += ASSETS
                else -> {
                    val name = when (key) {
                        "size" -> if (value.text?.contains(':') == true) "aspect_ratio" else "resolution"
                        "image_size", "imageSize" -> "resolution"
                        "aspectRatio", "ratio" -> "aspect_ratio"
                        "count" -> "n"
                        "audio" -> "generate_audio"
                        "aigc_watermark" -> "watermark"
                        else -> key
                    }
                    if (parameters.put(name, value) != null) warnings += "同一参数有多种写法，只采用最后一项。"
                }
            }
        }
    }
}

internal fun parseRawMediaDraft(
    raw: String,
    existing: MediaCreationParams,
    selection: MediaCreationModelSelection,
    hasAssets: Boolean,
): RawMediaDraft {
    val body = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
        ?: throw IllegalArgumentException("请粘贴完整的媒体生成请求 JSON 对象。")
    val fields = MediaFields().apply { read(body) }
    val warnings = fields.warnings
    val supported = selection.capabilities.parameters
    val profile = selection.imageOptions
    var imported = false
    fun <T : Any> read(
        name: String,
        enabled: Boolean,
        parse: (JsonPrimitive) -> T?,
    ): T? {
        val value = fields.parameters.remove(name) ?: return null
        val result = if (enabled && value is JsonPrimitive) parse(value) else null
        if (result != null) imported = true
        else warnings += "已跳过 $name，当前设置不支持或值无效。"
        return result
    }

    val adapter = when (selection) {
        is MediaCreationModelSelection.Media -> selection.provider
        is MediaCreationModelSelection.Unified -> selection.adapter
    }
    val apiMartImage = adapter is MediaGenerationProviderSetting.ApiMart && selection.model.kind == MediaKind.IMAGE
    val size = read("resolution", MediaGenerationParameter.RESOLUTION in supported) { value ->
        val text = value.text?.trim() ?: return@read null
        val match = pixels.matchEntire(text)
        when {
            match != null && apiMartImage && existing.aspectRatio != null -> null
            match != null -> "${match.groupValues[1]}x${match.groupValues[2]}"
            resolution.matches(text) -> text
            else -> null
        }
    } ?: existing.resolution
    val aspect = read("aspect_ratio", MediaGenerationParameter.ASPECT_RATIO in supported) {
        it.text?.trim()?.takeIf { value -> ratio.matches(value) && !(apiMartImage && size?.matches(pixels) == true) }
    }
    val output = profile?.supportsOutput == true
    val format = read("output_format", output) { value ->
        value.text?.takeIf {
            it in listOf("png", "jpeg", "webp") &&
                !(it == "jpeg" && existing.background == "transparent" && fields.parameters["background"].text != "opaque")
        }
    } ?: existing.outputFormat
    val params = existing.copy(
        resolution = size,
        aspectRatio = aspect ?: existing.aspectRatio,
        count = read("n", MediaGenerationParameter.COUNT in supported) { it.intOrNull?.takeIf { n -> n > 0 } }
            ?: existing.count,
        durationSeconds = read("duration", MediaGenerationParameter.DURATION in supported) {
            it.intOrNull?.takeIf { duration -> duration > 0 || duration == -1 }
        } ?: existing.durationSeconds,
        generateAudio = read("generate_audio", MediaGenerationParameter.GENERATE_AUDIO in supported) { it.booleanOrNull }
            ?: existing.generateAudio,
        watermark = read("watermark", MediaGenerationParameter.WATERMARK in supported) { it.booleanOrNull }
            ?: existing.watermark,
        seed = read("seed", MediaGenerationParameter.SEED in supported) { it.longOrNull?.takeIf { value -> value >= 0 } } ?: existing.seed,
        promptEnhancement = read("prompt_extend", MediaGenerationParameter.PROMPT_ENHANCEMENT in supported) {
            it.booleanOrNull
        } ?: existing.promptEnhancement,
        quality = read("quality", profile != null) { it.text?.takeIf { q -> q in profile?.qualities.orEmpty() } }
            ?: existing.quality,
        outputFormat = format,
        outputCompression = read("output_compression", output && format in listOf("jpeg", "webp")) {
            it.intOrNull?.takeIf { n -> n in 0..100 }
        } ?: existing.outputCompression,
        background = read("background", output) {
            it.text?.takeIf { bg -> bg == "opaque" || (bg == "transparent" && profile?.supportsTransparency == true && format != "jpeg") }
        } ?: existing.background,
        complexity = read("complexity", profile?.supportsComplexity == true) {
            it.text?.takeIf { c -> c in listOf("low", "medium", "high") }
        } ?: existing.complexity,
        inputFidelity = read("input_fidelity", hasAssets && profile?.supportsInputFidelity == true) {
            it.text?.takeIf { fidelity -> fidelity == "low" || fidelity == "high" }
        } ?: existing.inputFidelity,
    )
    require(imported || fields.prompt != null) { "没有可用内容。请提供提示词或当前模型支持的生成参数，素材请另行选择。" }
    if (fields.parameters.isNotEmpty()) warnings += IGNORED
    val enableOptions = imported && existing.minimalRequest && profile != null
    if (enableOptions) warnings += "已退出最小请求模式，导入的生成参数和原有设置将一起生效。"
    return RawMediaDraft(fields.prompt, if (enableOptions) params.copy(minimalRequest = false) else params, warnings.toList())
}
