package me.rerere.rikkahub.data.model

import me.rerere.ai.ui.UIMessage
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class LocalContextCopyTest {
    private val history = Conversation.ofId(Uuid.random(), messages = listOf("A", "B", "C").map {
        MessageNode.of(UIMessage.user(it))
    })

    @Test fun activePathCanCopyItsOwnAnchorAndLaterRowsBeforeTheAnchor() {
        val anchor = history.messageNodes[1]
        val selected = setOf(history.currentMessages.last().id, anchor.currentMessage.id)
        val draft = history.prepareContextCopy(selected, "original")
        LocalContextCopy(history, history, null).validate(history, history)
        val copies = draft.materialize { error("No files") }.map { MessageNode.of(it) }
        val saved = history.insertContextNodes(ContextInsertionPosition.Before(anchor.id), copies)
        assertEquals(listOf("A", "B", "C", "B", "C"), saved.currentMessages.map { it.toText() })
        assertEquals(5, saved.currentMessages.map { it.id }.distinct().size)
        assertEquals(5, saved.messageNodes.map { it.id }.distinct().size)
        assertEquals(history.messageNodes, saved.messageNodes.filterNot { it in copies })
    }

    @Test fun rejectDeletedAnchorOrSourceAndInPlaceRevisionsSincePreview() {
        val shorter = history.copy(messageNodes = history.messageNodes.dropLast(1))
        val preview = LocalContextCopy(history, shorter, "sibling")
        preview.validate(history, shorter)
        assertThrows(IllegalArgumentException::class.java) { preview.validate(shorter, shorter) }
        assertThrows(IllegalArgumentException::class.java) { preview.validate(history, null) }
        val changed = shorter.copy(messageNodes = shorter.messageNodes.map {
            it.copy(messages = listOf(it.currentMessage.copy(parts = UIMessage.user("edited").parts)))
        })
        assertThrows(IllegalArgumentException::class.java) { preview.validate(history, changed) }
        assertThrows(IllegalArgumentException::class.java) {
            LocalContextCopy(history, history, null).validate(history.copy(id = Uuid.random()), history)
        }
    }
}
