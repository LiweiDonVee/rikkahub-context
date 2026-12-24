package me.rerere.rikkahub.data.tavern

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.QuickJsInterruptedException
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import me.rerere.ai.core.MessageRole
import me.rerere.rikkahub.data.model.TavernProfile
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.random.Random

/** Native activation and placement for the TauriTavern 2.5.1 World Info data contract. */
object TavernWorldInfo {
    private const val MAX_SCAN_DEPTH = 1000
    private const val DEFAULT_DEPTH = 4
    private const val MATCHER = "\u0001"
    private const val SCAN_SEPARATOR = "\n\u0001"
    private val regexEnvelope = Regex("""^/([\s\S]+?)/([gimsuy]*)$""")
    private val unescapedSlash = Regex("""(^|[^\\])/""")
    private val groupSeparator = Regex(""",\s*""")

    enum class Position {
        BEFORE_CHARACTER,
        AFTER_CHARACTER,
        AUTHOR_NOTE_TOP,
        AUTHOR_NOTE_BOTTOM,
        AT_DEPTH,
        EXAMPLES_TOP,
        EXAMPLES_BOTTOM,
        OUTLET,
    }

    enum class Reason {
        KEYWORD,
        CONSTANT,
        DECORATOR,
        STICKY,
    }

    data class ScanContext(
        val personaDescription: String = "",
        val characterDescription: String = "",
        val characterPersonality: String = "",
        val characterDepthPrompt: String = "",
        val scenario: String = "",
        val creatorNotes: String = "",
        val generationType: String = "normal",
        val characterNames: Set<String> = emptySet(),
        val characterTags: Set<String> = emptySet(),
        val additionalTexts: List<String> = emptyList(),
    )

    data class Placement(
        val position: Position,
        val text: String,
        val depth: Int,
        val role: MessageRole,
        val outletName: String,
        val entryId: String,
        val bookName: String,
        val order: Int,
    )

    data class Activation(
        val entryId: String,
        val bookName: String,
        val displayName: String,
        val position: Position?,
        val constant: Boolean,
        val reason: Reason,
        val matchedKey: String?,
        val pass: Int,
    )

    /** State belongs to a single selected path. Apply the returned state after an actual generation. */
    @Serializable
    data class State(
        val sticky: Map<String, Interval> = emptyMap(),
        val cooldown: Map<String, Interval> = emptyMap(),
    )

    @Serializable
    data class Interval(
        val fingerprint: Int,
        val start: Long,
        val end: Long,
        val protectedUntilAdvance: Boolean = false,
    )

    data class Result(
        val placements: List<Placement> = emptyList(),
        val events: List<Activation> = emptyList(),
        val state: State = State(),
        val budgetExceeded: Boolean = false,
    ) {
        fun textAt(position: Position): String = placements
            .filter { it.position == position }
            .joinToString("\n") { it.text }

        val outlets: Map<String, String>
            get() = placements.filter { it.position == Position.OUTLET }
                .groupBy { it.outletName }
                .mapValues { (_, entries) -> entries.joinToString("\n") { it.text } }
    }

    fun includeNames(profile: TavernProfile): Boolean = settings(profile).includeNames

    /**
     * [history] is the selected path from oldest to newest. [resolve] expands prompt macros in entry keys and content.
     * Pass a stable message count separately when a caller scans a window of a longer path.
     */
    suspend fun activate(
        profile: TavernProfile,
        history: List<String>,
        context: ScanContext = ScanContext(),
        maxContextTokens: Int = Int.MAX_VALUE,
        countTokens: (String) -> Int = { (it.length + 3) / 4 },
        resolve: (String) -> String = { it },
        state: State = State(),
        random: () -> Double = { Random.nextDouble() },
        messageCount: Int = history.size,
    ): Result {
        val settings = settings(profile)
        val entries = entries(profile, settings.characterStrategy)
        val timed = TimedEffects(entries, state, messageCount.toLong())
        val budgetFromContext = (maxContextTokens.coerceAtLeast(0) * (settings.budgetPercent / 100.0))
            .roundToInt()
            .coerceAtLeast(1)
        val budget = settings.budgetCap.takeIf { it > 0 }?.let { minOf(it, budgetFromContext) } ?: budgetFromContext
        return RegexMatcher().use { matcher ->
            Scan(history, context, settings, timed, budget, countTokens, resolve, random, matcher).run(entries)
        }
    }

