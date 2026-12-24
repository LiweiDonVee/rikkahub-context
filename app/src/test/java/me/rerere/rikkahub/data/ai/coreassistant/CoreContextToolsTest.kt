package me.rerere.rikkahub.data.ai.coreassistant

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.context.ContextMessageState
import me.rerere.ai.context.isUserAuthored
import me.rerere.ai.context.restoreContextOriginal
import me.rerere.ai.context.saveContextDraft
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ServerToolMetadata
import me.rerere.ai.ui.ServerToolProtocol
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class CoreContextToolsTest {
    private fun UIMessage.edit(args: String) =
        saveContextDraft(coreEditedParts(Json.parseToJsonElement(args).jsonObject))

    private val metadata = buildJsonObject { put("signature", "stale") }

    @Test
    fun literalReplacementPreservesSurroundingTextAndChecksTheLiveMatch() {
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Reasoning("keep"), UIMessagePart.Text("🐦 A[1] / 蟹 / A[2]。")),
        )
        val replace = """{"action":"replace_text","old_text":"A[1]","text":"B[2]"}"""
        val changed = message.edit(replace)
        assertEquals("🐦 B[2] / 蟹 / A[2]。", (changed.parts[1] as UIMessagePart.Text).text)
        assertEquals(message.parts[0], changed.parts[0])
        assertEquals(message.parts, changed.restoreContextOriginal().parts)
        assertTrue(runCatching { changed.edit(replace) }.isFailure)
        assertTrue(runCatching { UIMessage.assistant("A[1] A[1]").edit(replace) }.isFailure)
        val ambiguous = message.copy(parts = message.parts + UIMessagePart.Text("A[1]"))
        assertTrue(runCatching { ambiguous.edit(replace) }.isFailure)
        val selected = ambiguous.edit("""{"action":"replace_text","old_text":"A[1]","part_index":2,"text":"new"}""")
        assertEquals("new", (selected.parts[2] as UIMessagePart.Text).text)
        assertEquals(message.parts[1], selected.parts[1])
    }

    @Test
    fun insertionMoveAndReasoningEditKeepSourceIndicesAndAllowRestore() {
        val source = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("A"), UIMessagePart.Reasoning("B", metadata = metadata)),
            contextState = ContextMessageState(excludedParts = setOf(1)),
        )
        val inserted = source.edit("""{"action":"insert_part","part_index":0,"text":"C"}""")
        assertEquals(setOf(2), inserted.contextState.excludedParts)
        val moved = inserted.edit("""{"action":"move_part","part_index":2,"to_index":0}""")
        assertEquals(setOf(0), moved.contextState.excludedParts)
        val edited = moved.edit("""{"action":"replace_text","part_index":0,"text":"D"}""")
            .edit("""{"action":"insert_part","text":"E"}""")
        val reasoning = edited.parts.first() as UIMessagePart.Reasoning
        assertEquals("D", reasoning.reasoning)
        assertTrue(reasoning.isUserAuthored)
        assertNull(reasoning.metadata?.get("signature"))
        assertEquals(listOf("C", "A", "E"), edited.parts.filterIsInstance<UIMessagePart.Text>().map { it.text })
        assertEquals(source.parts, edited.restoreContextOriginal().parts)
    }

    @Test
    fun convertAndRemoveKeepTheOriginalAndNeverInventSignedReasoning() {
        val source = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("Body"), UIMessagePart.Reasoning("Notes", metadata = metadata)),
        )
        val converted = source.edit("""{"action":"convert_part","part_index":1,"part_type":"text"}""")
            .edit("""{"action":"convert_part","part_index":0,"part_type":"reasoning"}""")
        val thought = converted.parts[0] as UIMessagePart.Reasoning
        assertTrue(thought.isUserAuthored)
        assertEquals("Body", thought.reasoning)
        assertNull(thought.metadata?.get("signature"))
        assertEquals("Notes", (converted.parts[1] as UIMessagePart.Text).text)
        val removed = converted.edit("""{"action":"remove_part","part_index":0}""")
        assertEquals(1, removed.parts.size)
        assertEquals(source.parts, removed.restoreContextOriginal().parts)
        assertTrue(runCatching { removed.edit("""{"action":"remove_part","part_index":0}""") }.isFailure)
    }

    @Test
    fun editOnePairedToolPreservesOtherResultsAndDropsStaleReplayData() {
        val call = UIMessagePart.Tool(
            "first", "lookup", "{}", listOf(UIMessagePart.Text("one"), UIMessagePart.Text("two")),
            metadata = metadata, toolBatchId = Uuid.random(),
        )
        val other = call.copy(toolCallId = "second")
        val source = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(call, other))
        val edited = source.edit("""{"action":"edit_tool","part_index":0,"tool_input":"{\"n\":2}"}""")
            .edit("""{"action":"edit_tool","part_index":0,"result_index":1,"tool_result":"updated"}""")
        val first = edited.getTools().first()
        assertEquals(call.toolCallId, first.toolCallId)
        assertEquals(call.toolBatchId, first.toolBatchId)
        assertEquals("""{"n":2}""", first.input)
        assertEquals(listOf(UIMessagePart.Text("one"), UIMessagePart.Text("updated")), first.output)
        assertNull(first.metadata)
        assertFalse(first.canResumeExecution)
        assertEquals(other, edited.getTools().last())
        assertEquals(source.parts, edited.restoreContextOriginal().parts)
        assertTrue(runCatching { source.edit("""{"action":"edit_tool","part_index":0,"tool_result":"ambiguous"}""") }.isFailure)
    }

    @Test
    fun insertOnlyCompleteCallsAndRejectInvalidIndices() {
        val source = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("A")))
        val args = """{"action":"insert_part","part_type":"tool","tool_name":"lookup","tool_input":"{}","tool_result":"ok"}"""
        val call = source.edit(args).getTools().single()
        assertTrue(call.isExecuted)
        assertFalse(call.canResumeExecution)
        listOf(
            args.replace("{}", "[]"),
            """{"action":"insert_part","part_type":"tool","tool_name":"lookup","tool_input":"{}"}""",
            """{"action":"move_part","part_index":0,"to_index":1}""",
            """{"action":"replace_text","part_index":-1,"text":"bad"}""",
            """{"action":"insert_part","part_index":"0","text":"bad"}""",
        ).forEach { assertTrue(it, runCatching { source.edit(it) }.isFailure) }
    }

    @Test
    fun webSearchFieldEditUpdatesBothRepresentations() {
        val tool = UIMessagePart.ServerTool(
            toolCallId = "deepseek:synthetic", toolName = "search", status = ServerToolStatus.COMPLETED,
            input = Json.parseToJsonElement("""{"queries":["A"]}"""),
            output = Json.parseToJsonElement("""{"type":"TOOL_SEARCH","status":"FINISHED","queries":["A"]}"""),
            metadata = ServerToolMetadata(protocol = ServerToolProtocol.DEEPSEEK_EXPORT).toMetadata(),
        )
        val source = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(tool))
        val edited = source.edit("""{"action":"edit_tool","part_index":0,"field_index":0,"text":"B"}""")
        val result = edited.parts.single() as UIMessagePart.ServerTool
        assertEquals(Json.parseToJsonElement("""{"queries":["B"]}"""), result.input)
        assertEquals(result.input!!.jsonObject["queries"], result.output!!.jsonObject["queries"])
        assertEquals(tool.metadata, result.metadata)
    }
}
