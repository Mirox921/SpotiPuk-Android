package com.project.puk.player

import org.junit.Assert.*
import org.junit.Test

class SpotiDlCacheTest {
    @Test fun onlySpotifyTrackIdsCanAddressPrivateFiles() {
        assertEquals("171rxWDjFvjPeFjSHF4WS5", SpotiDlCache.trackId("spotify:track:171rxWDjFvjPeFjSHF4WS5"))
        for (uri in listOf("spotify:track:../../metadata.json", "spotify:album:171rxWDjFvjPeFjSHF4WS5", "spotify:track:short", "spotify:track:171rxWDjFvjPeFjSHF4WS5/path")) assertNull(SpotiDlCache.trackId(uri))
    }
    @Test fun endpointCannotContainCredentialsOrInjectedPath() {
        assertEquals("spotipuk.stream", SpotiDlCache.validEndpoint(SpotiPukDlAccess.ENDPOINT).host)
        assertEquals("/v1/dl/v1/permits", SpotiDlCache.apiUrl(SpotiDlCache.validEndpoint(SpotiPukDlAccess.ENDPOINT), "/v1/permits").encodedPath)
        assertTrue(runCatching { SpotiDlCache.apiUrl(SpotiDlCache.validEndpoint(SpotiPukDlAccess.ENDPOINT), "https://evil.example/file") }.isFailure)
        assertTrue(runCatching { SpotiDlCache.apiUrl(SpotiDlCache.validEndpoint(SpotiPukDlAccess.ENDPOINT), "/../admin/session") }.isFailure)
        for (url in listOf("https://cache.example", "http://cache.example", "https://user:secret@cache.example", "https://cache.example/v1", "https://cache.example?key=secret", "https://cache.example#fragment")) {
            assertTrue(url, runCatching { SpotiDlCache.validEndpoint(url) }.isFailure)
        }
    }

    @Test fun incompleteAndTruncatedDownloadsAreNeverListedAsSaved() {
        val root = java.nio.file.Files.createTempDirectory("spotidl-test").toFile()
        try {
            val id = "171rxWDjFvjPeFjSHF4WS5"
            val dir = java.io.File(root, id).apply { mkdirs() }
            val metadata = org.json.JSONObject().put("id", id).put("title", "Track")
                .put("artist", "Artist").put("album", "Album").put("durationMs", 190538).put("audioBytes", 4)
            java.io.File(dir, "audio.mp3").writeBytes(byteArrayOf(1, 2, 3, 4))
            assertNull(SpotiDlCache.read(dir))
            java.io.File(dir, "metadata.json").writeText(metadata.toString())
            assertEquals("Track", SpotiDlCache.read(dir)?.item?.title)
            assertEquals("Album", SpotiDlCache.read(dir)?.album)
            java.io.File(dir, "audio.mp3").writeBytes(byteArrayOf(1, 2))
            assertNull(SpotiDlCache.read(dir))
            java.io.File(dir, "audio.mp3").writeBytes(byteArrayOf(1, 2, 3, 4))
            java.io.File(dir, "metadata.json").writeText(metadata.put("id", "../../outside").toString())
            assertNull(SpotiDlCache.read(dir))
        } finally { root.deleteRecursively() }
    }

