package com.project.puk.player

import com.project.puk.core.Lang
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LocalDlFailurePolicyTest {
    private val official = LocalTrackMatch.Candidate("tRAmPLYjbGg", "так похуй", "madk1d", 108.0, true)
    private val alternative = LocalTrackMatch.Candidate("EXOAtbrcU7s", "madk1d-так ПОХУЙ", "by MUSIC", 109.0)
    @Test fun ageWarningIsVideoSpecificButBotAndRateLimitsStillPauseSource() {
        assertEquals(LocalDlFailurePolicy.Kind.VIDEO_RESTRICTED, LocalDlFailurePolicy.classify(
            "Sign in to confirm your age. This video may be inappropriate for some users."))
        for (message in listOf("Sign in to confirm you're not a bot", "HTTP Error 429: Too Many Requests", "captcha; confirm your age"))
            assertEquals(LocalDlFailurePolicy.Kind.SOURCE_BLOCKED, LocalDlFailurePolicy.classify(message))
        assertEquals(LocalDlFailurePolicy.Kind.VIDEO_UNAVAILABLE, LocalDlFailurePolicy.classify("Video unavailable. This video has been removed"))
        assertEquals(LocalDlFailurePolicy.Kind.OTHER, LocalDlFailurePolicy.classify("Connection reset"))
        assertEquals(LocalDlFailurePolicy.Kind.OTHER, LocalDlFailurePolicy.classify("[youtube] abcdefg429x: timed out"))
    }
    @Test fun unavailableRegionalAndFormatErrorsAreVideoSpecific() {
        for (message in listOf("This video is not available", "Video has been deleted", "Not available in your region", "Blocked on copyright grounds", "Requested format is not available"))
            assertEquals(message,LocalDlFailurePolicy.Kind.VIDEO_UNAVAILABLE,LocalDlFailurePolicy.classify(message))
        for (message in listOf("This video is private. Sign in", "This video is private", "members-only content", "Only available to members", "This video is age-restricted"))
            assertEquals(LocalDlFailurePolicy.Kind.VIDEO_RESTRICTED,LocalDlFailurePolicy.classify(message))
    }
    @Test fun wrongMeasuredDurationCanTryAnotherMatchingUpload() = runBlocking {
        var attempts=0
        val result=LocalDlFailurePolicy.tryCandidates("так похуй",listOf("madk1d"),108000,listOf(official,alternative)) {
            if (++attempts==1) throw SpotiPukLocalDl.Problem(Lang.Key.CACHE_DURATION_MISMATCH)
            108096L
        }
        assertEquals(alternative.id,result.first.id);assertEquals(2,attempts)
    }
    @Test fun restrictedOfficialVideoFallsBackToMatchingRecordingOnly() = runBlocking {
        val attempted = mutableListOf<String>()
        val result = LocalDlFailurePolicy.tryCandidates("так похуй", listOf("madk1d"), 108000,
            listOf(official, alternative, alternative.copy(id="abcdefghijk", title="madk1d - так похуй (Speed Up)"))) {
            attempted += it.id
            if (it == official) throw SpotiPukLocalDl.Problem(Lang.Key.CACHE_VIDEO_RESTRICTED)
            "audio"
        }
        assertEquals(listOf(official.id, alternative.id), attempted)
        assertEquals(alternative.id, result.first.id)
        assertEquals("audio", result.second)
    }
    @Test fun globalFailuresNetworkSpaceAndCancellationNeverTryAnotherVideo() = runBlocking {
        val failures = listOf(SpotiPukLocalDl.Problem(Lang.Key.CACHE_API_SOURCE_BLOCKED),
            SpotiPukLocalDl.Problem(Lang.Key.CACHE_LOCAL_ENGINE_ERROR, true),
            SpotiPukLocalDl.Problem(Lang.Key.CACHE_NO_SPACE), CancellationException("cancel"))
        for (failure in failures) {
            var attempts = 0
            try {
                LocalDlFailurePolicy.tryCandidates("так похуй", listOf("madk1d"), 108000, listOf(official, alternative)) {
                    attempts++; throw failure
                }
                fail("Expected failure")
            } catch (e: Exception) { assertSame(failure, e) }
            assertEquals(1, attempts)
        }
    }
    @Test fun candidateAttemptsAreBoundedAndRestrictionReasonIsPreserved() = runBlocking {
        var attempts = 0
        try {
            LocalDlFailurePolicy.tryCandidates("так похуй", listOf("madk1d"), 108000,
                listOf(official) + (0..5).map { alternative.copy(id="abcdefghij$it") }) {
                attempts++
                throw SpotiPukLocalDl.Problem(if (attempts == 1) Lang.Key.CACHE_VIDEO_RESTRICTED else Lang.Key.CACHE_VIDEO_UNAVAILABLE)
            }
            fail("Expected failure")
        } catch (e: SpotiPukLocalDl.Problem) { assertEquals(Lang.Key.CACHE_VIDEO_RESTRICTED, e.key) }
        assertEquals(3, attempts)
    }
    @Test fun albumVersionMismatchCanTryAnotherCandidate() = runBlocking {
        val attempted=mutableListOf<String>()
        val result=LocalDlFailurePolicy.tryCandidates("так похуй",listOf("madk1d"),108000,listOf(official,alternative)) {
            attempted += it.id
            if (it.id==official.id) throw SpotiPukLocalDl.Problem(Lang.Key.CACHE_API_NO_MATCH)
            "verified recording"
        }
        assertEquals(listOf(official.id,alternative.id),attempted)
        assertEquals(alternative.id,result.first.id)
    }

}
