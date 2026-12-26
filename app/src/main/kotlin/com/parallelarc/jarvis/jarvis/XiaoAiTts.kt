package com.parallelarc.jarvis.jarvis

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal const val XIAOAI_PACKAGE = "com.xiaomi.mibrain.speech"

// Android can silently bind a different service if its preferred package is unavailable.
// Only allow a configuration in which the framework has no second engine to select.
internal fun xiaoAiOnly(packages: Collection<String>): Boolean =
    packages.isNotEmpty() && packages.all { it == XIAOAI_PACKAGE }

internal fun isOfflineChinese(locale: Locale, networkRequired: Boolean, features: Set<String>): Boolean =
    locale.language == Locale.CHINESE.language &&
        !networkRequired && TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in features

private fun Voice.isUsable() =
    name == "zh" && isOfflineChinese(locale, isNetworkConnectionRequired, features.orEmpty())

// Consecutive spoken counts can lose their last digit when each digit has its own pause.
// Limit this to standalone counts. Do not rewrite monetary amounts, lists of alternatives or the HUD.
private val spokenCount = Regex("""(?<![^。！？!?：:])([一二三四五六七八九](?:[、，,] *[一二三四五六七八九]){2,8})(?=[。！？!?]|$)""")

internal fun xiaoAiSpeechText(text: String): String = spokenCount.replace(text) { match ->
    val digits = match.value.filter { it in "一二三四五六七八九" }
    if (digits in "一二三四五六七八九") digits else match.value
}

/** The bridge owns one engine. Only a complete, validated in-memory WAV reaches the glasses player. */
internal class XiaoAiTts(context: Context) {
    private val app = context.applicationContext
    private val lock = Mutex()
    private var engine: TextToSpeech? = null
    private var sequence = 0L

    fun prepare(scope: CoroutineScope) {
        scope.launch(Dispatchers.IO) {
            try {
                lock.withLock { connect() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("JarvisTts", "XiaoAi initialization failed: ${e.javaClass.simpleName}")
            }
        }
    }

    private suspend fun connect(): TextToSpeech {
        engine?.let { return it }
        val start = SystemClock.elapsedRealtime()
        val services = app.packageManager.queryIntentServices(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0)
        check(xiaoAiOnly(services.map { it.serviceInfo.packageName })) { "XIAOAI_SERVICE_REQUIRED" }
        val ready = CompletableDeferred<Int>()
        var created: TextToSpeech? = null
        try {
            withContext(Dispatchers.Main.immediate) {
                created = TextToSpeech(app, { ready.complete(it) }, XIAOAI_PACKAGE)
            }
            val tts = checkNotNull(created)
            check(withTimeoutOrNull(5_000) { ready.await() } == TextToSpeech.SUCCESS) { "XIAOAI_INIT" }
            check(xiaoAiOnly(tts.engines.map { it.name })) { "XIAOAI_BINDING" }
            val voice = tts.voices.orEmpty().firstOrNull { it.isUsable() }
            checkNotNull(voice) { "XIAOAI_NO_OFFLINE_VOICE" }
            check(tts.setVoice(voice) == TextToSpeech.SUCCESS && tts.voice?.name == voice.name) { "XIAOAI_VOICE" }
            check(tts.setSpeechRate(1.06f) == TextToSpeech.SUCCESS) { "XIAOAI_RATE" }
            engine = tts
            Log.i("JarvisTts", "XiaoAi ready, loadMs=${SystemClock.elapsedRealtime() - start}")
            return tts
        } finally {
            if (engine == null) created?.shutdown()
        }
    }

    suspend fun synthesize(text: String, emit: suspend (ByteArray) -> Unit) {
        if (text.none { it.isLetterOrDigit() }) return
        val pcm = withContext(Dispatchers.IO) {
            lock.withLock {
                val tts = connect()
                try {
                    val voice = tts.voice
                    check(voice?.isUsable() == true) { "XIAOAI_VOICE_CHANGED" }
                    render(tts, xiaoAiSpeechText(text))
                } catch (e: CancellationException) {
                    tts.stop()
                    throw e
                } catch (e: Exception) {
                    engine = null
                    tts.shutdown()
                    throw e
                }
            }
        }
        currentCoroutineContext().ensureActive()
        emit(pcm)
    }

    private suspend fun render(tts: TextToSpeech, text: String): ByteArray {
        val id = "jarvis-${++sequence}"
        val done = CompletableDeferred<Boolean>()
        val listener = object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit
            override fun onDone(utteranceId: String?) = finish(utteranceId, true)
            override fun onStop(utteranceId: String?, interrupted: Boolean) = finish(utteranceId, false)
            @Deprecated("Required by UtteranceProgressListener")
            override fun onError(utteranceId: String?) = finish(utteranceId, false)
            override fun onError(utteranceId: String?, errorCode: Int) = finish(utteranceId, false)

            private fun finish(utteranceId: String?, success: Boolean) {
                if (utteranceId == id) done.complete(success)
            }
        }
        check(tts.setOnUtteranceProgressListener(listener) == TextToSpeech.SUCCESS)
        // The engine owns its write position until onDone. Never mix callback fragments and file output.
        val fd = Os.memfd_create("jarvis-tts", 0)
        try {
            ParcelFileDescriptor.dup(fd).use { target ->
                // Request embedded synthesis as well as the local-capable voice. The service controls networking.
                val params = Bundle().apply {
                    @Suppress("DEPRECATION")
                    putString(TextToSpeech.Engine.KEY_FEATURE_EMBEDDED_SYNTHESIS, "true")
                }
                check(tts.synthesizeToFile(text, params, target, id) == TextToSpeech.SUCCESS) { "XIAOAI_REQUEST" }
                check(withTimeoutOrNull(12_000) { done.await() } == true) { "XIAOAI_INCOMPLETE" }
            }
            val size = Os.fstat(fd).st_size
            check(size in 45L..16_777_216L) { "XIAOAI_SIZE" }
            val wav = ByteArray(size.toInt())
            Os.lseek(fd, 0L, OsConstants.SEEK_SET)
            var offset = 0
            while (offset < wav.size) {
                val n = Os.read(fd, wav, offset, wav.size - offset)
                check(n > 0) { "XIAOAI_SHORT_READ" }
                offset += n
            }
            return checkNotNull(decodeWavTo24kMonoPcm(wav)) { "XIAOAI_INVALID_WAV" }
        } finally {
            Os.close(fd)
        }
    }
}
