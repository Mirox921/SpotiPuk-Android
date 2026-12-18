package com.project.puk.player

import org.junit.Assert.*
import org.junit.Test

class LocalTrackMatchTest {
    private fun candidate(id: String = "abcdefghijk", name: String = "Artist - Example (Official Audio)", channel: String = "Artist", duration: Double = 180.0) = LocalTrackMatch.Candidate(id, name, channel, duration)
    @Test fun matchingRejectsWrongVersionsArtistsAndPreviews() {
        assertNotNull(LocalTrackMatch.choose("Example", listOf("Artist"), 180000, listOf(candidate())))
        for (c in listOf(candidate(name="Artist - Example Remix"), candidate(channel="Other",name="Example"),candidate(duration=30.0),candidate(id="../invalid"))) assertNull(LocalTrackMatch.choose("Example",listOf("Artist"),180000,listOf(c)))
    }
    @Test fun equivalentUploadsAreAlternativesAndArtistChannelWins() {
        val fan=candidate(channel="Fan")
        val other=candidate(id="123456789ab",channel="Other fan")
        assertNotNull(LocalTrackMatch.choose("Example",listOf("Artist"),180000,listOf(fan,other)))
        assertEquals("abcdefghijk",LocalTrackMatch.choose("Example",listOf("Artist"),180000,listOf(candidate(),other))?.id)
    }
    @Test fun reportedTracksAcceptObservedYoutubeSpellingAndCreditFormats() {
        assertEquals("XSl58-A-nEQ", LocalTrackMatch.choose("Судно (Борис Рыжий)",listOf("Molchat Doma"),141394,
            listOf(candidate("XSl58-A-nEQ","Molchat Doma - Судно (Борис Рижий)","GOTHWAVE",142.0)))?.id)
        assertEquals("qs_y20AKtH0", LocalTrackMatch.choose("interruptor - Slowed",listOf("zero pill"),101222,
            listOf(candidate("qs_y20AKtH0","interruptor (Slowed) - zero pill","Rubix Records",101.0)))?.id)
        for(name in listOf("High Forever - Marlon Hoffstadt Remix","High Forever (Marlon Hoffstadt Remix) (from Cyberpunk: Edgerunners 2)"))
            assertEquals("z0VPhfwdO90",LocalTrackMatch.choose(name,listOf("Petite Meller","Marlon Hoffstadt"),229161,
                listOf(candidate("z0VPhfwdO90","Petite Meller - High Forever (Marlon Hoffstadt Remix)","TheGoodVibe",230.0)))?.id)
    }
    @Test fun remixSlowedAndOtherRecordingsStayDistinctEvenWithEqualDurations() {
        for(name in listOf("interruptor","interruptor (Super Slowed)","interruptor (Ultra Slowed)","interruptor (Slowed + Reverb)","interruptor (Slowed) Cover","interruptor (Slowed) live"))
            assertNull(name,LocalTrackMatch.choose("interruptor - Slowed",listOf("zero pill"),101222,
                listOf(candidate(name="zero pill - $name",channel="zero pill",duration=101.0))))
        assertNull(LocalTrackMatch.choose("High Forever - Marlon Hoffstadt Remix",listOf("Petite Meller","Marlon Hoffstadt"),229161,
            listOf(candidate(name="Petite Meller - High Forever (Marlon Hofstadt Remix)",channel="Petite Meller",duration=230.0))))
        assertNull(LocalTrackMatch.choose("Судно (Борис Рыжий)",listOf("Molchat Doma"),141394,
            listOf(candidate(name="Sudno (Boris Ryzhy)",channel="Molchat Doma",duration=154.0))))
    }
    @Test fun uncertainDifferentSpellingsRemainAmbiguousAndSearchIsBounded() {
        assertNull(LocalTrackMatch.choose("Судно (Борис Рыжий)",listOf("Molchat Doma"),141394,listOf(
            candidate(name="Molchat Doma - Судно (Борис Рижий)",channel="Fan",duration=142.0),
            candidate(id="123456789ab",name="Molchat Doma - Судно (Борис Рыжый)",channel="Other fan",duration=142.0))))
        assertNull(LocalTrackMatch.choose("Some wonderful title",listOf("Artist"),180000,
            listOf(candidate(name="Artist - Some wonderfull title",channel="Artist"))))
        val queries=LocalTrackMatch.queries("Судно (Борис Рыжий)",listOf("Molchat Doma"))
        assertTrue(queries.size in 2..4);assertTrue(queries.any {it.contains("sudno")});assertTrue(queries.all {it.length<=300})
        assertFalse(LocalTrackMatch.queries("High Forever (Marlon Hoffstadt Remix) (from Cyberpunk: Edgerunners 2)",listOf("Petite Meller","Marlon Hoffstadt")).first().contains("Cyberpunk"))
    }
    @Test fun artistNamesAndLiteralAudioTitlesArePreserved() {
        assertNotNull(LocalTrackMatch.choose("Audio",listOf("Artist"),180000,listOf(candidate(name="Artist - Audio (Official Audio)"))))
        assertNotNull(LocalTrackMatch.choose("Justice For All",listOf("Justice"),180000,listOf(candidate(name="Justice For All (Official Audio)",channel="Justice"))))
        assertNotNull(LocalTrackMatch.choose("Example (feat. Guest)",listOf("Artist","Guest"),180000,listOf(candidate())))
    }
    @Test fun artistAliasesStripCreditsAndRecognizeOfficialChannelWithoutWeakeningVersions() {
        val poloski = candidate("spDy95Sww6k", "Animal ДжаZ - Три полоски (Official Video)", "animaljazzband", 260.0)
        assertNotNull(LocalTrackMatch.choose("Три полоски", listOf("Animal Jazz"), 261000, listOf(poloski)))
        assertNotNull(LocalTrackMatch.choose("Паук", listOf("Animal Jazz"), 237000,
            listOf(candidate("PzkN5cb35d8", "Паук", "animaljazzband", 237.0))))
        assertNotNull(LocalTrackMatch.choose("Стилево", listOf("Max Korzh"), 214000,
            listOf(candidate("wzW_b0NVRSY", "Макс Корж - Стилево (official video)", "Max Korzh", 214.0))))
        assertNotNull(LocalTrackMatch.choose("Заебись", listOf("4К"), 240000,
            listOf(candidate("AXAfw_48qpY", "Заебись", "4K - Topic", 240.0))))
        assertNull(LocalTrackMatch.choose("Паук", listOf("Animal Jazz"), 260000,
            listOf(candidate(name="Animal ДжаZ - Паук (Акустика)",channel="animaljazzband",duration=260.0))))
        assertNull(LocalTrackMatch.choose("Три полоски", listOf("Animal Jazz"), 264000,
            listOf(poloski.copy(title="Три полоски (Remastered 2017)",duration=264.0))))
        assertNull(LocalTrackMatch.choose("Паук", listOf("Other Artist"), 237000,
            listOf(candidate(name="Паук",channel="animaljazzband",duration=237.0))))
        assertTrue(LocalTrackMatch.queries("Три полоски",listOf("Animal Jazz")).any { "Animal ДжаZ" in it })
    }
    @Test fun missingSearchDurationMayBeInspectedButNeverChosenBlindly() {
        assertNull(LocalTrackMatch.choose("Example",listOf("Artist"),2000,listOf(candidate(duration=0.0))))
        val missing = candidate(duration=Double.NaN)
        assertTrue(LocalTrackMatch.needsEnrichment("Example",listOf("Artist"),180000,missing))
        assertNull(LocalTrackMatch.choose("Example",listOf("Artist"),180000,listOf(missing)))
        for (c in listOf(missing.copy(title="Example Cover"),missing.copy(title="Other"),missing.copy(duration=30.0)))
            assertFalse(LocalTrackMatch.needsEnrichment("Example",listOf("Artist"),180000,c))
    }

