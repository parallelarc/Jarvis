package com.macedonga.visor.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.text.input.KeyboardType
import com.macedonga.visor.core.assistant.labPrivateAddress
import com.macedonga.visor.core.assistant.labMeshAddress
import com.macedonga.visor.core.assistant.LabNetwork
import kotlinx.coroutines.launch
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.macedonga.visor.R
import com.macedonga.visor.core.assistant.LabMode
import com.macedonga.visor.core.assistant.LensMode
import com.macedonga.visor.core.assistant.LabPhase
import com.macedonga.visor.core.assistant.LabVoice
import com.macedonga.visor.core.assistant.VoiceControl

@Composable
internal fun LabVoicePanel(lab: LabVoice, control: VoiceControl) {
    if (!lab.available) return
    val route by lab.route.collectAsStateWithLifecycle()
    val remote by control.enabled.collectAsStateWithLifecycle()
    val remoteStatus by control.status.collectAsStateWithLifecycle()
    Rows({
        ToggleRow(stringResource(R.string.voice_remote), remote, control::enable,
            sub = stringResource(R.string.voice_remote_hint, remoteStatus))
    })
    LensFeedbackSetting(lab)
    val scope = rememberCoroutineScope()
    var editing by remember { mutableStateOf<LabNetwork?>(null) }
    var checking by remember(route) { mutableStateOf(false) }
    var timing by remember(route) { mutableStateOf<Long?>(null) }
    var failed by remember(route) { mutableStateOf(false) }
    val mode by lab.mode.collectAsStateWithLifecycle()
    val r by lab.report.collectAsStateWithLifecycle()
    if (mode == LabMode.PARTNER) {
        SectionLabel(stringResource(R.string.p31_title))
        Footnote(stringResource(R.string.p31_active))
        PartnerReport(lab)
        return
    }
    Column {
        SectionLabel(stringResource(R.string.p1_section))
        if (lab.wirelessAvailable) {
            Rows({
                PillsRow(stringResource(R.string.lab_connection), listOf(
                    LabNetwork.USB to "USB", LabNetwork.LAN to "Wi-Fi", LabNetwork.MESH to "Tailscale",
                ), route.network, { network ->
                    val next = route.copy(network = network)
                    if (next.valid) lab.changeRoute(next) else editing = network
                }, sub = stringResource(when (route.network) {
                    LabNetwork.USB -> R.string.lab_usb_note
                    LabNetwork.LAN -> R.string.lab_wifi_note
                    LabNetwork.MESH -> R.string.lab_mesh_note
                }))
            }, if (route.network != LabNetwork.USB) ({
                ValueRow(stringResource(if (route.network == LabNetwork.MESH) R.string.lab_mesh_address else R.string.lab_address),
                    route.address, { editing = route.network })
            }) else null, {
                val status = when {
                    checking -> stringResource(R.string.p1_connect)
                    failed -> stringResource(R.string.lab_offline)
                    else -> timing?.let { stringResource(R.string.lab_online, it) }
                }
                ValueRow(stringResource(R.string.lab_test), status, {
                    if (!checking) scope.launch {
                        checking = true
                        failed = false
                        try {
                            timing = lab.probe(route)
                        } catch (_: Exception) {
                            failed = true
                        } finally {
                            checking = false
                        }
                    }
                }, busy = checking)
            })
            editing?.let { network ->
                val mesh = network == LabNetwork.MESH
                TextSheet(
                    title = stringResource(if (mesh) R.string.lab_mesh_address else R.string.lab_address),
                    initial = if (mesh) route.meshIp else route.ip,
                    onSave = {
                        lab.changeRoute(if (mesh) route.copy(network = network, meshIp = it.trim())
                            else route.copy(network = network, ip = it.trim()))
                    },
                    onDismiss = { editing = null },
                    sub = stringResource(if (mesh) R.string.lab_mesh_note else R.string.lab_wifi_note),
                    hint = if (mesh) "100.88.42.17" else "192.168.1.10", keyboard = KeyboardType.Decimal,
                    valid = { if (mesh) labMeshAddress(it.trim()) else labPrivateAddress(it.trim()) },
                )
            }
        }
        Rows({
            ToggleRow(stringResource(R.string.p1_mock), mode == LabMode.MOCK, {
                lab.select(if (it) LabMode.MOCK else LabMode.OFF)
            })
        }, {
            ToggleRow(stringResource(R.string.p1_codex), mode == LabMode.CODEX, {
                lab.select(if (it) LabMode.CODEX else LabMode.OFF)
            })
        })
        Footnote(stringResource(R.string.p1_consent))
        if (mode != LabMode.OFF) {
            val status = stringResource(when (r.phase) {
                LabPhase.READY -> R.string.p1_ready
                LabPhase.CONNECT -> R.string.p1_connect
                LabPhase.UPLOAD -> R.string.p1_upload
                LabPhase.THINK -> R.string.p1_think
                LabPhase.PLAY -> R.string.p1_play
                LabPhase.SENT -> R.string.p1_sent
                LabPhase.INTERRUPTED -> R.string.p1_stopped
                LabPhase.ERROR -> R.string.p1_error
            })
            Footnote(if (r.number == 0) status else "#${r.number}  $status  ${r.error}")
            if (r.number != 0) {
                if (r.media) Footnote(stringResource(R.string.p1_media, r.mediaMs ?: "—"))
                if (r.transcript.isNotBlank()) Footnote(r.transcript)
                if (r.answer.isNotBlank()) Footnote("Codex · ${r.answer}")
                if (r.events.isNotBlank()) Footnote("EV  ${r.events}")
                Footnote(stringResource(R.string.p1_metrics, r.sentMs, r.confirmedMs ?: "—", r.receivedMs,
                    r.playedMs ?: "—", r.firstUpMs ?: "—", r.firstDownMs ?: "—", r.firstFrameMs ?: "—", r.tailMs ?: "—"))
            }
        }
    }
}

