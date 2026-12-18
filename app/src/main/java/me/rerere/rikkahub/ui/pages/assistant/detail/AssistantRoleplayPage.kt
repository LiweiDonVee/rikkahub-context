package me.rerere.rikkahub.ui.pages.assistant.detail

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Book01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.FileExport
import me.rerere.hugeicons.stroke.FileImport
import me.rerere.hugeicons.stroke.Message02
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.hugeicons.stroke.UserCircle
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.TavernProfile
import me.rerere.rikkahub.data.tavern.TavernProfileCodec
import me.rerere.rikkahub.data.tavern.tavernObject
import me.rerere.rikkahub.data.tavern.tavernString
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.CardGroupIcon
import me.rerere.rikkahub.ui.components.ui.ItemAction
import me.rerere.rikkahub.ui.components.ui.ItemActionMenu
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.plus
import me.rerere.ui.toast.ToastType
import org.koin.androidx.compose.koinViewModel
import org.koin.core.parameter.parametersOf

internal class StaleRoleplayProfile : IllegalStateException()

@Composable
fun AssistantRoleplayPage(id: String) {
    val vm: AssistantDetailVM = koinViewModel(parameters = { parametersOf(id) })
    val settings by vm.settings.collectAsStateWithLifecycle()
    val assistant = settings.assistants.firstOrNull { it.id.toString() == id }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text(stringResource(R.string.assistant_roleplay_title)) },
                navigationIcon = { BackButton() },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        if (settings.init) {
            LinearProgressIndicator(modifier = Modifier.padding(innerPadding).fillMaxWidth())
        } else if (assistant != null) {
            AssistantRoleplayContent(assistant, innerPadding, vm::saveTavernProfile)
        }
    }
}

private sealed interface RoleplayPanel {
    data object Character : RoleplayPanel
    data object Openings : RoleplayPanel
    data class Persona(val document: JsonObject?) : RoleplayPanel
    data class PersonaPicker(val documents: List<JsonObject>) : RoleplayPanel
    data class Preset(val document: JsonObject?) : RoleplayPanel
    data class WorldBook(val document: JsonObject, val index: Int? = null, val embedded: Boolean = false) : RoleplayPanel
}

private data class RoleplayEdit(val baseline: Assistant, val panel: RoleplayPanel)
private data class RoleplayRemoval(val baseline: Assistant, val label: String, val updated: TavernProfile)

