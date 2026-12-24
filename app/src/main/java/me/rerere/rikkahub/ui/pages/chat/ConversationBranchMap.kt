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
    // The tree already walks each shared prefix once, with the active endpoint first.
    private val preferred = tree.preferredBranchesByPath()
    private val active = tree.branches.firstOrNull { it.active }
    private val links = if (tree.branches.isEmpty()) {
        var parent: String? = null
        val root = conversation.id.toString()
        conversation.messageNodes.map { node ->
            val message = node.currentMessage
            ConversationPathEntity(
                message.contextKey,
                root,
                parent,
                node.id.toString(),
                message.contextKey,
                message.branchLabel(),
                message.role.name,
            ).also { parent = it.id }
        }
    } else {
        tree.links.filter { it.id in preferred }
    }
    private val children = HashMap<String?, ArrayList<ConversationPathEntity>>(links.size)
    private val tips = HashMap<String, ConversationPathEntity>()
    private val headIds = tree.branches.mapTo(hashSetOf()) { it.tipId }
    private val armPreviews = HashMap<String, String>()
    private val parentFirst = ArrayList<ConversationPathEntity>(links.size)

    // The compact view only needs to know where versions exist. Construct the complete
    // node lookup on demand for full-text hits outside the visible paths.
    private val versioned = buildSet {
        for (node in conversation.messageNodes) if (node.messages.size > 1) add(node.id.toString())
    }
    private val nodes by lazy { conversation.messageNodes.associateBy { it.id.toString() } }

    init {
        for (link in links) {
            children.getOrPut(link.parentId) { ArrayList(1) }.add(link)
            if (link.id in headIds) tips[link.id] = link
        }
        // Walk a whole single-child stretch at once. Only endpoints need a preview;
        // keep the traversal order, not one string map entry for every ancestor.
        val pending = ArrayDeque<ConversationPathEntity>()
        if (headIds.isNotEmpty()) children[null]?.let { pending.addAll(it) }
        while (pending.isNotEmpty()) {
            var link = pending.removeLast()
            var first = ""
            while (true) {
                parentFirst.add(link)
                if (first.isBlank()) first = link.label
                val next = children[link.id].orEmpty()
                if (link.id in headIds) {
                    armPreviews[link.id] = first
                } else if (next.size == 1) {
                    link = next[0]
                    continue
                }
                pending.addAll(next)
                break
            }
        }
    }

    val endpoints = tree.branches.mapIndexed { index, branch ->
        BranchMapEndpoint(branch, index + 1, tips[branch.tipId], armPreviews[branch.tipId].orEmpty())
    }
    private val endings = endpoints.groupBy { it.branch.tipId }

    private val endpointOrder = compareByDescending<BranchMapEndpoint> { it.branch.active }.thenBy { it.number }

    // Each unbranched stretch shares one set of choices.
    // Search only needs the count for a fork. Expanding every fork up front is quadratic on a deep tree.
    private val branchesByLink by lazy {
        HashMap<String, List<BranchMapEndpoint>>(parentFirst.size * 4 / 3 + 1).apply {
            for (i in parentFirst.indices.reversed()) {
                val id = parentFirst[i].id
                val tips = endings[id].orEmpty()
                val next = children[id].orEmpty()
                val choices = when {
                    next.isEmpty() -> if (tips.size < 2) tips else tips.sortedWith(endpointOrder)
                    tips.isEmpty() && next.size == 1 -> getValue(next.first().id)
                    else -> BranchChoices(id, tips.size + next.sumOf { getValue(it.id).size })
                }
                put(id, choices)
            }
        }
    }

    private inner class BranchChoices(val id: String, override val size: Int) : AbstractList<BranchMapEndpoint>() {
        private val sorted by lazy {
            val pending = ArrayDeque<String>()
            pending.add(id)
            val result = ArrayList<BranchMapEndpoint>(size)
            while (pending.isNotEmpty()) {
                val current = pending.removeLast()
                result.addAll(endings[current].orEmpty())
                children[current]?.forEach { pending.add(it.id) }
            }
            result.sortWith(endpointOrder)
            result
        }

        override fun get(index: Int) = sorted[index]
    }

    fun branchesAt(link: ConversationPathEntity): List<BranchMapEndpoint> =
        if (endpoints.isEmpty()) emptyList() else branchesByLink[link.id].orEmpty()

    // A snapshot is immutable. Index its labels once, preserving link order even if a
    // message has different labels on two paths. Never cache a query or its FTS results.
    private val search by lazy { SearchIndex() }

    private inner class SearchIndex {
        val byMessage = HashMap<Pair<String, String>, SearchMessage>(links.size * 4 / 3 + 1)
        val labels = links.map { link ->
            val key = link.nodeId to link.messageId
            val existing = byMessage[key]
            val message = if (existing == null) {
                SearchMessage(byMessage.size, link).also { byMessage[key] = it }
            } else {
                existing.addPath(link)
                existing
            }
            val match = BranchMapMatch(link.nodeId, link.messageId, link.label, link.role, branches = branchesAt(link))
            SearchLabel(message, link.label.searchFold(), match)
        }
    }

    private inner class SearchMessage(val position: Int, val first: ConversationPathEntity) {
        var paths: MutableList<ConversationPathEntity>? = null
            private set

        fun addPath(link: ConversationPathEntity) {
            val group = paths ?: arrayListOf(first).also { paths = it }
            group.add(link)
        }

        // The common case is a single link, even if the link belongs to many endpoints.
        fun branches(): List<BranchMapEndpoint> {
            val group = paths ?: return branchesAt(first)
            return group.flatMap { branchesAt(it) }.distinctBy { it.number }.sortedWith(endpointOrder)
        }
    }

    private class SearchLabel(
        val message: SearchMessage,
        val folded: String,
        val match: BranchMapMatch,
    ) {
        fun contains(term: String, foldedTerm: String?): Boolean =
            if (foldedTerm != null) {
                folded.contains(foldedTerm)
            } else {
                match.snippet.contains(term) || match.snippet.contains(term, ignoreCase = true)
            }
    }

    fun matches(term: String, hits: List<MessageSearchResult>): List<BranchMapMatch> {
        val index = search
        val foldedTerm = if (term.any(Char::isSurrogate)) null else term.searchFold()
        // Before full-text results arrive, unique links are already in final order.
        // Only a shared message with multiple links needs deduplication.
        if (hits.isEmpty() && index.byMessage.size == index.labels.size) {
            val result = ArrayList<BranchMapMatch>()
            for (label in index.labels) {
                if (label.contains(term, foldedTerm)) result.add(label.match)
            }
            return result
        }
        val seen = BooleanArray(index.byMessage.size)
        val fullText = linkedMapOf<Pair<String, String>, BranchMapMatch>()
        for (hit in hits) {
            val key = hit.nodeId to hit.messageId
            val message = index.byMessage[key]
            if (message != null) {
                seen[message.position] = true
                fullText[key] = BranchMapMatch(
                    hit.nodeId,
                    hit.messageId,
                    hit.snippet.aroundMatch(term),
                    message.first.role,
                    branches = message.branches(),
                )
            } else {
                val node = nodes[hit.nodeId] ?: continue
                val versionIndex = node.messages.indexOfFirst { it.id.toString() == hit.messageId }
                val version = node.messages.getOrNull(versionIndex) ?: continue
                fullText[key] = BranchMapMatch(
                    hit.nodeId,
                    hit.messageId,
                    hit.snippet.aroundMatch(term),
                    version.role.name,
                    versionIndex,
                )
            }
        }

        val result = ArrayList(fullText.values)
        for (label in index.labels) {
            val message = label.message
            if (seen[message.position] || !label.contains(term, foldedTerm)) continue
            seen[message.position] = true
            val match = label.match
            result.add(if (message.paths == null) match else match.copy(branches = message.branches()))
        }
        return result
    }

    fun rows(showMessages: Boolean): List<BranchMapRow> {
        fun isActive(link: ConversationPathEntity) = endpoints.isEmpty() || preferred[link.id] === active
        fun childLinks(id: String?) = children[id].orEmpty().map { start ->
            var link = start
            var skipped = 0
            // The first parent may be a fork. Every following parent was just
            // checked to have exactly one child and no terminating branch.
            if (!showMessages && endpoints.size > 1 && id != null && id !in headIds && children[id]?.size == 1) {
                while (link.id !in headIds && link.nodeId !in versioned) {
                    link = children[link.id]?.singleOrNull() ?: break
                    skipped++
                }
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

// Match Kotlin's per-character ignoreCase comparison without whole-string expansions
// (e.g. dotted I). Supplementary search terms use the platform matcher instead.
private fun String.searchFold(): String {
    var changed: CharArray? = null
    for (i in indices) {
        val ch = this[i]
        val folded = when {
            ch in 'A'..'Z' -> ch + 32
            ch.code < 128 -> continue
            else -> ch.uppercaseChar().lowercaseChar()
        }
        if (folded != ch) {
            if (changed == null) changed = toCharArray()
            changed[i] = folded
        }
    }
    return changed?.concatToString() ?: this
}

private fun String.aroundMatch(term: String): String {
    val marker = indexOf("[$term]", ignoreCase = true).takeIf { it >= 0 } ?: indexOf('[')
    if (marker <= 28) return this
    val start = marker - 28
    val wordBoundary = indexOf(' ', start).takeIf { it in start until marker }
    return "…" + substring(wordBoundary?.plus(1) ?: start)
}
