package me.rerere.rikkahub.data.tavern

import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.TavernProfile
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import kotlin.random.Random

internal class TavernCharacterFields(profile: TavernProfile, chatMetadata: JsonObject? = null) {
    val card = profile.card.tavernObject("data") ?: profile.card
    val extensions = card.tavernObject("extensions")
    private val persona = profile.persona?.tavernObject("data") ?: profile.persona
    private val personaDescriptor = persona?.tavernObject("description") ?: persona
    val characterName = card.tavernString("name").orEmpty().ifBlank { "Character" }
    val personaName = persona?.tavernString("name").orEmpty().ifBlank { "User" }
    val personaDescription = personaDescriptor?.tavernString("description")?.trim().orEmpty()
    val personaPosition = personaDescriptor?.tavernInt("position") ?: 0
    val personaDepth = (personaDescriptor?.tavernInt("depth") ?: 4).coerceAtLeast(0)
    val personaRole = personaDescriptor?.tavernRole("role") ?: MessageRole.SYSTEM
    val description = card.tavernString("description")?.trim().orEmpty()
    val personality = card.tavernString("personality")?.trim().orEmpty()
    val scenario = chatMetadata?.tavernString("scenario")?.trim()?.takeIf(String::isNotEmpty)
        ?: card.tavernString("scenario")?.trim().orEmpty()
    val examples = chatMetadata?.tavernString("mes_example")?.trim()?.takeIf(String::isNotEmpty)
        ?: card.tavernString("mes_example")?.trim().orEmpty()
    val systemPrompt = chatMetadata?.tavernString("system_prompt")?.trim()?.takeIf(String::isNotEmpty)
        ?: card.tavernString("system_prompt")?.trim().orEmpty()
    val postHistory = card.tavernString("post_history_instructions")?.trim().orEmpty()
    val creatorNotes = card.tavernString("creator_notes")?.trim().orEmpty()
    val depthPrompt = extensions?.tavernObject("depth_prompt") ?: JsonObject(emptyMap())
}

