package com.project.puk.player

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AudioIntegrityTest {
    @Test fun sameLengthCorruptionInvalidatesPreviouslyVerifiedFile() {
        val root=Files.createTempDirectory("audio-integrity").toFile()
        try {
            val file=File(root,"audio.mp3").apply {writeText("audio-original")}
            val expected=AudioIntegrity.sha256(file)
            assertTrue(AudioIntegrity.valid(file,expected))
            val stamp=file.lastModified()
            file.writeText("audio-damaged!");file.setLastModified(stamp+2000)
            assertEquals(14,file.length().toInt())
            assertFalse(AudioIntegrity.valid(file,expected))
            file.writeText("audio-original");file.setLastModified(stamp+4000)
            assertTrue(AudioIntegrity.valid(file,expected))
        } finally {root.deleteRecursively()}
    }
    @Test fun missingFilesAndInvalidDigestsAreRejected() {
        val root=Files.createTempDirectory("audio-missing").toFile()
        try {assertFalse(AudioIntegrity.valid(File(root,"missing"),"0".repeat(64)));assertFalse(AudioIntegrity.valid(root,"not-a-hash"))}
        finally {root.deleteRecursively()}
    }
}