    private data class Settings(
        val depth: Int,
        val minActivations: Int,
        val minActivationsDepthMax: Int,
        val maxRecursionSteps: Int,
        val budgetPercent: Double,
        val budgetCap: Int,
        val includeNames: Boolean,
        val recursive: Boolean,
        val caseSensitive: Boolean,
        val matchWholeWords: Boolean,
        val useGroupScoring: Boolean,
        val characterStrategy: Int,
    )

    private fun settings(profile: TavernProfile): Settings {
        val source = profile.preset?.get("world_info_settings") as? JsonObject ?: profile.preset
        fun number(key: String, default: Int = 0): Int = source?.get("world_info_" + key).int() ?: default
        fun flag(key: String, default: Boolean = false): Boolean = source?.get("world_info_" + key).bool() ?: default
        return Settings(
            depth = number("depth", 2).coerceIn(0, MAX_SCAN_DEPTH),
            minActivations = number("min_activations").coerceAtLeast(0),
            minActivationsDepthMax = number("min_activations_depth_max").coerceAtLeast(0),
            maxRecursionSteps = number("max_recursion_steps").coerceAtLeast(0),
            budgetPercent = source?.get("world_info_budget").number()?.takeIf { it in 0.0..100.0 } ?: 25.0,
            budgetCap = number("budget_cap").coerceAtLeast(0),
            includeNames = flag("include_names", true),
            recursive = flag("recursive", true),
            caseSensitive = flag("case_sensitive"),
            matchWholeWords = flag("match_whole_words", true),
            useGroupScoring = flag("use_group_scoring"),
            characterStrategy = number("character_strategy", 1),
        )
    }

    private data class Entry(
        val sourceKey: String,
        val bookName: String,
        val id: String,
        val fingerprint: Int,
        val displayName: String,
        val content: String,
        val decorators: Set<String>,
        val primary: List<String>,
        val secondary: List<String>,
        val selective: Boolean,
        val logic: Int,
        val constant: Boolean,
        val disabled: Boolean,
        val order: Int,
        val position: Position?,
        val role: MessageRole,
        val depth: Int,
        val outlet: String,
        val scanDepth: Int?,
        val caseSensitive: Boolean?,
        val wholeWords: Boolean?,
        val preventRecursion: Boolean,
        val excludeRecursion: Boolean,
        val recursionLevel: Int,
        val ignoreBudget: Boolean,
        val probability: Double,
        val useProbability: Boolean,
        val groups: List<String>,
        val groupOverride: Boolean,
        val groupWeight: Double,
        val useGroupScoring: Boolean?,
        val sticky: Int,
        val cooldown: Int,
        val delay: Int,
        val triggers: List<String>,
        val characterNames: List<String>,
        val characterTags: List<String>,
        val excludeCharacters: Boolean,
        val scanFields: List<ScanField>,
    )

    private enum class ScanField(val field: String, val embeddedField: String) {
        PERSONA("matchPersonaDescription", "match_persona_description"),
        DESCRIPTION("matchCharacterDescription", "match_character_description"),
        PERSONALITY("matchCharacterPersonality", "match_character_personality"),
        DEPTH_PROMPT("matchCharacterDepthPrompt", "match_character_depth_prompt"),
        SCENARIO("matchScenario", "match_scenario"),
        CREATOR_NOTES("matchCreatorNotes", "match_creator_notes");

        fun text(context: ScanContext): String = when (this) {
            PERSONA -> context.personaDescription
            DESCRIPTION -> context.characterDescription
            PERSONALITY -> context.characterPersonality
            DEPTH_PROMPT -> context.characterDepthPrompt
            SCENARIO -> context.scenario
            CREATOR_NOTES -> context.creatorNotes
        }
    }

