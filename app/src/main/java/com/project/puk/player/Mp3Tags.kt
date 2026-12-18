package com.project.puk.player

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.DataOutputStream

/** Write bounded ID3v2.3 tags without passing Spotify strings through command-line parsers. */
internal object Mp3Tags {
    fun write(file: File, title: String, artist: String, album: String, cover: ByteArray?, maxBytes: Long) {
        val frames = ByteArrayOutputStream()
        fun frame(id: String, bytes: ByteArray) {
            require(bytes.size <= 2 * 1024 * 1024 + 1024)
            DataOutputStream(frames).apply { writeBytes(id); writeInt(bytes.size); writeShort(0); write(bytes) }
        }
        fun text(id: String, value: String) { require(value.length <= 8192); frame(id, byteArrayOf(1) + value.toByteArray(Charsets.UTF_16)) }
        text("TIT2", title); text("TPE1", artist); text("TALB", album)
        if (cover != null && cover.size <= 2 * 1024 * 1024) {
            val mime = if (cover.take(3) == listOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte())) "image/jpeg" else "image/png"
            frame("APIC", byteArrayOf(0) + mime.toByteArray(Charsets.US_ASCII) + byteArrayOf(0, 3, 0) + cover)
        }
        val tags = frames.toByteArray()
        require(tags.size < 1 shl 28)
        val temp = File(file.parentFile, "tagged.mp3")
        try {
            file.inputStream().buffered().use { input ->
                input.mark(10)
                val header = ByteArray(10)
                val n = input.read(header)
                if (n == 10 && String(header, 0, 3, Charsets.US_ASCII) == "ID3") {
                    require((6..9).all { header[it].toInt() and 0x80 == 0 })
                    val size = (6..9).fold(0) { a, i -> (a shl 7) or (header[i].toInt() and 0x7f) }
                    val skip = size.toLong() + if (header[3].toInt() == 4 && header[5].toInt() and 0x10 != 0) 10 else 0
                    require(skip <= 4 * 1024 * 1024 && skip <= file.length() - 10)
                    var left = skip
                    while (left > 0) { val read = input.skip(left); require(read > 0); left -= read }
                } else input.reset()
                temp.outputStream().use { output ->
                    output.write(byteArrayOf(73, 68, 51, 3, 0, 0))
                    output.write(byteArrayOf(((tags.size shr 21) and 127).toByte(), ((tags.size shr 14) and 127).toByte(), ((tags.size shr 7) and 127).toByte(), (tags.size and 127).toByte()))
                    output.write(tags)
                    input.copyTo(output)
                    output.fd.sync()
                }
            }
            require(temp.length() in 1..maxBytes)
            check(temp.renameTo(file))
        } finally { temp.delete() }
    }
}
