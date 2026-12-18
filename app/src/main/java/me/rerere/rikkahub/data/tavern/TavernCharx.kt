package me.rerere.rikkahub.data.tavern

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkahub.data.model.TavernProfile
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

internal object TavernCharx {
    private val zipSignature = byteArrayOf(0x50, 0x4b, 0x03, 0x04)
    private val zipEndSignature = byteArrayOf(0x50, 0x4b, 0x05, 0x06)
    private const val CARD_ENTRY = "card.json"
    private const val EMBEDDED_URI = "embeded://"
    private const val MAX_EXPANDED_BYTES = 128 * 1024 * 1024
    private const val MAX_ENTRIES = 2048
    private const val MAX_PORTRAIT_BYTES = 32 * 1024 * 1024

    fun isZip(bytes: ByteArray): Boolean = bytes.hasTavernPrefix(zipSignature)

    fun importCard(bytes: ByteArray): TavernCardImport {
        val archive = inspect(bytes)
        val icon = TavernProfileCodec.mainIcon(TavernProfileCodec.cardData(archive.profile))
        val uri = icon?.get("uri").tavernString()
        val embeddedPath = embeddedPath(uri)?.takeIf(archive.paths::contains)
        val image = embeddedPath?.let { readImage(bytes, it) } ?: TavernProfileCodec.inlineRaster(uri)
        return TavernCardImport(archive.profile, image, image?.let(::rasterMimeType), bytes)
    }

    fun exportCard(
        profile: TavernProfile,
        originalCharx: ByteArray?,
        cardImage: ByteArray?,
    ): ByteArray {
        val archive = originalCharx?.let(::inspect)
        if (archive?.profile?.card == profile.card) return checkNotNull(originalCharx)

        var card = toV3(profile)
        val portrait = if (archive == null) defaultPortrait(card, cardImage) else null
        if (portrait != null) card = portrait.profile

        val available = archive?.paths.orEmpty() + listOfNotNull(portrait?.path)
        val assets = (TavernProfileCodec.cardData(card)["assets"] as? JsonArray).orEmpty()
        require(assets.filterIsInstance<JsonObject>().all { asset ->
            val path = embeddedPath(asset["uri"].tavernString())
            path == null || path in available
        }) { "The original CHARX is needed to include the referenced files." }

        val output = ByteArrayOutputStream()
        val cardBytes = card.card.tavernJsonBytes()
        ZipOutputStream(output).use { zip ->
            zip.writeFile(CARD_ENTRY, cardBytes)
            if (portrait != null) zip.writeFile(portrait.path, portrait.bytes)
            if (originalCharx != null) {
                var assetsBytes = 0
                visit(originalCharx) { entry, input, limit ->
                    if (entry.name == CARD_ENTRY) {
                        input.copyTavernBytes(null, limit)
                    } else {
                        zip.putNextEntry(ZipEntry(entry.name).apply { time = entry.time })
                        val remaining = MAX_EXPANDED_BYTES - cardBytes.size - assetsBytes
                        val count = input.copyTavernBytes(zip, minOf(limit, remaining))
                        assetsBytes += count
                        zip.closeEntry()
                        count
                    }
                }
            }
        }
        require(output.size() <= MAX_TAVERN_FILE_BYTES) { "CHARX exceeds the supported size." }
        return output.toByteArray()
    }

    private fun toV3(profile: TavernProfile): TavernProfile {
        if (profile.card["spec"].tavernString() == CARD_V3) return profile

        val original = TavernProfileCodec.cardData(profile)
        val defaults = TavernProfileCodec.newCard(checkNotNull(original["name"].tavernString()))
        val data = JsonObject(TavernProfileCodec.cardData(defaults) + original)
        return profile.copy(
            card = JsonObject(
                profile.card + mapOf(
                    "spec" to JsonPrimitive(CARD_V3),
                    "spec_version" to JsonPrimitive("3.0"),
                    "data" to data,
                ),
            ),
        )
    }

