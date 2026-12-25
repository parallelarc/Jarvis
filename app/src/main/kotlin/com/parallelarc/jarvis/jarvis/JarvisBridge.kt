package com.parallelarc.jarvis.jarvis

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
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
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.content.ContentUris
import android.location.Geocoder
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.parallelarc.jarvis.BuildConfig
import com.parallelarc.jarvis.band.VirtualBand
import com.parallelarc.jarvis.band.VirtualGesture
import com.parallelarc.jarvis.connection.GlassesService
import com.parallelarc.jarvis.connection.PhonePosition
import com.parallelarc.jarvis.core.assistant.Assistant
import com.parallelarc.jarvis.core.assistant.AssistantConfigStore
import com.parallelarc.jarvis.core.assistant.JarvisWakeInterceptor
import com.parallelarc.jarvis.core.assistant.MediaControl
import com.parallelarc.jarvis.core.assistant.Timers
import com.parallelarc.jarvis.core.connection.CAMERA_PHOTO_STARTED
import com.parallelarc.jarvis.core.connection.CAMERA_PREVIEW_PHOTO_STARTED
import com.parallelarc.jarvis.core.connection.Captions
import com.parallelarc.jarvis.core.connection.CaptionsMode
import com.parallelarc.jarvis.core.connection.GlassesConnection
import com.parallelarc.jarvis.core.connection.GlassesLink
import com.parallelarc.jarvis.core.connection.PrompterLook
import com.parallelarc.jarvis.core.connection.Shutter
import com.parallelarc.jarvis.core.connection.Teleprompter
import com.parallelarc.jarvis.core.connection.VideoKind
import com.parallelarc.jarvis.core.connection.isDisplayBuild
import com.parallelarc.jarvis.core.media.ConfigBusy
import com.parallelarc.jarvis.core.media.ConfigState
import com.parallelarc.jarvis.core.media.GlassesConfig
import com.parallelarc.jarvis.core.media.LiveStream
import com.parallelarc.jarvis.core.media.McParam
import com.parallelarc.jarvis.core.media.MediaImport
import com.parallelarc.jarvis.core.media.deleteCapture
import com.parallelarc.jarvis.core.session.LinkState
import com.parallelarc.jarvis.core.settings.GlassesSettings
import com.parallelarc.jarvis.gallery.AutoImport
import com.parallelarc.jarvis.gallery.ImportChoice
import com.parallelarc.jarvis.log.EventLog
import com.parallelarc.jarvis.outside.ROBUSTA
import com.parallelarc.jarvis.pairs.pairPrefs
import com.parallelarc.jarvis.phone.OpenMeteo
import com.parallelarc.jarvis.phone.PhoneActions
import com.parallelarc.jarvis.phone.PhoneLine
import com.parallelarc.jarvis.settings.WakeWordModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.Collections
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject

enum class JarvisPhase { IDLE, STARTING, RECORDING, THINKING, SPEAKING }

data class JarvisVoiceOption(
    val id: String,
    val label: String,
    val shortLabel: String,
    val gender: String,
)

val DEFAULT_JARVIS_VOICES = listOf(
    JarvisVoiceOption("xiaoxiao", "晓晓 · 自然清亮女声", "晓晓 女声", "female"),
    JarvisVoiceOption("xiaoyi", "晓伊 · 灵动亲切女声", "晓伊 女声", "female"),
    JarvisVoiceOption("yunxi", "云希 · 沉稳干练男声", "云希 男声", "male"),
    JarvisVoiceOption("yunjian", "云健 · 浑厚磁性男声", "云健 男声", "male"),
)

data class JarvisChatImage(
    val filename: String,
    val exists: Boolean = true,
)

data class JarvisPendingAttachment(
    val id: String,
    val uri: Uri,
    val preview: ImageBitmap,
    val jpegBase64: String,
    val width: Int,
    val height: Int,
)

data class JarvisChatTurn(
    val turnId: String,
    val question: String,
    val answer: String,
    val images: List<JarvisChatImage> = emptyList(),
    val tools: List<String> = emptyList(),
    val hasVisualContext: Boolean = false,
    val streaming: Boolean = false,
    val activity: String = "",
)

data class JarvisUserProfile(
    val displayName: String = "",
    val personaNote: String = "",
    val speakTextReplies: Boolean = false,
    val pushTextRepliesToHud: Boolean = false,
) {
    fun buildPromptNote(): String {
        val parts = buildList {
            if (displayName.isNotBlank()) add("称呼用户为「${displayName.trim()}」")
            if (personaNote.isNotBlank()) add(personaNote.trim())
        }
        return parts.joinToString("；")
    }
}

