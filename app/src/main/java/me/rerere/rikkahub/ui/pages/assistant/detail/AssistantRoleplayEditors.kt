package me.rerere.rikkahub.ui.pages.assistant.detail

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.hugeicons.stroke.UserCircle
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.TavernProfile
import me.rerere.rikkahub.data.tavern.TavernProfileCodec
import me.rerere.rikkahub.data.tavern.tavernInt
import me.rerere.rikkahub.data.tavern.tavernObject
import me.rerere.rikkahub.data.tavern.tavernString
import me.rerere.rikkahub.data.tavern.tavernStrings
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.CardGroupIcon
import me.rerere.rikkahub.ui.components.ui.ItemAction
import me.rerere.rikkahub.ui.components.ui.ItemActionMenu
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.plus

@Composable
internal fun RoleplayDialog(
    title: String,
    onDismiss: () -> Unit,
    saveEnabled: Boolean = true,
    onSave: (suspend () -> Unit)? = null,
    content: @Composable (PaddingValues) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    val close = { if (!saving) onDismiss() }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Scaffold(
            modifier = Modifier.fillMaxSize().imePadding(),
            topBar = {
                Column {
                    TopAppBar(
                        title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        navigationIcon = {
                            IconButton(onClick = close, enabled = !saving) {
                                Icon(HugeIcons.Cancel01, stringResource(R.string.cancel))
                            }
                        },
                        actions = {
                            if (onSave != null) {
                                Button(
                                    enabled = saveEnabled && !saving,
                                    onClick = {
                                        error = null
                                        saving = true
                                        scope.launch {
                                            try {
                                                onSave()
                                                onDismiss()
                                            } catch (failure: CancellationException) {
                                                throw failure
                                            } catch (failure: Exception) {
                                                error = if (failure is StaleRoleplayProfile) R.string.assistant_roleplay_changed_error
                                                else R.string.assistant_roleplay_save_error
                                            } finally {
                                                saving = false
                                            }
                                        }
                                    },
                                ) { Text(stringResource(R.string.assistant_page_save)) }
                            }
                        },
                        colors = CustomColors.topBarColors,
                    )
                    error?.let {
                        Text(
                            stringResource(it),
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            },
            containerColor = CustomColors.topBarColors.containerColor,
            content = content,
        )
    }
}

@Composable
internal fun RoleplayScrollForm(padding: PaddingValues, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content,
    )
}

@Composable
internal fun RoleplayField(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    multiline: Boolean = false,
    isError: Boolean = false,
    keyboardType: KeyboardType = KeyboardType.Text,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        modifier = Modifier.fillMaxWidth(),
        singleLine = !multiline,
        minLines = if (multiline) 3 else 1,
        maxLines = if (multiline) 9 else 1,
        isError = isError,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
    )
}

@Composable
internal fun <T> RoleplayChoices(current: T, options: List<Pair<T, Int>>, onSelect: (T) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { (value, label) ->
            FilterChip(
                selected = current == value,
                onClick = { onSelect(value) },
                label = { Text(stringResource(label)) },
            )
        }
    }
}

internal val roleplayDepthRoles = listOf(
    0 to R.string.assistant_roleplay_system_role,
    1 to R.string.prompt_page_role_user,
    2 to R.string.prompt_page_role_assistant,
)

private data class CharacterField(val key: String, @param:StringRes val label: Int)

private val characterFields = listOf(
    CharacterField("description", R.string.assistant_roleplay_description),
    CharacterField("personality", R.string.assistant_roleplay_personality),
    CharacterField("scenario", R.string.assistant_roleplay_scenario),
    CharacterField("mes_example", R.string.assistant_roleplay_examples),
    CharacterField("system_prompt", R.string.assistant_page_system_prompt),
    CharacterField("post_history_instructions", R.string.assistant_roleplay_post_history),
    CharacterField("creator_notes", R.string.assistant_roleplay_creator_notes),
)

