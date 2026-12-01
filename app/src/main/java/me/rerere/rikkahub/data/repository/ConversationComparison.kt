package me.rerere.rikkahub.data.repository

import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.db.entity.ContextRequestSummary

internal data class BranchComparison(
    val first: ComparedBranch,
    val second: ComparedBranch,
)

internal data class ComparedBranch(
    val replies: Map<String, UIMessage>,
    val decisions: List<BranchDecision>,
    val requests: List<ContextRequestSummary>,
)

internal data class BranchDecision(val question: String, val answer: String?)