/** Evaluates the profile and chat macros without writing to the transcript. */
internal class TavernMacros(
    private val fields: TavernCharacterFields,
    messages: List<UIMessage> = emptyList(),
    generation: TavernGenerationSettings = TavernGenerationSettings(),
    promptBudget: Int? = null,
    sessionId: String? = null,
    modelName: String? = null,
) {
    private val history = messages.filter { !it.isSynthetic }
    private val now = ZonedDateTime.now()
    private val pickSeed = sessionId?.hashCode() ?: history.firstOrNull()?.id?.hashCode() ?: 0
    private val persona = fields.personaName
    private val character = fields.characterName
    private val values = mapOf(
        "user" to persona,
        "char" to character,
        "charifnotgroup" to character,
        "group" to character,
        "groupnotmuted" to character,
        "notchar" to persona,
        "description" to fields.description,
        "personality" to fields.personality,
        "scenario" to fields.scenario,
        "persona" to fields.personaDescription,
        "mesexamples" to fields.examples,
        "mesexamplesraw" to fields.examples,
        "charprompt" to fields.systemPrompt,
        "charinstruction" to fields.postHistory,
        "charjailbreak" to fields.postHistory,
        "chardepthprompt" to fields.depthPrompt.tavernString("prompt").orEmpty(),
        "creatornotes" to fields.creatorNotes,
        "charversion" to fields.card.tavernString("character_version").orEmpty(),
        "char_version" to fields.card.tavernString("character_version").orEmpty(),
        "firstmessage" to fields.card.tavernString("first_mes").orEmpty(),
        "model" to modelName.orEmpty(),
        "lastmessage" to history.lastOrNull().tavernText(),
        "lastmessageid" to history.lastIndex.takeIf { it >= 0 }?.toString().orEmpty(),
        "lastusermessage" to history.lastOrNull { it.role == MessageRole.USER }.tavernText(),
        "lastcharmessage" to history.lastOrNull { it.role == MessageRole.ASSISTANT }.tavernText(),
        "input" to "",
        "firstdisplayedmessageid" to if (history.isEmpty()) "" else "0",
        "allchatrange" to if (history.isEmpty()) "" else "0-" + history.lastIndex,
        "maxprompt" to promptBudget?.toString().orEmpty(),
        "maxprompttokens" to promptBudget?.toString().orEmpty(),
        "maxcontext" to generation.maxContext?.toString().orEmpty(),
        "maxcontexttokens" to generation.maxContext?.toString().orEmpty(),
        "maxresponse" to generation.maxTokens?.toString().orEmpty(),
        "maxresponsetokens" to generation.maxTokens?.toString().orEmpty(),
        "time" to now.format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)),
        "date" to now.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG)),
        "weekday" to now.format(DateTimeFormatter.ofPattern("EEEE")),
        "isotime" to now.format(DateTimeFormatter.ofPattern("HH:mm")),
        "isodate" to now.toLocalDate().toString(),
    )
    private val literalValues = setOf(
        "user", "char", "charifnotgroup", "group", "notchar", "groupnotmuted",
        "lastmessage", "lastusermessage", "lastcharmessage", "model",
    )
    private val missing = linkedSetOf<String>()
    val unexpanded: Set<String> get() = missing.toSet()
    var outlets: Map<String, String> = emptyMap()

    fun expand(source: String, original: String = "", escapeValue: (String) -> String = { it }): String =
        expand(source, original, escapeValue, emptySet())

    private fun expand(
        source: String,
        original: String,
        escapeValue: (String) -> String,
        expanding: Set<String>,
    ): String {
        val legacy = legacyNames.replace(source) { match ->
            escapeValue(if (match.groupValues[1].equals("user", true)) persona else character)
        }
        return tokens.replace(trim.replace(comments.replace(legacy, ""), "")) { match ->
            val token = match.groupValues[1].trim()
            val separator = token.indexOfFirst { it == ':' || it.isWhitespace() }
            val key = (if (separator < 0) token else token.substring(0, separator)).lowercase(Locale.ROOT)
            val arguments = if (separator < 0) "" else token.substring(separator).trimStart(':', ' ')
            val value = when (key) {
                "original" -> original
                "outlet" -> outlets[arguments.trim()].orEmpty()
                "newline" -> "\n".repeat(arguments.repetition())
                "space" -> " ".repeat(arguments.repetition())
                "noop" -> ""
                "random", "pick" -> choose(key, arguments, source, match.range.first)
                "roll" -> roll(arguments)
                "reverse" -> arguments.reversed()
                else -> values[key]
            }
            if (value == null || key in expanding || expanding.size >= values.size) {
                missing += key
                match.value
            } else {
                val expanded = if (key in values && key !in literalValues) {
                    expand(value, original, { it }, expanding + key)
                } else {
                    value
                }
                escapeValue(expanded)
            }
        }
    }

    private fun choose(key: String, content: String, source: String, offset: Int): String {
        val choices = if ("::" in
            content) {
            content.split("::")
        } else {
            comma.split(content).map { it.trim().replace("\\,", ",") }
        }
        if (choices.size <= 1) return choices.firstOrNull().orEmpty()
        val random = if (key == "pick") Random((pickSeed * 31 + source.hashCode()) * 31 + offset) else Random.Default
        return choices[random.nextInt(choices.size)]
    }

    private fun roll(expression: String): String? {
        val match = dice.matchEntire(expression.trim()) ?: return null
        val count = match.groupValues[1].ifEmpty { "1" }.toIntOrNull()?.takeIf { it in 1..1000 } ?: return null
        val sides = match.groupValues[2].toIntOrNull()?.takeIf { it in 1..1_000_000 } ?: return null
        val modifier = match.groupValues[3].removePrefix("+").toIntOrNull() ?: 0
        return ((1..count).sumOf { Random.nextInt(1, sides + 1).toLong() } + modifier).toString()
    }

    private fun String.repetition(): Int = toIntOrNull()?.coerceIn(0, 4096) ?: 1

    companion object {
        private val legacyNames = Regex("<(user|bot|char|charifnotgroup|group)>", RegexOption.IGNORE_CASE)
        private val tokens = Regex("""\{\{([^\{\}]+)\}\}""")
        private val comments = Regex("""\{\{//[\s\S]*?\}\}""")
        private val trim = Regex("""(?:\r?\n)*\{\{trim\}\}(?:\r?\n)*""", RegexOption.IGNORE_CASE)
        private val comma = Regex("""(?<!\\),""")
        private val dice = Regex("""(\d*)[dD](\d+)([+-]\d+)?""")
    }
}

internal fun UIMessage?.tavernText(): String =
    this?.parts?.filterIsInstance<UIMessagePart.Text>()?.joinToString("\n") { it.text }.orEmpty()
