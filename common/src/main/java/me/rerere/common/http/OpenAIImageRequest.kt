package me.rerere.common.http

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.File

fun HttpUrl.openAIImageBasePath(): String {
    val path = encodedPath.trimEnd('/')
    val suffix = listOf("/images/generations", "/images/edits", "/chat/completions", "/responses")
        .firstOrNull { path.endsWith(it) }.orEmpty()
    return path.removeSuffix(suffix).trimEnd('/')
}

fun openAIImageUrl(baseUrl: String, edit: Boolean): HttpUrl {
    val url = baseUrl.toHttpUrl()
    val target = if (edit) "/images/edits" else "/images/generations"
    return url.newBuilder().encodedPath(url.openAIImageBasePath() + target).build()
}

fun openAIImageSize(baseUrl: String, modelId: String, size: String?): String? {
    if (size.isNullOrBlank() || size.equals("auto", ignoreCase = true)) return null
    val host = baseUrl.toHttpUrl().host
    return size.takeUnless {
        host == "x.ai" || host.endsWith(".x.ai") || modelId.contains("grok", ignoreCase = true)
    }
}

private val editTypes = mapOf(
    "png" to "image/png",
    "jpg" to "image/jpeg",
    "jpeg" to "image/jpeg",
    "webp" to "image/webp",
)

// Staging may preserve the picker extension even after converting the image.
fun File.openAIImageMimeType(): String? {
    require(isFile) { "Image file does not exist: $path" }
    val bytes = ByteArray(12)
    val length = inputStream().use { input ->
        var offset = 0
        while (offset < bytes.size) {
            val count = input.read(bytes, offset, bytes.size - offset)
            if (count <= 0) break
            offset += count
        }
        offset
    }
    return when {
        length >= 8 && bytes.copyOf(8).contentEquals(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)) -> "image/png"
        length >= 3 && bytes[0].toInt() == -1 && bytes[1].toInt() == -40 && bytes[2].toInt() == -1 -> "image/jpeg"
        length == 12 && bytes.decodeToString(0, 4) == "RIFF" && bytes.decodeToString(8, 12) == "WEBP" -> "image/webp"
        else -> editTypes[extension.lowercase()]
    }
}

fun openAIImageEditBody(fields: JsonObject, files: List<File>, field: String?): MultipartBody {
    require(files.isNotEmpty()) { "At least one image is required" }
    val name = field ?: if (files.size == 1) "image" else "image[]"
    require(name == "image" || name == "image[]") { "Invalid image field" }
    val builder = MultipartBody.Builder().setType(MultipartBody.FORM)
    fields.forEach { (key, value) ->
        if (key != "image" && key != "image[]") {
            builder.addFormDataPart(key, (value as? JsonPrimitive)?.contentOrNull ?: value.toString())
        }
    }
    files.forEach { file ->
        val type = requireNotNull(file.openAIImageMimeType()) {
            "Unsupported image file type for OpenAI edit: ${file.extension}"
        }
        val filename = if (editTypes[file.extension.lowercase()] == type) {
            file.name
        } else {
            val extension = if (type == "image/jpeg") "jpg" else type.substringAfter('/')
            "${file.nameWithoutExtension}.$extension"
        }
        builder.addFormDataPart(name, filename, file.asRequestBody(type.toMediaType()))
    }
    return builder.build()
}
