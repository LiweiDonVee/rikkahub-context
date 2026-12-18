package me.rerere.rikkahub.data.tavern

import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.tavern.TavernWorldInfo.Position
import kotlin.uuid.Uuid

internal data class TavernPromptRow(
    val message: UIMessage,
    val sources: List<Pair<String, Int?>>,
)

internal data class TavernAssembly(
    val rows: List<TavernPromptRow>,
    val excludedIds: List<Uuid>,
    val skippedEntries: List<String>,
)

private data class TavernDepthRow(val row: TavernPromptRow, val depth: Int, val order: Int)

internal class TavernPromptAssembly(
    private val fields: TavernCharacterFields,
    private val preset: TavernPreset,
    private val world: TavernWorldInfo.Result,
    private val macros: TavernMacros,
    private val supportsCompletionNames: Boolean,
    private val generationType: String,
    private val chatMetadata: JsonObject?,
) {
    fun build(history: List<UIMessage>, systemPrompt: String, budget: Int): TavernAssembly {
        val entries = preset.entries(generationType)
        val supported = entries.filterNot { it.hasFields }
        val textById = supported.associate { it.identifier to content(it) }
        val depthRows = supported.filter { it.position == TavernInjectionPosition.AT_DEPTH }
            .mapNotNull { entry ->
                row(entry.identifier, textById.getValue(entry.identifier), entry.role, entry.depth)
                    ?.let { TavernDepthRow(it, entry.depth, entry.order) }
            }.toMutableList()
        val authorNote = authorNote(history)
        addExtensionDepths(depthRows, authorNote)
        val relative = supported.filter { it.position == TavernInjectionPosition.RELATIVE }
        val nativeSystem = row("rikaSystemPrompt", systemPrompt)
        val includeHistory = relative.any { it.identifier == "chatHistory" }
        val includeExamples = relative.any { it.identifier == "dialogueExamples" }
        val markerRows = relative.associate { entry ->
            val prepared = row(entry.identifier, textById.getValue(entry.identifier), entry.role)
            entry.identifier to buildList {
                if (entry.identifier == "main" && authorNote?.position == 2) add(authorNote.row)
                prepared?.let(::add)
                if (entry.identifier == "main" && authorNote?.position == 0) add(authorNote.row)
            }
        }
        val historyIntroducer = if (includeHistory) {
            row("newMainChat", macros.expand(preset.string("new_chat_prompt") ?: "[Start a new Chat]"))
        } else {
            null
        }
        val examples = if (includeExamples && !preset.flag("strip_examples")) exampleBlocks() else emptyList()
        val attachEntries = supported.filter { it.position == TavernInjectionPosition.ATTACH }
        val formattedHistory = attach(history.map(::formatHistory), attachEntries, textById)
        val fixed = 3L + listOfNotNull(nativeSystem, historyIntroducer).sumOf { cost(it) }.toLong() +
            markerRows.values.flatten().sumOf { cost(it).toLong() } +
            (if (includeHistory) depthRows.sumOf { cost(it.row).toLong() } else 0L)
        val available = if (budget == Int.MAX_VALUE) Long.MAX_VALUE else budget - fixed
        val pinExamples = preset.flag("pin_examples")
        val examplesBeforeHistory = if (pinExamples) fitExamples(examples, available) else emptyList()
        val keptHistory = if (includeHistory) {
            val remaining = if (available ==
                Long.MAX_VALUE) {
                available
            } else {
                available - examplesBeforeHistory.sumOf { cost(it).toLong() }
            }
            trimHistory(formattedHistory, remaining)
        } else {
            emptyList()
        }
        val chosenExamples = if (pinExamples) {
            examplesBeforeHistory
        } else {
            fitExamples(examples, available - keptHistory.sumOf { cost(it).toLong() })
        }
        val rows = buildList {
            nativeSystem?.let(::add)
            relative.forEach { entry ->
                when (entry.identifier) {
                    "chatHistory" -> {
                        historyIntroducer?.let(::add)
                        addAll(insertAtDepth(keptHistory, depthRows))
                    }
                    "dialogueExamples" -> addAll(chosenExamples)
                    else -> addAll(markerRows.getValue(entry.identifier))
                }
            }
        }
        val keptIds = keptHistory.mapTo(hashSetOf()) { it.message.id }
        return TavernAssembly(
            rows = if (preset.flag("squash_system_messages")) squashSystem(rows) else rows,
            excludedIds = history.filter { !it.isSynthetic && it.id !in keptIds }.map { it.id },
            skippedEntries = entries.filter { it.hasFields }.map { it.identifier },
        )
    }

    private fun content(entry: TavernPresetPrompt): String {
        val base = when (entry.identifier) {
            "worldInfoBefore" -> formatLore(world.textAt(Position.BEFORE_CHARACTER))
            "worldInfoAfter" -> formatLore(world.textAt(Position.AFTER_CHARACTER))
            "personaDescription" -> fields.personaDescription.takeIf { fields.personaPosition in 0..1 }.orEmpty()
            "charDescription" -> fields.description
            "charPersonality" -> preset.string("personality_format")?.takeIf { it.isNotEmpty() }
                ?.takeIf { fields.personality.isNotEmpty() } ?: fields.personality
            "scenario" -> preset.string("scenario_format")?.takeIf { it.isNotEmpty() }
                ?.takeIf { fields.scenario.isNotEmpty() } ?: fields.scenario
            else -> entry.content.takeUnless { entry.marker }.orEmpty()
        }
        val override = if (entry.forbidOverrides) {
            ""
        } else {
            when (entry.identifier) {
                "main" -> fields.systemPrompt.takeUnless {
                    preset.document.tavernBool(
                        "prefer_character_prompt"
                    ) == false
                }.orEmpty()
                "jailbreak" -> fields.postHistory.takeUnless {
                    preset.document.tavernBool("prefer_character_jailbreak") ==
                        false
                }.orEmpty()
                else -> ""
            }
        }
        val expanded = macros.expand(base)
        return if (override.isEmpty()) expanded else macros.expand(override, original = expanded)
    }

    private fun formatLore(text: String): String {
        val format = preset.string("wi_format")
        return if (text.isEmpty() || format.isNullOrBlank()) text else format.replace("{0}", text)
    }

    private data class Note(val row: TavernPromptRow, val position: Int, val depth: Int)

    private fun authorNote(history: List<UIMessage>): Note? {
        val interval = chatMetadata?.tavernInt("note_interval") ?: 1
        val userTurns = history.count { !it.isSynthetic && it.role == MessageRole.USER }
        if (interval <= 0 || (interval != 1 && (userTurns == 0 || userTurns % interval != 0))) return null
        val note = listOf(
            fields.personaDescription.takeIf { fields.personaPosition == 2 },
            world.textAt(Position.AUTHOR_NOTE_TOP),
            chatMetadata?.tavernString("note_prompt"),
            world.textAt(Position.AUTHOR_NOTE_BOTTOM),
            fields.personaDescription.takeIf { fields.personaPosition == 3 },
        ).filterNotNull().filter(String::isNotBlank).joinToString("\n")
        val position = chatMetadata?.tavernInt("note_position") ?: 1
        val depth = (chatMetadata?.tavernInt("note_depth") ?: 4).coerceAtLeast(0)
        val role = chatMetadata?.tavernRole("note_role") ?: MessageRole.SYSTEM
        return row(
            "authorsNote",
            macros.expand(note),
            role,
            depth.takeIf { position == 1 }
        )?.let { Note(it, position, depth) }
    }

    private fun addExtensionDepths(rows: MutableList<TavernDepthRow>, authorNote: Note?) {
        fun add(identifier: String, text: String, depth: Int, role: MessageRole) {
            row(identifier, text, role, depth)?.let { rows += TavernDepthRow(it, depth, 100) }
        }
        authorNote?.takeIf { it.position == 1 }?.let { rows += TavernDepthRow(it.row, it.depth, 100) }
        val depthPrompt = fields.depthPrompt
        add(
            "characterDepthPrompt",
            macros.expand(depthPrompt.tavernString("prompt").orEmpty()),
            (depthPrompt.tavernInt("depth") ?: 4).coerceAtLeast(0),
            depthPrompt.tavernRole("role"),
        )
        if (fields.personaPosition == 4) {
            add("personaDescription", macros.expand(fields.personaDescription), fields.personaDepth, fields.personaRole)
        }
        world.placements.filter { it.position == Position.AT_DEPTH }.groupBy { it.depth to it.role }
            .forEach { (position, entries) ->
                add("worldInfoAtDepth", entries.joinToString("\n") { it.text }, position.first, position.second)
            }
    }

    private fun formatHistory(message: UIMessage): TavernPromptRow {
        var result = message
        if (message.role in dialogueRoles && !message.isSynthetic) {
            val name = speaker(message, fields)
            when (preset.integer("names_behavior")) {
                1 -> result = if (supportsCompletionNames) {
                    result.copy(requestName = completionName(name))
                } else {
                    insertText(result, name + ": ", atStart = true)
                }
                2 -> result = insertText(result, name + ": ", atStart = true)
            }
        }
        return TavernPromptRow(result, listOf("chatHistory" to null))
    }

    private fun completionName(name: String): String? =
        name.replace(invalidName, "_").take(64).ifEmpty { null }

    private fun attach(
        history: List<TavernPromptRow>,
        entries: List<TavernPresetPrompt>,
        textById: Map<String, String>,
    ): List<TavernPromptRow> {
        if (entries.isEmpty()) return history
        val result = history.toMutableList()
        for (entry in entries) {
            val text = textById.getValue(entry.identifier).trim()
            if (text.isEmpty() || entry.attachRole == MessageRole.TOOL) continue
            val matches = result.indices.filter { i ->
                val message = result[i].message
                !message.isSynthetic && message.role == entry.attachRole
            }
            if (matches.isEmpty()) continue
            val index = if (entry.attachIndex >= 0) {
                (entry.attachIndex - 1).coerceIn(0, matches.lastIndex)
            } else {
                (matches.size + entry.attachIndex).coerceAtLeast(0)
            }
            val target = matches[index]
            val current = result[target]
            val marker = if (entry.attachAtStart) text + "\n\n" else "\n\n" + text
            result[target] = current.copy(
                message = insertText(current.message, marker, entry.attachAtStart),
                sources = if (entry.attachAtStart) {
                    listOf(entry.identifier to null) + current.sources
                } else {
                    current.sources + (entry.identifier to null)
                },
            )
        }
        return result
    }

    private fun insertText(message: UIMessage, text: String, atStart: Boolean): UIMessage {
        val parts = message.parts.toMutableList()
        val edge = if (atStart) 0 else parts.lastIndex
        val current = parts.getOrNull(edge) as? UIMessagePart.Text
        if (current == null) {
            if (atStart) parts.add(0, UIMessagePart.Text(text)) else parts.add(UIMessagePart.Text(text))
        } else {
            parts[edge] = current.copy(text = if (atStart) text + current.text else current.text + text)
        }
        return message.copy(parts = parts)
    }

    private fun insertAtDepth(history: List<TavernPromptRow>, rows: List<TavernDepthRow>): List<TavernPromptRow> {
        if (rows.isEmpty()) return history
        val real = history.indices.filter { history[it].message.isTavernDepthAnchor() }
        val byOffset = rows.groupBy { item ->
            var offset = real.getOrNull((real.size - item.depth).coerceAtLeast(0)) ?: history.size
            while (history.getOrNull(offset)?.message?.role == MessageRole.TOOL) offset++
            offset
        }
        return buildList {
            for (index in 0..history.size) {
                val atIndex = byOffset[index].orEmpty()
                val groups = atIndex.groupBy { item -> Triple(item.depth, item.order, item.row.message.role) }
                val order = compareByDescending<Triple<Int, Int, MessageRole>> { it.first }
                    .thenBy { it.second }
                    .thenByDescending { it.third.ordinal }
                for ((key, group) in groups.toSortedMap(order)) {
                    val text = group.joinToString("\n") { it.row.message.tavernText().trim() }
                    add(TavernPromptRow(
                        UIMessage(role = key.third, parts = listOf(UIMessagePart.Text(text)), isSynthetic = true),
                        group.flatMap { it.row.sources },
                    ))
                }
                history.getOrNull(index)?.let(::add)
            }
        }
    }

    private fun exampleBlocks(): List<List<TavernPromptRow>> {
        val loreTop = world.placements.filter { it.position == Position.EXAMPLES_TOP }.asReversed().map { it.text }
        val loreBottom = world.placements.filter { it.position == Position.EXAMPLES_BOTTOM }.map { it.text }
        return (loreTop + fields.examples + loreBottom).flatMap(::parseExamples)
    }

    private fun parseExamples(text: String): List<List<TavernPromptRow>> {
        val expanded = macros.expand(text)
        val intro = macros.expand(preset.string("new_example_chat_prompt") ?: "[Example Chat]")
        return exampleMarker.split(expanded).filter(String::isNotBlank).mapNotNull { block ->
            var isUser: Boolean? = null
            val lines = mutableListOf<String>()
            val example = buildList {
                fun flush() {
                    val user = isUser ?: return
                    val speaker = if (user) fields.personaName else fields.characterName
                    val name = if (user) "example_user" else "example_assistant"
                    val paragraph = lines.joinToString("\n").trim()
                    val content = if (supportsCompletionNames) paragraph else speaker + ": " + paragraph
                    row("dialogueExamples", content, name = name.takeIf { supportsCompletionNames })?.let(::add)
                    lines.clear()
                }
                for (line in block.trim().lineSequence()) {
                    val user = when {
                        line.startsWith(fields.personaName + ":") -> true
                        line.startsWith(fields.characterName + ":") -> false
                        else -> null
                    }
                    if (user != null && user != isUser) {
                        flush()
                        isUser = user
                        lines += line.substringAfter(':')
                    } else {
                        lines += line
                    }
                }
                flush()
            }
            example.takeIf { it.isNotEmpty() }?.let { listOfNotNull(row("newChat", intro)) + it }
        }
    }

    private fun fitExamples(blocks: List<List<TavernPromptRow>>, budget: Long): List<TavernPromptRow> {
        var remaining = budget
        return buildList {
            for (block in blocks) {
                val cost = block.sumOf { cost(it).toLong() }
                if (cost > remaining) break
                addAll(block)
                remaining -= cost
            }
        }
    }

    /** Retains a recent contiguous window and the compression checkpoint. */
    private fun trimHistory(history: List<TavernPromptRow>, budget: Long): List<TavernPromptRow> {
        if (history.isEmpty() || budget == Long.MAX_VALUE) return history
        val checkpoint = history.lastOrNull { it.message.isContextCheckpoint }
        val candidates = history.filter { it != checkpoint }
        val latestUserIndex = candidates.indexOfLast { !it.message.isSynthetic && it.message.role == MessageRole.USER }
        val protectFrom = if (latestUserIndex >= 0) {
            latestUserIndex
        } else {
            candidates.indexOfLast { !it.message.isSynthetic }.coerceAtLeast(0)
        }
        var remaining = budget - (checkpoint?.let(::cost) ?: 0)
        var start = candidates.size
        while (start > 0) {
            var first = start - 1
            while (first > 0 && candidates[first].message.role == MessageRole.TOOL) first--
            val cost = candidates.subList(first, start).sumOf { cost(it).toLong() }
            if (cost > remaining && first < protectFrom) break
            start = first
            remaining -= cost
        }
        val keptIds = candidates.drop(start).mapTo(hashSetOf()) { it.message.id }
        return history.filter { it == checkpoint || it.message.id in keptIds }
    }

    private fun squashSystem(rows: List<TavernPromptRow>): List<TavernPromptRow> = buildList {
        fun canMerge(row: TavernPromptRow) = row.message.isSynthetic && row.message.role == MessageRole.SYSTEM &&
            row.message.requestName == null && row.sources.none { (id) -> id in systemSquashBarriers }
        for (row in rows) {
            val older = lastOrNull()
            if (older != null && canMerge(older) && canMerge(row)) {
                set(lastIndex, TavernPromptRow(
                    older.message.copy(
                        parts = listOf(UIMessagePart.Text(older.message.tavernText() + "\n" + row.message.tavernText()))
                    ),
                    older.sources + row.sources,
                ))
            } else {
                add(row)
            }
        }
    }

    private fun row(
        identifier: String,
        text: String,
        role: MessageRole = MessageRole.SYSTEM,
        depth: Int? = null,
        name: String? = null,
    ): TavernPromptRow? = text.takeIf(String::isNotBlank)?.let {
        TavernPromptRow(
            UIMessage(role = role, parts = listOf(UIMessagePart.Text(it)), isSynthetic = true, requestName = name),
            listOf(identifier to depth),
        )
    }

    private fun cost(row: TavernPromptRow): Int = estimateMessageTokens(row.message)

    companion object {
        private val exampleMarker = Regex("<START>", RegexOption.IGNORE_CASE)
        private val invalidName = Regex("[^a-zA-Z0-9_]")
        private val systemSquashBarriers = setOf("newMainChat", "newChat", "dialogueExamples")
    }
}
