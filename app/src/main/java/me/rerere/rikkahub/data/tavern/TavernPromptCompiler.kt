package me.rerere.rikkahub.data.tavern

import kotlinx.serialization.json.JsonObject
import me.rerere.ai.context.ContextExclusion
import me.rerere.ai.context.hasOpaqueState
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.TavernProfile
import me.rerere.rikkahub.data.tavern.TavernWorldInfo.Position
import kotlin.uuid.Uuid

data class TavernPrompt(
    val messages: List<UIMessage>,
    val settings: TavernGenerationSettings,
    val evidence: TavernPromptEvidence,
    val worldResult: TavernWorldInfo.Result,
)

data class TavernPromptEvidence(
    val components: List<TavernPromptComponent>,
    val worldInfo: List<TavernWorldInfo.Activation>,
    val excludedMessageIds: List<Uuid>,
    val estimatedTokens: Int,
    val skippedPresetEntries: List<String> = emptyList(),
    val unexpandedMacros: Set<String> = emptySet(),
    val failedRegexScripts: Set<String> = emptySet(),
    val worldBudgetExceeded: Boolean = false,
    val historicalToolExclusions: List<ContextExclusion> = emptyList(),
)

data class TavernPromptComponent(
    val identifier: String,
    val messageId: Uuid,
    val depth: Int? = null,
)

/** Builds request-only prompt rows around the selected Context history. */
object TavernPromptCompiler {
    fun generationSettings(
        profile: TavernProfile
    ): TavernGenerationSettings = TavernPreset(profile.preset).generationSettings()

    fun renderGreeting(profile: TavernProfile, text: String): String = TavernMacros(
        TavernCharacterFields(profile)
    ).expand(text)

    suspend fun compile(
        profile: TavernProfile,
        messages: List<UIMessage>,
        systemPrompt: String,
        tokenBudget: Int? = null,
        sessionId: String? = null,
        modelName: String? = null,
        supportsCompletionNames: Boolean = true,
        generationType: String = "normal",
        worldState: TavernWorldInfo.State = TavernWorldInfo.State(),
        outputReserve: Int? = null,
        frozenWorldInfo: TavernWorldInfo.Result? = null,
        worldMessageCount: Int? = null,
        chatMetadata: JsonObject? = null,
        toolTurnHistory: List<UIMessage> = messages,
    ): TavernPrompt {
        val fields = TavernCharacterFields(profile, chatMetadata)
        val preset = TavernPreset(profile.preset)
        val settings = preset.generationSettings()
        val history = if (settings.functionCalling == true && settings.stripOldToolCalls) {
            projectTavernToolHistory(messages, toolTurnHistory)
        } else {
            TavernToolHistory(messages)
        }
        val contextLimit = listOfNotNull(tokenBudget, settings.maxContext).minOrNull()
        val reserve = (settings.maxTokens ?: outputReserve ?: 0).coerceAtLeast(0)
        val available = contextLimit?.let { (it.coerceAtLeast(0) - reserve).coerceAtLeast(0) } ?: Int.MAX_VALUE
        val macros =
            TavernMacros(
                fields,
                history.messages,
                settings,
                available.takeUnless { it == Int.MAX_VALUE },
                sessionId,
                modelName
            )
        val regex = TavernRegex(fields, preset, macros)
        val prepared =
            transformMessages(expandGreeting(history.messages, fields, macros), regex, TavernRegexPhase.PROMPT)
        val world = frozenWorldInfo ?: activateWorld(
            profile, prepared, fields, macros, regex, available, generationType, worldState, worldMessageCount,
        )
        macros.outlets = world.outlets

        val assembly = TavernPromptAssembly(
            fields,
            preset,
            world,
            macros,
            supportsCompletionNames,
            generationType,
            chatMetadata
        )
            .build(prepared, systemPrompt, available)
        return TavernPrompt(
            messages = assembly.rows.map { it.message },
            settings = settings.copy(stopSequences = settings.stopSequences.map { macros.expand(it) }),
            evidence = TavernPromptEvidence(
                components = assembly.rows.flatMap { row ->
                    row.sources.map { (id, depth) -> TavernPromptComponent(id, row.message.id, depth) }
                },
                worldInfo = world.events,
                excludedMessageIds = assembly.excludedIds,
                estimatedTokens = assembly.rows.sumOf { estimateMessageTokens(it.message) } + 3,
                skippedPresetEntries = assembly.skippedEntries,
                unexpandedMacros = macros.unexpanded,
                failedRegexScripts = regex.failedScripts,
                worldBudgetExceeded = world.budgetExceeded,
                historicalToolExclusions = history.exclusions,
            ),
            worldResult = world,
        )
    }