    private fun entries(profile: TavernProfile, characterStrategy: Int): List<Entry> {
        val card = profile.card["data"] as? JsonObject ?: profile.card
        val cardName = card["name"].text()?.takeIf(String::isNotBlank) ?: "Character"
        val embedded = (card["character_book"] as? JsonObject)
            ?.let { bookEntries(it, "character", "$cardName's Lorebook") }
            .orEmpty()
        val standalone = profile.worldBooks.flatMapIndexed { index, book ->
            bookEntries(book, "world:$index", "World Info ${index + 1}")
        }
        return when (characterStrategy) {
            1 -> embedded.sortedByDescending(Entry::order) + standalone.sortedByDescending(Entry::order)
            2 -> standalone.sortedByDescending(Entry::order) + embedded.sortedByDescending(Entry::order)
            else -> (standalone + embedded).sortedByDescending(Entry::order)
        }
    }

    private fun bookEntries(raw: JsonObject, sourceKey: String, fallbackName: String): List<Entry> {
        val book = if (raw["spec"].text() == "lorebook_v3") {
            raw["data"] as? JsonObject ?: return emptyList()
        } else {
            raw
        }
        val name = book["name"].text()?.takeIf(String::isNotBlank) ?: fallbackName
        return when (val entries = book["entries"]) {
            is JsonArray -> entries.mapIndexedNotNull { index, item ->
                (item as? JsonObject)?.let { parseEntry(it, true, sourceKey, name, index.toString()) }
            }
            is JsonObject -> {
                // JS enumerates canonical integer keys before the remaining keys, regardless of JSON field order.
                entries.entries.sortedBy { (key) ->
                    key.toLongOrNull()?.takeIf { it in 0L..4_294_967_294L && it.toString() == key } ?: Long.MAX_VALUE
                }.mapNotNull { (id, item) ->
                    (item as? JsonObject)?.let { parseEntry(it, false, sourceKey, name, id) }
                }
            }
            else -> emptyList()
        }.distinctBy(Entry::id)
    }

