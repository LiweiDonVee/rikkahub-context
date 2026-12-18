package me.rerere.ai.registry

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.provider.providers.openai.OpenAIProvider
import me.rerere.ai.registry.ImageGenerationRoute.CHAT
import me.rerere.ai.registry.ImageGenerationRoute.IMAGES
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageGenerationRouteTest {
    private val openAI = ProviderSetting.OpenAI(baseUrl = "https://synthetic.invalid/v1/", apiKey = "fake")
    private val google = ProviderSetting.Google(baseUrl = "https://synthetic.invalid/v1", apiKey = "fake")

    private fun client(body: String, status: Int = 200) = OkHttpClient.Builder().addInterceptor { chain ->
        check(chain.request().url.encodedPath == "/v1/models")
        Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(status)
            .message("synthetic")
            .body(body.toResponseBody())
            .build()
    }.build()

    @Test
    fun providerMetadataSurvivesSelectionAndPersistence() = runBlocking {
        val provider =
            OpenAIProvider(client("""
            {"data":[
              {"id":"relay-x","name":"Canvas","supported_endpoints":["/v1/images/generations"]},
              {"id":"relay-y","architecture":{"input_modalities":["text","image"],"output_modalities":["image"]}},
              {"id":"relay-z","output_modalities":["TEXT","IMAGE"]},
              {"id":"draw","model_type":"image_generation"},
              {"id":"only","outputModalities":["IMAGE"]},
              {"id":"gpt-image-1","output_modalities":["text"]},
              {"id":"gemini-2.5-flash-image","architecture":{"output_modalities":["text"]}},
              {"id":"gpt-4o","input_modalities":["image","text"],"supported_parameters":["image_generation"]},
              {"id":"seedream-4","type":"video"},
              {"id":"vector","type":"embedding","output_modalities":["image"]},
              {"id":"gpt-image-2","supported_endpoints":["/v1/chat/completions"]},
              {"id":"relay/gpt-image-2:fast"},
              {"id":"relay/google/gemini-3-pro-image-preview"},
              {"id":" "}, null
            ]}
        """))
        val selected = provider.listModels(openAI).map { it.withRegistryDefaults() }
        val restored = Json.decodeFromString<List<Model>>(Json.encodeToString(selected))
        assertEquals(
            listOf(IMAGES, CHAT, CHAT, IMAGES, IMAGES, null, null, null, null, null, CHAT, IMAGES, CHAT),
            restored.map { it.imageGenerationRoute() },
        )
        assertEquals("Canvas", restored.first().displayName)
        assertEquals(ModelType.IMAGE, restored.first().type)
        assertEquals(ModelType.CHAT, restored[1].type)
        assertEquals(listOf(Modality.IMAGE), restored[1].outputModalities)
        assertTrue(Modality.IMAGE in restored[1].inputModalities)
        assertTrue(ModelAbility.TOOL in restored[7].abilities)
        assertEquals(ModelType.EMBEDDING, restored[9].type)
    }

    @Test
    fun typedDescriptorsAndImageEndpointAliasesAreNotLost() {
        val router = parseOpenAIModel(Json.parseToJsonElement("""
            {"id":"studio/unknown","input_modalities":[{"type":"text"},{"type":"image"}],
             "output_modalities":[{"type":"image","streaming":false}],
             "endpoints":"/api/v1/images/models/studio/unknown/endpoints"}
        """))!!
        assertEquals(IMAGES, router.imageGenerationRoute())
        assertEquals(listOf(Modality.IMAGE), router.outputModalities)
        assertTrue(Modality.IMAGE in router.inputModalities)
        val alias =
            parseOpenAIModel(Json.parseToJsonElement("""
            {"id":"private-alias","supported_endpoint_types":["openai-image"]}
        """))
        assertEquals(IMAGES, alias?.imageGenerationRoute())
        val excluded =
            parseOpenAIModel(Json.parseToJsonElement("""
            {"id":"gpt-image-1","input_modalities":[{"type":"image"}],"output_modalities":[{"type":"text"}]}
        """))
        assertNull(excluded?.imageGenerationRoute())
    }

    @Test
    fun twoCatalogsKeepTheSameChatAndImageModel() {
        val architecture = """"architecture":{"output_modalities":["image","text"]}"""
        val catalogs = listOf(
            """{"id":"studio/dual",$architecture,"endpoints":["/api/v1/chat/completions","/api/v1/images"]}""",
            """{"id":"studio/dual",$architecture,"output_modalities":[{"type":"image"}],
                "endpoints":"/api/v1/images/models/studio/dual/endpoints"}""",
        )
        for (descriptor in catalogs) {
            val model = parseOpenAIModel(Json.parseToJsonElement(descriptor))!!.withRegistryDefaults()
            assertEquals(ModelType.CHAT, model.type)
            assertEquals(listOf(Modality.TEXT, Modality.IMAGE), model.outputModalities)
            assertEquals(IMAGES, model.imageGenerationRoute())
            assertEquals(CHAT, model.copy(mediaImageRoute = CHAT).imageGenerationRoute())
        }
    }

    @Test
    fun googleRequiresGenerateContentForImageOutput() = runBlocking {
        val models = GoogleProvider(client("""
            {"models":[
              {"name":"models/imagen-4","supportedGenerationMethods":["predict"],"outputModalities":["IMAGE"]},
              {"name":"models/custom","displayName":"Art","supportedGenerationMethods":["generateContent"],"outputModalities":["IMAGE"]},
              {"name":"models/gemini-2.5-flash-image","supportedGenerationMethods":["generateContent"]},
              {"name":"models/nano-banana","supportedGenerationMethods":["embedContent"]},
              {"name":"models/broken"}
            ]}
        """)).listModels(google)
        assertEquals(listOf("custom", "gemini-2.5-flash-image", "nano-banana"), models.map { it.modelId })
        assertEquals(listOf(CHAT, CHAT, null), models.map { it.imageGenerationRoute() })
        assertEquals("Art", models.first().displayName)
        assertEquals(ModelType.EMBEDDING, models.last().type)
    }

    @Test
    fun httpFailureIsNotAnEmptyCatalogAndDoesNotLeakBody() = runBlocking {
        val failure = client("sensitive-body", 403)
        val errors = listOf(
            runCatching { GoogleProvider(failure).listModels(google) }.exceptionOrNull(),
            runCatching { OpenAIProvider(failure).listModels(openAI) }.exceptionOrNull(),
        )
        errors.forEach { assertEquals("Failed to get models (HTTP 403)", it?.message) }
    }

    @Test
    fun legacyIdsAndExplicitOverrides() {
        for (id in listOf(
            "relay/GPT_IMAGE_1-mini",
            "dall-e-3",
            "doubao-seedream-5-0",
            "Qwen/Qwen-Image",
            "FLUX.1-dev"
        )) {
            assertEquals(id, IMAGES, Model(modelId = id).imageGenerationRoute())
        }
        assertEquals(CHAT, Model(modelId = "relay/nano-banana-pro").imageGenerationRoute())
        assertEquals(IMAGES, Model(type = ModelType.IMAGE).imageGenerationRoute())
        assertEquals(CHAT, Model(outputModalities = listOf(Modality.IMAGE)).imageGenerationRoute())
        assertNull(Model(modelId = "gpt-image-2", type = ModelType.EMBEDDING).imageGenerationRoute())
        assertNull(Model(modelId = "gpt-image-2", outputModalitiesExplicit = true).imageGenerationRoute())
        for (id in listOf("image-embedding", "gpt-image-1-video", "image-to-video", "qwen-image-embedding", "vision")) {
            val model = Model(modelId = id, displayName = "dall-e-3", tools = setOf(BuiltInTools.ImageGeneration))
            assertNull(id, model.imageGenerationRoute())
        }
    }
}
