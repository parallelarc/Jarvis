package com.parallelarc.jarvis.core.assistant

import android.media.MediaCodec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import com.parallelarc.jarvis.core.protocol.ThriftWriter
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

internal interface StreamOpusDecoder {
    fun decode16k(packet: ByteArray): List<ShortArray>
    fun close()
}

private class MediaCodecStreamOpusDecoder : StreamOpusDecoder {
    private val codec: MediaCodec = opusDecoder()
    private val info = MediaCodec.BufferInfo()
    override fun decode16k(packet: ByteArray): List<ShortArray> = codec.decode16k(packet, 0, info)
    override fun close() {
        runCatching { codec.stop() }
        runCatching { codec.release() }
    }
}

/** What the glasses answered to an enrolment. */
data class WakeWordResult(val success: Boolean, val error: String, val wakeword: String, val transcript: String, val enrollmentId: String) {
    // Some replies omit the request ID. Only accept those for the current phrase.
    fun matches(id: String, phrase: String): Boolean = if (enrollmentId.isNotEmpty()) enrollmentId == id
        else wakeword.equals(phrase, ignoreCase = true) || (!success && wakeword.isEmpty())
}

/**
 * The glasses' own custom wake word enrolment, as the Meta app runs it when it enrols on the device: the phone opens a
 * session (390) that keeps the glasses from waking on the phrase, asks for each recording (394), sends the phrase and
 * the recordings in one batch (386), and closes the session (391). The glasses build the model themselves and answer
 * with a result (368); there is no server in it. Thrift fields from the Meta app's schema, 1-based.
 */
