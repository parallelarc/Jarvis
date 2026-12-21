package com.macedonga.visor.core.media

import com.macedonga.visor.core.protocol.Wire
import com.macedonga.visor.core.session.DataXError
import com.macedonga.visor.core.session.ServiceData
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** One Wi-Fi session. Register both collectors before sending, including for an immediate rejection.
 * An accepted configuration is insufficient to go live: wait for the first complete picture. */
internal class MirrorStream(
    private val data: Flow<ServiceData>,
    private val errors: Flow<DataXError>,
    private val lost: StateFlow<Boolean>,
    private val send: suspend (Int, Int, ByteArray) -> Unit,
    private val step: (MirrorStep) -> Unit,
    private val frame: (ScreencastFrame) -> Unit,
    private val live: () -> Unit,
    private val openMs: Long = 3_000,
    private val answerMs: Long = 15_000,
    private val frameMs: Long = 12_000,
    private val drainMs: Long = 300,
) {
    private data class Reply(val accepted: Boolean, val fault: ScreencastFault = ScreencastFault.UNKNOWN)
    private val assembler = MirrorAssembler()
    private val first = CompletableDeferred<Unit>()
    private val ended = CompletableDeferred<ScreencastFault>()
    @Volatile private var answer: CompletableDeferred<Reply>? = null
    @Volatile private var receiving = false

    suspend fun run(): ScreencastFault = coroutineScope {
        val messages = launch(start = CoroutineStart.UNDISPATCHED) { data.collect(::receive) }
        val statuses = launch(start = CoroutineStart.UNDISPATCHED) {
            errors.collect {
                if (it.serviceId == SVC_HN_SCREENCAST_MANAGER || (receiving && it.serviceId == SVC_HN_SCREENCAST)) {
                    when (it.errorId) {
                        0, 0x1000 -> Unit // transport acknowledgements carry no application result
                        0xc001 -> ended.complete(ScreencastFault.NEEDS_RESTART)
                        else -> ended.complete(ScreencastFault.UNKNOWN)
                    }
                }
            }
        }
        val disconnected = launch(start = CoroutineStart.UNDISPATCHED) {
            lost.first { it }
            ended.complete(ScreencastFault.NO_ANSWER)
        }
        try {
            if (ended.isCompleted) return@coroutineScope ended.await()
            step(MirrorStep.OPEN)
            val opened = ask(openMs, CONTROL, byteArrayOf(0))
            if (opened != null && !opened.accepted) return@coroutineScope opened.fault
            // Some versions don't acknowledge OPEN. Preserve the original fallback to CONFIGURE.
            step(MirrorStep.CONFIGURE)
            val configured = ask(answerMs, CONFIGURE, settings()) ?: return@coroutineScope ScreencastFault.NO_ANSWER
            if (!configured.accepted) return@coroutineScope configured.fault
            step(MirrorStep.FRAME)
            receiving = true
            val ready = withTimeoutOrNull<Boolean>(frameMs) {
                send(SVC_HN_SCREENCAST, CONTROL, byteArrayOf(0))
                select {
                    ended.onAwait { false }
                    first.onAwait { true }
                }
            } ?: return@coroutineScope ScreencastFault.NO_FRAME
            if (!ready) return@coroutineScope ended.await()
            if (ended.isCompleted) return@coroutineScope ended.await()
            live()
            ended.await()
        } finally {
            messages.cancel()
            statuses.cancel()
            disconnected.cancel()
            if (receiving && !lost.value) withContext(NonCancellable) {
                withTimeoutOrNull(1_500L) {
                    runCatching { send(SVC_HN_SCREENCAST_MANAGER, CONTROL, byteArrayOf(3)) }
                    delay(drainMs)
                }
            }
        }
    }

    private suspend fun ask(ms: Long, type: Int, payload: ByteArray): Reply? {
        val reply = CompletableDeferred<Reply>()
        answer = reply
        return try {
            withTimeoutOrNull(ms) {
                send(SVC_HN_SCREENCAST_MANAGER, type, payload)
                select {
                    ended.onAwait { Reply(false, it) }
                    reply.onAwait { it }
                }
            }
        } finally {
            answer = null
        }
    }

    private fun receive(message: ServiceData) {
        when (message.serviceId) {
            SVC_HN_SCREENCAST_MANAGER -> {
                val pending = answer ?: return
                val fields = runCatching { Wire.parse(message.payload) }.getOrNull() ?: return
                val fault = when (fields.varint(2)) {
                    2L -> ScreencastFault.ASLEEP
                    3L -> ScreencastFault.GLASSES_TIMEOUT
                    else -> ScreencastFault.UNKNOWN
                }
                pending.complete(Reply(fields.varint(1) != 0L, fault))
            }
            SVC_HN_SCREENCAST -> {
                if (!receiving) return
                val picture = try {
                    assembler.accept(message.payload)
                } catch (_: IllegalArgumentException) {
                    null
                } ?: return
                frame(picture)
                if (!picture.config) first.complete(Unit)
            }
        }
    }

    // Five LE int32s: bitrate, I-frame interval, profile, level, frame rate.
    private fun settings(): ByteArray = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
        .putInt(100_000).putInt(1_000_000).putInt(1).putInt(1).putInt(5).array()

    private companion object {
        const val CONTROL = 129
        const val CONFIGURE = 1
    }
}
