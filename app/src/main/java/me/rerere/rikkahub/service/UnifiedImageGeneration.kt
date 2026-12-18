package me.rerere.rikkahub.service

import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.ImageEditParams
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.registry.ImageGenerationRoute
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.encodeBase64
import me.rerere.common.http.ImageResponseException
import me.rerere.mediagen.model.MediaGenerationError
import me.rerere.mediagen.model.MediaGenerationInput
import me.rerere.mediagen.model.MediaGenerationRequest
import me.rerere.mediagen.model.MediaGenerationStatus
import me.rerere.mediagen.model.MediaGenerationTask
import me.rerere.mediagen.provider.providers.asMediaTask
import java.io.File
import kotlin.uuid.Uuid

/** The service has already resolved provider overrides and staged each input in the record directory. */
internal suspend fun ProviderManager.createUnifiedImage(
    provider: ProviderSetting,
    model: Model,
    route: ImageGenerationRoute,
    request: MediaGenerationRequest,
): MediaGenerationTask = withContext(Dispatchers.IO) {
    val prompt = requireNotNull(request.prompt?.takeIf { it.isNotBlank() }) { "Image generation requires a prompt" }
    val files = request.inputs.map {
        require(it is MediaGenerationInput.Image) { "Only reference images are supported" }
        File(it.url.removePrefix("file://")).also { file ->
            require(file.isFile && file.length() > 0) { "Reference image is missing or empty" }
        }
    }

    val task = MediaGenerationTask(
        id = Uuid.random().toString(),
        provider = provider.id.toString(),
        model = model.modelId,
        status = MediaGenerationStatus.FAILED,
    )
    val directory = requireNotNull(request.imageDirectory)
    fun secrets() = buildList {
        add(prompt)
        if (provider is ProviderSetting.ApiKey) addAll(provider.apiKey.split(Regex("""[\s,]+""")))
        if (provider is ProviderSetting.Google) add(provider.privateKey)
        (provider.customHeaders + model.customHeaders).forEach { add(it.value) }
    }
    val result = try {
        when (route) {
            ImageGenerationRoute.IMAGES -> {
                require(provider is ProviderSetting.OpenAI)
                val count = request.count ?: 1
                val size = request.resolution.orEmpty()
                val body = model.customBodies.filterNot {
                    it.key in setOf("model", "prompt", "n", "image", "image[]", "input_references", "stream") ||
                        (it.key == "size" && size.isNotBlank())
                }
                if (files.isEmpty()) {
                    generateImageFiles(
                        provider,
                        ImageGenerationParams(
                            model = model,
                            prompt = prompt,
                            numOfImages = count,
                            size = size,
                            customHeaders = model.customHeaders,
                            customBody = body,
                        ),
                        directory,
                    )
                } else {
                    editImageFiles(
                        provider,
                        ImageEditParams(
                            model = model,
                            prompt = prompt,
                            images = files.map { it.absolutePath },
                            numOfImages = count,
                            size = size,
                            customHeaders = model.customHeaders,
                            customBody = body,
                        ),
                        directory,
                    )
                }
            }
            ImageGenerationRoute.CHAT -> {
                // Use only the selected protocol, without changing the user's chat settings.
                val setting = when (provider) {
                    is ProviderSetting.OpenAI -> provider.copy(
                        baseUrl = provider.baseUrl.trimEnd('/'),
                        useResponseApi = false
                    )
                    is ProviderSetting.Google -> provider.copy(useInteractionsApi = false)
                    else -> error("Unsupported chat image provider")
                }
                val message = UIMessage(
                    role = MessageRole.USER,
                    parts = buildList {
                        add(UIMessagePart.Text(prompt))
                        files.forEach { file ->
                            // Encode once here so a bad reference fails the request instead of being silently dropped.
                            val image = UIMessagePart.Image(file.toUri().toString()).encodeBase64().getOrThrow()
                            add(UIMessagePart.Image(image.base64))
                        }
                    }
                )
                generateChatImageFiles(
                    setting,
                    listOf(message),
                    TextGenerationParams(
                        model = model.copy(outputModalities = model.imageModalities()),
                        customHeaders = model.customHeaders,
                        customBody = model.imageChatBody(request, setting is ProviderSetting.Google),
                    ),
                    directory,
                )
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        return@withContext task.copy(error = e.imageGenerationError(secrets()))
    }
    val media = result.asMediaTask(task.provider, task.model.orEmpty())
    if (media.error != null) {
        val error = requireNotNull(media.error)
        val sensitive = secrets()
        media.copy(error = error.copy(
            code = error.code?.redact(sensitive)?.take(48),
            message = error.message.redact(sensitive).take(240),
        ))
    } else {
        media
    }
}

private fun Model.imageModalities() = (outputModalities + Modality.IMAGE).distinct()

internal fun Model.imageChatBody(request: MediaGenerationRequest, google: Boolean): List<CustomBody> {
    val modalities = JsonArray(imageModalities().map {
        JsonPrimitive(if (google) it.name else it.name.lowercase())
    })
    val config = buildJsonObject {
        request.aspectRatio?.takeIf { it.isNotBlank() }?.let { put(if (google) "aspectRatio" else "aspect_ratio", it) }
        request.resolution?.takeIf { it.isNotBlank() }?.let { put(if (google) "imageSize" else "image_size", it) }
    }
    // The adapters recursively merge objects in order. Keep unrelated model defaults.
    return buildList {
        addAll(customBodies.filterNot { it.key in setOf("model", "messages", "contents", "stream") })
        if (google) {
            add(CustomBody("generationConfig", buildJsonObject {
                put("responseModalities", modalities)
                if (config.isNotEmpty()) put("imageConfig", config)
            }))
        } else {
            add(CustomBody("modalities", modalities))
            if (config.isNotEmpty()) add(CustomBody("image_config", config))
        }
    }
}

private fun String.redact(secrets: List<String>): String {
    var text = this
    secrets.filter(String::isNotBlank).sortedByDescending { it.length }.forEach {
        text = text.replace(it, "[redacted]")
    }
    return text.replace(
        Regex("""(?i)(?:https?://|data:|sk-|AIza|bearer\s+|(?:api[_-]?key|token|password)\s*[:=]\s*)\S+"""),
        "[redacted]"
    )
        .replace(Regex("""\s+"""), " ").trim()
}

/** Adapter exceptions can contain a full response. Never forward arbitrary bodies or exception text. */
internal fun Exception.imageGenerationError(secrets: List<String>): MediaGenerationError {
    if (this is ImageResponseException) {
        val http = "HTTP $httpStatus"
        if (readFailed) {
            return MediaGenerationError(
                code = "$http / read/decode",
                message = "Could not read or decode the image service response",
            )
        }
        val detail = providerCode?.redact(secrets)?.takeIf { it.isNotBlank() }
        val source = if (httpStatus in 200..299) {
            "$http / provider" + (detail?.let { " $it" } ?: "")
        } else {
            listOfNotNull(http, detail).joinToString(" / ")
        }
        return MediaGenerationError(
            code = source.take(48),
            message = providerMessage?.redact(secrets)?.take(240)?.takeIf { it.isNotBlank() }
                ?: "The image service returned an error",
        )
    }
    return MediaGenerationError(
        message = if (this is java.io.IOException) {
            "Image request failed (${javaClass.simpleName})"
        } else {
            "Could not process the image request or response (${javaClass.simpleName})"
        },
    )
}