class CustomWakeWord internal constructor(
    private val send: suspend (Int, ByteArray) -> Boolean,
    // The glasses' mic as a Bluetooth headset, for when they send no audio over the link.
    private val headset: suspend (Long, (String) -> Unit, (Int) -> Unit) -> ByteArray?,
    private val createStreamDecoder: () -> StreamOpusDecoder = { MediaCodecStreamOpusDecoder() },
) {
    private val _notes = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val notes: SharedFlow<String> = _notes.asSharedFlow()

    private val _results = MutableSharedFlow<WakeWordResult>(extraBufferCapacity = 4)

    /** Every answer the glasses give, also one that comes after [enroll] stopped waiting. */
    val results: SharedFlow<WakeWordResult> = _results.asSharedFlow()

    @Volatile
    private var answer: Enrollment? = null

    private class Enrollment(val id: String, val phrase: String) {
        val result = CompletableDeferred<WakeWordResult>()
    }

    // Set when the glasses' own stream brought next to no audio in this session.
    @Volatile
    private var starved = false

    /** Open an enrolment session for [phrase]; the id it returns closes it again. Null without a link. */
    suspend fun begin(phrase: String): String? {
        starved = false
        val session = UUID.randomUUID().toString()
        return session.takeIf { send(EV_SESSION_BEGIN, ThriftWriter().str(1, it).str(2, phrase).done()) }
    }

    /** Ask the glasses to start or stop recording one sample. */
    private suspend fun capture(start: Boolean, request: String): Boolean = send(EV_CAPTURE_CONTROL, ThriftWriter().bool(1, start).str(2, request).done())

    @Volatile
    private var take: Take? = null

    @Volatile
    private var streamChannel: Channel<Pair<Int, ByteArray>>? = null

    private val streamMutex = Mutex()
    private val openStreamSessions: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Notified whenever a `streamContinuous` `EV_SESSION_BEGIN (390)` session opens (`true`) or closes (`false`). */
    @Volatile
    var onSessionStateChanged: ((sessionId: String, open: Boolean) -> Unit)? = null

    internal fun activeOpenSessionsForTest(): Set<String> = openStreamSessions.toSet()

    /** Close any `EV_SESSION_BEGIN (390)` sessions that remain tracked in memory so hardware wake-word DSP re-arms. */
    suspend fun closeLingeringSessions() {
        val snapshot = openStreamSessions.toList()
        if (snapshot.isEmpty()) return
        withContext(NonCancellable) {
            for (sid in snapshot) {
                endSessionSafely(sid)
            }
        }
    }

    private suspend fun endSessionSafely(sess: String): Boolean {
        var closed = runCatching { withTimeoutOrNull(800L) { end(sess) } == true }.getOrDefault(false)
        if (!closed) {
            delay(60L)
            closed = runCatching { withTimeoutOrNull(800L) { end(sess) } == true }.getOrDefault(false)
        }
        if (closed) {
            openStreamSessions.remove(sess)
            runCatching { onSessionStateChanged?.invoke(sess, false) }
        }
        return closed
    }

    /**
     * Stop active capture (`394 false`), wait for `MT_STREAMER_END (6101)` (or 130 ms of post-stop silence, bounded to
     * 420 ms) while [ch] is still wired to [streamChannel], and only THEN send `EV_SESSION_END (391)`.
     * On `greatwhite` `v131`, sending `391` 0 ms after `394 false` while the streamer HAL is still `CAPTURING` can drop
     * `391` and leave the `390` session open, muting all subsequent `"Hi Jarvis"` hardware wake-word detections.
     */
    private suspend fun stopCaptureAndCloseSession(
        ch: Channel<Pair<Int, ByteArray>>,
        req: String?,
        sess: String?,
    ) {
        while (ch.tryReceive().isSuccess) {
            // Drain stale pre-stop packets so we await the post-stop 6101 marker.
        }
        var sawStreamerEnd = false
        if (req != null) {
            runCatching { withTimeoutOrNull(600L) { capture(false, req) } }
            val deadlineMs = System.nanoTime() / 1_000_000L + 420L
            while (true) {
                val remainingMs = deadlineMs - (System.nanoTime() / 1_000_000L)
                if (remainingMs <= 0L) break
                val ev = withTimeoutOrNull(minOf(130L, remainingMs)) { ch.receive() } ?: break
                if (ev.first == MT_STREAMER_END) {
                    sawStreamerEnd = true
                    break
                }
            }
        }
        if (sess != null) {
            val ok = endSessionSafely(sess)
            if (!sawStreamerEnd && ok) {
                delay(50L)
                runCatching { withTimeoutOrNull(500L) { end(sess) } }
            }
        }
    }

    private val _level = MutableStateFlow(0f)

    /** How loud the voice is in the recording under way, 0 to 1; 0 between recordings. */
    val level: StateFlow<Float> = _level.asStateFlow()

    /**
     * Record one sample on the glasses' microphone, up to [ms] long, as 16 kHz 16-bit mono PCM with the silence around
     * it cut; null when nothing was said or nothing came. The glasses stream it to the phone, as the Meta app takes it.
     * Some pairs open that stream and send next to no audio: after such a take the samples come from the glasses'
     * microphone as a Bluetooth headset, when they are one to this phone.
     */
    suspend fun record(ms: Long = TAKE_MS): ByteArray? {
        if (starved) headsetTake(ms)?.let { return speechOf(it) }
        return ownTake(ms)
    }

    private suspend fun headsetTake(ms: Long): ByteArray? = try {
        headset(ms, ::note) { peak -> _level.value = (peak / LOUD).coerceIn(0f, 1f) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        note("headset take failed: ${e.message}")
        null
    } finally {
        _level.value = 0f
    }

    /** One sample from the glasses' own stream on the assistant's channel (header 6106, data 6100, end 6101). */
    private suspend fun ownTake(ms: Long): ByteArray? {
        val request = UUID.randomUUID().toString()
        val t = Take(_level, runCatching { createStreamDecoder() }.getOrElse { note("no Opus decoder: ${it.message}"); return null })
        take = t
        val started = System.currentTimeMillis()
        var elapsed = 0L
        try {
            // Stop the microphone before the wizard closes its session, even on Back.
            var startedCapture = false
            try {
                startedCapture = capture(true, request)
                if (!startedCapture) return null
                withTimeoutOrNull(ms) { t.ended.await() }
                elapsed = System.currentTimeMillis() - started
            } finally {
                if (startedCapture || !currentCoroutineContext().isActive) withContext(NonCancellable) {
                    runCatching { withTimeoutOrNull(600L) { capture(false, request) } }
                    withTimeoutOrNull(END_MS) { t.ended.await() }
                }
            }
        } finally {
            take = null
            _level.value = 0f
            t.close()
        }
        note("recorded ${t.pcm.size() / BYTES_PER_MS} ms in ${t.packets} packets" + (t.header?.let { ", header $it" } ?: ""))
        // Under half its time in audio is a starved stream, as the Meta app counts it.
        if (!starved && t.pcm.size() / BYTES_PER_MS < elapsed / 2) {
            starved = true
            note("the glasses' stream brought next to no audio; the next takes try their headset mic")
        }
        return speechOf(t.pcm.toByteArray())
    }

    internal fun onStream(type: Int, payload: ByteArray) {
        streamChannel?.let { ch ->
            ch.trySend(type to payload.copyOf())
            return
        }
        val t = take ?: return
        when (type) {
            MT_ENROLLMENT_HEADER -> t.header = payload.toHexString(0, minOf(48, payload.size))
            MT_STREAMER_DATA -> for (packet in packetsOf(payload)) t.decode(packet)
            // The glasses send an empty 6101 right after the header, as the stream opens: only one after audio ends the take.
            MT_STREAMER_END -> if (t.packets > 0) t.ended.complete(Unit)
        }
    }

    /**
     * Stream continuous 16 kHz 16-bit mono PCM (40 ms / 1280-byte frames) from the glasses' microphone until cancelled.
     * Automatically rolls over across the firmware's ~60-second per-take cap (6101) so multi-minute dictation is seamless.
     */
    suspend fun streamContinuous(
        onStarted: () -> Unit,
        onRollover: (Int) -> Unit = {},
        onPcm16k: (ByteArray) -> Unit,
    ) = streamMutex.withLock {
        check(take == null && streamChannel == null) { "AUDIO_BUSY" }
        val ch = Channel<Pair<Int, ByteArray>>(256)
        val codec = createStreamDecoder()
        val frameBuf = ByteBuffer.allocate(1280).order(ByteOrder.LITTLE_ENDIAN)
        var notifiedStart = false
        var segment = 0
        var activeSession: String? = null
        var activeRequest: String? = null

        fun flushPartial(force: Boolean) {
            if (frameBuf.position() > 0 && (force || !frameBuf.hasRemaining())) {
                val out = frameBuf.array().copyOf(frameBuf.position())
                frameBuf.clear()
                onPcm16k(out)
            }
        }

        streamChannel = ch
        var startupRetries = 0
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val session = begin("Hey Meta") ?: error("NO_GLASSES_MIC")
                openStreamSessions.add(session)
                runCatching { onSessionStateChanged?.invoke(session, true) }
                val request = UUID.randomUUID().toString()
                activeSession = session
                activeRequest = request
                check(capture(true, request)) { "MIC_REQUEST_FAILED" }

                var segmentPackets = 0
                var firstPacketWaitMs = if (!notifiedStart) 950L else 2_500L
                var retryOpening = false
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val ev = withTimeoutOrNull(if (segmentPackets == 0) firstPacketWaitMs else 3_000L) { ch.receive() }
                    if (ev == null) {
                        if (!notifiedStart) {
                            if (startupRetries < 3) {
                                startupRetries++
                                retryOpening = true
                                break
                            }
                            error("MIC_TIMEOUT")
                        }
                        // Mid-utterance stream stall: cleanly roll over to a fresh 60s take
                        break
                    }
                    val (type, data) = ev
                    when (type) {
                        MT_ENROLLMENT_HEADER -> firstPacketWaitMs = 1_800L
                        MT_STREAMER_DATA -> {
                            for (pkt in packetsOf(data)) {
                                if (pkt.isEmpty()) continue
                                segmentPackets++
                                for (samples in codec.decode16k(pkt)) {
                                    if (!notifiedStart && samples.any { it.toInt() != 0 }) {
                                        notifiedStart = true
                                        onStarted()
                                    }
                                    val loud = samples.maxOfOrNull { kotlin.math.abs(it.toInt()) } ?: 0
                                    _level.value = (loud / LOUD).coerceIn(0f, 1f)
                                    for (s in samples) {
                                        frameBuf.putShort(s)
                                        if (!frameBuf.hasRemaining()) flushPartial(false)
                                    }
                                }
                            }
                        }
                        MT_STREAMER_END -> {
                            // Ignore the empty 6101 sent right after 6106 header; roll over once real audio packets arrived.
                            if (segmentPackets > 0) break
                        }
                    }
                }

                val reqToClose = activeRequest
                val sessToClose = activeSession
                activeRequest = null
                activeSession = null
                withContext(NonCancellable) {
                    stopCaptureAndCloseSession(ch, reqToClose, sessToClose)
                }
                if (retryOpening) {
                    delay(75L)
                    continue
                }
                segment++
                onRollover(segment)
            }
        } finally {
            _level.value = 0f
            runCatching { flushPartial(true) }
            val reqToClose = activeRequest
            val sessToClose = activeSession
            activeRequest = null
            activeSession = null
            try {
                withContext(NonCancellable) {
                    stopCaptureAndCloseSession(ch, reqToClose, sessToClose)
                }
            } finally {
                if (streamChannel === ch) streamChannel = null
                ch.cancel()
                runCatching { codec.close() }
            }
        }
    }

    /** One recording on its way in: the decoder, and the 16 kHz PCM so far. */
    private class Take(val level: MutableStateFlow<Float>, val codec: StreamOpusDecoder) {
        val pcm = ByteArrayOutputStream()
        val ended = CompletableDeferred<Unit>()
        var header: String? = null
        var packets = 0

        @Synchronized
        fun decode(packet: ByteArray) {
            packets++
            runCatching {
                for (samples in codec.decode16k(packet)) {
                    val bytes = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                    samples.forEach { bytes.putShort(it) }
                    pcm.write(bytes.array())
                    val loud = samples.maxOfOrNull { kotlin.math.abs(it.toInt()) } ?: 0
                    level.value = (loud / LOUD).coerceIn(0f, 1f)
                }
            }
        }

        @Synchronized
        fun close() {
            codec.close()
        }
    }

    /** Send the phrase and its recordings (16 kHz 16-bit mono PCM); the glasses' answer, or null after three minutes. */
    suspend fun enroll(phrase: String, clips: List<ByteArray>, id: String = UUID.randomUUID().toString()): WakeWordResult? {
        val waiting = Enrollment(id, phrase)
        answer = waiting
        try {
            if (!send(EV_BATCH_ENROLLMENT, ThriftWriter().str(1, phrase).listOfBinaries(2, clips).str(3, id).done())) return null
            return withTimeoutOrNull(ENROLL_MS) { waiting.result.await() }
        } finally {
            if (answer === waiting) answer = null
        }
    }

    /** Delete the enrolled phrase, as the Meta app does: an empty utterance under a new id. The glasses answer with a result. */
    suspend fun clear(): Boolean =
        send(EV_UTTERANCE, ThriftWriter().i32(1, 0).i32(2, 1).str(3, "").str(4, ByteArray(0)).str(5, UUID.randomUUID().toString()).done())

    /** Close the session; false when the close could not go out. */
    suspend fun end(session: String): Boolean =
        send(EV_SESSION_END, ThriftWriter().str(1, session).i32(2, 0).done())

    internal fun onResult(fields: Map<Int, Any?>) {
        val result = WakeWordResult(
            success = fields[1] == true,
            error = fields[2].asText(),
            wakeword = fields[3].asText(),
            transcript = fields[4].asText(),
            enrollmentId = fields[5].asText(),
        )
        note("${if (result.success) "enrolled \"${result.wakeword}\"" else "refused: ${result.error}"} (heard \"${result.transcript}\")")
        answer?.let { if (result.matches(it.id, it.phrase)) it.result.complete(result) }
        _results.tryEmit(result)
    }

    private fun note(text: String) {
        _notes.tryEmit(text)
    }

    companion object {
        internal const val MT_STREAMER_DATA = 6100
        internal const val MT_STREAMER_END = 6101
        internal const val MT_ENROLLMENT_HEADER = 6106
        internal const val EV_RESULT = 368
        private const val TAKE_MS = 3_000L
        private const val END_MS = 2_000L
        internal const val BYTES_PER_MS = 32
        // A voice near the glasses peaks around a third of full scale.
        private const val LOUD = 12_000f
        private const val EV_UTTERANCE = 365
        private const val EV_BATCH_ENROLLMENT = 386
        private const val EV_SESSION_BEGIN = 390
        private const val EV_SESSION_END = 391
        private const val EV_CAPTURE_CONTROL = 394
        // The Meta app waits 60 s; these glasses answered after 61.
        private const val ENROLL_MS = 180_000L
    }
}

