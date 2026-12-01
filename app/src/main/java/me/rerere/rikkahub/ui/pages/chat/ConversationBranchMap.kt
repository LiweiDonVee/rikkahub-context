package me.rerere.rikkahub.ui.pages.chat

import me.rerere.rikkahub.data.db.entity.ConversationBranchEntity
import me.rerere.rikkahub.data.db.entity.ConversationPathEntity
import me.rerere.rikkahub.data.db.fts.MessageSearchResult
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.ConversationTree
import me.rerere.rikkahub.data.repository.branchLabel

internal const val MAX_VISIBLE_BRANCH_DEPTH = 4

internal data class BranchMapEndpoint(
    val branch: ConversationBranchEntity,
    val number: Int,
    val tip: ConversationPathEntity?,
    val firstPreview: String,
)

internal data class BranchMapRow(
    val link: ConversationPathEntity?,
    val endpoint: BranchMapEndpoint?,
    val depth: Int,
    val parentDepth: Int?,
    val continuingLanes: Set<Int>,
    val skipped: Int,
    val active: Boolean,
    val hasChildren: Boolean,
    val fork: Boolean,
) {
    val key: String get() = endpoint?.let { "branch:${it.branch.id}" }
        ?: link?.let { "message:${it.id}" } ?: "root"
}

internal data class BranchMapMatch(
    val nodeId: String,
    val messageId: String,
    val snippet: String,
    val role: String,
    val versionIndex: Int? = null,
    val branches: List<BranchMapEndpoint> = emptyList(),
) {
    val key: Pair<String, String> get() = nodeId to messageId
}

/** A projection of the persisted paths. Message nodes can have several distinct links. */
internal class ConversationBranchMap(tree: ConversationTree, conversation: Conversation) {
    private val reachable = tree.reachableLinks()
    private val links = if (tree.branches.isEmpty()) {
        var parent: String? = null
        conversation.messageNodes.map { node ->
            val message = node.currentMessage
            ConversationPathEntity(
                message.id.toString(),
                conversation.id.toString(),
                parent,
                node.id.toString(),
                message.id.toString(),
                message.branchLabel(),
                message.role.name,
            ).also { parent = it.id }
        }
    } else {
        tree.links.filter { it.id in reachable }
    }
    private val children = links.groupBy { it.parentId }
    private val linksByMessage = links.groupBy { it.nodeId to it.messageId }
    private val activeLinks = tree.path(tree.branches.firstOrNull { it.active }?.tipId).mapTo(hashSetOf()) { it.id }
    private val nodes = conversation.messageNodes.associateBy { it.id.toString() }
    private val byId = links.associateBy { it.id }
    private val headCounts = tree.branches.groupingBy { it.tipId }.eachCount()
    private fun armCount(id: String) = children[id].orEmpty().size + (headCounts[id] ?: 0)
    private val armPreviews = buildMap<String, String> {
        val remaining = ArrayDeque(children[null].orEmpty())
        while (remaining.isNotEmpty()) {
            val link = remaining.removeFirst()
            val previous = link.parentId?.takeIf { armCount(it) == 1 }?.let { get(it) }.orEmpty()
            put(link.id, previous.ifBlank { link.label })
            remaining.addAll(children[link.id].orEmpty())
        }
    }
    val endpoints = tree.branches.mapIndexed { index, branch ->
        BranchMapEndpoint(branch, index + 1, byId[branch.tipId], armPreviews[branch.tipId].orEmpty())
    }
    private val endings = endpoints.groupBy { it.branch.tipId }

    fun branchesAt(link: ConversationPathEntity): List<BranchMapEndpoint> = branchesAt(listOf(link))

    private fun branchesAt(matches: List<ConversationPathEntity>): List<BranchMapEndpoint> {
        val pending = ArrayDeque(matches)
        val result = linkedSetOf<BranchMapEndpoint>()
        val visited = hashSetOf<String>()
        while (pending.isNotEmpty()) {
            val link = pending.removeLast()
            if (visited.add(link.id)) {
                result.addAll(endings[link.id].orEmpty())
                pending.addAll(children[link.id].orEmpty())
            }
        }
        return result.sortedWith(compareByDescending<BranchMapEndpoint> { it.branch.active }.thenBy { it.number })
    }

