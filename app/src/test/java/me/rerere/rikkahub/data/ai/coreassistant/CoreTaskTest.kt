package me.rerere.rikkahub.data.ai.coreassistant

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.prompts.buildCoreMemoryPrompt
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MemoryFile
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.withToolApproval
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.ZoneId
import kotlin.uuid.Uuid

class CoreTaskTest {
    private fun time(utc: String) = Instant.parse(utc).toEpochMilli()
    private val zone = ZoneId.of("America/New_York")

    @Test fun replyReadsOnlyTheTailAndRequiresTheActiveOccurrence() {
        val task = CoreTask(draft = CoreTaskDraft("Fixture", "Prompt"))
        val filler = MessageNode.of(UIMessage.user("Older"))
        val marker = MessageNode.of(UIMessage.user("Trigger").copy(id = task.occurrence))
        val answer = MessageNode(messages = listOf(UIMessage.assistant("Other"), UIMessage.assistant("Answer")), selectIndex = 1)
        var reads = 0
        val nodes = object : AbstractList<MessageNode>() {
            override val size = 10_000
            override fun get(index: Int): MessageNode {
                reads++
                return when (index) {
                    size - 1 -> answer
                    size - 2 -> marker
                    else -> filler
                }
            }
        }
        val chat = Conversation(assistantId = CORE_ASSISTANT_ID, messageNodes = nodes)
        val oldIndex = chat.currentMessages.indexOfLast { it.id == task.occurrence }
        assertEquals(answer.currentMessage, chat.currentMessages.drop(oldIndex + 1).lastOrNull())
        val oldReads = reads
        reads = 0
        assertEquals("Answer", chat.replyTo(task))
        assertTrue(reads <= 3)
        println("core-reply: 10000 nodes, node reads before=$oldReads after=$reads")
        val inactive = marker.copy(messages = marker.messages + filler.currentMessage, selectIndex = 1)
        assertEquals("", chat.copy(messageNodes = listOf(inactive, answer)).replyTo(task))
        assertEquals("", chat.copy(messageNodes = listOf(answer, marker)).replyTo(task))
    }

    @Test fun streamedTasksRemainCompatibleWithExistingJson() = runBlocking {
        val legacy = Json { encodeDefaults = true; ignoreUnknownKeys = true }
        val draft = CoreTaskDraft("定时 🕘", "合成内容\n".repeat(3000), repeat = CoreRepeat.Interval)
        val tasks = listOf(CoreTask(draft = draft, status = CoreTaskStatus.WaitingReply, pending = setOf("call")))
        val bytes = legacy.encodeToString(tasks).encodeToByteArray()
        assertEquals(tasks, TaskSerializer.readFrom(bytes.inputStream()))
        val output = ByteArrayOutputStream()
        TaskSerializer.writeTo(tasks, output)
        assertEquals(tasks, legacy.decodeFromString<List<CoreTask>>(output.toByteArray().decodeToString()))
    }

    @Test fun promptOnlyWritingKeepsPreferencesWithoutAdvertisingUnavailableTools() {
        val files = listOf(
            MemoryFile(MemoryFile.PREFERENCES_PATH, "prefer short notes", 1L),
            MemoryFile("/projects/other.md", "another conversation", 2L),
        )
        val writing = buildCoreMemoryPrompt(files, withTools = false)
        assertTrue("prefer short notes" in writing)
        assertFalse("other.md" in writing || "another conversation" in writing)
        assertFalse("memory_write" in writing || "memory_read" in writing)
        assertTrue(buildCoreMemoryPrompt(emptyList(), withTools = false).isEmpty())
        val ordinary = buildCoreMemoryPrompt(files)
        assertTrue("other.md" in ordinary && "memory_write" in ordinary)
    }

    @Test fun calendarKeepsLocalClockAfterDstAndSkipsMissedOccurrences() {
        val start = time("2026-03-06T14:00:00Z") // Friday at 09:00
        val draft = CoreTaskDraft("复盘", "检查", at = start, repeat = CoreRepeat.Weekdays)
        assertEquals(time("2026-03-09T13:00:00Z"), draft.nextAfter(start, zone))
        assertEquals(time("2026-03-13T13:00:00Z"), draft.copy(repeat = CoreRepeat.Weekly).nextAfter(start, zone))
        assertEquals(time("2026-03-16T13:00:00Z"), draft.nextAfter(time("2026-03-14T03:00:00Z"), zone))
        val interval = draft.copy(repeat = CoreRepeat.Interval, intervalMinutes = 10)
        assertEquals(start + 40 * 60_000L, interval.nextAfter(start + 37 * 60_000L, zone))
        assertEquals(start, interval.firstTime(start - 10_000, zone))
        assertNull(draft.copy(repeat = CoreRepeat.Once).nextAfter(start, zone))
    }

