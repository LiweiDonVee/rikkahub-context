package me.rerere.mediagen.provider

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.mediagen.model.MediaGenerationInput
import me.rerere.mediagen.model.MediaGenerationRequest
import me.rerere.mediagen.model.MediaKind
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.ConcurrentLinkedQueue

class MediaCreateBodyTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun offlinePreviewMatchesFirstPostForEveryAdapter() = runBlocking {
        val received = ConcurrentLinkedQueue<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            received.add(exchange.requestBody.readBytes().toString(Charsets.ISO_8859_1))
            exchange.sendResponseHeaders(400, -1) // Stop after capturing the first POST, without a task.
            exchange.close()
        }
        server.start()
        try {
            val manager = MediaGenerationManager(OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build())
            val file = temp.newFile("fixture.jpg").apply { writeBytes(byteArrayOf(-1, -40, -1, -32)) }
            val request = MediaGenerationRequest(
                prompt = "fixture",
                extraParameters = buildJsonObject { put("fixture_flag", true) },
            )
            val reference = request.copy(inputs = listOf(MediaGenerationInput.Image(file.path)))
            val settings = listOf(
                MediaGenerationProviderSetting.OpenAI(),
                MediaGenerationProviderSetting.Aliyun(),
                MediaGenerationProviderSetting.Volcengine(),
                MediaGenerationProviderSetting.MiniMax(),
                MediaGenerationProviderSetting.OpenRouter(),
                MediaGenerationProviderSetting.ApiMart(),
            )
            for (provider in settings) {
                val setting = provider.copyProvider(
                    baseUrl = "http://127.0.0.1:${server.address.port}/v1",
                    apiKey = "header-only-fixture",
                )
                for (kind in setting.supportedKinds) {
                    val model = setting.models.first { it.kind == kind }
                    val cases = if (kind == MediaKind.IMAGE) listOf(request, reference) else listOf(request)
                    for (case in cases) {
                        val body = manager.renderCreateBody(setting, model, case)
                        val expected = Buffer().also { body.writeTo(it) }.readByteArray().toString(Charsets.ISO_8859_1)
                        assertTrue(received.isEmpty())
                        assertFalse(expected.contains("header-only-fixture"))
                        assertTrue(expected.contains("fixture_flag"))
                        manager.create(setting, model, case)
                        val sent = received.remove()
                        assertTrue(received.isEmpty())
                        if (setting is MediaGenerationProviderSetting.OpenAI && case.inputs.isNotEmpty()) {
                            // OkHttp chooses a fresh boundary per build. Compare every part, including file bytes.
                            assertTrue(body is MultipartBody)
                            assertTrue(expected.contains("filename=\"fixture.jpg\""))
                            val normalized = sent.replace(
                                sent.substringBefore("\r\n"),
                                expected.substringBefore("\r\n")
                            )
                            assertEquals(expected, normalized)
                        } else {
                            assertEquals(expected, sent)
                        }
                    }
                }
            }
        } finally {
            server.stop(0)
        }
    }
}
