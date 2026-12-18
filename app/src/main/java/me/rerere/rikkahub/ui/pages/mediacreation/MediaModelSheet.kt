package me.rerere.rikkahub.ui.pages.mediacreation

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.uuid.Uuid
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.Model
import me.rerere.ai.registry.imageGenerationRoute
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Image02
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Tick02
import me.rerere.hugeicons.stroke.Video01
import me.rerere.mediagen.model.MediaGenerationModel
import me.rerere.mediagen.model.MediaKind
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.MediaModelGroup
import me.rerere.rikkahub.ui.components.ui.AutoAIIcon
import me.rerere.rikkahub.ui.components.ui.cardGroupItemShape
import me.rerere.rikkahub.ui.pages.setting.components.label

@Composable
internal fun MediaModelSheet(
    groups: List<MediaModelGroup>,
    selectedModelId: Uuid?,
    onSelect: (MediaGenerationModel) -> Unit,
    loadModels: suspend (MediaModelGroup) -> List<Model>,
    onSelectRemote: (MediaModelGroup, Model) -> Unit,
    onManageProviders: () -> Unit,
    onManageMedia: () -> Unit,
    onDismiss: () -> Unit,
) {
    var sourceKey by remember { mutableStateOf<Pair<Boolean, Uuid>?>(null) }
    var query by remember { mutableStateOf("") }
    var providerKey by remember { mutableStateOf<Pair<Boolean, Uuid>?>(null) }
    val provider = groups.singleOrNull { (it.unified to it.id) == providerKey }
    val listState = rememberLazyListState()
    LaunchedEffect(query, providerKey) { listState.scrollToItem(0) }
    val source = groups.firstOrNull { it.canDiscover && (it.unified to it.id) == sourceKey }
    val keywords = remember(query) { query.split(Regex("""[\s　]+""")).filter(String::isNotBlank) }
    val duplicateAliases = remember(groups) {
        groups.flatMap { group ->
            group.models.groupBy { Triple(it.modelId, it.displayName.ifBlank { it.modelId }, it.kind) }
                .values.filter { it.size > 1 }.flatten()
        }.mapTo(mutableSetOf()) { it.id }
    }
    val duplicates = remember(groups) { groups.groupingBy { it.name }.eachCount() }
    fun providerLabel(group: MediaModelGroup): String =
        if (duplicates.getValue(group.name) > 1) "${group.id.toString().take(6)} · ${group.name}" else group.name

    ComposerSheet(onDismiss = onDismiss) {
        val focus = LocalFocusManager.current
        if (source != null) {
            RemoteModels(
                source, providerLabel(source), duplicateAliases, selectedModelId, loadModels, onSelect, onSelectRemote,
                initialQuery = keywords.filterNot { source.name.contains(it, true) }.joinToString(" "),
            ) {
                focus.clearFocus()
                sourceKey = null
            }
            return@ComposerSheet
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.media_creation_page_select_model),
                style = MaterialTheme.typography.titleMediumEmphasized,
                modifier = Modifier.weight(1f),
            )
            if (groups.size > 1) {
                var expanded by remember { mutableStateOf(false) }
                val all = stringResource(R.string.media_picker_all_providers)
                Box(Modifier.weight(1.3f, fill = false)) {
                    FilterChip(
                        selected = provider != null,
                        onClick = {
                            focus.clearFocus()
                            expanded = true
                        },
                        label = { Text(provider?.let(::providerLabel) ?: all, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        trailingIcon = { Icon(HugeIcons.ArrowDown01, null, Modifier.size(16.dp)) },
                        modifier = Modifier.testTag("media-provider-filter"),
                    )
                    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                        DropdownMenuItem(
                            text = { Text(all) },
                            onClick = {
                                providerKey = null
                                expanded = false
                            },
                        )
                        groups.forEach { group ->
                            DropdownMenuItem(
                                leadingIcon = { AutoAIIcon(group.name, modifier = Modifier.size(20.dp)) },
                                text = { Text(providerLabel(group)) },
                                trailingIcon = { Text(group.models.size.toString()) },
                                onClick = {
                                    providerKey = group.unified to group.id
                                    expanded = false
                                    query = ""
                                },
                            )
                        }
                    }
                }
            }
        }
        ModelSearch(query, R.string.media_model_picker_search) { query = it }
        val scoped = if (provider != null) listOf(provider) else groups
        val matches = remember(scoped, keywords, selectedModelId) {
            scoped.mapNotNull { group ->
                val models = group.models.filter { model ->
                    keywords.all {
                        group.name.contains(it, true) || model.modelId.contains(it, true) ||
                            model.displayName.contains(it, true)
                    }
                }
                if (models.isNotEmpty() || (group.canDiscover && keywords.all { group.name.contains(it, true) })) {
                    group to models.sortedByDescending { it.id == selectedModelId }
                } else null
            }.sortedBy { (_, models) ->
                when {
                    models.any { it.id == selectedModelId } -> 0
                    models.isEmpty() -> 2
                    else -> 1
                }
            }
        }
        // A local miss offers a per-provider lookup. Only a tap on Fetch starts a request.
        val visible = matches.ifEmpty {
            scoped.filter { it.canDiscover }
                .sortedByDescending { group -> keywords.count { group.name.contains(it, true) } }
                .map { it to emptyList<MediaGenerationModel>() }
        }
        val mixed = groups.any { it.unified } && groups.any { !it.unified }
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f, fill = false).heightIn(max = 420.dp).testTag("media-model-list"),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            if (matches.isEmpty() || (query.isBlank() && visible.none { it.second.isNotEmpty() })) {
                item {
                    PickerHint(
                        when {
                            query.isBlank() -> R.string.media_model_picker_empty
                            visible.isNotEmpty() -> R.string.media_picker_search_catalog
                            else -> R.string.media_model_picker_no_match
                        },
                    )
                }
            }
            visible.forEach { (group, models) ->
                stickyHeader(key = "group-${group.unified}-${group.id}") {
                    Row(
                        modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerLow)
                            .heightIn(min = 44.dp).padding(start = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AutoAIIcon(group.name, modifier = Modifier.size(22.dp))
                        Text(
                            providerLabel(group),
                            style = MaterialTheme.typography.titleSmallEmphasized,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (mixed) {
                            Text(
                                stringResource(if (group.unified) R.string.media_model_shared else R.string.media_model_standalone),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (group.canDiscover) {
                            FilledTonalButton(
                                onClick = {
                                    focus.clearFocus()
                                    sourceKey = group.unified to group.id
                                },
                                modifier = Modifier.testTag("media-fetch-${group.id}"),
                            ) { Text(stringResource(R.string.media_model_picker_fetch)) }
                        }
                    }
                }
                itemsIndexed(models, key = { _, model -> "${group.id}-${model.id}" }) { index, model ->
                    PickerModelRow(
                        index, models.size, model.aliasLabel(duplicateAliases), model.modelId, model.kind,
                        model.id == selectedModelId, model.kind.label, "media-saved-${model.id}",
                    ) { onSelect(model) }
                }
            }
        }
        if (!WindowInsets.isImeVisible) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                TextButton(onClick = onManageProviders, modifier = Modifier.testTag("media-manage-providers")) {
                    Text(stringResource(R.string.media_model_picker_providers))
                }
                TextButton(onClick = onManageMedia, modifier = Modifier.testTag("media-manage-media")) {
                    Text(stringResource(R.string.media_model_picker_media))
                }
            }
        }
    }
}

