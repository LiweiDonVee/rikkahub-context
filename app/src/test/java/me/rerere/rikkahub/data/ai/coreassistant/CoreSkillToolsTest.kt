package me.rerere.rikkahub.data.ai.coreassistant

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class CoreSkillToolsTest {
    @get:Rule val temp = TemporaryFolder()
    private val local by lazy { temp.newFolder("local") }
    private val builtin by lazy { temp.newFolder("builtin") }
    private val files by lazy { CoreSkillFiles(local, builtin) }
    private val folder get() = local.resolve("sample")

    private fun invoke(action: String, vararg values: Pair<String, String>) = files.applyAction(
        buildJsonObject {
            put("action", action)
            put("name", "sample")
            values.forEach { (key, value) -> put(key, value) }
        },
        setOf("sample"),
    )

    private fun create() = invoke("create", "description" to "example", "content" to "Use the table.")

    private fun reject(action: () -> Unit) = assertTrue(runCatching(action).isFailure)

    @Test
    fun createDiscoverAndEditPreservesOtherFieldsAndReferences() {
        create()
        val path = "references/group/table.md"
        invoke("add_reference", "path" to path, "content" to "one and two")
        val listing = invoke("list", "query" to "EXAMPLE")["skills"]!!.jsonArray.single().jsonObject
        assertEquals("true", listing["enabled"]!!.jsonPrimitive.content)
        assertEquals(path, invoke("read")["references"]!!.jsonArray.single().jsonPrimitive.content)
        val main = folder.resolve("SKILL.md")
        main.writeText(main.readText().replace("description:", "compatibility: mobile\ndescription:"))
        invoke("replace", "old_text" to "the table", "new_text" to "the chart")
        assertTrue(main.readText().contains("compatibility: mobile"))
        assertTrue(main.readText().contains("Use the chart."))
        invoke("replace", "path" to path, "old_text" to "two", "new_text" to "three")
        reject { invoke("replace", "path" to path, "old_text" to "two", "new_text" to "four") }
        reject { invoke("replace", "path" to path, "old_text" to "e", "new_text" to "X") }
        reject { invoke("replace", "old_text" to "sample", "new_text" to "renamed") }
        reject { invoke("add_reference", "path" to path, "content" to "overwrite") }
        reject { create() }
        assertEquals("one and three", invoke("read", "path" to path)["content"]!!.jsonPrimitive.content)
    }

    @Test
    fun builtinIsReadOnlyAndCannotBeShadowedByCreate() {
        val main = builtin.resolve("sample/SKILL.md")
        main.parentFile!!.mkdirs()
        main.writeText("---\nname: sample\ndescription: example\n---\nOriginal")
        assertEquals("true", invoke("read")["builtin"]!!.jsonPrimitive.content)
        reject { create() }
        reject { invoke("replace", "old_text" to "Original", "new_text" to "Changed") }
        reject { invoke("add_reference", "path" to "references/x.md", "content" to "new") }
        assertEquals("Original", main.readLines().last())
    }

    @Test
    fun rejectTraversalScriptsAndBinaryFiles() {
        create()
        for (path in listOf(
            "../out.md",
            "references/../out.md",
            "references/..\\out.txt",
            "scripts/run.sh",
            "references/code.py",
            "/private/a.txt",
            "references/C:/a.md",
            "references//name.txt"
        )) {
            reject { invoke("add_reference", "path" to path, "content" to "bad") }
        }
        val binary = folder.resolve("references/file.txt")
        binary.parentFile!!.mkdirs()
        binary.writeBytes(byteArrayOf(0, 1))
        reject { invoke("read", "path" to "references/file.txt") }
        reject { invoke("replace", "path" to "references/file.txt", "old_text" to "x", "new_text" to "z") }
        assertTrue(invoke("read")["references"]!!.jsonArray.isEmpty())
        binary.writeBytes(byteArrayOf(-1, -2, -3))
        reject { invoke("read", "path" to "references/file.txt") }
        reject { invoke("create", "name" to "../unsafe", "description" to "test", "content" to "bad") }
    }

    @Test
    fun rejectLinkedDirectoriesEvenWhenTheyPointInsideTheSkill() {
        create()
        val scripts = folder.resolve("scripts").apply { mkdirs() }
        scripts.resolve("private.txt").writeText("untouched")
        val link = folder.resolve("references")
        assumeTrue(runCatching { Files.createSymbolicLink(link.toPath(), scripts.toPath()) }.isSuccess)
        try {
            reject { invoke("read", "path" to "references/private.txt") }
            reject { invoke("add_reference", "path" to "references/new.md", "content" to "bad") }
            assertTrue(invoke("read")["references"]!!.jsonArray.isEmpty())
            assertEquals(listOf("private.txt"), scripts.list()!!.toList())
        } finally {
            Files.delete(link.toPath())
        }
    }
}
