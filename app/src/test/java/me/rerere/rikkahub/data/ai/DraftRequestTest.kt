package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.RenderedRequest
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DraftRequestTest {
    @Test
    fun localImageRequiresExplicitReviewOnlyForTextModel() {
        val images = listOf(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Image("file:///test.png"))))
        val error = assertThrows(DraftPreviewException::class.java) {
            DraftImageCheck.checkImages(Model(), images)
        }
        assertTrue(error.message.orEmpty().contains("发前确认"))
        assertSame(images, DraftImageCheck.checkImages(Model(inputModalities = listOf(Modality.IMAGE)), images))
        val inline =
            listOf(
                UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Image("data:image/png;base64,YQ==")))
            )
        assertThrows(DraftPreviewException::class.java) { DraftImageCheck.checkImages(Model(), inline) }
        val text = listOf(UIMessage.user("file:///test.png"))
        assertSame(text, DraftImageCheck.checkImages(Model(), text))
    }

    @Test
    fun reviewRedactsNestedCredentialsAndRetainsOmissionNotices() {
        val rendered = RenderedRequest(
            "openai_responses",
            """{"input":[],"options":[{"x-api-key":"fake-secret","Authorization":"fake-token"}],"stream":true}""",
        )
        val history =
            listOf(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Reasoning("thinking"))))
        val review = rendered.draftReview(history, listOf("offline"), listOf("entry"))
        assertEquals("", review.endpoint)
        assertEquals(rendered.protocol, review.protocol)
        assertEquals(listOf("entry"), review.worldInfo)
        assertFalse(review.toString().contains("fake-"))
        assertTrue(review.body.contains(""""stream":true"""))
        assertTrue(review.notices.contains("offline"))
        assertTrue(review.notices.any { "2 个认证字段" in it })
        assertTrue(review.notices.any { "思考" in it })
    }
}
