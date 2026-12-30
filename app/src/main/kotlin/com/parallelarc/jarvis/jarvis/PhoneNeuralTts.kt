package com.parallelarc.jarvis.jarvis

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Bundle
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.tanh
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString

internal data class PhoneVoiceSpec(
    val id: String,
    val label: String,
    val shortLabel: String,
    val gender: String,
    val edgeVoice: String,
    val rate: String,
    val pitch: String,
)

internal object PhoneVoiceCatalog {
    const val DEFAULT_VOICE_ID = "xiaoxiao"

    val ALL: List<PhoneVoiceSpec> = listOf(
        PhoneVoiceSpec(
            id = "xiaoxiao",
            label = "晓晓 · 自然清亮女声",
            shortLabel = "晓晓 女声",
            gender = "female",
            edgeVoice = "zh-CN-XiaoxiaoNeural",
            rate = "+6%",
            pitch = "+0Hz",
        ),
        PhoneVoiceSpec(
            id = "xiaoyi",
            label = "晓伊 · 灵动亲切女声",
            shortLabel = "晓伊 女声",
            gender = "female",
            edgeVoice = "zh-CN-XiaoyiNeural",
            rate = "+5%",
            pitch = "+0Hz",
        ),
        PhoneVoiceSpec(
            id = "yunxi",
            label = "云希 · 沉稳干练男声",
            shortLabel = "云希 男声",
            gender = "male",
            edgeVoice = "zh-CN-YunxiNeural",
            rate = "+6%",
            pitch = "+0Hz",
        ),
        PhoneVoiceSpec(
            id = "yunjian",
            label = "云健 · 浑厚磁性男声",
            shortLabel = "云健 男声",
            gender = "male",
            edgeVoice = "zh-CN-YunjianNeural",
            rate = "+5%",
            pitch = "+0Hz",
        ),
    )

    private val BY_ID = ALL.associateBy { it.id }
    private val LEGACY_ALIASES = mapOf(
        "serena" to "xiaoxiao",
        "female" to "xiaoxiao",
        "vivian" to "xiaoyi",
        "male" to "yunxi",
        "jarvis" to "yunxi",
        "ryan" to "yunxi",
        "uncle_fu" to "yunjian",
        "dylan" to "yunxi",
    )

    fun resolve(voiceIdOrName: String?): PhoneVoiceSpec {
        val raw = voiceIdOrName?.trim()?.lowercase(Locale.ROOT).orEmpty()
        BY_ID[raw]?.let { return it }
        LEGACY_ALIASES[raw]?.let { BY_ID[it] }?.let { return it }
        ALL.firstOrNull { it.edgeVoice.equals(raw, ignoreCase = true) }?.let { return it }
        return BY_ID.getValue(DEFAULT_VOICE_ID)
    }
}

/**
 * Exact Kotlin port of Edge ReadAloud v2 `Sec-MS-GEC` DRM token generator (`SEC_MS_GEC_VERSION = 2-143.0.3650.75`)
 * with RFC-1123 server clock-skew auto-adjustment.
 */
internal object EdgeReadAloudDrm {
    const val TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
    const val SEC_MS_GEC_VERSION = "2-143.0.3650.75"
    const val WSS_BASE_URL =
        "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1?TrustedClientToken=$TRUSTED_CLIENT_TOKEN"

    private const val WIN_EPOCH_SEC = 11_644_473_600.0
    private val rng = SecureRandom()

    @Volatile
    private var clockSkewSeconds: Double = 0.0

    private val SHA256_INITIAL = intArrayOf(
        0x6A09E667,
        0xBB67AE85.toInt(),
        0x3C6EF372,
        0xA54FF53A.toInt(),
        0x510E527F,
        0x9B05688C.toInt(),
        0x1F83D9AB,
        0x5BE0CD19,
    )

    private val SHA256_STATE = intArrayOf(
        0xFD9FBEA2.toInt(),
        0x91243CE7.toInt(),
        0xBE499094.toInt(),
        0xCD2E1E0A.toInt(),
        0x6C006F49,
        0x04BD35AB,
        0xFEB0A7E4.toInt(),
        0x03EFFBD2,
    )

    private val SHA256_SCHEDULE = intArrayOf(
        0xEB24BF9E.toInt(),
        0x1558691F,
        0xA0C09EE2.toInt(),
        0x0CFA32BA,
        0xA622EE8C.toInt(),
        0xD1DD9491.toInt(),
        0xC0DD25A0.toInt(),
        0xF9E70AB6.toInt(),
        0xF0C31573.toInt(),
        0x7058CE4E,
        0x7188E606,
        0x00E5AB33,
        0xD258B060.toInt(),
        0x72766564,
    )

    private val SHA256_ROUND_CONSTANTS = intArrayOf(
        0x428A2F98, 0x71374491, 0xB5C0FBCF.toInt(), 0xE9B5DBA5.toInt(),
        0x3956C25B, 0x59F111F1, 0x923F82A4.toInt(), 0xAB1C5ED5.toInt(),
        0xD807AA98.toInt(), 0x12835B01, 0x243185BE, 0x550C7DC3,
        0x72BE5D74, 0x80DEB1FE.toInt(), 0x9BDC06A7.toInt(), 0xC19BF174.toInt(),
        0xE49B69C1.toInt(), 0xEFBE4786.toInt(), 0x0FC19DC6, 0x240CA1CC,
        0x2DE92C6F, 0x4A7484AA, 0x5CB0A9DC, 0x76F988DA,
        0x983E5152.toInt(), 0xA831C66D.toInt(), 0xB00327C8.toInt(), 0xBF597FC7.toInt(),
        0xC6E00BF3.toInt(), 0xD5A79147.toInt(), 0x06CA6351, 0x14292967,
        0x27B70A85, 0x2E1B2138, 0x4D2C6DFC, 0x53380D13,
        0x650A7354, 0x766A0ABB, 0x81C2C92E.toInt(), 0x92722C85.toInt(),
        0xA2BFE8A1.toInt(), 0xA81A664B.toInt(), 0xC24B8B70.toInt(), 0xC76C51A3.toInt(),
        0xD192E819.toInt(), 0xD6990624.toInt(), 0xF40E3585.toInt(), 0x106AA070,
        0x19A4C116, 0x1E376C08, 0x2748774C, 0x34B0BCB5,
        0x391C0CB3, 0x4ED8AA4A, 0x5B9CCA4F, 0x682E6FF3,
        0x748F82EE, 0x78A5636F, 0x84C87814.toInt(), 0x8CC70208.toInt(),
        0x90BEFFFA.toInt(), 0xA4506CEB.toInt(), 0xBEF9A3F7.toInt(), 0xC67178F2.toInt(),
    )

    private const val SHA256_ADJUSTMENT = 0xC9DC06A7.toInt()
    private val SHA256_BLOCK_CONSTANTS = SHA256_ROUND_CONSTANTS.clone().also {
        it[14] = SHA256_ADJUSTMENT
    }
    private const val SHA256_SIGMA0_ADJUSTMENT = 0x059C0B80
    private const val SHA256_SIGMA1_ADJUSTMENT = 0x000B92C0

    private val CS64_COEFF_A = longArrayOf(
        0xE82E91B1L, 0x44DE24C6L, 0x3BEB65BCL, 0xC89C5933L,
        0x8D1EC211L, 0x314EF5D5L, 0xE92491B1L, 0xF0A5B9D5L,
        0x06064CF3L, 0xDA79FA60L, 0xBED20560L, 0x89F9C9F8L,
        0x35FA38C6L, 0xCB49E3C6L,
    )
    private val CS64_COEFF_B = longArrayOf(
        0xB32700D0L, 0x88DFF51DL, 0x29514038L, 0xB328CBDFL,
        0xD405B4D5L, 0x26E55F3CL, 0x607801C6L, 0x82B2C1FBL,
        0xFA51A3DAL, 0x207CC464L, 0x3C3C74F3L, 0xD2D14B61L,
        0xBB04A2C1L, 0xC5626167L,
    )
    private const val CS64_FACTOR = 0x82893933L
    private const val CS64_ADJUSTMENT0 = 0xF2F90B1AL
    private const val CS64_ADJUSTMENT1 = 0x0B1A0000L
    private const val U32 = 0xFFFFFFFFL

    fun randomConnectionId(): String = UUID.randomUUID().toString().replace("-", "")

    fun randomMuid(): String {
        val bytes = ByteArray(16)
        rng.nextBytes(bytes)
        return bytes.joinToString("") { "%02X".format(it) }
    }

