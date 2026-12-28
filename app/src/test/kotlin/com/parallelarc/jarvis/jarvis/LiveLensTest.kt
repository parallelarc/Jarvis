package com.parallelarc.jarvis.jarvis

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveLensTest {
    private var time = 0L
    private val lens = LiveLens().apply { now = { time } }
    private val owner = Any()
    private val page = LensFrame("speak", "测试", 0, 3, "one")
    private val current get() = lens.frames.value

    @Test fun noBrowserKeepsNativePresentationAndAttachOnlyGetsCurrentPage() {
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

    @Test fun tunnelResetDefersOnlyTheLatestUnseenPageButExplicitExitDoesNot() {
        lens.enable(true)
        lens.attach(owner)
        lens.detach(owner)
        assertFalse(lens.present(page))
        val first = current.revision
        assertEquals(3500L, lens.remainingLease())
        time += 1000
        lens.present(page.copy(index = 1))
        assertEquals(2500L, lens.remainingLease())
        time += 2500
        assertFalse(lens.pending(first))
        assertTrue(lens.pending(current.revision))
        lens.attach(owner)
        lens.acknowledge(owner, current.revision)
        lens.detach(owner, hidden = true)
        assertFalse(lens.pending(current.revision))
        assertEquals(0L, lens.remainingLease())
    }

    @Test fun lostBeforeFirstPaintAndRejectedGestureCanRecover() {
        lens.enable(true)
        lens.attach(owner)
        lens.present(page)
        val rev = current.revision
        assertTrue(lens.pending(rev))
        assertEquals(3500L, lens.remainingLease())
        time += 3501
        assertEquals(0L, lens.remainingLease())
        assertTrue(lens.pending(rev))
        lens.attach(owner)
        assertTrue(lens.acknowledge(owner, rev))
        assertFalse(lens.pending(rev))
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
