package com.project.puk.player

import com.project.puk.core.Lang
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Video access restrictions must not pause unrelated downloads or trigger transport retries. */
internal object LocalDlFailurePolicy {
    enum class Kind { SOURCE_BLOCKED, VIDEO_RESTRICTED, VIDEO_UNAVAILABLE, OTHER }
    fun classify(message: String): Kind {
        fun has(pattern: String) = Regex(pattern, RegexOption.IGNORE_CASE).containsMatchIn(message)
        return when {
            has("not a bot|captcha|(?:HTTP (?:Error )?|status(?: code)?[ :]+)429\\b|too many requests") -> Kind.SOURCE_BLOCKED
            has("sign[ -]?in|log[ -]?in required|age[ -]restrict|confirm your age|inappropriate for some users|private video|video is private|members[ -]only|only available to members") -> Kind.VIDEO_RESTRICTED
            has("video (?:is )?(?:unavailable|removed|not available)|video has been (?:removed|deleted)|not available in your (?:country|region)|uploader has not made this video available|copyright (?:claim|grounds)|requested format is not available") -> Kind.VIDEO_UNAVAILABLE
            else -> Kind.OTHER
        }
    }
    fun canTryAnother(key: Lang.Key) = key in setOf(
        Lang.Key.CACHE_VIDEO_RESTRICTED, Lang.Key.CACHE_VIDEO_UNAVAILABLE, Lang.Key.CACHE_DURATION_MISMATCH, Lang.Key.CACHE_API_NO_MATCH
    )

    suspend fun <T> tryCandidates(name: String, artists: List<String>, durationMs: Long,
        candidates: List<LocalTrackMatch.Candidate>, attempt: suspend (LocalTrackMatch.Candidate) -> T
    ): Pair<LocalTrackMatch.Candidate, T> {
        val remaining = candidates.toMutableList()
        var failure: SpotiPukLocalDl.Problem? = null
        repeat(3) {
            currentCoroutineContext().ensureActive()
            val candidate = LocalTrackMatch.choose(name, artists, durationMs, remaining)
                ?: throw (failure ?: SpotiPukLocalDl.Problem(Lang.Key.CACHE_API_NO_MATCH))
            remaining.removeAll { it.id == candidate.id }
            try { return candidate to attempt(candidate) }
            catch (e: SpotiPukLocalDl.Problem) {
                if (!canTryAnother(e.key)) throw e
                // Retain the useful access explanation if later alternatives are unavailable.
                if (failure?.key != Lang.Key.CACHE_VIDEO_RESTRICTED) failure = e
            }
        }
        throw checkNotNull(failure)
    }
}
