package me.rerere.mediagen.provider.providers.openai

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.common.http.openAIImageEditBody
import me.rerere.common.http.openAIImageSize
import me.rerere.common.http.openAIImageUrl
import me.rerere.mediagen.model.MediaGenerationInput
import me.rerere.mediagen.model.MediaGenerationModel
import me.rerere.mediagen.model.MediaGenerationOutput
import me.rerere.mediagen.model.MediaGenerationRequest
import me.rerere.mediagen.model.MediaGenerationStatus
import me.rerere.mediagen.model.MediaGenerationTask
import me.rerere.mediagen.model.MediaGenerationUsage
import me.rerere.mediagen.provider.MediaGenerationProvider
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import me.rerere.mediagen.provider.providers.executeImages
import me.rerere.mediagen.provider.providers.executeJson
import me.rerere.mediagen.provider.providers.imageMimeType
import me.rerere.mediagen.provider.providers.long
import me.rerere.mediagen.provider.providers.obj
import me.rerere.mediagen.provider.providers.string
import me.rerere.mediagen.provider.providers.toMediaRequestBody
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import java.io.File
import kotlin.io.encoding.Base64
import kotlin.uuid.Uuid

/**
 * 目前只实现了图像：接口同步返回结果，[create] 直接得到终态任务。请求里带图片输入时走编辑接口，否则走生成接口。
 */
class OpenAIMediaGenerationProvider(
    private val client: OkHttpClient,
) : MediaGenerationProvider<MediaGenerationProviderSetting.OpenAI> {
    override val id: String = PROVIDER_ID

    override suspend fun create(
        setting: MediaGenerationProviderSetting.OpenAI,
        model: MediaGenerationModel,
        request: MediaGenerationRequest,
    ): Result<MediaGenerationTask> = runCatching {
        val body = buildCreateBody(setting, model, request)
        val httpRequest = Request.Builder()
            .url(openAIImageUrl(setting.baseUrl, body is MultipartBody))
            .header("Authorization", "Bearer ${setting.apiKey}")
            .post(body)
            .build()
        // OkHttp supplies the body's Content-Type, including the multipart boundary.
        val headers = setting.customHeaders.filterNot { it.name.equals("Content-Type", ignoreCase = true) }
        val configured = setting.copy(customHeaders = headers)
        request.imageDirectory?.let { client.executeImages(httpRequest, configured, id, model.modelId, it) }
            ?: parseTask(client.executeJson(httpRequest, configured, id), model.modelId)
    }

    internal fun buildCreateBody(
        setting: MediaGenerationProviderSetting.OpenAI,
        model: MediaGenerationModel,
        request: MediaGenerationRequest,
    ): RequestBody = if (request.inputs.isNotEmpty()) {
        buildEditBody(setting, model, request)
    } else {
        buildGenerationBody(setting, model, request).toMediaRequestBody()
    }

    internal fun buildGenerationBody(
        setting: MediaGenerationProviderSetting.OpenAI,
        model: MediaGenerationModel,
        request: MediaGenerationRequest,
    ): JsonObject = buildJsonObject {
        validate(request)
        request.extraParameters.forEach { (key, value) -> put(key, value) }
        put("model", model.modelId)
        put("prompt", request.prompt)
        request.count?.let { put("n", it) }
        openAIImageSize(setting.baseUrl, model.modelId, request.resolution)?.let { put("size", it) }
    }

    internal fun buildEditBody(
        setting: MediaGenerationProviderSetting.OpenAI,
        model: MediaGenerationModel,
        request: MediaGenerationRequest,
    ): MultipartBody {
        val fields = buildGenerationBody(setting, model, request)
        val files = request.inputs.map { input ->
            require(input is MediaGenerationInput.Image) {
                "OpenAI image generation does not support ${input::class.simpleName} input"
            }
            File(input.url.removePrefix("file://"))
        }
        return openAIImageEditBody(fields, files, request.editImageField)
    }

    internal fun parseTask(root: JsonObject, fallbackModel: String? = null): MediaGenerationTask {
        val defaultFormat = root.string("output_format")
        val data = root["data"] as? JsonArray ?: error("OpenAI response does not contain data")
        return MediaGenerationTask(
            // 同步接口没有服务端任务 ID
            id = Uuid.random().toString(),
            provider = id,
            model = fallbackModel,
            status = MediaGenerationStatus.SUCCEEDED,
            outputs = data.map { element ->
                val item = element.jsonObject
                // 部分中转同时给 url 和空字符串的 b64_json，空串当作没有
                val base64 = item.string("b64_json")?.takeIf { it.isNotBlank() }
                // dall-e 系列和部分中转不返回 b64_json，而是有时效的 url
                val url = item.string("url")?.takeIf { it.isNotBlank() }
                if (base64 == null && url == null) error("OpenAI image contains neither b64_json nor url")
                MediaGenerationOutput(
                    url = url,
                    data = base64?.let { Base64.decode(it.substringAfter("base64,")) },
                    mimeType = imageMimeType(item.string("output_format") ?: defaultFormat, "image/png"),
                    resolution = root.string("size"),
                )
            },
            createdAtEpochSeconds = root.long("created"),
            usage = root.obj("usage")?.let {
                MediaGenerationUsage(totalTokens = it.long("total_tokens"))
            },
            // data 里是整张图片的 base64，不放进 metadata
            metadata = JsonObject(root - "data"),
        )
    }

    private fun validate(request: MediaGenerationRequest) {
        require(!request.prompt.isNullOrBlank()) { "OpenAI image generation requires a non-empty prompt" }
        require(request.aspectRatio == null) { "OpenAI image generation uses resolution instead of aspectRatio" }
        require(request.durationSeconds == null) { "OpenAI image generation does not expose duration" }
        require(request.generateAudio == null) { "OpenAI image generation does not expose generateAudio" }
        require(request.watermark == null) { "OpenAI image generation does not expose watermark" }
        require(request.seed == null) { "OpenAI image generation does not expose seed" }
        require(request.promptEnhancement == null) { "OpenAI image generation does not expose prompt enhancement" }
        require(request.callbackUrl == null) { "OpenAI image generation returns results synchronously" }
    }

    private companion object {
        const val PROVIDER_ID = "openai"
    }
}
