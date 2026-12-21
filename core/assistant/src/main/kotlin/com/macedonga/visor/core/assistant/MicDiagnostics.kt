package com.macedonga.visor.core.assistant

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Anonymous counters only. One row per microphone stream, including streams without a transcript. */
data class MicReport(
    val number: Int,
    val session: Boolean,
    val followUp: Boolean = false,
    val headerMs: Long? = null,
    val firstFrameMs: Long? = null,
    val firstPcmMs: Long? = null,
    val requestMs: Long? = null,
    val endMs: Long? = null,
    val closeMs: Long? = null,
    val closeEvent: Int? = null,
    val hasStreamId: Boolean = false,
    val chunks: Int = 0,
    val bytes: Long = 0,
    val packets: Int = 0,
    val framing: String? = null,
    val frames20ms: Int = 0,
    val dropped: Int = 0,
    val errors: Int = 0,
    val samples: Long = 0,
    val peak: Int = 0,
    val firstSignalMs: Long? = null,
    val lastSignalMs: Long? = null,
    val maxGapMs: Long = 0,
    val end: End? = null,
    val partner: Partner? = null,
    val wakeMs: Long? = null,
) {
    enum class Partner { ZH_CN, OTHER }
    enum class End { STREAM_END, REPLACED, DISCONNECTED, LIVE_AI, DISABLED }
    val pcmMs get() = samples / 16
    val peakDb get() = if (peak == 0) null else (20 * log10(peak / 32768.0)).roundToInt()
}

data class MicDiagnosticsState(
    val enabled: Boolean = false,
    val recent: List<MicReport> = emptyList(),
    val probe: Boolean = false,
)

/**
 * In memory only. Protocol identifiers stay private, never in [state]. Use the same monotonic clock
 * for all events. A request may arrive after the audio ended, or have a different id from the mic.
 */