    private fun parseEntry(raw: JsonObject, embedded: Boolean, source: String, name: String, fallbackId: String): Entry {
        val extensions = raw["extensions"] as? JsonObject
        fun field(key: String, extensionKey: String = key): JsonElement? =
            if (embedded) {
                extensions?.get(extensionKey).present() ?: raw[key].present()
            } else {
                raw[key].present() ?: extensions?.get(extensionKey).present()
            }
        fun int(key: String, extension: String = key, default: Int = 0): Int = field(key, extension).int() ?: default
        fun flag(key: String, extension: String = key, default: Boolean = false): Boolean = field(key, extension).bool() ?: default

        val id = raw[if (embedded) "id" else "uid"].text()?.takeIf(String::isNotEmpty) ?: fallbackId
        val primary = raw[if (embedded) "keys" else "key"].strings()
        val filter = field("characterFilter", "character_filter") as? JsonObject
        val (decorators, content) = parseDecorators(raw["content"].text().orEmpty())
        val recursion = field("delayUntilRecursion", "delay_until_recursion")
        val position = field("position")
        return Entry(
            sourceKey = "$source:$id",
            bookName = name,
            id = id,
            fingerprint = 31 * raw.hashCode() + name.hashCode(),
            displayName = raw["comment"].text()?.takeIf(String::isNotBlank) ?: primary.joinToString(", "),
            content = content,
            decorators = decorators,
            primary = primary,
            secondary = raw[if (embedded) "secondary_keys" else "keysecondary"].strings(),
            selective = raw["selective"].bool() ?: !embedded,
            logic = int("selectiveLogic"),
            constant = raw["constant"].bool() == true,
            disabled = if (embedded) raw["enabled"].bool() != true else raw["disable"].bool() == true,
            order = raw[if (embedded) "insertion_order" else "order"].int() ?: 100,
            position = when (position.text()) {
                "before_char" -> Position.BEFORE_CHARACTER
                "after_char" -> Position.AFTER_CHARACTER
                else -> if (position == null) {
                    if (embedded) Position.AFTER_CHARACTER else Position.BEFORE_CHARACTER
                } else {
                    position.int()?.let { Position.entries.getOrNull(it) }
                }
            },
            role = when (int("role")) {
                1 -> MessageRole.USER
                2 -> MessageRole.ASSISTANT
                else -> MessageRole.SYSTEM
            },
            depth = int("depth", default = DEFAULT_DEPTH).coerceAtLeast(0),
            outlet = field("outletName", "outlet_name").text().orEmpty(),
            scanDepth = field("scanDepth", "scan_depth").int(),
            caseSensitive = field("caseSensitive", "case_sensitive").bool(),
            wholeWords = field("matchWholeWords", "match_whole_words").bool(),
            preventRecursion = flag("preventRecursion", "prevent_recursion"),
            excludeRecursion = flag("excludeRecursion", "exclude_recursion"),
            recursionLevel = (recursion.int() ?: if (recursion.bool() == true) 1 else 0).coerceAtLeast(0),
            ignoreBudget = flag("ignoreBudget", "ignore_budget"),
            probability = field("probability").number() ?: 100.0,
            useProbability = flag("useProbability", default = true),
            groups = field("group").text().orEmpty().split(groupSeparator).filter(String::isNotEmpty).distinct(),
            groupOverride = flag("groupOverride", "group_override"),
            groupWeight = field("groupWeight", "group_weight").number()?.coerceAtLeast(0.0) ?: 100.0,
            useGroupScoring = field("useGroupScoring", "use_group_scoring").bool(),
            sticky = int("sticky").coerceAtLeast(0),
            cooldown = int("cooldown").coerceAtLeast(0),
            delay = int("delay").coerceAtLeast(0),
            triggers = field("triggers").strings(),
            characterNames = filter?.get("names").strings(),
            characterTags = filter?.get("tags").strings(),
            excludeCharacters = filter?.get("isExclude").bool() == true,
            scanFields = ScanField.entries.filter { flag(it.field, it.embeddedField) },
        )
    }

    private fun parseDecorators(content: String): Pair<Set<String>, String> {
        if (!content.startsWith("@@")) return emptySet<String>() to content
        val decorators = mutableSetOf<String>()
        val lines = content.split('\n')
        var fallback = false
        for ((index, line) in lines.withIndex()) {
            if (!line.startsWith("@@")) return decorators to lines.drop(index).joinToString("\n")
            val hasFallbackPrefix = line.startsWith("@@@")
            if (hasFallbackPrefix && !fallback) continue
            val value = if (hasFallbackPrefix) line.drop(1) else line
            if (value.startsWith("@@activate") || value.startsWith("@@dont_activate")) {
                decorators += value
                fallback = false
            } else {
                fallback = true
            }
        }
        return decorators to content
    }

    private class TimedEffects(entries: List<Entry>, previous: State, val messageCount: Long) {
        private val byKey = entries.associateBy(Entry::sourceKey)
        private val sticky = previous.sticky.toMutableMap()
        private val cooldown = previous.cooldown.toMutableMap()

        init {
            prune(sticky, Entry::sticky) { entry ->
                if (entry.cooldown > 0) cooldown[entry.sourceKey] = interval(entry, entry.cooldown, protected = true)
            }
            prune(cooldown, Entry::cooldown) {}
        }

        private fun interval(entry: Entry, duration: Int, protected: Boolean = false) =
            Interval(entry.fingerprint, messageCount, messageCount + duration, protected)

        private fun prune(effects: MutableMap<String, Interval>, duration: (Entry) -> Int, ended: (Entry) -> Unit) {
            val iterator = effects.iterator()
            while (iterator.hasNext()) {
                val (key, value) = iterator.next()
                val entry = byKey[key]?.takeIf { it.fingerprint == value.fingerprint }
                if (messageCount <= value.start && !value.protectedUntilAdvance) {
                    iterator.remove()
                } else if (messageCount >= value.end || (entry != null && duration(entry) == 0)) {
                    iterator.remove()
                    if (entry != null && duration(entry) > 0) ended(entry)
                }
            }
        }

