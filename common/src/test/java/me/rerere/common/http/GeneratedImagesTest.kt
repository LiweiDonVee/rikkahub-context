package me.rerere.common.http

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.io.encoding.Base64

class GeneratedImagesTest {
    @get:Rule val folder = TemporaryFolder()

    private fun parse(json: String) = json.toResponseBody("application/json".toMediaType())
        .readGeneratedImages(folder.root)

    @Test
    fun chunkBoundariesEscapesAndDifferentRepresentationsOfOneOutput() {
        val bytes = ByteArray(271_349) { (it * 11).toByte() }
        val encoded = Base64.encode(bytes).chunked(117).joinToString("\\r\\n")
            .replace("/", "\\/").replace("+", "\\u002b")
        val result =
            parse("""{"data":[{"url":"https:\/\/host.test\/result","b64_json":"$encoded"},
            {"url":"data:image/webp;base64,Zm9v","b64_json":""},
            {"url":"https://host.test/next?x=1\u0026y=2","b64_json":"%%%"},
            {"image_base64":"_w"},{"url":"file:///not-a-remote-result"}],
            "created":1234,"size":"8x4","usage":{"total_tokens":123}}""")
        assertEquals(4, result.images.size)
        assertArrayEquals(bytes, result.images[0].file!!.readBytes())
        assertEquals("https://host.test/result", result.images[0].url)
        assertEquals("image/webp", result.images[1].mimeType)
        assertEquals("foo", result.images[1].file!!.readText())
        assertEquals("https://host.test/next?x=1&y=2", result.images[2].url)
        assertNull(result.images[2].file)
        assertArrayEquals(byteArrayOf(-1), result.images[3].file!!.readBytes())
        assertEquals("8x4", result.images[3].resolution)
        assertEquals(1234L, result.created)
        assertEquals(123L, result.totalTokens)
    }

    @Test
    fun googleFinalPartsOnlyAndMixedChatFormats() {
        val result =
            parse("""{"candidates":[{"content":{"parts":[
            {"inlineData":{"data":"YQ=="},"thought":true},
            {"inline_data":{"data":"Yg==","mime_type":"image/jpeg"}},
            {"inlineData":{"mimeType":"image/png","data":"Yw=="}}
        ]},"finishReason":"STOP"}]}""")
        assertEquals(listOf("b", "c"), result.images.map { it.file!!.readText() })
        assertEquals("STOP", result.finishReason)
        val chat =
            parse("""{"choices":[{"message":{"reasoning":"![draft](data:image/png;base64,ZA==)",
            "images":[{"image_url":{"url":"data:image/png;base64,YWJj"}}],
            "content":[{"type":"image_url","image_url":"https://host.test/one"},
                {"type":"text","text":"Done.\n![a](data:image/png;base64,YQ==) ![b](https://host.test/two?sig=x)"}]
        }}]}""")
        assertEquals(
            listOf("abc", "https://host.test/one", "a", "https://host.test/two?sig=x"),
            chat.images.map { it.file?.readText() ?: it.url }
        )
    }

    @Test
    fun chatMirrorsAreOneImageButIntentionallyIdenticalBatchItemsRemainSeparate() {
        val chat =
            parse("""{"choices":[{"message":{"content":"![a](data:image/jpeg;base64,YQ==)",
            "images":[{"image_url":{"url":"data:image/png;base64,YQ=="}}]}}]}""")
        assertEquals("a", chat.images.single().file!!.readText())
        val batch = parse("""{"data":[{"b64_json":"YQ=="},{"b64_json":"YQ=="}]}""")
        assertEquals(listOf("a", "a"), batch.images.map { it.file!!.readText() })
        val raw = parse("""{"data":[{"url":"iVBORw0KGgo="}]}""")
        assertEquals(8L, raw.images.single().file!!.length())
    }

    @Test
    fun imageBodyAndNoImageDoNotRequireAnEnvelope() {
        val direct = "raw bytes".toResponseBody("image/jpeg".toMediaType()).readGeneratedImages(folder.root)
        assertEquals("raw bytes", direct.images.single().file!!.readText())
        // Some relays retain the image's MIME type when wrapping or re-encoding it.
        for (body in listOf(
            "data:image/png;base64,iVBORw0KGgo=",
            "iVBORw0KGgo=",
            """{"data":[{"b64_json":"iVBORw0KGgo="}]}"""
        )) {
            val wrapped = body.toResponseBody("image/png".toMediaType()).readGeneratedImages(folder.root)
            assertArrayEquals(Base64.decode("iVBORw0KGgo="), wrapped.images.single().file!!.readBytes())
        }
        val empty = parse("""{"data":[{"b64_json":""},{"error":{"code":"bad","message":"unable"}}]}""")
        assertEquals(emptyList<GeneratedImage>(), empty.images)
        assertEquals("bad", empty.errorCode)
        assertEquals("unable", empty.errorMessage)
    }
}
