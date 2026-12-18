package com.project.puk.player

import com.project.puk.core.Lang
import org.junit.Assert.*
import org.junit.Test

class DownloadRecoveryPolicyTest {
    @Test fun storageExhaustionPausesWithoutConsumingTheSavedQueue() {
        assertTrue(DownloadRecoveryPolicy.noSpace("write failed: ENOSPC (No space left on device)"))
        assertFalse(DownloadRecoveryPolicy.noSpace("Connection reset"))
        assertTrue(DownloadRecoveryPolicy.pauseQueue(Lang.Key.CACHE_NO_SPACE))
        assertTrue(DownloadRecoveryPolicy.pauseQueue(Lang.Key.CACHE_LIMIT_EXCEEDED))
        assertFalse(DownloadRecoveryPolicy.pauseQueue(Lang.Key.CACHE_VIDEO_RESTRICTED))
        assertEquals(900000L,DownloadRecoveryPolicy.delayMs(true))
        assertEquals(15000L,DownloadRecoveryPolicy.delayMs(false))
    }
}
