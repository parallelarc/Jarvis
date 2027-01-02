package com.parallelarc.jarvis.jarvis

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/** Microphone wire format shared by the glasses stream and the phone recorder: 16 kHz, 16-bit, mono, little-endian PCM. */
internal const val PCM16K_SAMPLE_RATE = 16_000
internal const val PCM16K_BYTES_PER_MS = PCM16K_SAMPLE_RATE * 2 / 1_000
internal const val PCM16K_BYTES_PER_SEC = PCM16K_SAMPLE_RATE * 2L

internal fun pcm16LeRms(pcm16Le: ByteArray, sampleCount: Int = pcm16Le.size / 2): Double {
    if (sampleCount <= 0) return 0.0
    var sumSq = 0.0
    var i = 0
    val limit = minOf(pcm16Le.size, sampleCount * 2) - 1
    while (i < limit) {
        val sample = ((pcm16Le[i + 1].toInt() shl 8) or (pcm16Le[i].toInt() and 0xFF)).toShort().toDouble() / 32768.0
        sumSq += sample * sample
        i += 2
    }
    val counted = i / 2
    return if (counted > 0) sqrt(sumSq / counted) else 0.0
}

/** Pure-Kotlin RIFF WAV encoder: the container used when the platform AAC encoder is unavailable. */
internal fun encodePcm16LeToWavBytes(
    pcm: ByteArray,
    sampleRate: Int = PCM16K_SAMPLE_RATE,
    channels: Int = 1,
): ByteArray {
    val blockAlign = 2 * channels
    val dataSize = pcm.size - (pcm.size % blockAlign)
    val byteRate = sampleRate * blockAlign
    val out = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
    out.put("RIFF".toByteArray(Charsets.US_ASCII))
        .putInt(36 + dataSize)
        .put("WAVE".toByteArray(Charsets.US_ASCII))
        .put("fmt ".toByteArray(Charsets.US_ASCII))
        .putInt(16)
        .putShort(1)
        .putShort(channels.toShort())
        .putInt(sampleRate)
        .putInt(byteRate)
        .putShort(blockAlign.toShort())
        .putShort(16)
        .put("data".toByteArray(Charsets.US_ASCII))
        .putInt(dataSize)
        .put(pcm, 0, dataSize)
    return out.array()
}

/**
 * Lightweight energy VAD endpoint detector for one phone-owned voice turn.
 *
 * A turn is "opened" once [OPEN_SPEECH_MS] of voice has accumulated. Before that, exceeding [noSpeechTimeoutSec]
 * yields `no_speech`; afterwards, a trailing pause of [PAUSE_SUBMIT_MS] ([PAUSE_SUBMIT_LONG_MS] once the turn is longer
 * than [LONG_TURN_MS]) yields `submit`. Every turn is force-submitted at [MAX_DURATION_MS].
 */
internal class PhoneAudioTurnRecorder(
    private val autoEndpoint: Boolean = true,
    private val noSpeechTimeoutSec: Double = DEFAULT_NO_SPEECH_TIMEOUT_SEC,
) {
    companion object {
        const val VOICE_ACTIVE_RMS = 0.012
        const val PAUSE_RMS = 0.0065
        const val OPEN_SPEECH_MS = 240L
        const val PAUSE_SUBMIT_MS = 1_350L
        const val PAUSE_SUBMIT_LONG_MS = 1_850L
        const val LONG_TURN_MS = 10_000L
        const val MAX_DURATION_MS = 120_000L
        const val AUDIBLE_MS = 100L
        const val DECISION_SUBMIT = "submit"
        const val DECISION_NO_SPEECH = "no_speech"

        private const val SAMPLES_PER_MS = PCM16K_SAMPLE_RATE / 1_000L
    }

    // Sample offsets exclude the leading wait and the endpoint detector's trailing silence.
    var firstVoiceMs: Long? = null
        private set
    var lastVoiceMs: Long? = null
        private set
    var recordingEpochMs: Long? = null
    var openingContext: String? = null

    var totalSamples = 0L
        private set
    var voicedSamples = 0L
        private set
    var audibleSamples = 0L
        private set
    var quietSamples = 0L
        private set
    var startedAtMs = -1L
        private set
    var finished = false
        private set

    val durationMs: Long get() = totalSamples / SAMPLES_PER_MS
    val opened: Boolean get() = voicedSamples >= OPEN_SPEECH_MS * SAMPLES_PER_MS
    val trailingSilenceMs: Long get() = quietSamples / SAMPLES_PER_MS

    /** True once anything above the pause floor was heard, so a manual stop still submits short but real utterances. */
    val hasAudibleSpeech: Boolean get() = audibleSamples >= AUDIBLE_MS * SAMPLES_PER_MS

    /** Feed one PCM16 LE mono frame; returns `submit` / `no_speech` when the turn must end, otherwise null. */
    fun onPcm16(pcm16Le: ByteArray, nowMs: Long): String? {
        if (finished) return null
        val samples = pcm16Le.size / 2
        if (samples <= 0) return null
        if (startedAtMs < 0L) startedAtMs = nowMs
        val rms = pcm16LeRms(pcm16Le, samples)
        totalSamples += samples
        if (rms < PAUSE_RMS) {
            quietSamples += samples
        } else {
            quietSamples = 0
            if (firstVoiceMs == null) firstVoiceMs = (totalSamples - samples) / SAMPLES_PER_MS
            lastVoiceMs = durationMs
            audibleSamples += samples
            if (rms >= VOICE_ACTIVE_RMS) voicedSamples += samples
        }
        val decision = decide(nowMs)
        if (decision != null) finished = true
        return decision
    }

    /** Evaluate the endpoint rules without ingesting audio (used when the caller supplies its own clock). */
    fun decide(nowMs: Long): String? {
        val durationMs = durationMs
        if (durationMs >= MAX_DURATION_MS) return DECISION_SUBMIT
        if (!autoEndpoint || startedAtMs < 0L) return null
        if (!opened) {
            val elapsedMs = maxOf(durationMs, nowMs - startedAtMs)
            return if (elapsedMs >= (noSpeechTimeoutSec * 1_000.0).toLong()) DECISION_NO_SPEECH else null
        }
        val pauseNeededMs = if (durationMs > LONG_TURN_MS) PAUSE_SUBMIT_LONG_MS else PAUSE_SUBMIT_MS
        return if (trailingSilenceMs >= pauseNeededMs) DECISION_SUBMIT else null
    }
}