    fun matches(term: String, hits: List<MessageSearchResult>): List<BranchMapMatch> {
        val matches = linkedMapOf<Pair<String, String>, BranchMapMatch>()
        for (hit in hits) {
            val link = linksByMessage[hit.nodeId to hit.messageId]?.firstOrNull()
            if (link != null) {
                val match = BranchMapMatch(hit.nodeId, hit.messageId, hit.snippet.aroundMatch(term), link.role)
                matches[match.key] = match
            } else {
                val node = nodes[hit.nodeId] ?: continue
                val index = node.messages.indexOfFirst { it.id.toString() == hit.messageId }
                val version = node.messages.getOrNull(index) ?: continue
                val match =
                    BranchMapMatch(hit.nodeId, hit.messageId, hit.snippet.aroundMatch(term), version.role.name, index)
                matches[match.key] = match
            }
        }
        for (link in links) {
            if (link.label.contains(term, ignoreCase = true)) {
                val match = BranchMapMatch(link.nodeId, link.messageId, link.label, link.role)
                matches.putIfAbsent(match.key, match)
            }
        }
        return matches.values.map { it.copy(branches = branchesAt(linksByMessage[it.key].orEmpty())) }
    }

    fun rows(showMessages: Boolean): List<BranchMapRow> {
        fun isActive(link: ConversationPathEntity) = endpoints.isEmpty() || link.id in activeLinks
        fun childLinks(id: String?) = children[id].orEmpty().map { start ->
            var link = start
            var skipped = 0
            while (!showMessages && endpoints.size > 1 && link.parentId?.let(::armCount) == 1 &&
                armCount(link.id) == 1 && endings[link.id].isNullOrEmpty() &&
                (nodes[link.nodeId]?.messages?.size ?: 0) <= 1
            ) {
                link = children.getValue(link.id).single()
                skipped++
            }
            val endpoint = endings[link.id]?.singleOrNull()?.takeIf { children[link.id].isNullOrEmpty() }
            GraphNode(link, endpoint, isActive(link), skipped)
        }
        fun branchLeaves(id: String?) = endings[id].orEmpty().map { GraphNode(it.tip, it, it.branch.active) }
        fun graphChildren(node: GraphNode): List<GraphNode> {
            if (node.endpoint != null) return emptyList()
            val id = node.link?.id
            return (childLinks(id) + branchLeaves(id)).sortedByDescending { it.active }
        }

        val root = GraphNode(null, null, true)
        val roots = graphChildren(root)
        val pending = ArrayDeque<GraphFrame>()
        if (roots.size > 1) {
            pending.add(GraphFrame(root))
        } else {
            roots.singleOrNull()?.let { pending.add(GraphFrame(it)) }
        }
        return buildList {
            while (pending.isNotEmpty()) {
                val frame = pending.removeLast()
                val node = frame.node
                val children = graphChildren(node)
                add(
                    BranchMapRow(node.link, node.endpoint, frame.depth, frame.parentDepth, frame.continuingLanes,
                        node.skipped, node.active, children.isNotEmpty(), children.size > 1),
                )
                val childDepth = frame.depth + if (children.size > 1) 1 else 0
                for (index in children.indices.reversed()) {
                    val rails = if (index <
                        children.lastIndex) {
                        frame.continuingLanes + frame.depth.coerceAtMost(MAX_VISIBLE_BRANCH_DEPTH)
                    } else {
                        frame.continuingLanes
                    }
                    pending.add(GraphFrame(children[index], childDepth, frame.depth, rails))
                }
            }
        }
    }

    private data class GraphNode(
        val link: ConversationPathEntity?,
        val endpoint: BranchMapEndpoint?,
        val active: Boolean,
        val skipped: Int = 0,
    )

    private data class GraphFrame(
        val node: GraphNode,
        val depth: Int = 0,
        val parentDepth: Int? = null,
        val continuingLanes: Set<Int> = emptySet(),
    )
}

private fun String.aroundMatch(term: String): String {
    val marker = indexOf("[$term]", ignoreCase = true).takeIf { it >= 0 } ?: indexOf('[')
    if (marker <= 28) return this
    val start = marker - 28
    val wordBoundary = indexOf(' ', start).takeIf { it in start until marker }
    return "…" + substring(wordBoundary?.plus(1) ?: start)
}
