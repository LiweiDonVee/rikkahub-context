package me.rerere.ai.registry

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType

@Serializable
enum class ImageGenerationRoute { IMAGES, CHAT }

// Match specific families, never display names, input vision or built-in tools.
private val delimiters = Regex("""[^a-z0-9]+""")
private val nonImage =
    Regex("""\b(?:embed(?:ding)?s?|rerank(?:er)?|video|i2v|t2v|seedance|veo|sora|ocr|caption(?:ing)?)\b""")
private val imagesFamily = Regex(
    """\b(?:gpt-image|chatgpt-image|dall-?e|seedream|qwen-image|stable-diffusion|sdxl|flux-?[12]|imagen-?[34]|grok-imagine-image|grok-2-image|z-image|cogview-?\d*)\b"""
)
private val imageTypes =
    setOf("image", "images", "image_generation", "image-generation", "text-to-image", "text_to_image")
private val chatFamily = Regex("""\b(?:gemini-(?:[a-z0-9]+-)*image|nano-?banana)\b""")

private fun inferredRoute(modelId: String): ImageGenerationRoute? {
    val name = modelId.lowercase().replace(delimiters, "-")
    return when {
        nonImage.containsMatchIn(name) -> null
        chatFamily.containsMatchIn(name) -> ImageGenerationRoute.CHAT
        imagesFamily.containsMatchIn(name) -> ImageGenerationRoute.IMAGES
        Modality.IMAGE in ModelRegistry.MODEL_OUTPUT_MODALITIES.getData(modelId) -> ImageGenerationRoute.CHAT
        else -> null
    }
}

/** Older settings stored the default CHAT + TEXT even for dedicated Images models. */
fun Model.imageGenerationRoute(): ImageGenerationRoute? = when {
    type == ModelType.EMBEDDING -> null
    mediaImageRoute != null -> mediaImageRoute
    type == ModelType.IMAGE -> ImageGenerationRoute.IMAGES
    Modality.IMAGE in outputModalities -> ImageGenerationRoute.CHAT
    outputModalitiesExplicit -> null
    else -> inferredRoute(modelId)
}

private fun JsonElement?.stringValue() = (this as? JsonPrimitive)?.takeIf { it.isString }
    ?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

private fun JsonElement?.tokens(): List<String> = when (this) {
    // Models V2 uses { "type": "image", ... } while the original catalog uses "image".
    is JsonArray -> mapNotNull { item ->
        (item.stringValue() ?: (item as? JsonObject)?.get("type").stringValue())?.lowercase()
    }
    else -> stringValue()?.lowercase()?.split(Regex("""[,+\s]+""")).orEmpty()
}

private fun JsonObject.modalities(direction: String): List<Modality>? {
    val architecture = this["architecture"] as? JsonObject
    val key = direction + "_modalities"
    val values = listOf(
        this[key],
        this[direction + "Modalities"],
        architecture?.get(key),
        (this["modalities"] as? JsonObject)?.get(direction),
    ).firstNotNullOfOrNull { it.tokens().takeIf { tokens -> tokens.isNotEmpty() } } ?: return null
    return Modality.entries.filter { it.name.lowercase() in values }
}

