package com.parallelarc.jarvis.band

import androidx.annotation.StringRes
import com.parallelarc.jarvis.appString
import com.parallelarc.jarvis.R
import android.content.Context
import android.util.Base64
import android.util.Log
import com.parallelarc.jarvis.core.assistant.Assistant
import com.parallelarc.jarvis.core.connection.CAMERA_PHOTO_STARTED
import com.parallelarc.jarvis.core.connection.CAMERA_PREVIEW_PHOTO_STARTED
import com.parallelarc.jarvis.core.connection.GlassesConnection
import com.parallelarc.jarvis.core.connection.GlassesLink
import com.parallelarc.jarvis.core.connection.PrompterLook
import com.parallelarc.jarvis.core.connection.Teleprompter
import com.parallelarc.jarvis.core.connection.isDisplayBuild
import com.parallelarc.jarvis.core.connection.productId
import com.parallelarc.jarvis.core.identity.ConstellationManifest
import com.parallelarc.jarvis.core.identity.ConstellationTrustExchange
import com.parallelarc.jarvis.core.identity.IdentityStore
import com.parallelarc.jarvis.core.identity.KeystoreSealer
import com.parallelarc.jarvis.core.identity.keyHint
import com.parallelarc.jarvis.core.identity.keyHintMatches
import com.parallelarc.jarvis.core.protocol.Band
import com.parallelarc.jarvis.core.protocol.BtPeer
import com.parallelarc.jarvis.core.protocol.CamControl
import com.parallelarc.jarvis.core.protocol.Ecdh
import com.parallelarc.jarvis.core.protocol.FrameType
import com.parallelarc.jarvis.core.protocol.Framing
import com.parallelarc.jarvis.core.protocol.HandshakeBinding
import com.parallelarc.jarvis.core.protocol.IdentityMsgType
import com.parallelarc.jarvis.core.protocol.IdentityStatus
import com.parallelarc.jarvis.core.protocol.RESIGN_PROVISIONING_CAPABILITIES
import com.parallelarc.jarvis.core.protocol.ServiceId
import com.parallelarc.jarvis.core.protocol.StreamCommand
import com.parallelarc.jarvis.core.protocol.Wire
import com.parallelarc.jarvis.core.session.DataXConnection
import com.parallelarc.jarvis.core.session.DataXMessage
import com.parallelarc.jarvis.core.session.GlassesSession
import com.parallelarc.jarvis.core.session.LinkState
import com.parallelarc.jarvis.core.session.LinkStateChanged
import com.parallelarc.jarvis.core.session.ProtocolError
import com.parallelarc.jarvis.core.session.Responder
import com.parallelarc.jarvis.core.session.SecureLink
import com.parallelarc.jarvis.core.session.SessionCommand
import com.parallelarc.jarvis.core.session.TrustExchange
import com.parallelarc.jarvis.core.session.TrustResult
import com.parallelarc.jarvis.core.settings.GlassesSettings
import com.parallelarc.jarvis.core.settings.asBool
import com.parallelarc.jarvis.core.transport.Transport
import com.parallelarc.jarvis.core.transport.TransportClosedException
import com.parallelarc.jarvis.dat.ManifestSync
import com.parallelarc.jarvis.dat.Manifests
import com.parallelarc.jarvis.dat.ToolkitPair
import com.parallelarc.jarvis.dat.ToolkitStore
import com.parallelarc.jarvis.log.EventLog
import dagger.hilt.android.qualifiers.ApplicationContext
import java.math.BigInteger
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import android.os.SystemClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** Gestures the Virtual Neural Band can inject into Meta Ray-Ban Display over `svc52822`. */
enum class VirtualGesture(
    val wireName: String,
    val labelZh: String, // Existing bridge response label. The phone displays labelId.
    @StringRes val labelId: Int,
    val finger: Int,
    val action: Int,
    val derived: Int,
    val holdMs: Long = 0L,
    val kind: Kind = Kind.SWIPE,
) {
    WAKE("wake", "唤醒/休眠屏幕", R.string.band_g_wake, finger = 3, action = 4, derived = 2, kind = Kind.DOUBLE_PINCH),
    APPS("apps", "打开应用抽屉", R.string.band_g_apps, finger = 3, action = 1, derived = 3, holdMs = 140L, kind = Kind.HOLD_PINCH),
    SELECT("select", "确认 (单击)", R.string.band_g_select, finger = 2, action = 3, derived = 1, kind = Kind.SINGLE_PINCH),
    BACK("back", "返回", R.string.band_g_back, finger = 3, action = 3, derived = 1, kind = Kind.SINGLE_PINCH),
    SCROLL_UP("scroll_up", "上滑", R.string.band_g_up, finger = 1, action = 6, derived = 5, kind = Kind.SWIPE),
    SCROLL_DOWN("scroll_down", "下滑", R.string.band_g_down, finger = 1, action = 7, derived = 6, kind = Kind.SWIPE),
    SCROLL_LEFT("scroll_left", "左滑", R.string.band_g_left, finger = 1, action = 8, derived = 7, kind = Kind.SWIPE),
    SCROLL_RIGHT("scroll_right", "右滑", R.string.band_g_right, finger = 1, action = 9, derived = 8, kind = Kind.SWIPE),
    ASSISTANT("assistant", "唤醒机内助手", R.string.band_g_assistant, finger = 1, action = 4, derived = 2, kind = Kind.DOUBLE_PINCH),
    ;

    enum class Kind { SWIPE, SINGLE_PINCH, DOUBLE_PINCH, HOLD_PINCH }

    companion object {
        fun of(raw: String): VirtualGesture? {
            val clean = raw.trim().lowercase().replace('-', '_')
            return entries.firstOrNull { it.wireName == clean } ?: when (clean) {
                "up", "swipe_up" -> SCROLL_UP
                "down", "swipe_down" -> SCROLL_DOWN
                "left", "swipe_left" -> SCROLL_LEFT
                "right", "swipe_right" -> SCROLL_RIGHT
                "tap", "click", "enter", "ok", "confirm" -> SELECT
                "menu", "drawer", "home" -> APPS
                "sleep", "toggle_screen" -> WAKE
                else -> null
            }
        }
    }
}

data class BandNotice(
    @StringRes val message: Int,
    val gesture: VirtualGesture? = null,
    val times: Int = 1,
    val detail: String? = null,
) {
    fun text(): String = when {
        gesture != null -> appString(message, appString(gesture.labelId)) + if (times > 1) " ×$times" else ""
        detail != null -> appString(message, detail)
        else -> appString(message)
    }
}

data class VirtualBandState(
    val enabled: Boolean = false,
    val manifestInstalled: Boolean = false,
    val linkState: LinkState = LinkState.DISCONNECTED,
    val gesturesSubscribed: Boolean = false,
    val sentCount: Int = 0,
    val ackCount: Int = 0,
    val lastGesture: String = "",
    val notice: BandNotice? = null,
) {
    val lastNote: String get() = notice?.text().orEmpty()
    val ready: Boolean get() = linkState == LinkState.READY
}

/**
 * Software Virtual Neural Band (`BAND_PRODUCT = 1537`) running in-memory over AirShield sub-stream 1.
 *
 * Key stability guarantees:
 * - Coordinates with [DeviceLease] (`svc150`) so Display receives `NotifyLease.OK` before sub-stream 1 opens.
 * - Never enters an infinite `GlassesSession.supervise()` retry loop on a closed sub-stream (which previously caused
 *   `"sub-stream closed"` flicker and disturbed the outer RFCOMM Bluetooth connection).
 * - Uses [SmartBandTrustExchange] to answer whichever trust service (`svc36` device trust or `svc79` constellation trust)
 *   the Display initiates on sub-stream 1.
 */
