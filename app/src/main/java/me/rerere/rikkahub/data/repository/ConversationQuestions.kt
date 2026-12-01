package me.rerere.rikkahub.data.repository

import kotlinx.datetime.LocalDateTime
import me.rerere.rikkahub.data.ai.tools.local.AskUserQuestion
import kotlin.uuid.Uuid

internal data class ConversationQuestion(
    val nodeId: Uuid,
    val messageId: Uuid,
    val partIndex: Int,
    val question: AskUserQuestion,
    val answer: String?,
    val createdAt: LocalDateTime,
    val branchNumber: Int?,
    val active: Boolean,
) {
    val canLocate: Boolean get() = active || branchNumber != null

    fun matches(term: String): Boolean =
        question.prompt.contains(term, ignoreCase = true) ||
            question.options.any { it.contains(term, ignoreCase = true) } ||
            answer?.contains(term, ignoreCase = true) == true
}
