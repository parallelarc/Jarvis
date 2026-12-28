package com.parallelarc.jarvis.connection

import android.content.Context
import com.parallelarc.jarvis.core.media.GlassesConfig
import com.parallelarc.jarvis.core.protocol.Wire
import com.parallelarc.jarvis.core.session.DataXConnection
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.json.JSONArray

@Module
@InstallIn(SingletonComponent::class)
interface LabScanBindings {
    @Binds @IntoSet fun messages(transport: LabScanTransport): WebScanMessages
}

/** Only in the experiment APK. Never starts a radio scan or grants access to a web origin. */
@Singleton
class LabScanTransport @Inject constructor(
    @ApplicationContext context: Context,
    private val config: Provider<GlassesConfig>,
) : WebScanMessages {
    private val prefs = context.getSharedPreferences(WEB_PROBE_PREFS, Context.MODE_PRIVATE)
    private var blocked = 0
    private var requests = 0
    private var sent = 0
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var origin: String? = null
    private var cards: LocalCards? = null
    private var expiry: Job? = null
    private var peer: Peer? = null

    private class Peer(val link: DataXConnection, val channel: Int) {
        val output = Channel<ByteArray>(Channel.CONFLATED)
        var sender: Job? = null
        var watcher: Job? = null
    }

    @Synchronized fun start(url: String): String {
        if (cards != null) return "already started"
        if (!approved(url)) return "origin approval required"
        blocked = 0
        requests = 0
        sent = 0
        val live = LocalCards(LabFrames.nonce(url.substringAfter("/lab/").substringBefore('/')))
        origin = url
        cards = live
        expiry = scope.launch {
            delay(600_000)
            synchronized(this@LabScanTransport) { if (cards === live) stop() }
        }
        return "started"
    }

    @Synchronized fun status(): String? = cards?.let { "mode=local running=true connected=${peer != null} requests=$requests sent=$sent blocked=$blocked ${it.status()}" }

    @Synchronized fun next(): String? {
        val live = cards ?: return null
        if (!allowed()) return stop()
        live.next()?.let { peer?.output?.trySend(it) }
        return live.status()
    }

    @Synchronized fun stop(): String {
        detach()
        expiry?.cancel()
        cards = null
        origin = null
        return "stopped"
    }

    // The phone's UI preference alone cannot prove what the glasses actually allow.
    private fun approved(url: String): Boolean {
        if (url != prefs.getString("url", null) || !url.endsWith("/local/")) return false
        val wanted = WebAppBluetooth.originOf(url) ?: return false
        val state = config.get().state.value
        val key = WebAppBluetooth.PARAM
        val reported = state.reported[key] as? String ?: return false
        if (state.values[key] != reported) return false
        return runCatching {
            val entries = JSONArray(reported)
            (0 until entries.length()).any { entries.optString(it) == wanted }
        }.getOrDefault(false)
    }

    private fun allowed() = origin?.let(::approved) == true

    private fun detach() {
        peer?.output?.cancel()
        peer?.sender?.cancel()
        peer?.watcher?.cancel()
        peer = null
        cards?.disconnect()
    }

    @Synchronized override fun closed(channel: Int) {
        if (peer?.channel == channel) detach()
    }

    @Synchronized override fun accept(link: DataXConnection, channel: Int, request: String, filters: List<ByteArray>): Boolean {
        // START does not carry an origin. While a local lab is registered, never delegate
        // unrecognized requests to the phone scanner or the kit's general-purpose channel.
        if (prefs.getString("url", null)?.endsWith("/local/") != true) return false
        val frame = LabFrames.find(filters)
        requests++
        val reply = DataXConnection.mirror(channel)
        suspend fun acknowledge() {
            link.send(reply, Wire.fieldString(1, request), messageType = WebBleScans.MT_START_RESPONSE)
        }
        val live = cards
        if (frame == null || live == null || !live.accepts(frame) || !allowed()) {
            blocked++
            scope.launch { runCatching { acknowledge() } }
            return true
        }
        if (frame.size > LabFrames.PREFIX_SIZE) {
            scope.launch { runCatching { acknowledge() } }
            val active = peer ?: return true
            if (active.link === link) live.event(frame)?.let { active.output.trySend(it) }
            return true
        }
        detach()
        val active = Peer(link, channel)
        peer = active
        active.output.trySend(live.subscribe(frame))
        active.watcher = scope.launch {
            link.awaitGone()
            synchronized(this@LabScanTransport) { if (peer === active) detach() }
        }
        active.sender = scope.launch {
            try {
                acknowledge()
                for (data in active.output) {
                    if (!synchronized(this@LabScanTransport) { peer === active && allowed() }) break
                    link.send(reply, LabFrames.advertisement(request, data), messageType = WebBleScans.MT_ADVERTISEMENT)
                    synchronized(this@LabScanTransport) { if (peer === active) sent++ }
                }
            } catch (_: Exception) {
                // A closing channel cannot receive another frame. Reopening requests a fresh snapshot.
            } finally {
                synchronized(this@LabScanTransport) { if (peer === active) detach() }
            }
        }
        return true
    }
}
