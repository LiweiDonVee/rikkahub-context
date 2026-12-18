package me.rerere.common.http

import com.squareup.moshi.JsonReader
import com.squareup.moshi.JsonReader.Token
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ByteString.Companion.encodeUtf8
import okio.HashingSink
import okio.blackholeSink
import okio.buffer
import okio.sink
import okio.source
import java.io.File

/** Files are created locally. A provider may supply an HTTP(S) URL, never a local path. */
data class GeneratedImage(
    val file: File? = null,
    val url: String? = null,
    val mimeType: String? = null,
    val resolution: String? = null,
)

data class GeneratedImages(
    val images: List<GeneratedImage>,
    val finishReason: String? = null,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val created: Long? = null,
    val totalTokens: Long? = null,
    val model: String? = null,
)

/**
 * Read the actual media response once. Only the media creation path requests a directory.
 * The caller owns the directory until outputs have been moved into the record, including
 * when a request is interrupted or a provider marks a part as a draft after its payload.
 */
fun ResponseBody.readGeneratedImages(directory: File): GeneratedImages = use {
    directory.mkdirs()
    val source = source()
    val type = contentType()
    // A gateway may label JSON as an image or serve a binary without a Content-Type.
    // Sniff without consuming the first bytes of a raw file (including an SVG's BOM).
    val prefix = source.peek().use { peek ->
        if (peek.rangeEquals(0, UTF8_BOM)) peek.skip(UTF8_BOM.size.toLong())
        peek.skipSpaces()
        peek.prefix()
    }
    val first = prefix.firstOrNull() ?: return@use GeneratedImages(emptyList())
    val json = first in "{[\""
    val encoded = prefix.startsWith("data:", true) || prefix.startsWith("http://", true) ||
        prefix.startsWith("https://", true) || BASE64_SIGNATURES.any { prefix.startsWith(it) }
    if (!json && !encoded && (type?.type == "image" || type?.subtype == "octet-stream" || first.code >= 128 ||
            prefix.startsWith("GIF8") || prefix.startsWith("RIFF") || prefix.startsWith("BM"))
    ) {
        val image = File.createTempFile("image-", ".part", directory)
        image.sink().buffer().use { it.writeAll(source) }
        return@use GeneratedImages(listOf(GeneratedImage(file = image, mimeType = type?.toString())))
    }
    val parser = ImageEnvelope(directory)
    if (source.rangeEquals(0, UTF8_BOM)) source.skip(UTF8_BOM.size.toLong())
    val images = if (json) {
        JsonReader.of(source).use { reader -> parser.read(reader, "root") }
    } else {
        parser.readString(source, "text")
    }
    GeneratedImages(
        images,
        parser.finishReason,
        parser.errorCode,
        parser.errorMessage,
        parser.created,
        parser.totalTokens,
        parser.model,
    )
}

private class ImageEnvelope(private val directory: File) {
    var finishReason: String? = null
    var errorCode: String? = null
    var errorMessage: String? = null
    var created: Long? = null
    var totalTokens: Long? = null
    var model: String? = null

    fun read(reader: JsonReader, field: String): List<GeneratedImage> = when (reader.peek()) {
        Token.BEGIN_ARRAY -> buildList {
            reader.beginArray()
            while (reader.hasNext()) addAll(read(reader, field))
            reader.endArray()
        }
        Token.BEGIN_OBJECT -> readObject(reader, field)
        Token.STRING -> reader.stringSource().use { readString(it, field) }
        else -> {
            reader.skipValue()
            emptyList()
        }
    }

    private fun readObject(reader: JsonReader, field: String): List<GeneratedImage> {
        val children = mutableListOf<GeneratedImage>()
        var attachments = emptyList<GeneratedImage>()
        var inline: GeneratedImage? = null
        var remote: GeneratedImage? = null
        var mime: String? = null
        var size: String? = null
        var skip = false
        var rootMessage: String? = null
        reader.beginObject()
        while (reader.hasNext()) {
            val name = reader.nextName()
            when (name) {
                "thought", "partial", "is_partial" -> if (reader.peek() == Token.BOOLEAN) {
                    if (reader.nextBoolean()) skip = true
                } else {
                    reader.skipValue()
                }
                "type" -> if (reader.shortText() in NON_FINAL_TYPES) skip = true
                "finishReason", "finish_reason" -> finishReason = reader.shortText()
                "mimeType", "mime_type", "media_type", "output_format" -> mime = reader.shortText()
                "size" -> size = reader.shortText()
                "created" -> created = reader.shortText()?.toLongOrNull()
                "model" -> model = reader.shortText()
                "usage", "usageMetadata" -> readMetadata(reader)
                "error" -> if (reader.peek() ==
                    Token.STRING) {
                    errorMessage = reader.shortText()
                } else {
                    readMetadata(reader)
                }
                "code" -> if (field == "root") errorCode = reader.shortText() else reader.skipValue()
                "message" -> if (field == "root" && reader.peek() == Token.STRING) {
                    reader.stringSource().use { source ->
                        if (source.request(4097)) {
                            children += readString(source, name)
                        } else {
                            rootMessage = source.readUtf8()
                        }
                    }
                } else {
                    children += read(reader, name)
                }
                "images" -> {
                    val values = read(reader, name)
                    if (field == "message") attachments = values else children += values
                }
                "choices", "candidates", "content", "parts", "output",
                "predictions", "results", "artifacts", "text" -> children += read(reader, name)
                "data", "result", "image", "image_url", "imageUrl", "inlineData", "inline_data",
                "url", "b64_json", "base64", "image_base64", "base64_data", "bytesBase64Encoded" -> {
                    if (reader.peek() == Token.BEGIN_ARRAY) {
                        children += read(reader, name)
                    } else {
                        val values = read(reader, name)
                        if (values.size > 1) {
                            children += values
                        } else {
                            values.firstOrNull()?.let { value ->
                                if (value.file != null) inline = value else remote = value
                            }
                        }
                    }
                }
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        if (skip) return emptyList()
        rootMessage?.let { message ->
            if (errorCode != null && errorMessage == null) {
                errorMessage = message
            } else {
                children += readString(Buffer().writeUtf8(message), "message")
            }
        }
        // A result may carry a URL and an inline copy. They describe a single image.
        (inline ?: remote)?.let { image ->
            children += image.copy(
                url = image.url ?: remote?.url,
                mimeType = image.mimeType ?: mime,
                resolution = size ?: image.resolution,
            )
        }
        if (attachments.isNotEmpty()) {
            if (children.isEmpty()) return attachments
            // Some chat gateways mirror the very same outputs in message.images and
            // message.content. Deduplicate only that message, not separate batch items.
            return (attachments + children).distinctBy { it.file?.digest() ?: it.url }
        }
        return if (field == "root" && (mime != null || size != null)) {
            children.map { it.copy(mimeType = it.mimeType ?: mime, resolution = it.resolution ?: size) }
        } else {
            children
        }
    }

    private fun readMetadata(reader: JsonReader) {
        if (reader.peek() != Token.BEGIN_OBJECT) return reader.skipValue()
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "code", "status" -> errorCode = reader.shortText()
                "message" -> errorMessage = reader.shortText()
                "total_tokens", "totalTokenCount" -> totalTokens = reader.shortText()?.toLongOrNull()
                else -> reader.skipValue()
            }
        }
        reader.endObject()
    }

