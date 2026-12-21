package com.macedonga.visor.core.assistant

import android.content.Context
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import okhttp3.WebSocket
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import org.json.JSONArray

enum class LabMode { OFF, MOCK, CODEX, PARTNER, BUTTON }
enum class LabPhase { READY, CONNECT, UPLOAD, THINK, PLAY, SENT, INTERRUPTED, ERROR }

data class LabReport(
    val number: Int = 0,
    val phase: LabPhase = LabPhase.READY,
    val sentMs: Int = 0,
    val receivedMs: Int = 0,
    val playedMs: Long? = null,
    val media: Boolean = false,
    val mediaMs: Int? = null,
    val firstUpMs: Long? = null,
    val firstDownMs: Long? = null,
    val firstFrameMs: Long? = null,
    val tailMs: Long? = null,
    val confirmedMs: Int? = null,
    val hasSound: Boolean = false,
    val stage: String = "",
    val phrase: String = "",
    val phraseIndex: Int = 0,
    val transcript: String = "",
    val transcriptFinal: Boolean = false,
    val answer: String = "",
    val events: String = "",
    val error: String = "",
    val partnerTurn: Int = 0,
    val followOpen: Boolean = false,
    val previous: String = "",
    val photoStatus: String = "",
    val inputEnded: Boolean = false,
    val buttonId: String = "",
    val source: ButtonSource = ButtonSource.GLASSES,
    val submitting: Boolean = false,
)

/** Addresses are local preferences. Voice processing remains opt-in for each process. */
class LabVoice internal constructor(private val context: Context) {
    private val prefs = context.getSharedPreferences("lab_transport", Context.MODE_PRIVATE)
    private val lensMode = MutableStateFlow(
        LensMode.entries.firstOrNull { it.name == prefs.getString("lens_feedback", null) } ?: LensMode.CAPTIONS,
    )
    val feedback = lensMode.asStateFlow()
    fun feedback(mode: LensMode) {
        prefs.edit().putString("lens_feedback", mode.name).apply()
        lensMode.value = mode
    }
    val wirelessAvailable = BuildConfig.LAB_CERT.isNotEmpty()
    private val lensUnavailable = MutableStateFlow(false)
    val feedbackUnavailable = lensUnavailable.asStateFlow()
    fun feedbackUnavailable(value: Boolean) { lensUnavailable.value = value }
    private val transport = MutableStateFlow(LabRoute(
        when {
            !wirelessAvailable -> LabNetwork.USB
            prefs.getBoolean("mesh", false) -> LabNetwork.MESH
            prefs.getBoolean("wifi", labPrivateAddress(BuildConfig.LAB_HOST)) -> LabNetwork.LAN
            else -> LabNetwork.USB
        },
        prefs.getString("host", null) ?: BuildConfig.LAB_HOST,
        prefs.getString("mesh_host", null).orEmpty(),
    ))
    val route = transport.asStateFlow()

    internal fun destination(route: LabRoute) = LabDestination(route, context)

    @Synchronized fun changeRoute(choice: LabRoute) {
        if (choice == transport.value || !choice.valid || (choice.network != LabNetwork.USB && !wirelessAvailable)) return
        active?.stop()
        active = null
        prefs.edit().putBoolean("wifi", choice.network == LabNetwork.LAN).putString("host", choice.ip)
            .putBoolean("mesh", choice.network == LabNetwork.MESH).putString("mesh_host", choice.meshIp).apply()
        transport.value = choice
        latest.value = LabReport()
    }
    suspend fun probe(destination: LabRoute): Long = withContext(Dispatchers.IO) {
        val probe = LabTransport(this@LabVoice.destination(destination), "probe")
        val start = System.nanoTime()
        try {
            probe.connect()
            (System.nanoTime() - start) / 1_000_000L
        } finally {
            probe.close(true)
        }
    }

    private val selected = MutableStateFlow(LabMode.OFF)
    val mode = selected.asStateFlow()
    private val latest = MutableStateFlow(LabReport())
    val report = latest.asStateFlow()
    val available get() = BuildConfig.LAB_KEY.isNotEmpty()
    private var serial = 0
    private var active: LabTurn? = null
    private var partnerJob: Job? = null

    @Synchronized internal fun attachPartner(job: Job): Boolean {
        if (selected.value != LabMode.PARTNER) return false
        partnerJob?.cancel()
        partnerJob = job
        active?.stop()
        active = null
        latest.value = LabReport()
        return true
    }

