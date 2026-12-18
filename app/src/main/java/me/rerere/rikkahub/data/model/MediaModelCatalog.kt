package me.rerere.rikkahub.data.model

import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.registry.ImageGenerationRoute
import me.rerere.ai.registry.forImagesApi
import me.rerere.ai.registry.imageGenerationRoute
import me.rerere.ai.registry.withRegistryDefaults
import me.rerere.ai.util.KeyRoulette
import me.rerere.ai.util.mergeCustomHeaders
import me.rerere.mediagen.model.ImageRole
import me.rerere.mediagen.model.MediaGenerationModel
import me.rerere.mediagen.model.MediaKind
import me.rerere.mediagen.provider.MediaGenerationCapabilities
import me.rerere.mediagen.provider.MediaGenerationParameter
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import me.rerere.mediagen.provider.capabilities
import me.rerere.rikkahub.data.datastore.DEFAULT_PROVIDERS
import me.rerere.rikkahub.data.datastore.Settings
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.UUID
import kotlin.uuid.Uuid
import kotlin.uuid.toKotlinUuid

/** 选择器只需要公开信息。密钥和覆盖配置始终由原提供商保管。 */
data class MediaModelGroup(
    val id: Uuid,
    val name: String,
    val unified: Boolean,
    val canDiscover: Boolean,
    val models: List<MediaGenerationModel>,
)

sealed interface MediaCreationModelSelection {
    /** Only the OpenAI Images protocol can request a URL in place of the image payload. */
    val canRequestImageUrl: Boolean
        get() = when (this) {
            is Media -> provider is MediaGenerationProviderSetting.OpenAI && model.kind == MediaKind.IMAGE
            is Unified -> provider is ProviderSetting.OpenAI && route == ImageGenerationRoute.IMAGES && adapter == null
        }

    val providerId: Uuid
    val providerName: String
    val model: MediaGenerationModel
    val capabilities: MediaGenerationCapabilities

    class Media(
        val provider: MediaGenerationProviderSetting,
        override val model: MediaGenerationModel,
        override val capabilities: MediaGenerationCapabilities,
    ) : MediaCreationModelSelection {
        override val providerId get() = provider.id
        override val providerName get() = provider.name
    }

    class Unified(
        val ownerId: Uuid,
        override val providerName: String,
        val provider: ProviderSetting,
        val original: Model,
        val route: ImageGenerationRoute,
    ) : MediaCreationModelSelection {
        // 同一个提供商的两个别名可以指向同一模型、使用不同的覆盖配置。历史记录必须能找回准确的一项。
        override val providerId = UUID.nameUUIDFromBytes("media:$ownerId:${original.id}".toByteArray()).toKotlinUuid()
        override val model = MediaGenerationModel(original.modelId, MediaKind.IMAGE, original.displayName, providerId)

        // 这些官方站点有专门的参考图格式或异步任务协议。只按真实主机匹配，不能用中转的显示名判断。
        val adapter = when ((provider as? ProviderSetting.OpenAI)?.baseUrl?.toHttpUrlOrNull()?.host) {
            "openrouter.ai" -> MediaGenerationProviderSetting.OpenRouter(id = providerId, models = listOf(model))
            "api.apimart.ai" -> MediaGenerationProviderSetting.ApiMart(id = providerId, models = listOf(model))
            "ark.cn-beijing.volces.com" -> MediaGenerationProviderSetting.Volcengine(
                id = providerId,
                models = listOf(model)
            )
            else -> null
        }?.takeIf {
            route == ImageGenerationRoute.IMAGES ||
                (original.mediaImageRoute == null && original.outputModalities == listOf(Modality.IMAGE))
        }
        override val capabilities = adapter?.capabilities(MediaKind.IMAGE)
            ?: if (route == ImageGenerationRoute.IMAGES) imagesCapabilities else chatCapabilities

        /** 任务实际开始时才取本次密钥，轮询和提交使用同一份凭据。不会写入媒体设置。 */
        fun authorizedAdapter(roulette: KeyRoulette): MediaGenerationProviderSetting? {
            val template = adapter ?: return null
            val source = provider as ProviderSetting.OpenAI
            val headers = source.mergeCustomHeaders(original.customHeaders)
            val setting = template.copyProvider(
                name = providerName,
                baseUrl = source.baseUrl,
                apiKey = roulette.next(source.apiKey, source.id.toString()),
            )
            return when (setting) {
                is MediaGenerationProviderSetting.OpenRouter -> setting.copy(requestHeaders = headers)
                is MediaGenerationProviderSetting.ApiMart -> setting.copy(requestHeaders = headers)
                is MediaGenerationProviderSetting.Volcengine -> setting.copy(requestHeaders = headers)
                else -> error("Unknown media adapter")
            }
        }
    }
}

