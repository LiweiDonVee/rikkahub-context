package me.rerere.rikkahub.data.tavern

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.context.ContextSelection
import me.rerere.ai.context.compileContext
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.StringWriter
import kotlin.uuid.Uuid

class TavernChatJsonlTest {
    @Test
    fun importsSelectedSwipesAndKeepsTwoPairedResultsInOriginalPhysicalOrder() {
        val assistant = Uuid.random()
        val source = """
            {"group_id":"synthetic-group","chat_metadata":{"integrity":"synthetic-chat","extensions":{"proof":{"v":4}}}}
            {"name":"Reader","is_user":true,"mes":"Can you check both?","send_date":"2026-12-03T18:00:00Z"}
            {"name":"Mira","original_avatar":"mira.png","mes":"edited choice","swipes":["discarded choice","stale choice"],"swipe_id":1,"swipe_info":[{"extra":{"media":[{"url":"user/images/variant.png","type":"image","unknown":true}]},"extension":{"a":1}},{"extra":{"model":"synthetic"}}]}
            {"name":"Mira","mes":"","tool_calls":[{"id":"call_first","name":"first","parameters":"{\"n\":1}","extra_content":{"opaque":true}},{"id":"call_second","name":"second","parameters":"{\"n\":2}","displayName":"Second lookup"}]}
            {"name":"Cato","original_avatar":"cato.png","mes":"A separate group reply"}
            {"role":"tool","is_system":true,"is_user":false,"tool_call_id":"call_second","name":"second","mes":"result two","error":false,"unknown":"result extension"}
            {"role":"tool","is_system":true,"is_user":false,"tool_call_id":"call_first","name":"first","mes":"result one","error":true}
            {"name":"Mira","mes":"Both looked up"}
        """.trimIndent()

        val imported = TavernChatJsonl.read(("\uFEFF\n" + source).reader(), assistant, "synthetic")
        assertEquals(assistant, imported.assistantId)
        assertEquals("synthetic-group", imported.tavernHeader?.str("group_id"))
        assertEquals(
            listOf(
                MessageRole.USER,
                MessageRole.ASSISTANT,
                MessageRole.ASSISTANT,
                MessageRole.ASSISTANT,
                MessageRole.ASSISTANT
            ),
            imported.currentMessages.map { it.role }
        )
        val swipe = imported.messageNodes[1]
        assertEquals(1, swipe.selectIndex)
        assertEquals(listOf("discarded choice", "edited choice"), swipe.messages.map(UIMessage::toText))
        assertEquals("Cato", imported.currentMessages[3].tavernSource?.record?.str("name"))
        val calls = imported.currentMessages[2].getTools()
        assertEquals(listOf("call_first", "call_second"), calls.map { it.toolCallId })
        assertEquals(listOf("""{"n":1}""", """{"n":2}"""), calls.map { it.input })
        assertEquals(listOf("result one", "result two"), calls.map { (it.output.single() as UIMessagePart.Text).text })
        assertTrue(calls.all { it.isExecuted && !it.canResumeExecution })
        assertEquals(1, calls.map { it.toolBatchId }.distinct().size)

        val modified = imported.copy(messageNodes = imported.messageNodes.toMutableList().also {
            val updated = swipe.messages[0].copy(parts = listOf(UIMessagePart.Text("updated alternative")))
            it[1] = swipe.copy(messages = listOf(updated, swipe.messages[1]))
        })
        val jsonl = StringWriter().also { TavernChatJsonl.write(modified, "Native character", it) }.toString()
        val rows = parseRows(jsonl)
        val swipeRow = rows[2]
        val toolsRow = rows[3]
        assertEquals("edited choice", swipeRow.str("mes"))
        assertEquals(listOf("updated alternative", "stale choice"), swipeRow.arr("swipes")!!.map { it.strictString() })
        assertEquals("user/images/variant.png", swipeRow.arr("swipe_info")?.first()?.jsonObject
            ?.obj("extra")?.arr("media")?.first()?.jsonObject?.str("url"))
        assertEquals(
            1,
            swipeRow.arr("swipe_info")!!.first().jsonObject.obj("extension")?.primitive("a")?.content?.toInt()
        )
        assertEquals(parseRows(source).first(), rows.first())
        assertEquals(parseRows(source)[3].arr("tool_calls"), toolsRow.arr("tool_calls"))
        assertEquals(listOf("Cato", "second", "first"), rows.subList(4, 7).map { it.str("name") })
        assertEquals("result extension", rows[5].str("unknown"))
        assertEquals("result one", rows[6].str("mes"))
        assertEquals("true", rows[6].primitive("error")?.content)

        val reopened = TavernChatJsonl.read(jsonl.reader(), assistant, "copy")
        assertEquals(modified.currentMessages.map(UIMessage::toText), reopened.currentMessages.map(UIMessage::toText))
        assertNotEquals(imported.id, reopened.id)
        System.getenv("RIKKA_TAVERN_TEST_CHAT_EXPORT")?.let { File(it).writeText(jsonl) }
    }