    @Test fun downloadActionsOnlyAcceptCanonicalSpotifyIdentities() {
        assertEquals("https://open.spotify.com/playlist/3XO9gH0pd8jkDLR7klVFfd", SpotiDlCache.spotifyLink("spotify:playlist:3XO9gH0pd8jkDLR7klVFfd"))
        for (uri in listOf("https://attacker.test/a", "spotify:artist:171rxWDjFvjPeFjSHF4WS5", "spotify:track:../../outside")) assertTrue(runCatching { SpotiDlCache.spotifyLink(uri) }.isFailure)
    }
    @Test fun collectionManifestKeepsOrderAndRepeatedTracksAndRejectsTraversal() {
        val a = "spotify:track:171rxWDjFvjPeFjSHF4WS5"
        val b = "spotify:track:31R8eTyaTxfuhcdOi5r9q8"
        val json = org.json.JSONObject().put("uri", "spotify:playlist:3XO9gH0pd8jkDLR7klVFfd")
            .put("title", "Test").put("tracks", org.json.JSONArray(listOf(b, a, b)))
        assertEquals(listOf(b, a, b), SpotiDlCache.collectionMetadata(json).tracks)
        assertEquals("Test", SpotiDlCache.collectionMetadata(json).title)
        assertEquals("", SpotiDlCache.collectionMetadata(json).creator)
        assertEquals("Playlist author", SpotiDlCache.collectionMetadata(json.put("creator", "Playlist author")).creator)
        json.put("tracks", org.json.JSONArray(listOf("../../outside")))
        assertTrue(runCatching { SpotiDlCache.collectionMetadata(json) }.isFailure)
    }

    private fun row(id: String) = com.project.puk.api.TrackRow("spotify:track:$id", id, "Track", "Artist", "Album", "", "", 200000)
    @Test fun fullCollectionReadsBeyondEmbedBoundaryAndKeepsOrder() = kotlinx.coroutines.runBlocking {
        val a = row("171rxWDjFvjPeFjSHF4WS5")
        val b = row("31R8eTyaTxfuhcdOi5r9q8")
        val offsets = mutableListOf<Int>()
        val result = SpotiDlCache.completeCollection { offset ->
            offsets += offset
            if (offset == 0) SpotiDlCache.DownloadPage("Playlist", "", List(200) { a }, 200, 201)
            else SpotiDlCache.DownloadPage("Playlist", "", listOf(b), null, 201)
        }
        assertEquals(listOf(0, 200), offsets)
        assertEquals(201, result.tracks.size)
        assertEquals(b.uri, result.tracks.last().uri)
    }
    @Test fun partialChangedAndLoopingPagesCannotProduceAnEstimate() = kotlinx.coroutines.runBlocking {
        val a = row("171rxWDjFvjPeFjSHF4WS5")
        assertTrue(runCatching { SpotiDlCache.completeCollection { SpotiDlCache.DownloadPage("P", "", listOf(a), null, 2) } }.isFailure)
        assertTrue(runCatching { SpotiDlCache.completeCollection { SpotiDlCache.DownloadPage("P", "", listOf(a), 0, 2) } }.isFailure)
        assertTrue(runCatching { SpotiDlCache.completeCollection { offset ->
            if (offset == 0) SpotiDlCache.DownloadPage("P", "", listOf(a), 1, 2)
            else SpotiDlCache.DownloadPage("P", "", listOf(a), null, 3)
        } }.isFailure)
    }

    @Test fun staleTransferCleanupKeepsCompletedTracksAndMetadata() {
        val root = java.nio.file.Files.createTempDirectory("spotidl-partials").toFile()
        try {
            val id = "171rxWDjFvjPeFjSHF4WS5"
            val complete = java.io.File(root, id).apply { mkdirs() }
            java.io.File(complete, "audio.mp3").writeText("complete")
            val partial = java.io.File(root, ".$id.part").apply { mkdirs() }
            java.io.File(partial, "audio.mp3").writeText("partial")
            val collections = java.io.File(root, "collections").apply { mkdirs() }
            java.io.File(collections, "$id.cover.part").writeText("partial")
            val manifest = java.io.File(collections, "$id.json").apply { writeText("manifest") }
            SpotiDlCache.cleanPartials(root)
            assertFalse(partial.exists())
            assertFalse(java.io.File(collections, "$id.cover.part").exists())
            assertEquals("complete", java.io.File(complete, "audio.mp3").readText())
            assertEquals("manifest", manifest.readText())
        } finally { root.deleteRecursively() }
    }
}
