package com.parallelarc.jarvis.jarvis

import kotlin.math.PI
import kotlin.math.sin

/** Short local signals. Neither synthesis nor playback runs on the microphone callback. */
internal enum class VoiceEarcon(private val wireName: String?) {
    READY("ready"),
    SPEECH(null), // Only local microphone input can trigger this cue.
    SUBMIT("submit"),
    FOLLOW_UP("followup"),
    CANCEL("cancel");

    companion object {
        const val SAMPLE_RATE = 24_000
        const val LEAD_MS = 60

        fun fromWire(name: String) = entries.firstOrNull { it.wireName == name }
    }

    fun canPlay(phase: JarvisPhase, micLive: Boolean): Boolean = when (this) {
        READY, FOLLOW_UP, SPEECH -> phase == JarvisPhase.RECORDING && micLive
        SUBMIT -> phase == JarvisPhase.THINKING && !micLive
        CANCEL -> phase == JarvisPhase.IDLE
    }

    val pcm: ShortArray by lazy {
        when (this) {
            // A brief upward pair leaves room for the first words and limits echo into the open mic.
            READY -> tones(587.33, 68, 880.0, 92, 0.18)
            SPEECH -> tones(1046.50, 72, peak = 0.12, leadMs = 0)
            // A slower downward resolution marks the handoff to thinking.
            SUBMIT -> tones(739.99, 112, 554.37, 188, 0.18)
            FOLLOW_UP -> tones(659.25, 40, 783.99, 50, 0.12)
            CANCEL -> tones(523.25, 40, 392.0, 55, 0.12)
        }
    }

    private fun tones(
        firstHz: Double, firstMs: Int, secondHz: Double = 0.0, secondMs: Int = 0,
        peak: Double, leadMs: Int = LEAD_MS,
    ): ShortArray {
        val framesPerMs = SAMPLE_RATE / 1000
        // Give a cold media route silence to start on. The capture continues through both tones.
        val samples = ShortArray((leadMs + firstMs + secondMs) * framesPerMs)
        var cursor = leadMs * framesPerMs
        fun tone(hz: Double, ms: Int) {
            val frames = ms * framesPerMs
            val step = 2 * PI * hz / SAMPLE_RATE
            for (i in 0 until frames) {
                val envelope = sin(PI * i / (frames - 1))
                samples[cursor++] = (Short.MAX_VALUE * peak * envelope * sin(step * i)).toInt().toShort()
            }
        }
        tone(firstHz, firstMs)
        if (secondMs > 0) tone(secondHz, secondMs)
        return samples
    }
}

/** Limit queued silence so a hot route can acknowledge speech without waiting through a full hardware buffer. */
internal class EarconStream {
    private val silence = ShortArray(VoiceEarcon.SAMPLE_RATE / 25) // 40 ms
    var written = 0L
        private set
    var cue: VoiceEarcon? = null
        private set

    fun next(played: Long, routed: Boolean, poll: () -> VoiceEarcon?): ShortArray? {
        if (written - played >= silence.size * 2) return null
        cue = if (routed && written >= silence.size * 8) poll() else null
        val samples = cue?.pcm ?: silence
        written += samples.size
        return samples
    }
}

/** A pending enable must be superseded on exit even if the last read still says "off". */
internal data class WakeChime(
    val enabled: Boolean,
    val current: String?,
    val pending: String?,
    val refused: Boolean,
) {
    fun writeValue(): String? {
        if (current == null || (refused && pending == null)) return null
        return enabled.toString().takeUnless { it == (pending ?: current) }
    }
}
