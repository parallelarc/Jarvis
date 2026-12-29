package com.parallelarc.jarvis.jarvis

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JarvisBridgeTest {
    @Test
    fun videoHistoryDoesNotImplyMissingFilesCanPlay() {
        val labels = videoHistoryLabels(org.json.JSONArray().put(org.json.JSONObject()
            .put("takenAt", 1700000000000L).put("durationMs", 5200).put("exists", false)))
        assertTrue(labels.single().endsWith("5 秒 · 文件不可用"))
        assertTrue(videoHistoryLabels(null).isEmpty())
    }

    @Test
    fun displayRecordingPrefersCompositeAndFallsBackToTheSameCameraOriginal() {
        val dir = kotlin.io.path.createTempDirectory().toFile()
        try {
            fun read(video: Boolean, gallery: () -> java.io.InputStream?) =
                openCaptureSource(dir, video, gallery)?.let { (stream, source) ->
                    stream.use { it.read() } to source
                }
            val original = dir.resolve("original.mp4").apply { writeBytes(byteArrayOf(1)) }
            assertEquals(1 to "original", read(true) { error("ordinary video uses its original") })
            dir.resolve("display.mp4").writeBytes(byteArrayOf(2))
            assertEquals(3 to "gallery", read(true) { byteArrayOf(3).inputStream() })
            assertEquals(1 to "original", read(true) { null })
            assertEquals(1 to "original", read(true) { throw java.io.FileNotFoundException() })
            assertEquals(1 to "original", read(true) { throw SecurityException() })
            assertTrue(original.delete())
            assertNull(read(true) { null })
            assertNull(read(false) { error("never fall back to the gallery for photos") })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun assetChunksPreserveOrderLengthAndWholeFile() = runBlocking {
        val bytes = ByteArray(ASSET_CHUNK_BYTES * 2 + 7) { (it % 251).toByte() }
        val output = java.io.ByteArrayOutputStream()
        val receipt = streamAsset(bytes.inputStream(), org.json.JSONObject()) { offset, data ->
            assertEquals(output.size().toLong(), offset)
            output.write(java.util.Base64.getDecoder().decode(data))
        }
        assertArrayEquals(bytes, output.toByteArray())
        assertEquals(bytes.size.toLong(), receipt.getLong("bytes"))
        assertEquals(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }, receipt.getString("sha256"))
    }

    @Test
    fun capturesAreFilteredBeforePagingAndTiesAreStable() {
        fun item(id: String, type: String, time: Long) = org.json.JSONObject()
            .put("captureId", id).put("type", type).put("takenAt", time)
        val items = listOf(item("end", "VIDEO", 200), item("b", "VIDEO", 100),
            item("a", "VIDEO", 100), item("photo", "PHOTO", 150), item("unknown", "VIDEO", 0))
        val query = org.json.JSONObject().put("mediaType", "video").put("fromMs", 100).put("untilMs", 200)
        assertEquals(listOf("a", "b"), filterCaptures(items, query).map { it.getString("captureId") })
        assertEquals(5, filterCaptures(items, org.json.JSONObject()).size)
    }

    @Test
    fun newDocumentNeverUsesPreviousLocalPages() {
        assertFalse(useLocalPage("show", "", "old", 3))
        assertFalse(useLocalPage("show", "old", "old", 3))
        assertFalse(useLocalPage("next", "stale", "now", 3))
        assertTrue(useLocalPage("next", "now", "now", 3))
    }

    @Test
    fun speechTimestampsExcludeLeadingAndTrailingSilence() {
        val detector = PhoneAudioTurnRecorder()
        val quiet = ByteArray(640)
        val speech = ByteArray(640) { 32 }
        repeat(5) { detector.onPcm16(quiet, 100L) }
        assertNull(detector.firstVoiceMs)
        repeat(15) { detector.onPcm16(speech, 200L) }
        repeat(10) { detector.onPcm16(quiet, 500L) }
        assertEquals(100L, detector.firstVoiceMs)
        assertEquals(400L, detector.lastVoiceMs)
    }

    @Test
    fun rejectInvalidServiceAddressesBeforeConnecting() {
        for (url in listOf("bad host", "localhost:99999", "host:0", "http://user@host", "host?token=example", "ftp://host")) {
            assertFalse(url, JarvisConfig(serverUrl = url, token = "example").configured)
        }
        assertTrue(isValidJarvisServerUrl("wss://mac.example/ws/bridge"))
    }

    @Test
    fun normalizesHttpLanAndTailscaleUrls() {
        assertEquals("ws://192.168.1.16:18768/ws/bridge", normalizeBridgeWsUrl("http://192.168.1.16:18768"))
        assertEquals("ws://127.0.0.1:18768/ws/bridge", normalizeBridgeWsUrl("127.0.0.1:18768/"))
        assertEquals("ws://100.88.12.34:18768/ws/bridge", normalizeBridgeWsUrl("http://100.88.12.34:18768/ws/bridge"))
        assertEquals("wss://mac.tailnet.ts.net/ws/bridge", normalizeBridgeWsUrl("https://mac.tailnet.ts.net/"))
        assertEquals("http://192.168.1.16:18768", normalizeHttpBaseUrl("ws://192.168.1.16:18768/ws/bridge"))
        assertEquals("https://mac.tailnet.ts.net", normalizeHttpBaseUrl("wss://mac.tailnet.ts.net/ws/bridge"))
    }

    @Test
    fun detectsTailscaleEndpointsAndAllowsTokenFreeTailscaleConfiguration() {
        val tailscaleUrls = listOf(
            "100.108.131.12:18768",
            "http://100.64.0.1:18768",
            "ws://100.127.255.254:18768/ws/bridge",
            "http://mac-mini.tail1234.ts.net:18768",
            "https://MAC-MINI.TAIL1234.TS.NET./",
            "http://[fd7a:115c:a1e0::1]:18768",
            "[FD7A:115C:A1E0:ab12::9]:18768",
        )
        for (url in tailscaleUrls) {
            assertTrue("Expected Tailscale URL: $url", isTailscaleServerUrl(url))
            val cfg = JarvisConfig(serverUrl = url, token = "")
            assertTrue("Expected token-free Tailscale config to be configured: $url", cfg.isTailscaleTarget)
            assertTrue("Expected configured=true without token for: $url", cfg.configured)
        }

        val nonTailscaleUrls = listOf(
            "",
            "   ",
            "http://100.63.255.1:18768",
            "http://100.128.0.1:18768",
            "http://192.168.32.12:18768",
            "http://127.0.0.1:18768",
            "http://evil-ts.net:18768",
            "http://100.108.131.12@192.168.32.12:18768",
        )
        for (url in nonTailscaleUrls) {
            assertFalse("Expected non-Tailscale URL: $url", isTailscaleServerUrl(url))
            assertFalse("Non-Tailscale URL must require non-blank token: $url", JarvisConfig(serverUrl = url, token = "").configured)
        }
        assertTrue(JarvisConfig(serverUrl = "http://192.168.32.12:18768", token = "valid-lan-token").configured)

        // Request auth header helper: always sends X-Jarvis-Client=android, never sends empty "Bearer " when token is blank.
        val tokenlessReq = okhttp3.Request.Builder()
            .url("http://100.108.131.12:18768/api/v1/status")
            .applyJarvisClientAuth("   ")
            .build()
        assertEquals("android", tokenlessReq.header("X-Jarvis-Client"))
        assertNull(tokenlessReq.header("Authorization"))

        val bearerReq = okhttp3.Request.Builder()
            .url("http://192.168.32.12:18768/api/v1/status")
            .applyJarvisClientAuth("  test-token-123  ")
            .build()
        assertEquals("android", bearerReq.header("X-Jarvis-Client"))
        assertEquals("Bearer test-token-123", bearerReq.header("Authorization"))
    }

    @Test
    fun stripsMarkdownAndPaginatesForLocalWaveguideHud() {
        val md = """
            ## 状态检查
            - **眼镜电量**：`100%`
            - [查看详情](https://example.com)
        """.trimIndent()
        val stripped = stripMarkdownForSpeechAndHud(md)
        assertEquals("状态检查\n- 眼镜电量：100%\n- 查看详情", stripped)

        val longText = (1..9).joinToString("\n") { "第${it}条：光波导镜片多页自动排版与零延迟蓝牙直驱上屏验证。" }
        val pages = paginateLocalHud(longText)
        assertTrue(pages.size >= 3)
        val rendered0 = formatLocalHudPage(pages, 0)
        assertTrue(rendered0.startsWith("▸ 贾维斯 1/${pages.size} · 说下一页\n"))
    }

    @Test
    fun passesRawPcmAndDecodesJadpImaAdpcmFrames() {
        val raw = byteArrayOf(0x10, 0x00, 0x20, 0x00)
        assertArrayEquals(raw, decodeTtsWireFrame(raw))

        // Header "JADP", init_pred = 0, init_idx = 9 (IMA step table entry = 17), oddFlag = 0,
        // then 1 data byte 0xC4: low nibble 0x4 is decoded first, high nibble 0xC second.
        val jadp = byteArrayOf(
            'J'.code.toByte(), 'A'.code.toByte(), 'D'.code.toByte(), 'P'.code.toByte(),
            0x00, 0x00,
            9,
            0,
            ((0x0C shl 4) or 0x04).toByte(),
        )
        val decoded = decodeTtsWireFrame(jadp)
        assertEquals(4, decoded.size)
        val s0 = ((decoded[1].toInt() shl 8) or (decoded[0].toInt() and 0xFF)).toShort().toInt()
        val s1 = ((decoded[3].toInt() shl 8) or (decoded[2].toInt() and 0xFF)).toShort().toInt()
        // step=17 -> vpdiff = (17>>3) + 17 = 19 -> s0 = +19; idx becomes 11 (step=21) -> vpdiff = 2 + 21 = 23 -> s1 = 19 - 23 = -4
        assertEquals(19, s0)
        assertEquals(-4, s1)

        // Raw PCM frames never carry the "JADP" magic and must pass through byte-for-byte.
        assertFalse(raw.copyOfRange(0, 4).contentEquals(jadp.copyOfRange(0, 4)))
    }

    @Test
    fun generatesEdgeReadAloudDrmTokenForKnownTimestamp() {
        // Sec-MS-GEC v2 is a deterministic function of the 5-minute Windows-epoch bucket: the DRM token stays valid
        // for the whole bucket and changes as soon as the timestamp crosses into the next one.
        val expected = "DF68C713D4FA66C2-975AC58F394A06C7BFDAAFA21F8DDA9AB327F3622205ADE4B09B55F1488D48D5"
        assertEquals(expected, EdgeReadAloudDrm.generateSecMsGecV2(1735106400.0))
        assertEquals(expected, EdgeReadAloudDrm.generateSecMsGecV2(1735106400.0 + 299.0))
        assertNotEquals(expected, EdgeReadAloudDrm.generateSecMsGecV2(1735106400.0 + 300.0))
    }

    @Test
    fun splitsClausesWithSnappyFirstClauseAndBoundedBatches() {
        val text = "你好，我在。今天下午三点在二楼会议室有一个产品评审会，记得带上笔记本电脑和充电器。明天上午十点还要和前端同学联调。"
        val clauses = splitClausesForPhoneTts(text)
        // The first clause stands alone so the first audio is never delayed behind the merged remainder.
        assertEquals(listOf("你好，我在。", text.substring(6)), clauses)
        assertTrue(clauses.first().length <= 26)

        val markdown = "## 标题\n\n**要点**：先看 `code`，再访问 [官网](https://example.com)。"
        assertEquals(listOf("标题 要点：先看 code，再访问 官网。"), splitClausesForPhoneTts(markdown))

        // A long reply becomes several bounded batches without losing a character.
        val longReply = (1..14).joinToString("") { "第${it}条：这是用于验证分句边界与合并预取长度的第${it}段测试语句。" }
        val batches = splitClausesForPhoneTts(longReply)
        assertTrue(batches.size >= 3)
        assertTrue("first clause must stay snappy: ${batches.first().length}", batches.first().length <= 32)
        assertTrue(batches.all { it.length <= 82 })
        assertEquals(longReply, batches.joinToString(""))

        assertTrue(splitClausesForPhoneTts("  \n ").isEmpty())
        assertEquals(listOf("好的。"), splitClausesForPhoneTts("好的。"))

        val withCode = splitClausesForPhoneTts("先看结论。\n```kotlin\nval ok = true\n```\n完毕。")
        assertEquals(1, withCode.size)
        assertTrue(withCode[0].contains("代码已写入会话"))
        assertFalse(withCode[0].contains("val ok"))
    }

    @Test
    fun streamingSpeechCleanerDropsCodeFencesSpanningClauses() {
        val cleaner = StreamingSpeechCleaner()
        assertEquals("先看结论。代码已写入会话，", cleaner.clean("先看结论。\n```kotlin\n"))
        assertEquals("", cleaner.clean("val ok = true\nprint(ok)\n"))
        assertEquals("完毕。 完", cleaner.clean("```\n完毕。\n**完**"))
        assertEquals("", cleaner.clean(""))

        // A fence that never closes swallows the rest of the answer instead of reading code aloud.
        val unterminated = StreamingSpeechCleaner()
        assertEquals("结果如下。代码已写入会话，", unterminated.clean("结果如下。\n```python\nprint(1)\n"))
        assertEquals("", unterminated.clean("print(2)\n"))

        // An answer that opens on a code block gets the notice without a leading comma.
        assertEquals("代码已写入会话，", StreamingSpeechCleaner().clean("```js\nlet a = 1\n```\n"))
        // Outside a fence the ordinary Markdown rules apply.
        assertEquals("先这样。 接着说。", StreamingSpeechCleaner().clean("先这样。\n**接着说**。"))
    }

    @Test
    fun energyVadDetectsOpenPauseNoSpeechAndMaxDurationEndpoints() {
        fun feed(rec: PhoneAudioTurnRecorder, fromMs: Long, totalMs: Int, amplitude: Int): Pair<String?, Long> {
            var now = fromMs
            var decision: String? = null
            while (now - fromMs < totalMs && decision == null) {
                val step = minOf(10, totalMs - (now - fromMs).toInt())
                decision = rec.onPcm16(toneFrame(step, amplitude), now)
                now += step
            }
            return decision to now
        }

        // 1. Opened speech followed by 1.35 s of trailing silence submits; 1.34 s is still not enough.
        val opened = PhoneAudioTurnRecorder(autoEndpoint = true, noSpeechTimeoutSec = 7.5)
        val (d0, t0) = feed(opened, 0L, 400, 1600)
        assertNull(d0)
        assertTrue(opened.opened)
        val (d1, t1) = feed(opened, t0, 1_340, 100)
        assertNull(d1)
        assertEquals(1_340L, opened.trailingSilenceMs)
        val (d2, _) = feed(opened, t1, 20, 100)
        assertEquals(PhoneAudioTurnRecorder.DECISION_SUBMIT, d2)

        // 2. Once the turn is longer than 10 s the pause must stretch to 1.85 s.
        val longTurn = PhoneAudioTurnRecorder(autoEndpoint = true, noSpeechTimeoutSec = 7.5)
        val (l0, lt0) = feed(longTurn, 0L, 10_500, 1600)
        assertNull(l0)
        val (l1, lt1) = feed(longTurn, lt0, 1_840, 100)
        assertNull(l1)
        val (l2, _) = feed(longTurn, lt1, 20, 100)
        assertEquals(PhoneAudioTurnRecorder.DECISION_SUBMIT, l2)

        // 3. Silence only: no_speech after the 7.5 s budget, not before.
        val silent = PhoneAudioTurnRecorder(autoEndpoint = true, noSpeechTimeoutSec = 7.5)
        val (s1, st1) = feed(silent, 0L, 7_460, 100)
        assertNull(s1)
        val (s2, _) = feed(silent, st1, 60, 100)
        assertEquals(PhoneAudioTurnRecorder.DECISION_NO_SPEECH, s2)

        // 4. Sub-threshold blips never open the turn: 200 ms of voice, or noise between pause and voice floor.
        val blip = PhoneAudioTurnRecorder(autoEndpoint = true, noSpeechTimeoutSec = 7.5)
        val (b1, bt1) = feed(blip, 0L, 200, 1600)
        assertNull(b1)
        assertFalse(blip.opened)
        val (b2, _) = feed(blip, bt1, 7_400, 100)
        assertEquals(PhoneAudioTurnRecorder.DECISION_NO_SPEECH, b2)
        val hum = PhoneAudioTurnRecorder(autoEndpoint = true, noSpeechTimeoutSec = 7.5)
        val (h1, _) = feed(hum, 0L, 7_600, 300)
        assertEquals(PhoneAudioTurnRecorder.DECISION_NO_SPEECH, h1)
        assertTrue(hum.hasAudibleSpeech)
        assertFalse(hum.opened)

        // 5. Push-to-talk (no auto endpoint) only stops at the 120 s hard cap, and so does an auto-endpointed turn.
        val ptt = PhoneAudioTurnRecorder(autoEndpoint = false)
        val (p1, pt1) = feed(ptt, 0L, 30_000, 1600)
        assertNull(p1)
        val (p2, pt2) = feed(ptt, pt1, 89_000, 100)
        assertNull(p2)
        val (p3, _) = feed(ptt, pt2, 1_100, 100)
        assertEquals(PhoneAudioTurnRecorder.DECISION_SUBMIT, p3)
        val capped = PhoneAudioTurnRecorder(autoEndpoint = true, noSpeechTimeoutSec = 60.0)
        val (c1, ct1) = feed(capped, 0L, 119_990, 1600)
        assertNull(c1)
        val (c2, _) = feed(capped, ct1, 20, 1600)
        assertEquals(PhoneAudioTurnRecorder.DECISION_SUBMIT, c2)
        // A finished endpointer stays silent for late frames.
        assertNull(capped.onPcm16(toneFrame(40, 1600), 200_000L))

        assertEquals(0.012, PhoneAudioTurnRecorder.VOICE_ACTIVE_RMS, 0.0)
        assertEquals(0.0065, PhoneAudioTurnRecorder.PAUSE_RMS, 0.0)
        assertEquals(0.048828125, pcm16LeRms(toneFrame(10, 1600)), 1e-9)
        assertEquals(0.0, pcm16LeRms(ByteArray(320)), 0.0)
        assertEquals(0.0, pcm16LeRms(ByteArray(3)), 0.0)
    }

    @Test
    fun encodesPcm16ToWavAndFallsBackWhenNoAacEncoderExists() {
        val pcm = toneFrame(500, 1000)
        val wav = encodePcm16LeToWavBytes(pcm)
        assertEquals(44 + pcm.size, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))
        val bb = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(36 + pcm.size, bb.getInt(4))
        assertEquals(16, bb.getInt(16))
        assertEquals(1, bb.getShort(20).toInt())
        assertEquals(1, bb.getShort(22).toInt())
        assertEquals(16_000, bb.getInt(24))
        assertEquals(32_000, bb.getInt(28))
        assertEquals(2, bb.getShort(32).toInt())
        assertEquals(16, bb.getShort(34).toInt())
        assertEquals(pcm.size, bb.getInt(40))
        assertArrayEquals(pcm, wav.copyOfRange(44, wav.size))

        // The WAV fallback must be a file the phone TTS decoder can read again (16 kHz -> 24 kHz mono).
        val resampled = decodeWavTo24kMonoPcm(wav)
        assertNotNull(resampled)
        assertEquals(pcm.size / 2 * 3, resampled!!.size)

        // Without a platform AAC encoder (plain JVM) the capture still yields a complete WAV utterance.
        val capture = PhoneVoiceCapture(context = null)
        assertFalse(capture.usingAac)
        capture.feed(pcm)
        capture.feed(ByteArray(100))
        assertEquals(503L, capture.durationMs)
        val encoded = capture.finish()
        assertEquals("wav", encoded!!.format)
        assertEquals(503L, encoded.durationMs)
        assertArrayEquals(encodePcm16LeToWavBytes(pcm + ByteArray(100)), encoded.bytes)
        // A finished capture is closed: later frames and a second finish yield nothing.
        capture.feed(toneFrame(100, 1000))
        assertNull(capture.finish())

        assertNull(PhoneVoiceCapture(context = null).finish())
        val discarded = PhoneVoiceCapture(context = null)
        discarded.feed(pcm)
        discarded.discard()
        discarded.feed(pcm)
        assertNull(discarded.finish())

        // Odd trailing bytes are dropped so the data chunk stays sample-aligned.
        assertEquals(46, encodePcm16LeToWavBytes(byteArrayOf(1, 2, 3)).size)
    }

    @Test
    fun paginatesWithAnswerOffsetsForVoiceSyncedPageFlips() {
        val raw = (
            "# 今日安排\n\n" +
                "**上午**：九点和产品同学过一遍 `Jarvis` 的发布清单，确认没有遗漏。\n" +
                "- 下午：三点上线，四点复盘，五点同步给所有相关同学。\n" +
                "- 晚上：跑步五公里，然后读书三十分钟。\n" +
                "补充说明：如果天气不好就改成室内训练，记得带上瑜伽垫和备用衣物。\n" +
                "最后一条：明天早上八点出门，路上顺路取一下快递再到公司。\n"
            ).trim()
        val deck = paginateLocalHudWithOffsets(raw)
        assertTrue("expected a multi-page deck", deck.pages.size >= 2)
        assertEquals(deck.pages.size, deck.offsets.size)
        assertEquals(raw.indexOf("今日安排"), deck.offsets[0])
        assertEquals("今日安排", deck.pages[0].lines().first())
        assertTrue(deck.pages.all { it.lines().size <= 7 })
        assertTrue(deck.pages.all { page -> page.lines().all { visualCols(it) <= 30 } })
        assertTrue(deck.pages.none { it.contains("**") || it.contains('`') || it.contains("# ") })
        for (i in deck.offsets.indices) {
            val offset = deck.offsets[i]
            assertTrue(offset in 0 until raw.length)
            if (i > 0) assertTrue(offset > deck.offsets[i - 1])
            // Every page begins at a real character of the answer, which is what `tts.clause` offsets index into.
            assertFalse(raw[offset].isWhitespace())
            val fromOffset = raw.substring(offset).substringBefore('\n').replace("**", "").replace("`", "")
            assertTrue(fromOffset.startsWith(deck.pages[i].lines().first()))
        }

        // Latin words are never split across lines while an earlier space can host the line break.
        val latin = "上午九点和产品同学过一遍 `Jarvis` 的发布清单。"
        assertEquals(
            listOf("上午九点和产品同学过一遍", "Jarvis 的发布清单。"),
            paginateLocalHudWithOffsets(latin).pages[0].lines(),
        )
        assertEquals(
            listOf("a", "veryveryveryveryveryverylongwo", "rd ok"),
            paginateLocalHud("a veryveryveryveryveryverylongword ok").flatMap { it.lines() },
        )
        // A word longer than the line has no space to break on, so the column budget still applies.
        assertEquals(
            listOf("abcdefghijklmnopqrstuvwxyabcde", "fghij"),
            paginateLocalHud("abcdefghijklmnopqrstuvwxyabcdefghij").flatMap { it.lines() },
        )

        // Markdown-free text paginates exactly like the plain local paginator; every item wraps onto two lines,
        // so the three six-line pages start at items 1, 4 and 7.
        val plain = (1..9).joinToString("\n") { "第${it}条：光波导镜片多页自动排版与零延迟蓝牙直驱上屏验证。" }
        assertEquals(paginateLocalHud(plain), paginateLocalHudWithOffsets(plain).pages)
        assertEquals(3, paginateLocalHudWithOffsets(plain).pages.size)
        assertEquals(listOf(1, 4, 7).map { plain.indexOf("第${it}条") }, paginateLocalHudWithOffsets(plain).offsets)

        for (sample in listOf("字".repeat(15) + "。下一句", "字".repeat(15) + "！”后续", "a".repeat(29) + "🚲结束")) {
            val lines = paginateLocalHud(sample).flatMap { it.lines() }
            assertEquals(sample, lines.joinToString(""))
            assertEquals(lines, paginateLocalHudWithOffsets(sample).pages.flatMap { it.lines() })
            assertTrue(lines.all { visualCols(it) <= 30 && it.first() !in "。！”" && !it.first().isLowSurrogate() })
        }
        assertEquals(listOf("[代码详见电脑]", "后记。"), paginateLocalHudWithOffsets("```\nval x = 1\n```\n后记。").pages[0].lines())
        assertTrue(paginateLocalHudWithOffsets("   ").pages.isEmpty())
        assertTrue(paginateLocalHudWithOffsets("# 标题\n\n**加粗**").pages[0].lines().containsAll(listOf("标题", "加粗")))

        // Playback position -> page: the last page whose start offset was already reached.
        val offsets = listOf(0, 90, 180)
        assertEquals(0, hudPageIndexForCharPos(offsets, 0))
        assertEquals(0, hudPageIndexForCharPos(offsets, 89))
        assertEquals(1, hudPageIndexForCharPos(offsets, 90))
        assertEquals(2, hudPageIndexForCharPos(offsets, 10_000))
        assertEquals(0, hudPageIndexForCharPos(offsets, -5))
        assertEquals(0, hudPageIndexForCharPos(emptyList(), 50))

        val last = deck.pages.size
        assertTrue(formatLocalHudPage(deck.pages, 0, speaking = true).startsWith("▶ 贾维斯 1/$last\n"))
        assertTrue(formatLocalHudPage(deck.pages, 0, streaming = true).startsWith("◐ 生成中 1/$last…\n"))
        assertTrue(formatLocalHudPage(deck.pages, last - 1).startsWith("▸ 贾维斯 $last/$last · 已到末页\n"))
        assertEquals("短内容", formatLocalHudPage(listOf("短内容"), 3, speaking = true))
    }

    @Test
    fun clauseSpeakerPrefetchesTwoClausesAheadAndPlaysInOrder() = runBlocking {
        val startedOrder = CopyOnWriteArrayList<String>()
        val inFlight = AtomicInteger()
        var peak = 0
        val secondStarted = CompletableDeferred<Unit>()
        val out = StringBuilder()
        var finished = false
        val speaker = PhoneClauseSpeaker(
            parentScope = this,
            synthesize = { text, emit ->
                val now = inFlight.incrementAndGet()
                peak = maxOf(peak, now)
                startedOrder.add(text)
                when (text) {
                    // Clause a may only finish once clause b is already synthesizing: proves the 2-clause look-ahead.
                    "a" -> {
                        withTimeout(2_000L) { secondStarted.await() }
                        delay(30)
                    }
                    "b" -> {
                        secondStarted.complete(Unit)
                        delay(20)
                    }
                    else -> delay(5)
                }
                emit(text.toByteArray(Charsets.US_ASCII))
                emit(text.toByteArray(Charsets.US_ASCII))
                inFlight.decrementAndGet()
            },
            onPcm = { pcm -> out.append(String(pcm, Charsets.US_ASCII)) },
            onFinished = { finished = true },
        )
        try {
            speaker.onClause(PhoneTtsClause(0, "a", 0, 100))
            speaker.onClause(PhoneTtsClause(1, "b", 100, 200))
            speaker.onClause(PhoneTtsClause(2, "c", 200, 300))
            speaker.onClause(PhoneTtsClause(3, "   ", 300, 300))
            speaker.onClause(PhoneTtsClause(3, "d", 300, 400))
            speaker.end()
            withTimeout(5_000L) { while (!finished) delay(5L) }

            assertEquals("aabbccdd", out.toString())
            assertEquals(listOf("a", "b", "c", "d"), startedOrder.toList())
            assertEquals("at most two clauses synthesize concurrently", 2, peak)
            assertEquals(0, inFlight.get())
            // Audio timeline -> answer char position: clause a spans bytes 0..2, b 2..4, c 4..6, d 6..8.
            assertEquals(0, speaker.charPositionAt(0))
            assertEquals(50, speaker.charPositionAt(1))
            assertEquals(100, speaker.charPositionAt(2))
            assertEquals(250, speaker.charPositionAt(5))
            assertEquals(400, speaker.charPositionAt(999))
        } finally {
            speaker.cancel()
        }
    }

    @Test
    fun clauseSpeakerSkipsFailedClauseAndStillFinishes() = runBlocking {
        val out = StringBuilder()
        var finished = false
        val speaker = PhoneClauseSpeaker(
            parentScope = this,
            synthesize = { text, emit ->
                if (text == "bad") throw IllegalStateException("EDGE_TTS_FAILED")
                emit(text.toByteArray(Charsets.US_ASCII))
            },
            onPcm = { pcm -> out.append(String(pcm, Charsets.US_ASCII)) },
            onFinished = { finished = true },
        )
        speaker.onClause(PhoneTtsClause(0, "one", 0, 3))
        speaker.onClause(PhoneTtsClause(1, "bad", 3, 6))
        speaker.onClause(PhoneTtsClause(2, "two", 6, 9))
        speaker.end()
        withTimeout(5_000L) { while (!finished) delay(5L) }
        assertEquals("onetwo", out.toString())
        // The silent clause is left out of the timeline: the end of "two" is the end of the answer.
        assertEquals(9, speaker.charPositionAt(999))
    }

    @Test
    fun clauseSpeakerSurvivesAFailingAudioSink() = runBlocking {
        var finished = false
        val speaker = PhoneClauseSpeaker(
            parentScope = this,
            synthesize = { text, emit ->
                emit(text.toByteArray(Charsets.US_ASCII))
                emit(text.toByteArray(Charsets.US_ASCII))
            },
            onPcm = { throw IllegalStateException("AUDIO_TRACK_DEAD") },
            onFinished = { finished = true },
        )
        speaker.onClause(PhoneTtsClause(0, "x", 0, 1))
        speaker.onClause(PhoneTtsClause(1, "y", 1, 2))
        speaker.end()
        withTimeout(5_000L) { while (!finished) delay(5L) }
        assertEquals(2, speaker.charPositionAt(999))
    }

    @Test
    fun clauseSpeakerCancelStopsPlaybackWithoutReportingCompletion() = runBlocking {
        val emitted = StringBuilder()
        var finished = false
        val speaker = PhoneClauseSpeaker(
            parentScope = this,
            synthesize = { text, emit ->
                emit(text.toByteArray(Charsets.US_ASCII))
                delay(10_000)
            },
            onPcm = { pcm -> emitted.append(String(pcm, Charsets.US_ASCII)) },
            onFinished = { finished = true },
        )
        speaker.onClause(PhoneTtsClause(0, "hello", 0, 5))
        speaker.onClause(PhoneTtsClause(1, "world", 5, 10))
        withTimeout(5_000L) { while (emitted.isEmpty()) delay(5L) }
        speaker.cancel()
        delay(100)
        assertFalse("cancel must not report a finished turn", finished)
        assertEquals("hello", emitted.toString())
        // Clauses queued after a cancel are dropped instead of leaking into the next turn.
        speaker.onClause(PhoneTtsClause(2, "later", 10, 15))
        speaker.end()
        delay(50)
        assertEquals("hello", emitted.toString())
    }

    private fun visualCols(line: String): Int = line.codePoints().map { if (it < 128) 1 else 2 }.sum()

    @Test
    fun defaultsKeepGlassesMicClosedDuringPlaybackAndAllowFollowUpAfterward() {
        val defaultCfg = JarvisConfig()
        assertFalse(defaultCfg.fullDuplexBargeIn)
        assertTrue(defaultCfg.continuousFollowUp)
        assertEquals(8.0, FOLLOW_UP_NO_SPEECH_TIMEOUT_SEC, 0.0)
    }

    @Test
    fun followUpHudPreservesAnswerWithinSevenLinesAndThirtyVisualColumns() {
        // 1. Single-page <= 6 lines: keeps all lines below the follow-up header (<= 7 lines, <= 30 visual cols).
        val single6 = (1..6).joinToString("\n") { "第${it}行简明回答内容" }
        val rendered6 = formatFollowUpHudPage(listOf(single6), 0)
        val lines6 = rendered6.lines()
        assertEquals(7, lines6.size)
        assertEquals("● 续听中 · 可直接追问", lines6.first())
        assertEquals((1..6).map { "第${it}行简明回答内容" }, lines6.drop(1))
        assertTrue(lines6.all { visualCols(it) <= 30 })

        // 2. Single-page 7 lines: the answer takes precedence over an optional heading.
        val single7 = (1..7).joinToString("\n") { "第${it}行满页回答内容" }
        val single7Deck = listOf(single7)
        val rendered7 = formatFollowUpHudPage(single7Deck, 0)
        val lines7 = rendered7.lines()
        assertEquals(7, lines7.size)
        assertEquals(single7, rendered7)
        assertTrue(lines7.all { visualCols(it) <= 30 })
        assertEquals(7, formatLocalHudPage(single7Deck, 0).lines().size)
        assertEquals("第7行满页回答内容", formatLocalHudPage(single7Deck, 0).lines().last())

        // 3. Multi-page deck (including two-digit page counts): 1 header + 6 body lines <= 7 lines, <= 30 visual cols.
        val longText = (1..12).joinToString("\n") { "第${it}条：光波导镜片多页自动排版与免唤醒连续追问保留阅读测试。" }
        val multiDeck = paginateLocalHud(longText)
        assertTrue(multiDeck.size >= 3)
        for (idx in multiDeck.indices) {
            val pageText = formatFollowUpHudPage(multiDeck, idx)
            val pageLines = pageText.lines()
            assertTrue("page $idx must stay <= 7 lines, got ${pageLines.size}", pageLines.size <= 7)
            assertEquals("● 续听中 ${idx + 1}/${multiDeck.size} · 直接追问", pageLines.first())
            assertTrue("header must fit <= 30 visual cols: ${visualCols(pageLines.first())}", visualCols(pageLines.first()) <= 30)
            assertTrue(pageLines.drop(1).all { visualCols(it) <= 30 })
        }

        // Two-digit page index (e.g. 12/15) still fits strictly within 30 visual columns.
        val twelvePages = List(15) { "正文第一行\n正文第二行" }
        val header12 = formatFollowUpHudPage(twelvePages, 11).lines().first()
        assertEquals("● 续听中 12/15 · 直接追问", header12)
        assertTrue("12/15 header visualCols=${visualCols(header12)}", visualCols(header12) <= 30)
        assertEquals("", formatFollowUpHudPage(emptyList(), 0))
    }

    @Test
    fun shortAnswersDrainBeforeStopResetsThePlaybackHead() = runBlocking {
        // Simulate the phone's 24 kHz tracker, including an initial Bluetooth startup delay.
        for ((expected, initial) in listOf(23_967L to 1_800L, 58_524L to 13_056L, 2_400L to 0L)) {
            var clock = 0L
            var stoppedAt: Long? = null
            fun head() = if (stoppedAt != null) 0L else minOf(expected, initial + (clock - 360L).coerceAtLeast(0) * 24)
            val played = awaitStreamingTrackDrain(
                expectedFrames = expected,
                stopTrack = { stoppedAt = clock },
                playedFrames = ::head,
                nowMs = { clock },
                waitMs = { clock += it },
            )
            assertEquals(expected, played)
            val lastFrameMs = 360L + (expected - initial + 23L) / 24L
            assertTrue(checkNotNull(stoppedAt) in lastFrameMs..(lastFrameMs + 250L))
            assertEquals(0L, head())
        }
    }

    @Test
    fun aStalledPlaybackHeadTimesOutWithoutClaimingTheMissingSamples() = runBlocking {
        for (stalledAt in listOf(0L, 47_040L)) {
            var clock = 0L
            var stops = 0
            val played = awaitStreamingTrackDrain(
                expectedFrames = 48_000L,
                stopTrack = { stops++ },
                playedFrames = { stalledAt },
                nowMs = { clock },
                waitMs = { clock += it },
            )
            assertEquals(stalledAt, played)
            assertEquals(1, stops)
            assertTrue(clock in ((48_000L - played) / 24L)..4_000L)
        }
    }

    @Test
    fun interruptionDuringDrainLeavesTheCancelledTrackAlone() = runBlocking {
        for (initial in listOf(0L, 48_000L)) {
            var cancelled = false
            var touchedAfterCancellation = false
            awaitStreamingTrackDrain(
                expectedFrames = 48_000L,
                stopTrack = { touchedAfterCancellation = true },
                playedFrames = {
                    if (cancelled) touchedAfterCancellation = true
                    initial
                },
                isCancelled = { cancelled },
                nowMs = { 0L },
                waitMs = { cancelled = true },
            )
            assertTrue(cancelled)
            assertFalse(touchedAfterCancellation)
        }
    }

    private fun toneFrame(durationMs: Int, amplitude: Int): ByteArray {
        val samples = durationMs * 16
        val bb = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(samples) { bb.putShort(amplitude.toShort()) }
        return bb.array()
    }
}
