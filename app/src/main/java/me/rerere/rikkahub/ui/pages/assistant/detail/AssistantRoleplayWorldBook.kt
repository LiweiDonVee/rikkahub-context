package me.rerere.rikkahub.ui.pages.assistant.detail

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
import kotlinx.serialization.json.intOrNull
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Book01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.tavern.TavernWorldInfo.Position
import me.rerere.rikkahub.data.tavern.tavernBool
import me.rerere.rikkahub.data.tavern.tavernInt
import me.rerere.rikkahub.data.tavern.tavernObject
import me.rerere.rikkahub.data.tavern.tavernString
import me.rerere.rikkahub.data.tavern.tavernStrings
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.CardGroupIcon
import me.rerere.rikkahub.ui.components.ui.ItemAction
import me.rerere.rikkahub.ui.components.ui.ItemActionMenu
import me.rerere.rikkahub.ui.components.ui.switchItem
import me.rerere.rikkahub.utils.plus

private fun JsonObject.roleplayBookData(): JsonObject =
    if (tavernString("spec") == "lorebook_v3") tavernObject("data") ?: this else this

private fun JsonObject.updateBook(key: String, value: JsonElement): JsonObject {
    val data = roleplayBookData()
    val updated = JsonObject(data + (key to value))
    return if (data === this) updated else JsonObject(this + ("data" to updated))
}

internal fun roleplayBookTitle(book: JsonObject): String = book.roleplayBookData().tavernString("name").orEmpty()

internal fun renameRoleplayBook(book: JsonObject, name: String): JsonObject =
    book.updateBook("name", JsonPrimitive(name))

internal fun newRoleplayBook(): JsonObject = JsonObject(mapOf("entries" to JsonObject(emptyMap())))

internal data class RoleplayWorldEntry(val key: String, val document: JsonObject)

internal fun roleplayBookEntries(book: JsonObject): List<RoleplayWorldEntry> =
    when (val entries = book.roleplayBookData()["entries"]) {
        is JsonArray -> entries.mapIndexedNotNull { index, value ->
            (value as? JsonObject)?.let { RoleplayWorldEntry(index.toString(), it) }
        }
        is JsonObject -> entries.mapNotNull { (key, value) ->
            (value as? JsonObject)?.let { RoleplayWorldEntry(key, it) }
        }
        else -> emptyList()
    }

private fun replaceBookEntry(book: JsonObject, key: String, updated: JsonObject?): JsonObject {
    val entries = book.roleplayBookData()["entries"]
    val next = if (entries is JsonArray) {
        val draft = entries.toMutableList()
        val index = key.toInt()
        when {
            index == draft.size -> draft.add(requireNotNull(updated))
            updated != null -> draft[index] = updated
            else -> draft.removeAt(index)
        }
        JsonArray(draft)
    } else {
        val draft = (entries as? JsonObject).orEmpty().toMutableMap()
        if (updated == null) draft.remove(key) else draft[key] = updated
        JsonObject(draft)
    }
    return book.updateBook("entries", next)
}

private fun newBookEntry(book: JsonObject, array: Boolean): RoleplayWorldEntry {
    val entries = roleplayBookEntries(book)
    val idKey = if (array) "id" else "uid"
    val ids = entries.mapNotNull { it.document.tavernInt(idKey) }.toMutableSet()
    if (!array) entries.mapNotNullTo(ids) { it.key.toIntOrNull() }
    val id = generateSequence(0) { it + 1 }.first { it !in ids }
    val key = if (array) (book.roleplayBookData()["entries"] as JsonArray).size.toString() else id.toString()
    val fields = if (array) mapOf(
        "id" to JsonPrimitive(id),
        "keys" to JsonArray(emptyList()),
        "content" to JsonPrimitive(""),
        "enabled" to JsonPrimitive(true),
        "insertion_order" to JsonPrimitive(100),
        "extensions" to JsonObject(emptyMap()),
    ) else mapOf(
        "uid" to JsonPrimitive(id),
        "key" to JsonArray(emptyList()),
        "content" to JsonPrimitive(""),
        "disable" to JsonPrimitive(false),
        "order" to JsonPrimitive(100),
        "position" to JsonPrimitive(0),
    )
    return RoleplayWorldEntry(key, JsonObject(fields))
}