    @Synchronized internal fun partnerFailure(job: Job, code: String) {
        if (job === partnerJob && mode.value == LabMode.PARTNER) {
            latest.update { it.copy(phase = LabPhase.ERROR, error = code, followOpen = false) }
        }
    }

    @Synchronized fun select(mode: LabMode) {
        if (selected.value == mode || !available) return
        partnerJob?.cancel()
        partnerJob = null
        active?.stop()
        active = null
        selected.value = mode
        latest.value = LabReport()
    }

    @Synchronized internal fun newTurn(
        id: String, stream: String, session: Boolean, owner: Job? = null,
        history: List<List<String>> = emptyList(), index: Int = 0,
    ): LabTurn? {
        if ((selected.value == LabMode.PARTNER) != (owner != null)) return null
        if (owner != null && (owner !== partnerJob || !owner.isActive)) return null
        active?.stop()
        active = null
        if (selected.value == LabMode.OFF) return null
        val n = ++serial
        val last = latest.value
        val previous = if (index > 1) "#${index-1}  ${last.transcript} → ${last.answer} · 5005 ${last.playedMs ?: "—"} ms" else ""
        latest.value = LabReport(number = n, phase = LabPhase.CONNECT,
            partnerTurn = index,
            events = if (index == 1) "323" else if (index > 1) "337 71" else "", previous = previous)
        return LabTurn(id, stream, session, selected.value, destination(transport.value), history, index) { change ->
            latest.update { if (it.number == n) change(it) else it }
        }.also { active = it }
    }
}