private fun MediaGenerationModel.aliasLabel(duplicates: Set<Uuid>): String =
    if (id in duplicates) "${id.toString().take(6)} · ${displayName.ifBlank { modelId }}" else displayName

private class Catalog(val models: List<Model>) {
    val images = models.filter { it.imageGenerationRoute() != null }.mapTo(mutableSetOf()) { it.modelId }
}

@Composable
private fun ColumnScope.RemoteModels(
    source: MediaModelGroup,
    sourceLabel: String,
    duplicateAliases: Set<Uuid>,
    selectedModelId: Uuid?,
    loadModels: suspend (MediaModelGroup) -> List<Model>,
    onSelect: (MediaGenerationModel) -> Unit,
    onSelectRemote: (MediaModelGroup, Model) -> Unit,
    initialQuery: String,
    onBack: () -> Unit,
) {
    var query by remember { mutableStateOf(initialQuery) }
    var showAll by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    var catalog by remember(attempt) { mutableStateOf<Catalog?>(null) }
    var failure by remember(attempt) { mutableStateOf<String?>(null) }
    val saved = remember(source.models) { source.models.filter { it.kind == MediaKind.IMAGE }.groupBy { it.modelId } }
    LaunchedEffect(source.id, attempt) {
        try {
            catalog = withContext(Dispatchers.IO) {
                Catalog(loadModels(source).filter { it.modelId.isNotBlank() }.distinctBy { it.modelId })
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            failure = Regex("""HTTP \d{3}""").find(e.message.orEmpty())?.value.orEmpty()
        }
    }
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack, modifier = Modifier.testTag("media-back")) {
            Icon(HugeIcons.ArrowLeft01, stringResource(R.string.back))
        }
        Text(
            sourceLabel,
            style = MaterialTheme.typography.titleMediumEmphasized,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        FilterChip(
            selected = showAll,
            onClick = { showAll = !showAll },
            label = { Text(stringResource(R.string.media_model_picker_all)) },
            modifier = Modifier.testTag("media-show-all"),
            leadingIcon = if (showAll) {
                { Icon(HugeIcons.Tick02, null, Modifier.size(16.dp)) }
            } else null,
        )
        IconButton(onClick = { attempt++ }, enabled = catalog != null, modifier = Modifier.testTag("media-refresh")) {
            Icon(HugeIcons.Refresh01, stringResource(R.string.media_model_picker_refresh))
        }
    }
    ModelSearch(query, R.string.media_model_picker_remote_search) { query = it }
    val models = catalog?.models.orEmpty()
    val images = catalog?.images.orEmpty()
    val recognized = remember(catalog, saved) {
        models.filter { it.modelId in saved || it.modelId in images }
    }
    // Multiple local aliases for the same remote ID can have different headers or accounts.
    val rows = remember(recognized, models, saved, showAll, selectedModelId) {
        (if (showAll) models else recognized).flatMap { model ->
            saved[model.modelId]?.map { alias -> model to alias } ?: listOf(model to null)
        }.sortedByDescending { (_, alias) -> alias != null && alias.id == selectedModelId }
    }
    val visible = remember(rows, query) {
        val keywords = query.split(Regex("""[\s　]+""")).filter(String::isNotBlank)
        rows.filter { (model, alias) ->
            keywords.all {
                model.modelId.contains(it, ignoreCase = true) || model.displayName.contains(it, ignoreCase = true) ||
                    alias?.displayName?.contains(it, ignoreCase = true) == true
            }
        }
    }
    val listState = rememberLazyListState()
    LaunchedEffect(query, showAll, attempt) { listState.scrollToItem(0) }
    LazyColumn(
        state = listState,
        modifier = Modifier.weight(1f, fill = false).heightIn(max = 420.dp).testTag("media-model-list"),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        item {
            when {
                failure != null -> {
                    PickerHint(R.string.media_model_picker_failure)
                    failure?.takeIf { it.isNotBlank() }?.let {
                        Text(it, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(horizontal = 8.dp))
                    }
                    TextButton(onClick = { attempt++ }, modifier = Modifier.testTag("media-retry")) {
                        Text(stringResource(R.string.media_creation_page_retry))
                    }
                }
                catalog == null -> Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    PickerHint(R.string.media_model_picker_loading)
                }
                models.isEmpty() -> PickerHint(R.string.media_model_picker_no_models)
                !showAll && recognized.isEmpty() -> PickerHint(R.string.media_model_picker_no_images)
                visible.isEmpty() && !showAll && models.size > recognized.size ->
                    PickerHint(R.string.media_picker_search_all)
                visible.isEmpty() -> PickerHint(R.string.media_model_picker_no_match)
                else -> PickerHint(R.string.media_model_picker_add_hint, source.name)
            }
        }
        itemsIndexed(visible, key = { _, (model, alias) ->
            alias?.let { "saved-${it.id}" } ?: "remote-${model.modelId}"
        }) { index, (model, existing) ->
            val action = when {
                existing != null -> R.string.media_model_picker_saved
                model.modelId !in images -> R.string.media_model_picker_alias
                else -> R.string.media_model_picker_add
            }
            PickerModelRow(
                index, visible.size, existing?.aliasLabel(duplicateAliases)?.ifBlank { null } ?: model.displayName, model.modelId, MediaKind.IMAGE,
                existing != null && existing.id == selectedModelId, stringResource(action), "media-remote-${existing?.id ?: model.modelId}",
            ) {
                if (existing != null) onSelect(existing) else onSelectRemote(source, model)
            }
        }
    }
}