private fun worldEntryTitle(entry: JsonObject): String =
    entry.tavernString("comment").orEmpty().ifBlank { entry.tavernString("name").orEmpty() }

@Composable
internal fun RoleplayWorldBookEditor(
    document: JsonObject,
    onDismiss: () -> Unit,
    onSave: suspend (JsonObject) -> Unit,
) {
    val entryArray = document.roleplayBookData()["entries"] is JsonArray
    val keywordKey = if (entryArray) "keys" else "key"
    val priorityKey = if (entryArray) "insertion_order" else "order"
    val initialName = roleplayBookTitle(document)
    var name by remember { mutableStateOf(initialName) }
    var book by remember { mutableStateOf(document) }
    var query by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf<RoleplayWorldEntry?>(null) }
    val visibleEntries = remember(book, query) {
        roleplayBookEntries(book)
            .filter {
                worldEntryTitle(it.document).contains(query, ignoreCase = true) ||
                    it.document.tavernStrings(keywordKey).any { keyword -> keyword.contains(query, ignoreCase = true) } ||
                    it.document.tavernString("content").orEmpty().contains(query, ignoreCase = true)
            }
            .sortedByDescending { it.document.tavernInt(priorityKey) ?: 100 }
    }
    val unnamed = stringResource(R.string.assistant_roleplay_unnamed_entry)
    RoleplayDialog(
        title = stringResource(R.string.assistant_roleplay_world_book),
        onDismiss = onDismiss,
        onSave = { onSave(if (name == initialName) book else renameRoleplayBook(book, name.trim())) },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = padding + PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            item {
                CardGroup {
                    formItem {
                        RoleplayField(stringResource(R.string.assistant_roleplay_book_name), name, { name = it })
                    }
                    item(
                        onClick = { editing = newBookEntry(book, entryArray) },
                        leadingContent = { CardGroupIcon(HugeIcons.Add01) },
                        headlineContent = { Text(stringResource(R.string.assistant_roleplay_add_entry)) },
                    )
                }
            }
            item {
                RoleplayField(stringResource(R.string.assistant_roleplay_search_entries), query, { query = it })
            }
            items(visibleEntries, key = { it.key }) { entry ->
                val title = worldEntryTitle(entry.document).ifBlank {
                    entry.document.tavernStrings(keywordKey).joinToString(", ").ifBlank { unnamed }
                }
                CardGroup {
                    item(
                        onClick = { editing = entry },
                        leadingContent = { CardGroupIcon(HugeIcons.Book01) },
                        headlineContent = { RoleplayPreview(title) },
                        supportingContent = {
                            RoleplayPreview(entry.document.tavernString("content").orEmpty(), maxLines = 2)
                        },
                        trailingContent = {
                            ItemActionMenu(
                                actions = listOf(
                                    ItemAction(stringResource(R.string.delete), HugeIcons.Delete01, destructive = true) {
                                        book = replaceBookEntry(book, entry.key, null)
                                    },
                                ),
                                contentDescription = stringResource(R.string.assistant_roleplay_entry_options, title),
                            )
                        },
                    )
                }
            }
            if (visibleEntries.isEmpty() && query.isNotBlank()) {
                item { Text(stringResource(R.string.assistant_roleplay_no_matches)) }
            }
        }
    }

    editing?.let { selection ->
        RoleplayWorldEntryEditor(selection.document, entryArray, { editing = null }) { updated ->
            book = replaceBookEntry(book, selection.key, updated)
        }
    }
}

