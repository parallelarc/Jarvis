package com.parallelarc.jarvis.connection

import android.content.Context
import android.content.ContentProvider
import com.parallelarc.jarvis.core.connection.GlassesLink
import com.parallelarc.jarvis.core.connection.GlassesTarget
import com.parallelarc.jarvis.core.media.BW_20MHZ
import com.parallelarc.jarvis.core.media.PhoneGroup
import com.parallelarc.jarvis.core.media.MT_LEAVE_ACCESS_POINT
import com.parallelarc.jarvis.core.media.SVC_ATC
import com.parallelarc.jarvis.core.media.joinGlasses
import com.parallelarc.jarvis.core.media.LiveStream
import com.parallelarc.jarvis.core.media.MediaImport
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import com.parallelarc.jarvis.core.connection.GlassesConnection
import com.parallelarc.jarvis.core.media.SVC_HN_SCREENCAST
import com.parallelarc.jarvis.core.media.SVC_HN_SCREENCAST_MANAGER
import com.parallelarc.jarvis.core.media.Screencast
import com.parallelarc.jarvis.core.media.ScreencastFrame
import com.parallelarc.jarvis.core.media.ScreencastPhase
import com.parallelarc.jarvis.core.protocol.Wire
import com.parallelarc.jarvis.core.session.LinkState
import com.parallelarc.jarvis.jarvis.JarvisBridge
import com.parallelarc.jarvis.jarvis.LensImage
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Main probes use the existing link. The separate comparison is opt-in and requires an already enabled flag. */
internal object LensFeed {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    @Volatile private var state = "idle"
    private var header = byteArrayOf()
    private var frames = ByteArrayOutputStream()
    private var last = 0L
    private var count = 0L