internal fun parseOpenAIModel(element: JsonElement): Model? {
    val obj = element as? JsonObject ?: return null
    val id = obj["id"].stringValue() ?: return null
    val kind = (obj["model_type"] ?: obj["type"] ?: obj["mode"]).stringValue()?.lowercase()
    val endpoints = listOf("supported_endpoints", "supported_endpoint_types", "endpoints", "endpoint")
        .flatMap { obj[it].tokens() }.map { it.trimEnd('/') }
    val declaredOutputs = obj.modalities("output")
    val embedding = kind in setOf("embedding", "embeddings") || endpoints.any {
        it == "embeddings" || it.endsWith("/embeddings")
    }
    val chatEndpoint = endpoints.any { it.endsWith("chat/completions") || it == "chat" }
    val imagesEndpoint = endpoints.any {
        it.endsWith("/images") || it.endsWith("images/generations") || it.endsWith("images/edits") ||
            it.contains("/images/models/") || it in imageTypes || it == "openai-image" || it == "openai_image"
    }
    // Images catalogs describe the image endpoint at the top level. The architecture can also
    // advertise text output, so adding a dual-use model must keep it available for chat.
    val architecture = obj["architecture"] as? JsonObject
    val outputs = when {
        imagesEndpoint && declaredOutputs?.contains(Modality.IMAGE) == true &&
            "text" in architecture?.get("output_modalities").tokens() -> listOf(Modality.TEXT, Modality.IMAGE)
        imagesEndpoint && chatEndpoint && declaredOutputs == null -> listOf(Modality.TEXT, Modality.IMAGE)
        else -> declaredOutputs
    }
    val route = when {
        embedding || kind in setOf("video", "video_generation", "rerank") -> null
        outputs != null && Modality.IMAGE !in outputs -> null
        imagesEndpoint -> ImageGenerationRoute.IMAGES
        outputs?.contains(Modality.TEXT) == true -> ImageGenerationRoute.CHAT
        kind in imageTypes && !chatEndpoint -> ImageGenerationRoute.IMAGES
        chatEndpoint || kind == "chat" || obj["architecture"] is JsonObject ->
            if (outputs != null || kind in imageTypes || inferredRoute(id) != null) ImageGenerationRoute.CHAT else null
        outputs != null -> inferredRoute(id) ?: ImageGenerationRoute.IMAGES
        else -> inferredRoute(id)
    }
    return Model(
        modelId = id,
        displayName = obj["display_name"].stringValue() ?: obj["name"].stringValue() ?: id,
        type = if (embedding) ModelType.EMBEDDING else ModelType.CHAT,
    ).withCatalogDefaults(route, obj.modalities("input"), outputs)
}

internal fun parseGoogleModel(element: JsonElement): Model? {
    val obj = element as? JsonObject ?: return null
    val methods = obj["supportedGenerationMethods"].tokens()
    val type = when {
        "generatecontent" in methods -> ModelType.CHAT
        "embedcontent" in methods -> ModelType.EMBEDDING
        else -> return null // The generateContent adapter cannot run predict-only models.
    }
    val id = obj["name"].stringValue()?.removePrefix("models/")?.takeIf { it.isNotBlank() } ?: return null
    val model = Model(modelId = id, displayName = obj["displayName"].stringValue() ?: id, type = type)
    val outputs = obj.modalities("output")
    val image = outputs?.contains(Modality.IMAGE) ?: (inferredRoute(id) == ImageGenerationRoute.CHAT)
    val route = ImageGenerationRoute.CHAT.takeIf { image && type == ModelType.CHAT }
    return model.withCatalogDefaults(route, obj.modalities("input"), outputs)
}

/** Prefer the advertised Images endpoint without hiding models that can also chat. */
fun Model.forImagesApi(): Model =
    if (Modality.TEXT in outputModalities && Modality.IMAGE in outputModalities) {
        copy(type = ModelType.CHAT, mediaImageRoute = ImageGenerationRoute.IMAGES)
    } else {
        copy(type = ModelType.IMAGE, outputModalities = listOf(Modality.IMAGE))
    }

private fun Model.withCatalogDefaults(
    route: ImageGenerationRoute?,
    inputs: List<Modality>?,
    outputs: List<Modality>?,
): Model = copy(
    inputModalities = inputs?.ifEmpty { null } ?: ModelRegistry.MODEL_INPUT_MODALITIES.getData(modelId),
    outputModalities = when {
        route == null -> listOf(Modality.TEXT)
        outputs != null -> outputs
        route == ImageGenerationRoute.IMAGES -> listOf(Modality.IMAGE)
        else -> listOf(Modality.TEXT, Modality.IMAGE)
    },
    outputModalitiesExplicit = true,
    abilities = ModelRegistry.MODEL_ABILITIES.getData(modelId),
).let { if (route == ImageGenerationRoute.IMAGES) it.forImagesApi() else it }

/** Apply defaults to a new selection, leaving resolved provider metadata alone. */
fun Model.withRegistryDefaults(): Model {
    if (outputModalitiesExplicit) return this
    val defaults = withCatalogDefaults(
        imageGenerationRoute(),
        inputModalities.takeIf { Modality.IMAGE in it },
        outputModalities.takeIf { Modality.IMAGE in it },
    )
    return defaults.copy(abilities = abilities.ifEmpty { defaults.abilities })
}