        fun isSticky(entry: Entry): Boolean = sticky[entry.sourceKey]?.fingerprint == entry.fingerprint
        fun isOnCooldown(entry: Entry): Boolean = cooldown[entry.sourceKey]?.fingerprint == entry.fingerprint

        fun result(activated: List<Entry>): State {
            for (entry in activated) {
                if (entry.sticky > 0 && !isSticky(entry)) sticky[entry.sourceKey] = interval(entry, entry.sticky)
                if (entry.cooldown > 0 && !isOnCooldown(entry)) cooldown[entry.sourceKey] = interval(entry, entry.cooldown)
            }
            return State(sticky.toMap(), cooldown.toMap())
        }
    }

    private enum class ScanPhase { INITIAL, RECURSION, MIN_ACTIVATIONS }
    private data class Candidate(val entry: Entry, val activation: Activation, val sticky: Boolean)
    private data class Active(val candidate: Candidate, val text: String)

    private class Scan(
        history: List<String>,
        private val context: ScanContext,
        private val settings: Settings,
        private val timed: TimedEffects,
        private val budget: Int,
        private val countTokens: (String) -> Int,
        private val resolve: (String) -> String,
        private val random: () -> Double,
        private val matcher: RegexMatcher,
    ) {
        private val history = history.asReversed().take(MAX_SCAN_DEPTH).map(String::trim)
        private val recursion = mutableListOf<String>()
        private val scanTexts = mutableMapOf<Pair<Int, List<ScanField>>, SearchText>()
        private val activated = linkedMapOf<String, Active>()
        private val failedProbability = mutableSetOf<String>()
        private val tokenText = StringBuilder()
        private var depth = settings.depth
        private var pass = 0
        private var overflow = false

        suspend fun run(entries: List<Entry>): Result {
            if (entries.isEmpty()) return Result(state = timed.result(emptyList()))
            val levels = entries.map(Entry::recursionLevel).filter { it > 0 }.distinct().sorted()
            var levelIndex = 0
            var phase: ScanPhase? = ScanPhase.INITIAL
            while (phase != null && (settings.maxRecursionSteps == 0 || pass < settings.maxRecursionSteps)) {
                pass++
                val current = phase
                val level = levels.getOrElse(levelIndex) { 0 }
                val available = entries.filter { eligible(it, current, level) }
                scanTexts.clear()
                matcher.prefetch(available.asSequence().flatMap { entry ->
                    (entry.primary + entry.secondary).asSequence().mapNotNull { key ->
                        parseRegex(key.trim())?.let { RegexCheck(it, haystack(entry, current)) }
                    }
                })
                val candidates = available.mapNotNull { candidate(it, current) }.sortedByDescending(Candidate::sticky)
                val newText = activate(filterGroups(candidates, current))
                val recursiveEntries = newText.filterNot { it.candidate.entry.preventRecursion }
                val recurseText = recursiveEntries.joinToString("\n", transform = Active::text)
                phase = when {
                    settings.recursive && !overflow && (recursiveEntries.isNotEmpty() ||
                        (current == ScanPhase.MIN_ACTIVATIONS && recursion.isNotEmpty())) -> ScanPhase.RECURSION
                    !overflow && settings.maxRecursionSteps == 0 && activated.size < settings.minActivations &&
                        depth <= history.size && depth < MAX_SCAN_DEPTH &&
                        (settings.minActivationsDepthMax == 0 || depth <= settings.minActivationsDepthMax) -> {
                        depth++
                        ScanPhase.MIN_ACTIVATIONS
                    }
                    levelIndex + 1 < levels.size -> {
                        levelIndex++
                        ScanPhase.RECURSION
                    }
                    else -> null
                }
                if (phase != null && recurseText.isNotEmpty()) recursion += recurseText
            }
            val ordered = activated.values.sortedByDescending { it.candidate.entry.order }
            val positioned = ordered.asReversed().filter { it.candidate.entry.position != Position.OUTLET } +
                ordered.filter { it.candidate.entry.position == Position.OUTLET }
            return Result(
                placements = positioned.mapNotNull { current ->
                    val entry = current.candidate.entry
                    val position = entry.position ?: return@mapNotNull null
                    current.text.takeIf { it.isNotEmpty() && (position != Position.OUTLET || entry.outlet.isNotEmpty()) }?.let {
                        Placement(position, it, entry.depth, entry.role, entry.outlet, entry.id, entry.bookName, entry.order)
                    }
                },
                events = activated.values.map { it.candidate.activation },
                state = timed.result(activated.values.map { it.candidate.entry }),
                budgetExceeded = overflow,
            )
        }

        private fun haystack(entry: Entry, phase: ScanPhase): SearchText {
            val scanDepth = (entry.scanDepth ?: depth).coerceIn(0, MAX_SCAN_DEPTH)
            return scanTexts.getOrPut(scanDepth to entry.scanFields) {
                if (scanDepth == 0) return@getOrPut SearchText("")
                val text = history.take(scanDepth) +
                    entry.scanFields.map { it.text(context) }.filter(String::isNotEmpty) +
                    context.additionalTexts.filter(String::isNotEmpty)
                val parts = if (phase == ScanPhase.MIN_ACTIVATIONS) text else text + recursion
                SearchText(parts.joinToString(SCAN_SEPARATOR, prefix = MATCHER))
            }
        }

        private fun eligible(entry: Entry, phase: ScanPhase, recursionLevel: Int): Boolean {
            if (entry.disabled || entry.sourceKey in activated || entry.sourceKey in failedProbability) return false
            if (entry.triggers.isNotEmpty() && context.generationType !in entry.triggers) return false
            if (entry.characterNames.isNotEmpty() &&
                entry.characterNames.any { it in context.characterNames } == entry.excludeCharacters
            ) return false
            if (entry.characterTags.isNotEmpty() && context.characterTags.isNotEmpty() &&
                entry.characterTags.any { it in context.characterTags } == entry.excludeCharacters
            ) return false
            val sticky = timed.isSticky(entry)
            if (timed.messageCount < entry.delay || (!sticky && timed.isOnCooldown(entry))) return false
            if (!sticky && entry.recursionLevel > 0 &&
                (phase != ScanPhase.RECURSION || entry.recursionLevel > recursionLevel)
            ) return false
            if (!sticky && phase == ScanPhase.RECURSION && settings.recursive && entry.excludeRecursion) return false
            return true
        }

        private suspend fun candidate(entry: Entry, phase: ScanPhase): Candidate? {
            val sticky = timed.isSticky(entry)
            var key: String? = null
            val reason = when {
                "@@activate" in entry.decorators -> Reason.DECORATOR
                "@@dont_activate" in entry.decorators -> return null
                entry.constant -> Reason.CONSTANT
                sticky -> Reason.STICKY
                entry.primary.isEmpty() -> return null
                else -> {
                    val text = haystack(entry, phase)
                    key = entry.primary.firstOrNull { matchResolved(entry, text, it) } ?: return null
                    if (entry.selective && entry.secondary.isNotEmpty()) {
                        val match = when (entry.logic) {
                            0 -> entry.secondary.any { matchResolved(entry, text, it) }
                            1 -> entry.secondary.any { !matchResolved(entry, text, it) }
                            2 -> entry.secondary.none { matchResolved(entry, text, it) }
                            3 -> entry.secondary.all { matchResolved(entry, text, it) }
                            else -> false
                        }
                        if (!match) return null
                    }
                    Reason.KEYWORD
                }
            }
            val evidence = Activation(entry.id, entry.bookName, entry.displayName, entry.position, entry.constant, reason, key, pass)
            return Candidate(entry, evidence, sticky)
        }

        private suspend fun matchResolved(entry: Entry, text: SearchText, key: String): Boolean {
            val keyword = resolve(key).trim()
            return keyword.isNotEmpty() && matches(entry, text, keyword)
        }

        private suspend fun matches(entry: Entry, haystack: SearchText, key: String): Boolean {
            parseRegex(key)?.let { rule ->
                matcher.test(RegexCheck(rule, haystack))?.let { return it }
            }
            val caseSensitive = entry.caseSensitive ?: settings.caseSensitive
            val text = if (caseSensitive) haystack.exact else haystack.folded
            val word = if (caseSensitive) key else key.lowercase(Locale.ROOT)
            return if ((entry.wholeWords ?: settings.matchWholeWords) && word.none(Char::isWhitespace)) {
                text.containsWholeWord(word)
            } else {
                text.contains(word)
            }
        }

        // World Info only treats ASCII letters, digits and underscores as word characters.
        private fun Char.isWordChar() = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9' || this == '_'

        private fun String.containsWholeWord(word: String): Boolean {
            // Group scoring also receives raw keys. Keep regex semantics for zero-width or split code points.
            if (word.isEmpty() || word.first().isLowSurrogate() || word.last().isHighSurrogate()) {
                return Regex("""(?:^|[^A-Za-z0-9_])${Regex.escape(word)}(?:$|[^A-Za-z0-9_])""").containsMatchIn(this)
            }
            var start = indexOf(word)
            while (start >= 0) {
                val end = start + word.length
                if ((start == 0 || !this[start - 1].isWordChar()) && (end == length || !this[end].isWordChar())) {
                    return true
                }
                // A rejected occurrence may overlap a valid one, e.g. "b-b" in "xb-b-b".
                start = indexOf(word, start + 1)
            }
            return false
        }

        private suspend fun score(entry: Entry, phase: ScanPhase): Int {
            val text = haystack(entry, phase)
            val primary = entry.primary.count { matches(entry, text, it) }
            if (entry.primary.isEmpty() || entry.secondary.isEmpty() || (entry.logic != 0 && entry.logic != 3)) return primary
            val secondary = entry.secondary.count { matches(entry, text, it) }
            return if (entry.logic == 0 || secondary == entry.secondary.size) primary + secondary else primary
        }

        private suspend fun filterGroups(candidates: List<Candidate>, phase: ScanPhase): List<Candidate> {
            val groups = linkedMapOf<String, MutableList<Candidate>>()
            for (candidate in candidates) {
                for (name in candidate.entry.groups) groups.getOrPut(name) { mutableListOf() } += candidate
            }
            if (groups.isEmpty()) return candidates
            val live = candidates.toMutableSet()
            for ((name, members) in groups) {
                val available = members.filter { it in live }
                if (available.isEmpty()) continue
                val sticky = available.filter(Candidate::sticky)
                if (sticky.isNotEmpty()) {
                    live.removeAll(available.filterNot(Candidate::sticky).toSet())
                    continue
                }
                if (activated.values.any { name in it.candidate.entry.groups }) {
                    live.removeAll(available.toSet())
                    continue
                }

                val contenders = if (settings.useGroupScoring || available.any { it.entry.useGroupScoring == true }) {
                    val scores = available.associateWith { score(it.entry, phase) }
                    val highest = scores.values.max()
                    available.filter { (it.entry.useGroupScoring ?: settings.useGroupScoring) == false || scores[it] == highest }
                } else {
                    available
                }
                val winner = when {
                    contenders.size <= 1 -> contenders.firstOrNull()
                    else -> contenders.filter { it.entry.groupOverride }.maxByOrNull { it.entry.order }
                        ?: weightedWinner(contenders)
                }
                live.removeAll(available.filterNot { it == winner }.toSet())
            }
            return candidates.filter { it in live }
        }

        private fun weightedWinner(contenders: List<Candidate>): Candidate? {
            val roll = random() * contenders.sumOf { it.entry.groupWeight }
            var weight = 0.0
            return contenders.firstOrNull {
                weight += it.entry.groupWeight
                roll <= weight
            }
        }

        private fun activate(candidates: List<Candidate>): List<Active> {
            val accepted = mutableListOf<Active>()
            for (candidate in candidates) {
                val entry = candidate.entry
                if (overflow && !entry.ignoreBudget) continue
                if (!candidate.sticky && entry.useProbability && entry.probability != 100.0 &&
                    random() * 100 > entry.probability
                ) {
                    failedProbability += entry.sourceKey
                    continue
                }
                val content = resolve(entry.content)
                val previousLength = tokenText.length
                tokenText.append(content).append('\n')
                if (!entry.ignoreBudget && countTokens(tokenText.toString()) >= budget) {
                    tokenText.setLength(previousLength)
                    overflow = true
                    continue
                }
                val active = Active(candidate, content)
                activated[entry.sourceKey] = active
                accepted += active
            }
            return accepted
        }
    }

