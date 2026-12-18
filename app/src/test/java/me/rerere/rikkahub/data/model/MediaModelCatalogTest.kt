package me.rerere.rikkahub.data.model

import kotlinx.serialization.json.Json
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.registry.ImageGenerationRoute
import me.rerere.ai.util.KeyRoulette
import me.rerere.mediagen.model.MediaGenerationModel
import me.rerere.mediagen.model.MediaKind
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class MediaModelCatalogTest {
    private fun record(item: MediaCreationModelSelection) = MediaCreationRecord(
        sessionId = Uuid.random(),
        providerId = item.providerId,
        providerName = item.providerName,
        modelId = item.model.modelId,
        kind = item.model.kind,
        prompt = "test",
    )

    @Test
    fun sameAliasAcrossProvidersAndModelOverridesStayDistinctOnReload() {
        val a = Model(modelId = "gpt-image-1", displayName = "A")
        val b = Model(
            modelId = a.modelId,
            displayName = "B",
            providerOverwrite = ProviderSetting.OpenAI(baseUrl = "https://override.invalid/v1", apiKey = "override"),
        )
        val provider = ProviderSetting.OpenAI(models = listOf(a, b))
        val another = provider.copy(id = Uuid.random(), name = "Second", models = listOf(a))
        val catalog = MediaModelCatalog(emptyList(), listOf(provider, another))
        assertEquals(3, catalog.selections.map { it.model.id }.toSet().size)
        val saved = record(catalog.selections[1])
        val reloaded = MediaModelCatalog(emptyList(), listOf(another, provider.copy(models = listOf(b, a))))
        val target = reloaded.resolve(saved) as MediaCreationModelSelection.Unified
        assertEquals(b.id, target.original.id)
        assertEquals(b.providerOverwrite, target.provider)
        assertEquals(catalog.selections[1].model.id, target.model.id)
        assertNull(MediaModelCatalog(emptyList(), listOf(another, provider.copy(enabled = false))).resolve(saved))
        assertNull(MediaModelCatalog(emptyList(), listOf(provider.copy(models = listOf(a)))).resolve(saved))
    }

    @Test
    fun onlySelectedAliasIsAddedAndExistingChatSettingsSurvive() {
        val original = Model(
            modelId = "alias",
            displayName = "My chat",
            contextLength = 2048,
            customHeaders = listOf(CustomHeader("X-Project", "test")),
        )
        val provider = ProviderSetting.OpenAI(models = listOf(original), apiKey = "fixture")
        val settings = Settings(providers = listOf(provider))
        val group = settings.mediaModelCatalog().groups.single()
        assertTrue(group.canDiscover)
        assertTrue(group.models.isEmpty())
        val remote = Model(modelId = "alias", displayName = "Server name")
        val updated = settings.withMediaModel(group, remote)
        val saved = updated.providers.single().models.single()
        assertEquals(original.copy(mediaImageRoute = ImageGenerationRoute.IMAGES), saved)
        assertTrue(updated.mediaGenerationProviders.isEmpty())
        assertEquals(updated, updated.withMediaModel(group, remote))
        assertFalse(Json.encodeToString(updated.mediaModelCatalog().selections.single().model).contains("fixture"))
        val extra = Model(modelId = "remote", outputModalities = listOf(Modality.TEXT, Modality.IMAGE))
        val added = updated.withMediaModel(group, extra)
        assertEquals(listOf("alias", "remote"), added.providers.single().models.map { it.modelId })
        assertEquals(ModelType.CHAT, added.providers.single().models.last().type)
        assertEquals(
            ImageGenerationRoute.CHAT,
            (added.mediaModelCatalog().selections.last() as MediaCreationModelSelection.Unified).route
        )
        assertEquals(added, added.withMediaModel(group, extra))
        assertEquals(settings.chatModelId, added.chatModelId)
    }

    @Test
    fun dedicatedProtocolsFollowTheEffectiveHostOnly() {
        val model = Model(
            modelId = "custom",
            type = ModelType.IMAGE,
            customHeaders = listOf(CustomHeader("X-Custom", "chosen")),
        )
        fun selection(host: String, alias: Model = model): MediaCreationModelSelection.Unified {
            val source = ProviderSetting.OpenAI(
                name = "OpenRouter",
                apiKey = "one,two",
                baseUrl = "https://$host/test/v1/",
                customHeaders = listOf(CustomHeader("X-Custom", "parent")),
                models = listOf(alias),
            )
            return MediaModelCatalog(
                emptyList(),
                listOf(source)
            ).selections.single() as MediaCreationModelSelection.Unified
        }
        val keys = KeyRoulette.default()
        val router = selection("openrouter.ai").authorizedAdapter(keys) as MediaGenerationProviderSetting.OpenRouter
        assertEquals("chosen", router.requestHeaders!!["X-Custom"])
        assertEquals("https://openrouter.ai/test/v1/", router.baseUrl)
        assertTrue(router.apiKey in listOf("one", "two"))
        assertFalse(Json.encodeToString(router).contains("chosen"))
        assertTrue(selection("api.apimart.ai").adapter is MediaGenerationProviderSetting.ApiMart)
        assertTrue(selection("ark.cn-beijing.volces.com").adapter is MediaGenerationProviderSetting.Volcengine)
        assertNull(selection("openrouter.ai.example.org").adapter)
        val manual = model.copy(outputModalities = listOf(Modality.IMAGE), mediaImageRoute = ImageGenerationRoute.CHAT)
        assertNull(selection("openrouter.ai", manual).adapter)
    }

    @Test
    fun mediaOnlyDiscoveryKeepsVideoAndLegacyTasks() {
        val video = MediaGenerationModel("clip", MediaKind.VIDEO)
        val provider = MediaGenerationProviderSetting.OpenRouter(models = listOf(video))
        val settings = Settings(providers = emptyList(), mediaGenerationProviders = listOf(provider))
        val catalog = settings.mediaModelCatalog()
        val group = catalog.groups.single()
        val existing = catalog.find(video.id)!!
        val updated = settings.withMediaModel(group, Model(modelId = "gpt-image-1", displayName = "Draw"))
        assertEquals(video, updated.mediaGenerationProviders.single().models.first())
        assertTrue(updated.providers.isEmpty())
        val selected = updated.mediaModelCatalog().selections.last()
        assertNotEquals(video.id, selected.model.id)
        assertEquals(MediaKind.IMAGE, selected.model.kind)
        assertEquals("Draw", selected.model.displayName)
        val removed = MediaModelCatalog(listOf(provider.copy(models = emptyList())), emptyList())
        assertEquals("clip", removed.resolve(record(existing))?.model?.modelId)
        assertNull(removed.find(record(existing)))
    }
}
