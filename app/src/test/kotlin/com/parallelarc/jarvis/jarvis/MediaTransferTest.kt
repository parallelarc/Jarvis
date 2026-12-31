package com.parallelarc.jarvis.jarvis

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaTransferTest {
    private fun fixture(
        busy: () -> Boolean = { false },
        handle: (HttpExchange) -> Unit,
        test: suspend (MediaTransfer) -> Unit,
    ) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val failed = CompletableDeferred<Throwable>()
        server.createContext("/api/v1/media") { exchange ->
            exchange.use {
                try {
                    assertEquals("command", it.requestHeaders.getFirst("X-Jarvis-Request"))
                    assertEquals("access", it.requestHeaders.getFirst("X-Jarvis-Ticket"))
                    assertEquals("android", it.requestHeaders.getFirst("X-Jarvis-Client"))
                    assertEquals(null, it.requestURI.rawQuery)
                    handle(it)
                } catch (e: Throwable) {
                    failed.complete(e)
                    runCatching { it.sendResponseHeaders(400, -1) }
                }
            }
        }
        server.start()
        try {
            val route = BridgeRoute("http://127.0.0.1:${server.address.port}", OkHttpClient())
            runBlocking {
                try {
                    withTimeout(8_000) { test(MediaTransfer(route, "command", "access", Mutex(), busy) { true }) }
                } finally {
                    if (failed.isCompleted) throw failed.await()
                }
            }
        } finally {
            server.stop(0)
        }
    }

    @Test fun lostAckRetriesOnlyTheOutstandingBlockAndSpeechPausesFurtherWrites() {
        val source = ByteArray(ASSET_CHUNK_BYTES + 1) { (it % 253).toByte() }
        val received = ByteArrayOutputStream()
        val stalled = AtomicBoolean(false)
        val first = CompletableDeferred<Unit>()
        val attempts = AtomicInteger()
        var previous: ByteArray? = null
        var receipt: JSONObject? = null
        fixture(stalled::get, { call ->
            assertEquals("POST", call.requestMethod)
            val data = call.requestBody.readBytes()
            if (call.requestHeaders.getFirst("X-Jarvis-Part") == "done") {
                receipt = JSONObject(data.decodeToString())
            } else {
                val offset = call.requestHeaders.getFirst("X-Jarvis-Offset").toInt()
                assertEquals("application/octet-stream", call.requestHeaders.getFirst("Content-Type"))
                when (attempts.incrementAndGet()) {
                    1 -> {
                        received.write(data)
                        stalled.set(true)
                        first.complete(Unit)
                    }
                    2 -> {
                        assertEquals(received.size(), offset)
                        previous = data
                        // Read the entire block, then drop the response before its acknowledgement.
                        return@fixture
                    }
                    else -> {
                        assertEquals(received.size(), offset)
                        previous?.let { assertArrayEquals(it, data) }
                        previous = null
                        received.write(data)
                    }
                }
            }
            call.sendResponseHeaders(200, -1)
        }) { media ->
            kotlinx.coroutines.coroutineScope {
                val result = async { media.images(JSONObject().put("ok", true).put("jpegBytes", source)) }
                first.await()
                delay(250)
                assertEquals(1, attempts.get())
                stalled.set(false)
                result.await()
            }
            assertTrue(attempts.get() >= 3)
            assertArrayEquals(source, received.toByteArray())
            assertEquals(source.size, receipt!!.getInt("bytes"))
            assertFalse(receipt!!.has("jpegBytes"))
            assertFalse(receipt!!.has("jpegBase64"))
        }
    }

    @Test fun typicalPhotoRetriesOneWholeBlockWithAnUnchangedReceipt() {
        val image = ByteArray(287_124) { (it % 251).toByte() }
        val parts = mutableListOf<String>()
        fixture(handle = { call ->
            val part = call.requestHeaders.getFirst("X-Jarvis-Part")
            parts.add(part)
            val data = call.requestBody.readBytes()
            assertEquals("0", call.requestHeaders.getFirst("X-Jarvis-Offset"))
            if (part == "done") {
                val receipt = JSONObject(data.decodeToString())
                assertEquals(image.size, receipt.getInt("bytes"))
                val digest = java.security.MessageDigest.getInstance("SHA-256").digest(image)
                assertEquals(digest.joinToString("") { "%02x".format(it) }, receipt.getString("sha256"))
            } else {
                assertArrayEquals(image, data)
                if (parts.size == 1) return@fixture
            }
            call.sendResponseHeaders(200, -1)
        }) { media ->
            media.images(JSONObject().put("jpegBytes", image))
            assertEquals(listOf("0", "0", "done"), parts)
        }
    }

    @Test fun framesAreIndependentAndOnlyDigestsAreInTheReceipt() {
        val images = listOf(ByteArray(800) { 1 }, ByteArray(700) { 2 })
        val seen = mutableListOf<Int>()
        fixture(handle = { call ->
            val part = call.requestHeaders.getFirst("X-Jarvis-Part")
            val data = call.requestBody.readBytes()
            if (part == "done") {
                val frames = JSONObject(data.decodeToString()).getJSONArray("frames")
                assertEquals(2, frames.length())
                for (i in images.indices) {
                    assertFalse(frames.getJSONObject(i).has("jpegBytes"))
                    assertEquals(64, frames.getJSONObject(i).getString("sha256").length)
                }
            } else {
                seen.add(part.toInt())
                assertArrayEquals(images[part.toInt()], data)
            }
            call.sendResponseHeaders(200, -1)
        }) { media ->
            val frames = JSONArray()
            images.forEach { frames.put(JSONObject().put("jpegBytes", it)) }
            media.images(JSONObject().put("frames", frames))
            assertEquals(listOf(0, 1), seen)
        }
    }

    @Test fun displayDownloadsResumeAtTheNextOffset() {
        val raw = ByteArray(ASSET_CHUNK_BYTES + 1) { (it % 251).toByte() }
        fixture(handle = { call ->
            assertEquals("GET", call.requestMethod)
            val offset = call.requestHeaders.getFirst("X-Jarvis-Offset").toInt()
            val size = minOf(ASSET_CHUNK_BYTES, raw.size - offset)
            call.sendResponseHeaders(200, size.toLong())
            call.responseBody.write(raw, offset, size)
        }) { media ->
            assertArrayEquals(raw, media.download(raw.size))
        }
    }

    @Test fun permanentFailuresReportOnlySafeCodes() {
        for ((status, code) in listOf(401 to "MEDIA_AUTH_FAILED", 409 to "MEDIA_RECEIPT_REJECTED", 413 to "MEDIA_BLOCK_TOO_LARGE")) {
            fixture(handle = { it.sendResponseHeaders(status, -1) }) { media ->
                val error = runCatching { media.finish(JSONObject()) }.exceptionOrNull()
                assertEquals(code, (error as MediaFailure).code)
            }
        }
    }

    @Test fun expiredTicketStopsImmediatelyWithoutChangingDestination() {
        val attempts = AtomicInteger()
        fixture(handle = {
            attempts.incrementAndGet()
            it.sendResponseHeaders(404, -1)
        }) { media ->
            val failure = runCatching { media.file(byteArrayOf(1).inputStream(), JSONObject()) }.exceptionOrNull()
            assertEquals("MEDIA_SESSION_INVALID", (failure as MediaFailure).code)
            assertEquals(1, attempts.get())
        }
    }
}
