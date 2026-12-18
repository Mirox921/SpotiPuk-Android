package com.project.puk.player

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.project.puk.api.Spotify

class AudiusOfflineTest {
    private fun metadata() = JSONObject("""{"id":"Ab_123","title":"Track","user":{"name":"Artist"},"duration":123,"is_downloadable":true}""")

    @Test fun parsesDownloadableTrack() {
        val track = AudiusOffline.parseTrack(metadata())
        assertTrue(track.downloadable)
        assertEquals(123000L, track.durationMs)
        assertEquals("audius-offline:Ab_123", track.queueItem().uri)
    }

    @Test fun missingPermissionAndGatedTracksAreUnavailable() {
        assertFalse(AudiusOffline.parseTrack(metadata().put("is_download_gated", true)).downloadable)
        val missingPermission = metadata().apply { remove("is_downloadable") }
        assertFalse(AudiusOffline.parseTrack(missingPermission).downloadable)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsIdsThatCouldEscapeTheCacheDirectory() {
        AudiusOffline.parseTrack(metadata().put("id", "../outside"))
    }

    @Test fun preservesPreciseDurationOfSavedFilesAndReadsOldMetadata() {
        assertEquals(123456L, AudiusOffline.parseTrack(metadata().put("offline_duration_ms", 123456)).durationMs)
        assertEquals(123000L, AudiusOffline.parseTrack(metadata()).durationMs)
    }

    @Test fun comparisonKeepsRemixesAndDifferentArtistsSeparate() {
        val track = AudiusOffline.parseTrack(metadata())
        val reference = track.queueItem()
        assertEquals(AudiusOffline.Match.METADATA_MATCH, AudiusOffline.compare(reference, track.copy(title = "TRACK!")))
        assertEquals(AudiusOffline.Match.DIFFERENT_VERSION, AudiusOffline.compare(reference, track.copy(title = "Track (Remix)")))
        assertEquals(AudiusOffline.Match.DIFFERENT, AudiusOffline.compare(reference, track.copy(artist = "Other Artist")))
        assertEquals(AudiusOffline.Match.DURATION_MISMATCH, AudiusOffline.compare(reference, track.copy(durationMs = 130000)))
        assertEquals(AudiusOffline.Match.UNKNOWN_DURATION, AudiusOffline.compare(reference.copy(durationMs = 0), track))
    }

    @Test fun recognizesPrimaryArtistAndTitlePrefixesWithoutTrustingAnUploader() {
        val track = AudiusOffline.Track("abc", "Justice - Starting From Zero (feat. Michael McDonald)", "Uploader", 190000, false)
        val reference = track.queueItem().copy(title = "Starting From Zero", artist = "Justice, Michael McDonald")
        val artists = listOf("Justice", "Michael McDonald")
        assertEquals(AudiusOffline.Match.POSSIBLE_MATCH, AudiusOffline.compare(reference, track, artists = artists))
        assertEquals(AudiusOffline.Match.METADATA_MATCH, AudiusOffline.compare(reference, track.copy(artist = "Justice"), artists = artists))
        assertEquals(AudiusOffline.Match.DIFFERENT_VERSION, AudiusOffline.compare(reference, track.copy(title = "Justice - Starting From Zero (Live)"), artists = artists))
    }

    @Test fun normalizesTypographyAndFeatureCreditsButPreservesRecordingVersions() {
        val track = AudiusOffline.Track("abc", "That's It (feat. Future)", "Beyoncé", 200000, true)
        val reference = track.queueItem().copy(title = "Thats It [Official Audio]", artist = "Beyonce")
        assertEquals(AudiusOffline.Match.METADATA_MATCH, AudiusOffline.compare(reference, track))
        assertEquals(AudiusOffline.Match.DIFFERENT_VERSION, AudiusOffline.compare(reference, track.copy(title = "Thats It (Slowed)")))
        assertEquals("Song (2020 Remaster)", AudiusOffline.cleanTitle("Song (2020 Remaster)"))
        assertEquals("Song (Radio Edit)", AudiusOffline.cleanTitle("Song (Radio Edit)"))
        val remix = track.copy(title = "Song feat. Artist (Alice Remix)")
        assertEquals(AudiusOffline.Match.DIFFERENT, AudiusOffline.compare(remix.queueItem(), remix.copy(title = "Song feat. Artist (Bob Remix)")))
    }

    @Test fun isrcCanIdentifyARecordingWithDifferentCreditsButCannotOverrideDuration() {
        val track = AudiusOffline.Track("abc", "Other spelling", "Other account", 123000, true, "us-abc-24-00001")
        val reference = track.queueItem().copy(title = "Track", artist = "Artist")
        assertEquals(AudiusOffline.Match.ISRC_MATCH, AudiusOffline.compare(reference, track, "USABC2400001"))
        assertEquals(AudiusOffline.Match.DURATION_MISMATCH, AudiusOffline.compare(reference, track.copy(durationMs = 200000), "USABC2400001"))
        assertEquals(AudiusOffline.Match.ISRC_MISMATCH, AudiusOffline.compare(reference, track.copy(title = "Track", artist = "Artist"), "USABC2400002"))
    }

    @Test fun commaInAnArtistNameDoesNotMatchAnUnrelatedArtist() {
        val track = AudiusOffline.Track("abc", "Track", "Tyler", 123000, true)
        assertEquals(AudiusOffline.Match.DIFFERENT, AudiusOffline.compare(track.queueItem().copy(artist = "Tyler, The Creator"), track))
    }

    @Test fun convertsSpotifyIdsAndExtractsRecordingMetadata() {
        assertEquals("00000000000000000000000000000001", Spotify.trackHexId("0000000000000000000001"))
        assertEquals(null, Spotify.trackHexId("../../invalid"))
        assertEquals(null, Spotify.trackHexId("ZZZZZZZZZZZZZZZZZZZZZZ"))
        val identity = Spotify.recordingIdentityFromMetadata(JSONObject("""{"external_id":[{"type":"isrc","id":"USABC2400001"}],"artist":[{"name":"Justice"},{"name":"Michael McDonald"}]}"""))
        assertEquals("USABC2400001", identity.isrc)
        assertEquals(listOf("Justice", "Michael McDonald"), identity.artists)
    }
}
