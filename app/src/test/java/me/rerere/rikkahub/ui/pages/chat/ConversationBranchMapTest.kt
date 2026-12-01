package me.rerere.rikkahub.ui.pages.chat

import me.rerere.rikkahub.data.db.entity.ConversationBranchEntity
import me.rerere.rikkahub.data.db.entity.ConversationPathEntity
import me.rerere.rikkahub.data.db.fts.MessageSearchResult
import me.rerere.rikkahub.data.model.Conversation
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

    private fun link(id: String, parent: String?, node: String = id) =
        ConversationPathEntity(id, this.id, parent, node, id, label = id, role = "ASSISTANT")

    private fun end(id: String, tip: String, active: Boolean = false) =
        ConversationBranchEntity(id, this.id, tip, active)
}
