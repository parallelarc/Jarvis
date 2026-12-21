package com.macedonga.visor.core.media

import android.util.Log
import com.macedonga.visor.core.connection.GlassesConnection
import com.macedonga.visor.core.session.LinkState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

const val SVC_HN_SCREENCAST_MANAGER = 23464
const val SVC_HN_SCREENCAST = 23463

// The MobileConfig switch the glasses check before they run the screencast service.
const val SCREENCAST_FLAG = "hn_demos.enable_hn_screencast"

enum class ScreencastPhase { IDLE, STARTING, LIVE, FAILED }

enum class MirrorStep { PREPARE, GROUP, JOIN, SESSION, OPEN, CONFIGURE, FRAME }

enum class ScreencastFault { NOT_CONNECTED, NOT_READ, NO_FLAG, FLAG_NOT_SENT, NEEDS_RESTART, NO_WIFI, NO_ANSWER, NO_FRAME, ASLEEP, GLASSES_TIMEOUT, UNKNOWN }

data class ScreencastState(
    val phase: ScreencastPhase = ScreencastPhase.IDLE,
    val fault: ScreencastFault? = null,
    val detail: String = "",
    val step: MirrorStep = MirrorStep.PREPARE,
)

/** One whole H.264 frame, its parameter sets in band. [flags] are MediaCodec's: key frame, codec config. */
class ScreencastFrame(val timestampMs: Long, val flags: Int, val data: ByteArray) {
    val key get() = flags and FLAG_KEY != 0
    val config get() = flags and FLAG_CONFIG != 0

    companion object {
        const val FLAG_KEY = 1
        const val FLAG_CONFIG = 2
    }
}

/**
 * The Display's own screen, streamed to the phone on svc23463 and driven on svc23464, over Wi-Fi as the Meta app runs
 * it: the manager opened and answered, then the encoder settings and their answer, then the frames opened. The service
 * is started by the glasses' init on the MobileConfig switch's sysprop, so a new switch needs the glasses restarted.
 */
class Screencast(private val connection: GlassesConnection, private val config: GlassesConfig, private val live: LiveStream) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(ScreencastState())
    val state: StateFlow<ScreencastState> = _state.asStateFlow()

    private val _frames = MutableSharedFlow<ScreencastFrame>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val frames: SharedFlow<ScreencastFrame> = _frames.asSharedFlow()

    private var job: Job? = null
    private var generation = 0L

    /** A stopped run finishes tearing down Wi-Fi before its replacement can start. */
    @Synchronized
    fun start() {
        val phase = state.value.phase
        if (phase == ScreencastPhase.STARTING || phase == ScreencastPhase.LIVE) return
        val attempt = ++generation
        _state.value = ScreencastState(ScreencastPhase.STARTING)
        val previous = job
        val waited = previous?.isCompleted == false
        job = scope.launch {
            previous?.join()
            if (waited) withTimeoutOrNull(20_000) { connection.state.first { it.link == LinkState.READY } }
            try {
                run(attempt)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.i(TAG, "mirror stopped ${e.javaClass.simpleName}")
                change(attempt) { it.copy(phase = ScreencastPhase.FAILED, fault = ScreencastFault.UNKNOWN) }
            }
        }
    }

    @Synchronized
    fun stop() {
        generation++
        job?.cancel()
        _state.value = ScreencastState()
    }

    @Synchronized
    private fun change(attempt: Long, transform: (ScreencastState) -> ScreencastState) {
        if (generation == attempt) _state.value = transform(state.value)
    }

    private suspend fun run(attempt: Long) {
        fun fail(fault: ScreencastFault, detail: String = "") {
            change(attempt) { it.copy(phase = ScreencastPhase.FAILED, fault = fault, detail = detail) }
        }
        fun at(step: MirrorStep) = change(attempt) { it.copy(step = step) }
        if (connection.state.value.link != LinkState.READY) return fail(ScreencastFault.NOT_CONNECTED)
        if (config.state.value.params.isEmpty() && !config.readNow()) return fail(ScreencastFault.NOT_READ)
        val cfg = config.state.value
        if (SCREENCAST_FLAG !in cfg.params) return fail(ScreencastFault.NO_FLAG)
        if (cfg.values[SCREENCAST_FLAG] != true) {
            config.send(mapOf(SCREENCAST_FLAG to true))?.let { return fail(ScreencastFault.FLAG_NOT_SENT, it) }
            return fail(ScreencastFault.NEEDS_RESTART)
        }
        val why = live.overWifi(step = { step ->
            at(when (step) {
                LiveStream.TransferStep.GROUP -> MirrorStep.GROUP
                LiveStream.TransferStep.JOIN -> MirrorStep.JOIN
                LiveStream.TransferStep.SESSION -> MirrorStep.SESSION
            })
        }) { mux ->
            val stream = MirrorStream(
                live.wifiData, live.wifiErrors, live.wifiLost, mux::sendOnService,
                step = ::at,
                frame = { _frames.tryEmit(it) },
                live = { change(attempt) { it.copy(phase = ScreencastPhase.LIVE) } },
            )
            fail(stream.run())
            null
        }
        if (why != null) fail(ScreencastFault.NO_WIFI, why)
    }

    private companion object { const val TAG = "JarvisDisplay" }
}