@Singleton
class VirtualBand @Inject constructor(
    @ApplicationContext private val context: Context,
    private val connection: GlassesConnection,
    private val identities: IdentityStore,
    private val manifests: Manifests,
    private val manifestSync: ManifestSync,
    private val toolkitStore: ToolkitStore,
    private val settings: Provider<GlassesSettings>,
    private val teleprompter: Provider<Teleprompter>,
    private val assistant: Provider<Assistant>,
    private val log: EventLog,
) {
    private val prefs = context.getSharedPreferences("virtual_band_v1", Context.MODE_PRIVATE)
    private val sealer = KeystoreSealer(alias = "visor.virtual_band")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val cameraActionMutex = Mutex()

    private val _state = MutableStateFlow(VirtualBandState(enabled = prefs.getBoolean("enabled", true)))
    val state: StateFlow<VirtualBandState> = _state.asStateFlow()

    private val gestureSeq = AtomicInteger(1)
    private val paramValues = ConcurrentHashMap<Long, Long>().apply {
        put(27L, 0L)
        put(28L, 2L)
    }
    private val configVarints = ConcurrentHashMap<Int, Long>().apply {
        // field 6: Display screen/band power mode (2 = active/awake, 1 = sleep/wake-detector)
        put(6, 2L)
        put(10, 0L)
        put(11, 3L)
        put(13, 0L)
        put(21, 0L)
        put(22, 60L)
        put(24, 1L)
    }
    @Volatile private var bandPowerMode: Long = 2L
    @Volatile internal var displaySleptAt: Long? = null
        private set
    internal val displayAsleep: Boolean get() = bandPowerMode == 1L
    private val connectGate = Any()
    @Volatile private var inFlightConnect: Deferred<Result<VirtualBandState>>? = null
    @Volatile private var lastFailedConnectAtMs: Long = 0L
    @Volatile private var lastLeaseAtMs: Long = 0L
    @Volatile private var session: GlassesSession? = null
    @Volatile private var sessionJob: Job? = null
    @Volatile private var activePair: ToolkitPair? = null
    @Volatile private var leaseSignal: CompletableDeferred<Int>? = null
    @Volatile private var bandReplyChannel: Int? = null
    @Volatile private var gestureStreamChannel: Int? = null
    @Volatile private var lastStreamControl: ByteArray = Wire.fieldVarint(3, 1L)
    @Volatile private var rpcHighByte: Int = 0x0300

    private val keyPair: Pair<PrivateKey, ByteArray> by lazy { loadOrCreateKey() }

    init {
        // Cleanly tear down virtual band sub-stream whenever outer glasses Bluetooth link drops, and auto-connect once
        // 1.5s after glasses become READY while enabled.
        scope.launch {
            connection.state.map { it.link == LinkState.READY }.distinctUntilChanged().collect { up ->
                if (!up) {
                    if (session != null) tearDownSession()
                    _state.update {
                        it.copy(
                            linkState = LinkState.DISCONNECTED,
                            gesturesSubscribed = false,
                            notice = if (it.enabled) BandNotice(R.string.band_await) else null,
                        )
                    }
                } else if (_state.value.enabled) {
                    delay(1_500L)
                    if (connection.state.value.link == LinkState.READY && _state.value.enabled && !_state.value.ready) {
                        connect()
                    }
                }
            }
        }
    }

    private fun loadOrCreateKey(): Pair<PrivateKey, ByteArray> {
        val privB64 = prefs.getString("priv_sealed", null)
        val pubHex = prefs.getString("pub_hex", null)
        if (!privB64.isNullOrEmpty() && !pubHex.isNullOrEmpty()) {
            val loaded = runCatching {
                val pkcs8 = sealer.unseal(Base64.decode(privB64, Base64.NO_WRAP))
                ToolkitStore.pkcs8(pkcs8) to pubHex.hexToByteArray()
            }.getOrNull()
            if (loaded != null) return loaded
        }
        val fresh = Ecdh.generateEphemeral()
        val sealedPriv = Base64.encodeToString(sealer.seal(fresh.privateKey.encoded), Base64.NO_WRAP)
        prefs.edit().putString("priv_sealed", sealedPriv).putString("pub_hex", fresh.publicKey64.toHexString()).apply()
        return fresh.privateKey to fresh.publicKey64
    }

    /** Called by [DeviceLease] (`svc150`) to verify whether [hint] refers to our virtual Neural Band. */
    fun matchesLeaseHint(hint: ByteArray): Boolean = keyHintMatches(hint, keyPair.second)

    /** Called by [DeviceLease] right after answering `NotifyLease.OK` to the Display. */
    fun onDisplayLeaseRequested(leaseType: Int, isRelay: Boolean) {
        lastLeaseAtMs = SystemClock.elapsedRealtime()
        logBoth("Display 发起 svc150 手环租约请求 (type=$leaseType, relay=$isRelay)")
        leaseSignal?.complete(leaseType)
        val now = lastLeaseAtMs
        if (_state.value.enabled && !_state.value.ready && session == null && inFlightConnect == null &&
            now - lastFailedConnectAtMs >= AUTO_RETRY_COOLDOWN_MS
        ) {
            scope.launch { connect() }
        }
    }

    /**
     * Single-flight connection entry point: concurrent callers (UI button taps, D-pad gestures, lease callbacks)
     * join the same in-flight attempt instead of queueing back-to-back handshakes.
     */
    suspend fun connect(): Result<VirtualBandState> {
        if (session != null && _state.value.ready) return Result.success(_state.value)
        val deferred = synchronized(connectGate) {
            inFlightConnect?.takeIf { it.isActive } ?: scope.async {
                try {
                    mutex.withLock { doConnectLocked() }
                } finally {
                    synchronized(connectGate) { inFlightConnect = null }
                }
            }.also { inFlightConnect = it }
        }
        return deferred.await()
    }

    private suspend fun doConnectLocked(): Result<VirtualBandState> {
        val gs = connection.state.value
        if (gs.link != LinkState.READY) {
            note(BandNotice(R.string.band_wear))
            return Result.failure(IllegalStateException(appString(R.string.band_no_bluetooth)))
        }
        val build = gs.info?.build.orEmpty()
        if (!isDisplayBuild(build)) {
            return Result.failure(IllegalStateException(appString(R.string.band_wrong_model)))
        }
        if (session != null && _state.value.ready) {
            return Result.success(_state.value)
        }

        val serial = gs.info?.serial ?: connection.pair.value
            ?: return Result.failure(IllegalStateException(appString(R.string.band_no_serial)))
        val address = (gs.target?.link as? GlassesLink.Bluetooth)?.address
            ?: return Result.failure(IllegalStateException(appString(R.string.band_no_address)))

        prefs.edit().putBoolean("enabled", true).apply()
        _state.update { it.copy(enabled = true, linkState = LinkState.CONNECTING, notice = BandNotice(R.string.band_trust)) }
        val pair = ensureInManifest(serial, address, build).getOrElse { err ->
            lastFailedConnectAtMs = SystemClock.elapsedRealtime()
            note(BandNotice(R.string.band_sign_failed, detail = err.message.orEmpty()))
            _state.update { it.copy(linkState = LinkState.DISCONNECTED) }
            return Result.failure(err)
        }
        activePair = pair
        _state.update { it.copy(manifestInstalled = true, notice = BandNotice(R.string.band_start)) }

        val (_, vPub) = keyPair
        val hint = keyHint(vPub)
        val recentLeaseAge = SystemClock.elapsedRealtime() - lastLeaseAtMs
        val leaseWaiter = if (recentLeaseAge > 3_000L) CompletableDeferred<Int>().also { leaseSignal = it } else null

        // Ask Display's Context Awareness Manager (svc151) for a RELAY scope rule (exact single rule as BandLink.takeFromDisplay)
        connection.submit { mux ->
            mux.sendOnService(CamControl.SERVICE, CamControl.OVERRIDE_RULE, CamControl.bandRule(hint, CamControl.SCOPE_RELAY))
        }

        if (leaseWaiter != null) {
            val gotType = withTimeoutOrNull(1_500L) { leaseWaiter.await() }
            if (leaseSignal === leaseWaiter) leaseSignal = null
            logBoth("svc150 lease wait ended: type=$gotType")
        } else {
            logBoth("svc150 lease already active (${recentLeaseAge}ms ago)")
        }

        val ok = openSingleAttempt(pair)
        return if (ok) {
            lastFailedConnectAtMs = 0L
            note(BandNotice(R.string.band_ready))
            Result.success(_state.value)
        } else {
            lastFailedConnectAtMs = SystemClock.elapsedRealtime()
            val mount = connection.state.value.device?.mount
            val tip = if (mount != "DON") BandNotice(R.string.band_wear_retry) else BandNotice(R.string.band_retry)
            note(tip)
            Result.success(_state.value)
        }
    }

    /** Run at most ONE clean sub-stream 1 handshake attempt; on failure or close, tear down immediately (zero retry storm!). */
    private suspend fun openSingleAttempt(pair: ToolkitPair): Boolean {
        tearDownSession()
        val displayLink = connection.link ?: return false
        val (vPriv, vPub) = keyPair

        val transport = SubstreamOneTransport(displayLink, scope) { msg -> logBoth(msg) }
        val trust = SmartBandTrustExchange(vPriv, vPub, pair.version, pair.salt) { msg -> logBoth(msg) }
        val opened = GlassesSession(transport = transport, trust = trust)

        val manifestResponder = Responder { message, mux ->
            if (message.info.messageType == ConstellationManifest.GET_VERSION) {
                val reply = DataXConnection.mirror(message.info.channelId)
                val body = Wire.fieldVarint(1, pair.version) + Wire.fieldBytes(2, pair.salt)
                mux.send(reply, body, messageType = ConstellationManifest.VERSION_INFO)
            }
        }
        opened.addResponder(ConstellationManifest.SERVICE, manifestResponder)
        opened.addResponder(102, manifestResponder)
        opened.addResponder(ServiceId.WIRELESS_INPUT.value) { message, mux ->
            handleBandRpc(message, mux)
        }

        val outcome = CompletableDeferred<Boolean>()
        session = opened
        sessionJob = scope.launch {
            opened.events.collect { ev ->
                when (ev) {
                    is LinkStateChanged -> {
                        logBoth("state -> ${ev.state} ${ev.reason.orEmpty()}")
                        when (ev.state) {
                            LinkState.READY -> {
                                _state.update { it.copy(linkState = LinkState.READY, notice = BandNotice(R.string.band_connected)) }
                                outcome.complete(true)
                            }
                            LinkState.LOST, LinkState.DISCONNECTED -> {
                                val wasReady = _state.value.linkState == LinkState.READY
                                _state.update {
                                    it.copy(
                                        linkState = LinkState.DISCONNECTED,
                                        gesturesSubscribed = false,
                                    )
                                }
                                outcome.complete(false)
                                // CRITICAL: stop GlassesSession immediately so supervise() NEVER loops on outerLink!
                                launch {
                                    tearDownSession()
                                    if (wasReady) note(BandNotice(R.string.band_lost))
                                }
                            }
                            else -> _state.update { it.copy(linkState = ev.state) }
                        }
                    }
                    is ProtocolError -> logBoth("protocol: ${ev.detail}")
                    is com.parallelarc.jarvis.core.session.ServiceData ->
                        logBoth("rx svc${ev.serviceId} type=0x${ev.messageType.toString(16)} (${ev.payload.size}B)")
                    is com.parallelarc.jarvis.core.session.DataXError ->
                        logBoth("rx error svc${ev.serviceId} err=0x${ev.errorId.toString(16)}")
                    else -> Unit
                }
            }
        }
        opened.start(scope)
        val succeeded = withTimeoutOrNull(4_500L) { outcome.await() } == true
        if (!succeeded) {
            tearDownSession()
            _state.update { it.copy(linkState = LinkState.DISCONNECTED, gesturesSubscribed = false) }
        }
        return succeeded
    }

    suspend fun disconnect() = mutex.withLock {
        prefs.edit().putBoolean("enabled", false).apply()
        tearDownSession()
        _state.update {
            it.copy(
                enabled = false,
                linkState = LinkState.DISCONNECTED,
                gesturesSubscribed = false,
                notice = BandNotice(R.string.band_disabled),
            )
        }
    }

    /** Inject a single gesture (or sequence) into the Display over `svc52822`. */
    suspend fun sendGesture(gesture: VirtualGesture, repeatCount: Int = 1, readyOnly: Boolean = false): Result<JSONObject> {
        if (readyOnly && (displayAsleep || !_state.value.gesturesSubscribed || gestureStreamChannel == null)) {
            return Result.failure(IllegalStateException("DISPLAY_CONTROL_UNAVAILABLE"))
        }
        if (!_state.value.ready) {
            if (readyOnly) return Result.failure(IllegalStateException("DISPLAY_CONTROL_UNAVAILABLE"))
            val sinceFail = SystemClock.elapsedRealtime() - lastFailedConnectAtMs
            if (inFlightConnect?.isActive == true || sinceFail >= GESTURE_RECONNECT_COOLDOWN_MS) {
                val conn = connect()
                if (conn.isFailure) return Result.failure(conn.exceptionOrNull() ?: IllegalStateException("VIRTUAL_BAND_CONNECT_FAILED"))
            } else {
                return Result.failure(IllegalStateException(_state.value.lastNote.ifBlank { appString(R.string.band_connect_first) }))
            }
        }
        val activeSession = session
        if (activeSession == null || !_state.value.ready) {
            return Result.failure(IllegalStateException(_state.value.lastNote.ifBlank { appString(R.string.band_reconnect_first) }))
        }
        if (!readyOnly && gestureStreamChannel == null && bandReplyChannel == null) {
            withTimeoutOrNull(1_500L) {
                while (gestureStreamChannel == null && bandReplyChannel == null && _state.value.ready) {
                    delay(40L)
                }
            }
        }
        if (gestureStreamChannel == null && bandReplyChannel == null) {
            return Result.failure(IllegalStateException(appString(R.string.band_input_off)))
        }
        val times = repeatCount.coerceIn(1, 10)
        repeat(times) { idx ->
            if (idx > 0) delay(160L)
            when (gesture.kind) {
                VirtualGesture.Kind.SWIPE -> {
                    // Confirmed working on Display HUD (thumb swipe up/down/left/right)
                    emitRawGesture(activeSession, gesture.finger, action = gesture.action)
                    delay(20L)
                    emitDerivedGesture(activeSession, gesture.finger, derived = gesture.derived)
                }
                VirtualGesture.Kind.HOLD_PINCH -> {
                    // Confirmed working on Display HUD (middle hold -> App Drawer)
                    emitRawGesture(activeSession, gesture.finger, action = 1)
                    delay(gesture.holdMs.coerceAtLeast(140L))
                    emitDerivedGesture(activeSession, gesture.finger, derived = gesture.derived)
                    delay(60L)
                    emitRawGesture(activeSession, gesture.finger, action = 2)
                    emitDerivedGesture(activeSession, gesture.finger, derived = 4)
                }
                VirtualGesture.Kind.SINGLE_PINCH -> {
                    // Full hardware pinch contact lifecycle (press + buttonPress -> 55ms -> release + buttonRelease + singleTap)
                    emitRawGesture(activeSession, gesture.finger, action = 1)
                    delay(6L)
                    emitDerivedGesture(activeSession, gesture.finger, derived = 9)
                    delay(55L)
                    emitRawGesture(activeSession, gesture.finger, action = 2)
                    delay(6L)
                    emitDerivedGesture(activeSession, gesture.finger, derived = 4)
                    delay(6L)
                    emitDerivedGesture(activeSession, gesture.finger, derived = 1)
                }
                VirtualGesture.Kind.DOUBLE_PINCH -> {
                    if (gesture == VirtualGesture.WAKE && bandPowerMode == 1L) {
                        wakeDisplayFromSleep()
                    } else {
                        // Two physical quick pinches + doubleTap classification (sleep when awake, or assistant)
                        emitDoublePinch(activeSession, gesture.finger)
                    }
                }
            }
        }
        val mount = connection.state.value.device?.mount
        val wakeOffHead = gesture == VirtualGesture.WAKE && bandPowerMode == 1L && mount != "DON"
        _state.update {
            it.copy(
                sentCount = it.sentCount + times,
                lastGesture = gesture.wireName,
                notice = if (wakeOffHead) {
                    BandNotice(R.string.band_wear_wake)
                } else {
                    BandNotice(R.string.band_sent, gesture, times)
                },
            )
        }
        return Result.success(
            JSONObject()
                .put("ok", true)
                .put("gesture", gesture.wireName)
                .put("label", gesture.labelZh)
                .put("repeat", times)
                .put("subscribed", _state.value.gesturesSubscribed)
                .put("ackCount", _state.value.ackCount),
        )
    }

    /** Ensure Virtual Neural Band sub-stream 1 is READY, stream channel is open, and Display HUD is awake (`mode = 2`). */
    private suspend fun ensureAwakeAndReady(): Result<GlassesSession> {
        if (!_state.value.ready) {
            val conn = connect()
            if (conn.isFailure) {
                return Result.failure(conn.exceptionOrNull() ?: IllegalStateException("VIRTUAL_BAND_CONNECT_FAILED"))
            }
        }
        val activeSession = session
        if (activeSession == null || !_state.value.ready) {
            return Result.failure(IllegalStateException(_state.value.lastNote.ifBlank { appString(R.string.band_not_ready) }))
        }
        if (gestureStreamChannel == null && bandReplyChannel == null) {
            withTimeoutOrNull(1_500L) {
                while (gestureStreamChannel == null && bandReplyChannel == null && _state.value.ready) {
                    delay(40L)
                }
            }
        }
        if (gestureStreamChannel == null && bandReplyChannel == null) {
            return Result.failure(IllegalStateException(appString(R.string.band_input_wait)))
        }
        if (bandPowerMode == 1L) {
            wakeDisplayFromSleep()
            delay(120L)
        }
        return Result.success(activeSession)
    }

    private suspend fun emitSwipeLeft(activeSession: GlassesSession) {
        emitRawGesture(activeSession, finger = 1, action = 8)
        delay(20L)
        emitDerivedGesture(activeSession, finger = 1, derived = 7)
    }

    private suspend fun emitSinglePinch(activeSession: GlassesSession, finger: Int) {
        emitRawGesture(activeSession, finger, action = 1)
        delay(6L)
        emitDerivedGesture(activeSession, finger, derived = 9)
        delay(55L)
        emitRawGesture(activeSession, finger, action = 2)
        delay(6L)
        emitDerivedGesture(activeSession, finger, derived = 4)
        delay(6L)
        emitDerivedGesture(activeSession, finger, derived = 1)
    }

    private suspend fun openViewfinderLocked(activeSession: GlassesSession): Pair<Boolean, String> {
        val currentCam = connection.state.value.device?.camera
        if (currentCam in PREVIEW_STATES) return true to "already_open"

        val gs = settings.get()
        val origLeft = gs.value(KEY_BAND_SWIPE_LEFT) ?: DEFAULT_SWIPE_LEFT
        var wrote = false
        var opened = false
        try {
            wrote = gs.writeDriveAwait(KEY_BAND_SWIPE_LEFT, "KEYCODE_OPEN_CAMERA")
            if (wrote) {
                delay(60L)
                opened = coroutineScope {
                    val seen = async(start = CoroutineStart.UNDISPATCHED) {
                        withTimeoutOrNull(1_500L) {
                            connection.state.map { it.device?.camera }.distinctUntilChanged().drop(1).first { it in PREVIEW_STATES }
                        }
                    }
                    emitSwipeLeft(activeSession)
                    seen.await() != null
                }
            }
        } finally {
            if (wrote) {
                withContext(NonCancellable) {
                    gs.writeDriveAwait(KEY_BAND_SWIPE_LEFT, origLeft)
                }
            }
        }
        if (opened) return true to "band_keycode_open_camera"

        for (pkg in CAMERA_PACKAGES) {
            val started = coroutineScope {
                val seen = async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeoutOrNull(1_500L) {
                        connection.state.map { it.device?.camera }.distinctUntilChanged().drop(1).first { it in PREVIEW_STATES }
                    }
                }
                val res = runCatching {
                    assistant.get().callDisplayTool("startApp", JSONObject().put("packageName", pkg), timeoutMs = 2_500L)
                }.getOrNull()
                val camSeen = seen.await() != null
                camSeen || (res != null && !res.isError)
            }
            if (started) return true to "display_mcp_start_app:$pkg"
        }
        return (connection.state.value.device?.camera in PREVIEW_STATES) to "band_keycode_open_camera_sent"
    }

    /**
     * Wake the Display HUD and open its native lens Camera viewfinder via Virtual Neural Band (`KEYCODE_OPEN_CAMERA`),
     * so the wearer (or subsequent `SELECT` / `SCROLL_UP` / `BACK` band gestures) can frame, zoom, and shoot 12MP photos.
     */
    suspend fun openCameraViewfinder(): Result<JSONObject> = cameraActionMutex.withLock {
        val activeSession = ensureAwakeAndReady().getOrElse { return@withLock Result.failure(it) }
        val (opened, method) = openViewfinderLocked(activeSession)
        val camState = connection.state.value.device?.camera.orEmpty()
        _state.update {
            it.copy(
                sentCount = it.sentCount + 1,
                lastGesture = "open_camera",
                notice = if (opened) BandNotice(R.string.band_camera_live) else BandNotice(R.string.band_camera_pending),
            )
        }
        Result.success(
            JSONObject()
                .put("ok", true)
                .put("viewfinderOpen", opened)
                .put("method", method)
                .put("cameraState", camState),
        )
    }

    /**
     * Zero-UI-hijack instant background shutter probe via Virtual Neural Band:
     * Never opens the App Drawer or switches away from an active HUD conversation.
     * Temporarily sets `svc31` `emg_instant_action = 4 (Capture)` (parsed in firmware, single BLE packet) and emits
     * Thumb Instant Action (`GESTURE_EMG_THUMB_FINGER_IA / DOUBLE_TAP -> KEYCODE_INSTANT_ACTION`), restoring immediately.
     */
    suspend fun triggerAsyncInstantCapture(timeoutMs: Long = 750L): Result<String> = cameraActionMutex.withLock {
        suspend fun awaitPhotoState(waitMs: Long, trigger: suspend () -> Unit): Boolean = coroutineScope {
            val waiter = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeoutOrNull(waitMs) {
                    connection.state.map { it.device?.camera }.distinctUntilChanged().drop(1).first { it in PHOTO_CAPTURE_STATES }
                }
            }
            trigger()
            waiter.await() != null
        }

        val activeSession = session?.takeIf { _state.value.ready && (gestureStreamChannel != null || bandReplyChannel != null) }
            ?: return@withLock Result.failure(IllegalStateException("VIRTUAL_BAND_NOT_ACTIVE"))

        // If user already manually has viewfinder open, single SELECT pinch shoots directly without switching UI.
        if (connection.state.value.device?.camera in PREVIEW_STATES) {
            val hit = awaitPhotoState(1_200L) { emitSinglePinch(activeSession, finger = 2) }
            if (hit) {
                _state.update {
                    it.copy(sentCount = it.sentCount + 1, lastGesture = "async_photo", notice = BandNotice(R.string.band_shutter))
                }
                return@withLock Result.success("band_viewfinder_select")
            }
        }

        // Only try band instant action while HUD is already awake (never force-open overlays mid-conversation).
        if (bandPowerMode != 2L) {
            return@withLock Result.failure(IllegalStateException("DISPLAY_HUD_ASLEEP"))
        }

        val gs = settings.get()
        val origInstant = gs.value(KEY_EMG_INSTANT_ACTION) ?: "0"
        val wrote = gs.writeQuietly(KEY_EMG_INSTANT_ACTION, "4")
        try {
            if (wrote) delay(45L)
            val hit = awaitPhotoState(timeoutMs) {
                emitRawGesture(activeSession, finger = 1, action = ACTION_IA)
                delay(20L)
                emitDoublePinch(activeSession, finger = 1)
            }
            if (hit) {
                _state.update {
                    it.copy(sentCount = it.sentCount + 1, lastGesture = "async_photo", notice = BandNotice(R.string.band_photo))
                }
                logBoth("async instant capture fired via emg_instant_action=4 + thumb IA")
                return@withLock Result.success("band_instant_action_capture")
            }
        } finally {
            if (wrote) {
                gs.writeQuietly(KEY_EMG_INSTANT_ACTION, origInstant)
            }
        }
        Result.failure(IllegalStateException("BAND_INSTANT_CAPTURE_UNSUPPORTED"))
    }

    /** Wake only. Never toggle an awake screen, change settings or open a different app. */
    internal suspend fun wakeScreenOnly() {
        val current = session ?: return
        fun sleeping() = current === session && displayAsleep && state.value.ready &&
            connection.state.value.device?.mount == "DON" && gestureStreamChannel != null
        if (!sleeping()) return
        emitRawGesture(current, finger = 3, action = ACTION_IA)
        delay(20L)
        if (sleeping()) emitRawGesture(current, finger = 4, action = ACTION_IA)
        delay(20L)
        if (sleeping()) emitRawGesture(current, finger = 3, action = ACTION_WAKE)
    }

    /**
     * Three-stage Display wake sequence when `bandPowerMode == 1` (`SLEEP/WAKE_ONLY`):
     * 1. Native `svc52822` `GESTURE_EMG_MIDDLE_FINGER_IA` (`finger = 3, action = 13 [ia]`, mapped in firmware to `KEYCODE_WAKEUP`),
     *    plus `action = 10 [wake]`.
     * 2. If still asleep after 240 ms: non-intrusive RLDrive toggle-and-restore on `accessibility_display_daltonizer_enabled`
     *    (which Display's settings service explicitly hooks to wake the display without opening/closing any HUD app).
     * 3. If still asleep after 550 ms: brief `svc28` `APP_TELEPROMPTER` start/stop wake pulse.
     */
    private suspend fun wakeDisplayFromSleep() {
        val mount = connection.state.value.device?.mount
        logBoth("waking Display from sleep (mode=1, mount=$mount): stage 1 -> svc52822 ACTION_IA(13)")
        wakeScreenOnly()
        withTimeoutOrNull(240L) {
            while (bandPowerMode == 1L) delay(20L)
        }
        if (bandPowerMode != 1L) {
            logBoth("Display woke via stage 1 (svc52822 ACTION_IA)")
            return
        }

        // Stage 2: firmware wake hook on accessibility_display_daltonizer_enabled (preserves current HUD app)
        val gs = settings.get()
        val curDalton = asBool(gs.value(KEY_WAKE_DALTONIZER))
        val wroteDalton = gs.writeQuietly(KEY_WAKE_DALTONIZER, (!curDalton).toString())
        if (wroteDalton) {
            logBoth("stage 2 -> RLDrive wake hook ($KEY_WAKE_DALTONIZER -> ${!curDalton}, will restore $curDalton)")
            scope.launch {
                delay(750L)
                gs.writeQuietly(KEY_WAKE_DALTONIZER, curDalton.toString())
            }
            withTimeoutOrNull(550L) {
                while (bandPowerMode == 1L) delay(25L)
            }
            if (bandPowerMode != 1L) {
                logBoth("Display woke via stage 2 (RLDrive wake hook)")
                return
            }
        }

        // Stage 3: svc28 smartglasses_appmanager start/stop pulse
        logBoth("stage 3 -> svc28 Teleprompter wake pulse")
        val tp = teleprompter.get()
        tp.show(" ", PrompterLook(sizeSp = 24.0, paged = true, followVoice = false))
        withTimeoutOrNull(450L) {
            while (bandPowerMode == 1L) delay(25L)
        }
        delay(40L)
        tp.close()
        logBoth("post-wake bandPowerMode=$bandPowerMode (mount=$mount)")
    }

    private suspend fun emitDoublePinch(activeSession: GlassesSession, finger: Int) {
        emitRawGesture(activeSession, finger, action = 1)
        delay(5L)
        emitDerivedGesture(activeSession, finger, derived = 9)
        delay(45L)
        emitRawGesture(activeSession, finger, action = 2)
        delay(5L)
        emitDerivedGesture(activeSession, finger, derived = 4)
        delay(85L)
        emitRawGesture(activeSession, finger, action = 1)
        delay(5L)
        emitDerivedGesture(activeSession, finger, derived = 9)
        delay(45L)
        emitRawGesture(activeSession, finger, action = 2)
        delay(5L)
        emitDerivedGesture(activeSession, finger, derived = 4)
        delay(5L)
        emitRawGesture(activeSession, finger, action = 4)
        delay(5L)
        emitDerivedGesture(activeSession, finger, derived = 2)
    }

    private fun emitRawGesture(activeSession: GlassesSession, finger: Int, action: Int) {
        val seqNum = gestureSeq.getAndIncrement()
        val nowUs = SystemClock.elapsedRealtimeNanos() / 1_000L
        val payload = Wire.fieldVarint(1, seqNum.toLong()) +
            Wire.fieldVarint(2, nowUs) +
            Wire.fieldVarint(3, finger.toLong()) +
            Wire.fieldVarint(4, action.toLong())
        dispatchBandEvent(activeSession, lowType = STREAM_TYPE_GESTURE, payload = payload)
    }

    private fun emitDerivedGesture(activeSession: GlassesSession, finger: Int, derived: Int) {
        val seqNum = gestureSeq.getAndIncrement()
        val nowUs = SystemClock.elapsedRealtimeNanos() / 1_000L
        val payload = Wire.fieldVarint(1, seqNum.toLong()) +
            Wire.fieldVarint(2, nowUs) +
            Wire.fieldVarint(3, finger.toLong()) +
            Wire.fieldVarint(5, derived.toLong())
        dispatchBandEvent(activeSession, lowType = STREAM_TYPE_GESTURE, payload = payload)
    }

    private fun dispatchBandEvent(activeSession: GlassesSession, lowType: Int, payload: ByteArray) {
        // IMPORTANT: On svc52822, RPC control frames use high byte 0x0300 (0x0314/0x0315/0x0316), whereas
        // sensor & gesture stream frames use high byte 0x0200 (GestureEvent = 0x020d, Gyro = 0x020f, Quat = 0x0212)!
        val msgType = STREAM_HIGH_BYTE or (lowType and 0xFF)
        activeSession.submit(
            SessionCommand { s ->
                val mux = s.connection ?: return@SessionCommand
                val ch = gestureStreamChannel ?: bandReplyChannel ?: return@SessionCommand
                mux.send(ch, payload, messageType = msgType)
            },
        )
    }

    private suspend fun ensureInManifest(serial: String, address: String, build: String): Result<ToolkitPair> = runCatching {
        val (_, vBandPub) = keyPair
        val vBandHex = vBandPub.toHexString()
        val existing = toolkitStore.pair(serial)
        val heldOnGlasses = manifestSync.version()
        if (existing != null && vBandHex in existing.devices && heldOnGlasses != null && heldOnGlasses.salt.contentEquals(existing.salt)) {
            return@runCatching existing
        }

        manifests.receiptKey(address, serial)
        val glassesPub = identities.load(serial)?.devicePublicKey ?: error(appString(R.string.band_key_error))
        val product = productId(build) ?: error(appString(R.string.band_unknown, build))
        val glassesDevice = ConstellationManifest.Device(glassesPub, ConstellationManifest.vendorData(product), address, address)
        val virtualBandDevice = ConstellationManifest.Device(vBandPub, ConstellationManifest.vendorData(BAND_PRODUCT), "", VIRTUAL_BLE_ADDR)
        val devices = listOf(glassesDevice, virtualBandDevice)

        val authority = existing?.let { ToolkitStore.pkcs8(it.authority) to it.authorityPublic }
            ?: Ecdh.generateEphemeral().let { it.privateKey to it.publicKey64 }
        val group = existing?.groupId ?: ByteArray(16).also(SecureRandom()::nextBytes)
        val baseVer = maxOf(heldOnGlasses?.version ?: 0L, existing?.version ?: 0L)
        val nextVer = baseVer + 1L
        val app = ConstellationManifest.App(toolkitStore.appKey().second, context.packageName)

        val manifestBytes = ConstellationManifest.build(authority.first, authority.second, devices, listOf(app), nextVer, group)
        val installed = manifestSync.install(authority.second, manifestBytes)
            ?: error(appString(R.string.band_unconfirmed))
        if (installed.version != nextVer) {
            error(appString(R.string.band_version, nextVer, installed.version))
        }
        val saved = ToolkitPair(
            authority = authority.first.encoded,
            authorityPublic = authority.second,
            version = nextVer,
            salt = installed.salt,
            groupId = group,
            devices = devices.map { it.publicKey.toHexString() }.toSet(),
            granted = existing?.granted ?: true,
            manifest = manifestBytes,
        )
        toolkitStore.save(serial, saved)
        logBoth("installed manifest v$nextVer with virtual Neural Band")
        saved
    }

    private suspend fun handleBandRpc(message: DataXMessage, mux: DataXConnection) {
        val replyCh = DataXConnection.mirror(message.info.channelId)
        if (bandReplyChannel == null) bandReplyChannel = replyCh
        val high = message.info.messageType and 0xFF00
        if (high != 0) rpcHighByte = high
        val low = message.info.messageType and 0xFF
        if (low != 0x14) {
            logBoth("rx svc52822 non-request ch=0x${replyCh.toString(16)} low=0x${low.toString(16)} (${message.payload.size}B)")
            return
        }

        val f = runCatching { Wire.parse(message.payload) }.getOrNull() ?: return
        val reqSeq = f.varint(1)
        val present = f.fieldNumbers()
        logBoth("rx svc52822 req ch=0x${replyCh.toString(16)} seq=$reqSeq fields=$present hex=${message.payload.toHexString()}")
        var extra = ByteArray(0)

        if (f.has(2)) {
            val batData = Wire.fieldVarint(1, 100L) + Wire.fieldVarint(2, 0L)
            extra += Wire.fieldBytes(3, Wire.fieldBytes(1, batData))
        }
        if (f.has(3)) {
            // Report protocol = 1 so Display uses unified 0x020d GestureEvent stream (enableGestures bool)
            extra += Wire.fieldBytes(4, Wire.fieldVarint(15, 1L))
        }
        if (f.has(4)) {
            // Dedicated stream subscription channel! Preserve last active stream mask for empty read-back queries (22 00).
            gestureStreamChannel = replyCh
            val reqControl = f.bytes(4)
            if (reqControl.isNotEmpty()) lastStreamControl = reqControl
            extra += Wire.fieldBytes(5, lastStreamControl)
            _state.update { it.copy(gesturesSubscribed = true, notice = BandNotice(R.string.band_active)) }
            logBoth("Display subscribed to gesture streams on ch=0x${replyCh.toString(16)} ctrl=${reqControl.toHexString()}")
        }
        if (f.has(5)) {
            val reqCfg = runCatching { Wire.parse(f.bytes(5)) }.getOrNull()
            if (reqCfg != null) {
                for (fn in reqCfg.fieldNumbers()) {
                    if (fn in setOf(6, 10, 11, 13, 21, 22, 24)) {
                        configVarints[fn] = reqCfg.varint(fn)
                    }
                }
                if (reqCfg.has(6)) {
                    val mode = reqCfg.varint(6)
                    if (mode != bandPowerMode) {
                        displaySleptAt = if (mode == 1L) System.nanoTime() / 1_000_000L else null
                        bandPowerMode = mode
                    }
                    logBoth("Display switched band power mode -> $bandPowerMode (${if (bandPowerMode == 1L) "SLEEP/WAKE_ONLY" else "ACTIVE"})")
                }
            }
            val varintBytes = configVarints.entries.sortedBy { it.key }.fold(ByteArray(0)) { acc, (k, v) ->
                acc + Wire.fieldVarint(k, v)
            }
            val emgCfg = Wire.fieldVarint(1, 2048L) + Wire.fieldVarint(2, 8L) +
                Wire.fieldVarint(4, 16L) + Wire.fieldVarint(5, 16L) + Wire.fieldVarint(10, 0L)
            val infCfg = Wire.fieldVarint(3, 2L) + Wire.fieldVarint(5, 9L)
            extra += Wire.fieldBytes(
                6,
                varintBytes + Wire.fieldBytes(42, emgCfg) + Wire.fieldBytes(46, infCfg),
            )
        }
        if (f.has(7)) {
            val item = Wire.fieldVarint(1, 0L) + Wire.fieldVarint(2, 7202L)
            val info = Wire.fieldVarint(3, 1L) + Wire.fieldVarint(4, 0L) + Wire.fieldBytes(5, item)
            extra += Wire.fieldBytes(8, Wire.fieldBytes(2, info))
        }
        if (f.has(11)) {
            _state.update { it.copy(ackCount = it.ackCount + 1) }
        }
        if (f.has(14)) {
            // Parameter/model control registry (arm 14 in both RpcRequest and RpcResponse):
            // 1 = claim/count, 2 = parameter schema info, 3 = parameter read/write.
            val req14 = runCatching { Wire.parse(f.bytes(14)) }.getOrNull()
            val resp14 = when {
                req14 == null -> Wire.fieldBytes(1, Wire.fieldVarint(1, 38L))
                req14.has(1) -> Wire.fieldBytes(1, Wire.fieldVarint(1, 38L))
                req14.has(2) -> {
                    val q = Wire.parse(req14.bytes(2))
                    val paramId = q.varint(2)
                    val name = when (paramId.toInt()) {
                        27 -> "data-collection"
                        28 -> "data-collection-model"
                        else -> "param-$paramId"
                    }
                    Wire.fieldBytes(2, Wire.fieldVarint(4, paramId) + Wire.fieldString(3, name))
                }
                req14.has(3) -> {
                    val rw = Wire.parse(req14.bytes(3))
                    val paramId = rw.varint(1)
                    val isWrite = rw.varint(2)
                    if (isWrite != 0L) {
                        val written = when {
                            rw.has(7) -> Wire.parse(rw.bytes(7)).varint(1)
                            rw.has(10) -> Wire.parse(rw.bytes(10)).varint(1)
                            else -> 0L
                        }
                        paramValues[paramId] = written
                        Wire.fieldBytes(
                            3,
                            Wire.fieldVarint(1, paramId) + Wire.fieldVarint(2, 1L) + Wire.fieldVarint(3, 0L),
                        )
                    } else {
                        val cur = paramValues[paramId] ?: if (paramId == 28L) 2L else 0L
                        val valField = if (paramId == 27L) 8 else 11
                        val scalar = if (cur == 0L) ByteArray(0) else Wire.fieldVarint(1, cur)
                        Wire.fieldBytes(
                            3,
                            Wire.fieldVarint(1, paramId) +
                                Wire.fieldVarint(3, 0L) +
                                Wire.fieldBytes(valField, scalar),
                        )
                    }
                }
                else -> Wire.fieldBytes(1, Wire.fieldVarint(1, 38L))
            }
            extra += Wire.fieldBytes(14, resp14)
        }
        if (f.has(17)) {
            extra += Wire.fieldBytes(18, Wire.fieldVarint(1, 1L))
        }

        // CRITICAL: On svc52822 RpcResponse (0x0315), field 2 status = 1 means SUCCESS (0 is invalid/failure)!
        val respBody = Wire.fieldVarint(1, reqSeq) + Wire.fieldVarint(2, RPC_STATUS_OK) + extra
        mux.send(replyCh, respBody, messageType = rpcHighByte or Band.RESPONSE)
    }

    private suspend fun tearDownSession() {
        bandReplyChannel = null
        gestureStreamChannel = null
        displaySleptAt = null
        bandPowerMode = 2L
        val job = sessionJob
        sessionJob = null
        job?.cancel()
        val old = session
        session = null
        old?.stop()
    }

    private fun logBoth(text: String) {
        Log.i("VirtualBand", text)
        log.add("VirtualBand: $text")
    }

    private fun note(message: BandNotice) {
        logBoth(message.text())
        _state.update { it.copy(notice = message) }
    }

    companion object {
        const val VIRTUAL_SERIAL = "VBAND0000001"
        private const val BAND_PRODUCT = 1537
        private const val VIRTUAL_BLE_ADDR = "FA:5E:BA:4D:00:01"
        private const val RPC_STATUS_OK = 1L
        private const val STREAM_HIGH_BYTE = 0x0200
        private const val STREAM_TYPE_GESTURE = 13
        private const val ACTION_WAKE = 10
        private const val ACTION_IA = 13
        private const val KEY_WAKE_DALTONIZER = "accessibility_display_daltonizer_enabled"
        private const val KEY_EMG_INSTANT_ACTION = "emg_instant_action"
        private const val KEY_BAND_SWIPE_LEFT = "GESTURE_EMG_THUMB_FINGER_SWIPE_LEFT"
        private const val DEFAULT_SWIPE_LEFT = "KEYCODE_DPAD_LEFT"
        private val PREVIEW_STATES = setOf("CAPTURE_PREVIEW_STARTED", "CAPTURE_READY_PREVIEW_ON")
        private val PHOTO_CAPTURE_STATES = setOf(
            CAMERA_PHOTO_STARTED,
            CAMERA_PREVIEW_PHOTO_STARTED,
            "CAPTURE_COMPLETED",
        )
        private val CAMERA_PACKAGES = listOf(
            "com.meta.smartglass.app.capture",
            "com.meta.smartglass.app.camera",
        )
        private const val GESTURE_RECONNECT_COOLDOWN_MS = 6_000L
        private const val AUTO_RETRY_COOLDOWN_MS = 12_000L
    }
}

