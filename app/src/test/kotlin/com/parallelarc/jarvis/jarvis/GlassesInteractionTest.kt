package com.parallelarc.jarvis.jarvis

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GlassesInteractionTest {
    @Test fun pairedWakeEventsDoNotRestartCaptureEvenWithDifferentIds() {
        for (delta in listOf(160L, 235L, 374L, 386L, 667L, 799L)) {
            val gate = HardwareWakeGate()
            assertTrue(gate.detect("first", 0L))
            assertFalse(gate.detect("second", delta))
            assertFalse(gate.takeDismissal("second"))
            assertTrue(gate.takeDismissal("first"))
            assertFalse(gate.takeDismissal("first"))
            assertTrue(gate.detect("next", 800L))
            assertTrue(gate.takeDismissal("next"))
        }
    }

    @Test fun lateDismissalCannotStartAnOlderWake() {
        val gate = HardwareWakeGate()
        assertTrue(gate.detect("a", 100L))
        assertTrue(gate.detect("b", 900L))
        assertFalse(gate.takeDismissal("a"))
        assertTrue(gate.takeDismissal("b"))
        assertFalse(gate.detect("c", 1200L))
        assertFalse(gate.takeDismissal("c"))
    }

    @Test fun numberedProseIsNotAQuestionAndOptionsNeverGetRenumbered() {
        val message = org.json.JSONObject().put("answer", "1. 甲\n2. 乙").put("listenAfter", true)
        assertEquals(null, lensQuestion(message))
        message.put("questionTitle", "方案").put("options", org.json.JSONArray(listOf("甲", "乙")))
        assertEquals(null, lensQuestion(message))
        message.put("replyTurnId", "qa_" + "1".repeat(32))
        assertEquals(LensQuestion("方案", listOf("甲", "乙")), lensQuestion(message))
        message.put("options", org.json.JSONArray(listOf("甲", "", "乙")))
        assertEquals(null, lensQuestion(message))
    }

    @Test fun onlyAnUnownedDeckAcceptsSnapshotPagination() {
        assertTrue(acceptRemoteHud(true, false, 0))
        assertFalse(acceptRemoteHud(true, false, 1))
        assertFalse(acceptRemoteHud(true, false, 2))
        assertFalse(acceptRemoteHud(true, true, 0))
        assertFalse(acceptRemoteHud(false, false, 0))
    }

    @Test fun unicodeClausePositionsMatchAndroidPageOffsets() {
        val offsets = SpeechOffsets()
        assertEquals(0 to 4, offsets.convert("甲🌍乙", 0, 3))
        assertEquals(4 to 6, offsets.convert("🎧", 3, 4))
        assertEquals(6 to 8, offsets.convert("继续", 4, 6))
    }

    @Test fun silentFollowUpReturnsToTheSameAnswerOnlyOnce() {
        val hud = ThinkingHud()
        hud.begin("next", "last")
        fun finish(turn: String, current: String) = hud.finish(turn, current, THINKING_HUD, true, "last")
        assertEquals(ThinkingHud.Finish.LEAVE, finish("old", "old"))
        assertEquals(ThinkingHud.Finish.LEAVE, finish("next", "newer"))
        assertEquals(ThinkingHud.Finish.RESTORE, finish("next", "next"))
        assertEquals(ThinkingHud.Finish.LEAVE, finish("next", "next"))
        hud.begin("wake", "")
        assertEquals(ThinkingHud.Finish.CLOSE, finish("wake", "wake"))
        hud.begin("next", "replaced")
        assertEquals(ThinkingHud.Finish.CLOSE, finish("next", "next"))
    }

    @Test fun aLateIdleCannotReplaceReadingImagesOrNewAnswers() {
        val hud = ThinkingHud()
        for ((shown, allowed) in listOf("new answer" to true, null to true, THINKING_HUD to false)) {
            hud.begin("turn", "last")
            assertEquals(ThinkingHud.Finish.LEAVE, hud.finish("turn", "turn", shown, allowed, "last"))
            assertEquals(ThinkingHud.Finish.LEAVE, hud.finish("turn", "turn", THINKING_HUD, true, "last"))
        }
    }

    @Test
    fun offHeadOrClosedOverridesALiveBluetoothConnection() {
        assertTrue(glassesAvailable(true, "DON", "OPEN"))
        assertFalse(glassesAvailable(false, "DON", "OPEN"))
        assertFalse(glassesAvailable(true, "DOFF", "OPEN"))
        assertFalse(glassesAvailable(true, "DON", "CLOSED"))
    }

    @Test
    fun stoppedRepliesStaySilentAndLateStopsCannotAffectTheNextTurn() {
        val output = GlassesPresentation()
        assertTrue(output.allows("first"))
        assertTrue(output.stop("first"))
        assertFalse(output.stop("first"))
        assertFalse(output.allows("first"))
        assertTrue(output.allows("next"))
        assertFalse(output.targetsCurrent("first", "next"))
        assertFalse(output.targetsCurrent("", "next"))
        assertTrue(output.targetsCurrent("next", "next"))
    }

    @Test
    fun codexCanAskForALongerListeningWindow() {
        assertEquals(FOLLOW_UP_NO_SPEECH_TIMEOUT_SEC, followUpTimeout(false), 0.0)
        assertTrue(followUpTimeout(true) > followUpTimeout(false))
    }

    @Test
    fun questionRecordingHasItsOwnIdAndCannotBecomeAnUnrelatedTurn() {
        val id = "qa_" + "b".repeat(32)
        assertEquals(id, VoiceFollowUp("original", id).recordingId { error("expected assigned id") })
        assertEquals("ordinary", VoiceFollowUp("original", "").recordingId { "ordinary" })
        for (invalid in listOf("previous", "qa_short", "qa_" + "x".repeat(32))) {
            assertEquals(null, VoiceFollowUp("original", invalid).recordingId { "ordinary" })
        }
        assertEquals(null, VoiceFollowUp(id, id).recordingId { "ordinary" })
    }

    @Test
    fun endingAnExchangeBlocksLatePlaybackAndOnlyTheNextWakeMayStartAgain() {
        val output = GlassesPresentation()
        assertFalse(output.canEndConversation("", "", JarvisPhase.THINKING))
        assertFalse(output.canEndConversation("old", "new", JarvisPhase.SPEAKING))
        for (phase in listOf(JarvisPhase.STARTING, JarvisPhase.RECORDING, JarvisPhase.IDLE)) {
            assertFalse(output.canEndConversation("voice", "voice", phase))
        }
        assertTrue(output.canEndConversation("voice", "voice", JarvisPhase.THINKING))
        assertTrue(output.canEndConversation("voice", "voice", JarvisPhase.SPEAKING))
        output.stop("voice")
        assertFalse(output.allows("voice"))
        assertFalse(output.canEndConversation("voice", "voice", JarvisPhase.SPEAKING))
        assertTrue(output.allows("next"))
    }

    @Test
    fun notificationReplyRequiresOneExactKey() {
        val keys = listOf("chat-1", "chat-10")
        assertEquals("chat-1", exactReplyTarget("chat-1", keys) { it })
        for (target in listOf("", "chat", "other")) {
            assertEquals(null, exactReplyTarget(target, keys) { it })
        }
        assertEquals(null, exactReplyTarget("chat-1", keys + "chat-1") { it })
    }

    @Test
    fun offlineUploadsSurviveRestartAndOnlyTheAcknowledgedIdIsRemoved() {
        val dir = Files.createTempDirectory("voice-outbox").toFile()
        try {
            val outbox = VoiceOutbox(dir)
            outbox.enqueue("a", "first")
            outbox.enqueue("a", "first")
            outbox.enqueue("b", "second")
            assertTrue(runCatching { outbox.enqueue("a", "different") }.isFailure)
            val restored = VoiceOutbox(dir)
            assertEquals(2, restored.pending().size)
            restored.acknowledge("a")
            restored.acknowledge("a")
            restored.acknowledge("../b")
            assertEquals("second", restored.pending().single().readText())
        } finally {
            dir.deleteRecursively()
        }
    }
}