@Composable
internal fun RoleplayCharacterEditor(
    assistant: Assistant,
    profile: TavernProfile,
    onDismiss: () -> Unit,
    onSave: suspend (TavernProfile, String) -> Unit,
) {
    val data = remember(profile) { TavernProfileCodec.cardData(profile) }
    val initialName = assistant.name.ifBlank { data.tavernString("name").orEmpty() }
    val extensions = data.tavernObject("extensions") ?: JsonObject(emptyMap())
    val depthPrompt = extensions.tavernObject("depth_prompt") ?: JsonObject(emptyMap())
    val initialPrompt = depthPrompt.tavernString("prompt").orEmpty()
    val initialDepth = depthPrompt.tavernInt("depth") ?: 4
    val initialRole = depthPrompt.tavernInt("role") ?: when (depthPrompt.tavernString("role")) {
        "user" -> 1
        "assistant" -> 2
        else -> 0
    }
    var name by remember { mutableStateOf(initialName) }
    var prompt by remember { mutableStateOf(initialPrompt) }
    var depth by remember { mutableStateOf(initialDepth.toString()) }
    var role by remember { mutableStateOf(initialRole) }
    val depthNumber = depth.toIntOrNull()
    val validDepth = depthNumber != null && (depthNumber >= 0 || depthNumber == initialDepth)
    val fields = remember {
        mutableStateMapOf<String, String>().apply {
            characterFields.forEach { field -> put(field.key, data.tavernString(field.key).orEmpty()) }
        }
    }

    RoleplayDialog(
        title = stringResource(R.string.assistant_roleplay_card),
        onDismiss = onDismiss,
        saveEnabled = name.isNotBlank() && (prompt.isBlank() || validDepth),
        onSave = {
            val changes = buildMap<String, JsonElement> {
                if (name.trim() != data.tavernString("name")) put("name", JsonPrimitive(name.trim()))
                fields.forEach { (key, value) ->
                    if (value != data.tavernString(key).orEmpty()) put(key, JsonPrimitive(value))
                }
                val changedDepthPrompt = depthPrompt.toMutableMap()
                if (prompt != initialPrompt) changedDepthPrompt["prompt"] = JsonPrimitive(prompt)
                if (depthNumber != null && depthNumber != initialDepth) changedDepthPrompt["depth"] = JsonPrimitive(depthNumber)
                if (role != initialRole) changedDepthPrompt["role"] = JsonPrimitive(role)
                if (changedDepthPrompt != depthPrompt) {
                    put("extensions", JsonObject(extensions + ("depth_prompt" to JsonObject(changedDepthPrompt))))
                }
            }
            val updated = if (changes.isEmpty()) profile else TavernProfileCodec.updateCard(profile, changes)
            onSave(updated, name.trim())
        },
    ) { padding ->
        RoleplayScrollForm(padding) {
            CardGroup {
                formItem {
                    RoleplayField(stringResource(R.string.assistant_roleplay_character_name), name, { name = it })
                }
                characterFields.forEach { field ->
                    formItem {
                        RoleplayField(
                            label = stringResource(field.label),
                            value = fields.getValue(field.key),
                            onChange = { fields[field.key] = it },
                            multiline = true,
                        )
                    }
                }
            }
            CardGroup(title = { Text(stringResource(R.string.assistant_roleplay_character_depth_prompt)) }) {
                formItem {
                    RoleplayField(stringResource(R.string.assistant_roleplay_prompt_content), prompt, { prompt = it }, multiline = true)
                    if (prompt.isNotBlank()) {
                        RoleplayField(
                            stringResource(R.string.assistant_roleplay_depth),
                            depth,
                            { depth = it },
                            isError = !validDepth,
                            keyboardType = KeyboardType.Number,
                        )
                        RoleplayChoices(role, roleplayDepthRoles) { role = it }
                    }
                }
            }
        }
    }
}