/**
 * Adaptive trust exchange for the Virtual Neural Band:
 * observes whether the Display initiates `svc36` (`ServiceId.IDENTITY`, device-to-device trust) or `svc79`
 * (`ConstellationTrustExchange`), answers `OK (0)` on that exact service, and sends our matching ECDSA P-256 signature.
 */
private class SmartBandTrustExchange(
    private val key: PrivateKey,
    private val publicKey: ByteArray,
    private val manifestVersion: Long,
    private val keySalt: ByteArray,
    private val log: (String) -> Unit,
) : TrustExchange {
    override suspend fun run(connection: DataXConnection, binding: HandshakeBinding): TrustResult {
        val deferred = mutableListOf<DataXMessage>()
        val firstMsg = withTimeoutOrNull(1_200L) {
            while (true) {
                val msg = connection.receive()
                val info = msg.info
                if (info.serviceId == ServiceId.IDENTITY.value || info.serviceId == SVC_CONSTELLATION_TRUST) {
                    return@withTimeoutOrNull msg
                }
                deferred += msg
            }
            @Suppress("UNREACHABLE_CODE")
            null
        }

        if (firstMsg != null && firstMsg.info.serviceId == SVC_CONSTELLATION_TRUST) {
            log("Display initiated svc79 trust (type=${firstMsg.info.messageType})")
            connection.pushback(listOf(firstMsg) + deferred)
            return ConstellationTrustExchange(key, publicKey, manifestVersion, keySalt).run(connection, binding)
        }

        // Default / svc36 device trust path (used by Neural Band on PSM 129 / relay)
        var rxOk = false
        if (firstMsg != null && firstMsg.info.serviceId == ServiceId.IDENTITY.value) {
            log("Display initiated svc36 trust (type=0x${firstMsg.info.messageType.toString(16)})")
            connection.sendStatus(DataXConnection.mirror(firstMsg.info.channelId), IdentityStatus.SUCCESS.value)
            rxOk = true
        }

        val ourChannel = connection.openChannel(ServiceId.IDENTITY.value)
        val sig = signRawP256(key, binding.txChallenge())
        val payload = Wire.fieldBytes(1, keyHint(publicKey)) +
            Wire.fieldBytes(2, sig) +
            Wire.fieldVarint(3, RESIGN_PROVISIONING_CAPABILITIES.toLong())
        connection.send(
            ourChannel,
            payload,
            messageType = IdentityMsgType.ENABLE_TRUST_EC.value,
            serviceId = ServiceId.IDENTITY.value,
        )
        val ourStatusChannel = DataXConnection.mirror(ourChannel)
        var txOk = false
        var refusal: Int? = null

        try {
            withTimeoutOrNull(4_000L) {
                while (!(txOk && rxOk) && refusal == null) {
                    val message = connection.receive()
                    val info = message.info
                    when {
                        info.flags.hasError && info.channelId == ourStatusChannel -> {
                            if (info.errorId == IdentityStatus.SUCCESS.value) {
                                txOk = true
                            } else {
                                log("Display refused svc36 ENABLE_TRUST_EC with 0x${info.errorId.toString(16)}")
                                refusal = info.errorId
                            }
                        }
                        DataXConnection.hasOriginatorBit(info.channelId) && info.serviceId == ServiceId.IDENTITY.value -> {
                            connection.sendStatus(DataXConnection.mirror(info.channelId), IdentityStatus.SUCCESS.value)
                            rxOk = true
                        }
                        DataXConnection.hasOriginatorBit(info.channelId) && info.serviceId == SVC_CONSTELLATION_TRUST -> {
                            log("Display switched to svc79 trust")
                            connection.pushback(listOf(message))
                            return@withTimeoutOrNull
                        }
                        else -> deferred += message
                    }
                }
            }
        } finally {
            connection.pushback(deferred)
        }

        if (!txOk && refusal != null) {
            log("falling back to svc79 ConstellationTrustExchange")
            return ConstellationTrustExchange(key, publicKey, manifestVersion, keySalt).run(connection, binding)
        }
        return TrustResult(txOk = txOk, rxOk = rxOk, refusal = refusal)
    }

    private fun signRawP256(privateKey: PrivateKey, challenge32: ByteArray): ByteArray {
        val signer = Signature.getInstance("NONEwithECDSA")
        signer.initSign(privateKey)
        signer.update(challenge32)
        val der = signer.sign()
        var at = 2
        if (der[1].toInt() and 0x80 != 0) at += (der[1].toInt() and 0x7F)
        check(der[at].toInt() == 0x02) { "expected INTEGER r" }
        val rLen = der[at + 1].toInt() and 0xFF
        val r = BigInteger(1, der.copyOfRange(at + 2, at + 2 + rLen))
        at += 2 + rLen
        check(der[at].toInt() == 0x02) { "expected INTEGER s" }
        val sLen = der[at + 1].toInt() and 0xFF
        val rawS = BigInteger(1, der.copyOfRange(at + 2, at + 2 + sLen))
        val s = if (rawS > HALF_P256_ORDER) P256_ORDER.subtract(rawS) else rawS
        return toFixed32(r) + toFixed32(s)
    }

    private fun toFixed32(n: BigInteger): ByteArray {
        val b = n.toByteArray()
        return when {
            b.size == 32 -> b
            b.size == 33 && b[0] == 0.toByte() -> b.copyOfRange(1, 33)
            b.size < 32 -> ByteArray(32 - b.size) + b
            else -> b.copyOfRange(b.size - 32, b.size)
        }
    }

    private companion object {
        const val SVC_CONSTELLATION_TRUST = 79
        val P256_ORDER = BigInteger("FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551", 16)
        val HALF_P256_ORDER: BigInteger = P256_ORDER.shiftRight(1)
    }
}

