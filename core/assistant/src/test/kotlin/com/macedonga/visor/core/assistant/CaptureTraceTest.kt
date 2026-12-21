package com.macedonga.visor.core.assistant

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class CaptureTraceTest {
    @Test fun fullPcmStreamHasBothMarkersEvenAcrossMinuteBoundaries() {
        for (ms in listOf(30_000, 59_720, 75_000, 180_000)) {
            var now = 100_000L
            val trace = CaptureTrace { now }
            var first: Short? = null
            var last: Short? = null
            var checkpoints = 0
            val pcm = LabPcmFrames { data ->
                val buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
                if (first == null) first = buffer.getShort(0)
                last = buffer.getShort(data.size - 2)
                if (trace.sent(data.size)) checkpoints++
            }
            val total = ms / 20
            repeat(total) { index ->
                now += 20
                trace.packet(now, 20_000)
                assertFalse(trace.decoderStalled)
                val samples = ShortArray(320)
                if (index == 0) samples[0] = 1001
                if (index == total - 1) samples[319] = 2002
                trace.decoded(samples.size)
                pcm.accept(samples)
            }
            pcm.finish()
            assertEquals(1001.toShort(), first)
            assertEquals(2002.toShort(), last)
            assertEquals(ms * 32, trace.bytes)
            assertEquals(total, trace.packets)
            assertEquals(ms / 15_000, checkpoints)
            assertTrue(trace.summary().contains("opusMs=$ms "))
            assertTrue(trace.summary().contains("samples=${ms * 16} "))
        }
    }

    @Test fun emptyEndAfterHeaderDoesNotCancelARealUtteranceOrRenewTheDeadline() {
        val window = CaptureWindow(2_000)
        window.header()
        window.end(empty = true)
        window.header()
        assertEquals(100, window.remaining(5_400))
        window.packet(5_410)
        assertEquals(2000, window.remaining(5_410))
        window.header()
        assertEquals(1, window.remaining(7_409))
        assertEquals("MIC_ENDED", org.junit.Assert.assertThrows(ButtonStreamEnded::class.java) {
            window.end(empty = true)
        }.reason)
    }

    @Test fun openingMarkersWithoutPcmTimeOutSeparatelyFromAnInterruptedStream() {
        fun failure(window: CaptureWindow) = org.junit.Assert.assertThrows(IllegalStateException::class.java) {
            window.timedOut()
        }.message
        val window = CaptureWindow(0)
        assertEquals("MIC_NO_STREAM", failure(window))
        window.header()
        repeat(5) { window.end(empty = true) }
        assertEquals(0, window.remaining(3500))
        assertEquals("MIC_NO_PACKETS", failure(window))
        assertEquals("MIC_NO_PACKETS", org.junit.Assert.assertThrows(IllegalStateException::class.java) {
            window.end(empty = false)
        }.message)
        window.packet(3540)
        assertEquals("MIC_STALLED", failure(window))
    }

    @Test fun decoderStallAndDelayedArrivalHaveDistinctCounters() {
        var now = 100_000L
        val trace = CaptureTrace { now }
        trace.packet(now, 20_000)
        trace.decoded(320)
        now += 1_999
        trace.packet(now, 20_000)
        trace.drop()
        assertFalse(trace.decoderStalled)
        now += 70
        trace.packet(now - 60, 20_000)
        assertTrue(trace.decoderStalled)
        assertTrue(trace.summary().contains("longestGapMs=1999 queueLagMs=60"))
        assertTrue(trace.summary().contains("dropped=1 samples=320"))
        trace.decoded(320)
        assertFalse(trace.decoderStalled)
    }
}