@Composable
private fun ModelSearch(query: String, hint: Int, onQuery: (String) -> Unit) {
    val focus = LocalFocusManager.current
    OutlinedTextField(
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
        value = query,
        onValueChange = onQuery,
        modifier = Modifier.fillMaxWidth().testTag("media-model-search"),
        singleLine = true,
        shape = CircleShape,
        placeholder = { Text(stringResource(hint), maxLines = 1, overflow = TextOverflow.Ellipsis) },
        leadingIcon = { Icon(HugeIcons.Search01, null, Modifier.size(20.dp)) },
        trailingIcon = {
            if (query.isNotEmpty()) {
                IconButton(onClick = { onQuery("") }) {
                    Icon(HugeIcons.Cancel01, stringResource(R.string.chat_branch_tree_clear_search))
                }
            }
        },
    )
}

@Composable
private fun PickerHint(message: Int, vararg args: Any) {
    Text(
        stringResource(message, *args),
        modifier = Modifier.padding(8.dp),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun PickerModelRow(
    index: Int,
    count: Int,
    displayName: String,
    modelId: String,
    kind: MediaKind,
    selected: Boolean,
    action: String,
    tag: String,
    onClick: () -> Unit,
) {
    Surface(
        selected = selected,
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().testTag(tag),
        shape = cardGroupItemShape(index, count),
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Row(
            modifier = Modifier.heightIn(min = 54.dp).padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(if (kind == MediaKind.VIDEO) HugeIcons.Video01 else HugeIcons.Image02, null, Modifier.size(20.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    displayName.ifBlank { modelId },
                    style = MaterialTheme.typography.titleSmallEmphasized,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (displayName.isNotBlank() && displayName != modelId) {
                    Text(
                        modelId,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Text(
                action,
                modifier = Modifier.widthIn(max = 94.dp),
                style = MaterialTheme.typography.labelMedium,
                color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.primary,
            )
            if (selected) Icon(HugeIcons.Tick02, stringResource(R.string.media_picker_current), Modifier.size(18.dp))
        }
    }
}