    fun edgeDateString(nowMs: Long = System.currentTimeMillis()): String {
        val fmt = SimpleDateFormat("EEE MMM dd yyyy HH:mm:ss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return "${fmt.format(Date(nowMs))} GMT+0000 (Coordinated Universal Time)"
    }

    fun adjustClockSkewFromDateHeader(dateHeader: String?) {
        if (dateHeader.isNullOrBlank()) return
        val patterns = listOf(
            "EEE, dd MMM yyyy HH:mm:ss zzz",
            "EEEE, dd-MMM-yy HH:mm:ss zzz",
            "EEE MMM d HH:mm:ss yyyy",
        )
        for (p in patterns) {
            val parsed = runCatching {
                SimpleDateFormat(p, Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.parse(dateHeader)
            }.getOrNull()
            if (parsed != null) {
                val serverSec = parsed.time / 1000.0
                val localSec = System.currentTimeMillis() / 1000.0
                clockSkewSeconds = serverSec - localSec
                return
            }
        }
    }

    fun generateSecMsGecV2(unixTimestampSec: Double? = null): String {
        val ts = unixTimestampSec ?: (System.currentTimeMillis() / 1000.0 + clockSkewSeconds)
        val roundedWinSec = floor((ts + WIN_EPOCH_SEC) / 300.0).toLong() * 300L
        val ticks100ns = roundedWinSec * 10_000_000L
        val data = "$ticks100ns$TRUSTED_CLIENT_TOKEN".toByteArray(Charsets.US_ASCII)
        val digest = sha256CustomDigest(data)
        val (cs0, cs1) = cs64Digest(data, digest)
        val csBytes = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(cs0.toInt())
            .putInt(cs1.toInt())
            .array()
        return "${csBytes.toUpperHex()}-${digest.toUpperHex()}"
    }

    private fun ByteArray.toUpperHex(): String = buildString(size * 2) {
        for (b in this@toUpperHex) append("%02X".format(b))
    }

    private fun rotr32(v: Int, n: Int): Int = (v ushr n) or (v shl (32 - n))
    private fun sigma0(v: Int): Int = rotr32(v, 7) xor rotr32(v, 18) xor (v ushr 3)
    private fun sigma1(v: Int): Int = rotr32(v, 17) xor rotr32(v, 19) xor (v ushr 10)
    private fun rol16U32(v: Long): Long {
        val x = v and U32
        return ((x shl 16) or (x ushr 16)) and U32
    }

    private fun expandSchedule(words: IntArray, firstWord: Int = 16) {
        for (i in firstWord until 64) {
            words[i] = sigma1(words[i - 2]) + words[i - 7] + sigma0(words[i - 15]) + words[i - 16]
        }
    }

    private fun sha256Rounds(state: IntArray, words: IntArray, firstRound: Int = 0): IntArray {
        var a = state[0]
        var b = state[1]
        var c = state[2]
        var d = state[3]
        var e = state[4]
        var f = state[5]
        var g = state[6]
        var h = state[7]
        val constants = if (firstRound == 14) SHA256_BLOCK_CONSTANTS else SHA256_ROUND_CONSTANTS
        for (i in firstRound until 64) {
            val s1 = rotr32(e, 6) xor rotr32(e, 11) xor rotr32(e, 25)
            val ch = g xor (e and (f xor g))
            val t1 = h + s1 + ch + constants[i] + words[i]
            val s0 = rotr32(a, 2) xor rotr32(a, 13) xor rotr32(a, 22)
            val maj = (a and b) or (c and (a or b))
            val t2 = s0 + maj
            h = g
            g = f
            f = e
            e = d + t1
            d = c
            c = b
            b = a
            a = t1 + t2
        }
        return intArrayOf(a, b, c, d, e, f, g, h)
    }

    private fun sha256Init(prefix7: ByteArray): IntArray {
        val words = IntArray(64)
        words[14] = ((prefix7[0].toInt() and 0xFF) shl 16) or
            ((prefix7[1].toInt() and 0xFF) shl 8) or
            (prefix7[2].toInt() and 0xFF)
        words[15] = ((prefix7[3].toInt() and 0xFF) shl 24) or
            ((prefix7[4].toInt() and 0xFF) shl 16) or
            ((prefix7[5].toInt() and 0xFF) shl 8) or
            (prefix7[6].toInt() and 0xFF)
        for (i in 16 until 30) {
            var v = SHA256_SCHEDULE[i - 16]
            if (i - 2 >= 14) {
                val s1 = sigma1(words[i - 2])
                v += if (i == 16) (s1 xor SHA256_SIGMA1_ADJUSTMENT) else s1
            }
            if (i - 7 >= 14) v += words[i - 7]
            if (i - 15 >= 14) {
                val s0 = sigma0(words[i - 15])
                v += if (i == 29) (s0 xor SHA256_SIGMA0_ADJUSTMENT) else s0
            }
            words[i] = v
        }
        words[30] = sigma1(words[28]) + words[23] + sigma0(words[15]) + words[14] +
            SHA256_ADJUSTMENT - SHA256_ROUND_CONSTANTS[14]
        expandSchedule(words, 31)
        val working = sha256Rounds(SHA256_STATE, words, 14)
        return IntArray(8) { idx -> SHA256_INITIAL[idx] + working[idx] }
    }

    private fun sha256CustomDigest(data: ByteArray): ByteArray {
        require(data.size >= 7) { "Token salt must contain at least 7 bytes" }
        val totalLen = 57 + data.size
        val remLen = data.size - 7
        val zeroPad = ((55 - totalLen) % 64 + 64) % 64
        val padded = ByteBuffer.allocate(remLen + 1 + zeroPad + 8).order(ByteOrder.BIG_ENDIAN).apply {
            put(data, 7, remLen)
            put(0x80.toByte())
            repeat(zeroPad) { put(0) }
            putLong(totalLen.toLong() * 8L)
        }.array()
        var state = sha256Init(data.copyOfRange(0, 7))
        val bb = ByteBuffer.wrap(padded).order(ByteOrder.BIG_ENDIAN)
        var offset = 0
        while (offset < padded.size) {
            val words = IntArray(64)
            for (j in 0 until 16) words[j] = bb.getInt(offset + j * 4)
            expandSchedule(words, 16)
            val working = sha256Rounds(state, words, 0)
            state = IntArray(8) { idx -> state[idx] + working[idx] }
            offset += 64
        }
        val out = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN)
        for (s in state) out.putInt(s)
        return out.array()
    }

    private fun wordsLe4Even(data: ByteArray): LongArray {
        val pad = (4 - (data.size % 4)) % 4
        val padded = if (pad == 0) data else data + ByteArray(pad)
        if (padded.isEmpty()) return LongArray(0)
        val count = padded.size / 4
        val evenCount = if (count % 2 == 1) count + 1 else count
        val out = LongArray(evenCount)
        val bb = ByteBuffer.wrap(padded).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until count) {
            out[i] = bb.getInt(i * 4).toLong() and U32
        }
        return out
    }

    private fun cs64Digest(data: ByteArray, digest: ByteArray): Pair<Long, Long> {
        val dBuf = ByteBuffer.wrap(digest).order(ByteOrder.LITTLE_ENDIAN)
        val keyA = (dBuf.getInt(0).toLong() and U32) or 1L
        val keyB = (dBuf.getInt(4).toLong() and U32) or 1L
        val factor0 = (keyA * CS64_FACTOR) and U32
        val factor1 = (keyB * CS64_FACTOR) and U32

        val prefixed = ByteArray(data.size + 1).also { System.arraycopy(data, 0, it, 1, data.size) }
        val dataWords = wordsLe4Even(prefixed)
        val totalTerms = CS64_COEFF_A.size + dataWords.size
        val terms = LongArray(totalTerms)
        val offsets = LongArray(totalTerms)

        for (i in CS64_COEFF_A.indices) {
            val f = if (i % 2 == 0) factor0 else factor1
            terms[i] = (CS64_COEFF_A[i] * f) and U32
            offsets[i] = CS64_COEFF_B[i] and U32
        }
        val base = CS64_COEFF_A.size
        for (i in dataWords.indices) {
            val w = dataWords[i]
            var term = w * (if (i % 2 == 0) keyA else keyB)
            var off = rol16U32(w) * (if (i % 2 == 0) 0xEF0569FBL else 0xC31713DBL)
            if (i == 0) {
                term += CS64_ADJUSTMENT0 * factor0
                off += CS64_ADJUSTMENT1
            }
            terms[base + i] = term and U32
            offsets[base + i] = off and U32
        }

        var swapAcc = 0L
        var swapLast = 0L
        var state = 0L
        var acc = 0L
        var i = 0
        while (i < totalTerms) {
            val x = terms[i]
            val y = terms[i + 1]
            var t = rol16U32((offsets[i] + x) and U32)
            var q = (t * 0x76F50F34L) and U32
            swapAcc += ((rol16U32(q) * 0xC3EFEA97L) + q) and U32

            t = rol16U32((offsets[i + 1] + y) and U32)
            q = (t * 0x1881CE3CL) and U32
            swapLast = ((rol16U32(q) * 0x35BD1EC9L) + q) and U32
            swapAcc = (swapAcc + swapLast) and U32

            state = (state * keyA + x) and U32
            state = (rol16U32(state) * 0xCF98B111L) and U32
            state = (rol16U32(state) * 0x87085B9FL) and U32
            state = (rol16U32(state) * 0x12CEB96DL) and U32
            state = (rol16U32(state) * 0x257E1D83L) and U32
            acc += state

            t = (state * keyB + y) and U32
            t = (rol16U32(t) * 0xA27416F5L) and U32
            t = (rol16U32(t) * 0xD38396FFL) and U32
            state = (rol16U32((rol16U32(t) * 0x7C932B89L) and U32) * 0xBFA49F69L) and U32
            acc = (acc + state) and U32
            i += 2
        }
        return ((swapLast xor state) and U32) to ((swapAcc xor acc) and U32)
    }
}

/**
 * Clean Markdown clutter and split arbitrary text into a snappy ~8..26-char first clause for <0.6s TTFA,
 * followed by <=82-char natural sentence batches for zero-gap background prefetching.
 * The first clause always stands alone so the first audio is never delayed behind a long merged batch.
 */
internal fun cleanTextForPhoneTts(raw: String): String {
    var s = raw.replace(Regex("```[\\s\\S]*?```"), "，代码已写入会话，")
    s = s.replace(Regex("!?\\[([^\\]]+)]\\([^)]+\\)"), "$1")
    s = s.replace(Regex("https?://\\S+"), "链接")
    s = s.replace(Regex("(?m)^\\s*#{1,6}\\s*"), "")
    s = s.replace(Regex("(?m)^\\s*[-*+>]\\s+"), "")
    s = s.replace(Regex("[*_`~]+"), "")
    s = s.replace(Regex("\\s+"), " ").trim()
    return s
}

internal fun countSpeakableChars(text: String): Int =
    text.count { ch -> ch in '\u4e00'..'\u9fff' || ch.isLetterOrDigit() }

internal fun splitClausesForPhoneTts(rawText: String): List<String> {
    val cleaned = cleanTextForPhoneTts(rawText)
    if (cleaned.isEmpty()) return emptyList()
    if (cleaned.length <= 26) return listOf(cleaned)

    var firstCut = 0
    val scanLimit = minOf(32, cleaned.length)
    for (i in 0 until scanLimit) {
        val ch = cleaned[i]
        if (ch in "。！？!?；;\n" && i + 1 >= 6) {
            firstCut = i + 1
            break
        }
        if (ch in "，,：:、" && i + 1 >= 10) {
            if (ch == ',' && i > 0 && cleaned[i - 1].isDigit()) continue
            firstCut = i + 1
            break
        }
    }
    if (firstCut == 0) firstCut = minOf(22, cleaned.length)

    val out = ArrayList<String>()
    cleaned.substring(0, firstCut).trim().takeIf { it.isNotEmpty() }?.let(out::add)
    var buf = cleaned.substring(firstCut).trim()
    if (buf.isEmpty()) return out

    val clauses = ArrayList<String>()
    while (buf.isNotEmpty()) {
        if (buf.length <= 82) {
            clauses.add(buf)
            break
        }
        var cut = 0
        for (i in 0 until minOf(82, buf.length)) {
            if (buf[i] in "。！？!?\n" && i + 1 >= 14) {
                cut = i + 1
            }
        }
        if (cut == 0) {
            for (i in minOf(80, buf.length - 1) downTo 20) {
                val ch = buf[i]
                if (ch in "；;：:，、 " || (ch == ',' && !buf[i - 1].isDigit())) {
                    cut = i + 1
                    break
                }
            }
        }
        if (cut <= 0) cut = minOf(80, buf.length)
        buf.substring(0, cut).trim().takeIf { it.isNotEmpty() }?.let(clauses::add)
        buf = buf.substring(cut).trim()
    }

    var cur = ""
    for (cl in clauses) {
        cur = when {
            cur.isEmpty() -> cl
            cur.length + 1 + cl.length <= 82 -> "$cur $cl"
            else -> {
                out.add(cur)
                cl
            }
        }
    }
    if (cur.isNotEmpty()) out.add(cur)
    return out
}

