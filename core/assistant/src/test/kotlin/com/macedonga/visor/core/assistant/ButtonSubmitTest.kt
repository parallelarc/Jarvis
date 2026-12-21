package com.macedonga.visor.core.assistant

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ButtonSubmitTest {
    @Test fun firmwareStallKeepsWholeRecordingUntilSubmit() = runBlocking {
        val send = CompletableDeferred<Unit>()
        val pending = CompletableDeferred<String>()
        var opens = 0
        var ready = 0
        var bytes = 0
        var submitted = false
        val frames = LabPcmFrames { bytes += it.size }
        val job = launch {
            awaitButtonSubmit(send, listen = { emit ->
                opens++
                // Replay the observed 59.72 s of decoded PCM, plus an unaligned tail.
                repeat(2986) { packet ->
                    emit(ShortArray(320) { if (packet == 19) 1 else 0 })
                }
                emit(shortArrayOf(2, 3, 4))
                throw ButtonStreamEnded("MIC_STALLED")
            }, onAudio = { pcm, first ->
                if (first) ready++
                frames.accept(pcm)
            }, onStopped = {
                frames.finish()
                pending.complete(it)
            })
            frames.finish()
            submitted = true
        }
        withTimeout(5000) {
            assertEquals("MIC_STALLED", pending.await())
            assertFalse(job.isCompleted)
            assertFalse(submitted)
            assertEquals(955520 * 2 + 6, bytes)
            send.complete(Unit)
            job.join()
        }
        assertEquals(1, opens)
        assertEquals(1, ready)
        assertTrue(submitted)
        assertEquals(955520 * 2 + 6, bytes)
    }

    @Test fun discardAfterSourceEndsDoesNotSubmit() = runBlocking {
        val pending = CompletableDeferred<String>()
        var submitted = false
        val job = launch {
            awaitButtonSubmit(CompletableDeferred(), listen = { emit ->
                emit(ShortArray(6400) { 1 })
                throw ButtonStreamEnded("MIC_ENDED")
            }, onAudio = { _, _ -> }, onStopped = { pending.complete(it) })
            submitted = true
        }
        assertEquals("MIC_ENDED", withTimeout(5000) { pending.await() })
        job.cancelAndJoin()
        assertFalse(submitted)
    }

    @Test fun explicitSubmitReleasesInputBeforeReturning() = runBlocking {
        val send = CompletableDeferred<Unit>()
        var released = false
        var pending = false
        withTimeout(5000) {
            awaitButtonSubmit(send, listen = { emit ->
                try {
                    emit(ShortArray(6400) { 1 })
                    awaitCancellation()
                } finally {
                    released = true
                }
            }, onAudio = { _, _ -> send.complete(Unit) }, onStopped = { pending = true })
        }
        assertTrue(released)
        assertFalse(pending)
    }

    @Test fun neverOffersAnEmptyOrMutedRecording() {
        val failure = assertThrows(ButtonStreamEnded::class.java) {
            runBlocking {
                awaitButtonSubmit(CompletableDeferred(), listen = { emit ->
                    emit(ShortArray(9600))
                    throw ButtonStreamEnded("MIC_ENDED")
                }, onAudio = { _, _ -> error("muted") }, onStopped = { error("empty") })
            }
        }
        assertEquals("MIC_ENDED", failure.reason)
    }

    @Test fun networkErrorsAreNotReportedAsAnAvailableRecording() {
        val failure = assertThrows(IllegalStateException::class.java) {
            runBlocking {
                awaitButtonSubmit(CompletableDeferred(), listen = { emit ->
                    emit(ShortArray(6400) { 1 })
                    emit(shortArrayOf(2))
                }, onAudio = { _, first -> if (!first) error("UPLINK_FULL") },
                    onStopped = { error("not available") })
            }
        }
        assertEquals("UPLINK_FULL", failure.message)
    }
}
