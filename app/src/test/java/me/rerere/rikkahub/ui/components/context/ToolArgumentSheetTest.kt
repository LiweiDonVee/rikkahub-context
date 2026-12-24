package me.rerere.rikkahub.ui.components.context

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.InputSchema
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ToolArgumentSheetTest {
    private fun obj(json: String) = Json.parseToJsonElement(json).jsonObject

    private val schema = InputSchema.Obj(
        properties = obj(
            """
            {
              "query":{"type":"string"},
              "mode":{"type":"string","enum":["a","b"]},
              "limit":{"type":"integer"},
              "ratio":{"type":"number"},
              "flag":{"type":"boolean"},
              "items":{"type":"array"},
              "config":{"type":"object"},
              "unused":{"type":"string","default":"placeholder"}
            }
            """.trimIndent()
        ),
        required = listOf("query"),
    )

    @Test
    fun appliesOnlyExplicitEditsWithoutTypeCoercion() {
        val original = obj("""{"extra":{"nested":null},"mode":"a","unused":null}""")
        val edits = mapOf(
            "query" to " 007 ",
            "mode" to "\"b\"",
            "limit" to "9007199254740993",
            "ratio" to "-1.25e-2",
            "flag" to "false",
            "items" to "[1,true]",
            "config" to """{"n":"1"}""",
            "unused" to null,
        )
        val expected = obj(
            """{"extra":{"nested":null},"query":" 007 ","mode":"b","limit":9007199254740993,"ratio":-1.25e-2,"flag":false,"items":[1,true],"config":{"n":"1"}}"""
        )
        assertEquals(expected, mergeToolArguments(schema, original, edits))
        assertEquals(obj("""{"extra":{"nested":null},"mode":"a","unused":null}"""), original)
        assertEquals(expected, mergeToolArguments(schema, expected, emptyMap()))
    }

    @Test
    fun rejectsMissingRequiredAndInvalidTypedEdits() {
        val original = obj("""{"query":"ok"}""")
        mapOf(
            "query" to null,
            "limit" to "1.2",
            "ratio" to "\"1\"",
            "flag" to "\"true\"",
            "mode" to "\"unknown\"",
            "items" to "{}",
            "config" to "[]",
        ).forEach { (key, value) ->
            assertThrows(IllegalArgumentException::class.java) {
                mergeToolArguments(schema, original, mapOf(key to value))
            }
        }
    }
}
