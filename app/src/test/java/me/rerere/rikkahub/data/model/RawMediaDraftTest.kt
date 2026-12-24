package me.rerere.rikkahub.data.model

import me.rerere.ai.registry.ImageGenerationRoute
import me.rerere.mediagen.model.MediaGenerationModel
import me.rerere.mediagen.model.MediaKind
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import me.rerere.mediagen.provider.capabilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RawMediaDraftTest {
    private fun selection(
        provider: MediaGenerationProviderSetting,
        kind: MediaKind = MediaKind.IMAGE,
        id: String = "fixture",
    ) = MediaCreationModelSelection.Media(
        provider, MediaGenerationModel(id, kind), requireNotNull(provider.capabilities(kind)),
    )

    private val images = selection(MediaGenerationProviderSetting.OpenAI(), id = "gpt-image-1")
    private val empty = MediaCreationParams()

    @Test
    fun imagesKeepsLocalRouteAndAssetsAndOnlyExitsMinimalForSupportedOptions() {
        val before = MediaCreationParams(
            minimalRequest = true, routeOverride = ImageGenerationRoute.IMAGES, editImageField = "image[]",
            background = "opaque", resolution = "1024x1024",
        )
        val draft = parseRawMediaDraft(
            """
              {"prompt":"synthetic","model":"other","api_key":"HIDDEN","image":["file:///HIDDEN"],
               "n":2,"size":"1536x1024","quality":"high","output_format":"webp","output_compression":0,
               "input_fidelity":"high","seed":7,"tools":[{"prompt":"HIDDEN"}]}
            """.trimIndent(),
            before, images, hasAssets = true,
        )
        assertEquals("synthetic", draft.prompt)
        assertEquals(
            before.copy(
                count = 2, resolution = "1536x1024", quality = "high", outputFormat = "webp",
                outputCompression = 0, inputFidelity = "high", minimalRequest = false,
            ),
            draft.params,
        )
        assertTrue(draft.warnings.any { "素材" in it })
        assertTrue(draft.warnings.any { "最小请求" in it })
        assertFalse(draft.warnings.any { "HIDDEN" in it })
        val promptOnly = parseRawMediaDraft(
            """{"prompt":"new","input_fidelity":"high","quality":"xhigh","n":-3,"duration":7,"size":"https://invalid"}""",
            before, images, hasAssets = false,
        )
        assertEquals(before, promptOnly.params)
        assertTrue(promptOnly.warnings.isNotEmpty())
    }

    @Test
    fun chatAndGeminiKeepOnlyLastUserTextAndImageConfig() {
        val chat = MediaCreationModelSelection.Media(
            MediaGenerationProviderSetting.OpenAI(), images.model, chatCapabilities, ImageGenerationRoute.CHAT,
        )
        val expected = MediaCreationParams(resolution = "2K", aspectRatio = "3:2")
        val raw = listOf(
            """
                {"messages":[{"role":"system","content":"HIDDEN"},{"role":"user","content":"old"},
                  {"role":"user","content":[{"type":"text","text":"fixture"},{"type":"image_url","image_url":{"url":"HIDDEN"}}]},
                  {"role":"assistant","content":"HIDDEN"}],"image_config":{"image_size":"2K","aspect_ratio":"3:2"},"n":2}
            """,
            """
                {"contents":[{"role":"user","parts":[{"text":"HIDDEN","thought":true},{"text":"fixture"},
                 {"inlineData":{"data":"HIDDEN"}}]}],"generationConfig":{"imageConfig":{"imageSize":"2K","aspectRatio":"3:2"}}}
            """,
        )
        for (json in raw) {
            val draft = parseRawMediaDraft(json, empty, chat, false)
            assertEquals("fixture", draft.prompt)
            assertEquals(expected, draft.params)
            assertTrue(draft.warnings.any { "素材" in it })
            assertFalse(draft.warnings.any { "HIDDEN" in it })
        }
    }

    @Test
    fun nativeImageDimensionsAndRatiosRoundTripThroughCommonRequest() {
        val ali = selection(MediaGenerationProviderSetting.Aliyun())
        val draft = parseRawMediaDraft(
            """
                {"input":{"messages":[{"role":"user","content":[{"text":"fixture"},{"image":"file:///synthetic"}]}]},
                 "parameters":{"n":3,"size":"1536*1024","watermark":false,"prompt_extend":true,"seed":4294967297}}
            """,
            empty, ali, false,
        )
        val request = buildMediaGenerationRequest(
            requireNotNull(draft.prompt), draft.params, emptyList(), emptyList(), ali.capabilities,
        )
        assertEquals("fixture", request.prompt)
        assertEquals(3, request.count)
        assertEquals("1536x1024", request.resolution)
        assertEquals(false, request.watermark)
        assertEquals(true, request.promptEnhancement)
        assertEquals(4294967297L, request.seed)

        val apiMart = selection(MediaGenerationProviderSetting.ApiMart())
        val ratio = parseRawMediaDraft("""{"size":"16:9","resolution":"2k"}""", empty, apiMart, false)
        assertNull(ratio.prompt)
        assertEquals(MediaCreationParams(resolution = "2k", aspectRatio = "16:9"), ratio.params)
    }

    @Test
    fun nativeVideoFormsRespectAdapterCapabilities() {
        fun video(provider: MediaGenerationProviderSetting, raw: String): MediaCreationParams {
            val draft = parseRawMediaDraft(raw, empty, selection(provider, MediaKind.VIDEO), hasAssets = false)
            assertEquals("fixture", draft.prompt)
            return draft.params
        }
        val expected = MediaCreationParams(durationSeconds = 6, resolution = "720p", aspectRatio = "16:9")
        val content = """"content":[{"type":"text","text":"fixture"},{"type":"video_url","video_url":{"url":"HIDDEN"}}]"""
        assertEquals(
            expected.copy(watermark = true),
            video(MediaGenerationProviderSetting.MiniMax(),
                """{$content,"duration":6,"resolution":"720p","ratio":"16:9","aigc_watermark":true,"seed":17}"""),
        )
        assertEquals(
            expected.copy(generateAudio = false, seed = 17),
            video(MediaGenerationProviderSetting.Volcengine(),
                """{$content,"duration":6,"resolution":"720p","ratio":"16:9","generate_audio":false,"seed":17}"""),
        )
        assertEquals(
            expected.copy(generateAudio = false, promptEnhancement = true),
            video(MediaGenerationProviderSetting.Aliyun(),
                """{"input":{"prompt":"fixture"},"parameters":{"duration":6,"resolution":"720p","ratio":"16:9","audio":false,"prompt_extend":true}}"""),
        )
        assertEquals(
            expected.copy(generateAudio = true),
            video(MediaGenerationProviderSetting.OpenRouter(),
                """{"prompt":"fixture","duration":6,"resolution":"720p","aspect_ratio":"16:9","generate_audio":true,"watermark":true}"""),
        )
    }

    @Test
    fun malformedOrUnusableRequestsNeverEchoSource() {
        for (raw in listOf(
            """{"prompt":"HIDDEN"""",
            """{"auth":"HIDDEN","image":"file:///HIDDEN","tools":[{"prompt":"HIDDEN"}]}""",
            """{"messages":[{"role":"assistant","content":"HIDDEN"}],"quality":"HIDDEN"}""",
            """{"parameters":{"prompt":"HIDDEN"},"input_fidelity":"high"}""",
        )) {
            val failure = assertThrows(IllegalArgumentException::class.java) {
                parseRawMediaDraft(raw, empty, images, false)
            }
            assertFalse(failure.message.orEmpty().contains("HIDDEN"))
            assertTrue(failure.message.orEmpty().contains("请"))
        }
    }
}