private val worldPositions = listOf(
    Position.BEFORE_CHARACTER.ordinal to R.string.assistant_roleplay_before_character,
    Position.AFTER_CHARACTER.ordinal to R.string.assistant_roleplay_after_character,
    Position.AT_DEPTH.ordinal to R.string.assistant_roleplay_at_depth,
    Position.AUTHOR_NOTE_TOP.ordinal to R.string.assistant_roleplay_author_note_top,
    Position.AUTHOR_NOTE_BOTTOM.ordinal to R.string.assistant_roleplay_author_note_bottom,
    Position.EXAMPLES_TOP.ordinal to R.string.assistant_roleplay_examples_top,
    Position.EXAMPLES_BOTTOM.ordinal to R.string.assistant_roleplay_examples_bottom,
    Position.OUTLET.ordinal to R.string.assistant_roleplay_outlet,
)

@Composable
private fun RoleplayWorldEntryEditor(
    document: JsonObject,
    array: Boolean,
    onDismiss: () -> Unit,
    onSave: (JsonObject) -> Unit,
) {
    val extension = document.tavernObject("extensions") ?: JsonObject(emptyMap())
    fun setting(key: String, extensionKey: String = key): JsonElement? =
        if (array) extension[extensionKey] ?: document[key] else document[key] ?: extension[extensionKey]
    val primaryKey = if (array) "keys" else "key"
    val secondaryKey = if (array) "secondary_keys" else "keysecondary"
    val orderKey = if (array) "insertion_order" else "order"
    val enableKey = if (array) "enabled" else "disable"
    val initialEnabled = if (array) document.tavernBool(enableKey) == true else document.tavernBool(enableKey) != true
    val initialConstant = document.tavernBool("constant") == true
    val initialSelective = document.tavernBool("selective") ?: !array
    val initialTitle = worldEntryTitle(document)
    val initialContent = document.tavernString("content").orEmpty()
    val initialPrimary = document.tavernStrings(primaryKey).joinToString("\n")
    val initialSecondary = document.tavernStrings(secondaryKey).joinToString("\n")
    val initialOrder = document.tavernInt(orderKey) ?: 100
    val positionValue = setting("position") as? JsonPrimitive
    val initialPosition = when (positionValue?.content) {
        "before_char" -> Position.BEFORE_CHARACTER.ordinal
        "after_char" -> Position.AFTER_CHARACTER.ordinal
        null -> if (array) Position.AFTER_CHARACTER.ordinal else Position.BEFORE_CHARACTER.ordinal
        else -> positionValue.intOrNull
    }
    val initialDepth = (setting("depth") as? JsonPrimitive)?.intOrNull ?: 4
    val initialRole = (setting("role") as? JsonPrimitive)?.intOrNull ?: 0
    val initialOutlet = (setting("outletName", "outlet_name") as? JsonPrimitive)?.content.orEmpty()

    var enabled by remember { mutableStateOf(initialEnabled) }
    var constant by remember { mutableStateOf(initialConstant) }
    var selective by remember { mutableStateOf(initialSelective) }
    var title by remember { mutableStateOf(initialTitle) }
    var content by remember { mutableStateOf(initialContent) }
    var primary by remember { mutableStateOf(initialPrimary) }
    var secondary by remember { mutableStateOf(initialSecondary) }
    var order by remember { mutableStateOf(initialOrder.toString()) }
    var position by remember { mutableStateOf(initialPosition) }
    var depth by remember { mutableStateOf(initialDepth.toString()) }
    var role by remember { mutableStateOf(initialRole) }
    var outlet by remember { mutableStateOf(initialOutlet) }
    val orderNumber = order.toIntOrNull()
    val depthNumber = depth.toIntOrNull()
    val atDepth = position == Position.AT_DEPTH.ordinal
    val atOutlet = position == Position.OUTLET.ordinal
    val depthValid = depthNumber != null && (depthNumber >= 0 || depthNumber == initialDepth)

    RoleplayDialog(
        title = stringResource(R.string.assistant_roleplay_world_entry),
        onDismiss = onDismiss,
        saveEnabled = orderNumber != null && (!atDepth || depthValid),
        onSave = {
            val fields = document.toMutableMap()
            val extensions = extension.toMutableMap()
            fun setPositionField(key: String, extensionKey: String, value: JsonPrimitive) {
                if (array) extensions[extensionKey] = value else fields[key] = value
            }
            if (title != initialTitle) {
                if (array) fields["name"] = JsonPrimitive(title.trim())
                fields["comment"] = JsonPrimitive(title.trim())
            }
            if (content != initialContent) fields["content"] = JsonPrimitive(content)
            if (primary != initialPrimary) fields[primaryKey] = worldKeywordArray(primary)
            if (secondary != initialSecondary) fields[secondaryKey] = worldKeywordArray(secondary)
            if (enabled != initialEnabled) fields[enableKey] = JsonPrimitive(if (array) enabled else !enabled)
            if (constant != initialConstant) fields["constant"] = JsonPrimitive(constant)
            if (selective != initialSelective) fields["selective"] = JsonPrimitive(selective)
            if (orderNumber != null && orderNumber != initialOrder) fields[orderKey] = JsonPrimitive(orderNumber)
            val selectedPosition = position
            if (selectedPosition != null && selectedPosition != initialPosition) {
                setPositionField("position", "position", JsonPrimitive(selectedPosition))
                if (array) {
                    val portablePosition = if (selectedPosition == Position.BEFORE_CHARACTER.ordinal) "before_char" else "after_char"
                    fields["position"] = JsonPrimitive(portablePosition)
                }
            }
            if (atDepth && depthNumber != null && depthNumber != initialDepth) {
                setPositionField("depth", "depth", JsonPrimitive(depthNumber))
            }
            if (atDepth && role != initialRole) setPositionField("role", "role", JsonPrimitive(role))
            if (atOutlet && outlet != initialOutlet) setPositionField("outletName", "outlet_name", JsonPrimitive(outlet.trim()))
            if (extensions != extension) fields["extensions"] = JsonObject(extensions)
            onSave(JsonObject(fields))
        },
    ) { padding ->
        RoleplayScrollForm(padding) {
            CardGroup {
                formItem {
                    RoleplayField(stringResource(R.string.assistant_roleplay_entry_name), title, { title = it })
                }
                formItem {
                    RoleplayField(stringResource(R.string.assistant_roleplay_entry_content), content, { content = it }, multiline = true)
                }
                switchItem(
                    checked = enabled,
                    onCheckedChange = { enabled = it },
                    headlineContent = { Text(stringResource(R.string.assistant_roleplay_enabled)) },
                )
                switchItem(
                    checked = constant,
                    onCheckedChange = { constant = it },
                    headlineContent = { Text(stringResource(R.string.assistant_roleplay_always_active)) },
                )
                formItem {
                    RoleplayField(stringResource(R.string.assistant_roleplay_keywords), primary, { primary = it }, multiline = true)
                    Text(stringResource(R.string.assistant_roleplay_keyword_hint), style = MaterialTheme.typography.bodySmall)
                }
                formItem {
                    RoleplayField(stringResource(R.string.assistant_roleplay_secondary_keywords), secondary, { secondary = it }, multiline = true)
                }
                if (secondary.isNotBlank()) {
                    switchItem(
                        checked = selective,
                        onCheckedChange = { selective = it },
                        headlineContent = { Text(stringResource(R.string.assistant_roleplay_match_secondary)) },
                    )
                }
            }
            CardGroup(title = { Text(stringResource(R.string.assistant_roleplay_placement)) }) {
                formItem {
                    RoleplayChoices(position, worldPositions) { position = it }
                }
                formItem {
                    RoleplayField(stringResource(R.string.assistant_roleplay_order), order, { order = it }, isError = orderNumber == null)
                }
                if (atDepth) {
                    formItem {
                        RoleplayField(
                            stringResource(R.string.assistant_roleplay_depth),
                            depth,
                            { depth = it },
                            isError = !depthValid,
                            keyboardType = KeyboardType.Number,
                        )
                        RoleplayChoices(role, roleplayDepthRoles) { role = it }
                    }
                }
                if (atOutlet) {
                    formItem {
                        RoleplayField(stringResource(R.string.assistant_roleplay_outlet_name), outlet, { outlet = it })
                    }
                }
            }
        }
    }
}

private fun worldKeywordArray(lines: String): JsonArray =
    JsonArray(lines.lineSequence().map(String::trim).filter(String::isNotEmpty).map(::JsonPrimitive).toList())