    @Test fun onlyInterpretMenusInTheGeneratedBodyOfAnAutomaticQuestion() {
        val menu = "打样用哪种纸？\n选项：\n- 棉纸\n- 宣纸"
        val target = Uuid.random()
        val draft = CoreTaskDraft("选纸", menu, CoreTaskKind.Question, targetId = target)
        val manual = CoreTask(draft = draft)
        val writer = CorePeer(Uuid.random(), "撰写", CORE_ASSISTANT_ID, null)
        val generated = manual.copy(origin = writer, outbound = menu, draft = draft.copy(writeWithCore = true))
        fun input(task: CoreTask) = task.delivery(100L).last().getTools().single().input
        assertTrue("\"selection_type\":\"text\"" in input(manual))
        assertTrue("\"options\":[\"棉纸\",\"宣纸\"]" in input(generated))
        val explicit = generated.copy(draft = generated.draft.copy(options = listOf("已经确认", "尚未确认")))
        assertTrue("\"options\":[\"已经确认\",\"尚未确认\"]" in input(explicit))
    }

    @Test fun writerInstructionsAndPrivateTitlesStayOutOfThePublicDelivery() {
        val recipient = CorePeer(Uuid.random(), "作品集", Uuid.random(), null)
        val author = CorePeer(Uuid.random(), "核心助手", CORE_ASSISTANT_ID, null)
        val draft = CoreTaskDraft("私有标题", "私有指令", CoreTaskKind.Message, writeWithCore = true)
        assertTrue(runCatching { draft.normalized() }.isFailure)
        val directed = draft.copy(targetId = recipient.id, targetLabel = recipient.title).normalized()
        assertTrue(runCatching { directed.copy(kind = CoreTaskKind.Agent).normalized() }.isFailure)
        val writer = CoreTask(draft = directed, destination = recipient)
        val notice = writer.delivery(10_000).single().parts.single() as UIMessagePart.Notice
        assertTrue("私有指令" in notice.text && CORE_QUIET in notice.text)
        assertFalse(notice.metadata.toString().contains("core_contact_kind"))
        val ready = writer.copy(origin = author, outbound = "今天看看封面吗？", conversationId = recipient.id, recipient = recipient.assistantId)
        val note = ready.delivery(10_000).single()
        assertEquals("今天看看封面吗？", note.toText())
        assertFalse("私有" in note.toString())
        val question = ready.copy(draft = directed.copy(kind = CoreTaskKind.Question, afterReply = "私有后续指令")).delivery(10_000)
        assertFalse("私有" in question.toString())
        val call = question.last().getTools().single()
        assertTrue(call.isContactQuestion && "今天看看封面吗？" in call.input)
    }

    @Test fun addressedQuestionKeepsProvenanceAndSendsNoPrivateFollowUpInstructionToRecipient() {
        val from = CorePeer(Uuid.random(), "发起", CORE_ASSISTANT_ID, null)
        val draft = CoreTaskDraft("进度", "准备好了吗？", CoreTaskKind.Question,
            options = listOf("好了", "未完成"), afterReply = "only-at-origin", targetId = Uuid.random())
        val task = CoreTask(draft = draft, origin = from)
        val delivery = task.delivery(10_000)
        assertTrue(delivery.first().isNoticeOnly)
        assertFalse((delivery.first().parts.single() as UIMessagePart.Notice).text.contains("only-at-origin"))
        val question = delivery.last().getTools().single()
        assertTrue(question.isPending)
        assertTrue(question.metadata.toString().contains(from.id.toString()))
        val chat = Conversation.ofId(Uuid.random(), messages = delivery.map { MessageNode.of(it) })
        val answered = checkNotNull(chat.withToolApproval(question.toolCallId, ToolApprovalState.Answered("好了")))
        val finished = answered.completeContactReply(setOf(question.toolCallId))
        val saved = finished.currentMessages.last().getTools().single()
        assertEquals("好了", (saved.output.single() as UIMessagePart.Text).text)
        assertEquals(finished, finished.completeContactReply(setOf(question.toolCallId)))
        assertNull(finished.withToolApproval(question.toolCallId, ToolApprovalState.Answered("覆写")))
    }
}