class MicDiagnostics internal constructor(
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val mutable = MutableStateFlow(MicDiagnosticsState())
    val state = mutable.asStateFlow()
    private var serial = 0
    private val rows = ArrayDeque<Entry>()
    private var active: Entry? = null

    private class Entry(val id: String, val started: Long, var report: MicReport) {
        var requestId: String? = null
        var lastFrame: Long? = null
        var published = -1L
        fun matches(key: String) = key.isNotEmpty() && (id == key || requestId == key)
    }

    @Synchronized fun enable(on: Boolean, probe: Boolean = false) {
        if (state.value.enabled == on && state.value.probe == (on && probe)) return
        finish(MicReport.End.DISABLED)
        rows.clear()
        mutable.value = MicDiagnosticsState(on, if (on) emptyList() else state.value.recent, on && probe)
    }

    private fun publish() {
        mutable.value = mutable.value.copy(recent = rows.map { it.report })
    }

    private fun newRow(id: String, session: Boolean): Entry {
        val row = Entry(id, clock(), MicReport(++serial, session))
        rows.addFirst(row)
        if (rows.size > 10) rows.removeLast()
        return row
    }

    @Synchronized internal fun start(id: String, session: Boolean) {
        if (!state.value.enabled || id.isEmpty()) return
        val row = rows.firstOrNull { it.matches(id) && it.report.closeMs == null && it.report.end == null }
        if (row == null) newRow(id, session) else row.report = row.report.copy(session = session)
        publish()
    }

    // Only record the 3p locale that actually arrived in StartInteraction, never the requested setting.
    @Synchronized internal fun partner(id: String, interaction: String, voice: String) {
        if (!state.value.enabled || !voice.startsWith("3p_")) return
        val row = rows.firstOrNull { it.id == id && it.report.closeMs == null } ?: return
        row.requestId = interaction
        val type = if (voice.substringBefore('.') == "3p_zh_CN") MicReport.Partner.ZH_CN else MicReport.Partner.OTHER
        row.report = row.report.copy(partner = type)
        publish()
    }

    @Synchronized internal fun verifiedWake(session: String) {
        if (!state.value.enabled) return
        val row = rows.firstOrNull { it.id == session } ?: return
        val r = row.report
        if (r.partner == null || r.closeMs != null || r.wakeMs != null) return
        row.report = r.copy(wakeMs = clock() - row.started)
        publish()
    }

    @Synchronized internal fun header(id: String, session: Boolean, hasStreamId: Boolean): Meter? {
        if (!state.value.enabled) return null
        finish(MicReport.End.REPLACED)
        val row = rows.firstOrNull { it.matches(id) && it.report.headerMs == null && it.report.closeMs == null }
            ?: newRow(id, session)
        active = row
        row.report = row.report.copy(headerMs = clock() - row.started, hasStreamId = hasStreamId)
        publish()
        return Meter(row.report.number)
    }

    @Synchronized internal fun request(id: String, micId: String?, session: Boolean, followUp: Boolean) {
        if (!state.value.enabled || id.isEmpty()) return
        val row = rows.firstOrNull { it.matches(id) && it.report.headerMs != null }
            ?: micId?.let { key -> rows.firstOrNull { it.matches(key) && it.report.headerMs != null && it.requestId == null && it.report.closeMs == null } }
            ?: rows.firstOrNull { it.matches(id) } ?: newRow(id, session)
        if (row.report.requestMs != null) return
        // A session may issue a second StartInteraction for the request itself.
        rows.removeAll { it !== row && it.id == id && it.report.headerMs == null && it.report.requestMs == null }
        row.requestId = id
        row.report = row.report.copy(requestMs = clock() - row.started, followUp = followUp)
        publish()
    }

    @Synchronized internal fun closeTurn(id: String, event: Int) {
        if (!state.value.enabled) return
        val row = rows.firstOrNull { it.matches(id) } ?: return
        if (row.report.closeMs != null) return
        row.report = row.report.copy(closeMs = clock() - row.started, closeEvent = event)
        publish()
    }

    @Synchronized internal fun finish(reason: MicReport.End) {
        val row = active ?: return
        active = null
        row.report = row.report.copy(endMs = clock() - row.started, end = reason)
        publish()
    }

    /** A late decoder callback must never update the next question. No PCM array escapes this call. */
    internal inner class Meter(private val number: Int) {
        private inline fun update(change: (Entry, Long) -> MicReport) = synchronized(this@MicDiagnostics) {
            val row = active ?: return@synchronized
            if (row.report.number != number) return@synchronized
            val elapsed = clock() - row.started
            row.report = change(row, elapsed)
            if (row.published < 0 || elapsed - row.published >= 200) {
                row.published = elapsed
                publish()
            }
        }

        fun chunk(bytes: Int) = update { row, at ->
            val r = row.report
            val gap = row.lastFrame?.let { at - it } ?: 0L
            row.lastFrame = at
            r.copy(chunks = r.chunks + 1, bytes = r.bytes + bytes, firstFrameMs = r.firstFrameMs ?: at,
                maxGapMs = maxOf(r.maxGapMs, gap))
        }

        fun packet(framing: String, durationUs: Long) = update { row, _ ->
            val r = row.report
            r.copy(packets = r.packets + 1,
                framing = if (r.framing == null || r.framing == framing) framing else "MIX",
                frames20ms = r.frames20ms + if (durationUs == 20_000L) 1 else 0)
        }
        fun drop() = update { row, _ -> row.report.copy(dropped = row.report.dropped + 1) }
        fun error() = update { row, _ -> row.report.copy(errors = row.report.errors + 1) }

        fun pcm(data: ShortArray) {
            if (data.isEmpty()) return
            var peak = 0
            var power = 0L
            for (sample in data) {
                val x = sample.toInt()
                peak = maxOf(peak, abs(x))
                power += x * x
            }
            // Approx. -45 dBFS RMS per decoded buffer. This is an energy indicator, not speech recognition.
            val signal = power >= 184L * 184 * data.size
            update { row, at ->
                val r = row.report
                val total = r.samples + data.size
                r.copy(samples = total, peak = maxOf(r.peak, peak), firstPcmMs = r.firstPcmMs ?: at,
                    firstSignalMs = r.firstSignalMs ?: r.pcmMs.takeIf { signal },
                    lastSignalMs = if (signal) total / 16 else r.lastSignalMs)
            }
        }
    }
}
