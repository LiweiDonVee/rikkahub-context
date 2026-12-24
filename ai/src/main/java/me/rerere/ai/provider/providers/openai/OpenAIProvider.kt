package me.rerere.ai.provider.providers.openai

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.EmbeddingGenerationParams
import me.rerere.ai.provider.EmbeddingGenerationResult
import me.rerere.ai.provider.ImageEditParams
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderQuota
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.runQuotaQuery
import me.rerere.ai.registry.parseOpenAIModel
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.KeyRoulette
import me.rerere.ai.util.configureReferHeaders
import me.rerere.ai.util.json
import me.rerere.ai.util.mergeCustomBody
import me.rerere.ai.util.mergeCustomHeaders
import me.rerere.common.http.await
import me.rerere.common.http.openAIImageEditBody
import me.rerere.common.http.openAIImageMimeType
import me.rerere.common.http.openAIImageSize
import me.rerere.common.http.openAIImageUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

class OpenAIProvider(
    private val client: OkHttpClient,
    context: Context? = null
) : Provider<ProviderSetting.OpenAI> {
    private val keyRoulette = if (context != null) KeyRoulette.lru(context) else KeyRoulette.default()

    internal val chatCompletionsAPI = ChatCompletionsAPI(client = client, keyRoulette = keyRoulette)
    internal val responseAPI = ResponseAPI(client = client, keyRoulette = keyRoulette)

    override suspend fun listModels(providerSetting: ProviderSetting.OpenAI): List<Model> =
        withContext(Dispatchers.IO) {
            val key = keyRoulette.next(providerSetting.apiKey, providerSetting.id.toString())
            val request = Request.Builder()
                .url("${providerSetting.baseUrl.trimEnd('/')}/models")
                .headers(providerSetting.mergeCustomHeaders())
                .addHeader("Authorization", "Bearer $key")
                .get()
                .build()

            val response = client.newCall(request).await()
            if (!response.isSuccessful) {
                response.close()
                error("Failed to get models (HTTP ${response.code})")
            }

            val bodyStr = response.body.string()
            val bodyJson = json.parseToJsonElement(bodyStr).jsonObject
            val data = bodyJson["data"]?.jsonArray ?: return@withContext emptyList()

            data.mapNotNull(::parseOpenAIModel)
        }

    override suspend fun getQuota(providerSetting: ProviderSetting.OpenAI): ProviderQuota? =
        client.runQuotaQuery(providerSetting) {
            keyRoulette.next(providerSetting.apiKey, providerSetting.id.toString())
        }

    override suspend fun streamText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams
    ): Flow<StreamChunk> = if (providerSetting.useResponseApi) {
        responseAPI.streamText(
            providerSetting = providerSetting,
            messages = messages,
            params = params
        )
    } else {
        chatCompletionsAPI.streamText(
            providerSetting = providerSetting,
            messages = messages,
            params = params
        )
    }

    override suspend fun generateText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams
    ): TextGenerationResult = if (providerSetting.useResponseApi) {
        responseAPI.generateText(
            providerSetting = providerSetting,
            messages = messages,
            params = params
        )
    } else {
        chatCompletionsAPI.generateText(
            providerSetting = providerSetting,
            messages = messages,
            params = params
        )
    }

    override suspend fun generateEmbedding(
        providerSetting: ProviderSetting.OpenAI,
        params: EmbeddingGenerationParams
    ): EmbeddingGenerationResult = withContext(Dispatchers.IO) {
        require(params.input.isNotEmpty()) { "Embedding input cannot be empty" }

        val key = keyRoulette.next(providerSetting.apiKey, providerSetting.id.toString())
        val requestBody = json.encodeToString(
            buildJsonObject {
                put("model", params.model.modelId)
                if (params.input.size == 1) {
                    put("input", params.input.first())
                } else {
                    putJsonArray("input") {
                        params.input.forEach { add(JsonPrimitive(it)) }
                    }
                }
                params.dimensions?.let { put("dimensions", it) }
            }.mergeCustomBody(params.customBody)
        )

        val request = Request.Builder()
            .url("${providerSetting.baseUrl}/embeddings")
            .headers(providerSetting.mergeCustomHeaders(params.customHeaders))
            .addHeader("Authorization", "Bearer $key")
            .addHeader("Content-Type", "application/json")
            .post(requestBody.toRequestBody("application/json".toMediaType()))
            .build()

        val response = client.newCall(request).await()
        if (!response.isSuccessful) {
            error("Failed to generate embedding: ${response.code} ${response.body?.string()}")
        }

        val bodyStr = response.body?.string() ?: ""
        val bodyJson = json.parseToJsonElement(bodyStr).jsonObject
        val data = bodyJson["data"]?.jsonArray ?: error("No data in response")
        val model = bodyJson["model"]?.jsonPrimitive?.contentOrNull ?: params.model.modelId

        val embeddings = data.map { embeddingJson ->
            val embeddingArray = embeddingJson.jsonObject["embedding"]?.jsonArray
                ?: error("No embedding in response")
            embeddingArray.map { it.jsonPrimitive.content.toFloat() }
        }

        EmbeddingGenerationResult(
            model = model,
            embeddings = embeddings
        )
    }

    override suspend fun generateImage(
        providerSetting: ProviderSetting,
        params: ImageGenerationParams
    ): Flow<ImageGenerationItem> = flow {
        require(providerSetting is ProviderSetting.OpenAI) {
            "Expected OpenAI provider setting"
        }

        val items = withContext(Dispatchers.IO) {
            val request = buildImageGenerationRequest(providerSetting, params)
            client.newCall(request).await().use { response ->
                if (!response.isSuccessful) {
                    error("Failed to generate image: ${response.code} ${response.body.string()}")
                }
                parseImageResponse(response.body.string())
            }
        }
        items.forEach { emit(it) }
    }

    internal suspend fun buildImageGenerationRequest(
        providerSetting: ProviderSetting.OpenAI,
        params: ImageGenerationParams,
    ): Request = imageRequest(providerSetting, params.customHeaders, buildImageGenerationBody(providerSetting, params))

    internal fun buildImageGenerationBody(
        providerSetting: ProviderSetting.OpenAI,
        params: ImageGenerationParams,
    ): RequestBody {
        val fields = imageFields(
            providerSetting,
            params.model,
            params.prompt,
            params.numOfImages,
            params.size,
            params.customBody
        )
        return fields.asImageJson()
    }

    private fun imageFields(
        setting: ProviderSetting.OpenAI,
        model: Model,
        prompt: String,
        count: Int?,
        size: String,
        customBody: List<CustomBody>,
    ): JsonObject {
        val fields = buildJsonObject {
            put("model", model.modelId)
            put("prompt", prompt)
            count?.let { put("n", it) }
            openAIImageSize(setting.baseUrl, model.modelId, size)?.let { put("size", it) }
        }.mergeCustomBody(customBody)
        return if (count == null) JsonObject(fields - "n") else fields
    }

    private fun JsonObject.asImageJson() =
        json.encodeToString(this).toRequestBody("application/json".toMediaType())

    private fun imageRequest(
        setting: ProviderSetting.OpenAI,
        customHeaders: List<CustomHeader>,
        body: RequestBody,
    ): Request {
        val headers = setting.mergeCustomHeaders(customHeaders)
        val auth = headers["Authorization"] ?: "Bearer ${keyRoulette.next(setting.apiKey, setting.id.toString())}"
        return Request.Builder()
            .url(openAIImageUrl(setting.baseUrl, edit = body is MultipartBody))
            .headers(headers)
            .header("Authorization", auth)
            .header("Content-Type", body.contentType().toString())
            .post(body)
            .configureReferHeaders(setting.baseUrl)
            .build()
    }

    override suspend fun editImage(
        providerSetting: ProviderSetting,
        params: ImageEditParams
    ): Flow<ImageGenerationItem> = flow {
        require(providerSetting is ProviderSetting.OpenAI) {
            "Expected OpenAI provider setting"
        }
        require(params.images.isNotEmpty()) {
            "At least one image is required"
        }

        val items = withContext(Dispatchers.IO) {
            val request = buildImageEditRequest(providerSetting, params)
            client.newCall(request).await().use { response ->
                if (!response.isSuccessful) {
                    error("Failed to edit image: ${response.code} ${response.body.string()}")
                }
                parseImageResponse(response.body.string())
            }
        }
        items.forEach { emit(it) }
    }

    internal suspend fun buildImageEditRequest(
        providerSetting: ProviderSetting.OpenAI,
        params: ImageEditParams,
    ): Request = imageRequest(providerSetting, params.customHeaders, buildImageEditBody(providerSetting, params))

    @OptIn(ExperimentalEncodingApi::class)
    internal fun buildImageEditBody(
        providerSetting: ProviderSetting.OpenAI,
        params: ImageEditParams,
    ): RequestBody {
        val fields = imageFields(
            providerSetting,
            params.model,
            params.prompt,
            params.numOfImages,
            params.size,
            params.customBody
        )
        val files = params.images.map { File(it) }
        require(files.isNotEmpty()) { "At least one image is required" }
        // OpenRouter 没有 /images/edits，参考图通过图像生成接口的 input_references 传入
        if (providerSetting.baseUrl.toHttpUrlOrNull()?.host == "openrouter.ai") {
            val body = buildJsonObject {
                fields.forEach { (key, value) -> put(key, value) }
                putJsonArray("input_references") {
                    files.forEach { file ->
                        val mime = file.openAIImageMimeType() ?: "image/png"
                        addJsonObject {
                            put("type", "image_url")
                            putJsonObject("image_url") {
                                put("url", "data:$mime;base64,${Base64.encode(file.readBytes())}")
                            }
                        }
                    }
                }
            }
            return body.asImageJson()
        }

        return openAIImageEditBody(fields, files, params.editImageField)
    }

    private suspend fun parseImageResponse(bodyStr: String): List<ImageGenerationItem> {
        val body = json.parseToJsonElement(bodyStr).jsonObject
        val defaultFormat = body["output_format"]?.jsonPrimitive?.contentOrNull ?: "png"
        val data = body["data"]?.jsonArray ?: error("No data in image response")
        return data.map { element ->
            val obj = element.jsonObject
            val url = obj["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            val inline = obj["b64_json"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: url?.takeIf { it.startsWith("data:image/") }
            if (inline != null) {
                val format = obj["media_type"]?.jsonPrimitive?.contentOrNull
                    ?: obj["output_format"]?.jsonPrimitive?.contentOrNull ?: defaultFormat
                ImageGenerationItem(
                    data = inline.substringAfter("base64,"),
                    mimeType = if (inline.startsWith("data:image/")) {
                        inline.substringAfter("data:").substringBefore(';')
                    } else {
                        format.removePrefix("image/").toImageMimeType()
                    },
                )
            } else {
                downloadImageAsBase64(url ?: error("No b64_json or url in image response"))
            }
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    private suspend fun downloadImageAsBase64(url: String): ImageGenerationItem {
        val request = Request.Builder()
            .url(url)
            .get()
            .build()

        val response = client.newCall(request).await()
        if (!response.isSuccessful) {
            error("Failed to download generated image: ${response.code} ${response.body.string()}")
        }

        val body = response.body
        val mimeType = body.contentType()?.takeIf { it.type == "image" }?.toString() ?: "image/png"
        val base64 = Base64.encode(body.bytes())

        return ImageGenerationItem(
            data = base64,
            mimeType = mimeType
        )
    }

    private fun String.toImageMimeType(): String = when (lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        else -> "image/png"
    }
}
