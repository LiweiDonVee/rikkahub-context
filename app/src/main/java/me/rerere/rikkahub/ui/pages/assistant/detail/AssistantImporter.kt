package me.rerere.rikkahub.ui.pages.assistant.detail

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.saveUploadFromBytes
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.tavern.TavernProfileCodec
import me.rerere.rikkahub.ui.components.ui.AutoAIIcon
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.ui.toast.ToastType
import org.koin.compose.koinInject

@Composable
fun AssistantImporter(
    modifier: Modifier = Modifier,
    onUpdate: (Assistant) -> Unit,
) {
    val context = LocalContext.current
    val filesManager: FilesManager = koinInject()
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    var isLoading by remember { mutableStateOf(false) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            isLoading = true
            scope.launch {
                try {
                    val assistant = importTavernAssistant(context, uri, filesManager)
                    onUpdate(assistant)
                } catch (exception: CancellationException) {
                    throw exception
                } catch (exception: Exception) {
                    toaster.show(
                        message = if (exception is IllegalArgumentException) {
                            exception.message ?: context.getString(R.string.assistant_importer_import_failed)
                        } else {
                            context.getString(R.string.assistant_importer_import_failed)
                        },
                        type = ToastType.Error,
                    )
                } finally {
                    isLoading = false
                }
            }
        }
    }

    val importing = stringResource(R.string.assistant_importer_importing)
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TavernImportButton(
            text = if (isLoading) importing else stringResource(R.string.assistant_importer_import_tavern_png),
            enabled = !isLoading,
        ) { picker.launch(arrayOf("image/png")) }
        TavernImportButton(
            text = if (isLoading) importing else stringResource(R.string.assistant_importer_import_tavern_json),
            enabled = !isLoading,
        ) { picker.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }
        TavernImportButton(
            text = if (isLoading) importing else stringResource(R.string.assistant_roleplay_import_card_charx),
            enabled = !isLoading,
        ) {
            picker.launch(arrayOf("application/x-charx", "application/zip", "application/x-zip-compressed", "application/octet-stream"))
        }
    }
}

@Composable
private fun TavernImportButton(text: String, enabled: Boolean, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, enabled = enabled) {
        AutoAIIcon(name = "tavern", modifier = Modifier.padding(end = 8.dp))
        Text(text = text)
    }
}

private suspend fun importTavernAssistant(
    context: Context,
    uri: Uri,
    filesManager: FilesManager,
): Assistant {
    val imported = withContext(Dispatchers.IO) {
        context.contentResolver.openInputStream(uri)?.use(TavernProfileCodec::importCard)
            ?: error(context.getString(R.string.assistant_importer_import_failed))
    }

    val storedIds = mutableListOf<Long>()
    suspend fun save(bytes: ByteArray, name: String, mime: String): String {
        currentCoroutineContext().ensureActive()
        val entity = withContext(NonCancellable) {
            filesManager.saveUploadFromBytes(bytes, name, mime).also { storedIds.add(it.id) }
        }
        currentCoroutineContext().ensureActive()
        return filesManager.getFile(entity).toUri().toString()
    }

    try {
        val imageUri = imported.image?.let { image ->
            val mime = checkNotNull(imported.imageMimeType)
            save(image, "character.${mime.substringAfter('/')}", mime)
        }
        val charxUri = imported.charxSource?.let { save(it, "character.charx", "application/zip") }
        val profile = imported.profile.copy(cardImageUri = imageUri, charxSourceUri = charxUri)
        val name = (TavernProfileCodec.cardData(profile)["name"] as JsonPrimitive).content
        return Assistant(
            name = name,
            background = imageUri,
            avatar = imageUri?.let { Avatar.Image(it) } ?: Avatar.Dummy,
            useAssistantAvatar = imageUri != null,
            tavernProfile = profile,
        )
    } catch (failure: Exception) {
        withContext(NonCancellable) {
            storedIds.forEach { id -> runCatching { filesManager.delete(id) } }
        }
        throw failure
    }
}