    private class SearchText(val exact: String) {
        val folded by lazy(LazyThreadSafetyMode.NONE) { exact.lowercase(Locale.ROOT) }
    }

    private data class RegexRule(val pattern: String, val flags: String)
    private data class RegexCheck(val rule: RegexRule, val text: SearchText)

    private fun parseRegex(key: String): RegexRule? {
        val (pattern, flags) = regexEnvelope.matchEntire(key)?.destructured ?: return null
        if (flags.length != flags.toSet().size || unescapedSlash.containsMatchIn(pattern)) return null
        return RegexRule(pattern.replaceFirst("\\/", "/"), flags)
    }

    /** One native ECMAScript runtime per scan, with static keys evaluated in batches. */
    private class RegexMatcher : java.io.Closeable {
        private var runtime: QuickJs? = null
        private val results = mutableMapOf<RegexCheck, Int>()

        suspend fun prefetch(checks: Sequence<RegexCheck>) {
            results.clear()
            for (batch in checks.distinct().chunked(64)) {
                val verdicts = evaluate(batch) ?: continue
                results.putAll(batch.zip(verdicts))
            }
        }

        suspend fun test(check: RegexCheck): Boolean? = when (results.getOrPut(check) {
            evaluate(listOf(check))?.singleOrNull() ?: 0
        }) {
            0 -> false
            1 -> true
            else -> null
        }

