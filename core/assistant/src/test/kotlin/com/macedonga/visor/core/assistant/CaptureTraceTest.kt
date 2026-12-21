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
