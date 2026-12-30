package com.parallelarc.jarvis.jarvis

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.location.Geocoder
import android.net.Uri
import android.os.SystemClock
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
import com.parallelarc.jarvis.core.connection.CAMERA_PHOTO_STARTED
import com.parallelarc.jarvis.core.connection.CAMERA_PREVIEW_PHOTO_STARTED
import com.parallelarc.jarvis.core.connection.CAMERA_VIDEO_STARTED
import com.parallelarc.jarvis.core.connection.DisplayRecording
import com.parallelarc.jarvis.core.connection.GlassesConnection
import com.parallelarc.jarvis.core.connection.GlassesLink
import com.parallelarc.jarvis.core.connection.PrompterLook
import com.parallelarc.jarvis.core.connection.PrompterPhase
import com.parallelarc.jarvis.core.connection.Shutter
import com.parallelarc.jarvis.core.connection.Teleprompter
import com.parallelarc.jarvis.core.connection.VideoKind
import com.parallelarc.jarvis.core.connection.isDisplayBuild
import com.parallelarc.jarvis.core.media.ConfigState
import com.parallelarc.jarvis.core.media.GlassesConfig
import com.parallelarc.jarvis.core.media.LiveStream
import com.parallelarc.jarvis.core.media.McParam
import com.parallelarc.jarvis.core.media.MediaImport
import com.parallelarc.jarvis.core.session.LinkState
import com.parallelarc.jarvis.core.settings.GlassesSettings
import com.parallelarc.jarvis.gallery.AutoImport
import com.parallelarc.jarvis.gallery.ImportChoice
import com.parallelarc.jarvis.connection.InternetProbe
import com.parallelarc.jarvis.connection.InteractionPower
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
import java.util.Base64
import java.util.Collections
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

/** User-selectable Codex reasoning effort for the persistent Jarvis master conversation. */
enum class CodexReasoningEffort(
    val wire: String,
    val label: String,
    val detail: String,
) {
    LOW("low", "轻度", "响应最快，适合日常简单问答"),
    MEDIUM("medium", "均衡", "默认推荐，兼顾响应速度与思考深度"),
    HIGH("high", "深度", "适合复杂分析、代码排查与方案规划"),
    XHIGH("xhigh", "极深", "最高推理强度，思考耗时会明显变长"),
    ;

    companion object {
        val DEFAULT = MEDIUM

        fun fromWire(raw: String?): CodexReasoningEffort {
            val clean = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
            return entries.firstOrNull { it.wire == clean } ?: DEFAULT
        }
    }
}

internal fun normalizeReasoningEffort(raw: String?): String = CodexReasoningEffort.fromWire(raw).wire

// Only an explicit Mac edit may replace a saved phone choice. Welcome and general snapshots can be stale.
internal fun reasoningPreferenceUpdate(msg: JSONObject): String? {
    if (msg.optString("type") != "state.sync" || !msg.optBoolean("reasoningChanged")) return null
    val value = msg.optJSONObject("state")?.optString("reasoningEffort") ?: return null
    return CodexReasoningEffort.entries.firstOrNull { it.wire == value }?.wire
}

data class JarvisChatImage(
    val filename: String,
    val exists: Boolean = true,
)

data class JarvisChatTurn(
    val turnId: String,
    val question: String,
    val answer: String,
    val images: List<JarvisChatImage> = emptyList(),
    val videoLabels: List<String> = emptyList(),
    val tools: List<String> = emptyList(),
    val audioName: String = "",
    val hasVisualContext: Boolean = false,
    val streaming: Boolean = false,
    val activity: String = "",
)

data class JarvisConfig(
    val enabled: Boolean = true,
    val serverUrl: String = "",
    val autoDiscover: Boolean = true,
    val preferIpv6: Boolean = false,
    val token: String = "",
    val reasoningEffort: String = CodexReasoningEffort.DEFAULT.wire,
    val hudEnabled: Boolean = true,
    val handsFreeWake: Boolean = true,
    val disableNativeHeyMeta: Boolean = true,
    val fullDuplexBargeIn: Boolean = false,
    val continuousFollowUp: Boolean = true,
) {
    /** Fixed optimal interaction defaults; fallback Mac address/token and Codex reasoning effort stay user-editable. */
    internal fun enforced(): JarvisConfig = copy(
        enabled = true,
        autoDiscover = true,
        preferIpv6 = preferIpv6 && ipv6Ready,
        reasoningEffort = normalizeReasoningEffort(reasoningEffort),
        hudEnabled = true,
        handsFreeWake = true,
        disableNativeHeyMeta = true,
        fullDuplexBargeIn = false,
        continuousFollowUp = true,
    )

    internal fun requiresReconnect(next: JarvisConfig, autoConnected: Boolean): Boolean =
        enabled != next.enabled || autoDiscover != next.autoDiscover || preferIpv6 != next.preferIpv6 ||
            ((!autoConnected || preferIpv6) && (serverUrl.trim() != next.serverUrl.trim() || token.trim() != next.token.trim()))

    val ipv6Ready: Boolean get() = token.isNotEmpty() && token.all { it in '!'..'~' } && ipv6Endpoint(serverUrl)

    val isTailscaleTarget: Boolean get() = isTailscaleServerUrl(serverUrl)
    val configured: Boolean get() = isValidJarvisServerUrl(serverUrl) && (token.isNotBlank() || isTailscaleTarget)
}

data class JarvisState(
    val connectedUrl: String = "",
    val connectedMacName: String = "",
    val discoveryHint: String = "",
    val autoConnected: Boolean = false,
    val ipv6Connected: Boolean = false,
    val phase: JarvisPhase = JarvisPhase.IDLE,
    val turnId: String = "",
    val recordingAutoEndpoint: Boolean = false,
    val recordingStartedElapsedMs: Long = 0L,
    val recordingStartedWallMs: Long = 0L,
    val rolloverCount: Int = 0,
    val transcript: String = "",
    val lastAnswerSummary: String = "",
    val lastError: String = "",
    val masterThreadName: String = "Jarvis · 眼镜主控",
    val reasoningEffort: String = CodexReasoningEffort.DEFAULT.wire,
    val macLanUrl: String = "",
    val macTailscaleUrl: String = "",
    val macIpv6Url: String = "",
    val customWakePhrase: String = "",
    val customWakeEnabled: Boolean = false,
    val hudActive: Boolean = false,
    val hudShowingDeck: Boolean = false,
    val hudPageIndex: Int = 0,
    val hudPageCount: Int = 0,
) {
    val connected: Boolean get() = connectedUrl.isNotEmpty()

    // Bind the name and address to the same accepted socket. Never reuse a previous Mac's label.
    internal fun withRoute(route: BridgeRoute?, welcome: JSONObject? = null): JarvisState = copy(
        connectedUrl = route?.base.orEmpty(),
        connectedMacName = if (route == null) "" else (welcome?.opt("macName") as? String)
            ?.trim()?.takeIf { name ->
                name.length in 1..63 && name != "null" &&
                    name.none { it.isISOControl() || it.category == CharCategory.FORMAT }
            }.orEmpty(),
        autoConnected = route?.discovered == true,
        ipv6Connected = route?.ipv6 == true,
        macLanUrl = "",
        macTailscaleUrl = "",
        macIpv6Url = "",
    )

    val playbackError: String? get() = lastError.takeIf { it.startsWith("语音播报") || it.startsWith("语音播放") }
    val active: Boolean get() = phase != JarvisPhase.IDLE
    val hasMultiPageHud: Boolean get() = hudShowingDeck && hudPageCount > 1
}

/** Accept only service addresses. Never copy a URL with credentials into connection state. */
internal fun isValidJarvisServerUrl(raw: String): Boolean = runCatching {
    val uri = java.net.URI(normalizeHttpBaseUrl(raw))
    val host = uri.host.orEmpty().removeSurrounding("[", "]")
    (':' !in host || validIpv6Literal(host, uri.scheme.equals("https", ignoreCase = true))) &&
        !uri.host.isNullOrBlank() && uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
        uri.port != 0 && uri.port <= 65535 && !uri.rawPath.orEmpty().contains("://") &&
        !uri.rawPath.orEmpty().startsWith("//")
}.getOrDefault(false)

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

internal fun useLocalPage(action: String, target: String, document: String, pages: Int): Boolean =
    action in setOf("next", "prev", "first", "last", "goto", "refresh") &&
        target.isNotBlank() && target == document && pages > 0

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
 * True when [rawUrl] points at a Tailscale tailnet endpoint (`100.64.0.0/10` CGNAT IPv4, `fd7a:115c:a1e0::/48` IPv6
 * ULA, or `*.ts.net` MagicDNS), where WireGuard peer identity already authenticates the private intranet tunnel.
 */
internal fun isTailscaleServerUrl(rawUrl: String): Boolean {
    val trimmed = rawUrl.trim()
    if (!isValidJarvisServerUrl(trimmed)) return false
    val normalized = runCatching { normalizeHttpBaseUrl(trimmed) }.getOrNull() ?: return false
    val rawHost = runCatching { java.net.URI(normalized).host }.getOrNull()?.trim().orEmpty()
    if (rawHost.isEmpty()) return false
    val host = rawHost.removePrefix("[").removeSuffix("]").trimEnd('.').lowercase(Locale.ROOT)
    if (host.isEmpty()) return false

    if (host.startsWith("fd7a:115c:a1e0:")) return true
    if (host.endsWith(".ts.net") && host.length > ".ts.net".length) return true

    val parts = host.split('.')
    if (parts.size == 4 && parts.all { it.length in 1..3 && it.all(Char::isDigit) }) {
        val o0 = parts[0].toIntOrNull() ?: return false
        val o1 = parts[1].toIntOrNull() ?: return false
        val o2 = parts[2].toIntOrNull() ?: return false
        val o3 = parts[3].toIntOrNull() ?: return false
        if (o0 == 100 && o1 in 64..127 && o2 in 0..255 && o3 in 0..255) {
            return true
        }
    }
    return false
}

