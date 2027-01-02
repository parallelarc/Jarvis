package com.parallelarc.jarvis.connection

import com.parallelarc.jarvis.jarvis.LensFrame
import com.parallelarc.jarvis.jarvis.LinkNotice
import com.parallelarc.jarvis.jarvis.LiveLens
import java.io.DataInputStream
import java.io.File
import java.security.KeyStore
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class LensServerTest {
    @Test fun routeRequiresBothVirtualAddressAndPort() {
        val addr = byteArrayOf(10, -47, 31, 69)
        assertTrue(LensServer.matches(addr, LensServer.PORT))
        assertFalse(LensServer.matches(addr, 443))
        assertFalse(LensServer.matches(byteArrayOf(127, 0, 0, 1), LensServer.PORT))
    }

    @Test fun pairedSocketServesPageAndUpgradesAtSameOrigin() = exerciseSocket(localeUpdates = false)

    @Test fun localeUpdatesAreOptInAndDoNotReplaceCurrentContent() = exerciseSocket(localeUpdates = true)

    @Test fun bridgeHealthIsOptInAndDoesNotAdvanceThePage() = exerciseSocket(localeUpdates = true, linkUpdates = true)

    private fun exerciseSocket(localeUpdates: Boolean, linkUpdates: Boolean = false) {
        val store = System.getenv("JARVIS_LENS_TEST_STORE")
        assumeTrue(!store.isNullOrBlank())
        val ks = KeyStore.getInstance("PKCS12")
        File(store!!).inputStream().use { ks.load(it, charArrayOf()) }
        val km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        km.init(ks, charArrayOf())
        val tls = SSLContext.getInstance("TLS").apply { init(km.keyManagers, null, null) }
        // Trust the isolated fixture certificate in this client only. Still verify the virtual host.
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(ks) }
        val clientTls = SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
        val lens = LiveLens().apply { enable(true); present(LensFrame("read", "synthetic")) }
        val language = MutableStateFlow(if (localeUpdates) "en" else "zh")
        val server = LensServer(tls, "/test/", "<html lang=\"zh-CN\">fixture</html>", lens, language = language)
        fun open(path: String, headers: String = ""): SSLSocket {
            val client = clientTls.socketFactory.createSocket(
                server.connect(), LensServer.HOST.substringBefore(':'), LensServer.PORT, true,
            ) as SSLSocket
            client.soTimeout = 5000
            client.sslParameters = client.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
            client.outputStream.write(("GET /test/$path HTTP/1.1\r\nHost: ${LensServer.HOST}\r\n$headers\r\n").toByteArray())
            return client
        }
        try {
            open("", "Connection: close\r\n").use {
                val html = it.inputStream.bufferedReader().readText()
                assertTrue(html.startsWith("HTTP/1.1 200"))
                assertTrue(html.contains("fixture"))
                assertTrue(html.contains(if (localeUpdates) "lang=\"en\"" else "lang=\"zh-CN\""))
                assertFalse(html.contains("synthetic"))
            }
            open("", "Connection: close\r\nOrigin: https://unrelated.invalid\r\n").use {
                assertTrue(it.inputStream.bufferedReader().readLine().contains("403"))
            }
            val audio = java.util.concurrent.CopyOnWriteArrayList<String>()
            lens.onWakeAudio = { audio.add(it) }
            val path = "view?wakeAudio=web" + (if (localeUpdates) "&locale=1" else "") + (if (linkUpdates) "&link=1" else "")
            open(path, "Upgrade: websocket\r\nConnection: Upgrade\r\nOrigin: ${LensServer.ORIGIN}\r\n" +
                "Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n").use {
                val input = DataInputStream(it.inputStream.buffered())
                fun header(): String = buildString {
                    while (length < 8192) {
                        val ch = input.readUnsignedByte().toChar()
                        if (ch == '\n') break
                        if (ch != '\r') append(ch)
                    }
                }
                assertTrue(header().contains("101"))
                while (header().isNotEmpty()) { /* consume upgrade headers */ }
                fun send(command: String) {
                    val bytes = command.encodeToByteArray()
                    val mask = byteArrayOf(1, 2, 3, 4)
                    for (i in bytes.indices) bytes[i] = (bytes[i].toInt() xor mask[i % 4].toInt()).toByte()
                    it.outputStream.write(byteArrayOf(-127, (128 + bytes.size).toByte()) + mask + bytes)
                }
                send("ready")
                fun nextFrame(): String {
                    assertEquals(0x81, input.readUnsignedByte())
                    val count = when (val n = input.readUnsignedByte()) {
                        126 -> input.readUnsignedShort()
                        127 -> input.readLong().toInt()
                        else -> n
                    }
                    assertTrue(count in 1..200_000)
                    return ByteArray(count).also(input::readFully).decodeToString()
                }
                if (localeUpdates) assertEquals("""{"locale":"en"}""", nextFrame())
                if (linkUpdates) assertEquals("""{"bridge":"clear"}""", nextFrame())
                assertTrue(nextFrame().contains("synthetic"))
                val initialRevision = lens.frames.value.revision
                for (notice in listOf(LinkNotice.RETRYING, LinkNotice.STALLED, LinkNotice.CLEAR)) {
                    lens.hostNotice.value = notice
                    if (linkUpdates) assertEquals("""{"bridge":"${notice.wire}"}""", nextFrame())
                    assertEquals(initialRevision, lens.frames.value.revision)
                }
                language.value = if (localeUpdates) "zh" else "en"
                if (localeUpdates) assertEquals("""{"locale":"zh"}""", nextFrame())
                assertEquals(initialRevision, lens.frames.value.revision)
                send("ping:0:-1")
                assertEquals("pong", nextFrame())
                send("ping:0:-1")
                val recovered = setOf(nextFrame(), nextFrame())
                assertTrue("pong" in recovered)
                assertTrue(recovered.any { text -> text.contains("synthetic") })
                val revision = lens.frames.value.revision
                send("ping:0:$revision:1")
                assertEquals("pong", nextFrame())
                assertEquals(0, lens.contentVersion.value)
                send("draw:$revision")
                send("ping:0:$revision:1")
                assertEquals("pong", nextFrame())
                assertEquals(1, lens.contentVersion.value)
                repeat(2) {
                    send("ping:0:$revision")
                    assertEquals("pong", nextFrame())
                }
                lens.presentWake("local")
                assertTrue(org.json.JSONObject(nextFrame()).getBoolean("wake"))
                send("wakeAudio:running")
                send("wakeAudio:ignored")
                send("wakeAudio:ended")
                send("ping")
                assertEquals("pong", nextFrame())
                assertEquals(listOf("web", "running", "ended"), audio.toList())
                val interrupts = java.util.concurrent.atomic.AtomicInteger()
                lens.onInterrupt = { interrupts.incrementAndGet(); true }
                lens.present(LensFrame("listen", turn = "active"))
                assertTrue(nextFrame().contains("listen"))
                val listening = lens.frames.value.revision
                send("interrupt:$revision")
                send("interrupt:$listening")
                send("draw:$listening")
                repeat(2) { send("interrupt:$listening") }
                send("ping")
                assertEquals("pong", nextFrame())
                assertEquals(1, interrupts.get())
                val selected = java.util.concurrent.atomic.AtomicInteger()
                lens.onChoice = { selected.addAndGet(it.index + 1); true }
                lens.present(LensFrame("choice", "哪天？", count = 2, turn = "private-turn", options = listOf("今天", "明天")))
                val first = org.json.JSONObject(nextFrame())
                assertEquals("今天", first.getJSONArray("options").getString(0))
                assertFalse(first.toString().contains("private-turn"))
                val firstRevision = first.getLong("revision")
                send("draw:$firstRevision")
                send("next:$firstRevision")
                val second = org.json.JSONObject(nextFrame())
                assertEquals(1, second.getInt("index"))
                val secondRevision = second.getLong("revision")
                send("draw:$secondRevision")
                send("select:$firstRevision")
                repeat(2) { send("select:$secondRevision") }
                send("ping")
                assertEquals("pong", nextFrame())
                assertEquals(2, selected.get())
                val photo = com.parallelarc.jarvis.jarvis.JarvisChatImage("unshared.jpg", ref = "图1234567890ab")
                val pending = kotlinx.coroutines.CompletableDeferred<String>()
                lens.preview = { _, _ -> pending.await() }
                lens.present(LensFrame("read", "图注", turn = "private", visual =
                    com.parallelarc.jarvis.jarvis.LensVisual(caption = "图注", image = photo)))
                val placeholder = org.json.JSONObject(nextFrame())
                assertTrue(placeholder.getJSONObject("visual").getBoolean("loading"))
                assertFalse(placeholder.toString().contains("unshared"))
                if (localeUpdates) {
                    language.value = "en"
                    assertEquals("""{"locale":"en"}""", nextFrame())
                    assertEquals(placeholder.getLong("revision"), lens.frames.value.revision)
                    assertFalse(pending.isCompleted)
                }
                lens.present(LensFrame("read", "另一页"))
                assertTrue(nextFrame().contains("另一页"))
                pending.complete("stale")
                send("ping")
                assertEquals("pong", nextFrame())
                // The inbound command limit must not truncate an outbound image.
                val picture = "a".repeat(100_000)
                val ack = lens.picture(picture)!!
                assertTrue(nextFrame().contains(picture))
                assertFalse(ack.isCompleted)
                assertTrue(lens.active())
            }
        } finally {
            server.close()
        }
    }
}
