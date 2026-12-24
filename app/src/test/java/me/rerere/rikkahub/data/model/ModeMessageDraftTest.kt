package me.rerere.rikkahub.data.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.context.ContextPartDraft
import me.rerere.ai.context.contextDraft
import me.rerere.ai.context.isUserAuthored
import me.rerere.ai.context.saveContextDraft
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.data.ai.transformers.ModeSequenceCompiler
import me.rerere.rikkahub.data.skills.SkillMetadata
import me.rerere.rikkahub.data.skills.contextSkillResult
import me.rerere.rikkahub.ui.components.context.SearchWebItem
import me.rerere.rikkahub.ui.components.context.applyTo
import me.rerere.rikkahub.ui.components.context.searchWebDraft
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.time.Clock
import kotlin.uuid.Uuid

class ModeMessageDraftTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val question = "a \"quote\"\n{{last_assistant}}"
    private val file = "file:///data/user/0/${BuildConfig.APPLICATION_ID}/files/upload/${Uuid.random()}"

    private fun compile(row: ModeMessage) = ModeSequenceCompiler(
        listOf(UIMessage.assistant("prior"), UIMessage.user(question))
    ).compile(PromptInjection.ModeInjection(sequence = listOf(row))).single()

    private fun roundTrip(row: ModeMessage): ModeMessage {
        assertNull(modeSequenceError(listOf(row)))
        val persisted = Json.decodeFromString<ModeMessage>(Json.encodeToString(row))
        val editor = persisted.toEditorMessage()
        return editor.saveContextDraft(editor.contextDraft()).toModeMessage().also { assertEquals(row, it) }
    }

    @Test
    fun oldSequenceKeepsLiteralDraftAndOnlyCompilesPlaceholdersWhenSending() {
        val row = Json.decodeFromString<ModeMessage>(
            """{"parts":[{"kind":"reasoning","text":"read {{last_user}}"},
                {"kind":"tool","toolName":"first","result":"{{last_assistant}}"},
                {"kind":"tool","toolName":"second","parallel":true},
                {"kind":"tool","toolName":"third"},{"text":"{{last_user}}"}]}"""
        )
        val sent = compile(roundTrip(row))
        assertTrue(sent.isSynthetic)
        val reasoning = sent.parts.first() as UIMessagePart.Reasoning
        assertTrue(reasoning.isUserAuthored)
        assertEquals("read $question", reasoning.reasoning)
        assertEquals(question, (sent.parts.last() as UIMessagePart.Text).text)
        val tools = sent.getTools()
        assertEquals(listOf("first", "second", "third"), tools.map { it.toolName })
        assertEquals(listOf("prior", "", ""), tools.map { (it.output.single() as UIMessagePart.Text).text })
        assertEquals(tools[0].toolBatchId, tools[1].toolBatchId)
        assertNotEquals(tools[1].toolBatchId, tools[2].toolBatchId)
    }

    @Test
    fun skillSourcesAndPendingCallsBecomeCompletedContextWithoutRuntimeState() {
        val dir = temp.newFolder("demo")
        dir.resolve("SKILL.md").writeText("---\nname: Demo\ndescription: synthetic\n---\nmain")
        val ref = "references/nested/demo.md"
        dir.resolve(ref).apply { parentFile.mkdirs() }.writeText("reference")
        val skill = SkillMetadata("Demo", "synthetic", skillDir = dir)
        val batch = Uuid.random()
        val signature = buildJsonObject { put("signature", "opaque") }
        val sources = listOf(null, ref).map { path ->
            val args = buildJsonObject {
                put("name", skill.name)
                if (path != null) put("path", path)
            }
            UIMessagePart.Tool(
                "original-$path", "use_skill", args.toString(), listOf(skill.contextSkillResult(path)),
                approvalState = ToolApprovalState.Pending, metadata = signature,
                startedAt = Clock.System.now(), finishedAt = Clock.System.now(), toolBatchId = batch,
            )
        }
        val pending = UIMessagePart.Tool("original-empty", "manual", "{}", approvalState = ToolApprovalState.Pending)
        val draft = UIMessage.assistant("original-body").saveContextDraft(
            (sources + pending).map { ContextPartDraft(it) } +
                ContextPartDraft(UIMessagePart.Reasoning("authored", metadata = signature))
        )
        val row = roundTrip(draft.toModeMessage())
        val saved = Json.encodeToString(row)
        listOf("original-", "opaque", "approvalState", "startedAt", "finishedAt", batch.toString()).forEach {
            assertFalse(saved.contains(it))
        }
        assertEquals(listOf("main", "reference"), row.parts.take(2).map { it.result })
        assertEquals(listOf("SKILL.md", ref), row.parts.take(2).map { it.skillPath })
        for (message in listOf(row.toEditorMessage(), compile(row))) {
            val tools = message.getTools()
            assertEquals(3, tools.map { it.toolCallId }.distinct().size)
            assertEquals(sources.map { it.output }, tools.take(2).map { it.output })
            assertEquals(tools[0].toolBatchId, tools[1].toolBatchId)
            assertNotEquals(tools[1].toolBatchId, tools[2].toolBatchId)
            assertEquals(listOf(UIMessagePart.Text("")), tools.last().output)
            assertTrue(tools.all { it.isExecuted && !it.isPending && !it.canResumeExecution })
            assertTrue((message.parts.last() as UIMessagePart.Reasoning).isUserAuthored)
            assertNull(message.contextState.originalParts)
        }
    }

    @Test
    fun structuredSearchAndAnswerResultsPreserveJsonAfterSubstitution() {
        val blank = UIMessagePart.Tool("old", "search_web", "{}")
        val search = requireNotNull(blank.searchWebDraft()).copy(
            query = "{{last_user}}",
            answer = "{{last_assistant}}",
            hasResult = true,
            items = listOf(SearchWebItem(title = "title", text = "{{last_user}}", url = "https://example.invalid")),
        ).applyTo(blank)
        val row = roundTrip(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(search)).toModeMessage())
        assertEquals(search.searchWebDraft(), row.toEditorMessage().getTools().single().searchWebDraft())
        val expanded = requireNotNull(compile(row).getTools().single().searchWebDraft())
        assertEquals(question, expanded.query)
        assertEquals("prior", expanded.answer)
        assertEquals(question, expanded.items.single().text)

        val answer = ModePart(
            kind = ModePartKind.TOOL,
            toolName = "ask_user",
            arguments = """{"questions":[{"id":"q","question":"What?"}]}""",
            result = """{"answers":{"q":"{{last_user}}"}}""",
        )
        val part = compile(
            ModeMessage(parts = listOf(answer))
        ).getTools().single().output.single() as UIMessagePart.Text
        val expected = buildJsonObject { put("answers", buildJsonObject { put("q", question) }) }
        assertEquals(expected, Json.parseToJsonElement(part.text))
    }

    @Test
    fun attachmentsAndMultipleResultPartsKeepOrderButRejectArbitraryReferences() {
        val media = listOf(
            UIMessagePart.Image("$file.png"),
            UIMessagePart.Audio("$file.wav"),
            UIMessagePart.Video("$file.mp4"),
            UIMessagePart.Document("$file.pdf", "附件.pdf", "application/pdf"),
        )
        val user = UIMessage(role = MessageRole.USER, parts = media)
        assertEquals(media, compile(roundTrip(user.toModeMessage())).parts)
        val mixed = listOf(UIMessagePart.Text("{{last_user}}")) + media + UIMessagePart.Text("end")
        val tool = UIMessagePart.Tool("old", "extract", "{}", mixed)
        val row = roundTrip(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(tool)).toModeMessage())
        assertEquals(listOf(UIMessagePart.Text(question)) + mixed.drop(1), compile(row).getTools().single().output)
        for (url in listOf(
            "https://example.invalid",
            "content://other/file",
            "file:///data/private",
            "$file.{{last_user}}",
            "$file.png/../other",
            "$file.png%2F..",
            "$file.png?other=1"
        )) {
            val image = ModePart(ModePartKind.IMAGE, url = url)
            assertNotNull(modeSequenceError(listOf(ModeMessage(parts = listOf(image)))))
            val unsafe = row.copy(parts = listOf(row.parts.single().copy(resultParts = listOf(image))))
            assertTrue(runCatching { compile(unsafe) }.isFailure)
        }
    }
}
