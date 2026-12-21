package com.macedonga.visor.core.assistant

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel

/** A short local pre-roll. Traffic stays on the phone until there is a new utterance. */
internal class FollowOnset {
    private data class Block(val at: Long, val pcm: ShortArray, val loud: Boolean)
    private val ring = ArrayDeque<Block>()
    private var samples = 0
    private var voiced = 0

    fun accept(at: Long, pcm: ShortArray): Long? {
        if (pcm.isEmpty()) return null
        val loud = pcm.sumOf { it.toLong() * it } >= 240L * 240 * pcm.size
        ring.addLast(Block(at, pcm, loud))
        samples += pcm.size
        if (loud) voiced += pcm.size
        while (samples > 16 * 320 && ring.size > 1) {
            val old = ring.removeFirst()
            samples -= old.pcm.size
            if (old.loud) voiced -= old.pcm.size
        }
        return if (voiced >= 16 * 120) ring.first { it.loud }.at else null
    }

    fun take(): List<ShortArray> {
        val result = ring.map { it.pcm }
        ring.clear()
        samples = 0
        voiced = 0
        return result
    }
}

/** One glasses stream crosses several websocket turns. Never send synthesized speech back to ASR. */
internal class LabPartnerMic(val id: String, val stream: String) {
    lateinit var job: Job
    private val chunks = Channel<ByteArray>(300)
    private var input: LabTurn? = null
    private var gate: FollowOnset? = null
    private var waiting: CompletableDeferred<Long?>? = null
    private val pending = ArrayDeque<ShortArray>()
    private var ended = false
    private var onFreshInput: (() -> Unit)? = null

    fun hear(data: ByteArray) {
        if (chunks.trySend(data.copyOf()).isFailure) job.cancel()
    }
    fun endInput() { chunks.close() }
    fun stop() { chunks.cancel(); job.cancel() }

    @Synchronized fun attach(turn: LabTurn) {
        input = turn
        pending.forEach(turn::hearPcm)
        pending.clear()
        gate = null
        waiting = null
        onFreshInput = null
        if (ended) turn.end()
    }

    @Synchronized fun waitForSpeech(onOpen: () -> Unit): CompletableDeferred<Long?> {
        onFreshInput = onOpen
        input = null
        gate = FollowOnset()
        return CompletableDeferred<Long?>().also {
            waiting = it
            if (ended) it.complete(null)
        }
    }

    @Synchronized fun stopWaiting() {
        onFreshInput = null
        if (waiting?.isCompleted != true) {
            waiting = null
            gate = null
        }
    }

    @Synchronized internal fun samples(pcm: ShortArray, ms: Long) {
        if (pcm.isEmpty() || ended) return
        input?.let { it.hearPcm(pcm); return }
        val wake = waiting ?: return
        if (wake.isCompleted) {
            if (pending.size >= 100) job.cancel() else pending.addLast(pcm)
            return
        }
        val onset = gate ?: return
        onFreshInput?.let {
            onFreshInput = null
            it()
        }
        val start = onset.accept(ms, pcm) ?: return
        pending.addAll(onset.take())
        wake.complete(start)
    }

    suspend fun decode(meter: MicDiagnostics.Meter?) {
        val decoder = MicOpusDecoder { }.also { it.meter = meter }
        fun consume(pcm: ShortArray, ms: Long) {
            meter?.pcm(pcm)
            samples(pcm, ms)
        }
        try {
            for (chunk in chunks) {
                meter?.chunk(chunk.size)
                decoder.decode(chunk, ::consume)
            }
            decoder.drain(::consume)
        } finally {
            decoder.close()
            synchronized(this) {
                ended = true
                onFreshInput = null
                input?.end()
                waiting?.complete(null)
            }
        }
    }
}
