package com.parallelarc.jarvis.jarvis

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceEarconTest {
    @Test
    fun cuesRequireTheMatchingPhaseAndMicState() {
        for (phase in JarvisPhase.entries) {
            assertFalse(VoiceEarcon.READY.canPlay(phase, micLive = false))
            assertEquals(phase == JarvisPhase.RECORDING, VoiceEarcon.READY.canPlay(phase, micLive = true))
            assertFalse(VoiceEarcon.SUBMIT.canPlay(phase, micLive = true))
            assertEquals(phase == JarvisPhase.THINKING, VoiceEarcon.SUBMIT.canPlay(phase, micLive = false))
        }
        assertEquals(VoiceEarcon.FOLLOW_UP, VoiceEarcon.fromWire("followup"))
        assertNull(VoiceEarcon.fromWire("unknown"))
    }

    @Test
    fun readyRisesAndSubmitFallsWithALongerTail() {
        val framesPerMs = VoiceEarcon.SAMPLE_RATE / 1000
        val lead = VoiceEarcon.LEAD_MS * framesPerMs
        fun signal(cue: VoiceEarcon): ShortArray {
            val pcm = cue.pcm
            assertTrue((0 until lead).all { pcm[it].toInt() == 0 })
            assertEquals(0, pcm.last().toInt())
            assertTrue(pcm.maxOf { abs(it.toInt()) } in 5_000..6_500)
            return pcm.copyOfRange(lead, pcm.size)
        }
        fun cycles(pcm: ShortArray, fromMs: Int): Int {
            val start = fromMs * framesPerMs
            return (start until start + 50 * framesPerMs).count { pcm[it] <= 0 && pcm[it + 1] > 0 }
        }
        val ready = signal(VoiceEarcon.READY)
        val submit = signal(VoiceEarcon.SUBMIT)
        assertEquals(160, ready.size / framesPerMs)
        assertEquals(300, submit.size / framesPerMs)
        assertTrue(cycles(ready, 90) > cycles(ready, 10) + 8)
        assertTrue(cycles(submit, 180) < cycles(submit, 20) - 5)
    }

    @Test
    fun directReadyEchoAloneDoesNotOpenTheEnergyDetector() {
        // Simulate an unattenuated copy, resampled to 16 kHz, across the glasses' 40 ms packet boundaries.
        val ready = VoiceEarcon.READY.pcm
        for (offsetMs in 0 until 40) {
            val detector = PhoneAudioTurnRecorder()
            for (ms in 0 until 360 step 40) {
                val frame = ByteBuffer.allocate(40 * PCM16K_BYTES_PER_MS).order(ByteOrder.LITTLE_ENDIAN)
                repeat(frame.capacity() / 2) { i ->
                    val sample = (ms - offsetMs) * 16 + i
                    frame.putShort(ready.getOrElse(sample * 3 / 2) { 0 })
                }
                assertNull(detector.onPcm16(frame.array(), ms.toLong()))
            }
            assertFalse(detector.opened)
            assertEquals(PhoneAudioTurnRecorder.DECISION_NO_SPEECH, detector.decide(8_000L))
        }
    }

    @Test
    fun coldBluetoothStartDoesNotTruncateEitherSignal() = runBlocking {
        for (cue in listOf(VoiceEarcon.READY, VoiceEarcon.SUBMIT)) {
            var now = 0L
            var stoppedAt = 0L
            val frames = cue.pcm.size.toLong()
            val played = awaitStreamingTrackDrain(
                expectedFrames = frames,
                sampleRate = VoiceEarcon.SAMPLE_RATE,
                playedFrames = { ((now - 350L) * VoiceEarcon.SAMPLE_RATE / 1000L).coerceIn(0L, frames) },
                stopTrack = { stoppedAt = now },
                nowMs = { now },
                waitMs = { now += it },
            )
            assertEquals(frames, played)
            assertTrue(stoppedAt >= 350L + frames * 1000L / VoiceEarcon.SAMPLE_RATE)
        }
    }
}