/** One text clause streamed by jarvisd for phone-side synthesis; `charStart` / `charEnd` are offsets into the answer text. */
internal data class PhoneTtsClause(
    val index: Int,
    val text: String,
    val charStart: Int = 0,
    val charEnd: Int = text.length,
)

/** Index of the HUD page whose start offset is the last one at or before [charPos]. */
internal fun hudPageIndexForCharPos(pageOffsets: List<Int>, charPos: Int): Int {
    var idx = 0
    for (i in pageOffsets.indices) {
        if (pageOffsets[i] <= charPos) idx = i else break
    }
    return idx
}

/**
 * Stateful Markdown cleaner for clauses that arrive one by one: a fenced code block may open in one clause and close
 * several clauses later, so the fence state must survive across calls within a turn. Fenced code is replaced by a short
 * spoken notice, and the result is passed through [cleanTextForPhoneTts].
 */
internal class StreamingSpeechCleaner {
    private var inFence = false

    fun clean(rawClause: String): String {
        if (rawClause.isEmpty()) return ""
        val kept = StringBuilder()
        var rest = rawClause
        while (true) {
            val fence = rest.indexOf(CODE_FENCE)
            if (fence < 0) {
                if (!inFence) kept.append(rest)
                break
            }
            if (!inFence) {
                val head = rest.substring(0, fence).trimEnd()
                kept.append(head)
                // Only bridge with a comma when the preceding text stops mid-sentence, never after a full stop.
                if (head.isNotEmpty() && head.last() !in "。！？!?；;，,、：:") kept.append('，')
                kept.append(CODE_SPOKEN_NOTICE)
                inFence = true
                rest = rest.substring(fence + CODE_FENCE.length)
            } else {
                inFence = false
                val lineEnd = rest.indexOf('\n', fence + CODE_FENCE.length)
                rest = if (lineEnd >= 0) rest.substring(lineEnd + 1) else ""
            }
        }
        return cleanTextForPhoneTts(kept.toString())
    }

    private companion object {
        const val CODE_FENCE = "```"
        const val CODE_SPOKEN_NOTICE = "代码已写入会话，"
    }
}

/**
 * Ordered, gapless clause player with a bounded look-ahead synthesis pipeline: while clause N is still synthesizing or
 * playing, clause N + 1 is already synthesizing in the background, so playback never waits between clauses.
 *
 * The class holds no Android dependency: synthesis and PCM output are supplied as suspend lambdas, which keeps the
 * pipeline unit-testable on the JVM.
 */
internal class PhoneClauseSpeaker(
    parentScope: CoroutineScope,
    maxConcurrentSynthesis: Int = 2,
    private val synthesize: suspend (text: String, emitPcm24k: suspend (ByteArray) -> Unit) -> Unit,
    private val onPcm: suspend (ByteArray) -> Unit,
    private val onClauseError: (PhoneTtsClause, Throwable) -> Unit = { _, _ -> },
    private val onFinished: () -> Unit = {},
) {
    private class ClauseAudio(val clause: PhoneTtsClause) {
        /** PCM chunks in playback order; closed once synthesis for this clause has ended. */
        val chunks = Channel<ByteArray>(64)

        @Volatile var startByte = -1L

        /** Bytes handed to the sink so far; the clause's true audio length only once [complete] is set. */
        @Volatile var endByte = -1L

        @Volatile var complete = false
    }

    private val root = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext + root)
    private val cancelled = AtomicBoolean(false)
    private val inbox = Channel<PhoneTtsClause>(Channel.UNLIMITED)
    private val started = Channel<ClauseAudio>(Channel.UNLIMITED)
    private val permits = Channel<Unit>(Channel.UNLIMITED).also { ch ->
        repeat(maxOf(1, maxConcurrentSynthesis)) { ch.trySend(Unit) }
    }
    private val played = CopyOnWriteArrayList<ClauseAudio>()
    private val queuedClauses = AtomicInteger()

    @Volatile private var writtenBytes = 0L

    init {
        scope.launch { feedLoop() }
        scope.launch { playLoop() }
    }

    fun onClause(clause: PhoneTtsClause) {
        if (clause.text.isNotBlank()) queuedClauses.incrementAndGet()
        inbox.trySend(clause)
    }

    /** Codex can keep the turn open while running a tool. Count even clauses still awaiting their first PCM. */
    fun playbackCaughtUp(playedBytes: Long): Boolean {
        val count = played.size
        if (count == 0) return false
        val last = played[count - 1]
        return last.complete && last.endByte > last.startByte && playedBytes >= last.endByte &&
            count == queuedClauses.get() && !cancelled.get()
    }

    /** No further clauses will arrive; playback finishes once everything enqueued so far has been emitted. */
    fun end() {
        inbox.close()
    }

    fun cancel() {
        if (cancelled.compareAndSet(false, true)) root.cancel()
    }

    /** Answer-text char position being spoken at [playedBytes] of the emitted 24 kHz PCM16 stream. */
    fun charPositionAt(playedBytes: Long): Int? {
        var current: ClauseAudio? = null
        for (span in played) {
            if (span.startByte > playedBytes) break
            current = span
        }
        val live = current ?: played.firstOrNull() ?: return null
        val spanChars = live.clause.charEnd - live.clause.charStart
        // While a clause is still being synthesized only part of its audio is known. The remainder is assumed to last
        // at least this long per character, so the reported position can never run ahead of the voice into the next page.
        val knownEnd = if (live.complete) {
            live.endByte
        } else {
            maxOf(live.endByte, live.startByte + spanChars * MIN_BYTES_PER_CHAR)
        }
        val length = (knownEnd - live.startByte).coerceAtLeast(1L)
        val ratio = ((playedBytes - live.startByte).toDouble() / length).coerceIn(0.0, 1.0)
        return live.clause.charStart + (spanChars * ratio).toInt()
    }

    private suspend fun feedLoop() {
        try {
            for (clause in inbox) {
                if (clause.text.isBlank()) continue
                permits.receive()
                val audio = ClauseAudio(clause)
                started.send(audio)
                scope.launch {
                    try {
                        synthesize(clause.text) { pcm ->
                            if (!cancelled.get() && pcm.isNotEmpty()) audio.chunks.send(pcm)
                        }
                    } catch (c: CancellationException) {
                        throw c
                    } catch (t: Throwable) {
                        // A single failed clause must never stall the turn: record the error and continue.
                        runCatching { onClauseError(clause, t) }
                    } finally {
                        audio.chunks.close()
                        permits.send(Unit)
                    }
                }
            }
        } finally {
            started.close()
        }
    }

    private suspend fun playLoop() {
        try {
            for (audio in started) {
                var sawPcm = false
                for (pcm in audio.chunks) {
                    if (cancelled.get()) return
                    try {
                        if (!sawPcm) {
                            sawPcm = true
                            // Registered as playback enters the clause, so the lens follows this clause from its first
                            // sample instead of lingering on the end of the previous one until synthesis has finished.
                            audio.startByte = writtenBytes
                            audio.endByte = writtenBytes
                            played.add(audio)
                        }
                        onPcm(pcm)
                        writtenBytes += pcm.size
                        audio.endByte = writtenBytes
                    } catch (c: CancellationException) {
                        throw c
                    } catch (_: Throwable) {
                        // The sink refused this chunk: keep draining so the turn still reaches its end.
                    }
                }
                audio.complete = true
            }
            if (!cancelled.get()) {
                try {
                    onFinished()
                } catch (_: Throwable) {
                }
            }
        } finally {
            cancel()
        }
    }

    private companion object {
        /** Conservative length of one spoken character in 24 kHz PCM16 bytes (about 250 ms). */
        const val MIN_BYTES_PER_CHAR = 12_000L
    }
}

internal fun escapeSsmlXml(text: String): String = buildString(text.length + 16) {
    for (ch in text) {
        val code = ch.code
        if (code < 0x20 && ch != '\t' && ch != '\n' && ch != '\r') continue
        when (ch) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&apos;")
            else -> append(ch)
        }
    }
}

/**
 * Master 24kHz mono signed 16-bit PCM for open-ear smart glasses transducers:
 * removes DC offset, normalizes vocal RMS to ~-16 LUFS, applies smooth soft-knee saturation at 0.92,
 * trims leading digital silence on chunk 0, and applies raised-cosine edge fades.
 */
internal class OpenEarPcm24kMaster {
    private var chunkIndex = 0
    private var gain: Float? = null

