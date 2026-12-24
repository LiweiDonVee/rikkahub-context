package me.rerere.mediagen.provider.providers

import com.sun.management.ThreadMXBean
import kotlinx.serialization.json.JsonObject
import me.rerere.mediagen.model.MediaGenerationInput
import me.rerere.mediagen.model.MediaGenerationModel
import me.rerere.mediagen.model.MediaGenerationRequest
import me.rerere.mediagen.model.MediaKind
import me.rerere.mediagen.provider.providers.volcengine.VolcengineImageGeneration
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.lang.management.ManagementFactory
import kotlin.io.encoding.Base64

class ReferenceImageRequestTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun referenceRequestMatchesPreviousBytesAndIsReplayableWithoutFiles() {
        val generation = VolcengineImageGeneration(OkHttpClient())
        val model = MediaGenerationModel("doubao-seedream-5-0-pro-260628", MediaKind.IMAGE)
        val files = listOf(8193, 8194, 2 * 1024 * 1024).map { size ->
            temp.newFile("$size.PNG").apply { writeBytes(ByteArray(size) { it.toByte() }) }
        }
        fun body(urls: List<String>) = generation.buildBody(
            model,
            MediaGenerationRequest(
                prompt = "合成🌈\n\"test\"",
                inputs = urls.map { MediaGenerationInput.Image(it) },
            ),
        )
        fun builder() = Request.Builder().url("https://example.invalid/images")
        fun previous(): Request {
            val json = body(files.map { "data:image/png;base64,${Base64.encode(it.readBytes())}" })
            val text = mediaGenerationJson.encodeToString(JsonObject.serializer(), json)
            return builder().post(text.toRequestBody("application/json".toMediaType())).build()
        }
        fun current() = builder().postJson(body(files.map { "file://${it.absolutePath}" })).build()

        // A diagnostic only. Thread allocations are neither peak heap nor an Android measurement.
        val bean = ManagementFactory.getThreadMXBean() as? ThreadMXBean
        if (bean != null && bean.isThreadAllocatedMemorySupported && bean.isThreadAllocatedMemoryEnabled) {
            fun allocated(build: () -> Request): Long {
                val start = bean.currentThreadAllocatedBytes
                check(build().body!!.contentLength() > 0)
                return bean.currentThreadAllocatedBytes - start
            }
            allocated(::previous)
            allocated(::current)
            println(
                "Reference image request allocated bytes previous=${allocated(
                    ::previous
                )} current=${allocated(::current)}"
            )
        }
        val expected = previous().body!!
        val actual = current().body!!
        files.forEach { assertTrue(it.delete()) }
        assertEquals(expected.contentType(), actual.contentType())
        assertEquals(expected.contentLength(), actual.contentLength())
        val bytes = Buffer().also { expected.writeTo(it) }
        repeat(2) { assertTrue(bytes == Buffer().also { actual.writeTo(it) }) }
    }
}
