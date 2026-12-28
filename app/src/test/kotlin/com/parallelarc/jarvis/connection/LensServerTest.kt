package com.parallelarc.jarvis.connection

import com.parallelarc.jarvis.jarvis.LensFrame
import com.parallelarc.jarvis.jarvis.LiveLens
import java.io.DataInputStream
import java.io.File
import java.security.KeyStore
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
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

    @Test fun pairedSocketServesPageAndUpgradesAtSameOrigin() {
        val store = System.getenv("JARVIS_LENS_TEST_STORE")
        assumeTrue(!store.isNullOrBlank())
        val ks = KeyStore.getInstance("PKCS12")
        File(store!!).inputStream().use { ks.load(it, charArrayOf()) }
        val km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        km.init(ks, charArrayOf())
        val tls = SSLContext.getInstance("TLS").apply { init(km.keyManagers, null, null) }
        val lens = LiveLens().apply { enable(true); present(LensFrame("read", "synthetic")) }
        val server = LensServer(tls, "/test/", "fixture", lens)
        fun open(path: String, headers: String = ""): SSLSocket {
            val client = SSLContext.getDefault().socketFactory.createSocket(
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
                assertFalse(html.contains("synthetic"))
            }
            open("", "Connection: close\r\nOrigin: https://unrelated.invalid\r\n").use {
                assertTrue(it.inputStream.bufferedReader().readLine().contains("403"))
            }
            open("view", "Upgrade: websocket\r\nConnection: Upgrade\r\nOrigin: ${LensServer.ORIGIN}\r\n" +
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
                // A masked, final text frame containing "ready".
                it.outputStream.write(byteArrayOf(-127, -123, 1, 2, 3, 4, 115, 103, 98, 96, 120))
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
                assertTrue(nextFrame().contains("synthetic"))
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