private val imagesCapabilities = MediaGenerationCapabilities(
    parameters = setOf(MediaGenerationParameter.COUNT, MediaGenerationParameter.RESOLUTION),
    imageRoles = setOf(ImageRole.REFERENCE),
    requiresPrompt = true,
)
private val chatCapabilities = imagesCapabilities.copy(
    parameters = setOf(MediaGenerationParameter.RESOLUTION, MediaGenerationParameter.ASPECT_RATIO),
)

private fun ProviderSetting.supportsMedia() = this is ProviderSetting.OpenAI || this is ProviderSetting.Google

// 内置列表中还有大量从未配置的空白模板。本地自建的兼容接口可以不填密钥。
private fun ProviderSetting.canListImages(): Boolean {
    if (!enabled || !supportsMedia()) return false
    if (!builtIn || models.isNotEmpty() || customHeaders.isNotEmpty()) return true
    if (this is ProviderSetting.Google && useServiceAccount) return true
    return this is ProviderSetting.ApiKey && (apiKey.isNotBlank() ||
        DEFAULT_PROVIDERS.none {
            it.id == id && it.baseUrl == baseUrl
        })
}

private fun MediaGenerationProviderSetting.canListImages() =
    this is MediaGenerationProviderSetting.OpenAI || this is MediaGenerationProviderSetting.OpenRouter ||
        this is MediaGenerationProviderSetting.ApiMart || this is MediaGenerationProviderSetting.Volcengine

private fun ProviderSetting.imageSelection(model: Model): MediaCreationModelSelection.Unified? {
    if (!enabled || model.modelId.isBlank()) return null
    val route = model.imageGenerationRoute() ?: return null
    val effective = model.providerOverwrite ?: this
    if (!effective.supportsMedia()) return null
    return MediaCreationModelSelection.Unified(
        ownerId = id,
        providerName = name,
        provider = effective,
        original = model,
        route = if (effective is ProviderSetting.Google) ImageGenerationRoute.CHAT else route,
    )
}

private fun MediaGenerationProviderSetting.selection(model: MediaGenerationModel) =
    capabilities(model.kind)?.let { MediaCreationModelSelection.Media(this, model, it) }

/** 只在提供商设置变化时重建；编辑提示词不重新扫描模型表。 */
class MediaModelCatalog(
    private val media: List<MediaGenerationProviderSetting>,
    providers: List<ProviderSetting>,
) {
    val selections: List<MediaCreationModelSelection>
    val groups: List<MediaModelGroup>

    init {
        val items = mutableListOf<MediaCreationModelSelection>()
        groups = buildList {
            media.forEach { provider ->
                val saved = provider.models.filter { it.modelId.isNotBlank() }.mapNotNull { provider.selection(it) }
                items.addAll(saved)
                add(MediaModelGroup(
                    provider.id,
                    provider.name.ifBlank { provider::class.simpleName.orEmpty() },
                    false,
                    provider.canListImages(),
                    saved.map { it.model }
                ))
            }
            providers.filter { it.enabled }.forEach { provider ->
                val saved = provider.models.mapNotNull { provider.imageSelection(it) }
                if (saved.isNotEmpty() || provider.canListImages()) {
                    items.addAll(saved)
                    add(MediaModelGroup(
                        provider.id,
                        provider.name.ifBlank { provider::class.simpleName.orEmpty() },
                        true,
                        provider.canListImages(),
                        saved.map { it.model }
                    ))
                }
            }
        }
        selections = items
    }

    fun find(id: Uuid?) = if (id == null) null else selections.find { it.model.id == id }

    fun find(record: MediaCreationRecord) = selections.find {
        it.providerId == record.providerId && it.model.modelId == record.modelId && it.model.kind == record.kind
    }

    /** 独立提供商可以继续轮询已经提交的任务，即使当时使用的模型后来从列表移除了。 */
    fun resolve(record: MediaCreationRecord): MediaCreationModelSelection? = find(record)
        ?: media.find { it.id == record.providerId }
            ?.selection(MediaGenerationModel(record.modelId, record.kind))
}