    fun processChunk(rawPcmLe: ByteArray, isFinal: Boolean): ByteArray {
        val sampleCount = rawPcmLe.size / 2
        if (sampleCount <= 0) return ByteArray(0)
        val bb = ByteBuffer.wrap(rawPcmLe, 0, sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN)
        var samples = FloatArray(sampleCount) { bb.short.toFloat() / 32768f }

        if (samples.size >= 240) {
            var sum = 0.0
            for (v in samples) sum += v
            val mean = (sum / samples.size).toFloat()
            for (i in samples.indices) samples[i] -= mean
        }

        if (gain == null) {
            var activeSumSq = 0.0
            var activeCnt = 0
            var allSumSq = 0.0
            for (v in samples) {
                val sq = v.toDouble() * v.toDouble()
                allSumSq += sq
                if (abs(v) > 0.012f) {
                    activeSumSq += sq
                    activeCnt++
                }
            }
            val rms = if (activeCnt >= 360) {
                sqrt(activeSumSq / activeCnt).toFloat()
            } else {
                sqrt(allSumSq / samples.size).toFloat()
            }
            if (rms >= 1e-4f) {
                gain = (0.16f / rms).coerceIn(0.82f, 2.5f)
            }
        }

        val isFirst = chunkIndex == 0
        if (isFirst) {
            var firstNonZero = -1
            for (i in samples.indices) {
                if (abs(samples[i]) > 0.0045f) {
                    firstNonZero = i
                    break
                }
            }
            if (firstNonZero < 0 && !isFinal) {
                return ByteArray(0)
            }
            if (firstNonZero > 360) {
                val trimStart = firstNonZero - 360 // preserve 15ms natural breath onset
                samples = samples.copyOfRange(trimStart, samples.size)
            }
        }
        if (isFinal && samples.size > 1200) {
            var lastVoice = samples.lastIndex
            while (lastVoice > 0 && abs(samples[lastVoice]) <= 0.0035f) {
                lastVoice--
            }
            val keepEnd = minOf(samples.size, lastVoice + 1080) // <= 45ms clean tail
            if (keepEnd < samples.size && keepEnd > 240) {
                samples = samples.copyOfRange(0, keepEnd)
            }
        }
        if (samples.isEmpty()) return ByteArray(0)

        val g = gain ?: 1.0f
        val knee = 0.72f
        val ceil = 0.92f
        val span = ceil - knee
        for (i in samples.indices) {
            var v = samples[i] * g
            val av = abs(v)
            if (av > knee) {
                val compressed = knee + span * tanh(((av - knee) / span).toDouble()).toFloat()
                v = if (v >= 0f) compressed else -compressed
            }
            samples[i] = v.coerceIn(-0.95f, 0.95f)
        }

        if (isFirst) {
            val nIn = minOf(samples.size, 144) // 6ms @ 24kHz
            if (nIn > 1) {
                for (i in 0 until nIn) {
                    val w = (0.5 * (1.0 - cos(Math.PI * i / (nIn - 1)))).toFloat()
                    samples[i] *= w
                }
            }
        }
        if (isFinal) {
            val nOut = minOf(samples.size, 192) // 8ms @ 24kHz
            if (nOut > 1) {
                val start = samples.size - nOut
                for (i in 0 until nOut) {
                    val w = (0.5 * (1.0 + cos(Math.PI * i / (nOut - 1)))).toFloat()
                    samples[start + i] *= w
                }
            }
        }

        chunkIndex++
        val out = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (v in samples) {
            out.putShort((v * 32767f).roundToInt().coerceIn(-32767, 32767).toShort())
        }
        return out.array()
    }
}

/**
 * Parsed MPEG-1 / MPEG-2 / MPEG-2.5 Layer I/II/III audio frame header.
 * Pure Kotlin (zero Android dependencies) so frame framing is 100% unit-testable on the JVM.
 */
internal data class Mp3FrameHeader(
    val frameBytes: Int,
    val sampleRate: Int,
    val samplesPerFrame: Int,
    val bitrateKbps: Int,
    val channels: Int,
    val mpegVersionBits: Int,
    val layerBits: Int,
)

private val MPEG1_L1_KBPS = intArrayOf(0, 32, 64, 96, 128, 160, 192, 224, 256, 288, 320, 352, 384, 416, 448, 0)
private val MPEG1_L2_KBPS = intArrayOf(0, 32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384, 0)
private val MPEG1_L3_KBPS = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0)
private val MPEG2_L1_KBPS = intArrayOf(0, 32, 48, 56, 64, 80, 96, 112, 128, 144, 160, 176, 192, 224, 256, 0)
private val MPEG2_L23_KBPS = intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0)

internal fun parseMp3FrameHeader(buf: ByteArray, offset: Int, limit: Int = buf.size): Mp3FrameHeader? {
    if (offset < 0 || limit > buf.size || limit - offset < 4) return null
    val b0 = buf[offset].toInt() and 0xFF
    val b1 = buf[offset + 1].toInt() and 0xFF
    if (b0 != 0xFF || (b1 and 0xE0) != 0xE0) return null

    val versionBits = (b1 ushr 3) and 0x03
    if (versionBits == 1) return null // 01 reserved
    val layerBits = (b1 ushr 1) and 0x03
    if (layerBits == 0) return null // 00 reserved

    val b2 = buf[offset + 2].toInt() and 0xFF
    val bitrateIdx = (b2 ushr 4) and 0x0F
    if (bitrateIdx == 0 || bitrateIdx == 15) return null
    val srIdx = (b2 ushr 2) and 0x03
    if (srIdx == 3) return null
    val padding = (b2 ushr 1) and 0x01

    val b3 = buf[offset + 3].toInt() and 0xFF
    val channels = if (((b3 ushr 6) and 0x03) == 3) 1 else 2

    val sampleRate = when (versionBits) {
        3 -> when (srIdx) {
            0 -> 44_100
            1 -> 48_000
            else -> 32_000
        }
        2 -> when (srIdx) {
            0 -> 22_050
            1 -> 24_000
            else -> 16_000
        }
        else -> when (srIdx) {
            0 -> 11_025
            1 -> 12_000
            else -> 8_000
        }
    }

    val bitrateKbps = if (versionBits == 3) {
        when (layerBits) {
            3 -> MPEG1_L1_KBPS[bitrateIdx]
            2 -> MPEG1_L2_KBPS[bitrateIdx]
            else -> MPEG1_L3_KBPS[bitrateIdx]
        }
    } else {
        when (layerBits) {
            3 -> MPEG2_L1_KBPS[bitrateIdx]
            else -> MPEG2_L23_KBPS[bitrateIdx]
        }
    }
    if (bitrateKbps <= 0) return null

    val bitrateBps = bitrateKbps * 1_000
    val samplesPerFrame: Int
    val frameBytes: Int
    when (layerBits) {
        3 -> {
            samplesPerFrame = 384
            frameBytes = ((12 * bitrateBps) / sampleRate + padding) * 4
        }
        2 -> {
            samplesPerFrame = 1152
            frameBytes = (144 * bitrateBps) / sampleRate + padding
        }
        else -> {
            if (versionBits == 3) {
                samplesPerFrame = 1152
                frameBytes = (144 * bitrateBps) / sampleRate + padding
            } else {
                // MPEG-2 / MPEG-2.5 Layer III uses 576 samples per frame (72 * bitrate / sampleRate + padding).
                samplesPerFrame = 576
                frameBytes = (72 * bitrateBps) / sampleRate + padding
            }
        }
    }
    if (frameBytes < 24) return null

    return Mp3FrameHeader(
        frameBytes = frameBytes,
        sampleRate = sampleRate,
        samplesPerFrame = samplesPerFrame,
        bitrateKbps = bitrateKbps,
        channels = channels,
        mpegVersionBits = versionBits,
        layerBits = layerBits,
    )
}

internal data class Mp3FrameBatch(
    val bytes: ByteArray,
    val frameCount: Int,
    val sampleRate: Int,
    val totalSamples: Int,
)

/**
 * Reassembles arbitrary network byte slices into complete, sync-aligned MPEG audio frame batches for AOSP
 * `c2.android.mp3.decoder` (`C2SoftMp3Dec`), which drops buffers that begin mid-frame or end on a split frame,
 * and caps each `process()` output block at 9216 bytes (so batches default to <= 4 frames).
 */
internal class Mp3FrameAssembler {
    private var buf = ByteArray(8_192)
    private var readPos = 0
    private var writePos = 0
    private var locked = false
    private var resyncingFromGarbage = false

    val bufferedBytes: Int
        get() = writePos - readPos

    fun append(chunk: ByteArray, offset: Int = 0, length: Int = chunk.size - offset) {
        if (length <= 0) return
        ensureCapacity(length)
        System.arraycopy(chunk, offset, buf, writePos, length)
        writePos += length
    }

    fun hasReadyBatch(maxBytes: Int = DEFAULT_MP3_BATCH_MAX_BYTES, eos: Boolean = false): Boolean =
        advanceToNextValidFrame(maxBytes = maxBytes, eos = eos) != null

    fun pollBatch(
        maxBytes: Int = DEFAULT_MP3_BATCH_MAX_BYTES,
        maxFrames: Int = DEFAULT_MP3_MAX_FRAMES_PER_BUFFER,
        eos: Boolean = false,
    ): Mp3FrameBatch? {
        val first = advanceToNextValidFrame(maxBytes = maxBytes, eos = eos) ?: return null
        val frameCap = maxOf(1, maxFrames)
        var cursor = readPos + first.frameBytes
        var count = 1
        var totalSamples = first.samplesPerFrame

        while (count < frameCap) {
            val avail = writePos - cursor
            if (avail < 4) break
            val next = parseMp3FrameHeader(buf, cursor, writePos) ?: break
            if (next.sampleRate != first.sampleRate) break
            if (avail < next.frameBytes) break
            if ((cursor - readPos) + next.frameBytes > maxBytes) break
            cursor += next.frameBytes
            count++
            totalSamples += next.samplesPerFrame
        }

        val out = buf.copyOfRange(readPos, cursor)
        readPos = cursor
        locked = true
        resyncingFromGarbage = false
        if (readPos == writePos) {
            readPos = 0
            writePos = 0
        }
        if (eos) {
            // Clean up any trailing ID3v1 / truncated tail if no further complete frame remains.
            advanceToNextValidFrame(maxBytes = Int.MAX_VALUE, eos = true)
        }
        return Mp3FrameBatch(
            bytes = out,
            frameCount = count,
            sampleRate = first.sampleRate,
            totalSamples = totalSamples,
        )
    }