@Composable
internal fun LensFeedbackSetting(lab: LabVoice) {
    val mode by lab.feedback.collectAsStateWithLifecycle()
    val unavailable by lab.feedbackUnavailable.collectAsStateWithLifecycle()
    Rows({
        PillsRow(stringResource(R.string.voice_lens), listOf(
            LensMode.OFF to stringResource(R.string.voice_lens_off),
            LensMode.STATUS to stringResource(R.string.voice_lens_status),
            LensMode.CAPTIONS to stringResource(R.string.voice_lens_words),
        ), mode, lab::feedback, sub = stringResource(
            if (unavailable) R.string.voice_lens_unavailable else R.string.voice_lens_hint,
        ))
    })
}

@Composable
internal fun PartnerReport(lab: LabVoice) {
    val r by lab.report.collectAsStateWithLifecycle()
    val status = stringResource(when {
        r.followOpen -> R.string.p31_follow
        r.phase == LabPhase.READY -> R.string.p31_ready
        r.phase == LabPhase.CONNECT -> R.string.p1_connect
        r.phase == LabPhase.UPLOAD -> R.string.p1_upload
        r.phase == LabPhase.THINK -> R.string.p1_think
        r.phase == LabPhase.PLAY -> R.string.p1_play
        r.phase == LabPhase.SENT -> R.string.p1_sent
        r.phase == LabPhase.INTERRUPTED -> R.string.p1_stopped
        else -> R.string.p1_error
    })
    if (r.previous.isNotBlank()) Footnote(r.previous)
    Footnote(if (r.partnerTurn > 0) "#${r.partnerTurn}  $status  ${r.error}" else "$status  ${r.error}")
    if (r.transcript.isNotBlank()) Footnote("ASR · ${r.transcript}")
    if (r.photoStatus.isNotBlank()) Footnote(stringResource(when (r.photoStatus) {
        "view" -> R.string.p51_view
        "preview" -> R.string.p51_preview
        "no_image" -> R.string.p51_no_image
        "started" -> R.string.p50_started
        "not_ready" -> R.string.p50_pending
        "unconfirmed" -> R.string.p50_unconfirmed
        else -> R.string.p50_rejected
    }))
    if (r.answer.isNotBlank()) Footnote("Codex · " + r.answer)
    if (r.partnerTurn > 0) {
        Footnote(stringResource(R.string.p31_receipt, r.playedMs ?: "—", r.receivedMs, r.confirmedMs ?: r.sentMs))
        Footnote("EV  ${r.events}")
    }
}