    private suspend fun activateWorld(
        profile: TavernProfile,
        history: List<UIMessage>,
        fields: TavernCharacterFields,
        macros: TavernMacros,
        regex: TavernRegex,
        available: Int,
        generationType: String,
        worldState: TavernWorldInfo.State,
        messageCount: Int?,
    ): TavernWorldInfo.Result {
        val scanHistory = history.filter { !it.isSynthetic && it.role in dialogueRoles }
        val includeNames = TavernWorldInfo.includeNames(profile)
        val scan = TavernWorldInfo.activate(
            profile = profile,
            history = scanHistory.map { message ->
                val text = message.tavernText()
                if (includeNames) speaker(message, fields) + ": " + text else text
            },
            context = TavernWorldInfo.ScanContext(
                personaDescription = macros.expand(fields.personaDescription),
                characterDescription = macros.expand(fields.description),
                characterPersonality = macros.expand(fields.personality),
                characterDepthPrompt = macros.expand(fields.depthPrompt.tavernString("prompt").orEmpty()),
                scenario = macros.expand(fields.scenario),
                creatorNotes = macros.expand(fields.creatorNotes),
                generationType = generationType,
                characterNames = setOf(fields.characterName),
                characterTags = fields.card.tavernStrings("tags").toSet(),
            ),
            maxContextTokens = available,
            countTokens = ::estimateTextTokens,
            resolve = { macros.expand(it) },
            state = worldState,
            messageCount = messageCount ?: scanHistory.size,
        )
        val loreTexts = regex.apply(
            scan.placements.map { placement ->
                val depth = placement.depth.takeIf { placement.position == Position.AT_DEPTH }
                TavernRegexText(placement.text, TavernRegexPlacement.WORLD_INFO, depth)
            },
            TavernRegexPhase.PROMPT,
        )
        return scan.copy(placements = scan.placements.zip(loreTexts).map { (placement, text) ->
            placement.copy(text = text)
        })
    }

    suspend fun transformStoredMessage(
        profile: TavernProfile,
        message: UIMessage,
        isEdit: Boolean = false,
    ): UIMessage = transform(profile, message, TavernRegexPhase.STORED, isEdit)

    suspend fun transformDisplayMessage(profile: TavernProfile, message: UIMessage, depth: Int? = null): UIMessage =
        transform(profile, message, TavernRegexPhase.DISPLAY, displayDepth = depth)

    fun hasDisplayRegex(profile: TavernProfile): Boolean {
        val fields = TavernCharacterFields(profile)
        val preset = TavernPreset(profile.preset)
        return (preset.document.tavernObject("extensions")?.tavernObjects("regex_scripts").orEmpty() +
            fields.extensions?.tavernObjects("regex_scripts").orEmpty())
            .any { it.tavernBool("markdownOnly") == true && it.tavernBool("disabled") != true }
    }

    private suspend fun transform(
        profile: TavernProfile,
        message: UIMessage,
        phase: TavernRegexPhase,
        isEdit: Boolean = false,
        displayDepth: Int? = null,
    ): UIMessage {
        val fields = TavernCharacterFields(profile)
        val regex = TavernRegex(fields, TavernPreset(profile.preset), TavernMacros(fields, listOf(message)))
        return transformMessages(listOf(message), regex, phase, isEdit, displayDepth).single()
    }

