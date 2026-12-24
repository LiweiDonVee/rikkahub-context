package me.rerere.ai.context

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.ui.ServerToolMetadata
import me.rerere.ai.ui.ServerToolProtocol
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class WebSearchFieldsTest {
    @Test
    fun importedQueriesStayInSyncWithoutChangingProtocol() {
        val source = """{"type":"TOOL_SEARCH","status":"FINISHED","queries":["old"],
            "results":[{"url":"https://example.test","title":"old title","rank":1}]}"""
        val tool = UIMessagePart.ServerTool(
            toolCallId = "deepseek:synthetic",
            toolName = "search",
            status = ServerToolStatus.COMPLETED,
            input = Json.parseToJsonElement("""{"queries":["old"]}"""),
            output = Json.parseToJsonElement(source),
            metadata = ServerToolMetadata(protocol = ServerToolProtocol.DEEPSEEK_EXPORT).toMetadata(),
        )
        val values = tool.webSearchFields().map { it.value }
        assertEquals(listOf("old", "https://example.test", "old title"), values)
        assertSame(tool, tool.withWebSearchValues(values))
        val edited = tool.withWebSearchValues(values.map { it.replace("old", "new") })
        assertEquals(Json.parseToJsonElement(source.replace("old", "new")), edited.output)
        assertEquals(edited.output!!.jsonObject["queries"], edited.input!!.jsonObject["queries"])
        assertEquals(tool.metadata, edited.metadata)
        assertTrue(tool.copy(toolName = "find").webSearchFields().isEmpty())
        assertTrue(tool.copy(status = ServerToolStatus.IN_PROGRESS).webSearchFields().isEmpty())
    }
}