/**
 * The Opus packets in one stream chunk. The AudioStreamer spec names several framings; whichever reads the chunk to
 * its last byte is the one: a 4-byte little-endian length per packet, a big-endian one, the 16-byte record of the
 * assistant's own stream (see [GlassesEars.hear]), or one bare packet.
 */
internal fun packetsOf(chunk: ByteArray): List<ByteArray> {
    fun lengthPrefixed(order: ByteOrder): List<ByteArray>? {
        val b = ByteBuffer.wrap(chunk).order(order)
        val out = mutableListOf<ByteArray>()
        while (b.remaining() >= 5) {
            val n = b.int
            if (n <= 0 || n > b.remaining()) return null
            out += ByteArray(n).also { b.get(it) }
        }
        return out.takeIf { b.remaining() == 0 && it.isNotEmpty() }
    }
    fun records(): List<ByteArray>? {
        val b = ByteBuffer.wrap(chunk)
        val out = mutableListOf<ByteArray>()
        while (b.remaining() >= 16) {
            b.position(b.position() + 8)
            val n = b.order(ByteOrder.BIG_ENDIAN).int
            b.int
            if (n <= 0 || n > b.remaining()) return null
            out += ByteArray(n).also { b.get(it) }
        }
        return out.takeIf { b.remaining() == 0 && it.isNotEmpty() }
    }
    return lengthPrefixed(ByteOrder.LITTLE_ENDIAN) ?: lengthPrefixed(ByteOrder.BIG_ENDIAN) ?: records() ?: listOf(chunk)
}

/** [pcm] (16 kHz 16-bit LE) cut to where the voice is, with a little room each side; null when it never rises. */
internal fun speechOf(pcm: ByteArray): ByteArray? {
    val frame = 320 // 10 ms
    val frames = pcm.size / frame
    if (frames == 0) return null
    val b = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
    val levels = DoubleArray(frames) { f ->
        var sum = 0.0
        for (k in 0 until frame / 2) {
            val v = b.getShort(f * frame + k * 2).toDouble()
            sum += v * v
        }
        kotlin.math.sqrt(sum / (frame / 2))
    }
    // The quiet tenth of the recording is the room; the voice stands well above it.
    val floor = levels.sorted()[frames / 10]
    val loud = maxOf(floor * 4, 300.0)
    val first = levels.indexOfFirst { it > loud }
    if (first < 0) return null
    val last = levels.indexOfLast { it > loud }
    val from = maxOf(0, first - 15) * frame
    val to = minOf(frames, last + 25) * frame
    return pcm.copyOfRange(from, to)
}
