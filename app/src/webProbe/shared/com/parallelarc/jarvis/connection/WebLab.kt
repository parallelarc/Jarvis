package com.parallelarc.jarvis.connection

import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject

/** Only test cards. A key can change the current card once, never operate the glasses or Codex. */
internal class LabCards {
    private val session = UUID.randomUUID().toString()
    private var revision = 0
    private var index = 0
    private var drawn = false
    private var viewport = "-"
    private var steps = 0
    private var elapsedMs = -1L
    private var sentAt = 0L

    fun status() = "card=$index revision=$revision drawn=$drawn viewport=$viewport steps=$steps rttMs=$elapsedMs"

    fun snapshot(): String {
        drawn = false
        viewport = "-"
        elapsedMs = -1
        revision++
        val shape = when (index) {
            0 -> "<circle cx='120' cy='90' r='76' fill='#29D8FF'/>"
            1 -> "<path d='M120 6 L226 170 H14 Z' fill='#FFCB47'/>"
            else -> "<rect x='42' y='12' width='156' height='156' rx='16' fill='#7BF09B'/>"
        }
        val svg = "<svg xmlns='http://www.w3.org/2000/svg' width='240' height='180'>$shape</svg>"
        val image = Base64.getEncoder().encodeToString(svg.toByteArray())
        sentAt = System.nanoTime()
        return JSONObject().put("type", "state").put("session", session).put("revision", revision)
            .put("title", listOf("青色圆形", "黄色三角形", "绿色方形")[index])
            .put("card", index).put("image", image).toString()
    }

    fun next(direction: Int = 1): String {
        index = (index + 3 + direction) % 3
        return snapshot()
    }

    fun receive(raw: String): String? {
        if (raw.length > 512) return null
        val event = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        when (event.optString("type")) {
            "sync" -> return snapshot()
            "offline" -> {
                drawn = false
                viewport = "-"
                elapsedMs = -1
                return null
            }
        }
        if (event.opt("session") != session || event.opt("revision") != revision) return null
        when (event.optString("type")) {
            "drawn" -> {
                val w = event.opt("width") as? Int ?: return null
                val h = event.opt("height") as? Int ?: return null
                if (drawn || w !in 1..4096 || h !in 1..4096) return null
                drawn = true
                viewport = "${w}x$h"
                elapsedMs = (System.nanoTime() - sentAt) / 1_000_000
            }
            "step" -> {
                val direction = event.opt("direction") as? Int ?: return null
                if (!drawn || direction !in listOf(-1, 1)) return null
                steps++
                return next(direction)
            }
        }
        return null
    }
}

/** Bounded lab connection, created only by the explicit shell start action. */
internal class WebLab {
    private val client = OkHttpClient.Builder().pingInterval(10, TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false).build()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var retry: Job? = null
    private var expiry: Job? = null
    private var socket: WebSocket? = null
    private var request: Request? = null
    private var cards = LabCards()
    private var online = false
    private var backoff = 1L

    @Synchronized fun status() = "running=${request != null} connected=$online ${cards.status()}"

    @Synchronized fun start(url: String): String {
        if (request != null) return "already started"
        val peer = Request.Builder().url(url + "phone").build()
        request = peer
        cards = LabCards()
        backoff = 1
        connect(peer)
        expiry = scope.launch {
            delay(600_000)
            synchronized(this@WebLab) { if (peer === request) stop() }
        }
        return "started"
    }

    @Synchronized fun next(): String {
        if (request == null) return "stopped"
        val state = cards.next()
        if (online) socket?.send(state)
        return cards.status()
    }

    @Synchronized fun stop(): String {
        request = null
        retry?.cancel()
        expiry?.cancel()
        val old = socket
        socket = null
        online = false
        old?.cancel()
        cards = LabCards()
        return "stopped"
    }

    private fun connect(peer: Request) {
        if (peer !== request) return
        socket = client.newWebSocket(peer, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                synchronized(this@WebLab) {
                    if (socket === webSocket) {
                        online = true
                        backoff = 1
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                synchronized(this@WebLab) {
                    if (socket === webSocket) cards.receive(text)?.let { webSocket.send(it) }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                lost(webSocket)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = lost(webSocket)

            private fun lost(ws: WebSocket) {
                synchronized(this@WebLab) {
                    if (socket !== ws) return
                    socket = null
                    online = false
                    cards.receive("""{"type":"offline"}""")
                    val pause = backoff
                    backoff = (backoff * 2).coerceAtMost(8)
                    retry = scope.launch {
                        delay(pause * 1000)
                        synchronized(this@WebLab) { connect(peer) }
                    }
                }
            }
        })
    }
}
