package com.parallelarc.jarvis.jarvis

import androidx.annotation.StringRes
import com.parallelarc.jarvis.R
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.SpeechSegment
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

internal enum class VoiceMode { UNCONFIGURED, OWNER, SPEECH_ONLY }

internal enum class VoiceCheck(@StringRes val notice: Int? = null) {
    ACCEPTED,
    NO_VOICE(R.string.lens_retry),
    TOO_SHORT(R.string.lens_short),
    CONFIRM(R.string.lens_check),
    MISMATCH(R.string.lens_mismatch),
    UNAVAILABLE(R.string.lens_unavailable),
}

/** All vectors are unit length. Scores are cosine similarities, not probabilities. */
internal object OwnerPolicy {
    const val DIM = 192
    const val TAKES = 3
    const val ENROLLMENT_STEPS = TAKES + 1
    private const val MIN_SAMPLES = 6_400 // 400 ms at 16 kHz, across the entire turn
    private const val SHORT_WORD = 19_200 // 1.2 seconds
    private const val EDGE = 11_520 // 720 ms at either end of a sustained phrase
    private const val MIN_MATCH = 0.55
    private const val STRONG_MATCH = 0.68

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
            if (score(normalized[i], normalized[j]) < MIN_MATCH) return null
        }
        return unit(FloatArray(DIM) { i -> normalized.sumOf { it[i].toDouble() }.toFloat() })
    }

    // A held-out question must pass the exact runtime policy without contributing to the template.
    fun testedTemplate(
        takes: List<FloatArray>, test: List<SpeechSegment>, embed: (FloatArray) -> FloatArray,
    ): FloatArray? {
        val candidate = template(takes) ?: return null
        if (test.sumOf { it.samples.size } < 24_000) return null
        return candidate.takeIf { verify(it, test, embed) == VoiceCheck.ACCEPTED }
    }

    fun check(
        mode: VoiceMode,
        speech: List<SpeechSegment>,
        reference: () -> FloatArray?,
        embed: (FloatArray) -> FloatArray,
    ): VoiceCheck = when (mode) {
        VoiceMode.UNCONFIGURED -> VoiceCheck.UNAVAILABLE
        VoiceMode.SPEECH_ONLY -> if (speech.any { it.samples.isNotEmpty() }) VoiceCheck.ACCEPTED else VoiceCheck.NO_VOICE
        VoiceMode.OWNER -> reference()?.let { verify(it, speech, embed) } ?: VoiceCheck.UNAVAILABLE
    }

    // Give each voiced sample one vote, even at the overlapping end of a long phrase.
    // A doubtful syllable can require a tap, but an unrelated speaker vetoes the whole turn.
    fun verify(reference: FloatArray, speech: List<SpeechSegment>, embed: (FloatArray) -> FloatArray): VoiceCheck {
        if (speech.isEmpty()) return VoiceCheck.NO_VOICE
        val total = speech.sumOf { it.samples.size }
        if (total < MIN_SAMPLES) return VoiceCheck.TOO_SHORT
        val owner = unit(reference)
        var weighted = 0.0
        var strongest = 0.0
        var weakest = 1.0
        var uncertain = false
        var previous: FloatArray? = null
        for (part in speech) {
            val segment = part.samples
            if (segment.size < 3_200) {
                // Too little speech for an independent embedding. Never silently discard a negation.
                uncertain = true
                continue
            }
            val window = minOf(segment.size, 40_000)
            var start = 0
            var covered = 0
            while (true) {
                val end = start + window
                val voice = unit(embed(segment.copyOfRange(start, end)))
                val match = score(owner, voice)
                val continuity = previous?.let { score(it, voice) } ?: 1.0
                // A sub-second consonant or syllable is a poor speaker sample. It can require
                // explicit confirmation, never authorize a turn on its own with a weak score.
                if (window < 8_000) {
                    if (match <= 0.0 || continuity <= 0.0) return VoiceCheck.MISMATCH
                } else if (match < 0.30 || continuity < 0.25) return VoiceCheck.MISMATCH
                if (match < (if (window < SHORT_WORD) 0.50 else 0.65) || continuity < 0.50) uncertain = true
                weighted += match * (end - covered)
                strongest = maxOf(strongest, match)
                weakest = minOf(weakest, match)
                previous = voice
                covered = end
                if (end == segment.size) break
                start = minOf(start + 32_000, segment.size - window)
            }
            // With no pause, the longer voice can mask a brief speaker change at either end.
            // These probes are guards only. Never let them increase the weighted score.
            if (segment.size >= 32_000) {
                for (offset in intArrayOf(0, segment.size - EDGE)) {
                    val edge = score(owner, unit(embed(segment.copyOfRange(offset, offset + EDGE))))
                    if (edge < 0.25) return VoiceCheck.MISMATCH
                    if (edge < 0.60) uncertain = true
                }
            }
        }
        val mean = weighted / total
        return when {
            mean < MIN_MATCH -> VoiceCheck.MISMATCH
            !uncertain && mean >= STRONG_MATCH && strongest - weakest <= 0.30 -> VoiceCheck.ACCEPTED
            total >= SHORT_WORD && strongest >= STRONG_MATCH -> VoiceCheck.CONFIRM
            else -> VoiceCheck.MISMATCH
        }
    }
}

internal const val VAD_WINDOW_SAMPLES = 512