internal const val DEFAULT_NO_SPEECH_TIMEOUT_SEC = 7.5
internal const val FOLLOW_UP_NO_SPEECH_TIMEOUT_SEC = 8.0

internal data class EncodedVoiceAudio(
    val bytes: ByteArray,
    val format: String,
    val durationMs: Long,
)

/**
 * Real-time AAC-LC encoder muxed into an `.m4a` temp file by the platform `MediaCodec` + `MediaMuxer`.
 * The instance owns both native objects; every failure path releases them and reports `false` / null so the caller
 * can fall back instead of stalling the microphone loop.
 */
internal class AacM4aEncoder private constructor(
    private val outFile: File,
    private val codec: MediaCodec,
    private val muxer: MediaMuxer,
) {
    private var trackIndex = -1
    private var muxerStarted = false
    private var outputEos = false
    private var released = false
    private var pcmBytes = 0L

    val durationMs: Long get() = pcmBytes / PCM16K_BYTES_PER_MS

    companion object {
        fun open(outFile: File, bitRate: Int = PhoneVoiceCapture.AAC_BIT_RATE): AacM4aEncoder? {
            var codec: MediaCodec? = null
            var muxer: MediaMuxer? = null
            try {
                codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, PCM16K_SAMPLE_RATE, 1).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 8_192)
                }
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                codec.start()
                return AacM4aEncoder(outFile, codec, muxer)
            } catch (_: Throwable) {
                runCatching { codec?.release() }
                runCatching { muxer?.release() }
                outFile.delete()
                return null
            }
        }
    }

    /** Push PCM into the codec; returns false once the encoder is unusable and the caller should fall back. */
    fun feed(pcm16Le: ByteArray): Boolean {
        if (released || outputEos || pcm16Le.isEmpty()) return !released
        return try {
            var offset = 0
            var spins = 0
            while (offset < pcm16Le.size) {
                val inIdx = codec.dequeueInputBuffer(5_000L)
                if (inIdx < 0) {
                    if (++spins > 200) break
                    continue
                }
                val inBuf = codec.getInputBuffer(inIdx) ?: break
                inBuf.clear()
                val n = minOf(inBuf.remaining(), pcm16Le.size - offset)
                inBuf.put(pcm16Le, offset, n)
                codec.queueInputBuffer(inIdx, 0, n, pcmBytes * 1_000_000L / PCM16K_BYTES_PER_SEC, 0)
                pcmBytes += n
                offset += n
            }
            drain(untilEos = false)
            true
        } catch (_: Throwable) {
            release()
            false
        }
    }

    /** Seal the container and return its bytes; null when nothing was encoded (the caller then uses the WAV fallback). */
    fun finish(): ByteArray? {
        if (released || pcmBytes == 0L) return null
        return try {
            var eosQueued = false
            var spins = 0
            while (!eosQueued && spins < 100) {
                val inIdx = codec.dequeueInputBuffer(10_000L)
                if (inIdx >= 0) {
                    codec.queueInputBuffer(
                        inIdx,
                        0,
                        0,
                        pcmBytes * 1_000_000L / PCM16K_BYTES_PER_SEC,
                        MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                    )
                    eosQueued = true
                } else {
                    drain(untilEos = false)
                    spins++
                }
            }
            drain(untilEos = true)
            if (!outputEos) {
                null
            } else {
                codec.stop()
                muxer.stop()
                outFile.readBytes().takeIf { it.size > 32 }
            }
        } catch (_: Throwable) {
            null
        } finally {
            release()
        }
    }

    /** Abandon the recording and free the native objects; the temp file is deleted. */
    fun cancel() = release()

    private fun startMuxer() {
        if (muxerStarted) return
        trackIndex = muxer.addTrack(codec.outputFormat)
        muxer.start()
        muxerStarted = true
    }

    private fun drain(untilEos: Boolean) {
        val info = MediaCodec.BufferInfo()
        var idleWaits = 0
        while (!outputEos) {
            val idx = codec.dequeueOutputBuffer(info, if (untilEos) 10_000L else 0L)
            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                startMuxer()
                continue
            }
            if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!untilEos || ++idleWaits > 250) return
                continue
            }
            if (idx < 0) continue
            idleWaits = 0
            try {
                val configChunk = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                if (!configChunk && info.size > 0) {
                    startMuxer()
                    codec.getOutputBuffer(idx)?.let { buf ->
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        muxer.writeSampleData(trackIndex, buf, info)
                    }
                }
            } finally {
                codec.releaseOutputBuffer(idx, false)
            }
            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputEos = true
        }
    }

    private fun release() {
        if (released) return
        released = true
        runCatching { codec.stop() }
        runCatching { codec.release() }
        runCatching { if (muxerStarted) muxer.stop() }
        runCatching { muxer.release() }
        outFile.delete()
    }
}

