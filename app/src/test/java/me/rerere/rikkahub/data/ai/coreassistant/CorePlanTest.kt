package me.rerere.rikkahub.data.ai.coreassistant

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.ai.context.ContextMessageState
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CorePlanTest {
    private suspend fun plan(current: Int, next: String = "整理摘要"): UIMessagePart.Tool {
        val tool = corePlanTool()
        val input = """{"steps":[{"title":"确认","prompt":"询问范围"},{"title":"汇总","prompt":"$next"}],"current":$current}"""
        return UIMessagePart.Tool("plan-$current", tool.name, input, tool.execute(Json.parseToJsonElement(input)))
    }

    private fun assistant(vararg parts: UIMessagePart) = UIMessage(role = MessageRole.ASSISTANT, parts = parts.toList())

    @Test
    fun streamingTextKeepsThePlanKeyButEditsAndCompletionInvalidateIt() = runBlocking {
        val first = plan(1)
        val second = plan(2)
        val message = assistant(first, second)
        val key = corePlanCandidates(message).toList()
        val streamed = (1..100).map { message.copy(parts = message.parts + UIMessagePart.Text("x".repeat(it))) }
        val keys = streamed.map { corePlanCandidates(it).toList() }
        assertTrue(keys.all { it == key })
        // Count work at the same key boundary as remember(candidates) in ChatMessage.
        val before = streamed.sumOf { corePlanUpdates(it).count() }
        val after = keys.filterIndexed { index, k ->
            index == 0 || keys[index - 1] != k
        }.sumOf { it.asSequence().verifiedCorePlans().count() }
        assertEquals(200, before)
        assertEquals(2, after)
        println("core-plan: 100 text updates, verified plans before=$before after=$after")

        val revised = plan(2, "同一调用的新步骤")
        val complete = plan(0).copy(toolCallId = second.toolCallId)
        val invalid = second.copy(output = first.output)
        for (change in listOf(revised, complete, invalid, second.copy(approvalState = ToolApprovalState.Pending))) {
            val changed = message.copy(parts = listOf(first, change))
            val next = corePlanCandidates(changed).toList()
            assertTrue(next != key)
            val updates = next.asSequence().verifiedCorePlans().toMap()
            assertEquals(currentCorePlan(changed), updates.values.first())
            assertEquals(change === revised || change === complete, 1 in updates)
        }
    }

    @Test
    fun resumesAfterUserAnswerAndReplacesTheWorkingStep() = runBlocking {
        val first = plan(1)
        val ask = UIMessagePart.Tool(
            "ask",
            "ask_user",
            "{}",
            listOf(UIMessagePart.Text("只看本周")),
            ToolApprovalState.Answered("只看本周"),
        )
        val message = assistant(first)
        val before = checkNotNull(corePlanPrompt(listOf(message))).receipt
        assertTrue(before.contains("询问范围"))
        assertFalse(before.contains("整理摘要"))
        val resumed = message.copy(parts = listOf(first, ask))
        val after = checkNotNull(corePlanPrompt(listOf(resumed))).receipt
        assertTrue(after.contains("用户答复"))
        assertFalse(after.contains("只看本周"))
        val revised = resumed.copy(parts = resumed.parts + plan(2, "汇总本周"))
        val prompt = checkNotNull(corePlanPrompt(listOf(revised))).receipt
        assertTrue(prompt.contains("汇总本周"))
        assertFalse(prompt.contains("询问范围"))
        assertEquals(2, currentCorePlan(revised)?.current)
        val finished = revised.copy(parts = revised.parts + plan(0, "汇总本周"))
        assertTrue(checkNotNull(currentCorePlan(finished)).completed)
        assertNull(corePlanPrompt(listOf(finished)))
    }

    @Test
    fun onlyCurrentBranchTurnAndVisiblePartsContribute() = runBlocking {
        val first = plan(1)
        val original = assistant(first)
        val notice = UIMessagePart.Notice("新任务", "合成任务")
        assertNull(corePlanPrompt(listOf(original, UIMessage.user("新的请求"))))
        assertNull(corePlanPrompt(listOf(original, UIMessage.assistant("另一轮"))))
        assertNull(corePlanPrompt(listOf(assistant(first, notice))))
        assertEquals(2, currentCorePlan(assistant(first, notice, plan(2)))?.current)
        assertNull(currentCorePlan(original.copy(contextState = ContextMessageState(excluded = true))))
        assertNull(currentCorePlan(original.copy(contextState = ContextMessageState(excludedParts = setOf(0)))))
        assertNull(currentCorePlan(original.copy(role = MessageRole.USER)))
    }

    @Test
    fun invalidOrUnexecutedChangesNeverReplaceTheLastSuccess() = runBlocking {
        val first = plan(1)
        val second = plan(2)
        val invalid = listOf(
            plan(-1), plan(3), plan(2, "  "),
            second.copy(output = emptyList()),
            second.copy(output = listOf(UIMessagePart.Text("""{"error":"failed"}"""))),
            second.copy(input = "{"),
            second.copy(approvalState = ToolApprovalState.Pending),
            second.copy(approvalState = ToolApprovalState.Denied("no")),
            second.copy(approvalState = ToolApprovalState.Answered("no")),
        )
        for (part in invalid) {
            assertNull(currentCorePlan(assistant(part)))
            assertEquals(1, currentCorePlan(assistant(first, part))?.current)
        }
    }
}
