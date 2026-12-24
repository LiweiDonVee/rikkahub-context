package me.rerere.ai.provider

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.provider.providers.chatgpt.CODEX_CAPABILITIES
import me.rerere.ai.provider.providers.chatgpt.ChatGPTProvider
import me.rerere.ai.provider.providers.claude.ClaudeProvider
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.provider.providers.grok.GROK_CAPABILITIES
import me.rerere.ai.provider.providers.grok.GrokProvider
import me.rerere.ai.provider.providers.openai.OpenAIProvider
import me.rerere.ai.provider.providers.openai.resolveResponseProviderCapabilities
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.ImageEncodeCache
import me.rerere.ai.util.json
import okhttp3.HttpUrl.Companion.toHttpUrl

/** Unredacted JSON, including custom body fields. Keep in memory only. */
data class RenderedRequest(val protocol: String, val body: String)

/** Render already-transformed messages before RequestControl, authentication and transport. */
suspend fun ProviderManager.renderRequestBody(
    setting: ProviderSetting,
    messages: List<UIMessage>,
    params: TextGenerationParams,
    stream: Boolean,
): RenderedRequest = getProviderByType(setting).renderBody(setting, messages, params, stream)

internal suspend fun Provider<*>.renderBody(
    setting: ProviderSetting,
    messages: List<UIMessage>,
    params: TextGenerationParams,
    stream: Boolean,
): RenderedRequest = withContext(Dispatchers.IO + ImageEncodeCache.withoutDiskCache()) {
    fun render(protocol: String, body: JsonObject) = RenderedRequest(protocol, json.encodeToString(body))

    when (setting) {
        is ProviderSetting.OpenAI -> with(this@renderBody as OpenAIProvider) {
            if (setting.useResponseApi) {
                val capabilities = resolveResponseProviderCapabilities(setting.baseUrl.toHttpUrl().host)
                render("openai_responses", responseAPI.buildRequestBody(capabilities, messages, params, stream))
            } else {
                render(
                    "openai_chat_completions",
                    chatCompletionsAPI.buildChatCompletionRequest(messages, params, setting, stream),
                )
            }
        }
        is ProviderSetting.Claude -> render(
            "anthropic_messages",
            (this@renderBody as ClaudeProvider).buildMessageRequest(setting, messages, params, stream),
        )
        is ProviderSetting.Google -> with(this@renderBody as GoogleProvider) {
            if (setting.usesInteractionsApi()) {
                render("google_interactions", interactionsAPI.buildRequestBody(messages, params, stream))
            } else {
                render("google_generate_content", buildCompletionRequestBody(messages, params))
            }
        }
        // ChatGPTProvider.generateText collects the streaming response even for non-streaming UI.
        is ProviderSetting.ChatGPT -> render(
            "openai_responses",
            (this@renderBody as ChatGPTProvider).responseAPI.buildRequestBody(
                CODEX_CAPABILITIES,
                messages,
                params,
                true
            ),
        )
        is ProviderSetting.Grok -> render(
            "openai_responses",
            (this@renderBody as GrokProvider).responseAPI.buildRequestBody(GROK_CAPABILITIES, messages, params, stream),
        )
    }
}