@Composable
internal fun RoleplayOpeningsEditor(
    profile: TavernProfile,
    onDismiss: () -> Unit,
    onSave: suspend (TavernProfile) -> Unit,
) {
    val data = remember(profile) { TavernProfileCodec.cardData(profile) }
    val initialPrimary = data.tavernString("first_mes").orEmpty()
    val initialAlternates = data.tavernStrings("alternate_greetings")
    var primary by remember { mutableStateOf(initialPrimary) }
    val alternatives = remember { mutableStateListOf<String>().apply { addAll(initialAlternates) } }
    RoleplayDialog(
        title = stringResource(R.string.assistant_roleplay_openings),
        onDismiss = onDismiss,
        onSave = {
            val updatedAlternates = alternatives.filter(String::isNotBlank)
            val changes = buildMap {
                if (primary != initialPrimary) put("first_mes", JsonPrimitive(primary))
                if (updatedAlternates != initialAlternates) {
                    put("alternate_greetings", JsonArray(updatedAlternates.map(::JsonPrimitive)))
                }
            }
            onSave(if (changes.isEmpty()) profile else TavernProfileCodec.updateCard(profile, changes))
        },
    ) { padding ->
        RoleplayScrollForm(padding) {
            Text(stringResource(R.string.assistant_roleplay_openings_hint), style = MaterialTheme.typography.bodyMedium)
            CardGroup {
                formItem {
                    RoleplayField(stringResource(R.string.assistant_roleplay_primary_opening), primary, { primary = it }, multiline = true)
                }
                alternatives.forEachIndexed { index, text ->
                    formItem(
                        headlineContent = { Text(stringResource(R.string.assistant_roleplay_alternate_opening, index + 1)) },
                        trailingContent = {
                            ItemActionMenu(
                                actions = listOf(
                                    ItemAction(stringResource(R.string.assistant_roleplay_make_default), HugeIcons.Sparkles, enabled = text.isNotBlank()) {
                                        val previous = primary
                                        primary = text
                                        alternatives[index] = previous
                                    },
                                    ItemAction(stringResource(R.string.assistant_roleplay_move_up), HugeIcons.ArrowUp01, enabled = index > 0) {
                                        alternatives.add(index - 1, alternatives.removeAt(index))
                                    },
                                    ItemAction(stringResource(R.string.assistant_roleplay_move_down), HugeIcons.ArrowDown01, enabled = index < alternatives.lastIndex) {
                                        alternatives.add(index + 1, alternatives.removeAt(index))
                                    },
                                    ItemAction(stringResource(R.string.delete), HugeIcons.Delete01, destructive = true) {
                                        alternatives.removeAt(index)
                                    },
                                ),
                                contentDescription = stringResource(R.string.assistant_roleplay_opening_options, index + 1),
                            )
                        },
                    ) {
                        RoleplayField(
                            stringResource(R.string.assistant_roleplay_opening_message),
                            text,
                            { alternatives[index] = it },
                            multiline = true,
                        )
                    }
                }
                item(
                    onClick = { alternatives.add("") },
                    leadingContent = { CardGroupIcon(HugeIcons.Add01) },
                    headlineContent = { Text(stringResource(R.string.assistant_roleplay_add_opening)) },
                )
            }
        }
    }
}

private fun roleplayPersonaText(persona: JsonObject): String =
    persona.tavernObject("description")?.tavernString("description")
        ?: persona.tavernString("description").orEmpty()

private val personaPositions = listOf(
    0 to R.string.assistant_roleplay_in_prompt_order,
    2 to R.string.assistant_roleplay_author_note_top,
    3 to R.string.assistant_roleplay_author_note_bottom,
    4 to R.string.assistant_roleplay_at_depth,
    9 to R.string.assistant_roleplay_disabled,
)

internal fun roleplayPersonaBackup(persona: JsonObject, avatarId: String, displayName: String): JsonObject {
    val descriptor = persona.tavernObject("description") ?: JsonObject(
        persona.filterKeys { it in setOf("description", "position", "depth", "role") },
    )
    return JsonObject(
        mapOf(
            "personas" to JsonObject(mapOf(avatarId to JsonPrimitive(displayName))),
            "persona_descriptions" to JsonObject(mapOf(avatarId to descriptor)),
        ),
    )
}

