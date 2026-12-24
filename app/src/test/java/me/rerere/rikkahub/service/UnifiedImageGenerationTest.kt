package me.rerere.rikkahub.service

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.common.http.readImageFiles
import me.rerere.ai.util.mergeCustomBody
import me.rerere.mediagen.model.MediaGenerationRequest
import me.rerere.common.http.readGeneratedImages
import me.rerere.mediagen.provider.providers.asMediaTask
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UnifiedImageGenerationTest {
    private val request = MediaGenerationRequest(prompt = "test", aspectRatio = "4:3", resolution = "2K")

    @Test
    fun googleKeepsCustomNestedSettingsButUsesSelectedSizeAndImageOnlyOutput() {
        val model = Model(
            outputModalities = listOf(Modality.IMAGE),
            customBodies = listOf(
                CustomBody(
                    "generationConfig",
                    Json.parseToJsonElement("""{"temperature":0.2,"imageConfig":{"imageSize":"1K","color":"rgb"}}""")
                )
            )
        )
        val original = Json.parseToJsonElement("""{"generationConfig":{"responseModalities":["TEXT","IMAGE"]}}""")
        val body = original.jsonObject.mergeCustomBody(model.imageChatBody(request, google = true))
        assertEquals(
            Json.parseToJsonElement(
                """{"temperature":0.2,"responseModalities":["IMAGE"],"imageConfig":{"imageSize":"2K","aspectRatio":"4:3","color":"rgb"}}"""
            ),
            body["generationConfig"]
        )
    }

    @Test
    fun chatAddsImageToLegacyTextDefaultAndProtectsNonStreamingRequest() {
        val model = Model(
            customBodies = listOf(
                CustomBody("stream", JsonPrimitive(true)),
                CustomBody("modalities", Json.parseToJsonElement("""["text"]""")),
                CustomBody("provider", JsonPrimitive("test"))
            )
        )
        val body = JsonObject(emptyMap()).mergeCustomBody(model.imageChatBody(request, google = false))
        assertEquals(
            Json.parseToJsonElement(
                """{"modalities":["text","image"],"image_config":{"aspect_ratio":"4:3","image_size":"2K"},"provider":"test"}"""
            ),
            body
        )
    }

    @get:Rule val directory = TemporaryFolder()

    @Test
    fun onlyFinalImagesAreReturnedInOrder() {
        val url = "https://example.invalid/a.jpg?x=.gif"
        val response = """{"choices":[{"message":{"reasoning":"![draft](data:image/png;base64,AQ==)",
            "content":[{"type":"image_url","image_url":{"url":"data:image/webp;base64,AQID"}},
                       {"type":"image_url","image_url":{"url":"$url"}}]}}]}"""
        val outputs = response.toResponseBody().readGeneratedImages(directory.root).asMediaTask("fixture", "image").outputs
        assertEquals(listOf("image/webp", "image/jpeg"), outputs.map { it.mimeType })
        assertArrayEquals(byteArrayOf(1, 2, 3), outputs.first().file!!.readBytes())
        assertEquals(url, outputs.last().url)
    }

    @Test
    fun emptyInlineImageCannotSucceed() {
        val response = """{"data":[{"url":"data:image/png;base64,"}]}"""
        val result = response.toResponseBody().readGeneratedImages(directory.root).asMediaTask("fixture", "image")
        assertTrue(result.outputs.isEmpty() && result.error != null)
    }

    private fun failure(status: Int, body: String, secrets: List<String> = emptyList()): me.rerere.mediagen.model.MediaGenerationError {
        val response = Response.Builder()
            .request(Request.Builder().url("https://example.invalid/images").build())
            .protocol(Protocol.HTTP_1_1).code(status).message("test")
            .body(body.toResponseBody()).build()
        val exception = try {
            response.use { it.readImageFiles(directory.root) }
            throw AssertionError("Expected an image response failure")
        } catch (e: Exception) {
            e
        }
        return exception.imageGenerationError(secrets)
    }

    @Test
    fun adapterErrorKeepsOnlyBoundedSanitizedProviderDetails() {
        val failure = this.failure(
            400,
            """{"error":{"code":"bad_size","message":"Invalid size KEY2 Bearer abc https://example.invalid/token","detail":"private"}}""",
            listOf("KEY1", "KEY2"),
        )
        assertEquals("HTTP 400 / bad_size", failure.code)
        assertEquals("Invalid size [redacted] [redacted] [redacted]", failure.message)

        val plain = this.failure(503, "private server page")
        assertEquals("HTTP 503", plain.code)
        assertTrue("private" !in plain.message)
        assertEquals(240, this.failure(502, """{"message":"${"x".repeat(500)}"}""").message.length)
    }

    @Test
    fun statusComesOnlyFromHeadersAndSizeOnlyFromProviderDetails() {
        assertEquals("回复过大", failure(502, "回复过大").message)
        assertEquals("Bad Gateway", failure(502, "Bad Gateway").message)
        val generic = failure(502, "<html>private</html>")
        assertEquals("HTTP 502", generic.code)
        assertTrue("private" !in generic.message && "large" !in generic.message)
        val spoof = java.io.IOException("Failed to generate image: 502 private").imageGenerationError(emptyList())
        assertEquals(null, spoof.code)
        assertTrue("502" !in spoof.message && "private" !in spoof.message)
    }

    @Test
    fun successfulHttpCanCarryProviderErrorOrTruncatedData() {
        val provider = failure(200, """{"error":{"code":502,"message":"gateway KEY2"}}""", listOf("KEY2"))
        assertEquals("HTTP 200 / provider 502", provider.code)
        assertEquals("gateway [redacted]", provider.message)

        val truncated = failure(200, """{"data":[{"b64_json":"AQID""")
        assertEquals("HTTP 200 / read/decode", truncated.code)
        assertTrue("AQID" !in truncated.message && "502" !in truncated.message)
    }
    @Test
    fun imageChatRoutesKeepPrefixesQueriesAndExplicitChatPaths() {
        val provider = ProviderSetting.OpenAI(
            baseUrl = "https://relay.invalid/svc/v1//images/generations?version=2",
            chatCompletionsPath = "/custom/chat?lang=en",
        )
        val selected = provider.forImageChat()
        assertEquals("https://relay.invalid/svc/v1/custom/chat?lang=en&version=2", selected.baseUrl + selected.chatCompletionsPath)
        assertEquals("https://relay.invalid/svc/v1//images/generations?version=2", provider.baseUrl)
    }
}
