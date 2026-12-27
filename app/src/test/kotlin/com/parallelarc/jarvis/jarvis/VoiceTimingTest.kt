package com.parallelarc.jarvis.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class VoiceTimingTest {
    @Test fun onlyFirstPositivePlaybackAndMatchingUploadCount() {
        val timer = VoiceTiming("current", 500)
        timer.accepted("other", 510)
        timer.clause(900)
        timer.pcm(1010)
        timer.played(0, 1020)
        assertFalse(timer.snapshot().has("uploadAckMs"))
        assertFalse(timer.snapshot().has("clauseToPlaybackMs"))
        timer.accepted("current", 1030)
        timer.played(18, 1100)
        timer.played(230, 1210)
        timer.clause(1500)
        timer.pcm(1600)
        val result = timer.snapshot()
        assertEquals(530, result.getInt("uploadAckMs"))
        assertEquals(110, result.getInt("clauseToPcmMs"))
        assertEquals(200, result.getInt("clauseToPlaybackMs"))
        assertEquals(600, result.getInt("uploadToPlaybackMs"))
    }
}
