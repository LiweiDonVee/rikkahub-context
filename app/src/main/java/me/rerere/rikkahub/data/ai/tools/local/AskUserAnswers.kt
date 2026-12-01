package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.utils.JsonInstant

internal data class AskUserQuestion(
    val id: String,
    val prompt: String,
    val options: List<String>,
    val multi: Boolean,
)

@Serializable
internal data class AskUserReply(
    val text: String = "",
    val selections: List<String> = emptyList(),
    val legacyMultiText: Boolean = false,
) {
    fun result(question: AskUserQuestion): String =
        if (question.multi && selections.isNotEmpty()) {
            (selections + listOfNotNull(text.takeIf { it.isNotBlank() })).joinToString(", ")
        } else {
            text
        }

    fun toggle(question: AskUserQuestion, option: String): AskUserReply = when {
        !question.multi -> AskUserReply(text = option)
        option in selections -> copy(selections = selections - option)
        else -> AskUserReply(
            text = if (legacyMultiText) "" else text,
            selections = selections + option,
        )
    }
}

internal fun UIMessagePart.Tool.askUserQuestions(): List<AskUserQuestion> {
    if (toolName != ASK_USER_TOOL_NAME) return emptyList()
    val questions = (inputAsJson() as? JsonObject)?.get("questions") as? JsonArray ?: return emptyList()
    val parsed = questions.map { item ->
        val q = item as? JsonObject ?: return emptyList()
        val id = (q["id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: return emptyList()
        val prompt = (q["question"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: return emptyList()
        val options = (q["options"] as? JsonArray).orEmpty().mapNotNull {
            (it as? JsonPrimitive)?.contentOrNull
        }.distinct()
        AskUserQuestion(id, prompt, options, (q["selection_type"] as? JsonPrimitive)?.contentOrNull == "multi")
    }
    return parsed.takeIf { list -> list.distinctBy { it.id }.size == list.size }.orEmpty()
}

/** The persisted tool result is the value the provider sees. Approval is a fallback while results are pending. */
internal fun UIMessagePart.Tool.savedAskUserAnswerText(): String =
    if (isExecuted) {
        output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
    } else {
        (approvalState as? ToolApprovalState.Answered)?.answer.orEmpty()
    }

internal fun UIMessagePart.Tool.savedAskUserAnswers(): Map<String, String> =
    parseAskUserAnswers(savedAskUserAnswerText()).orEmpty()

internal fun parseAskUserAnswers(body: String): Map<String, String>? {
    val obj = runCatching { JsonInstant.parseToJsonElement(body) as? JsonObject }.getOrNull()
    val answers = obj?.get("answers") as? JsonObject ?: return null
    return answers.mapNotNull { (key, value) ->
        (value as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.let { key to it }
    }.toMap()
}

internal fun List<AskUserQuestion>.askUserAnswer(draft: Map<String, AskUserReply>): ToolApprovalState.Answered {
    val chosen = associate { it.id to draft[it.id].orEmpty() }
    val payload = buildJsonObject {
        put("answers", buildJsonObject {
            for (question in this@askUserAnswer) put(question.id, chosen.getValue(question.id).result(question))
        })
    }
    return ToolApprovalState.Answered(
        answer = payload.toString(),
        askUserForm = JsonInstant.encodeToJsonElement(
            chosen.mapValues { (_, reply) -> reply.copy(legacyMultiText = false) }
        ) as JsonObject,
    )
}

internal fun UIMessagePart.Tool.askUserDraft(questions: List<AskUserQuestion>): Map<String, AskUserReply> {
    val saved = savedAskUserAnswers()
    val stored = (approvalState as? ToolApprovalState.Answered)?.askUserForm?.let { form ->
        runCatching { JsonInstant.decodeFromString<Map<String, AskUserReply>>(form.toString()) }.getOrNull()
    }.orEmpty()
    return questions.associate { question ->
        val answer = saved[question.id].orEmpty()
        val structured = stored[question.id]?.takeIf { reply ->
            reply.result(question) == answer && reply.selections.all { it in question.options }
        }
        question.id to (structured ?: AskUserReply(
            text = answer,
            legacyMultiText = question.multi && question.options.isNotEmpty() && answer.isNotEmpty(),
        ))
    }
}

internal fun AskUserReply?.orEmpty(): AskUserReply = this ?: AskUserReply()
