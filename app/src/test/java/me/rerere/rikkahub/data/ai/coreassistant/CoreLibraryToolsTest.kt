package me.rerere.rikkahub.data.ai.coreassistant

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.context.ContextMessageState
import me.rerere.ai.ui.ServerToolMetadata
import me.rerere.ai.ui.ServerToolProtocol
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.CoreTarget
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.coreReadReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import kotlin.uuid.Uuid

class CoreLibraryToolsTest {
    private fun JsonObject.item() = getValue("items").jsonArray.single().jsonObject
    private fun JsonObject.part() = item().getValue("parts").jsonArray.single().jsonObject

    @Test
    fun implicitReadUsesOnlyTheIncludedReferenceOfTheLatestUser() {
        val target = CoreTarget(Uuid.random(), "branch", Uuid.random(), "draft")
        val user = UIMessage.user("edit").copy(parts = listOf(target.asPart(), UIMessagePart.Text("edit")))
        fun chat(vararg items: UIMessage) = Conversation(
            assistantId = CORE_ASSISTANT_ID,
            messageNodes = items.map { MessageNode.of(it) },
        )
        assertEquals(target, chat(user, UIMessage.assistant("reading")).coreReadReference(target.messageId.toString()))
        assertEquals(null, chat(user).coreReadReference(Uuid.random().toString()))
        assertEquals(null, chat(user, UIMessage.user(target.label)).coreReadReference(null))
        assertEquals(
            null,
            chat(user.copy(contextState = ContextMessageState(excludedParts = setOf(0)))).coreReadReference(null)
        )
        assertEquals(null, chat(user.copy(contextState = ContextMessageState(excluded = true))).coreReadReference(null))
    }

    @Test
    fun selectedPathOnlyAndExactContinuationAtASurrogateBoundary() {
        val other = UIMessage.user("UNSELECTED")
        val text = "x".repeat(399) + "🐢tail"
        val selected = UIMessage.user(text)
        val node = MessageNode(messages = listOf(other, selected), selectIndex = 1)
        val path = Conversation(
            assistantId = Uuid.random(),
            messageNodes = listOf(node, MessageNode.of(UIMessage.assistant("next"))),
        )
        val first = libraryMessages(path, "branch", buildJsonObject { put("limit", 1) })
        assertEquals(JsonPrimitive("branch"), first["branch_id"])
        assertEquals(JsonPrimitive(node.id.toString()), first.item()["node_id"])
        assertEquals(JsonPrimitive(selected.id.toString()), first.item()["message_id"])
        assertEquals(JsonPrimitive(1), first["next_offset"])
        assertFalse(first.toString().contains("UNSELECTED"))
        val tail = libraryMessages(path, "branch", buildJsonObject {
            put("message_id", selected.id.toString())
            put("part_index", 0)
            put("char_offset", first.part().getValue("next_char_offset"))
        })
        assertEquals(
            text,
            first.part().getValue("text").jsonPrimitive.content + tail.part().getValue("text").jsonPrimitive.content
        )
        assertThrows(IllegalArgumentException::class.java) {
            libraryMessages(path, "branch", buildJsonObject { put("message_id", other.id.toString()) })
        }
    }

    @Test
    fun explicitResultAndSearchIndicesDoNotExposeReplayOrUnselectedFields() {
        val tool = UIMessagePart.Tool(
            toolCallId = "a",
            toolName = "test",
            input = "{}",
            output = List(6) { UIMessagePart.Text("result-$it") },
            metadata = buildJsonObject { put("signature", "PRIVATE") },
        )
        val search = UIMessagePart.ServerTool(
            toolCallId = "b",
            toolName = "search",
            status = ServerToolStatus.COMPLETED,
            output = Json.parseToJsonElement(
                """{"queries":["q"],"results":[{"title":"title"}],"signature":"PRIVATE"}"""
            ),
            metadata = ServerToolMetadata(protocol = ServerToolProtocol.DEEPSEEK_EXPORT).toMetadata(),
        )
        val message = UIMessage.assistant("").copy(
            parts = listOf(tool, search),
            contextState = ContextMessageState(
                excludedParts = setOf(0),
                originalParts = listOf(UIMessagePart.Text("PRIVATE"))
            ),
        )
        val path = Conversation(assistantId = Uuid.random(), messageNodes = listOf(MessageNode.of(message)))
        val all = libraryMessages(path, null, buildJsonObject {})
        assertFalse(all.toString().contains("PRIVATE"))
        val local = libraryMessages(path, null, buildJsonObject {
            put("message_id", message.id.toString())
            put("part_index", 0)
            put("result_index", 5)
        }).part()
        assertEquals(JsonPrimitive(true), local["excluded"])
        val output = local.getValue("output").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(5), output["result_index"])
        assertEquals(JsonPrimitive("result-5"), output["text"])
        val web = libraryMessages(path, null, buildJsonObject {
            put("message_id", message.id.toString())
            put("part_index", 1)
            put("field_index", 1)
        }).part().getValue("web_search_fields").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(1), web["field_index"])
        assertEquals(JsonPrimitive("title"), web["value"])
    }
}