    private fun defaultPortrait(profile: TavernProfile, image: ByteArray?): Portrait? {
        if (image == null) return null
        require(image.size <= MAX_PORTRAIT_BYTES) { "The character image is too large for CHARX." }
        val mime = rasterMimeType(image) ?: throw IllegalArgumentException("Unsupported character image.")
        val ext = mime.substringAfter('/')
        val data = TavernProfileCodec.cardData(profile)
        val assets = (data["assets"] as? JsonArray).orEmpty()
        val icon = TavernProfileCodec.mainIcon(data)
        if (icon != null && icon["uri"].tavernString() != "ccdefault:") return null

        val path = "assets/icon/images/main.$ext"
        val asset = JsonObject(
            icon.orEmpty() + mapOf(
                "type" to JsonPrimitive("icon"),
                "name" to (icon?.get("name") ?: JsonPrimitive("main")),
                "uri" to JsonPrimitive(EMBEDDED_URI + path),
                "ext" to JsonPrimitive(ext),
            ),
        )
        val updated = if (icon == null) assets + asset else assets.map { if (it === icon) asset else it }
        val card = TavernProfileCodec.updateCard(profile, mapOf("assets" to JsonArray(updated)))
        return Portrait(card, path, image)
    }

    private data class Portrait(val profile: TavernProfile, val path: String, val bytes: ByteArray)
    private data class Archive(val profile: TavernProfile, val paths: Set<String>)

    private fun inspect(bytes: ByteArray): Archive {
        var card: TavernProfile? = null
        val paths = linkedSetOf<String>()
        visit(bytes) { entry, input, limit ->
            if (!entry.isDirectory) paths.add(entry.name)
            if (entry.name == CARD_ENTRY) {
                val payload = input.readTavernBytes(minOf(limit, MAX_TAVERN_DOCUMENT_BYTES))
                card = TavernProfileCodec.parseCard(payload.tavernUtf8())
                payload.size
            } else {
                input.copyTavernBytes(null, limit)
            }
        }
        val profile = requireNotNull(card) { "CHARX is missing root card.json." }
        require(profile.card["spec"].tavernString() == CARD_V3) { "CHARX requires a V3 character card." }
        return Archive(profile, paths)
    }

    private fun visit(
        bytes: ByteArray,
        onEntry: (ZipEntry, ZipInputStream, Int) -> Int,
    ) {
        require(bytes.size <= MAX_TAVERN_FILE_BYTES && isZip(bytes) && hasArchiveEnd(bytes)) {
            "Invalid CHARX archive."
        }
        val paths = mutableSetOf<String>()
        var expandedBytes = 0
        ZipInputStream(ByteArrayInputStream(bytes)).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                val name = entry.name.removeSuffix("/")
                require(validPath(name) && paths.add(name) && paths.size <= MAX_ENTRIES) {
                    "CHARX contains an invalid or duplicate archive path."
                }
                expandedBytes += onEntry(entry, input, MAX_EXPANDED_BYTES - expandedBytes)
                input.closeEntry()
            }
        }
    }

    private fun hasArchiveEnd(bytes: ByteArray): Boolean {
        // The ZIP end record has a fixed 22-byte header and up to 65535 bytes of comment.
        val last = bytes.size - 22
        return (last downTo maxOf(0, last - 65535)).any { index ->
            bytes.hasTavernPrefix(zipEndSignature, index) &&
                (bytes[index + 20].toInt() and 255) +
                (bytes[index + 21].toInt() and 255) * 256 == last - index
        }
    }

    private fun embeddedPath(uri: String?): String? =
        uri?.takeIf { it.startsWith(EMBEDDED_URI) }?.removePrefix(EMBEDDED_URI)

    private fun validPath(name: String): Boolean =
        name.length in 1..4096 && name.none { it == '\\' || it == ':' || it == '\u0000' } &&
            name.split('/').none { it.isEmpty() || it == "." || it == ".." }

    private fun readImage(bytes: ByteArray, path: String): ByteArray? {
        ZipInputStream(ByteArrayInputStream(bytes)).use { input ->
            var entry = input.nextEntry
            while (entry != null) {
                if (entry.name == path) {
                    return runCatching { input.readTavernBytes(MAX_PORTRAIT_BYTES) }.getOrNull()
                        ?.takeIf { rasterMimeType(it) != null }
                }
                input.closeEntry()
                entry = input.nextEntry
            }
        }
        return null
    }
    private fun ZipOutputStream.writeFile(name: String, data: ByteArray) {
        putNextEntry(ZipEntry(name))
        write(data)
        closeEntry()
    }
}
