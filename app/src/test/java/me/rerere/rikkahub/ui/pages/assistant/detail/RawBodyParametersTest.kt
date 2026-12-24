package me.rerere.rikkahub.ui.pages.assistant.detail

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.provider.CustomBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class RawBodyParametersTest {
    @Test
    fun previewAndMergeOnlySelectedKeysWithOriginalJsonTypes() {
        val existing = listOf(
            CustomBody("unrelated", JsonPrimitive(true)),
            CustomBody("options", JsonPrimitive("old")),
            CustomBody("options", JsonPrimitive("duplicate")),
            CustomBody("stop", JsonPrimitive("unchanged")),
        )
        val request = BodyParameters(
            """{"options":{"x":false},"temperature":0.65,"stop":"ignored","ids":[1,"2",null],"cache":null}""",
            importing = true,
        )
        assertEquals(existing, request.merge(existing, emptySet()))
        val saved = request.merge(existing, setOf("cache", "options", "temperature", "ids"))
        assertEquals(
            listOf(
                existing.first(),
                CustomBody("options", Json.parseToJsonElement("""{"x":false}""")),
                existing.last(),
                CustomBody("temperature", JsonPrimitive(0.65)),
                CustomBody("ids", Json.parseToJsonElement("""[1,"2",null]""")),
                CustomBody("cache", Json.parseToJsonElement("null")),
            ),
            saved,
        )
    }

    @Test
    fun omitsTurnFieldsAndWholeSensitiveContainersIncludingEscapedPaths() {
        val raw = """
            {
              "input":[], "messages":[], "model":"test", "stream":true, "tools":[], "system":"test",
              "instructions":"test", "contents":[], "systemInstruction":{}, "previous_response_id":"test",
              "previous_interaction_id":"test", "prompt_cache_key":"test",
              "headers":{"test":"value"}, "api_key":"synthetic", "nested/~":[{"X-API-Key":"synthetic"}],
              "options":{"user":{"Authorization":"synthetic"}}, "nested":{"token":"synthetic"},
              "authData":["Bearer synthetic"], "reasoning":{"max_tokens":1000}, "max_output_tokens":42
            }
        """.trimIndent()
        val request = BodyParameters(raw, importing = true)
        val expected = setOf("reasoning", "max_output_tokens")
        assertEquals(expected, request.fields.keys)
        assertEquals(expected, request.merge(emptyList(), request.fields.keys + "options").map { it.key }.toSet())
        assertEquals(
            setOf("model", "tools"),
            BodyParameters(
                """{"model":"test","tools":[],"auth":{"secret":"synthetic"}}""",
                importing = false
            ).fields.keys,
        )
    }

    @Test
    fun rejectsMalformedOrNonObjectBodies() {
        for (invalid in listOf(
            "[]",
            "{",
            "null",
            """{"temperature": invalid}""",
            """{"temperature": 0.5} trailing"""
        )) {
            assertThrows(Exception::class.java) { BodyParameters(invalid, importing = true) }
        }
    }
}
