package com.macedonga.visor.home

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.macedonga.visor.R
import com.macedonga.visor.core.assistant.Assistant
import com.macedonga.visor.core.assistant.ButtonSource
import com.macedonga.visor.core.assistant.LabMode
import com.macedonga.visor.core.assistant.LabPhase
import com.macedonga.visor.settings.Footnote
import com.macedonga.visor.settings.WidePill
import com.macedonga.visor.settings.ActionPill

@Composable
internal fun LabTalkButton(runtime: Assistant, ready: Boolean) {
    val mode by runtime.labVoice.mode.collectAsStateWithLifecycle()
    val report by runtime.buttonState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var source by remember { mutableStateOf(ButtonSource.GLASSES) }
    val phoneMic = source == ButtonSource.PHONE
    var denied by remember { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        denied = !granted
        if (granted && ready && mode == LabMode.OFF) runtime.toggleLabButton(source)
    }
    // Leaving the foreground during a recording discards it without submitting it.
    DisposableEffect(runtime, lifecycle) {
        fun cancelRecording() {
            if (runtime.buttonState.value.phase in setOf(LabPhase.UPLOAD, LabPhase.CONNECT)) runtime.cancelLabButton()
        }
        val watcher = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) cancelRecording() }
        lifecycle.addObserver(watcher)
        onDispose { lifecycle.removeObserver(watcher); cancelRecording() }
    }
    val action = when (report.phase) {
        LabPhase.CONNECT -> stringResource(if (phoneMic) R.string.p60_phone_connect else R.string.p60_connect)
        LabPhase.UPLOAD -> stringResource(
            if (report.inputEnded) R.string.p63_send else R.string.p60_stop,
            report.sentMs / 1000f,
        )
        LabPhase.THINK -> stringResource(R.string.p60_think)
        LabPhase.PLAY -> stringResource(R.string.p60_play)
        LabPhase.SENT -> stringResource(if (phoneMic) R.string.p60_phone_start else R.string.p60_again)
        else -> stringResource(if (phoneMic) R.string.p60_phone_start else R.string.p60_start)
    }
    val active = report.phase in setOf(LabPhase.UPLOAD, LabPhase.CONNECT, LabPhase.THINK, LabPhase.PLAY)
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp)) {
        WidePill(action, {
            when {
                report.phase in setOf(LabPhase.THINK, LabPhase.PLAY) -> runtime.cancelLabButton()
                active -> runtime.toggleLabButton(source)
                source == ButtonSource.GLASSES -> runtime.toggleLabButton(source)
                context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED -> {
                    denied = false
                    runtime.toggleLabButton(source)
                }
                else -> permission.launch(Manifest.permission.RECORD_AUDIO)
            }
        }, Modifier.fillMaxWidth(), enabled = active || (ready && mode == LabMode.OFF))
        val note = when {
            report.phase == LabPhase.UPLOAD && report.inputEnded -> stringResource(R.string.p63_stopped)
            denied -> stringResource(R.string.p60_permission)
            !ready -> stringResource(R.string.p60_offline)
            mode != LabMode.OFF -> stringResource(R.string.p60_busy)
            report.phase == LabPhase.UPLOAD -> stringResource(R.string.p60_listening)
            report.phase == LabPhase.ERROR && phoneMic -> stringResource(R.string.p60_error, report.error)
            report.phase == LabPhase.ERROR -> if (report.error in setOf("NO_HEADSET", "AUDIO_TIMEOUT", "ROUTE_LOST",
                    "MIC_NO_STREAM", "MIC_NO_PACKETS", "MIC_ENDED", "MIC_STALLED", "MIC_OVERRUN", "NO_AUDIO"))
                stringResource(R.string.p60_mic) else stringResource(R.string.p60_error, report.error)
            report.phase == LabPhase.SENT -> stringResource(R.string.p60_done, report.sentMs / 1000f, (report.mediaMs ?: 0) / 1000f)
            report.phase == LabPhase.INTERRUPTED -> stringResource(R.string.p60_cancelled)
            else -> stringResource(R.string.p60_note)
        }
        Footnote(note)
        if (!active && ready && mode == LabMode.OFF) {
            androidx.compose.foundation.layout.Row {
                for (input in ButtonSource.entries) {
                    val label = when (input) {
                        ButtonSource.GLASSES -> R.string.p62_native
                        ButtonSource.PHONE -> R.string.p62_phone
                    }
                    ActionPill(stringResource(label), { source = input; denied = false }, quiet = source != input)
                }
            }
        }
        if (report.phase == LabPhase.UPLOAD) {
            WidePill(stringResource(R.string.p60_cancel), runtime::cancelLabButton, Modifier.fillMaxWidth(), quiet = true)
        }
        if (report.answer.isNotBlank()) Footnote("Codex · " + report.answer)
        if (report.events.isNotBlank()) Footnote(report.events)
    }
}