    private fun expandGreeting(
        messages: List<UIMessage>,
        fields: TavernCharacterFields,
        macros: TavernMacros,
    ): List<UIMessage> {
        val index = messages.indexOfFirst { !it.isSynthetic && it.role in dialogueRoles }
        if (index < 0 || messages[index].role != MessageRole.ASSISTANT) return messages
        val greetings = (listOfNotNull(fields.card.tavernString("first_mes")) +
            fields.card.tavernStrings("alternate_greetings")).map(String::trim)
        val greeting = messages[index].parts.singleOrNull() as? UIMessagePart.Text ?: return messages
        if (greeting.text.trim() !in greetings) return messages
        return messages.toMutableList().also {
            it[index] =
                messages[index].copy(parts = listOf(greeting.copy(text = macros.expand(greeting.text))))
        }
    }

    private data class RegexPart(val message: Int, val part: Int, val target: TavernRegexText)

    private suspend fun transformMessages(
        history: List<UIMessage>,
        regex: TavernRegex,
        phase: TavernRegexPhase,
        isEdit: Boolean = false,
        displayDepth: Int? = null,
    ): List<UIMessage> {
        if (!regex.hasRules) return history
        var remaining = history.count(UIMessage::isTavernDepthAnchor)
        val targets = history.flatMapIndexed { index, message ->
            if (!message.isTavernDepthAnchor()) return@flatMapIndexed emptyList()
            remaining--
            if (message.role !in dialogueRoles) return@flatMapIndexed emptyList()
            val placement = if (message.role ==
                MessageRole.USER) {
                TavernRegexPlacement.USER_INPUT
            } else {
                TavernRegexPlacement.AI_OUTPUT
            }
            val depth = when (phase) {
                TavernRegexPhase.PROMPT -> remaining
                TavernRegexPhase.DISPLAY -> displayDepth
                TavernRegexPhase.STORED -> null
            }
            message.parts.mapIndexedNotNull { partIndex, part ->
                val target = when {
                    part is UIMessagePart.Text -> TavernRegexText(part.text, placement, depth)
                    part is UIMessagePart.Reasoning && (phase == TavernRegexPhase.DISPLAY || !hasOpaqueState(part)) ->
                        TavernRegexText(part.reasoning, TavernRegexPlacement.REASONING, depth)
                    else -> null
                }
                target?.let { RegexPart(index, partIndex, it) }
            }
        }
        val transformedByMessage = targets.zip(regex.apply(targets.map { it.target }, phase, isEdit))
            .filter { (part, value) -> part.target.text != value }.groupBy { (part) -> part.message }
        return history.mapIndexed { index, message ->
            val changes = transformedByMessage[index] ?: return@mapIndexed message
            val parts = message.parts.toMutableList()
            for ((target, text) in changes) {
                parts[target.part] = when (val part = parts[target.part]) {
                    is UIMessagePart.Text -> part.copy(text = text)
                    is UIMessagePart.Reasoning -> part.copy(reasoning = text)
                    else -> part
                }
            }
            message.copy(parts = parts)
        }
    }
}

internal val dialogueRoles = setOf(MessageRole.USER, MessageRole.ASSISTANT)

internal fun UIMessage.isTavernDepthAnchor(): Boolean =
    !isSynthetic && !isContextCheckpoint && !isNoticeOnly && role != MessageRole.SYSTEM

internal fun speaker(message: UIMessage, fields: TavernCharacterFields): String =
    message.tavernSource?.record?.tavernString("name")?.takeIf { it.isNotBlank() }
        ?: if (message.role == MessageRole.USER) fields.personaName else fields.characterName

internal fun estimateTextTokens(text: String): Int {
    val ascii = text.count { it.code < 0x80 }
    // Provider tokenizers differ. Count each non-ASCII code unit conservatively for mixed scripts.
    return text.length - ascii + (ascii + 3) / 4
}

internal fun estimateMessageTokens(message: UIMessage): Int =
    4 + message.parts.sumOf { part -> estimatePartTokens(part) }

private fun estimatePartTokens(part: UIMessagePart): Int = when (part) {
    is UIMessagePart.Text -> estimateTextTokens(part.text)
    is UIMessagePart.Reasoning -> estimateTextTokens(part.reasoning)
    is UIMessagePart.Tool -> estimateTextTokens(part.toolName) + estimateTextTokens(part.input) +
        part.output.sumOf(::estimatePartTokens) + 8
    is UIMessagePart.Image, is UIMessagePart.Audio, is UIMessagePart.Video -> 256
    else -> 0
}
