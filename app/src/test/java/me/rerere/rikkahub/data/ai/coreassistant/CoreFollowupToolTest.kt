package me.rerere.rikkahub.data.ai.coreassistant

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import kotlin.uuid.Uuid

class CoreFollowupToolTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val now = Instant.parse("2026-12-22T00:00:00Z").toEpochMilli()

    @Test
    fun onlyListCanSkipApprovalAndListOmitsPrivateContent() {
        fun approval(
            action: String
        ) = followupNeedsApproval(Json.parseToJsonElement("""{"action":"$action"}""").jsonObject)
        assertFalse(approval("list"))
        for (action in listOf("create", "pause", "resume", "remove", "unknown")) assertTrue(approval(action))
        val task = CoreTask(draft = CoreTaskDraft("提醒", "私有原文", afterReply = "私有指令"), detail = "私有详情")
        val info = task.followupInfo()
        assertEquals(task.id.toString(), info["id"].toString().trim('"'))
        assertFalse(info.toString().contains("私有"))
    }

    @Test
    fun relativeMessageDefaultsToOnceInNewThreadAndKeepsLiteralText() {
        val args = Json.decodeFromString<FollowupArgs>(
            """{"action":"create","title":"提醒","kind":"message","prompt":"  保持原文  ","in_minutes":5}""",
        )
        val draft = args.draft(now, zone)
        assertNull(args.thread)
        assertFalse(draft.background)
        assertNull(draft.targetId)
        assertEquals(CoreRepeat.Once, draft.repeat)
        assertEquals(CoreTaskKind.Message, draft.kind)
        assertEquals(now + 300_000L, draft.at)
        assertEquals("  保持原文  ", draft.prompt)
        assertTrue(runCatching { args.copy(minutes = 0).draft(now, zone) }.isFailure)
        assertTrue(runCatching { args.copy(at = "2026-12-22 09:00").draft(now, zone) }.isFailure)
        assertTrue(runCatching { args.copy(thread = "other").draft(now, zone) }.isFailure)
    }

    @Test
    fun targetedIntervalRequiresAnUnambiguousDestinationAndPositiveMinutes() {
        val target = Uuid.random()
        val args = Json.decodeFromString<FollowupArgs>(
            """{"action":"create","title":"跟进","kind":"agent","prompt":"汇总","in_minutes":1,"repeat":"interval",
                "interval_minutes":1,"background":true,"conversation_id":"$target"}""",
        )
        val draft = args.draft(now, zone)
        assertTrue(draft.background)
        assertEquals(target, draft.targetId)
        val writer = args.copy(kind = "message", writeWithCore = true)
        assertFalse(writer.draft(now, zone).writingTools)
        val full = writer.copy(writingTools = true).draft(now, zone)
        assertTrue(full.writingTools)
        assertEquals("true", CoreTask(draft = full).followupInfo()["writing_tools"].toString())
        assertEquals(CoreRepeat.Interval, draft.repeat)
        assertEquals(1, draft.intervalMinutes)
        assertTrue(runCatching { args.copy(thread = "here").draft(now, zone) }.isFailure)
        assertTrue(runCatching { args.copy(intervalMinutes = 0).draft(now, zone) }.isFailure)
        assertTrue(runCatching { args.copy(intervalMinutes = null).draft(now, zone) }.isFailure)
    }

    @Test
    fun localQuestionKeepsReplyInstructionsAndRejectsPastTimes() {
        val args = Json.decodeFromString<FollowupArgs>(
            """{"action":"create","title":"回访","kind":"question","prompt":"进度？","at":"2026-12-22 09:00",
                "options":["完成","待办"],"after_reply":"汇总答复","repeat":"weekdays","thread":"here"}""",
        )
        val draft = args.draft(now, zone)
        assertEquals(now + 3_600_000L, draft.at)
        assertEquals(CoreRepeat.Weekdays, draft.repeat)
        assertEquals(listOf("完成", "待办"), draft.options)
        assertEquals("汇总答复", draft.afterReply)
        assertTrue(runCatching { args.draft(draft.at + 1, zone) }.isFailure)
        assertTrue(runCatching { args.copy(kind = "agent").draft(now, zone) }.isFailure)
    }
}
