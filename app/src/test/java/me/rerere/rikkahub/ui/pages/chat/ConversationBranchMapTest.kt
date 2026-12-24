package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.db.entity.ConversationBranchEntity
import me.rerere.rikkahub.data.db.entity.ConversationPathEntity
import me.rerere.rikkahub.data.db.fts.MessageSearchResult
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.repository.ConversationTree
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import kotlin.uuid.Uuid

class ConversationBranchMapTest {
    private val conversation = Conversation.ofId(Uuid.random())
    private val id = conversation.id.toString()

    @Test
    fun compactGraphKeepsForksAndEveryEndpointIncludingIdenticalTips() {
        val start = link("start", null)
        val middle = link("middle", "start")
        val fork = link("fork", "middle")
        val first = link("first", "fork")
        val second = link("second", "fork")
        val finish = link("finish", "second")
        val orphan = link("orphan", "fork")
        val branches = listOf(
            end("original", "first"),
            end("also_at_first", "first"),
            end("current", "finish", true),
            end("stopped_at_fork", "fork"),
        )
        val map = ConversationBranchMap(
            ConversationTree(listOf(start, middle, fork, first, second, finish, orphan), branches),
            conversation,
        )

        val rows = map.rows(showMessages = false)
        assertFalse(rows.any { it.link == orphan || it.link == middle })
        assertTrue(map.rows(showMessages = true).any { it.link == middle })
        val junction = rows.single { it.link == fork && it.endpoint == null }
        assertTrue(junction.fork)
        assertEquals(1, junction.skipped)
        assertEquals(setOf(1, 2, 3, 4), rows.mapNotNull { it.endpoint?.number }.toSet())
        assertEquals(listOf(3, 1, 2, 4), map.branchesAt(start).map { it.number })
        assertEquals(listOf(1, 2), map.branchesAt(first).map { it.number })
        val current = rows.single { it.endpoint?.branch?.active == true }
        assertEquals(1, current.depth)
        assertEquals("second", current.endpoint?.firstPreview)
        assertTrue(0 in current.continuingLanes)
        assertFalse(map.branchesAt(second).any { it.number == 4 })
    }

    @Test
    fun compactRowsKeepVersionSelectorsAndRestartPreviewAfterAStoppingBranch() {
        val version = MessageNode(messages = listOf(UIMessage.user("old"), UIMessage.user("latest")))
        val root = link("root", null)
        val versions = link("versions", "root", version.id.toString())
        val stop = link("stop", "versions")
        val blank = link("blank", "stop").copy(label = "  ")
        val tail = link("tail", "blank")
        val graph = ConversationBranchMap(
            ConversationTree(
                listOf(stop, blank, tail, versions, root),
                listOf(end("short", "stop"), end("long", "tail", true)),
            ),
            conversation.copy(messageNodes = listOf(version)),
        )

        assertEquals(listOf("root", "tail"), graph.endpoints.map { it.firstPreview })
        val rows = graph.rows(showMessages = false)
        assertTrue(rows.single { it.link == versions }.active)
        assertEquals(listOf(2, 1), graph.branchesAt(versions).map { it.number })
        assertEquals(listOf(2), graph.branchesAt(blank).map { it.number })
        assertEquals(2, rows.count { it.endpoint != null })
    }

    @Test
    fun searchDistinguishesSelectedVersionsOfOneMessageNode() {
        val start = link("start", null)
        val blue = link("blue", "start", "reply")
        val green = link("green", "start", "reply")
        val map = ConversationBranchMap(
            ConversationTree(listOf(start, blue, green), listOf(end("older", "blue"), end("active", "green", true))),
            conversation,
        )
        val matches = map.matches(
            "target",
            listOf(
                MessageSearchResult(
                    "reply",
                    "blue",
                    id,
                    "",
                    Instant.EPOCH,
                    "Earlier evidence. ".repeat(9) + "older [target]"
                ),
                MessageSearchResult("reply", "green", id, "", Instant.EPOCH, "newer [target]"),
            ),
        )
        assertEquals(listOf("blue", "green"), matches.map { it.messageId })
        assertTrue(matches.first().snippet.indexOf("[target]") in 0..29)
        assertEquals(listOf(1, 2), matches.map { it.branches.single().number })
    }

