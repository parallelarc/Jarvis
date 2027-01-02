package com.parallelarc.jarvis.jarvis

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlinx.coroutines.channels.ReceiveChannel

/** Consume only up to the first speech onset. Glasses packets and Silero windows have different sizes. */
internal suspend fun awaitSpeechOnset(
    packets: ReceiveChannel<ByteArray>,
    detectsSpeech: (FloatArray) -> Boolean,
): Boolean {
    val window = FloatArray(VAD_WINDOW_SAMPLES)
    var count = 0
    for (packet in packets) {
        val samples = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        while (samples.hasRemaining()) {
            window[count++] = samples.get() / 32768f
            if (count < window.size) continue
            count = 0
            if (detectsSpeech(window) && audibleOnset(window)) return true
        }
    }
    return false
}

// The VAD can stay active through silence or fire on a sudden burst of broadband noise.
private fun audibleOnset(window: FloatArray): Boolean {
    var crossings = 0
    var peak = 0f
    for (i in window.indices) {
        peak = maxOf(peak, abs(window[i]))
        if (i > 0 && (window[i] < 0) != (window[i - 1] < 0)) crossings++
    }
    return peak >= PhoneAudioTurnRecorder.PAUSE_RMS && crossings < window.size * 0.40
}
