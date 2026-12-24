package me.rerere.rikkahub.ui.components.context

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchWebDraftTest {
    private fun obj(raw: String) = Json.parseToJsonElement(raw).jsonObject

    private val original = UIMessagePart.Tool(
        toolCallId = "synthetic",
        toolName = "search_web",
        input = """{ "query": "before", "includeDomains":["example.org"], "custom": {"v":null} }""",
        metadata = obj("""{"call":true}"""),
        output = listOf(
            UIMessagePart.Text(
                """
                {
                    "answer":null, "retrievedAt":"2026-01-01T00:00:00Z", "extra":[1,true],
                    "items":[
                        {"id":"ab1234","index":9,"url":"https://example.org","text":"a","title":"A",
                         "publishedDate":null,"highlights":["one"],"score":0.25},
                        {"url":"legacy","opaque":{"nested":true}}
                    ]
                }
                """.trimIndent(),
                metadata = obj("""{"result":true}"""),
            )
        ),
    )

    private fun UIMessagePart.Tool.result() = obj((output.single() as UIMessagePart.Text).text)

    @Test
    fun untouchedRoundTripAndQueryEditKeepOriginalOutput() {
        val draft = original.searchWebDraft()!!
        assertSame(original, draft.applyTo(original))
        val changed = draft.copy(query = "new query").applyTo(original)
        assertEquals(obj(original.input) + ("query" to JsonPrimitive("new query")), obj(changed.input))
        assertSame(original.output, changed.output)
        assertEquals(original.copy(input = changed.input), changed)
    }

    @Test
    fun editsPreserveMetadataAndAbsentFieldsWithoutRenumbering() {
        val draft = original.searchWebDraft()!!
        val edit = draft.items.first().copy(text = "revised", highlights = emptyList())
        val changed = draft.copy(
            items = listOf(edit, draft.items.last()),
            answer = "answer",
            images = listOf("image1", "image2"),
        ).applyTo(original)
        assertEquals(original.copy(output = changed.output), changed)
        assertEquals(original.output.single().metadata, changed.output.single().metadata)
        val before = original.result()
        val after = changed.result()
        assertEquals(before - "items" - "answer", after - "items" - "answer" - "images")
        val old = before.getValue("items").jsonArray
        val new = after.getValue("items").jsonArray
        assertEquals(old.last(), new.last())
        assertEquals(old.first().jsonObject - "text" - "highlights", new.first().jsonObject - "text" - "highlights")
        val reopened = changed.searchWebDraft()!!
        assertEquals(edit, reopened.items.first())
        assertEquals("answer", reopened.answer)
        assertEquals(listOf("image1", "image2"), reopened.images)
    }

    @Test
    fun reorderInsertAndDeleteKeepUnknownFieldsAttachedToTheirItems() {
        val draft = original.searchWebDraft()!!
        val reordered = draft.copy(items = draft.items.reversed()).applyTo(original)
        val old = original.result().getValue("items").jsonArray
        val moved = reordered.result().getValue("items").jsonArray
        assertEquals(old.last().jsonObject + ("index" to JsonPrimitive(1)), moved.first())
        assertEquals(old.first().jsonObject + ("index" to JsonPrimitive(2)), moved.last())
        val added = SearchWebItem(title = "New", text = "text", url = "url", publishedDate = "2026-01-02")
        assertTrue(added.id.matches(Regex("[0-9a-f]{6}")))
        val inserted = draft.copy(items = listOf(added) + draft.items).applyTo(original)
        val entries = inserted.result().getValue("items").jsonArray
        assertEquals(listOf(1, 2, 3).map { JsonPrimitive(it) }, entries.map { it.jsonObject["index"] })
        assertEquals(added.copy(sourceIndex = 0), inserted.searchWebDraft()!!.items.first())
        val deleted = draft.copy(items = listOf(draft.items.last())).applyTo(original)
        assertEquals(moved.first(), deleted.result().getValue("items").jsonArray.single())
        val cleared = draft.copy(items = emptyList()).applyTo(original)
        assertTrue(cleared.isExecuted)
        assertTrue(cleared.searchWebDraft()!!.items.isEmpty())
    }

    @Test
    fun pendingToolCanStayPendingOrGainAResultWithoutInventingRetrievalTime() {
        val pending = original.copy(input = "{}", output = emptyList())
        val draft = pending.searchWebDraft()!!.copy(query = "new")
        assertFalse(draft.applyTo(pending).isExecuted)
        val completed = draft.copy(hasResult = true, items = listOf(SearchWebItem(title = "one"))).applyTo(pending)
        assertTrue(completed.isExecuted)
        assertEquals("new", completed.searchWebDraft()!!.query)
        assertEquals("one", completed.searchWebDraft()!!.items.single().title)
        assertFalse("retrievedAt" in completed.result())
        val blank = pending.copy(output = listOf(UIMessagePart.Text(" ")))
        assertSame(blank, blank.searchWebDraft()!!.applyTo(blank))
        assertEquals(obj("""{"items":[]}"""), draft.copy(hasResult = true).applyTo(blank).result())
    }

    @Test
    fun unsupportedPayloadsRemainInGenericEditor() {
        assertNull(original.copy(toolName = "scrape_web").searchWebDraft())
        assertNull(original.copy(input = """{"query":["x"]}""").searchWebDraft())
        assertNull(original.copy(output = original.output + UIMessagePart.Text("more")).searchWebDraft())
        assertNull(original.copy(output = listOf(UIMessagePart.Image("image"))).searchWebDraft())
        listOf(
            "invalid",
            "{}",
            """{"error":"failed"}""",
            """{"items":[{"url":true}]}""",
            """{"items":[],"images":[{}]}""",
            """{"items":[{"title":"x","highlights":null}]}""",
        ).forEach { raw ->
            assertNull(raw, original.copy(output = listOf(UIMessagePart.Text(raw))).searchWebDraft())
        }
    }
}
