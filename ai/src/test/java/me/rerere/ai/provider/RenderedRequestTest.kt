package me.rerere.ai.provider

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.providers.chatgpt.ChatGPTProvider
import me.rerere.ai.provider.providers.claude.ClaudeProvider
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.provider.providers.grok.GrokProvider
import me.rerere.ai.provider.providers.openai.OpenAIProvider
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.json
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class RenderedRequestTest {
    private val client = OkHttpClient.Builder().addInterceptor { error("Unexpected transport") }.build()
    private val credentials = AccountCredentialProvider { _, _ -> error("Unexpected credential lookup") }
    private val messages = listOf(UIMessage.system("system fixture"), UIMessage.user("user fixture"))
    private val params = TextGenerationParams(
        model = Model(modelId = "fixture"),
        maxTokens = 72,
        customHeaders = listOf(CustomHeader("Authorization", "header-fixture")),
        customBody = listOf(CustomBody("preview_marker", JsonPrimitive(42))),
        requestControl = RequestControl { _, _, _ -> error("Preview must not invoke request control") },
    )

    @Test
    fun previewMatchesBothSendModesBeforeAuthentication() = runBlocking {
        val openAI = OpenAIProvider(client)
        val google = GoogleProvider(client)
        compare(openAI, ProviderSetting.OpenAI(apiKey = "key-fixture"))
        compare(openAI, ProviderSetting.OpenAI(useResponseApi = true))
        compare(ClaudeProvider(client), ProviderSetting.Claude())
        compare(google, ProviderSetting.Google())
        compare(google, ProviderSetting.Google(useInteractionsApi = true))
        // Vertex falls back to generateContent outside supported Interactions locations.
        compare(
            google,
            ProviderSetting.Google(
                vertexAI = true,
                useServiceAccount = true,
                useInteractionsApi = true,
                projectId = "fixture",
                location = "us-central1",
            ),
        )
        compare(ChatGPTProvider(client, credentials), ProviderSetting.ChatGPT())
        compare(GrokProvider(client, credentials), ProviderSetting.Grok())
    }

    private class BeforeAuthentication(val request: RenderedRequest) : RuntimeException()

    @Test
    fun importedSystemSurvivesAlongsideAssistantInstructions() = runBlocking {
        val history = messages + UIMessage.system("imported fixture") + UIMessage.user("next fixture")
        val openAI = OpenAIProvider(client)
        val google = GoogleProvider(client)
        compare(openAI, ProviderSetting.OpenAI(), history)
        compare(openAI, ProviderSetting.OpenAI(useResponseApi = true), history)
        compare(ClaudeProvider(client), ProviderSetting.Claude(promptCaching = true), history)
        compare(google, ProviderSetting.Google(), history)
        compare(google, ProviderSetting.Google(useInteractionsApi = true), history)
        compare(ChatGPTProvider(client, credentials), ProviderSetting.ChatGPT(), history)
        compare(GrokProvider(client, credentials), ProviderSetting.Grok(), history)
    }

    private suspend fun <T : ProviderSetting> compare(
        provider: Provider<T>,
        setting: T,
        messages: List<UIMessage> = this.messages,
    ) {
        for (stream in listOf(false, true)) {
            val rendered = provider.renderBody(setting, messages, params, stream)
            val body = json.parseToJsonElement(rendered.body).jsonObject
            assertEquals(JsonPrimitive(42), body["preview_marker"])
            assertFalse(rendered.body.contains("header-fixture"))
            assertFalse(rendered.body.contains("key-fixture"))
            if (messages.count { it.role == MessageRole.SYSTEM } > 1) {
                val systems = listOf("system fixture", "imported fixture")
                systems.forEach { assertEquals(1, Regex(it).findAll(rendered.body).count()) }
                when (rendered.protocol) {
                    "openai_chat_completions", "openai_responses" -> {
                        val role = if (setting is ProviderSetting.ChatGPT) "developer" else "system"
                        val rows = (body["input"] ?: body.getValue("messages")).jsonArray
                        assertEquals(
                            listOf(role, "user", role, "user"),
                            rows.map { it.jsonObject.getValue("role").jsonPrimitive.content },
                        )
                        assertEquals(
                            systems,
                            listOf(0, 2).map { rows[it].jsonObject.getValue("content").jsonPrimitive.content }
                        )
                        assertFalse(body.containsKey("instructions"))
                    }
                    "anthropic_messages" -> {
                        val blocks = body.getValue("system").jsonArray
                        assertEquals(systems, blocks.map { it.jsonObject.getValue("text").jsonPrimitive.content })
                        assertEquals(listOf(false, true), blocks.map { "cache_control" in it.jsonObject })
                    }
                    "google_generate_content" -> {
                        val parts = body.getValue("systemInstruction").jsonObject.getValue("parts").jsonArray
                        assertEquals(JsonPrimitive(systems.joinToString("\n")), parts.single().jsonObject["text"])
                    }
                    "google_interactions" ->
                        assertEquals(JsonPrimitive(systems.joinToString("\n")), body["system_instruction"])
                    else -> error("Unexpected protocol")
                }
            }
            val capture = params.copy(
                requestControl = RequestControl { protocol, _, body ->
                    throw BeforeAuthentication(RenderedRequest(protocol, body))
                },
            )
            try {
                if (stream) {
                    provider.streamText(setting, messages, capture).collect {}
                } else {
                    provider.generateText(setting, messages, capture)
                }
                error("Request control was skipped")
            } catch (captured: BeforeAuthentication) {
                assertEquals(captured.request, rendered)
            }
        }
    }
}
