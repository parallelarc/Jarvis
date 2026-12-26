package com.parallelarc.jarvis.jarvis

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.SocketException
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneNeuralTtsTest {

    /**
     * Synthesize a structurally valid MPEG audio frame header + deterministic payload bytes for unit testing.
     */
    private fun buildSyntheticMp3Frame(
        versionBits: Int = 2, // 3 = MPEG-1, 2 = MPEG-2, 0 = MPEG-2.5
        layerBits: Int = 1,   // 1 = Layer III
        bitrateIdx: Int = 6,  // MPEG-2 L3 idx 6 = 48 kbps
        srIdx: Int = 1,       // MPEG-2 idx 1 = 24_000 Hz
        padding: Int = 0,
        mono: Boolean = true,
        fillSeed: Int = 0,
    ): ByteArray {
        val b0 = 0xFF
        val b1 = 0xE0 or ((versionBits and 0x03) shl 3) or ((layerBits and 0x03) shl 1) or 0x01
        val b2 = ((bitrateIdx and 0x0F) shl 4) or ((srIdx and 0x03) shl 2) or ((padding and 0x01) shl 1)
        val b3 = if (mono) 0xC4 else 0x04
        val probe = byteArrayOf(b0.toByte(), b1.toByte(), b2.toByte(), b3.toByte())
        val parsed = parseMp3FrameHeader(probe, 0)
        assertNotNull("Synthetic header must be valid", parsed)
        val out = ByteArray(parsed!!.frameBytes)
        System.arraycopy(probe, 0, out, 0, 4)
        for (i in 4 until out.size) {
            // Avoid accidental 0xFF sync bytes inside payload when testing garbage resync
            out[i] = ((fillSeed + i * 17) and 0x7F).toByte()
        }
        return out
    }

    private fun buildId3v2Tag(payloadSize: Int, withFooter: Boolean = false): ByteArray {
        val flags = if (withFooter) 0x10 else 0x00
        val total = 10 + payloadSize + (if (withFooter) 10 else 0)
        val out = ByteArray(total)
        out[0] = 'I'.code.toByte()
        out[1] = 'D'.code.toByte()
        out[2] = '3'.code.toByte()
        out[3] = 4 // ID3v2.4
        out[4] = 0
        out[5] = flags.toByte()
        out[6] = ((payloadSize ushr 21) and 0x7F).toByte()
        out[7] = ((payloadSize ushr 14) and 0x7F).toByte()
        out[8] = ((payloadSize ushr 7) and 0x7F).toByte()
        out[9] = (payloadSize and 0x7F).toByte()
        for (i in 10 until total) out[i] = (0x20 + (i % 40)).toByte()
        return out
    }

    @Test
    fun parsesMpeg1Mpeg2AndMpeg25Layer3HeadersAccurately() {
        // 1. Edge ReadAloud default: MPEG-2 Layer III, 24kHz, 48kbps, mono -> 576 samples, 144 bytes (145 padded)
        val edgeFrame = buildSyntheticMp3Frame(versionBits = 2, layerBits = 1, bitrateIdx = 6, srIdx = 1, padding = 0, mono = true)
        assertEquals(144, edgeFrame.size)
        val hEdge = parseMp3FrameHeader(edgeFrame, 0)!!
        assertEquals(24_000, hEdge.sampleRate)
        assertEquals(48, hEdge.bitrateKbps)
        assertEquals(576, hEdge.samplesPerFrame)
        assertEquals(144, hEdge.frameBytes)
        assertEquals(1, hEdge.channels)

        val edgePadded = buildSyntheticMp3Frame(versionBits = 2, layerBits = 1, bitrateIdx = 6, srIdx = 1, padding = 1, mono = true)
        assertEquals(145, edgePadded.size)

        // 2. MPEG-1 Layer III, 44.1kHz, 128kbps, stereo -> 1152 samples, 417 bytes (418 padded)
        val mpeg1 = buildSyntheticMp3Frame(versionBits = 3, layerBits = 1, bitrateIdx = 9, srIdx = 0, padding = 0, mono = false)
        val h1 = parseMp3FrameHeader(mpeg1, 0)!!
        assertEquals(44_100, h1.sampleRate)
        assertEquals(128, h1.bitrateKbps)
        assertEquals(1152, h1.samplesPerFrame)
        assertEquals(417, h1.frameBytes)
        assertEquals(2, h1.channels)

        // 3. MPEG-2.5 Layer III, 12kHz, 24kbps, mono -> 576 samples, 144 bytes
        val mpeg25 = buildSyntheticMp3Frame(versionBits = 0, layerBits = 1, bitrateIdx = 3, srIdx = 1, padding = 0, mono = true)
        val h25 = parseMp3FrameHeader(mpeg25, 0)!!
        assertEquals(12_000, h25.sampleRate)
        assertEquals(24, h25.bitrateKbps)
        assertEquals(576, h25.samplesPerFrame)
        assertEquals(144, h25.frameBytes)

        // Rejects invalid / reserved headers
        assertNull(parseMp3FrameHeader(byteArrayOf(0x00, 0x00, 0x00, 0x00), 0))
        assertNull(parseMp3FrameHeader(byteArrayOf(0xFF.toByte(), 0xE8.toByte(), 0x64, 0xC4.toByte()), 0)) // versionBits=01 reserved
        assertNull(parseMp3FrameHeader(byteArrayOf(0xFF.toByte(), 0xF1.toByte(), 0x64, 0xC4.toByte()), 0)) // layerBits=00 reserved
        assertNull(parseMp3FrameHeader(byteArrayOf(0xFF.toByte(), 0xF3.toByte(), 0xF4.toByte(), 0xC4.toByte()), 0)) // bitrateIdx=15 invalid
        assertNull(parseMp3FrameHeader(byteArrayOf(0xFF.toByte(), 0xF3.toByte(), 0x6C, 0xC4.toByte()), 0)) // srIdx=3 invalid
    }

    @Test
    fun assemblerAlignsFramesAcrossArbitraryChunkSplitsWithoutSplittingAnyFrame() {
        val rawFrames = (0 until 15).map { i ->
            buildSyntheticMp3Frame(padding = i % 2, fillSeed = i + 1)
        }
        val expectedBytes = ByteArrayOutputStream().apply { rawFrames.forEach(::write) }.toByteArray()

        for (chunkSize in listOf(1, 3, 19, 73, 144, 500, 4096)) {
            val assembler = Mp3FrameAssembler()
            val reconstructed = ByteArrayOutputStream()
            var totalFrames = 0
            var totalSamples = 0

            var offset = 0
            while (offset < expectedBytes.size) {
                val end = minOf(expectedBytes.size, offset + chunkSize)
                assembler.append(expectedBytes, offset, end - offset)
                offset = end
                while (assembler.hasReadyBatch(maxBytes = 600, eos = false)) {
                    val batch = assembler.pollBatch(maxBytes = 600, maxFrames = 4, eos = false)!!
                    assertTrue("Batch must hold 1..4 frames", batch.frameCount in 1..4)
                    assertEquals(24_000, batch.sampleRate)
                    // Every batch must start on a valid MPEG frame sync header and unpack into exact complete frames
                    var cur = 0
                    var counted = 0
                    while (cur < batch.bytes.size) {
                        val h = parseMp3FrameHeader(batch.bytes, cur)
                        assertNotNull("ChunkSize=$chunkSize produced misaligned buffer at $cur", h)
                        cur += h!!.frameBytes
                        counted++
                    }
                    assertEquals(batch.bytes.size, cur)
                    assertEquals(batch.frameCount, counted)
                    reconstructed.write(batch.bytes)
                    totalFrames += batch.frameCount
                    totalSamples += batch.totalSamples
                }
            }

            while (assembler.hasReadyBatch(maxBytes = 600, eos = true)) {
                val batch = assembler.pollBatch(maxBytes = 600, maxFrames = 4, eos = true)!!
                reconstructed.write(batch.bytes)
                totalFrames += batch.frameCount
                totalSamples += batch.totalSamples
            }

            assertEquals("chunkSize=$chunkSize frame count", 15, totalFrames)
            assertEquals("chunkSize=$chunkSize total samples", 15 * 576, totalSamples)
            assertArrayEquals("chunkSize=$chunkSize exact bytes", expectedBytes, reconstructed.toByteArray())
            assertEquals(0, assembler.bufferedBytes)
        }
    }

    @Test
    fun assemblerSkipsId3v2ResyncsPastFalseSyncGarbageAndDropsTruncatedTail() {
        val id3v2 = buildId3v2Tag(payloadSize = 211, withFooter = true)
        // Stray garbage containing a false 0xFF 0xF3 sync byte whose "next boundary" does NOT land on a valid frame
        val garbage = byteArrayOf(0x13, 0x37, 0xFF.toByte(), 0xF3.toByte(), 0x64, 0xC4.toByte(), 0x22, 0x44, 0x55)
        val f0 = buildSyntheticMp3Frame(padding = 0, fillSeed = 10)
        val f1 = buildSyntheticMp3Frame(padding = 1, fillSeed = 20)
        val f2 = buildSyntheticMp3Frame(padding = 0, fillSeed = 30)
        val id3v1 = ByteArray(128).also {
            it[0] = 'T'.code.toByte()
            it[1] = 'A'.code.toByte()
            it[2] = 'G'.code.toByte()
        }
        val truncatedTail = f0.copyOfRange(0, 61) // incomplete half-frame at end

        val stream = ByteArrayOutputStream().apply {
            write(id3v2)
            write(garbage)
            write(f0)
            write(f1)
            write(f2)
            write(id3v1)
            write(truncatedTail)
        }.toByteArray()

        val assembler = Mp3FrameAssembler()
        val out = ByteArrayOutputStream()
        var frames = 0
        // Feed byte-by-byte to stress partial ID3v2 prefix, garbage lookahead, and EOS cleanup
        for (b in stream) {
            assembler.append(byteArrayOf(b))
            while (assembler.hasReadyBatch(eos = false)) {
                val batch = assembler.pollBatch(eos = false)!!
                out.write(batch.bytes)
                frames += batch.frameCount
            }
        }
        while (assembler.hasReadyBatch(eos = true)) {
            val batch = assembler.pollBatch(eos = true)!!
            out.write(batch.bytes)
            frames += batch.frameCount
        }

        val expectedClean = ByteArrayOutputStream().apply {
            write(f0)
            write(f1)
            write(f2)
        }.toByteArray()
        assertEquals(3, frames)
        assertArrayEquals(expectedClean, out.toByteArray())
        assertEquals(0, assembler.bufferedBytes)
    }

    @Test
    fun clauseSpeakerReportsAllClauseErrorsWhenZeroBytesProduced() = runBlocking {
        val reported = CopyOnWriteArrayList<Pair<Int, String>>()
        val emitted = AtomicInteger(0)
        var finished = false
        val speaker = PhoneClauseSpeaker(
            parentScope = this,
            synthesize = { text, _ ->
                throw IllegalStateException("SYNTH_FAIL_$text")
            },
            onPcm = { emitted.addAndGet(it.size) },
            onClauseError = { clause, err ->
                reported.add(clause.index to (err.message ?: ""))
            },
            onFinished = { finished = true },
        )
        speaker.onClause(PhoneTtsClause(0, "第一句", 0, 3))
        speaker.onClause(PhoneTtsClause(1, "第二句", 3, 6))
        speaker.end()
        withTimeout(3_000L) { while (!finished) delay(10L) }

        assertEquals(0, emitted.get())
        assertEquals(2, reported.size)
        assertTrue(reported.any { it.first == 0 && it.second == "SYNTH_FAIL_第一句" })
        assertTrue(reported.any { it.first == 1 && it.second == "SYNTH_FAIL_第二句" })
    }

    @Test
    fun edgeHttp1ClientBuilderEnforcesHttp11OnlyAlpnProtocol() {
        val client = newEdgeHttp1ClientBuilder().build()
        assertEquals(listOf(Protocol.HTTP_1_1), client.protocols)
        assertEquals(1_350, client.connectTimeoutMillis)
        assertEquals(1_450L, EDGE_FIRST_CHUNK_TIMEOUT_MS)
        assertEquals(120_000L, EDGE_CIRCUIT_BREAKER_MS)
        val req = buildEdgeWebSocketRequest(connId = "0123456789abcdef0123456789abcdef", muid = "ABCDEF")
        assertEquals("no-cache", req.header("Pragma"))
        assertEquals("chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold", req.header("Origin"))
        assertNull("Must not manually request br/zstd without decompression interceptor", req.header("Accept-Encoding"))
        assertFalse(req.url.toString().contains("null"))
        assertEquals("EDGE_WS_HTTP_403", summarizePhoneTtsError(RuntimeException("EDGE_WS_HTTP_403 (ProtocolException)")))
        assertEquals("EDGE_TTS_FIRST_CHUNK_TIMEOUT", summarizePhoneTtsError(RuntimeException("EDGE_TTS_FIRST_CHUNK_TIMEOUT")))
    }

    @Test
    fun deduplicatesProxyCandidatesWhenNoSystemProxyConfigured() {
        val noProxySelector = object : ProxySelector() {
            override fun select(uri: URI?): List<Proxy> = listOf(Proxy.NO_PROXY)
            override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
        }
        assertFalse(hasConfiguredSystemProxy(noProxySelector))
        assertEquals(
            listOf("direct" to "D"),
            selectEdgeCandidateClients("D", "P", hasSystemProxy = false),
        )

        val httpProxySelector = object : ProxySelector() {
            override fun select(uri: URI?): List<Proxy> =
                listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("127.0.0.1", 7890)))
            override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
        }
        assertTrue(hasConfiguredSystemProxy(httpProxySelector))
        assertEquals(
            listOf("sysProxy" to "P", "direct" to "D"),
            selectEdgeCandidateClients("D", "P", hasSystemProxy = true),
        )
    }

    @Test
    fun circuitBreakerTriesDirectOnceOnNoProxyAndSkipsEdgeFor120Seconds() = runBlocking {
        var fakeClockMs = 10_000L
        var cooldownUntilMs = 0L
        val edgeAttempts = ArrayList<String>()
        var offlineCalls = 0
        var edgeShouldSucceed = false
        val emitted = ArrayList<String>()

        suspend fun runClause(label: String) {
            executePhoneTtsRouting(
                preferLocalOffline = false,
                cancelled = AtomicBoolean(false),
                nowMs = { fakeClockMs },
                getCooldownUntilMs = { cooldownUntilMs },
                setCooldownUntilMs = { cooldownUntilMs = it },
                cooldownDurationMs = 120_000L,
                hasSystemProxy = { false },
                directClient = "DIRECT_CLIENT",
                fallbackSystemClient = "SYS_PROXY_CLIENT",
                streamEdgeOnce = { _, tag, onChunk ->
                    edgeAttempts.add("$label:$tag")
                    if (!edgeShouldSucceed) throw SocketException("Connection reset")
                    onChunk("edge-$label".toByteArray(Charsets.US_ASCII))
                },
                synthesizeOffline = {
                    offlineCalls++
                    emitted.add("offline-$label")
                    true
                },
                emitPcm24k = { bytes -> emitted.add(String(bytes, Charsets.US_ASCII)) },
            )
        }

        // Clause 1 at t=10s (no system proxy): tries direct ONLY ONCE (never 4x!), trips 120s breaker, speaks via offline TTS.
        runClause("c1")
        assertEquals(listOf("c1:direct"), edgeAttempts)
        assertEquals(1, offlineCalls)
        assertEquals(130_000L, cooldownUntilMs)
        assertEquals(listOf("offline-c1"), emitted)

        // Clauses 2 & 3 during the 120s cooldown window: 0ms Edge bypass, zero network attempts!
        fakeClockMs = 25_000L
        runClause("c2")
        fakeClockMs = 129_999L
        runClause("c3")
        assertEquals("Must not touch Edge while circuit breaker is open", listOf("c1:direct"), edgeAttempts)
        assertEquals(3, offlineCalls)
        assertEquals(listOf("offline-c1", "offline-c2", "offline-c3"), emitted)

        // At t=130s (120s elapsed): probes direct once again; when network recovers, resets breaker to 0.
        fakeClockMs = 130_000L
        edgeShouldSucceed = true
        runClause("c4")
        assertEquals(listOf("c1:direct", "c4:direct"), edgeAttempts)
        assertEquals(3, offlineCalls)
        assertEquals(0L, cooldownUntilMs)
        assertEquals(listOf("offline-c1", "offline-c2", "offline-c3", "edge-c4"), emitted)
    }

    @Test
    fun partialEdgeAudioIsReportedAsFailureWithoutRepeatingTheStart() = runBlocking {
        var emitted = 0
        val failure = runCatching {
            executePhoneTtsRouting(
                preferLocalOffline = false, cancelled = AtomicBoolean(false),
                nowMs = { 0L }, getCooldownUntilMs = { 0L }, setCooldownUntilMs = {},
                hasSystemProxy = { true },
                directClient = "direct", fallbackSystemClient = "proxy",
                streamEdgeOnce = { _, _, onChunk ->
                    onChunk(byteArrayOf(1, 2))
                    throw SocketException("interrupted stream")
                },
                synthesizeOffline = { error("unexpected replay") },
                emitPcm24k = { emitted++ },
            )
        }.exceptionOrNull()
        assertTrue(failure is SocketException)
        assertEquals(1, emitted)
    }

    @Test
    fun localVoiceFailureDoesNotSendTextToEdge() = runBlocking {
        val failure = runCatching {
            executePhoneTtsRouting(
                preferLocalOffline = true, cancelled = AtomicBoolean(false),
                nowMs = { 0L }, getCooldownUntilMs = { 0L }, setCooldownUntilMs = {},
                hasSystemProxy = { error("unexpected proxy probe") },
                directClient = "direct", fallbackSystemClient = "proxy",
                streamEdgeOnce = { _, _, _ -> error("unexpected network synthesis") },
                synthesizeOffline = { false }, emitPcm24k = {},
            )
        }.exceptionOrNull()
        assertEquals("TTS_LOCAL_UNAVAILABLE", failure?.message)
        assertTrue(summarizePhoneTtsError(failure).contains("中文离线语音包"))
    }

    /**
     * Pure in-memory live integration verification against `speech.platform.bing.com`:
     * proves OkHttp 5.5.0 with `Protocol.HTTP_1_1` + `EdgeReadAloudDrm` completes HTTP 101 WebSocket upgrade,
     * receives real `audio-24khz-48kbitrate-mono-mp3` binary chunks + `Path:turn.end`, and slices clean 24kHz
     * 48kbps MPEG-2 Layer III frames in memory — ZERO AudioTrack / ZERO speaker output (Redline #10).
     */
    @Test
    fun streamsValid24kHzMp3FramesFromEdgeReadAloudOverHttp11InMemory() {
        val client = newEdgeHttp1ClientBuilder(connectTimeoutMs = 4_500L).build()
        val spec = PhoneVoiceCatalog.resolve("xiaoxiao")
        val req = buildEdgeWebSocketRequest()
        val (configFrame, ssmlFrame) = buildEdgeSpeechFrames(
            escapedText = escapeSsmlXml("你好，贾维斯端侧语音合成内存连通性自检通过。"),
            spec = spec,
        )

        val done = CountDownLatch(1)
        val httpCode = AtomicInteger(-1)
        val negotiatedProtocol = AtomicReference<Protocol?>(null)
        val wsFailure = AtomicReference<Throwable?>(null)
        val sawTurnEnd = AtomicReference(false)
        val rawMp3Out = ByteArrayOutputStream()
        val assembler = Mp3FrameAssembler()
        var assembledFrameCount = 0
        var assembledSamples = 0
        var assembledBytes = 0

        val ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                httpCode.set(response.code)
                negotiatedProtocol.set(response.protocol)
                webSocket.send(configFrame)
                webSocket.send(ssmlFrame)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.contains("Path:turn.end")) {
                    sawTurnEnd.set(true)
                    runCatching { webSocket.close(1000, null) }
                    done.countDown()
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val arr = bytes.toByteArray()
                if (arr.size < 2) return
                val hlen = ((arr[0].toInt() and 0xFF) shl 8) or (arr[1].toInt() and 0xFF)
                val bodyOffset = hlen + 2
                if (hlen <= 0 || bodyOffset >= arr.size) return
                val headerAscii = String(arr, 2, hlen, Charsets.ISO_8859_1)
                if (headerAscii.contains("Path:audio")) {
                    val slice = arr.copyOfRange(bodyOffset, arr.size)
                    synchronized(rawMp3Out) {
                        rawMp3Out.write(slice)
                        assembler.append(slice)
                        while (assembler.hasReadyBatch(eos = false)) {
                            val batch = assembler.pollBatch(eos = false) ?: break
                            assertEquals(24_000, batch.sampleRate)
                            assembledFrameCount += batch.frameCount
                            assembledSamples += batch.totalSamples
                            assembledBytes += batch.bytes.size
                        }
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (response != null) httpCode.compareAndSet(-1, response.code)
                wsFailure.compareAndSet(null, t)
                done.countDown()
            }
        })

        try {
            assertTrue("Timed out waiting for Edge ReadAloud turn.end", done.await(15, TimeUnit.SECONDS))
            wsFailure.get()?.let { err ->
                throw AssertionError("Edge ReadAloud HTTP/1.1 WebSocket failed (http=${httpCode.get()}): ${err.message}", err)
            }
            assertEquals(101, httpCode.get())
            assertEquals(Protocol.HTTP_1_1, negotiatedProtocol.get())
            assertTrue("Expected Path:turn.end", sawTurnEnd.get())

            synchronized(rawMp3Out) {
                while (assembler.hasReadyBatch(eos = true)) {
                    val batch = assembler.pollBatch(eos = true) ?: break
                    assertEquals(24_000, batch.sampleRate)
                    assembledFrameCount += batch.frameCount
                    assembledSamples += batch.totalSamples
                    assembledBytes += batch.bytes.size
                }
            }

            val totalRawBytes = rawMp3Out.size()
            assertTrue("Expected > 2000 MP3 bytes, got $totalRawBytes", totalRawBytes > 2_000)
            assertTrue("Expected >= 20 valid 24kHz MPEG-2 L3 frames, got $assembledFrameCount", assembledFrameCount >= 20)
            assertEquals("Every frame in 24kHz MPEG-2 L3 has 576 samples", assembledFrameCount * 576, assembledSamples)
            assertEquals("All raw MP3 bytes must assemble into exact complete MPEG frames", totalRawBytes, assembledBytes)
        } finally {
            if (!sawTurnEnd.get()) {
                runCatching { ws.cancel() }
            }
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }
}