data class JarvisConfig(
    val enabled: Boolean = true,
    val serverUrl: String = "",
    val token: String = "",
    val hudEnabled: Boolean = true,
    val preferPhoneMic: Boolean = false,
    val handsFreeWake: Boolean = true,
    val disableNativeHeyMeta: Boolean = true,
    val fullDuplexBargeIn: Boolean = false,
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
    val macLanUrl: String = "",
    val macTailscaleUrl: String = "",
    val asyncCapturingPhoto: Boolean = false,
    val asyncRecordingVideo: Boolean = false,
    val queuedVisualCount: Int = 0,
    val voiceId: String = "xiaoxiao",
    val voiceLabel: String = "晓晓 · 自然清亮女声",
    val ttsMode: String = "auto",
    val activeBackend: String = "neural+mlx-8bit",
    val availableVoices: List<JarvisVoiceOption> = DEFAULT_JARVIS_VOICES,
    val customWakePhrase: String = "",
    val customWakeEnabled: Boolean = false,
    val hudActive: Boolean = false,
    val hudShowingDeck: Boolean = false,
    val hudPageIndex: Int = 0,
    val hudPageCount: Int = 0,
) {
    val active: Boolean get() = phase != JarvisPhase.IDLE
    val hasMultiPageHud: Boolean get() = hudShowingDeck && hudPageCount > 1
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
    private val assistantStore: AssistantConfigStore,
    private val teleprompter: Teleprompter,
    private val shutter: Shutter,
    private val media: MediaImport,
    private val live: LiveStream,
    private val glassesConfig: GlassesConfig,
    private val importChoice: ImportChoice,
    private val virtualBand: VirtualBand,
    private val timers: Timers,
    private val captions: Captions,
    private val glassesSettings: GlassesSettings,
    private val phoneActions: PhoneActions,
    private val phoneLine: PhoneLine,
    private val phonePosition: PhonePosition,
    private val eventLog: EventLog,
) {
    private val prefs = context.getSharedPreferences("jarvis_bridge_v2", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .pingInterval(30, TimeUnit.SECONDS)
        .build()

    private val _config = MutableStateFlow(loadConfig())
    val config: StateFlow<JarvisConfig> = _config.asStateFlow()

    private val _state = MutableStateFlow(loadInitialVoiceState())
    val state: StateFlow<JarvisState> = _state.asStateFlow()

    private val _micLevel = MutableStateFlow(0f)
    val micLevel: StateFlow<Float> = _micLevel.asStateFlow()
    @Volatile private var lastMicLevelEmitElapsedMs: Long = 0L

    private val _history = MutableStateFlow<List<JarvisChatTurn>>(emptyList())
    val history: StateFlow<List<JarvisChatTurn>> = _history.asStateFlow()

    private val _historyLoading = MutableStateFlow(false)
    val historyLoading: StateFlow<Boolean> = _historyLoading.asStateFlow()

    private val _totalMasterTurns = MutableStateFlow(0)
    val totalMasterTurns: StateFlow<Int> = _totalMasterTurns.asStateFlow()

    private val _userProfile = MutableStateFlow(loadUserProfile())
    val userProfile: StateFlow<JarvisUserProfile> = _userProfile.asStateFlow()

    private val photoBitmapCache = LruCache<String, ImageBitmap>(36)
    @Volatile private var localHudPages: List<String> = emptyList()
    @Volatile private var localHudPageOffsets: List<Int> = listOf(0)

    private val phoneTts = PhoneNeuralTts(context)

    // Phone-owned hands-free voice turn: the mic is opened and endpointed on the phone at 0 ms and only the finished,
    // compressed utterance crosses the tunnel, so no live PCM frame ever travels to the Mac.
    @Volatile private var activeTurnAutoEndpoint: Boolean = true
    @Volatile private var activeTurnHandsFree: Boolean = true
    @Volatile private var activeTurnBarge: Boolean = false
    @Volatile private var activeTurnPromptHud: String = ""
    @Volatile private var activeVoiceCapture: PhoneVoiceCapture? = null

    // Written only on the coroutine that feeds microphone frames.
    @Volatile private var activeTurnEndpointer: PhoneAudioTurnRecorder? = null
    @Volatile private var micHudTicker: Job? = null
    @Volatile private var lastVoiceDisplayLabel: String = ""
    @Volatile private var pendingVoiceUpload: PendingVoiceUpload? = null

    // Answer text destined for the glasses HUD deck that this phone renders itself.
    @Volatile private var pendingChatPushHud: Boolean = false
    @Volatile private var chatPushHudTurnId: String = ""
    @Volatile private var chatPushHud: Boolean = false
    @Volatile private var streamedAnswerTurnId: String = ""
    @Volatile private var streamedAnswerText: String = ""
    @Volatile private var localHudTurnId: String = ""
    @Volatile private var localHudManualOverride: Boolean = false
    @Volatile private var lastHudStreamPushMs: Long = 0L

    // Phone-side streaming neural TTS session driven by jarvisd `tts.clause` text events.
    @Volatile private var phoneSpeech: PhoneSpeechSession? = null
    @Volatile private var lastLocalSpeakText: String = ""
    @Volatile private var lastLocalSpeakElapsedMs: Long = 0L

    private class PendingVoiceUpload(val turnId: String, val body: JSONObject) {
        @Volatile var acked: Boolean = false
    }

    private enum class VoiceTurnEnd { SUBMIT, NO_SPEECH, CANCEL }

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
    private val programmaticCapturesInFlight = AtomicInteger(0)
    private val seenPreviewHandles: MutableSet<String> = Collections.synchronizedSet(HashSet())
    @Volatile private var lastPushedPreviewHandle: String = ""
    @Volatile private var asyncVideoBeforeHandles: Set<String> = emptySet()
    @Volatile private var bgSyncJob: Job? = null
    @Volatile private var activeWakeInteractionId: String = ""
    @Volatile private var activeWakeTurnId: String = ""
    @Volatile private var wakePreRollJob: Job? = null
    private val wakePreRollFrames = ArrayDeque<ByteArray>(24)
    @Volatile private var wakePreRollPeakRms: Double = 0.0
    @Volatile private var bargeMonitorJob: Job? = null
    @Volatile private var bargePromotedTurnId: String = ""
    @Volatile private var lastArmedWakeSig: String = ""
    private var watchingDevice = false

    val configState = glassesConfig.state
    val virtualBandState = virtualBand.state

    suspend fun connectVirtualBand() = virtualBand.connect()
    suspend fun disconnectVirtualBand() = virtualBand.disconnect()
    suspend fun triggerVirtualGesture(gesture: VirtualGesture, repeat: Int = 1): Result<JSONObject> {
        val cur = _state.value
        if (cur.hasMultiPageHud) {
            when (gesture) {
                VirtualGesture.SCROLL_DOWN, VirtualGesture.SCROLL_RIGHT -> requestHudPage("next")
                VirtualGesture.SCROLL_UP, VirtualGesture.SCROLL_LEFT -> requestHudPage("prev")
                VirtualGesture.BACK -> requestHudPage("close")
                else -> Unit
            }
        }
        return virtualBand.sendGesture(gesture, repeat)
    }
    suspend fun openCameraViaVirtualBand() = virtualBand.openCameraViewfinder()

    /**
     * Asynchronously snap a crisp background ISP photo (~1.8-2.2s over pure Bluetooth, ZERO HUD menu jump,
     * ZERO voice-recording interruption) and queue it into the active or upcoming AI conversation turn.
     */
    fun queueAsyncPhotoForAi() {
        if (_state.value.asyncCapturingPhoto) return
        scope.launch {
            _state.update { it.copy(asyncCapturingPhoto = true) }
            try {
                val payload = captureBackgroundIspPhotoPayload(highRes = false, forAiContext = true)
                val b64 = payload.optString("jpegBase64")
                if (payload.optBoolean("ok") && b64.isNotEmpty()) {
                    val cid = payload.optString("captureId", "async-${System.currentTimeMillis()}")
                    lastPushedPreviewHandle = cid
                    seenPreviewHandles.add(cid)
                    val frames = JSONArray().put(
                        JSONObject()
                            .put("index", 0)
                            .put("timeMs", 0)
                            .put("width", payload.optInt("width"))
                            .put("height", payload.optInt("height"))
                            .put("jpegBase64", b64),
                    )
                    socket?.send(
                        JSONObject()
                            .put("type", "camera.context_queued")
                            .put("kind", "photo")
                            .put("captureId", cid)
                            .put("captureMode", payload.optString("captureMode", "async_isp_photo"))
                            .put("takenAt", System.currentTimeMillis())
                            .put("frames", frames)
                            .toString(),
                    )
                    _state.update { it.copy(queuedVisualCount = it.queuedVisualCount + 1) }
                }
            } finally {
                _state.update { it.copy(asyncCapturingPhoto = false) }
            }
        }
    }

    /**
     * Toggle background asynchronous video recording for AI context (`AGENTIC_START_RECORDING` -> `CLOSE_APP_CAPTURE`,
     * ZERO HUD menu jump, can run while speaking to Jarvis). On stop, pushes the instant Bluetooth ISP poster frame
     * (or multi-frame timeline keyframes when mic is idle) directly into Jarvis's conversation context queue.
     */
    fun toggleAsyncVideoForAi() {
        scope.launch {
            if (!_state.value.asyncRecordingVideo) {
                asyncVideoBeforeHandles = media.captures.value.map { it.handle }.toSet()
                val ok = shutter.video(VideoKind.VIDEO)
                if (ok) {
                    _state.update { it.copy(asyncRecordingVideo = true) }
                }
            } else {
                _state.update { it.copy(asyncRecordingVideo = false, asyncCapturingPhoto = true) }
                programmaticCapturesInFlight.incrementAndGet()
                try {
                    shutter.stop()
                    val wantFrames = if (micJob?.isActive == true) 1 else 4
                    val clip = collectFinishedVideoClipPayload(asyncVideoBeforeHandles, extractFrames = wantFrames)
                    val frames = clip.optJSONArray("frames")
                    if (clip.optBoolean("ok") && frames != null && frames.length() > 0) {
                        val cid = clip.optString("captureId", "vid-${System.currentTimeMillis()}")
                        lastPushedPreviewHandle = cid
                        seenPreviewHandles.add(cid)
                        socket?.send(
                            JSONObject()
                                .put("type", "camera.context_queued")
                                .put("kind", "video")
                                .put("captureId", cid)
                                .put("captureMode", clip.optString("captureMode", "agentic_async_video"))
                                .put("takenAt", System.currentTimeMillis())
                                .put("frames", frames)
                                .toString(),
                        )
                        _state.update { it.copy(queuedVisualCount = it.queuedVisualCount + frames.length()) }
                    }
                } finally {
                    programmaticCapturesInFlight.decrementAndGet()
                    _state.update { it.copy(asyncCapturingPhoto = false) }
                }
            }
        }
    }

    private fun loadConfig(): JarvisConfig {
        val seedUrl = BuildConfig.JARVIS_SEED_URL.trim()
        val seedTok = BuildConfig.JARVIS_SEED_TOKEN.trim()
        val currentSeedSig = if (seedUrl.isNotEmpty() && seedTok.isNotEmpty()) "$seedUrl#${seedTok.hashCode()}" else ""
        val lastAppliedSeedSig = prefs.getString("last_applied_seed_sig", null).orEmpty()
        if (currentSeedSig.isNotEmpty() && currentSeedSig != lastAppliedSeedSig) {
            prefs.edit()
                .putString("server_url", seedUrl)
                .putString("token", seedTok)
                .putString("last_applied_seed_sig", currentSeedSig)
                .remove("last_lan_url")
                .remove("last_tailscale_url")
                .apply()
        }
        val savedUrl = prefs.getString("server_url", null)
        val savedTok = prefs.getString("token", null)
        return JarvisConfig(
            enabled = prefs.getBoolean("enabled", true),
            serverUrl = (savedUrl ?: seedUrl).trim(),
            token = (savedTok ?: seedTok).trim(),
            hudEnabled = prefs.getBoolean("hud_enabled", true),
            preferPhoneMic = prefs.getBoolean("prefer_phone_mic", false),
            handsFreeWake = prefs.getBoolean("hands_free_wake", true),
            disableNativeHeyMeta = prefs.getBoolean("disable_native_hey_meta", true),
            fullDuplexBargeIn = prefs.getBoolean("full_duplex_barge_in", false),
        )
    }

    private fun loadInitialVoiceState(): JarvisState {
        val savedVoiceId = prefs.getString("voice_id", PhoneVoiceCatalog.DEFAULT_VOICE_ID)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: PhoneVoiceCatalog.DEFAULT_VOICE_ID
        val spec = PhoneVoiceCatalog.resolve(savedVoiceId)
        val savedMode = prefs.getString("tts_mode", "auto")?.trim()?.takeIf { it in setOf("auto", "local") } ?: "auto"
        return JarvisState(
            voiceId = spec.id,
            voiceLabel = spec.label,
            ttsMode = savedMode,
            activeBackend = if (savedMode == "local") "phone-system-offline" else "phone-5g-edge+offline",
            availableVoices = PhoneVoiceCatalog.options(),
        )
    }

    private fun loadUserProfile(): JarvisUserProfile = JarvisUserProfile(
        displayName = prefs.getString("user_display_name", "")?.trim().orEmpty(),
        personaNote = prefs.getString("user_persona_note", "")?.trim().orEmpty(),
        speakTextReplies = prefs.getBoolean("speak_text_replies", false),
        pushTextRepliesToHud = prefs.getBoolean("push_text_replies_hud", false),
    )

    fun updateUserProfile(transform: (JarvisUserProfile) -> JarvisUserProfile) {
        val next = transform(_userProfile.value)
        prefs.edit()
            .putString("user_display_name", next.displayName.trim())
            .putString("user_persona_note", next.personaNote.trim())
            .putBoolean("speak_text_replies", next.speakTextReplies)
            .putBoolean("push_text_replies_hud", next.pushTextRepliesToHud)
            .apply()
        _userProfile.value = next
    }

    private fun candidateHttpBases(): List<String> {
        val cfg = _config.value
        return buildList {
            if (cfg.serverUrl.isNotBlank()) runCatching { normalizeHttpBaseUrl(cfg.serverUrl) }.getOrNull()?.let(::add)
            add("http://127.0.0.1:18768")
            prefs.getString("last_tailscale_url", null)?.trim()?.takeIf { it.isNotEmpty() }?.let {
                runCatching { normalizeHttpBaseUrl(it) }.getOrNull()?.let(::add)
            }
            prefs.getString("last_lan_url", null)?.trim()?.takeIf { it.isNotEmpty() }?.let {
                runCatching { normalizeHttpBaseUrl(it) }.getOrNull()?.let(::add)
            }
        }.distinct()
    }

    /** Fetch full conversation history with the persistent Mac Codex Master Thread. */
    fun refreshHistory(limit: Int = 80) {
        val cfg = _config.value
        if (!cfg.configured) return
        scope.launch {
            _historyLoading.value = true
            try {
                val client = http.newBuilder().connectTimeout(3, TimeUnit.SECONDS).readTimeout(12, TimeUnit.SECONDS).build()
                for (base in candidateHttpBases()) {
                    val req = Request.Builder()
                        .url("$base/api/v1/history?limit=$limit")
                        .header("Authorization", "Bearer ${cfg.token.trim()}")
                        .get()
                        .build()
                    val bodyStr = runCatching {
                        client.newCall(req).execute().use { resp ->
                            if (resp.isSuccessful) resp.body.string() else null
                        }
                    }.getOrNull() ?: continue
                    val root = runCatching { JSONObject(bodyStr) }.getOrNull() ?: continue
                    if (!root.optBoolean("ok")) continue
                    val turnsArr = root.optJSONArray("turns") ?: JSONArray()
                    val parsed = ArrayList<JarvisChatTurn>(turnsArr.length() + 1)
                    for (i in 0 until turnsArr.length()) {
                        val o = turnsArr.optJSONObject(i) ?: continue
                        val tid = o.optString("turnId").ifBlank { "hist-$i" }
                        parsed.add(
                            JarvisChatTurn(
                                turnId = tid,
                                question = o.optString("question"),
                                answer = o.optString("answer"),
                                images = parseChatImages(o.optJSONArray("images")),
                                tools = parseStringList(o.optJSONArray("tools")),
                                hasVisualContext = o.optBoolean("hasVisualContext", false),
                                streaming = o.optString("status") == "inProgress",
                            ),
                        )
                    }
                    val activeObj = root.optJSONObject("activeTurn")
                    if (activeObj != null) {
                        val activeTid = activeObj.optString("turnId")
                        val activeQ = activeObj.optString("transcript")
                        val activeA = activeObj.optString("streamingAnswer")
                        val activeAct = activeObj.optString("activity")
                        if (activeTid.isNotBlank() && (activeQ.isNotBlank() || activeA.isNotBlank())) {
                            val existingIdx = parsed.indexOfFirst { it.turnId == activeTid }
                            if (existingIdx >= 0) {
                                parsed[existingIdx] = parsed[existingIdx].copy(
                                    answer = activeA.ifBlank { parsed[existingIdx].answer },
                                    streaming = true,
                                    activity = activeAct,
                                )
                            } else {
                                parsed.add(
                                    JarvisChatTurn(
                                        turnId = activeTid,
                                        question = activeQ,
                                        answer = activeA,
                                        streaming = true,
                                        activity = activeAct,
                                    ),
                                )
                            }
                        }
                    }
                    _totalMasterTurns.value = maxOf(root.optInt("totalTurns", parsed.size), parsed.size)
                    _history.value = parsed
                    break
                }
            } finally {
                _historyLoading.value = false
            }
        }
    }

    /** Prepare a phone gallery photo or screenshot attachment for sending to Mac Codex (max side 1920px JPEG). */
    suspend fun prepareChatAttachment(uri: Uri): JarvisPendingAttachment? = withContext(Dispatchers.IO) {
        runCatching {
            val rawBytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@runCatching null
            if (rawBytes.isEmpty()) return@runCatching null
            val rotation = runCatching {
                val exif = ExifInterface(ByteArrayInputStream(rawBytes))
                when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            }.getOrDefault(0f)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
            val srcMax = maxOf(bounds.outWidth, bounds.outHeight)
            if (srcMax <= 0) return@runCatching null
            var sample = 1
            while (srcMax / (sample * 2) >= 1920) sample *= 2
            val decoded = BitmapFactory.decodeByteArray(
                rawBytes,
                0,
                rawBytes.size,
                BitmapFactory.Options().apply { inSampleSize = sample },
            ) ?: return@runCatching null
            val oriented = if (rotation != 0f) {
                val m = Matrix().apply { postRotate(rotation) }
                Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, m, true).also {
                    if (it !== decoded) decoded.recycle()
                }
            } else decoded
            val curMax = maxOf(oriented.width, oriented.height)
            val scaled = if (curMax > 1920) {
                val ratio = 1920f / curMax.toFloat()
                val nw = (oriented.width * ratio).toInt().coerceAtLeast(1)
                val nh = (oriented.height * ratio).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(oriented, nw, nh, true).also {
                    if (it !== oriented) oriented.recycle()
                }
            } else oriented
            val outW = scaled.width
            val outH = scaled.height
            val jpegOut = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 86, jpegOut)
            val b64 = Base64.getEncoder().encodeToString(jpegOut.toByteArray())
            val thumbMax = maxOf(outW, outH)
            val thumbBmp = if (thumbMax > 320) {
                val tr = 320f / thumbMax.toFloat()
                Bitmap.createScaledBitmap(
                    scaled,
                    (outW * tr).toInt().coerceAtLeast(1),
                    (outH * tr).toInt().coerceAtLeast(1),
                    true,
                ).also { if (it !== scaled) scaled.recycle() }
            } else scaled
            val id = "att-${System.currentTimeMillis()}-${(100..999).random()}"
            val imgBitmap = thumbBmp.asImageBitmap()
            photoBitmapCache.put("local_$id.jpg", imgBitmap)
            JarvisPendingAttachment(
                id = id,
                uri = uri,
                preview = imgBitmap,
                jpegBase64 = b64,
                width = outW,
                height = outH,
            )
        }.getOrNull()
    }

    /** Send a manual typed text and/or attached images directly to the Jarvis Master Thread. */
    fun sendTextPrompt(
        text: String,
        snapPhoto: Boolean = false,
        attachments: List<JarvisPendingAttachment> = emptyList(),
    ) {
        val clean = text.trim().ifEmpty {
            if (attachments.isNotEmpty() || snapPhoto) "请结合附图帮我分析。" else ""
        }
        if (clean.isEmpty()) return
        ensureStarted()
        val profile = _userProfile.value
        val note = profile.buildPromptNote()
        pendingChatPushHud = profile.pushTextRepliesToHud
        val optimisticId = "pending-${System.currentTimeMillis()}"
        val optimisticImages = attachments.map { att ->
            val key = "local_${att.id}.jpg"
            photoBitmapCache.put(key, att.preview)
            JarvisChatImage(filename = key, exists = true)
        }
        _history.update { list ->
            list + JarvisChatTurn(
                turnId = optimisticId,
                question = clean,
                answer = "",
                images = optimisticImages,
                hasVisualContext = snapPhoto || attachments.isNotEmpty() || _state.value.queuedVisualCount > 0,
                streaming = true,
                activity = when {
                    snapPhoto -> "正在拍摄第一视角画面"
                    attachments.isNotEmpty() -> "正在上传图片并分析"
                    else -> "Jarvis 思考中"
                },
            )
        }
        val imagesArr = JSONArray().apply {
            attachments.take(4).forEach { att ->
                put(JSONObject().put("jpegBase64", att.jpegBase64))
            }
        }
        val ws = socket
        // Send text-only prompts immediately over WebSocket; use HTTP POST when carrying heavy base64 images so audio WS stays uncongested.
        if (ws != null && attachments.isEmpty()) {
            val payload = JSONObject()
                .put("type", "chat.send")
                .put("text", clean)
                .put("speak", profile.speakTextReplies)
                .put("pushHud", profile.pushTextRepliesToHud)
                .put("snapPhoto", snapPhoto)
                .put("profileNote", note)
            if (ws.send(payload.toString())) return
        }
        val cfg = _config.value
        if (!cfg.configured) {
            _history.update { list -> list.filterNot { it.turnId == optimisticId } }
            _state.update { it.copy(lastError = "尚未配置 Mac 服务地址与令牌") }
            return
        }
        scope.launch {
            val bodyObj = JSONObject()
                .put("text", clean)
                .put("speak", profile.speakTextReplies)
                .put("pushHud", profile.pushTextRepliesToHud)
                .put("snapPhoto", snapPhoto)
                .put("profileNote", note)
            if (imagesArr.length() > 0) bodyObj.put("images", imagesArr)
            val bodyJson = bodyObj.toString()
            val client = http.newBuilder().connectTimeout(4, TimeUnit.SECONDS).readTimeout(25, TimeUnit.SECONDS).build()
            var sent = false
            for (base in candidateHttpBases()) {
                val req = Request.Builder()
                    .url("$base/api/v1/chat/send")
                    .header("Authorization", "Bearer ${cfg.token.trim()}")
                    .post(bodyJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()
                val ok = runCatching {
                    client.newCall(req).execute().use { it.isSuccessful }
                }.getOrDefault(false)
                if (ok) {
                    sent = true
                    break
                }
            }
            if (!sent && ws != null && attachments.isNotEmpty()) {
                val wsPayload = bodyObj.put("type", "chat.send").toString()
                sent = ws.send(wsPayload)
            }
            if (!sent) {
                _history.update { list -> list.filterNot { it.turnId == optimisticId } }
                _state.update { it.copy(lastError = "发送失败，请检查 Mac 上的 jarvisd 是否在线") }
            }
        }
    }

    /**
     * Play any chat bubble's text directly on the phone over 5G streaming neural TTS -> Bluetooth A2DP to glasses.
     * Zero audio or request traffic traverses the Tailscale tunnel to Mac mini.
     */
    fun speakMessageOnGlasses(text: String) {
        val clean = stripMarkdownForSpeechAndHud(text)
        if (clean.isEmpty()) return
        val now = SystemClock.elapsedRealtime()
        if (clean == lastLocalSpeakText && now - lastLocalSpeakElapsedMs < 280L && _state.value.phase == JarvisPhase.SPEAKING) {
            return
        }
        lastLocalSpeakText = clean
        lastLocalSpeakElapsedMs = now
        ensureStarted()
        val curPhase = _state.value.phase
        if (curPhase == JarvisPhase.THINKING || (curPhase == JarvisPhase.SPEAKING && phoneSpeech == null)) {
            socket?.send(JSONObject().put("type", "button.cancel").toString())
        }
        val localTurnId = "local-speak-${System.currentTimeMillis()}"
        speakFullTextOnPhone(
            turnId = localTurnId,
            text = clean,
            voiceId = _state.value.voiceId,
            ttsMode = _state.value.ttsMode,
            notifyServerDone = false,
        )
    }

    /**
     * Show any chat bubble's paginated document on the glasses 28sp Teleprompter HUD.
     * Renders Page 1 locally over Bluetooth in 0ms (zero 5G round-trip delay) AND syncs deck state to `jarvisd`.
     */
    fun pushMessageToHud(text: String) {
        val clean = stripMarkdownForSpeechAndHud(text)
        if (clean.isEmpty()) return
        ensureStarted()
        val (pages, offsets) = paginateLocalHudWithOffsets(clean)
        if (pages.isNotEmpty() && _config.value.hudEnabled) {
            localHudPages = pages
            localHudPageOffsets = offsets
            // Phone-paginated deck: page flips stay local and only the cursor is reported to jarvisd.
            localHudTurnId = "hud-${SystemClock.elapsedRealtime()}"
            localHudManualOverride = false
            val firstRendered = formatLocalHudPage(pages, 0)
            if (connection.state.value.link == LinkState.READY) {
                teleprompter.show(firstRendered, PrompterLook(sizeSp = 28.0, paged = true, followVoice = false))
            } else {
                _state.update { it.copy(lastError = "眼镜蓝牙未连接，无法投屏到镜片") }
            }
            _state.update {
                it.copy(
                    hudActive = connection.state.value.link == LinkState.READY,
                    hudShowingDeck = pages.size > 1,
                    hudPageIndex = 0,
                    hudPageCount = pages.size,
                )
            }
        }
        val wsPayload = JSONObject().put("type", "chat.hud").put("text", clean).toString()
        if (socket?.send(wsPayload) == true) return
        val cfg = _config.value
        if (!cfg.configured) return
        scope.launch {
            val bodyJson = JSONObject().put("text", clean).toString()
            val client = http.newBuilder().connectTimeout(4, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).build()
            for (base in candidateHttpBases()) {
                val req = Request.Builder()
                    .url("$base/api/v1/chat/hud")
                    .header("Authorization", "Bearer ${cfg.token.trim()}")
                    .post(bodyJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()
                val ok = runCatching { client.newCall(req).execute().use { it.isSuccessful } }.getOrDefault(false)
                if (ok) break
            }
        }
    }

    /** Navigate or close the active multi-page glasses HUD (`next`, `prev`, `first`, `last`, `goto`, `close`). */
    fun requestHudPage(action: String, page: Int? = null) {
        ensureStarted()
        val act = action.trim().lowercase()
        val pages = localHudPages
        if (act == "close") {
            localHudPages = emptyList()
            localHudTurnId = ""
            teleprompter.close()
            _state.update { it.copy(hudActive = false, hudShowingDeck = false, hudPageIndex = 0) }
        } else if (pages.isNotEmpty() && connection.state.value.link == LinkState.READY) {
            // A manual flip wins over voice-synced auto-paging for the rest of this turn's playback.
            localHudManualOverride = true
            val cur = _state.value.hudPageIndex.coerceIn(0, pages.lastIndex)
            val nxt = when (act) {
                "next" -> (cur + 1).coerceAtMost(pages.lastIndex)
                "prev" -> (cur - 1).coerceAtLeast(0)
                "first" -> 0
                "last" -> pages.lastIndex
                "goto" -> (page ?: cur).coerceIn(0, pages.lastIndex)
                else -> cur
            }
            teleprompter.show(formatLocalHudPage(pages, nxt), PrompterLook(sizeSp = 28.0, paged = true, followVoice = false))
            _state.update { it.copy(hudActive = true, hudShowingDeck = pages.size > 1, hudPageIndex = nxt, hudPageCount = pages.size) }
        }
        if (act != "close" && pages.isNotEmpty() && localHudTurnId.isNotBlank()) {
            // This deck is paginated on the phone: report only the new cursor, so jarvisd does not redraw the page with
            // its own pagination.
            socket?.send(
                JSONObject()
                    .put("type", "hud.local_page")
                    .put("turnId", localHudTurnId)
                    .put("pageIndex", _state.value.hudPageIndex)
                    .put("pageCount", pages.size)
                    .toString(),
            )
            return
        }
        val msg = JSONObject().put("type", "hud.page").put("action", action)
        if (page != null) msg.put("page", page)
        if (socket?.send(msg.toString()) == true) return
        val cfg = _config.value
        if (!cfg.configured) return
        scope.launch {
            val client = http.newBuilder().connectTimeout(3, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS).build()
            val bodyStr = msg.toString()
            for (base in candidateHttpBases()) {
                val req = Request.Builder()
                    .url("$base/api/v1/hud/page")
                    .header("Authorization", "Bearer ${cfg.token.trim()}")
                    .post(bodyStr.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()
                val ok = runCatching { client.newCall(req).execute().use { it.isSuccessful } }.getOrDefault(false)
                if (ok) break
            }
        }
    }

    /** Load and LRU-cache an attached turn photo from `jarvisd` (`/api/v1/photos/{filename}`). */
    suspend fun loadChatPhoto(filename: String): ImageBitmap? {
        val safe = filename.trim()
        if (safe.isEmpty()) return null
        photoBitmapCache.get(safe)?.let { return it }
        val cfg = _config.value
        if (!cfg.configured) return null
        return withContext(Dispatchers.IO) {
            photoBitmapCache.get(safe)?.let { return@withContext it }
            val client = http.newBuilder().connectTimeout(3, TimeUnit.SECONDS).readTimeout(12, TimeUnit.SECONDS).build()
            for (base in candidateHttpBases()) {
                val req = Request.Builder()
                    .url("$base/api/v1/photos/$safe")
                    .header("Authorization", "Bearer ${cfg.token.trim()}")
                    .get()
                    .build()
                val bytes = runCatching {
                    client.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) resp.body.bytes() else null
                    }
                }.getOrNull() ?: continue
                val bmp = runCatching {
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                }.getOrNull() ?: continue
                photoBitmapCache.put(safe, bmp)
                return@withContext bmp
            }
            null
        }
    }

    private fun parseChatImages(arr: JSONArray?): List<JarvisChatImage> {
        if (arr == null) return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val fn = o.optString("filename")
                if (fn.isNotBlank()) add(JarvisChatImage(filename = fn, exists = o.optBoolean("exists", true)))
            }
        }
    }

    private fun parseStringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val s = arr.optString(i)
                if (s.isNotBlank()) add(s)
            }
        }
    }

    fun updateConfig(transform: (JarvisConfig) -> JarvisConfig) {
        val next = transform(_config.value)
        prefs.edit()
            .putBoolean("enabled", next.enabled)
            .putString("server_url", next.serverUrl.trim())
            .putString("token", next.token.trim())
            .putBoolean("hud_enabled", next.hudEnabled)
            .putBoolean("prefer_phone_mic", next.preferPhoneMic)
            .putBoolean("hands_free_wake", next.handsFreeWake)
            .putBoolean("disable_native_hey_meta", next.disableNativeHeyMeta)
            .putBoolean("full_duplex_barge_in", next.fullDuplexBargeIn)
            .apply()
        val prevDisableMeta = _config.value.disableNativeHeyMeta
        val reconnectNeeded = next.enabled != _config.value.enabled ||
            next.serverUrl.trim() != _config.value.serverUrl.trim() ||
            next.token.trim() != _config.value.token.trim()
        _config.value = next
        if (!next.fullDuplexBargeIn && bargePromotedTurnId.isEmpty()) stopBargeInMonitor()
        if (next.enabled) {
            if (assistantStore.config.value.enabled) assistantStore.update { it.copy(enabled = false) }
            if (next.handsFreeWake) ensureGlassesWakeArmed(force = next.disableNativeHeyMeta != prevDisableMeta)
        }
        if (!next.hudEnabled) teleprompter.close()
        if (reconnectNeeded) restartConnection()
    }

    private fun closeStaleWakeEnrollmentSessions() {
        val serial = connection.pair.value
        val wwPrefs = runCatching { pairPrefs(context, WakeWordModel.PREFS, serial) }.getOrNull() ?: return
        val lingering = wwPrefs.getStringSet("open_sessions", null).orEmpty().toSet()
        if (lingering.isEmpty()) return
        scope.launch {
            val remaining = lingering.toMutableSet()
            for (sid in lingering) {
                if (runCatching { assistant.wakeWord.end(sid) }.getOrDefault(false)) {
                    remaining.remove(sid)
                }
            }
            wwPrefs.edit().putStringSet("open_sessions", remaining).apply()
        }
    }

    private fun ensureGlassesWakeArmed(force: Boolean = false) {
        if (connection.state.value.link != LinkState.READY) {
            lastArmedWakeSig = ""
            return
        }
        if (glassesSettings.state.value.readAt == null) return
        val devId = connection.state.value.info?.deviceUuid.orEmpty()
        val hasEnrolledPhrase = !assistant.customWakePhrase.isNullOrBlank()
        val sig = "$devId:${_config.value.disableNativeHeyMeta}:$hasEnrolledPhrase"
        if (!force && sig == lastArmedWakeSig) return
        lastArmedWakeSig = sig

        closeStaleWakeEnrollmentSessions()

        // On v131 firmware, `wakeword_enabled` powers the entire Qualcomm hardware wake-word DSP HAL (including custom
        // "Hey Jarvis"), so keep `wakeword_enabled = true` + `custom_wake_word_enabled = true` + `hatch_enabled = true`,
        // while muting Meta's native wake chime (`wakeword_sound_enabled = false`) when `disableNativeHeyMeta` is on!
        if (glassesSettings.value("assistant_enabled") == "false") {
            glassesSettings.writeQuietly("assistant_enabled", "true")
        }
        if (glassesSettings.value("wakeword_enabled") == "false") {
            glassesSettings.writeQuietly("wakeword_enabled", "true")
        }
        if (hasEnrolledPhrase) {
            if (glassesSettings.value("custom_wake_word_enabled") == "false") {
                glassesSettings.writeQuietly("custom_wake_word_enabled", "true")
            }
            if (glassesSettings.value("hatch_enabled") == "false") {
                glassesSettings.writeQuietly("hatch_enabled", "true")
            }
        }
        val wantSound = if (_config.value.disableNativeHeyMeta) "false" else "true"
        if (glassesSettings.value("wakeword_sound_enabled") != null &&
            glassesSettings.value("wakeword_sound_enabled") != wantSound
        ) {
            glassesSettings.writeQuietly("wakeword_sound_enabled", wantSound)
        }
    }

    private fun syncLocalWakeState() {
        val phrase = assistant.customWakePhrase?.trim().orEmpty()
        val cwwOn = glassesSettings.value("custom_wake_word_enabled") == "true"
        _state.update {
            it.copy(
                customWakePhrase = phrase,
                customWakeEnabled = cwwOn && phrase.isNotBlank(),
            )
        }
    }

    fun ensureStarted() {
        if (connection.state.value.link != LinkState.READY) {
            runCatching { GlassesService.reconnect(context) }
        }
        // Keep AutoImport on CHARGING so AutoImport's 15s background timer never hijacks Wi-Fi Direct mid-conversation;
        // JarvisBridge's own idle watcher handles post-turn sync safely.
        if (prefs.getBoolean("auto_import_primed", false)) {
            prefs.edit().putBoolean("auto_import_primed", false).apply()
            if (importChoice.mode.value == AutoImport.ALWAYS) {
                importChoice.set(AutoImport.CHARGING)
            }
        }
        if ( _config.value.enabled && assistantStore.config.value.enabled ) {
            assistantStore.update { it.copy(enabled = false) }
        }
        if (!watchingDevice) {
            watchingDevice = true
            phoneTts.prewarmDns(scope)
            assistant.setBridgeActive(true)
            assistant.jarvisWakeInterceptor = object : JarvisWakeInterceptor {
                override val active: Boolean
                    get() = _config.value.enabled && _config.value.handsFreeWake && _config.value.configured

                override fun onWakeDetected(interactionId: String, customWakePhrase: String?) {
                    handleHardwareWakeDetected(interactionId, customWakePhrase)
                }

                override fun onWakeDismissedReady(interactionId: String, customWakePhrase: String?) {
                    handleHardwareWakeDismissedReady(interactionId, customWakePhrase)
                }
            }
            scope.launch {
                glassesSettings.state
                    .map { (it.readAt != null) to (it.stored["custom_wake_word_enabled"] ?: "") }
                    .distinctUntilChanged()
                    .collect {
                        syncLocalWakeState()
                        if (_config.value.enabled && _config.value.handsFreeWake) ensureGlassesWakeArmed()
                    }
            }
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
                    .collect {
                        syncLocalWakeState()
                        if (_config.value.enabled && _config.value.handsFreeWake) ensureGlassesWakeArmed()
                        pushDeviceState()
                    }
            }
            scope.launch {
                virtualBand.state
                    .map { it.ready }
                    .distinctUntilChanged()
                    .collect { pushDeviceState() }
            }
            // Watch physical shutter presses on the glasses: refresh capture list over Bluetooth (~1s preview)
            // and schedule non-blocking background 12MP gallery sync once voice conversation is idle.
            scope.launch {
                connection.state
                    .map { it.device?.camera }
                    .distinctUntilChanged()
                    .collect { cam ->
                        if ((cam == CAMERA_PHOTO_STARTED || cam == CAMERA_PREVIEW_PHOTO_STARTED) && programmaticCapturesInFlight.get() == 0) {
                            delay(650)
                            media.refresh()
                            scheduleIdleGallerySync()
                        }
                    }
            }
            // As soon as any new physical-shutter photo OR video's ~1s Bluetooth preview JPEG arrives on the phone, proactively push it to Mac jarvisd!
            scope.launch {
                var seeded = false
                combine(media.captures, media.previews) { list, prevs ->
                    if (!seeded) {
                        for (existing in list) seenPreviewHandles.add(existing.handle)
                    }
                    val newest = list.firstOrNull { it.isMedia } ?: return@combine null
                    val file = newest.preview?.id?.let { prevs[it] }?.takeIf { it.exists() } ?: return@combine null
                    newest to file
                }.collect { pair ->
                    if (pair == null) return@collect
                    val (capture, previewFile) = pair
                    if (!seeded) {
                        seeded = true
                        seenPreviewHandles.add(capture.handle)
                        lastPushedPreviewHandle = capture.handle
                        return@collect
                    }
                    if (programmaticCapturesInFlight.get() > 0) return@collect
                    // Never re-push an older capture when a newer one gets removed after phone gallery import!
                    if (!seenPreviewHandles.add(capture.handle)) return@collect
                    lastPushedPreviewHandle = capture.handle
                    val ws = socket ?: return@collect
                    val raw = runCatching { previewFile.readBytes() }.getOrNull() ?: return@collect
                    val (jpeg, bounds) = decodeUprightJpeg(raw, maxSide = 2560, quality = 90) ?: (raw to imageBounds(raw))
                    ws.send(
                        JSONObject()
                            .put("type", "camera.preview_pushed")
                            .put("captureId", capture.handle)
                            .put("mediaType", capture.type.name)
                            .put("takenAt", capture.takenAtMillis ?: System.currentTimeMillis())
                            .put("width", bounds.first)
                            .put("height", bounds.second)
                            .put("jpegBase64", Base64.getEncoder().encodeToString(jpeg))
                            .toString(),
                    )
                    scheduleIdleGallerySync(delayMs = 900L)
                }
            }
            // Whenever a 12MP original still finishes importing into the phone's MediaStore, automatically push a crisp
            // 2560px HD upgrade to jarvisd so any cached 240x320 physical-button thumbnail is replaced transparently!
            scope.launch {
                media.imported.collect { handle ->
                    val ws = socket ?: return@collect
                    val kept = media.index.entries.value[handle] ?: return@collect
                    if (kept.type.name == "VIDEO") return@collect
                    val rawBytes = runCatching {
                        context.contentResolver.openInputStream(Uri.parse(kept.uri))?.use { stream ->
                            val all = stream.readBytes()
                            if (kept.clipBytes > 0 && kept.clipBytes < all.size) {
                                all.copyOf((all.size - kept.clipBytes).toInt())
                            } else all
                        }
                    }.getOrNull() ?: return@collect
                    val (jpeg, bounds) = decodeUprightJpeg(rawBytes, maxSide = 2560, quality = 92)
                        ?: (rawBytes to imageBounds(rawBytes))
                    ws.send(
                        JSONObject()
                            .put("type", "camera.hd_upgraded")
                            .put("captureId", handle)
                            .put("takenAt", kept.takenAt)
                            .put("width", bounds.first)
                            .put("height", bounds.second)
                            .put("jpegBase64", Base64.getEncoder().encodeToString(jpeg))
                            .toString(),
                    )
                }
            }
        }
        if (loopJob?.isActive != true) restartConnection()
    }

    /** Brings 12MP originals over Wi-Fi Direct in the background ONLY while no Bluetooth voice mic is active. */
    private fun scheduleIdleGallerySync(delayMs: Long = 650L) {
        bgSyncJob?.cancel()
        bgSyncJob = scope.launch {
            delay(delayMs)
            while (micJob?.isActive == true) delay(800L)
            delay(250L)
            if (micJob?.isActive != true &&
                connection.state.value.link == LinkState.READY &&
                media.fresh.value.isNotEmpty() &&
                !media.importing.value &&
                !live.usingWifi
            ) {
                media.importAllNew()
            }
        }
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

    private fun preferredVoiceSource(allowPhoneFallback: Boolean = true): String = when {
        _config.value.preferPhoneMic -> "phone"
        connection.state.value.link == LinkState.READY -> "glasses"
        allowPhoneFallback -> "phone"
        else -> "glasses"
    }

    /** Request start/stop/interrupt toggle (from Home card, Chat screen, or lock-screen notification). */
    fun requestToggle(allowPhoneFallback: Boolean = true) {
        ensureStarted()
        val phase = _state.value.phase
        if (phase == JarvisPhase.STARTING || phase == JarvisPhase.RECORDING) {
            finishLocalVoiceTurn(VoiceTurnEnd.SUBMIT)
            return
        }
        // Starting a turn while Jarvis thinks or speaks interrupts it: the new turn's `mic.local_start` makes jarvisd
        // stop Codex and its own playback state, so no extra cancel round trip is needed.
        startLocalVoiceTurn(
            source = preferredVoiceSource(allowPhoneFallback),
            handsFree = false,
            autoEndpoint = false,
            hint = "再次点击发送…",
        )
    }

    /** Explicitly start voice recording (idempotent; [autoEndpoint] = false for press-and-hold Push-to-Talk). */
    fun requestStartVoice(autoEndpoint: Boolean = true, forcePhoneMic: Boolean = false) {
        ensureStarted()
        val src = if (forcePhoneMic) "phone" else preferredVoiceSource(allowPhoneFallback = true)
        startLocalVoiceTurn(
            source = src,
            handsFree = autoEndpoint,
            autoEndpoint = autoEndpoint,
            hint = if (autoEndpoint) "" else "松手即发送…",
        )
    }

    /** Explicitly finish & submit active voice recording (idempotent for Push-to-Talk finger release or Done button). */
    fun requestStopVoice() {
        finishLocalVoiceTurn(VoiceTurnEnd.SUBMIT)
    }

    /** Request cancel/interrupt (from Home card, Chat screen, or lock-screen notification). */
    fun requestCancel() {
        val phase = _state.value.phase
        if (phase == JarvisPhase.STARTING || phase == JarvisPhase.RECORDING) {
            finishLocalVoiceTurn(VoiceTurnEnd.CANCEL)
            return
        }
        stopLocalSpeaker()
        socket?.send(JSONObject().put("type", "button.cancel").toString())
        _state.update { it.copy(phase = JarvisPhase.IDLE) }
    }

    /**
     * Switch the Jarvis voice persona / engine mode. The selection is saved on the phone and the audition is rendered
     * entirely on the phone; jarvisd only persists the choice for its own tools.
     */
    fun setVoice(voiceId: String? = null, ttsMode: String? = null, preview: Boolean = false) {
        ensureStarted()
        _state.update { cur ->
            val targetId = voiceId?.trim()?.takeIf { it.isNotEmpty() } ?: cur.voiceId
            val matched = cur.availableVoices.firstOrNull { it.id == targetId }
            val targetMode = ttsMode?.trim()?.takeIf { it in setOf("auto", "local") } ?: cur.ttsMode
            val spec = PhoneVoiceCatalog.resolve(targetId)
            cur.copy(
                voiceId = spec.id,
                voiceLabel = matched?.label ?: spec.label,
                ttsMode = targetMode,
                activeBackend = if (targetMode == "local") "phone-system-offline" else "phone-5g-edge+offline",
            )
        }
        val cur = _state.value
        prefs.edit().putString("voice_id", cur.voiceId).putString("tts_mode", cur.ttsMode).apply()
        val msg = JSONObject().put("type", "voice.set").put("preview", false)
        if (!voiceId.isNullOrBlank()) msg.put("voiceId", cur.voiceId)
        if (!ttsMode.isNullOrBlank()) msg.put("ttsMode", cur.ttsMode)
        if (socket?.send(msg.toString()) != true) {
            _state.update { it.copy(lastError = "Mac 未连接，音色已保存在本机") }
        }
        if (preview) {
            val spec = PhoneVoiceCatalog.resolve(cur.voiceId)
            val shortName = spec.shortLabel.split(' ').firstOrNull()?.takeIf { it.isNotBlank() } ?: "贾维斯"
            val modeNote = if (cur.ttsMode == "local") "纯本机离线音色" else "高拟真神经音色"
            speakFullTextOnPhone(
                turnId = "preview-${System.currentTimeMillis()}",
                text = "你好，我是$shortName，已为你切换到$modeNote。",
                voiceId = spec.id,
                ttsMode = cur.ttsMode,
                notifyServerDone = false,
            )
        }
    }

    /**
     * Open the microphone at 0 ms on the phone and register the turn with jarvisd. Only turn bookkeeping and the
     * finished, compressed utterance ever cross the tunnel.
     */
    private fun startLocalVoiceTurn(source: String, handsFree: Boolean, autoEndpoint: Boolean, hint: String) {
        if (!_config.value.configured) {
            _state.update { it.copy(lastError = "尚未配置 Mac 服务地址与令牌") }
            return
        }
        if (socket == null && loopJob?.isActive != true) restartConnection()
        val tid = newLocalTurnId()
        stopLocalSpeaker()
        startLocalMic(tid, source, handsFree = handsFree, autoEndpoint = autoEndpoint, hint = hint)
        socket?.send(
            JSONObject()
                .put("type", "mic.local_start")
                .put("turnId", tid)
                .put("source", source)
                .put("handsFree", handsFree)
                .put("autoEndpoint", autoEndpoint)
                .toString(),
        )
    }

    private fun newLocalTurnId(): String =
        "v" + java.util.UUID.randomUUID().toString().replace("-", "").take(7)

    private suspend fun maintainWebSocket() {
        var backoffMs = 1_000L
        var candidateIndex = 0
        while (scope.isActive) {
            val cfg = _config.value
            if (!cfg.enabled || !cfg.configured) {
                _state.update { it.copy(connected = false) }
                return
            }
            val onWifi = hasLocalWifiIpv4()
            val primary = cfg.serverUrl.trim()
            val candidates = buildList {
                add(primary)
                prefs.getString("last_tailscale_url", null)?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
                if (onWifi) {
                    prefs.getString("last_lan_url", null)?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
                }
                if (onWifi || !primary.contains("://100.")) {
                    add("http://127.0.0.1:18768")
                }
            }.distinct()
            val chosenBase = candidates[candidateIndex % candidates.size]
            val closed = kotlinx.coroutines.CompletableDeferred<Unit>()
            var opened = false
            val wsUrl = runCatching { normalizeBridgeWsUrl(chosenBase) }.getOrElse {
                candidateIndex++
                if (candidateIndex >= candidates.size) {
                    _state.update { s -> s.copy(connected = false, lastError = "地址格式无效") }
                    return
                }
                continue
            }
            val req = Request.Builder()
                .url(wsUrl)
                .header("Authorization", "Bearer ${cfg.token.trim()}")
                .build()
            val ws = http.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    opened = true
                    socket = webSocket
                    backoffMs = 1_000L
                    _state.update { it.copy(connected = true, lastError = "") }
                    pushDeviceState(webSocket)
                    refreshHistory()
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    runCatching { handleServerJson(webSocket, JSONObject(text)) }
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    speakerQueue?.trySend(decodeTtsWireFrame(bytes.toByteArray()))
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
                // A phone-owned voice turn keeps recording across a tunnel flap: the finished utterance is retried over
                // HTTP. Only jarvisd-driven playback is bound to this socket.
                speakerQueue?.close()
                _state.update {
                    val recording = it.phase == JarvisPhase.STARTING || it.phase == JarvisPhase.RECORDING
                    val uploading = it.phase == JarvisPhase.THINKING && pendingVoiceUpload != null
                    val playing = speakerJob?.isActive == true || phoneSpeech != null
                    it.copy(
                        connected = false,
                        phase = if (recording || uploading || playing) it.phase else JarvisPhase.IDLE,
                    )
                }
                retryUnacknowledgedVoiceUpload()
                ws.cancel()
            }
            if (!opened) {
                candidateIndex++
                delay(if (candidateIndex % candidates.size != 0) 250L else backoffMs)
                if (candidateIndex % candidates.size == 0) {
                    backoffMs = minOf(backoffMs * 2, 6_000L)
                }
            } else {
                delay(1_000L)
            }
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
            .put("volume", s.device?.volume?.percent?.toInt() ?: JSONObject.NULL)
            .put("hinge", s.device?.hinge ?: JSONObject.NULL)
            .put("mount", s.device?.mount ?: JSONObject.NULL)
            .put("virtualBandReady", virtualBand.state.value.ready)
            .put("customWakePhrase", assistant.customWakePhrase?.trim().orEmpty())
            .put("phoneTailscaleIp", detectPhoneIp(tailscaleOnly = true) ?: JSONObject.NULL)
            .put("model", s.info?.model.orEmpty())
            .put("firmware", s.info?.wearablesRelease?.ifBlank { s.info?.build }.orEmpty())
            .put("ttsCodec", "adpcm")
            // Capabilities jarvisd routes on: the phone synthesizes streamed text clauses itself and uploads finished
            // utterances as compressed files instead of streaming live microphone PCM.
            .put("ttsEngine", "phone_edge")
            .put("audioInput", "codex_direct")
        ws.send(payload.toString())
    }

    private fun markVoiceUploadAcked(turnId: String) {
        val pending = pendingVoiceUpload ?: return
        if (pending.turnId == turnId) pendingVoiceUpload = null
    }

    private fun handleServerJson(ws: WebSocket, msg: JSONObject) {
        when (msg.optString("type")) {
            "bridge.welcome", "state.sync" -> {
                val remote = msg.optJSONObject("state") ?: return
                applyRemoteState(remote)
                // jarvisd opening the Codex turn for an uploaded utterance acknowledges that the upload arrived.
                val remotePhase = remote.optString("phase")
                if ((remotePhase == "thinking" || remotePhase == "speaking") &&
                    remote.optString("turnId") == pendingVoiceUpload?.turnId
                ) {
                    markVoiceUploadAcked(remote.optString("turnId"))
                }
            }
            "mic.start" -> {
                val turnId = msg.optString("turnId")
                val source = msg.optString("source", "glasses")
                val earcon = msg.optString("earcon")
                if (earcon.isNotBlank()) {
                    scope.launch { playEarconSync(earcon) }
                }
                startLocalMic(
                    turnId,
                    source,
                    handsFree = msg.optBoolean("handsFree", true),
                    autoEndpoint = msg.optBoolean("autoEndpoint", true),
                    noSpeechTimeoutSec = msg.optDouble("noSpeechTimeoutSec", DEFAULT_NO_SPEECH_TIMEOUT_SEC),
                    hint = msg.optString("promptHud"),
                )
            }
            "earcon.play" -> {
                val kind = msg.optString("kind", "submit")
                scope.launch { playEarconSync(kind) }
            }
            "mic.stop" -> {
                if (serverTargetsActiveTurn(msg)) finishLocalVoiceTurn(VoiceTurnEnd.SUBMIT)
            }
            "mic.cancel" -> {
                if (serverTargetsActiveTurn(msg)) finishLocalVoiceTurn(VoiceTurnEnd.CANCEL)
            }
            "tts.start" -> {
                val turnId = msg.optString("turnId")
                if (msg.optString("mode") == "phone") {
                    // Phone-edge TTS: only `tts.clause` text follows, synthesized on this phone over 5G.
                    startPhoneSpeech(turnId, msg)
                } else {
                    startLocalSpeaker(ws, turnId)
                }
            }
            "tts.clause" -> {
                val session = phoneSpeech ?: return
                if (msg.optString("turnId") != session.turnId) return
                session.onClause(
                    index = msg.optInt("index", 0),
                    rawText = msg.optString("text"),
                    charStart = msg.optInt("charStart", 0),
                    charEnd = msg.optInt("charEnd", 0),
                )
                markVoiceUploadAcked(session.turnId)
            }
            "tts.end" -> {
                val session = phoneSpeech
                if (session != null && msg.optString("turnId") == session.turnId) {
                    session.end()
                } else {
                    speakerQueue?.close()
                }
            }
            "tts.interrupt" -> {
                stopLocalSpeaker()
            }
            "hud.show" -> {
                if (_config.value.hudEnabled) {
                    val text = msg.optString("text")
                    val sizeSp = msg.optInt("sizeSp", 28).coerceIn(24, 56).toDouble()
                    val paged = msg.optBoolean("paged", true)
                    val deckTurn = msg.optString("turnId")
                    val localDeck = localHudPages.isNotEmpty() && localHudTurnId.isNotBlank() &&
                        (deckTurn.isBlank() || deckTurn == localHudTurnId)
                    if (msg.has("pageAction") && localDeck) {
                        // jarvisd moved the cursor of a deck this phone paginated itself (REST, MCP or a voice page
                        // command): flip the local pages in step instead of repainting it with jarvisd's own line breaks.
                        localHudManualOverride = true
                        showLocalHudPage(
                            localHudTurnId,
                            msg.optInt("pageIndex", 0),
                            speaking = _state.value.phase == JarvisPhase.SPEAKING,
                            report = false,
                        )
                    } else {
                        if (text.isNotBlank()) {
                            teleprompter.show(text, PrompterLook(sizeSp = sizeSp, paged = paged, followVoice = false))
                        }
                        if (msg.has("pageIndex")) {
                            // jarvisd paginated and painted this deck itself, so later flips go through it.
                            localHudPages = emptyList()
                            localHudTurnId = ""
                            localHudManualOverride = true
                            _state.update {
                                it.copy(
                                    hudActive = true,
                                    hudShowingDeck = msg.optInt("pageCount", 1) > 1,
                                    hudPageIndex = msg.optInt("pageIndex", 0),
                                    hudPageCount = msg.optInt("pageCount", it.hudPageCount),
                                )
                            }
                        }
                    }
                }
            }
            "hud.close" -> {
                teleprompter.close()
                localHudManualOverride = true
                _state.update { it.copy(hudActive = false, hudShowingDeck = false, hudPageIndex = 0) }
            }
            "chat.turn_started" -> {
                val tid = msg.optString("turnId")
                val q = msg.optString("transcript").ifBlank { lastVoiceDisplayLabel }
                val imgs = parseChatImages(msg.optJSONArray("images"))
                if (tid.isNotBlank()) {
                    markVoiceUploadAcked(tid)
                    chatPushHudTurnId = tid
                    chatPushHud = msg.optBoolean("pushHud", pendingChatPushHud)
                    pendingChatPushHud = false
                    _history.update { cur ->
                        // Voice turns carry no transcript, so the optimistic bubble is matched by turn id as well as label.
                        val withoutPending = cur.filterNot {
                            (it.turnId.startsWith("pending-") && it.question == q) || it.turnId == "pending-$tid"
                        }
                        val idx = withoutPending.indexOfFirst { it.turnId == tid }
                        val entry = JarvisChatTurn(
                            turnId = tid,
                            question = q,
                            answer = if (idx >= 0) withoutPending[idx].answer else "",
                            images = imgs.ifEmpty { if (idx >= 0) withoutPending[idx].images else emptyList() },
                            hasVisualContext = imgs.isNotEmpty(),
                            streaming = true,
                            activity = "Jarvis 思考中",
                        )
                        if (idx >= 0) {
                            withoutPending.toMutableList().also { it[idx] = entry }
                        } else {
                            withoutPending + entry
                        }
                    }
                }
            }
            "chat.activity" -> {
                val tid = msg.optString("turnId")
                val label = msg.optString("label")
                if (tid.isNotBlank()) {
                    markVoiceUploadAcked(tid)
                    _history.update { cur ->
                        cur.map { if (it.turnId == tid) it.copy(activity = label, streaming = true) else it }
                    }
                }
            }
            "chat.delta" -> {
                val tid = msg.optString("turnId")
                val textSoFar = msg.optString("text")
                if (tid.isNotBlank() && textSoFar.isNotEmpty()) {
                    markVoiceUploadAcked(tid)
                    _history.update { cur ->
                        val idx = cur.indexOfFirst { it.turnId == tid }
                        if (idx >= 0) {
                            cur.toMutableList().also {
                                it[idx] = it[idx].copy(answer = textSoFar, streaming = true)
                            }
                        } else {
                            cur + JarvisChatTurn(
                                turnId = tid,
                                question = _state.value.transcript.ifBlank { lastVoiceDisplayLabel },
                                answer = textSoFar,
                                streaming = true,
                            )
                        }
                    }
                    if (tid == chatPushHudTurnId && chatPushHud) {
                        streamedAnswerTurnId = tid
                        streamedAnswerText = textSoFar
                        onStreamedAnswerText(tid, textSoFar, isFinal = false)
                    }
                }
            }
            "turn.summary" -> {
                val tid = msg.optString("turnId")
                val q = msg.optString("transcript")
                val fullAns = msg.optString("answer")
                val hudSummary = msg.optString("hud")
                val imgs = parseChatImages(msg.optJSONArray("images"))
                _state.update {
                    it.copy(
                        transcript = q.ifBlank { it.transcript },
                        lastAnswerSummary = hudSummary.ifBlank { fullAns.take(80).ifBlank { it.lastAnswerSummary } },
                    )
                }
                if (tid.isNotBlank() && (q.isNotBlank() || fullAns.isNotBlank())) {
                    var addedNew = false
                    var finalAnswer = fullAns
                    _history.update { cur ->
                        // Voice turns carry no transcript, so the optimistic bubble is matched by turn id as well as label.
                        val withoutPending = cur.filterNot {
                            (it.turnId.startsWith("pending-") && it.question == q) || it.turnId == "pending-$tid"
                        }
                        val idx = withoutPending.indexOfFirst { it.turnId == tid }
                        if (idx >= 0) {
                            val prev = withoutPending[idx]
                            finalAnswer = fullAns.ifBlank { prev.answer }
                            withoutPending.toMutableList().also {
                                it[idx] = prev.copy(
                                    question = q.ifBlank { prev.question },
                                    answer = fullAns.ifBlank { prev.answer },
                                    images = imgs.ifEmpty { prev.images },
                                    hasVisualContext = prev.hasVisualContext || imgs.isNotEmpty(),
                                    streaming = false,
                                    activity = "",
                                )
                            }
                        } else {
                            addedNew = true
                            withoutPending + JarvisChatTurn(
                                turnId = tid,
                                question = q,
                                answer = fullAns,
                                images = imgs,
                                hasVisualContext = imgs.isNotEmpty(),
                                streaming = false,
                            )
                        }
                    }
                    if (addedNew) _totalMasterTurns.update { it + 1 }
                    if (tid == chatPushHudTurnId && chatPushHud) {
                        streamedAnswerTurnId = tid
                        streamedAnswerText = finalAnswer
                        onStreamedAnswerText(tid, finalAnswer, isFinal = true)
                    }
                }
            }
            "camera.snap" -> {
                val reqId = msg.optString("requestId")
                val highRes = msg.optBoolean("highRes", false)
                val forAiContext = msg.optBoolean("forAiContext", true)
                scope.launch { handleCameraSnap(ws, reqId, highRes, forAiContext) }
            }
            "camera.latest_phone" -> {
                val reqId = msg.optString("requestId")
                val highRes = msg.optBoolean("highRes", false)
                scope.launch { handleCameraLatestPhone(ws, reqId, highRes) }
            }
            "camera.enable_robusta" -> {
                val reqId = msg.optString("requestId")
                scope.launch { handleEnableRobusta(ws, reqId) }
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
            "camera.video_clip" -> {
                val reqId = msg.optString("requestId")
                val durationSec = msg.optInt("durationSec", 4)
                val extractFrames = msg.optInt("extractFrames", 4)
                scope.launch { handleVideoClip(ws, reqId, durationSec, extractFrames) }
            }
            "glasses.control" -> {
                val reqId = msg.optString("requestId")
                scope.launch { handleGlassesControl(ws, reqId, msg) }
            }
            "band.control" -> {
                val reqId = msg.optString("requestId")
                scope.launch { handleBandControl(ws, reqId, msg) }
            }
            "phone.control" -> {
                val reqId = msg.optString("requestId")
                scope.launch { handlePhoneControl(ws, reqId, msg) }
            }
            "pong" -> Unit
        }
    }

    private fun applyRemoteState(remote: JSONObject) {
        val remotePhase = when (remote.optString("phase")) {
            "starting" -> JarvisPhase.STARTING
            "recording" -> JarvisPhase.RECORDING
            "thinking" -> JarvisPhase.THINKING
            "speaking" -> JarvisPhase.SPEAKING
            else -> JarvisPhase.IDLE
        }
        val remoteTurnId = remote.optString("turnId")
        val masterName = remote.optJSONObject("masterThread")?.optString("name").orEmpty()
        val endpoints = remote.optJSONObject("endpoints")
        val lanUrl = endpoints?.optString("lanUrl").orEmpty()
        val tsUrl = endpoints?.optString("tailscaleUrl").takeIf { !it.isNullOrBlank() && it != "null" }.orEmpty()
        if (lanUrl.isNotBlank() || tsUrl.isNotBlank()) {
            prefs.edit().apply {
                if (lanUrl.isNotBlank()) putString("last_lan_url", lanUrl)
                if (tsUrl.isNotBlank()) putString("last_tailscale_url", tsUrl)
            }.apply()
        }
        val err = remote.optString("lastError")
        val transcript = remote.optString("transcript")
        val summary = remote.optString("lastAnswerSummary")
        val hudObj = remote.optJSONObject("hud")
        val voiceObj = remote.optJSONObject("voice")
        val parsedVoices = buildList {
            val arr = voiceObj?.optJSONArray("availableVoices")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id")
                    if (id.isNotBlank()) {
                        add(
                            JarvisVoiceOption(
                                id = id,
                                label = o.optString("label", id),
                                shortLabel = o.optString("shortLabel", id),
                                gender = o.optString("gender", "female"),
                            ),
                        )
                    }
                }
            }
        }
        _state.update { cur ->
            // The phone owns its voice turns: a lagging snapshot for the same turn must never drag a live local
            // recording, or an utterance already uploading, back to "opening microphone" / "recording".
            val sameTurn = remoteTurnId.isNotEmpty() && remoteTurnId == cur.turnId
            val laggingRemoteTurn = sameTurn &&
                (remotePhase == JarvisPhase.STARTING || remotePhase == JarvisPhase.RECORDING) &&
                (cur.phase == JarvisPhase.RECORDING || cur.phase == JarvisPhase.THINKING)
            // "Idle" for another turn (the one jarvisd just interrupted for this barge-in) must not end a local recording.
            val staleRemoteIdle = remotePhase == JarvisPhase.IDLE && !sameTurn &&
                (cur.phase == JarvisPhase.STARTING || cur.phase == JarvisPhase.RECORDING)
            val phase = if (laggingRemoteTurn || staleRemoteIdle) cur.phase else remotePhase
            val enteringRecord = phase == JarvisPhase.RECORDING && cur.phase != JarvisPhase.RECORDING
            cur.copy(
                phase = phase,
                turnId = remoteTurnId.ifBlank { cur.turnId },
                recordingStartedElapsedMs = if (enteringRecord) SystemClock.elapsedRealtime() else if (phase == JarvisPhase.RECORDING) cur.recordingStartedElapsedMs else 0L,
                recordingStartedWallMs = if (enteringRecord) System.currentTimeMillis() else if (phase == JarvisPhase.RECORDING) cur.recordingStartedWallMs else 0L,
                rolloverCount = remote.optInt("rolloverCount", cur.rolloverCount),
                transcript = transcript.ifBlank { cur.transcript },
                lastAnswerSummary = summary.ifBlank { cur.lastAnswerSummary },
                lastError = err,
                masterThreadName = masterName.ifBlank { cur.masterThreadName },
                macLanUrl = lanUrl.ifBlank { cur.macLanUrl },
                macTailscaleUrl = tsUrl.ifBlank { cur.macTailscaleUrl },
                queuedVisualCount = remote.optInt("queuedVisualCount", cur.queuedVisualCount),
                hudActive = hudObj?.optBoolean("active", cur.hudActive) ?: cur.hudActive,
                hudShowingDeck = hudObj?.optBoolean("showingDeck", cur.hudShowingDeck) ?: cur.hudShowingDeck,
                hudPageIndex = hudObj?.optInt("pageIndex", cur.hudPageIndex) ?: cur.hudPageIndex,
                hudPageCount = hudObj?.optInt("pageCount", cur.hudPageCount) ?: cur.hudPageCount,
                voiceId = voiceObj?.optString("voiceId")?.takeIf { it.isNotBlank() } ?: cur.voiceId,
                voiceLabel = voiceObj?.optString("voiceLabel")?.takeIf { it.isNotBlank() } ?: cur.voiceLabel,
                ttsMode = voiceObj?.optString("ttsMode")?.takeIf { it.isNotBlank() } ?: cur.ttsMode,
                // The Mac reports its own synthesis backend; playback on this phone is always phone-rendered.
                activeBackend = cur.activeBackend,
                availableVoices = parsedVoices.ifEmpty { cur.availableVoices },
            )
        }
        val adopted = _state.value
        if (prefs.getString("voice_id", null) != adopted.voiceId || prefs.getString("tts_mode", null) != adopted.ttsMode) {
            prefs.edit().putString("voice_id", adopted.voiceId).putString("tts_mode", adopted.ttsMode).apply()
        }
    }

    /**
     * Open the microphone for one voice turn. The phone owns the whole turn: frames are encoded on-device and
     * endpointed by [PhoneAudioTurnRecorder], so nothing but turn bookkeeping is sent to jarvisd while recording.
     *
     * Red line: the "正在听" prompt is rendered only from `notifyMicLive`, i.e. after the first real non-zero PCM
     * frame, never while the microphone is still being opened.
     */
    private fun startLocalMic(
        turnId: String,
        requestedSource: String,
        fromHardwareWake: Boolean = false,
        handsFree: Boolean = true,
        autoEndpoint: Boolean = true,
        noSpeechTimeoutSec: Double = DEFAULT_NO_SPEECH_TIMEOUT_SEC,
        hint: String = "",
    ) {
        stopLocalMic(keepWakePreRoll = fromHardwareWake)
        stopLocalSpeaker()
        val usePhone = requestedSource == "phone" || _config.value.preferPhoneMic
        activeTurnAutoEndpoint = autoEndpoint
        activeTurnHandsFree = handsFree
        activeTurnBarge = false
        activeTurnPromptHud = hint
        _state.update { it.copy(phase = JarvisPhase.STARTING, turnId = turnId, rolloverCount = 0, transcript = "", lastError = "") }
        val preparingHudJob = if (fromHardwareWake && _config.value.hudEnabled) {
            scope.launch {
                delay(240L)
                if (_state.value.phase == JarvisPhase.STARTING && _state.value.turnId == turnId) {
                    showHudText("◌ 正在开启麦克风…")
                }
            }
        } else null

        fun notifyMicLive(actualSource: String) {
            preparingHudJob?.cancel()
            // First real non-zero PCM frame: the microphone is provably live, so "正在听" may be shown from here on.
            val capture = PhoneVoiceCapture(context)
            val endpointer = PhoneAudioTurnRecorder(autoEndpoint = autoEndpoint, noSpeechTimeoutSec = noSpeechTimeoutSec)
            activeVoiceCapture = capture
            activeTurnEndpointer = endpointer
            val nowMs = SystemClock.elapsedRealtime()
            _state.update {
                it.copy(
                    phase = JarvisPhase.RECORDING,
                    recordingStartedElapsedMs = nowMs,
                    recordingStartedWallMs = System.currentTimeMillis(),
                )
            }
            // Phone-mic pre-roll recovers the first syllables spoken while the glasses microphone was spinning up.
            if (fromHardwareWake) {
                for (pre in consumeWakePreRollIfSpeech()) feedVoiceFrame(capture, endpointer, pre, nowMs)
            }
            if (activeVoiceCapture !== capture) return
            showListeningHud()
            socket?.send(JSONObject().put("type", "mic.started").put("turnId", turnId).put("source", actualSource).toString())
            startListeningHudTicker(turnId, endpointer)
        }

        fun onPcm16k(bytes: ByteArray) {
            val capture = activeVoiceCapture ?: return
            val endpointer = activeTurnEndpointer ?: return
            feedVoiceFrame(capture, endpointer, bytes, SystemClock.elapsedRealtime())
        }

        micJob = scope.launch {
            try {
                if (usePhone) {
                    stopWakePreRoll()
                    streamPhoneMic(
                        onStarted = { notifyMicLive("phone") },
                        onPcm16k = ::onPcm16k,
                    )
                } else {
                    check(
                        connection.state.value.link == LinkState.READY ||
                            run {
                                runCatching { GlassesService.reconnect(context) }
                                withTimeoutOrNull(10_000L) { connection.state.first { it.link == LinkState.READY } } != null
                            },
                    ) { "GLASSES_OFFLINE" }
                    assistant.wakeWord.streamContinuous(
                        onStarted = { notifyMicLive("glasses") },
                        onRollover = { seg ->
                            _state.update { it.copy(rolloverCount = seg) }
                            socket?.send(JSONObject().put("type", "mic.rollover").put("turnId", turnId).put("segment", seg).toString())
                        },
                        onPcm16k = ::onPcm16k,
                    )
                }
            } catch (c: CancellationException) {
                preparingHudJob?.cancel()
                throw c
            } catch (e: Exception) {
                preparingHudJob?.cancel()
                stopWakePreRoll()
                val code = (e.message ?: "MIC_ERROR").take(40)
                _state.update { it.copy(phase = JarvisPhase.IDLE, lastError = code) }
                socket?.send(JSONObject().put("type", "mic.error").put("turnId", turnId).put("error", code).toString())
                stopLocalMic()
            }
        }
    }

    /** True when a jarvisd microphone control message addresses the turn this phone is currently recording. */
    private fun serverTargetsActiveTurn(msg: JSONObject): Boolean {
        val turnId = msg.optString("turnId")
        return turnId.isBlank() || turnId == _state.value.turnId
    }

    private fun showHudText(text: String) {
        if (connection.state.value.link != LinkState.READY) return
        runCatching { teleprompter.show(text, PrompterLook(sizeSp = 28.0, paged = true, followVoice = false)) }
    }

    private fun listeningHudText(): String {
        val s = _state.value
        val secs = ((SystemClock.elapsedRealtime() - s.recordingStartedElapsedMs) / 1000L).coerceAtLeast(0L)
        val lead = if (activeTurnBarge) "● 已打断 · 正在听 " else "● 正在听 "
        val tag = if (!activeTurnBarge && s.queuedVisualCount > 0) " · 📎${s.queuedVisualCount}帧" else ""
        val hint = activeTurnPromptHud.ifBlank {
            if (activeTurnAutoEndpoint) "说完自动发送…" else "说完后再次点击发送…"
        }
        return String.format(Locale.US, "%s%02d:%02d%s\n%s", lead, secs / 60L, secs % 60L, tag, hint)
    }

    private fun showListeningHud() {
        if (_config.value.hudEnabled) showHudText(listeningHudText())
    }

    /** Refresh the on-lens recording clock once per second over Bluetooth; no network traffic is involved. */
    private fun startListeningHudTicker(turnId: String, endpointer: PhoneAudioTurnRecorder) {
        micHudTicker?.cancel()
        micHudTicker = scope.launch {
            while (true) {
                delay(1_000L)
                if (_state.value.phase != JarvisPhase.RECORDING || _state.value.turnId != turnId) break
                if (activeTurnEndpointer !== endpointer) break
                showListeningHud()
                // Safety net for the no-speech timeout if the microphone stream itself stalls.
                val decision = endpointer.decide(SystemClock.elapsedRealtime())
                if (decision != null) {
                    finishLocalVoiceTurn(
                        if (decision == PhoneAudioTurnRecorder.DECISION_SUBMIT) VoiceTurnEnd.SUBMIT else VoiceTurnEnd.NO_SPEECH,
                    )
                    break
                }
            }
        }
    }

    private fun feedVoiceFrame(
        capture: PhoneVoiceCapture,
        endpointer: PhoneAudioTurnRecorder,
        bytes: ByteArray,
        nowMs: Long,
    ) {
        if (bytes.isEmpty()) return
        capture.feed(bytes)
        updateMicLevel(bytes, nowMs)
        val decision = endpointer.onPcm16(bytes, nowMs)
        if (decision != null) {
            finishLocalVoiceTurn(
                if (decision == PhoneAudioTurnRecorder.DECISION_SUBMIT) VoiceTurnEnd.SUBMIT else VoiceTurnEnd.NO_SPEECH,
            )
        }
    }

    private fun updateMicLevel(bytes: ByteArray, nowMs: Long) {
        if (nowMs - lastMicLevelEmitElapsedMs < 45L || bytes.size < 4) return
        lastMicLevelEmitElapsedMs = nowMs
        val norm = ((pcm16LeRms(bytes) * 6.5).coerceIn(0.0, 1.0)).toFloat()
        _micLevel.value = (_micLevel.value * 0.35f + norm * 0.65f).coerceIn(0f, 1f)
    }

    /** End the active voice turn: submit the captured utterance, drop it as silence, or cancel it outright. */
    private fun finishLocalVoiceTurn(end: VoiceTurnEnd) {
        val s = _state.value
        val turnId = s.turnId
        if (s.phase != JarvisPhase.STARTING && s.phase != JarvisPhase.RECORDING) return
        // Detach the capture before stopping so the stop path does not discard the audio that is about to be submitted.
        val capture = activeVoiceCapture
        val endpointer = activeTurnEndpointer
        val handsFree = activeTurnHandsFree
        val barge = activeTurnBarge
        activeVoiceCapture = null
        stopLocalMic()
        when (end) {
            VoiceTurnEnd.CANCEL -> {
                capture?.discard()
                _state.update { it.copy(phase = JarvisPhase.IDLE) }
                socket?.send(
                    JSONObject().put("type", "mic.cancelled").put("turnId", turnId).put("reason", "cancelled").toString(),
                )
                showTransientHud("○ 已取消")
            }
            VoiceTurnEnd.NO_SPEECH -> cancelVoiceTurnWithoutSpeech(turnId, capture)
            VoiceTurnEnd.SUBMIT -> {
                val heardSpeech = endpointer?.opened == true || endpointer?.hasAudibleSpeech == true
                if (capture != null && heardSpeech && capture.durationMs >= PhoneVoiceCapture.MIN_SUBMIT_DURATION_MS) {
                    scope.launch { submitVoiceCapture(turnId, capture, handsFree, barge) }
                } else {
                    cancelVoiceTurnWithoutSpeech(turnId, capture)
                }
            }
        }
    }

    private fun cancelVoiceTurnWithoutSpeech(turnId: String, capture: PhoneVoiceCapture?) {
        capture?.discard()
        _state.update { it.copy(phase = JarvisPhase.IDLE) }
        socket?.send(
            JSONObject().put("type", "mic.cancelled").put("turnId", turnId).put("reason", "no_speech").toString(),
        )
        showTransientHud("○ 未检测到语音")
    }

    /** Draw a short notice on the lens, then blank the display once no new turn has taken it over. */
    private fun showTransientHud(text: String) {
        if (_config.value.hudEnabled) showHudText(text)
        _state.update { it.copy(hudActive = false, hudShowingDeck = false, hudPageIndex = 0) }
        scope.launch {
            delay(1_200L)
            if (_state.value.phase == JarvisPhase.IDLE && !_state.value.hudActive) {
                runCatching { teleprompter.close() }
            }
        }
    }

    /**
     * Encode what was recorded and hand it to jarvisd as one compressed utterance. The user bubble and the "思考中"
     * lens prompt appear immediately; the answer streams back as plain text clauses.
     */
    private suspend fun submitVoiceCapture(turnId: String, capture: PhoneVoiceCapture, handsFree: Boolean, barge: Boolean) {
        _state.update { it.copy(phase = JarvisPhase.THINKING, lastError = "") }
        scope.launch { playEarconSync("submit") }
        val encoded = withContext(Dispatchers.IO) { capture.finish() }
        if (encoded == null || _state.value.phase != JarvisPhase.THINKING || _state.value.turnId != turnId) {
            if (encoded == null) cancelVoiceTurnWithoutSpeech(turnId, null)
            return
        }
        val label = "语音指令 (${String.format(Locale.US, "%.1f", encoded.durationMs / 1000.0)}s)"
        lastVoiceDisplayLabel = label
        pendingChatPushHud = _config.value.hudEnabled
        _state.update { it.copy(transcript = label) }
        if (_config.value.hudEnabled) showHudText("◐ Jarvis 思考中…")
        val optimisticId = "pending-$turnId"
        _history.update { list ->
            list + JarvisChatTurn(
                turnId = optimisticId,
                question = label,
                answer = "",
                hasVisualContext = _state.value.queuedVisualCount > 0,
                streaming = true,
                activity = "Jarvis 思考中",
            )
        }
        val body = JSONObject()
            .put("turnId", turnId)
            .put("format", encoded.format)
            .put("durationMs", encoded.durationMs)
            .put("handsFree", handsFree)
            .put("speak", true)
            .put("pushHud", _config.value.hudEnabled)
            .put("profileNote", _userProfile.value.buildPromptNote())
            .put("audioBase64", Base64.getEncoder().encodeToString(encoded.bytes))
        if (barge) body.put("barge", true)
        if (!sendVoiceUtterance(turnId, body)) {
            _history.update { list -> list.filterNot { it.turnId == optimisticId } }
            _state.update { it.copy(phase = JarvisPhase.IDLE, lastError = "语音发送失败，请检查网络") }
            if (_config.value.hudEnabled) showHudText("! 语音发送失败\n请检查网络后重试")
        }
    }

    /** Upload one finished utterance: over the bridge WebSocket while it is up, otherwise through the HTTP fallback. */
    private suspend fun sendVoiceUtterance(turnId: String, body: JSONObject): Boolean {
        val ws = socket
        if (ws != null) {
            val pending = PendingVoiceUpload(turnId, body)
            pendingVoiceUpload = pending
            if (ws.send(JSONObject(body.toString()).put("type", "mic.audio").toString())) return true
            if (pendingVoiceUpload === pending) pendingVoiceUpload = null
        }
        return postVoiceUtteranceOverHttp(body)
    }

    /** Weak-network fallback: try every known jarvisd base (Tailscale, LAN, USB) with short retries. */
    private suspend fun postVoiceUtteranceOverHttp(body: JSONObject): Boolean = withContext(Dispatchers.IO) {
        val cfg = _config.value
        if (!cfg.configured) return@withContext false
        val payload = body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
        val client = http.newBuilder().connectTimeout(4, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()
        repeat(3) { attempt ->
            for (base in candidateHttpBases()) {
                val req = Request.Builder()
                    .url("$base/api/v1/chat/audio")
                    .header("Authorization", "Bearer ${cfg.token.trim()}")
                    .post(payload)
                    .build()
                val ok = runCatching { client.newCall(req).execute().use { it.isSuccessful } }.getOrDefault(false)
                if (ok) return@withContext true
            }
            if (attempt < 2) delay(500L * (attempt + 1))
        }
        false
    }

    /**
     * The bridge socket dropped before jarvisd confirmed an upload: the frame may never have left the phone, so the
     * utterance is posted again over HTTP. jarvisd de-duplicates by turn id, so a duplicate delivery is harmless.
     */
    private fun retryUnacknowledgedVoiceUpload() {
        val pending = pendingVoiceUpload?.takeIf { !it.acked } ?: return
        pendingVoiceUpload = null
        scope.launch {
            if (postVoiceUtteranceOverHttp(pending.body)) return@launch
            if (socket == null && _state.value.phase == JarvisPhase.THINKING && _state.value.turnId == pending.turnId) {
                _state.update { it.copy(phase = JarvisPhase.IDLE, lastError = "语音发送失败，请检查网络") }
            }
        }
    }

    private fun stopLocalMic(keepWakePreRoll: Boolean = false) {
        _micLevel.value = 0f
        if (!keepWakePreRoll) {
            activeWakeInteractionId = ""
            activeWakeTurnId = ""
            stopWakePreRoll()
        }
        bargePromotedTurnId = ""
        bargeMonitorJob?.cancel()
        bargeMonitorJob = null
        micHudTicker?.cancel()
        micHudTicker = null
        micJob?.cancel()
        micJob = null
        activeVoiceCapture?.discard()
        activeVoiceCapture = null
        activeTurnEndpointer = null
    }

    @SuppressLint("MissingPermission")
    private fun startWakePreRoll() {
        stopWakePreRoll()
        if (_config.value.preferPhoneMic) return
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        wakePreRollJob = scope.launch {
            val minBuf = AudioRecord.getMinBufferSize(16_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = runCatching {
                AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    16_000,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf, 32_000),
                )
            }.getOrNull() ?: return@launch
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                return@launch
            }
            try {
                rec.startRecording()
                val shorts = ShortArray(640) // 40ms @ 16kHz
                while (scope.isActive) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    val n = rec.read(shorts, 0, shorts.size)
                    if (n <= 0) continue
                    var sumSq = 0.0
                    val bb = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
                    for (i in 0 until n) {
                        val s = shorts[i]
                        bb.putShort(s)
                        val v = s.toDouble() / 32768.0
                        sumSq += v * v
                    }
                    val rms = kotlin.math.sqrt(sumSq / n)
                    val bytes = bb.array()
                    synchronized(wakePreRollFrames) {
                        wakePreRollFrames.addLast(bytes)
                        while (wakePreRollFrames.size > 20) wakePreRollFrames.removeFirst()
                        if (rms > wakePreRollPeakRms) wakePreRollPeakRms = rms
                    }
                }
            } catch (_: CancellationException) {
            } catch (_: Exception) {
            } finally {
                runCatching { rec.stop() }
                rec.release()
            }
        }
    }

    private fun stopWakePreRoll() {
        wakePreRollJob?.cancel()
        wakePreRollJob = null
        synchronized(wakePreRollFrames) {
            wakePreRollFrames.clear()
            wakePreRollPeakRms = 0.0
        }
    }

    private fun consumeWakePreRollIfSpeech(): List<ByteArray> {
        wakePreRollJob?.cancel()
        wakePreRollJob = null
        synchronized(wakePreRollFrames) {
            val out = if (wakePreRollPeakRms >= 0.035) wakePreRollFrames.toList() else emptyList()
            wakePreRollFrames.clear()
            wakePreRollPeakRms = 0.0
            return out
        }
    }

    private fun handleHardwareWakeDetected(interactionId: String, customWakePhrase: String?) {
        if (!_config.value.configured) return
        if (socket == null && loopJob?.isActive != true) restartConnection()
        stopLocalSpeaker()
        stopLocalMic()
        val tid = interactionId.replace("-", "").take(8).ifBlank {
            "w${(System.currentTimeMillis() % 10_000_000L)}"
        }
        activeWakeInteractionId = interactionId
        activeWakeTurnId = tid
        syncLocalWakeState()
        startWakePreRoll()
        _state.update {
            it.copy(
                phase = JarvisPhase.STARTING,
                turnId = tid,
                recordingStartedElapsedMs = 0L,
                recordingStartedWallMs = 0L,
                rolloverCount = 0,
                lastError = "",
            )
        }
        socket?.send(
            JSONObject()
                .put("type", "wake.detected")
                .put("interactionId", interactionId)
                .put("turnId", tid)
                .put("customWakePhrase", customWakePhrase?.trim().orEmpty())
                .toString(),
        )
    }

    private fun handleHardwareWakeDismissedReady(interactionId: String, customWakePhrase: String?) {
        if (interactionId != activeWakeInteractionId) return
        val tid = activeWakeTurnId.ifBlank { interactionId.replace("-", "").take(8) }
        activeWakeInteractionId = ""
        activeWakeTurnId = ""
        scope.launch { playEarconSync("ready") }
        val src = if (_config.value.preferPhoneMic) "phone" else "glasses"
        startLocalMic(tid, src, fromHardwareWake = true)
    }

    /**
     * Resolve explicit output device ONLY when needed to override competing wired/USB headsets.
     *
     * Crucial Meta Ray-Ban Display (`greatwhite`) hardware detail:
     * DataX connects over the glasses' BLE L2CAP address (e.g. `...28:A2`), whereas stereo media audio uses the glasses'
     * Classic Bluetooth A2DP address (e.g. `...39:D4`), while an inactive `TYPE_BLE_HEADSET` endpoint also shares the BLE
     * address (`...28:A2`). Matching `TYPE_BLE_HEADSET` by BLE address hijacks AudioTrack away from active A2DP onto a
     * dead LE Audio sink (`restoreTrack_l: dead IAudioTrack`). Always prefer `TYPE_BLUETOOTH_A2DP`, and when A2DP is
     * already the active wireless media route without competing wired outputs, let Android AudioPolicy route natively.
     */
    private fun resolveExplicitGlassesA2dpOverride(am: AudioManager): AudioDeviceInfo? {
        val btAddress = (connection.state.value.target?.link as? GlassesLink.Bluetooth)?.address
        val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val a2dp = outputs.firstOrNull {
            !btAddress.isNullOrBlank() &&
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP &&
                it.address.equals(btAddress, ignoreCase = true)
        } ?: outputs.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP &&
                it.productName.toString().let { name ->
                    name.contains("Meta", ignoreCase = true) ||
                        name.contains("Ray-Ban", ignoreCase = true) ||
                        name.contains("RB", ignoreCase = true) ||
                        name.contains("Display", ignoreCase = true)
                }
        } ?: outputs.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
        }
        if (a2dp != null) {
            val hasCompetingWired = outputs.any {
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_USB_DEVICE
            }
            return if (hasCompetingWired) a2dp else null
        }
        return null
    }

    private fun hasLocalWifiIpv4(): Boolean = runCatching {
        val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching false
        for (nif in Collections.list(ifaces)) {
            if (!nif.isUp || nif.isLoopback) continue
            val name = nif.name.lowercase(Locale.ROOT)
            if (!name.startsWith("wlan") && !name.startsWith("en")) continue
            for (addr in Collections.list(nif.inetAddresses)) {
                if (addr is Inet4Address && !addr.isLoopbackAddress) return@runCatching true
            }
        }
        false
    }.getOrDefault(false)

    /** Play a soft, non-intrusive 24kHz PCM earcon on the glasses over Bluetooth A2DP for pocket confirmation. */
    private suspend fun playEarconSync(kind: String) = withContext(Dispatchers.IO) {
        val rate = 24_000
        val notes: List<Pair<Double, Int>> = when (kind) {
            "ready" -> listOf(587.33 to 45, 880.0 to 55)
            "followup" -> listOf(659.25 to 40, 783.99 to 50)
            "cancel" -> listOf(523.25 to 40, 392.0 to 55)
            else -> listOf(739.99 to 35, 587.33 to 35) // "submit"
        }
        val totalSamples = notes.sumOf { (_, ms) -> (rate * ms) / 1000 }
        val pcm = ShortArray(totalSamples)
        var cursor = 0
        for ((freq, ms) in notes) {
            val n = (rate * ms) / 1000
            for (i in 0 until n) {
                val env = kotlin.math.sin(Math.PI * i.toDouble() / n.coerceAtLeast(1).toDouble())
                val sample = kotlin.math.sin(2.0 * Math.PI * freq * i.toDouble() / rate) * env * 0.12
                pcm[cursor + i] = (sample * 32767.0).toInt().coerceIn(-32767, 32767).toShort()
            }
            cursor += n
        }
        val am = context.getSystemService(AudioManager::class.java)
        val explicitOut = resolveExplicitGlassesA2dpOverride(am)
        val minBuf = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(maxOf(pcm.size * 2, minBuf))
                .build()
        }.getOrNull() ?: return@withContext
        try {
            if (explicitOut != null) track.setPreferredDevice(explicitOut)
            track.write(pcm, 0, pcm.size)
            track.play()
            delay((totalSamples * 1000L / rate) + 45L)
        } catch (_: Exception) {
        } finally {
            runCatching { track.stop() }
            track.release()
        }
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
        val ch = Channel<ByteArray>(512)
        speakerQueue = ch
        _state.update { it.copy(phase = JarvisPhase.SPEAKING, turnId = turnId) }
        speakerJob = scope.launch {
            val am = context.getSystemService(AudioManager::class.java)
            val explicitOut = resolveExplicitGlassesA2dpOverride(am)
            val rate = 24_000
            val minBuf = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            // 4.0s hardware buffer (192,000 bytes @ 24kHz PCM16) absorbs bursty 5G / Tailscale DERP arrivals without blocking
            val trackBufBytes = maxOf(192_000, minBuf * 6)
            val isRemoteTunnel = !hasLocalWifiIpv4() || _config.value.serverUrl.contains("://100.")
            val prebufferBytes = if (isRemoteTunnel) 21_600L else 7_200L // 450ms cushion on 5G/DERP, 150ms on local Wi-Fi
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
                .setBufferSizeInBytes(trackBufBytes)
                .build()
            var totalBytes = 0L
            var playThresholdBytes = prebufferBytes
            var playing = false
            var lastUnderruns = 0
            try {
                if (explicitOut != null) track.setPreferredDevice(explicitOut)
                if (_config.value.fullDuplexBargeIn) {
                    startBargeInMonitor(turnId)
                }
                for (pcm in ch) {
                    if (playing) {
                        val curUnderruns = runCatching { track.underrunCount }.getOrDefault(lastUnderruns)
                        if (curUnderruns > lastUnderruns) {
                            // Network jitter drained the hardware ring: pause briefly and re-cushion smoothly
                            lastUnderruns = curUnderruns
                            runCatching { track.pause() }
                            playing = false
                            playThresholdBytes = totalBytes + prebufferBytes
                        }
                    }
                    var offset = 0
                    while (offset < pcm.size) {
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        val written = track.write(pcm, offset, pcm.size - offset, AudioTrack.WRITE_NON_BLOCKING)
                        if (written < 0) break
                        if (written == 0) {
                            if (!playing) {
                                track.play()
                                playing = true
                                lastUnderruns = runCatching { track.underrunCount }.getOrDefault(lastUnderruns)
                            }
                            delay(8)
                        } else {
                            offset += written
                            totalBytes += written
                            if (!playing && totalBytes >= playThresholdBytes) {
                                track.play()
                                playing = true
                                lastUnderruns = runCatching { track.underrunCount }.getOrDefault(lastUnderruns)
                            }
                        }
                    }
                }
                if (!playing && totalBytes > 0L) {
                    track.play()
                    playing = true
                }
                val expectedFrames = (totalBytes / 2).toInt()
                val drainTimeoutMs = maxOf(6_000L, (totalBytes / 48L) + 1_500L)
                withTimeoutOrNull(drainTimeoutMs) {
                    while (track.playbackHeadPosition < expectedFrames) delay(20)
                }
                delay(120)
                ws.send(JSONObject().put("type", "tts.done").put("turnId", turnId).put("playedMs", totalBytes / 48).toString())
            } finally {
                if (bargePromotedTurnId.isEmpty()) stopBargeInMonitor()
                runCatching { track.pause(); track.flush() }
                track.release()
                if (speakerQueue === ch) {
                    speakerQueue = null
                    _state.update { cur -> if (cur.phase == JarvisPhase.SPEAKING && cur.turnId == turnId) cur.copy(phase = JarvisPhase.IDLE) else cur }
                }
            }
        }
    }

    private fun stopLocalSpeaker(keepPromotedBarge: Boolean = false) {
        if (!keepPromotedBarge && bargePromotedTurnId.isEmpty()) {
            stopBargeInMonitor()
        }
        phoneSpeech?.cancel()
        phoneSpeech = null
        speakerQueue?.cancel()
        speakerQueue = null
        speakerJob?.cancel()
        speakerJob = null
    }

    private fun openSpeechTrack(bufferBytes: Int): AudioTrack = AudioTrack.Builder()
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        )
        .setAudioFormat(
            AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SPEECH_SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build(),
        )
        .setTransferMode(AudioTrack.MODE_STREAM)
        .setBufferSizeInBytes(bufferBytes)
        .build()

    private enum class LocalHudMode { STREAMING, SPEAKING, IDLE }

    /**
     * jarvisd opened a phone-rendered speech turn: it will stream plain `tts.clause` text and this phone synthesizes,
     * plays and lens-syncs everything locally. Called from the bridge socket thread.
     */
    private fun startPhoneSpeech(turnId: String, msg: JSONObject) {
        if (turnId.isBlank()) return
        stopLocalSpeaker()
        val voiceId = msg.optString("voiceId").trim().ifEmpty { null } ?: _state.value.voiceId
        val ttsMode = msg.optString("ttsMode").trim().takeIf { it == "auto" || it == "local" } ?: _state.value.ttsMode
        val syncHud = msg.optBoolean("pushHud", false) && _config.value.hudEnabled
        _state.update { cur ->
            cur.copy(
                phase = JarvisPhase.SPEAKING,
                turnId = turnId,
                lastError = if (cur.lastError.startsWith("语音播报") || cur.lastError.startsWith("语音播放")) "" else cur.lastError,
            )
        }
        val session = PhoneSpeechSession(turnId, syncHud, notifyServerDone = true)
        phoneSpeech = session
        session.start(voiceId, preferOffline = ttsMode == "local")
        if (syncHud) {
            // Page 1 goes up over Bluetooth as soon as the first clause arrives, ahead of the first audio sample.
            val textSoFar = streamedAnswerText.takeIf { streamedAnswerTurnId == turnId }?.ifBlank { null }
                ?: _history.value.firstOrNull { it.turnId == turnId }?.answer.orEmpty()
            renderLocalHudDocument(turnId, textSoFar, LocalHudMode.SPEAKING, force = true)
        }
    }

    /** Speak a complete text on this phone (chat bubble replay, voice audition); nothing is sent to the Mac. */
    private fun speakFullTextOnPhone(turnId: String, text: String, voiceId: String, ttsMode: String, notifyServerDone: Boolean) {
        val clauses = splitClausesForPhoneTts(text)
        if (clauses.isEmpty()) return
        stopLocalSpeaker()
        _state.update { cur ->
            cur.copy(
                phase = JarvisPhase.SPEAKING,
                turnId = turnId,
                lastError = if (cur.lastError.startsWith("语音播报") || cur.lastError.startsWith("语音播放")) "" else cur.lastError,
            )
        }
        val session = PhoneSpeechSession(turnId, syncHud = false, notifyServerDone = notifyServerDone)
        phoneSpeech = session
        session.start(voiceId, preferOffline = ttsMode == "local")
        var cursor = 0
        clauses.forEachIndexed { index, clause ->
            session.onClause(index, clause, cursor, cursor + clause.length)
            cursor += clause.length
        }
        session.end()
    }

    /** Answer text destined for the lens deck this phone renders itself (throttled while streaming, forced at the end). */
    private fun onStreamedAnswerText(turnId: String, text: String, isFinal: Boolean) {
        val session = phoneSpeech
        if (session != null && session.turnId == turnId) {
            session.onStreamedText(text, isFinal)
            if (session.syncHud) renderLocalHudDocument(turnId, text, LocalHudMode.SPEAKING, force = isFinal)
            return
        }
        if (isFinal) {
            // No phone playback follows (silent reply): draw the finished document once with its idle header.
            renderLocalHudDocument(turnId, text, LocalHudMode.IDLE, force = true)
        } else if (_state.value.phase == JarvisPhase.THINKING) {
            renderLocalHudDocument(turnId, text, LocalHudMode.STREAMING, force = false)
        }
    }

    /** Re-paginate the answer and redraw the current page; page starts are tracked as offsets into the answer text. */
    private fun renderLocalHudDocument(turnId: String, text: String, mode: LocalHudMode, force: Boolean) {
        if (!_config.value.hudEnabled || text.isBlank()) return
        val nowMs = SystemClock.elapsedRealtime()
        if (!force && nowMs - lastHudStreamPushMs < 900L) return
        val deck = paginateLocalHudWithOffsets(text)
        if (deck.pages.isEmpty()) return
        lastHudStreamPushMs = nowMs
        val sameTurn = localHudTurnId == turnId
        val previousCount = if (sameTurn) localHudPages.size else 0
        if (!sameTurn) {
            localHudTurnId = turnId
            localHudManualOverride = false
            _state.update { it.copy(hudPageIndex = 0) }
        }
        val pageIndex = _state.value.hudPageIndex.coerceIn(0, deck.pages.lastIndex)
        localHudPages = deck.pages
        localHudPageOffsets = deck.offsets
        _state.update {
            it.copy(hudActive = true, hudShowingDeck = deck.pages.size > 1, hudPageIndex = pageIndex, hudPageCount = deck.pages.size)
        }
        // Only the last page keeps growing while text streams in; earlier pages are final once the deck grows past them.
        val deckGrew = deck.pages.size != previousCount
        if (force || deckGrew || pageIndex == deck.pages.lastIndex) {
            showHudText(
                formatLocalHudPage(
                    deck.pages,
                    pageIndex,
                    speaking = mode == LocalHudMode.SPEAKING,
                    streaming = mode == LocalHudMode.STREAMING,
                ),
            )
        }
    }

    /**
     * Advance the phone-rendered lens deck to [pageIndex] in step with playback, over Bluetooth and with 0 ms latency.
     * When the flip was ordered by jarvisd ([report] = false) its cursor already matches, so nothing is sent back.
     */
    private fun showLocalHudPage(turnId: String, pageIndex: Int, speaking: Boolean, report: Boolean = true) {
        val pages = localHudPages
        if (pages.isEmpty() || localHudTurnId != turnId) return
        val idx = pageIndex.coerceIn(0, pages.lastIndex)
        if (idx == _state.value.hudPageIndex) return
        _state.update { it.copy(hudPageIndex = idx, hudPageCount = pages.size) }
        showHudText(formatLocalHudPage(pages, idx, speaking = speaking))
        if (!report) return
        // Keep jarvisd's cursor in step without asking it to re-render the page with its own pagination.
        socket?.send(
            JSONObject()
                .put("type", "hud.local_page")
                .put("turnId", turnId)
                .put("pageIndex", idx)
                .put("pageCount", pages.size)
                .toString(),
        )
    }

    /**
     * One phone-rendered speech turn: jarvisd streams plain-text clauses, [PhoneNeuralTts] synthesizes them with two
     * clauses in flight, the 24 kHz PCM plays on the glasses' A2DP link, and the local lens document flips pages in
     * step with `AudioTrack.playbackHeadPosition`. Zero audio bytes cross the tunnel.
     */
    private inner class PhoneSpeechSession(
        val turnId: String,
        val syncHud: Boolean,
        private val notifyServerDone: Boolean,
    ) {
        private val cancelled = AtomicBoolean(false)
        private val cleaner = StreamingSpeechCleaner()

        lateinit var speaker: PhoneClauseSpeaker
            private set

        @Volatile var streamedText: String = ""

        @Volatile var finalText: String = ""

        @Volatile private var track: AudioTrack? = null

        @Volatile private var writtenBytes = 0L
        @Volatile private var hadSpeakableClause = false
        @Volatile private var lastClauseError: Throwable? = null
        private var trackBroken = false
        private var playing = false
        private var playThresholdBytes = PHONE_SPEECH_PREBUFFER_BYTES
        private var lastUnderruns = 0
        private var hudFollower: Job? = null
        private var drainJob: Job? = null
        private var idleWatchdog: Job? = null
        private var bargeMonitor: Job? = null

        @Volatile private var lastActivityMs = SystemClock.elapsedRealtime()

        @Volatile private var endRequested = false

        fun start(voiceId: String, preferOffline: Boolean) {
            val turnCancelled = cancelled
            val preferLocal = preferOffline
            speaker = PhoneClauseSpeaker(
                parentScope = scope,
                synthesize = { text, emit ->
                    if (!turnCancelled.get()) {
                        phoneTts.synthesizeClauseStream(text, voiceId, preferLocal, turnCancelled, emit)
                    }
                },
                onPcm = { pcm -> write(pcm) },
                onClauseError = { clause, err ->
                    lastClauseError = err
                    runCatching {
                        Log.w("JarvisTts", "turn=$turnId clause#${clause.index} failed: ${err.javaClass.simpleName}:${err.message?.take(80)}")
                    }
                },
                onFinished = { drainJob = scope.launch { drainAndFinish() } },
            )
            if (_config.value.fullDuplexBargeIn) startBargeInMonitor(turnId)
            bargeMonitor = bargeMonitorJob
            if (syncHud) startHudFollower()
            idleWatchdog = scope.launch {
                while (isActive) {
                    delay(1_000L)
                    if (cancelled.get() || endRequested) return@launch
                    // Without a socket no further clause can ever arrive. With one, jarvisd may legitimately stay quiet
                    // for a long time while Codex runs tools between two parts of the answer.
                    val idleLimitMs = if (socket == null) PHONE_SPEECH_OFFLINE_IDLE_MS else PHONE_SPEECH_ONLINE_IDLE_MS
                    if (SystemClock.elapsedRealtime() - lastActivityMs >= idleLimitMs) {
                        end()
                        return@launch
                    }
                }
            }
        }

        /**
         * Queue one streamed clause. Must be called in arrival order from the bridge socket thread: clauses synthesize two
         * at a time on other threads, and a code fence that opens in one clause may only close several clauses later.
         */
        fun onClause(index: Int, rawText: String, charStart: Int, charEnd: Int) {
            lastActivityMs = SystemClock.elapsedRealtime()
            val spoken = cleaner.clean(rawText)
            if (spoken.isNotBlank()) {
                hadSpeakableClause = true
                speaker.onClause(PhoneTtsClause(index, spoken, charStart, charEnd))
            }
        }

        /** No further clauses will arrive; playback ends once everything queued so far has been heard. */
        fun end() {
            endRequested = true
            speaker.end()
        }

        fun onStreamedText(text: String, isFinal: Boolean) {
            streamedText = text
            if (isFinal) finalText = text
        }

        fun cancel() {
            cancelled.set(true)
            if (::speaker.isInitialized) speaker.cancel()
            hudFollower?.cancel()
            drainJob?.cancel()
            idleWatchdog?.cancel()
            releaseTrack()
            settlePhase()
        }

        private fun settlePhase() {
            if (phoneSpeech === this) phoneSpeech = null
            _state.update { cur ->
                if (cur.phase == JarvisPhase.SPEAKING && cur.turnId == turnId) cur.copy(phase = JarvisPhase.IDLE) else cur
            }
        }

        private fun startPlayback(t: AudioTrack) {
            runCatching { t.play() }
            playing = true
            lastUnderruns = runCatching { t.underrunCount }.getOrDefault(lastUnderruns)
        }

        private fun playedFrames(t: AudioTrack): Long =
            runCatching { t.playbackHeadPosition.toLong() and 0xFFFFFFFFL }.getOrDefault(0L)

        private suspend fun write(pcm: ByteArray) {
            if (cancelled.get() || trackBroken) return
            lastActivityMs = SystemClock.elapsedRealtime()
            val t = track ?: runCatching {
                val minBuf = AudioTrack.getMinBufferSize(SPEECH_SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
                openSpeechTrack(maxOf(PHONE_SPEECH_TRACK_BUFFER_BYTES, minBuf * 4)).also { created ->
                    context.getSystemService(AudioManager::class.java)?.let { am ->
                        resolveExplicitGlassesA2dpOverride(am)?.let { created.setPreferredDevice(it) }
                    }
                }
            }.getOrNull()?.also { track = it }
            if (t == null) {
                trackBroken = true
                runCatching { Log.w("JarvisTts", "turn=$turnId AudioTrack creation failed") }
                return
            }
            if (playing) {
                // The synthesizer fell behind the hardware ring: pause and re-cushion instead of crackling.
                val underruns = runCatching { t.underrunCount }.getOrDefault(lastUnderruns)
                if (underruns > lastUnderruns) {
                    lastUnderruns = underruns
                    runCatching { t.pause() }
                    playing = false
                    playThresholdBytes = writtenBytes + PHONE_SPEECH_RECUSHION_BYTES
                }
            }
            var offset = 0
            while (offset < pcm.size && !cancelled.get()) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val written = runCatching { t.write(pcm, offset, pcm.size - offset, AudioTrack.WRITE_NON_BLOCKING) }.getOrDefault(-1)
                if (written < 0) {
                    trackBroken = true
                    runCatching { Log.w("JarvisTts", "turn=$turnId AudioTrack.write failed: rc=$written") }
                    return
                }
                if (written == 0) {
                    if (!playing && writtenBytes > 0L) startPlayback(t)
                    delay(8)
                    continue
                }
                offset += written
                writtenBytes += written
                if (!playing && writtenBytes >= playThresholdBytes) startPlayback(t)
            }
        }

        /** Wait for the hardware to finish the last sample, acknowledge jarvisd, then redraw the final page header. */
        private suspend fun drainAndFinish() {
            try {
                val t = track
                if (t != null && !trackBroken && writtenBytes > 0L) {
                    if (!playing) startPlayback(t)
                    val expectedFrames = writtenBytes / 2L
                    val drainTimeoutMs = maxOf(6_000L, (writtenBytes / 48L) + 1_500L)
                    withTimeoutOrNull(drainTimeoutMs) {
                        while (!cancelled.get() && playedFrames(t) < expectedFrames) delay(20)
                    }
                    delay(120)
                }
                if (cancelled.get()) return
                if (hadSpeakableClause && writtenBytes == 0L) {
                    val errSummary = when {
                        trackBroken -> "语音播放设备初始化失败，请检查蓝牙或媒体音量"
                        else -> {
                            val code = summarizePhoneTtsError(lastClauseError)
                            "语音播报失败（$code），请检查网络或系统离线语音引擎"
                        }
                    }
                    runCatching { Log.w("JarvisTts", "turn=$turnId finished with 0 PCM bytes: $errSummary") }
                    _state.update { it.copy(lastError = errSummary) }
                }
                if (notifyServerDone) {
                    socket?.send(
                        JSONObject().put("type", "tts.done").put("turnId", turnId).put("playedMs", writtenBytes / 48).toString(),
                    )
                }
                if (syncHud) {
                    renderLocalHudDocument(turnId, finalText.ifBlank { streamedText }, LocalHudMode.IDLE, force = true)
                }
            } finally {
                hudFollower?.cancel()
                idleWatchdog?.cancel()
                releaseTrack()
                settlePhase()
            }
            // The barge-in microphone lives exactly as long as the answer it listens over. It is closed only here, on a
            // drain that ran to its end, and only if it is still this turn's: a cancelled drain is how a promoted barge-in
            // stops playback (its monitor is already the microphone of the new turn), and a newer turn owns a newer one.
            if (bargeMonitor != null && bargeMonitorJob === bargeMonitor) stopBargeInMonitor()
        }

        private fun startHudFollower() {
            hudFollower = scope.launch {
                while (isActive) {
                    delay(110L)
                    if (cancelled.get()) break
                    val t = track ?: continue
                    if (localHudTurnId != turnId || localHudManualOverride || localHudPages.size <= 1) continue
                    val playedBytes = playedFrames(t) * 2L
                    if (playedBytes <= 0L) continue
                    val probe = (playedBytes + PHONE_HUD_LOOKAHEAD_BYTES).coerceAtMost(writtenBytes)
                    val charPos = speaker.charPositionAt(probe) ?: continue
                    val target = hudPageIndexForCharPos(localHudPageOffsets, charPos)
                    if (target > _state.value.hudPageIndex) showLocalHudPage(turnId, target, speaking = true)
                }
            }
        }

        private fun releaseTrack() {
            val t = track ?: return
            track = null
            runCatching { t.pause() }
            runCatching { t.flush() }
            runCatching { t.release() }
        }
    }

    /**
     * Full-duplex open-speech barge-in monitor while Jarvis is speaking.
     *
     * The phone keeps a 560 ms (14 x 40 ms) circular PCM16 pre-roll buffer and calibrates the speaker bleed floor over
     * the first 360 ms. Sustained near-field speech above that floor promotes the monitor in place into the new active
     * voice turn with zero mic reopen gap and zero lost initial words; jarvisd only receives one small
     * `mic.local_start` event. No candidate PCM is streamed to the Mac for anti-echo verification, so the monitor runs
     * on the phone microphone (far from the open-ear speakers) and only when its permission is granted.
     */
    @SuppressLint("MissingPermission")
    private fun startBargeInMonitor(speakingTurnId: String) {
        stopBargeInMonitor()
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return

        bargePromotedTurnId = ""
        bargeMonitorJob = scope.launch {
            val preRoll = ArrayDeque<ByteArray>(16)
            var frameCount = 0
            var bleedSum = 0.0
            var bleedFrames = 0
            var activeStreak = 0

            fun onFrame(pcmBytes: ByteArray) {
                // Already promoted into the new active hands-free turn: keep feeding the on-device encoder.
                if (bargePromotedTurnId.isNotEmpty()) {
                    val capture = activeVoiceCapture ?: return
                    val endpointer = activeTurnEndpointer ?: return
                    feedVoiceFrame(capture, endpointer, pcmBytes, SystemClock.elapsedRealtime())
                    return
                }
                frameCount++
                val rms = pcm16LeRms(pcmBytes)
                preRoll.addLast(pcmBytes)
                if (preRoll.size > 14) preRoll.removeFirst()
                if (frameCount <= 9) {
                    bleedSum += rms
                    bleedFrames++
                    return
                }
                val bleedFloor = if (bleedFrames > 0) bleedSum / bleedFrames else 0.010
                // Without the Mac-side anti-echo verifier the trigger is stricter than the legacy one.
                val triggerRms = maxOf(0.035, bleedFloor * 3.0)
                activeStreak = if (rms >= triggerRms) activeStreak + 1 else (activeStreak - 1).coerceAtLeast(0)
                if (activeStreak >= 6) { // ~240ms sustained near-field speech above the bleed floor
                    promoteLocalBarge(speakingTurnId, preRoll.toList())
                }
            }

            try {
                val minBuf = AudioRecord.getMinBufferSize(16_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val rec = runCatching {
                    AudioRecord(
                        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                        16_000,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        maxOf(minBuf, 32_000),
                    ).takeIf { it.state == AudioRecord.STATE_INITIALIZED }
                }.getOrNull() ?: AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    16_000,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf, 32_000),
                )
                if (rec.state != AudioRecord.STATE_INITIALIZED) {
                    rec.release()
                    return@launch
                }
                try {
                    rec.startRecording()
                    val shorts = ShortArray(640) // 40ms @ 16kHz
                    while (scope.isActive) {
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        val n = rec.read(shorts, 0, shorts.size)
                        if (n <= 0) continue
                        val bb = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
                        for (i in 0 until n) bb.putShort(shorts[i])
                        onFrame(bb.array())
                    }
                } finally {
                    runCatching { rec.stop() }
                    rec.release()
                }
            } catch (_: CancellationException) {
            } catch (_: Exception) {
            }
        }
    }

    /** Flip the barge-in monitor into the active voice turn: stop playback now, keep the pre-roll, tell jarvisd. */
    private fun promoteLocalBarge(speakingTurnId: String, preRollFrames: List<ByteArray>) {
        val tid = newLocalTurnId()
        val capture = PhoneVoiceCapture(context)
        val endpointer = PhoneAudioTurnRecorder(autoEndpoint = true)
        stopLocalSpeaker(keepPromotedBarge = true)
        bargePromotedTurnId = tid
        micJob = bargeMonitorJob
        bargeMonitorJob = null
        activeVoiceCapture = capture
        activeTurnEndpointer = endpointer
        activeTurnAutoEndpoint = true
        activeTurnHandsFree = true
        activeTurnBarge = true
        activeTurnPromptHud = ""
        val nowMs = SystemClock.elapsedRealtime()
        for (frame in preRollFrames) feedVoiceFrame(capture, endpointer, frame, nowMs)
        if (activeVoiceCapture !== capture) return
        _state.update {
            it.copy(
                phase = JarvisPhase.RECORDING,
                turnId = tid,
                recordingStartedElapsedMs = nowMs,
                recordingStartedWallMs = System.currentTimeMillis(),
                rolloverCount = 0,
                transcript = "",
                lastError = "",
            )
        }
        showListeningHud()
        startListeningHudTicker(tid, endpointer)
        socket?.send(
            JSONObject()
                .put("type", "mic.local_start")
                .put("turnId", tid)
                .put("source", "phone")
                .put("handsFree", true)
                .put("autoEndpoint", true)
                .put("barge", true)
                .put("speakingTurnId", speakingTurnId)
                .toString(),
        )
    }

    private fun stopBargeInMonitor() {
        bargeMonitorJob?.cancel()
        bargeMonitorJob = null
    }

    /**
     * Explicitly reads MobileConfig over Wi-Fi Direct (~15s even on AirShield 16 full-report firmware, with Bluetooth fallback)
     * and writes `wearables_robusta.demo_enabled = true` so remote `SHORT_BUTTON` hardware shutter works natively in ~0.3s.
     */
    suspend fun enableRobustaShutter(): String? = withContext(Dispatchers.IO) {
        if (connection.state.value.link != LinkState.READY) {
            runCatching { GlassesService.reconnect(context) }
            withTimeoutOrNull(20_000L) { connection.state.first { it.link == LinkState.READY } }
        }
        if (connection.state.value.link != LinkState.READY) return@withContext "眼镜未连接（请确认镜腿已展开）"
        if (glassesConfig.state.value.params.isEmpty()) {
            val loaded = glassesConfig.readOverWifi(live)
            if (!loaded || glassesConfig.state.value.params.isEmpty()) {
                return@withContext "未能读取眼镜固件配置，请保持眼镜展开并在身边重试"
            }
        }
        if (ROBUSTA !in glassesConfig.state.value.params) return@withContext "当前固件未包含 Robusta 快门参数"
        withTimeoutOrNull(15_000L) { connection.state.first { it.link == LinkState.READY } }
        glassesConfig.send(mapOf(ROBUSTA to true))
    }

    private suspend fun handleEnableRobusta(ws: WebSocket, requestId: String) {
        if (media.importing.value) runCatching { media.stop() }
        val err = enableRobustaShutter()
        val s = glassesConfig.state.value
        if (err == null) {
            ws.send(
                JSONObject().put("type", "camera.result").put("requestId", requestId)
                    .put("ok", true)
                    .put("valuesRobusta", s.values[ROBUSTA] == true)
                    .put("reportedRobusta", s.reported[ROBUSTA] == true)
                    .put("status", if (s.reported[ROBUSTA] == true) "active_on_glasses" else "written_restart_glasses_once")
                    .toString(),
            )
        } else {
            sendCameraError(ws, requestId, err)
        }
    }

    /**
     * Reads the newest photo available right now with 0ms camera shutter wait:
     * compares the newest photo in the phone's system MediaStore gallery (imported 12MP glasses photos, phone camera shots,
     * screenshots) against any freshly pressed glasses physical-shutter capture whose ~1s Bluetooth preview is already here.
     */
    private suspend fun handleCameraLatestPhone(ws: WebSocket, requestId: String, highRes: Boolean) {
        if (connection.state.value.link == LinkState.READY) {
            media.refresh()
            delay(250)
        }
        val galleryLatest = queryLatestGalleryImage()
        val newestGlasses = media.captures.value.firstOrNull { !it.isVideo }
        val glassesAt = newestGlasses?.takenAtMillis ?: 0L
        val galleryAt = galleryLatest?.second ?: 0L

        // If a physical-button shot was taken on the glasses more recently than anything in MediaStore:
        if (newestGlasses != null && glassesAt > galleryAt + 1_500L && newestGlasses.handle !in media.index.entries.value) {
            if (highRes) {
                handleCameraFetchHd(ws, requestId, newestGlasses.handle)
                return
            }
            val previewId = newestGlasses.preview?.id
            val previewFile = if (previewId != null) {
                media.previews.value[previewId]?.takeIf { it.exists() } ?: withTimeoutOrNull(3_000L) {
                    media.previews.map { it[previewId] }.first { it != null && it.exists() }
                }
            } else null
            if (previewFile != null) {
                val raw = previewFile.readBytes()
                val (jpeg, bounds) = decodeUprightJpeg(raw, maxSide = 2560, quality = 90) ?: (raw to imageBounds(raw))
                if (minOf(bounds.first, bounds.second) < 480 && micJob?.isActive != true) {
                    handleCameraFetchHd(ws, requestId, newestGlasses.handle)
                    return
                }
                scheduleIdleGallerySync(delayMs = 900L)
                ws.send(
                    JSONObject().put("type", "camera.result").put("requestId", requestId)
                        .put("ok", true)
                        .put("captureId", newestGlasses.handle)
                        .put("captureMode", "glasses_bluetooth_preview")
                        .put("takenAt", glassesAt)
                        .put("isHd", false)
                        .put("width", bounds.first)
                        .put("height", bounds.second)
                        .put("jpegBase64", Base64.getEncoder().encodeToString(jpeg))
                        .toString(),
                )
                return
            }
        }

        if (galleryLatest != null) {
            val (uri, takenAt, displayName) = galleryLatest
            val rawBytes = runCatching {
                context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            }.getOrNull()
            if (rawBytes != null && rawBytes.isNotEmpty()) {
                val maxSide = if (highRes) 4032 else 2560
                val quality = if (highRes) 94 else 90
                val (jpeg, bounds) = decodeUprightJpeg(rawBytes, maxSide = maxSide, quality = quality)
                    ?: (rawBytes to imageBounds(rawBytes))
                ws.send(
                    JSONObject().put("type", "camera.result").put("requestId", requestId)
                        .put("ok", true)
                        .put("captureId", displayName.ifBlank { "gallery-$takenAt" })
                        .put("captureMode", "phone_gallery_latest")
                        .put("takenAt", takenAt)
                        .put("isHd", bounds.first >= 2000 || bounds.second >= 2000)
                        .put("width", bounds.first)
                        .put("height", bounds.second)
                        .put("jpegBase64", Base64.getEncoder().encodeToString(jpeg))
                        .toString(),
                )
                return
            }
        }

        // Fallback if MediaStore is empty or unreadable: pull newest glasses capture
        if (newestGlasses != null) {
            handleCameraFetchHd(ws, requestId, newestGlasses.handle)
        } else {
            sendCameraError(ws, requestId, "NO_RECENT_PHOTO")
        }
    }

    private fun queryLatestGalleryImage(): Triple<Uri, Long, String>? = runCatching {
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DATE_TAKEN,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.DISPLAY_NAME,
        )
        context.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            projection,
            "${MediaStore.Images.Media.IS_PENDING} = 0",
            null,
            "${MediaStore.Images.Media.DATE_ADDED} DESC",
        )?.use { cursor ->
            if (!cursor.moveToFirst()) return@runCatching null
            val id = cursor.getLong(0)
            val dateTaken = cursor.getLong(1)
            val dateAddedSec = cursor.getLong(2)
            val name = cursor.getString(3).orEmpty()
            val ts = if (dateTaken > 1_000_000_000_000L) dateTaken else dateAddedSec * 1000L
            Triple(ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id), ts, name)
        }
    }.getOrNull()

    // ---------------- Camera Preview & Full-Resolution HD Airship Pull ----------------

    private suspend fun handleCameraSnap(ws: WebSocket, requestId: String, highRes: Boolean, forAiContext: Boolean = true) {
        val payload = captureBackgroundIspPhotoPayload(highRes = highRes, forAiContext = forAiContext)
        if (!payload.optBoolean("ok", false)) {
            sendCameraError(ws, requestId, payload.optString("error", "CAMERA_SNAP_FAILED"))
            return
        }
        ws.send(payload.put("type", "camera.result").put("requestId", requestId).toString())
    }

    /**
     * 100% Zero-HUD-Hijack Asynchronous Background Photo Capture:
     * - When `forAiContext && !highRes` (AI visual understanding): delivers a crisp `1200x1600` (~240 KB) hardware-ISP
     *   JPEG over pure Bluetooth in ~1.6s (either via `ev73` when `mmai_onframe_killswitch` is off, or via a 0.65s silent
     *   `agentic_isp_burst` whose temporary scratch clip is auto-deleted from the glasses so the user's album stays clean),
     *   NEVER sending the blurry `240x320` gallery grid thumbnail!
     * - When `!forAiContext` ("帮我拍张照" album save) or `highRes`: fires native `3024x4032` (12.2 MP) `ROBUSTA` still shutter!
     */
    private suspend fun captureBackgroundIspPhotoPayload(highRes: Boolean, forAiContext: Boolean = false): JSONObject {
        bgSyncJob?.cancel()
        if (media.importing.value && micJob?.isActive != true) {
            runCatching { media.stop() }
        }
        if (connection.state.value.link != LinkState.READY) {
            runCatching { GlassesService.reconnect(context) }
            withTimeoutOrNull(10_000L) { connection.state.first { it.link == LinkState.READY } }
        }
        if (connection.state.value.link != LinkState.READY) {
            return JSONObject().put("ok", false).put("error", "GLASSES_OFFLINE")
        }
        programmaticCapturesInFlight.incrementAndGet()
        try {
            val beforeHandles = media.captures.value.map { it.handle }.toSet()
            val info = connection.state.value.info
            val isDisplay = isDisplayBuild(info?.build) || info?.model.equals("greatwhite", ignoreCase = true)

            // When AI visual understanding needs the photo (`forAiContext`) and `mmai_onframe_killswitch` is explicitly off,
            // try fast pure-Bluetooth `ev73` first; otherwise always snap a real 12.2MP `ROBUSTA` still and pull the crisp
            // 1920x2560 (or 3024x4032) HD image over Wi-Fi Direct (~5s) — NEVER feeding the blurry 240x320 svc20 thumbnail to Codex!
            if (forAiContext && !highRes) {
                val killswitchOff = glassesConfig.state.value.reported["assistant_on_sn.mmai_onframe_killswitch"] == false
                if (killswitchOff && micJob?.isActive != true) {
                    val btBytes = runCatching { assistant.capturePhotoOverBluetooth(timeoutMs = 2_200L) }.getOrNull()
                    if (btBytes != null && btBytes.isNotEmpty()) {
                        val (jpeg, bounds) = decodeUprightJpeg(btBytes, maxSide = 2560, quality = 92)
                            ?: (btBytes to imageBounds(btBytes))
                        if (minOf(bounds.first, bounds.second) >= 480) {
                            val cid = "ai-bt-${System.currentTimeMillis()}"
                            return JSONObject()
                                .put("ok", true)
                                .put("captureId", cid)
                                .put("captureMode", "ev73_bluetooth_ai_hd")
                                .put("isHd", true)
                                .put("width", bounds.first)
                                .put("height", bounds.second)
                                .put("jpegBase64", Base64.getEncoder().encodeToString(jpeg))
                        }
                    }
                }
            }

            var triggerMode: String? = null
            // Tier 1: Zero-UI direct 12MP native still shutter (~0.25s on Display when ROBUSTA is active)
            val shutterBudgetMs = if (glassesConfig.state.value.values[ROBUSTA] == true) 1_800L else 600L
            if (shutter.photo(timeoutMs = shutterBudgetMs)) {
                triggerMode = "robusta_shutter"
            } else if (isDisplay && connection.state.value.device?.mount == "DON") {
                val bandInstant = virtualBand.triggerAsyncInstantCapture(timeoutMs = 650L)
                if (bandInstant.isSuccess) {
                    triggerMode = bandInstant.getOrNull() ?: "band_instant_action_capture"
                }
            }

            // Tier 2: Fallback background Agentic ISP micro-burst only if still shutter did not fire
            if (triggerMode == null) {
                val burstStarted = shutter.video(VideoKind.VIDEO)
                if (burstStarted) {
                    delay(850L)
                    shutter.stop()
                    triggerMode = "agentic_isp_burst"
                }
            }

            // Tier 3: LiveStream fallback ONLY when voice mic is idle (Wi-Fi Direct would interrupt Bluetooth mic)
            if (triggerMode == null) {
                if (micJob?.isActive == true) {
                    return JSONObject().put("ok", false).put("error", "CAMERA_BUSY_DURING_VOICE")
                }
                val snap = live.snapOverBluetooth()
                if (snap == null) {
                    val foldedInCase = connection.state.value.device?.let { it.battery?.charging == true && it.hinge != "OPEN" } == true
                    return JSONObject().put("ok", false).put("error", if (foldedInCase) "GLASSES_IN_CASE" else "CAMERA_SNAP_FAILED")
                }
                val now = System.currentTimeMillis()
                val savedUri = runCatching { live.outputs.savePhoto(snap.bytes, now, heic = snap.heic) }.getOrNull()
                val captureId = "live-$now"
                lastLiveCaptureId = captureId
                lastLiveRawBytes = snap.bytes
                lastLiveHeic = snap.heic
                lastLiveTakenAt = now
                lastLiveUri = savedUri?.toString().orEmpty()

                val maxSide = if (highRes) 4032 else 2560
                val quality = if (highRes) 95 else 92
                val (jpeg, bounds) = decodeUprightJpeg(snap.bytes, maxSide = maxSide, quality = quality)
                    ?: (snap.bytes to imageBounds(snap.bytes))
                return JSONObject()
                    .put("ok", true)
                    .put("captureId", captureId)
                    .put("captureMode", if (snap.heic) "bluetooth_live_heic" else "bluetooth_live_frame")
                    .put("isHd", highRes || !snap.heic)
                    .put("savedToGallery", savedUri != null)
                    .put("width", bounds.first)
                    .put("height", bounds.second)
                    .put("jpegBase64", Base64.getEncoder().encodeToString(jpeg))
            }

            val allowWifiHd = (highRes || forAiContext) && micJob?.isActive != true
            val targetMaxSide = if (highRes) 4032 else 2560
            return collectNativeGlassesPhotoPayload(
                beforeHandles = beforeHandles,
                highRes = allowWifiHd,
                captureMode = triggerMode,
                allowVideoPoster = true,
                forAiContext = forAiContext,
                targetMaxSide = targetMaxSide,
            )
        } finally {
            programmaticCapturesInFlight.decrementAndGet()
        }
    }

    /**
     * After a native hardware ISP capture finishes on the glasses:
     * - For AI vision (`highRes == true`, which includes `forAiContext` whenever the voice mic is idle): imports the full
     *   12.2MP still over Wi-Fi Direct (~5s) and encodes a crisp `1920x2560` (`targetMaxSide = 2560`) or `3024x4032`
     *   (`targetMaxSide = 4032`) JPEG, falling back to `capture.preview` only if Wi-Fi Direct is unavailable.
     * - For pure album shutter (`!forAiContext && !highRes`, e.g. "帮我拍张照"): confirms capture listing in ~0.8s, schedules
     *   immediate background 12.2MP gallery import + HD cache upgrade, and returns right away so voice feedback is instant!
     */
    private suspend fun collectNativeGlassesPhotoPayload(
        beforeHandles: Set<String>,
        highRes: Boolean,
        captureMode: String,
        allowVideoPoster: Boolean = false,
        forAiContext: Boolean = false,
        targetMaxSide: Int = 2560,
    ): JSONObject {
        delay(320)
        media.refresh()
        val created = withTimeoutOrNull(10_000) {
            while (true) {
                val newer = media.captures.value.firstOrNull {
                    it.handle !in beforeHandles && (if (allowVideoPoster) it.isMedia else !it.isVideo)
                }
                if (newer != null) return@withTimeoutOrNull newer
                delay(280)
                media.refresh()
            }
            @Suppress("UNREACHABLE_CODE")
            null
        } ?: return JSONObject().put("ok", false).put("error", "CAPTURE_NOT_LISTED")
        seenPreviewHandles.add(created.handle)
        lastPushedPreviewHandle = created.handle

        if (highRes && !created.isVideo) {
            var kept = media.index.entries.value[created.handle]
            if (kept == null) {
                media.import(listOf(created))
                withTimeoutOrNull(45_000) {
                    media.imported.first { it == created.handle }
                }
                kept = media.index.entries.value[created.handle]
            }
            if (kept != null) {
                val rawBytes = runCatching {
                    context.contentResolver.openInputStream(Uri.parse(kept.uri))?.use { stream ->
                        val all = stream.readBytes()
                        if (kept.clipBytes > 0 && kept.clipBytes < all.size) {
                            all.copyOf((all.size - kept.clipBytes).toInt())
                        } else all
                    }
                }.getOrNull()
                if (rawBytes != null && rawBytes.isNotEmpty()) {
                    val (jpeg, bounds) = decodeUprightJpeg(rawBytes, maxSide = targetMaxSide, quality = 92)
                        ?: (rawBytes to imageBounds(rawBytes))
                    return JSONObject()
                        .put("ok", true)
                        .put("captureId", created.handle)
                        .put("captureMode", "${captureMode}_hd")
                        .put("isHd", true)
                        .put("width", bounds.first)
                        .put("height", bounds.second)
                        .put("jpegBase64", Base64.getEncoder().encodeToString(jpeg))
                }
            }
        }

        // Pure album save ("帮我拍张照"): return immediately without blocking 6s on thumbnail if preview hasn't landed yet!
        if (!forAiContext && !highRes) {
            scheduleIdleGallerySync(delayMs = 450L)
            val quickPreview = created.preview?.id?.let { pid ->
                media.previews.value[pid]?.takeIf { it.exists() } ?: withTimeoutOrNull(900L) {
                    media.previews.map { it[pid] }.first { it != null && it.exists() }
                }
            }
            if (quickPreview == null) {
                return JSONObject()
                    .put("ok", true)
                    .put("captureId", created.handle)
                    .put("captureMode", captureMode)
                    .put("isHd", false)
                    .put("savedToGalleryPending", true)
            }
            val rawQuick = quickPreview.readBytes()
            val (jpeg, bounds) = decodeUprightJpeg(rawQuick, maxSide = 2560, quality = 90)
                ?: (rawQuick to imageBounds(rawQuick))
            return JSONObject()
                .put("ok", true)
                .put("captureId", created.handle)
                .put("captureMode", captureMode)
                .put("isHd", false)
                .put("width", bounds.first)
                .put("height", bounds.second)
                .put("jpegBase64", Base64.getEncoder().encodeToString(jpeg))
        }

        val previewAssetId = created.preview?.id
        val previewFile = if (previewAssetId != null) {
            media.previews.value[previewAssetId]?.takeIf { it.exists() } ?: withTimeoutOrNull(6_000) {
                media.previews.map { it[previewAssetId] }.first { it != null && it.exists() }
            }
        } else null
        if (micJob?.isActive != true) {
            scheduleIdleGallerySync(delayMs = 450L)
        }

        if (previewFile == null) {
            return JSONObject()
                .put("ok", false)
                .put("captureId", created.handle)
                .put("captureMode", captureMode)
                .put("error", "PREVIEW_TIMEOUT")
        }
        seenPreviewHandles.add(created.handle)
        lastPushedPreviewHandle = created.handle
        val rawPreview = previewFile.readBytes()
        val (jpeg, bounds) = decodeUprightJpeg(rawPreview, maxSide = 2560, quality = 90)
            ?: (rawPreview to imageBounds(rawPreview))
        return JSONObject()
            .put("ok", true)
            .put("captureId", created.handle)
            .put("captureMode", captureMode)
            .put("isHd", false)
            .put("width", bounds.first)
            .put("height", bounds.second)
            .put("jpegBase64", Base64.getEncoder().encodeToString(jpeg))
    }

    /**
     * Asynchronously record a short background video clip (`durationSec` = 2..15s) via `AGENTIC_START_RECORDING`
     * without touching the HUD menu, then extract `extractFrames` timeline keyframes as AI visual context.
     */
    private suspend fun handleVideoClip(ws: WebSocket, requestId: String, durationSec: Int, extractFrames: Int) {
        bgSyncJob?.cancel()
        if (connection.state.value.link != LinkState.READY) {
            sendCameraError(ws, requestId, "GLASSES_OFFLINE")
            return
        }
        val cleanSec = durationSec.coerceIn(2, 15)
        val beforeHandles = media.captures.value.map { it.handle }.toSet()
        programmaticCapturesInFlight.incrementAndGet()
        try {
            val started = if (shutter.recording.first()) true else shutter.video(VideoKind.VIDEO)
            if (!started) {
                sendCameraError(ws, requestId, "VIDEO_START_NO_ACK")
                return
            }
            delay(cleanSec * 1_000L)
            shutter.stop()
            val wantFrames = if (micJob?.isActive == true) 1 else extractFrames.coerceIn(1, 6)
            val payload = collectFinishedVideoClipPayload(beforeHandles, extractFrames = wantFrames)
                .put("durationSec", cleanSec)
            if (!payload.optBoolean("ok", false)) {
                sendCameraError(ws, requestId, payload.optString("error", "VIDEO_CLIP_PULL_FAILED"))
                return
            }
            ws.send(payload.put("type", "camera.result").put("requestId", requestId).toString())
        } finally {
            programmaticCapturesInFlight.decrementAndGet()
        }
    }

    private suspend fun collectFinishedVideoClipPayload(
        beforeHandles: Set<String>,
        extractFrames: Int,
    ): JSONObject {
        delay(400)
        media.refresh()
        val created = withTimeoutOrNull(10_000) {
            while (true) {
                val newer = media.captures.value.firstOrNull { it.handle !in beforeHandles && it.isMedia }
                if (newer != null) return@withTimeoutOrNull newer
                delay(300)
                media.refresh()
            }
            @Suppress("UNREACHABLE_CODE")
            null
        } ?: return JSONObject().put("ok", false).put("error", "VIDEO_CAPTURE_NOT_LISTED")

        lastPushedPreviewHandle = created.handle
        seenPreviewHandles.add(created.handle)
        val framesArr = JSONArray()

        if (extractFrames > 1 && micJob?.isActive != true) {
            var kept = media.index.entries.value[created.handle]
            if (kept == null) {
                val oldKeep = media.keepOnGlasses
                media.keepOnGlasses = { true }
                try {
                    media.import(listOf(created))
                    withTimeoutOrNull(35_000) {
                        media.imported.first { it == created.handle }
                    }
                } finally {
                    media.keepOnGlasses = oldKeep
                }
                kept = media.index.entries.value[created.handle]
            }
            if (kept != null) {
                val extracted = extractVideoKeyframesJpeg(
                    uri = Uri.parse(kept.uri),
                    frameCount = extractFrames.coerceIn(2, 6),
                    maxSide = 1600,
                    quality = 88,
                )
                extracted.forEachIndexed { idx, (timeMs, bounds, jpeg) ->
                    framesArr.put(
                        JSONObject()
                            .put("index", idx)
                            .put("timeMs", timeMs)
                            .put("width", bounds.first)
                            .put("height", bounds.second)
                            .put("jpegBase64", Base64.getEncoder().encodeToString(jpeg)),
                    )
                }
            }
        }

        // Fallback (or fast Bluetooth-only mode while voice mic is active): use the ~1s Bluetooth ISP poster JPEG!
        if (framesArr.length() == 0) {
            val previewAssetId = created.preview?.id
            val previewFile = if (previewAssetId != null) {
                media.previews.value[previewAssetId]?.takeIf { it.exists() } ?: withTimeoutOrNull(6_000) {
                    media.previews.map { it[previewAssetId] }.first { it != null && it.exists() }
                }
            } else null
            if (micJob?.isActive != true) scheduleIdleGallerySync()
            if (previewFile == null) {
                return JSONObject().put("ok", false).put("captureId", created.handle).put("error", "VIDEO_PREVIEW_TIMEOUT")
            }
            val rawPreview = previewFile.readBytes()
            val (jpeg, bounds) = decodeUprightJpeg(rawPreview, maxSide = 2560, quality = 90)
                ?: (rawPreview to imageBounds(rawPreview))
            framesArr.put(
                JSONObject()
                    .put("index", 0)
                    .put("timeMs", 0)
                    .put("width", bounds.first)
                    .put("height", bounds.second)
                    .put("jpegBase64", Base64.getEncoder().encodeToString(jpeg)),
            )
        }

        val firstFrame = framesArr.optJSONObject(0)
        return JSONObject()
            .put("ok", true)
            .put("captureId", created.handle)
            .put("captureMode", if (framesArr.length() > 1) "agentic_video_keyframes" else "agentic_video_bluetooth_poster")
            .put("frameCount", framesArr.length())
            .put("frames", framesArr)
            .apply {
                if (firstFrame != null) {
                    put("width", firstFrame.optInt("width"))
                    put("height", firstFrame.optInt("height"))
                    put("jpegBase64", firstFrame.optString("jpegBase64"))
                }
            }
    }

    private fun extractVideoKeyframesJpeg(
        uri: Uri,
        frameCount: Int,
        maxSide: Int = 1600,
        quality: Int = 88,
    ): List<Triple<Long, Pair<Int, Int>, ByteArray>> {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val durMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val count = frameCount.coerceIn(1, 6)
            val timesUs = if (count == 1 || durMs <= 300L) {
                listOf(durMs.coerceAtLeast(100L) * 500L)
            } else {
                (0 until count).map { idx ->
                    val frac = 0.08 + (idx.toDouble() / (count - 1).toDouble()) * 0.84
                    (durMs * frac * 1_000.0).toLong()
                }
            }
            timesUs.mapNotNull { tUs ->
                val bmp = retriever.getFrameAtTime(tUs, MediaMetadataRetriever.OPTION_CLOSEST)
                    ?: retriever.getFrameAtTime(tUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: return@mapNotNull null
                try {
                    val scale = maxSide.toFloat() / maxOf(bmp.width, bmp.height).coerceAtLeast(1)
                    val sized = if (scale < 1f) {
                        Bitmap.createScaledBitmap(
                            bmp,
                            (bmp.width * scale).toInt().coerceAtLeast(1),
                            (bmp.height * scale).toInt().coerceAtLeast(1),
                            true,
                        )
                    } else {
                        bmp
                    }
                    val out = ByteArrayOutputStream()
                    sized.compress(Bitmap.CompressFormat.JPEG, quality, out)
                    val dims = sized.width to sized.height
                    if (sized !== bmp) sized.recycle()
                    Triple(tUs / 1_000L, dims, out.toByteArray())
                } finally {
                    if (!bmp.isRecycled) bmp.recycle()
                }
            }
        } catch (_: Exception) {
            emptyList()
        } finally {
            runCatching { retriever.release() }
        }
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

    // ---------------- Glasses Native Hardware Controls, Virtual Neural Band & Phone Companion ----------------

    private fun sendRpcResult(ws: WebSocket, requestId: String, payload: JSONObject) {
        ws.send(
            payload.put("type", "rpc.result").put("requestId", requestId).toString(),
        )
    }

    private suspend fun handleBandControl(ws: WebSocket, requestId: String, msg: JSONObject) {
        val action = msg.optString("action", "status")
        fun stateJson(): JSONObject {
            val s = virtualBand.state.value
            return JSONObject()
                .put("enabled", s.enabled)
                .put("manifestInstalled", s.manifestInstalled)
                .put("linkState", s.linkState.name)
                .put("ready", s.ready)
                .put("gesturesSubscribed", s.gesturesSubscribed)
                .put("sentCount", s.sentCount)
                .put("ackCount", s.ackCount)
                .put("lastGesture", s.lastGesture)
                .put("lastNote", s.lastNote)
        }
        try {
            when (action) {
                "status" -> sendRpcResult(ws, requestId, JSONObject().put("ok", true).put("band", stateJson()))
                "connect" -> {
                    val res = virtualBand.connect()
                    if (res.isSuccess) {
                        sendRpcResult(ws, requestId, JSONObject().put("ok", true).put("band", stateJson()))
                    } else {
                        sendRpcResult(ws, requestId, JSONObject().put("ok", false).put("error", res.exceptionOrNull()?.message ?: "CONNECT_FAILED").put("band", stateJson()))
                    }
                }
                "disconnect" -> {
                    virtualBand.disconnect()
                    sendRpcResult(ws, requestId, JSONObject().put("ok", true).put("band", stateJson()))
                }
                "gesture" -> {
                    val rawGesture = msg.optString("gesture")
                    val repeat = msg.optInt("repeat", 1).coerceIn(1, 10)
                    val g = VirtualGesture.of(rawGesture)
                    if (g == null) {
                        sendRpcResult(ws, requestId, JSONObject().put("ok", false).put("error", "UNKNOWN_GESTURE: $rawGesture"))
                        return
                    }
                    val res = virtualBand.sendGesture(g, repeat)
                    if (res.isSuccess) {
                        sendRpcResult(ws, requestId, res.getOrThrow().put("band", stateJson()))
                    } else {
                        sendRpcResult(ws, requestId, JSONObject().put("ok", false).put("error", res.exceptionOrNull()?.message ?: "GESTURE_FAILED").put("band", stateJson()))
                    }
                }
                "open_camera" -> {
                    val res = virtualBand.openCameraViewfinder()
                    if (res.isSuccess) {
                        sendRpcResult(ws, requestId, res.getOrThrow().put("band", stateJson()))
                    } else {
                        sendRpcResult(ws, requestId, JSONObject().put("ok", false).put("error", res.exceptionOrNull()?.message ?: "OPEN_CAMERA_FAILED").put("band", stateJson()))
                    }
                }
                "take_photo" -> {
                    val highRes = msg.optBoolean("highRes", false)
                    val payload = captureBackgroundIspPhotoPayload(highRes = highRes, forAiContext = true)
                    sendRpcResult(ws, requestId, payload.put("band", stateJson()))
                }
                "video_clip" -> {
                    val cleanSec = msg.optInt("durationSec", 4).coerceIn(2, 15)
                    val extractFrames = msg.optInt("extractFrames", 4).coerceIn(1, 6)
                    val beforeHandles = media.captures.value.map { it.handle }.toSet()
                    val started = if (shutter.recording.first()) true else shutter.video(VideoKind.VIDEO)
                    if (!started) {
                        sendRpcResult(ws, requestId, JSONObject().put("ok", false).put("error", "VIDEO_START_NO_ACK").put("band", stateJson()))
                        return
                    }
                    delay(cleanSec * 1_000L)
                    shutter.stop()
                    val wantFrames = if (micJob?.isActive == true) 1 else extractFrames
                    val payload = collectFinishedVideoClipPayload(beforeHandles, extractFrames = wantFrames)
                        .put("durationSec", cleanSec)
                        .put("band", stateJson())
                    sendRpcResult(ws, requestId, payload)
                }
                else -> sendRpcResult(ws, requestId, JSONObject().put("ok", false).put("error", "UNKNOWN_BAND_ACTION: $action"))
            }
        } catch (e: Exception) {
            sendRpcResult(ws, requestId, JSONObject().put("ok", false).put("error", e.message ?: "BAND_ERROR"))
        }
    }

    private suspend fun handleGlassesControl(ws: WebSocket, requestId: String, msg: JSONObject) {
        val action = msg.optString("action")
        val audio = context.getSystemService(AudioManager::class.java)
        val isDisplay = isDisplayBuild(connection.state.value.info?.build) ||
            connection.state.value.info?.model.equals("greatwhite", ignoreCase = true)
        try {
            when (action) {
                "volume_get" -> {
                    val maxVol = (audio?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15).coerceAtLeast(1)
                    val curVol = audio?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
                    val btPct = (curVol * 100) / maxVol
                    val devVol = connection.state.value.device?.volume?.percent?.toInt()
                    val notifVol = glassesSettings.value("notification_volume")?.toIntOrNull()
                    sendRpcResult(
                        ws, requestId,
                        JSONObject().put("ok", true)
                            .put("percent", devVol ?: btPct)
                            .put("bluetoothMediaPercent", btPct)
                            .put("notificationVolume", notifVol ?: JSONObject.NULL),
                    )
                }
                "volume_set" -> {
                    val pct = msg.optInt("percent", 50).coerceIn(0, 100)
                    if (audio != null) {
                        val maxVol = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                        val targetIdx = Math.round((pct / 100.0) * maxVol).toInt().coerceIn(0, maxVol)
                        audio.setStreamVolume(AudioManager.STREAM_MUSIC, targetIdx, 0)
                    }
                    val wroteNotif = glassesSettings.write("notification_volume", pct.toString())
                    val mcpRes = if (isDisplay && connection.state.value.link == LinkState.READY) {
                        runCatching {
                            assistant.callDisplayTool("setVolume", JSONObject().put("percent", pct), timeoutMs = 3_500L)
                        }.getOrNull()
                    } else null
                    sendRpcResult(
                        ws, requestId,
                        JSONObject().put("ok", true).put("percent", pct)
                            .put("notificationUpdated", wroteNotif)
                            .put("displayMcp", mcpRes?.text ?: JSONObject.NULL),
                    )
                }
                "brightness_get" -> {
                    val raw = glassesSettings.value("screen_brightness")?.toIntOrNull()
                    val auto = glassesSettings.value("screen_brightness_mode")?.toBooleanStrictOrNull()
                    val pct = raw?.let { ((it * 100) / 255).coerceIn(0, 100) }
                    sendRpcResult(
                        ws, requestId,
                        JSONObject().put("ok", true)
                            .put("percent", pct ?: JSONObject.NULL)
                            .put("raw255", raw ?: JSONObject.NULL)
                            .put("auto", auto ?: JSONObject.NULL),
                    )
                }
                "brightness_set" -> {
                    val auto = if (msg.has("auto") && !msg.isNull("auto")) msg.optBoolean("auto") else null
                    val pct = msg.optInt("percent", 60).coerceIn(1, 100)
                    if (auto == true) {
                        glassesSettings.write("screen_brightness_mode", "true")
                        sendRpcResult(ws, requestId, JSONObject().put("ok", true).put("auto", true))
                    } else {
                        glassesSettings.write("screen_brightness_mode", "false")
                        val raw255 = ((pct * 255) / 100).coerceIn(1, 255)
                        val wrote = glassesSettings.write("screen_brightness", raw255.toString())
                        val mcpRes = if (isDisplay && connection.state.value.link == LinkState.READY) {
                            runCatching {
                                assistant.callDisplayTool("setDisplayBrightness", JSONObject().put("percent", pct), timeoutMs = 3_500L)
                            }.getOrNull()
                        } else null
                        sendRpcResult(
                            ws, requestId,
                            JSONObject().put("ok", true).put("percent", pct).put("auto", false)
                                .put("settingsUpdated", wrote)
                                .put("displayMcp", mcpRes?.text ?: JSONObject.NULL),
                        )
                    }
                }
                "dnd_get" -> {
                    val on = glassesSettings.value("sg_do_not_disturb") == "true"
                    sendRpcResult(ws, requestId, JSONObject().put("ok", true).put("enabled", on))
                }
                "dnd_set" -> {
                    val on = msg.optBoolean("enabled", true)
                    val wrote = glassesSettings.write("sg_do_not_disturb", on.toString())
                    val mcpRes = if (isDisplay && connection.state.value.link == LinkState.READY) {
                        runCatching {
                            assistant.callDisplayTool("setDoNotDisturb", JSONObject().put("enabled", on), timeoutMs = 3_500L)
                        }.getOrNull()
                    } else null
                    sendRpcResult(
                        ws, requestId,
                        JSONObject().put("ok", true).put("enabled", on)
                            .put("settingsUpdated", wrote)
                            .put("displayMcp", mcpRes?.text ?: JSONObject.NULL),
                    )
                }
                "timer_list" -> {
                    val now = System.currentTimeMillis()
                    val arr = JSONArray()
                    for (t in timers.listActive(now)) {
                        val remSec = t.fireAt?.let { ((it - now) / 1000L).coerceAtLeast(0L) }
                        arr.put(
                            JSONObject()
                                .put("id", t.id)
                                .put("type", t.type.name)
                                .put("title", t.title)
                                .put("durationSec", t.durationMs?.div(1000L) ?: JSONObject.NULL)
                                .put("remainingSec", remSec ?: JSONObject.NULL)
                                .put("fireAt", t.fireAt ?: JSONObject.NULL),
                        )
                    }
                    sendRpcResult(ws, requestId, JSONObject().put("ok", true).put("timers", arr))
                }
                "timer_create" -> {
                    val sec = msg.optLong("durationSec", 60L).coerceIn(1L, 86_400L)
                    val title = msg.optString("title", "")
                    val tar = timers.createTimer(connection, sec, title)
                    sendRpcResult(
                        ws, requestId,
                        JSONObject().put("ok", true)
                            .put("id", tar.id)
                            .put("title", tar.title)
                            .put("durationSec", sec)
                            .put("fireAt", tar.fireAt ?: JSONObject.NULL),
                    )
                }
                "timer_cancel" -> {
                    val query = msg.optString("query", "")
                    val removed = timers.cancelTimers(connection, query)
                    sendRpcResult(ws, requestId, JSONObject().put("ok", true).put("cancelledCount", removed))
                }
                "captions_status" -> {
                    val st = captions.state.value
                    val linesArr = JSONArray()
                    for (line in st.lines.takeLast(20)) {
                        linesArr.put(
                            JSONObject()
                                .put("id", line.id)
                                .put("text", line.text)
                                .put("source", line.source ?: JSONObject.NULL)
                                .put("done", line.done)
                                .put("time", line.time),
                        )
                    }
                    sendRpcResult(
                        ws, requestId,
                        JSONObject().put("ok", true)
                            .put("phase", st.phase.name)
                            .put("mode", st.mode.name)
                            .put("lines", linesArr),
                    )
                }
                "captions_start" -> {
                    val mode = if (msg.optString("mode").equals("translation", ignoreCase = true)) {
                        CaptionsMode.TRANSLATION
                    } else {
                        CaptionsMode.CAPTIONS
                    }
                    val selfLang = msg.optString("selfLang", "zh").ifBlank { "zh" }
                    val otherLang = msg.optString("otherLang", "en").ifBlank { "en" }
                    captions.start(mode, selfLang, otherLang)
                    delay(400)
                    sendRpcResult(
                        ws, requestId,
                        JSONObject().put("ok", true)
                            .put("phase", captions.state.value.phase.name)
                            .put("mode", mode.name)
                            .put("selfLang", selfLang)
                            .put("otherLang", otherLang),
                    )
                }
                "captions_stop" -> {
                    captions.stop()
                    sendRpcResult(ws, requestId, JSONObject().put("ok", true).put("phase", captions.state.value.phase.name))
                }
                "display_navigate" -> {
                    val dest = msg.optString("destination", "").trim()
                    val mode = msg.optString("travelMode", "WALKING").uppercase(Locale.ROOT).let {
                        if (it in setOf("WALKING", "DRIVING", "BICYCLING", "TRANSIT")) it else "WALKING"
                    }
                    var lat = msg.optDouble("latitude", Double.NaN)
                    var lng = msg.optDouble("longitude", Double.NaN)
                    var resolvedName = dest
                    if (lat.isNaN() || lng.isNaN()) {
                        if (dest.isEmpty()) {
                            sendRpcResult(ws, requestId, JSONObject().put("ok", false).put("error", "MISSING_DESTINATION"))
                            return
                        }
                        val geocoded = geocodePlace(dest)
                        if (geocoded != null) {
                            lat = geocoded.first
                            lng = geocoded.second
                            resolvedName = geocoded.third
                        } else {
                            // Fallback: open map search directly on Display
                            val mapRes = assistant.callDisplayTool("openMap", JSONObject().put("query", dest))
                            sendRpcResult(
                                ws, requestId,
                                JSONObject().put("ok", !mapRes.isError)
                                    .put("mode", "openMap_fallback")
                                    .put("destination", dest)
                                    .put("detail", mapRes.text),
                            )
                            return
                        }
                    }
                    val args = JSONObject()
                        .put("latitude", lat)
                        .put("longitude", lng)
                        .put("destinationName", resolvedName.ifBlank { "Destination" })
                        .put("travelMode", mode)
                    val res = assistant.callDisplayTool("navigateTo", args)
                    sendRpcResult(
                        ws, requestId,
                        JSONObject().put("ok", !res.isError)
                            .put("destination", resolvedName)
                            .put("latitude", lat)
                            .put("longitude", lng)
                            .put("travelMode", mode)
                            .put("detail", res.text),
                    )
                }
                "display_stop_navigation" -> {
                    val res = assistant.callDisplayTool("stopNavigation")
                    sendRpcResult(ws, requestId, JSONObject().put("ok", !res.isError).put("detail", res.text))
                }
                "display_open_url" -> {
                    val url = msg.optString("url").trim()
                    val res = assistant.callDisplayTool("openUrl", JSONObject().put("url", url))
                    sendRpcResult(ws, requestId, JSONObject().put("ok", !res.isError).put("url", url).put("detail", res.text))
                }
                "display_open_map" -> {
                    val query = msg.optString("query").trim()
                    val res = assistant.callDisplayTool("openMap", JSONObject().put("query", query))
                    sendRpcResult(ws, requestId, JSONObject().put("ok", !res.isError).put("query", query).put("detail", res.text))
                }
                "display_start_app" -> {
                    val pkg = msg.optString("packageName").trim()
                    val res = assistant.callDisplayTool("startApp", JSONObject().put("packageName", pkg))
                    sendRpcResult(ws, requestId, JSONObject().put("ok", !res.isError).put("packageName", pkg).put("detail", res.text))
                }
                "display_mcp_list" -> {
                    val tools = assistant.listDisplayTools()
                    val arr = JSONArray()
                    for ((name, desc) in tools) {
                        arr.put(JSONObject().put("name", name).put("description", desc.help).put("schema", desc.schema))
                    }
                    sendRpcResult(ws, requestId, JSONObject().put("ok", true).put("tools", arr))
                }
                "display_mcp_call" -> {
                    assistant.setBridgeActive(true)
                    val tool = msg.optString("tool").trim()
                    val args = msg.optJSONObject("arguments") ?: JSONObject()
                    val res = assistant.callDisplayTool(tool, args)
                    sendRpcResult(ws, requestId, JSONObject().put("ok", !res.isError).put("tool", tool).put("detail", res.text))
                }
                "event_log" -> {
                    val limit = msg.optInt("limit", 50).coerceIn(1, 200)
                    val arr = JSONArray()
                    for (line in eventLog.lines.value.takeLast(limit)) arr.put(line)
                    sendRpcResult(ws, requestId, JSONObject().put("ok", true).put("lines", arr))
                }
                "config_get", "config_read", "config_set" -> sendRpcResult(ws, requestId, handleConfigControl(action, msg))
                else -> sendRpcResult(ws, requestId, JSONObject().put("ok", false).put("error", "UNKNOWN_GLASSES_ACTION: $action"))
            }
        } catch (e: Exception) {
            sendRpcResult(ws, requestId, JSONObject().put("ok", false).put("error", e.message ?: "GLASSES_CONTROL_ERROR"))
        }
    }

    /**
     * The glasses' MobileConfig (Meta's server-side switches). `config_get` answers from what Jarvis last read or wrote;
     * `config_read` pulls a fresh bug report over Wi-Fi Direct (Bluetooth fallback) unless `force` is false and
     * something was read before; `config_set` writes `values` (param name to bool, int, double or string) over the
     * current table and, with `confirm`, reads the glasses again so `landed` says whether their report shows them.
     * Most switches apply after the glasses restart.
     */
    private suspend fun handleConfigControl(action: String, msg: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val names: List<String> = msg.optJSONArray("names")?.let { a -> List(a.length()) { a.getString(it) } }.orEmpty()
        fun picked(map: Map<String, Any>): JSONObject {
            val out = JSONObject()
            for (n in names) out.put(n, map[n] ?: JSONObject.NULL)
            return out
        }
        fun summary(s: ConfigState): JSONObject = JSONObject()
            .put("paramsCount", s.params.size)
            .put("boot", s.boot ?: JSONObject.NULL)
            .put("readAt", s.readAt ?: JSONObject.NULL)
            .put("reportedAt", s.reportedAt ?: JSONObject.NULL)
            .put("unserved", s.unserved)
            .put("busy", s.busy?.name ?: JSONObject.NULL)
            .put("note", s.note?.let { JSONObject().put("kind", it.kind.name).put("why", it.why) } ?: JSONObject.NULL)
        suspend fun readFresh(): Boolean {
            if (media.importing.value) runCatching { media.stop() }
            val loaded = glassesConfig.readOverWifi(live, force = true)
            withTimeoutOrNull(15_000L) { connection.state.first { it.link == LinkState.READY } }
            return loaded && glassesConfig.state.value.params.isNotEmpty()
        }
        // What tables() accepts per param type: 1 bool, 2 int64, 3 string, 4 double; it silently drops the rest.
        fun fits(p: McParam, v: Any) = when (p.type) {
            1 -> v is Boolean
            2 -> v is Long || v is Int
            3 -> v is String
            4 -> v is Number
            else -> false
        }
        fun same(a: Any?, b: Any) = a == b || (a is Number && b is Number && a.toDouble() == b.toDouble())

        if (!awaitGlassesReady()) return@withContext JSONObject().put("ok", false).put("error", "GLASSES_NOT_CONNECTED")
        when (action) {
            "config_get" -> {
                val s = glassesConfig.state.value
                JSONObject().put("ok", true).put("summary", summary(s))
                    .put("values", if (names.isEmpty()) JSONObject(s.values) else picked(s.values))
                    .put("reported", if (names.isEmpty()) JSONObject(s.reported) else picked(s.reported))
            }
            "config_read" -> {
                val fresh = if (msg.optBoolean("force", true) || glassesConfig.state.value.params.isEmpty()) readFresh() else true
                val s = glassesConfig.state.value
                JSONObject().put("ok", fresh).put("summary", summary(s)).put("values", picked(s.values)).put("reported", picked(s.reported))
            }
            "config_set" -> {
                val changes = LinkedHashMap<String, Any>()
                msg.optJSONObject("values")?.let { v ->
                    for (k in v.keys()) {
                        val x = v.get(k)
                        if (x != JSONObject.NULL) changes[k] = if (x is Int) x.toLong() else x
                    }
                }
                if (changes.isEmpty()) return@withContext JSONObject().put("ok", false).put("error", "NO_VALUES")
                if ((msg.optBoolean("refresh") || glassesConfig.state.value.params.isEmpty()) && !readFresh()) {
                    return@withContext JSONObject().put("ok", false).put("error", "CONFIG_NOT_READ")
                }
                val params = glassesConfig.state.value.params
                val unknown = changes.keys.filter { it !in params }
                if (unknown.isNotEmpty()) return@withContext JSONObject().put("ok", false).put("error", "UNKNOWN_PARAMS: ${unknown.joinToString()}")
                val mistyped = changes.filter { (k, v) -> !fits(params.getValue(k), v) }.keys
                if (mistyped.isNotEmpty()) return@withContext JSONObject().put("ok", false).put("error", "TYPE_MISMATCH: ${mistyped.joinToString()}")
                val why = glassesConfig.send(changes)
                val out = JSONObject().put("summary", summary(glassesConfig.state.value)).put("values", picked(glassesConfig.state.value.values))
                if (why != null) {
                    out.put("ok", false).put("error", "NOT_SENT: $why")
                } else {
                    out.put("ok", true)
                    if (msg.optBoolean("confirm")) {
                        val fresh = readFresh()
                        val s = glassesConfig.state.value
                        out.put("confirmed", fresh)
                            .put("landed", fresh && changes.all { (k, v) -> same(s.reported[k], v) })
                            .put("reported", picked(s.reported))
                            .put("summary", summary(s))
                    }
                }
                out
            }
            else -> JSONObject().put("ok", false).put("error", "UNKNOWN_CONFIG_ACTION: $action")
        }
    }

    /** The link READY, reconnected once when it is not; false when the glasses stay unreachable. */
    private suspend fun awaitGlassesReady(): Boolean {
        if (connection.state.value.link != LinkState.READY) {
            runCatching { GlassesService.reconnect(context) }
            withTimeoutOrNull(20_000L) { connection.state.first { it.link == LinkState.READY } }
        }
        return connection.state.value.link == LinkState.READY
    }

    private suspend fun handlePhoneControl(ws: WebSocket, requestId: String, msg: JSONObject) {
        val action = msg.optString("action", "status")
        try {
            when (action) {
                "status" -> {
                    val st = phoneLine.status()
                    sendRpcResult(
                        ws, requestId,
                        JSONObject().put("ok", !st.failed)
                            .put("summary", st.text)
                            .put("tailscaleIp", detectPhoneIp(tailscaleOnly = true) ?: JSONObject.NULL)
                            .put("lanIp", detectPhoneIp(tailscaleOnly = false) ?: JSONObject.NULL),
                    )
                }
                "location" -> {
                    val locDone = phoneLine.location()
                    val fix = phonePosition.fix() ?: runCatching { phonePosition.freshFix(5_000L) }.getOrNull()
                    val out = JSONObject()
                        .put("ok", !locDone.failed || fix != null)
                        .put("summary", locDone.text)
                    if (fix != null) {
                        out.put("latitude", fix.latitude)
                            .put("longitude", fix.longitude)
                            .put("accuracyMeters", fix.accuracy.toDouble())
                            .put("timestamp", fix.time)
                    }
                    sendRpcResult(ws, requestId, out)
                }
                "weather" -> {
                    val place = msg.optString("place", "").trim()
                    val days = msg.optInt("days", 3).coerceIn(1, 7)
                    val res = phoneLine.weather(place, days)
                    sendRpcResult(ws, requestId, JSONObject().put("ok", !res.failed).put("summary", res.text))
                }
                "calendar" -> {
                    val fromDays = msg.optInt("fromDays", 0).coerceIn(-7, 30)
                    val days = msg.optInt("days", 1).coerceIn(1, 14)
                    val res = phoneLine.calendar(fromDays, days)
                    sendRpcResult(ws, requestId, JSONObject().put("ok", !res.failed).put("summary", res.text))
                }
                "media_now_playing" -> {
                    val np = phoneActions.nowPlaying()
                    sendRpcResult(
                        ws, requestId,
                        JSONObject().put("ok", np.unknown.isNullOrEmpty() || np.unknown == "nothing is playing")
                            .put("app", np.app)
                            .put("title", np.title)
                            .put("artist", np.artist)
                            .put("playing", np.playing)
                            .put("note", np.unknown ?: ""),
                    )
                }
                "media_control" -> {
                    val raw = msg.optString("control", "pause").trim().uppercase(Locale.ROOT)
                    val ctrl = MediaControl.entries.firstOrNull { it.name == raw } ?: when (raw) {
                        "PLAY" -> MediaControl.RESUME
                        "SKIP", "SKIP_NEXT" -> MediaControl.NEXT
                        "PREV", "SKIP_PREVIOUS" -> MediaControl.PREVIOUS
                        else -> null
                    }
                    if (ctrl == null) {
                        sendRpcResult(ws, requestId, JSONObject().put("ok", false).put("error", "UNKNOWN_MEDIA_CONTROL: $raw"))
                        return
                    }
                    val done = phoneActions.control(ctrl)
                    sendRpcResult(
                        ws, requestId,
                        JSONObject().put("ok", done.failure == null)
                            .put("app", done.app)
                            .put("control", ctrl.name)
                            .put("error", done.failure ?: JSONObject.NULL),
                    )
                }
                "media_play" -> {
                    val query = msg.optString("query", "").trim()
                    val app = msg.optString("app", "").trim()
                    val done = phoneActions.play(query, app)
                    sendRpcResult(
                        ws, requestId,
                        JSONObject().put("ok", done.failure == null)
                            .put("app", done.app)
                            .put("playing", done.playing)
                            .put("opened", done.opened)
                            .put("error", done.failure ?: JSONObject.NULL),
                    )
                }
                "notifications_list" -> {
                    val messenger = assistant.messaging
                    if (messenger == null) {
                        sendRpcResult(
                            ws, requestId,
                            JSONObject().put("ok", false)
                                .put("error", "NOTIFICATION_LISTENER_OFF")
                                .put("message", "手机通知读取服务未开启（请在系统通知使用权中允许 Jarvis）"),
                        )
                        return
                    }
                    val last = messenger.lastAnnounced()
                    val arr = JSONArray()
                    for (chat in messenger.chats()) {
                        val linesArr = JSONArray()
                        for (line in chat.lines) {
                            linesArr.put(
                                JSONObject()
                                    .put("sender", line.sender)
                                    .put("text", line.text)
                                    .put("time", line.time),
                            )
                        }
                        arr.put(
                            JSONObject()
                                .put("key", chat.conversation.key)
                                .put("sender", chat.conversation.sender)
                                .put("app", chat.conversation.app)
                                .put("group", chat.group)
                                .put("canReply", chat.canReply)
                                .put("messages", linesArr),
                        )
                    }
                    val lastJson = last?.let {
                        JSONObject().put("key", it.key).put("sender", it.sender).put("app", it.app)
                    } ?: JSONObject.NULL
                    sendRpcResult(
                        ws, requestId,
                        JSONObject().put("ok", true).put("chats", arr).put("lastAnnounced", lastJson),
                    )
                }
                "notifications_reply" -> {
                    val messenger = assistant.messaging
                    if (messenger == null) {
                        sendRpcResult(ws, requestId, JSONObject().put("ok", false).put("error", "NOTIFICATION_LISTENER_OFF"))
                        return
                    }
                    val target = msg.optString("target", "").trim()
                    val text = msg.optString("text", "").trim()
                    if (text.isEmpty()) {
                        sendRpcResult(ws, requestId, JSONObject().put("ok", false).put("error", "EMPTY_REPLY_TEXT"))
                        return
                    }
                    val chats = messenger.chats()
                    val chosen = when {
                        target.isEmpty() -> messenger.lastAnnounced() ?: chats.firstOrNull { it.canReply }?.conversation
                        else -> chats.firstOrNull {
                            it.conversation.key == target ||
                                it.conversation.sender.contains(target, ignoreCase = true) ||
                                it.conversation.app.contains(target, ignoreCase = true)
                        }?.conversation
                    }
                    if (chosen == null) {
                        sendRpcResult(ws, requestId, JSONObject().put("ok", false).put("error", "CONVERSATION_NOT_FOUND"))
                        return
                    }
                    val err = messenger.reply(chosen, text)
                    sendRpcResult(
                        ws, requestId,
                        JSONObject().put("ok", err == null)
                            .put("sender", chosen.sender)
                            .put("app", chosen.app)
                            .put("error", err ?: JSONObject.NULL),
                    )
                }
                "calls_recent" -> {
                    val count = msg.optInt("count", 10).coerceIn(1, 30)
                    val missed = msg.optBoolean("missedOnly", false)
                    val res = phoneLine.recentCalls(count, missed)
                    sendRpcResult(ws, requestId, JSONObject().put("ok", !res.failed).put("summary", res.text))
                }
                "call_place" -> {
                    val who = msg.optString("who", "").trim()
                    val kind = msg.optString("kind", "").trim()
                    val whatsApp = msg.optBoolean("whatsApp", false)
                    val res = phoneLine.call(who, kind, whatsApp)
                    sendRpcResult(ws, requestId, JSONObject().put("ok", !res.failed && !res.asked).put("asked", res.asked).put("summary", res.text))
                }
                "sms_send" -> {
                    val who = msg.optString("who", "").trim()
                    val kind = msg.optString("kind", "").trim()
                    val text = msg.optString("message", "").trim()
                    val res = phoneLine.text(who, kind, text)
                    sendRpcResult(ws, requestId, JSONObject().put("ok", !res.failed && !res.asked).put("asked", res.asked).put("summary", res.text))
                }
                "find_phone" -> {
                    val stop = msg.optBoolean("stop", false)
                    val res = phoneLine.findPhone(stop)
                    sendRpcResult(ws, requestId, JSONObject().put("ok", !res.failed).put("summary", res.text))
                }
                "directions" -> {
                    val dest = msg.optString("destination", "").trim()
                    val mode = msg.optString("mode", "walking").trim().lowercase(Locale.ROOT)
                    val done = phoneActions.directions(dest, mode)
                    sendRpcResult(
                        ws, requestId,
                        JSONObject().put("ok", done.failure == null)
                            .put("app", done.app)
                            .put("opened", done.opened)
                            .put("error", done.failure ?: JSONObject.NULL),
                    )
                }
                else -> sendRpcResult(ws, requestId, JSONObject().put("ok", false).put("error", "UNKNOWN_PHONE_ACTION: $action"))
            }
        } catch (e: Exception) {
            sendRpcResult(ws, requestId, JSONObject().put("ok", false).put("error", e.message ?: "PHONE_CONTROL_ERROR"))
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun geocodePlace(query: String): Triple<Double, Double, String>? = withContext(Dispatchers.IO) {
        if (Geocoder.isPresent()) {
            val found = runCatching {
                Geocoder(context, Locale.getDefault()).getFromLocationName(query, 1)?.firstOrNull()
            }.getOrNull()
            if (found != null) {
                return@withContext Triple(found.latitude, found.longitude, found.featureName?.takeIf { it.isNotBlank() } ?: query)
            }
        }
        val meteo = runCatching { OpenMeteo.place(query, Locale.getDefault().language) }.getOrNull()
        if (meteo != null) Triple(meteo.latitude, meteo.longitude, meteo.name) else null
    }

    private fun detectPhoneIp(tailscaleOnly: Boolean): String? = runCatching {
        val ifaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        for (nif in ifaces) {
            if (!nif.isUp || nif.isLoopback) continue
            for (addr in nif.inetAddresses.toList()) {
                if (addr !is Inet4Address || addr.isLoopbackAddress) continue
                val ip = addr.hostAddress ?: continue
                val b0 = addr.address[0].toInt() and 0xFF
                val b1 = addr.address[1].toInt() and 0xFF
                val isTailscale = b0 == 100 && b1 in 64..127
                if (tailscaleOnly && isTailscale) return@runCatching ip
                if (!tailscaleOnly && !isTailscale) return@runCatching ip
            }
        }
        null
    }.getOrNull()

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

private val MD_FENCE_LINE_RE = Regex("""(?m)^\s*(`{3,}|~{3,})[^\n]*$""")
private val MD_HEADING_PREFIX_RE = Regex("""(?m)^\s{0,3}#{1,6}\s+""")
private val MD_QUOTE_PREFIX_RE = Regex("""(?m)^\s*>\s?""")
private val MD_LINK_RE = Regex("""\[([^\]]+)]\([^)]+\)""")
private val MD_BOLD_RE = Regex("""\*\*([^*]+)\*\*""")
private const val KINSOKU_CLOSERS = "。，、；：？！）》」』】,.!?;:)"
private const val HUD_CODE_PLACEHOLDER = "[代码详见电脑]"
private const val SPEECH_SAMPLE_RATE = 24_000

// Phone-rendered speech: 2 s of AudioTrack buffer absorbs synthesizer jitter; the first 120 ms (5,760 B) gates playback
// for a crisp onset, and an underrun re-cushions 360 ms before resuming.
private const val PHONE_SPEECH_TRACK_BUFFER_BYTES = 96_000
private const val PHONE_SPEECH_PREBUFFER_BYTES = 5_760L
private const val PHONE_SPEECH_RECUSHION_BYTES = 17_280L

// Bluetooth sink latency plus a natural reading lookahead, so a page flips just before the voice crosses its start.
private const val PHONE_HUD_LOOKAHEAD_BYTES = 31_200L
// Silence a phone-rendered turn may sit in before it is closed: only while the bridge socket is down is it certain
// that no further clause is coming.
private const val PHONE_SPEECH_OFFLINE_IDLE_MS = 6_000L
private const val PHONE_SPEECH_ONLINE_IDLE_MS = 120_000L

/** Clean Markdown syntax into crisp plain text suitable for 28sp waveguide HUD and neural TTS playback. */
internal fun stripMarkdownForSpeechAndHud(raw: String): String {
    if (raw.isBlank()) return ""
    return raw
        .replace("\r\n", "\n")
        .replace(MD_FENCE_LINE_RE, "")
        .replace(MD_HEADING_PREFIX_RE, "")
        .replace(MD_QUOTE_PREFIX_RE, "")
        .replace(MD_LINK_RE, "$1")
        .replace(MD_BOLD_RE, "$1")
        .replace("`", "")
        .lines()
        .map { it.trimEnd() }
        .joinToString("\n")
        .replace(Regex("\n{3,}"), "\n\n")
        .trim()
}

/** Paginate text locally for Meta Ray-Ban Display 600x600 @ 28sp (30 half-width visual columns, max 7 lines/page). */
internal fun paginateLocalHud(rawText: String, maxCols: Int = 30): List<String> {
    val clean = rawText.trim()
    if (clean.isEmpty()) return emptyList()
    val wrapped = ArrayList<String>()
    for (rawLine in clean.split('\n')) {
        val line = rawLine.trim()
        if (line.isEmpty()) continue
        for (range in wrapHudLineRanges(line, maxCols)) wrapped.add(line.substring(range.start, range.end))
    }
    if (wrapped.isEmpty()) return emptyList()
    if (wrapped.size <= 7) return listOf(wrapped.joinToString("\n"))
    return wrapped.chunked(6).map { it.joinToString("\n") }
}

internal data class LocalHudDeck(val pages: List<String>, val offsets: List<Int>)

/**
 * Paginate a streamed answer for the lens and report, for every page, the character offset in [rawText] where it
 * starts. Those offsets share their coordinate space with the `charStart` / `charEnd` of jarvisd `tts.clause` events,
 * so playback progress can be mapped onto the page that is being spoken.
 */
internal fun paginateLocalHudWithOffsets(rawText: String, maxCols: Int = 30): LocalHudDeck {
    val clean = rawText.trim()
    if (clean.isEmpty()) return LocalHudDeck(emptyList(), emptyList())
    val deckOffsetInRaw = rawText.length - rawText.trimStart().length
    val lines = ArrayList<Pair<String, Int>>()
    var inCodeFence = false
    var lineStart = 0
    for (rawLine in clean.split('\n')) {
        val lineOffset = lineStart
        lineStart += rawLine.length + 1
        val text = rawLine.trim()
        if (text.isEmpty()) continue
        val base = deckOffsetInRaw + lineOffset + (rawLine.length - rawLine.trimStart().length)
        if (text.startsWith("```")) {
            if (!inCodeFence) {
                inCodeFence = true
                lines.add(HUD_CODE_PLACEHOLDER to base)
            } else {
                inCodeFence = false
            }
            continue
        }
        if (inCodeFence) continue
        val cleaned = stripInlineMarkdownWithOrigin(text)
        if (cleaned.text.isBlank()) continue
        for (range in wrapHudLineRanges(cleaned.text, maxCols)) {
            lines.add(cleaned.text.substring(range.start, range.end) to (base + cleaned.origin[range.start]))
        }
    }
    if (lines.isEmpty()) return LocalHudDeck(emptyList(), emptyList())
    val pageChunks = if (lines.size <= 7) listOf(lines) else lines.chunked(6)
    return LocalHudDeck(
        pages = pageChunks.map { chunk -> chunk.joinToString("\n") { it.first } },
        offsets = pageChunks.map { chunk -> chunk.first().second },
    )
}

private class HudLineRange(val start: Int, val end: Int)

/** Split one already-trimmed line into visual-column-bounded segments, keeping each segment's start / end index. */
private fun wrapHudLineRanges(line: String, maxCols: Int): List<HudLineRange> {
    val out = ArrayList<HudLineRange>()
    var cols = 0
    var i = 0
    var start = -1
    var end = -1

    fun flush() {
        if (start >= 0) out.add(HudLineRange(start, end))
        start = -1
        end = -1
        cols = 0
    }

    while (i < line.length) {
        val ch = line[i]
        val w = if (ch.code <= 0x024F) 1 else 2
        if (cols + w > maxCols && start >= 0) {
            if (ch in KINSOKU_CLOSERS && cols + w <= maxCols + 2) {
                end = i + 1
                flush()
                i++
                continue
            }
            // Never break inside a Latin word while an earlier space of this segment can host the line break.
            val space = if (isHudWordChar(ch) && i > start && isHudWordChar(line[i - 1])) line.lastIndexOf(' ', i - 1) else -1
            if (space > start) {
                var contentEnd = space
                while (line[contentEnd - 1] == ' ') contentEnd--
                out.add(HudLineRange(start, contentEnd))
                start = space
                while (line[start] == ' ') start++
                cols = 0
                for (k in start until i) cols += if (line[k].code <= 0x024F) 1 else 2
                // The shortened segment is re-checked against the same rules before `ch` is appended.
                continue
            }
            flush()
        }
        if (start < 0 && ch == ' ') {
            i++
            continue
        }
        if (start < 0) start = i
        if (ch != ' ') end = i + 1
        cols += w
        i++
    }
    if (start >= 0) out.add(HudLineRange(start, end))
    return out
}

private fun isHudWordChar(ch: Char): Boolean =
    ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9'

/** A line plus, for every kept character, its index in the line the transformations started from. */
private class OriginText(val text: String, val origin: IntArray)

private fun originReplace(src: OriginText, regex: Regex, keepGroup: Int?): OriginText {
    val sb = StringBuilder(src.text.length)
    val origins = IntArray(src.text.length)
    var n = 0
    var last = 0
    for (match in regex.findAll(src.text)) {
        val from = match.range.first
        val to = match.range.last + 1
        if (to <= last) continue
        for (i in last until from) {
            sb.append(src.text[i])
            origins[n++] = src.origin[i]
        }
        val kept = if (keepGroup != null) match.groups[keepGroup]?.range else null
        if (kept != null) {
            for (i in kept.first..kept.last) {
                sb.append(src.text[i])
                origins[n++] = src.origin[i]
            }
        }
        last = to
    }
    for (i in last until src.text.length) {
        sb.append(src.text[i])
        origins[n++] = src.origin[i]
    }
    return OriginText(sb.toString(), origins.copyOf(n))
}

private val HUD_HEADING_PREFIX = Regex("""^\s{0,3}#{1,6}\s+""")
private val HUD_QUOTE_PREFIX = Regex("""^\s*>\s?""")
private val HUD_LINK = Regex("""\[([^\]]+)]\([^)]+\)""")
private val HUD_BOLD = Regex("""\*\*([^*]+)\*\*""")

/** Remove single-line Markdown markers (headings, quotes, links, bold, backticks) while tracking character origins. */
private fun stripInlineMarkdownWithOrigin(line: String): OriginText {
    var out = OriginText(line, IntArray(line.length) { it })
    out = originReplace(out, HUD_HEADING_PREFIX, null)
    out = originReplace(out, HUD_QUOTE_PREFIX, null)
    out = originReplace(out, HUD_LINK, 1)
    out = originReplace(out, HUD_BOLD, 1)
    out = originReplace(out, Regex("`"), null)
    return out
}

internal fun formatLocalHudPage(pages: List<String>, pageIndex: Int, speaking: Boolean = false, streaming: Boolean = false): String {
    if (pages.isEmpty()) return ""
    val idx = pageIndex.coerceIn(0, pages.lastIndex)
    if (pages.size == 1) return pages[0]
    val header = when {
        streaming -> "◐ 生成中 ${idx + 1}/${pages.size}…"
        speaking -> "▶ 贾维斯 ${idx + 1}/${pages.size}"
        idx + 1 < pages.size -> "▸ 贾维斯 ${idx + 1}/${pages.size} · 说下一页"
        else -> "▸ 贾维斯 ${idx + 1}/${pages.size} · 已到末页"
    }
    return "$header\n${pages[idx]}"
}

private val IMA_INDEX_TABLE = intArrayOf(
    -1, -1, -1, -1, 2, 4, 6, 8,
    -1, -1, -1, -1, 2, 4, 6, 8,
)

private val IMA_STEP_TABLE = intArrayOf(
    7, 8, 9, 10, 11, 12, 13, 14, 16, 17,
    19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
    50, 55, 60, 66, 73, 80, 88, 97, 107, 118,
    130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
    337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
    876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
    2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358,
    5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
    15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767,
)

/**
 * Decode a 4-bit IMA-ADPCM `JADP` frame (`4:1` compressed 24kHz TTS audio) into 16-bit LE PCM,
 * or pass raw PCM16 frames straight through unchanged.
 */
internal fun decodeTtsWireFrame(frame: ByteArray): ByteArray {
    if (frame.size < 8 ||
        frame[0] != 'J'.code.toByte() ||
        frame[1] != 'A'.code.toByte() ||
        frame[2] != 'D'.code.toByte() ||
        frame[3] != 'P'.code.toByte()
    ) {
        return frame
    }
    var pred = ((frame[5].toInt() shl 8) or (frame[4].toInt() and 0xFF)).toShort().toInt()
    var idx = (frame[6].toInt() and 0xFF).coerceIn(0, 88)
    val oddFlag = (frame[7].toInt() and 0x01) != 0
    val dataBytes = frame.size - 8
    if (dataBytes <= 0) return ByteArray(0)
    val totalSamples = dataBytes * 2 - if (oddFlag) 1 else 0
    if (totalSamples <= 0) return ByteArray(0)

    val out = ByteArray(totalSamples * 2)
    var outPos = 0
    var sampleIdx = 0
    for (bIdx in 8 until frame.size) {
        val packed = frame[bIdx].toInt() and 0xFF
        for (shift in 0..4 step 4) {
            if (sampleIdx >= totalSamples) break
            val nib = (packed ushr shift) and 0x0F
            val step = IMA_STEP_TABLE[idx]
            var vpdiff = step shr 3
            if ((nib and 4) != 0) vpdiff += step
            if ((nib and 2) != 0) vpdiff += step shr 1
            if ((nib and 1) != 0) vpdiff += step shr 2
            if ((nib and 8) != 0) pred -= vpdiff else pred += vpdiff
            if (pred > 32767) pred = 32767 else if (pred < -32768) pred = -32768
            idx += IMA_INDEX_TABLE[nib]
            if (idx < 0) idx = 0 else if (idx > 88) idx = 88
            out[outPos] = (pred and 0xFF).toByte()
            out[outPos + 1] = ((pred shr 8) and 0xFF).toByte()
            outPos += 2
            sampleIdx++
        }
    }
    return out
}
