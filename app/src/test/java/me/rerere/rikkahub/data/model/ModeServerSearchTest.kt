package me.rerere.rikkahub.data.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.context.contextDraft
import me.rerere.ai.context.saveContextDraft
import me.rerere.ai.context.webSearchFields
import me.rerere.ai.context.withWebSearchValues
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.ClaudePromptCacheTtl
import me.rerere.ai.provider.providers.claude.ClaudeProvider
import me.rerere.ai.provider.providers.openai.ResponseAPI
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.parseRawRequest
import me.rerere.rikkahub.data.ai.transformers.ModeSequenceCompiler
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModeServerSearchTest {
    private val question = "local \"example\"\nquery"

    private fun edited(raw: String): ModeMessage {
        val row = parseRawRequest(raw).messages.single().toModeMessage()
        assertNull(modeSequenceError(listOf(row)))
        val editor = row.toEditorMessage()
        val draft = editor.contextDraft().mapIndexed { index, item ->
            if (index != 0) return@mapIndexed item
            val search = item.part as UIMessagePart.ServerTool
            assertEquals(listOf("old", "title"), search.webSearchFields().map { it.value })
            item.copy(part = search.withWebSearchValues(listOf("{{last_user}}", "edited")))
        }
        val saved = Json.encodeToString(editor.saveContextDraft(draft).toModeMessage())
        assertFalse("original-" in saved)
        assertFalse("ws_call_id=" in saved)
        assertTrue("{{last_user}}" in saved)
        return Json.decodeFromString<ModeMessage>(saved)
    }

    @Test
    fun responsesSearchInTwoModesReplaysNativeItemsWithoutInventingAnOutput() {
        val row =
            edited("""
            {"input":[
              {"type":"web_search_call","id":"original-a","status":"completed",
               "action":{"type":"search","queries":["old","ws_call_id=original-a"]},
               "result":{"results":[{"title":"title","rank":7}]}},
              {"type":"web_search_call","id":"original-b","status":"completed","action":{"query":"query only"}}
            ]}
        """)
        val compiler = ModeSequenceCompiler(listOf(UIMessage.user(question)))
        val messages = List(2) { compiler.compile(PromptInjection.ModeInjection(sequence = listOf(row))).single() }
        assertTrue(messages.all { it.getTools().isEmpty() })
        val calls = messages.flatMap { it.parts }.filterIsInstance<UIMessagePart.ServerTool>()
        assertEquals(4, calls.distinctBy { it.toolCallId }.size)
        val build = ResponseAPI::class.java.declaredMethods.single {
            it.name.startsWith("buildMessages") &&
                it.parameterTypes.contentEquals(arrayOf(List::class.java, String::class.java))
        }.apply { isAccessible = true }
        val input = build.invoke(ResponseAPI(OkHttpClient()), messages, null) as JsonArray
        assertEquals(calls.map { JsonPrimitive(it.toolCallId) }, input.map { it.jsonObject["id"] })
        input.chunked(2).forEach { (a, b) ->
            assertEquals(JsonPrimitive("web_search_call"), a.jsonObject["type"])
            assertEquals(
                JsonArray(listOf(JsonPrimitive(question))),
                a.jsonObject.getValue("action").jsonObject["queries"]
            )
            assertEquals(
                Json.parseToJsonElement("""{"results":[{"title":"edited","rank":7}]}"""),
                a.jsonObject["result"]
            )
            assertNull(b.jsonObject["result"])
            assertNull(b.jsonObject["output"])
        }
    }

    @Test
    fun claudeRetainsParallelBlockOrderAndPairsFailedAndSuccessfulSearchesAfterEditing() {
        val row =
            edited("""
            {"messages":[{"role":"assistant","content":[
              {"type":"server_tool_use","id":"original-a","name":"web_search","input":{"query":"old"}},
              {"type":"server_tool_use","id":"original-b","name":"web_search","input":{"query":"second"}},
              {"type":"web_search_tool_result","tool_use_id":"original-b","content":{"type":"web_search_tool_result_error","error_code":"limit"}},
              {"type":"web_search_tool_result","tool_use_id":"original-a","content":[{"type":"web_search_result","title":"title","encrypted_content":"opaque"}]}
            ]}]}
        """)
        val messages = ModeSequenceCompiler(listOf(UIMessage.user(question)))
            .compile(PromptInjection.ModeInjection(sequence = listOf(row)))
        val searches = messages.single().parts.filterIsInstance<UIMessagePart.ServerTool>()
        assertEquals(listOf(ServerToolStatus.COMPLETED, ServerToolStatus.FAILED), searches.map { it.status })
        val build = ClaudeProvider::class.java.getDeclaredMethod(
            "buildMessages",
            List::class.java,
            Boolean::class.javaPrimitiveType,
            ClaudePromptCacheTtl::class.java,
        ).apply { isAccessible = true }
        val wire = build.invoke(
            ClaudeProvider(OkHttpClient()),
            messages,
            false,
            ClaudePromptCacheTtl.FIVE_MINUTES
        ) as JsonArray
        val blocks = wire.single().jsonObject.getValue("content").jsonArray.map { it.jsonObject }
        assertEquals(4, blocks.size)
        val ids = searches.map { JsonPrimitive(it.toolCallId) }
        assertEquals(ids, blocks.take(2).map { it["id"] })
        assertEquals(ids.reversed(), blocks.takeLast(2).map { it["tool_use_id"] })
        assertEquals(JsonPrimitive(question), blocks.first().getValue("input").jsonObject["query"])
        assertEquals(JsonPrimitive("limit"), blocks[2].getValue("content").jsonObject["error_code"])
        val hit = blocks.last().getValue("content").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("edited"), hit["title"])
        assertEquals(JsonPrimitive("opaque"), hit["encrypted_content"])
        val moved = row.copy(parts = row.parts.reversed()).toEditorMessage()
        val reordered = build.invoke(
            ClaudeProvider(OkHttpClient()),
            listOf(moved),
            false,
            ClaudePromptCacheTtl.FIVE_MINUTES
        ) as JsonArray
        val first = reordered.single().jsonObject.getValue("content").jsonArray.first().jsonObject
        assertEquals(JsonPrimitive("second"), first.getValue("input").jsonObject["query"])
        assertNotNull(modeSequenceError(listOf(row.copy(role = MessageRole.USER))))
        assertNotNull(modeSequenceError(listOf(row.copy(parts = listOf(row.parts.first().copy(serverSearch = null))))))
        val nested = ModePart(ModePartKind.TOOL, toolName = "local", resultParts = row.parts)
        assertNotNull(modeSequenceError(listOf(ModeMessage(parts = listOf(nested)))))
    }
}
