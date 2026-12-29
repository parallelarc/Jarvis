package com.parallelarc.jarvis.jarvis

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.annotation.Keep
import java.io.File
import java.security.DigestInputStream
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

internal enum class SpeechVoice(val id: String, val backend: String, val title: String, val detail: String) {
    MEI("mei", "neutts", "Mei", "NeuTTS · 默认音色 · 离线合成"),
    XIAO_AI("xiaoai", "xiaomi", "小爱", "小爱语音引擎可能联网合成");

    fun renderer(
        xiaoAi: suspend (String, suspend (ByteArray) -> Unit) -> Unit,
        neu: suspend (String, suspend (ByteArray) -> Unit) -> Unit,
    ): suspend (String, suspend (ByteArray) -> Unit) -> Unit = when (this) {
        XIAO_AI -> xiaoAi
        MEI -> neu
    }

    companion object {
        /** Bundled builds always use offline Mei; builds without local weights fall back to XiaoAi. */
        fun resolved(bundled: Boolean): SpeechVoice = if (bundled) MEI else XIAO_AI

        fun saved(id: String?, bundled: Boolean): SpeechVoice = resolved(bundled)
    }
}

private fun term(pattern: String) = Regex("""(?i)(?<![a-z0-9_])(?:$pattern)(?![a-z0-9_])""")
private val jarvisName = term("jarvis")
private val macMini = term("""mac\s*mini""")
private val wifi = term("""wi[-‐‑ ]?fi(?: *网络)?""")
private val appName = term("app")
private val twoUnits = Regex("""(?<![0-9a-zA-Z.])2 *(?=分钟|小时)""")

// Use explicit minutes so the model won't read 3:45 as 三点三刻. Leave timestamps with seconds intact.
private val clockTime = Regex(
    """(?<![0-9a-zA-Z_.])(?<![0-9][:：])([01]?[0-9]|2[0-3])(?:[:：]([0-5][0-9])| *[点时] *([0-5]?[0-9]) *分(?!钟))(?![0-9]|[:：][0-9])"""
)
private const val digits = "零一二三四五六七八九"

private fun clockNumber(n: Int): String = buildString {
    if (n >= 20) append(digits[n / 10])
    if (n >= 10) append('十')
    if (n == 0 || n % 10 != 0) append(digits[n % 10])
}

private fun spokenClock(match: MatchResult): String {
    val (h, colonMinutes, wordMinutes) = match.destructured
    val hour = if (h.toInt() == 2) "两" else clockNumber(h.toInt())
    val minutes = colonMinutes.ifEmpty { wordMinutes }.toInt()
    return hour + "点" + when (minutes) {
        0 -> "整"
        30 -> "半"
        in 1..9 -> "零" + clockNumber(minutes) + "分"
        else -> clockNumber(minutes) + "分"
    }
}

// Normalize only the model input. The lens, history and playback offsets use the original clause.
private fun neuSpeechText(raw: String): String = raw.replace('\u0000', ' ')
    .replace(jarvisName, "贾维斯")
    .replace(macMini, "麦克迷你")
    .replace(wifi, "无线网络")
    .replace(appName, "应用")
    .replace(clockTime, ::spokenClock)
    .replace(twoUnits, "两")
    .trim()

// Keep model input short enough for Mini 1's 30-second limit.
private val ttsBreaks = "。！？；，、,;!?\n "

internal fun neuSegments(raw: String): List<String> {
    var text = neuSpeechText(raw)
    return buildList {
        while (text.isNotEmpty()) {
            var end = minOf(text.length, 64)
            if (end < text.length) {
                val split = text.lastIndexOfAny(ttsBreaks.toCharArray(), end - 1)
                if (split >= 24) end = split + 1
                if (text[end - 1].isHighSurrogate()) end--
            }
            val segment = text.take(end).trim()
            if (segment.any { it.isLetterOrDigit() }) add(segment)
            text = text.drop(end).trimStart()
        }
    }
}

@Keep
internal object NeuNative {
    init { System.loadLibrary("jarvis_neutts") }
    external fun open(directory: String): Boolean
    external fun render(voicePath: String, transcript: String, text: ByteArray, sink: NeuSink): Boolean
}

@Keep
internal fun interface NeuSink {
    fun accept(pcm: ByteArray): Boolean
}

// The native model lives for the app process. Warm-up and speech share the same lock.
internal object NeuTts {
    private val lock = Mutex()
    private data class Prompt(val file: File, val transcript: String)
    private var loaded: Prompt? = null

    fun prepare(context: Context, scope: CoroutineScope) {
        scope.launch(Dispatchers.IO) {
            try {
                lock.withLock { load(context) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("JarvisTts", "NeuTTS load failed: ${e.javaClass.simpleName}")
            } catch (_: LinkageError) {
                Log.w("JarvisTts", "NeuTTS library unavailable")
            }
        }
    }

    private fun load(context: Context): Prompt {
        loaded?.let { return it }
        val start = SystemClock.elapsedRealtime()
        val manifest = JSONObject(context.assets.open("neutts/manifest.json").bufferedReader().use { it.readText() })
        val files = manifest.getJSONObject("files")
        val root = File(context.noBackupFilesDir, "neutts")
        for (name in files.keys()) {
            val target = File(root, name)
            val expected = files.getString(name)
            if (target.isFile && target.inputStream().use { it.sha256() } == expected) continue
            target.parentFile!!.mkdirs()
            val staged = File(target.parentFile, target.name + ".part")
            context.assets.open("neutts/$name").use { input ->
                staged.outputStream().use { output -> input.copyTo(output) }
            }
            check(staged.inputStream().use { it.sha256() } == expected && staged.renameTo(target))
        }
        val prompt = Prompt(File(root, "mei.mtv"), manifest.getJSONObject("voices").getString("mei"))
        check(NeuNative.open(root.path))
        // Upgrades retain noBackupFilesDir. Remove only obsolete bundled prompts.
        File(root, "wei.mtv").delete()
        File(root, "hao.mtv").delete()
        loaded = prompt
        Log.i("JarvisTts", "NeuTTS ready, loadMs=${SystemClock.elapsedRealtime() - start}")
        return prompt
    }

    private fun java.io.InputStream.sha256(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        val input = DigestInputStream(this, digest)
        while (input.read(buffer) != -1) { /* hash packaged assets before native code maps them */ }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    suspend fun synthesize(context: Context, text: String, emit: suspend (ByteArray) -> Unit) {
        val segments = neuSegments(text)
        if (segments.isEmpty()) return
        channelFlow {
            lock.withLock {
                val (file, transcript) = load(context)
                val sink = NeuSink { pcm -> isActive && trySendBlocking(pcm).isSuccess }
                for (part in segments) {
                    currentCoroutineContext().ensureActive()
                    val ok = NeuNative.render(file.path, transcript, part.toByteArray(), sink)
                    currentCoroutineContext().ensureActive()
                    check(ok) { "NEUTTS_INCOMPLETE" }
                }
            }
        }.buffer(4).flowOn(Dispatchers.IO).collect { emit(it) }
    }
}
