package me.rerere.rikkahub.data.ai.coreassistant

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreAdjustmentTest {
    private val reference = UIMessage.user("reference")
    private val message = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(
            UIMessagePart.Text("old 🌿 old suffix"),
            UIMessagePart.Reasoning("other reasoning"),
        )
    )
    private val field = message.adjustmentFields().first()
    private val ref = CoreAdjustmentTarget(reference.adjustmentFields().single(), referenceOnly = true)
    private val last = CoreAdjustmentTarget(field, 7, 10)
    private val task = CoreAdjustment(listOf(ref, last))

    @Test
    fun selectionUsesFrozenOffsetsAndKeepsCompleteUnicodeCharacters() {
        assertEquals("old", last.value)
        assertEquals("old 🌿 new suffix", last.replaceWith("new"))
        assertEquals("🌿", field.selectedRange(5, 6).value)
        assertEquals("🌿", field.selectedRange(4, 5).value)
        assertThrows(IllegalArgumentException::class.java) { CoreAdjustmentTarget(field, 5, 6) }
        assertThrows(IllegalArgumentException::class.java) { ref.replaceWith("never") }
    }

    @Test
    fun promptIncludesOnlyTheSpecifiedExcerptAndReferenceAfterRefinement() {
        val messages = listOf(reference, UIMessage.user("other conversation text"), message)
        val prompt = task.prompt(messages, "polish", mapOf(last to "{{user}} refined"))
        assertTrue("reference_only" in prompt && "{{user}} refined" in prompt && "polish" in prompt)
        assertTrue("partial" in prompt && "reference" in prompt)
        for (hidden in listOf(
            "old",
            "suffix",
            "🌿",
            "other reasoning",
            "other conversation text",
            message.id.toString()
        )) {
            assertFalse(hidden in prompt)
        }
        assertThrows(IllegalArgumentException::class.java) { CoreAdjustment(listOf(ref)) }
        assertThrows(
            IllegalArgumentException::class.java
        ) { CoreAdjustment(listOf(last, last.copy(referenceOnly = true))) }
    }

    @Test
    fun replyHasToPointToEditableFieldsExactlyOnceAndKeepUserWhitespace() {
        val reply = """{"edits":[{"id":1,"text":"  a\nb "}]}"""
        assertEquals(mapOf(last to "  a\nb "), task.readSuggestions("```json\n$reply\n```"))
        assertEquals(emptyMap<CoreAdjustmentTarget, String>(), task.readSuggestions("""{"edits":[]}"""))
        listOf(
            """[{"id":1,"text":"ok"},{"id":2,"text":"foreign"}]""",
            """[{"id":1,"text":"a"},{"id":1,"text":"b"}]""",
            """[{"id":1,"text":null}]""",
            "not json",
        ).forEach { answer ->
            assertThrows(RuntimeException::class.java) { task.readSuggestions(answer) }
        }
    }
}