@Composable
internal fun RoleplayPersonaEditor(
    document: JsonObject?,
    onDismiss: () -> Unit,
    onSave: suspend (JsonObject) -> Unit,
) {
    val base = document ?: JsonObject(emptyMap())
    val descriptor = base.tavernObject("description")
    val placement = descriptor ?: base
    val originalName = base.tavernString("name").orEmpty()
    val originalDescription = roleplayPersonaText(base)
    val originalPosition = placement.tavernInt("position") ?: 0
    val originalDepth = placement.tavernInt("depth") ?: 4
    val originalRole = placement.tavernInt("role") ?: when (placement.tavernString("role")) {
        "user" -> 1
        "assistant" -> 2
        else -> 0
    }
    var name by remember { mutableStateOf(originalName) }
    var description by remember { mutableStateOf(originalDescription) }
    var position by remember { mutableStateOf(originalPosition) }
    var depth by remember { mutableStateOf(originalDepth.toString()) }
    var role by remember { mutableStateOf(originalRole) }
    val depthNumber = depth.toIntOrNull()
    val validDepth = depthNumber != null && (depthNumber >= 0 || depthNumber == originalDepth)

    RoleplayDialog(
        title = stringResource(R.string.assistant_roleplay_persona),
        onDismiss = onDismiss,
        saveEnabled = (document != null || name.isNotBlank() || description.isNotBlank()) &&
            (position != 4 || validDepth),
        onSave = {
            val edits = buildMap<String, JsonElement> {
                if (description != originalDescription) put("description", JsonPrimitive(description))
                if (position != originalPosition) put("position", JsonPrimitive(position))
                if (position == 4 && depthNumber != null && depthNumber != originalDepth) put("depth", JsonPrimitive(depthNumber))
                if (position == 4 && role != originalRole) put("role", JsonPrimitive(role))
            }
            val revised = if (descriptor == null) base + edits
            else base + ("description" to JsonObject(descriptor + edits))
            val updated = if (name.trim() == originalName) revised else revised + ("name" to JsonPrimitive(name.trim()))
            onSave(JsonObject(updated))
        },
    ) { padding ->
        RoleplayScrollForm(padding) {
            CardGroup {
                formItem {
                    RoleplayField(stringResource(R.string.assistant_roleplay_persona_name), name, { name = it })
                }
                formItem {
                    RoleplayField(
                        stringResource(R.string.assistant_roleplay_description),
                        description,
                        { description = it },
                        multiline = true,
                    )
                }
            }
            CardGroup(title = { Text(stringResource(R.string.assistant_roleplay_placement)) }) {
                formItem {
                    RoleplayChoices(if (position == 1) 0 else position, personaPositions) { position = it }
                    if (position == 4) {
                        RoleplayField(
                            stringResource(R.string.assistant_roleplay_depth),
                            depth,
                            { depth = it },
                            isError = !validDepth,
                            keyboardType = KeyboardType.Number,
                        )
                        RoleplayChoices(role, roleplayDepthRoles) { role = it }
                    }
                }
            }
        }
    }
}

@Composable
internal fun RoleplayPersonaPicker(
    documents: List<JsonObject>,
    onDismiss: () -> Unit,
    onPick: (JsonObject) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val filtered = remember(documents, query) {
        documents.filter { persona ->
            persona.tavernString("name").orEmpty().contains(query, ignoreCase = true) ||
                roleplayPersonaText(persona).contains(query, ignoreCase = true)
        }
    }
    val unnamed = stringResource(R.string.assistant_roleplay_unnamed_persona)
    RoleplayDialog(stringResource(R.string.assistant_roleplay_choose_persona), onDismiss) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = padding + PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            item {
                RoleplayField(stringResource(R.string.assistant_roleplay_search_personas), query, { query = it })
            }
            itemsIndexed(filtered) { _, persona ->
                CardGroup {
                    item(
                        onClick = { onPick(persona) },
                        leadingContent = { CardGroupIcon(HugeIcons.UserCircle) },
                        headlineContent = { RoleplayPreview(persona.tavernString("name").orEmpty().ifBlank { unnamed }) },
                        supportingContent = { RoleplayPreview(roleplayPersonaText(persona), maxLines = 2) },
                    )
                }
            }
            if (filtered.isEmpty()) {
                item { Text(stringResource(R.string.assistant_roleplay_no_matches)) }
            }
        }
    }
}
