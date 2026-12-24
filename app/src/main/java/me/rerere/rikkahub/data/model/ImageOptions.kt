package me.rerere.rikkahub.data.model

import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.registry.ImageGenerationRoute
import me.rerere.mediagen.model.MediaKind
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import me.rerere.mediagen.provider.capabilities
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** These are optional controls for the Images wire format. No implicit quality or output defaults. */
data class ImageOptionProfile(
    val qualities: List<String>,
    val supportsOutput: Boolean,
    val supportsComplexity: Boolean,
    val supportsInputFidelity: Boolean,
    val supportsTransparency: Boolean,
)

private val MediaCreationModelSelection.openAiHost: String?
    get() = when (this) {
        is MediaCreationModelSelection.Media -> (provider as? MediaGenerationProviderSetting.OpenAI)?.baseUrl
        is MediaCreationModelSelection.Unified -> (provider as? ProviderSetting.OpenAI)?.baseUrl?.takeIf {
            adapter ==
                null
        }
    }?.toHttpUrlOrNull()?.host

private val MediaCreationModelSelection.imageName get() = model.modelId.substringAfterLast('/').lowercase()

val MediaCreationModelSelection.imageOptions: ImageOptionProfile?
    get() {
        if (!capabilities.openAiImageOptions) return null
        val id = imageName
        if (id.startsWith("dall-e") || id.startsWith("dalle")) {
            return ImageOptionProfile(
                qualities = if (id.endsWith("3")) listOf("standard", "hd") else listOf("standard"),
                supportsOutput = false,
                supportsComplexity = false,
                supportsInputFidelity = false,
                supportsTransparency = false,
            )
        }
        val extended = id.startsWith("gpt-image-2.5") || id.startsWith("gpt-image-2.6")
        val gpt2 = id.startsWith("gpt-image-2")
        val alias = !id.startsWith("gpt-image") && !id.startsWith("chatgpt-image")
        return ImageOptionProfile(
            qualities = listOf("low", "medium", "high", "auto") +
                if (extended) listOf("xhigh", "max") else emptyList(),
            supportsOutput = true,
            supportsComplexity = extended || alias,
            supportsInputFidelity = !gpt2 && !id.startsWith("gpt-image-1-mini"),
            supportsTransparency = !gpt2 || extended,
        )
    }

val MediaCreationModelSelection.canRequestImageUrl: Boolean
    get() = capabilities.openAiImageOptions &&
        !(openAiHost == "api.openai.com" && (imageName.startsWith(
            "gpt-image"
        ) || imageName.startsWith("chatgpt-image")))

val MediaCreationModelSelection.alternateImageRoute: ImageGenerationRoute?
    get() {
        if (model.kind != MediaKind.IMAGE) return null
        when (openAiHost) {
            null, "api.openai.com", "openrouter.ai", "api.apimart.ai", "ark.cn-beijing.volces.com" -> return null
        }
        return if (capabilities.openAiImageOptions) ImageGenerationRoute.CHAT else ImageGenerationRoute.IMAGES
    }

/** A one-record override must retain the original catalog ID and credential owner. */
fun MediaCreationModelSelection.withImageRoute(route: ImageGenerationRoute?): MediaCreationModelSelection {
    if (route == null || route != alternateImageRoute) return this
    return when (this) {
        is MediaCreationModelSelection.Unified -> MediaCreationModelSelection.Unified(
            ownerId,
            providerName,
            provider,
            original,
            route
        )
        is MediaCreationModelSelection.Media -> MediaCreationModelSelection.Media(
            provider,
            model,
            if (route == ImageGenerationRoute.CHAT) {
                chatCapabilities
            } else {
                requireNotNull(provider.capabilities(model.kind))
            },
            route,
        )
    }
}

// The two protocols use different size vocabularies and request bodies. Keep the original version intact.
fun MediaCreationParams.forImageRoute(route: ImageGenerationRoute) = MediaCreationParams(routeOverride = route)

private val rejectedImageRequest = Regex("""^HTTP (400|404|405|415|422|501)\b""")
private val rejectedImageEndpoint = Regex(
    """^HTTP 2\d\d / provider (?:unsupported_endpoint|unsupported_model|model_not_found|route_not_found|404)\b""",
    RegexOption.IGNORE_CASE,
)

fun isImageRouteRejection(message: String?): Boolean = message != null &&
    (rejectedImageRequest.containsMatchIn(message) || rejectedImageEndpoint.containsMatchIn(message))
