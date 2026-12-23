package com.macedonga.visor.band

import android.content.Context
import android.util.Base64
import com.macedonga.visor.core.connection.GlassesConnection
import com.macedonga.visor.core.connection.GlassesLink
import com.macedonga.visor.core.connection.isDisplayBuild
import com.macedonga.visor.core.connection.productId
import com.macedonga.visor.core.identity.ConstellationManifest
import com.macedonga.visor.core.identity.ConstellationTrustExchange
import com.macedonga.visor.core.identity.IdentityStore
import com.macedonga.visor.core.identity.KeystoreSealer
import com.macedonga.visor.core.identity.keyHint
import com.macedonga.visor.core.protocol.Band
import com.macedonga.visor.core.protocol.BtPeer
import com.macedonga.visor.core.protocol.CamControl
import com.macedonga.visor.core.protocol.Ecdh
import com.macedonga.visor.core.protocol.FrameType
import com.macedonga.visor.core.protocol.Framing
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
import com.macedonga.visor.core.transport.Transport
import com.macedonga.visor.core.transport.TransportClosedException
import com.macedonga.visor.dat.ManifestSync
import com.macedonga.visor.dat.Manifests
import com.macedonga.visor.dat.ToolkitPair
import com.macedonga.visor.dat.ToolkitStore
import com.macedonga.visor.log.EventLog
import dagger.hilt.android.qualifiers.ApplicationContext
import java.security.PrivateKey
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
) {
    WAKE("wake", "唤醒/休眠屏幕", finger = 3, action = 4, derived = 2),
    APPS("apps", "打开应用抽屉", finger = 3, action = 1, derived = 3, holdMs = 140L),
    SELECT("select", "确认 (单击)", finger = 2, action = 3, derived = 1),
    BACK("back", "返回", finger = 3, action = 3, derived = 1),
    SCROLL_UP("scroll_up", "上滑", finger = 1, action = 6, derived = 5),
    SCROLL_DOWN("scroll_down", "下滑", finger = 1, action = 7, derived = 6),
    SCROLL_LEFT("scroll_left", "左滑", finger = 1, action = 8, derived = 7),
    SCROLL_RIGHT("scroll_right", "右滑", finger = 1, action = 9, derived = 8),
    ASSISTANT("assistant", "唤醒机内助手", finger = 2, action = 4, derived = 2),
    ;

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
 * Replaces a broken or absent physical Neural Band on Meta Ray-Ban Display:
 * 1. Signs a virtual band ECDSA P-256 keypair into the Display's ConstellationManifest (`svc10`).
 * 2. Directs the Display's Context Awareness Manager (`svc151 SCOPE_RELAY`) to reach the band over sub-stream 1.
 * 3. Runs a full AirShield + ConstellationTrust (`svc79`) session and answers `svc52822` (`WIRELESS_INPUT`) RPCs.
 * 4. Injects `EmgImu$GestureEvent` packets (`WAKE`, `APPS`, `SELECT`, `BACK`, `SCROLL_*`, `ASSISTANT`) in <10 ms.
 */
@Singleton
class VirtualBand @Inject constructor(
    @ApplicationContext private val context: Context,
    private val connection: GlassesConnection,
    private val identities: IdentityStore,
    private val manifests: Manifests,
    private val manifestSync: ManifestSync,
    private val toolkitStore: ToolkitStore,
    private val log: EventLog,
) {
    private val prefs = context.getSharedPreferences("virtual_band_v1", Context.MODE_PRIVATE)
    private val sealer = KeystoreSealer(alias = "visor.virtual_band")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    private val _state = MutableStateFlow(VirtualBandState(enabled = prefs.getBoolean("enabled", false)))
    val state: StateFlow<VirtualBandState> = _state.asStateFlow()

    private val gestureSeq = AtomicInteger(1)
    @Volatile private var session: GlassesSession? = null
    @Volatile private var sessionJob: Job? = null
    @Volatile private var bandReplyChannel: Int? = null
    @Volatile private var rpcHighByte: Int = 0x0300

    private val keyPair: Pair<PrivateKey, ByteArray> by lazy { loadOrCreateKey() }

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

    /** Ensure the virtual band key is listed in the Display's ConstellationManifest and open sub-stream 1. */
    suspend fun connect(): Result<VirtualBandState> = mutex.withLock {
        val gs = connection.state.value
        if (gs.link != LinkState.READY) {
            return@withLock Result.failure(IllegalStateException("眼镜蓝牙未连接"))
        }
        val build = gs.info?.build.orEmpty()
        if (!isDisplayBuild(build)) {
            return@withLock Result.failure(IllegalStateException("当前眼镜不是 Meta Ray-Ban Display"))
        }
        if (session != null && _state.value.ready) {
            return@withLock Result.success(_state.value)
        }

        val serial = gs.info?.serial ?: connection.pair.value ?: return@withLock Result.failure(IllegalStateException("未读取到眼镜序列号"))
        val address = (gs.target?.link as? GlassesLink.Bluetooth)?.address ?: return@withLock Result.failure(IllegalStateException("未读取到眼镜蓝牙地址"))

        val pair = ensureInManifest(serial, address, build).getOrElse { err ->
            note("清单签名失败: ${err.message}")
            return@withLock Result.failure(err)
        }

        prefs.edit().putBoolean("enabled", true).apply()
        _state.update { it.copy(enabled = true, manifestInstalled = true, linkState = LinkState.CONNECTING, lastNote = "正在握手虚拟手环…") }

        startSubstreamSession(pair)

        val ready = withTimeoutOrNull(12_000L) {
            _state.first { it.linkState == LinkState.READY }
        }
        return@withLock if (ready != null) {
            note("虚拟手环已就绪")
            Result.success(_state.value)
        } else {
            note("等待眼镜接入虚拟手环子流（请确认眼镜处于佩戴状态）")
            Result.success(_state.value)
        }
    }

    suspend fun disconnect() = mutex.withLock {
        prefs.edit().putBoolean("enabled", false).apply()
        tearDownSession()
        _state.update { it.copy(enabled = false, linkState = LinkState.DISCONNECTED, gesturesSubscribed = false, lastNote = "虚拟手环已断开") }
    }

    /** Inject a single gesture (or sequence) into the Display over `svc52822`. */
    suspend fun sendGesture(gesture: VirtualGesture, repeatCount: Int = 1): Result<JSONObject> {
        if (!_state.value.ready) {
            val conn = connect()
            if (conn.isFailure) return Result.failure(conn.exceptionOrNull() ?: IllegalStateException("VIRTUAL_BAND_CONNECT_FAILED"))
        }
        val activeSession = session
        if (activeSession == null || !_state.value.ready) {
            return Result.failure(IllegalStateException("虚拟手环尚未完成子流握手（请戴上眼镜使佩戴传感器激活手环连接后重试）"))
        }
        val times = repeatCount.coerceIn(1, 10)
        repeat(times) { idx ->
            if (idx > 0) delay(110L)
            val seqNum = gestureSeq.getAndIncrement()
            val payload = Wire.fieldVarint(1, seqNum.toLong()) +
                Wire.fieldVarint(3, gesture.finger.toLong()) +
                Wire.fieldVarint(4, gesture.action.toLong()) +
                Wire.fieldVarint(5, gesture.derived.toLong())
            dispatchBandEvent(activeSession, lowType = 13, payload = payload)
            if (gesture.holdMs > 0L) {
                delay(gesture.holdMs)
                val relSeq = gestureSeq.getAndIncrement()
                val releasePayload = Wire.fieldVarint(1, relSeq.toLong()) +
                    Wire.fieldVarint(3, gesture.finger.toLong()) +
                    Wire.fieldVarint(4, 2L) + // RELEASE
                    Wire.fieldVarint(5, 4L)   // BUTTON_RELEASE
                dispatchBandEvent(activeSession, lowType = 13, payload = releasePayload)
            }
        }
        _state.update {
            it.copy(
                sentCount = it.sentCount + times,
                lastGesture = gesture.wireName,
                lastNote = "已发送 ${gesture.labelZh} ×$times",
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

    private fun dispatchBandEvent(activeSession: GlassesSession, lowType: Int, payload: ByteArray) {
        val msgType = rpcHighByte or (lowType and 0xFF)
        activeSession.submit(
            SessionCommand { s ->
                val mux = s.connection ?: return@SessionCommand
                val ch = bandReplyChannel
                if (ch != null) {
                    mux.send(ch, payload, messageType = msgType)
                } else {
                    mux.sendOnService(ServiceId.WIRELESS_INPUT.value, msgType, payload)
                }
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
        log.add("VirtualBand: installed manifest v$nextVer with virtual Neural Band")
        saved
    }

    private suspend fun startSubstreamSession(pair: ToolkitPair) {
        tearDownSession()
        val displayLink = connection.link ?: error("眼镜底层安全链路未就绪")
        val (vPriv, vPub) = keyPair
        val hint = keyHint(vPub)

        // Tell Display's Context Awareness Manager (svc151) & BtPeer (svc41109) to reach this band via phone relay!
        val virtualBleAddr = Wire.fieldVarint(1, 1L) + Wire.fieldBytes(2, byteArrayOf(0x01, 0x00, 0x4D, 0xBA.toByte(), 0x5E, 0xFA.toByte()))
        connection.submit { mux ->
            mux.sendOnService(CamControl.SERVICE, CamControl.OVERRIDE_RULE, CamControl.bandRule(hint, CamControl.SCOPE_RELAY, onBody = true))
            mux.sendOnService(CamControl.SERVICE, CamControl.OVERRIDE_RULE, CamControl.bandRule(hint, CamControl.SCOPE_RELAY, onBody = false))
            mux.sendOnService(BtPeer.SERVICE, BtPeer.SET_PREFERRED_LINK, BtPeer.setPreferredLink(BtPeer.LINK_RELAY, virtualBleAddr, hint))
        }

        val transport = SubstreamOneTransport(displayLink) { msg -> log.add("VirtualBand: $msg") }
        val trust = ConstellationTrustExchange(vPriv, vPub, pair.version, pair.salt)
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

        session = opened
        sessionJob = scope.launch {
            opened.events.collect { ev ->
                when (ev) {
                    is LinkStateChanged -> {
                        _state.update {
                            it.copy(
                                linkState = ev.state,
                                gesturesSubscribed = if (ev.state == LinkState.READY) it.gesturesSubscribed else false,
                            )
                        }
                        log.add("VirtualBand: link state -> ${ev.state}")
                    }
                    is ProtocolError -> {
                        note("协议提示: ${ev.detail}")
                    }
                    else -> Unit
                }
            }
        }
        opened.start(scope)
    }

    private suspend fun handleBandRpc(message: DataXMessage, mux: DataXConnection) {
        val replyCh = DataXConnection.mirror(message.info.channelId)
        bandReplyChannel = replyCh
        val high = message.info.messageType and 0xFF00
        if (high != 0) rpcHighByte = high
        val low = message.info.messageType and 0xFF
        if (low != 0x14) return // Only answer REQUEST (0x14)

        val f = runCatching { Wire.parse(message.payload) }.getOrNull() ?: return
        val reqSeq = f.varint(1)
        var extra = ByteArray(0)

        if (f.has(2)) {
            // BatteryInfoReq -> BatteryInfoResp (field 3) {1: BatteryData {1: 100%, 2: not charging}}
            val batData = Wire.fieldVarint(1, 100L) + Wire.fieldVarint(2, 0L)
            extra += Wire.fieldBytes(3, Wire.fieldBytes(1, batData))
        }
        if (f.has(3)) {
            // DeviceInfoReq -> DeviceInfoResp (field 4) {15: protocol 2}
            extra += Wire.fieldBytes(4, Wire.fieldVarint(15, 2L))
        }
        if (f.has(4)) {
            // StreamControlReq -> Display subscribed to our gesture stream!
            _state.update { it.copy(gesturesSubscribed = true, lastNote = "Display 已订阅虚拟手环手势流") }
            log.add("VirtualBand: Display subscribed to gesture streams")
        }
        if (f.has(5)) {
            // ConfigReq -> ConfigResp (field 6) {10: right wrist (0)}
            extra += Wire.fieldBytes(6, Wire.fieldVarint(10, 0L))
        }
        if (f.has(7)) {
            // OtaReq -> OtaResp (field 8) {2: DeviceInfo {3: 1, 4: 0, 5: [{1: 0, 2: 7202}]}}
            val item = Wire.fieldVarint(1, 0L) + Wire.fieldVarint(2, 7202L)
            val info = Wire.fieldVarint(3, 1L) + Wire.fieldVarint(4, 0L) + Wire.fieldBytes(5, item)
            extra += Wire.fieldBytes(8, Wire.fieldBytes(2, info))
        }
        if (f.has(11)) {
            // GestureAckReq -> Display acknowledged our gesture!
            _state.update { it.copy(ackCount = it.ackCount + 1) }
        }
        if (f.has(17)) {
            // HapticsReq -> HapticsResp (field 18) {1: 1 (played)}
            extra += Wire.fieldBytes(18, Wire.fieldVarint(1, 1L))
        }

        val respBody = Wire.fieldVarint(1, reqSeq) + Wire.fieldVarint(2, Band.OK.toLong()) + extra
        mux.send(replyCh, respBody, messageType = rpcHighByte or Band.RESPONSE)
    }

    private suspend fun tearDownSession() {
        bandReplyChannel = null
        val old = session
        session = null
        sessionJob?.cancel()
        sessionJob = null
        old?.stop()
    }

    private fun note(text: String) {
        log.add("VirtualBand: $text")
        _state.update { it.copy(lastNote = text) }
    }

    private companion object {
        const val BAND_PRODUCT = 1537
        const val VIRTUAL_BLE_ADDR = "FA:5E:BA:4D:00:01"
    }
}

/**
 * In-memory AirShield sub-stream 1 [Transport] piggybacking on the Display's outer [SecureLink].
 *
 * Framing follows `libairshield` / [com.macedonga.visor.core.transport.Sdu]:
 * - Pre-handshake link setup frames cross as sub-stream PLAINTEXT `[0x01][len - 1][bare DataX]`.
 * - Post-handshake encrypted frames cross as sub-stream DATA `[0x41][8B tag][1B blocks][ciphertext]`.
 */
private class SubstreamOneTransport(
    private val outerLink: SecureLink,
    private val log: (String) -> Unit,
) : Transport {
    private val rx = Channel<ByteArray>(Channel.UNLIMITED)
    private val closed = AtomicBoolean(false)
    @Volatile private var encrypted = false

    override suspend fun connect() {
        if (closed.get()) throw TransportClosedException("sub-stream closed")
        encrypted = false
        outerLink.substreams = ::onSubstreamFrame
        val openCmd = if (outerLink.peerAirshieldVersion >= 0x11) StreamCommand.OPEN_TO_ADVERTISE else StreamCommand.OPEN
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
        if (outerLink.substreams != null) outerLink.substreams = null
        rx.close()
    }

    private fun onSubstreamFrame(sdu: ByteArray) {
        if (sdu.isEmpty() || closed.get()) return
        val head = sdu[0].toInt() and 0xFF
        if ((head and Framing.STREAM_MASK) != STREAM_ID) return
        when (head and Framing.TYPE_MASK) {
            0x00 -> {
                // Sub-stream PLAINTEXT handshake frame: [0x01][len - 1][bare DataX]
                if (sdu.size >= 3) rx.trySend(sdu.copyOfRange(2, sdu.size))
            }
            FrameType.DATA.value -> {
                // Sub-stream DATA frame: [0x41][tag+blocks+ct] -> rewrite stream 1 to stream 0 for inner SecureLink
                val copy = sdu.copyOf()
                copy[0] = FrameType.DATA.value.toByte()
                rx.trySend(copy)
            }
            FrameType.COMMAND.value -> {
                val code = if (sdu.size > 1) sdu[1].toInt() and 0xFF else -1
                log("received sub-stream command 0x${code.toString(16)} (${sdu.size}B)")
                if (code in CLOSING_COMMANDS) close()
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
