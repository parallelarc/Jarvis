package com.parallelarc.jarvis.jarvis

import kotlin.math.PI
import kotlin.math.sin

/** Short local signals. Neither synthesis nor playback runs on the microphone callback. */
internal enum class VoiceEarcon(val wireName: String) {
    READY("ready"),
    SUBMIT("submit"),
    FOLLOW_UP("followup"),
    CANCEL("cancel");

    companion object {
        const val SAMPLE_RATE = 24_000
        const val LEAD_MS = 60

        fun fromWire(name: String) = entries.firstOrNull { it.wireName == name }
    }

    fun canPlay(phase: JarvisPhase, micLive: Boolean): Boolean = when (this) {
        READY, FOLLOW_UP -> phase == JarvisPhase.RECORDING && micLive
        SUBMIT -> phase == JarvisPhase.THINKING && !micLive
        CANCEL -> phase == JarvisPhase.IDLE
    }

    val pcm: ShortArray by lazy {
        when (this) {
            // A brief upward pair leaves room for the first words and limits echo into the open mic.
            READY -> tones(587.33, 68, 880.0, 92, 0.18)
            // A slower downward resolution marks the handoff to thinking.
            SUBMIT -> tones(739.99, 112, 554.37, 188, 0.18)
            FOLLOW_UP -> tones(659.25, 40, 783.99, 50, 0.12)
            CANCEL -> tones(523.25, 40, 392.0, 55, 0.12)
        }
    }

    private fun tones(firstHz: Double, firstMs: Int, secondHz: Double, secondMs: Int, peak: Double): ShortArray {
        val framesPerMs = SAMPLE_RATE / 1000
        // Give a cold media route silence to start on. The capture continues through both tones.
        val samples = ShortArray((LEAD_MS + firstMs + secondMs) * framesPerMs)
        var cursor = LEAD_MS * framesPerMs
        fun tone(hz: Double, ms: Int) {
            val frames = ms * framesPerMs
            val step = 2 * PI * hz / SAMPLE_RATE
            for (i in 0 until frames) {
                val envelope = sin(PI * i / (frames - 1))
                samples[cursor++] = (Short.MAX_VALUE * peak * envelope * sin(step * i)).toInt().toShort()
            }
        }
        tone(firstHz, firstMs)
        tone(secondHz, secondMs)
        return samples
    }
}
