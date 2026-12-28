package com.parallelarc.jarvis.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class VoiceTimingTest {
    @Test fun onlyPaintOfThisAnswerCountsTowardDisplayLatency() {
        val timer = VoiceTiming("new", 2000, 500)
        timer.answer("old", 2100)
        timer.answer("new", 2250)
        timer.painted(LensFrame("think", turn = "new"), 2260)
        timer.painted(LensFrame("read", turn = "old"), 2270)
        assertFalse(timer.snapshot().has("uploadToWebDrawMs"))
        timer.painted(LensFrame("stream", turn = "new"), 2290)
        timer.painted(LensFrame("speak", turn = "new"), 2300)
        val result = timer.snapshot()
        assertEquals(1500, result.getInt("voiceEndToUploadMs"))
        assertEquals(250, result.getInt("uploadToTextMs"))
        assertEquals(290, result.getInt("uploadToWebDrawMs"))
    }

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
