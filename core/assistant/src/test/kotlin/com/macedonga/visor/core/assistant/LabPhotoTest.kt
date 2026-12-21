package com.macedonga.visor.core.assistant

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class LabPhotoTest {
    @Test fun distinctCallsCanRepeatAndReplayCannotPressShutter() = runBlocking {
        var calls = 0
        val jpeg = byteArrayOf(1, 2)
        val tool = LabPhoto("wake", { true }, { true }, { calls++; LabCameraResult("unconfirmed") }, { jpeg })
        assertEquals("unconfirmed", tool.request("1", "take_photo").status)
        assertEquals("rejected", tool.request("1", "take_photo").status)
        assertEquals(LabCameraResult("view", jpeg), tool.request("2", "look_at_view"))
        assertEquals("unconfirmed", tool.request("3", "take_photo").status)
        assertEquals(2, calls)
    }

    @Test fun checksPermissionAtOfferInvocationAndReturn() = runBlocking {
        var enabled = true
        val tool = LabPhoto("wake", { enabled }, { true }, { error(VOICE_PHOTOS_PENDING) },
            { enabled = false; byteArrayOf(1) })
        assertEquals("not_ready", tool.request("1", "take_photo").status)
        assertEquals(LabCameraResult("disabled"), tool.request("2", "look_at_view"))
        assertEquals("disabled", tool.request("3", "take_photo").status)
        val missed = LabPhoto("wake", { enabled }, { true }, { error("unexpected") }, { null })
        enabled = true
        assertEquals("disabled", missed.request("4", "take_photo").status)
        val stale = LabPhoto("wake", { true }, { false }, { error("unexpected") }, { null })
        assertEquals("rejected", stale.request("5", "look_at_view").status)
    }

    @Test fun cancellationPropagates() {
        assertThrows(CancellationException::class.java) {
            runBlocking {
                LabPhoto("wake", { true }, { true }, { throw CancellationException() }, { null })
                    .request("1", "take_photo")
            }
        }
    }
}
