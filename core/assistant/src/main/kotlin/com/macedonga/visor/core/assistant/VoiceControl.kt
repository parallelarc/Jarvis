package com.macedonga.visor.core.assistant

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

internal data class RemoteOperation(
    val request: String,
    val action: String,
    val turn: String = "",
    val partial: Boolean = false,
    val restart: Boolean = false,
) {
    companion object {
        fun parse(json: JSONObject): RemoteOperation {
            require(json.getString("type") == "control.request")
            val request = json.getString("requestId")
            require(request.matches(Regex("[a-zA-Z0-9_-]{8,80}")))
            val action = json.getString("action")
            require(action in setOf("status", "start", "submit", "cancel", "interrupt"))
            val turn = json.optString("turnId", "")
            require(turn.isNotEmpty() == (action in setOf("submit", "cancel", "interrupt")))
            require(turn.isEmpty() || turn.matches(Regex("[a-zA-Z0-9_-]{8,80}")))
            require(!json.has("partial") || action == "submit" && json.get("partial") is Boolean)
            require(!json.has("restart") || action == "interrupt" && json.get("restart") is Boolean)
            return RemoteOperation(request, action, turn, json.optBoolean("partial"), json.optBoolean("restart"))
        }
    }
}

internal val LabReport.controlPhase: String get() = when (phase) {
    LabPhase.READY -> "idle"
    LabPhase.CONNECT -> "connecting"
    LabPhase.UPLOAD -> when {
        submitting -> "submitting"
        inputEnded -> "stalled"
        sentMs < 400 -> "connecting"
        else -> "recording"
    }
    LabPhase.THINK -> "thinking"
    LabPhase.PLAY -> "playing"
    LabPhase.SENT -> "sent"
    LabPhase.INTERRUPTED -> "cancelled"
    LabPhase.ERROR -> "error"
}

internal data class ControlReceipt(val code: String, val state: LabReport) {
    fun json(id: String, connected: Boolean): JSONObject {
        val lost = code == "READY" && !connected
        val status = JSONObject().put("phase", state.controlPhase).put("turnId", state.buttonId)
            .put("source", state.source.name.lowercase()).put("sentMs", state.sentMs)
            .put("error", state.error).put("connected", connected)
        return JSONObject().put("type", "control.result").put("requestId", id)
            .put("code", if (lost) "LINK_LOST" else code).put("state", status)
    }
}

