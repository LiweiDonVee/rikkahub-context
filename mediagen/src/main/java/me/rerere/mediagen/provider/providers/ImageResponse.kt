package me.rerere.mediagen.provider.providers

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.common.http.GeneratedImages
import me.rerere.common.http.await
import me.rerere.common.http.readImageFiles
import me.rerere.mediagen.model.MediaGenerationError
import me.rerere.mediagen.model.MediaGenerationOutput
import me.rerere.mediagen.model.MediaGenerationStatus
import me.rerere.mediagen.model.MediaGenerationTask
import me.rerere.mediagen.model.MediaGenerationUsage
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import kotlin.uuid.Uuid

internal suspend fun OkHttpClient.executeImages(
    request: Request,
    setting: MediaGenerationProviderSetting,
    provider: String,
    model: String,
    directory: File,
): MediaGenerationTask = withContext(Dispatchers.IO) {
    newMediaCall(request.withCustomHeaders(setting)).await().use { response ->
        response.readImageFiles(directory).asMediaTask(provider, model)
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
    } else {
        null
    }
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
