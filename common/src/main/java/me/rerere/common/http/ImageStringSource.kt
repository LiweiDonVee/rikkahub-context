package me.rerere.common.http

import com.squareup.moshi.JsonReader
import okio.Buffer
import okio.BufferedSource
import okio.ByteString.Companion.encodeUtf8
import okio.Source
import okio.buffer
import java.io.File
import java.io.IOException
import java.io.OutputStream
import kotlin.io.encoding.Base64

/**
 * JsonReader.nextString() holds the entire (occasionally tens of MB) string in memory.
 * nextSource() exposes the *quoted* wire bytes. Only unescape the bytes the decoder needs.
 */
internal fun JsonReader.stringSource(): BufferedSource = JsonStringSource(nextSource()).buffer()

private class JsonStringSource(private val wire: BufferedSource) : Source {
    private var finished = false

    init {
        if (wire.readByte() != QUOTE) throw IOException("Expected a JSON string")
    }

    override fun timeout() = wire.timeout()
    override fun close() = wire.close()

    override fun read(sink: Buffer, byteCount: Long): Long {
        if (byteCount == 0L) return 0L
        if (finished) return -1L
        wire.require(1L)
        val special = wire.buffer.indexOfElement(SPECIAL)
        if (special != 0L) {
            val count = if (special < 0) wire.buffer.size else special
            return wire.read(sink, minOf(count, byteCount))
        }
        if (wire.readByte() == QUOTE) {
            finished = true
            return -1L
        }
        val escaped = when (val c = wire.readByte().toInt().toChar()) {
            '\\', '/', '"' -> c.code
            'b' -> 8
            'f' -> 12
            'n' -> 10
            'r' -> 13
            't' -> 9
            'u' -> wire.readUtf8(4).toIntOrNull(16) ?: throw IOException("Invalid Unicode escape")
            else -> throw IOException("Invalid JSON escape")
        }
        val before = sink.size
        sink.writeUtf8CodePoint(escaped)
        return sink.size - before
    }

    companion object {
        private val QUOTE = '"'.code.toByte()
        private val SPECIAL = "\"\\".encodeUtf8()
    }
}

/** Input is one base64 payload, optionally followed by the closing parenthesis of a Markdown image. */
internal fun BufferedSource.decodeImage(file: File, markdown: Boolean): Boolean {
    var done = false
    try {
        file.outputStream().buffered().use { output ->
            decodeChunks(output, markdown)
        }
        done = file.length() > 0L
        return done
    } catch (_: IllegalArgumentException) {
        // Some relays send an invalid or empty inline value alongside a usable URL.
        return false
    } finally {
        if (!done) file.delete()
    }
}

private fun BufferedSource.decodeChunks(output: OutputStream, markdown: Boolean) {
    val input = ByteArray(32 * 1024)
    val decoded = ByteArray(input.size * 3 / 4)
    var pending = 0
    var padded = false
    val decoder = Base64.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)
    while (request(1)) {
        val available = minOf(buffer.size, (input.size - pending).toLong())
        val close = if (markdown) buffer.indexOf(')'.code.toByte(), 0L, available) else -1L
        if (close == 0L) break
        val end = pending + read(input, pending, (if (close > 0) close else available).toInt())
        var count = pending
        for (i in pending until end) {
            val char = input[i].toInt()
            if (char == 32 || char in 9..13) continue
            require(!padded)
            input[count++] = when (char) {
                '-'.code -> '+'.code.toByte()
                '_'.code -> '/'.code.toByte()
                else -> input[i]
            }
        }
        val aligned = count - count % 4
        if (aligned > 0) {
            val written = decoder.decodeIntoByteArray(input, decoded, endIndex = aligned)
            output.write(decoded, 0, written)
            padded = input[aligned - 1] == '='.code.toByte()
            require(!padded || aligned == count)
        }
        pending = count - aligned
        if (pending > 0) input.copyInto(input, 0, aligned, count)
    }
    if (pending > 0) output.write(decoded, 0, decoder.decodeIntoByteArray(input, decoded, endIndex = pending))
}
