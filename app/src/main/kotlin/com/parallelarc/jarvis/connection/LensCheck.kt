package com.parallelarc.jarvis.connection

/** Diagnostic counters only. No extra frames, conversational content, identifiers or disk writes. */
internal class LensCheck(
    private val elapsed: () -> Long,
    private val lockedAndUnplugged: () -> Boolean,
) {
    private class Run(val id: Int, val start: Long) {
        var last = start
        var maxGap = 0L
        var since: Long? = null
        var best = 0L
        var echoes = 0
        var locked = 0
        var sent = 0
        var confirmed = 0
        var closed = false

        override fun toString() = "id=$id ms=${last - start} echoes=$echoes sent=$sent maxGapMs=$maxGap" +
            " lockedEchoes=$locked lockedMs=$best closed=$closed"
    }

    private var sequence = 0
    private var current: Run? = null
    private var best: Run? = null
    @Volatile private var enabled = false

    @Synchronized fun reset(enable: Boolean) {
        enabled = enable
        current = null
        best = null
    }

    @Synchronized fun start(): Int {
        if (!enabled) return 0
        val run = Run(++sequence, elapsed())
        current = run
        return run.id
    }

    // Every numbered ping echoes the latest pong the browser actually received on this socket.
    @Synchronized fun ping(id: Int, echoed: Int): Int {
        val run = current?.takeIf { it.id == id && !it.closed } ?: return 0
        if (echoed in (run.confirmed + 1)..run.sent) {
            run.confirmed = echoed
            val now = elapsed()
            val gap = now - run.last
            run.maxGap = maxOf(run.maxGap, gap)
            run.last = now
            run.echoes++
            if (gap > 3500) run.since = null
            if (runCatching(lockedAndUnplugged).getOrDefault(false)) {
                run.locked++
                val start = run.since ?: now.also { run.since = it }
                run.best = maxOf(run.best, now - start)
            } else {
                run.since = null
            }
            if (run.best > (best?.best ?: -1L)) best = run
        }
        return ++run.sent
    }

    @Synchronized fun stop(id: Int) {
        current?.takeIf { it.id == id }?.closed = true
    }

    @Synchronized fun status() = when {
        !enabled -> "measure=off"
        current == null -> "measure=armed"
        else -> "measure=on current=[$current] best=[$best]"
    }
}
