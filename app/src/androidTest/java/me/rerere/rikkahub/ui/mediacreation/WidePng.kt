package me.rerere.rikkahub.ui.mediacreation

import android.util.Base64
import android.util.Base64OutputStream
import java.io.Closeable
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream

/** A real 24-bit RGB PNG. Neither side of the fixture needs a full image allocation. */
internal class WidePng(cache: File) : Closeable {
    val width = 9600
    val height = 5600
    private val file = File.createTempFile("wide-fixture-", ".png", cache)
    val hash: ByteArray
    val size get() = file.length()

    init {
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            DataOutputStream(DigestOutputStream(file.outputStream().buffered(), digest)).use { png ->
                png.writeLong(0x89504e470d0a1a0auL.toLong()) // 89 50 4e 47 0d 0a 1a 0a
                val header = java.nio.ByteBuffer.allocate(13).putInt(width).putInt(height).put(8).put(2).array()
                png.chunk("IHDR", header)
                val chunks = object : OutputStream() {
                    override fun write(b: Int) = error("Expected deflater blocks")
                    override fun write(b: ByteArray, off: Int, len: Int) = png.chunk("IDAT", b, off, len)
                }
                val deflater = Deflater(Deflater.NO_COMPRESSION)
                try {
                    val stream = DeflaterOutputStream(chunks, deflater, 65536)
                    // Four distinct vertical bars allow a screenshot check even in a textless dialog.
                    val bars = byteArrayOf(0, -1, 0, -1)
                    val row = ByteArray(width * 3 + 1) { x -> if (x == 0) 0 else bars[(x - 1) * 4 / (width * 3)] }
                    repeat(height) { stream.write(row) }
                    stream.finish()
                } finally {
                    deflater.end()
                }
                png.chunk("IEND", byteArrayOf())
            }
            hash = digest.digest()
        } catch (failure: Throwable) {
            file.delete()
            throw failure
        }
    }

    private fun DataOutputStream.chunk(tag: String, data: ByteArray, offset: Int = 0, count: Int = data.size) {
        val type = tag.toByteArray()
        writeInt(count)
        write(type)
        write(data, offset, count)
        writeInt(CRC32().apply { update(type); update(data, offset, count) }.value.toInt())
    }

    fun respond(out: OutputStream) {
        val start = "{\"data\":[{\"b64_json\":\"".toByteArray()
        val end = "\"}]}".toByteArray()
        val length = start.size + ((size + 2) / 3) * 4 + end.size
        out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: $length\r\nConnection: close\r\n\r\n".toByteArray())
        out.write(start)
        Base64OutputStream(out, Base64.NO_WRAP or Base64.NO_CLOSE).use { encoder ->
            file.inputStream().use { it.copyTo(encoder, 65536) }
        }
        out.write(end)
        out.flush()
    }

    fun verify(input: InputStream) {
        val digest = MessageDigest.getInstance("SHA-256")
        input.use {
            val buffer = ByteArray(65536)
            while (true) {
                val count = it.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        check(hash.contentEquals(digest.digest())) { "Original PNG SHA-256 mismatch" }
    }

    override fun close() {
        check(file.delete())
    }
}
