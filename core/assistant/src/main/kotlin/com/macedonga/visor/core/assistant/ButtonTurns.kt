package com.macedonga.visor.core.assistant

import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Every action names the recording it was drawn for. An old Stop can never start a microphone. */
enum class ButtonAction { SEND, SEND_PARTIAL, CANCEL, INTERRUPT }

val LabReport.buttonActive: Boolean
    get() = buttonId.isNotEmpty() && (phase == LabPhase.CONNECT || phase == LabPhase.UPLOAD ||
        phase == LabPhase.THINK || phase == LabPhase.PLAY)

internal class ButtonTurn(
    val id: String,
    val session: String,
    val source: ButtonSource,
    val update: ((LabReport) -> LabReport) -> Unit,
) {
    val submit = CompletableDeferred<Unit>()
}

/** The foreground service owns the worker. The screen and notification are interchangeable observers. */
internal class ButtonTurns {
    private var service: CoroutineScope? = null
    private var worker: Job? = null
    private var current: ButtonTurn? = null
    private var session = UUID.randomUUID().toString()
    private val latest = MutableStateFlow(LabReport())
    val state = latest.asStateFlow()

    @Synchronized fun attach(scope: CoroutineScope) {
        if (service !== scope) {
            stop("SERVICE_STOPPED")
            service = scope
        }
    }

    @Synchronized fun detach(scope: CoroutineScope) {
        if (service !== scope) return
        service = null
        stop("SERVICE_STOPPED")
    }

    @Synchronized fun start(source: ButtonSource, unavailable: String?, run: suspend (ButtonTurn) -> Unit): String {
        if (worker?.isCompleted == false) return "BUSY"
        val scope = service
        if (scope == null || !scope.isActive || unavailable != null) {
            val reason = unavailable ?: "SERVICE_STOPPED"
            latest.value = LabReport(phase = LabPhase.ERROR, error = reason, source = source)
            return reason
        }
        val id = UUID.randomUUID().toString()
        val turn = ButtonTurn(id, session, source) { change -> publish(id, change) }
        current = turn
        latest.value = LabReport(buttonId = id, source = source, phase = LabPhase.CONNECT)
        val task = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                run(turn)
            } catch (_: TimeoutCancellationException) {
                fail(id, "AUDIO_TIMEOUT")
            } catch (e: CancellationException) {
                fail(id, "SERVICE_STOPPED")
                throw e
            } catch (e: Exception) {
                fail(id, e.message?.takeIf { it.matches(Regex("[A-Z_]{1,40}")) } ?: "AUDIO_OR_NETWORK")
            }
        }
        worker = task
        task.invokeOnCompletion { finished(id) }
        task.start()
        return "STARTING"
    }

    @Synchronized private fun publish(id: String, change: (LabReport) -> LabReport) {
        if (current?.id == id) latest.value = change(latest.value)
    }

    @Synchronized private fun fail(id: String, reason: String) {
        publish(id) { it.copy(phase = LabPhase.ERROR, error = reason, submitting = false) }
    }

    @Synchronized private fun finished(id: String) {
        if (current?.id != id) return
        if (latest.value.buttonActive) fail(id, "SERVICE_STOPPED")
        current = null
    }

    @Synchronized fun action(id: String, action: ButtonAction): String {
        val report = latest.value
        if (id.isEmpty() || id != report.buttonId) return "STALE"
        val turn = current ?: return "ENDED"
        if (turn.id != id || !report.buttonActive) return "ENDED"
        return when (action) {
            ButtonAction.SEND, ButtonAction.SEND_PARTIAL -> when {
                turn.submit.isCompleted -> "ALREADY_SUBMITTED"
                report.phase != LabPhase.UPLOAD || report.sentMs < 400 -> "NOT_READY"
                report.inputEnded != (action == ButtonAction.SEND_PARTIAL) -> "INPUT_CHANGED"
                else -> {
                    latest.value = report.copy(submitting = true)
                    turn.submit.complete(Unit)
                    "SUBMITTING"
                }
            }
            ButtonAction.CANCEL -> {
                if (turn.submit.isCompleted || report.phase == LabPhase.THINK || report.phase == LabPhase.PLAY) return "TOO_LATE"
                stop(null)
                "CANCELLED"
            }
            ButtonAction.INTERRUPT -> {
                if (report.phase != LabPhase.PLAY && report.phase != LabPhase.THINK) return "NOT_PLAYING"
                stop(null)
                "INTERRUPTED"
            }
        }
    }

    /** A phone mic is a foreground-only choice. Bluetooth audio arrives as data on the connected-device link. */
    @Synchronized fun backgrounded() {
        val report = latest.value
        if (report.source == ButtonSource.PHONE) action(report.buttonId, ButtonAction.CANCEL)
    }

    @Synchronized fun stop(reason: String?) {
        if (current == null) return
        current = null // drop callbacks, including a decoder tail released while cancellation is in flight
        session = UUID.randomUUID().toString()
        worker?.cancel()
        latest.value = latest.value.copy(
            phase = if (reason == null) LabPhase.INTERRUPTED else LabPhase.ERROR,
            error = reason.orEmpty(), submitting = false, inputEnded = false,
        )
    }

    suspend fun join(expected: String? = null) {
        synchronized(this) { worker.takeIf { expected == null || latest.value.buttonId == expected } }?.join()
    }
}
