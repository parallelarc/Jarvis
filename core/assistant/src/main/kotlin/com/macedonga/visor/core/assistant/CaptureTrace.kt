package com.macedonga.visor.core.assistant

/** A header may be followed by an empty 6101 before the first packet. Only PCM-bearing traffic
 * can renew the stream deadline. An opening marker must not discard the first real utterance. */
internal class CaptureWindow(startMs: Long) {
    private var header = false
    private var audio = false
    private var deadline = startMs + 3_500L

    fun remaining(nowMs: Long) = (deadline - nowMs).coerceAtLeast(0)
    fun header() { header = true }
    fun packet(arrivalMs: Long) {
        audio = true
        deadline = arrivalMs + 2_000L
    }

    fun end(empty: Boolean) {
        if (audio) throw ButtonStreamEnded("MIC_ENDED")
        if (!empty) error("MIC_NO_PACKETS")
    }

    fun timedOut(): Nothing {
        if (audio) throw ButtonStreamEnded("MIC_STALLED")
        error(if (header) "MIC_NO_PACKETS" else "MIC_NO_STREAM")
    }
}

/** Per-turn counters only. Times are monotonic, relative to the start of this turn. */
internal class CaptureTrace(private val clockMs: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private val start = clockMs()
    private var firstPacket = -1L
    private var lastPacket = -1L
    private var longestGap = 0L
    private var queueLag = 0L
    private var lastDecode = -1L
    private var lastUpload = -1L
    private var dropped = 0
    private var encodedUs = 0L
    private var decodedSamples = 0L
    private var nextReport = 15_000L
    var packets = 0
        private set
    var bytes = 0
        private set

    fun packet(arrivalMs: Long, durationUs: Long) {
        val arrival = arrivalMs - start
        if (packets == 0) firstPacket = arrival else longestGap = maxOf(longestGap, arrival - lastPacket)
        lastPacket = arrival
        queueLag = maxOf(queueLag, clockMs() - arrivalMs)
        packets++
        encodedUs += durationUs
    }

    fun drop() { dropped++ }

    val decoderStalled: Boolean get() = packets > 0 &&
        lastPacket - (if (lastDecode >= 0) lastDecode else firstPacket) >= 2_000L

    fun decoded(count: Int) {
        if (count <= 0) return
        lastDecode = clockMs() - start
        decodedSamples += count
    }

    /** Returns true at most once per 15 s of uploaded audio, including silence. */
    fun sent(count: Int): Boolean {
        bytes += count
        lastUpload = clockMs() - start
        if (bytes / 32 < nextReport) return false
        nextReport += 15_000
        return true
    }

    fun summary() = "elapsedMs=${clockMs() - start} packets=$packets firstPacketMs=$firstPacket " +
        "lastPacketMs=$lastPacket longestGapMs=$longestGap queueLagMs=$queueLag opusMs=${encodedUs / 1000} " +
        "dropped=$dropped samples=$decodedSamples lastDecodeMs=$lastDecode " +
        "sentBytes=$bytes audioMs=${bytes / 32} lastUploadMs=$lastUpload"

    companion object {
        // Bound the single in-memory WAV sent to the model. At 16 kHz mono PCM16 this exceeds 17 minutes.
        const val MAX_BYTES = 32 * 1024 * 1024
    }
}
