package me.rerere.rikkahub.ui.pages.assistant.detail

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.tavern.TavernProfileCodec
import me.rerere.rikkahub.data.tavern.rasterMimeType
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.utils.ImageUtils
import me.rerere.ui.toast.ToastType
import org.koin.compose.koinInject
import java.io.ByteArrayOutputStream

internal enum class RoleplayImportKind { Persona, Preset, WorldBook }
internal enum class RoleplayCardFile { Json, Png, Charx }

internal sealed interface RoleplayImportResult {
    data class Personas(val documents: List<JsonObject>) : RoleplayImportResult
    data class Preset(val document: JsonObject) : RoleplayImportResult
    data class WorldBook(val document: JsonObject) : RoleplayImportResult
}

internal class RoleplayFileActions(
    val importDocument: (RoleplayImportKind, Assistant) -> Unit,
    val exportCard: (RoleplayCardFile, String, Assistant) -> Unit,
    val exportJson: (String, JsonObject) -> Unit,
    val exportPreset: (String, JsonObject) -> Unit,
)

private data class RoleplayImportRequest(val kind: RoleplayImportKind, val assistant: Assistant)

@Composable
internal fun rememberRoleplayFiles(
    assistant: Assistant,
    onImport: (Assistant, RoleplayImportResult) -> Unit,
): RoleplayFileActions {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val filesManager = koinInject<FilesManager>()
    val scope = rememberCoroutineScope()
    val importError = stringResource(R.string.assistant_roleplay_import_error)
    val exportError = stringResource(R.string.assistant_roleplay_export_error)
    val exportSuccess = stringResource(R.string.assistant_roleplay_export_success)
    var pendingImport by remember(assistant.id) { mutableStateOf<RoleplayImportRequest?>(null) }
    var pendingExport by remember(assistant.id) { mutableStateOf<(() -> ByteArray)?>(null) }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val request = pendingImport
        pendingImport = null
        if (uri != null && request != null) {
            scope.launch {
                try {
                    val imported = withContext(Dispatchers.IO) {
                        val sourceName = filesManager.getFileNameFromUri(uri)?.substringBeforeLast('.').orEmpty()
                        val input = context.contentResolver.openInputStream(uri) ?: error("Missing document")
                        input.use {
                            when (request.kind) {
                                RoleplayImportKind.Persona -> RoleplayImportResult.Personas(
                                    TavernProfileCodec.importPersonas(it)
                                )
                                RoleplayImportKind.Preset -> {
                                    val name = sourceName.takeIf(String::isNotBlank)
                                    val raw = TavernProfileCodec.parsePreset(TavernProfileCodec.readJsonText(it))
                                    val named = if (name != null && roleplayPresetTitle(raw).isBlank()) {
                                        JsonObject(raw + ("name" to JsonPrimitive(name)))
                                    } else {
                                        raw
                                    }
                                    RoleplayImportResult.Preset(named)
                                }
                                RoleplayImportKind.WorldBook -> {
                                    val raw = TavernProfileCodec.parseWorldBook(TavernProfileCodec.readJsonText(it))
                                    val named = if (sourceName.isNotBlank() && roleplayBookTitle(raw).isBlank()) {
                                        renameRoleplayBook(raw, sourceName)
                                    } else {
                                        raw
                                    }
                                    RoleplayImportResult.WorldBook(named)
                                }
                            }
                        }
                    }
                    onImport(request.assistant, imported)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    toaster.show(importError, type = ToastType.Error)
                }
            }
        }
    }

    fun writeDocument(uri: Uri?) {
        val getBytes = pendingExport
        pendingExport = null
        if (uri == null || getBytes == null) return
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val bytes = getBytes()
                    val output = context.contentResolver.openOutputStream(uri, "wt") ?: error("Missing destination")
                    output.use { it.write(bytes) }
                }
                toaster.show(exportSuccess, type = ToastType.Success)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                toaster.show(exportError, type = ToastType.Error)
            }
        }
    }

    val jsonLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json"), ::writeDocument)
    val pngLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/png"), ::writeDocument)
    val charxLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/x-charx"),
            ::writeDocument
        )

    return RoleplayFileActions(
        importDocument = { kind, target ->
            pendingImport = RoleplayImportRequest(kind, target)
            val documentTypes = arrayOf("application/json", "text/*", "application/octet-stream")
            val mimeTypes = if (kind == RoleplayImportKind.Persona) documentTypes + "image/png" else documentTypes
            importLauncher.launch(mimeTypes)
        },
        exportCard = { format, name, target ->
            val profile = target.roleplayCardForExport()
            when (format) {
                RoleplayCardFile.Json -> {
                    pendingExport = { TavernProfileCodec.exportJson(profile).encodeToByteArray() }
                    jsonLauncher.launch(roleplayFileName(name, "json"))
                }
                RoleplayCardFile.Png -> {
                    pendingExport = {
                        val avatar = (target.avatar as? Avatar.Image)?.url
                        val nativeAvatar = avatar?.takeIf {
                            it != profile.cardImageUri
                        }?.let {
                            context.encodeRoleplayAvatar(
                                it
                            )
                        }
                        val portrait = nativeAvatar ?: profile.cardImageUri?.let { location ->
                            val original = context.readLocalDocument(location)
                            if (original != null && rasterMimeType(original) == "image/png") {
                                original
                            } else {
                                context.encodeRoleplayAvatar(location)
                            }
                        }
                        TavernProfileCodec.exportPng(profile, portrait)
                    }
                    pngLauncher.launch(roleplayFileName(name, "png"))
                }
                RoleplayCardFile.Charx -> {
                    pendingExport = {
                        val archive = profile.charxSourceUri?.let { context.readLocalDocument(it) }
                        val avatar = (target.avatar as? Avatar.Image)?.url
                        val portrait = if (archive != null) {
                            null
                        } else {
                            avatar?.takeIf { it != profile.cardImageUri }?.let { context.encodeRoleplayAvatar(it) }
                                ?: profile.cardImageUri?.let { context.readLocalDocument(it) }
                        }
                        TavernProfileCodec.exportCharx(profile, archive, portrait)
                    }
                    charxLauncher.launch(roleplayFileName(name, "charx"))
                }
            }
        },
        exportJson = { name, document ->
            pendingExport = { TavernProfileCodec.writeJson(document).encodeToByteArray() }
            jsonLauncher.launch(roleplayFileName(name, "json"))
        },
        exportPreset = { name, document ->
            pendingExport = { TavernProfileCodec.exportPreset(document).encodeToByteArray() }
            jsonLauncher.launch(roleplayFileName(name, "json"))
        },
    )
}

private fun roleplayFileName(name: String, extension: String): String {
    val safe = name.map { if (it.isISOControl() || it in "/\\:*?\"<>|") '_' else it }
        .joinToString("").take(70).trim(' ', '.').ifBlank { "Tavern" }
    return "$safe.$extension"
}

private fun String.localRoleplayUri(): Uri? = toUri().takeIf { it.scheme == "content" || it.scheme == "file" }

private fun Context.readLocalDocument(location: String): ByteArray? =
    location.localRoleplayUri()?.let { contentResolver.openInputStream(it)?.use(TavernProfileCodec::readCarrierBytes) }

private fun Context.encodeRoleplayAvatar(location: String): ByteArray? {
    val uri = location.localRoleplayUri() ?: return null
    val bitmap = ImageUtils.loadOptimizedBitmap(this, uri) ?: return null
    return try {
        ByteArrayOutputStream().use { stream ->
            if (bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)) stream.toByteArray() else null
        }
    } finally {
        bitmap.recycle()
    }
}
