package me.rerere.rikkahub.service

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.util.mergeCustomBody
import me.rerere.mediagen.model.MediaGenerationRequest
import me.rerere.common.http.readGeneratedImages
import me.rerere.mediagen.provider.providers.asMediaTask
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

    @Test
    fun adapterErrorKeepsOnlyBoundedSanitizedProviderDetails() {
        val failure = Exception(
            """Failed to get response: 400 {"error":{"code":"bad_size","message":"Invalid size KEY2 Bearer abc https://example.invalid/token","detail":"private"}}"""
        ).imageGenerationError(listOf("KEY1", "KEY2"))
        assertEquals("HTTP 400 / bad_size", failure.code)
        assertEquals("Invalid size [redacted] [redacted] [redacted]", failure.message)

        val plain = Exception("Failed to generate image: 503 private server page").imageGenerationError(emptyList())
        assertEquals("HTTP 503", plain.code)
        assertTrue("private" !in plain.message)
    }
}