    @Test fun liveSearchFixturesRespectSpotifyDurationsRatherThanChoosingTheLongMusicVideo() {
        // Public Spotify embeds + ytsearch snapshots, 2026-12-17. These are separate releases.
        val short = candidate("9vrKIB9zl7w", "Макс Корж - Стилево", "NR Music", 111.0)
        val video = candidate("wzW_b0NVRSY", "Макс Корж - Стилево (official video)", "Max Korzh", 214.0)
        assertEquals(short.id,LocalTrackMatch.choose("Стилево",listOf("Max Korzh"),110082,listOf(video,short))?.id)
        val poloski = candidate("spDy95Sww6k", "Animal ДжаZ - Три полоски (Official Video)", "animaljazzband", 260.0)
        assertEquals(poloski.id,LocalTrackMatch.choose("Три полоски",listOf("Animal Jazz"),263360,listOf(poloski))?.id)
        assertNull(LocalTrackMatch.choose("Стилево",listOf("Max Korzh"),110082,listOf(video)))
    }
    @Test fun repeatedSearchResultsRetainKnownDurationArtistAndChannel() {
        val old=candidate().copy(artists=listOf("Artist"),verified=true,viewCount=200)
        val fresh=old.copy(channel="",artists=emptyList(),duration=Double.NaN,verified=false,viewCount=0)
        val merged=LocalTrackMatch.merge(old,fresh)
        assertEquals(old,merged)
        assertEquals(181.0,LocalTrackMatch.merge(old,fresh.copy(duration=181.0)).duration,0.0)
        assertTrue(runCatching { LocalTrackMatch.merge(old,fresh.copy(id="123456789ab")) }.isFailure)
    }