fun Settings.mediaModelCatalog() = MediaModelCatalog(mediaGenerationProviders, providers)

/** 只请求点选的来源。独立 OpenAI 兼容提供商也可用同一个模型列表解析器。 */
suspend fun Settings.discoverMediaModels(group: MediaModelGroup, manager: ProviderManager): List<Model> {
    val source = if (group.unified) {
        providers.first { it.id == group.id && it.canListImages() }
    } else {
        val media = mediaGenerationProviders.first { it.id == group.id && it.canListImages() }
        ProviderSetting.OpenAI(id = media.id, name = media.name, apiKey = media.apiKey, baseUrl = media.baseUrl)
    }
    // OpenRouter 把只支持 Images 的模型放在 /images/models，普通聊天目录可能没有这一项。
    val router = source is ProviderSetting.OpenAI && (
        source.baseUrl.toHttpUrlOrNull()?.host == "openrouter.ai" ||
            (!group.unified &&
                mediaGenerationProviders.any { it.id == group.id && it is MediaGenerationProviderSetting.OpenRouter })
        )
    val lookup = if (router) {
        source.copy(baseUrl = "${source.baseUrl.trimEnd('/')}/images")
    } else {
        source
    }
    return manager.getProviderByType(lookup).listModels(lookup)
        .filter { it.type != ModelType.EMBEDDING }
        .map { if (router) it.forImagesApi() else it }
        .sortedBy { it.modelId }
}

/** 只保存选中的条目。复用同一来源的已有模型，不改变其聊天能力、显示名称或请求覆盖。 */
fun Settings.withMediaModel(group: MediaModelGroup, remote: Model): Settings {
    if (remote.modelId.isBlank() || remote.type == ModelType.EMBEDDING) return this
    if (!group.unified) {
        return copy(mediaGenerationProviders = mediaGenerationProviders.map { provider ->
            if (provider.id != group.id || !provider.canListImages() ||
                provider.models.any { it.modelId == remote.modelId && it.kind == MediaKind.IMAGE }
            ) {
                return@map provider
            }
            val model = MediaGenerationModel(remote.modelId, MediaKind.IMAGE, remote.displayName)
            provider.copyProvider(models = provider.models + model)
        })
    }
    return copy(providers = providers.map { provider ->
        if (provider.id != group.id || !provider.canListImages()) return@map provider
        val existing = provider.models.firstOrNull { it.modelId == remote.modelId }
        val route = if (provider is ProviderSetting.Google) {
            ImageGenerationRoute.CHAT
        } else {
            remote.imageGenerationRoute() ?: ImageGenerationRoute.IMAGES
        }
        if (existing != null) {
            if (existing.imageGenerationRoute() != null || existing.type == ModelType.EMBEDDING) {
                provider
            } else {
                provider.editModel(existing.copy(mediaImageRoute = route))
            }
        } else {
            val model = remote.withRegistryDefaults()
            provider.addModel(
                when {
                    model.imageGenerationRoute() != null -> model
                    route == ImageGenerationRoute.IMAGES -> model.forImagesApi()
                    else -> model.copy(outputModalities = listOf(Modality.TEXT, Modality.IMAGE))
                }
            )
        }
    })
}
