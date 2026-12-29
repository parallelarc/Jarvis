package com.parallelarc.jarvis.connection

import com.parallelarc.jarvis.core.connection.CAMERA_VIDEO_STARTED
import com.parallelarc.jarvis.core.connection.DeviceState
import com.parallelarc.jarvis.core.connection.DisplayRecording
import com.parallelarc.jarvis.core.connection.decodeDeviceStatePush
import com.parallelarc.jarvis.core.protocol.Wire
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayRecordingStateTest {
    private fun push(value: Long, base: DeviceState? = null) =
        decodeDeviceStatePush(Wire.fieldBytes(1, Wire.fieldVarint(37, value)), true, base)

    @Test fun recordingTransitionsAreIndependentOfThePhysicalCamera() {
        val starting = push(1)
        assertTrue(starting.displayRecordingBusy)
        assertEquals(DisplayRecording.STARTING, starting.displayRecording)
        assertNull(starting.camera)
        val active = push(2, starting)
        assertTrue(active.displayRecordingBusy)
        assertEquals(DisplayRecording.STARTED, active.displayRecording)
        val stopping = push(3, active)
        assertTrue(stopping.displayRecordingBusy)
        assertEquals(DisplayRecording.STOPPING, stopping.displayRecording)
        val stopped = push(4, stopping)
        assertEquals(DisplayRecording.STOPPED, stopped.displayRecording)
        assertFalse(stopped.displayRecordingBusy)
    }

    @Test fun unrelatedUpdatesKeepTheRecordingAndStoppingItDoesNotStopAnotherVideo() {
        val active = push(2)
        val video = decodeDeviceStatePush(Wire.fieldBytes(1, Wire.fieldVarint(3, 2)), true, active)
        assertEquals(CAMERA_VIDEO_STARTED, video.camera)
        assertTrue(video.displayRecordingBusy)
        assertEquals(CAMERA_VIDEO_STARTED, push(4, video).camera)
    }

    @Test fun omittedZeroClearsOnlyAnOdcUpdateOrSnapshot() {
        val active = push(2)
        val update = Wire.fieldBytes(1, Wire.fieldVarint(9, 1))
        assertTrue(decodeDeviceStatePush(update, true, active, 2015).displayRecordingBusy)
        assertNull(decodeDeviceStatePush(update, true, active, 2043).displayRecording)
        assertNull(decodeDeviceStatePush(update, true, active, 2005).displayRecording)
    }

    @Test fun nonDisplayAndUnknownStatusesCannotClaimARecording() {
        assertFalse(decodeDeviceStatePush(Wire.fieldVarint(37, 2), false, null).displayRecordingBusy)
        assertFalse(push(0).displayRecordingBusy)
        assertFalse(push(42).displayRecordingBusy)
    }
}