internal fun Request.Builder.applyJarvisClientAuth(token: String): Request.Builder {
    header("X-Jarvis-Client", "android")
    val cleanToken = token.trim()
    if (cleanToken.isNotEmpty()) {
        header("Authorization", "Bearer $cleanToken")
    }
    return this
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
    private val lensImage: LensImage,
    private val liveLens: LiveLens,
    private val shutter: Shutter,
    private val media: MediaImport,
    private val live: LiveStream,
    private val glassesConfig: GlassesConfig,
    private val importChoice: ImportChoice,
    private val virtualBand: VirtualBand,
    private val glassesSettings: GlassesSettings,
    private val phoneActions: PhoneActions,
    private val phoneLine: PhoneLine,
    private val phonePosition: PhonePosition,
    private val eventLog: EventLog,
    private val interactionPower: InteractionPower,
    private val internetProbes: Set<@JvmSuppressWildcards InternetProbe>,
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

    private val _state = MutableStateFlow(JarvisState(reasoningEffort = _config.value.reasoningEffort))
    val state: StateFlow<JarvisState> = _state.asStateFlow()

    private val presentation = GlassesPresentation()
    private val voiceOutbox = VoiceOutbox(java.io.File(context.noBackupFilesDir, "voice-outbox"))
    private val historySnapshot = android.util.AtomicFile(java.io.File(context.noBackupFilesDir, "conversation.json"))
    private val historyMutex = kotlinx.coroutines.sync.Mutex()
    private val _history = MutableStateFlow<List<JarvisChatTurn>>(emptyList())
    val history: StateFlow<List<JarvisChatTurn>> = _history.asStateFlow()

    private val _historyRefreshFailed = MutableStateFlow(false)
    val historyRefreshFailed: StateFlow<Boolean> = _historyRefreshFailed.asStateFlow()
    private val _historyLoading = MutableStateFlow(false)
    val historyLoading: StateFlow<Boolean> = _historyLoading.asStateFlow()

    private val _totalMasterTurns = MutableStateFlow(0)
    val totalMasterTurns: StateFlow<Int> = _totalMasterTurns.asStateFlow()

    private val photoBitmapCache = LruCache<String, ImageBitmap>(36)
    @Volatile private var localHudPages: List<String> = emptyList()
    @Volatile private var localHudPageOffsets: List<Int> = listOf(0)

    private val thinkingHud = ThinkingHud()
    private val xiaoAi = XiaoAiTts(context)
    internal val neuAvailable = BuildConfig.HAS_NEUTTS && android.os.Process.is64Bit() &&
        "arm64-v8a" in android.os.Build.SUPPORTED_ABIS
    private val _speechVoice = MutableStateFlow(restoreSpeechVoice())

    private fun restoreSpeechVoice(): SpeechVoice {
        val voice = SpeechVoice.resolved(neuAvailable)
        if (prefs.getString("speech_voice", null) != voice.id) {
            prefs.edit().putString("speech_voice", voice.id).apply()
        }
        return voice
    }

    private fun prepareVoice() {
        if (_speechVoice.value == SpeechVoice.XIAO_AI) xiaoAi.prepare(scope)
        else if (neuAvailable) NeuTts.prepare(context, scope)
    }

    // The phone segments glasses input locally. Only the finished file crosses the tunnel.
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
    @Volatile private var voiceTiming: VoiceTiming? = null

    // Answer text destined for the glasses HUD deck that this phone renders itself.
    @Volatile private var pendingChatPushHud: Boolean = false
    @Volatile private var chatPushHudTurnId: String = ""
    @Volatile private var chatPushHud: Boolean = false
    @Volatile private var streamedAnswerTurnId: String = ""
    @Volatile private var streamedAnswerText: String = ""
    @Volatile private var localHudTurnId: String = ""
    @Volatile private var localHudManualOverride: Boolean = false
    private var nativeDelivery: Job? = null
    private var lastNativeStreamMs = 0L

    // Phone-side streaming neural TTS session driven by jarvisd `tts.clause` text events.
    @Volatile private var phoneSpeech: PhoneSpeechSession? = null

    private class PendingVoiceUpload(val turnId: String, val body: JSONObject, val host: String)

    private enum class VoiceTurnEnd { SUBMIT, NO_SPEECH, CANCEL }

    @Volatile private var loopJob: Job? = null
    @Volatile private var socket: WebSocket? = null
    @Volatile private var connectedRoute: BridgeRoute? = null
    private val legacyVoiceHost = prefs.getString("legacy_voice_host", null)
        ?: voiceHost(prefs.getString("last_tailscale_url", null), _config.value.serverUrl)
            .also { prefs.edit().putString("legacy_voice_host", it).apply() }
    @Volatile private var voiceDestination = prefs.getString("last_voice_host", null) ?: legacyVoiceHost

    private fun hasDestination() = _config.value.configured ||
        (_config.value.autoDiscover && voiceDestination.isNotBlank())
    @Volatile private var networkHints: BridgeSignals? = null
    @Volatile private var micJob: Job? = null
    @Volatile private var closingMicJob: Job? = null
    @Volatile private var autoEndpointFiredTurnId: String = ""
    @Volatile private var activeTurnIsFollowUp: Boolean = false
    @Volatile private var followUpSpeechDetectedHudShown: Boolean = false
    @Volatile private var followUpScheduleJob: Job? = null
    @Volatile private var requestedFollowUp: VoiceFollowUp? = null
    @Volatile private var activeQuestion: LensQuestion? = null
    private val voiceTurnIdsLock = Any()
    private val voiceConversationTurnIds = LinkedHashSet<String>()
    private val openSessionsPrefLock = Any()
    @Volatile private var speakerJob: Job? = null
    @Volatile private var speakerQueue: Channel<ByteArray>? = null
    @Volatile private var lastLivePhoto: LivePhoto? = null
    private val mediaLane = Mutex()
    private val assetTransfer = AssetTransfer(context, media, shutter, { lastLivePhoto }) {
        it === socket && hasGlasses()
    }
    private val programmaticCapturesInFlight = AtomicInteger(0)
    @Volatile private var bgSyncJob: Job? = null
    @Volatile private var activeWakeInteractionId: String = ""
    @Volatile private var activeWakeTurnId: String = ""
    @Volatile private var bargeMonitorJob: Job? = null
    @Volatile private var bargePromotedTurnId: String = ""
    @Volatile private var lastArmedWakeSig: String = ""
    private var watchingDevice = false

    init {
        liveLens.onPaint = { frame -> voiceTiming?.painted(frame, SystemClock.elapsedRealtime()) }
        liveLens.onInterrupt = ::interruptFromLens
        liveLens.onChoice = ::selectFromLens
        liveLens.onPage = { frame, action ->
            val current = _state.value
            val doc = localHudTurnId.ifBlank { current.turnId }
            if (_config.value.hudEnabled && current.hudActive && frame.turn == doc &&
                frame.index == current.hudPageIndex && frame.count == current.hudPageCount
            ) {
                requestHudPage(action)
                true
            } else false
        }
    }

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

    private fun loadConfig(): JarvisConfig {
        val seedUrl = BuildConfig.JARVIS_SEED_URL.trim()
        val seedTok = BuildConfig.JARVIS_SEED_TOKEN.trim()
        val seedUsable = seedUrl.isNotEmpty() && (seedTok.isNotEmpty() || isTailscaleServerUrl(seedUrl))
        val currentSeedSig = if (seedUsable) "$seedUrl#${seedTok.hashCode()}" else ""
        val lastAppliedSeedSig = prefs.getString("last_applied_seed_sig", null).orEmpty()
        if (currentSeedSig.isNotEmpty() && currentSeedSig != lastAppliedSeedSig) {
            val editor = prefs.edit()
                .putString("server_url", seedUrl)
                .putBoolean("prefer_ipv6", false)
                .putString("last_applied_seed_sig", currentSeedSig)
                .remove("last_lan_url")
                .remove("last_tailscale_url")
            if (seedTok.isNotEmpty()) {
                editor.putString("token", seedTok)
            }
            editor.apply()
        }
        val savedUrl = prefs.getString("server_url", null)
        val savedTok = prefs.getString("token", null)
        val savedEffort = prefs.getString("reasoning_effort", null)
        val cfg = JarvisConfig(
            serverUrl = (savedUrl ?: seedUrl).trim(),
            token = (savedTok ?: seedTok).trim(),
            preferIpv6 = prefs.getBoolean("prefer_ipv6", false),
            reasoningEffort = normalizeReasoningEffort(savedEffort),
        ).enforced()
        // Normalize any legacy preferences from earlier builds that allowed toggling these defaults.
        if (
            !prefs.getBoolean("enabled", true) ||
            !prefs.getBoolean("auto_discover", true) ||
            savedEffort != cfg.reasoningEffort ||
            !prefs.getBoolean("hud_enabled", true) ||
            !prefs.getBoolean("hands_free_wake", true) ||
            !prefs.getBoolean("disable_native_hey_meta", true) ||
            prefs.getBoolean("full_duplex_barge_in", false) ||
            !prefs.getBoolean("continuous_follow_up", true)
        ) {
            prefs.edit()
                .putBoolean("enabled", cfg.enabled)
                .putBoolean("auto_discover", cfg.autoDiscover)
                .putString("reasoning_effort", cfg.reasoningEffort)
                .putBoolean("hud_enabled", cfg.hudEnabled)
                .putBoolean("hands_free_wake", cfg.handsFreeWake)
                .putBoolean("disable_native_hey_meta", cfg.disableNativeHeyMeta)
                .putBoolean("full_duplex_barge_in", cfg.fullDuplexBargeIn)
                .putBoolean("continuous_follow_up", cfg.continuousFollowUp)
                .apply()
        }
        return cfg
    }

    private fun routes(cfg: JarvisConfig) = bridgeRoutes(
        cfg, prefs.getString("last_tailscale_url", null), prefs.getString("last_lan_url", null), ::onLocalWifi,
    )

    private fun manualRoutes(cfg: JarvisConfig): List<BridgeRoute> = routes(cfg).map { base ->
        val client = if (base.startsWith("https://", ignoreCase = true)) {
            http.newBuilder().followRedirects(false).followSslRedirects(false).build()
        } else http
        BridgeRoute(base, client, cfg.token)
    }

    private fun httpRoutes(cfg: JarvisConfig): List<BridgeRoute> {
        val live = connectedRoute
        // An automatic session never falls through to another Mac or borrows its token.
        if (live?.discovered == true || live?.ipv6 == true) return listOf(live)
        if (cfg.autoDiscover && live == null) return emptyList()
        val known = manualRoutes(cfg)
        return if (live == null) known else listOf(live) + known.filterNot { it.base == live.base }
    }

    /** Keep the last successful conversation view readable when the Mac or Codex is unavailable. */
    fun refreshHistory(limit: Int = 80) {
        scope.launch(Dispatchers.IO) {
            historyMutex.withLock {
                _historyLoading.value = true
                try {
                    if (_history.value.isEmpty()) {
                        runCatching {
                            val cached = JSONObject(String(historySnapshot.readFully()))
                            if (cached.optString("_localHost", legacyVoiceHost) == voiceDestination) applyHistory(cached)
                        }
                    }
                    val cfg = _config.value
                    val host = voiceDestination
                    var refreshed = false
                    for (route in httpRoutes(cfg)) {
                        val client = route.client.newBuilder().connectTimeout(3, TimeUnit.SECONDS).readTimeout(12, TimeUnit.SECONDS).build()
                        val req = route.request("${route.base}/api/v1/history?limit=$limit").build()
                        val root = runCatching {
                            client.newCall(req).execute().use { resp ->
                                if (resp.isSuccessful) JSONObject(resp.body.string()) else null
                            }
                        }.getOrNull() ?: continue
                        if (!root.optBoolean("ok") || _config.value != cfg || host != voiceDestination) continue
                        applyHistory(root)
                        refreshed = true
                        root.remove("activeTurn")
                        root.put("_localHost", host)
                        runCatching {
                            val out = historySnapshot.startWrite()
                            try {
                                out.write(root.toString().toByteArray())
                                historySnapshot.finishWrite(out)
                            } catch (e: Exception) {
                                historySnapshot.failWrite(out)
                                throw e
                            }
                        }
                        break
                    }
                    if (host == voiceDestination && _config.value == cfg) _historyRefreshFailed.value = !refreshed
                } finally {
                    _historyLoading.value = false
                }
            }
        }
    }

    private fun applyHistory(root: JSONObject) {
        val turnsArr = root.optJSONArray("turns") ?: JSONArray()
        val parsed = ArrayList<JarvisChatTurn>(turnsArr.length() + 1)
        for (i in 0 until turnsArr.length()) {
            val o = turnsArr.optJSONObject(i) ?: continue
            val tid = o.optString("bridgeTurnId").ifBlank { o.optString("turnId") }.ifBlank { "hist-$i" }
            parsed.add(
                JarvisChatTurn(
                    turnId = tid,
                    question = o.optString("question"),
                    answer = o.optString("answer"),
                    audioName = o.optString("audioName"),
                    images = parseChatImages(o.optJSONArray("images")),
                    videoLabels = videoHistoryLabels(o.optJSONArray("videos")),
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
    }

    suspend fun historyRecording(name: String): java.io.File? = withContext(Dispatchers.IO) {
        if (!Regex("utt_[a-zA-Z0-9_-]+[.](wav|m4a)").matches(name)) return@withContext null
        val file = java.io.File(context.filesDir, "recordings/$name")
        if (file.isFile) return@withContext file
        val cfg = _config.value
        for (route in httpRoutes(cfg)) {
            val req = route.request("${route.base}/api/v1/recordings/$name").build()
            val saved = runCatching {
                route.client.newBuilder().readTimeout(20, TimeUnit.SECONDS).build().newCall(req).execute().use { response ->
                    if (!response.isSuccessful) return@use false
                    file.parentFile?.mkdirs()
                    val tmp = java.io.File.createTempFile("voice", ".part", file.parentFile)
                    try {
                        tmp.outputStream().use { response.body.byteStream().copyTo(it) }
                        tmp.length() > 0 && tmp.renameTo(file)
                    } finally {
                        tmp.delete()
                    }
                }
            }.getOrDefault(false)
            if (saved) return@withContext file
        }
        null
    }

    private fun hasGlasses(): Boolean = connection.state.value.let {
        glassesAvailable(it.link == LinkState.READY, it.device?.mount, it.device?.hinge)
    }

    private fun stopPresentation(turnId: String, notify: Boolean = true) {
        if (!presentation.stop(turnId)) return
        consumeVoiceConversationTurn(turnId)
        if (localHudTurnId == turnId) localHudManualOverride = true
        if (phoneSpeech?.turnId == turnId || _state.value.turnId == turnId) {
            stopLocalSpeaker()
            _state.update { cur ->
                if (cur.turnId == turnId && cur.phase in listOf(JarvisPhase.SPEAKING, JarvisPhase.THINKING)) {
                    cur.copy(phase = JarvisPhase.IDLE)
                } else cur
            }
        }
        if (notify) socket?.send(JSONObject().put("type", "presentation.stop").put("turnId", turnId).toString())
    }

    /** End only this glasses exchange. A delayed command must not disturb a later wake. */
    private fun endConversation(ws: WebSocket, msg: JSONObject) {
        val tid = msg.optString("turnId")
        val requestId = msg.optString("requestId")
        val cur = _state.value
        val receipt = JSONObject().put("turnId", tid)
        if (!hasGlasses() || !presentation.canEndConversation(tid, cur.turnId, cur.phase)) {
            sendRpcResult(ws, requestId, receipt.put("ok", false).put("error", "VOICE_TURN_UNAVAILABLE"))
            return
        }
        requestedFollowUp = null
        lensImage.dismiss()
        stopPresentation(tid, notify = false)
        if (_state.value.turnId != tid) {
            sendRpcResult(ws, requestId, receipt.put("ok", false).put("error", "VOICE_TURN_UNAVAILABLE"))
            return
        }
        localHudPages = emptyList()
        localHudPageOffsets = listOf(0)
        localHudTurnId = ""
        if (_config.value.hudEnabled) closeHud()
        _state.update { state ->
            if (state.turnId != tid) state else state.copy(
                phase = JarvisPhase.IDLE, hudActive = false, hudShowingDeck = false,
                hudPageIndex = 0, hudPageCount = 0,
            )
        }
        sendRpcResult(ws, requestId, receipt.put("ok", true))
    }

    // Called with the lens lock held. The tap and voice endpoint compete for the same recording.
    private fun selectFromLens(frame: LensFrame): Boolean {
        val state = _state.value
        val tid = state.turnId
        val question = activeQuestion ?: return false
        if (!frame.matchesVoice(tid, state.phase) || !presentation.allows(tid) || !hasGlasses() ||
            !_config.value.hudEnabled || !_config.value.continuousFollowUp || !activeTurnIsFollowUp ||
            activeTurnEndpointer?.opened != false || activeVoiceCapture == null || frame.options != question.options ||
            autoEndpointFiredTurnId == tid || followUpSpeechDetectedHudShown) return false
        val event = JSONObject().put("type", "question.select").put("turnId", tid).put("index", frame.index)
        stopLocalMic()
        if (socket?.send(event.toString()) != true) {
            consumeVoiceConversationTurn(tid)
            _state.update { it.copy(phase = JarvisPhase.IDLE, lastError = "选项未送达，请重新提问") }
            showTransientHud("选项未送达，请重新提问")
            return true
        }
        _state.update { it.copy(phase = JarvisPhase.THINKING, lastError = "") }
        playEarcon(VoiceEarcon.SUBMIT, tid)
        thinkingHud.begin(tid, localHudTurnId)
        showHudText(THINKING_HUD, LensFrame("think", turn = tid))
        return true
    }

    private fun interruptFromLens(frame: LensFrame): Boolean {
        val state = _state.value
        val tid = state.turnId
        if (!_config.value.hudEnabled || !hasGlasses() || !presentation.allows(tid) ||
            !frame.matchesVoice(tid, state.phase)) return false
        requestedFollowUp = null
        when (state.phase) {
            JarvisPhase.STARTING, JarvisPhase.RECORDING -> {
                // Cancel without encoding or sending a partial utterance, including a pending answer.
                stopPresentation(tid, notify = false)
                finishLocalVoiceTurn(VoiceTurnEnd.CANCEL, tid)
            }
            JarvisPhase.THINKING, JarvisPhase.SPEAKING -> {
                if (localHudTurnId == tid && localHudPages.isNotEmpty()) {
                    requestHudPage("goto", state.hudPageIndex)
                } else {
                    stopPresentation(tid)
                    showTransientHud(if (state.phase == JarvisPhase.THINKING) "○ 已退出等待" else "○ 已停止朗读")
                }
            }
            JarvisPhase.IDLE -> return false
        }
        return true
    }

    private fun beginManualReading() {
        lensImage.dismiss()
        if (lastManualStop == null) lastManualStop = localHudTurnId to phoneSpeech?.playedCharacter()
        cancelScheduledFollowUp()
        if (activeTurnIsFollowUp && activeTurnEndpointer?.opened != true) {
            val tid = _state.value.turnId
            stopLocalMic()
            _state.update { it.copy(phase = JarvisPhase.IDLE) }
            socket?.send(JSONObject().put("type", "mic.cancelled").put("turnId", tid).toString())
        }
        stopPresentation(localHudTurnId)
        if (_state.value.phase == JarvisPhase.SPEAKING || _state.value.phase == JarvisPhase.THINKING) {
            stopPresentation(_state.value.turnId)
        }
    }


    fun requestHudPage(action: String, page: Int? = null): Unit = synchronized(liveLens) {
        ensureStarted()
        val act = action.trim().lowercase()
        if (!hasGlasses() || act !in setOf("next", "prev", "first", "last", "goto", "close")) return
        val pages = localHudPages
        if (act != "close" && pages.isEmpty() && _state.value.hudPageCount <= 0) return
        val firstManualFlip = !localHudManualOverride
        beginManualReading()
        if (act == "close") {
            localHudPages = emptyList()
            localHudTurnId = ""
            closeHud()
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
            val rendered = if (isPreservingFollowUpDeckHud()) {
                formatFollowUpHudPage(pages, nxt)
            } else {
                formatLocalHudPage(pages, nxt)
            }
            showHudText(rendered, deckFrame(pages, nxt, "read"))
            _state.update { it.copy(hudActive = true, hudShowingDeck = pages.size > 1, hudPageIndex = nxt, hudPageCount = pages.size) }
        }
        if (act != "close" && pages.isNotEmpty() && localHudTurnId.isNotBlank()) {
            // A manual flip can stop a streamed answer before turn.summary ever arrives.
            reportLocalDeck(manual = true, includePages = firstManualFlip)
            return
        }
        val msg = JSONObject().put("type", "hud.page").put("action", action)
        if (page != null) msg.put("page", page)
        if (socket?.send(msg.toString()) == true) return
        val cfg = _config.value
        val targets = httpRoutes(cfg)
        scope.launch {
            val bodyStr = msg.toString()
            for (route in targets) {
                val client = route.client.newBuilder().connectTimeout(3, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS).build()
                val req = route.request("${route.base}/api/v1/hud/page")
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
        return withContext(Dispatchers.IO) {
            photoBitmapCache.get(safe)?.let { return@withContext it }
            for (route in httpRoutes(cfg)) {
                val client = route.client.newBuilder().connectTimeout(3, TimeUnit.SECONDS).readTimeout(12, TimeUnit.SECONDS).build()
                val req = route.request("${route.base}/api/v1/photos/$safe")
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
        val next = transform(_config.value).enforced()
        prefs.edit()
            .putBoolean("enabled", next.enabled)
            .putBoolean("auto_discover", next.autoDiscover)
            .putString("server_url", next.serverUrl.trim())
            .putBoolean("prefer_ipv6", next.preferIpv6)
            .putString("token", next.token.trim())
            .putString("reasoning_effort", next.reasoningEffort)
            .putBoolean("hud_enabled", next.hudEnabled)
            .putBoolean("hands_free_wake", next.handsFreeWake)
            .putBoolean("disable_native_hey_meta", next.disableNativeHeyMeta)
            .putBoolean("full_duplex_barge_in", next.fullDuplexBargeIn)
            .putBoolean("continuous_follow_up", next.continuousFollowUp)
            .apply()
        val prevDisableMeta = _config.value.disableNativeHeyMeta
        val prevFollowUp = _config.value.continuousFollowUp
        val prevEffort = _config.value.reasoningEffort
        val reconnectNeeded = _config.value.requiresReconnect(next, connectedRoute?.discovered == true)
        if (reconnectNeeded || next.serverUrl != _config.value.serverUrl || next.token != _config.value.token) {
            prefs.edit().remove("last_lan_url").remove("last_tailscale_url").apply()
        }
        _config.value = next
        if (next.reasoningEffort != prevEffort) {
            _state.update { it.copy(reasoningEffort = next.reasoningEffort) }
        }
        if (!next.fullDuplexBargeIn && bargePromotedTurnId.isEmpty()) stopBargeInMonitor()
        if (!next.continuousFollowUp) cancelScheduledFollowUp()
        if (next.enabled) {
            if (assistantStore.config.value.enabled) assistantStore.update { it.copy(enabled = false) }
            if (next.handsFreeWake) ensureGlassesWakeArmed(force = next.disableNativeHeyMeta != prevDisableMeta)
        }
        if (!next.hudEnabled || reconnectNeeded) lensImage.dismiss()
        if (!next.hudEnabled) closeHud()
        if (reconnectNeeded) {
            pendingVoiceUpload = null
            stopLocalMic()
            stopLocalSpeaker()
            _state.update { it.withRoute(null).copy(phase = JarvisPhase.IDLE, turnId = "") }
            restartConnection()
        } else {
            if (next.reasoningEffort != prevEffort) {
                socket?.send(JSONObject().put("type", "reasoning.set").put("effort", next.reasoningEffort).toString())
            }
            if (next.continuousFollowUp != prevFollowUp) {
                pushDeviceState()
            }
        }
    }

    /** Updates the Codex reasoning effort used for the persistent Jarvis master thread and syncs it to the connected Mac. */
    fun setReasoningEffort(effort: CodexReasoningEffort) {
        updateConfig { it.copy(reasoningEffort = effort.wire) }
    }

    private fun recordWakeSessionOpenState(sessionId: String, open: Boolean) {
        if (sessionId.isBlank()) return
        synchronized(openSessionsPrefLock) {
            val wwPrefs = runCatching { pairPrefs(context, WakeWordModel.PREFS, connection.pair.value) }.getOrNull() ?: return
            val updated = wwPrefs.getStringSet("open_sessions", null).orEmpty().toMutableSet()
            val changed = if (open) updated.add(sessionId) else updated.remove(sessionId)
            if (changed) {
                wwPrefs.edit().putStringSet("open_sessions", updated).apply()
            }
        }
    }

    private fun closeStaleWakeEnrollmentSessions() {
        val serial = connection.pair.value
        val lingering = synchronized(openSessionsPrefLock) {
            val wwPrefs = runCatching { pairPrefs(context, WakeWordModel.PREFS, serial) }.getOrNull() ?: return@synchronized emptySet()
            wwPrefs.getStringSet("open_sessions", null).orEmpty().toSet()
        }
        scope.launch {
            runCatching { assistant.wakeWord.closeLingeringSessions() }
            if (lingering.isEmpty()) return@launch
            val closedIds = HashSet<String>()
            for (sid in lingering) {
                if (runCatching { assistant.wakeWord.end(sid) }.getOrDefault(false)) {
                    closedIds.add(sid)
                }
            }
            if (closedIds.isNotEmpty()) {
                synchronized(openSessionsPrefLock) {
                    val wwPrefs = runCatching { pairPrefs(context, WakeWordModel.PREFS, serial) }.getOrNull() ?: return@synchronized
                    val remaining = wwPrefs.getStringSet("open_sessions", null).orEmpty().toMutableSet()
                    remaining.removeAll(closedIds)
                    wwPrefs.edit().putStringSet("open_sessions", remaining).apply()
                }
            }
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

        // Native and custom phrases share the hardware wake engine. Muse is a separate setting.
        if (glassesSettings.value("assistant_enabled") == "false") {
            glassesSettings.writeQuietly("assistant_enabled", "true")
        }
        if (glassesSettings.value("wakeword_enabled") == "false") {
            glassesSettings.writeQuietly("wakeword_enabled", "true")
        }
        if (hasEnrolledPhrase && glassesSettings.value("custom_wake_word_enabled") == "false") {
            glassesSettings.writeQuietly("custom_wake_word_enabled", "true")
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
            prepareVoice()
            assistant.setBridgeActive(true)
            assistant.wakeWord.onSessionStateChanged = { sid, isOpen ->
                recordWakeSessionOpenState(sid, isOpen)
            }
            assistant.jarvisWakeInterceptor = object : JarvisWakeInterceptor {
                override val active: Boolean
                    get() = _config.value.enabled && _config.value.handsFreeWake && hasDestination()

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
                            s.device?.mount,
                            s.device?.hinge,
                            s.device?.battery?.percent,
                            s.device?.case?.percent,
                            s.info?.model,
                            s.info?.wearablesRelease,
                        )
                    }
                    .distinctUntilChanged()
                    .collect {
                        if (!hasGlasses()) {
                            assetTransfer.disconnected()
                            liveLens.clear()
                            lensImage.dismiss()
                            stopPresentation(_state.value.turnId)
                            stopLocalSpeaker()
                            stopLocalMic()
                            _state.update { it.copy(phase = JarvisPhase.IDLE, hudActive = false, hudShowingDeck = false) }
                        }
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
            scope.launch {
                shutter.recording.collect { if (!it) assetTransfer.recordingEnded() }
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
        }
        if (loopJob?.isActive != true) restartConnection()
    }

    /** A pending photo sync must not start Wi-Fi Direct during voice capture or Display recording. */
    private fun scheduleIdleGallerySync(delayMs: Long = 650L) {
        bgSyncJob?.cancel()
        bgSyncJob = scope.launch {
            delay(delayMs)
            fun busy() = micJob?.isActive == true || connection.state.value.device?.displayRecordingBusy == true
            do {
                while (busy()) {
                    if (connection.state.value.link != LinkState.READY) return@launch
                    delay(800L)
                }
                delay(250L)
            } while (busy())
            if (connection.state.value.link == LinkState.READY &&
                media.fresh.value.isNotEmpty() && !media.importing.value && !live.usingWifi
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
        connectedRoute = null
        _state.update { it.withRoute(null).copy(discoveryHint = "", lastError = "") }
        val cfg = _config.value
        if (!cfg.enabled || (!cfg.autoDiscover && !cfg.configured)) {
            _state.update { it.copy(phase = JarvisPhase.IDLE) }
            return
        }
        loopJob = scope.launch { maintainWebSocket() }
    }

    @Synchronized
    fun retryConnection() {
        if (connectedRoute != null) return
        if (loopJob?.isActive != true) {
            restartConnection()
            return
        }
        if (_config.value.autoDiscover) {
            _state.update { it.copy(discoveryHint = "正在重新查找 Mac…", lastError = "") }
        }
        networkHints?.notifyChange()
    }

    /** Never send a test for the current Mac to a saved fallback. */
    suspend fun probe(connectedUrl: String): Long = withContext(Dispatchers.IO) {
        val route = checkNotNull(connectedRoute?.takeIf { it.base == connectedUrl })
        val req = route.request("${route.base}/api/v1/status").build()
        val t0 = SystemClock.elapsedRealtime()
        val probeClient = route.connectionClient().newBuilder()
            .callTimeout(route.welcomeTimeoutMs, TimeUnit.MILLISECONDS).build()
        try {
            probeClient.newCall(req).execute().use { resp ->
                check(resp.isSuccessful) { "HTTP_${resp.code}" }
            }
        } catch (failure: java.io.IOException) {
            // A failed HTTP probe asks the socket to prove liveness, never tears down a healthy turn.
            if (connectedRoute === route) networkHints?.notifyChange()
            throw failure
        }
        check(connectedRoute === route)
        SystemClock.elapsedRealtime() - t0
    }

    private fun rememberVoiceConversationTurn(turnId: String) {
        val clean = turnId.trim()
        if (clean.isEmpty() || clean.endsWith("-ack")) return
        synchronized(voiceTurnIdsLock) {
            voiceConversationTurnIds.remove(clean)
            voiceConversationTurnIds.add(clean)
            while (voiceConversationTurnIds.size > 24) {
                val oldest = voiceConversationTurnIds.iterator().next()
                voiceConversationTurnIds.remove(oldest)
            }
        }
    }

    private fun consumeVoiceConversationTurn(turnId: String): Boolean {
        val clean = turnId.trim()
        if (clean.isEmpty() || clean.endsWith("-ack")) return false
        synchronized(voiceTurnIdsLock) {
            return voiceConversationTurnIds.remove(clean)
        }
    }

    private fun cancelScheduledFollowUp() {
        followUpScheduleJob?.cancel()
        followUpScheduleJob = null
    }

    private fun canOpenScheduledFollowUp(): Boolean =
        hasGlasses() && _config.value.enabled &&
            _config.value.continuousFollowUp &&
            hasDestination() &&
            _state.value.phase == JarvisPhase.IDLE &&
            phoneSpeech == null &&
            speakerJob?.isActive != true &&
            micJob?.isActive != true &&
            activeWakeInteractionId.isEmpty()

    /**
     * After a voice reply finishes, check that the same turn can still open its follow-up window
     * while keeping the current answer readable on the lens. If nothing is spoken, returns quietly to IDLE.
     */
    private fun scheduleContinuousFollowUp(afterTurn: String) {
        cancelScheduledFollowUp()
        followUpScheduleJob = scope.launch {
            delay(220L)
            if (!canOpenScheduledFollowUp() || !presentation.allows(afterTurn) || _state.value.turnId != afterTurn) return@launch
            val request = requestedFollowUp?.takeIf { it.afterTurn == afterTurn }
            val tid = if (request == null) newLocalTurnId() else request.recordingId(::newLocalTurnId) ?: return@launch
            requestedFollowUp = null
            startLocalFollowUpTurn(tid, extended = request != null, question = request?.question)
        }
    }

    private fun startLocalFollowUpTurn(tid: String, extended: Boolean, question: LensQuestion?) {
        if (!canOpenScheduledFollowUp()) return
        if (socket == null && loopJob?.isActive != true) restartConnection()
        val source = "glasses"
        rememberVoiceConversationTurn(tid)
        startLocalMic(
            turnId = tid,
            requestedSource = source,
            fromHardwareWake = false,
            handsFree = true,
            autoEndpoint = true,
            noSpeechTimeoutSec = followUpTimeout(extended),
            question = question,
            hint = "",
            isFollowUp = true,
        )
        socket?.send(
            JSONObject()
                .put("type", "mic.local_start")
                .put("turnId", tid)
                .put("source", source)
                .put("handsFree", true)
                .put("autoEndpoint", true)
                .put("followUp", true)
                .toString(),
        )
    }

    private fun newLocalTurnId(): String =
        "v" + java.util.UUID.randomUUID().toString().replace("-", "")

    private suspend fun maintainWebSocket() {
        val hints = BridgeSignals(context)
        val owner = kotlinx.coroutines.currentCoroutineContext()[Job]!!
        synchronized(this) {
            if (!owner.isActive) return
            networkHints = hints
        }
        hints.start()
        try {
            reconnectLoop(hints)
        } finally {
            hints.close()
            synchronized(this) { if (networkHints === hints) networkHints = null }
        }
    }

    private enum class Handshake { READY, FAILED, DENIED, TIMEOUT }

    private suspend fun reconnectLoop(linkSignals: BridgeSignals) {
        var backoffMs = 1_000L
        var recovering = false
        var tryTailnet = false
        var candidates = emptyList<BridgeRoute>()
        val owner = kotlinx.coroutines.currentCoroutineContext()[Job]!!
        while (owner.isActive) {
            val cfg = _config.value
            if (!cfg.enabled) return
            if (candidates.isEmpty()) {
                val started = SystemClock.uptimeMillis()
                val discovery = cfg.discoverConnection(http, directFailed = tryTailnet) {
                    linkSignals.untilChange { discoverTailnet(context, http, voiceDestination, recovering) }
                } ?: continue
                tryTailnet = false
                owner.ensureActive()
                if (discovery.lastHostUnreachable && !recovering) {
                    eventLog.add("Bridge: last Mac unreachable, retrying with longer timeout")
                }
                recovering = discovery.lastHostUnreachable
                _state.update { it.copy(discoveryHint = discovery.hint) }
                candidates = discovery.candidates { if (cfg.preferIpv6) emptyList() else manualRoutes(cfg) }
                if (candidates.isEmpty()) {
                    val pause = discoveryPauseMs(
                        backoffMs, SystemClock.uptimeMillis() - started, discovery.lastHostUnreachable,
                    )
                    if (linkSignals.await(pause)) backoffMs = 1_000L
                    else backoffMs = minOf(backoffMs * 2, 6_000L)
                    continue
                }
            }
            val route = candidates.first()
            candidates = candidates.drop(1)
            val base = route.base
            val path = when {
                route.ipv6 -> "IPv6"
                route.discovered -> "tailnet discovery"
                isTailscaleServerUrl(base) -> "tailnet"
                base.startsWith("http://127.0.0.1:") -> "loopback"
                else -> "configured"
            }
            val hello = kotlinx.coroutines.CompletableDeferred<Handshake>()
            val closed = kotlinx.coroutines.CompletableDeferred<Unit>()
            // A VPN can still look connected to Android while the relay has stopped delivering packets.
            val health = BridgeHealth(monitorIdle = route.discovered || route.ipv6)
            val req = route.request(normalizeBridgeWsUrl(base)).build()
            val ws = route.connectionClient().newWebSocket(req, object : WebSocketListener() {
                // Only a welcome from jarvisd authorizes flushing pending voice turns.
                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (!owner.isActive || closed.isCompleted) return
                    val msg = runCatching { JSONObject(text) }.getOrNull() ?: return
                    if (socket !== webSocket) {
                        if (!route.acceptsWelcome(msg)) {
                            finish()
                            return
                        }
                        synchronized(this@JarvisBridge) {
                            if (!owner.isActive || closed.isCompleted || hello.isCompleted) return
                            val advertised = msg.optJSONObject("state")?.optJSONObject("endpoints")?.optString("tailscaleUrl")
                            val host = voiceHost(advertised, if (route.discovered) base else cfg.serverUrl)
                            if (voiceDestination.isNotBlank() && voiceDestination != host) {
                                pendingVoiceUpload = null
                                stopLocalMic()
                                stopLocalSpeaker()
                                localHudPages = emptyList()
                                localHudPageOffsets = listOf(0)
                                localHudTurnId = ""
                                _history.value = emptyList()
                                _historyRefreshFailed.value = false
                                _totalMasterTurns.value = 0
                                photoBitmapCache.evictAll()
                                _state.update { JarvisState() }
                            }
                            voiceDestination = host
                            prefs.edit().putString("last_voice_host", host).apply()
                            connectedRoute = route
                            socket = webSocket
                            hello.complete(Handshake.READY)
                            internetProbes.forEach { it.online(webSocket, msg.optBoolean("lensPortal")) }
                            _state.update { it.withRoute(route, msg).copy(discoveryHint = "", lastError = "") }
                        }
                        eventLog.add("Bridge: ready via $path")
                        pushDeviceState(webSocket, initial = true)
                        flushOutbox(webSocket)
                        refreshHistory()
                    }
                    health.received()
                    if (socket === webSocket) runCatching { handleServerJson(webSocket, msg) }
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    if (owner.isActive && socket === webSocket) {
                        health.received()
                        speakerQueue?.trySend(decodeTtsWireFrame(bytes.toByteArray()))
                    }
                }

                private fun finish(result: Handshake = Handshake.FAILED) {
                    hello.complete(result)
                    if (closed.complete(Unit) && owner.isActive && socket != null) linkSignals.notifyChange()
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, null)
                    finish()
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = finish()

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (socket === webSocket) eventLog.add("Bridge: ${t.javaClass.simpleName}")
                    val denied = response?.code == 401 || response?.code == 403
                    finish(if (denied) Handshake.DENIED else Handshake.FAILED)
                }
            })
            var opened = false
            var interrupted = false
            try {
                suspend fun awaitWelcome() = withTimeoutOrNull(route.welcomeTimeoutMs) { hello.await() } ?: Handshake.TIMEOUT
                // An unfinished fallback must also yield when Tailscale becomes available.
                val result = if (cfg.autoDiscover) linkSignals.untilChange { awaitWelcome() } else awaitWelcome()
                interrupted = result == null
                owner.ensureActive()
                synchronized(this) {
                    opened = socket === ws
                    if (!opened) closed.complete(Unit)
                }
                if (!opened && result != null) {
                    if (route.discovered) recovering = route.base == voiceDestination && result != Handshake.DENIED
                    _state.update {
                        when {
                            !route.discovered && result == Handshake.DENIED -> it.copy(lastError = "Token 校验失败")
                            !route.discovered -> it
                            result == Handshake.DENIED -> it.copy(discoveryHint = "Mac 未能核实手机的 Tailscale 身份")
                            result == Handshake.TIMEOUT -> it.copy(discoveryHint = "Mac 握手超时，正在自动重连")
                            else -> it.copy(discoveryHint = "已找到 Mac，连接未就绪，正在自动重试")
                        }
                    }
                }
                while (opened && !closed.isCompleted && owner.isActive) {
                    val changed = linkSignals.await(health.delayMs())
                    if (closed.isCompleted) break
                    val active = _state.value.active || interactionPower.lease.active()
                    when (health.check(changed, active, ws.queueSize() > 0L)) {
                        BridgeHealth.Action.WAIT -> Unit
                        BridgeHealth.Action.PING -> if (!ws.send("""{"type":"ping"}""")) break
                        BridgeHealth.Action.RECONNECT -> {
                            eventLog.add("Bridge: no replies via $path")
                            break
                        }
                    }
                }
            } finally {
                synchronized(this) {
                    closed.complete(Unit)
                    if (socket === ws) {
                        socket = null
                        connectedRoute = null
                        if (activeQuestion != null) finishLocalVoiceTurn(VoiceTurnEnd.CANCEL)
                        if (_state.value.phase != JarvisPhase.RECORDING) liveLens.clear()
                        lensImage.dismiss()
                        if (_state.value.phase == JarvisPhase.SPEAKING) stopPresentation(_state.value.turnId, notify = false)
                    }
                }
                internetProbes.forEach { it.offline(ws) }
                ws.cancel()
                owner.ensureActive()
                if (opened) {
                    // A phone-owned recording survives a tunnel flap. Never replay the last presentation.
                    speakerQueue?.close()
                    _state.update {
                        val recording = it.phase == JarvisPhase.STARTING || it.phase == JarvisPhase.RECORDING
                        val uploading = it.phase == JarvisPhase.THINKING && pendingVoiceUpload?.turnId == it.turnId
                        val playing = speakerJob?.isActive == true || phoneSpeech != null
                        it.withRoute(null).copy(phase = if (recording || uploading || playing) it.phase else JarvisPhase.IDLE)
                    }
                    retryUnacknowledgedVoiceUpload()
                }
            }
            if (opened) {
                backoffMs = 1_000L
                recovering = false
                candidates = emptyList()
                delay(300L)
            } else if (interrupted) {
                backoffMs = 1_000L
                candidates = emptyList()
            } else if (route.ipv6) {
                tryTailnet = true
            } else if (candidates.isEmpty()) {
                val pause = if (recovering) minOf(backoffMs, 2_000L) else backoffMs
                if (linkSignals.await(pause)) backoffMs = 1_000L
                else backoffMs = minOf(backoffMs * 2, 6_000L)
            }
        }
    }

    private fun pushDeviceState(targetWs: WebSocket? = socket, initial: Boolean = false) {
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
            // Compatibility token for text-only downlink on existing Mac bridges.
            .put("ttsEngine", "phone_edge")
            .put("ttsBackend", _speechVoice.value.backend)
            .put("voiceQuestions", true)
            .put("assetTransfer", true)
            .put("mediaHttp", true)
            .put("conversationEnd", true)
            .put("fullDuplexBargeIn", _config.value.fullDuplexBargeIn)
            .put("audioInput", "codex_direct")
            .put("continuousFollowUp", _config.value.continuousFollowUp)
        // Reapply the phone's offline selection once, never on routine battery or connection updates.
        if (initial) payload.put("reasoningEffort", _config.value.reasoningEffort)
        ws.send(payload.toString())
    }

    private fun markVoiceUploadAcked(turnId: String) {
        if (pendingVoiceUpload?.turnId == turnId) pendingVoiceUpload = null
        scope.launch(Dispatchers.IO) { voiceOutbox.acknowledge(turnId) }
    }

    private fun launchMedia(ws: WebSocket, msg: JSONObject, work: suspend (MediaTransfer) -> Unit) {
        val route = connectedRoute ?: return
        if (socket !== ws) return
        val id = msg.getString("requestId")
        val ticket = msg.optString("mediaTicket")
        if (ticket.isBlank()) {
            sendCameraError(ws, id, "MEDIA_UPGRADE_REQUIRED")
            return
        }
        val host = voiceDestination
        val upload = MediaTransfer(route, id, ticket, mediaLane, voiceBusy = {
            val current = _state.value
            current.phase == JarvisPhase.STARTING || current.phase == JarvisPhase.RECORDING ||
                (current.phase == JarvisPhase.THINKING && pendingVoiceUpload?.turnId == current.turnId)
        }, allowed = { _config.value.enabled && voiceDestination == host && hasGlasses() })
        scope.launch {
            try {
                work(upload)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                sendCameraError(ws, id, "MEDIA_UPLOAD_FAILED")
            }
        }
    }

    private suspend fun sendImages(ws: WebSocket, id: String, payload: JSONObject, upload: MediaTransfer) {
        val handle = payload.optString("captureId")
        if (!payload.optBoolean("ok")) return sendCameraError(ws, id, payload.optString("error"), handle)
        try {
            if (withTimeoutOrNull(150_000L) { upload.images(payload) } == null) {
                eventLog.add("Media: image upload timed out")
                sendCameraError(ws, id, "MEDIA_UPLOAD_TIMEOUT", handle)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            sendCameraError(ws, id, "MEDIA_UPLOAD_FAILED", handle)
        }
    }

    private fun handleServerJson(ws: WebSocket, msg: JSONObject) {
        val type = msg.optString("type")
        if (!hasGlasses() && (type.startsWith("camera.") || type == "glasses.control" || type == "phone.control" || type == "band.control")) {
            val id = msg.optString("requestId")
            if (type.startsWith("camera.")) sendCameraError(ws, id, "GLASSES_OFFLINE")
            else sendRpcResult(ws, id, JSONObject().put("ok", false).put("error", "GLASSES_OFFLINE"))
            return
        }
        when (type) {
            "lens.portal" -> internetProbes.forEach { it.receive(ws, msg) }
            "conversation.end" -> endConversation(ws, msg)
            "history.updated" -> refreshHistory()
            "mic.accepted" -> {
                val id = msg.optString("turnId")
                voiceTiming?.accepted(id, SystemClock.elapsedRealtime())
                markVoiceUploadAcked(id)
            }
            "bridge.welcome", "state.sync" -> {
                val remote = msg.optJSONObject("state") ?: return
                reasoningPreferenceUpdate(msg)?.let { effort ->
                    prefs.edit().putString("reasoning_effort", effort).apply()
                    _config.update { it.copy(reasoningEffort = effort) }
                }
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
                if (!presentation.allows(turnId)) return
                val source = msg.optString("source", "glasses")
                val earcon = msg.optString("earcon")
                val isServerFollowUp = earcon == "followup" || msg.optBoolean("followUp", false)
                val curPhase = _state.value.phase
                if (isServerFollowUp && activeTurnIsFollowUp &&
                    (curPhase == JarvisPhase.STARTING || curPhase == JarvisPhase.RECORDING)
                ) {
                    // Phone already opened a follow-up turn: ignore legacy jarvisd duplicate `mic.start`.
                    return
                }
                if (turnId.isNotBlank()) rememberVoiceConversationTurn(turnId)
                startLocalMic(
                    turnId,
                    source,
                    handsFree = msg.optBoolean("handsFree", true),
                    autoEndpoint = msg.optBoolean("autoEndpoint", true),
                    noSpeechTimeoutSec = msg.optDouble(
                        "noSpeechTimeoutSec",
                        if (isServerFollowUp) FOLLOW_UP_NO_SPEECH_TIMEOUT_SEC else DEFAULT_NO_SPEECH_TIMEOUT_SEC,
                    ),
                    hint = msg.optString("promptHud"),
                    isFollowUp = isServerFollowUp,
                    startEarcon = VoiceEarcon.fromWire(earcon),
                )
            }
            "earcon.play" -> {
                val cue = VoiceEarcon.fromWire(msg.optString("kind", "submit")) ?: return
                playEarcon(cue, msg.optString("turnId").ifBlank { _state.value.turnId })
            }
            "mic.rejected" -> {
                val tid = msg.optString("turnId")
                if (tid.isBlank()) return
                if (msg.optString("error") == "AUDIO_SAVE_FAILED") {
                    markWaitingForNetwork(tid)
                    return
                }
                markVoiceUploadAcked(tid)
                _history.update { list -> list.filterNot { it.turnId == "pending-$tid" } }
                if (_state.value.turnId == tid && _state.value.phase == JarvisPhase.THINKING) {
                    val reason = if (msg.optString("error") == "QUESTION_EXPIRED") {
                        "询问已结束，请重新发起"
                    } else {
                        "录音未送达，请重试"
                    }
                    _state.update { it.copy(phase = JarvisPhase.IDLE, lastError = reason) }
                    showTransientHud("! $reason")
                }
            }
            "mic.stop" -> {
                if (serverTargetsActiveTurn(msg)) finishLocalVoiceTurn(VoiceTurnEnd.SUBMIT)
            }
            "mic.cancel" -> {
                if (serverTargetsActiveTurn(msg)) finishLocalVoiceTurn(VoiceTurnEnd.CANCEL)
            }
            "tts.start" -> synchronized(liveLens) {
                val turnId = msg.optString("turnId")
                if (!hasGlasses() || !presentation.allows(turnId)) {
                    stopPresentation(turnId)
                    return
                }
                lensImage.dismiss()
                if (msg.optString("mode") == "phone") {
                    // The Mac sends text clauses. The selected voice synthesizes them on the phone.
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
                val tid = msg.optString("turnId")
                if (presentation.targetsCurrent(tid, phoneSpeech?.turnId ?: _state.value.turnId)) {
                    stopPresentation(tid, notify = false)
                }
            }
            "hud.show" -> {
                if (!hasGlasses()) return
                val target = msg.optString("turnId")
                val waiting = msg.optString("waitLabel")
                if (waiting.isNotBlank()) {
                    val current = _state.value
                    if (_config.value.hudEnabled && current.phase == JarvisPhase.THINKING && current.turnId == target &&
                        presentation.allows(target) && streamedAnswerTurnId != target && !localHudManualOverride
                    ) showHudText(THINKING_HUD, LensFrame("think", waiting, turn = target))
                    return
                }
                val action = msg.optString("pageAction")
                val cursor = action.isNotEmpty() && action != "show"
                val manual = cursor && action != "refresh" && msg.optBoolean("manual", true)
                if (action == "refresh" && lensImage.active) return
                if (cursor && target.isNotBlank() && localHudTurnId.isNotBlank() && target != localHudTurnId) return
                if (!manual && localHudManualOverride && lastManualStop != null) return
                if (action.isEmpty() && target.isNotEmpty() && !presentation.allows(target)) return
                if (_config.value.hudEnabled) {
                    if (manual) beginManualReading() else if (action != "refresh") lensImage.dismiss()
                    val text = msg.optString("text")
                    val sizeSp = msg.optInt("sizeSp", 28).coerceIn(24, 56).toDouble()
                    val paged = msg.optBoolean("paged", true)
                    if (useLocalPage(action, target, localHudTurnId, localHudPages.size)) {
                        // jarvisd moved the cursor of a deck this phone paginated itself (REST, MCP or a voice page
                        // command): flip the local pages in step instead of repainting it with jarvisd's own line breaks.
                        localHudManualOverride = true
                        showLocalHudPage(
                            localHudTurnId,
                            msg.optInt("pageIndex", 0),
                            speaking = false,
                            report = false,
                        )
                    } else {
                        if (text.isNotBlank()) {
                            val frame = LensFrame(
                                "read", text, msg.optInt("pageIndex", 0), msg.optInt("pageCount", 1),
                                target.ifBlank { _state.value.turnId },
                            )
                            routeHud(text, frame, PrompterLook(sizeSp = sizeSp, paged = paged, followVoice = false))
                        }
                        if (msg.has("pageIndex")) {
                            remotePage = text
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
                lensImage.dismiss()
                if (msg.optBoolean("manual", true)) beginManualReading()
                remotePage = null
                localHudPages = emptyList()
                localHudTurnId = ""
                closeHud()
                localHudManualOverride = true
                _state.update { it.copy(hudActive = false, hudShowingDeck = false, hudPageIndex = 0) }
            }
            "chat.turn_started" -> {
                val tid = msg.optString("turnId")
                val q = msg.optString("transcript").ifBlank { lastVoiceDisplayLabel }
                val imgs = parseChatImages(msg.optJSONArray("images"))
                if (tid.isNotBlank()) {
                    markVoiceUploadAcked(tid)
                    if (!hasGlasses() || !presentation.allows(tid)) return
                    chatPushHudTurnId = tid
                    chatPushHud = msg.optBoolean("pushHud", pendingChatPushHud)
                    pendingChatPushHud = false
                    _history.update { cur ->
                        val withoutPending = cur.filterNot { it.turnId == "pending-$tid" }
                        val idx = withoutPending.indexOfFirst { it.turnId == tid }
                        val prev = withoutPending.getOrNull(idx) ?: JarvisChatTurn(tid, q, "")
                        val entry = prev.copy(
                            question = if (prev.audioName.isNotBlank()) prev.question else q.ifBlank { prev.question },
                            images = imgs.ifEmpty { prev.images },
                            hasVisualContext = prev.hasVisualContext || imgs.isNotEmpty(),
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
                    voiceTiming?.answer(tid, SystemClock.elapsedRealtime())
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
                if (!presentation.allows(tid) || !hasGlasses() || tid != _state.value.turnId) {
                    refreshHistory()
                    return
                }
                if (msg.optBoolean("listenAfter")) {
                    requestedFollowUp = VoiceFollowUp(tid, msg.optString("replyTurnId"), lensQuestion(msg))
                    if (phoneSpeech == null && fullAns.isBlank()) scheduleContinuousFollowUp(tid)
                }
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
                        val withoutPending = cur.filterNot { it.turnId == "pending-$tid" }
                        val idx = withoutPending.indexOfFirst { it.turnId == tid }
                        if (idx >= 0) {
                            val prev = withoutPending[idx]
                            finalAnswer = fullAns.ifBlank { prev.answer }
                            withoutPending.toMutableList().also {
                                it[idx] = prev.copy(
                                    question = if (prev.audioName.isNotBlank()) prev.question else q.ifBlank { prev.question },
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
                    refreshHistory()
                    if (tid == chatPushHudTurnId && chatPushHud) {
                        streamedAnswerTurnId = tid
                        streamedAnswerText = finalAnswer
                        onStreamedAnswerText(tid, finalAnswer, isFinal = true)
                        synchronized(liveLens) {
                            if (tid == localHudTurnId && presentation.allows(tid) && finalAnswer.isNotBlank()) {
                                reportLocalDeck(includePages = true)
                            }
                        }
                    }
                }
                if (fullAns.isBlank()) finishThinkingHud(tid)
            }
            "camera.asset" -> {
                if (msg.optString("action") == "start") scope.launch { assetTransfer.request(ws, msg, null) }
                else launchMedia(ws, msg) { assetTransfer.request(ws, msg, it) }
            }
            "camera.snap" -> {
                val reqId = msg.optString("requestId")
                val highRes = msg.optBoolean("highRes", false)
                val forAiContext = msg.optBoolean("forAiContext", true)
                launchMedia(ws, msg) { handleCameraSnap(ws, reqId, highRes, forAiContext, it) }
            }
            "camera.latest_phone" -> {
                val reqId = msg.optString("requestId")
                launchMedia(ws, msg) { handleCameraFetchHd(ws, reqId, "latest", it) }
            }
            "camera.enable_robusta" -> {
                val reqId = msg.optString("requestId")
                scope.launch { handleEnableRobusta(ws, reqId) }
            }
            "camera.fetch_hd" -> {
                val reqId = msg.optString("requestId")
                val captureId = msg.optString("captureId", "latest")
                launchMedia(ws, msg) { handleCameraFetchHd(ws, reqId, captureId, it) }
            }
            "camera.list" -> {
                val reqId = msg.optString("requestId")
                val limit = msg.optInt("limit", 5)
                scope.launch { handleCameraList(ws, reqId, limit, msg) }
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
                launchMedia(ws, msg) { handleVideoClip(ws, reqId, durationSec, extractFrames, it) }
            }
            "glasses.control" -> {
                val reqId = msg.optString("requestId")
                if (msg.optString("action") == "show_image") {
                    launchMedia(ws, msg) { showLensImage(ws, reqId, msg, it) }
                } else scope.launch { handleGlassesControl(ws, reqId, msg) }
            }
            "band.control" -> {
                val reqId = msg.optString("requestId")
                if (msg.optString("action") in setOf("take_photo", "video_clip")) {
                    launchMedia(ws, msg) { handleBandControl(ws, reqId, msg, it) }
                } else scope.launch { handleBandControl(ws, reqId, msg, null) }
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
        if (remoteTurnId.isNotBlank() && !presentation.allows(remoteTurnId)) return
        val masterName = remote.optJSONObject("masterThread")?.optString("name").orEmpty()
        val remoteEffort = remote.optString("reasoningEffort").takeIf { it.isNotBlank() }
            ?: remote.optJSONObject("masterThread")?.optString("reasoningEffort")?.takeIf { it.isNotBlank() }
        val endpoints = remote.optJSONObject("endpoints")
        val lanUrl = endpoints?.optString("lanUrl").orEmpty()
        val ipv6Url = endpoints?.optString("ipv6Url")?.takeIf(::ipv6Endpoint).orEmpty()
        val tsUrl = endpoints?.optString("tailscaleUrl").takeIf { !it.isNullOrBlank() && it != "null" }.orEmpty()
        if (connectedRoute?.discovered == false && (lanUrl.isNotBlank() || tsUrl.isNotBlank())) {
            prefs.edit().apply {
                if (isValidJarvisServerUrl(lanUrl)) putString("last_lan_url", lanUrl)
                if (isTailscaleServerUrl(tsUrl)) putString("last_tailscale_url", tsUrl)
            }.apply()
        }
        val err = remote.optString("lastError")
        val transcript = remote.optString("transcript")
        val summary = remote.optString("lastAnswerSummary")
        _state.update { cur ->
            // state.sync also carries the Mac's provisional page count. It cannot move a local deck.
            val hudObj = if (acceptRemoteHud(hasGlasses(), localHudManualOverride, localHudPages.size)) {
                remote.optJSONObject("hud")
            } else null
            // The phone owns its voice turns: a lagging snapshot for the same turn must never drag a live local
            // recording, or an utterance already uploading, back to "opening microphone" / "recording".
            val sameTurn = remoteTurnId.isNotEmpty() && remoteTurnId == cur.turnId
            val laggingRemoteTurn = sameTurn &&
                (remotePhase == JarvisPhase.STARTING || remotePhase == JarvisPhase.RECORDING) &&
                (cur.phase == JarvisPhase.RECORDING || cur.phase == JarvisPhase.THINKING)
            // "Idle" for another turn (the one jarvisd just interrupted for this barge-in) must not end a local recording.
            val staleRemoteTurn = !sameTurn &&
                (cur.phase == JarvisPhase.STARTING || cur.phase == JarvisPhase.RECORDING)
            val localPlayback = phoneSpeech != null && remotePhase == JarvisPhase.IDLE
            val phase = when {
                !hasGlasses() -> JarvisPhase.IDLE
                localPlayback -> JarvisPhase.SPEAKING
                laggingRemoteTurn || staleRemoteTurn -> cur.phase
                remotePhase == JarvisPhase.RECORDING && activeVoiceCapture == null -> cur.phase
                else -> remotePhase
            }
            val enteringRecord = phase == JarvisPhase.RECORDING && cur.phase != JarvisPhase.RECORDING
            cur.copy(
                phase = phase,
                turnId = if (staleRemoteTurn || localPlayback) cur.turnId else remoteTurnId.ifBlank { cur.turnId },
                recordingStartedElapsedMs = if (enteringRecord) SystemClock.elapsedRealtime() else if (phase == JarvisPhase.RECORDING) cur.recordingStartedElapsedMs else 0L,
                recordingStartedWallMs = if (enteringRecord) System.currentTimeMillis() else if (phase == JarvisPhase.RECORDING) cur.recordingStartedWallMs else 0L,
                rolloverCount = remote.optInt("rolloverCount", cur.rolloverCount),
                transcript = transcript.ifBlank { cur.transcript },
                lastAnswerSummary = summary.ifBlank { cur.lastAnswerSummary },
                // A successful Mac turn does not clear a local synthesis or playback error.
                lastError = err.ifBlank { cur.playbackError.orEmpty() },
                masterThreadName = masterName.ifBlank { cur.masterThreadName },
                reasoningEffort = remoteEffort?.let(::normalizeReasoningEffort) ?: cur.reasoningEffort,
                macLanUrl = lanUrl.ifBlank { cur.macLanUrl },
                macIpv6Url = ipv6Url.ifBlank { cur.macIpv6Url },
                macTailscaleUrl = tsUrl.ifBlank { cur.macTailscaleUrl },
                hudActive = hudObj?.optBoolean("active", cur.hudActive) ?: cur.hudActive,
                hudShowingDeck = hudObj?.optBoolean("showingDeck", cur.hudShowingDeck) ?: cur.hudShowingDeck,
                hudPageIndex = hudObj?.optInt("pageIndex", cur.hudPageIndex) ?: cur.hudPageIndex,
                hudPageCount = hudObj?.optInt("pageCount", cur.hudPageCount) ?: cur.hudPageCount,
            )
        }
        if (remote.optString("phase") == "idle") finishThinkingHud(remoteTurnId)
    }

    private fun finishThinkingHud(tid: String) {
        val state = _state.value
        val lens = teleprompter.state.value
        val webThinking = liveLens.frames.value.let { it.mode == "think" && it.turn == tid }
        val pages = localHudPages
        val canUpdate = _config.value.hudEnabled && hasGlasses() && presentation.allows(tid) &&
            !localHudManualOverride && !lensImage.active && phoneSpeech == null &&
            (state.phase == JarvisPhase.THINKING || state.phase == JarvisPhase.IDLE) &&
            (webThinking || lens.phase == PrompterPhase.SHOWING || lens.phase == PrompterPhase.STARTING)
        when (thinkingHud.finish(tid, state.turnId, if (webThinking) THINKING_HUD else lens.shown, canUpdate, if (pages.isEmpty()) "" else localHudTurnId)) {
            ThinkingHud.Finish.LEAVE -> return
            ThinkingHud.Finish.RESTORE -> restoreIdlePage(pages)
            ThinkingHud.Finish.CLOSE -> {
                closeHud()
                _state.update { it.copy(hudActive = false, hudShowingDeck = false, hudPageIndex = 0, hudPageCount = 0) }
            }
        }
    }

    /**
     * Open the microphone for one voice turn. The phone owns the whole turn: frames are encoded on-device and
     * endpointed by [PhoneAudioTurnRecorder], so nothing but turn bookkeeping is sent to jarvisd while recording.
     *
     * Red line: the "正在听" prompt is rendered only from `notifyMicLive`, i.e. after the first real non-zero PCM
     * frame, never while the microphone is still being opened.
     */
    @Volatile private var wakeContext: String? = null
    @Volatile private var lastSpeechEnd: Long? = null
    @Volatile private var lastPlayback: Pair<String, Boolean>? = null
    @Volatile private var lastManualStop: Pair<String, Int?>? = null
    @Volatile private var remotePage: String? = null

    private fun openingContext(kind: String): String {
        val state = _state.value
        val device = connection.state.value.device
        val playing = phoneSpeech?.playedCharacter()
        val doc = localHudTurnId
        val manual = lastManualStop?.takeIf { doc.isNotEmpty() && it.first == doc }
        val page = localHudPages.getOrNull(state.hudPageIndex) ?: remotePage
        val completed = lastPlayback?.takeIf { it.first == doc }?.second
        return JSONObject()
            .put("input", kind)
            .put("timeZone", java.util.TimeZone.getDefault().id)
            .put("previousTurn", doc.ifBlank { state.turnId })
            .put("phase", state.phase.name)
            .put("manualReading", lastManualStop != null && localHudManualOverride)
            .put("playedChar", playing ?: manual?.second)
            .put("playbackComplete", if (playing != null) false else completed)
            .put("interruptedBy", when {
                playing != null -> kind
                manual != null -> "manualPage"
                completed == false -> "playbackIncomplete"
                else -> null
            })
            .put("connected", hasGlasses())
            .put("mount", device?.mount)
            .put("hinge", device?.hinge)
            .put("followUpEnabled", _config.value.continuousFollowUp)
            .put("bargeEnabled", _config.value.fullDuplexBargeIn)
            .put("hudEnabled", _config.value.hudEnabled)
            .apply {
                if (state.hudActive && _config.value.hudEnabled && page != null) {
                    put("pageText", page)
                    put("page", state.hudPageIndex + 1)
                    put("pages", state.hudPageCount)
                }
            }.toString()
    }

    private fun voiceMetadata(recorder: PhoneAudioTurnRecorder): JSONObject {
        val data = JSONObject(recorder.openingContext ?: "{}")
        val base = recorder.recordingEpochMs ?: return data
        val start = base + (recorder.firstVoiceMs ?: return data)
        val end = base + (recorder.lastVoiceMs ?: return data)
        data.put("speechStartMs", start).put("speechEndMs", end)
        lastSpeechEnd?.takeIf { it <= start }?.let { data.put("sinceLastSpeechMs", start - it) }
        lastSpeechEnd = end
        return data
    }

    private fun startLocalMic(
        turnId: String,
        requestedSource: String,
        fromHardwareWake: Boolean = false,
        handsFree: Boolean = true,
        autoEndpoint: Boolean = true,
        noSpeechTimeoutSec: Double = DEFAULT_NO_SPEECH_TIMEOUT_SEC,
        question: LensQuestion? = null,
        hint: String = "",
        isFollowUp: Boolean = false,
        startEarcon: VoiceEarcon? = when {
            fromHardwareWake -> VoiceEarcon.READY
            isFollowUp -> VoiceEarcon.FOLLOW_UP
            else -> null
        },
    ) {
        if (!hasGlasses() || requestedSource != "glasses") {
            socket?.send(JSONObject().put("type", "mic.error").put("turnId", turnId).put("error", "GLASSES_OFFLINE").toString())
            return
        }
        val opening = when {
            fromHardwareWake -> wakeContext ?: openingContext("wake")
            turnId.startsWith("qa_") -> openingContext("answer")
            isFollowUp -> openingContext("followUp")
            else -> openingContext("wake")
        }
        wakeContext = null
        cancelScheduledFollowUp()
        stopLocalMic()
        stopLocalSpeaker()
        lensImage.dismiss()
        if (!isFollowUp) {
            localHudManualOverride = false
            lastManualStop = null
        }
        autoEndpointFiredTurnId = ""
        activeTurnIsFollowUp = isFollowUp
        activeQuestion = question
        followUpSpeechDetectedHudShown = false
        activeTurnAutoEndpoint = autoEndpoint
        activeTurnHandsFree = handsFree
        activeTurnBarge = false
        activeTurnPromptHud = hint
        _state.update { it.copy(phase = JarvisPhase.STARTING, turnId = turnId, rolloverCount = 0, transcript = "", lastError = "") }
        val preparingHudJob = if (fromHardwareWake && _config.value.hudEnabled) {
            scope.launch {
                delay(240L)
                synchronized(liveLens) {
                    if (_state.value.phase == JarvisPhase.STARTING && _state.value.turnId == turnId) {
                        showHudText("◌ 正在开启麦克风…", LensFrame("start", turn = turnId))
                    }
                }
            }
        } else null

        fun notifyMicLive(actualSource: String): Unit = synchronized(liveLens) {
            preparingHudJob?.cancel()
            if (!_config.value.enabled || !presentation.allows(turnId) ||
                _state.value.turnId != turnId || _state.value.phase != JarvisPhase.STARTING) return
            // First real non-zero PCM frame: the microphone is provably live, so "正在听" may be shown from here on.
            val capture = PhoneVoiceCapture(context)
            val endpointer = PhoneAudioTurnRecorder(autoEndpoint = autoEndpoint, noSpeechTimeoutSec = noSpeechTimeoutSec)
            endpointer.openingContext = opening
            activeVoiceCapture = capture
            activeTurnEndpointer = endpointer
            val nowMs = SystemClock.elapsedRealtime()
            _state.update {
                it.copy(
                    phase = JarvisPhase.RECORDING,
                    recordingAutoEndpoint = autoEndpoint,
                    recordingStartedElapsedMs = nowMs,
                    recordingStartedWallMs = System.currentTimeMillis(),
                )
            }
            if (activeVoiceCapture !== capture) return
            if (startEarcon != null) playEarcon(startEarcon, turnId)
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
                closingMicJob?.let { prev ->
                    withTimeoutOrNull(1_500L) { prev.join() }
                    if (closingMicJob === prev) closingMicJob = null
                }
                assistant.wakeWord.streamContinuous(
                    onStarted = { notifyMicLive("glasses") },
                    onRollover = { seg ->
                        _state.update { it.copy(rolloverCount = seg) }
                        socket?.send(JSONObject().put("type", "mic.rollover").put("turnId", turnId).put("segment", seg).toString())
                    },
                    onPcm16k = ::onPcm16k,
                )
            } catch (c: CancellationException) {
                preparingHudJob?.cancel()
                throw c
            } catch (e: Exception) {
                preparingHudJob?.cancel()
                val code = (e.message ?: "MIC_ERROR").take(40)
                synchronized(liveLens) {
                    if (_state.value.turnId != turnId || !presentation.allows(turnId)) return@launch
                    _state.update { it.copy(phase = JarvisPhase.IDLE, lastError = code) }
                    socket?.send(JSONObject().put("type", "mic.error").put("turnId", turnId).put("error", code).toString())
                    stopLocalMic()
                    if (!isFollowUp) showTransientHud("! 眼镜收音失败，请重新唤醒")
                }
            }
        }
    }

    /** True when a jarvisd microphone control message addresses the turn this phone is currently recording. */
    private fun serverTargetsActiveTurn(msg: JSONObject): Boolean {
        val turnId = msg.optString("turnId")
        return turnId.isBlank() || turnId == _state.value.turnId
    }

    private fun closeHud() = synchronized(liveLens) {
        nativeDelivery?.cancel()
        liveLens.clear()
        if (!liveLens.active() || teleprompter.state.value.phase != PrompterPhase.IDLE) teleprompter.close()
    }

    private fun deckFrame(pages: List<String>, idx: Int, mode: String) =
        LensFrame(mode, pages[idx], idx, pages.size, localHudTurnId,
            followUpTurn = if (mode == "follow") _state.value.turnId else "")

    private fun showHudText(text: String, frame: LensFrame = LensFrame("notice", text), streaming: Boolean = false) {
        if (!hasGlasses()) return
        if (lensImage.active) {
            liveLens.rememberUnderPicture(frame)
            return
        }
        routeHud(text, frame, PrompterLook(sizeSp = 28.0, paged = true, followVoice = false), streaming)
    }

    private fun routeHud(text: String, frame: LensFrame, look: PrompterLook, streaming: Boolean = false) {
        synchronized(liveLens) {
            nativeDelivery?.cancel()
            val web = liveLens.present(frame)
            val revision = liveLens.frames.value.revision
            val now = SystemClock.elapsedRealtime()
            // Only native START_APP requests need throttling. Always deliver the trailing update.
            val throttle = if (streaming) (lastNativeStreamMs + 350L - now).coerceAtLeast(0L) else 0L
            val wait = maxOf(throttle, liveLens.remainingLease())
            fun deliver() {
                if (streaming) lastNativeStreamMs = SystemClock.elapsedRealtime()
                runCatching { teleprompter.show(text, look) }
            }
            if (!web && wait == 0L) {
                deliver()
                return
            }
            nativeDelivery = scope.launch {
                var remaining = wait
                while (isActive) {
                    delay(remaining)
                    synchronized(liveLens) {
                        if (!isActive || !hasGlasses() || !_config.value.hudEnabled || lensImage.active ||
                            !liveLens.pending(revision)
                        ) return@launch
                        remaining = liveLens.remainingLease()
                        if (remaining == 0L) {
                            deliver()
                            return@launch
                        }
                    }
                }
            }
        }
    }

    private fun listeningHudText(): String {
        val s = _state.value
        val secs = ((SystemClock.elapsedRealtime() - s.recordingStartedElapsedMs) / 1000L).coerceAtLeast(0L)
        val lead = if (activeTurnBarge) "● 已打断 · 正在听 " else "● 正在听 "
        val hint = activeTurnPromptHud.ifBlank {
            if (activeTurnAutoEndpoint) "说完自动发送…" else "说完后再次点击发送…"
        }
        return String.format(Locale.US, "%s%02d:%02d\n%s", lead, secs / 60L, secs % 60L, hint)
    }

    private fun isPreservingFollowUpDeckHud(): Boolean =
        _state.value.phase == JarvisPhase.RECORDING &&
            activeTurnIsFollowUp &&
            !followUpSpeechDetectedHudShown &&
            localHudPages.isNotEmpty()

    private fun showListeningHud(): Unit = synchronized(liveLens) {
        if (!_config.value.hudEnabled || _state.value.phase != JarvisPhase.RECORDING || activeVoiceCapture == null) return
        val pages = localHudPages
        val question = activeQuestion
        if (question != null && activeTurnIsFollowUp && !followUpSpeechDetectedHudShown) {
            val state = _state.value
            if (liveLens.frames.value.let { it.mode == "choice" && it.turn == state.turnId }) return
            val fallback = if (pages.isEmpty()) listeningHudText()
                else formatFollowUpHudPage(pages, state.hudPageIndex.coerceIn(0, pages.lastIndex))
            showHudText(fallback, question.frame(state.turnId))
            return
        }
        if (isPreservingFollowUpDeckHud() && pages.isNotEmpty()) {
            val idx = _state.value.hudPageIndex.coerceIn(0, pages.lastIndex)
            showHudText(formatFollowUpHudPage(pages, idx), deckFrame(pages, idx, "follow"))
        } else {
            val state = _state.value
            val elapsed = (SystemClock.elapsedRealtime() - state.recordingStartedElapsedMs).coerceAtLeast(0L)
            val clock = String.format(Locale.US, "%02d:%02d", elapsed / 60_000, elapsed / 1_000 % 60)
            val frame = if (activeTurnPromptHud.isNotBlank()) {
                LensFrame("ask", activeTurnPromptHud, turn = state.turnId)
            } else {
                LensFrame("listen", clock, turn = state.turnId)
            }
            showHudText(listeningHudText(), frame)
        }
    }

    /** Refresh the on-lens recording clock once per second over Bluetooth; no network traffic is involved. */
    private fun startListeningHudTicker(turnId: String, endpointer: PhoneAudioTurnRecorder) {
        micHudTicker?.cancel()
        micHudTicker = scope.launch {
            while (true) {
                delay(1_000L)
                if (_state.value.phase != JarvisPhase.RECORDING || _state.value.turnId != turnId) break
                if (activeTurnEndpointer !== endpointer) break
                if (activeTurnIsFollowUp && !followUpSpeechDetectedHudShown && endpointer.opened) {
                    followUpSpeechDetectedHudShown = true
                }
                if (!isPreservingFollowUpDeckHud()) {
                    showListeningHud()
                }
                // Safety net for the no-speech timeout if the microphone stream itself stalls.
                val decision = endpointer.decide(SystemClock.elapsedRealtime())
                if (decision != null) {
                    if (turnId.isNotEmpty() && autoEndpointFiredTurnId != turnId) {
                        autoEndpointFiredTurnId = turnId
                        val endKind = if (decision == PhoneAudioTurnRecorder.DECISION_SUBMIT) VoiceTurnEnd.SUBMIT else VoiceTurnEnd.NO_SPEECH
                        finishLocalVoiceTurn(endKind, turnId)
                    }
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
        if (endpointer.recordingEpochMs == null) {
            endpointer.recordingEpochMs = System.currentTimeMillis() - bytes.size / PCM16K_BYTES_PER_MS
        }
        capture.feed(bytes)
        val decision = endpointer.onPcm16(bytes, nowMs)
        if (activeTurnIsFollowUp && !followUpSpeechDetectedHudShown && endpointer.opened) {
            followUpSpeechDetectedHudShown = true
            lensImage.dismiss()
            showListeningHud()
        }
        if (decision != null) {
            val tid = _state.value.turnId
            if (tid.isNotEmpty() && autoEndpointFiredTurnId != tid) {
                autoEndpointFiredTurnId = tid
                val endKind = if (decision == PhoneAudioTurnRecorder.DECISION_SUBMIT) VoiceTurnEnd.SUBMIT else VoiceTurnEnd.NO_SPEECH
                // Dispatch off `micJob`'s stack so `stopLocalMic()` cancels `streamContinuous` from the outside cleanly.
                scope.launch {
                    finishLocalVoiceTurn(endKind, tid)
                }
            }
        }
    }

    /** End the active voice turn: submit the captured utterance, drop it as silence, or cancel it outright. */
    private fun finishLocalVoiceTurn(end: VoiceTurnEnd, expectedTurnId: String = _state.value.turnId): Unit = synchronized(liveLens) {
        val s = _state.value
        val turnId = s.turnId
        if (turnId != expectedTurnId) return
        if (s.phase != JarvisPhase.STARTING && s.phase != JarvisPhase.RECORDING) return
        // Detach the capture and follow-up flag before stopping so the stop path does not discard them.
        val capture = activeVoiceCapture
        val endpointer = activeTurnEndpointer
        val handsFree = activeTurnHandsFree
        val barge = activeTurnBarge
        val wasFollowUp = activeTurnIsFollowUp
        activeVoiceCapture = null
        // streamContinuous closes its own session in order. A global sweep on Back could close the next wake.
        stopLocalMic()
        when (end) {
            VoiceTurnEnd.CANCEL -> {
                capture?.discard()
                consumeVoiceConversationTurn(turnId)
                _state.update { it.copy(phase = JarvisPhase.IDLE) }
                socket?.send(
                    JSONObject().put("type", "mic.cancelled").put("turnId", turnId).put("reason", "cancelled").toString(),
                )
                showTransientHud("○ 已取消")
            }
            VoiceTurnEnd.NO_SPEECH -> cancelVoiceTurnWithoutSpeech(turnId, capture, wasFollowUp = wasFollowUp)
            VoiceTurnEnd.SUBMIT -> {
                val heardSpeech = endpointer?.opened == true || endpointer?.hasAudibleSpeech == true
                if (capture != null && heardSpeech && capture.durationMs >= PhoneVoiceCapture.MIN_SUBMIT_DURATION_MS) {
                    val metadata = voiceMetadata(requireNotNull(endpointer))
                    val voiceEnd = SystemClock.elapsedRealtime() - endpointer.trailingSilenceMs
                    // Commit the transition before releasing the same lock used by the lens Back gesture.
                    if (presentation.allows(turnId) && hasGlasses()) {
                        _state.update { it.copy(phase = JarvisPhase.THINKING, lastError = "") }
                        playEarcon(VoiceEarcon.SUBMIT, turnId)
                        if (_config.value.hudEnabled && !lensImage.active) {
                            thinkingHud.begin(turnId, if (wasFollowUp && localHudPages.isNotEmpty()) localHudTurnId else "")
                            showHudText(THINKING_HUD, LensFrame("think", turn = turnId))
                        }
                    }
                    val host = voiceDestination
                    scope.launch { submitVoiceCapture(turnId, capture, handsFree, barge, wasFollowUp, metadata, voiceEnd, host) }
                } else {
                    cancelVoiceTurnWithoutSpeech(turnId, capture, wasFollowUp = wasFollowUp)
                }
            }
        }
    }

    private fun restoreIdlePage(pages: List<String>) {
        val idx = _state.value.hudPageIndex.coerceIn(0, pages.lastIndex)
        if (_config.value.hudEnabled) {
            showHudText(formatLocalHudPage(pages, idx), deckFrame(pages, idx, "read"))
        }
        _state.update {
            it.copy(
                hudActive = _config.value.hudEnabled && connection.state.value.link == LinkState.READY,
                hudShowingDeck = pages.size > 1,
                hudPageIndex = idx,
                hudPageCount = pages.size,
            )
        }
    }

    private fun cancelVoiceTurnWithoutSpeech(turnId: String, capture: PhoneVoiceCapture?, wasFollowUp: Boolean = false) {
        capture?.discard()
        consumeVoiceConversationTurn(turnId)
        _state.update { it.copy(phase = JarvisPhase.IDLE) }
        socket?.send(
            JSONObject().put("type", "mic.cancelled").put("turnId", turnId).put("reason", "no_speech").toString(),
        )
        val pages = localHudPages
        if (wasFollowUp && pages.isNotEmpty()) {
            // 8-second follow-up window ended quietly: restore the clean idle answer page instead of wiping the lens.
            restoreIdlePage(pages)
        } else {
            showTransientHud("○ 未检测到语音")
        }
        scope.launch { runCatching { assistant.wakeWord.closeLingeringSessions() } }
    }

    /** Draw a short notice on the lens, then blank the display once no new turn has taken it over. */
    private fun showTransientHud(text: String) {
        val turn = _state.value.turnId
        if (_config.value.hudEnabled) showHudText(text)
        _state.update { it.copy(hudActive = false, hudShowingDeck = false, hudPageIndex = 0) }
        scope.launch {
            delay(1_200L)
            if (_state.value.turnId == turn && _state.value.phase == JarvisPhase.IDLE && !_state.value.hudActive) {
                runCatching { closeHud() }
            }
        }
    }

    /**
     * Encode what was recorded and hand it to jarvisd as one compressed utterance. The user bubble and the "思考中"
     * lens prompt appear immediately; the answer streams back as plain text clauses.
     */
    private suspend fun submitVoiceCapture(turnId: String, capture: PhoneVoiceCapture, handsFree: Boolean, barge: Boolean, followUp: Boolean, metadata: JSONObject, voiceEnd: Long, host: String) {
        if (!_config.value.enabled) {
            capture.discard()
            return
        }
        val encoded = withContext(Dispatchers.IO) { capture.finish() }
        if (encoded == null) {
            if (_state.value.turnId == turnId && presentation.allows(turnId)) cancelVoiceTurnWithoutSpeech(turnId, null)
            return
        }
        if (_state.value.turnId != turnId || _state.value.phase != JarvisPhase.THINKING) {
            // An accepted recording may finish encoding after a disconnect or the next wake.
            val saved = JSONObject().put("turnId", turnId).put("format", encoded.format)
                .put("voiceContext", metadata).put("barge", barge).put("followUp", followUp)
                .put("durationMs", encoded.durationMs).put("handsFree", false).put("deferred", true)
                .put("speak", false).put("pushHud", false)
                .put("audioBase64", Base64.getEncoder().encodeToString(encoded.bytes))
            withContext(Dispatchers.IO) { voiceOutbox.enqueueForHost(turnId, saved, host) }
            socket?.let { flushOutbox(it) }
            return
        }
        val label = "语音指令 (${String.format(Locale.US, "%.1f", encoded.durationMs / 1000.0)}s)"
        lastVoiceDisplayLabel = label
        pendingChatPushHud = _config.value.hudEnabled
        _state.update { it.copy(transcript = label) }
        val optimisticId = "pending-$turnId"
        _history.update { list ->
            list + JarvisChatTurn(
                turnId = optimisticId,
                question = label,
                answer = "",
                streaming = true,
                activity = "Jarvis 思考中",
            )
        }
        val body = JSONObject()
            .put("turnId", turnId)
            .put("format", encoded.format)
            .put("voiceContext", metadata)
            .put("durationMs", encoded.durationMs)
            .put("handsFree", handsFree)
            .put("speak", true)
            .put("pushHud", _config.value.hudEnabled)
            .put("audioBase64", Base64.getEncoder().encodeToString(encoded.bytes))
        if (barge) {
            body.put("barge", true)
            if (metadata.has("playedChar")) body.put("playedChar", metadata.getInt("playedChar"))
        }
        if (followUp) body.put("followUp", true)
        if (!sendVoiceUtterance(turnId, body, voiceEnd, host)) {
            _history.update { list -> list.filterNot { it.turnId == optimisticId } }
            if (_state.value.turnId != turnId || _state.value.phase != JarvisPhase.THINKING) return
            _state.update { it.copy(phase = JarvisPhase.IDLE, lastError = "语音发送失败，请检查网络") }
            if (_config.value.hudEnabled) showHudText("! 语音发送失败\n请检查网络后重试")
        }
    }

    private fun flushOutbox(ws: WebSocket) {
        scope.launch(Dispatchers.IO) {
            for (file in voiceOutbox.pending()) {
                if (socket !== ws || !_config.value.enabled) break
                val msg = voiceOutbox.readForHost(file, voiceDestination, legacyVoiceHost) ?: continue
                val id = msg.optString("turnId")
                if (file.nameWithoutExtension != id) continue
                // Re-pairing must not resume an old answer. Preserve the input independently of playback.
                if (!hasGlasses() || !presentation.allows(id) || _state.value.turnId != id) {
                    msg.put("deferred", true).put("speak", false).put("pushHud", false)
                }
                if (!ws.send(msg.put("type", "mic.audio").toString())) break
            }
        }
    }

    /** Upload one finished utterance: over the bridge WebSocket while it is up, otherwise through the HTTP fallback. */
    private suspend fun sendVoiceUtterance(turnId: String, body: JSONObject, voiceEnd: Long, host: String): Boolean {
        val saved = withContext(Dispatchers.IO) {
            runCatching { voiceOutbox.enqueueForHost(turnId, body, host) }.isSuccess
        }
        val ws = socket
        if (host != voiceDestination) return saved
        voiceTiming = VoiceTiming(turnId, SystemClock.elapsedRealtime(), voiceEnd)
        if (ws != null) {
            pendingVoiceUpload = PendingVoiceUpload(turnId, body, host)
            if (ws.send(JSONObject(body.toString()).put("type", "mic.audio").toString())) return true
        }
        if (postVoiceUtteranceOverHttp(body, host)) {
            voiceTiming?.accepted(turnId, SystemClock.elapsedRealtime())
            markVoiceUploadAcked(turnId)
            return true
        }
        if (saved) markWaitingForNetwork(turnId)
        return saved
    }

    private fun markWaitingForNetwork(turnId: String) {
        _history.update { list ->
            list.map { if (it.turnId == "pending-$turnId") it.copy(streaming = false, activity = "") else it }
        }
        _state.update { cur ->
            if (cur.turnId == turnId && cur.phase == JarvisPhase.THINKING) {
                cur.copy(phase = JarvisPhase.IDLE, lastError = "录音已保留，连接后自动补交")
            } else cur
        }
    }

    /** Weak-network fallback: try every known jarvisd base (Tailscale, LAN, USB) with short retries. */
    private suspend fun postVoiceUtteranceOverHttp(body: JSONObject, host: String): Boolean = withContext(Dispatchers.IO) {
        val cfg = _config.value
        if (!cfg.enabled || host != voiceDestination) return@withContext false
        val payload = body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
        repeat(3) { attempt ->
            for (route in httpRoutes(cfg)) {
                if (host != voiceDestination || _config.value != cfg || _state.value.turnId != body.optString("turnId") ||
                    _state.value.phase != JarvisPhase.THINKING
                ) return@withContext false
                val client = route.client.newBuilder().connectTimeout(4, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()
                val req = route.request("${route.base}/api/v1/chat/audio")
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
        val pending = pendingVoiceUpload ?: return
        scope.launch {
            if (postVoiceUtteranceOverHttp(pending.body, pending.host)) {
                markVoiceUploadAcked(pending.turnId)
            } else if (pendingVoiceUpload === pending) {
                markWaitingForNetwork(pending.turnId)
            }
        }
    }

    private fun stopLocalMic() {
        cancelScheduledFollowUp()
        activeQuestion = null
        activeTurnIsFollowUp = false
        followUpSpeechDetectedHudShown = false
        activeWakeInteractionId = ""
        activeWakeTurnId = ""
        bargePromotedTurnId = ""
        bargeMonitorJob?.cancel()
        bargeMonitorJob = null
        micHudTicker?.cancel()
        micHudTicker = null
        val prevMic = micJob
        micJob = null
        if (prevMic != null) {
            if (prevMic.isActive) closingMicJob = prevMic
            prevMic.cancel()
        }
        activeVoiceCapture?.discard()
        activeVoiceCapture = null
        activeTurnEndpointer = null
    }

    private fun handleHardwareWakeDetected(interactionId: String, customWakePhrase: String?) {
        if (!hasGlasses() || !_config.value.enabled || !hasDestination()) return
        cancelScheduledFollowUp()
        networkHints?.notifyChange()
        wakeContext = openingContext("wake")
        lensImage.dismiss()
        if (socket == null && loopJob?.isActive != true) restartConnection()
        stopPresentation(_state.value.turnId)
        stopLocalSpeaker()
        stopLocalMic()
        val tid = newLocalTurnId()
        rememberVoiceConversationTurn(tid)
        activeWakeInteractionId = interactionId
        activeWakeTurnId = tid
        syncLocalWakeState()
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
        // Give the foreground page a Back target even before mic startup completes.
        if (_config.value.hudEnabled && liveLens.active()) liveLens.present(LensFrame("start", turn = tid))
    }

    private fun handleHardwareWakeDismissedReady(interactionId: String, customWakePhrase: String?): Unit = synchronized(liveLens) {
        if (interactionId != activeWakeInteractionId) return
        val tid = activeWakeTurnId.ifBlank { interactionId.replace("-", "").take(8) }
        rememberVoiceConversationTurn(tid)
        activeWakeInteractionId = ""
        activeWakeTurnId = ""
        startLocalMic(tid, "glasses", fromHardwareWake = true)
    }

    /** Display can report different BLE and Classic addresses. Never pick an unrelated headset or the speaker. */
    private fun glassesOutput(am: AudioManager): AudioDeviceInfo? {
        if (!hasGlasses()) return null
        val btAddress = (connection.state.value.target?.link as? GlassesLink.Bluetooth)?.address
        val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return outputs.firstOrNull {
            !btAddress.isNullOrBlank() &&
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP &&
                it.address.equals(btAddress, ignoreCase = true)
        } ?: outputs.singleOrNull {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP &&
                it.productName.toString().let { name ->
                    name.contains("Meta", ignoreCase = true) ||
                        name.contains("Ray-Ban", ignoreCase = true) ||
                        name.startsWith("RB", ignoreCase = true)
                }
        }
    }

    private fun bindGlasses(track: AudioTrack, device: AudioDeviceInfo?): Boolean {
        if (device == null || !hasGlasses() || !track.setPreferredDevice(device)) return false
        track.addOnRoutingChangedListener(android.media.AudioRouting.OnRoutingChangedListener { routing ->
            // A stopped or temporarily paused track has no active route. Only a live loss interrupts speech.
            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) return@OnRoutingChangedListener
            if (routing.routedDevice?.id != device.id || !hasGlasses()) {
                Log.i("JarvisTts", "glasses audio route lost")
                runCatching { track.pause(); track.flush() }
                phoneSpeech?.takeIf { it.owns(track) }?.let { stopPresentation(it.turnId) }
            }
        }, android.os.Handler(android.os.Looper.getMainLooper()))
        return true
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

    private fun playEarcon(cue: VoiceEarcon, turnId: String) {
        val capture = activeVoiceCapture
        val closing = if (cue == VoiceEarcon.SUBMIT) closingMicJob else null
        fun current(): Boolean {
            val state = _state.value
            return _config.value.enabled && hasGlasses() && state.turnId == turnId &&
                presentation.allows(turnId) && activeVoiceCapture === capture &&
                cue.canPlay(state.phase, capture != null)
        }
        if (!current()) return
        scope.launch {
            // The glasses may attenuate media until capture closes. Never hold up encoding or upload.
            if (closing != null) withTimeoutOrNull(300L) { closing.join() }
            if (!current()) return@launch
            val pcm = cue.pcm
            val output = glassesOutput(context.getSystemService(AudioManager::class.java))
            if (output == null) {
                Log.d("JarvisEarcon", "$cue skipped: no glasses media route")
                return@launch
            }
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
                            .setSampleRate(VoiceEarcon.SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build(),
                    )
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .setBufferSizeInBytes(pcm.size * Short.SIZE_BYTES)
                    .build()
            }.getOrNull() ?: return@launch
            try {
                if (!bindGlasses(track, output) || track.write(pcm, 0, pcm.size) != pcm.size || !current()) return@launch
                track.play()
                val played = awaitStreamingTrackDrain(
                    expectedFrames = pcm.size.toLong(),
                    sampleRate = VoiceEarcon.SAMPLE_RATE,
                    stopTrack = { track.stop() },
                    playedFrames = { track.playbackHeadPosition.toLong() },
                    isCancelled = { !current() || track.playState == AudioTrack.PLAYSTATE_PAUSED },
                )
                Log.d("JarvisEarcon", "$cue playedFrames=$played expectedFrames=${pcm.size}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("JarvisEarcon", "$cue failed: ${e.javaClass.simpleName}")
            } finally {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) runCatching { track.pause() }
                track.release()
            }
        }
    }

    private fun startLocalSpeaker(ws: WebSocket, turnId: String) {
        stopLocalSpeaker()
        val ch = Channel<ByteArray>(512)
        speakerQueue = ch
        _state.update { it.copy(phase = JarvisPhase.SPEAKING, turnId = turnId) }
        speakerJob = scope.launch {
            val am = context.getSystemService(AudioManager::class.java)
            val explicitOut = glassesOutput(am)
            val rate = 24_000
            val minBuf = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            // 4.0s hardware buffer (192,000 bytes @ 24kHz PCM16) absorbs bursty 5G / Tailscale DERP arrivals without blocking
            val trackBufBytes = maxOf(192_000, minBuf * 6)
            val isRemoteTunnel = !hasLocalWifiIpv4() || isTailscaleServerUrl(connectedRoute?.base ?: _config.value.serverUrl)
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
            var shouldAutoFollowUp = false
            var drained = false
            var writeFailed = false
            try {
                if (!bindGlasses(track, explicitOut)) return@launch
                configureSpeechStart(track)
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
                        if (written < 0) {
                            writeFailed = true
                            break
                        }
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
                val expected = totalBytes / 2L
                if (expected > 0L && !playing) track.play()
                val played = awaitStreamingTrackDrain(
                    expectedFrames = expected,
                    sampleRate = rate,
                    stopTrack = { track.stop() },
                    playedFrames = { track.playbackHeadPosition.toLong() and 0xFFFFFFFFL },
                )
                drained = expected > 0L && played == expected
                val complete = drained && !writeFailed
                ws.send(speechReceipt(turnId, played, rate, complete))
                shouldAutoFollowUp = complete &&
                    _config.value.enabled &&
                    _config.value.continuousFollowUp &&
                    consumeVoiceConversationTurn(turnId)
            } finally {
                if (bargePromotedTurnId.isEmpty()) stopBargeInMonitor()
                if (!drained) runCatching { track.pause(); track.flush() }
                track.release()
                if (speakerQueue === ch) {
                    speakerQueue = null
                    _state.update { cur -> if (cur.phase == JarvisPhase.SPEAKING && cur.turnId == turnId) cur.copy(phase = JarvisPhase.IDLE) else cur }
                }
            }
            if (shouldAutoFollowUp) {
                scheduleContinuousFollowUp(turnId)
            }
        }
    }

    private fun stopLocalSpeaker(keepPromotedBarge: Boolean = false) {
        cancelScheduledFollowUp()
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

    private fun configureSpeechStart(track: AudioTrack) {
        // We prebuffer before play(). A short answer can end well before the platform buffer fills.
        runCatching { track.setStartThresholdInFrames(1) }
            .onFailure { Log.w("JarvisTts", "could not lower streaming start threshold") }
    }

    private fun speechReceipt(turnId: String, played: Long, rate: Int, complete: Boolean, timing: VoiceTiming? = null): String =
        JSONObject().put("type", "tts.done").put("turnId", turnId).put("timing", timing?.snapshot())
            .put("playedMs", played * 1_000L / rate).put("complete", complete)
            .also { lastPlayback = turnId to complete }.toString()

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
        val syncHud = msg.optBoolean("pushHud", false) && _config.value.hudEnabled
        _state.update { cur ->
            cur.copy(
                phase = JarvisPhase.SPEAKING,
                turnId = turnId,
                lastError = if (cur.playbackError == null) cur.lastError else "",
            )
        }
        val session = PhoneSpeechSession(turnId, syncHud, notifyServerDone = true)
        phoneSpeech = session
        session.start()
        if (syncHud) {
            // Page 1 goes up over Bluetooth as soon as the first clause arrives, ahead of the first audio sample.
            val textSoFar = streamedAnswerText.takeIf { streamedAnswerTurnId == turnId }?.ifBlank { null }
                ?: _history.value.firstOrNull { it.turnId == turnId }?.answer.orEmpty()
            renderLocalHudDocument(turnId, textSoFar, LocalHudMode.SPEAKING, force = true)
        }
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
    private fun renderLocalHudDocument(turnId: String, text: String, mode: LocalHudMode, force: Boolean): Unit = synchronized(liveLens) {
        if (_state.value.turnId != turnId || !hasGlasses() || !presentation.allows(turnId) || !_config.value.hudEnabled || text.isBlank()) return
        val deck = paginateLocalHudWithOffsets(text)
        if (deck.pages.isEmpty()) return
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
                deckFrame(deck.pages, pageIndex, when (mode) {
                    LocalHudMode.STREAMING -> "stream"
                    LocalHudMode.SPEAKING -> "speak"
                    LocalHudMode.IDLE -> "read"
                }),
                streaming = !force && sameTurn,
            )
        }
    }

    /**
     * Advance the phone-rendered lens deck to [pageIndex] in step with playback, over Bluetooth.
     * When the flip was ordered by jarvisd ([report] = false) its cursor already matches, so nothing is sent back.
     */
    private fun showLocalHudPage(turnId: String, pageIndex: Int, speaking: Boolean, report: Boolean = true): Unit = synchronized(liveLens) {
        val pages = localHudPages
        if (!hasGlasses() || pages.isEmpty() || localHudTurnId != turnId || (speaking && !presentation.allows(turnId))) return
        val idx = pageIndex.coerceIn(0, pages.lastIndex)
        if (idx == _state.value.hudPageIndex && report) return
        _state.update { it.copy(hudPageIndex = idx, hudPageCount = pages.size) }
        val rendered = if (!speaking && isPreservingFollowUpDeckHud()) {
            formatFollowUpHudPage(pages, idx)
        } else {
            formatLocalHudPage(pages, idx, speaking = speaking)
        }
        showHudText(rendered, deckFrame(pages, idx, when {
            speaking -> "speak"
            isPreservingFollowUpDeckHud() -> "follow"
            else -> "read"
        }))
        if (report) reportLocalDeck()
    }

    private fun reportLocalDeck(manual: Boolean = false, includePages: Boolean = false) {
        val pages = localHudPages
        if (pages.isEmpty()) return
        val msg = JSONObject()
            .put("type", "hud.local_page")
            .put("turnId", localHudTurnId)
            .put("manual", manual)
            .put("pageIndex", _state.value.hudPageIndex)
            .put("pageCount", pages.size)
        if (includePages) msg.put("pages", JSONArray(pages))
        socket?.send(msg.toString())
    }

    /**
     * One phone-rendered speech turn: jarvisd streams text and the chosen voice prepares the next clause while the current
     * one plays over the glasses' A2DP link. The local lens document flips pages in
     * step with `AudioTrack.playbackHeadPosition`. Zero audio bytes cross the tunnel.
     */
    private inner class PhoneSpeechSession(
        val turnId: String,
        val syncHud: Boolean,
        private val notifyServerDone: Boolean,
    ) {
        private val cancelled = AtomicBoolean(false)
        // Each turn keeps exactly one renderer. Never replay a partially spoken sentence in another voice.
        private val voice = _speechVoice.value
        private val render = voice.renderer(
            xiaoAi = xiaoAi::synthesize,
            neu = { text, emit -> NeuTts.synthesize(context, text, emit) },
        )
        private val cleaner = StreamingSpeechCleaner()
        private val offsets = SpeechOffsets()
        private val timing = voiceTiming?.takeIf { notifyServerDone && it.turnId == turnId }
        private var firstProgress: Job? = null

        lateinit var speaker: PhoneClauseSpeaker
            private set

        @Volatile var streamedText: String = ""

        @Volatile var finalText: String = ""

        @Volatile private var track: AudioTrack? = null

        @Volatile private var writtenBytes = 0L
        @Volatile private var hadSpeakableClause = false
        @Volatile private var lastClauseError: Throwable? = null
        @Volatile private var trackBroken = false
        private var playing = false
        private var playThresholdBytes = PHONE_SPEECH_PREBUFFER_BYTES
        private var lastUnderruns = 0
        private var hudFollower: Job? = null
        private var drainJob: Job? = null
        private var idleWatchdog: Job? = null
        private var bargeMonitor: Job? = null

        @Volatile private var lastActivityMs = SystemClock.elapsedRealtime()

        @Volatile private var endRequested = false

        fun start() {
            speaker = PhoneClauseSpeaker(
                parentScope = scope,
                maxConcurrentSynthesis = 1,
                synthesize = { text, emit ->
                    // The queue has a single producer. Never skip a failed sentence and read on.
                    if (lastClauseError == null && !trackBroken) render(text, emit)
                },
                onPcm = { pcm -> write(pcm) },
                onClauseError = { clause, err ->
                    lastClauseError = err
                    runCatching {
                        Log.w("JarvisTts", "clause#${clause.index} failed: ${err.javaClass.simpleName}")
                    }
                },
                onFinished = { drainJob = scope.launch { drainAndFinish() } },
            )
            // Voice previews have no conversation to interrupt and need no microphone.
            if (notifyServerDone && _config.value.fullDuplexBargeIn) startBargeInMonitor(turnId)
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
         * Queue clauses in arrival order. A code fence can open in one clause and close in a later one.
         */
        fun onClause(index: Int, rawText: String, charStart: Int, charEnd: Int) {
            lastActivityMs = SystemClock.elapsedRealtime()
            timing?.clause(lastActivityMs)
            val (start, end) = offsets.convert(rawText, charStart, charEnd)
            val spoken = cleaner.clean(rawText)
            if (spoken.isNotBlank()) {
                hadSpeakableClause = true
                speaker.onClause(PhoneTtsClause(index, spoken, start, end))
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

        fun routeType(): Int? = track?.routedDevice?.type

        fun playedCharacter(): Int? = track?.let { speaker.charPositionAt(playedFrames(it) * 2L) }

        fun atToolPause(expectedTurn: String): Boolean {
            val output = track ?: return false
            if (turnId != expectedTurn || !syncHud || !notifyServerDone || endRequested || cancelled.get() ||
                lastClauseError != null || trackBroken) return false
            return speaker.playbackCaughtUp(playedFrames(output) * 2L)
        }

        fun owns(candidate: AudioTrack): Boolean = track === candidate

        fun cancel() {
            if (!cancelled.compareAndSet(false, true)) return
            track?.let { Log.i("JarvisTts", "cancel playedFrames=${playedFrames(it)} expectedFrames=${writtenBytes / 2L}") }
            if (::speaker.isInitialized) speaker.cancel()
            firstProgress?.cancel()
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
            // Sample until the first advancing head, even for a single page or a disabled HUD.
            if (timing != null && firstProgress == null) {
                firstProgress = scope.launch {
                    while (isActive && !cancelled.get() && track === t) {
                        val frames = playedFrames(t)
                        if (frames > 0) {
                            timing.played(frames, SystemClock.elapsedRealtime())
                            break
                        }
                        delay(20L)
                    }
                }
            }
            lastUnderruns = runCatching { t.underrunCount }.getOrDefault(lastUnderruns)
        }

        private fun playedFrames(t: AudioTrack): Long =
            runCatching { t.playbackHeadPosition.toLong() and 0xFFFFFFFFL }.getOrDefault(0L)

        private suspend fun write(pcm: ByteArray) {
            if (cancelled.get() || trackBroken) return
            lastActivityMs = SystemClock.elapsedRealtime()
            if (pcm.isNotEmpty()) timing?.pcm(lastActivityMs)
            val t = track ?: runCatching {
                val minBuf = AudioTrack.getMinBufferSize(SPEECH_SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
                openSpeechTrack(maxOf(PHONE_SPEECH_TRACK_BUFFER_BYTES, minBuf * 4)).also { created ->
                    if (!bindGlasses(created, glassesOutput(context.getSystemService(AudioManager::class.java)))) {
                        created.release()
                        error("GLASSES_AUDIO_UNAVAILABLE")
                    }
                    configureSpeechStart(created)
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

        /** Synthesis finishing does not mean the last queued sample has played. */
        private suspend fun drainAndFinish() {
            var shouldAutoFollowUp = false
            try {
                if (cancelled.get()) return
                val t = track
                val expected = writtenBytes / 2L
                val played = if (t != null && !trackBroken && expected > 0L) {
                    if (!playing) startPlayback(t)
                    awaitStreamingTrackDrain(
                        expectedFrames = expected,
                        sampleRate = SPEECH_SAMPLE_RATE,
                        stopTrack = { t.stop() },
                        playedFrames = { playedFrames(t) },
                        isCancelled = { cancelled.get() },
                    )
                } else {
                    t?.let { playedFrames(it) } ?: 0L
                }
                if (cancelled.get()) return
                val drained = expected > 0L && played == expected
                val complete = drained && !trackBroken && lastClauseError == null
                Log.i("JarvisTts", "drain playedFrames=$played expectedFrames=$expected complete=$complete")
                releaseTrack(discard = !drained)
                if (hadSpeakableClause && writtenBytes == 0L) {
                    val errSummary = when {
                        trackBroken -> "语音播放设备初始化失败，请检查蓝牙或媒体音量"
                        else -> "语音播报未完成（${voice.title}）"
                    }
                    runCatching { Log.w("JarvisTts", "turn=$turnId finished with 0 PCM bytes: $errSummary") }
                    _state.update { it.copy(lastError = errSummary) }
                } else if (hadSpeakableClause && !complete) {
                    _state.update { it.copy(lastError = "语音播报未完成，请查看对话记录") }
                }
                if (notifyServerDone) {
                    socket?.send(speechReceipt(turnId, played, SPEECH_SAMPLE_RATE, complete, timing))
                }
                if (syncHud) {
                    renderLocalHudDocument(turnId, finalText.ifBlank { streamedText }, LocalHudMode.IDLE, force = true)
                }
                shouldAutoFollowUp = notifyServerDone &&
                    !cancelled.get() && complete && hasGlasses() && presentation.allows(turnId) &&
                    _config.value.enabled &&
                    _config.value.continuousFollowUp &&
                    consumeVoiceConversationTurn(turnId)
            } finally {
                firstProgress?.cancel()
                hudFollower?.cancel()
                idleWatchdog?.cancel()
                releaseTrack()
                settlePhase()
                if (bargePromotedTurnId.isEmpty() && micJob?.isActive != true) {
                    scope.launch { runCatching { assistant.wakeWord.closeLingeringSessions() } }
                }
            }
            // The barge-in microphone lives exactly as long as the answer it listens over. It is closed only here, on a
            // drain that ran to its end, and only if it is still this turn's: a cancelled drain is how a promoted barge-in
            // stops playback (its monitor is already the microphone of the new turn), and a newer turn owns a newer one.
            if (bargeMonitor != null && bargeMonitorJob === bargeMonitor) stopBargeInMonitor()
            if (shouldAutoFollowUp && !cancelled.get()) {
                scheduleContinuousFollowUp(turnId)
            }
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
                    val charPos = speaker.charPositionAt(playedBytes) ?: continue
                    synchronized(liveLens) {
                        val target = hudPageIndexForCharPos(localHudPageOffsets, charPos)
                        if (!cancelled.get() && !localHudManualOverride && target > _state.value.hudPageIndex) {
                            showLocalHudPage(turnId, target, speaking = true)
                        }
                    }
                }
            }
        }

        @Synchronized
        private fun releaseTrack(discard: Boolean = true) {
            val t = track ?: return
            track = null
            if (discard) {
                runCatching { t.pause() }
                runCatching { t.flush() }
            }
            runCatching { t.release() }
        }
    }

    /** Buffer glasses audio so an interruption can keep the first syllable without reopening the microphone. */
    private fun startBargeInMonitor(speakingTurnId: String) {
        stopBargeInMonitor()
        if (!hasGlasses()) return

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
                val bleedFloor = if (bleedFrames > 0) bleedSum / bleedFrames else 0.006
                // Device echo and speech separation still need calibration on the glasses.
                val triggerRms = maxOf(0.020, bleedFloor * 2.8)
                activeStreak = if (rms >= triggerRms) activeStreak + 1 else (activeStreak - 1).coerceAtLeast(0)
                if (activeStreak >= 5) { // ~200ms sustained speech above the bleed floor
                    promoteLocalBarge(speakingTurnId, preRoll.toList())
                }
            }

            try {
                assistant.wakeWord.streamContinuous(onStarted = {}, onPcm16k = ::onFrame)
            } catch (_: CancellationException) {
            } catch (_: Exception) {
                if (bargePromotedTurnId.isNotEmpty()) {
                    val tid = bargePromotedTurnId
                    stopLocalMic()
                    _state.update { it.copy(phase = JarvisPhase.IDLE, lastError = "眼镜收音中断") }
                    socket?.send(JSONObject().put("type", "mic.error").put("turnId", tid).put("error", "GLASSES_MIC").toString())
                }
            }
        }
    }

    /** Flip the barge-in monitor into the active voice turn: stop playback now, keep the pre-roll, tell jarvisd. */
    private fun promoteLocalBarge(speakingTurnId: String, preRollFrames: List<ByteArray>) {
        if (!hasGlasses() || _state.value.turnId != speakingTurnId || !presentation.stop(speakingTurnId)) return
        Log.i("JarvisTts", "interrupted by glasses microphone")
        consumeVoiceConversationTurn(speakingTurnId)
        cancelScheduledFollowUp()
        val tid = newLocalTurnId()
        rememberVoiceConversationTurn(tid)
        val capture = PhoneVoiceCapture(context)
        val endpointer = PhoneAudioTurnRecorder(autoEndpoint = true)
        endpointer.openingContext = openingContext("barge")
        lensImage.dismiss()
        endpointer.recordingEpochMs = System.currentTimeMillis() - preRollFrames.sumOf { it.size } / PCM16K_BYTES_PER_MS
        stopLocalSpeaker(keepPromotedBarge = true)
        bargePromotedTurnId = tid
        micJob = bargeMonitorJob
        bargeMonitorJob = null
        activeVoiceCapture = capture
        activeTurnEndpointer = endpointer
        autoEndpointFiredTurnId = ""
        activeTurnIsFollowUp = false
        followUpSpeechDetectedHudShown = false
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
                recordingAutoEndpoint = true,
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
                .put("source", "glasses")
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

    // ---------------- Camera Preview & Full-Resolution HD Airship Pull ----------------

    // The optional HEIC follows a separate, explicit request and is never resized.
    private fun visionJpeg(bytes: ByteArray) = decodeUprightJpeg(bytes, maxSide = 1600, quality = 85)

    private suspend fun handleCameraSnap(ws: WebSocket, requestId: String, highRes: Boolean, forAiContext: Boolean, upload: MediaTransfer) {
        if (assetTransfer.busy) return sendCameraError(ws, requestId, "CAMERA_BUSY")
        val payload = captureBackgroundIspPhotoPayload(highRes = highRes, forAiContext = forAiContext)
        // Preserve the handle even when the shutter worked but the original cannot be imported.
        sendImages(ws, requestId, payload, upload)
    }

    /** Try a supported camera route. Use original images for AI, reserve previews for the album. */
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
                        val (jpeg, bounds) = visionJpeg(btBytes)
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
                                .put("jpegBytes", jpeg)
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

            // A still-photo request must not start a video recording. Try a live still only while the mic is idle.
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
                lastLivePhoto = LivePhoto(captureId, snap.bytes, snap.heic, now)

                val (jpeg, bounds) = visionJpeg(snap.bytes)
                    ?: (snap.bytes to imageBounds(snap.bytes))
                return JSONObject()
                    .put("ok", true)
                    .put("captureId", captureId)
                    .put("captureMode", if (snap.heic) "bluetooth_live_heic" else "bluetooth_live_frame")
                    .put("isHd", highRes || !snap.heic)
                    .put("savedToGallery", savedUri != null)
                    .put("width", bounds.first)
                    .put("height", bounds.second)
                    .put("jpegBytes", jpeg)
            }

            val allowWifiHd = (highRes || forAiContext) && micJob?.isActive != true
            return collectNativeGlassesPhotoPayload(
                beforeHandles = beforeHandles,
                highRes = allowWifiHd,
                captureMode = triggerMode,
                forAiContext = forAiContext,
            )
        } finally {
            programmaticCapturesInFlight.decrementAndGet()
        }
    }

    /**
     * For a vision request, wait for the imported still and encode the requested JPEG.
     * An album-only shutter can acknowledge the capture before local import finishes.
     */
    private suspend fun collectNativeGlassesPhotoPayload(
        beforeHandles: Set<String>,
        highRes: Boolean,
        captureMode: String,
        forAiContext: Boolean = false,
    ): JSONObject {
        delay(320)
        media.refresh()
        val created = withTimeoutOrNull(10_000) {
            while (true) {
                val newer = media.captures.value.firstOrNull {
                    it.handle !in beforeHandles && it.isMedia && !it.isVideo
                }
                if (newer != null) return@withTimeoutOrNull newer
                delay(280)
                media.refresh()
            }
            @Suppress("UNREACHABLE_CODE")
            null
        } ?: return JSONObject().put("ok", false).put("error", "CAPTURE_NOT_LISTED")

        if (highRes && !created.isVideo) {
            val kept = when (val imported = media.obtainCapture(context, created, 45_000L)) {
                is CaptureImport.Ready -> imported.kept
                is CaptureImport.Failed -> return JSONObject().put("ok", false)
                    .put("captureId", created.handle).put("error", imported.code)
            }
            val rawBytes = runCatching {
                context.contentResolver.openInputStream(Uri.parse(kept.uri))?.use { stream ->
                    val all = stream.readBytes()
                    if (kept.clipBytes > 0 && kept.clipBytes < all.size) {
                        all.copyOf((all.size - kept.clipBytes).toInt())
                    } else all
                }
            }.getOrNull()
            if (rawBytes != null && rawBytes.isNotEmpty()) {
                val (jpeg, bounds) = visionJpeg(rawBytes)
                    ?: (rawBytes to imageBounds(rawBytes))
                return JSONObject()
                    .put("ok", true)
                    .put("captureId", created.handle)
                    .put("captureMode", "${captureMode}_hd")
                    .put("isHd", true)
                    .put("width", bounds.first)
                    .put("height", bounds.second)
                    .put("jpegBytes", jpeg)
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
            val (jpeg, bounds) = visionJpeg(rawQuick)
                ?: (rawQuick to imageBounds(rawQuick))
            return JSONObject()
                .put("ok", true)
                .put("captureId", created.handle)
                .put("captureMode", captureMode)
                .put("isHd", false)
                .put("width", bounds.first)
                .put("height", bounds.second)
                .put("jpegBytes", jpeg)
        }

        scheduleIdleGallerySync()
        return JSONObject()
            .put("ok", false)
            .put("captureId", created.handle)
            .put("error", if (micJob?.isActive == true) "CAMERA_BUSY_DURING_VOICE" else "HD_IMAGE_UNAVAILABLE")
    }

    /**
     * Asynchronously record a short background video clip (`durationSec` = 2..15s) via `AGENTIC_START_RECORDING`
     * without touching the HUD menu, then extract `extractFrames` timeline keyframes as AI visual context.
     */
    private suspend fun handleVideoClip(ws: WebSocket, requestId: String, durationSec: Int, extractFrames: Int, upload: MediaTransfer) {
        bgSyncJob?.cancel()
        if (connection.state.value.link != LinkState.READY) {
            sendCameraError(ws, requestId, "GLASSES_OFFLINE")
            return
        }
        val cleanSec = durationSec.coerceIn(2, 15)
        val beforeHandles = media.captures.value.map { it.handle }.toSet()
        programmaticCapturesInFlight.incrementAndGet()
        try {
            val started = !shutter.recording.first() && shutter.video(VideoKind.VIDEO)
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
            sendImages(ws, requestId, payload, upload)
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
                val newer = media.captures.value.firstOrNull { it.handle !in beforeHandles && it.isVideo }
                if (newer != null) return@withTimeoutOrNull newer
                delay(300)
                media.refresh()
            }
            @Suppress("UNREACHABLE_CODE")
            null
        } ?: return JSONObject().put("ok", false).put("error", "VIDEO_CAPTURE_NOT_LISTED")

        val framesArr = JSONArray()

        if (micJob?.isActive != true) {
            var kept = media.index.entries.value[created.handle]
            if (kept == null) {
                val oldKeep = media.keepOnGlasses
                media.keepOnGlasses = { true }
                try {
                    media.import(listOf(created))
                    withTimeoutOrNull(35_000) {
                        media.index.entries.first { it.containsKey(created.handle) }
                    }
                } finally {
                    media.keepOnGlasses = oldKeep
                }
                kept = media.index.entries.value[created.handle]
            }
            if (kept != null) {
                val extracted = extractVideoKeyframesJpeg(
                    uri = Uri.parse(kept.uri),
                    frameCount = extractFrames.coerceIn(1, 6),
                    maxSide = 1600,
                    quality = 88,
                )
                extracted.forEachIndexed { idx, (timeMs, bounds, jpeg) ->
                    if (minOf(bounds.first, bounds.second) < 480) return@forEachIndexed
                    framesArr.put(
                        JSONObject()
                            .put("index", idx)
                            .put("timeMs", timeMs)
                            .put("width", bounds.first)
                            .put("height", bounds.second)
                            .put("jpegBytes", jpeg),
                    )
                }
            }
        }

        if (framesArr.length() == 0) {
            scheduleIdleGallerySync()
            return JSONObject().put("ok", false).put("captureId", created.handle).put("error", "HD_VIDEO_UNAVAILABLE")
        }

        val firstFrame = framesArr.optJSONObject(0)
        return JSONObject()
            .put("ok", true)
            .put("captureId", created.handle)
            .put("captureMode", "agentic_video_keyframes")
            .put("frameCount", framesArr.length())
            .put("frames", framesArr)
            .apply {
                if (firstFrame != null) {
                    put("width", firstFrame.optInt("width"))
                    put("height", firstFrame.optInt("height"))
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

    private suspend fun handleCameraFetchHd(ws: WebSocket, requestId: String, captureId: String, upload: MediaTransfer) {
        media.refresh()
        delay(400)
        val newestGlassesPhoto = media.captures.value.filter { it.isMedia && !it.isVideo }.maxByOrNull { it.takenAtMillis ?: 0L }
        val newestKeptPhoto = media.index.entries.value.values.filter { it.type.name != "VIDEO" }.maxByOrNull { it.takenAt }

        val still = lastLivePhoto
        val newestTime = maxOf(newestGlassesPhoto?.takenAtMillis ?: 0L, newestKeptPhoto?.takenAt ?: 0L)
        if (still != null && captureId.isNotBlank() &&
            (captureId == still.handle || (captureId == "latest" && still.takenAt > newestTime))) {
            val (jpeg, bounds) = visionJpeg(still.bytes)
                ?: (still.bytes to imageBounds(still.bytes))
            sendImages(ws, requestId,
                JSONObject()
                    .put("ok", true)
                    .put("captureId", still.handle)
                    .put("captureMode", if (still.heic) "bluetooth_live_heic" else "bluetooth_live_frame")
                    .put("isHd", true)
                    .put("width", bounds.first)
                    .put("height", bounds.second)
                    .put("jpegBytes", jpeg), upload,
            )
            return
        }

        val targetHandle = if (captureId == "latest") {
            if ((newestKeptPhoto?.takenAt ?: 0L) > (newestGlassesPhoto?.takenAtMillis ?: 0L)) {
                newestKeptPhoto?.handle
            } else newestGlassesPhoto?.handle ?: newestKeptPhoto?.handle
        } else {
            captureId
        }
        if (targetHandle == null) {
            sendCameraError(ws, requestId, "NO_PHOTO_FOUND")
            return
        }

        // If not yet imported to phone gallery, import this specific capture over Wi-Fi Direct / Airship while keeping it on glasses.
        if (media.index.entries.value[targetHandle]?.type?.name == "VIDEO" ||
            media.captures.value.any { it.handle == targetHandle && it.isVideo }
        ) {
            sendCameraError(ws, requestId, "NOT_A_PHOTO")
            return
        }
        var kept = media.index.entries.value[targetHandle]
        if (kept == null) {
            if (micJob?.isActive == true) {
                sendCameraError(ws, requestId, "CAMERA_BUSY_DURING_VOICE", targetHandle)
                return
            }
            val capture = media.captures.value.firstOrNull { it.handle == targetHandle }
            if (capture == null) {
                sendCameraError(ws, requestId, "CAPTURE_NOT_ON_GLASSES")
                return
            }
            val oldKeep = media.keepOnGlasses
            media.keepOnGlasses = { true }
            try {
                kept = when (val result = media.obtainCapture(context, capture, 75_000L)) {
                    is CaptureImport.Ready -> result.kept
                    is CaptureImport.Failed -> return sendCameraError(ws, requestId, result.code, targetHandle)
                }
            } finally {
                media.keepOnGlasses = oldKeep
            }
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
            sendCameraError(ws, requestId, "HD_READ_FAILED", targetHandle)
            return
        }
        val (jpeg, bounds) = visionJpeg(rawBytes)
            ?: (rawBytes to imageBounds(rawBytes))
        sendImages(ws, requestId,
            JSONObject()
                .put("ok", true).put("captureId", targetHandle).put("captureMode", "airship_hd")
                .put("isHd", true)
                .put("width", bounds.first).put("height", bounds.second)
                .put("jpegBytes", jpeg), upload,
        )
    }

    private suspend fun handleCameraList(ws: WebSocket, requestId: String, limit: Int, request: JSONObject) {
        media.refresh()
        delay(500)
        val keptMap = media.index.entries.value
        val previewsMap = media.previews.value
        val items = linkedMapOf<String, JSONObject>()
        fun add(handle: String, type: String, time: Long, preview: Boolean, imported: Boolean) {
            items[handle] = JSONObject().put("captureId", handle).put("type", type)
                .put("takenAt", time).put("hasPreview", preview).put("hasHdOnPhone", imported)
        }
        for (c in media.captures.value.filter { it.isMedia }) {
            add(c.handle, c.type.name, c.takenAtMillis ?: 0L, c.preview?.id?.let { it in previewsMap } == true, c.handle in keptMap)
        }
        for (c in keptMap.values) {
            if (c.handle !in items) add(c.handle, c.type.name, c.takenAt, false, true)
        }
        lastLivePhoto?.let { add(it.handle, "PHOTO", it.takenAt, true, true) }
        val entries = filterCaptures(items.values, request)
        val arr = JSONArray(entries.drop(request.optInt("offset", 0).coerceAtLeast(0)).take(limit.coerceIn(1, 20)))
        ws.send(
            JSONObject().put("type", "camera.result").put("requestId", requestId)
                .put("ok", true).put("filtersApplied", true).put("captures", arr).put("total", entries.size).toString(),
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

    private fun sendCameraError(ws: WebSocket, requestId: String, code: String, captureId: String? = null) {
        ws.send(
            JSONObject().put("type", "camera.result").put("requestId", requestId)
                .put("ok", false).put("error", code).put("captureId", captureId).toString(),
        )
    }

    // ---------------- Glasses Native Hardware Controls, Virtual Neural Band & Phone Companion ----------------

    private fun sendRpcResult(ws: WebSocket, requestId: String, payload: JSONObject) {
        ws.send(
            payload.put("type", "rpc.result").put("requestId", requestId).toString(),
        )
    }

    private suspend fun handleBandControl(ws: WebSocket, requestId: String, msg: JSONObject, upload: MediaTransfer?) {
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
                    sendImages(ws, requestId, payload.put("band", stateJson()), checkNotNull(upload))
                }
                "video_clip" -> {
                    val cleanSec = msg.optInt("durationSec", 4).coerceIn(2, 15)
                    val extractFrames = msg.optInt("extractFrames", 4).coerceIn(1, 6)
                    val beforeHandles = media.captures.value.map { it.handle }.toSet()
                    val started = !shutter.recording.first() && shutter.video(VideoKind.VIDEO)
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
                    sendImages(ws, requestId, payload, checkNotNull(upload))
                }
                else -> sendRpcResult(ws, requestId, JSONObject().put("ok", false).put("error", "UNKNOWN_BAND_ACTION: $action"))
            }
        } catch (e: Exception) {
            sendRpcResult(ws, requestId, JSONObject().put("ok", false).put("error", e.message ?: "BAND_ERROR"))
        }
    }

    private suspend fun showLensImage(ws: WebSocket, requestId: String, msg: JSONObject, transfer: MediaTransfer) {
        val isDisplay = isDisplayBuild(connection.state.value.info?.build) ||
            connection.state.value.info?.model.equals("greatwhite", ignoreCase = true)
        val turn = _state.value.turnId
        val web = liveLens.active()
        fun blocked(): String? {
            val state = _state.value
            if (socket !== ws || state.turnId != turn) return "IMAGE_CANCELLED"
            when (connection.state.value.device?.camera) {
                CAMERA_VIDEO_STARTED, "CAPTURE_PREVIEW_STARTED", "CAPTURE_READY_PREVIEW_ON" -> return "CAMERA_BUSY"
            }
            val band = virtualBand.state.value
            return imageBlock(
                isDisplay && hasGlasses() && connection.state.value.device?.mount == "DON" && _config.value.hudEnabled,
                lastManualStop != null && localHudManualOverride, state.phase, web || (band.ready && band.gesturesSubscribed),
                webSpeechGap = web && state.phase == JarvisPhase.SPEAKING && liveLens.active() &&
                    activeVoiceCapture == null && micJob?.isActive != true && bargeMonitorJob?.isActive != true &&
                    presentation.allows(turn) && phoneSpeech?.atToolPause(turn) == true,
            )
        }
        val hint = "Jarvis · 正在打开图片…"
        var webAck: CompletableDeferred<Boolean>? = null
        try {
            lensImage.show(
                decode = {
                    val image = withTimeoutOrNull(15_000L) { transfer.download(msg.getInt("imageBytes")) }
                        ?: throw ImageFailure("IMAGE_DOWNLOAD_TIMEOUT")
                    LensPhoto.decode(image, fullScreen = web)
                },
                guard = ::blocked,
                openPanel = { photo ->
                    fun checkOwner() {
                        blocked()?.let { throw ImageFailure(it) }
                        if (lensImage.current !== photo) throw ImageFailure("IMAGE_CANCELLED")
                    }
                    if (web) {
                        checkOwner()
                        val data = "data:" + photo.type + ";base64," + Base64.getEncoder().encodeToString(photo.bytes)
                        val ack = liveLens.picture(data) ?: throw ImageFailure("DISPLAY_UNAVAILABLE")
                        webAck = ack
                        photo.submitted.complete(Unit)
                        if (!ack.await()) throw ImageFailure("IMAGE_CANCELLED")
                        photo.transferred.complete(Unit)
                        return@show
                    }
                    enterBriefing(
                        prepare = {
                            checkOwner()
                            teleprompter.show(hint, PrompterLook(sizeSp = 28.0, paged = true, followVoice = false))
                            delay(2_000L)
                            checkOwner()
                            val hud = teleprompter.state.value
                            if (hud.shown != hint || hud.refusal != null) throw ImageFailure("DISPLAY_UNAVAILABLE")
                            teleprompter.close()
                            withTimeoutOrNull(1_800L) {
                                teleprompter.state.first { it.phase != PrompterPhase.CLOSING }
                            } ?: throw ImageFailure("DISPLAY_CLOSE_TIMEOUT")
                            delay(300L)
                        },
                        asleep = { web || virtualBand.displayAsleep },
                        send = { gesture ->
                            checkOwner()
                            if (teleprompter.state.value.phase != PrompterPhase.IDLE) throw ImageFailure("IMAGE_CANCELLED")
                            // The public gesture handler would also turn or close the conversation page.
                            if (virtualBand.sendGesture(gesture, readyOnly = true).isFailure) {
                                throw ImageFailure("DISPLAY_CONTROL_UNAVAILABLE")
                            }
                        },
                    )
                },
                asleep = { web || virtualBand.displayAsleep },
                reply = {
                    if (web) it.put("route", "web").put("drawn", webAck?.isCompleted == true && it.optBoolean("ok"))
                    sendRpcResult(ws, requestId, it)
                },
                restore = {
                    if (!web && blocked() == null) {
                        val state = _state.value
                        val pages = localHudPages
                        val text = if (pages.isNotEmpty()) formatLocalHudPage(pages, state.hudPageIndex) else remotePage
                        when {
                            state.hudActive && pages.isNotEmpty() -> restoreIdlePage(pages)
                            state.hudActive && text != null -> showHudText(text)
                            state.phase == JarvisPhase.THINKING -> showHudText(THINKING_HUD, LensFrame("think", turn = _state.value.turnId))
                            teleprompter.state.value.shown == hint -> teleprompter.close()
                        }
                    }
                },
            )
        } finally {
            webAck?.let(liveLens::restorePicture)
        }
    }

    private suspend fun handleGlassesControl(ws: WebSocket, requestId: String, msg: JSONObject) {
        val action = msg.optString("action")
        val audio = context.getSystemService(AudioManager::class.java)
        val isDisplay = isDisplayBuild(connection.state.value.info?.build) ||
            connection.state.value.info?.model.equals("greatwhite", ignoreCase = true)
        try {
            when (action) {
                "runtime_status" -> {
                    val recording = shutter.recording.first() ||
                        connection.state.value.device?.displayRecording == DisplayRecording.STARTED
                    val observed = openingContext("status")
                    val runtime = phoneRuntime(context)
                        .put("speechOutputDeviceType", phoneSpeech?.routeType() ?: JSONObject.NULL)
                        .put("glassesA2dpAvailable", audio?.let { glassesOutput(it) != null } ?: JSONObject.NULL)
                        .put("microphoneActive", activeVoiceCapture != null || bargeMonitorJob?.isActive == true)
                        .put("videoRecording", recording)
                        .put("cameraTransferBusy", assetTransfer.busy)
                        .put("importing", media.importing.value)
                        .put("displaySupported", isDisplay)
                        .put("imageSetup", "briefing")
                        .put("imageActive", lensImage.active)
                        .put("imageDelivery", lensImage.current?.let { photo ->
                            JSONObject().put("cardRequests", photo.cardRequests.get())
                                .put("matchingHashes", photo.matchingHashes.get())
                                .put("transferred", photo.transferred.isCompleted)
                        })
                        .put("interaction", JSONObject(observed))
                    sendRpcResult(ws, requestId, JSONObject().put("ok", true).put("runtime", runtime))
                }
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
                    val chosen = exactReplyTarget(target, messenger.chats().filter { it.canReply }) {
                        it.conversation.key
                    }?.conversation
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
private const val KINSOKU_CLOSERS = "。，、；：？！）》」』】”’.,!?;:)"
private const val HUD_CODE_PLACEHOLDER = "[代码详见电脑]"
private const val SPEECH_SAMPLE_RATE = 24_000

// Phone-rendered speech: 2 s of AudioTrack buffer absorbs synthesizer jitter; the first 120 ms (5,760 B) gates playback
// for a crisp onset, and an underrun re-cushions 360 ms before resuming.
private const val PHONE_SPEECH_TRACK_BUFFER_BYTES = 96_000
private const val PHONE_SPEECH_PREBUFFER_BYTES = 5_760L
private const val PHONE_SPEECH_RECUSHION_BYTES = 17_280L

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
    require(maxCols >= 2)
    val out = ArrayList<HudLineRange>()
    var start = 0
    while (start < line.length) {
        if (line[start] == ' ') {
            start++
            continue
        }
        var cut = start
        var cols = 0
        var space = -1
        while (cut < line.length) {
            val cp = line.codePointAt(cut)
            val width = if (cp < 128) 1 else 2
            if (cols + width > maxCols) break
            if (cp == ' '.code) space = cut
            cols += width
            cut += Character.charCount(cp)
        }
        if (cut < line.length) {
            if (space > start && isHudWordChar(line[cut]) && isHudWordChar(line[cut - 1])) cut = space
            // Move the preceding character with a closing mark instead of overflowing the lens.
            var next = cut
            while (next < line.length && line[next] == ' ') next++
            if (next < line.length && line[next] in KINSOKU_CLOSERS) {
                var back = cut
                do {
                    back = line.offsetByCodePoints(back, -1)
                } while (back > start && (line[back] in KINSOKU_CLOSERS || line[back] == ' '))
                if (back > start) cut = back
            }
        }
        var end = cut
        while (end > start && line[end - 1] == ' ') end--
        out.add(HudLineRange(start, end))
        start = cut
    }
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

/**
 * Non-destructive lens HUD formatter for the 8-second continuous follow-up listening window:
 * keeps the just-spoken answer readable on the waveguide (<= 7 lines, <= 30 visual columns per line) with a compact
 * live follow-up header, and leaves [pages] untouched so returning to idle restores all 7 lines cleanly.
 */
internal fun formatFollowUpHudPage(pages: List<String>, pageIndex: Int): String {
    if (pages.isEmpty()) return ""
    val idx = pageIndex.coerceIn(0, pages.lastIndex)
    val body = pages[idx]
    if (body.count { it == '\n' } >= 6) return body
    val header = if (pages.size > 1) "● 续听中 ${idx + 1}/${pages.size} · 直接追问" else "● 续听中 · 可直接追问"
    return "$header\n$body"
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

/**
 * Observe the playing track before stop resets its head. Budget for the queued audio plus Bluetooth
 * startup jitter. A frozen head returns the last observed frame, never the amount submitted.
 * The cancellation path owns immediate pause/flush/release.
 */
internal suspend fun awaitStreamingTrackDrain(
    expectedFrames: Long,
    sampleRate: Int = 24_000,
    stopTrack: () -> Unit,
    playedFrames: () -> Long,
    nowMs: () -> Long = { SystemClock.elapsedRealtime() },
    isCancelled: () -> Boolean = { false },
    waitMs: suspend (Long) -> Unit = { delay(it) },
): Long {
    if (expectedFrames <= 0L || isCancelled()) return 0L
    var played = playedFrames().coerceIn(0L, expectedFrames)
    val queuedMs = (expectedFrames - played) * 1_000L / sampleRate
    val deadline = nowMs() + queuedMs + 1_500L
    while (played < expectedFrames && nowMs() < deadline) {
        if (isCancelled()) return played
        waitMs(20L)
        if (isCancelled()) return played
        played = playedFrames().coerceIn(played, expectedFrames)
    }
    // The A2DP sink can still have the last packet in flight after the phone reaches the end.
    if (played == expectedFrames && !isCancelled()) waitMs(180L)
    if (!isCancelled()) runCatching { stopTrack() }
    return played
}
