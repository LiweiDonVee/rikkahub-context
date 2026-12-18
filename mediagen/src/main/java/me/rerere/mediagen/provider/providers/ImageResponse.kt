package me.rerere.mediagen.provider.providers

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.common.http.GeneratedImages
import me.rerere.common.http.await
import me.rerere.common.http.readGeneratedImages
import me.rerere.mediagen.model.MediaGenerationError
import me.rerere.mediagen.model.MediaGenerationOutput
import me.rerere.mediagen.model.MediaGenerationStatus
import me.rerere.mediagen.model.MediaGenerationTask
import me.rerere.mediagen.model.MediaGenerationUsage
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import kotlin.uuid.Uuid

internal suspend fun OkHttpClient.executeImages(
    request: Request,
    provider: String,
    model: String,
    directory: File,
): MediaGenerationTask = withContext(Dispatchers.IO) {
    newCall(request).await().use { response ->
        if (!response.isSuccessful) {
            val text = response.peekBody(65536).string()
            val root = runCatching { mediaGenerationJson.parseToJsonElement(text) as? kotlinx.serialization.json.JsonObject }
                .getOrNull()
            val error = root?.obj("error") ?: root
            throw MediaGenerationApiException(
                provider, response.code, error?.string("code") ?: error?.string("type"),
                error?.string("message")?.take(512) ?: response.message,
            )
        }
        response.body.readGeneratedImages(directory).asMediaTask(provider, model)
    }
}

fun GeneratedImages.asMediaTask(provider: String, fallbackModel: String): MediaGenerationTask {
    val outputs = images.map { image ->
        val format = image.mimeType?.substringBefore(';')?.lowercase()?.removePrefix("image/")
        MediaGenerationOutput(
            file = image.file,
            url = image.url,
            mimeType = imageMimeType(format ?: image.url?.urlFileExtension(), "image/png"),
            resolution = image.resolution,
        )
    }
    val error = if (outputs.isEmpty()) {
        MediaGenerationError(
            code = errorCode ?: finishReason?.takeIf { it.matches(Regex("[a-zA-Z0-9_-]{1,48}")) },
            message = errorMessage ?: "The provider returned no final image",
        )
    } else null
    return MediaGenerationTask(
        id = Uuid.random().toString(),
        provider = provider,
        model = model ?: fallbackModel,
        status = if (error == null) MediaGenerationStatus.SUCCEEDED else MediaGenerationStatus.FAILED,
        outputs = outputs,
        error = error,
        createdAtEpochSeconds = created,
        usage = totalTokens?.let { MediaGenerationUsage(totalTokens = it) },
    )
}
