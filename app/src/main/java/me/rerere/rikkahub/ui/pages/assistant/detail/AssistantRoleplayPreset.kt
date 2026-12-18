package me.rerere.rikkahub.ui.pages.assistant.detail

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Message02
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.tavern.TavernInjectionPosition
import me.rerere.rikkahub.data.tavern.TavernPreset
import me.rerere.rikkahub.data.tavern.tavernBool
import me.rerere.rikkahub.data.tavern.tavernInt
import me.rerere.rikkahub.data.tavern.tavernObjects
import me.rerere.rikkahub.data.tavern.tavernString
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.CardGroupIcon
import me.rerere.rikkahub.ui.components.ui.ItemAction
import me.rerere.rikkahub.ui.components.ui.ItemActionMenu
import me.rerere.rikkahub.utils.plus
import kotlin.uuid.Uuid

private const val GLOBAL_PROMPT_ORDER = 100001
private const val IDENTIFIER = "identifier"

private val defaultPromptLabels = mapOf(
    "main" to R.string.assistant_roleplay_main_prompt,
    "worldInfoBefore" to R.string.assistant_roleplay_before_character,
    "personaDescription" to R.string.assistant_roleplay_persona,
    "charDescription" to R.string.assistant_roleplay_description,
    "charPersonality" to R.string.assistant_roleplay_personality,
    "scenario" to R.string.assistant_roleplay_scenario,
    "nsfw" to R.string.assistant_roleplay_auxiliary_prompt,
    "worldInfoAfter" to R.string.assistant_roleplay_after_character,
    "dialogueExamples" to R.string.assistant_roleplay_examples,
    "chatHistory" to R.string.assistant_roleplay_chat_history,
    "jailbreak" to R.string.assistant_roleplay_post_history,
)

private val defaultPresetContent by lazy {
    TavernPreset(null).entries("normal").associate { it.identifier to it.content }
}

internal fun roleplayPresetTitle(preset: JsonObject): String =
    TavernPreset(preset).document.tavernString("name") ?: preset.tavernString("name").orEmpty()

private fun promptReference(id: String, enabled: Boolean = true): JsonObject =
    JsonObject(mapOf(IDENTIFIER to JsonPrimitive(id), "enabled" to JsonPrimitive(enabled)))

private fun TavernPreset.effectiveOrder(): List<JsonObject> {
    if (promptOrder.isEmpty()) return TavernPreset.defaultOrder.map { promptReference(it) }
    val referenced = promptOrder.mapNotNull { it.tavernString(IDENTIFIER) }.toSet()
    return promptOrder + TavernPreset.generatedMarkers.filterNot { it in referenced }.map { promptReference(it) }
}

private fun JsonObject.updatePreset(updates: Map<String, JsonElement>): JsonObject {
    val inner = TavernPreset(this).document
    val updated = JsonObject(inner + updates)
    return if (inner === this) updated else JsonObject(this + ("data" to updated))
}

private fun JsonObject.updatePromptOrder(order: List<JsonObject>): JsonObject {
    val preset = TavernPreset(this)
    val raw = preset.document["prompt_order"] as? JsonArray
    val nestedIndex = preset.promptOrderIndex
    val updated = when {
        nestedIndex != null && raw != null -> {
            JsonArray(raw.mapIndexed { index, value ->
                if (index == nestedIndex && value is JsonObject) JsonObject(value + ("order" to JsonArray(order)))
                else value
            })
        }
        raw.isNullOrEmpty() -> JsonArray(
            listOf(JsonObject(mapOf("character_id" to JsonPrimitive(GLOBAL_PROMPT_ORDER), "order" to JsonArray(order)))),
        )
        else -> JsonArray(order)
    }
    return updatePreset(mapOf("prompt_order" to updated))
}

private fun JsonObject.updatePromptDefinition(id: String, value: JsonObject?): JsonObject {
    val raw = (TavernPreset(this).document["prompts"] as? JsonArray).orEmpty()
    val exists = raw.any { (it as? JsonObject)?.tavernString(IDENTIFIER) == id }
    val updated = if (exists) {
        raw.mapNotNull { if ((it as? JsonObject)?.tavernString(IDENTIFIER) == id) value else it }
    } else raw + listOfNotNull(value)
    return updatePreset(mapOf("prompts" to JsonArray(updated)))
}

