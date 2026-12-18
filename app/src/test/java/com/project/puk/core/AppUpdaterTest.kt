package com.project.puk.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdaterTest {

    @Test
    fun `parse reads version url and changelog`() {
        val json = """
            {"packageName":"com.project.puk","versionName":"2.0.0-alpha2","versionCode":13,
             "url":"https://spotipuk.stream/downloads/x.apk","sha256":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
             "notes":"meta ignored","changelog":["Улучшение A","Исправление B"]}
        """.trimIndent()
        val info = AppUpdater.parse(json)!!
        assertEquals(13, info.versionCode)
        assertEquals("2.0.0-alpha2", info.versionName)
        assertEquals("https://spotipuk.stream/downloads/x.apk", info.url)
        assertEquals("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", info.sha256)
        assertEquals(listOf("Улучшение A", "Исправление B"), info.notes)
    }

    @Test
    fun `parse survives malformed json and missing fields`() {
        assertNull(AppUpdater.parse("not json at all"))
        assertNull(AppUpdater.parse("""{"versionName":"x"}""")) // no versionCode
        assertNull(AppUpdater.parse("""{"versionCode":13}""")) // no url
        // Unverified manifests are rejected.
        assertNull(AppUpdater.parse("""{"packageName":"com.project.puk","versionCode":2,"url":"https://spotipuk.stream/downloads/x.apk"}"""))
        assertNull(AppUpdater.parse("""{"packageName":"other.app","versionCode":2,"url":"https://spotipuk.stream/downloads/x.apk","sha256":"${"a".repeat(64)}"}"""))

    }

    @Test
    fun `isNewer compares versionCode`() {
        val info = AppUpdater.parse("""{"packageName":"com.project.puk","versionCode":13,"url":"https://spotipuk.stream/downloads/x.apk","sha256":"${"a".repeat(64)}"}""")!!
        assertTrue(AppUpdater.isNewer(info, 12))
        assertFalse(AppUpdater.isNewer(info, 13))
        assertFalse(AppUpdater.isNewer(info, 14))
        assertFalse(AppUpdater.isNewer(null, 1))
    }

    @Test
    fun `uses the matching APK checksum and prefers ARM64`() {
        val arm64 = AppUpdater.parse(splitManifest, listOf("armeabi-v7a", "arm64-v8a"))!!
        assertEquals("https://spotipuk.stream/downloads/latest.apk", arm64.url)
        assertEquals("b".repeat(64), arm64.sha256)

        val arm32 = AppUpdater.parse(splitManifest, listOf("armeabi-v7a", "armeabi"))!!
        assertEquals("https://spotipuk.stream/downloads/arm32.apk", arm32.url)
        assertEquals("c".repeat(64), arm32.sha256)
    }

    @Test
    fun `split manifests reject unsupported devices and invalid selected artifacts`() {
        assertNull(AppUpdater.parse(splitManifest, listOf("x86_64")))
        assertNull(AppUpdater.parse(splitManifest.replace("armeabi-v7a", "other"), listOf("armeabi-v7a")))
        assertNull(AppUpdater.parse(splitManifest.replace("c".repeat(64), "invalid"), listOf("armeabi-v7a")))
        assertNull(AppUpdater.parse(splitManifest.replace("/downloads/arm32.apk", "/downloads/../arm32.apk"), listOf("armeabi-v7a")))
    }

    private val splitManifest = """
        {"packageName":"com.project.puk","versionName":"2.0.0-beta4","versionCode":19,
         "url":"https://spotipuk.stream/downloads/universal.apk","sha256":"${"a".repeat(64)}",
         "apks":{
           "arm64-v8a":{"url":"https://spotipuk.stream/downloads/latest.apk","sha256":"${"b".repeat(64)}"},
           "armeabi-v7a":{"url":"https://spotipuk.stream/downloads/arm32.apk","sha256":"${"c".repeat(64)}"}
         }}
    """.trimIndent()
}