    private fun advanceToNextValidFrame(maxBytes: Int, eos: Boolean): Mp3FrameHeader? {
        var pos = readPos
        var skippedGarbage = 0
        while (pos < writePos) {
            val avail = writePos - pos

            // 1. Skip ID3v2 metadata tag if present at frame boundary.
            if (!eos && avail < 3 && isPartialAsciiPrefix(pos, avail, 'I', 'D')) {
                readPos = pos
                return null
            }
            if (avail >= 3 &&
                buf[pos] == 'I'.code.toByte() &&
                buf[pos + 1] == 'D'.code.toByte() &&
                buf[pos + 2] == '3'.code.toByte()
            ) {
                if (avail < 10) {
                    readPos = if (eos) writePos else pos
                    return null
                }
                val verMajor = buf[pos + 3].toInt() and 0xFF
                val verMinor = buf[pos + 4].toInt() and 0xFF
                val flags = buf[pos + 5].toInt() and 0xFF
                val synchInvalid = ((buf[pos + 6].toInt() or buf[pos + 7].toInt() or buf[pos + 8].toInt() or buf[pos + 9].toInt()) and 0x80) != 0
                if (verMajor != 0xFF && verMinor != 0xFF && !synchInvalid) {
                    val tagBody = ((buf[pos + 6].toInt() and 0x7F) shl 21) or
                        ((buf[pos + 7].toInt() and 0x7F) shl 14) or
                        ((buf[pos + 8].toInt() and 0x7F) shl 7) or
                        (buf[pos + 9].toInt() and 0x7F)
                    val footer = if ((flags and 0x10) != 0) 10 else 0
                    val totalTag = 10 + tagBody + footer
                    if (avail < totalTag) {
                        readPos = if (eos) writePos else pos
                        return null
                    }
                    pos += totalTag
                    continue
                }
            }

            // 2. Skip 128-byte ID3v1 "TAG" trailer if encountered at frame boundary.
            if (!eos && avail < 3 && isPartialAsciiPrefix(pos, avail, 'T', 'A')) {
                readPos = pos
                return null
            }
            if (avail >= 3 &&
                buf[pos] == 'T'.code.toByte() &&
                buf[pos + 1] == 'A'.code.toByte() &&
                buf[pos + 2] == 'G'.code.toByte()
            ) {
                if (avail < 128) {
                    readPos = if (eos) writePos else pos
                    return null
                }
                pos += 128
                continue
            }

            // 3. Need at least 4 bytes to inspect an MPEG frame header.
            if (avail < 4) {
                if (eos) {
                    readPos = writePos
                    locked = false
                } else {
                    readPos = pos
                }
                return null
            }

            val header = parseMp3FrameHeader(buf, pos, writePos)
            if (header != null) {
                if (header.frameBytes > maxBytes) {
                    readPos = pos
                    return null
                }
                if (avail < header.frameBytes) {
                    if (eos) {
                        // Truncated partial frame at stream end: drop cleanly so MediaCodec never receives half a frame.
                        readPos = writePos
                        locked = false
                    } else {
                        readPos = pos
                    }
                    return null
                }
                val needsNextSyncCheck = resyncingFromGarbage || skippedGarbage > 0 || (!locked && avail >= header.frameBytes + 4)
                if (needsNextSyncCheck) {
                    val afterPos = pos + header.frameBytes
                    val afterAvail = writePos - afterPos
                    if (afterAvail < 4) {
                        if (!eos) {
                            // Wait for 4 lookahead bytes after skipping garbage to reject false sync words.
                            readPos = pos
                            return null
                        }
                        if (afterAvail == 3 &&
                            buf[afterPos] == 'T'.code.toByte() &&
                            buf[afterPos + 1] == 'A'.code.toByte() &&
                            buf[afterPos + 2] == 'G'.code.toByte()
                        ) {
                            readPos = pos
                            return header
                        }
                        if (afterAvail == 0) {
                            readPos = pos
                            return header
                        }
                    } else if (!looksLikeValidNextBoundary(afterPos)) {
                        // False sync word inside garbage: keep scanning byte-by-byte.
                        pos++
                        skippedGarbage++
                        resyncingFromGarbage = true
                        locked = false
                        continue
                    }
                }
                readPos = pos
                return header
            }

            pos++
            skippedGarbage++
            resyncingFromGarbage = true
            locked = false
        }

        readPos = 0
        writePos = 0
        return null
    }

    private fun isPartialAsciiPrefix(pos: Int, avail: Int, c0: Char, c1: Char): Boolean {
        if (avail == 1) return buf[pos] == c0.code.toByte()
        if (avail == 2) return buf[pos] == c0.code.toByte() && buf[pos + 1] == c1.code.toByte()
        return false
    }

    private fun looksLikeValidNextBoundary(afterPos: Int): Boolean {
        if (parseMp3FrameHeader(buf, afterPos, writePos) != null) return true
        if (writePos - afterPos >= 3) {
            if (buf[afterPos] == 'I'.code.toByte() &&
                buf[afterPos + 1] == 'D'.code.toByte() &&
                buf[afterPos + 2] == '3'.code.toByte()
            ) {
                return true
            }
            if (buf[afterPos] == 'T'.code.toByte() &&
                buf[afterPos + 1] == 'A'.code.toByte() &&
                buf[afterPos + 2] == 'G'.code.toByte()
            ) {
                return true
            }
        }
        return false
    }

    private fun ensureCapacity(extra: Int) {
        if (writePos + extra <= buf.size) return
        val live = writePos - readPos
        if (live + extra <= buf.size) {
            System.arraycopy(buf, readPos, buf, 0, live)
            readPos = 0
            writePos = live
            return
        }
        var newCap = maxOf(buf.size * 2, 8_192)
        while (newCap < live + extra) newCap *= 2
        val next = ByteArray(newCap)
        if (live > 0) System.arraycopy(buf, readPos, next, 0, live)
        buf = next
        readPos = 0
        writePos = live
    }

    companion object {
        const val DEFAULT_MP3_MAX_FRAMES_PER_BUFFER = 4
        const val DEFAULT_MP3_BATCH_MAX_BYTES = 4_096
    }
}

internal val EDGE_IPV4_FIRST_DNS: Dns = object : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val all = Dns.SYSTEM.lookup(hostname)
        val v4 = all.filterIsInstance<Inet4Address>()
        return if (v4.isNotEmpty()) v4 + all.filterNot { it is Inet4Address } else all
    }
}

private val EDGE_PROBE_URI: URI = URI("https://speech.platform.bing.com")

internal fun hasConfiguredSystemProxy(proxySelector: ProxySelector? = ProxySelector.getDefault()): Boolean =
    runCatching {
        proxySelector
            ?.select(EDGE_PROBE_URI)
            ?.any { proxy -> proxy != null && proxy != Proxy.NO_PROXY && proxy.type() != Proxy.Type.DIRECT } == true
    }.getOrDefault(false)

internal fun <T> selectEdgeCandidateClients(
    directClient: T,
    fallbackSystemClient: T,
    hasSystemProxy: Boolean,
): List<Pair<String, T>> = if (hasSystemProxy) {
    listOf("sysProxy" to fallbackSystemClient, "direct" to directClient)
} else {
    listOf("direct" to directClient)
}

internal suspend fun <C> executePhoneTtsRouting(
    preferLocalOffline: Boolean,
    cancelled: AtomicBoolean,
    nowMs: () -> Long,
    getCooldownUntilMs: () -> Long,
    setCooldownUntilMs: (Long) -> Unit,
    cooldownDurationMs: Long = EDGE_CIRCUIT_BREAKER_MS,
    hasSystemProxy: () -> Boolean,
    directClient: C,
    fallbackSystemClient: C,
    streamEdgeOnce: suspend (client: C, clientTag: String, onChunk: suspend (ByteArray) -> Unit) -> Unit,
    synthesizeOffline: suspend () -> Boolean,
    emitPcm24k: suspend (ByteArray) -> Unit,
    onLogWarn: (String) -> Unit = {},
) {
    if (cancelled.get()) return
    if (preferLocalOffline) {
        val ok = synthesizeOffline()
        if (!ok && !cancelled.get()) {
            // A local-only choice must never disclose the response to an online synthesizer.
            throw IllegalStateException("TTS_LOCAL_UNAVAILABLE")
        }
        return
    }

    // 0ms bypass while Edge circuit breaker is open: jump straight to pre-bound local system TTS.
    if (nowMs() < getCooldownUntilMs()) {
        val offlineOk = synthesizeOffline()
        if (offlineOk || cancelled.get()) return
        onLogWarn("Offline system TTS unavailable during Edge cooldown; probing direct Edge")
        streamEdgeOnce(directClient, "directRecovery", emitPcm24k)
        setCooldownUntilMs(0L)
        return
    }

    val candidates = selectEdgeCandidateClients(directClient, fallbackSystemClient, hasSystemProxy())
    var lastError: Throwable? = null
    for ((clientTag, client) in candidates) {
        if (cancelled.get()) return
        if (nowMs() < getCooldownUntilMs()) break
        var emittedAny = false
        try {
            streamEdgeOnce(client, clientTag) { pcm ->
                emittedAny = true
                emitPcm24k(pcm)
            }
            setCooldownUntilMs(0L)
            return
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            lastError = t
            onLogWarn("Edge synthesis failed ($clientTag): ${t.javaClass.simpleName}:${t.message?.take(80)}")
            // Do not replay a prefix that the listener has already heard, or report a partial clause as complete.
            if (emittedAny) throw t
        }
    }

    if (cancelled.get()) return
    setCooldownUntilMs(nowMs() + cooldownDurationMs)
    onLogWarn("Edge circuit breaker open for ${cooldownDurationMs / 1000}s; switching to local system TTS")
    val offlineOk = synthesizeOffline()
    if (!offlineOk) {
        onLogWarn("Offline system TTS fallback also unavailable")
        throw (lastError ?: RuntimeException("TTS_ALL_BACKENDS_FAILED"))
    }
}

/**
 * Build an OkHttpClient configured exclusively for HTTP/1.1 ALPN so Azure Front Door (`speech.platform.bing.com`)
 * never negotiates `h2` and rejects traditional HTTP/1.1 `Upgrade: websocket`.
 */
internal fun newEdgeHttp1ClientBuilder(connectTimeoutMs: Long = EDGE_CONNECT_TIMEOUT_MS): OkHttpClient.Builder =
    OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .dns(EDGE_IPV4_FIRST_DNS)
        .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)

internal fun buildEdgeWebSocketRequest(
    connId: String = EdgeReadAloudDrm.randomConnectionId(),
    secMsGec: String = EdgeReadAloudDrm.generateSecMsGecV2(),
    muid: String = EdgeReadAloudDrm.randomMuid(),
): Request {
    val url = "${EdgeReadAloudDrm.WSS_BASE_URL}&ConnectionId=$connId" +
        "&Sec-MS-GEC=$secMsGec" +
        "&Sec-MS-GEC-Version=${EdgeReadAloudDrm.SEC_MS_GEC_VERSION}"
    return Request.Builder()
        .url(url)
        .header("Pragma", "no-cache")
        .header("Cache-Control", "no-cache")
        .header("Origin", "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold")
        .header(
            "User-Agent",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36 Edg/143.0.0.0",
        )
        .header("Accept-Language", "en-US,en;q=0.9")
        .header("Cookie", "muid=$muid;")
        .build()
}