    @Synchronized fun start(g: GlassesConnection, screen: Screencast, bridge: JarvisBridge, lens: LensImage,
                            live: LiveStream, imports: MediaImport, wifi: Context?): String {
        if (job?.isCompleted == false || screen.state.value.phase != ScreencastPhase.IDLE) return "already running"
        val link = g.link ?: return "not connected"
        fun valid() = g.link === link && g.state.value.link == LinkState.READY &&
            g.state.value.device?.mount == "DON" && !bridge.state.value.active && !lens.active
        if (!valid() || live.running.value || imports.importing.value) return "busy"
        val target = g.state.value.target ?: return "offline"
        count = 0
        state = "starting"
        job = scope.launch {
            val done = CompletableDeferred<String>()
            var opened = false
            var added = false
            var joined = false
            var group: PhoneGroup? = null
            try {
                if (wifi != null && !g.onWifi) {
                    state = "joining"
                    val phone = PhoneGroup(wifi) {}
                    group = phone
                    phone.create()
                    val result = joinGlasses(g, phone.ssid, phone.passphrase, BW_20MHZ, timeoutMs = 45_000)
                    if (result == null || !result.ok) {
                        state = "join_failed"
                        return@launch
                    }
                    joined = true
                    if (!valid() || g.onWifi) {
                        state = "link_changed"
                        return@launch
                    }
                    val dest = GlassesTarget(GlassesLink.Wifi(checkNotNull(result.address), result.port), target.serial)
                    added = g.addWifi(dest).ok
                    if (!added) {
                        state = "wifi_unavailable"
                        return@launch
                    }
                    state = "opening"
                }
                coroutineScope {
                    val replies = Channel<Pair<Boolean, Long>>(4)
                    val data = launch(start = CoroutineStart.UNDISPATCHED) {
                        g.serviceData.collect { event ->
                            if (event.serviceId == SVC_HN_SCREENCAST_MANAGER) {
                                val m = runCatching { Wire.parse(event.payload) }.getOrNull()
                                if (m != null) replies.trySend((m.varint(1) != 0L) to m.varint(2))
                            }
                        }
                    }
                    val errs = launch(start = CoroutineStart.UNDISPATCHED) {
                        g.errors.collect { e ->
                            if (e.serviceId in setOf(SVC_HN_SCREENCAST_MANAGER, SVC_HN_SCREENCAST) && e.errorId != 0) {
                                done.complete("svc${e.serviceId}-0x${e.errorId.toString(16)}")
                            }
                        }
                    }
                    val incoming = launch(start = CoroutineStart.UNDISPATCHED) {
                        screen.frames.collect { frame -> if (valid() && !done.isCompleted) ingest(frame) }
                    }
                    val guard = launch {
                        while (valid() && !done.isCompleted && !live.running.value && !imports.importing.value) delay(150)
                        done.complete("interrupted")
                    }
                    suspend fun send(service: Int, type: Int, payload: ByteArray) {
                        val ack = CompletableDeferred<Unit>()
                        g.submit { mux ->
                            if (ack.isActive && !done.isCompleted && valid()) {
                                try {
                                    mux.sendOnService(service, type, payload)
                                    ack.complete(Unit)
                                } catch (_: Exception) {
                                    done.complete("send_failed")
                                }
                            }
                        }
                        try {
                            if (withTimeoutOrNull(1500) { ack.await() } == null) done.complete("not_sent")
                        } finally {
                            ack.cancel()
                        }
                    }
                    suspend fun reply(wait: Long): Pair<Boolean, Long>? = withTimeoutOrNull(wait) {
                        while (!done.isCompleted) {
                            val next = withTimeoutOrNull(100) { replies.receive() }
                            if (next != null) return@withTimeoutOrNull next
                        }
                        null
                    }
                    try {
                        opened = true
                        send(SVC_HN_SCREENCAST_MANAGER, 129, byteArrayOf(0))
                        val initial = reply(3000)
                        if (initial?.first == false) done.complete("open_refused_${initial.second}")
                        if (!done.isCompleted) {
                            state = "configuring"
                            val cfg = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
                                .putInt(100_000).putInt(1_000_000).putInt(1).putInt(1).putInt(5).array()
                            send(SVC_HN_SCREENCAST_MANAGER, 1, cfg)
                            val ok = reply(15_000)
                            if (ok?.first != true) done.complete(if (ok == null) "no_reply" else "config_refused_${ok.second}")
                        }
                        if (!done.isCompleted) {
                            state = "streaming"
                            send(SVC_HN_SCREENCAST, 129, byteArrayOf(0))
                        }
                        state = withTimeoutOrNull(120_000) { done.await() } ?: "expired"
                    } finally {
                        done.complete("stopped")
                        data.cancel()
                        errs.cancel()
                        incoming.cancel()
                        guard.cancel()
                    }
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
                state = "stopped"
            } catch (e: Exception) {
                state = "error_" + e.javaClass.simpleName
            } finally {
                clear()
                if (opened && g.link === link && g.state.value.link == LinkState.READY && !state.endsWith("0xc001")) {
                    g.submit { mux ->
                        if (g.link === link) runCatching { mux.sendOnService(SVC_HN_SCREENCAST_MANAGER, 129, byteArrayOf(3)) }
                    }
                }
                withContext(NonCancellable) {
                    if (opened) delay(300)
                    if (added && g.link === link && g.onAddedWifi) runCatching { g.dropWifi() }
                    if (joined && !g.onWifi && g.link === link) {
                        g.submit { mux ->
                            if (g.link === link && !g.onWifi) runCatching { mux.sendOnService(SVC_ATC, MT_LEAVE_ACCESS_POINT, byteArrayOf()) }
                        }
                        delay(120)
                    }
                    runCatching { group?.remove() }
                }
            }
        }
        return "starting"
    }

    // Use the existing mirror on its own connection for a short comparison only.
    @Synchronized fun separate(screen: Screencast): String {
        if (job?.isCompleted == false || screen.state.value.phase != ScreencastPhase.IDLE) return "busy"
        count = 0
        state = "separate_starting"
        job = scope.launch {
            val framesJob = launch(start = CoroutineStart.UNDISPATCHED) {
                screen.frames.collect { ingest(it) }
            }
            try {
                screen.start()
                val result = withTimeoutOrNull(75_000) {
                    screen.state.first { it.phase != ScreencastPhase.STARTING }
                }
                when (result?.phase) {
                    ScreencastPhase.LIVE -> {
                        state = "streaming"
                        withTimeoutOrNull(25_000) { screen.state.first { it.phase != ScreencastPhase.LIVE } }
                        state = "complete"
                    }
                    null -> state = "timeout"
                    else -> state = "separate_${result.fault ?: result.phase}"
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
                state = "stopped"
            } catch (e: Exception) {
                state = "error_" + e.javaClass.simpleName
            } finally {
                framesJob.cancel()
                screen.stop()
                clear()
            }
        }
        return "starting"
    }

    @Synchronized private fun ingest(f: ScreencastFrame) {
        if (f.config) {
            header = f.data
            frames.reset()
            if (!f.key) return
        }
        if (f.key) {
            frames.reset()
            if (!f.config) frames.write(header)
        } else if (frames.size() == 0) return
        if (frames.size() + f.data.size > 1_048_576) {
            frames.reset()
            return
        }
        frames.write(f.data)
        last = SystemClock.elapsedRealtime()
        count++
    }

    @Synchronized private fun clear() {
        header = byteArrayOf()
        frames = ByteArrayOutputStream()
        last = 0L
    }

    @Synchronized fun latest(): ByteArray? = if (job?.isActive == true && state == "streaming" &&
        frames.size() > 0 && SystemClock.elapsedRealtime() - last < 2500) frames.toByteArray() else null

    @Synchronized fun status(): String =
        "feed=$state frames=$count bytes=${frames.size()} age=${if (last > 0L) SystemClock.elapsedRealtime() - last else -1}"

    @Synchronized fun stop(): String {
        job?.cancel()
        clear()
        return "stopping"
    }
}

/** ADB shell can pull one short H.264 group for in-memory decoding. No file or network listener. */
class LensFrameProvider : ContentProvider() {
    override fun onCreate() = true
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (Binder.getCallingUid() != 2000 || mode != "r" || uri.path != "/latest") throw FileNotFoundException()
        val frame = LensFeed.latest() ?: throw FileNotFoundException()
        return openPipeHelper(uri, "video/avc", null, frame) { output, _, _, _, bytes ->
            runCatching { ParcelFileDescriptor.AutoCloseOutputStream(output).use { it.write(bytes) } }
        }
    }
    override fun getType(uri: Uri) = "video/avc"
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
}
