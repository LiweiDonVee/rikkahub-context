package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AskUserAnswersTest {
    private val input = """
        {"questions":[{"id":"q1","question":"Which layouts?","selection_type":"multi","options":["Column, narrow","Grid"]},
                      {"id":"q2","question":"Any notes?"}]}
    """.trimIndent()

    private fun tool(state: ToolApprovalState, output: String? = null) = UIMessagePart.Tool(
        toolCallId = "fixture",
        toolName = ASK_USER_TOOL_NAME,
        input = input,
        approvalState = state,
        output = listOfNotNull(output?.let { UIMessagePart.Text(it) }),
    )

    @Test
    fun `saved selections and custom text round trip with the original wire format`() {
        val questions = tool(ToolApprovalState.Pending).askUserQuestions()
        val selections = mapOf(
            "q1" to AskUserReply("include a caption, please", listOf("Column, narrow", "Grid")),
            "q2" to AskUserReply("No other changes"),
        )
        val answer = questions.askUserAnswer(selections)
        assertEquals(
            mapOf("q1" to "Column, narrow, Grid, include a caption, please", "q2" to "No other changes"),
            parseAskUserAnswers(answer.answer),
        )
        val saved = tool(answer, answer.answer)
        val decoded = JsonInstant.decodeFromString<UIMessagePart>(
            JsonInstant.encodeToString<UIMessagePart>(saved)
        ) as UIMessagePart.Tool
        assertEquals(selections, decoded.askUserDraft(questions))
    }

    @Test
    fun `legacy multi answer stays whole until user replaces it`() {
        val old = """{"answers":{"q1":"Other choices, exactly","q2":"Keep this answer"}}"""
        val part = tool(ToolApprovalState.Answered(old), old)
        val questions = part.askUserQuestions()
        val draft = part.askUserDraft(questions)
        val multi = draft.getValue("q1")
        assertEquals("Other choices, exactly", multi.text)
        assertTrue(multi.selections.isEmpty())
        assertEquals(parseAskUserAnswers(old), parseAskUserAnswers(questions.askUserAnswer(draft).answer))
        val changed = draft + ("q1" to multi.toggle(questions.first(), "Grid"))
        assertEquals(
            mapOf("q1" to "Grid", "q2" to "Keep this answer"),
            parseAskUserAnswers(questions.askUserAnswer(changed).answer)
        )
    }

    @Test
    fun `visible history follows the stored result even after edits or legacy copies`() {
        val old = """{"answers":{"q1":"Grid","q2":"Before"}}"""
        val fresh = """{"answers":{"q1":"Column, narrow","q2":"After"}}"""
        for (state in listOf(ToolApprovalState.Answered(old), ToolApprovalState.Pending)) {
            val part = tool(state, fresh)
            assertEquals("After", part.savedAskUserAnswers().getValue("q2"))
            assertEquals("Column, narrow", part.askUserDraft(part.askUserQuestions()).getValue("q1").text)
        }
    }
}
