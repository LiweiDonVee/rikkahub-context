package me.rerere.rikkahub.data.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** Original Tavern documents, with the selections used by this Rikka assistant. */
@Serializable
data class TavernProfile(
    val card: JsonObject,
    val persona: JsonObject? = null,
    val preset: JsonObject? = null,
    val worldBooks: List<JsonObject> = emptyList(),
    val cardImageUri: String? = null,
    val charxSourceUri: String? = null,
)

internal fun Assistant.mediaLocations(): Set<String> = setOfNotNull(
    (avatar as? Avatar.Image)?.url,
    background,
    tavernProfile?.cardImageUri,
    tavernProfile?.charxSourceUri,
)