    @Test fun productionCreditOnOfficialUploadDoesNotHideTheRecording() {
        val official = candidate("3YlRochAnlM", "4'K - Заебись (Prod. by Slang)", "4К [ОФИЦИАЛЬНЫЙ КАНАЛ]", 240.0)
        assertEquals(official.id, LocalTrackMatch.choose("Заебись", listOf("4К"), 239000, listOf(official))?.id)
        for (title in listOf("4'K - Заебись (Produced by Slang)", "4'K - Заебись [prod by Slang]"))
            assertNotNull(LocalTrackMatch.choose("Заебись", listOf("4К"), 239000, listOf(official.copy(title=title))))
        for (title in listOf("4'K - Заебись (Slowed) (Prod. by Slang)", "4'K - Заебись (Prod. by Slang Remix)",
            "4'K - Заебись (Slang Remix)", "4'K - Заебись (Prod. by Slang) Live"))
            assertNull(title, LocalTrackMatch.choose("Заебись", listOf("4К"), 239000, listOf(official.copy(title=title))))
        assertNull(LocalTrackMatch.choose("Заебись", listOf("Other Artist"), 239000, listOf(official)))
        assertNull(LocalTrackMatch.choose("Заебись", listOf("4К"), 239000, listOf(official.copy(duration=214.0))))
        assertNotNull(LocalTrackMatch.choose("Prod. by Slang", listOf("Artist"),180000,
            listOf(candidate(name="Artist - Prod. by Slang (Official Audio)"))))
    }

    @Test fun acousticAndRemasteredAlbumsDoNotReplaceAnUnqualifiedStudioRecording() {
        assertFalse(LocalTrackMatch.recordingMatches("Паук", "Фаза быстрого сна", "Паук", "AZXV: Акустика"))
        assertTrue(LocalTrackMatch.recordingMatches("Паук", "AZXV: Акустика", "Паук", "AZXV: Акустика"))
        assertFalse(LocalTrackMatch.recordingMatches("Паук", "AZXV: Акустика", "Pauk", "Faza Bystrogo Sna"))
        assertTrue(LocalTrackMatch.recordingMatches("Паук", "Фаза быстрого сна", "Pauk", "Faza Bystrogo Sna"))
        assertFalse(LocalTrackMatch.recordingMatches("Паук", "Фаза быстрого сна", "Паук (Remastered)", "Фаза быстрого сна"))
        assertFalse(LocalTrackMatch.recordingMatches("Example", "Album", "Example", "Live in Aurora"))
        assertTrue(LocalTrackMatch.recordingMatches("Example", "Live Forever", "Example", "Live Forever"))
        assertTrue(LocalTrackMatch.recordingMatches("Example", "Album", "Artist - Example (Prod. by Slang)", ""))
    }

}
