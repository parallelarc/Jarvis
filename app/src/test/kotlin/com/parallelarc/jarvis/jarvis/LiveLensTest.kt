package com.parallelarc.jarvis.jarvis

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveLensTest : LocalizedTest() {
    private var time = 0L
    private val lens = LiveLens().apply { now = { time } }
    private val owner = Any()
    private val page = LensFrame("speak", "测试", 0, 3, "one")
    private val current get() = lens.frames.value

    @Test fun voiceConfirmationRequiresFreshDrawAndOneLocalTap() = runBlocking {
        lens.enable(true)
        lens.attach(owner)
        lens.onChoice = { error("no remote selection") }
        val decision = async(start = CoroutineStart.UNDISPATCHED) { lens.confirmVoice("turn") { true } }
        val rev = current.revision
        assertFalse(lens.step(owner, rev, "select"))
        assertTrue(lens.acknowledge(owner, rev))
        assertFalse(lens.step(Any(), rev, "select"))
        assertTrue(lens.step(owner, rev, "select"))
        assertFalse(lens.step(owner, rev, "select"))
        assertTrue(decision.await())
        assertEquals("home", current.mode)
    }

    @Test fun voicePromptCancellationNeverAcceptsOrClearsANewTurn() = runBlocking {
        lens.enable(true)
        lens.attach(owner)
        assertFalse(lens.confirmVoice("turn", timeoutMs = 1) { true })
        for (reason in listOf("back", "hide", "swap", "new turn", "profile")) {
            lens.attach(owner)
            var allowed = true
            val decision = async(start = CoroutineStart.UNDISPATCHED) { lens.confirmVoice("turn") { allowed } }
            val rev = current.revision
            assertTrue(lens.acknowledge(owner, rev))
            when (reason) {
                "back" -> assertTrue(lens.step(owner, rev, "interrupt"))
                "hide" -> lens.detach(owner, hidden = true)
                "swap" -> lens.attach(Any())
                "new turn" -> lens.present(page)
                "profile" -> {
                    allowed = false
                    lens.step(owner, rev, "select")
                }
            }
            assertFalse(decision.await())
            assertFalse(lens.step(owner, rev, "select"))
            if (reason == "new turn") assertEquals(page.turn, current.turn)
        }
    }

    @Test fun onlyTheOriginalVisiblePageCanConsumeAFreshWakeSoundOnce() {
        lens.enable(true)
        lens.attach(owner, "a")
        lens.present(LensFrame("start", turn = "ordinary"))
        assertFalse(lens.takeWakeCue(owner, current.revision))
        lens.presentWake("first")
        val revision = current.revision
        assertFalse(lens.takeWakeCue(Any(), revision))
        assertTrue(lens.takeWakeCue(owner, revision))
        assertFalse(lens.takeWakeCue(owner, revision))
        lens.presentWake("second")
        time += 601
        assertFalse(lens.takeWakeCue(owner, current.revision))
        lens.presentWake("third")
        lens.detach(owner, hidden = true)
        lens.attach(owner, "a")
        assertFalse(lens.takeWakeCue(owner, current.revision))
        lens.presentWake("fourth")
        val previous = current.revision
        lens.present(LensFrame("listen", turn = "fourth"))
        assertFalse(lens.takeWakeCue(owner, previous))
    }

    @Test
    fun wakeChimeLeaseFollowsOnlyTheCurrentPageAndExpiresWithoutHeartbeat() {
        val first = Any()
        val next = Any()
        lens.enable(true)
        lens.attach(first, "a")
        val expiry = lens.leaseUntil.value
        assertTrue(expiry > time)
        time += 500
        lens.attach(next, "b")
        lens.detach(first, hidden = true)
        time = expiry
        assertTrue(lens.active())
        time = lens.leaseUntil.value
        assertFalse(lens.active())
        assertTrue(lens.heartbeat(next))
        assertTrue(lens.active())
        lens.detach(next, hidden = true)
        assertEquals(0L, lens.leaseUntil.value)
        assertFalse(lens.active())
    }

    @Test fun cameraCoverRequiresTheSameTurnAndFreshPaintOnTheOriginalPage() {
        lens.enable(true)
        lens.attach(owner, "camera")
        lens.present(page)
        lens.acknowledge(owner, current.revision)
        lens.expectCamera("one")
        lateinit var cover: LiveLens.CameraCover
        lens.onHidden = {
            assertNull(lens.cameraCover("other"))
            cover = checkNotNull(lens.cameraCover("one"))
        }
        lens.detach(owner, hidden = true)
        assertNull(lens.cameraCover("one"))
        lens.attach(owner, "camera")
        assertFalse(lens.canResumeCamera(cover, "one"))
        lens.acknowledge(owner, current.revision)
        assertFalse(lens.canResumeCamera(cover, "other"))
        assertTrue(lens.canResumeCamera(cover, "one"))
        lens.attach(owner, "new")
        lens.acknowledge(owner, current.revision)
        assertFalse(lens.canResumeCamera(cover, "one"))
        time += 12_001L
        lens.attach(owner, "camera")
        lens.acknowledge(owner, current.revision)
        assertFalse(lens.canResumeCamera(cover, "one"))
    }

    @Test fun ordinaryExitAndLateHideCannotPauseForCamera() {
        lens.enable(true)
        var hides = 0
        lens.onHidden = { hides++; assertNull(lens.cameraCover("one")) }
        repeat(2) {
            lens.attach(owner, "camera")
            lens.acknowledge(owner, current.revision)
            if (it == 1) lens.expectCamera("one")
            time += 3_001L
            lens.detach(owner, hidden = true)
        }
        assertEquals(2, hides)
    }

    @Test fun localChoiceUsesNormalSwipesWithoutSendingAnAnswerToTheConversation() = runBlocking {
        lens.enable(true)
        lens.attach(owner)
        lens.onInterrupt = { error("No microphone to interrupt") }
        lens.onChoice = { error("No real question to answer") }
        val prompt = LensQuestion("测试", listOf("甲", "乙", "丙")).frame("")
        val result = kotlinx.coroutines.CompletableDeferred<Int?>()
        lens.present(prompt.copy(localSelection = result))
        fun input(action: String): Boolean {
            val revision = current.revision
            assertTrue(lens.acknowledge(owner, revision))
            return lens.step(owner, revision, action)
        }
        assertTrue(input("next"))
        assertTrue(input("next"))
        assertTrue(input("prev"))
        assertFalse(result.isCompleted)
        assertTrue(input("select"))
        assertEquals(1, result.await())
        assertFalse(input("select"))
        val cancel = kotlinx.coroutines.CompletableDeferred<Int?>()
        lens.present(prompt.copy(localSelection = cancel))
        assertTrue(input("interrupt"))
        assertNull(cancel.await())
    }

    @Test fun choiceNeedsItsOwnDrawReceiptAndCannotBeReplayedOrUsedToPage() {
        lens.enable(true)
        lens.attach(owner)
        val choices = LensQuestion("选哪一项？", listOf("甲", "乙"))
        val question = choices.frame("reply")
        val replies = mutableListOf<String>()
        lens.onPage = { _, _ -> error("A choice must not move the document") }
        lens.onChoice = { replies.add(it.options[it.index]) }
        lens.present(question)
        val first = current.revision
        assertFalse(lens.step(owner, first, "select"))
        assertTrue(lens.acknowledge(owner, first))
        assertFalse(lens.step(owner, first, "prev"))
        assertTrue(lens.step(owner, first, "next"))
        assertEquals(1, current.index)
        assertTrue(replies.isEmpty())
        val second = current.revision
        assertFalse(lens.step(owner, first, "select"))
        assertFalse(lens.step(owner, second, "select"))
        assertTrue(lens.acknowledge(owner, second))
        assertFalse(lens.step(Any(), second, "select"))
        assertTrue(lens.step(owner, second, "select"))
        assertFalse(lens.step(owner, second, "select"))
        lens.present(page)
        assertTrue(lens.acknowledge(owner, current.revision))
        assertFalse(lens.step(owner, current.revision, "select"))
        lens.present(question)
        assertTrue(lens.acknowledge(owner, current.revision))
        val prior = current.revision
        lens.present(LensFrame("listen", turn = "reply"))
        assertFalse(lens.step(owner, prior, "select"))
        assertEquals(listOf("乙"), replies)
        assertTrue(question.matchesVoice("reply", JarvisPhase.RECORDING))
        assertFalse(question.matchesVoice("reply", JarvisPhase.SPEAKING))
    }

    @Test fun noBrowserDoesNotRespondAndAttachOnlyGetsCurrentPage() {
        assertFalse(lens.present(page))
        assertEquals("home", current.mode)
        lens.enable(true)
        assertFalse(lens.present(page))
        val last = page.copy(index = 2, text = "末页")
        assertFalse(lens.present(last))
        lens.attach(owner)
        assertTrue(lens.active())
        assertEquals(last, current.copy(revision = 0))
        time += 4000
        assertFalse(lens.present(page))
        assertNull(lens.picture("data"))
        lens.detach(owner)
        assertFalse(lens.heartbeat(owner))
    }

    @Test fun noWakeOnHideOrTunnelLossAndOnlyCurrentAppCanResume() {
        var exits = 0
        lens.onHidden = { exits++ }
        assertFalse(lens.active())
        lens.enable(true)
        assertFalse(lens.active())
        lens.attach(owner)
        assertTrue(lens.active())
        lens.detach(owner)
        assertFalse(lens.active())
        assertEquals(0, exits)
        assertFalse(lens.present(page))
        time += 30_000
        val last = page.copy(index = 2)
        assertFalse(lens.present(last))
        val next = Any()
        lens.attach(next)
        lens.detach(owner, hidden = true)
        assertTrue(lens.active())
        assertEquals(last, current.copy(revision = 0))
        lens.detach(next, hidden = true)
        assertEquals(1, exits)
        assertFalse(lens.active())
        assertFalse(lens.heartbeat(next))
        assertNull(lens.picture("image"))
        assertFalse(lens.active())
    }

    @Test fun onlySleepCoincidentWithHideCanResumeTheSamePaintedDocument() {
        time = 2000
        lens.enable(true)
        lens.attach(owner, "a")
        assertTrue(lens.acknowledge(owner, current.revision))
        lens.detach(owner, hidden = true)
        assertNull(lens.sleepingPage(null))
        assertNull(lens.sleepingPage(3000)) // exit before a later sleep
        assertNull(lens.sleepingPage(100))
        time += 60_000
        assertEquals("a", lens.sleepingPage(2300))
        assertEquals("a", lens.sleepingPage(1700))
        assertFalse(lens.resumed("a"))
        val next = Any()
        lens.attach(next, "a")
        assertNull(lens.sleepingPage(2000))
        assertFalse(lens.resumed("a"))
        assertFalse(lens.acknowledge(owner, current.revision))
        assertTrue(lens.acknowledge(next, current.revision))
        assertTrue(lens.resumed("a"))
        assertFalse(lens.resumed("other"))
        time += 3501
        assertFalse(lens.resumed("a"))
        lens.detach(next, hidden = true)
        assertNull(lens.sleepingPage(time))
    }

    @Test fun missingPageIdentityUnpaintedPagesTunnelLossAndDisconnectCannotArmWake() {
        lens.enable(true)
        lens.attach(owner)
        lens.acknowledge(owner, current.revision)
        lens.detach(owner, hidden = true)
        assertNull(lens.sleepingPage(time))
        lens.attach(owner, "a")
        lens.detach(owner, hidden = true)
        assertNull(lens.sleepingPage(time))
        lens.attach(owner, "a")
        lens.acknowledge(owner, current.revision)
        lens.detach(owner)
        assertNull(lens.sleepingPage(time))
        lens.attach(owner, "a")
        lens.acknowledge(owner, current.revision)
        lens.detach(owner, hidden = true)
        lens.clear()
        assertNull(lens.sleepingPage(time))
    }

    @Test fun lostBeforeFirstPaintAndRejectedGestureCanRecover() {
        lens.enable(true)
        lens.attach(owner)
        lens.present(page)
        val rev = current.revision
        assertTrue(lens.active())
        time += 3501
        assertFalse(lens.active())
        assertEquals(rev, current.revision)
        lens.attach(owner)
        assertTrue(lens.acknowledge(owner, rev))
        assertTrue(lens.active())
        assertFalse(lens.step(owner, rev, "next"))
        lens.onPage = { _, _ -> true }
        assertTrue(lens.step(owner, rev, "next"))
    }

    @Test fun previousConnectionCannotTakeOverOrTurnNewAnswer() {
        lens.enable(true)
        lens.attach(owner)
        assertTrue(lens.present(page))
        val old = current.revision
        assertTrue(lens.acknowledge(owner, old))
        val next = Any()
        lens.attach(next)
        lens.detach(owner)
        assertFalse(lens.heartbeat(owner))
        assertFalse(lens.step(next, old, "next"))
        assertFalse(lens.step(owner, old, "next"))
        lens.present(page.copy(turn = "two"))
        assertFalse(lens.acknowledge(next, old))
        assertFalse(lens.step(next, old, "next"))
        assertTrue(lens.active())
    }

    @Test fun onlyOnceForPaintedPageAndNeverForVoiceApproval() {
        var calls = 0
        lens.onPage = { f, cmd -> calls++; assertEquals("one", f.turn); assertEquals("next", cmd); true }
        lens.enable(true)
        lens.attach(owner)
        lens.present(page)
        val rev = current.revision
        assertFalse(lens.step(owner, rev, "next"))
        lens.acknowledge(owner, rev)
        assertFalse(lens.step(owner, rev, "prev"))
        assertFalse(lens.step(owner, rev, "approve"))
        assertTrue(lens.step(owner, rev, "next"))
        time += 300
        assertFalse(lens.step(owner, rev, "next"))
        lens.present(page.copy(mode = "ask"))
        lens.acknowledge(owner, current.revision)
        assertFalse(lens.step(owner, current.revision, "next"))
        assertEquals(1, calls)
    }

    @Test fun interruptRequiresCurrentVisibleInteractionEvenOnSingleAndLastPages() {
        val calls = mutableListOf<String>()
        lens.onInterrupt = { frame -> calls.add(frame.voiceTurn) }
        lens.enable(true)
        lens.attach(owner)
        for (frame in listOf(
            LensFrame("start", turn = "new"), LensFrame("listen", turn = "mic"),
            LensFrame("ask", turn = "reply"), page.copy(mode = "follow", followUpTurn = "next"),
            LensFrame("think", turn = "thinking"), page.copy(mode = "stream"),
            page.copy(count = 1), page.copy(index = 2),
        )) {
            time += 500
            lens.present(frame)
            val revision = current.revision
            assertFalse(lens.step(owner, revision, "interrupt"))
            assertTrue(lens.acknowledge(owner, revision))
            assertFalse(lens.step(Any(), revision, "interrupt"))
            assertFalse(lens.step(owner, revision - 1, "interrupt"))
            assertTrue(lens.step(owner, revision, "interrupt"))
            assertFalse(lens.step(owner, revision, "interrupt"))
        }
        assertEquals(listOf("new", "mic", "reply", "next", "thinking", "one", "one", "one"), calls)
        for (mode in listOf("home", "read", "notice", "image", "guide-read")) {
            lens.present(page.copy(mode = mode))
            lens.acknowledge(owner, current.revision)
            assertFalse(lens.step(owner, current.revision, "interrupt"))
        }
    }

    @Test fun followUpStopsTheMicNotTheOldDocumentAndStaleInputCannotStopANewTurn() {
        val follow = page.copy(mode = "follow", followUpTurn = "next")
        assertFalse(follow.matchesVoice("one", JarvisPhase.RECORDING))
        assertTrue(follow.matchesVoice("next", JarvisPhase.RECORDING))
        assertFalse(follow.matchesVoice("next", JarvisPhase.THINKING))
        assertFalse(page.matchesVoice("next", JarvisPhase.SPEAKING))
        assertFalse(page.matchesVoice("one", JarvisPhase.RECORDING))
        assertFalse(page.matchesVoice("one", JarvisPhase.IDLE))
        assertTrue(page.matchesVoice("one", JarvisPhase.SPEAKING))
        val thinking = LensFrame("think", turn = "one")
        assertTrue(thinking.matchesVoice("one", JarvisPhase.THINKING))
        assertFalse(thinking.matchesVoice("next", JarvisPhase.THINKING))
    }

    @Test fun backSurvivesAnInFlightClockTickButNeverCrossesTurnsOrPhases() {
        lens.enable(true)
        lens.attach(owner)
        lens.onInterrupt = { true }
        val listen = LensFrame("listen", "00:01", turn = "one")
        lens.present(listen)
        val first = current.revision
        lens.acknowledge(owner, first)
        lens.present(listen.copy(text = "00:02"))
        assertTrue(lens.step(owner, first, "interrupt"))
        val tick = current.revision
        lens.acknowledge(owner, tick)
        lens.present(LensFrame("think", turn = "one"))
        assertFalse(lens.step(owner, tick, "interrupt"))
        lens.present(listen.copy(turn = "another"))
        assertFalse(lens.step(owner, tick, "interrupt"))
        lens.detach(owner)
        assertFalse(lens.step(owner, tick, "interrupt"))
    }

    @Test fun onlyMatchingImageAckReleasesRequestAndMostRecentDocumentSurvives() = runBlocking {
        lens.enable(true)
        lens.attach(owner)
        lens.present(page)
        val first = lens.picture("a")!!
        val stale = current.revision
        val next = lens.picture("b")!!
        assertFalse(first.await())
        lens.restorePicture(first)
        assertFalse(lens.acknowledge(owner, stale))
        assertFalse(next.isCompleted)
        assertEquals("b", current.picture)
        assertTrue(lens.acknowledge(owner, current.revision))
        assertTrue(next.await())
        lens.present(page.copy(mode = "read"))
        lens.restorePicture(next)
        assertEquals("read", current.mode)
        assertEquals(600 to 300, imageSize(1200, 600, true))
        assertEquals(300 to 600, imageSize(600, 1200, true))
        val interrupted = lens.picture("c")!!
        lens.clear()
        lens.restorePicture(interrupted)
        assertFalse(interrupted.await())
        assertEquals("home", current.mode)
        assertNull(current.picture)
    }
}