        private suspend fun evaluate(batch: List<RegexCheck>): List<Int>? {
            val inputs = batch.map(RegexCheck::text).distinct()
            val indices = inputs.withIndex().associate { (index, text) -> text to index }
            val checks = JsonArray(batch.map { (rule, text) ->
                JsonArray(listOf(JsonPrimitive(indices.getValue(text)), JsonPrimitive(rule.pattern), JsonPrimitive(rule.flags)))
            })
            return try {
                val js = runtime ?: QuickJs.create(Dispatchers.Default).also {
                    it.memoryLimit = 64L * 1024 * 1024
                    it.maxStackSize = 256L * 1024
                    it.evaluationTimeoutMillis = 300L
                    runtime = it
                }
                val text = JsonArray(inputs.map { JsonPrimitive(it.exact) })
                val verdicts = js.evaluate<String>(
                    """
                    (() => {
                        const text = ${text};
                        return JSON.stringify(${checks}.map(([index, pattern, flags]) => {
                            try {
                                return new RegExp(pattern, flags).test(text[index]) ? 1 : 0;
                            } catch {
                                return -1;
                            }
                        }));
                    })()
                    """.trimIndent(),
                )
                (Json.parseToJsonElement(verdicts) as JsonArray).mapNotNull { it.int() }
            } catch (_: QuickJsInterruptedException) {
                null
            } catch (_: QuickJsException) {
                null
            }
        }

        override fun close() {
            runtime?.close()
        }
    }

    private fun JsonElement?.present(): JsonElement? = takeUnless { it == JsonNull }
    private fun JsonElement?.number(): Double? = (this as? JsonPrimitive)?.doubleOrNull?.takeIf(Double::isFinite)
    private fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.contentOrNull
    private fun JsonElement?.int(): Int? = (this as? JsonPrimitive)?.intOrNull
    private fun JsonElement?.bool(): Boolean? = (this as? JsonPrimitive)?.booleanOrNull
    private fun JsonElement?.strings(): List<String> = (this as? JsonArray)?.mapNotNull { it.text() }.orEmpty()
}
