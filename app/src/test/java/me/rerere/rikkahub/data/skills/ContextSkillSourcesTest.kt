package me.rerere.rikkahub.data.skills

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.createSkillTools
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class ContextSkillSourcesTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun skill(body: String): SkillMetadata {
        val dir = temp.newFolder("local")
        dir.resolve("SKILL.md").writeText("---\nname: Demo\ndescription: synthetic\n---\n$body")
        return SkillMetadata("Demo", "synthetic", skillDir = dir)
    }

    @Test
    fun listsNestedReferencesAndLocalLinksOnly() {
        val skill = skill(
            """
            [encoded](./notes/测试%20A+B.md#details) [duplicate](<notes/测试 A+B.md>)
            [other](notes/raw space.txt "Title")
            [example]: notes/example.json
            [outside](%2e%2e/private.md) [remote](https://example.invalid/data) [self](./SKILL.md)
            [malformed](%zz) [missing](absent)
            """.trimIndent()
        )
        val expected = listOf("notes/example.json", "notes/raw space.txt", "notes/测试 A+B.md", "references/层/一 二.md")
        for (path in expected + "notes/unlinked.md") {
            skill.skillDir.resolve(path).apply {
                parentFile.mkdirs()
                writeText("synthetic")
            }
        }
        skill.skillDir.resolve("references/image.bin").writeBytes(byteArrayOf(1, 0, 2))
        temp.newFile("private.md").writeText("outside")
        assertEquals(expected, skill.contextReferencePaths())
        assertTrue(runCatching { skill.contextSkillResult("../private.md") }.isFailure)
    }

    @Test
    fun editorAndToolReturnSameTextAndMetadata() = runBlocking {
        val skill = skill("instructions")
        val ref = "references/sample.md"
        val raw = "---\nname: raw\n---\nkeep this\n"
        skill.skillDir.resolve(ref).apply {
            parentFile.mkdirs()
            writeText(raw)
        }
        val tool = createSkillTools(setOf(skill.name), listOf(skill)).single()
        for (path in listOf(null, ref)) {
            val editor = skill.contextSkillResult(path)
            assertEquals(if (path == null) "instructions" else raw, editor.text)
            assertEquals(buildJsonObject {
                put("context_skill_name", "Demo")
                put("context_skill_path", path ?: "SKILL.md")
            }, editor.metadata)
            val result = tool.execute(buildJsonObject {
                put("name", "Demo")
                if (path != null) put("path", path)
            }).single() as UIMessagePart.Text
            assertEquals(editor.text, result.text)
            assertEquals(editor.metadata, result.metadata)
        }
    }

    @Test
    fun skipsSymlinkLoopAndOutsideLink() {
        val skill = skill("[outside](references/link.md)")
        val dir = skill.skillDir.resolve("references").apply { mkdirs() }.toPath()
        val outside = temp.newFile("outside.md").toPath()
        val link = dir.resolve("link.md")
        val loop = dir.resolve("loop")
        try {
            runCatching {
                Files.createSymbolicLink(link, outside)
                Files.createSymbolicLink(loop, dir)
            }.onFailure { assumeNoException(it) }
            assertEquals(emptyList<String>(), skill.contextReferencePaths())
            assertTrue(runCatching { skill.contextSkillResult("references/link.md") }.isFailure)
        } finally {
            Files.deleteIfExists(loop)
            Files.deleteIfExists(link)
        }
    }
}