    @Test
    fun reexportsPinnedTauriTavernGreetingWithBothRenderedAndReusableText() {
        val reference = checkNotNull(javaClass.getResourceAsStream("/tavern/tauritavern-2.5.1-mira.jsonl"))
            .bufferedReader().use { it.readText() }
        val imported = TavernChatJsonl.read(reference.reader(), Uuid.random(), "Pinned Tavern export")
        assertEquals(1, imported.messageNodes.first().selectIndex)
        assertEquals("GREETING-ALT-ONE User", imported.currentMessages.first().toText())

        val exported = StringWriter().also { TavernChatJsonl.write(imported, "Mira", it) }.toString()
        assertEquals(parseRows(reference), parseRows(exported))

        val opening = imported.messageNodes.first()
        val editedVersion = opening.currentMessage.copy(parts = listOf(UIMessagePart.Text("Edited greeting")))
        val editedOpening = opening.copy(messages = opening.messages.map {
            if (it.id ==
                editedVersion.id) {
                editedVersion
            } else {
                it
            }
        })
        val edited = imported.copy(messageNodes = listOf(editedOpening) + imported.messageNodes.drop(1))
        val editedExport = StringWriter().also { TavernChatJsonl.write(edited, "Mira", it) }.toString()
        val editedRow = parseRows(editedExport)[1]
        assertEquals("Edited greeting", editedRow.str("mes"))
        assertEquals("Edited greeting", editedRow.arr("swipes")!![opening.selectIndex].strictString())
    }

    @Test
    fun preservesExistingLegacyFloorAndExportsOnlyCompletedNativeToolPairs() {
        val source = """
            {"user_name":"unused","character_name":"unused","chat_metadata":{}}
            {"name":"Traveler","is_user":true,"is_system":false,"mes":"Ask"}
            {"name":"Alba","is_user":false,"is_system":false,"mes":"Let me check"}
            {"name":"Tool","is_user":false,"is_system":true,"mes":"Tools","extra":{"floor_extension":42,"tool_invocations":[{"id":"old_tool","name":"lookup","parameters":{"value":7},"result":{"ok":true},"signature":"legacy"}]}}
        """.trimIndent()
        val imported = TavernChatJsonl.read(source.reader(), Uuid.random(), "legacy")
        val tool = imported.currentMessages.last().getTools().single()
        assertTrue(tool.isExecuted)
        assertEquals("""{"value":7}""", tool.input)
        assertEquals("""{"ok":true}""", (tool.output.single() as UIMessagePart.Text).text)
        assertEquals(
            parseRows(source),
            parseRows(StringWriter().also { TavernChatJsonl.write(imported, "Alba", it) }.toString())
        )

        val completed = UIMessagePart.Tool("call_done", "lookup", "{}", listOf(UIMessagePart.Text("result")))
        val pending = UIMessagePart.Tool("call_pending", "another", "{}")
        val response = UIMessage.assistant("").copy(
            parts = listOf(UIMessagePart.Text("Starting"), completed, UIMessagePart.Text("Continue"), pending),
        )
        val native = imported.copy(tavernHeader = null, messageNodes = listOf(MessageNode.of(response)))
        val records =
            parseRows(StringWriter().also { TavernChatJsonl.write(native, "Native character", it) }.toString())
        assertEquals(listOf("Starting", "result", "Continue"), records.drop(1).map { it.str("mes") })
        assertEquals("call_done", records[2].str("tool_call_id"))
        assertEquals("call_done", records[1].arr("tool_calls")!!.single().jsonObject.str("id"))
        assertFalse(records.any { it.str("tool_call_id") == "call_pending" })
    }

