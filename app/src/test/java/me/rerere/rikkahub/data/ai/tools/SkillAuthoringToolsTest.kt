package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationConfig
import me.rerere.rikkahub.data.model.withConversation
import me.rerere.rikkahub.data.model.withoutConversationFields
import me.rerere.rikkahub.data.skills.SkillFrontmatterParser
import me.rerere.rikkahub.data.skills.SkillMetadata
import me.rerere.rikkahub.data.skills.SkillValidator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SkillAuthoringToolsTest {
    @get:Rule val temp = TemporaryFolder()
    private val draft = SkillProposal("draft-news", "News: use #local examples", "Follow [A](references/a.md)", listOf(
        SkillReference("references/a.md", "Example A"),
        SkillReference("references/nested/B #2.txt", "Example B"),
    ))

    @Test
    fun previewMatchesTheInstallableFilesAndExistingLinksAreNotDuplicated() {
        val files = draft.documents()
        val document = files.getValue("SKILL.md")
        assertEquals(draft.name, SkillValidator.validate(document).getOrThrow())
        assertEquals(draft.description, SkillFrontmatterParser.parse(document)["description"])
        val body = SkillFrontmatterParser.extractBody(document)
        assertEquals(1, body.split("references/a.md").size - 1)
        assertTrue(body.contains("references/nested/B %232.txt"))
        assertEquals("Example B", files.getValue("references/nested/B #2.txt"))
        assertEquals(3, files.size)
        assertEquals(files, skillProposal(Json.parseToJsonElement(Json.encodeToString(draft))).documents())
    }

    @Test
    fun draftCanOnlyAddDistinctTextReferencesInsideTheNewSkill() {
        val invalid = listOf("../a.md", "references/../a.md", "references/./x.md", "references\\x.txt",
            "/references/a.md", "SKILL.md", "scripts/code.md", "references/run.sh", "references//a.md")
        for (path in invalid) {
            assertTrue(
                path,
                runCatching { draft.copy(references = listOf(SkillReference(path, "invalid"))).documents() }.isFailure
            )
        }
        assertTrue(
            runCatching { draft.copy(references = draft.references + draft.references.first()).documents() }.isFailure
        )
        assertTrue(
            runCatching {
                draft.copy(
                    references = draft.references + SkillReference("references/a.md/b.md", "x")
                ).documents()
            }.isFailure
        )
        assertTrue(runCatching { draft.copy(name = "../other").documents() }.isFailure)
    }

    @Test
    fun onlySelectedSkillMainAndListedReferenceTextAreReadable() {
        val dir = temp.newFolder("source")
        val source = SkillMetadata(draft.name, draft.description, skillDir = dir, builtin = true)
        draft.documents().forEach { (path, text) ->
            dir.resolve(path).apply {
                parentFile?.mkdirs()
                writeText(text)
            }
        }
        dir.resolve("scripts").mkdir()
        dir.resolve("scripts/data.txt").writeText("private")
        fun read(name: String, path: String = "") = readSkillSource(listOf(source), buildJsonObject {
            put("name", name)
            put("path", path)
        })
        assertEquals(1, readSkillSource(listOf(source), buildJsonObject {}).getValue("skills").jsonArray.size)
        assertEquals(2, read(source.name).getValue("references").jsonArray.size)
        assertEquals(JsonPrimitive("Example B"), read(source.name, "references/nested/B #2.txt")["content"])
        assertTrue(runCatching { read("unselected") }.isFailure)
        assertTrue(runCatching { read(source.name, "scripts/data.txt") }.isFailure)
        assertTrue(runCatching { read(source.name, "../other/SKILL.md") }.isFailure)
    }

    @Test
    fun authoringIsOptInAndChatChangesDoNotLeakIntoTheAssistant() {
        val legacy = Json.decodeFromString<ConversationConfig>("""{"enabledSkills":["seed"]}""")
        assertFalse(legacy.enableSkillAuthoring)
        val stored = Assistant()
        assertFalse(stored.enableSkillAuthoring)
        val conversation =
            Conversation(
                assistantId = stored.id,
                messageNodes = emptyList(),
                config = legacy.copy(enableSkillAuthoring = true)
            )
        val selected = stored.withConversation(conversation)
        assertTrue(selected.enableSkillAuthoring)
        assertEquals(setOf("seed"), selected.enabledSkills)
        assertFalse(selected.withoutConversationFields(conversation, stored).enableSkillAuthoring)
        assertFalse(selected.withConversation(conversation.copy(config = legacy)).enableSkillAuthoring)
    }
}