// Keep live detection independent of the state used to segment the full recording for verification.
internal fun newVoiceDetector(context: Context, minSpeechSeconds: Float, minSilenceSeconds: Float = 0.38f) =
    Vad(context.assets, VadModelConfig(
        sileroVadModelConfig = SileroVadModelConfig(
            model = "voice/vad.onnx", threshold = 0.60f, minSilenceDuration = minSilenceSeconds,
            minSpeechDuration = minSpeechSeconds, maxSpeechDuration = 30f, windowSize = VAD_WINDOW_SAMPLES,
        ),
    ))

/** Shared enrollment and verification state. Only called from worker threads. */
internal object OwnerVoice {
    private var detector: Vad? = null
    private var speakerDetector: Vad? = null
    private var extractor: SpeakerEmbeddingExtractor? = null

    private fun speech(context: Context, pcm: ByteArray, checkingSpeaker: Boolean = false): List<SpeechSegment> {
        require(pcm.size % 2 == 0)
        // Shorter starts expose brief interjections that the normal activity detector can skip.
        val vad = if (checkingSpeaker) {
            speakerDetector ?: newVoiceDetector(context, minSpeechSeconds = 0.064f, minSilenceSeconds = 0.26f).also { speakerDetector = it }
        } else {
            detector ?: newVoiceDetector(context, minSpeechSeconds = 0.15f).also { detector = it }
        }
        val input = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val segments = mutableListOf<SpeechSegment>()
        fun drain() {
            while (!vad.empty()) {
                segments += vad.front()
                vad.pop()
            }
        }
        vad.reset()
        vad.clear()
        try {
            while (input.hasRemaining()) {
                vad.acceptWaveform(FloatArray(VAD_WINDOW_SAMPLES) { if (input.hasRemaining()) input.get() / 32768f else 0f })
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
        if (clips.size != OwnerPolicy.ENROLLMENT_STEPS) return null
        val takes = clips.take(OwnerPolicy.TAKES).map { clip ->
            val parts = speech(context, clip).map { it.samples }
            val samples = FloatArray(parts.sumOf { it.size })
            if (samples.size < 24_000) return null
            var offset = 0
            for (part in parts) {
                part.copyInto(samples, offset)
                offset += part.size
            }
            embedding(context, samples)
        }
        return OwnerPolicy.testedTemplate(takes, speech(context, clips.last(), checkingSpeaker = true)) { embedding(context, it) }
    }

    @Synchronized
    fun verify(context: Context, pair: String?, pcm: ByteArray): VoiceCheck {
        val mode = OwnerProfile.mode(context, pair)
        val parts = speech(context, pcm, checkingSpeaker = mode == VoiceMode.OWNER)
        // Timing only. Offsets distinguish a short onset near the wake cue from a trailing syllable.
        val voiceMs = parts.sumOf { it.samples.size } / 16
        val shortestMs = (parts.minOfOrNull { it.samples.size } ?: 0) / 16
        val spans = parts.joinToString(limit = 4) { "${it.start / 16}+${it.samples.size / 16}" }
        android.util.Log.d("JarvisVoice", "captureMs=${pcm.size / PCM16K_BYTES_PER_MS} " +
            "mode=$mode segments=${parts.size} voiceMs=$voiceMs shortestMs=$shortestMs spansMs=[$spans]")
        return OwnerPolicy.check(mode, parts, { OwnerProfile.read(context, pair) }) { embedding(context, it) }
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

    // Replace the encrypted template atomically with an explicit per-pair choice. Losing a file
    // or failing to decrypt a profile must never enable speech-only submission.
    private val speechOnly = "jarvis.voice.speech-only.v1".toByteArray()
    private const val PROFILE_SIZE = 12 + OwnerPolicy.DIM * 4 + 16

    fun modeOf(bytes: ByteArray): VoiceMode = when {
        bytes.contentEquals(speechOnly) -> VoiceMode.SPEECH_ONLY
        bytes.size == PROFILE_SIZE -> VoiceMode.OWNER
        else -> VoiceMode.UNCONFIGURED
    }

    @Synchronized
    fun mode(context: Context, pair: String?): VoiceMode {
        if (pair.isNullOrBlank()) return VoiceMode.UNCONFIGURED
        val target = file(context, pair)
        if (!target.baseFile.isFile) return VoiceMode.UNCONFIGURED
        return runCatching { modeOf(target.readFully()) }.getOrDefault(VoiceMode.UNCONFIGURED)
    }

    fun configured(context: Context, pair: String?) = mode(context, pair) != VoiceMode.UNCONFIGURED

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
        replace(file(context, pair), cipher.iv + cipher.doFinal(bytes.array()))
    }

    private fun replace(target: AtomicFile, contents: ByteArray) {
        val stream = target.startWrite()
        try {
            stream.write(contents)
            target.finishWrite(stream)
            revision++
            check(target.readFully().contentEquals(contents))
        } catch (failure: Throwable) {
            target.failWrite(stream)
            throw failure
        }
    }

    @Synchronized
    fun read(context: Context, pair: String?): FloatArray? {
        if (pair.isNullOrBlank()) return null
        val bytes = file(context, pair).readFully()
        require(bytes.size == PROFILE_SIZE)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(pair.toByteArray())
        val floats = ByteBuffer.wrap(cipher.doFinal(bytes, 12, bytes.size - 12)).asFloatBuffer()
        return FloatArray(OwnerPolicy.DIM).also { floats.get(it) }
    }

    @Synchronized
    fun useSpeechOnly(context: Context, pair: String) {
        replace(file(context, pair), speechOnly)
    }
}
