package me.rerere.mediagen.provider.providers

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.encodeToStream
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import me.rerere.common.http.await
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import okhttp3.Call
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer

internal val mediaGenerationJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
}

private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

internal fun bearerRequest(url: String, apiKey: String, customHeaders: Headers? = null): Request.Builder =
    Request.Builder().url(url).apply {
        if (customHeaders != null) headers(customHeaders)
        header("Authorization", "Bearer $apiKey")
    }

// 自定义请求头最后套上，同名时覆盖适配器内置的请求头
internal fun Request.withCustomHeaders(setting: MediaGenerationProviderSetting): Request {
    val headers = setting.customHeaders.filter { it.name.isNotBlank() }
    if (headers.isEmpty()) return this
    return newBuilder().apply {
        headers.forEach { header(it.name, it.value) }
    }.build()
}

// OkHttp removes Authorization on cross-origin redirects but forwards arbitrary
// API keys. Strip caller-supplied headers before each off-origin network exchange.
fun OkHttpClient.newMediaCall(request: Request): Call {
    if (request.headers.size == 0 || !followRedirects) return newCall(request)
    val origin = request.url
    val client = newBuilder().apply {
        networkInterceptors().add(0) { chain ->
            val next = chain.request()
            val url = next.url
            if (url.scheme == origin.scheme && url.host == origin.host && url.port == origin.port) {
                chain.proceed(next)
            } else {
                val stripped = next.newBuilder()
                for (name in request.headers.names()) {
                    if (name.equals("Host", ignoreCase = true)) {
                        stripped.header("Host", url.toUri().rawAuthority.substringAfterLast('@'))
                    } else {
                        stripped.removeHeader(name)
                    }
                }
                chain.proceed(stripped.build())
            }
        }
    }.build()
    return client.newCall(request)
}

// 响应体在 IO 线程读取，调用方可以直接从主线程协程发起请求
internal suspend fun OkHttpClient.executeJson(
    request: Request,
    setting: MediaGenerationProviderSetting,
    provider: String,
): JsonObject =
    withContext(Dispatchers.IO) {
        newMediaCall(request.withCustomHeaders(setting)).await().use { response ->
            val text = response.body.string()
            val body = runCatching { mediaGenerationJson.parseToJsonElement(text).jsonObject }
                .getOrElse { JsonObject(emptyMap()) }
            if (!response.isSuccessful) {
                val error = body.obj("error")
                throw MediaGenerationApiException(
                    provider = provider,
                    statusCode = response.code,
                    code = error?.string("code") ?: body.string("code") ?: error?.string("type"),
                    message = error?.string("message") ?: body.string("message") ?: text,
                )
            }
            body
        }
    }

@OptIn(ExperimentalSerializationApi::class)
internal fun JsonObject.toMediaRequestBody(): RequestBody {
    // Snapshot the UTF-8 segments once. Retries keep a known length without retaining a JSON string.
    val buffer = Buffer()
    mediaGenerationJson.encodeToStream(JsonObject.serializer(), this, buffer.outputStream())
    return buffer.readByteString().toRequestBody(jsonMediaType)
}

internal fun Request.Builder.postJson(body: JsonObject): Request.Builder = post(body.toMediaRequestBody())

internal fun JsonObject.string(name: String): String? =
    this[name]?.jsonPrimitive?.contentOrNull

internal fun JsonObject.long(name: String): Long? =
    this[name]?.jsonPrimitive?.longOrNull

internal fun JsonObject.int(name: String): Int? =
    this[name]?.jsonPrimitive?.intOrNull

internal fun JsonObject.double(name: String): Double? =
    this[name]?.jsonPrimitive?.doubleOrNull

internal fun JsonObject.obj(name: String): JsonObject? =
    this[name] as? JsonObject

class MediaGenerationApiException(
    val provider: String,
    val statusCode: Int,
    val code: String?,
    override val message: String,
) : Exception(
    "$provider media generation failed ($statusCode${
        code?.let { ", $it" }.orEmpty()
    }): $message"
)