/** The deduplication table survives transport reconnects. Never cache a transcript or audio. */
internal class RemoteCommands(
    private val turns: ButtonTurns,
    private val start: () -> String,
) {
    private data class Entry(val operation: RemoteOperation, val receipt: CompletableDeferred<ControlReceipt>)
    private val recent = LinkedHashMap<String, Entry>()

    private fun receipt(code: String, report: LabReport = turns.state.value) =
        ControlReceipt(code, LabReport(phase = report.phase, buttonId = report.buttonId, source = report.source,
            sentMs = report.sentMs, inputEnded = report.inputEnded, submitting = report.submitting, error = report.error))

    suspend fun execute(command: RemoteOperation, issuedAt: Long): ControlReceipt {
        if (issuedAt !in (System.currentTimeMillis() - 15_000)..(System.currentTimeMillis() + 3_000)) return receipt("EXPIRED")
        if (command.action == "status") return receipt("OK")
        val entry = Entry(command, CompletableDeferred())
        val previous = synchronized(recent) {
            recent[command.request] ?: run {
                if (recent.size >= 256) {
                    val oldest = recent.entries.firstOrNull { it.value.receipt.isCompleted } ?: return receipt("BUSY")
                    recent.remove(oldest.key)
                }
                recent[command.request] = entry
                null
            }
        }
        if (previous != null) {
            if (previous.operation != command) return receipt("ID_CONFLICT")
            val original = previous.receipt.await()
            val now = turns.state.value
            if (original.code == "READY" && (now.buttonId != original.state.buttonId || now.controlPhase != "recording")) {
                return receipt("STALE")
            }
            return original
        }
        try {
            val result = when (command.action) {
                "start" -> begin()
                "submit" -> receipt(turns.action(command.turn, if (command.partial) ButtonAction.SEND_PARTIAL else ButtonAction.SEND))
                "cancel" -> receipt(turns.action(command.turn, ButtonAction.CANCEL))
                "interrupt" -> {
                    val code = turns.action(command.turn, ButtonAction.INTERRUPT)
                    if (code != "INTERRUPTED") receipt(code)
                    else if (withTimeoutOrNull(2_500) { turns.join(command.turn); true } != true) receipt("STOP_TIMEOUT")
                    else if (command.restart) begin(command.turn) else receipt(code)
                }
                else -> receipt("CONTROL")
            }
            entry.receipt.complete(result)
            return result
        } finally {
            if (!entry.receipt.isCompleted) entry.receipt.complete(receipt("UNKNOWN"))
        }
    }

    private suspend fun begin(after: String? = null): ControlReceipt {
        currentCoroutineContext().ensureActive()
        val id = synchronized(turns) {
            if (after != null && turns.state.value.buttonId != after) return receipt("STALE")
            val result = start()
            if (result != "STARTING") return receipt(result)
            turns.state.value.buttonId
        }
        val state = withTimeoutOrNull(13_500) {
            turns.state.first { it.buttonId != id || it.controlPhase != "connecting" }
        }
        if (state == null) {
            turns.action(id, ButtonAction.CANCEL)
            return receipt("AUDIO_TIMEOUT")
        }
        return when {
            state.buttonId != id -> receipt("STALE")
            state.controlPhase == "recording" && state.source == ButtonSource.GLASSES -> receipt("READY", state)
            else -> receipt(state.error.ifEmpty { "NOT_RECORDING" }, state)
        }
    }
}

/** An opt-in, idle WebSocket. Only a live authenticated command can request a glasses turn. */
class VoiceControl internal constructor(
    private val lab: LabVoice,
    private val commands: RemoteCommands,
    private val connected: () -> Boolean,
) {
    private val wanted = MutableStateFlow(false)
    val enabled = wanted.asStateFlow()
    private val connection = MutableStateFlow("OFF")
    val status = connection.asStateFlow()

    fun enable(on: Boolean) { wanted.value = on && lab.available }

    internal fun attach(scope: CoroutineScope) {
        scope.launch(Dispatchers.IO) {
            try {
                combine(wanted, lab.route) { on, route -> route.takeIf { on } }.collectLatest { route ->
                    if (route == null) {
                        connection.value = "OFF"
                        return@collectLatest
                    }
                    var retry = 1_000L
                    while (isActive) {
                        val transport = LabTransport(lab.destination(route), "phone-control")
                        try {
                            connection.value = "CONNECTING"
                            val socket = transport.connect()
                            retry = 1_000L
                            connection.value = "ONLINE"
                            coroutineScope {
                                try {
                                    for (raw in transport.responses) {
                                        check(raw is String) { "CONTROL" }
                                        val json = JSONObject(raw)
                                        val op = RemoteOperation.parse(json)
                                        val issued = json.getLong("issuedAt")
                                        launch {
                                            val result = commands.execute(op, issued)
                                            check(socket.send(result.json(op.request, connected()).toString())) { "CONTROL" }
                                        }
                                    }
                                    throw IOException("OFFLINE")
                                } finally {
                                    transport.close(false)
                                }
                            }
                        } catch (_: TimeoutCancellationException) {
                            connection.value = "TIMEOUT"
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            connection.value = e.message?.takeIf { it in setOf("AUTH", "WIFI", "MESH", "MESH_IP", "MESH_VPN", "MESH_ROUTE", "USB", "TLS", "CONTROL") } ?: "OFFLINE"
                        } finally {
                            transport.close(false)
                        }
                        delay(retry)
                        retry = (retry * 2).coerceAtMost(30_000)
                    }
                }
            } finally {
                connection.value = "OFF"
            }
        }
    }
}
