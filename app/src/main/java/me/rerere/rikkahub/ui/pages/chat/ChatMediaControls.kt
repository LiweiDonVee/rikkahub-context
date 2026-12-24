package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.Image02
import me.rerere.hugeicons.stroke.Video01
import me.rerere.mediagen.model.MediaKind
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.mediaModelCatalog
import me.rerere.rikkahub.data.model.withImageRoute
import me.rerere.rikkahub.service.ChatMediaGenerator
import me.rerere.rikkahub.ui.pages.mediacreation.MediaRequestButton
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import me.rerere.rikkahub.data.remote.RemoteFileStore
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.pages.mediacreation.MediaModelSheet
import me.rerere.rikkahub.ui.pages.mediacreation.ParamsButton
import me.rerere.rikkahub.ui.pages.mediacreation.ParamsSheet
import me.rerere.ui.components.Tooltip
import me.rerere.ui.toast.ToastType
import org.koin.compose.koinInject

@Composable
internal fun ChatMediaControls(vm: ChatVM, settings: Settings, modelId: Uuid?, hasAttachments: Boolean) {
    var showModels by remember(vm) { mutableStateOf(false) }
    val nav = LocalNavController.current
    if (modelId == null) {
        TextButton(
            onClick = { showModels = true },
            modifier = Modifier.testTag("chat_media_picker"),
            contentPadding = PaddingValues(horizontal = 6.dp),
        ) {
            Icon(HugeIcons.Image02, null, Modifier.size(18.dp))
            Text(stringResource(R.string.chat_media_picker), Modifier.padding(start = 4.dp))
        }
        if (!showModels) return
    }

    val catalog = remember(settings.providers, settings.mediaGenerationProviders) { settings.mediaModelCatalog() }
    val selection = catalog.find(modelId)
    if (modelId != null) {
        val model = selection?.model
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val name = model?.let { it.displayName.ifBlank { it.modelId } }
                ?: stringResource(R.string.media_creation_page_select_model)
            val details = listOfNotNull(name, model?.modelId, selection?.providerName).distinct().joinToString(" · ")
            Box(Modifier.weight(1f)) {
                Tooltip(tooltip = { Text(details) }) {
                    FilledTonalButton(
                        onClick = { showModels = true },
                        modifier = Modifier.fillMaxWidth().testTag("chat_media_picker"),
                        shapes = ButtonDefaults.shapes(),
                        contentPadding = PaddingValues(horizontal = 12.dp),
                    ) {
                        Icon(
                            if (model?.kind == MediaKind.VIDEO) HugeIcons.Video01 else HugeIcons.Image02,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = name,
                            modifier = Modifier.weight(1f).padding(horizontal = 6.dp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Icon(HugeIcons.ArrowDown01, null, Modifier.size(16.dp))
                    }
                }
            }
            val params by vm.mediaParams.collectAsStateWithLifecycle()
            if (selection != null) {
                val generator = koinInject<ChatMediaGenerator>()
                val resolved = remember(selection, params.routeOverride) { selection.withImageRoute(params.routeOverride) }
                MediaRequestButton(
                    selection = resolved,
                    params = params,
                    hasAssets = hasAttachments,
                    draft = { generator.prepare(vm.inputState.getContents(), resolved) },
                ) { imported ->
                    imported.prompt?.let(vm.inputState.textContent::setTextAndPlaceCursorAtEnd)
                    vm.setMediaParams(imported.params)
                }
            }
            if (selection != null && selection.capabilities.parameters.isNotEmpty()) {
                var showParams by remember(modelId) { mutableStateOf(false) }
                ParamsButton(
                    selection, params,
                    onClick = { showParams = true },
                    modifier = Modifier.testTag("chat_media_params"),
                )
                if (showParams) {
                    ParamsSheet(
                        selection, params,
                        onSave = {
                            vm.setMediaParams(it)
                            showParams = false
                        },
                        onDismiss = { showParams = false },
                    )
                }
            }
        }
        if (selection == null) {
            Text(stringResource(R.string.media_model_unavailable), color = MaterialTheme.colorScheme.error)
        } else if (selection.capabilities.requiresRemoteInputs && hasAttachments) {
            val configured = koinInject<RemoteFileStore>().isConfigured
            Text(
                text = stringResource(
                    if (configured) R.string.chat_media_upload else R.string.media_creation_page_upload_not_configured_hint,
                ),
                style = MaterialTheme.typography.labelSmall,
                color = if (configured) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                modifier = Modifier
                    .clickable { nav.navigate(Screen.SettingMedia) }
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
    }

    if (showModels) {
        val scope = rememberCoroutineScope()
        val toaster = LocalToaster.current
        val failure = stringResource(R.string.media_model_save_failed)
        var selecting by remember { mutableStateOf(false) }
        MediaModelSheet(
            groups = catalog.groups,
            selectedModelId = modelId,
            onSelect = {
                vm.setMediaModel(it.id)
                showModels = false
            },
            loadModels = vm::discoverMediaModels,
            onSelectRemote = { group, model ->
                if (!selecting) scope.launch {
                    selecting = true
                    try {
                        vm.selectRemoteMediaModel(group, model)
                        showModels = false
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        toaster.show(failure, type = ToastType.Error)
                    } finally {
                        selecting = false
                    }
                }
            },
            onManageProviders = {
                showModels = false
                nav.navigate(Screen.SettingProvider)
            },
            onManageMedia = {
                showModels = false
                nav.navigate(Screen.SettingMedia)
            },
            onDismiss = { showModels = false },
        )
    }
}
