package me.rerere.rikkahub.data.ai.transformers

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.InjectionPosition
import me.rerere.rikkahub.data.model.ModeMessage
import me.rerere.rikkahub.data.model.ModePart
import me.rerere.rikkahub.data.model.ModePartKind
import me.rerere.rikkahub.data.model.PromptInjection.ModeInjection
import me.rerere.rikkahub.data.model.modeSequenceError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ModeSequenceTest {
    private val call = ModePart(
        kind = ModePartKind.TOOL,
        toolName = "inspect",
        arguments = """{"{{last_user}}":[{"value":"{{last_user}}"},8,false,null]}""",
        result = "{{ last_assistant }}",
    )
    private val row = ModeMessage(parts = listOf(
        ModePart(ModePartKind.REASONING, text = "Look at {{LAST_USER}}"),
        call,
        call.copy(parallel = true),
        call.copy(result = ""),
    ))
    private val mode = ModeInjection(
        name = "lookup",
        position = InjectionPosition.AFTER_LAST_USER,
        sequence = listOf(row, ModeMessage(role = MessageRole.USER, parts = listOf(ModePart(text = "after")))),
    )

    @Test
    fun anchoredPrefixSurvivesToolContinuationAndPreservesTypedValues() {
        val question = "“A” \"}\n\\b😀 {{last_assistant}}"
        val user = UIMessage.user(question)
        val history = listOf(UIMessage.assistant("earlier"), user)
        val live = UIMessage.assistant("in progress")
        val reminder = UIMessage.user("reminder").copy(isSynthetic = true)
        fun render(input: List<UIMessage>) = applyInjections(input, mapOf(mode.position to listOf(mode)))
        val first = render(history)
        val second = render(history + live + reminder)
        assertSame(user, second[1])
        assertSame(live, second[4])
        assertSame(reminder, second[5])
        assertEquals("after", second[3].toText())
        assertTrue(second[2].isSynthetic && second[3].isSynthetic)
        assertEquals("Look at $question", (second[2].parts.first() as UIMessagePart.Reasoning).reasoning)
        val tools = second[2].getTools()
        assertEquals(first[2].getTools().map { it.toolCallId }, tools.map { it.toolCallId })
        assertEquals(3, tools.map { it.toolCallId }.distinct().size)
        assertNotNull(tools[0].toolBatchId)
        assertEquals(tools[0].toolBatchId, tools[1].toolBatchId)
        assertNotEquals(tools[0].toolBatchId, tools[2].toolBatchId)
        assertTrue(tools.all { it.isExecuted })
        assertEquals(listOf("earlier", "earlier", ""), tools.map { (it.output.single() as UIMessagePart.Text).text })
        val array = tools.first().inputAsJson().jsonObject.getValue("{{last_user}}").jsonArray
        assertEquals(JsonPrimitive(question), array[0].jsonObject["value"])
        assertEquals(Json.parseToJsonElement("[8,false,null]").jsonArray, array.drop(1))
        val withCollision = render(history + live.copy(parts = listOf(tools.first())))
        assertNotEquals(tools.first().toolCallId, withCollision[2].getTools().first().toolCallId)
    }

    @Test
    fun mixedPrioritiesKeepMessageBoundariesAndPlainModesRemainReadable() {
        val old = Json.decodeFromString<ModeInjection>("""{"content":"header","name":"legacy"}""")
        assertTrue(old.sequence.isEmpty())
        assertEquals(mode, Json.decodeFromString<ModeInjection>(Json.encodeToString(mode)))
        val high = old.copy(priority = 30, position = mode.position)
        val low = ModeInjection(content = "footer", priority = -5, position = mode.position)
        val modes = listOf(low, mode, high)
        val result = transformMessages(
            listOf(UIMessage.user("start")),
            Assistant(modeInjectionIds = modes.map { it.id }.toSet()),
            modes,
            emptyList()
        )
        assertEquals(5, result.size)
        assertEquals(
            listOf("start", "header", "after", "footer"),
            result.filter { it.role == MessageRole.USER }.map { it.toText() }
        )
        assertEquals(3, result[2].getTools().size)
    }

    @Test
    fun explicitTailCanRunWithoutAUserButPostUserWaitsForARealRequest() {
        val input = listOf(UIMessage.user("reminder").copy(isSynthetic = true))
        val tail =
            ModeInjection(position = InjectionPosition.END_OF_CHAT, content = "tail", role = MessageRole.ASSISTANT)
        val result = applyInjections(input, mapOf(mode.position to listOf(mode), tail.position to listOf(tail)))
        assertEquals(listOf("reminder", "tail"), result.map { it.toText() })
        assertEquals(MessageRole.ASSISTANT, result.last().role)
        assertNull(modeSequenceError(mode.sequence))
        assertNotNull(modeSequenceError(listOf(row.copy(role = MessageRole.USER))))
        assertNotNull(modeSequenceError(listOf(ModeMessage(parts = listOf(call.copy(parallel = true))))))
        assertNotNull(modeSequenceError(listOf(ModeMessage(parts = listOf(call.copy(arguments = "[]"))))))
    }
}
