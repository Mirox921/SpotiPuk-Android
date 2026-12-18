package com.project.puk.player

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class Mp3TagsTest {
    @Test fun unicodeTagsReplacePreviousId3AndPreserveAudioBytes() {
        val dir=Files.createTempDirectory("pukdl-id3").toFile()
        try {
            val file=java.io.File(dir,"audio.mp3")
            val audio=byteArrayOf(0xff.toByte(),0xfb.toByte(),1,2,3,4)
            file.writeBytes(byteArrayOf(73,68,51,3,0,0,0,0,0,2,0,0)+audio)
            Mp3Tags.write(file,"Привіт","Виконавець","Альбом",null,4096)
            val bytes=file.readBytes()
            assertEquals("ID3",String(bytes,0,3,Charsets.US_ASCII))
            assertTrue(bytes.toList().windowed("Привіт".toByteArray(Charsets.UTF_16).size).any { it.toByteArray().contentEquals("Привіт".toByteArray(Charsets.UTF_16)) })
            assertArrayEquals(audio,bytes.takeLast(audio.size).toByteArray())
            assertEquals(1,Regex("ID3").findAll(String(bytes,Charsets.ISO_8859_1)).count())
        } finally {dir.deleteRecursively()}
    }
    @Test fun oversizeMetadataNeverReplacesOriginalAudio() {
        val dir=Files.createTempDirectory("pukdl-id3-limit").toFile()
        try {val file=java.io.File(dir,"audio.mp3");val original=byteArrayOf(0xff.toByte(),0xfb.toByte(),1,2);file.writeBytes(original)
            assertTrue(runCatching {Mp3Tags.write(file,"name","artist","album",null,4)}.isFailure)
            assertArrayEquals(original,file.readBytes());assertFalse(java.io.File(dir,"tagged.mp3").exists())
        }finally{dir.deleteRecursively()}
    }
}