internal fun buildEdgeSpeechFrames(
    escapedText: String,
    spec: PhoneVoiceSpec,
    reqId: String = EdgeReadAloudDrm.randomConnectionId(),
    ts: String = EdgeReadAloudDrm.edgeDateString(),
): Pair<String, String> {
    val configFrame =
        "X-Timestamp:$ts\r\n" +
            "Content-Type:application/json; charset=utf-8\r\n" +
            "Path:speech.config\r\n\r\n" +
            "{\"context\":{\"synthesis\":{\"audio\":{\"metadataoptions\":{" +
            "\"sentenceBoundaryEnabled\":\"true\",\"wordBoundaryEnabled\":\"false\"}," +
            "\"outputFormat\":\"audio-24khz-48kbitrate-mono-mp3\"}}}}\r\n"

    val ssml =
        "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='en-US'>" +
            "<voice name='${spec.edgeVoice}'>" +
            "<prosody pitch='${spec.pitch}' rate='${spec.rate}' volume='+0%'>" +
            escapedText +
            "</prosody></voice></speak>"

    val ssmlFrame =
        "X-RequestId:$reqId\r\n" +
            "Content-Type:application/ssml+xml\r\n" +
            "X-Timestamp:${ts}Z\r\n" +
            "Path:ssml\r\n\r\n" +
            ssml

    return configFrame to ssmlFrame
}

/**
 * Direct 5G Phone Streaming Neural TTS Engine + Automatic Offline Android System TTS Fallback.
 *
 * Strictly obeys AGENTS.md Redline #9:
 * - Never pre-opens idle WebSockets and never reuses a WebSocket after `turn.end`.
 * - Maintains an IPv4-first HTTP/1.1 OkHttp connection pool (`Proxy.NO_PROXY` direct first, system proxy fallback)
 *   and atomically dispatches `speech.config` + `ssml` back-to-back on every synthesis request.
 * - Incrementally decodes arriving 48kbps 24kHz mono MP3 frames on exact MPEG frame boundaries via Android
 *   `MediaCodec` so the first 24kHz PCM chunk plays out on glasses A2DP in ~0.45–0.7s over 5G with zero DERP traffic.
 */
internal class PhoneNeuralTts(private val context: Context) {
    private class SystemUtteranceStream {
        @Volatile var sampleRate: Int = 0
        @Volatile var channels: Int = 1
        @Volatile var pcm16Streaming: Boolean = false
        @Volatile var streamedBytes: Int = 0
        val chunks = Channel<ByteArray>(Channel.UNLIMITED)
        val done = CompletableDeferred<Boolean>()
    }

    private val directClient: OkHttpClient = newEdgeHttp1ClientBuilder(connectTimeoutMs = EDGE_CONNECT_TIMEOUT_MS)
        .proxy(Proxy.NO_PROXY)
        .build()

    private val fallbackSystemClient: OkHttpClient = newEdgeHttp1ClientBuilder(connectTimeoutMs = EDGE_CONNECT_TIMEOUT_MS)
        .build()

    @Volatile private var edgeCooldownUntilElapsedMs: Long = 0L

    private val systemTtsMutex = Mutex()
    @Volatile private var systemTts: TextToSpeech? = null
    @Volatile private var systemTtsReady: CompletableDeferred<Boolean>? = null
    private val pendingUtterances = java.util.concurrent.ConcurrentHashMap<String, SystemUtteranceStream>()

    /**
     * Warm both IPv4 Edge DNS and the local Android system `TextToSpeech` service binding in the background on startup
     * so offline mode or 5G circuit-breaker fallback speaks in ~0.3s with zero first-use service bind latency.
     */
    fun prewarmDns(scope: CoroutineScope) {
        scope.launch(Dispatchers.IO) {
            runCatching { EDGE_IPV4_FIRST_DNS.lookup("speech.platform.bing.com") }
        }
        scope.launch(Dispatchers.IO) {
            runCatching { ensureSystemTts() }
        }
    }

    suspend fun synthesizeClauseStream(
        text: String,
        voiceId: String,
        preferLocalOffline: Boolean,
        cancelled: AtomicBoolean,
        emitPcm24k: suspend (ByteArray) -> Unit,
    ) {
        val cleaned = text.trim()
        if (cleaned.isEmpty() || cancelled.get()) return
        val spec = PhoneVoiceCatalog.resolve(voiceId)

        executePhoneTtsRouting(
            preferLocalOffline = preferLocalOffline,
            cancelled = cancelled,
            nowMs = { SystemClock.elapsedRealtime() },
            getCooldownUntilMs = { edgeCooldownUntilElapsedMs },
            setCooldownUntilMs = { edgeCooldownUntilElapsedMs = it },
            cooldownDurationMs = EDGE_CIRCUIT_BREAKER_MS,
            hasSystemProxy = { hasConfiguredSystemProxy() },
            directClient = directClient,
            fallbackSystemClient = fallbackSystemClient,
            streamEdgeOnce = { client, clientTag, onChunk ->
                streamEdgeClauseOnce(client, clientTag, cleaned, spec, cancelled, onChunk)
            },
            synthesizeOffline = {
                synthesizeWithSystemTtsFallback(cleaned, cancelled, emitPcm24k)
            },
            emitPcm24k = emitPcm24k,
            onLogWarn = ::logWarn,
        )
    }

