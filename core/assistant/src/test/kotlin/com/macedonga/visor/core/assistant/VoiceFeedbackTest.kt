package com.macedonga.visor.core.assistant

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class VoiceFeedbackTest {
    private val report = LabReport(number = 2, partnerTurn = 2, phase = LabPhase.UPLOAD,
        transcript = "未成以二呢", events = "private trace", previous = "private history")

    private fun pages(r: LabReport, mode: LensMode = LensMode.CAPTIONS) = voiceCard(r, mode)!!.pages

    @Test fun showOnlyFinalTranscriptsAndNeverReportSilenceAsListening() {
        assertNull(voiceCard(report, LensMode.OFF))
        assertNull(voiceCard(LabReport(), LensMode.CAPTIONS))
        assertEquals(listOf("Codex  等待声音"), pages(report.copy(sentMs = 400)))
        assertEquals(listOf("Codex  正在听"), pages(report.copy(hasSound = true)))
        assertEquals(listOf("Codex  正在识别"), pages(report.copy(phase = LabPhase.THINK)))
        val heard = report.copy(phase = LabPhase.THINK, transcript = "再乘以二呢", transcriptFinal = true)
        assertEquals(listOf("Codex  等待回复\n再乘以二呢"), pages(heard))
        assertEquals(listOf("Codex  等待回复"), pages(heard, LensMode.STATUS))
        assertEquals(listOf("Codex  正在搜索\n再乘以二呢"), pages(heard.copy(stage = "search")))
        assertEquals(listOf("Codex  请在 Mac 确认\n操作等待你的决定"), pages(heard.copy(stage = "approval")))
    }

    @Test fun freshMicFramesAreRequiredForFollowUpAndTimeoutCannotReopenIt() {
        val mic = LabPartnerMic("id", "stream")
        var opens = 0
        mic.waitForSpeech { opens++ }
        mic.samples(shortArrayOf(), 1)
        assertEquals(0, opens)
        mic.samples(ShortArray(320), 2)
        mic.samples(ShortArray(320), 3)
        assertEquals(1, opens)
        mic.waitForSpeech { opens++ }
        mic.stopWaiting()
        mic.samples(ShortArray(320), 4)
        assertEquals(1, opens)
    }

    @Test fun displayNeverClaimsDeliveryBasedOnAPreparedAnswer() {
        val answer = report.copy(phase = LabPhase.PLAY, phrase = "四十一。", answer = "四十一。")
        assertTrue(pages(answer).single().contains("准备播报"))
        assertTrue(pages(answer.copy(firstFrameMs = 23)).single().contains("正在播报"))
        val sent = answer.copy(phase = LabPhase.SENT)
        assertEquals("Codex  回答\n四十一。", pages(sent).single())
        assertTrue(voiceCard(sent, LensMode.CAPTIONS)!!.terminal)
        val follow = sent.copy(playedMs = 540, followOpen = true)
        assertEquals("Codex  可以追问\n四十一。", pages(follow).single())
        assertFalse(voiceCard(follow, LensMode.CAPTIONS)!!.terminal)
        assertFalse(pages(follow, LensMode.STATUS).single().contains("四十一"))
        assertTrue(pages(sent.copy(phase = LabPhase.ERROR, error = "INCOMPLETE")).single().contains("中断"))
    }

    @Test fun speechUsesAtMostThreeLinesAndHidesSensitivePatterns() {
        val sentence = "中文与Codex测试🔬".repeat(6)
        val talking = report.copy(phase = LabPhase.PLAY, firstFrameMs = 300, phrase = sentence)
        val rendered = pages(talking)
        assertTrue(rendered.size > 1)
        assertTrue(rendered.all { it.lines().size <= 3 })
        assertEquals(sentence, rendered.flatMap { it.lines().drop(1) }.joinToString(""))
        for (sensitive in listOf("验证码 654321", "https://example.invalid/a", "test@example.org", "密码是秘密",
            "用户 /Users/example/path", "API_KEY=private", "token:abc")) {
            assertEquals(listOf("Codex  正在播报\n请在手机查看"), pages(talking.copy(phrase = sensitive)))
        }
        assertEquals(listOf("Codex  正在播报"), pages(talking, LensMode.STATUS))
    }

    @Test fun refusedDisplayDoesNotRetryTheSameTurnOrReopenAnOldAnswer() = runBlocking {
        val cards = Channel<VoiceCard?>(Channel.UNLIMITED)
        val sent = Channel<String>(Channel.UNLIMITED)
        val refused = CompletableDeferred<Unit>()
        val job = launch {
            renderVoiceCards(cards.receiveAsFlow(), { sent.send(it); it != "first" }, {},
                { if (it) refused.complete(Unit) }, spacingMs = 0)
        }
        withTimeout(3_000) {
            cards.send(VoiceCard("old", listOf("old"), terminal = true))
            cards.send(VoiceCard("a", listOf("first"), terminal = false))
            refused.await()
            cards.send(VoiceCard("a", listOf("second"), terminal = false))
            cards.send(VoiceCard("b", listOf("new"), terminal = false))
            assertEquals("first", sent.receive())
            assertEquals("new", sent.receive())
        }
        job.cancelAndJoin()
        assertTrue(sent.tryReceive().isFailure)
    }

    @Test fun aNewPhaseReplacesPendingPagesAndClearsOnlyAtTheEnd() = runBlocking {
        val rendered = mutableListOf<String>()
        var releases = 0
        renderVoiceCards(flowOf(
            VoiceCard("a", listOf("one", "stale"), terminal = false),
            VoiceCard("a", listOf("answer"), terminal = true),
        ), { rendered.add(it); true }, { releases++ }, {}, spacingMs = 0, holdMs = 1)
        assertEquals(listOf("one", "answer"), rendered)
        assertTrue(releases >= 1)
    }
}
