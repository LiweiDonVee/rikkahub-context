package me.rerere.rikkahub.data.tavern

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import me.rerere.rikkahub.data.model.Conversation

internal data class TavernAuthorNote(
    val prompt: String,
    val interval: Int,
    val position: Int,
    val depth: Int,
    val role: Int,
)

internal fun Conversation.tavernAuthorNote(): TavernAuthorNote {
    val metadata = tavernHeader?.obj("chat_metadata")
    return TavernAuthorNote(
        prompt = metadata?.str("note_prompt").orEmpty(),
        interval = metadata?.primitive("note_interval")?.intOrNull?.coerceAtLeast(0) ?: 1,
        position = metadata?.primitive("note_position")?.intOrNull?.takeIf { it in 0..2 } ?: 1,
        depth = metadata?.primitive("note_depth")?.intOrNull?.coerceAtLeast(0) ?: 4,
        role = metadata?.primitive("note_role")?.intOrNull?.takeIf { it in 0..2 } ?: 0,
    )
}

internal fun Conversation.withTavernAuthorNote(note: TavernAuthorNote): Conversation {
    require(note.interval >= 0 && note.depth >= 0 && note.position in 0..2 && note.role in 0..2) {
        "Invalid author note settings."
    }
    val header = tavernHeader ?: newTavernChatHeader()
    val metadata = JsonObject(header.obj("chat_metadata").orEmpty() + mapOf(
        "note_prompt" to JsonPrimitive(note.prompt),
        "note_interval" to JsonPrimitive(note.interval),
        "note_position" to JsonPrimitive(note.position),
        "note_depth" to JsonPrimitive(note.depth),
        "note_role" to JsonPrimitive(note.role),
    ))
    return copy(tavernHeader = JsonObject(header + ("chat_metadata" to metadata)))
}
