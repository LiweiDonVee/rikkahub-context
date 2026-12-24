package me.rerere.rikkahub.data.ai.coreassistant

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class CoreSendToolTest {
    @Test
    fun resolvesOtherConversationOnlyAndPreservesLiteralMessage() {
        val target = Uuid.random()
        val args = Json.decodeFromString<CoreSendArgs>(
            """{"conversation_id":"$target","kind":"message","prompt":"  原文  "}""",
        )
        assertEquals(target, args.target(Uuid.random()))
        assertEquals(CoreTaskKind.Message, args.type())
        assertEquals("  原文  ", args.prompt)
        assertTrue(runCatching { args.target(target) }.isFailure)
        assertTrue(runCatching { args.copy(prompt = "  ").type() }.isFailure)
    }

    @Test
    fun recognizesOnlyCompleteModelMenusWithoutExplicitOptions() {
        val menu = "打样用哪种纸？\n选项：\n- 棉纸\n- 宣纸"
        fun parse(text: String, kind: String = "question", explicit: Boolean = false) = decodeCoreSendArgs(
            buildJsonObject {
                put("conversation_id", Uuid.random().toString())
                put("kind", kind)
                put("prompt", text)
                if (explicit) put("options", buildJsonArray { add(JsonPrimitive("另外指定")) })
            },
        )
        val question = parse(menu)
        val embedded = parse("打样用哪种纸？\noptions: [\"棉纸\", \"宣纸\"]")
        assertEquals(question.prompt, embedded.prompt)
        assertEquals(question.options, embedded.options)
        assertEquals("打样用哪种纸？", question.prompt)
        assertEquals(listOf("棉纸", "宣纸"), question.options)
        assertEquals(listOf("另外指定"), parse(menu, explicit = true).options)
        val openQuestions = listOf(
            "对比一下\n- 棉纸\n- 宣纸",
            "$menu\n请解释你的考虑",
            "$menu\n- 宣纸",
            "如何改这段代码？\noptions: [1, 2]",
            "打样用哪种纸？\noptions: [\"甲\", \"乙\"]\n请说明理由。",
            "打样用哪种纸？\noptions: [\"甲\", \" \"]",
        )
        for (body in openQuestions) {
            assertEquals(body, parse(body).prompt)
            assertTrue(parse(body).options.isEmpty())
        }
        assertEquals(menu, parse(menu, kind = "message").prompt)
        assertTrue(parse(menu, kind = "agent").options.isEmpty())
        val later = FollowupArgs("create", kind = "question", title = "选纸", prompt = menu, minutes = 10)
        val scheduled = later.draft(1L, java.time.ZoneOffset.UTC)
        assertEquals(question.options, scheduled.options)
        assertEquals(question.prompt, scheduled.prompt)
        val writer = later.copy(writeWithCore = true, conversationId = Uuid.random().toString())
        assertEquals(menu, writer.draft(1L, java.time.ZoneOffset.UTC).prompt)
    }

    @Test
    fun onlyQuestionsAcceptReplyInstructionsAndChoices() {
        val args = CoreSendArgs(Uuid.random().toString(), "question", "进展？", listOf("完成", "待办"), "汇总")
        assertEquals(CoreTaskKind.Question, args.type())
        assertTrue(runCatching { args.copy(kind = "agent").type() }.isFailure)
        assertTrue(runCatching { args.copy(options = listOf("重复", "重复")).type() }.isFailure)
        assertEquals(CoreTaskKind.Agent, args.copy(kind = "agent", options = emptyList(), afterReply = "").type())
    }
}