private data class PresetNumber(
    val label: Int,
    val keys: List<String>,
    val integer: Boolean = false,
) {
    fun text(document: JsonObject): String =
        keys.firstNotNullOfOrNull { key -> (document[key] as? JsonPrimitive)?.content }.orEmpty()

    fun parse(text: String): JsonPrimitive? =
        if (integer) text.trim().toIntOrNull()?.takeIf { it >= 0 }?.let(::JsonPrimitive)
        else text.trim().toFloatOrNull()?.takeIf(Float::isFinite)?.let(::JsonPrimitive)
}

private val presetNumbers = listOf(
    PresetNumber(R.string.assistant_page_temperature, listOf("temperature", "temp_openai")),
    PresetNumber(R.string.assistant_page_top_p, listOf("top_p", "top_p_openai")),
    PresetNumber(R.string.assistant_page_max_tokens, listOf("openai_max_tokens", "max_tokens", "max_length", "max_new_tokens"), integer = true),
)

private data class PresetPromptRow(val id: String, val index: Int, val reference: JsonObject?, val definition: JsonObject?) {
    val enabled: Boolean get() = reference != null && reference.tavernBool("enabled") != false
    val editable: Boolean get() = definition?.tavernBool("marker") != true &&
        (id !in defaultPromptLabels || id in setOf("main", "nsfw", "jailbreak"))
}

private fun TavernPreset.editorRows(): List<PresetPromptRow> {
    val definitions = document.tavernObjects("prompts").mapNotNull {
        it.tavernString(IDENTIFIER)?.let { id -> id to it }
    }.toMap()
    val ordered = effectiveOrder().mapIndexedNotNull { index, value ->
        value.tavernString(IDENTIFIER)?.let { id -> PresetPromptRow(id, index, value, definitions[id]) }
    }.distinctBy(PresetPromptRow::id)
    val listedIds = ordered.mapTo(mutableSetOf(), PresetPromptRow::id)
    val parked = definitions.filterKeys { it !in listedIds }.map { (id, definition) ->
        PresetPromptRow(id, -1, null, definition)
    }
    return ordered + parked
}