/**
 * One voice turn's encoder: PCM16 LE frames go in as they arrive and a single compressed utterance comes out.
 *
 * The utterance is encoded live to 24 kbps AAC-LC (`.m4a`) in the app's private cache; a copy of the raw PCM is kept
 * in memory (bounded by the turn length cap) so any codec failure still yields a WAV file instead of lost speech.
 * Nothing is written to disk once [finish] or [discard] returns.
 */
internal class PhoneVoiceCapture(private val context: Context?, val pair: String? = null) {
    // A change to the speaker policy must never authorize a recording that started before it.
    val profileRevision = OwnerProfile.revision
    companion object {
        const val AAC_BIT_RATE = 24_000
        const val TEMP_DIR_NAME = "jarvis_voice"

        /** Turns shorter than this are treated as an accidental tap rather than speech. */
        const val MIN_SUBMIT_DURATION_MS = 250L
    }

    private val rawPcm = ByteArrayOutputStream(PCM16K_BYTES_PER_SEC.toInt() * 2)
    private var encoder: AacM4aEncoder? = if (context != null) openEncoder() else null

    @Volatile private var closed = false

    @Volatile var durationMs: Long = 0L
        private set

    val usingAac: Boolean get() = encoder != null

    private fun openEncoder(): AacM4aEncoder? = runCatching {
        val dir = File(context!!.cacheDir, TEMP_DIR_NAME).apply { mkdirs() }
        AacM4aEncoder.open(File(dir, "utt_${System.currentTimeMillis()}_${(1000..9999).random()}.m4a"))
    }.getOrNull()

    @Synchronized
    fun feed(pcm16Le: ByteArray) {
        if (sealed || closed || pcm16Le.isEmpty() || durationMs >= PhoneAudioTurnRecorder.MAX_DURATION_MS) return
        rawPcm.write(pcm16Le, 0, pcm16Le.size)
        durationMs += pcm16Le.size / PCM16K_BYTES_PER_MS
        val enc = encoder ?: return
        if (!enc.feed(pcm16Le)) encoder = null
    }

    private var sealed = false

    /** Freeze the same utterance that will be encoded. Late microphone callbacks cannot append to it. */
    @Synchronized
    fun sealForVerification(): ByteArray {
        check(!closed && !sealed)
        sealed = true
        return rawPcm.toByteArray()
    }

    /** Drop the temporary AAC file while waiting for a tap. The sealed PCM can still be sent as WAV. */
    @Synchronized
    fun holdForConfirmation() {
        check(sealed && !closed)
        encoder?.cancel()
        encoder = null
    }

    /** Close the capture and return the encoded utterance, or null when no audio was fed. */
    @Synchronized
    fun finish(): EncodedVoiceAudio? {
        if (closed) return null
        closed = true
        val pcm = rawPcm.toByteArray()
        rawPcm.reset()
        if (pcm.isEmpty()) return null
        encoder?.let { enc ->
            encoder = null
            val m4a = enc.finish()
            if (m4a != null) return EncodedVoiceAudio(m4a, "m4a", durationMs)
        }
        return EncodedVoiceAudio(encodePcm16LeToWavBytes(pcm), "wav", durationMs)
    }

    @Synchronized
    fun discard() {
        closed = true
        rawPcm.reset()
        encoder?.let { enc ->
            encoder = null
            enc.cancel()
        }
    }
}