    @Test
    fun hiddenRowsAndBothCanonicalToolResultsStayVisibleButRequireExplicitInclusion() {
        val source = """
            {"chat_metadata":{}}
            {"name":"Reader","is_user":true,"is_system":true,"mes":"Hidden user message"}
            {"name":"Guide","is_user":false,"is_system":true,"mes":"Hidden assistant message"}
            {"name":"Guide","is_user":false,"is_system":true,"mes":"","tool_calls":[{"id":"hidden_a","name":"a","parameters":"{}"},{"id":"hidden_b","name":"b","parameters":"{}"}]}
            {"role":"tool","is_user":false,"is_system":true,"tool_call_id":"hidden_a","mes":"First hidden result"}
            {"role":"tool","is_user":false,"is_system":true,"tool_call_id":"hidden_b","mes":"Second hidden result"}
            {"name":"Guide","is_user":false,"is_system":false,"mes":"Visible message"}
        """.trimIndent()
        val conversation = TavernChatJsonl.read(source.reader(), Uuid.random(), "Hidden history")
        val history = conversation.currentMessages
        assertEquals(
            listOf(MessageRole.USER, MessageRole.ASSISTANT, MessageRole.ASSISTANT, MessageRole.ASSISTANT),
            history.map { it.role }
        )
        assertEquals(listOf(true, true, true, false), history.map { it.contextState.excluded })
        val paired = history[2].getTools()
        assertEquals(listOf("hidden_a", "hidden_b"), paired.map { it.toolCallId })
        assertEquals(
            listOf("First hidden result", "Second hidden result"),
            paired.map { (it.output.single() as UIMessagePart.Text).text }
        )
        val nativeSystem = UIMessage.system("Native system prompt")
        assertEquals(
            listOf(nativeSystem, history.last()),
            compileContext(listOf(nativeSystem) + history, ContextSelection()).messages,
        )
        val untouched = StringWriter().also { TavernChatJsonl.write(conversation, "Guide", it) }.toString()
        assertEquals(parseRows(source), parseRows(untouched))

        val edited = conversation.copy(messageNodes = conversation.messageNodes.mapIndexed { index, node ->
            if (index == 2 || index == 3) {
                val message = node.currentMessage
                node.copy(
                    messages = listOf(message.copy(contextState = message.contextState.copy(excluded = index == 3)))
                )
            } else {
                node
            }
        })
        val exported = StringWriter().also { TavernChatJsonl.write(edited, "Guide", it) }.toString()
        val rows = parseRows(exported)
        assertEquals("false", rows[3].primitive("is_system")?.content)
        assertTrue(rows.subList(4, 7).all { it.primitive("is_system")?.content == "true" })
        val reopened = TavernChatJsonl.read(exported.reader(), Uuid.random(), "Toggled history")
        val eligible = compileContext(reopened.currentMessages, ContextSelection()).messages.single()
        assertEquals(paired.map { it.toolCallId }, eligible.getTools().map { it.toolCallId })
    }

    @Test
    fun standaloneLegacyCarrierRemainsEligibleUntilExplicitlyExcluded() {
        val source = """
            {"chat_metadata":{}}
            {"name":"Guide","is_user":false,"is_system":true,"mes":"Hidden assistant floor"}
            {"name":"Tool","is_user":false,"is_system":true,"mes":"Tools","extra":{"tool_invocations":[{"id":"old","name":"lookup","parameters":{},"result":"Legacy result"}]}}
        """.trimIndent()
        val conversation = TavernChatJsonl.read(source.reader(), Uuid.random(), "Legacy history")
        val eligible = compileContext(conversation.currentMessages, ContextSelection()).messages.single()
        assertEquals("old", eligible.getTools().single().toolCallId)
        val untouched = StringWriter().also { TavernChatJsonl.write(conversation, "Guide", it) }.toString()
        assertEquals(parseRows(source), parseRows(untouched))

        val excluded = eligible.copy(contextState = eligible.contextState.copy(excluded = true))
        val edited = conversation.copy(
            messageNodes = listOf(conversation.messageNodes.first(), MessageNode.of(excluded))
        )
        val exported = StringWriter().also { TavernChatJsonl.write(edited, "Guide", it) }.toString()
        val reopened = TavernChatJsonl.read(exported.reader(), Uuid.random(), "Excluded legacy batch")
        assertEquals("old", reopened.currentMessages.last().getTools().single().toolCallId)
        assertTrue(compileContext(reopened.currentMessages, ContextSelection()).messages.isEmpty())
    }

    @Test
    fun detectsOrphanedOrAmbiguousToolHistoryBeforeCreatingAConversation() {
        val header = """{"chat_metadata":{}}"""
        val call = """{"mes":"thinking","tool_calls":[{"id":"c","name":"tool","parameters":"{}"}]}"""
        val result = """{"role":"tool","tool_call_id":"c","mes":"done"}"""
        for (broken in listOf(listOf(result), listOf(call), listOf(call, result, result), listOf(call, call, result))) {
            val jsonl = (listOf(header) + broken).joinToString("\n")
            assertThrows(IllegalArgumentException::class.java) {
                TavernChatJsonl.read(jsonl.reader(), Uuid.random(), "malformed")
            }
        }
    }

    private fun parseRows(source: String) = source.lineSequence().filter { it.isNotBlank() }
        .map { Json.parseToJsonElement(it).jsonObject }.toList()
}
