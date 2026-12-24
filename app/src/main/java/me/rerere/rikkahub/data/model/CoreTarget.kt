package me.rerere.rikkahub.data.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlin.uuid.Uuid

private const val TARGET = "rikka_core_target"

/** A local shortcut, never a copy of the referenced message. */
@Serializable
data class CoreTarget(
    val conversationId: Uuid,
    val branchId: String?,
    val messageId: Uuid?,
    val label: String,
) {
    fun asPart() = UIMessagePart.Text(label, metadata = buildJsonObject {
        put(TARGET, buildJsonObject {
            put("conversation_id", conversationId.toString())
            branchId?.let { put("branch_id", it) }
            messageId?.let { put("message_id", it.toString()) }
        })
    })
}

/** Resolve only the actual chip on the newest user turn. Never infer IDs from chat text. */
internal fun Conversation.coreReadReference(messageId: String?): CoreTarget? {
    val user = messageNodes.asReversed().firstOrNull { it.currentMessage.role == MessageRole.USER }
        ?.currentMessage ?: return null
    if (user.contextState.excluded) return null
    return user.parts.mapIndexedNotNull { index, part ->
        if (index in user.contextState.excludedParts || part !is UIMessagePart.Text) return@mapIndexedNotNull null
        val ids = part.metadata?.get(TARGET) as? JsonObject ?: return@mapIndexedNotNull null
        fun field(key: String) = (ids[key] as? JsonPrimitive)?.contentOrNull
        val raw = field("conversation_id") ?: return@mapIndexedNotNull null
        val message = field("message_id")
        if (messageId != null && message != messageId) return@mapIndexedNotNull null
        runCatching {
            CoreTarget(Uuid.parse(raw), field("branch_id"), message?.let { Uuid.parse(it) }, part.text)
        }.getOrNull()
    }.singleOrNull()
}

// Expand only selected, included references in a core turn. Neither titles nor a text pasted into
// the composer are interpreted as identifiers. The exact payload is visible in request preview.
internal fun UIMessage.expandCoreTarget(): UIMessage {
    if (role != MessageRole.USER || parts.none { it.metadata?.containsKey(TARGET) == true }) return this
    return copy(parts = parts.map { part ->
        val ids = part.metadata?.get(TARGET)
        if (part is UIMessagePart.Text && ids != null) {
            part.copy(text = "Rikka 管理目标。需要原文时先调用 rikka_read，完整参数为 $ids\n", metadata = null)
        } else {
            part
        }
    })
}
