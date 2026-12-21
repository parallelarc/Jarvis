package com.macedonga.visor.core.assistant

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class RemoteCommandsTest {
    private val start = RemoteOperation("new-start-01", "start")
    private suspend fun RemoteCommands.run(op: RemoteOperation) = execute(op, System.currentTimeMillis())

    @Test fun aReceiptNeedsGlassesAudioAndRetriesShareOneStart() = runBlocking {
        withTimeout(5_000) {
            val turns = ButtonTurns()
            turns.attach(this)
            val audio = CompletableDeferred<Unit>()
            val attempts = AtomicInteger()
            val remote = RemoteCommands(turns) {
                attempts.incrementAndGet()
                turns.start(ButtonSource.GLASSES, null) { t ->
                    t.update { it.copy(phase = LabPhase.UPLOAD, sentMs = 360, transcript = "private") }
                    audio.await()
                    t.update { it.copy(sentMs = 400) }
                    awaitCancellation()
                }
            }
            val results = List(12) { async(Dispatchers.Default) { remote.run(start) } }
            val before = turns.state.first { it.sentMs == 360 }
            assertFalse(results.any { it.isCompleted })
            val status = remote.run(RemoteOperation("look-001", "status"))
            assertEquals("connecting", status.state.controlPhase)
            assertTrue(status.state.transcript.isEmpty())
            assertEquals("ID_CONFLICT", remote.run(start.copy(action = "cancel", turn = before.buttonId)).code)
            audio.complete(Unit)
            assertTrue(results.awaitAll().all { it.code == "READY" && it.state.buttonId == before.buttonId })
            assertEquals(1, attempts.get())
            assertEquals("CANCELLED", remote.run(RemoteOperation("stop-001", "cancel", before.buttonId)).code)
            turns.join()
            assertEquals("STALE", remote.run(start).code)
            assertEquals(1, attempts.get())
        }
    }

    @Test fun onlyOneSubmissionAcrossRemoteAndPhone() = runBlocking {
        withTimeout(5_000) {
            val turns = ButtonTurns()
            turns.attach(this)
            val count = AtomicInteger()
            val remote = RemoteCommands(turns) {
                turns.start(ButtonSource.GLASSES, null) { t ->
                    t.update { it.copy(phase = LabPhase.UPLOAD, sentMs = 800) }
                    t.submit.await()
                    count.incrementAndGet()
                    t.update { it.copy(phase = LabPhase.SENT) }
                }
            }
            val id = remote.run(start).state.buttonId
            val action = RemoteOperation("submit-01", "submit", id)
            val mac = async(Dispatchers.Default) { remote.run(action) }
            val phone = async(Dispatchers.Default) { turns.action(id, ButtonAction.SEND) }
            assertEquals(1, listOf(mac.await().code, phone.await()).count { it == "SUBMITTING" })
            turns.join()
            assertEquals(mac.await(), remote.run(action))
            assertEquals(1, count.get())
        }
    }

    @Test fun interruptWaitsForReleaseAndIgnoresOldFrames() = runBlocking {
        withTimeout(5_000) {
            val turns = ButtonTurns()
            turns.attach(this)
            val old = CompletableDeferred<ButtonTurn>()
            val released = CompletableDeferred<Unit>()
            turns.start(ButtonSource.GLASSES, null) { t ->
                t.update { it.copy(phase = LabPhase.PLAY) }
                old.complete(t)
                try { awaitCancellation() } finally { released.complete(Unit) }
            }
            val first = old.await()
            val remote = RemoteCommands(turns) {
                assertTrue(released.isCompleted)
                turns.start(ButtonSource.GLASSES, null) { t ->
                    t.update { it.copy(phase = LabPhase.UPLOAD, sentMs = 640) }
                    awaitCancellation()
                }
            }
            val next = remote.run(RemoteOperation("interrupt-01", "interrupt", first.id, restart = true))
            assertEquals("READY", next.code)
            assertNotEquals(first.id, next.state.buttonId)
            first.update { it.copy(phase = LabPhase.PLAY, answer = "late") }
            assertEquals("STALE", remote.run(RemoteOperation("submit-01", "submit", first.id)).code)
            assertEquals("recording", turns.state.value.controlPhase)
            assertEquals("", turns.state.value.answer)
            turns.stop(null)
            turns.join()
        }
    }

    @Test fun noReadinessForExpiredBlockedOrSilentAudio() = runBlocking {
        withTimeout(5_000) {
            val turns = ButtonTurns()
            val remote = RemoteCommands(turns) { turns.start(ButtonSource.GLASSES, null) { error("NO_AUDIO") } }
            assertEquals("EXPIRED", remote.execute(start, 0).code)
            assertEquals("SERVICE_STOPPED", remote.run(start).code)
            turns.attach(this)
            val silent = remote.run(start.copy(request = "silent001"))
            assertEquals("NO_AUDIO", silent.code)
            assertEquals("error", silent.state.controlPhase)
            turns.join()
            val denied = RemoteCommands(turns) { "MIC_NOT_REGISTERED" }
            assertEquals("MIC_NOT_REGISTERED", denied.run(start).code)
        }
    }

    @Test fun deadSocketReleasesStalledCaptureWithoutSubmitting() = runBlocking {
        val failure = CompletableDeferred<String>()
        val submit = CompletableDeferred<Unit>()
        val error = runCatching {
            withTimeout(3_000) {
                awaitButtonSubmit(submit, listen = { it(ShortArray(6400) { 1 }) },
                    onAudio = { _, _ -> }, onStopped = { failure.complete("DISCONNECTED") }, disconnected = failure)
            }
        }.exceptionOrNull()
        assertEquals("DISCONNECTED", error?.message)
        assertFalse(submit.isCompleted)
    }
}
