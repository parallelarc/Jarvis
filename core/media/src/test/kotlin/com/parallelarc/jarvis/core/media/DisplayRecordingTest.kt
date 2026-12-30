package com.parallelarc.jarvis.core.media

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayRecordingTest {
    @Test fun dualVideoDisplayRecordingIncludesBothTracksInWanted() {
        val pov = Asset(id = "pov-video", typeCode = 1L, size = 18_000_000L)
        val hud = Asset(id = "hud-video", typeCode = 1L, size = 1_200_000L)
        val poster = Asset(id = "poster", typeCode = 2L, size = 45_000L)
        val imu = Asset(id = "imu-log", typeCode = 3L, size = 90_000L)
        val frames = Asset(id = "frame-log", typeCode = 4L, size = 12_000L)
        val capture = Capture(
            handle = "display-rec-01",
            kindCode = 3074L,
            assets = listOf(hud, poster, pov, imu, frames),
            timestampNs = 1_760_000_000_000_000_000L,
        )

        assertEquals(CaptureType.VIDEO, capture.type)
        assertTrue(capture.isDisplayRecording)
        assertEquals(pov, capture.main)
        assertEquals(hud, capture.display)
        assertEquals(listOf(pov, hud, imu, frames), capture.wanted)
        assertEquals("main", Assembly.partName(capture, pov.id))
        assertEquals("display", Assembly.partName(capture, hud.id))
    }

    @Test fun standardVideoAndLivePhotoHaveNoDisplayTrack() {
        val video = Capture(
            handle = "video-01",
            kindCode = 3074L,
            assets = listOf(
                Asset("v1", 1L, 12_000_000L),
                Asset("p1", 2L, 40_000L),
            ),
            timestampNs = 1_760_000_000_000_000_000L,
        )
        assertFalse(video.isDisplayRecording)
        assertNull(video.display)
        assertEquals(listOf("v1"), video.wanted.map { it.id })

        val live = Capture(
            handle = "live-01",
            kindCode = 0L,
            assets = listOf(
                Asset("thumb", 2L, 30_000L),
                Asset("still", 2L, 3_000_000L),
                Asset("clip", 1L, 1_500_000L),
            ),
            timestampNs = 1_760_000_000_000_000_000L,
        )
        assertEquals(CaptureType.LIVE, live.type)
        assertFalse(live.isDisplayRecording)
        assertNull(live.display)
        assertNotNull(live.motion)
    }

    @Test fun displayScreenFormatAndRoleSwappingAreAccurate() {
        val hud600 = VideoTrackMeta(width = 600, height = 600, hasAudio = false)
        val hud608 = VideoTrackMeta(width = 608, height = 600, hasAudio = false)
        val pov = VideoTrackMeta(width = 1512, height = 2016, hasAudio = true)
        val povSilent = VideoTrackMeta(width = 1512, height = 2016, hasAudio = false)
        val hudWithAudio = VideoTrackMeta(width = 600, height = 600, hasAudio = true)

        assertTrue(isDisplayScreenFormat(hud600))
        assertTrue(isDisplayScreenFormat(hud608))
        assertFalse(isDisplayScreenFormat(pov))
        assertFalse(isDisplayScreenFormat(povSilent))
        assertFalse(isDisplayScreenFormat(hudWithAudio))

        assertFalse(shouldSwapDualVideoRoles(pov, hud600))
        assertTrue(shouldSwapDualVideoRoles(hud600, pov))
        assertTrue(shouldSwapDualVideoRoles(hud608, povSilent))
        assertFalse(shouldSwapDualVideoRoles(null, hud600))
    }

    @Test fun hudRectUsesJustOverHalfTheShortSideAndKeepsItsSightline() {
        for ((w, h) in listOf(1080 to 1440, 1440 to 1080, 1512 to 2016, 2016 to 1512, 1080 to 1920, 600 to 600)) {
            val rect = computeHudRect(w, h)
            assertTrue("left >= 0 for ${w}x$h", rect.left >= 0f)
            assertTrue("top >= 0 for ${w}x$h", rect.top >= 0f)
            assertTrue("right <= 1 for ${w}x$h", rect.right <= 1f)
            assertTrue("bottom <= 1 for ${w}x$h", rect.bottom <= 1f)
            val pixelW = (rect.right - rect.left) * w
            val pixelH = (rect.bottom - rect.top) * h
            assertEquals(minOf(w, h) * 0.54f, pixelW, 0.01f)
            assertEquals(0.50f, (rect.left + rect.right) / 2, 1e-5f)
            assertEquals(0.52f, (rect.top + rect.bottom) / 2, 1e-5f)
            assertTrue("square HUD for ${w}x$h: ${pixelW}x$pixelH", abs(pixelW - pixelH) < 1f)
        }
    }

    @Test fun displayTimestampBaseAndPaddingCropHelpersHandleEdgeCases() {
        assertEquals(0L, computeDisplayBaseUs(0L))
        assertEquals(0L, computeDisplayBaseUs(2_500_000L))
        assertEquals(120_000_000L, computeDisplayBaseUs(120_000_000L))

        assertEquals(1f, computeDisplayCropX(600, 600), 1e-6f)
        assertEquals(600f / 608f, computeDisplayCropX(608, 600), 1e-6f)
    }
}
