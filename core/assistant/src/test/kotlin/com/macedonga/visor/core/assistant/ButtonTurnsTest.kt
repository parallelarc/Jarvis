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

class ButtonTurnsTest {
    @Test fun backgroundingDuringConnectAndUploadKeepsGlassesAndCommitsOnce() = runBlocking {
        val turns = ButtonTurns()
        turns.attach(this)
        val gate = CompletableDeferred<Unit>()
        val submitted = AtomicInteger()
        turns.start(ButtonSource.GLASSES, null) { turn ->
            gate.await()
            turn.update { it.copy(phase = LabPhase.UPLOAD, sentMs = 460) }
            turn.submit.await()
            submitted.incrementAndGet()
            turn.update { it.copy(phase = LabPhase.SENT, submitting = false) }
        }
        val id = turns.state.value.buttonId
        turns.backgrounded()
        assertEquals("NOT_READY", turns.action(id, ButtonAction.SEND))
        assertEquals("BUSY", turns.start(ButtonSource.PHONE, null) { fail() })
        gate.complete(Unit)
        val seen = withTimeout(2_000) { turns.state.first { it.phase == LabPhase.UPLOAD } }
        turns.backgrounded()
        assertEquals(seen, turns.state.value)
        val results = List(16) { async(Dispatchers.Default) { turns.action(id, ButtonAction.SEND) } }.awaitAll()
        turns.join()
        assertEquals(1, results.count { it == "SUBMITTING" })
        assertEquals(1, submitted.get())
        assertEquals(LabPhase.SENT, turns.state.value.phase)
    }

    @Test fun notificationCannotSubmitBeforeTheFullLeadIn() = runBlocking {
        val turns = ButtonTurns()
        turns.attach(this)
        val captured = CompletableDeferred<ButtonTurn>()
        turns.start(ButtonSource.GLASSES, null) { turn ->
            turn.update { it.copy(phase = LabPhase.UPLOAD, sentMs = 399) }
            captured.complete(turn)
            awaitCancellation()
        }
        val turn = captured.await()
        assertEquals("NOT_READY", turns.action(turn.id, ButtonAction.SEND))
        turn.update { it.copy(inputEnded = true) }
        assertEquals("NOT_READY", turns.action(turn.id, ButtonAction.SEND_PARTIAL))
        assertFalse(turn.submit.isCompleted)
        assertEquals("CANCELLED", turns.action(turn.id, ButtonAction.CANCEL))
        turns.join()
        assertEquals(LabPhase.INTERRUPTED, turns.state.value.phase)
    }

    @Test fun staleButtonsCannotCancelOrSubmitAnotherTurn() = runBlocking {
        val turns = ButtonTurns()
        turns.attach(this)
        val original = CompletableDeferred<ButtonTurn>()
        turns.start(ButtonSource.GLASSES, null) { original.complete(it); awaitCancellation() }
        val old = original.await()
        assertEquals("CANCELLED", turns.action(old.id, ButtonAction.CANCEL))
        turns.join()
        assertFalse(old.submit.isCompleted)
        turns.start(ButtonSource.GLASSES, null) { turn ->
            turn.update { it.copy(phase = LabPhase.UPLOAD) }
            awaitCancellation()
        }
        val fresh = withTimeout(2_000) { turns.state.first { it.phase == LabPhase.UPLOAD } }
        assertNotEquals(old.id, fresh.buttonId)
        for (action in ButtonAction.entries) assertEquals("STALE", turns.action(old.id, action))
        old.update { it.copy(phase = LabPhase.ERROR) }
        assertEquals(fresh, turns.state.value)
        turns.stop("LINK_LOST")
        turns.join()
        assertEquals("LINK_LOST", turns.state.value.error)
        assertFalse(turns.state.value.buttonActive)
    }

    @Test fun interruptedInputNeedsExplicitPartialSendAndCannotBeRecalled() = runBlocking {
        val turns = ButtonTurns()
        turns.attach(this)
        val release = CompletableDeferred<Unit>()
        turns.start(ButtonSource.GLASSES, null) { t ->
            t.update { it.copy(phase = LabPhase.UPLOAD, inputEnded = true, sentMs = 59720) }
            t.submit.await()
            release.await()
            t.update { it.copy(phase = LabPhase.SENT, submitting = false) }
        }
        val id = withTimeout(2_000) { turns.state.first { it.inputEnded } }.buttonId
        assertEquals("INPUT_CHANGED", turns.action(id, ButtonAction.SEND))
        turns.backgrounded()
        assertEquals("SUBMITTING", turns.action(id, ButtonAction.SEND_PARTIAL))
        assertEquals("TOO_LATE", turns.action(id, ButtonAction.CANCEL))
        assertEquals("ALREADY_SUBMITTED", turns.action(id, ButtonAction.SEND_PARTIAL))
        release.complete(Unit)
        turns.join()
        assertEquals(59720, turns.state.value.sentMs)
    }

    @Test fun serviceExitAndPhoneBackgroundDiscardWithoutSubmitting() = runBlocking {
        val turns = ButtonTurns()
        assertEquals("SERVICE_STOPPED", turns.start(ButtonSource.GLASSES, null) { fail() })
        turns.attach(this)
        for (source in ButtonSource.entries) {
            val started = CompletableDeferred<ButtonTurn>()
            turns.start(source, null) { turn ->
                turn.update { it.copy(phase = LabPhase.UPLOAD) }
                started.complete(turn)
                awaitCancellation()
            }
            val turn = started.await()
            if (source == ButtonSource.PHONE) turns.backgrounded() else turns.detach(this)
            turns.join()
            assertFalse(turn.submit.isCompleted)
            assertFalse(turns.state.value.buttonActive)
            turns.attach(this)
        }
        assertEquals("NO_HEADSET", turns.start(ButtonSource.GLASSES, "NO_HEADSET") { fail() })
        assertEquals("NO_HEADSET", turns.state.value.error)
    }
}
