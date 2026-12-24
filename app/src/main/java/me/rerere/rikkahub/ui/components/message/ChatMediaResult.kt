package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.net.toFile
import androidx.core.net.toUri
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.MediaCreationFiles
import me.rerere.rikkahub.ui.components.ui.ImagePreviewDialog
import me.rerere.rikkahub.ui.components.ui.VideoPlayerDialog
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.pages.mediacreation.MediaThumbnail
import me.rerere.rikkahub.ui.pages.mediacreation.saveMediaToGallery
import me.rerere.rikkahub.utils.guessMimeTypeFromFileName
import me.rerere.ui.toast.ToastType

@Composable
internal fun ChatMediaResult(part: UIMessagePart, onUseMedia: ((UIMessagePart) -> Unit)?) {
    val context = LocalContext.current
    val url = when (part) {
        is UIMessagePart.Image -> part.url
        is UIMessagePart.Video -> part.url
        else -> return
    }
    val isVideo = part is UIMessagePart.Video
    // Imported history can carry arbitrary URLs. Never fall back to an external viewer for these results.
    val resolved by produceState<Result<File>?>(null, url) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val uri = url.toUri()
                require(uri.scheme == "file" && uri.authority.isNullOrEmpty())
                val root = context.filesDir.resolve(FileFolders.UPLOAD)
                val source = uri.toFile()
                require(source.parentFile == root)
                val file = source.canonicalFile
                require(file.parentFile == root.canonicalFile && file.isFile && file.length() > 0)
                file
            }
        }
    }
    val result = resolved ?: return
    val file = result.getOrNull()
    if (file == null) {
        Text(stringResource(R.string.media_creation_page_file_missing), color = MaterialTheme.colorScheme.error)
        return
    }

    val lifecycle = LocalLifecycleOwner.current
    val toaster = LocalToaster.current
    var preview by remember(file) { mutableStateOf(false) }
    var saving by remember(file) { mutableStateOf(false) }
    suspend fun saveOriginal() {
        val mime = withContext(Dispatchers.IO) {
            if (isVideo) guessMimeTypeFromFileName(file.name).takeIf { it.startsWith("video/") } ?: "video/mp4"
            else MediaCreationFiles.imageInfo(file)?.mimeType ?: "image/png"
        }
        saveMediaToGallery(context, file, mime)
    }

    Column(Modifier.widthIn(max = 360.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val label = stringResource(
            if (isVideo) R.string.media_creation_page_open_video else R.string.media_creation_page_open_image,
        )
        MediaThumbnail(
            file = file,
            isVideo = isVideo,
            playIconSize = 32.dp,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .fillMaxWidth()
                .height(if (isVideo) 192.dp else 240.dp)
                .clip(MaterialTheme.shapes.extraLarge)
                .testTag(if (isVideo) "chat_media_video" else "chat_media_image")
                .semantics { contentDescription = label }
                .clickable { preview = true },
        )
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (onUseMedia != null) {
                FilledTonalButton(
                    modifier = Modifier.testTag("chat_media_reference"),
                    shapes = ButtonDefaults.shapes(),
                    onClick = { onUseMedia(part) },
                ) {
                    Text(stringResource(R.string.media_creation_page_use_as_reference))
                }
            }
            TextButton(
                modifier = Modifier.testTag("chat_media_save"),
                enabled = !saving,
                onClick = {
                    if (saving) return@TextButton
                    saving = true
                    lifecycle.lifecycleScope.launch {
                        try {
                            saveOriginal()
                            toaster.show(context.getString(R.string.media_creation_page_saved_to_gallery), type = ToastType.Success)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            toaster.show(context.getString(R.string.media_creation_page_save_failed), type = ToastType.Error)
                        } finally {
                            saving = false
                        }
                    }
                },
            ) {
                Text(stringResource(R.string.media_creation_page_save_to_gallery))
            }
        }
    }
    if (preview) {
        if (isVideo) {
            VideoPlayerDialog(file, onDismissRequest = { preview = false })
        } else {
            ImagePreviewDialog(
                images = listOf(file.absolutePath),
                saveOriginal = { saveOriginal() },
                onDismissRequest = { preview = false },
            )
        }
    }
}