    private suspend fun streamEdgeClauseOnce(
        client: OkHttpClient,
        clientTag: String,
        text: String,
        spec: PhoneVoiceSpec,
        cancelled: AtomicBoolean,
        emitPcm24k: suspend (ByteArray) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val escaped = escapeSsmlXml(text)
        if (escaped.isBlank()) return@withContext

        val req = buildEdgeWebSocketRequest()
        val (configFrame, ssmlFrame) = buildEdgeSpeechFrames(escaped, spec)

        // Queue entries: non-empty ByteArray = MP3 audio bytes; empty ByteArray(0) = EOS (`turn.end` or error)
        val mp3Queue = LinkedBlockingDeque<ByteArray>()
        val wsError = AtomicReference<Throwable?>(null)
        val turnEnded = AtomicBoolean(false)
        val sawAudioChunk = AtomicBoolean(false)
        val firstChunkArrived = CountDownLatch(1)

        val ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (cancelled.get()) {
                    webSocket.cancel()
                    mp3Queue.offer(EOS_MARKER)
                    firstChunkArrived.countDown()
                    return
                }
                // Atomic back-to-back dispatch per Redline #9
                webSocket.send(configFrame)
                webSocket.send(ssmlFrame)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.contains("Path:turn.end")) {
                    turnEnded.set(true)
                    mp3Queue.offer(EOS_MARKER)
                    firstChunkArrived.countDown()
                    runCatching { webSocket.close(1000, null) }
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val arr = bytes.toByteArray()
                if (arr.size < 2) return
                val hlen = ((arr[0].toInt() and 0xFF) shl 8) or (arr[1].toInt() and 0xFF)
                val bodyOffset = hlen + 2
                if (hlen <= 0 || bodyOffset > arr.size) return
                val headerAscii = String(arr, 2, hlen, Charsets.ISO_8859_1)
                if (headerAscii.contains("Path:audio") && bodyOffset < arr.size) {
                    val mp3Slice = arr.copyOfRange(bodyOffset, arr.size)
                    if (mp3Slice.isNotEmpty()) {
                        sawAudioChunk.set(true)
                        mp3Queue.offer(mp3Slice)
                        firstChunkArrived.countDown()
                    }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                runCatching { webSocket.close(code, null) }
                mp3Queue.offer(EOS_MARKER)
                firstChunkArrived.countDown()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                mp3Queue.offer(EOS_MARKER)
                firstChunkArrived.countDown()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                // Ignore late close-handshake events after turn.end or explicit cancellation so we never log fake
                // failures or poison the connection pool.
                if (turnEnded.get() || cancelled.get()) {
                    mp3Queue.offer(EOS_MARKER)
                    firstChunkArrived.countDown()
                    return
                }
                val httpCode = response?.code
                if (httpCode == 403) {
                    EdgeReadAloudDrm.adjustClockSkewFromDateHeader(response.header("Date"))
                }
                val wrapped = if (httpCode != null) {
                    RuntimeException("EDGE_WS_HTTP_$httpCode (${t.javaClass.simpleName})", t)
                } else {
                    t
                }
                wsError.compareAndSet(null, wrapped)
                logWarn("Edge WS onFailure ($clientTag): http=${httpCode ?: -1} err=${t.javaClass.simpleName}")
                mp3Queue.offer(EOS_MARKER)
                firstChunkArrived.countDown()
            }
        })

        try {
            val firstChunkDeadlineMs = SystemClock.elapsedRealtime() + EDGE_FIRST_CHUNK_TIMEOUT_MS
            // Polled in short slices so a cancelled turn closes its socket at once instead of after the full wait.
            while (!firstChunkArrived.await(EDGE_POLL_MS, TimeUnit.MILLISECONDS)) {
                if (cancelled.get()) throw CancellationException("phone speech cancelled")
                if (SystemClock.elapsedRealtime() >= firstChunkDeadlineMs) {
                    throw RuntimeException("EDGE_TTS_FIRST_CHUNK_TIMEOUT")
                }
            }
            if (cancelled.get()) throw CancellationException("phone speech cancelled")

            // Fast-fail BEFORE initializing MediaCodec if the handshake failed or closed with zero MP3 audio bytes!
            if (!sawAudioChunk.get()) {
                wsError.get()?.let { throw it }
                if (turnEnded.get() && text.none { it.isLetterOrDigit() }) return@withContext
                throw RuntimeException("EDGE_TTS_CLOSED_BEFORE_AUDIO")
            }

            decodeMp3StreamToPcm24k(mp3Queue, cancelled, turnEnded, wsError, emitPcm24k)
        } finally {
            // Only send an abortive TCP RST (`ws.cancel()`) when exiting abnormally; normal `turn.end` already closed
            // cleanly via `webSocket.close(1000, null)`.
            if (!turnEnded.get()) {
                runCatching { ws.cancel() }
            }
        }
    }

    private suspend fun decodeMp3StreamToPcm24k(
        mp3Queue: LinkedBlockingDeque<ByteArray>,
        cancelled: AtomicBoolean,
        turnEnded: AtomicBoolean,
        wsError: AtomicReference<Throwable?>,
        emitPcm24k: suspend (ByteArray) -> Unit,
    ) {
        val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_MPEG)
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_MPEG, 24_000, 1)
        val assembler = Mp3FrameAssembler()
        val master = OpenEarPcm24kMaster()
        var outSampleRate = 24_000
        var outChannels = 1
        var upstreamEos = false
        var inputEos = false
        var outputEos = false
        var queuedSamples = 0L
        var decodedPcmBytes = 0
        val pendingPcm = ByteArrayOutputStream(16_384)
        var holdbackPcm: ByteArray? = null
        var emittedAnyPcm = false
        var lastProgressMs = SystemClock.elapsedRealtime()
        var outputDrainDeadlineMs = 0L
        val bufInfo = MediaCodec.BufferInfo()

        try {
            codec.configure(format, null, null, 0)
            codec.start()

            while (!outputEos && !cancelled.get()) {
                currentCoroutineContext().ensureActive()

                if (!upstreamEos) {
                    val first = if (assembler.hasReadyBatch(eos = false)) {
                        mp3Queue.poll()
                    } else {
                        mp3Queue.poll(EDGE_POLL_MS, TimeUnit.MILLISECONDS)
                    }
                    if (first != null) {
                        if (first.isEmpty()) {
                            upstreamEos = true
                        } else {
                            assembler.append(first)
                            lastProgressMs = SystemClock.elapsedRealtime()
                            while (!upstreamEos) {
                                val more = mp3Queue.poll() ?: break
                                if (more.isEmpty()) {
                                    upstreamEos = true
                                } else {
                                    assembler.append(more)
                                }
                            }
                        }
                    }
                }

                while (!inputEos && !cancelled.get() && assembler.hasReadyBatch(eos = upstreamEos)) {
                    val inIdx = codec.dequeueInputBuffer(20_000L)
                    if (inIdx < 0) break
                    val inBuf = codec.getInputBuffer(inIdx)
                    if (inBuf == null) {
                        codec.queueInputBuffer(inIdx, 0, 0, 0L, 0)
                        break
                    }
                    inBuf.clear()
                    val maxBytes = minOf(inBuf.remaining(), Mp3FrameAssembler.DEFAULT_MP3_BATCH_MAX_BYTES)
                    val batch = assembler.pollBatch(
                        maxBytes = maxBytes,
                        maxFrames = Mp3FrameAssembler.DEFAULT_MP3_MAX_FRAMES_PER_BUFFER,
                        eos = upstreamEos,
                    )
                    if (batch == null) {
                        codec.queueInputBuffer(inIdx, 0, 0, 0L, 0)
                        break
                    }
                    inBuf.put(batch.bytes)
                    val ptsUs = (queuedSamples * 1_000_000L) / batch.sampleRate.coerceAtLeast(8_000)
                    codec.queueInputBuffer(inIdx, 0, batch.bytes.size, ptsUs, 0)
                    queuedSamples += batch.totalSamples
                    lastProgressMs = SystemClock.elapsedRealtime()
                }

                if (!inputEos && upstreamEos && !assembler.hasReadyBatch(eos = true)) {
                    val inIdx = codec.dequeueInputBuffer(30_000L)
                    if (inIdx >= 0) {
                        val eosPtsUs = (queuedSamples * 1_000_000L) / outSampleRate.coerceAtLeast(8_000)
                        codec.queueInputBuffer(inIdx, 0, 0, eosPtsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputEos = true
                        outputDrainDeadlineMs = SystemClock.elapsedRealtime() + EDGE_OUTPUT_DRAIN_TIMEOUT_MS
                    } else {
                        delay(2)
                    }
                }

                if (!inputEos && !upstreamEos && SystemClock.elapsedRealtime() - lastProgressMs > EDGE_STREAM_STALL_TIMEOUT_MS) {
                    // The service went silent mid-sentence: never leave the turn waiting on a socket that stopped delivering.
                    throw RuntimeException("EDGE_TTS_STREAM_STALLED")
                }

                while (!outputEos && !cancelled.get()) {
                    val outIdx = codec.dequeueOutputBuffer(bufInfo, if (inputEos) 15_000L else 0L)
                    when {
                        outIdx >= 0 -> {
                            val outBuf = codec.getOutputBuffer(outIdx)
                            if (outBuf != null && bufInfo.size > 0) {
                                outBuf.position(bufInfo.offset)
                                outBuf.limit(bufInfo.offset + bufInfo.size)
                                val rawOut = ByteArray(bufInfo.size)
                                outBuf.get(rawOut)
                                val mono24k = normalizeDecodedPcmTo24kMono(rawOut, outSampleRate, outChannels)
                                decodedPcmBytes += mono24k.size
                                pendingPcm.write(mono24k)
                            }
                            if ((bufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                outputEos = true
                            }
                            codec.releaseOutputBuffer(outIdx, false)
                        }
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val of = codec.outputFormat
                            outSampleRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            outChannels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                        else -> break
                    }
                }
                if (inputEos && !outputEos && SystemClock.elapsedRealtime() > outputDrainDeadlineMs) {
                    // The decoder never flagged the end of the stream: what it has emitted is all there is.
                    outputEos = true
                }

                // Emit in ~50 ms chunks while holding one chunk back so the closing fade lands on the true tail. The very
                // first audible chunk is never held back: it cannot be the tail, and holding it would delay the first word.
                val chunkBytes = if (emittedAnyPcm) EDGE_EMIT_BYTES else EDGE_FIRST_EMIT_BYTES
                while (pendingPcm.size() >= chunkBytes && !outputEos) {
                    val all = pendingPcm.toByteArray()
                    pendingPcm.reset()
                    val prev = holdbackPcm
                    val firstStraightOut = prev == null && !emittedAnyPcm
                    val outgoing = if (firstStraightOut) all else prev
                    if (!firstStraightOut) holdbackPcm = all
                    if (outgoing != null && emitMasteredPcm(master, outgoing, isFinal = false, cancelled, emitPcm24k)) {
                        emittedAnyPcm = true
                    }
                }
            }

            if (!cancelled.get()) {
                val tailOut = ByteArrayOutputStream()
                holdbackPcm?.let(tailOut::write)
                if (pendingPcm.size() > 0) tailOut.write(pendingPcm.toByteArray())
                val tailBytes = tailOut.toByteArray()
                if (tailBytes.isNotEmpty()) {
                    emitMasteredPcm(master, tailBytes, isFinal = true, cancelled, emitPcm24k)
                }
            }

            // A completed turn without audio is the service's own answer for unpronounceable text, not a failure to
            // retry. Anything else that ended before `turn.end` is a broken stream.
            if (!turnEnded.get()) {
                throw (wsError.get() ?: RuntimeException("EDGE_TTS_STREAM_INCOMPLETE"))
            }
            if (!cancelled.get() && queuedSamples > 0L && decodedPcmBytes == 0) {
                logWarn("MP3 decoder produced 0 PCM bytes from $queuedSamples queued samples")
                throw RuntimeException("MP3_DECODER_ZERO_OUTPUT")
            }
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }
    }

    private suspend fun emitMasteredPcm(
        master: OpenEarPcm24kMaster,
        pcm: ByteArray,
        isFinal: Boolean,
        cancelled: AtomicBoolean,
        emitPcm24k: suspend (ByteArray) -> Unit,
    ): Boolean {
        if (cancelled.get()) return false
        val mastered = master.processChunk(pcm, isFinal)
        if (mastered.isEmpty()) return false
        emitPcm24k(mastered)
        return true
    }

    private suspend fun ensureSystemTts(): TextToSpeech? = systemTtsMutex.withLock {
        val existing = systemTts
        val existingReady = systemTtsReady
        if (existing != null && existingReady != null) {
            if (withTimeoutOrNull(4_500L) { existingReady.await() } == true) {
                return@withLock existing
            }
            withContext(Dispatchers.Main) { runCatching { existing.shutdown() } }
            systemTts = null
            systemTtsReady = null
        }

        val ready = CompletableDeferred<Boolean>()
        // Android / HyperOS requires TextToSpeech service binding to be constructed on the Main Looper.
        val created = withContext(Dispatchers.Main) {
            lateinit var inst: TextToSpeech
            inst = TextToSpeech(context.applicationContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    runCatching {
                        inst.language = Locale.SIMPLIFIED_CHINESE
                        inst.setSpeechRate(1.06f)
                    }
                    ready.complete(true)
                } else {
                    logWarn("System TextToSpeech onInit failed: status=$status")
                    ready.complete(false)
                }
            }
            inst.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit

                override fun onBeginSynthesis(utteranceId: String?, sampleRateInHz: Int, audioFormat: Int, channelCount: Int) {
                    val sink = utteranceId?.let(pendingUtterances::get) ?: return
                    if (audioFormat == AudioFormat.ENCODING_PCM_16BIT && sampleRateInHz in 8_000..96_000 && channelCount in 1..2) {
                        sink.sampleRate = sampleRateInHz
                        sink.channels = channelCount
                        sink.pcm16Streaming = true
                    }
                }

                override fun onAudioAvailable(utteranceId: String?, audio: ByteArray?) {
                    val sink = utteranceId?.let(pendingUtterances::get) ?: return
                    if (sink.pcm16Streaming && audio != null && audio.isNotEmpty()) {
                        val copy = audio.copyOf()
                        if (sink.chunks.trySend(copy).isSuccess) {
                            sink.streamedBytes += copy.size
                        }
                    }
                }

                override fun onDone(utteranceId: String?) {
                    val sink = utteranceId?.let(pendingUtterances::remove) ?: return
                    sink.chunks.close()
                    sink.done.complete(true)
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    val sink = utteranceId?.let(pendingUtterances::remove) ?: return
                    sink.chunks.close()
                    sink.done.complete(false)
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    logWarn("System TextToSpeech utterance error: code=$errorCode")
                    val sink = utteranceId?.let(pendingUtterances::remove) ?: return
                    sink.chunks.close()
                    sink.done.complete(false)
                }
            })
            inst
        }

        systemTts = created
        systemTtsReady = ready
        val ok = withTimeoutOrNull(4_500L) { ready.await() } == true
        if (!ok) {
            logWarn("System TextToSpeech binding timed out or failed")
            withContext(Dispatchers.Main) { runCatching { created.shutdown() } }
            systemTts = null
            systemTtsReady = null
            return@withLock null
        }
        created
    }

    private suspend fun synthesizeWithSystemTtsFallback(
        text: String,
        cancelled: AtomicBoolean,
        emitPcm24k: suspend (ByteArray) -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        val tts = ensureSystemTts() ?: return@withContext false
        if (cancelled.get()) return@withContext true
        // The system default may itself be a network voice. Require an installed Chinese voice.
        val available = runCatching {
            fun android.speech.tts.Voice.usableOffline() =
                !isNetworkConnectionRequired && locale.language == Locale.CHINESE.language &&
                    TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in features.orEmpty()
            if (tts.voice?.usableOffline() != true) {
                val local = tts.voices.orEmpty().filter { it.usableOffline() }
                    .maxByOrNull { if (it.locale == Locale.SIMPLIFIED_CHINESE) 1 else 0 }
                if (local == null || tts.setVoice(local) != TextToSpeech.SUCCESS) return@runCatching false
            }
            tts.voice?.usableOffline() == true
        }.getOrDefault(false)
        if (!available) return@withContext false
        val uttId = "jarvis-local-${UUID.randomUUID()}"
        val wavFile = File(context.cacheDir, "$uttId.wav")
        val sink = SystemUtteranceStream()
        pendingUtterances[uttId] = sink
        try {
            val rc = tts.synthesizeToFile(text, Bundle(), wavFile, uttId)
            if (rc != TextToSpeech.SUCCESS) {
                logWarn("System TextToSpeech synthesizeToFile returned rc=$rc")
                return@withContext false
            }

            val master = OpenEarPcm24kMaster()
            val pendingPcm = ByteArrayOutputStream(16_384)
            var holdbackPcm: ByteArray? = null
            var emittedAnyPcm = false
            var carryRaw = ByteArray(0)

            val finishedOk = withTimeoutOrNull(12_000L) {
                for (rawChunk in sink.chunks) {
                    if (cancelled.get()) return@withTimeoutOrNull true
                    val frameAlign = sink.channels.coerceAtLeast(1) * 2
                    val combined = if (carryRaw.isEmpty()) rawChunk else carryRaw + rawChunk
                    val usable = (combined.size / frameAlign) * frameAlign
                    carryRaw = if (usable < combined.size) combined.copyOfRange(usable, combined.size) else ByteArray(0)
                    if (usable > 0) {
                        val aligned = if (usable == combined.size) combined else combined.copyOf(usable)
                        val mono24k = normalizeDecodedPcmTo24kMono(aligned, sink.sampleRate, sink.channels)
                        if (mono24k.isNotEmpty()) pendingPcm.write(mono24k)
                    }
                    val chunkBytes = if (emittedAnyPcm) EDGE_EMIT_BYTES else EDGE_FIRST_EMIT_BYTES
                    while (pendingPcm.size() >= chunkBytes && !cancelled.get()) {
                        val all = pendingPcm.toByteArray()
                        pendingPcm.reset()
                        val prev = holdbackPcm
                        val firstStraightOut = prev == null && !emittedAnyPcm
                        val outgoing = if (firstStraightOut) all else prev
                        if (!firstStraightOut) holdbackPcm = all
                        if (outgoing != null && emitMasteredPcm(master, outgoing, isFinal = false, cancelled, emitPcm24k)) {
                            emittedAnyPcm = true
                        }
                    }
                }
                sink.done.await()
            } == true

            if (cancelled.get()) return@withContext true
            if (sink.streamedBytes > 0) {
                val tailOut = ByteArrayOutputStream()
                holdbackPcm?.let(tailOut::write)
                if (pendingPcm.size() > 0) tailOut.write(pendingPcm.toByteArray())
                val tailBytes = tailOut.toByteArray()
                if (tailBytes.isNotEmpty()) {
                    if (emitMasteredPcm(master, tailBytes, isFinal = true, cancelled, emitPcm24k)) {
                        emittedAnyPcm = true
                    }
                }
                if (emittedAnyPcm || finishedOk) return@withContext true
            }

            if (!finishedOk || !wavFile.isFile || wavFile.length() <= 44L) {
                if (!cancelled.get()) logWarn("System TextToSpeech wav incomplete: ok=$finishedOk len=${wavFile.length()}")
                return@withContext false
            }
            val pcm24k = decodeWavTo24kMonoPcm(wavFile.readBytes()) ?: return@withContext false
            val mastered = OpenEarPcm24kMaster().processChunk(pcm24k, isFinal = true)
            var off = 0
            while (off < mastered.size && !cancelled.get()) {
                val end = minOf(off + 4_800, mastered.size)
                emitPcm24k(mastered.copyOfRange(off, end))
                off = end
            }
            true
        } finally {
            if (cancelled.get()) {
                runCatching { tts.stop() }
            }
            pendingUtterances.remove(uttId)?.chunks?.close()
            runCatching { wavFile.delete() }
        }
    }

    private fun logWarn(msg: String) {
        runCatching { Log.w(TTS_LOG_TAG, msg) }
    }
}

