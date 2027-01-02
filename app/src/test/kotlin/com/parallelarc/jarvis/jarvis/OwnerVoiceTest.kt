package com.parallelarc.jarvis.jarvis

import com.k2fsa.sherpa.onnx.SpeechSegment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class OwnerVoiceTest {
    private val owner = FloatArray(OwnerPolicy.DIM).apply { this[0] = 1f }
    private val other = FloatArray(OwnerPolicy.DIM).apply { this[1] = 1f }

    private fun pair(first: Int, second: Int, gap: Int = 8_000) =
        listOf(SpeechSegment(0, FloatArray(first)), SpeechSegment(first + gap, FloatArray(second)))

    @Test fun explicitSpeechOnlyAcceptsBothReportedSplitsWithoutLoadingAnyVoiceprint() {
        for (parts in listOf(pair(47_520, 14_240, 15_456), pair(26_016, 5_024), listOf(SpeechSegment(0, FloatArray(5_024))))) {
            val check = OwnerPolicy.check(VoiceMode.SPEECH_ONLY, parts, { error("unexpected template") }) {
                error("unexpected speaker inference")
            }
            assertEquals(VoiceCheck.ACCEPTED, check)
        }
        assertEquals(VoiceCheck.NO_VOICE, OwnerPolicy.check(VoiceMode.SPEECH_ONLY, emptyList(), { null }) { owner })
    }

    @Test fun lostProfileAndFailedVerificationNeverSwitchToSpeechOnly() {
        val parts = pair(47_520, 14_240, 15_456)
        assertEquals(VoiceCheck.UNAVAILABLE, OwnerPolicy.check(VoiceMode.UNCONFIGURED, parts, { owner }) { owner })
        assertEquals(VoiceCheck.UNAVAILABLE, OwnerPolicy.check(VoiceMode.OWNER, parts, { null }) { owner })
        assertEquals(VoiceCheck.MISMATCH, OwnerPolicy.check(VoiceMode.OWNER, parts, { owner }) { other })
        assertEquals(VoiceCheck.ACCEPTED, OwnerPolicy.check(VoiceMode.OWNER, parts, { owner }) { owner })
    }

    @Test fun speechOnlyRequiresTheExactPersistedChoice() {
        val marker = "jarvis.voice.speech-only.v1".toByteArray()
        assertEquals(VoiceMode.SPEECH_ONLY, OwnerProfile.modeOf(marker))
        assertEquals(VoiceMode.UNCONFIGURED, OwnerProfile.modeOf(marker.dropLast(1).toByteArray()))
        assertEquals(VoiceMode.UNCONFIGURED, OwnerProfile.modeOf(ByteArray(marker.size)))
        assertEquals(VoiceMode.UNCONFIGURED, OwnerProfile.modeOf(ByteArray(0)))
        assertEquals(VoiceMode.OWNER, OwnerProfile.modeOf(ByteArray(12 + 192 * 4 + 16)))
    }

    @Test fun enrollmentRequiresThreeConsistentTakes() {
        assertNull(OwnerPolicy.template(listOf(owner, owner)))
        assertNull(OwnerPolicy.template(listOf(owner, other, owner)))
        val ref = requireNotNull(OwnerPolicy.template(List(3) { owner }))
        assertEquals(1f, ref[0], 0.001f)
    }

    private fun similar(match: Float) = owner.copyOf().apply {
        this[0] = match
        this[1] = kotlin.math.sqrt(1f - match * match)
    }

    @Test fun fourthTakeMustIndependentlyPassWithoutChangingTheTemplate() {
        val three = List(3) { owner }
        val test = pair(28_000, 12_000)
        assertNull(OwnerPolicy.testedTemplate(three, emptyList()) { error("no inference") })
        assertNull(OwnerPolicy.testedTemplate(three, test) { other })
        assertNull(OwnerPolicy.testedTemplate(three, test) { similar(0.61f) })
        assertNull(OwnerPolicy.testedTemplate(three.take(2), test) { owner })
        val ref = requireNotNull(OwnerPolicy.testedTemplate(three, test) { similar(0.82f) })
        assertEquals(1f, ref[0], 0.001f)
        assertEquals(0f, ref[1], 0.001f)
    }

    @Test fun silenceAndTinySoloSpeechNeverReachTheSpeakerModel() {
        assertEquals(VoiceCheck.NO_VOICE, OwnerPolicy.verify(owner, emptyList()) { error("unexpected inference") })
        assertEquals(VoiceCheck.TOO_SHORT, OwnerPolicy.verify(owner, listOf(SpeechSegment(0, FloatArray(6_399)))) {
            error("unexpected inference")
        })
    }

    @Test fun reportedLongQuestionIsWeightedOnceEvenWhenTailIsLessClear() {
        val parts = pair(47_520, 14_240, gap = 15_456)
        val calls = mutableListOf<Int>()
        assertEquals(VoiceCheck.ACCEPTED, OwnerPolicy.verify(owner, parts) {
            calls.add(it.size)
            if (it.size == 14_240) similar(0.52f) else similar(0.78f)
        })
        assertEquals(listOf(40_000, 40_000, 11_520, 11_520, 14_240), calls)
        assertEquals(VoiceCheck.CONFIRM, OwnerPolicy.verify(owner, parts) {
            if (it.size == 14_240) similar(0.45f) else similar(0.77f)
        })
        assertEquals(VoiceCheck.MISMATCH, OwnerPolicy.verify(owner, parts) {
            if (it.size == 14_240) other else owner
        })
    }

    @Test fun briefWordsAtEitherEndOrInTheMiddleStillRequireTheirOwnSpeakerCheck() {
        val head = SpeechSegment(0, FloatArray(5_024))
        val phrase = SpeechSegment(14_000, FloatArray(26_016))
        val tail = SpeechSegment(50_000, FloatArray(5_024))
        for (parts in listOf(listOf(head, phrase), listOf(phrase, tail), listOf(head, phrase, tail))) {
            assertEquals(VoiceCheck.ACCEPTED, OwnerPolicy.verify(owner, parts) { owner })
            assertEquals(VoiceCheck.MISMATCH, OwnerPolicy.verify(owner, parts) { if (it.size == 5_024) other else owner })
        }
        assertEquals(VoiceCheck.CONFIRM, OwnerPolicy.verify(owner, pair(26_016, 2_560)) { owner })
    }

    @Test fun uncertainSyllableRequiresATapAndCannotAuthorizeANewSpeaker() {
        val speech = pair(26_016, 5_024)
        assertEquals(VoiceCheck.CONFIRM, OwnerPolicy.verify(owner, speech) {
            if (it.size == 5_024) similar(0.22f) else owner
        })
        assertEquals(VoiceCheck.MISMATCH, OwnerPolicy.verify(owner, speech) {
            if (it.size == 5_024) owner else other
        })
    }

    @Test fun aClearChangeOfSpeakerCannotBeHiddenByTheAverage() {
        val first = similar(0.76f)
        val second = first.copyOf().apply { this[1] = -this[1] }
        assertEquals(VoiceCheck.MISMATCH, OwnerPolicy.verify(owner, pair(32_000, 24_000)) {
            if (it.size == 32_000) first else second
        })
    }

    @Test fun aBriefSpeakerChangeWithoutAPauseStillBlocksAutomaticSubmission() {
        for (at in listOf(0, 63_999)) {
            val data = FloatArray(64_000).apply { this[at] = 1f }
            val speech = listOf(SpeechSegment(0, data))
            assertEquals(VoiceCheck.MISMATCH, OwnerPolicy.verify(owner, speech) {
                if (it.size == 11_520 && it.any { value -> value == 1f }) other else owner
            })
            assertEquals(VoiceCheck.CONFIRM, OwnerPolicy.verify(owner, speech) {
                if (it.size == 11_520 && it.any { value -> value == 1f }) similar(0.52f) else owner
            })
        }
    }

    @Test fun isolatedShortAnswersNeedAStrongMatch() {
        val words = listOf(SpeechSegment(0, FloatArray(7_072))) // 442 ms
        assertEquals(VoiceCheck.ACCEPTED, OwnerPolicy.verify(owner, words) { owner })
        assertEquals(VoiceCheck.MISMATCH, OwnerPolicy.verify(owner, words) { similar(0.60f) })
        assertEquals(VoiceCheck.MISMATCH, OwnerPolicy.verify(owner, words) { other })
    }

    @Test fun oneOtherSpeakerRejectsTheEntireTurn() {
        val speech = pair(16_000, 20_000)
        assertEquals(VoiceCheck.ACCEPTED, OwnerPolicy.verify(owner, speech) { owner })
        assertEquals(VoiceCheck.MISMATCH, OwnerPolicy.verify(owner, speech) { if (it.size == 16_000) owner else other })
        assertEquals(VoiceCheck.MISMATCH, OwnerPolicy.verify(owner, speech) { other })
    }

    @Test fun checksBothEndsOfALongUninterruptedAnswer() {
        val input = FloatArray(98_000)
        input[input.lastIndex] = 1f
        var calls = 0
        assertEquals(VoiceCheck.MISMATCH, OwnerPolicy.verify(owner, listOf(SpeechSegment(0, input))) {
            calls++
            if (it.last() == 1f) other else owner
        })
        assertEquals(3, calls)
    }

    @Test fun invalidVectorsCannotMatch() {
        for (bad in listOf(FloatArray(192), floatArrayOf(1f), FloatArray(192) { Float.NaN })) {
            assertThrows(IllegalArgumentException::class.java) { OwnerPolicy.verify(owner, listOf(SpeechSegment(0, FloatArray(16_000)))) { bad } }
        }
    }

    @Test fun lateAudioCannotEnterAnAlreadyCheckedRecording() {
        val capture = PhoneVoiceCapture(null)
        capture.feed(ByteArray(32_000))
        val snapshot = capture.sealForVerification()
        capture.holdForConfirmation()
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
