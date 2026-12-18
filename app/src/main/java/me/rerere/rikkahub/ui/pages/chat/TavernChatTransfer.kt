package me.rerere.rikkahub.ui.pages.chat

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.net.toFile
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.tavern.TavernAuthorNote
import me.rerere.rikkahub.data.tavern.TavernChatArchive
import me.rerere.rikkahub.data.tavern.TavernChatJsonl
import me.rerere.rikkahub.data.tavern.tavernAuthorNote
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.utils.navigateToChatPage
import me.rerere.ui.toast.ToastType
import kotlin.coroutines.cancellation.CancellationException
import kotlin.uuid.Uuid

@Composable
internal fun TavernChatTransfer(
    visible: Boolean,
    assistant: Assistant,
    conversation: Conversation,
    canExport: Boolean,
    repository: ConversationRepository,
    navigator: Navigator,
    onDismiss: () -> Unit,
    onSaveNote: suspend (TavernAuthorNote) -> Unit,
) {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    var transferring by remember { mutableStateOf(false) }
    var editingNote by rememberSaveable(conversation.id) { mutableStateOf(false) }

    fun transfer(block: suspend () -> Uuid?) {
        if (transferring) return
        transferring = true
        scope.launch {
            try {
                val destination = withContext(Dispatchers.IO) { block() }
                toaster.show(context.getString(R.string.chat_tavern_transfer_success), type = ToastType.Success)
                if (destination != null) navigateToChatPage(navigator, chatId = destination)
            } catch (e: CancellationException) {
                throw e
            } catch (_: SerializationException) {
                toaster.show(context.getString(R.string.chat_tavern_transfer_invalid), type = ToastType.Error)
            } catch (e: IllegalArgumentException) {
                toaster.show(e.message ?: context.getString(R.string.chat_tavern_transfer_invalid), type = ToastType.Error)
            } catch (_: Exception) {
                toaster.show(context.getString(R.string.chat_tavern_transfer_failed), type = ToastType.Error)
            } finally {
                transferring = false
            }
        }
    }

    val importJsonl = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        transfer {
            val title = context.tavernChatFileName(uri)?.substringBeforeLast('.')?.takeIf { it.isNotBlank() }
                ?: context.getString(R.string.chat_tavern_imported_title)
            val imported = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use {
                TavernChatJsonl.read(it, assistant.id, title)
            } ?: error("Could not open the selected file.")
            repository.insertConversation(imported)
            imported.id
        }
    }
    val importArchive = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        transfer {
            val archive = context.contentResolver.openInputStream(uri)?.use { TavernChatArchive.read(it) }
                ?: error("Could not open the selected file.")
            val uploadRoot = context.filesDir.resolve(FileFolders.UPLOAD).canonicalFile
            val (imported, tree) = archive.newChat(assistant.id) { url ->
                runCatching {
                    val file = url.toUri().toFile().canonicalFile
                    file.parentFile == uploadRoot && file.isFile
                }.getOrDefault(false)
            }
            repository.insertTavernArchive(imported, tree)
            imported.id
        }
    }
    val exportJsonl = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/x-ndjson")) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        transfer {
            context.contentResolver.openOutputStream(uri, "wt")?.bufferedWriter()?.use {
                TavernChatJsonl.write(conversation, assistant.name, it)
            } ?: error("Could not write the selected file.")
            null
        }
    }
    val exportArchive = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        transfer {
            val archive = repository.readTavernArchive(conversation.id)
            context.contentResolver.openOutputStream(uri, "wt")?.use(archive::write)
                ?: error("Could not write the selected file.")
            null
        }
    }

    val project = rememberTavernProjectTransfer(assistant, conversation.id, repository, ::transfer)
    if (editingNote) {
        TavernAuthorNoteDialog(
            current = conversation.tavernAuthorNote(),
            onDismiss = { editingNote = false },
            onSave = { note ->
                transfer {
                    onSaveNote(note)
                    withContext(Dispatchers.Main) { editingNote = false }
                    null
                }
            },
        )
    }

    if (visible) {
        val defaultTitle = stringResource(R.string.chat_tavern_imported_title)
        val filePrefix = conversation.title.replace(Regex("""[\\/:*?"<>|]"""), "_").ifBlank { defaultTitle }
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.chat_tavern_transfer_title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(stringResource(R.string.chat_tavern_transfer_explanation))
                    TextButton(
                        onClick = {
                            onDismiss()
                            importJsonl.launch(arrayOf("*/*"))
                        },
                        enabled = !transferring,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.chat_tavern_import_jsonl)) }
                    TextButton(
                        onClick = {
                            onDismiss()
                            exportJsonl.launch("$filePrefix.jsonl")
                        },
                        enabled = canExport && !transferring,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.chat_tavern_export_jsonl)) }
                    TextButton(
                        onClick = {
                            onDismiss()
                            importArchive.launch(arrayOf("application/json", "application/octet-stream"))
                        },
                        enabled = !transferring,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.chat_tavern_import_archive)) }
                    TextButton(
                        onClick = {
                            onDismiss()
                            exportArchive.launch("$filePrefix.rikka-branches.json")
                        },
                        enabled = canExport && !transferring,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.chat_tavern_export_archive)) }
                    TextButton(
                        onClick = {
                            onDismiss()
                            project.importProject()
                        },
                        enabled = !transferring,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.chat_tavern_import_project)) }
                    TextButton(
                        onClick = {
                            onDismiss()
                            project.exportProject("$filePrefix.rikka-tavern.zip")
                        },
                        enabled = canExport && !transferring,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.chat_tavern_export_project)) }
                    if (assistant.tavernProfile != null || conversation.tavernHeader != null) {
                        TextButton(
                            onClick = {
                                onDismiss()
                                editingNote = true
                            },
                            enabled = !transferring,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(stringResource(R.string.chat_tavern_author_note)) }
                    }
                }
            },
            confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.chat_page_cancel)) } },
        )
    }
}

private fun Context.tavernChatFileName(uri: Uri): String? =
    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (column >= 0 && cursor.moveToFirst()) cursor.getString(column) else null
    }
