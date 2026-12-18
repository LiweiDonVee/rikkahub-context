package me.rerere.rikkahub.data.tavern

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.InflaterInputStream

internal object TavernPng {
    private val signature = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
    private val cardKeywords = setOf("chara", "ccv3")
    private val textTypes = setOf("tEXt", "zTXt", "iTXt")
    private const val MAX_TEXT_BYTES = (MAX_TAVERN_DOCUMENT_BYTES + 2) / 3 * 4 + 4096

    val blank: ByteArray
        get() = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNgYAAAAAMAASsJTYQAAAAASUVORK5CYII=",
        )

    fun isPng(bytes: ByteArray): Boolean = bytes.hasTavernPrefix(signature)

    fun text(bytes: ByteArray, keywords: List<String>): Sequence<Pair<String, String>> {
        val candidates = chunks(bytes).mapNotNull { chunk ->
            val keyword = chunk.keyword(bytes)?.takeIf(keywords::contains) ?: return@mapNotNull null
            keyword to chunk
        }
        return keywords.asSequence().flatMap { keyword ->
            candidates.asSequence().filter { it.first == keyword }.mapNotNull { (_, chunk) ->
                runCatching { chunk.textValue(bytes, keyword)?.let { keyword to it } }.getOrNull()
            }
        }
    }

    fun replaceCard(bytes: ByteArray, keyword: String, base64: String): ByteArray {
        val chunks = chunks(bytes)
        val output = ByteArrayOutputStream(bytes.size)
        output.write(signature)
        chunks.forEach { chunk ->
            if (chunk.type == "IEND") {
                writeTextChunk(output, keyword, base64)
            }
            if (chunk.keyword(bytes) !in cardKeywords) {
                output.write(bytes, chunk.start, chunk.end - chunk.start)
            }
        }
        require(output.size() <= MAX_TAVERN_FILE_BYTES) { "Tavern PNG exceeds the supported size." }
        return output.toByteArray()
    }

    private fun writeTextChunk(output: ByteArrayOutputStream, keyword: String, text: String) {
        val data = "$keyword\u0000$text".encodeToByteArray()
        val type = "tEXt".encodeToByteArray()
        val crc = CRC32().apply {
            update(type)
            update(data)
        }
        DataOutputStream(output).apply {
            writeInt(data.size)
            write(type)
            write(data)
            writeInt(crc.value.toInt())
        }
    }

    private fun chunks(bytes: ByteArray): List<Chunk> {
        require(bytes.size <= MAX_TAVERN_FILE_BYTES && isPng(bytes)) { "Expected a PNG image." }
        val chunks = mutableListOf<Chunk>()
        var offset = signature.size
        var hasImage = false
        while (offset <= bytes.size - 12) {
            val length = ByteBuffer.wrap(bytes, offset, 4).int
            require(length >= 0 && length <= bytes.size - offset - 12) { "Invalid PNG chunk length." }
            val type = String(bytes, offset + 4, 4, Charsets.US_ASCII)
            val end = offset + 12 + length
            val crc = CRC32().apply { update(bytes, offset + 4, length + 4) }.value.toInt()
            require(crc == ByteBuffer.wrap(bytes, end - 4, 4).int) { "Invalid PNG chunk checksum." }
            if (chunks.isEmpty()) require(type == "IHDR" && length == 13) { "Invalid PNG header." }
            require(chunks.size < 16_384) { "PNG contains too many chunks." }

            chunks.add(Chunk(type, offset, end))
            hasImage = hasImage || type == "IDAT"
            if (type == "IEND") {
                require(length == 0 && hasImage) { "Invalid PNG image data." }
                return chunks
            }
            offset = end
        }
        throw IllegalArgumentException("PNG image is incomplete.")
    }

    private data class Chunk(val type: String, val start: Int, val end: Int) {
        private val dataStart get() = start + 8
        private val dataEnd get() = end - 4

        fun keyword(bytes: ByteArray): String? {
            if (type !in textTypes) return null
            val endOfKeyword = bytes.zeroAt(dataStart, minOf(dataStart + 80, dataEnd)) ?: return null
            if (endOfKeyword == dataStart) return null
            return String(bytes, dataStart, endOfKeyword - dataStart, Charsets.ISO_8859_1)
        }

        fun textValue(bytes: ByteArray, keyword: String): String? {
            val valueStart = dataStart + keyword.length + 1
            return when (type) {
                "tEXt" -> {
                    require(dataEnd - valueStart <= MAX_TEXT_BYTES)
                    String(bytes, valueStart, dataEnd - valueStart, Charsets.ISO_8859_1)
                }

                "zTXt" -> {
                    if (valueStart >= dataEnd || bytes[valueStart] != 0.toByte()) return null
                    String(inflate(bytes, valueStart + 1), Charsets.ISO_8859_1)
                }

                "iTXt" -> {
                    if (valueStart + 2 > dataEnd || bytes[valueStart + 1] != 0.toByte()) return null
                    val languageEnd = bytes.zeroAt(valueStart + 2, dataEnd) ?: return null
                    val translatedEnd = bytes.zeroAt(languageEnd + 1, dataEnd) ?: return null
                    val textStart = translatedEnd + 1
                    when (bytes[valueStart].toInt()) {
                        0 -> {
                            require(dataEnd - textStart <= MAX_TEXT_BYTES)
                            bytes.decodeToString(textStart, dataEnd, throwOnInvalidSequence = true)
                        }

                        1 -> inflate(bytes, textStart).tavernUtf8()
                        else -> null
                    }
                }

                else -> null
            }
        }

        private fun inflate(bytes: ByteArray, start: Int): ByteArray =
            InflaterInputStream(ByteArrayInputStream(bytes, start, dataEnd - start)).use {
                it.readTavernBytes(MAX_TEXT_BYTES)
            }
    }

    private fun ByteArray.zeroAt(start: Int, end: Int): Int? =
        (start until end).firstOrNull { this[it] == 0.toByte() }
}
