package me.rerere.rikkahub.data.ai

import kotlinx.serialization.json.Json
import me.rerere.ai.context.isUserAuthored
import me.rerere.ai.context.webSearchFields
import me.rerere.ai.context.withWebSearchValues
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ReasoningType
import me.rerere.ai.ui.ServerToolMetadata
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import org.junit.Assert.*
import org.junit.Test

class RawRequestImportTest {
    @Test
    fun acceptsAnInstructionCopiedWithoutMessages() {
        for (raw in listOf(
            """{"instructions":"river"}""",
            """{"system":[{"type":"text","text":"river"}]}""",
            """{"systemInstruction":{"parts":[{"text":"river"}]}}""",
            """{"system_instruction":"river"}""",
        )) {
            val message = parseRawRequest(raw).messages.single()
            assertEquals(MessageRole.SYSTEM, message.role)
            assertEquals("river", (message.parts.single() as UIMessagePart.Text).text)
        }
    }

    @Test
    fun serverSearchKeepsEditableProtocolItemAndNeverBecomesAnExecutableTool() {
        val search = """{"type":"web_search_call","id":"ws_history","status":"completed",
            "action":{"type":"search","query":"old"},"result":{"results":[{"title":"first","rank":1}]}}"""
        val parsed = parseRawRequest("""
            {"input":[{"role":"user","content":"start"},$search,
              {"type":"web_search_call","id":"ws_failed","status":"failed","action":{"query":"retry"}},
              {"type":"file_search_call","id":"fs_history","status":"completed","queries":["test"]},
              {"role":"assistant","content":"done"}]}
        """)
        assertTrue(parsed.messages.all { it.getTools().isEmpty() })
        val tools = parsed.messages.flatMap { it.parts }.filterIsInstance<UIMessagePart.ServerTool>()
        assertEquals(listOf("web_search", "web_search", "file_search"), tools.map { it.toolName })
        assertEquals(listOf(ServerToolStatus.COMPLETED, ServerToolStatus.FAILED, ServerToolStatus.COMPLETED),
            tools.map { it.status })
        val tool = tools.first()
        assertEquals(listOf("old", "first"), tool.webSearchFields().map { it.value })
        val edited = tool.withWebSearchValues(listOf("new", "second"))
        assertEquals(Json.parseToJsonElement(search.replace("old", "new").replace("first", "second")),
            edited.metadataAs<ServerToolMetadata>()?.call)
        assertEquals(Json.parseToJsonElement(search), tool.metadataAs<ServerToolMetadata>()?.call)
    }

    @Test
    fun emptyAssistantPlaceholdersAreRemovedButToolResultsAndVisibleTextSurvive() {
        val parsed = parseRawRequest("""
            {"messages":[
                {"role":"assistant","content":"","tool_calls":[{"id":"a","function":{"name":"find","arguments":"{}"}}]},
                {"role":"tool","tool_call_id":"a","content":""},
                {"role":"assistant","content":"keep","tool_calls":[{"id":"b","function":{"name":"find","arguments":"{}"}}]},
                {"role":"tool","tool_call_id":"b","content":"two"}
            ]}
        """)
        val first = parsed.messages.first().parts.single() as UIMessagePart.Tool
        assertTrue(first.isExecuted)
        assertEquals(UIMessagePart.Text(""), first.output.single())
        assertEquals(UIMessagePart.Text("keep"), parsed.messages.last().parts.first())
    }

    @Test
    fun skipsEncryptedOnlyItemsAndKeepsTheRestWithoutInventingReasoning() {
        for (item in listOf(
            """{"type":"reasoning","summary":[],"encrypted_content":"SECRET"}""",
            """{"role":"assistant","content":"","reasoning_details":[{"type":"reasoning.encrypted","data":"SECRET"}]}""",
        )) {
            val parsed = parseRawRequest("""[{"role":"user","content":"before"},$item,{"role":"assistant","content":"after"}]""")
            assertEquals(listOf(UIMessagePart.Text("before"), UIMessagePart.Text("after")), parsed.messages.flatMap { it.parts })
            assertTrue(parsed.warnings.any { "跳过" in it && "加密" in it })
            assertFalse(parsed.toString().contains("SECRET"))
            assertThrows(IllegalArgumentException::class.java) { parseRawRequest(item) }
        }
    }

    @Test
    fun chatBatchMatchesReversedOutputsAndRemainsHistoryOnly() {
        val json = """
            {"model":"preview","api_key":"SECRET","messages":[
              {"role":"developer","content":"rules"},
              {"role":"user","content":[{"type":"text","text":"go"},{"type":"image_url","image_url":{"url":"data:image/png;base64,YWJj"}}]},
              {"role":"assistant","reasoning_content":"plan","content":null,"tool_calls":[
                {"type":"function","id":"a","function":{"name":"find","arguments":"{\"x\":1}"}},
                {"type":"function","id":"b","function":{"name":"find","arguments":{"x":2}}}
              ]},
              {"role":"tool","tool_call_id":"b","content":"two"},
              {"role":"tool","tool_call_id":"a","content":"one"},
              {"role":"assistant","content":"done"}
            ]}
        """
        val result = parseRawRequest(json)
        assertEquals("Chat Completions", result.format)
        assertEquals(listOf(MessageRole.SYSTEM, MessageRole.USER, MessageRole.ASSISTANT, MessageRole.ASSISTANT),
            result.messages.map { it.role })
        assertTrue(result.messages[1].parts.last() is UIMessagePart.Image)
        val history = result.messages[2]
        assertTrue(history.contextState.manualToolExecution)
        assertTrue((history.parts.first() as UIMessagePart.Reasoning).isUserAuthored)
        val tools = history.getTools()
        assertEquals(listOf("""{"x":1}""", """{"x":2}"""), tools.map { it.input })
        assertEquals(listOf("one", "two"), tools.map { (it.output.single() as UIMessagePart.Text).text })
        assertEquals(2, tools.map { it.toolCallId }.toSet().size)
        assertTrue(tools.all { it.isExecuted && !it.isPending && !it.canResumeExecution &&
            it.approvalState == ToolApprovalState.Pending && it.toolCallId !in setOf("a", "b") })
        assertNotNull(tools.first().toolBatchId)
        assertEquals(tools.first().toolBatchId, tools.last().toolBatchId)
        assertFalse(result.toString().contains("SECRET"))
        assertTrue(result.warnings.isNotEmpty())
    }

