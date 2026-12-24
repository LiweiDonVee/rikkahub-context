package me.rerere.rikkahub.service

import androidx.core.net.toFile
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessagePart
import me.rerere.mediagen.model.ImageRole
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.saveUploadFromUri
import me.rerere.rikkahub.data.model.MediaCreationAsset
import me.rerere.rikkahub.data.model.MediaCreationAssetType
import me.rerere.rikkahub.data.model.MediaCreationDraft
import me.rerere.rikkahub.data.model.MediaCreationModelSelection
import me.rerere.rikkahub.data.model.MediaCreationParams
import me.rerere.rikkahub.data.model.MediaCreationStatus
import me.rerere.rikkahub.data.model.canSubmit
import me.rerere.rikkahub.data.model.isImageRouteRejection
import me.rerere.rikkahub.data.model.withRequired
import me.rerere.rikkahub.data.remote.RemoteFileStore
import me.rerere.rikkahub.data.repository.MediaCreationRepository
import me.rerere.rikkahub.ui.pages.mediacreation.presets
import kotlin.uuid.Uuid

internal class ImageRouteRejected(message: String) : IllegalStateException(message)

/** 只接收本轮输入；聊天和媒体创作各自拥有一份可独立删除的附件。 */
class ChatMediaGenerator(
    private val service: MediaCreationService,
    private val repository: MediaCreationRepository,
    private val filesManager: FilesManager,
    private val remoteFileStore: RemoteFileStore,
) {
    fun validate(content: List<UIMessagePart>, selection: MediaCreationModelSelection) {
        prepare(content, selection)
    }

    internal fun prepare(content: List<UIMessagePart>, selection: MediaCreationModelSelection): MediaCreationDraft {
        val capabilities = selection.capabilities
        val prompt = content.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }.trim()
        val assets = content.mapNotNull { part ->
            when (part) {
                is UIMessagePart.Text -> null
                is UIMessagePart.Image -> {
                    require(ImageRole.REFERENCE in capabilities.imageRoles) { "当前模型不支持参考图片" }
                    attachment(part.url, MediaCreationAssetType.IMAGE)
                }
                is UIMessagePart.Video -> {
                    require(capabilities.videoInput) { "当前模型不支持参考视频" }
                    attachment(part.url, MediaCreationAssetType.VIDEO)
                }
                else -> error("媒体生成仅支持文字、图片和视频，请移除其他附件")
            }
        }
        val draft = MediaCreationDraft(prompt = prompt, assets = assets)
        require(draft.canSubmit(capabilities)) { "请输入生成提示词" }
        if (assets.isNotEmpty() && capabilities.requiresRemoteInputs) {
            check(remoteFileStore.isConfigured) { "此模型需要公网素材链接，请先配置 S3 上传存储" }
        }
        return draft
    }

    private fun attachment(url: String, type: MediaCreationAssetType): MediaCreationAsset {
        val uri = url.toUri()
        require(uri.scheme == "file" && !uri.path.isNullOrBlank()) { "请重新选择本地图片或视频" }
        val file = uri.toFile().canonicalFile
        require(
            file.parentFile == repository.resolve(FileFolders.UPLOAD).canonicalFile &&
                file.isFile && file.length() > 0
        ) { "聊天附件不可用，请重新选择图片或视频" }
        return MediaCreationAsset("${FileFolders.UPLOAD}/${file.name}", type)
    }

    suspend fun generate(
        conversationId: Uuid,
        content: List<UIMessagePart>,
        selection: MediaCreationModelSelection,
        params: MediaCreationParams,
    ): List<UIMessagePart> = withContext(Dispatchers.IO) {
        val draft = prepare(content, selection)
        val record = service.submitForChat(
            MediaCreationSubmission(
                sessionId = conversationId,
                selection = selection,
                prompt = draft.prompt,
                params = params.withRequired(selection.capabilities, selection.presets().defaults),
                assets = draft.assets,
            )
        )
        if (record.status != MediaCreationStatus.SUCCEEDED || record.outputs.isEmpty()) {
            val secrets = when (selection) {
                is MediaCreationModelSelection.Unified -> selection.provider.mediaSecrets(
                    selection.original,
                    draft.prompt
                )
                is MediaCreationModelSelection.Media -> listOf(draft.prompt, selection.provider.apiKey) +
                    selection.provider.customHeaders.map { it.value }
            }
            val message = record.error?.redact(secrets)?.take(320)?.takeIf { it.isNotBlank() }
                ?: "媒体生成失败，请在媒体创作中查看记录"
            if (record.status == MediaCreationStatus.FAILED && isImageRouteRejection(record.error)) {
                throw ImageRouteRejected(message)
            }
            error(message)
        }

        val saved = mutableListOf<Long>()
        try {
            record.outputs.map { output ->
                currentCoroutineContext().ensureActive()
                val source = repository.resolve(output.path)
                val size = source.length()
                check(size > 0) { "生成文件不可用，请在媒体创作中查看记录" }
                val entity = withContext(NonCancellable) {
                    filesManager.saveUploadFromUri(source.toUri(), source.name, output.mimeType)
                        .also { saved.add(it.id) }
                }
                check(entity.sizeBytes == size) { "无法完整保存生成文件，请检查存储空间" }
                val url = filesManager.getFile(entity).toUri().toString()
                if (output.isVideo) UIMessagePart.Video(url) else UIMessagePart.Image(url)
            }.also { currentCoroutineContext().ensureActive() }
        } catch (e: Throwable) {
            withContext(NonCancellable) { saved.forEach { filesManager.delete(it) } }
            throw e
        }
    }
}