@Composable
internal fun RoleplayPresetEditor(
    document: JsonObject?,
    onDismiss: () -> Unit,
    onSave: suspend (JsonObject) -> Unit,
) {
    var draft by remember { mutableStateOf(document ?: JsonObject(mapOf("prompts" to JsonArray(emptyList())))) }
    val initialName = document?.let(::roleplayPresetTitle).orEmpty()
    var name by remember { mutableStateOf(initialName) }
    var editing by remember { mutableStateOf<PresetPromptRow?>(null) }
    val initial = remember(document) { TavernPreset(document).document }
    val numbers = remember { mutableStateMapOf<PresetNumber, String>().apply { presetNumbers.forEach { put(it, it.text(initial)) } } }
    val numbersValid = numbers.all { (number, text) ->
        text == number.text(initial) || text.isBlank() || number.parse(text) != null
    }

    val preset = remember(draft) { TavernPreset(draft) }
    val rows = remember(preset) { preset.editorRows() }
    val order = remember(preset) { preset.effectiveOrder() }

    RoleplayDialog(
        title = stringResource(R.string.assistant_roleplay_preset),
        onDismiss = onDismiss,
        saveEnabled = numbersValid,
        onSave = {
            val data = preset.document.toMutableMap()
            if (name != initialName) data["name"] = JsonPrimitive(name.trim())
            numbers.forEach { (number, text) ->
                if (text != number.text(initial)) {
                    number.keys.forEach(data::remove)
                    number.parse(text)?.let { data[number.keys.first()] = it }
                }
            }
            val updated = JsonObject(data)
            onSave(if (preset.document === draft) updated else JsonObject(draft + ("data" to updated)))
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = padding + PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            item {
                CardGroup {
                    formItem {
                        RoleplayField(stringResource(R.string.assistant_roleplay_preset_name), name, { name = it })
                    }
                }
            }
            item {
                CardGroup(title = { Text(stringResource(R.string.assistant_roleplay_preset_sampling)) }) {
                    formItem {
                        Text(stringResource(R.string.assistant_roleplay_preset_sampling_hint), style = MaterialTheme.typography.bodySmall)
                        presetNumbers.forEach { number ->
                            val value = numbers.getValue(number)
                            RoleplayField(
                                stringResource(number.label),
                                value,
                                { numbers[number] = it },
                                isError = value != number.text(initial) && value.isNotBlank() && number.parse(value) == null,
                                keyboardType = if (number.integer) KeyboardType.Number else KeyboardType.Decimal,
                            )
                        }
                    }
                }
            }
            item {
                CardGroup(title = { Text(stringResource(R.string.assistant_roleplay_prompt_order)) }) {
                    item(
                        onClick = { editing = PresetPromptRow(Uuid.random().toString(), -1, null, null) },
                        leadingContent = { CardGroupIcon(HugeIcons.Add01) },
                        headlineContent = { Text(stringResource(R.string.assistant_roleplay_add_prompt)) },
                    )
                }
            }
            items(rows, key = PresetPromptRow::id) { row ->
                val defaultLabel = defaultPromptLabels[row.id]?.let { stringResource(it) }.orEmpty()
                val label = row.definition?.tavernString("name").orEmpty().ifBlank { defaultLabel.ifBlank { row.id } }
                val definition = row.definition
                CardGroup {
                    item(
                        onClick = if (row.editable) { { editing = row } } else null,
                        leadingContent = { CardGroupIcon(HugeIcons.Message02) },
                        headlineContent = { RoleplayPreview(label) },
                        supportingContent = {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(stringResource(if (row.enabled) R.string.assistant_roleplay_enabled else R.string.assistant_roleplay_disabled))
                                val text = definition?.tavernString("content") ?: defaultPresetContent[row.id].orEmpty()
                                if (text.isNotBlank()) RoleplayPreview(text, maxLines = 2)
                            }
                        },
                        trailingContent = {
                            val toggle = if (row.enabled) R.string.assistant_roleplay_disable_prompt else R.string.assistant_roleplay_enable_prompt
                            ItemActionMenu(
                                actions = buildList {
                                    add(ItemAction(stringResource(toggle), HugeIcons.Tick01) {
                                        val changed = JsonObject((row.reference ?: promptReference(row.id)) +
                                            ("enabled" to JsonPrimitive(!row.enabled)))
                                        val next = if (row.index < 0) order + changed
                                        else order.mapIndexed { index, previous -> if (index == row.index) changed else previous }
                                        draft = draft.updatePromptOrder(next)
                                    })
                                    add(ItemAction(stringResource(R.string.assistant_roleplay_move_up), HugeIcons.ArrowUp01, enabled = row.index > 0) {
                                        draft = draft.updatePromptOrder(order.toMutableList().apply { add(row.index - 1, removeAt(row.index)) })
                                    })
                                    add(ItemAction(stringResource(R.string.assistant_roleplay_move_down), HugeIcons.ArrowDown01, enabled = row.index in 0 until order.lastIndex) {
                                        draft = draft.updatePromptOrder(order.toMutableList().apply { add(row.index + 1, removeAt(row.index)) })
                                    })
                                    if (row.id !in defaultPromptLabels && row.reference != null) {
                                        add(ItemAction(stringResource(R.string.assistant_roleplay_remove_prompt), HugeIcons.Delete01, destructive = true) {
                                            draft = draft.updatePromptOrder(order.filter { it.tavernString(IDENTIFIER) != row.id })
                                        })
                                    }
                                },
                                contentDescription = stringResource(R.string.assistant_roleplay_prompt_options, label),
                            )
                        },
                    )
                }
            }
        }
    }

    editing?.let { row ->
        val base = row.definition ?: JsonObject(
            mapOf(IDENTIFIER to JsonPrimitive(row.id), "content" to JsonPrimitive(defaultPresetContent[row.id].orEmpty())),
        )
        val defaultLabel = defaultPromptLabels[row.id]?.let { stringResource(it) }.orEmpty()
        val isNew = row.definition == null && row.reference == null
        RoleplayPresetPromptEditor(base, defaultLabel, { editing = null }) { updated ->
            draft = draft.updatePromptDefinition(row.id, updated)
            if (isNew) draft = draft.updatePromptOrder(order + promptReference(row.id))
        }
    }
}

private val presetRoles = listOf(
    "system" to R.string.assistant_roleplay_system_role,
    "user" to R.string.prompt_page_role_user,
    "assistant" to R.string.prompt_page_role_assistant,
)

private val presetPositions = listOf(
    TavernInjectionPosition.RELATIVE.ordinal to R.string.assistant_roleplay_in_prompt_order,
    TavernInjectionPosition.AT_DEPTH.ordinal to R.string.assistant_roleplay_at_depth,
    TavernInjectionPosition.ATTACH.ordinal to R.string.assistant_roleplay_attach,
)

