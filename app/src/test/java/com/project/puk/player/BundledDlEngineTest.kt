package com.project.puk.player

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

class BundledDlEngineTest {
    @Test fun corruptUpdatePreservesInstalledEngineAndCleansPartial() {
        val dir = Files.createTempDirectory("pukdl-engine").toFile()
        try {
            val installed = File(dir, "yt-dlp").apply { writeText("previous") }
            assertTrue(runCatching { BundledDlEngine.install(installed, { "corrupt".byteInputStream() }) }.isFailure)
            assertEquals("previous", installed.readText())
            assertFalse(File(dir, "yt-dlp.pinned.part").exists())
        } finally { dir.deleteRecursively() }
    }
    @Test fun packagedEngineMatchesPinAndReplacesOldSdkCopy() {
        val dir = Files.createTempDirectory("pukdl-engine-pin").toFile()
        try {
            val source = File("src/main/res/raw/spotipukdl_ytdlp")
            val hash = MessageDigest.getInstance("SHA-256").digest(source.readBytes()).joinToString("") { "%02x".format(it) }
            assertEquals(BundledDlEngine.SHA256, hash)
            val installed = File(dir, "yt-dlp").apply { writeText("old SDK engine") }
            BundledDlEngine.install(installed, { source.inputStream() })
            assertArrayEquals(source.readBytes(), installed.readBytes())
            BundledDlEngine.install(installed, { error("Must reuse verified copy") })
        } finally { dir.deleteRecursively() }
    }
}