private const val TTS_LOG_TAG = "JarvisTts"

internal fun summarizePhoneTtsError(err: Throwable?): String {
    if (err == null) return "TTS_UNAVAILABLE"
    val msg = err.message.orEmpty()
    return when {
        msg.startsWith("EDGE_WS_HTTP_") -> msg.substringBefore(' ').take(24)
        msg.startsWith("EDGE_TTS_") -> msg.take(32)
        msg.startsWith("MP3_DECODER_") -> msg.take(32)
        msg == "TTS_LOCAL_UNAVAILABLE" -> "请先安装手机系统的中文离线语音包"
        msg == "TTS_ALL_BACKENDS_FAILED" -> "离线与在线引擎均不可用"
        else -> err.javaClass.simpleName.ifBlank { "TTS_ERROR" }
    }
}

/** Stand-in for a queued end-of-stream marker once it has been read off the queue. */
private val EOS_MARKER = ByteArray(0)

internal const val EDGE_CONNECT_TIMEOUT_MS = 1_350L
internal const val EDGE_FIRST_CHUNK_TIMEOUT_MS = 1_450L
internal const val EDGE_CIRCUIT_BREAKER_MS = 120_000L
private const val EDGE_STREAM_STALL_TIMEOUT_MS = 5_500L
private const val EDGE_OUTPUT_DRAIN_TIMEOUT_MS = 3_000L
private const val EDGE_POLL_MS = 12L
/** First audible chunk: ~100 ms, wide enough for a stable loudness estimate. */
private const val EDGE_FIRST_EMIT_BYTES = 4_800
/** Later chunks: ~50 ms of 24 kHz PCM16. */
private const val EDGE_EMIT_BYTES = 2_400

internal fun normalizeDecodedPcmTo24kMono(rawLe: ByteArray, sampleRate: Int, channels: Int): ByteArray {
    if (rawLe.size < 2) return ByteArray(0)
    val ch = channels.coerceAtLeast(1)
    val totalShorts = rawLe.size / 2
    val frames = totalShorts / ch
    if (frames <= 0) return ByteArray(0)
    if (ch == 1 && sampleRate == 24_000) return if (rawLe.size % 2 == 0) rawLe else rawLe.copyOf(rawLe.size - 1)

    val srcBuf = ByteBuffer.wrap(rawLe, 0, frames * ch * 2).order(ByteOrder.LITTLE_ENDIAN)
    val mono = ShortArray(frames)
    if (ch == 1) {
        for (i in 0 until frames) mono[i] = srcBuf.short
    } else {
        for (i in 0 until frames) {
            var sum = 0
            for (c in 0 until ch) sum += srcBuf.short.toInt()
            mono[i] = (sum / ch).toShort()
        }
    }
    if (sampleRate == 24_000 || sampleRate <= 0) {
        val out = ByteBuffer.allocate(mono.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (s in mono) out.putShort(s)
        return out.array()
    }
    val outFrames = maxOf(1, (frames.toLong() * 24_000L / sampleRate.toLong()).toInt())
    val out = ByteBuffer.allocate(outFrames * 2).order(ByteOrder.LITTLE_ENDIAN)
    val ratio = sampleRate.toDouble() / 24_000.0
    for (i in 0 until outFrames) {
        val pos = i * ratio
        val idx = pos.toInt().coerceIn(0, frames - 1)
        val nextIdx = (idx + 1).coerceAtMost(frames - 1)
        val frac = (pos - idx).toFloat()
        val interp = mono[idx] * (1f - frac) + mono[nextIdx] * frac
        out.putShort(interp.roundToInt().coerceIn(-32768, 32767).toShort())
    }
    return out.array()
}

internal fun decodeWavTo24kMonoPcm(wavBytes: ByteArray): ByteArray? {
    if (wavBytes.size <= 44) return null
    val bb = ByteBuffer.wrap(wavBytes).order(ByteOrder.LITTLE_ENDIAN)
    if (String(wavBytes, 0, 4, Charsets.US_ASCII) != "RIFF" ||
        String(wavBytes, 8, 4, Charsets.US_ASCII) != "WAVE" ||
        bb.getInt(4) != wavBytes.size - 8
    ) return null
    var offset = 12
    var channels = 0
    var sampleRate = 0
    var bitsPerSample = 0
    var dataOffset = -1
    var dataSize = 0
    while (offset + 8 <= wavBytes.size) {
        val id = String(wavBytes, offset, 4, Charsets.US_ASCII)
        val chunkSize = bb.getInt(offset + 4)
        val bodyStart = offset + 8
        if (chunkSize !in 0..(wavBytes.size - bodyStart)) return null
        if (id == "fmt ") {
            if (chunkSize < 16 || bb.getShort(bodyStart).toInt() != 1) return null
            channels = bb.getShort(bodyStart + 2).toInt()
            sampleRate = bb.getInt(bodyStart + 4)
            bitsPerSample = bb.getShort(bodyStart + 14).toInt()
        } else if (id == "data") {
            dataOffset = bodyStart
            dataSize = chunkSize
            break
        }
        offset = bodyStart + chunkSize + (chunkSize and 1)
    }
    if (channels !in 1..2 || sampleRate !in 8_000..96_000 || bitsPerSample != 16) return null
    if (dataOffset < 0 || dataSize <= 0 || dataSize % (channels * 2) != 0) return null
    return normalizeDecodedPcmTo24kMono(
        wavBytes.copyOfRange(dataOffset, dataOffset + dataSize),
        sampleRate = sampleRate,
        channels = channels,
    )
}
