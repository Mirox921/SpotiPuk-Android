package com.project.puk.player

import com.project.puk.core.Lang

internal object DownloadRecoveryPolicy {
    fun noSpace(message: String) = Regex("ENOSPC|no space left on device", RegexOption.IGNORE_CASE).containsMatchIn(message)
    fun pauseQueue(key: Lang.Key) = key == Lang.Key.CACHE_NO_SPACE || key == Lang.Key.CACHE_LIMIT_EXCEEDED
    fun delayMs(waitingForSpace: Boolean) = if (waitingForSpace) 15 * 60_000L else 15_000L
}
