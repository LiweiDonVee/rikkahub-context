package me.rerere.ai.provider.providers.openai

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.ImageEditParams
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.RequestBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ImageBodyPreviewTest {
    @get:Rule val files = TemporaryFolder()
    private val provider = OpenAIProvider(OkHttpClient.Builder().addInterceptor { error("Unexpected network") }.build())
    private val setting = ProviderSetting.OpenAI(baseUrl = "https://example.invalid/v1", apiKey = "fixture")
    private val model = Model(modelId = "gpt-image-1")

    private fun RequestBody.bytes() = Buffer().also { writeTo(it) }.readByteString()

    @Test
    fun previewDoesNotBuildAuthorizationAndMatchesGenerationBytes() = runBlocking {
        val params = ImageGenerationParams(
            model,
            "sunrise",
            numOfImages = 2,
            size = "1024x1024",
            customBody = listOf(CustomBody("quality", JsonPrimitive("high"))),
        )
        // OkHttp rejects this non-ASCII bearer value if preview ever constructs the signed request.
        val invalid = setting.copy(apiKey = "fixture-☀")
        val preview = provider.buildImageGenerationBody(invalid, params)
        assertTrue(runCatching { provider.buildImageGenerationRequest(invalid, params) }.isFailure)
        assertEquals(provider.buildImageGenerationRequest(setting, params).body!!.bytes(), preview.bytes())
    }

    @Test
    fun editPreservesOrderedMultipartPartsAndOpenRouterInlineReferences() = runBlocking {
        val refs = listOf("a.png", "b.png").mapIndexed { index, name ->
            files.newFile(name).apply { writeBytes(byteArrayOf(index.toByte(), 2, 3)) }.absolutePath
        }
        val params = ImageEditParams(model, "combine", refs, editImageField = "image[]")
        val preview = provider.buildImageEditBody(setting, params) as MultipartBody
        val actual = provider.buildImageEditRequest(setting, params).body as MultipartBody

        // Each request has a fresh MIME boundary. Compare all part headers and bytes in order.
        fun MultipartBody.partsWithContent() = parts.map { Triple(it.headers, it.body.contentType(), it.body.bytes()) }
        assertEquals(actual.partsWithContent(), preview.partsWithContent())
        assertEquals(2, preview.parts.count { it.headers?.get("Content-Disposition")?.contains("image[]") == true })
        val router = setting.copy(baseUrl = "https://openrouter.ai/api/v1")
        val inline = provider.buildImageEditBody(router, params).bytes()
        assertTrue("input_references" in inline.utf8())
        assertEquals(provider.buildImageEditRequest(router, params).body!!.bytes(), inline)
    }
}
