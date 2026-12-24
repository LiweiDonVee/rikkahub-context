package me.rerere.rikkahub.data.ai

import me.rerere.ai.context.inspectReasoningDelivery
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ParsedRequestBody
import me.rerere.ai.provider.RenderedRequest
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.transformers.InputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.TransformerContext

internal class DraftPreviewException(message: String) : IllegalStateException(message)

/** Match OcrTransformer's applicability without reading, refreshing or populating its cache. */
internal object DraftImageCheck : InputMessageTransformer {
    override suspend fun transform(ctx: TransformerContext, messages: List<UIMessage>): List<UIMessage> =
        checkImages(ctx.model, messages)

    fun checkImages(model: Model, messages: List<UIMessage>): List<UIMessage> {
        if (Modality.IMAGE !in model.inputModalities && messages.any { message ->
                message.parts.any {
                    it is UIMessagePart.Image &&
                        (it.url.startsWith("file:") || it.url.startsWith("data:image/"))
                }
            }
        ) {
            throw DraftPreviewException("当前模型需要 OCR 识别本地图片，请改用发前确认。离线预览未发起识别。")
        }
        return messages
    }
}

internal fun RenderedRequest.draftReview(
    messages: List<UIMessage>,
    notices: List<String>,
    worldInfo: List<String>,
): RequestReview {
    // Same sanitizer as sanitizeRequest, sharing the parse tree with the reasoning inspector.
    val parsed = ParsedRequestBody(body)
    val sanitized = parsed.sanitized()
    return RequestReview(
        protocol = protocol,
        endpoint = "",
        body = sanitized.body,
        notices = buildList {
            addAll(notices)
            if (sanitized.redactedPaths.isNotEmpty()) {
                add("已隐藏请求正文中的 ${sanitized.redactedPaths.size} 个认证字段。")
            }
            addAll(inspectReasoningDelivery(messages, protocol, parsed.root).notices)
        },
        worldInfo = worldInfo,
    )
}