private class SubstreamOneTransport(
    private val outerLink: SecureLink,
    private val ioScope: CoroutineScope,
    private val log: (String) -> Unit,
) : Transport {
    private val rx = Channel<ByteArray>(Channel.UNLIMITED)
    private val closed = AtomicBoolean(false)
    @Volatile private var encrypted = false

    override suspend fun connect() {
        if (closed.get()) throw TransportClosedException("sub-stream closed")
        encrypted = false
        outerLink.substreams = ::onSubstreamFrame
        // IMPORTANT: SecureLink speaks AirShield 0x10 (airshieldVersion=16) and sends PLAINTEXT RequestEncryption
        // immediately after connect(). Per SubstreamRelay, whenever either peer is < 0x11 we MUST open with plain
        // StreamCommand.OPEN (0x00), NEVER OPEN_TO_ADVERTISE (0x04) — sending PLAINTEXT while Display is in
        // OPEN_TO_ADVERTISE state violates libairshield StreamSecurer framing and drops the outer BLE L2CAP link!
        val openCmd = StreamCommand.OPEN
        log("opening sub-stream 1 (${openCmd.name}, peer AirShield 0x${outerLink.peerAirshieldVersion.toString(16)})")
        outerLink.sendRaw(byteArrayOf((FrameType.COMMAND.value or STREAM_ID).toByte(), openCmd.value.toByte()))
    }

    override fun handshakeDone() {
        encrypted = true
    }

    override suspend fun send(frame: ByteArray) {
        if (closed.get()) throw TransportClosedException("sub-stream closed")
        val wrapped = if (!encrypted) {
            byteArrayOf(STREAM_ID.toByte(), (frame.size - 1).toByte()) + frame
        } else {
            val copy = frame.copyOf()
            copy[0] = (FrameType.DATA.value or STREAM_ID).toByte()
            copy
        }
        outerLink.sendRaw(wrapped)
    }

    override suspend fun receive(): ByteArray =
        rx.receiveCatching().getOrNull() ?: throw TransportClosedException("sub-stream closed")

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        if (outerLink.substreams != null) {
            outerLink.substreams = null
            ioScope.launch {
                runCatching {
                    outerLink.sendRaw(byteArrayOf((FrameType.COMMAND.value or STREAM_ID).toByte(), StreamCommand.LOST.value.toByte()))
                }
            }
        }
        rx.close()
    }

    private fun onSubstreamFrame(sdu: ByteArray) {
        if (sdu.isEmpty() || closed.get()) return
        val head = sdu[0].toInt() and 0xFF
        if ((head and Framing.STREAM_MASK) != STREAM_ID) return
        when (head and Framing.TYPE_MASK) {
            0x00 -> {
                log("rx plaintext handshake frame (${sdu.size}B)")
                if (sdu.size >= 3) rx.trySend(sdu.copyOfRange(2, sdu.size))
            }
            FrameType.DATA.value -> {
                val copy = sdu.copyOf()
                copy[0] = FrameType.DATA.value.toByte()
                rx.trySend(copy)
            }
            FrameType.COMMAND.value -> {
                val code = if (sdu.size > 1) sdu[1].toInt() and 0xFF else -1
                log("rx sub-stream command 0x${code.toString(16)} (${sdu.size}B): ${sdu.toHexString()}")
                if (code in CLOSING_COMMANDS) {
                    closed.set(true)
                    outerLink.substreams = null
                    rx.close()
                }
            }
        }
    }

    private companion object {
        const val STREAM_ID = 1
        val CLOSING_COMMANDS = setOf(
            StreamCommand.LOST.value,
            StreamCommand.REJECTED.value,
            StreamCommand.NO_ROUTE.value,
        )
    }
}
