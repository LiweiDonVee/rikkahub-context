package me.rerere.rikkahub.ui.pages.chat

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.core.net.toFile
import androidx.core.net.toUri
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.FileUtils
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.saveUploadFromBytes
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.tavern.TavernProjectAssetSource
import me.rerere.rikkahub.data.tavern.TavernProjectCodec
import me.rerere.rikkahub.data.tavern.TavernProjectRequests
import org.koin.compose.koinInject
import java.io.InputStream
import kotlin.uuid.Uuid

internal data class TavernProjectActions(
    val importProject: () -> Unit,
    val exportProject: (String) -> Unit,
)

@Composable
internal fun rememberTavernProjectTransfer(
    assistant: Assistant,
    conversationId: Uuid,
    repository: ConversationRepository,
    transfer: (suspend () -> Uuid?) -> Unit,
): TavernProjectActions {
    val context = LocalContext.current
    val settings: SettingsStore = koinInject()
    val files: FilesManager = koinInject()
    val importDocument = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            transfer {
                context.contentResolver.openInputStream(uri)?.use {
                    restoreTavernProject(it, assistant.id, settings, files, repository)
                } ?: error("Could not open the selected file.")
            }
        }
    }
    val exportDocument =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
            if (uri != null) {
                transfer {
                    val (archive, requests) = repository.readTavernProjectArchive(conversationId)
                    val resolve = managedProjectAttachments(context)
                    context.contentResolver.openOutputStream(uri, "wt")?.use {
                        TavernProjectCodec.write(it, archive, assistant, requests, resolve)
                    } ?: error("Could not write the selected file.")
                    null
                }
            }
        }
    return TavernProjectActions(
        importProject = {
            importDocument.launch(
                arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")
            )
        },
        exportProject = { exportDocument.launch(it) },
    )
}

internal fun managedProjectAttachments(context: Context): (String) -> TavernProjectAssetSource? {
    val root = context.filesDir.resolve(FileFolders.UPLOAD).canonicalFile
    return resolve@{ url ->
        val uri = Uri.parse(url)
        val file = runCatching { uri.toFile().canonicalFile }.getOrNull()
            ?.takeIf { it.parentFile == root && it.isFile } ?: return@resolve null
        TavernProjectAssetSource(
            displayName = file.name,
            mimeType = FileUtils.guessMimeType(file, file.name),
            sizeBytes = file.length(),
            open = file::inputStream,
        )
    }
}

internal suspend fun restoreTavernProject(
    input: InputStream,
    fallbackAssistantId: Uuid,
    settings: SettingsStore,
    files: FilesManager,
    repository: ConversationRepository,
): Uuid {
    val storedFiles = mutableListOf<Long>()
    var addedAssistant: Uuid? = null
    var committed = false
    try {
        val project = TavernProjectCodec.read(input) { asset, bytes ->
            currentCoroutineContext().ensureActive()
            val file = withContext(NonCancellable) {
                files.saveUploadFromBytes(bytes, asset.displayName, asset.mimeType).also {
                    storedFiles.add(it.id)
                }
            }
            files.getFile(file).toUri().toString()
        }
        currentCoroutineContext().ensureActive()
        val assistantId = project.assistant?.id ?: fallbackAssistantId
        var messageIds = emptyMap<Uuid, Uuid>()
        val (conversation, tree) = project.archive.newChat(assistantId, onMessageIds = { messageIds = it }) {
            it in project.restoredUrls
        }
        val requests = (project.requests ?: TavernProjectRequests()).prepareRestore(
            project.archive,
            conversation,
            messageIds
        )
        withContext(NonCancellable) {
            val assistant = project.assistant
            if (assistant != null) {
                addedAssistant = assistant.id
                settings.update { it.copy(assistants = it.assistants + assistant) }
            } else {
                require(settings.awaitLoaded().assistants.any { it.id == assistantId }) {
                    "The selected assistant no longer exists."
                }
            }
            repository.insertTavernArchive(conversation, tree, requests = requests)
            committed = true
        }
        return conversation.id
    } finally {
        if (!committed) {
            withContext(NonCancellable) {
                addedAssistant?.let { id ->
                    runCatching { settings.update { it.copy(assistants = it.assistants.filterNot { it.id == id }) } }
                }
                storedFiles.forEach { id -> runCatching { files.delete(id) } }
            }
        }
    }
}
