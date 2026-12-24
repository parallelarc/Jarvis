package com.macedonga.visor.band

import android.content.Context
import android.util.Base64
import android.util.Log
import com.macedonga.visor.core.assistant.Assistant
import com.macedonga.visor.core.connection.CAMERA_PHOTO_STARTED
import com.macedonga.visor.core.connection.CAMERA_PREVIEW_PHOTO_STARTED
import com.macedonga.visor.core.connection.GlassesConnection
import com.macedonga.visor.core.connection.GlassesLink
import com.macedonga.visor.core.connection.PrompterLook
import com.macedonga.visor.core.connection.Teleprompter
import com.macedonga.visor.core.connection.isDisplayBuild
import com.macedonga.visor.core.connection.productId
import com.macedonga.visor.core.identity.ConstellationManifest
import com.macedonga.visor.core.identity.ConstellationTrustExchange
import com.macedonga.visor.core.identity.IdentityStore
import com.macedonga.visor.core.identity.KeystoreSealer
import com.macedonga.visor.core.identity.keyHint
import com.macedonga.visor.core.identity.keyHintMatches
import com.macedonga.visor.core.protocol.Band
import com.macedonga.visor.core.protocol.BtPeer
import com.macedonga.visor.core.protocol.CamControl
import com.macedonga.visor.core.protocol.Ecdh
import com.macedonga.visor.core.protocol.FrameType
import com.macedonga.visor.core.protocol.Framing
import com.macedonga.visor.core.protocol.HandshakeBinding
import com.macedonga.visor.core.protocol.IdentityMsgType
import com.macedonga.visor.core.protocol.IdentityStatus
import com.macedonga.visor.core.protocol.RESIGN_PROVISIONING_CAPABILITIES
import com.macedonga.visor.core.protocol.ServiceId
import com.macedonga.visor.core.protocol.StreamCommand
import com.macedonga.visor.core.protocol.Wire
import com.macedonga.visor.core.session.DataXConnection
import com.macedonga.visor.core.session.DataXMessage
import com.macedonga.visor.core.session.GlassesSession
import com.macedonga.visor.core.session.LinkState
import com.macedonga.visor.core.session.LinkStateChanged
import com.macedonga.visor.core.session.ProtocolError
import com.macedonga.visor.core.session.Responder
import com.macedonga.visor.core.session.SecureLink
import com.macedonga.visor.core.session.SessionCommand
import com.macedonga.visor.core.session.TrustExchange
import com.macedonga.visor.core.session.TrustResult
import com.macedonga.visor.core.settings.GlassesSettings
import com.macedonga.visor.core.settings.asBool
import com.macedonga.visor.core.transport.Transport
import com.macedonga.visor.core.transport.TransportClosedException
import com.macedonga.visor.dat.ManifestSync
import com.macedonga.visor.dat.Manifests
import com.macedonga.visor.dat.ToolkitPair
import com.macedonga.visor.dat.ToolkitStore
import com.macedonga.visor.log.EventLog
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
    val labelZh: String,
    val finger: Int,
    val action: Int,
    val derived: Int,
    val holdMs: Long = 0L,
    val kind: Kind = Kind.SWIPE,
) {
    WAKE("wake", "唤醒/休眠屏幕", finger = 3, action = 4, derived = 2, kind = Kind.DOUBLE_PINCH),
    APPS("apps", "打开应用抽屉", finger = 3, action = 1, derived = 3, holdMs = 140L, kind = Kind.HOLD_PINCH),
    SELECT("select", "确认 (单击)", finger = 2, action = 3, derived = 1, kind = Kind.SINGLE_PINCH),
    BACK("back", "返回", finger = 3, action = 3, derived = 1, kind = Kind.SINGLE_PINCH),
    SCROLL_UP("scroll_up", "上滑", finger = 1, action = 6, derived = 5, kind = Kind.SWIPE),
    SCROLL_DOWN("scroll_down", "下滑", finger = 1, action = 7, derived = 6, kind = Kind.SWIPE),
    SCROLL_LEFT("scroll_left", "左滑", finger = 1, action = 8, derived = 7, kind = Kind.SWIPE),
    SCROLL_RIGHT("scroll_right", "右滑", finger = 1, action = 9, derived = 8, kind = Kind.SWIPE),
    ASSISTANT("assistant", "唤醒机内助手", finger = 2, action = 4, derived = 2, kind = Kind.DOUBLE_PINCH),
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

data class VirtualBandState(
    val enabled: Boolean = false,
    val manifestInstalled: Boolean = false,
    val linkState: LinkState = LinkState.DISCONNECTED,
    val gesturesSubscribed: Boolean = false,
    val sentCount: Int = 0,
    val ackCount: Int = 0,
    val lastGesture: String = "",
    val lastNote: String = "",
) {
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
                            lastNote = if (it.enabled) "等待眼镜蓝牙重连…" else "",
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
            note("请先展开并戴上眼镜，等待蓝牙连接就绪")
            return Result.failure(IllegalStateException("眼镜蓝牙未连接"))
        }
        val build = gs.info?.build.orEmpty()
        if (!isDisplayBuild(build)) {
            return Result.failure(IllegalStateException("当前眼镜不是 Meta Ray-Ban Display"))
        }
        if (session != null && _state.value.ready) {
            return Result.success(_state.value)
        }

        val serial = gs.info?.serial ?: connection.pair.value
            ?: return Result.failure(IllegalStateException("未读取到眼镜序列号"))
        val address = (gs.target?.link as? GlassesLink.Bluetooth)?.address
            ?: return Result.failure(IllegalStateException("未读取到眼镜蓝牙地址"))

        prefs.edit().putBoolean("enabled", true).apply()
        _state.update { it.copy(enabled = true, linkState = LinkState.CONNECTING, lastNote = "正在同步虚拟手环信任清单…") }
        val pair = ensureInManifest(serial, address, build).getOrElse { err ->
            lastFailedConnectAtMs = SystemClock.elapsedRealtime()
            note("清单签名失败: ${err.message}")
            _state.update { it.copy(linkState = LinkState.DISCONNECTED) }
            return Result.failure(err)
        }
        activePair = pair
        _state.update { it.copy(manifestInstalled = true, lastNote = "正在建立虚拟手环子流…") }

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
            note("虚拟手环已连接就绪")
            Result.success(_state.value)
        } else {
            lastFailedConnectAtMs = SystemClock.elapsedRealtime()
            val mount = connection.state.value.device?.mount
            val tip = if (mount != "DON") "请将眼镜戴到头上（佩戴传感器激活后眼镜才会连接手环），再点连接" else "眼镜暂未完成子流握手（点击连接手环可重试）"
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
                                _state.update { it.copy(linkState = LinkState.READY, lastNote = "虚拟手环已连接") }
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
                                    if (wasReady) note("虚拟手环连接已断开，点击可重新连接")
                                }
                            }
                            else -> _state.update { it.copy(linkState = ev.state) }
                        }
                    }
                    is ProtocolError -> logBoth("protocol: ${ev.detail}")
                    is com.macedonga.visor.core.session.ServiceData ->
                        logBoth("rx svc${ev.serviceId} type=0x${ev.messageType.toString(16)} (${ev.payload.size}B)")
                    is com.macedonga.visor.core.session.DataXError ->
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
                lastNote = "虚拟手环已关闭",
            )
        }
    }

    /** Inject a single gesture (or sequence) into the Display over `svc52822`. */
    suspend fun sendGesture(gesture: VirtualGesture, repeatCount: Int = 1): Result<JSONObject> {
        if (!_state.value.ready) {
            val sinceFail = SystemClock.elapsedRealtime() - lastFailedConnectAtMs
            if (inFlightConnect?.isActive == true || sinceFail >= GESTURE_RECONNECT_COOLDOWN_MS) {
                val conn = connect()
                if (conn.isFailure) return Result.failure(conn.exceptionOrNull() ?: IllegalStateException("VIRTUAL_BAND_CONNECT_FAILED"))
            } else {
                return Result.failure(IllegalStateException(_state.value.lastNote.ifBlank { "虚拟手环未连接，请戴好眼镜后点击「连接手环」" }))
            }
        }
        val activeSession = session
        if (activeSession == null || !_state.value.ready) {
            return Result.failure(IllegalStateException(_state.value.lastNote.ifBlank { "虚拟手环未就绪，请佩戴眼镜后点击重连" }))
        }
        if (gestureStreamChannel == null && bandReplyChannel == null) {
            withTimeoutOrNull(1_500L) {
                while (gestureStreamChannel == null && bandReplyChannel == null && _state.value.ready) {
                    delay(40L)
                }
            }
        }
        if (gestureStreamChannel == null && bandReplyChannel == null) {
            return Result.failure(IllegalStateException("眼镜尚未打开手环输入通道（请将眼镜戴到头上激活屏幕后再点）"))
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
                        wakeDisplayFromSleep(activeSession)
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
                lastNote = if (wakeOffHead) {
                    "请先戴上眼镜（脱下状态眼镜硬件禁止点亮屏幕）"
                } else {
                    "已发送：${gesture.labelZh}" + if (times > 1) " ×$times" else ""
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
            return Result.failure(IllegalStateException(_state.value.lastNote.ifBlank { "虚拟手环未就绪，请先佩戴眼镜" }))
        }
        if (gestureStreamChannel == null && bandReplyChannel == null) {
            withTimeoutOrNull(1_500L) {
                while (gestureStreamChannel == null && bandReplyChannel == null && _state.value.ready) {
                    delay(40L)
                }
            }
        }
        if (gestureStreamChannel == null && bandReplyChannel == null) {
            return Result.failure(IllegalStateException("眼镜尚未激活手环输入通道（请先将眼镜戴到头上）"))
        }
        if (bandPowerMode == 1L) {
            wakeDisplayFromSleep(activeSession)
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
                lastNote = if (opened) "已打开镜片相机取景器（点「确认」拍照，「返回」退出）" else "已发送打开相机取景器指令",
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
     * Trigger a true native 12MP hardware ISP photo capture via the Virtual Neural Band:
     * 1. If the lens Camera viewfinder is already open, fires `SELECT` (`KEYCODE_DPAD_CENTER` pinch shutter).
     * 2. Otherwise atomically maps `GESTURE_EMG_THUMB_FINGER_SWIPE_LEFT` -> `KEYCODE_CAPTURE_PHOTO` (fallback `KEYCODE_CAPTURE_BUTTON`),
     *    injects `SCROLL_LEFT` over `svc52822`, awaits `svc28` `CAPTURE_PHOTO_STARTED`, and restores `KEYCODE_DPAD_LEFT`.
     * 3. If the glasses require an active viewfinder first, opens the viewfinder, fires `SELECT`, and optionally exits via `BACK`.
     */
    suspend fun triggerNativePhotoShutter(closeViewfinderAfter: Boolean = true): Result<String> = cameraActionMutex.withLock {
        val activeSession = ensureAwakeAndReady().getOrElse { return@withLock Result.failure(it) }

        suspend fun awaitPhotoState(timeoutMs: Long, trigger: suspend () -> Unit): Boolean = coroutineScope {
            val waiter = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeoutOrNull(timeoutMs) {
                    connection.state.map { it.device?.camera }.distinctUntilChanged().drop(1).first { it in PHOTO_CAPTURE_STATES }
                }
            }
            trigger()
            waiter.await() != null
        }

        // Stage 1: Viewfinder already active -> direct index-thumb SELECT pinch shutter
        if (connection.state.value.device?.camera in PREVIEW_STATES) {
            val hit = awaitPhotoState(2_000L) { emitSinglePinch(activeSession, finger = 2) }
            if (hit) {
                if (closeViewfinderAfter) {
                    delay(450L)
                    emitSinglePinch(activeSession, finger = 3)
                }
                _state.update {
                    it.copy(sentCount = it.sentCount + 1, lastGesture = "take_photo", lastNote = "已通过手环取景器触发原生快门")
                }
                logBoth("native photo shutter fired via active viewfinder SELECT")
                return@withLock Result.success("band_viewfinder_select")
            }
        }

        // Stage 2: Direct RLDrive transient keymap override -> VirtualBand swipe trigger -> guaranteed restore
        val gs = settings.get()
        val origLeft = gs.value(KEY_BAND_SWIPE_LEFT) ?: DEFAULT_SWIPE_LEFT
        var touched = false
        var winningMethod: String? = null
        try {
            for ((keycode, tag) in listOf(
                "KEYCODE_CAPTURE_PHOTO" to "band_keycode_capture_photo",
                "KEYCODE_CAPTURE_BUTTON" to "band_keycode_capture_button",
            )) {
                val ok = gs.writeDriveAwait(KEY_BAND_SWIPE_LEFT, keycode)
                if (!ok) continue
                touched = true
                delay(60L)
                val hit = awaitPhotoState(1_500L) { emitSwipeLeft(activeSession) }
                if (hit) {
                    winningMethod = tag
                    break
                }
            }
        } finally {
            if (touched) {
                withContext(NonCancellable) {
                    gs.writeDriveAwait(KEY_BAND_SWIPE_LEFT, origLeft)
                }
            }
        }
        if (winningMethod != null) {
            _state.update {
                it.copy(sentCount = it.sentCount + 1, lastGesture = "take_photo", lastNote = "已通过虚拟手环触发原生硬件快门")
            }
            logBoth("native photo shutter fired via $winningMethod")
            return@withLock Result.success(winningMethod!!)
        }

        // Stage 3: Open lens Camera viewfinder + SELECT pinch shutter + optional BACK exit
        val (opened, openMethod) = openViewfinderLocked(activeSession)
        if (opened) {
            delay(450L)
            val hit = awaitPhotoState(2_200L) { emitSinglePinch(activeSession, finger = 2) }
            if (closeViewfinderAfter) {
                delay(450L)
                emitSinglePinch(activeSession, finger = 3)
            }
            if (hit) {
                _state.update {
                    it.copy(sentCount = it.sentCount + 1, lastGesture = "take_photo", lastNote = "已打开取景器并通过手环触发原生快门")
                }
                logBoth("native photo shutter fired via $openMethod + SELECT")
                return@withLock Result.success("band_open_viewfinder_select")
            }
        }

        val mount = connection.state.value.device?.mount
        val errMsg = if (mount != "DON") "请先戴上眼镜以激活手环原生快门" else "眼镜未响应手环原生快门"
        note(errMsg)
        Result.failure(IllegalStateException(errMsg))
    }

    /**
     * Three-stage Display wake sequence when `bandPowerMode == 1` (`SLEEP/WAKE_ONLY`):
     * 1. Native `svc52822` `GESTURE_EMG_MIDDLE_FINGER_IA` (`finger = 3, action = 13 [ia]`, mapped in firmware to `KEYCODE_WAKEUP`),
     *    plus `action = 10 [wake]`.
     * 2. If still asleep after 240 ms: non-intrusive RLDrive toggle-and-restore on `accessibility_display_daltonizer_enabled`
     *    (which Display's settings service explicitly hooks to wake the display without opening/closing any HUD app).
     * 3. If still asleep after 550 ms: brief `svc28` `APP_TELEPROMPTER` start/stop wake pulse.
     */
    private suspend fun wakeDisplayFromSleep(activeSession: GlassesSession) {
        val mount = connection.state.value.device?.mount
        logBoth("waking Display from sleep (mode=1, mount=$mount): stage 1 -> svc52822 ACTION_IA(13)")
        emitRawGesture(activeSession, finger = 3, action = ACTION_IA)
        delay(20L)
        emitRawGesture(activeSession, finger = 4, action = ACTION_IA)
        delay(20L)
        emitRawGesture(activeSession, finger = 3, action = ACTION_WAKE)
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
        val glassesPub = identities.load(serial)?.devicePublicKey ?: error("未能读取眼镜设备公钥")
        val product = productId(build) ?: error("未知的 Display 型号 ($build)")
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
            ?: error("眼镜未确认 ConstellationManifest 安装")
        if (installed.version != nextVer) {
            error("Manifest 版本不匹配（期望 $nextVer，眼镜持有 ${installed.version}）")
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
            _state.update { it.copy(gesturesSubscribed = true, lastNote = "虚拟手环就绪 · 已激活 HUD 手势") }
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
                    bandPowerMode = reqCfg.varint(6)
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

    private fun note(text: String) {
        logBoth(text)
        _state.update { it.copy(lastNote = text) }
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
