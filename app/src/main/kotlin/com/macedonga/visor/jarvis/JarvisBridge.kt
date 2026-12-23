package com.macedonga.visor.jarvis

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.ExifInterface
import android.media.MediaRecorder
import android.net.Uri
import android.os.SystemClock
import com.macedonga.visor.BuildConfig
import com.macedonga.visor.core.assistant.Assistant
import com.macedonga.visor.core.connection.GlassesConnection
import com.macedonga.visor.core.connection.GlassesLink
import com.macedonga.visor.core.connection.PrompterLook
import com.macedonga.visor.core.connection.Shutter
import com.macedonga.visor.core.connection.Teleprompter
import com.macedonga.visor.core.connection.VideoKind
import com.macedonga.visor.core.media.ConfigBusy
import com.macedonga.visor.core.media.GlassesConfig
import com.macedonga.visor.core.media.LiveStream
import com.macedonga.visor.core.media.MediaImport
import com.macedonga.visor.core.session.LinkState
import com.macedonga.visor.outside.ROBUSTA
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject

enum class JarvisPhase { IDLE, STARTING, RECORDING, THINKING, SPEAKING }

data class JarvisConfig(
    val enabled: Boolean = true,
    val serverUrl: String = "",
    val token: String = "",
    val hudEnabled: Boolean = true,
    val preferPhoneMic: Boolean = false,
) {
    val configured: Boolean get() = serverUrl.isNotBlank() && token.isNotBlank()
}

data class JarvisState(
    val connected: Boolean = false,
    val phase: JarvisPhase = JarvisPhase.IDLE,
    val turnId: String = "",
    val recordingStartedElapsedMs: Long = 0L,
    val recordingStartedWallMs: Long = 0L,
    val rolloverCount: Int = 0,
    val transcript: String = "",
    val lastAnswerSummary: String = "",
    val lastError: String = "",
    val masterThreadName: String = "Jarvis · 眼镜主控",
) {
    val active: Boolean get() = phase != JarvisPhase.IDLE
}

/** Normalize an HTTP(S) or WS(S) base address into the WebSocket bridge endpoint URL. */
internal fun normalizeBridgeWsUrl(raw: String): String {
    val trimmed = raw.trim().trimEnd('/')
    require(trimmed.isNotEmpty()) { "EMPTY_URL" }
    val base = when {
        trimmed.startsWith("wss://", ignoreCase = true) -> "wss://" + trimmed.substring(6)
        trimmed.startsWith("ws://", ignoreCase = true) -> "ws://" + trimmed.substring(5)
        trimmed.startsWith("https://", ignoreCase = true) -> "wss://" + trimmed.substring(8)
        trimmed.startsWith("http://", ignoreCase = true) -> "ws://" + trimmed.substring(7)
        else -> "ws://$trimmed"
    }
    return if (base.endsWith("/ws/bridge")) base else "$base/ws/bridge"
}

internal fun normalizeHttpBaseUrl(raw: String): String {
    val trimmed = raw.trim().trimEnd('/').removeSuffix("/ws/bridge")
    require(trimmed.isNotEmpty()) { "EMPTY_URL" }
    return when {
        trimmed.startsWith("https://", ignoreCase = true) || trimmed.startsWith("http://", ignoreCase = true) -> trimmed
        trimmed.startsWith("wss://", ignoreCase = true) -> "https://" + trimmed.substring(6)
        trimmed.startsWith("ws://", ignoreCase = true) -> "http://" + trimmed.substring(5)
        else -> "http://$trimmed"
    }
}

/**
 * Thin hardware peripheral bridge between Meta Ray-Ban Display and Mac `jarvisd`.
 * Holds zero AI conversation logic: drives only mic streaming (with 60s auto-rollover),
 * Bluetooth speaker playout, 28sp Teleprompter HUD, and camera shutter / Airship HD photo fetch.
 */
