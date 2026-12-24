package me.rerere.rikkahub.data.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import me.rerere.ai.context.isUserAuthored
import me.rerere.ai.context.webSearchFields
import me.rerere.ai.context.withWebSearchValues
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.ClaudePromptCacheTtl
import me.rerere.ai.provider.providers.claude.ClaudeProvider
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.UIMessagePart
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RawOtherRequestsTest {
    private fun assertBatch(parsed: RawRequestImport) {
        val message = parsed.messages.single { it.parts.any { part -> part is UIMessagePart.Tool } }
        assertEquals(MessageRole.ASSISTANT, message.role)
        assertTrue(message.contextState.manualToolExecution)
        val tools = message.parts.filterIsInstance<UIMessagePart.Tool>()
        assertEquals(listOf("find", "find"), tools.map { it.toolName })
        assertEquals(listOf("""{"n":1}""", """{"n":2}"""), tools.map { it.input })
        assertEquals(listOf("one", "two"), tools.map { (it.output.single() as UIMessagePart.Text).text })
        assertTrue(tools.all { it.isExecuted && !it.canResumeExecution && it.toolCallId !in listOf("a", "b") })
        assertEquals(2, tools.distinctBy { it.toolCallId }.size)
        assertNotNull(tools.map { it.toolBatchId }.distinct().single())
        val reasoning = message.parts.first() as UIMessagePart.Reasoning
        assertTrue(reasoning.isUserAuthored)
        assertEquals("plan", reasoning.reasoning)
        assertTrue(parsed.warnings.any { "签名" in it })
        assertTrue("opaque123" !in parsed.toString())
    }

    @Test fun claudeMixedUserMessageAndParallelTools() {
        val parsed =
            parseRawRequest("""
            {"system":[{"type":"text","text":"policy","cache_control":{"type":"ephemeral"}}],"messages":[
              {"role":"user","content":"start"},
              {"role":"assistant","content":[
                {"type":"thinking","thinking":"plan","signature":"opaque123"},
                {"type":"text","text":"before"},
                {"type":"tool_use","name":"find","id":"a","input":{"n":1}},
                {"type":"tool_use","name":"find","id":"b","input":{"n":2}}]},
              {"role":"user","content":[
                {"type":"tool_result","tool_use_id":"b","content":"two"},
                {"type":"tool_result","tool_use_id":"a","content":[{"type":"text","text":"one"}]},
                {"type":"text","text":"after"}]},
              {"role":"assistant","content":"done"}]}
        """)
        assertBatch(parsed)
        assertEquals(MessageRole.SYSTEM, parsed.messages.first().role)
        assertEquals(listOf("policy", "start", "before", "after", "done"), parsed.messages.map {
            it.parts.filterIsInstance<UIMessagePart.Text>().single().text
        })
    }

    @Test fun geminiParallelToolsAndMedia() {
        val parsed =
            parseRawRequest("""
            {"systemInstruction":{"parts":[{"text":"rules"}]},"contents":[
              {"role":"user","parts":[{"inlineData":{"mimeType":"image/png","data":"AQID"}}]},
              {"role":"model","parts":[{"text":"plan","thought":true},
                {"functionCall":{"name":"find","id":"a","args":{"n":1}},"thoughtSignature":"opaque123"},
                {"functionCall":{"name":"find","id":"b","args":{"n":2}}}]},
              {"role":"user","parts":[
                {"functionResponse":{"name":"find","id":"b","response":{"result":"two"}}},
                {"functionResponse":{"name":"find","id":"a","response":{"result":"one"}}}]},
              {"role":"model","parts":[{"text":"done"}]}]}
        """)
        assertBatch(parsed)
        assertEquals(4, parsed.messages.size)
        assertEquals(MessageRole.SYSTEM, parsed.messages.first().role)
        assertEquals("data:image/png;base64,AQID", (parsed.messages[1].parts.single() as UIMessagePart.Image).url)
    }

    @Test fun interactionsParallelSteps() {
        val parsed =
            parseRawRequest("""
            {"system_instruction":"policy","input":[
              {"type":"user_input","content":[{"type":"text","text":"start"}]},
              {"type":"thought","signature":"opaque123","summary":[{"type":"text","text":"plan"}]},
              {"type":"function_call","id":"a","name":"find","arguments":{"n":1}},
              {"type":"function_call","id":"b","name":"find","arguments":{"n":2}},
              {"type":"function_result","call_id":"b","name":"find","result":[{"type":"text","text":"two"}]},
              {"type":"function_result","call_id":"a","name":"find","result":[{"type":"text","text":"one"}]},
              {"type":"model_output","content":[{"type":"text","text":"done"}]}]}
        """)
        assertBatch(parsed)
        assertEquals(4, parsed.messages.size)
        assertEquals(MessageRole.SYSTEM, parsed.messages.first().role)
        assertEquals("done", (parsed.messages.last().parts.single() as UIMessagePart.Text).text)
    }

    @Test fun bareMessagesAndUnambiguousNamelessId() {
        val single = parseRawRequest("""{"role":"model","parts":[{"text":"ok"}]}""")
        assertEquals(MessageRole.ASSISTANT, single.messages.single().role)
        val image =
            parseRawRequest(
                """{"role":"user","content":[{"type":"image","source":{"type":"url","url":"https://example.test/p.png"}}]}"""
            )
        assertEquals("https://example.test/p.png", (image.messages.single().parts.single() as UIMessagePart.Image).url)
        val batch =
            parseRawRequest("""
            [{"role":"model","parts":[{"functionCall":{"name":"read"}}]},
             {"role":"user","parts":[{"functionResponse":{"name":"read","response":{"count":3}}}]}]
        """)
        val tool = batch.messages.single().parts.single() as UIMessagePart.Tool
        assertEquals("""{"count":3}""", (tool.output.single() as UIMessagePart.Text).text)
        assertEquals(
            MessageRole.USER,
            parseRawRequest("""{"type":"user_input","content":"hi"}""").messages.single().role
        )
    }

    @Test fun claudeServerSearchReplaysEditedFieldsAndParallelOrder() {
        val history = """
            [{"role":"assistant","content":[
              {"type":"text","text":"before"},
              {"type":"server_tool_use","id":"srv_a","name":"web_search","input":{"query":"query-one"},"caller":{"type":"direct"}},
              {"type":"server_tool_use","id":"srv_b","name":"web_search","input":{"query":"query-two"}},
              {"type":"web_search_tool_result","tool_use_id":"srv_b","content":{"type":"web_search_tool_result_error","error_code":"limit"}},
              {"type":"web_search_tool_result","tool_use_id":"srv_a","content":[
                {"type":"web_search_result","title":"title-one","url":"https://example.test/search","encrypted_content":"opaque"}]},
              {"type":"text","text":"after"}]}]
        """
        val message = parseRawRequest("""{"messages":$history}""").messages.single()
        val tools = message.parts.filterIsInstance<UIMessagePart.ServerTool>()
        assertEquals(4, message.parts.size)
        assertEquals(listOf("srv_a", "srv_b"), tools.map { it.toolCallId })
        assertEquals(listOf(ServerToolStatus.COMPLETED, ServerToolStatus.FAILED), tools.map { it.status })
        assertTrue(tools.all { it.isFinished })
        assertTrue(message.parts.none { it is UIMessagePart.Tool })
        val first = tools.first()
        assertEquals(
            listOf("query-one", "title-one", "https://example.test/search"),
            first.webSearchFields().map { it.value }
        )
        val edited = first.withWebSearchValues(listOf("query-edit", "title-edit", "https://example.test/edit"))
        val updated = message.copy(parts = message.parts.map { if (it === first) edited else it })
        // Same private request builder exercised by ClaudeServerToolTest. No HTTP call is made.
        val build = ClaudeProvider::class.java.getDeclaredMethod(
            "buildMessages",
            List::class.java,
            Boolean::class.javaPrimitiveType,
            ClaudePromptCacheTtl::class.java,
        ).apply { isAccessible = true }
        val provider = ClaudeProvider(OkHttpClient())
        val expected = history.replace("query-one", "query-edit").replace("title-one", "title-edit")
            .replace("https://example.test/search", "https://example.test/edit")
        assertEquals(
            Json.parseToJsonElement(expected),
            build.invoke(provider, listOf(updated), false, ClaudePromptCacheTtl.FIVE_MINUTES) as JsonArray,
        )
        assertEquals("query-one", first.webSearchFields().first().value)
    }

    @Test fun rejectsOrphanDuplicateAndMismatchedServerBlocks() {
        val call = """{"type":"server_tool_use","id":"srv","name":"web_search","input":{"query":"q"}}"""
        val result = """{"type":"web_search_tool_result","tool_use_id":"srv","content":[]}"""
        listOf(
            call,
            result,
            "$call,$call,$result",
            "$call,$result,$result",
            "$result,$call",
            "$call," + result.replace("srv", "other"),
            "$call," + result.replace("web_search", "web_fetch"),
            "$call," + result.replace("[]", "null"),
        ).forEach { blocks ->
            assertThrows(IllegalArgumentException::class.java) {
                parseRawRequest("""{"role":"assistant","content":[$blocks]}""")
            }
        }
    }

    @Test fun opaqueThoughtSkipsOnlyItsOwnBlock() {
        listOf(
            """{"role":"assistant","content":[{"type":"redacted_thinking","data":"opaque123"},{"type":"text","text":"keep"}]}""",
            """{"role":"assistant","content":[{"type":"thinking","thinking":"","signature":"opaque123"},{"type":"text","text":"keep"}]}""",
            """{"role":"model","parts":[{"text":"","thoughtSignature":"opaque123"},{"text":"keep"}]}""",
            """{"contents":[{"role":"model","parts":[{"thoughtSignature":"opaque123"}]},{"role":"user","parts":[{"text":"keep"}]}]}""",
            """{"input":[{"type":"thought","signature":"opaque123"},{"type":"model_output","content":[{"type":"text","text":"keep"}]}]}""",
        ).forEach { raw ->
            val imported = parseRawRequest(raw)
            assertEquals("keep", (imported.messages.single().parts.single() as UIMessagePart.Text).text)
            assertTrue(imported.warnings.any { "跳过" in it })
            assertTrue("opaque123" !in imported.toString())
        }
        listOf(
            """{"type":"thought","signature":"opaque123"}""",
            """{"role":"model","parts":[{"thoughtSignature":"opaque123"}]}""",
        ).forEach { assertThrows(IllegalArgumentException::class.java) { parseRawRequest(it) } }
    }

    @Test fun rejectsIncompleteAmbiguousAndLocalContent() {
        listOf(
            """{"role":"assistant","content":[{"type":"tool_use","name":"f","id":"a","input":{}}]}""",
            """{"type":"function_result","call_id":"a","result":"bad"}""",
            """[{"type":"function_call","id":"a","name":"f","arguments":{}},{"type":"function_result","call_id":"a","name":"g","result":"bad"}]""",
            """[{"role":"model","parts":[{"functionCall":{"name":"f"}},{"functionCall":{"name":"f"}}]},
                {"role":"user","parts":[{"functionResponse":{"name":"f","response":{}}},{"functionResponse":{"name":"f","response":{}}}]}]""",
            """{"role":"user","parts":[{"text":"keep","unknown":"lost"}]}""",
            """{"role":"user","parts":[{"fileData":{"mimeType":"image/jpeg","fileUri":"file:///private/path"}}]}""",
            """{"type":"user_input","content":[{"type":"image","uri":"content://provider/private"}]}""",
            """{"role":"assistant","content":[{"type":"redacted_thinking","data":"opaque123"}]}""",
        ).forEach { assertThrows(IllegalArgumentException::class.java) { parseRawRequest(it) } }
    }
}
