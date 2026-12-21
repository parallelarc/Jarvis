package com.macedonga.visor.core.assistant

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

enum class ButtonSource { GLASSES, PHONE }

/** 40 ms frames at 16 kHz, and exactly one unpadded tail. */
internal class LabPcmFrames(private val emit: (ByteArray) -> Unit) {
    private val buffer = ByteBuffer.allocate(1280).order(ByteOrder.LITTLE_ENDIAN)
    private var finished = false
    fun accept(samples: ShortArray) {
        check(!finished)
        for (sample in samples) {
            buffer.putShort(sample)
            if (!buffer.hasRemaining()) flush()
        }
    }
    fun finish() {
        if (!finished && buffer.position() > 0) flush()
        finished = true
    }
    private fun flush() {
        emit(buffer.array().copyOf(buffer.position()))
        buffer.clear()
    }
}

internal fun labProof(key: String, role: String, mode: String, client: String, server: String): String {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(key.toByteArray(), "HmacSHA256"))
    return Base64.getEncoder().encodeToString(mac.doFinal("$role:$mode:$client:$server".toByteArray()))
}


/** Wait for a stable, non-muted source before reporting ready. Preserve the full lead-in and all later pauses. */
internal class ButtonAudioGate(private val emit: (ShortArray) -> Unit) {
    private val pending = ArrayDeque<ShortArray>()
    private var count = 0
    private var audible = false
    private var ready = false

    fun accept(samples: ShortArray) {
        if (samples.isEmpty()) return
        if (ready) {
            emit(samples)
            return
        }
        // The initial gate has an eight-second deadline, even if a faulty decoder runs faster than real time.
        check(samples.size <= 8 * 16_000 - count) { "NO_AUDIO" }
        pending.addLast(samples.copyOf())
        count += samples.size
        if (!audible) audible = samples.any { it.toInt() != 0 }
        if (count >= 6400 && audible) {
            ready = true
            // Publish a single, complete lead-in. The UI and the remote controller must not observe
            // UPLOAD with only the first 20 ms (or with just the silence preceding the first sound).
            val lead = ShortArray(count)
            var offset = 0
            while (pending.isNotEmpty()) {
                val block = pending.removeFirst()
                block.copyInto(lead, offset)
                offset += block.size
            }
            emit(lead)
        }
    }
}

/** Only a stopped microphone can leave a usable partial recording. Transport failures must propagate. */
internal class ButtonStreamEnded(val reason: String) : IllegalStateException(reason)

/** A stopped source does not authorize submission. Keep the turn open until the user sends or cancels it. */
internal suspend fun awaitButtonSubmit(
    submit: Deferred<Unit>,
    listen: suspend ((ShortArray) -> Unit) -> Unit,
    onAudio: (ShortArray, Boolean) -> Unit,
    onStopped: (String) -> Unit,
    disconnected: Deferred<String>? = null,
) = coroutineScope {
    // A source stall may leave audio pending indefinitely. A lost audio socket cannot deliver it.
    val link = disconnected?.let { failure -> launch { error(failure.await()) } }
    val opened = CompletableDeferred<Unit>()
    val mic = launch(Dispatchers.IO) {
        val gate = ButtonAudioGate { samples ->
            val first = !opened.isCompleted
            onAudio(samples, first)
            if (first) opened.complete(Unit)
        }
        val reason = try {
            listen(gate::accept)
            "MIC_ENDED"
        } catch (e: ButtonStreamEnded) {
            if (!opened.isCompleted) throw e
            e.reason
        }
        ensureActive()
        check(opened.isCompleted) { "NO_AUDIO" }
        if (!submit.isCompleted) onStopped(reason)
    }
    try {
        withTimeout(8_000) { opened.await() }
        submit.await()
    } finally {
        link?.cancel()
        mic.cancelAndJoin()
    }
}
