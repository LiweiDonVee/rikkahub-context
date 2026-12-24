package me.rerere.ai.provider

import android.content.Context
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.providers.chatgpt.ChatGPTProvider
import me.rerere.ai.provider.providers.claude.ClaudeProvider
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.provider.providers.grok.GrokProvider
import me.rerere.ai.provider.providers.openai.OpenAIProvider
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.ImageEncodeCache
import me.rerere.common.http.GeneratedImages
import me.rerere.common.http.await
import me.rerere.common.http.readImageFiles
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File

/**
 * Provider管理器，负责注册和获取Provider实例
 */
class ProviderManager(
    private val client: OkHttpClient,
    context: Context,
    accountCredentials: AccountCredentialProvider,
) {
    // Media creation uses the same authenticated requests as chat and image tools, but
    // consumes the response directly into the record's staging directory.
    suspend fun generateImageFiles(
        setting: ProviderSetting.OpenAI,
        params: ImageGenerationParams,
        directory: File,
    ): GeneratedImages = receiveImages(openAI.buildImageGenerationRequest(setting, params), directory)

    suspend fun editImageFiles(
        setting: ProviderSetting.OpenAI,
        params: ImageEditParams,
        directory: File,
    ): GeneratedImages = receiveImages(openAI.buildImageEditRequest(setting, params), directory)

    suspend fun generateChatImageFiles(
        setting: ProviderSetting,
        messages: List<UIMessage>,
        params: TextGenerationParams,
        directory: File,
    ): GeneratedImages {
        val request = when (setting) {
            is ProviderSetting.OpenAI -> {
                val chat = openAI.chatCompletionsAPI.buildNonStreamingRequest(setting, messages, params)
                // Like the Images route, respect a custom Authorization header and the body's actual encoding.
                chat.newBuilder().apply {
                    chat.headers("Authorization").firstOrNull()?.let { header("Authorization", it) }
                    removeHeader("Content-Type")
                }.build()
            }
            is ProviderSetting.Google -> (getProvider("google") as GoogleProvider)
                .buildNonStreamingRequest(setting, messages, params)
            else -> error("Unsupported chat image provider")
        }
        return receiveImages(request, directory)
    }

    fun renderImageGenerationBody(setting: ProviderSetting.OpenAI, params: ImageGenerationParams): RequestBody =
        openAI.buildImageGenerationBody(setting, params)

    fun renderImageEditBody(setting: ProviderSetting.OpenAI, params: ImageEditParams): RequestBody =
        openAI.buildImageEditBody(setting, params)

    // The caller also encodes local references before the adapter sees the message.
    suspend fun renderChatImageBody(
        setting: ProviderSetting,
        messages: () -> List<UIMessage>,
        params: TextGenerationParams,
    ): RequestBody = withContext(ImageEncodeCache.withoutDiskCache()) {
        renderRequestBody(
            setting,
            messages(),
            params,
            stream = false
        ).body.toRequestBody("application/json".toMediaType())
    }

    private val openAI get() = getProvider("openai") as OpenAIProvider

    private suspend fun receiveImages(request: Request, directory: File): GeneratedImages =
        client.newCall(request).await().use { it.readImageFiles(directory) }

    // 存储已注册的Provider实例
    private val providers = mutableMapOf<String, Provider<*>>()

    init {
        ImageEncodeCache.init(context.cacheDir)

        // 注册默认Provider
        registerProvider("openai", OpenAIProvider(client, context))
        registerProvider("google", GoogleProvider(client, context))
        registerProvider("claude", ClaudeProvider(client, context))
        registerProvider("chatgpt", ChatGPTProvider(client, accountCredentials))
        registerProvider("grok", GrokProvider(client, accountCredentials))
    }

    /**
     * 注册Provider实例
     *
     * @param name Provider名称
     * @param provider Provider实例
     */
    fun registerProvider(name: String, provider: Provider<*>) {
        providers[name] = provider
    }

    /**
     * 获取Provider实例
     *
     * @param name Provider名称
     * @return Provider实例，如果不存在则返回null
     */
    fun getProvider(name: String): Provider<*> {
        return providers[name] ?: throw IllegalArgumentException("Provider not found: $name")
    }

    /**
     * 根据ProviderSetting获取对应的Provider实例
     *
     * @param setting Provider设置
     * @return Provider实例，如果不存在则返回null
     */
    fun <T : ProviderSetting> getProviderByType(setting: T): Provider<T> {
        @Suppress("UNCHECKED_CAST")
        return when (setting) {
            is ProviderSetting.OpenAI -> getProvider("openai")
            is ProviderSetting.Google -> getProvider("google")
            is ProviderSetting.Claude -> getProvider("claude")
            is ProviderSetting.ChatGPT -> getProvider("chatgpt")
            is ProviderSetting.Grok -> getProvider("grok")
        } as Provider<T>
    }
}