@Composable
private fun RoleplayPresetPromptEditor(
    original: JsonObject,
    defaultName: String,
    onDismiss: () -> Unit,
    onSave: (JsonObject) -> Unit,
) {
    val originalName = original.tavernString("name") ?: defaultName
    val originalContent = original.tavernString("content").orEmpty()
    val originalRole = original.tavernString("role") ?: "system"
    val originalPosition = original.tavernInt("injection_position") ?: 0
    val originalDepth = original.tavernInt("injection_depth") ?: 4
    val originalOrder = original.tavernInt("injection_order") ?: 100
    val originalAttachRole = original.tavernString("attach_role") ?: "user"
    val originalAttachIndex = original.tavernInt("attach_index") ?: 1
    val originalAttachSide = original.tavernString("attach_side") ?: "end"
    var name by remember { mutableStateOf(originalName) }
    var content by remember { mutableStateOf(originalContent) }
    var role by remember { mutableStateOf(originalRole) }
    var position by remember { mutableStateOf(originalPosition) }
    var depth by remember { mutableStateOf(originalDepth.toString()) }
    var order by remember { mutableStateOf(originalOrder.toString()) }
    var attachRole by remember { mutableStateOf(originalAttachRole) }
    var attachIndex by remember { mutableStateOf(originalAttachIndex.toString()) }
    var attachSide by remember { mutableStateOf(originalAttachSide) }
    val depthNumber = depth.toIntOrNull()
    val orderNumber = order.toIntOrNull()
    val attachIndexNumber = attachIndex.toIntOrNull()
    val atDepth = position == TavernInjectionPosition.AT_DEPTH.ordinal
    val attached = position == TavernInjectionPosition.ATTACH.ordinal
    val validDepth = depthNumber != null && (depthNumber >= 0 || depthNumber == originalDepth)

    RoleplayDialog(
        title = stringResource(R.string.assistant_roleplay_prompt),
        onDismiss = onDismiss,
        saveEnabled = (name.isNotBlank() || content.isNotBlank()) &&
            (!atDepth || validDepth && orderNumber != null) && (!attached || attachIndexNumber != null),
        onSave = {
            val fields = original.toMutableMap()
            if (name != originalName) fields["name"] = JsonPrimitive(name.trim())
            if (content != originalContent) fields["content"] = JsonPrimitive(content)
            if (role != originalRole) fields["role"] = JsonPrimitive(role)
            if (position != originalPosition) fields["injection_position"] = JsonPrimitive(position)
            if (atDepth && depthNumber != null && depthNumber != originalDepth) fields["injection_depth"] = JsonPrimitive(depthNumber)
            if (atDepth && orderNumber != null && orderNumber != originalOrder) fields["injection_order"] = JsonPrimitive(orderNumber)
            if (attached) {
                if (attachRole != originalAttachRole || "attach_role" !in original) fields["attach_role"] = JsonPrimitive(attachRole)
                if (attachIndexNumber != null && attachIndexNumber != originalAttachIndex) fields["attach_index"] = JsonPrimitive(attachIndexNumber)
                if (attachSide != originalAttachSide) fields["attach_side"] = JsonPrimitive(attachSide)
            }
            onSave(JsonObject(fields))
        },
    ) { padding ->
        RoleplayScrollForm(padding) {
            CardGroup {
                formItem {
                    RoleplayField(stringResource(R.string.assistant_roleplay_prompt_name), name, { name = it })
                }
                formItem {
                    RoleplayField(stringResource(R.string.assistant_roleplay_prompt_content), content, { content = it }, multiline = true)
                }
                if (!attached) {
                    formItem(headlineContent = { Text(stringResource(R.string.assistant_roleplay_role)) }) {
                        RoleplayChoices(role, presetRoles) { role = it }
                    }
                }
            }
            CardGroup(title = { Text(stringResource(R.string.assistant_roleplay_placement)) }) {
                formItem {
                    RoleplayChoices(position, presetPositions) { position = it }
                }
                if (atDepth) {
                    formItem {
                        RoleplayField(
                            stringResource(R.string.assistant_roleplay_depth),
                            depth,
                            { depth = it },
                            isError = !validDepth,
                            keyboardType = KeyboardType.Number,
                        )
                        RoleplayField(stringResource(R.string.assistant_roleplay_order), order, { order = it }, isError = orderNumber == null)
                    }
                }
                if (attached) {
                    formItem(headlineContent = { Text(stringResource(R.string.assistant_roleplay_target_role)) }) {
                        RoleplayChoices(attachRole, presetRoles) { attachRole = it }
                        RoleplayField(stringResource(R.string.assistant_roleplay_target_index), attachIndex, { attachIndex = it }, isError = attachIndexNumber == null)
                        RoleplayChoices(
                            attachSide,
                            listOf("start" to R.string.assistant_roleplay_at_start, "end" to R.string.assistant_roleplay_at_end),
                        ) { attachSide = it }
                    }
                }
            }
        }
    }
}
