package com.macedonga.visor.core.assistant

import java.net.InetAddress
import java.net.Proxy
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject

/** Only accept numeric RFC 1918 addresses, never DNS names, URL fragments or a public relay. */
fun labPrivateAddress(text: String): Boolean {
    val fields = text.split('.')
    if (fields.size != 4) return false
    val parts = fields.map {
        val n = it.toIntOrNull() ?: return false
        if (n !in 0..255 || n.toString() != it) return false
        n
    }
    return parts[0] == 10 || (parts[0] == 172 && parts[1] in 16..31) ||
        (parts[0] == 192 && parts[1] == 168)
}

private const val HOST = "visor-lab.invalid"
private val usbClient by lazy {
    OkHttpClient.Builder().proxy(Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false)
        .connectTimeout(3, TimeUnit.SECONDS).pingInterval(5, TimeUnit.SECONDS).build()
}

// The same server keeps its certificate when DHCP changes its local address.
// Never disable hostname verification or change the app's global trust store.
private val secureClient by lazy {
    val certificate = CertificateFactory.getInstance("X.509")
        .generateCertificate(Base64.getDecoder().decode(BuildConfig.LAB_CERT).inputStream()) as X509Certificate
    certificate.checkValidity()
    val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null, null)
        setCertificateEntry("lab", certificate)
    }
    val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
    val trust = factory.trustManagers.filterIsInstance<X509TrustManager>().single()
    val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
    usbClient.newBuilder().sslSocketFactory(context.socketFactory, trust).build()
}

private fun clientFor(ip: String): OkHttpClient {
    check(labPrivateAddress(ip)) { "LAN_IP" }
    return secureClient.newBuilder().dns(object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            check(hostname == HOST)
            return listOf(InetAddress.getByName(ip))
        }
    }).build()
}

/** One connection per utterance. No microphone byte is sent until mutual authentication succeeds. */
internal class LabTransport(
    private val ip: String?,
    private val name: String,
    private val key: String = BuildConfig.LAB_KEY,
    private val loopbackPort: Int = 18767,
) : WebSocketListener() {
    private val nonce = UUID.randomUUID().toString()
    val responses = Channel<Any>(150)
    val disconnected = CompletableDeferred<String>()
    private var socket: WebSocket? = null

    override fun onOpen(webSocket: WebSocket, response: Response) {
        if (!webSocket.send("""{"type":"hello","nonce":"$nonce","mode":"$name"}""")) abort("HELLO")
    }

    private fun abort(code: String) {
        disconnected.complete(code)
        responses.close(IllegalStateException(code))
        socket?.cancel()
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        if (text.length > 4096 || !responses.trySend(text).isSuccess) abort("CONTROL")
    }

    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
        if (bytes.size !in 2..4800 || bytes.size % 2 != 0 || !responses.trySend(bytes).isSuccess) abort("DOWNLINK")
    }

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        val code = when {
            ip == null -> "USB"
            t is javax.net.ssl.SSLException -> "TLS"
            else -> "WIFI"
        }
        disconnected.complete(code)
        responses.close(IllegalStateException(code))
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        disconnected.complete("DISCONNECTED")
        responses.close()
        webSocket.close(code, null)
    }

    suspend fun connect(): WebSocket = withTimeout(5000) {
        val client = if (ip == null) usbClient else clientFor(ip)
        val endpoint = if (ip == null) "ws://127.0.0.1:$loopbackPort/p1" else "wss://$HOST:18768/p1"
        val ws = client.newWebSocket(Request.Builder().url(endpoint).build(), this@LabTransport)
        socket = ws
        val challenge = JSONObject(responses.receive() as String)
        val remote = challenge.getString("nonce")
        val expected = labProof(key, "server", name, nonce, remote)
        check(challenge.getString("type") == "challenge" &&
            MessageDigest.isEqual(expected.toByteArray(), challenge.getString("proof").toByteArray())) { "AUTH" }
        val proof = labProof(key, "client", name, nonce, remote)
        check(ws.send("""{"type":"turn.start","proof":"$proof","inHz":16000,"outHz":24000}"""))
        check(JSONObject(responses.receive() as String).getString("type") == "turn.ready") { "AUTH" }
        ws
    }

    fun sentFirst() { socket?.send("""{"type":"playback.started"}""") }
    fun close(success: Boolean) {
        socket?.let { if (success) it.close(1000, null) else it.cancel() }
        responses.cancel()
    }
}
