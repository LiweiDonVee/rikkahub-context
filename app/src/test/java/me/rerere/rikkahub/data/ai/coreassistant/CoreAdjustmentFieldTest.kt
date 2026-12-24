package me.rerere.rikkahub.data.ai.coreassistant

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.context.isUserAuthored
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class CoreAdjustmentFieldTest {
    private val signature = buildJsonObject { put("signature", "private") }
    private val image = UIMessagePart.Image("data:image/png;base64,synthetic")
    private val tool = UIMessagePart.Tool(
        "call",
        "lookup",
        "{}",
        output = listOf(UIMessagePart.Text("first"), image, UIMessagePart.Text("last")),
        metadata = signature,
    )

    @Test
    fun completedToolUsesActualOutputIndicesAndAppliesAllChangesTogether() {
        val pending = tool.copy(toolCallId = "pending", output = emptyList(), approvalState = ToolApprovalState.Pending)
        val message = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(pending, tool))
        val fields = message.adjustmentFields()
        assertEquals(listOf(0, 0, 2), fields.map { it.subIndex })
        assertTrue(fields.all { it.partIndex == 1 })
        val (input, first, last) = fields
        val args = """{"value":1}"""
        val parts = message.adjustedParts(mapOf(input to args, first to "A", last to "B"))
        assertSame(pending, parts.first())
        assertEquals(
            tool.copy(input = args, output = listOf(UIMessagePart.Text("A"), image, UIMessagePart.Text("B"))),
            parts.last()
        )
        assertThrows(IllegalArgumentException::class.java) { message.adjustedParts(mapOf(input to "[]")) }
    }

    @Test
    fun draftFieldsRejectForeignOrStaleChangesAndExcludeOpaqueOnlyReasoning() {
        val text = UIMessagePart.Text("draft")
        val thought = UIMessagePart.Reasoning("visible", metadata = signature)
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(image, thought.copy(reasoning = ""), text, thought),
        )
        val fields = message.adjustmentFields()
        assertEquals(listOf("draft", "visible"), fields.map { it.text })
        assertTrue(fields.none { "private" in it.label || "visible" in it.label || "draft" in it.label })
        val (body, reasoning) = fields
        val changed = message.adjustedParts(mapOf(body to "edited", reasoning to "new"))
        assertEquals(text.copy(text = "edited"), changed[2])
        assertTrue((changed[3] as UIMessagePart.Reasoning).isUserAuthored)
        assertEquals("draft", text.text)
        listOf(body.copy(messageId = Uuid.random()), body.copy(partIndex = 0), body.copy(text = "old")).forEach {
            assertThrows(IllegalArgumentException::class.java) {
                message.adjustedParts(mapOf(
                    it to "bad",
                    reasoning to "new"
                ))
            }
        }
    }

    @Test
    fun searchChangesPreserveUnknownKeysAndDoNotExposeCitationIds() {
        val payload = """{"items":[{"title":"old","id":"private","extra":2}]}"""
        val local = tool.copy(
            toolName = "search_web",
            input = """{"query":"local"}""",
            output = listOf(UIMessagePart.Text(payload))
        )
        val server = UIMessagePart.ServerTool(
            "server",
            "web_search",
            input = buildJsonObject { put("query", "server") },
            output = buildJsonObject {
                put("snippet", "result")
                put("extra", "private")
            },
            status = ServerToolStatus.COMPLETED,
        )
        val running = server.copy(status = ServerToolStatus.IN_PROGRESS)
        val message = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(local, server, running))
        val fields = message.adjustmentFields()
        assertTrue(fields.all { it.kind == CoreAdjustmentKind.Search && it.partIndex < 2 && "private" !in it.text })
        val changes = listOf("local", "old", "server", "result").associate { value ->
            fields.single { it.text == value } to "$value!"
        }
        val parts = message.adjustedParts(changes)
        val edited = parts[0] as UIMessagePart.Tool
        assertEquals("""{"query":"local!"}""", edited.input)
        assertEquals(payload.replace("old", "old!"), (edited.output.single() as UIMessagePart.Text).text)
        assertEquals(buildJsonObject { put("query", "server!") }, (parts[1] as UIMessagePart.ServerTool).input)
        assertEquals(buildJsonObject {
            put("snippet", "result!")
            put("extra", "private")
        }, (parts[1] as UIMessagePart.ServerTool).output)
        assertSame(running, parts[2])
    }
}