    @Test
    fun responsesBatchesSummaryAndContentRemainDistinct() {
        val json = """
            {"instructions":"rules","input":[
              {"role":"user","content":"go"},
              {"type":"reasoning","id":"rs_old","summary":[{"type":"summary_text","text":"summary"}],
               "content":[{"type":"reasoning_text","text":"visible"}],"encrypted_content":"SECRET"},
              {"type":"function_call","call_id":"1","name":"first","arguments":"{}"},
              {"type":"function_call_output","call_id":"1","output":[
                {"type":"input_text","text":"one"},{"type":"input_image","image_url":"https://example.org/a.png"}]},
              {"type":"function_call","call_id":"2","name":"second","arguments":"{}"},
              {"type":"function_call_output","call_id":"2","output":""},
              {"type":"message","role":"assistant","content":[{"type":"output_text","text":"done"}]}
            ]}
        """
        val result = parseRawRequest(json)
        assertEquals("OpenAI Responses", result.format)
        assertEquals(MessageRole.SYSTEM, result.messages.first().role)
        val parts = result.messages.flatMap { it.parts }
        val reasoning = parts.filterIsInstance<UIMessagePart.Reasoning>()
        assertEquals(listOf("summary", "visible"), reasoning.map { it.reasoning })
        assertEquals(listOf(ReasoningType.SUMMARY_TEXT, ReasoningType.REASONING_TEXT), reasoning.map { it.reasoningType })
        assertFalse(result.toString().contains("SECRET"))
        val tools = parts.filterIsInstance<UIMessagePart.Tool>()
        assertEquals(listOf("first", "second"), tools.map { it.toolName })
        assertNotEquals(tools.first().toolBatchId, tools.last().toolBatchId)
        assertTrue(tools.first().output.last() is UIMessagePart.Image)
        assertTrue(tools.last().isExecuted)
        assertEquals(UIMessagePart.Text("done"), parts.last())
    }

    @Test
    fun acceptsStandaloneAndRedactsEmbeddedStructuredSecrets() {
        assertEquals("go", (parseRawRequest("""{"input":"go"}""").messages.single().parts.single() as UIMessagePart.Text).text)
        assertEquals(MessageRole.USER, parseRawRequest("""{"role":"user","content":"hello"}""").messages.single().role)
        val thought = parseRawRequest("""{"type":"reasoning_text","text":"plan"}""")
        assertTrue(thought.messages.single().parts.single() is UIMessagePart.Reasoning)
        val result = parseRawRequest("""
            [{"type":"function_call","call_id":"a","name":"find","arguments":"{\"api_key\":\"SECRET\"}"},
             {"type":"function_call_output","call_id":"a","output":"{\"password\":\"SECRET\"}"}]
        """)
        assertFalse(result.toString().contains("SECRET"))
        assertTrue(result.warnings.isNotEmpty())
    }

    @Test
    fun rejectsIncompleteAmbiguousOrUnsafeInputWithoutEchoingSource() {
        val call = """{"type":"function_call","call_id":"a","name":"find","arguments":"{}"}"""
        val output = """{"type":"function_call_output","call_id":"a","output":"one"}"""
        listOf(
            call, output, "[$call,$call,$output]", "[$call,$output,$output]",
            """[$call,{"role":"user","content":"bad"},$output]""",
            """{"input":"x","messages":[]}""",
            """{"type":"reasoning","summary":[],"encrypted_content":"SECRET"}""",
            """[{"role":"user","content":"before"},{"type":"reasoning","summary":[],"encrypted_content":" "}]""",
            """{"type":"web_search_call","id":"ws_pending","status":"in_progress"}""",
            """{"type":"local_shell_call","id":"unsafe","status":"completed"}""",
            """{"role":"user","content":[{"type":"unknown","url":"SECRET"}]}""",
            """{"role":"user","content":"SECRET"""",
        ).forEach {
            val failure = runCatching { parseRawRequest(it) }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
            assertFalse(failure.toString().contains("SECRET"))
        }
        listOf("file:///private", "content://local", "https://user:SECRET@host/a", "https://host/a?token=SECRET",
            "data:text/html;base64,YQ==", "data:image/png;base64,?").forEach {
            val failure = runCatching { parseRawRequest("""{"type":"input_image","image_url":"$it"}""") }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
            assertFalse(failure.toString().contains("SECRET"))
        }
    }
}
