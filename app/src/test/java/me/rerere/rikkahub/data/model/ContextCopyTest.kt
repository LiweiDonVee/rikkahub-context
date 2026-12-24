package me.rerere.rikkahub.data.model

import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class ContextCopyTest {
    @Test
    fun completedCallsKeepTheirOwnResultsAndGetDistinctCopiedIds() {
        val batch = Uuid.random()
        val one = UIMessagePart.Tool("reused", "lookup", """{"place":"A"}""", listOf(UIMessagePart.Text("one")), toolBatchId = batch)
        val two = one.copy(input = """{"place":"B"}""", output = listOf(UIMessagePart.Text("two")), toolBatchId = Uuid.random())
        val pending = UIMessagePart.Tool("unresolved", "lookup", "{}")
        val message = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(one, two, pending))
        val source = conversation(message)
        val preview = source.prepareContextCopy(setOf(message.id), "original")
        assertEquals(1, preview.omittedToolItems)
        assertEquals(listOf(one, two), preview.messages.single().getTools())
        val draft = preview.preparedMessages.single()
        val copied = preview.materialize { error("No attachments") }.single()
        assertEquals(draft, copied)
        assertTrue(copied.contextState.manualToolExecution)
        assertNotEquals(message.id, copied.id)
        assertEquals(2, copied.getTools().map { it.toolCallId }.toSet().size)
        assertTrue(copied.getTools().all { it.toolCallId != "reused" && it.isExecuted })
        assertEquals(listOf(one.output, two.output), copied.getTools().map { it.output })
        assertEquals(listOf(one, two, pending), source.currentMessages.single().parts)
    }

    @Suppress("DEPRECATION")
    @Test
    fun legacyPairsUseSelectedAdjacentResultsWithoutCopyingStandaloneToolMessages() {
        val call = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(
            UIMessagePart.Text("cached lookup"),
            UIMessagePart.ToolCall("legacy", "lookup", "{}"),
        ))
        val result = UIMessage(role = MessageRole.TOOL, parts = listOf(
            UIMessagePart.ToolResult("legacy", "lookup", JsonPrimitive("cached value"), JsonPrimitive("{}")),
        ))
        val source = conversation(call, result)
        val paired = source.prepareContextCopy(setOf(call.id, result.id), "original")
        assertEquals(0, paired.omittedToolItems)
        assertEquals(MessageRole.ASSISTANT, paired.messages.single().role)
        assertTrue(paired.messages.single().getTools().single().isExecuted)
        assertEquals(setOf(call.id.toString(), result.id.toString()),
            paired.messages.single().contextState.sources.map { it.messageId }.toSet())

        val callOnly = source.prepareContextCopy(setOf(call.id), "original")
        assertEquals(1, callOnly.omittedToolItems)
        assertEquals("cached lookup", callOnly.messages.single().toText())
        assertTrue(callOnly.messages.single().getTools().isEmpty())

        val resultOnly = source.prepareContextCopy(setOf(result.id), "merged")
        assertEquals(1, resultOnly.omittedToolItems)
        assertTrue(resultOnly.messages.isEmpty())
    }

    @Suppress("DEPRECATION")
    @Test
    fun aLegacyResultCannotCloseACallAcrossAnUnselectedTurn() {
        val first = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.ToolCall("shared", "lookup", "{}")))
        val next = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.ToolCall("shared", "lookup", "{}")))
        val result = UIMessage(role = MessageRole.TOOL, parts = listOf(UIMessagePart.ToolResult("shared", "lookup", JsonPrimitive(42), JsonPrimitive("{}"))))
        val preview = conversation(first, UIMessage.user("new request"), next, result)
            .prepareContextCopy(setOf(first.id, result.id), "original")
        assertTrue(preview.messages.isEmpty())
        assertEquals(2, preview.omittedToolItems)
    }

    private fun conversation(vararg messages: UIMessage) =
        Conversation.ofId(Uuid.random(), messages = messages.map { MessageNode.of(it) })
}
