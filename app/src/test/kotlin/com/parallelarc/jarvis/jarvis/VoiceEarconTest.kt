package com.parallelarc.jarvis.jarvis

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceEarconTest {
    @Test
    fun nativeChimeSwitchesOnlyWhenTheTargetChanges() {
        val inApp = WakeChime(enabled = true, current = "false", pending = null, refused = false)
        assertEquals("true", inApp.writeValue())
        assertNull(inApp.copy(current = "true").writeValue())
        assertNull(inApp.copy(pending = "true").writeValue())
        assertNull(inApp.copy(current = null).writeValue())
        assertNull(inApp.copy(refused = true).writeValue())
        val outside = inApp.copy(enabled = false, current = "true")
        assertEquals("false", outside.writeValue())
        assertNull(outside.copy(pending = "false").writeValue())
    }

    @Test
    fun exitAndReopenCanReverseAnUnacknowledgedSettingWrite() {
        assertEquals("false", WakeChime(false, "false", "true", false).writeValue())
        assertEquals("true", WakeChime(true, "true", "false", false).writeValue())
    }

    @Test
    fun cuesRequireTheMatchingPhaseAndMicState() {
        for (phase in JarvisPhase.entries) {
            assertFalse(VoiceEarcon.READY.canPlay(phase, micLive = false))
            assertEquals(phase == JarvisPhase.RECORDING, VoiceEarcon.READY.canPlay(phase, micLive = true))
            assertFalse(VoiceEarcon.SPEECH.canPlay(phase, micLive = false))
            assertEquals(phase == JarvisPhase.RECORDING, VoiceEarcon.SPEECH.canPlay(phase, micLive = true))
            assertFalse(VoiceEarcon.SUBMIT.canPlay(phase, micLive = true))
            assertEquals(phase == JarvisPhase.THINKING, VoiceEarcon.SUBMIT.canPlay(phase, micLive = false))
        }
        assertEquals(VoiceEarcon.FOLLOW_UP, VoiceEarcon.fromWire("followup"))
        assertNull(VoiceEarcon.fromWire("unknown"))
        assertNull(VoiceEarcon.fromWire("speech"))
    }

    @Test
    fun streamPrimesWithSilenceAndWaitsForActualGlassesRouteAndMicReady() {
        val stream = EarconStream()
        var polls = 0
        val pending = { polls++; VoiceEarcon.READY }
        repeat(8) {
            assertTrue(stream.next(stream.written, routed = true, pending)!!.all { it == 0.toShort() })
        }
        assertEquals(320L * VoiceEarcon.SAMPLE_RATE / 1000, stream.written)
        assertTrue(stream.next(stream.written, routed = false, pending)!!.all { it == 0.toShort() })
        assertEquals(0, polls)
        assertTrue(stream.next(stream.written, routed = true) { null }!!.all { it == 0.toShort() })
        assertTrue(stream.next(stream.written, routed = true, pending) === VoiceEarcon.READY.pcm)
        assertEquals(1, polls)
    }

    @Test
    fun coldRouteDoesNotConsumeCuesAndFirstWordFollowsReadyOnTheSameStream() {
        val stream = EarconStream()
        val cues = ArrayDeque(listOf(VoiceEarcon.READY, VoiceEarcon.SPEECH))
        val next = { cues.removeFirstOrNull() }
        repeat(2) { stream.next(0L, true, next) }
        repeat(35) { assertNull(stream.next(0L, true, next)) }
        assertEquals(2, cues.size)
        repeat(6) { stream.next(stream.written, true, next) }
        val start = stream.written
        assertTrue(stream.next(start, true, next) === VoiceEarcon.READY.pcm)
        assertNull(stream.next(start, true, next))
        assertEquals(1, cues.size)
        assertTrue(stream.next(stream.written, true, next) === VoiceEarcon.SPEECH.pcm)
        assertTrue(cues.isEmpty())
    }

    @Test
    fun speechCueIsSoftBriefAndHasNoColdStartLead() {
        val pcm = VoiceEarcon.SPEECH.pcm
        assertEquals(72 * VoiceEarcon.SAMPLE_RATE / 1000, pcm.size)
        assertEquals(0, pcm.first().toInt())
        assertEquals(0, pcm.last().toInt())
        assertTrue(pcm.take(120).any { abs(it.toInt()) > 500 })
        assertTrue(pcm.maxOf { abs(it.toInt()) } in 3500..4100)
    }

    private fun pcm(samples: Int, sample: (Int) -> Int): ByteArray {
        val data = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(samples) { data.putShort(sample(it).toShort()) }
        return data.array()
    }

    @Test
    fun onsetPreservesPacketBoundariesAndStopsAfterFirstDetectionPerTurn() = runBlocking {
        repeat(2) {
            val packets = Channel<ByteArray>(Channel.UNLIMITED)
            repeat(4) { n -> packets.trySend(pcm(640) { n * 640 + it }) }
            packets.close()
            var windows = 0
            assertTrue(awaitSpeechOnset(packets) { window ->
                assertEquals(512, window.size)
                window.forEachIndexed { i, value -> assertEquals((windows * 512 + i) / 32768f, value, 0f) }
                ++windows == 2
            })
            assertEquals(2, windows)
            assertTrue(packets.tryReceive().isSuccess)
        }
    }

    @Test
    fun onsetRequiresVadAndRejectsSilenceAndNoiseEvenWhileVadIsActive() = runBlocking {
        val packets = Channel<ByteArray>(Channel.UNLIMITED)
        packets.trySend(pcm(512) { 0 })
        packets.trySend(pcm(512) { if (it % 2 == 0) 1800 else -1800 })
        packets.trySend(pcm(512) { 20 })
        packets.trySend(pcm(512) { 1800 })
        packets.trySend(pcm(128) { 1800 })
        packets.close()
        var windows = 0
        assertFalse(awaitSpeechOnset(packets) { ++windows < 4 })
        assertEquals(4, windows)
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
    fun coldBluetoothStartDoesNotTruncateAnySignal() = runBlocking {
        for (cue in VoiceEarcon.entries) {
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