@Composable
private fun AssistantRoleplayContent(
    assistant: Assistant,
    innerPadding: PaddingValues,
    onSave: suspend (Assistant, TavernProfile, String) -> Unit,
) {
    var editing by remember(assistant.id) { mutableStateOf<RoleplayEdit?>(null) }
    var removal by remember(assistant.id) { mutableStateOf<RoleplayRemoval?>(null) }
    val profile = assistant.tavernProfile
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val saveError = stringResource(R.string.assistant_roleplay_save_error)
    val staleError = stringResource(R.string.assistant_roleplay_changed_error)
    val defaultName = stringResource(R.string.assistant_page_default_assistant)
    val name = assistant.name.ifBlank { defaultName }

    fun edit(panel: RoleplayPanel) {
        editing = RoleplayEdit(assistant, panel)
    }

    fun saveDirect(baseline: Assistant, updated: TavernProfile) {
        scope.launch {
            try {
                onSave(baseline, updated, baseline.name)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                toaster.show(if (error is StaleRoleplayProfile) staleError else saveError, type = ToastType.Error)
            }
        }
    }

    val files = rememberRoleplayFiles(assistant) { baseline, result ->
        val panel = when (result) {
            is RoleplayImportResult.Personas -> {
                result.documents.singleOrNull()?.let { RoleplayPanel.Persona(it) }
                    ?: RoleplayPanel.PersonaPicker(result.documents)
            }
            is RoleplayImportResult.Preset -> RoleplayPanel.Preset(result.document)
            is RoleplayImportResult.WorldBook -> RoleplayPanel.WorldBook(result.document)
        }
        editing = RoleplayEdit(baseline, panel)
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = innerPadding + PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (profile == null) {
            item {
                CardGroup {
                    item(
                        onClick = { saveDirect(assistant, TavernProfileCodec.newCard(name)) },
                        leadingContent = { CardGroupIcon(HugeIcons.Sparkles) },
                        headlineContent = { Text(stringResource(R.string.assistant_roleplay_create_card)) },
                        supportingContent = { Text(stringResource(R.string.assistant_roleplay_create_card_desc)) },
                    )
                }
            }
        } else {
            item {
                val card = TavernProfileCodec.cardData(profile)
                val openings = TavernProfileCodec.greetings(profile)
                val openingCount = openings.size
                CardGroup(title = { Text(stringResource(R.string.assistant_roleplay_card)) }) {
                    item(
                        onClick = { edit(RoleplayPanel.Character) },
                        leadingContent = { CardGroupIcon(HugeIcons.Sparkles) },
                        headlineContent = { RoleplayPreview(assistant.name.ifBlank { card.tavernString("name").orEmpty().ifBlank { defaultName } }) },
                        supportingContent = {
                            RoleplayPreview(
                                card.tavernString("description").orEmpty().ifBlank {
                                    stringResource(R.string.assistant_roleplay_card_desc)
                                },
                                maxLines = 2,
                            )
                        },
                        trailingContent = {
                            ItemActionMenu(
                                actions = listOf(
                                    ItemAction(stringResource(R.string.assistant_roleplay_export_card_json), HugeIcons.FileExport) {
                                        files.exportCard(RoleplayCardFile.Json, name, assistant)
                                    },
                                    ItemAction(stringResource(R.string.assistant_roleplay_export_card_png), HugeIcons.FileExport) {
                                        files.exportCard(RoleplayCardFile.Png, name, assistant)
                                    },
                                    ItemAction(stringResource(R.string.assistant_roleplay_export_card_charx), HugeIcons.FileExport) {
                                        files.exportCard(RoleplayCardFile.Charx, name, assistant)
                                    },
                                ),
                                contentDescription = stringResource(R.string.assistant_roleplay_card_options),
                            )
                        },
                    )
                    item(
                        onClick = { edit(RoleplayPanel.Openings) },
                        leadingContent = { CardGroupIcon(HugeIcons.Message02) },
                        headlineContent = { Text(stringResource(R.string.assistant_roleplay_openings)) },
                        supportingContent = {
                            if (openingCount > 0) {
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(pluralStringResource(R.plurals.assistant_roleplay_opening_count, openingCount, openingCount))
                                    RoleplayPreview(openings.first(), maxLines = 2)
                                }
                            } else {
                                Text(stringResource(R.string.assistant_roleplay_openings_desc))
                            }
                        },
                    )
                }
            }

            item {
                val persona = profile.persona
                val preset = profile.preset
                val personaTitle = stringResource(R.string.assistant_roleplay_persona)
                val presetTitle = stringResource(R.string.assistant_roleplay_preset)
                CardGroup(title = { Text(stringResource(R.string.assistant_roleplay_chat_setup)) }) {
                    item(
                        onClick = { edit(RoleplayPanel.Persona(persona)) },
                        leadingContent = { CardGroupIcon(HugeIcons.UserCircle) },
                        headlineContent = { Text(personaTitle) },
                        supportingContent = {
                            RoleplayPreview(
                                persona?.tavernString("name").orEmpty().ifBlank {
                                    stringResource(R.string.assistant_roleplay_persona_desc)
                                }
                            )
                        },
                        trailingContent = {
                            ItemActionMenu(
                                actions = buildList {
                                    add(ItemAction(stringResource(R.string.assistant_roleplay_import_persona), HugeIcons.FileImport) {
                                        files.importDocument(RoleplayImportKind.Persona, assistant)
                                    })
                                    if (persona != null) {
                                        add(ItemAction(stringResource(R.string.assistant_roleplay_export_persona), HugeIcons.FileExport) {
                                            val name = persona.tavernString("name").orEmpty().ifBlank { personaTitle }
                                            files.exportJson(name, roleplayPersonaBackup(persona, "rikka-${assistant.id}.png", name))
                                        })
                                        add(ItemAction(stringResource(R.string.assistant_roleplay_remove), HugeIcons.Delete01, destructive = true) {
                                            removal = RoleplayRemoval(assistant, personaTitle, profile.copy(persona = null))
                                        })
                                    }
                                },
                                contentDescription = stringResource(R.string.assistant_roleplay_persona_options),
                            )
                        },
                    )
                    item(
                        onClick = { edit(RoleplayPanel.Preset(preset)) },
                        leadingContent = { CardGroupIcon(HugeIcons.Settings03) },
                        headlineContent = { Text(presetTitle) },
                        supportingContent = {
                            RoleplayPreview(
                                preset?.let(::roleplayPresetTitle).orEmpty().ifBlank {
                                    stringResource(
                                        if (preset == null) R.string.assistant_roleplay_preset_desc
                                        else R.string.assistant_roleplay_unnamed_preset
                                    )
                                }
                            )
                        },
                        trailingContent = {
                            ItemActionMenu(
                                actions = buildList {
                                    add(ItemAction(stringResource(R.string.assistant_roleplay_import_preset), HugeIcons.FileImport) {
                                        files.importDocument(RoleplayImportKind.Preset, assistant)
                                    })
                                    if (preset != null) {
                                        add(ItemAction(stringResource(R.string.assistant_roleplay_export_preset), HugeIcons.FileExport) {
                                            files.exportPreset(roleplayPresetTitle(preset).ifBlank { presetTitle }, preset)
                                        })
                                        add(ItemAction(stringResource(R.string.assistant_roleplay_remove), HugeIcons.Delete01, destructive = true) {
                                            removal = RoleplayRemoval(assistant, presetTitle, profile.copy(preset = null))
                                        })
                                    }
                                },
                                contentDescription = stringResource(R.string.assistant_roleplay_preset_options),
                            )
                        },
                    )
                }
            }

            item {
                val embedded = TavernProfileCodec.cardData(profile).tavernObject("character_book")
                val embeddedLabel = stringResource(R.string.assistant_roleplay_embedded_book)
                val unnamed = stringResource(R.string.assistant_roleplay_unnamed_book)
                CardGroup(title = { Text(stringResource(R.string.assistant_roleplay_world_books)) }) {
                    if (embedded != null) {
                        item(
                            onClick = { edit(RoleplayPanel.WorldBook(embedded, embedded = true)) },
                            leadingContent = { CardGroupIcon(HugeIcons.Book01) },
                            headlineContent = { RoleplayPreview(roleplayBookTitle(embedded).ifBlank { embeddedLabel }) },
                            supportingContent = { Text(embeddedLabel) },
                        )
                    }
                    profile.worldBooks.forEachIndexed { index, book ->
                        val bookName = roleplayBookTitle(book).ifBlank { unnamed }
                        item(
                            onClick = { edit(RoleplayPanel.WorldBook(book, index = index)) },
                            leadingContent = { CardGroupIcon(HugeIcons.Book01) },
                            headlineContent = { RoleplayPreview(bookName) },
                            supportingContent = {
                                val count = remember(book) { roleplayBookEntries(book).size }
                                Text(pluralStringResource(R.plurals.assistant_roleplay_entry_count, count, count))
                            },
                            trailingContent = {
                                ItemActionMenu(
                                    actions = listOf(
                                        ItemAction(stringResource(R.string.assistant_roleplay_export_book), HugeIcons.FileExport) {
                                            files.exportJson(bookName, book)
                                        },
                                        ItemAction(stringResource(R.string.assistant_roleplay_remove), HugeIcons.Delete01, destructive = true) {
                                            removal = RoleplayRemoval(
                                                assistant, bookName, profile.copy(
                                                    worldBooks = profile.worldBooks.filterIndexed { bookIndex, _ -> index != bookIndex },
                                                ),
                                            )
                                        },
                                    ),
                                    contentDescription = stringResource(R.string.assistant_roleplay_book_options, bookName),
                                )
                            },
                        )
                    }
                    item(
                        onClick = { edit(RoleplayPanel.WorldBook(newRoleplayBook())) },
                        leadingContent = { CardGroupIcon(HugeIcons.Add01) },
                        headlineContent = { Text(stringResource(R.string.assistant_roleplay_create_book)) },
                    )
                    item(
                        onClick = { files.importDocument(RoleplayImportKind.WorldBook, assistant) },
                        leadingContent = { CardGroupIcon(HugeIcons.FileImport) },
                        headlineContent = { Text(stringResource(R.string.assistant_roleplay_import_book)) },
                    )
                }
            }
        }
    }

    editing?.let { request ->
        val recorded = request.baseline.tavernProfile ?: return@let
        val dismiss = { editing = null }
        when (val panel = request.panel) {
            RoleplayPanel.Character -> RoleplayCharacterEditor(request.baseline, recorded, dismiss) { updated, newName ->
                onSave(request.baseline, updated, newName)
            }
            RoleplayPanel.Openings -> RoleplayOpeningsEditor(recorded, dismiss) {
                onSave(request.baseline, it, request.baseline.name)
            }
            is RoleplayPanel.Persona -> RoleplayPersonaEditor(panel.document, dismiss) {
                onSave(request.baseline, recorded.copy(persona = it), request.baseline.name)
            }
            is RoleplayPanel.PersonaPicker -> RoleplayPersonaPicker(panel.documents, dismiss) {
                editing = request.copy(panel = RoleplayPanel.Persona(it))
            }
            is RoleplayPanel.Preset -> RoleplayPresetEditor(panel.document, dismiss) {
                onSave(request.baseline, recorded.copy(preset = it), request.baseline.name)
            }
            is RoleplayPanel.WorldBook -> RoleplayWorldBookEditor(panel.document, dismiss) { book ->
                val updated = when {
                    panel.embedded -> TavernProfileCodec.updateCard(recorded, mapOf("character_book" to book))
                    panel.index == null -> recorded.copy(worldBooks = recorded.worldBooks + book)
                    else -> recorded.copy(worldBooks = recorded.worldBooks.mapIndexed { index, current ->
                        if (index == panel.index) book else current
                    })
                }
                onSave(request.baseline, updated, request.baseline.name)
            }
        }
    }

    removal?.let { (baseline, label, updated) ->
        AlertDialog(
            onDismissRequest = { removal = null },
            title = { Text(stringResource(R.string.assistant_roleplay_remove)) },
            text = { Text(stringResource(R.string.assistant_roleplay_remove_desc, label)) },
            confirmButton = {
                TextButton(onClick = {
                    removal = null
                    saveDirect(baseline, updated)
                }) { Text(stringResource(R.string.assistant_roleplay_remove)) }
            },
            dismissButton = {
                TextButton(onClick = { removal = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

@Composable
internal fun RoleplayPreview(text: String, maxLines: Int = 1) {
    Text(text = text, maxLines = maxLines, overflow = TextOverflow.Ellipsis)
}

internal fun Assistant.roleplayCardForExport(): TavernProfile {
    val profile = requireNotNull(tavernProfile)
    return if (name.isBlank() || name == TavernProfileCodec.cardData(profile).tavernString("name")) profile
    else TavernProfileCodec.updateCard(profile, mapOf("name" to JsonPrimitive(name)))
}