    @Test
    fun searchSharesChoicesAcrossLongArmsAndCombinesRepeatedLinksInBranchOrder() {
        val trunk = link("trunk", null)
        val shared = link("shared", "trunk")
        val left = link("left", "shared", "copy").copy(messageId = "same", label = "copy")
        val right = left.copy(id = "right")
        val tree = ConversationTree(
            listOf(left, right, shared, trunk),
            listOf(end("a", "left"), end("b", "shared"), end("c", "right", true), end("d", "left")),
        )
        val map = ConversationBranchMap(tree, conversation)
        assertEquals(listOf(3, 1, 4), map.matches("copy", emptyList()).single().branches.map { it.number })
        assertEquals(listOf(3, 1, 2, 4), map.matches("trunk", emptyList()).single().branches.map { it.number })
        assertTrue(map.branchesAt(trunk) === map.branchesAt(shared))
        assertEquals("c", tree.branchForMessage("copy", "same")?.id)
        assertEquals("c", tree.branchForNode("shared")?.id)
        assertEquals(null, tree.branchForNode("missing"))
    }

    @Test
    fun changedQueriesKeepFullTextPriorityVersionAndFirstMatchingLinkOrder() {
        val old = UIMessage.user("old")
        val node = MessageNode(messages = listOf(UIMessage.user("current"), old))
        val first = link("first", null).copy(label = "Alpha")
        val middle = link("middle", null).copy(label = "Beta")
        val last = first.copy(id = "last", label = "Beta copy")
        val tree = ConversationTree(
            listOf(first, middle, last),
            listOf(end("a", "first"), end("b", "middle"), end("c", "last", true)),
        )
        val map = ConversationBranchMap(tree, conversation.copy(messageNodes = listOf(node)))

        val beta = map.matches("bEtA", emptyList())
        assertEquals(listOf("Beta", "Beta copy"), beta.map { it.snippet })
        assertEquals(listOf(3, 1), beta.last().branches.map { it.number })
        val hit = MessageSearchResult("first", "first", id, "", Instant.EPOCH, "[a] full")
        val oldHit = hit.copy(nodeId = node.id.toString(), messageId = old.id.toString(), snippet = "[a] old")
        val mixed = map.matches("a", listOf(hit, oldHit, hit.copy(snippet = "[a] updated")))
        assertEquals(listOf("[a] updated", "[a] old", "Beta"), mixed.map { it.snippet })
        assertEquals(listOf(3, 1), mixed.first().branches.map { it.number })
        assertEquals(1, mixed[1].versionIndex)
        assertTrue(mixed[1].branches.isEmpty())
        assertEquals("Alpha", map.matches("ALP", emptyList()).single().snippet)
        assertTrue(map.matches("unmatched", emptyList()).isEmpty())
        assertEquals(beta, map.matches("beta", emptyList()))
    }

    @Test
    fun changingTermsOnDeepTreePreserveUnicodeCaseMatchingAndForkCounts() {
        val links = List(2048) { n ->
            link(n.toString(), if (n == 0) null else (n - 1).toString())
                .copy(label = if (n % 2 == 0) "Item $n" else "\u0130tem 分支 $n Σά 🌿 𐐀")
        }
        val tips = links.mapIndexed { n, link -> end("b$n", link.id, n == links.lastIndex) }
        val map = ConversationBranchMap(ConversationTree(links, tips), conversation)
        for (term in listOf("it", "ITEM", "\u0131tem", "分支", "ITem 分支", "ςΆ", "🌿", "𐐨", "Item 42", "none")) {
            val expected = links.filter { it.label.contains(term, ignoreCase = true) }
            val matches = map.matches(term, emptyList())
            assertEquals(expected.map { it.id }, matches.map { it.messageId })
            assertEquals(expected.map { links.size - it.id.toInt() }, matches.map { it.branches.size })
        }
    }

    private fun link(id: String, parent: String?, node: String = id) =
        ConversationPathEntity(id, this.id, parent, node, id, label = id, role = "ASSISTANT")

    private fun end(id: String, tip: String, active: Boolean = false) =
        ConversationBranchEntity(id, this.id, tip, active)
}
