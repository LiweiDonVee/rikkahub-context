package me.rerere.ai.provider.providers.openai

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.ImageEditParams
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.util.json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * OpenRouter 没有 /images/edits，图片编辑要走图像生成接口的 input_references (#1993)
 */
class OpenAIProviderImageEditTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private var captured: Request? = null

    private val provider = OpenAIProvider(
        OkHttpClient.Builder()
            .addInterceptor { chain ->
                captured = chain.request()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("""{"data":[{"b64_json":"AAAA"}]}""".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
    )

    private fun edit(baseUrl: String, size: String = "auto"): Request {
        val image = tempFolder.root.resolve("ref.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val items = runBlocking {
            provider.editImage(
                providerSetting = ProviderSetting.OpenAI(baseUrl = baseUrl, apiKey = "key"),
                params = ImageEditParams(
                    model = Model(modelId = "bytedance-seed/seedream-4.5"),
                    prompt = "make it watercolor",
                    images = listOf(image.absolutePath),
                    size = size,
                ),
            ).toList()
        }
        assertEquals(listOf("AAAA"), items.map { it.data })
        return captured!!
    }

    @Test
    fun `openrouter sends reference images as input_references to the generation endpoint`() {
        val request = edit("https://openrouter.ai/api/v1", size = "2048x2048")

        assertEquals("https://openrouter.ai/api/v1/images/generations", request.url.toString())
        val body = json.parseToJsonElement(Buffer().also { request.body!!.writeTo(it) }.readUtf8()).jsonObject
        assertEquals("bytedance-seed/seedream-4.5", body["model"]!!.jsonPrimitive.content)
        assertEquals("make it watercolor", body["prompt"]!!.jsonPrimitive.content)
        assertEquals("2048x2048", body["size"]!!.jsonPrimitive.content)
        val reference = body["input_references"]!!.jsonArray.single().jsonObject
        assertEquals("image_url", reference["type"]!!.jsonPrimitive.content)
        assertEquals(
            "data:image/png;base64,AQID",
            reference["image_url"]!!.jsonObject["url"]!!.jsonPrimitive.content
        )
    }

    @Test
    fun `openrouter omits auto size`() {
        val request = edit("https://openrouter.ai/api/v1")

        val body = json.parseToJsonElement(Buffer().also { request.body!!.writeTo(it) }.readUtf8()).jsonObject
        assertFalse("size" in body)
    }

    @Test
    fun `other hosts keep using multipart images edits`() {
        val request = edit("https://api.openai.com/v1")

        assertEquals("https://api.openai.com/v1/images/edits", request.url.toString())
        assertTrue(request.body is MultipartBody)
    }

    @Test
    fun editOmitsAutoAndGrokSize() {
        val auto = edit("https://example.org/v1")
        assertFalse(auto.payload().contains("name=\"size\""))
        assertFalse(edit("https://api.x.ai/v1", "1024x1024").payload().contains("name=\"size\""))
    }

    @Test
    fun editMergesScalarFieldsAndUsesActualFileType() = runBlocking {
        val image = tempFolder.newFile("ref.png").apply { writeText("RIFF1234WEBP") }
        val request = provider.buildImageEditRequest(
            ProviderSetting.OpenAI(baseUrl = "https://relay.test/root/v1", apiKey = "test"),
            ImageEditParams(
                model = Model(modelId = "img"),
                prompt = "edit",
                images = listOf(image.path),
                customBody = listOf(
                    CustomBody("n", JsonPrimitive(2)),
                    CustomBody("quality", JsonPrimitive("low")),
                    CustomBody("quality", JsonPrimitive("high")),
                ),
            ),
        )
        val payload = request.payload()
        assertEquals(1, Regex("name=\"n\"").findAll(payload).count())
        assertEquals(1, Regex("name=\"quality\"").findAll(payload).count())
        assertTrue(payload.contains("\r\n\r\nhigh\r\n"))
        assertTrue(payload.contains("filename=\"ref.webp\""))
        assertTrue(payload.contains("Content-Type: image/webp"))
    }

    @Test
    fun generationUsesCustomAuthAndOneBodyContentType() = runBlocking {
        val request = provider.buildImageGenerationRequest(
            ProviderSetting.OpenAI(baseUrl = "https://relay.test/root/v1", apiKey = "test"),
            ImageGenerationParams(
                model = Model(modelId = "img"),
                prompt = "draw",
                customHeaders = listOf(
                    CustomHeader("authorization", "Custom token"),
                    CustomHeader("content-type", "multipart/form-data"),
                    CustomHeader("X-Test", "yes"),
                ),
            ),
        )
        assertEquals(listOf("Custom token"), request.headers("Authorization"))
        assertEquals("yes", request.header("X-Test"))
        assertEquals(1, request.headers("Content-Type").size)
        assertTrue(request.header("Content-Type")!!.startsWith("application/json"))
    }

    @Test
    fun editReplacesOnlyTheKnownEndpointAndKeepsQuery() {
        val request = edit("https://relay.test/root%2Fa/v1/chat/completions/?key=a%2Bb")
        assertEquals("https://relay.test/root%2Fa/v1/images/edits?key=a%2Bb", request.url.toString())
    }

    @Test
    fun explicitImageFieldsAndOmittedCountApplyToBothWireFormats() = runBlocking {
        val file = tempFolder.newFile("file.jpg").apply {
            writeBytes(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10))
        }
        val setting = ProviderSetting.OpenAI(
            baseUrl = "https://test.invalid/p/images/edits?flag=1",
            apiKey = "key",
            customHeaders = listOf(CustomHeader("Content-Type", "application/json")),
        )
        val model = Model(modelId = "img")
        val edit = ImageEditParams(
            model = model,
            prompt = "edit",
            images = listOf(file.path),
            numOfImages = null,
            editImageField = "image[]",
        )
        val request = provider.buildImageEditRequest(setting, edit)
        assertEquals(request.body!!.contentType().toString(), request.header("Content-Type"))
        assertFalse(request.payload().contains("name=\"n\""))
        assertTrue(request.payload().contains("name=\"image[]\"; filename=\"file.png\""))
        val multi = provider.buildImageEditRequest(
            setting,
            edit.copy(images = listOf(file.path, file.path), editImageField = "image"),
        )
        assertEquals(2, Regex("name=\"image\";").findAll(multi.payload()).count())
        val generation = provider.buildImageGenerationRequest(
            setting,
            ImageGenerationParams(model, "draw", numOfImages = null),
        )
        assertEquals("https://test.invalid/p/images/generations?flag=1", generation.url.toString())
        assertFalse("n" in json.parseToJsonElement(generation.payload()).jsonObject)
    }

    private fun Request.payload() = Buffer().also { body!!.writeTo(it) }.readUtf8()
}
