package com.parallelarc.jarvis.jarvis

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.math.sqrt

internal enum class VoiceCheck(val notice: String) {
    ACCEPTED(""),
    NO_VOICE("没听清人声，请重新唤醒"),
    TOO_SHORT("语音片段太短，请连贯说完问题"),
    MISMATCH("声纹未匹配，请在安静处重试"),
    UNAVAILABLE("声纹验证不可用，请在手机检查声纹"),
}

/** All vectors are unit length. Scores are cosine similarities, not probabilities. */
internal object OwnerPolicy {
    const val DIM = 192
    const val TAKES = 3

    fun unit(vector: FloatArray): FloatArray {
        require(vector.size == DIM)
        val norm = sqrt(vector.sumOf { it.toDouble() * it }).toFloat()
        require(norm.isFinite() && norm > 0f)
        return FloatArray(DIM) { vector[it] / norm }
    }

    private fun score(a: FloatArray, b: FloatArray) = a.indices.sumOf { a[it].toDouble() * b[it] }

    fun template(takes: List<FloatArray>): FloatArray? {
        if (takes.size != TAKES) return null
        val normalized = takes.map(::unit)
        for (i in normalized.indices) for (j in 0 until i) {
            if (score(normalized[i], normalized[j]) < 0.55) return null
        }
        return unit(FloatArray(DIM) { i -> normalized.sumOf { it[i].toDouble() }.toFloat() })
    }

    // Never let one long owner segment vouch for a different speaker later in the turn.
    fun verify(reference: FloatArray, speech: List<FloatArray>, embed: (FloatArray) -> FloatArray): VoiceCheck {
        if (speech.isEmpty()) return VoiceCheck.NO_VOICE
        val owner = unit(reference)
        for (segment in speech) {
            if (segment.size < 10_400) return VoiceCheck.TOO_SHORT
            val window = minOf(segment.size, 40_000)
            var start = 0
            while (true) {
                val clip = segment.copyOfRange(start, start + window)
                if (score(owner, unit(embed(clip))) < 0.55) return VoiceCheck.MISMATCH
                if (start + window == segment.size) break
                start = minOf(start + 32_000, segment.size - window)
            }
        }
        return VoiceCheck.ACCEPTED
    }
}

/** Single process-local inference instance. Only called from worker threads. */
internal object OwnerVoice {
    private var detector: Vad? = null
    private var extractor: SpeakerEmbeddingExtractor? = null

    private fun speech(context: Context, pcm: ByteArray): List<FloatArray> {
        require(pcm.size % 2 == 0)
        val vad = detector ?: Vad(context.assets, VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = "voice/vad.onnx", threshold = 0.60f, minSilenceDuration = 0.38f,
                minSpeechDuration = 0.15f, maxSpeechDuration = 30f, windowSize = 512,
            ),
        )).also { detector = it }
        val input = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val segments = mutableListOf<FloatArray>()
        fun drain() {
            while (!vad.empty()) {
                segments += vad.front().samples
                vad.pop()
            }
        }
        vad.reset()
        vad.clear()
        try {
            while (input.hasRemaining()) {
                vad.acceptWaveform(FloatArray(512) { if (input.hasRemaining()) input.get() / 32768f else 0f })
                drain()
            }
            vad.flush()
            drain()
            return segments
        } finally {
            vad.reset()
            vad.clear()
        }
    }

    private fun embedding(context: Context, samples: FloatArray): FloatArray {
        val engine = extractor ?: SpeakerEmbeddingExtractor(context.assets,
            SpeakerEmbeddingExtractorConfig(model = "voice/owner.onnx", numThreads = 2),
        ).also { extractor = it }
        val stream = engine.createStream()
        return try {
            stream.acceptWaveform(samples, PCM16K_SAMPLE_RATE)
            stream.inputFinished()
            check(engine.isReady(stream))
            engine.compute(stream)
        } finally {
            stream.release()
        }
    }

    @Synchronized
    fun enrollment(context: Context, clips: List<ByteArray>): FloatArray? {
        val takes = clips.map { clip ->
            val parts = speech(context, clip)
            val samples = FloatArray(parts.sumOf { it.size })
            if (samples.size < 24_000) return null
            var offset = 0
            for (part in parts) {
                part.copyInto(samples, offset)
                offset += part.size
            }
            embedding(context, samples)
        }
        return OwnerPolicy.template(takes)
    }

    @Synchronized
    fun verify(context: Context, pair: String?, pcm: ByteArray): VoiceCheck {
        val reference = OwnerProfile.read(context, pair) ?: return VoiceCheck.UNAVAILABLE
        return OwnerPolicy.verify(reference, speech(context, pcm)) { embedding(context, it) }
    }
}

/** No raw enrollment recordings on disk. Pair-bound ciphertext is excluded from Android backup. */
internal object OwnerProfile {
    private const val ALIAS = "jarvis.owner.campplus.v1"
    @Volatile var revision = 0L
        private set

    private fun file(context: Context, pair: String): AtomicFile {
        require(pair.isNotBlank())
        val id = MessageDigest.getInstance("SHA-256").digest(pair.toByteArray()).joinToString("") { "%02x".format(it) }
        return AtomicFile(File(context.noBackupFilesDir, "$ALIAS.$id"))
    }

    fun exists(context: Context, pair: String?) = !pair.isNullOrBlank() && file(context, pair).baseFile.isFile

    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        check(create)
        return KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }

    @Synchronized
    fun save(context: Context, pair: String, vector: FloatArray) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(true))
        cipher.updateAAD(pair.toByteArray())
        val bytes = ByteBuffer.allocate(OwnerPolicy.DIM * 4)
        bytes.asFloatBuffer().put(OwnerPolicy.unit(vector))
        val encrypted = cipher.iv + cipher.doFinal(bytes.array())
        val target = file(context, pair)
        val stream = target.startWrite()
        try {
            stream.write(encrypted)
            target.finishWrite(stream)
            revision++
        } catch (failure: Throwable) {
            target.failWrite(stream)
            throw failure
        }
    }

    @Synchronized
    fun read(context: Context, pair: String?): FloatArray? {
        if (pair.isNullOrBlank() || !exists(context, pair)) return null
        val bytes = file(context, pair).readFully()
        require(bytes.size == 12 + OwnerPolicy.DIM * 4 + 16)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(pair.toByteArray())
        val floats = ByteBuffer.wrap(cipher.doFinal(bytes, 12, bytes.size - 12)).asFloatBuffer()
        return FloatArray(OwnerPolicy.DIM).also { floats.get(it) }
    }

    @Synchronized
    fun delete(context: Context, pair: String) {
        file(context, pair).delete()
        revision++
        check(!exists(context, pair))
    }
}
