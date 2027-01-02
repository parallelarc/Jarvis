package com.parallelarc.jarvis.jarvis

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkNoticeTest {
    @Test fun onlyContinuousLossEscalatesAndRecoveryCancelsOldTimers() = runBlocking {
        withTimeout(5_000) {
            val lost = MutableStateFlow(false)
            val notice = MutableStateFlow(LinkNotice.CLEAR)
            val pending = Channel<Pair<Long, CompletableDeferred<Unit>>>(Channel.UNLIMITED)
            val job = launch {
                lost.reportInterruption(notice) { duration ->
                    val timer = CompletableDeferred<Unit>()
                    pending.send(duration to timer)
                    timer.await()
                }
            }
            lost.value = true
            val short = pending.receive()
            assertEquals(1_800L, short.first)
            assertEquals(LinkNotice.CLEAR, notice.value)
            short.second.complete(Unit)
            val old = pending.receive()
            assertEquals(LinkNotice.RETRYING, notice.value)
            lost.value = false
            notice.first { it == LinkNotice.CLEAR }
            lost.value = true
            val retry = pending.receive()
            old.second.complete(Unit)
            assertEquals(LinkNotice.CLEAR, notice.value)
            retry.second.complete(Unit)
            val prolonged = pending.receive()
            assertEquals(12_000L, retry.first + prolonged.first)
            assertEquals(LinkNotice.RETRYING, notice.value)
            prolonged.second.complete(Unit)
            notice.first { it == LinkNotice.STALLED }
            lost.value = false
            notice.first { it == LinkNotice.CLEAR }
            job.cancelAndJoin()
        }
    }

    @Test fun interruptedPageNeedsCurrentPaintBeforeClearingNotice() {
        val lens = LiveLens().apply { enable(true) }
        val first = Any()
        val rev = lens.frames.value.revision
        lens.attach(first, "page")
        assertTrue(lens.acknowledge(first, rev))
        lens.detach(first)
        val incomplete = Any()
        lens.attach(incomplete, "page")
        assertTrue(lens.pageInterrupted.value)
        assertFalse(lens.acknowledge(incomplete, rev - 1))
        lens.detach(incomplete)
        assertTrue(lens.pageInterrupted.value)
        val restored = Any()
        lens.attach(restored, "page")
        assertFalse(lens.acknowledge(incomplete, rev))
        assertTrue(lens.pageInterrupted.value)
        assertTrue(lens.acknowledge(restored, lens.frames.value.revision))
        assertFalse(lens.pageInterrupted.value)
    }

    @Test fun sleepExitCameraAndSupersededSocketsAreNotFailures() {
        val lens = LiveLens().apply { enable(true) }
        fun visible(): Any = Any().also { owner ->
            lens.attach(owner, "page")
            assertTrue(lens.acknowledge(owner, lens.frames.value.revision))
        }
        val original = visible()
        val next = visible()
        lens.detach(original)
        assertFalse(lens.pageInterrupted.value)
        lens.detach(next, hidden = true)
        assertFalse(lens.pageInterrupted.value)
        val camera = visible()
        lens.expectCamera("turn")
        lens.detach(camera)
        assertFalse(lens.pageInterrupted.value)
        lens.detach(visible())
        assertTrue(lens.pageInterrupted.value)
        val recovered = visible()
        assertFalse(lens.pageInterrupted.value)
        lens.detach(recovered)
        lens.enable(false)
        assertFalse(lens.pageInterrupted.value)
    }
}
