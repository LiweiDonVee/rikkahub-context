package me.rerere.rikkahub.data.ai.coreassistant

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.NodeFavoriteTarget
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FavoriteRepository
import me.rerere.rikkahub.service.ChatService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class CoreFavoriteToolsIntegrationTest {
    @Test
    fun favoriteInactiveAndSharedNodesWithoutSwitchingPathsAndRemoveExpiredEntry() = runBlocking {
        val koin = GlobalContext.get()
        val repo = koin.get<ConversationRepository>()
        val service = koin.get<ChatService>()
        val favorites = koin.get<FavoriteRepository>()
        val tool = coreFavoriteTool(service, repo, favorites)
        assertEquals("rikka_favorite", tool.name)
        val root = UIMessage.user("first version")
        val revision = UIMessage.user("active version")
        val tail = UIMessage.assistant("").copy(parts = listOf(
            UIMessagePart.Text(
                "x".repeat(230) + " unique-needle",
                metadata = buildJsonObject { put("signature", "SECRET") }
            ),
            UIMessagePart.Image("https://example.invalid/SECRET"),
        ))
        val chat = Conversation(
            assistantId = Uuid.random(),
            title = "Synthetic favorites",
            messageNodes = listOf(MessageNode.of(root), MessageNode.of(tail)),
        )
        val id = chat.id
        suspend fun call(
            action: String,
            message: Uuid? = null,
            branch: String? = null,
            node: Uuid? = null,
            query: String? = null,
            offset: Int = 0,
        ): JsonObject {
            val args = buildJsonObject {
                put("action", action)
                put("conversation_id", id.toString())
                message?.let { put("message_id", it.toString()) }
                branch?.let { put("branch_id", it) }
                node?.let { put("node_id", it.toString()) }
                query?.let { put("query", it) }
                if (action == "list") {
                    put("limit", 1)
                    put("offset", offset)
                }
            }
            assertEquals(action != "list", tool.needsApproval(args))
            val text = (tool.execute(args).single() as UIMessagePart.Text).text
            assertFalse(text.contains("SECRET"))
            return Json.parseToJsonElement(text).jsonObject
        }
        fun JsonObject.row() = getValue("items").jsonArray.single().jsonObject
        try {
            repo.insertConversation(chat)
            repo.createConversationBranch(id, root.id) { revision }
            val tree = repo.getConversationTree(id)
            val active = tree.branches.single { it.active }.id
            val other = tree.branches.single { !it.active }.id
            val tailNode = chat.messageNodes.last().id
            assertTrue(runCatching { call("add", tail.id, active) }.exceptionOrNull() is IllegalArgumentException)
            assertFalse(favorites.isNodeFavorited(id, tailNode))
            assertEquals(JsonPrimitive(other), call("add", tail.id)["branch_id"])
            assertEquals(JsonPrimitive(false), call("add", tail.id, other)["changed"])
            assertTrue(favorites.isNodeFavorited(id, tailNode))
            val found = call("list", query = "UNIQUE-NEEDLE").row()
            assertEquals(JsonPrimitive(other), found["branch_id"])
            assertEquals(JsonPrimitive(tail.id.toString()), found["message_id"])
            assertEquals(JsonPrimitive(false), found["active"])
            assertEquals(JsonPrimitive(tailNode.toString()), found["node_id"])
            assertTrue(found.toString().contains("unique-needle"))
            call("add", root.id, other)
            assertEquals(JsonPrimitive(false), call("add", revision.id, active)["changed"])
            val shared = call("list", query = "active version").row()
            assertEquals(JsonPrimitive(active), shared["branch_id"])
            assertEquals(JsonPrimitive(revision.id.toString()), shared["message_id"])
            val page = call("list")
            assertEquals(JsonPrimitive(1), page["next_offset"])
            val next = call("list", offset = 1)
            assertFalse(next.containsKey("next_offset"))
            assertEquals(
                setOf(found["node_id"], shared["node_id"]),
                setOf(page.row()["node_id"], next.row()["node_id"])
            )
            val missing = MessageNode.of(UIMessage.user("expired favorite"))
            favorites.addNodeFavorite(NodeFavoriteTarget(id, chat.title, missing.id, missing))
            val stale = call("list", query = "expired").row()
            assertEquals(JsonPrimitive(false), stale["available"])
            assertTrue(favorites.isNodeFavorited(id, missing.id))
            assertEquals(JsonPrimitive(true), call("remove", node = missing.id)["changed"])
            assertFalse(favorites.isNodeFavorited(id, missing.id))
            call("remove", revision.id)
            call("remove", tail.id, other)
            assertTrue(call("list").getValue("items").jsonArray.isEmpty())
            assertEquals(tree, repo.getConversationTree(id))
            assertEquals(listOf(revision), repo.getConversationById(id)?.currentMessages)
            assertEquals(listOf(root, tail), repo.getBranchConversation(id, other)?.currentMessages)
        } finally {
            service.deleteConversation(id)
        }
    }
}
