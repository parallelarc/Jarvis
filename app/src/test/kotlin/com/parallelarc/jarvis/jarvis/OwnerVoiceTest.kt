package com.parallelarc.jarvis.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class OwnerVoiceTest {
    private val owner = FloatArray(OwnerPolicy.DIM).apply { this[0] = 1f }
    private val other = FloatArray(OwnerPolicy.DIM).apply { this[1] = 1f }

    @Test fun enrollmentRequiresThreeConsistentTakes() {
        assertNull(OwnerPolicy.template(listOf(owner, owner)))
        assertNull(OwnerPolicy.template(listOf(owner, other, owner)))
        val ref = requireNotNull(OwnerPolicy.template(List(3) { owner }))
        assertEquals(1f, ref[0], 0.001f)
    }

    @Test fun silenceAndShortSpeechNeverReachTheSpeakerModel() {
        assertEquals(VoiceCheck.NO_VOICE, OwnerPolicy.verify(owner, emptyList()) { error("unexpected inference") })
        assertEquals(VoiceCheck.TOO_SHORT, OwnerPolicy.verify(owner, listOf(FloatArray(10_399))) { error("unexpected inference") })
    }

    @Test fun shortTailStillBlocksTheWholeQuestionWithAnActionableNotice() {
        val check = OwnerPolicy.verify(owner, listOf(FloatArray(24_000), FloatArray(5_120))) { owner }
        assertEquals(VoiceCheck.TOO_SHORT, check)
        for (result in VoiceCheck.entries) {
            assertEquals(result == VoiceCheck.ACCEPTED, result.notice.isBlank())
        }
    }

    @Test fun oneOtherSpeakerRejectsTheEntireTurn() {
        val speech = listOf(FloatArray(16_000), FloatArray(20_000))
        assertEquals(VoiceCheck.ACCEPTED, OwnerPolicy.verify(owner, speech) { owner })
        assertEquals(VoiceCheck.MISMATCH, OwnerPolicy.verify(owner, speech) { if (it.size == 16_000) owner else other })
        assertEquals(VoiceCheck.MISMATCH, OwnerPolicy.verify(owner, speech) { other })
    }

    @Test fun checksBothEndsOfALongUninterruptedAnswer() {
        val input = FloatArray(98_000)
        input[input.lastIndex] = 1f
        var calls = 0
        assertEquals(VoiceCheck.MISMATCH, OwnerPolicy.verify(owner, listOf(input)) {
            calls++
            if (it.last() == 1f) other else owner
        })
        assertEquals(3, calls)
    }

    @Test fun invalidVectorsCannotMatch() {
        for (bad in listOf(FloatArray(192), floatArrayOf(1f), FloatArray(192) { Float.NaN })) {
            assertThrows(IllegalArgumentException::class.java) { OwnerPolicy.verify(owner, listOf(FloatArray(16_000))) { bad } }
        }
    }

    @Test fun lateAudioCannotEnterAnAlreadyCheckedRecording() {
        val capture = PhoneVoiceCapture(null)
        capture.feed(ByteArray(32_000))
        val snapshot = capture.sealForVerification()
        capture.feed(ByteArray(16_000) { 5 })
        assertEquals(32_000, snapshot.size)
        assertEquals(1000L, requireNotNull(capture.finish()).durationMs)
    }

    @Test fun discardedTurnCannotBeEncodedOrRechecked() {
        val capture = PhoneVoiceCapture(null)
        capture.feed(ByteArray(32_000))
        capture.sealForVerification()
        capture.discard()
        assertNull(capture.finish())
        assertThrows(IllegalStateException::class.java) { capture.sealForVerification() }
    }
}
