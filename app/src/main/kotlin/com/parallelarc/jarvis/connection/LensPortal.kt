package com.parallelarc.jarvis.connection

import android.os.SystemClock
import com.parallelarc.jarvis.log.EventLog
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.Socket
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import javax.inject.Provider
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.WebSocket
import org.json.JSONObject

@Module
@InstallIn(SingletonComponent::class)
interface LensPortalBindings {
    @Binds @IntoSet fun bind(probe: LensPortal): InternetProbe
}

/** Validation can precede the first browser request, so use the registered entry, not the page socket. */
@Singleton
class LensPortal @Inject constructor(
    private val log: EventLog,
    private val paired: PairedLens,
    private val apps: Provider<WebApps>,
) : InternetProbe {
    private val answers = PortalAnswers(SystemClock::elapsedRealtime)
    private val calls = ConcurrentHashMap<String, Probe>()
    private val passed = AtomicInteger()
    private val missed = AtomicInteger()
    @Volatile private var manual = false
    @Volatile private var pagePort = -1
    fun page(url: String?) {
        pagePort = url?.let { runCatching { java.net.URI(it).port }.getOrNull() } ?: -1
    }
    override fun ownsLocalPage(port: Int) = active && port == pagePort
    @Volatile private var bridge: WebSocket? = null
    private fun registered(): Boolean {
        if (!paired.installed) return false
        val entry = paired.url ?: return false
        return apps.get().apps.value.any { it.url == entry }
    }

    val active get() = bridge != null && (manual || registered())

    fun status() = "auto=${registered()} capable=${bridge != null} originOk=$passed missed=$missed"

    // The synthetic Jarvis Lab still has a separate manual switch. It never owns the paired entry.

    fun start(): String {
        if (bridge == null) return "bridge offline"
        manual = true
        return "portal armed"
    }

    fun stop() {
        manual = false
        pagePort = -1
        if (!registered()) calls.values.forEach { it.close() }
    }

    // Only monotonically sampled counters from the synthetic page server, via the DUMP receiver.
    fun sample(counts: String?): String {
        if (!active || counts == null || !counts.matches(Regex("[0-9]{1,7}(,[0-9]{1,7}){8}"))) return "invalid"
        log.add("Lab sample " + counts)
        return "received"
    }

    override fun observeDns(packet: ByteArray) = answers.observe(packet)

    @Synchronized override fun online(ws: WebSocket, supportsPortal: Boolean) {
        bridge?.let { offline(it) }
        if (supportsPortal) bridge = ws
    }

    @Synchronized override fun offline(ws: WebSocket) {
        if (bridge === ws) bridge = null
        calls.values.filter { it.ws === ws }.forEach { it.close() }
    }

    override fun receive(ws: WebSocket, message: JSONObject) {
        val call = calls[message.optString("id")] ?: return
        if (call.ws !== ws) return
        when (message.optString("op")) {
            "ready" -> call.ready.complete(true)
            "reply" -> {
                val data = message.optString("data")
                if (data.length <= 90_000) {
                    runCatching { Base64.getDecoder().decode(data) }.getOrNull()?.let { call.reply.complete(it) }
                }
                call.finish()
            }
            "end" -> call.finish()
        }
    }

    // This runs in PhoneInternet's interruptible IO worker, never on the WS callback thread.
    override fun connect(address: ByteArray, port: Int): Socket? {
        val ws = bridge ?: return null
        if (!answers.matches(address, port) || !active || calls.size >= 4) return null
        val probe = Probe(ws)
        calls[probe.id] = probe
        val started = SystemClock.elapsedRealtime()
        try {
            if (bridge === ws && active && probe.send("open") && probe.ready.get(6, TimeUnit.SECONDS)) {
                passed.incrementAndGet()
                log.add("Lens origin ok family=${address.size} ms=${SystemClock.elapsedRealtime() - started}")
                return probe
            }
        } catch (e: InterruptedException) {
            probe.close()
            throw e
        } catch (_: Exception) {
            // A missing or incompatible hub should leave the ordinary connection available.
        }
        probe.close()
        missed.incrementAndGet()
        log.add("Lens origin unavailable")
        return null
    }

    private inner class Probe(val ws: WebSocket) : Socket() {
        val id = UUID.randomUUID().toString()
        val ready = CompletableFuture<Boolean>()
        val reply = CompletableFuture<ByteArray>()
        private val done = AtomicBoolean()
        private var requested = false

        fun send(op: String) = ws.send(JSONObject().put("type", "lens.portal").put("op", op).put("id", id).toString())

        private val sink = object : ByteArrayOutputStream() {
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (requested || size() + len > 8192) throw IOException("invalid probe")
                super.write(b, off, len)
                val text = toString("US-ASCII")
                if (!text.contains("\r\n\r\n")) return
                val lines = text.split("\r\n")
                val method = lines.first().substringBefore(' ')
                val host = lines.singleOrNull { it.startsWith("Host:", ignoreCase = true) }?.substringAfter(':')?.trim()?.lowercase()
                if (!text.endsWith("\r\n\r\n") || host !in setOf("portal.fb.com", "portal.fb.com:80") ||
                    !lines.first().matches(Regex("(HEAD|GET) / HTTP/1\\.[01]")) || !send(method.lowercase())
                ) throw IOException("unsupported probe")
                requested = true
            }
        }
        override fun getOutputStream() = sink as java.io.OutputStream
        override fun getInputStream(): InputStream = object : InputStream() {
            private val source by lazy { ByteArrayInputStream(reply.get(16, TimeUnit.SECONDS)) }
            override fun read() = source.read()
            override fun read(b: ByteArray, off: Int, len: Int) = source.read(b, off, len)
        }
        override fun shutdownOutput() { if (!requested) close() }
        override fun close() {
            if (finish()) send("close")
        }
        fun finish(): Boolean {
            if (!done.compareAndSet(false, true)) return false
            calls.remove(id, this)
            ready.complete(false)
            reply.complete(ByteArray(0))
            return true
        }
    }
}
