package com.macedonga.visor.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.macedonga.visor.R
import com.macedonga.visor.core.assistant.MicDiagnostics
import com.macedonga.visor.core.assistant.MicReport
import com.macedonga.visor.core.design.Visor

@Composable
internal fun MicDiagnosticsPanel(diagnostics: MicDiagnostics) {
    val state by diagnostics.state.collectAsStateWithLifecycle()
    if (state.probe) {
        Footnote(stringResource(R.string.p3_active))
        return
    }
    var expanded by remember { mutableStateOf(false) }
    Column {
        SectionLabel(stringResource(R.string.p0_section))
        Rows({
            ToggleRow(stringResource(R.string.p0_title), state.enabled, {
                expanded = false
                diagnostics.enable(it)
            })
        })
        if (state.enabled) {
            Footnote(stringResource(R.string.p0_privacy))
            if (state.recent.isEmpty()) Footnote(stringResource(R.string.p0_ready))
        }
        if (state.recent.isNotEmpty()) {
            SectionLabel(stringResource(R.string.p0_recent))
            Rows(if (expanded) state.recent else state.recent.take(1)) { report -> MicResult(report) }
            if (state.recent.size > 1) {
                ActionPill(
                    if (expanded) stringResource(R.string.p0_collapse) else stringResource(R.string.p0_more, state.recent.size),
                    { expanded = !expanded }, quiet = true, modifier = Modifier.padding(start = 16.dp, top = 8.dp),
                )
            }
        }
    }
}

@Composable
internal fun MicResult(r: MicReport) {
    val mode = stringResource(when {
        r.partner == MicReport.Partner.ZH_CN -> R.string.p3_zh
        r.partner != null -> R.string.p3_other
        r.followUp -> R.string.p0_followup
        r.session -> R.string.p0_session
        else -> R.string.p0_plain
    })
    val status = stringResource(when (r.end) {
        MicReport.End.STREAM_END -> if (r.samples == 0L) R.string.p0_empty else R.string.p0_ended
        MicReport.End.REPLACED -> R.string.p0_replaced
        MicReport.End.DISCONNECTED -> R.string.p0_disconnected
        MicReport.End.LIVE_AI -> R.string.p0_live
        MicReport.End.DISABLED -> R.string.p0_stopped
        null -> when {
            r.headerMs == null -> R.string.p0_no_header
            r.closeMs != null -> R.string.p0_closed
            else -> R.string.p0_open
        }
    })
    val peak = r.peakDb?.let { "$it dBFS" } ?: "—"
    val signal = if (r.firstSignalMs != null) "${r.firstSignalMs}–${r.lastSignalMs} ms" else "—"
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
        Text("#${r.number}   $mode · $status", style = Visor.type.label, color = Visor.colors.textSecondary)
        if (r.partner != null) Text("EV 323   ${r.wakeMs?.let { "$it ms" } ?: "—"}", style = MONO, color = Visor.colors.textPrimary)
        Text("${r.pcmMs} ms   ·   $peak", style = Visor.type.title, color = Visor.colors.textPrimary)
        Text(stringResource(R.string.p0_frames, r.chunks, r.packets, r.samples, r.bytes), style = Visor.type.label, color = Visor.colors.textSecondary)
        Text(stringResource(R.string.p0_energy, signal, r.maxGapMs), style = Visor.type.label, color = Visor.colors.textSecondary)
        Text(stringResource(R.string.p0_timing, r.headerMs ?: "—", r.firstFrameMs ?: "—", r.firstPcmMs ?: "—",
            r.requestMs ?: "—", r.endMs ?: "—", r.closeMs ?: "—"), style = Visor.type.label, color = Visor.colors.textSecondary)
        r.framing?.let { Text("$it   20 ms × ${r.frames20ms}/${r.packets}", style = MONO, color = Visor.colors.textSecondary) }
        Text("ID ${if (r.hasStreamId) "✓" else "—"}   CLOSE ${r.closeEvent ?: "—"}   DROP ${r.dropped}   ERR ${r.errors}",
            style = MONO, color = if (r.errors + r.dropped > 0) Visor.colors.signal else Visor.colors.textSecondary)
    }
}
