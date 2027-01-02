package com.parallelarc.jarvis.connection

import com.parallelarc.jarvis.AppLanguage
import com.parallelarc.jarvis.jarvis.LensFrame
import com.parallelarc.jarvis.jarvis.LiveLens
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** No LAN listener. Only TCP streams supplied by the paired Display can reach the loopback HTTP engine. */
internal class LensServer(
    private val tls: SSLContext,
    private val path: String,
    private val page: String,
    private val lens: LiveLens,
    private val measurement: LensCheck? = null,
    private val language: StateFlow<String> = AppLanguage.display,
) {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val slots = Semaphore(6)
    private val allowed = ConcurrentHashMap.newKeySet<Int>()
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val requests = AtomicInteger()
    private val opens = AtomicInteger()
    private val connections = AtomicInteger()
    private val steps = AtomicInteger()
    @Volatile private var seen = "-"
    @Volatile private var failure = "-"
    private val loopback = InetAddress.getByName("127.0.0.1")
    private val http = embeddedServer(CIO, host = loopback.hostAddress!!, port = 0) {
        install(WebSockets) { maxFrameSize = 1024 }
        routing {
            route(path) {
                intercept(ApplicationCallPipeline.Plugins) {
                    val r = call.request
                    if (r.local.remotePort !in allowed || r.headers[HttpHeaders.Host] != HOST ||
                        r.headers[HttpHeaders.Origin]?.let { it != ORIGIN } == true || !lens.enabled
                    ) {
                        call.respond(HttpStatusCode.Forbidden)
                        finish()
                    }
                }
                get {
                    requests.incrementAndGet()
                    call.response.header("Cache-Control", "no-store")
                    call.response.header("Referrer-Policy", "no-referrer")
                    call.response.header("Content-Security-Policy", "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data:; connect-src wss://$HOST; frame-ancestors 'none'")
                    val html = if (language.value == "en") {
                        page.replaceFirst("<html lang=\"zh-CN\">", "<html lang=\"en\">")
                    } else page
                    call.respondText(html, ContentType.Text.Html)
                }
                webSocket("view") {
                    if (call.request.headers[HttpHeaders.Origin] != ORIGIN) return@webSocket
                    val owner = Any()
                    var runId = 0
                    try {
                        if (withTimeoutOrNull(5_000) { (incoming.receiveCatching().getOrNull() as? Frame.Text)?.readText() } != "ready") return@webSocket
                        val pageId = call.request.queryParameters["page"]?.takeIf { it.matches(Regex("[a-f0-9]{32}")) }
                        lens.attach(owner, pageId)
                        val audio = call.request.queryParameters["wakeAudio"]
                        if (audio == "web" || audio == "missing") lens.onWakeAudio(audio)
                        opens.incrementAndGet()
                        runId = measurement?.start() ?: 0
                        val refresh = MutableStateFlow(0)
                        var missing: Long? = null
                        // Legacy pages accept only a complete content frame or pong. A locale
                        // change must not cancel an image download, advance a revision or replay a cue.
                        val labels = if (call.request.queryParameters["locale"] == "1") {
                            launch(start = CoroutineStart.UNDISPATCHED) {
                                language.collect { code ->
                                    if (lens.isOwner(owner)) outgoing.send(Frame.Text(lens.frames.value.localeJson(code)))
                                }
                            }
                        } else null
                        val link = if (call.request.queryParameters["link"] == "1") {
                            launch(start = CoroutineStart.UNDISPATCHED) {
                                lens.hostNotice.collect { notice ->
                                    if (lens.isOwner(owner)) {
                                        outgoing.send(Frame.Text(JSONObject().put("bridge", notice.wire).toString()))
                                    }
                                }
                            }
                        } else null
                        val writer = launch {
                            lens.frames.combine(refresh) { frame, _ -> frame }.collectLatest { f ->
                                if (!lens.isOwner(owner)) return@collectLatest
                                val image = f.visual?.image?.takeIf { it.exists }
                                if (image != null) {
                                    // Emit the caption immediately. A page turn cancels this load, including its HTTP call.
                                    outgoing.send(Frame.Text(f.json(loading = true)))
                                    val preview = withTimeoutOrNull(8_000) { lens.preview(f.turn, image) }
                                    if (lens.isOwner(owner) && lens.frames.value.revision == f.revision) {
                                        outgoing.send(Frame.Text(f.json(preview)))
                                    }
                                } else {
                                    val wake = audio == "web" && lens.takeWakeCue(owner, f.revision)
                                    outgoing.send(Frame.Text(f.json(wake = wake)))
                                }
                            }
                        }
                        try {
                            while (lens.enabled) {
                                val frame = withTimeoutOrNull(6_000) { incoming.receiveCatching().getOrNull() } as? Frame.Text ?: break
                                val input = frame.readText()
                                if (input == "hide") {
                                    lens.detach(owner, hidden = true)
                                    break
                                }
                                if (input == "ping" || input.startsWith("ping:")) {
                                    if (!lens.heartbeat(owner)) break
                                    val fields = input.split(':', limit = 4)
                                    val received = fields.getOrNull(1)?.toIntOrNull()
                                    // A camera overlay can swallow the last draw but leave the socket alive.
                                    // Always re-read through the same writer. Never replay a stale page or input.
                                    val painted = fields.getOrNull(2)?.toLongOrNull()
                                    lens.confirmContent(owner, painted, fields.getOrNull(3)?.toIntOrNull())
                                    val revision = lens.frames.value.revision
                                    if (painted == null || painted == revision) {
                                        missing = null
                                    } else if (missing == revision) {
                                        refresh.value++
                                        missing = null
                                    } else {
                                        missing = revision
                                    }
                                    val sequence = if (runId != 0 && received != null) measurement?.ping(runId, received) ?: 0 else 0
                                    outgoing.send(Frame.Text(if (sequence > 0) "pong:$sequence" else "pong"))
                                    continue
                                }
                                if (input.startsWith("wakeAudio:") && audio == "web" && lens.isOwner(owner)) {
                                    val result = input.substringAfter(':')
                                    if (result in setOf("running", "ended", "blocked", "failed", "stalled")) {
                                        lens.onWakeAudio(result)
                                    }
                                    continue
                                }
                                val revision = input.substringAfter(':', "").toLongOrNull() ?: break
                                when (val op = input.substringBefore(':')) {
                                    "draw" -> if (lens.acknowledge(owner, revision)) {
                                        val f = lens.frames.value
                                        if (f.revision == revision) {
                                            val pageNo = if (f.count > 0) "-${f.index + 1}/${f.count}" else ""
                                            seen = "${f.mode}$pageNo-$revision"
                                        }
                                    }
                                    "next", "prev", "interrupt", "select" -> if (lens.step(owner, revision, op)) steps.incrementAndGet()
                                    else -> break
                                }
                            }
                        } finally {
                            labels?.cancel()
                            link?.cancel()
                            writer.cancel()
                        }
                    } finally {
                        measurement?.stop(runId)
                        lens.detach(owner)
                    }
                }
            }
        }
    }.start(wait = false)
    private val port = runBlocking { http.engine.resolvedConnectors().single().port }

    fun status() = "tcp=$connections loads=$requests opens=$opens live=${lens.active()} seen=$seen steps=$steps fault=$failure"

    /** Make a new connected pair and immediately close its ephemeral acceptor, before handing off TCP. */
    fun connect(): Socket {
        check(slots.tryAcquire())
        connections.incrementAndGet()
        try {
            ServerSocket(0, 1, loopback).use { listener ->
                val client = Socket(loopback, listener.localPort)
                try {
                    client.tcpNoDelay = true
                    val peer = listener.accept()
                    if (peer.port != client.localPort) {
                        peer.close()
                        error("Unexpected peer")
                    }
                    sockets.add(peer)
                    scope.launch {
                        try {
                            peer.use { serve(it) }
                        } catch (_: java.net.SocketTimeoutException) {
                            // The browser can leave its HTML connection idle after upgrading a second socket.
                        } catch (_: java.net.SocketException) {
                            // Normal when the paired tunnel closes during a read.
                        } catch (e: Exception) {
                            failure = e.javaClass.simpleName
                        } finally {
                            sockets.remove(peer)
                            slots.release()
                        }
                    }
                    return client
                } catch (e: Exception) {
                    client.close()
                    throw e
                }
            }
        } catch (e: Exception) {
            slots.release()
            throw e
        }
    }

    private suspend fun serve(peer: Socket) {
        val ssl = tls.socketFactory.createSocket(peer, "localhost", peer.port, true) as SSLSocket
        ssl.use {
            ssl.useClientMode = false
            ssl.tcpNoDelay = true
            ssl.soTimeout = 10_000
            ssl.startHandshake()
            failure = "-"
            Socket(loopback, port).use { backend ->
                backend.tcpNoDelay = true
                val source = backend.localPort
                allowed.add(source)
                try {
                    coroutineScope {
                        launch {
                            try {
                                backend.getInputStream().copyTo(ssl.outputStream)
                            } finally {
                                peer.close()
                            }
                        }
                        try {
                            ssl.inputStream.copyTo(backend.getOutputStream())
                        } finally {
                            backend.close()
                        }
                    }
                } finally {
                    allowed.remove(source)
                }
            }
        }
    }

    fun close() {
        sockets.forEach { runCatching { it.close() } }
        scope.cancel()
        http.stop(0, 1000)
    }

    companion object {
        const val PORT = 38449
        // A virtual destination within PhoneInternet, never bound on the device or dialled over Wi-Fi.
        const val HOST = "10-209-31-69.lanip.dev:$PORT"
        const val ORIGIN = "https://$HOST"
        fun matches(address: ByteArray, port: Int) = port == PORT && address.contentEquals(byteArrayOf(10, -47, 31, 69))
    }
}

// Send only the phone's own translated prompts, never a duplicate transcript or a picture.
internal fun LensFrame.localeJson(code: String) = JSONObject().put("locale", code).apply {
    if (hasLocalizedLabels) {
        put("revision", revision).put("text", displayText)
        if (mode == "choice") put("options", org.json.JSONArray(displayOptions))
    }
}.toString()

internal fun LensFrame.json(preview: String? = null, loading: Boolean = false, wake: Boolean = false) = JSONObject()
    .apply { if (wake) put("wake", true) }
    .put("revision", revision).put("mode", mode).put("text", displayText)
    .put("visual", visual?.json(preview)?.apply { if (loading) put("loading", true) })
    .apply { if (mode == "choice") put("options", org.json.JSONArray(displayOptions)) }
    .apply { if (localSelection != null) put("gestureOnly", true) }
    .put("index", index).put("count", count).put("picture", picture).toString()