internal class LabTurn(
    val micId: String,
    @Volatile var streamId: String,
    val session: Boolean,
    private val mode: LabMode,
    host: LabDestination,
    private val history: List<List<String>>,
    private val index: Int,
    private val transport: LabTransport = LabTransport(host, if (mode == LabMode.PARTNER && index > 1) "follow" else mode.name.lowercase()),
    private val update: ((LabReport) -> LabReport) -> Unit,
) {
    val partner = mode == LabMode.PARTNER
    private val started = System.nanoTime()
    private fun ms() = (System.nanoTime() - started) / 1_000_000
    private val audio = Channel<ByteArray>(300)
    private val pcmInput = if (partner) Channel<ShortArray>(300) else null
    private val responses = transport.responses
    private val ready = CompletableDeferred<Unit>()
    private val stop = Job()
    @Volatile var requestId: String? = null
    @Volatile var simplified = true
    @Volatile private var committed = false
    @Volatile private var inputClosed = false
    @Volatile private var finished = false
    private val decision = CompletableDeferred<Unit>()
    @Volatile var awaitingAudio = true
        private set
    @Volatile private var recognized = false
    @Volatile var attachment: (() -> ByteArray?)? = null
    @Volatile private var firmwareEnded = false
    @Volatile private var nativePlayback = false
    @Volatile var transcript = ""
        private set
    @Volatile var replyProblem = ""
        private set
    @Volatile var answer = ""
        private set
    val sent = CompletableDeferred<Boolean>()
    val nativeEnd = CompletableDeferred<Unit>()
    fun follow(open: Boolean) = update { it.copy(followOpen = open) }
    fun note(number: Int) = event(number)
    fun trace(tag: String) = update {
        it.copy(events = (it.events + " " + tag).trim().takeLast(125))
    }
    private fun event(number: Int) = trace(number.toString())
    fun requested() {
        event(57)
        decision.complete(Unit)
        end()
    }
    fun remoteComplete(eventId: Int) {
        event(eventId)
        if (partner) {
            nativeEnd.complete(Unit)
            return
        }
        firmwareEnded = true
        // A closed firmware interaction cannot be reused. Preserve only a
        // separate, already recognized Codex question with no native request.
        if (mode == LabMode.CODEX && !nativePlayback && recognized && committed) {
            decision.complete(Unit)
        } else stop()
    }
    suspend fun useMedia(): Boolean {
        if (mode != LabMode.CODEX) return false
        kotlinx.coroutines.withTimeoutOrNull(1700) { decision.await() }
        if (requestId != null && !firmwareEnded) {
            nativePlayback = true
            return false
        }
        update { it.copy(media = true) }
        return true
    }
    fun mediaDrained(ms: Int) = update { it.copy(mediaMs = ms) }

    val interaction get() = requestId ?: micId

    fun matches(id: String) = id.isNotBlank() && (id == micId || id == requestId)
    fun hear(bytes: ByteArray) {
        if (!inputClosed && !audio.trySend(bytes.copyOf()).isSuccess && !inputClosed) fail("UPLINK_FULL")
    }
    fun hearPcm(pcm: ShortArray) {
        if (!inputClosed && !checkNotNull(pcmInput).trySend(pcm).isSuccess && !inputClosed) fail("UPLINK_FULL")
    }
    fun end() {
        inputClosed = true
        audio.close()
        pcmInput?.close()
    }
    fun stop() {
        if (finished) return
        end()
        stop.cancel()
    }
    fun played(duration: Long) {
        update { it.copy(playedMs = duration) }
        if (partner && duration > 0) nativeEnd.complete(Unit)
    }
    fun sentFirst() {
        update { it.copy(firstFrameMs = it.firstFrameMs ?: ms()) }
        transport.sentFirst()
    }
    private fun fail(code: String) {
        if (finished || !stop.isActive) return
        update { it.copy(phase = LabPhase.ERROR, error = code) }
        stop()
    }
    // Both the decoder and the WebSocket sender run off the Bluetooth read loop.
    private suspend fun upload(ws: WebSocket, meter: MicDiagnostics.Meter?, photo: LabPhoto?) {
        var total = 0
        var heard = false
        val frames = LabPcmFrames { frame ->
            check(ws.queueSize() < 192_000 && ws.send(frame.toByteString())) { "UPLINK_FULL" }
            total += frame.size
            heard = heard || frame.any { it != 0.toByte() }
            update { it.copy(sentMs = total / 32, hasSound = heard, firstUpMs = it.firstUpMs ?: ms()) }
        }
        fun samples(pcm: ShortArray, @Suppress("UNUSED_PARAMETER") time: Long) {
            meter?.pcm(pcm)
            frames.accept(pcm)
        }
        if (pcmInput != null) {
            for (pcm in pcmInput) frames.accept(pcm)
        } else {
            val decoder = MicOpusDecoder { }.also { it.meter = meter }
            try {
                for (chunk in audio) {
                    meter?.chunk(chunk.size)
                    decoder.decode(chunk, ::samples)
                }
                decoder.drain(::samples)
            } finally {
                decoder.close()
            }
        }
        frames.finish()
        check(total > 0) { "NO_AUDIO" }
        val message = JSONObject().put("type", "input.end").put("bytes", total)
        if (partner || mode == LabMode.CODEX) message.put("feedback", 1)
        // Only a photo explicitly associated with this interaction can accompany the question.
        val image = if (partner && photo?.available() == true) attachment?.invoke() else null
        attachment = null
        if (partner && photo != null) message.put("cameraTools", JSONArray(photo.tools))
            .put("deviceTools", JSONArray(photo.deviceTools)).put("session", photo.session)
        if (image != null) message.put("imageBytes", image.size)
        if (history.isNotEmpty()) message.put("history", JSONArray(history))
        check(ws.send(message.toString()))
        if (image != null) {
            for (offset in image.indices step 4096) {
                check(ws.send(image.toByteString(offset, minOf(4096, image.size - offset)))) { "PHOTO_REPLY" }
            }
            update { it.copy(photoStatus = "view") }
        }
        committed = true
        update { it.copy(phase = LabPhase.THINK) }
        ready.complete(Unit)
    }

    private suspend fun control(json: JSONObject) {
        when (json.getString("type")) {
            "input.stop" -> end()
            "input.ack" -> {
                ready.await()
                val duration = json.getInt("bytes") / 32
                update { it.copy(confirmedMs = duration) }
            }
            "asr.partial", "asr.final" -> {
                val text = json.getString("text").take(180)
                if (json.getString("type") == "asr.final") {
                    recognized = text.isNotBlank()
                    transcript = text
                }
                update { report ->
                    if (report.transcriptFinal) report
                    else report.copy(transcript = text, transcriptFinal = json.getString("type") == "asr.final")
                }
            }
            "reply.progress" -> {
                val stage = json.optString("stage")
                if (stage in FEEDBACK_STAGES) update { it.copy(stage = stage) }
            }
            "tail.start" -> update { it.copy(tailMs = ms()) }
            "turn.error" -> error(json.optString("code").takeIf { it.matches(Regex("[A-Z_]{1,32}")) } ?: "SERVER")
            else -> error("PROTOCOL")
        }
    }

    private suspend fun camera(ws: WebSocket, json: JSONObject, photo: LabPhoto?) {
        val id = json.getString("id")
        val tool = json.getString("tool")
        check((partner || mode == LabMode.BUTTON) && photo != null && recognized && id.matches(Regex("[0-9a-f]{32}"))) { "PROTOCOL" }
        trace(tool)
        val result = photo.request(id, tool, json.optJSONObject("arguments"))
        val image = result.jpeg ?: result.json?.toByteArray()
        check(ws.send(JSONObject().put("type", "camera.result").put("id", id).put("status", result.status)
            .put(if (result.json == null) "jpegBytes" else "jsonBytes", image?.size ?: 0).toString())) { "PHOTO_REPLY" }
        if (image != null) {
            val prefix = id.toByteArray(Charsets.US_ASCII)
            val chunk = 4096 - prefix.size
            for (offset in image.indices step chunk) {
                val bytes = image.copyOfRange(offset, minOf(offset + chunk, image.size))
                check(ws.send((prefix + bytes).toByteString())) { "PHOTO_REPLY" }
            }
        }
        if (tool in photo.tools) update { it.copy(photoStatus = result.status) }
        trace(result.status)
    }

    private fun audioReply(first: ByteString, ws: WebSocket, photo: LabPhoto?): Flow<ByteArray> = flow {
        var size = 0
        var index = 1
        suspend fun push(bytes: ByteString) {
            size += bytes.size
            update { it.copy(receivedMs = size / 48) }
            emit(bytes.toByteArray())
        }
        push(first)
        while (true) {
            when (val data = responses.receive()) {
                is ByteString -> push(data)
                is String -> {
                    val json = JSONObject(data)
                    if (json.getString("type") == "reply.phrase") {
                        // A missing or late optional caption must never block or stop audio.
                        val next = json.optInt("index", 0)
                        val text = json.optString("text").take(220)
                        if (next > index && json.optInt("offsetBytes", -1) == size && text.isNotBlank()) {
                            index = next
                            update { it.copy(phrase = text, phraseIndex = next) }
                        }
                        continue
                    }
                    if (json.getString("type") == "turn.done") {
                        replyProblem = json.optString("error").takeIf { it in setOf("UNAVAILABLE", "INCOMPLETE") }.orEmpty()
                        json.optString("text").takeIf { it.isNotBlank() }?.let { text ->
                            answer = text.take(180)
                            update { it.copy(answer = text.take(220)) }
                        }
                        break
                    }
                    if (json.getString("type") == "camera.request") camera(ws, json, photo) else control(json)
                }
            }
        }
    }

    fun packets(pcm: Flow<ByteArray>): Flow<List<OpusPacket>> = flow {
        val encoder = StreamingOpusEncoder(24_000)
        var pending: OpusPacket? = null
        suspend fun enqueue(packets: List<OpusPacket>) {
            for (packet in packets) {
                val before = pending
                if (before == null) pending = packet
                else {
                    emit(listOf(before, packet))
                    pending = null
                }
            }
        }
        try {
            pcm.collect { enqueue(encoder.encode(bytesToPcm(it))) }
            enqueue(encoder.finish())
            pending?.let { emit(listOf(it)) }
        } finally {
            encoder.close()
        }
    }

    /** Explicit, press-to-start / press-to-submit audio. No endpointer, wake word or ASR. */
    suspend fun button(
        context: Context, address: String, submit: CompletableDeferred<Unit>, photo: LabPhoto,
        source: ButtonSource, wakeWord: CustomWakeWord,
    ) {
        try {
            val ws = transport.connect()
            var bytes = 0
            val frames = LabPcmFrames { block ->
                check(ws.queueSize() < 512_000 && ws.send(block.toByteString())) { "UPLINK_FULL" }
                bytes += block.size
            }
            awaitButtonSubmit(
                submit,
                disconnected = transport.disconnected,
                listen = { accept ->
                    when (source) {
                        ButtonSource.GLASSES -> wakeWord.buttonListen(submit, accept)
                        ButtonSource.PHONE -> phoneButtonListen(context, accept)
                    }
                },
                onAudio = { samples, first ->
                    frames.accept(samples)
                    if (first) android.util.Log.i("VisorButton", "READY input=$source")
                    update { it.copy(phase = LabPhase.UPLOAD, sentMs = bytes / 32) }
                },
                onStopped = { reason ->
                    frames.finish()
                    android.util.Log.i("VisorButton", "Stopped input=$source reason=$reason pendingMs=${bytes / 32}")
                    update { it.copy(inputEnded = true, sentMs = bytes / 32) }
                },
            )
            frames.finish()
            check(bytes > 0) { "NO_AUDIO" }
            val end = JSONObject().put("type", "input.end").put("bytes", bytes)
                .put("cameraTools", JSONArray(photo.tools)).put("deviceTools", JSONArray(photo.deviceTools))
                .put("session", photo.session).put("feedback", 1)
            check(ws.send(end.toString())) { "UPLINK_FULL" }
            ready.complete(Unit)
            update { it.copy(phase = LabPhase.THINK, sentMs = bytes / 32, inputEnded = false, submitting = false) }
            while (true) {
                when (val data = responses.receive()) {
                    is String -> {
                        val event = JSONObject(data)
                        when (event.getString("type")) {
                            "input.ack" -> {
                                check(event.getInt("bytes") == bytes) { "SIZE" }
                                recognized = true // explicit submission authorizes tools without a transcript
                                control(event)
                            }
                            "camera.request" -> camera(ws, event, photo)
                            "reply.start" -> {
                                val text = event.getString("text").take(220)
                                update { it.copy(answer = text, phrase = text, phraseIndex = 1, stage = "") }
                            }
                            else -> control(event)
                        }
                    }
                    is ByteString -> {
                        check(recognized) { "PROTOCOL" }
                        update { it.copy(phase = LabPhase.PLAY, media = true) }
                        val manager = context.getSystemService(android.media.AudioManager::class.java)
                        withTimeout(4_000) { while (manager.mode != android.media.AudioManager.MODE_NORMAL) delay(50) }
                        mediaDrained(streamLabMedia(context, address, audioReply(data, ws, photo), ::sentFirst))
                        finished = true
                        completeReply()
                        break
                    }
                }
            }
        } finally {
            transport.close(finished)
            stop.complete()
        }
    }

    private fun completeReply() = update { report ->
        if (replyProblem.isEmpty()) report.copy(phase = LabPhase.SENT, stage = "")
        else report.copy(phase = LabPhase.ERROR, error = replyProblem, stage = "", followOpen = false)
    }

    fun launchIn(
        scope: CoroutineScope, meter: MicDiagnostics.Meter?,
        onCommitted: suspend () -> Unit,
        onTranscript: suspend (String) -> Unit = {},
        photo: LabPhoto? = null,
        play: suspend (String, Flow<ByteArray>) -> Unit,
        done: () -> Unit,
    ) {
        scope.launch(stop + Dispatchers.IO) {
            try {
                withTimeout(245_000) {
                    val ws = transport.connect()
                    update { it.copy(phase = LabPhase.UPLOAD) }
                    coroutineScope {
                        launch { upload(ws, meter, photo) }
                        val notified = CompletableDeferred<Unit>()
                        val keeping = launch {
                            ready.await()
                            if (partner) notified.await()
                            onCommitted()
                        }
                        var text = ""
                        while (true) {
                            when (val data = responses.receive()) {
                                is String -> {
                                    val json = JSONObject(data)
                                    if (json.getString("type") == "camera.request") {
                                        check(notified.isCompleted) { "PROTOCOL" }
                                        camera(ws, json, photo)
                                    } else if (json.getString("type") == "reply.start") {
                                        text = json.getString("text").take(220)
                                        if (mode != LabMode.MOCK) update { it.copy(answer = text, phrase = text, phraseIndex = 1, stage = "") }
                                    } else {
                                        control(json)
                                        if (partner && json.getString("type") == "asr.final" && transcript.isNotBlank()) {
                                            check(!notified.isCompleted) { "PROTOCOL" }
                                            onTranscript(transcript)
                                            notified.complete(Unit)
                                        }
                                    }
                                }
                                is ByteString -> {
                                    check(committed && text.isNotBlank() && (!partner || notified.isCompleted)) { "PROTOCOL" }
                                    awaitingAudio = false
                                    update { it.copy(firstDownMs = ms(), phase = LabPhase.PLAY) }
                                    play(text, audioReply(data, ws, photo))
                                    break
                                }
                            }
                        }
                        keeping.cancel()
                    }
                    finished = true
                    completeReply()
                }
            } catch (_: TimeoutCancellationException) {
                fail("TIMEOUT")
            } catch (_: CancellationException) {
                update { if (it.error.isEmpty()) it.copy(phase = LabPhase.INTERRUPTED) else it }
            } catch (e: Exception) {
                fail(e.message?.takeIf { it.matches(Regex("[A-Z_]{1,32}")) } ?: "USB_OR_CODEC")
            } finally {
                end()
                transport.close(finished)
                sent.complete(finished)
                done()
                stop.complete()
            }
        }
    }
}