@Singleton
class JarvisBridge @Inject constructor(
    @ApplicationContext private val context: Context,
    private val connection: GlassesConnection,
    private val assistant: Assistant,
    private val teleprompter: Teleprompter,
    private val shutter: Shutter,
    private val media: MediaImport,
    private val live: LiveStream,
    private val glassesConfig: GlassesConfig,
) {
    private val prefs = context.getSharedPreferences("jarvis_bridge_v2", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .build()

    private val _config = MutableStateFlow(loadConfig())
    val config: StateFlow<JarvisConfig> = _config.asStateFlow()

    private val _state = MutableStateFlow(JarvisState())
    val state: StateFlow<JarvisState> = _state.asStateFlow()

    @Volatile private var loopJob: Job? = null
    @Volatile private var socket: WebSocket? = null
    @Volatile private var micJob: Job? = null
    @Volatile private var speakerJob: Job? = null
    @Volatile private var speakerQueue: Channel<ByteArray>? = null
    @Volatile private var lastLiveCaptureId: String = ""
    @Volatile private var lastLiveRawBytes: ByteArray? = null
    @Volatile private var lastLiveHeic: Boolean = false
    @Volatile private var lastLiveTakenAt: Long = 0L
    @Volatile private var lastLiveUri: String = ""
    private var watchingDevice = false

    val configState = glassesConfig.state

    private fun loadConfig(): JarvisConfig {
        val savedUrl = prefs.getString("server_url", null)
        val savedTok = prefs.getString("token", null)
        return JarvisConfig(
            enabled = prefs.getBoolean("enabled", true),
            serverUrl = (savedUrl ?: BuildConfig.JARVIS_SEED_URL).trim(),
            token = (savedTok ?: BuildConfig.JARVIS_SEED_TOKEN).trim(),
            hudEnabled = prefs.getBoolean("hud_enabled", true),
            preferPhoneMic = prefs.getBoolean("prefer_phone_mic", false),
        )
    }

    fun updateConfig(transform: (JarvisConfig) -> JarvisConfig) {
        val next = transform(_config.value)
        prefs.edit()
            .putBoolean("enabled", next.enabled)
            .putString("server_url", next.serverUrl.trim())
            .putString("token", next.token.trim())
            .putBoolean("hud_enabled", next.hudEnabled)
            .putBoolean("prefer_phone_mic", next.preferPhoneMic)
            .apply()
        val reconnectNeeded = next.enabled != _config.value.enabled ||
            next.serverUrl.trim() != _config.value.serverUrl.trim() ||
            next.token.trim() != _config.value.token.trim()
        _config.value = next
        if (!next.hudEnabled) teleprompter.close()
        if (reconnectNeeded) restartConnection()
    }

    fun ensureStarted() {
        if (!watchingDevice) {
            watchingDevice = true
            scope.launch {
                connection.state
                    .map { s ->
                        listOf(
                            s.link == LinkState.READY,
                            s.device?.battery?.percent,
                            s.device?.case?.percent,
                            s.info?.model,
                            s.info?.wearablesRelease,
                        )
                    }
                    .distinctUntilChanged()
                    .collect { pushDeviceState() }
            }
        }
        if (loopJob?.isActive != true) restartConnection()
    }

    @Synchronized
    fun restartConnection() {
        loopJob?.cancel()
        socket?.cancel()
        socket = null
        val cfg = _config.value
        if (!cfg.enabled || !cfg.configured) {
            _state.update { it.copy(connected = false, phase = JarvisPhase.IDLE) }
            return
        }
        loopJob = scope.launch { maintainWebSocket() }
    }

    /** Test reachability & Bearer token against `/api/v1/status`, returning round-trip latency in ms. */
    suspend fun probe(target: JarvisConfig = _config.value): Long = withContext(Dispatchers.IO) {
        val url = normalizeHttpBaseUrl(target.serverUrl) + "/api/v1/status"
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${target.token.trim()}")
            .get()
            .build()
        val t0 = SystemClock.elapsedRealtime()
        val probeClient = http.newBuilder().readTimeout(5, TimeUnit.SECONDS).build()
        probeClient.newCall(req).execute().use { resp ->
            check(resp.isSuccessful) { "HTTP_${resp.code}" }
        }
        SystemClock.elapsedRealtime() - t0
    }

    /** Request start/stop/interrupt toggle (from Home card or lock-screen notification). */
    fun requestToggle() {
        ensureStarted()
        val ws = socket
        val src = if (_config.value.preferPhoneMic) "phone" else "glasses"
        if (ws == null) {
            _state.update { it.copy(lastError = "Mac 未连接，请检查网络或服务地址") }
            return
        }
        ws.send(JSONObject().put("type", "button.toggle").put("source", src).toString())
    }

    /** Request cancel/interrupt (from Home card or lock-screen notification). */
    fun requestCancel() {
        stopLocalMic()
        stopLocalSpeaker()
        socket?.send(JSONObject().put("type", "button.cancel").toString())
        _state.update { it.copy(phase = JarvisPhase.IDLE) }
    }

    private suspend fun maintainWebSocket() {
        var backoffMs = 1_000L
        while (scope.isActive) {
            val cfg = _config.value
            if (!cfg.enabled || !cfg.configured) {
                _state.update { it.copy(connected = false) }
                return
            }
            val closed = kotlinx.coroutines.CompletableDeferred<Unit>()
            val wsUrl = runCatching { normalizeBridgeWsUrl(cfg.serverUrl) }.getOrElse {
                _state.update { s -> s.copy(connected = false, lastError = "地址格式无效") }
                return
            }
            val req = Request.Builder()
                .url(wsUrl)
                .header("Authorization", "Bearer ${cfg.token.trim()}")
                .build()
            val ws = http.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    socket = webSocket
                    backoffMs = 1_000L
                    _state.update { it.copy(connected = true, lastError = "") }
                    pushDeviceState(webSocket)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    runCatching { handleServerJson(webSocket, JSONObject(text)) }
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    speakerQueue?.trySend(bytes.toByteArray())
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, null)
                    closed.complete(Unit)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    closed.complete(Unit)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val err = if (response?.code == 401 || response?.code == 403) "Token 校验失败" else ""
                    if (err.isNotEmpty()) _state.update { it.copy(lastError = err) }
                    closed.complete(Unit)
                }
            })
            try {
                closed.await()
            } finally {
                if (socket === ws) socket = null
                stopLocalMic()
                stopLocalSpeaker()
                _state.update { it.copy(connected = false, phase = JarvisPhase.IDLE) }
                ws.cancel()
            }
            delay(backoffMs)
            backoffMs = minOf(backoffMs * 2, 6_000L)
        }
    }

    private fun pushDeviceState(targetWs: WebSocket? = socket) {
        val ws = targetWs ?: return
        val s = connection.state.value
        val payload = JSONObject()
            .put("type", "device.state")
            .put("glassesConnected", s.link == LinkState.READY)
            .put("battery", s.device?.battery?.percent?.toInt() ?: JSONObject.NULL)
            .put("caseBattery", s.device?.case?.percent ?: JSONObject.NULL)
            .put("model", s.info?.model.orEmpty())
            .put("firmware", s.info?.wearablesRelease?.ifBlank { s.info?.build }.orEmpty())
        ws.send(payload.toString())
    }

    private fun handleServerJson(ws: WebSocket, msg: JSONObject) {
        when (msg.optString("type")) {
            "bridge.welcome", "state.sync" -> {
                msg.optJSONObject("state")?.let(::applyRemoteState)
            }
            "mic.start" -> {
                val turnId = msg.optString("turnId")
                val source = msg.optString("source", "glasses")
                startLocalMic(ws, turnId, source)
            }
            "mic.stop", "mic.cancel" -> {
                val turnId = msg.optString("turnId")
                stopLocalMic()
                ws.send(JSONObject().put("type", "mic.stopped").put("turnId", turnId).toString())
            }
            "tts.start" -> {
                val turnId = msg.optString("turnId")
                startLocalSpeaker(ws, turnId)
            }
            "tts.end" -> {
                speakerQueue?.close()
            }
            "tts.interrupt" -> {
                stopLocalSpeaker()
            }
            "hud.show" -> {
                if (_config.value.hudEnabled) {
                    val text = msg.optString("text")
                    val sizeSp = msg.optInt("sizeSp", 28).coerceIn(24, 56).toDouble()
                    val paged = msg.optBoolean("paged", true)
                    if (text.isNotBlank()) {
                        teleprompter.show(text, PrompterLook(sizeSp = sizeSp, paged = paged, followVoice = false))
                    }
                }
            }
            "hud.close" -> teleprompter.close()
            "turn.summary" -> {
                _state.update {
                    it.copy(
                        transcript = msg.optString("transcript", it.transcript),
                        lastAnswerSummary = msg.optString("hud", it.lastAnswerSummary),
                    )
                }
            }
            "camera.snap" -> {
                val reqId = msg.optString("requestId")
                val highRes = msg.optBoolean("highRes", false)
                scope.launch { handleCameraSnap(ws, reqId, highRes) }
            }
            "camera.fetch_hd" -> {
                val reqId = msg.optString("requestId")
                val captureId = msg.optString("captureId", "latest")
                scope.launch { handleCameraFetchHd(ws, reqId, captureId) }
            }
            "camera.list" -> {
                val reqId = msg.optString("requestId")
                val limit = msg.optInt("limit", 5)
                scope.launch { handleCameraList(ws, reqId, limit) }
            }
            "camera.video_start" -> {
                val reqId = msg.optString("requestId")
                val hyperlapse = msg.optBoolean("hyperlapse", false)
                scope.launch { handleVideoStart(ws, reqId, hyperlapse) }
            }
            "camera.video_stop" -> {
                val reqId = msg.optString("requestId")
                scope.launch { handleVideoStop(ws, reqId) }
            }
            "pong" -> Unit
        }
    }

    private fun applyRemoteState(remote: JSONObject) {
        val phase = when (remote.optString("phase")) {
            "starting" -> JarvisPhase.STARTING
            "recording" -> JarvisPhase.RECORDING
            "thinking" -> JarvisPhase.THINKING
            "speaking" -> JarvisPhase.SPEAKING
            else -> JarvisPhase.IDLE
        }
        val masterName = remote.optJSONObject("masterThread")?.optString("name").orEmpty()
        val err = remote.optString("lastError")
        val transcript = remote.optString("transcript")
        val summary = remote.optString("lastAnswerSummary")
        _state.update { cur ->
            val enteringRecord = phase == JarvisPhase.RECORDING && cur.phase != JarvisPhase.RECORDING
            cur.copy(
                phase = phase,
                turnId = remote.optString("turnId", cur.turnId),
                recordingStartedElapsedMs = if (enteringRecord) SystemClock.elapsedRealtime() else if (phase == JarvisPhase.RECORDING) cur.recordingStartedElapsedMs else 0L,
                recordingStartedWallMs = if (enteringRecord) System.currentTimeMillis() else if (phase == JarvisPhase.RECORDING) cur.recordingStartedWallMs else 0L,
                rolloverCount = remote.optInt("rolloverCount", cur.rolloverCount),
                transcript = transcript.ifBlank { cur.transcript },
                lastAnswerSummary = summary.ifBlank { cur.lastAnswerSummary },
                lastError = err,
                masterThreadName = masterName.ifBlank { cur.masterThreadName },
            )
        }
    }

    private fun startLocalMic(ws: WebSocket, turnId: String, requestedSource: String) {
        stopLocalMic()
        val usePhone = requestedSource == "phone" || _config.value.preferPhoneMic
        _state.update { it.copy(phase = JarvisPhase.STARTING, turnId = turnId, rolloverCount = 0, lastError = "") }
        micJob = scope.launch {
            try {
                if (usePhone) {
                    streamPhoneMic(
                        onStarted = {
                            _state.update {
                                it.copy(
                                    phase = JarvisPhase.RECORDING,
                                    recordingStartedElapsedMs = SystemClock.elapsedRealtime(),
                                    recordingStartedWallMs = System.currentTimeMillis(),
                                )
                            }
                            ws.send(JSONObject().put("type", "mic.started").put("turnId", turnId).put("source", "phone").toString())
                        },
                        onPcm16k = { bytes -> ws.send(bytes.toByteString()) },
                    )
                } else {
                    check(connection.state.value.link == LinkState.READY) { "GLASSES_OFFLINE" }
                    assistant.wakeWord.streamContinuous(
                        onStarted = {
                            _state.update {
                                it.copy(
                                    phase = JarvisPhase.RECORDING,
                                    recordingStartedElapsedMs = SystemClock.elapsedRealtime(),
                                    recordingStartedWallMs = System.currentTimeMillis(),
                                )
                            }
                            ws.send(JSONObject().put("type", "mic.started").put("turnId", turnId).put("source", "glasses").toString())
                        },
                        onRollover = { seg ->
                            _state.update { it.copy(rolloverCount = seg) }
                            ws.send(JSONObject().put("type", "mic.rollover").put("turnId", turnId).put("segment", seg).toString())
                        },
                        onPcm16k = { bytes -> ws.send(bytes.toByteString()) },
                    )
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                val code = (e.message ?: "MIC_ERROR").take(40)
                _state.update { it.copy(phase = JarvisPhase.IDLE, lastError = code) }
                ws.send(JSONObject().put("type", "mic.error").put("turnId", turnId).put("error", code).toString())
            }
        }
    }

    private fun stopLocalMic() {
        micJob?.cancel()
        micJob = null
    }

    @SuppressLint("MissingPermission")
    private suspend fun streamPhoneMic(onStarted: () -> Unit, onPcm16k: (ByteArray) -> Unit) {
        val minBuf = AudioRecord.getMinBufferSize(16_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            16_000,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBuf, 32_000),
        )
        check(rec.state == AudioRecord.STATE_INITIALIZED) { "NO_PHONE_MIC" }
        try {
            rec.startRecording()
            val shorts = ShortArray(640) // 40 ms @ 16 kHz
            var started = false
            while (scope.isActive) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val n = rec.read(shorts, 0, shorts.size)
                check(n >= 0) { "PHONE_MIC_READ_ERROR" }
                if (n == 0) continue
                if (!started && (0 until n).any { shorts[it].toInt() != 0 }) {
                    started = true
                    onStarted()
                }
                val bb = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until n) bb.putShort(shorts[i])
                onPcm16k(bb.array())
            }
        } finally {
            runCatching { rec.stop() }
            rec.release()
        }
    }

    private fun startLocalSpeaker(ws: WebSocket, turnId: String) {
        stopLocalSpeaker()
        val ch = Channel<ByteArray>(256)
        speakerQueue = ch
        _state.update { it.copy(phase = JarvisPhase.SPEAKING, turnId = turnId) }
        speakerJob = scope.launch {
            val am = context.getSystemService(AudioManager::class.java)
            val btAddress = (connection.state.value.target?.link as? GlassesLink.Bluetooth)?.address
            val btOut = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull {
                !btAddress.isNullOrBlank() &&
                    it.type in setOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET) &&
                    it.address.equals(btAddress, ignoreCase = true)
            }
            val rate = 24_000
            val minBuf = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(maxOf(9_600, minBuf))
                .build()
            var totalBytes = 0L
            try {
                if (btOut != null) track.setPreferredDevice(btOut)
                track.play()
                for (pcm in ch) {
                    var offset = 0
                    while (offset < pcm.size) {
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        val written = track.write(pcm, offset, pcm.size - offset, AudioTrack.WRITE_NON_BLOCKING)
                        if (written < 0) break
                        if (written == 0) delay(5) else offset += written
                    }
                    totalBytes += pcm.size
                }
                val expectedFrames = (totalBytes / 2).toInt()
                withTimeoutOrNull(3_000) {
                    while (track.playbackHeadPosition < expectedFrames) delay(20)
                }
                delay(150)
                ws.send(JSONObject().put("type", "tts.done").put("turnId", turnId).put("playedMs", totalBytes / 48).toString())
            } finally {
                runCatching { track.pause(); track.flush() }
                track.release()
                if (speakerQueue === ch) speakerQueue = null
            }
        }
    }

    private fun stopLocalSpeaker() {
        speakerQueue?.cancel()
        speakerQueue = null
        speakerJob?.cancel()
        speakerJob = null
    }

    /**
     * Explicitly reads MobileConfig (even on AirShield 16 full-report firmware) and enables `wearables_robusta.demo_enabled`
     * for users who want physical shutter sound & on-glasses storage in addition to Bluetooth Live capture.
     */
    suspend fun enableRobustaShutter(): String? = withContext(Dispatchers.IO) {
        if (connection.state.value.link != LinkState.READY) return@withContext "眼镜未连接"
        if (glassesConfig.state.value.params.isEmpty()) {
            glassesConfig.read(asked = true)
            val loaded = withTimeoutOrNull(6 * 60_000L) {
                glassesConfig.state.first { it.busy == null && (it.params.isNotEmpty() || it.note != null) }
            }
            if (loaded == null || glassesConfig.state.value.params.isEmpty()) {
                return@withContext "未能读取眼镜固件配置，请保持眼镜在身边重试"
            }
        }
        if (ROBUSTA !in glassesConfig.state.value.params) return@withContext "当前固件未包含 Robusta 快门参数"
        glassesConfig.send(mapOf(ROBUSTA to true))
    }

    // ---------------- Camera Preview & Full-Resolution HD Airship Pull ----------------

    private suspend fun handleCameraSnap(ws: WebSocket, requestId: String, highRes: Boolean) {
        if (connection.state.value.link != LinkState.READY) {
            sendCameraError(ws, requestId, "GLASSES_OFFLINE")
            return
        }
        val beforeHandles = media.captures.value.map { it.handle }.toSet()
        val cfgState = glassesConfig.state.value
        val robustaKnown = ROBUSTA in cfgState.params
        val robustaOn = cfgState.values[ROBUSTA] == true
        val shutterFired = when {
            robustaOn -> shutter.photo(timeoutMs = 5_000L)
            !robustaKnown -> shutter.photo(timeoutMs = 1_200L)
            else -> false
        }

        if (!shutterFired) {
            val snap = live.snapOverBluetooth()
            if (snap == null) {
                val foldedInCase = connection.state.value.device?.let { it.battery?.charging == true && it.hinge != "OPEN" } == true
                sendCameraError(ws, requestId, if (foldedInCase) "GLASSES_IN_CASE" else "CAMERA_SNAP_FAILED")
                return
            }
            val now = System.currentTimeMillis()
            val savedUri = runCatching { live.outputs.savePhoto(snap.bytes, now, heic = snap.heic) }.getOrNull()
            val captureId = "live-$now"
            lastLiveCaptureId = captureId
            lastLiveRawBytes = snap.bytes
            lastLiveHeic = snap.heic
            lastLiveTakenAt = now
            lastLiveUri = savedUri?.toString().orEmpty()

            val maxSide = if (highRes) 4032 else 1600
            val quality = if (highRes) 92 else 86
            val (jpeg, bounds) = decodeUprightJpeg(snap.bytes, maxSide = maxSide, quality = quality)
                ?: (snap.bytes to imageBounds(snap.bytes))
            ws.send(
                JSONObject().put("type", "camera.result").put("requestId", requestId)
                    .put("ok", true)
                    .put("captureId", captureId)
                    .put("captureMode", if (snap.heic) "bluetooth_live_heic" else "bluetooth_live_frame")
                    .put("isHd", highRes || !snap.heic)
                    .put("savedToGallery", savedUri != null)
                    .put("width", bounds.first)
                    .put("height", bounds.second)
                    .put("jpegBase64", Base64.getEncoder().encodeToString(jpeg))
                    .toString(),
            )
            return
        }

        delay(600)
        media.refresh()
        val created = withTimeoutOrNull(12_000) {
            while (true) {
                val newer = media.captures.value.firstOrNull { it.handle !in beforeHandles && !it.isVideo }
                if (newer != null) return@withTimeoutOrNull newer
                delay(350)
                media.refresh()
            }
            @Suppress("UNREACHABLE_CODE")
            null
        }
        if (created == null) {
            ws.send(
                JSONObject().put("type", "camera.result").put("requestId", requestId)
                    .put("ok", true).put("captureMode", "robusta_shutter").put("status", "shutter_only").toString(),
            )
            return
        }
        if (highRes) {
            handleCameraFetchHd(ws, requestId, created.handle)
            return
        }
        val previewAssetId = created.preview?.id
        val previewFile = if (previewAssetId != null) {
            withTimeoutOrNull(10_000) {
                media.previews.map { it[previewAssetId] }.first { it != null && it.exists() }
            }
        } else null

        if (previewFile == null) {
            ws.send(
                JSONObject().put("type", "camera.result").put("requestId", requestId)
                    .put("ok", true).put("captureId", created.handle).put("captureMode", "robusta_shutter")
                    .put("isHd", false).put("status", "captured_no_preview").toString(),
            )
            return
        }
        val rawPreview = previewFile.readBytes()
        val (jpeg, bounds) = decodeUprightJpeg(rawPreview, maxSide = 1600, quality = 86)
            ?: (rawPreview to imageBounds(rawPreview))
        ws.send(
            JSONObject().put("type", "camera.result").put("requestId", requestId)
                .put("ok", true).put("captureId", created.handle).put("captureMode", "robusta_shutter")
                .put("isHd", false)
                .put("width", bounds.first).put("height", bounds.second)
                .put("jpegBase64", Base64.getEncoder().encodeToString(jpeg)).toString(),
        )
    }

    private suspend fun handleCameraFetchHd(ws: WebSocket, requestId: String, captureId: String) {
        media.refresh()
        delay(400)
        val newestGlassesPhoto = media.captures.value.firstOrNull { !it.isVideo }
        val newestKeptPhoto = media.index.entries.value.values.filter { it.type.name != "VIDEO" }.maxByOrNull { it.takenAt }
        val newestGlassesAt = maxOf(newestGlassesPhoto?.takenAtMillis ?: 0L, newestKeptPhoto?.takenAt ?: 0L)

        val liveBytes = lastLiveRawBytes
        val wantsLive = liveBytes != null && (
            captureId == lastLiveCaptureId ||
                ((captureId == "latest" || captureId.isBlank()) && lastLiveTakenAt > newestGlassesAt)
            )
        if (wantsLive) {
            val (jpeg, bounds) = decodeUprightJpeg(liveBytes, maxSide = 4032, quality = 93)
                ?: (liveBytes to imageBounds(liveBytes))
            ws.send(
                JSONObject().put("type", "camera.result").put("requestId", requestId)
                    .put("ok", true)
                    .put("captureId", lastLiveCaptureId)
                    .put("captureMode", if (lastLiveHeic) "bluetooth_live_heic" else "bluetooth_live_frame")
                    .put("isHd", true)
                    .put("width", bounds.first)
                    .put("height", bounds.second)
                    .put("jpegBase64", Base64.getEncoder().encodeToString(jpeg))
                    .toString(),
            )
            return
        }

        val targetHandle = if (captureId == "latest" || captureId.isBlank()) {
            newestGlassesPhoto?.handle ?: newestKeptPhoto?.handle
        } else {
            captureId
        }
        if (targetHandle == null) {
            sendCameraError(ws, requestId, "NO_PHOTO_FOUND")
            return
        }

        // If not yet imported to phone gallery, import this specific capture over Wi-Fi Direct / Airship while keeping it on glasses.
        var kept = media.index.entries.value[targetHandle]
        if (kept == null) {
            val capture = media.captures.value.firstOrNull { it.handle == targetHandle }
            if (capture == null) {
                sendCameraError(ws, requestId, "CAPTURE_NOT_ON_GLASSES")
                return
            }
            val oldKeep = media.keepOnGlasses
            media.keepOnGlasses = { true }
            try {
                media.import(listOf(capture))
                withTimeoutOrNull(75_000) {
                    media.imported.first { it == targetHandle }
                }
            } finally {
                media.keepOnGlasses = oldKeep
            }
            kept = media.index.entries.value[targetHandle]
        }

        if (kept == null) {
            sendCameraError(ws, requestId, "HD_IMPORT_TIMEOUT")
            return
        }
        val rawBytes = runCatching {
            context.contentResolver.openInputStream(Uri.parse(kept.uri))?.use { stream ->
                val all = stream.readBytes()
                if (kept.clipBytes > 0 && kept.clipBytes < all.size) {
                    all.copyOf((all.size - kept.clipBytes).toInt())
                } else all
            }
        }.getOrNull()
        if (rawBytes == null || rawBytes.isEmpty()) {
            sendCameraError(ws, requestId, "HD_READ_FAILED")
            return
        }
        val (jpeg, bounds) = decodeUprightJpeg(rawBytes, maxSide = 4032, quality = 93)
            ?: (rawBytes to imageBounds(rawBytes))
        ws.send(
            JSONObject().put("type", "camera.result").put("requestId", requestId)
                .put("ok", true).put("captureId", targetHandle).put("captureMode", "airship_hd")
                .put("isHd", true)
                .put("width", bounds.first).put("height", bounds.second)
                .put("jpegBase64", Base64.getEncoder().encodeToString(jpeg)).toString(),
        )
    }

    private suspend fun handleCameraList(ws: WebSocket, requestId: String, limit: Int) {
        media.refresh()
        delay(500)
        val keptMap = media.index.entries.value
        val previewsMap = media.previews.value
        val arr = JSONArray()
        if (lastLiveCaptureId.isNotBlank() && lastLiveRawBytes != null) {
            arr.put(
                JSONObject()
                    .put("captureId", lastLiveCaptureId)
                    .put("type", "PHOTO")
                    .put("captureMode", if (lastLiveHeic) "bluetooth_live_heic" else "bluetooth_live_frame")
                    .put("takenAt", lastLiveTakenAt)
                    .put("hasPreview", true)
                    .put("hasHdOnPhone", true),
            )
        }
        for (c in media.captures.value.filter { it.isMedia }.take(limit.coerceIn(1, 20))) {
            arr.put(
                JSONObject()
                    .put("captureId", c.handle)
                    .put("type", c.type.name)
                    .put("takenAt", c.takenAtMillis ?: 0L)
                    .put("hasPreview", c.preview?.id?.let { it in previewsMap } == true)
                    .put("hasHdOnPhone", c.handle in keptMap),
            )
        }
        ws.send(
            JSONObject().put("type", "camera.result").put("requestId", requestId)
                .put("ok", true).put("captures", arr).toString(),
        )
    }

    private suspend fun handleVideoStart(ws: WebSocket, requestId: String, hyperlapse: Boolean) {
        if (connection.state.value.link != LinkState.READY) {
            sendCameraError(ws, requestId, "GLASSES_OFFLINE")
            return
        }
        if (shutter.recording.first()) {
            ws.send(
                JSONObject().put("type", "camera.result").put("requestId", requestId)
                    .put("ok", true).put("status", "already_recording").toString(),
            )
            return
        }
        val kind = if (hyperlapse) VideoKind.HYPERLAPSE else VideoKind.VIDEO
        val ok = shutter.video(kind)
        ws.send(
            JSONObject().put("type", "camera.result").put("requestId", requestId)
                .put("ok", ok).put("status", if (ok) "recording_started" else "SHUTTER_NO_ACK")
                .put("mode", kind.wire).toString(),
        )
    }

    private suspend fun handleVideoStop(ws: WebSocket, requestId: String) {
        if (connection.state.value.link != LinkState.READY) {
            sendCameraError(ws, requestId, "GLASSES_OFFLINE")
            return
        }
        val ok = shutter.stop()
        if (ok) {
            delay(500)
            media.refresh()
        }
        ws.send(
            JSONObject().put("type", "camera.result").put("requestId", requestId)
                .put("ok", ok).put("status", if (ok) "recording_stopped" else "STOP_NO_ACK").toString(),
        )
    }

    private fun sendCameraError(ws: WebSocket, requestId: String, code: String) {
        ws.send(
            JSONObject().put("type", "camera.result").put("requestId", requestId)
                .put("ok", false).put("error", code).toString(),
        )
    }

    private fun imageBounds(jpeg: ByteArray): Pair<Int, Int> {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)
        return opts.outWidth.coerceAtLeast(0) to opts.outHeight.coerceAtLeast(0)
    }

    /**
     * Decodes a bare or wrapped JPEG/HEIC from the glasses, rotates according to EXIF orientation
     * (glasses photos are landscape with EXIF orientation 6), scales down only when exceeding [maxSide],
     * and returns JPEG bytes along with `(width, height)`.
     */
    private fun decodeUprightJpeg(bytes: ByteArray, maxSide: Int, quality: Int): Pair<ByteArray, Pair<Int, Int>>? {
        val (decoded, offset) = decodeBitmapAt(bytes, 0, maxSide)?.let { it to 0 }
            ?: findBytes(bytes, byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()))?.let { i ->
                decodeBitmapAt(bytes, i, maxSide)?.let { it to i }
            }
            ?: findBytes(bytes, "ftyp".toByteArray())?.takeIf { it >= 4 }?.let { i ->
                decodeBitmapAt(bytes, i - 4, maxSide)?.let { it to i - 4 }
            }
            ?: return null
        val upright = rotateExif(decoded, bytes, offset)
        val scale = maxSide.toFloat() / maxOf(upright.width, upright.height)
        val sized = if (scale < 1f) {
            Bitmap.createScaledBitmap(
                upright,
                (upright.width * scale).toInt().coerceAtLeast(1),
                (upright.height * scale).toInt().coerceAtLeast(1),
                true,
            )
        } else {
            upright
        }
        val out = ByteArrayOutputStream()
        sized.compress(Bitmap.CompressFormat.JPEG, quality, out)
        return out.toByteArray() to (sized.width to sized.height)
    }

    private fun decodeBitmapAt(bytes: ByteArray, offset: Int, maxSide: Int): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, offset, bytes.size - offset, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
        BitmapFactory.decodeByteArray(bytes, offset, bytes.size - offset, BitmapFactory.Options().apply { inSampleSize = sample })
    }.getOrNull()

    private fun rotateExif(bitmap: Bitmap, bytes: ByteArray, offset: Int): Bitmap {
        val orientation = runCatching {
            ExifInterface(ByteArrayInputStream(bytes, offset, bytes.size - offset))
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        val deg = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> return bitmap
        }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, Matrix().apply { postRotate(deg) }, true)
    }

    private fun findBytes(haystack: ByteArray, needle: ByteArray): Int? {
        if (haystack.size < needle.size) return null
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) if (haystack[i + j] != needle[j]) continue@outer
            return i
        }
        return null
    }
}