    fun readString(source: BufferedSource, field: String): List<GeneratedImage> = buildList {
        source.skipSpaces()
        val text = field == "text" || field == "content" || field == "message"
        val peek = source.prefix()
        if (peek.startsWith("data:", true) || peek.startsWith("https://", true) || peek.startsWith("http://", true)) {
            readPayload(source, markdown = false)?.let { add(it) }
        } else if (BASE64_SIGNATURES.any { peek.startsWith(it) }) {
            decode(source, markdown = false, mime = null)?.let { add(it) }
        } else if (text) {
            // Chat relays frequently put the only final image in Markdown, alongside explanatory text.
            while (source.skipTo("![")) {
                if (!source.skipTo("](")) break
                source.skipSpaces()
                readPayload(source, markdown = true)?.let { add(it) }
            }
        } else if (field != "url" && !source.exhausted()) {
            decode(source, markdown = false, mime = null)?.let { add(it) }
        }
    }

    private fun readPayload(source: BufferedSource, markdown: Boolean): GeneratedImage? {
        val prefix = source.prefix()
        if (prefix.startsWith("data:", true)) {
            val split = source.indexOf(','.code.toByte(), 0, 1024)
            if (split < 0L) return null
            val header = source.readUtf8(split).lowercase()
            source.skip(1)
            if (!header.endsWith(";base64")) return null
            val mime = header.removePrefix("data:").substringBefore(';')
            if (mime.isNotEmpty() && !mime.startsWith("image/") && mime != "application/octet-stream") return null
            return decode(source, markdown, mime)
        }
        if (!prefix.startsWith("https://", true) && !prefix.startsWith("http://", true)) return null
        val end = if (markdown) source.indexOf(')'.code.toByte()) else -1
        val url = (if (end >= 0L) source.readUtf8(end) else source.readUtf8()).trim()
        if (url.any(Char::isWhitespace) || url.toHttpUrlOrNull() == null) return null
        return GeneratedImage(url = url)
    }

    private fun decode(source: BufferedSource, markdown: Boolean, mime: String?): GeneratedImage? {
        val file = File.createTempFile("image-", ".part", directory)
        if (!source.decodeImage(file, markdown)) return null
        return GeneratedImage(file = file, mimeType = mime)
    }
}

private fun File.digest(): String {
    val sink = HashingSink.sha256(blackholeSink())
    source().buffer().use { it.readAll(sink) }
    return sink.hash.hex()
}

private val BASE64_SIGNATURES = listOf("iVBORw0K", "/9j/", "R0lGOD", "UklGR")
private val NON_FINAL_TYPES =
    setOf("reasoning", "thinking", "input_image", "partial_image", "image_generation.partial_image")
private val UTF8_BOM = okio.ByteString.of(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte())

private fun BufferedSource.prefix(): String {
    request(8)
    return buffer.snapshot(minOf(8L, buffer.size).toInt()).utf8()
}

private fun BufferedSource.skipSpaces() {
    while (request(1) && (buffer[0].toInt() == 32 || buffer[0].toInt() in 9..13)) skip(1)
}

/** Consume arbitrary prose without buffering the rest of the answer in search of a marker. */
private fun BufferedSource.skipTo(marker: String): Boolean {
    val bytes = marker.encodeUtf8()
    while (request(bytes.size.toLong())) {
        val at = buffer.indexOf(bytes)
        if (at >= 0) {
            skip(at + bytes.size)
            return true
        }
        skip(buffer.size - bytes.size + 1)
    }
    return false
}

// Keep small diagnostic/usage fields without materializing unexpectedly large metadata.
private fun JsonReader.shortText(): String? = when (peek()) {
    Token.STRING -> stringSource().use { if (it.request(4097)) null else it.readUtf8() }
    Token.NUMBER -> nextString()
    else -> {
        skipValue()
        null
    }
}
