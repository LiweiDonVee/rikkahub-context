package me.rerere.rikkahub.data.repository

import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.entity.ConversationBranchEntity
import me.rerere.rikkahub.data.db.entity.ConversationPathEntity
import me.rerere.rikkahub.utils.replaceLoneSurrogates
import me.rerere.rikkahub.utils.takeWithoutSplittingSurrogates

data class ConversationTree(
    val links: List<ConversationPathEntity>,
    val branches: List<ConversationBranchEntity>,
) {
    private val byId = links.associateBy { it.id }

    fun path(tipId: String?): List<ConversationPathEntity> =
        generateSequence(tipId?.let(byId::get)) { link -> link.parentId?.let(byId::get) }.toList().asReversed()

    fun branchForNode(nodeId: String): ConversationBranchEntity? =
        firstBranchMatching { it.nodeId == nodeId }

    fun branchForMessage(nodeId: String, messageId: String): ConversationBranchEntity? =
        firstBranchMatching { it.nodeId == nodeId && it.messageId == messageId }

    private inline fun firstBranchMatching(matches: (ConversationPathEntity) -> Boolean): ConversationBranchEntity? {
        val seen = hashSetOf<String>()
        for (branch in branches.sortedByDescending { it.active }) {
            var link = branch.tipId?.let(byId::get)
            while (link != null && seen.add(link.id)) {
                if (matches(link)) return branch
                link = link.parentId?.let(byId::get)
            }
        }
        return null
    }

    /** A shared path is assigned to the active branch first, then to the first stored branch that reaches it. */
    fun preferredBranchesByPath(): Map<String, ConversationBranchEntity> = buildMap {
        for (branch in branches.sortedByDescending { it.active }) {
            var link = branch.tipId
            while (link != null && putIfAbsent(link, branch) == null) {
                link = byId[link]?.parentId
            }
        }
    }

    fun reachableLinks(): Set<String> = buildSet {
        branches.forEach { branch ->
            var head = branch.tipId
            while (head != null && add(head)) head = byId[head]?.parentId
        }
    }
}

internal fun UIMessage.branchLabel(): String =
    parts.firstNotNullOfOrNull { part ->
        when (part) {
            is UIMessagePart.Text -> part.text.takeIf { it.isNotBlank() }
            is UIMessagePart.Document -> part.fileName
            else -> null
        }
    }?.takeWithoutSplittingSurrogates(120)?.trim().orEmpty().replaceLoneSurrogates()
