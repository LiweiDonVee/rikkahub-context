package me.rerere.common.http

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.Response
import java.io.File

/** Keep untrusted provider details out of exception messages and logs. */
class ImageResponseException internal constructor(
    val httpStatus: Int,
    val providerCode: String? = null,
    val providerMessage: String? = null,
    val readFailed: Boolean = false,
) : Exception("Image response failed (HTTP $httpStatus)")

fun Response.readImageFiles(directory: File): GeneratedImages {
    if (!isSuccessful) {
        // A broken error page must not replace the actual status with a transport error.
        val detail = try {
            peekBody(65537).use { if (it.contentLength() <= 65536) it.string().trim() else null }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            throw ImageResponseException(code, readFailed = true)
        }
        val root = detail?.takeIf { it.startsWith('{') }?.let {
            runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull()
        }
        val error = root?.get("error") as? JsonObject ?: root
        fun field(key: String) = (error?.get(key) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        // Never echo an arbitrary proxy page, even if it is served as text/plain.
        val plain = detail?.takeIf { it.length <= 240 && safeImageDiagnostic.matches(it) }
        throw ImageResponseException(code, field("code") ?: field("status"), field("message") ?: plain)
    }
    val result = try {
        body.readGeneratedImages(directory)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        throw ImageResponseException(code, readFailed = true)
    }
    if (result.images.isEmpty() && (result.errorCode != null || result.errorMessage != null)) {
        throw ImageResponseException(code, result.errorCode, result.errorMessage)
    }
    return result
}

private val safeImageDiagnostic = Regex(
    """(?i)(?:\d{3}[: ]+)?(?:bad gateway|gateway time[ -]?out|service unavailable|internal server error|(?:upstream )?(?:response|reply|payload|request)(?: body| size)? (?:is )?too large|(?:上游|服务端)?(?:回复|响应|响应体|返回内容|请求体)过大)[.!。！]?"""
)
