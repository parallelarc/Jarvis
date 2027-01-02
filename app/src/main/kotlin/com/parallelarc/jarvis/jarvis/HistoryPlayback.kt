package com.parallelarc.jarvis.jarvis

import androidx.compose.ui.res.stringResource
import com.parallelarc.jarvis.R
import android.media.AudioAttributes
import android.media.MediaPlayer
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.parallelarc.jarvis.core.design.Jarvis
import com.parallelarc.jarvis.ui.JarvisIcons
import kotlinx.coroutines.delay

/** Only the last position, never a player, survives leaving the tab. */
internal class ReplayPosition {
    private var name = ""
    private var offset = 0
    fun save(recording: String, ms: Int) {
        name = recording
        offset = ms.coerceAtLeast(0)
    }
    fun start(recording: String, duration: Int): Int =
        if (name == recording && offset < duration) offset else 0
}

internal fun audioTime(ms: Int): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    return "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
}

@Composable
internal fun HistoryPlayback(turn: JarvisChatTurn, bridge: JarvisBridge, resume: ReplayPosition, close: () -> Unit) {
    val progressDescription = stringResource(R.string.chat_progress)
    val name = turn.audioName
    val colors = Jarvis.colors
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var attempt by remember(name) { mutableIntStateOf(0) }
    val player = remember(name, attempt) { MediaPlayer() }
    var duration by remember(player) { mutableIntStateOf(0) }
    var position by remember(player) { mutableIntStateOf(0) }
    var dragging by remember(player) { mutableStateOf(false) }
    var playing by remember(player) { mutableStateOf(false) }
    var failed by remember(player) { mutableStateOf(false) }
    var speed by remember(player) { mutableFloatStateOf(1f) }

    fun fail() {
        playing = false
        failed = true
    }
    fun save() {
        if (duration > 0 && !failed) resume.save(name, position)
    }
    fun play() {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        runCatching {
            player.start()
            player.playbackParams = player.playbackParams.setSpeed(speed)
            playing = true
        }.onFailure { fail() }
    }
    DisposableEffect(player) {
        player.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        player.setOnPreparedListener {
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@setOnPreparedListener
            duration = it.duration
            if (duration <= 0) return@setOnPreparedListener fail()
            position = resume.start(name, duration)
            if (position > 0) it.seekTo(position)
            play()
        }
        player.setOnCompletionListener {
            position = 0
            playing = false
            close()
        }
        player.setOnErrorListener { _, _, _ -> fail(); true }
        onDispose {
            save()
            player.setOnPreparedListener(null)
            player.setOnCompletionListener(null)
            player.setOnErrorListener(null)
            player.release()
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
        save()
        player.setOnPreparedListener(null)
        player.reset()
        close()
    }
    LaunchedEffect(player) {
        val recording = bridge.historyRecording(name)
        if (recording == null) fail()
        else if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            runCatching {
                player.setDataSource(recording.absolutePath)
                player.prepareAsync()
            }.onFailure { fail() }
        }
    }
    LaunchedEffect(player, playing) {
        while (playing) {
            if (!dragging) position = runCatching { player.currentPosition }.getOrDefault(position)
            delay(200)
        }
    }

    Column(Modifier.fillMaxWidth().background(colors.raised).padding(horizontal = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            IconButton(enabled = failed || duration > 0, onClick = {
                when {
                    failed -> attempt++
                    playing -> runCatching { player.pause(); playing = false }.onFailure { fail() }
                    else -> play()
                }
            }) {
                Icon(
                    when { failed -> JarvisIcons.Refresh; playing -> JarvisIcons.Pause; else -> JarvisIcons.Play },
                    when { failed -> stringResource(R.string.chat_retry_replay); playing -> stringResource(R.string.chat_pause_replay); else -> stringResource(R.string.chat_resume_replay) },
                    Modifier.size(23.dp), tint = colors.accent,
                )
            }
            Text(
                when {
                    failed -> stringResource(R.string.chat_audio_error)
                    duration == 0 -> stringResource(R.string.chat_audio_loading)
                    else -> turn.displayQuestion.ifBlank { stringResource(R.string.chat_recording) }
                },
                Modifier.weight(1f), style = Jarvis.type.label, color = colors.textPrimary,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            if (duration > 0 && !failed) {
                Box(
                    Modifier.size(48.dp).clip(RoundedCornerShape(12.dp)).clickable(role = Role.Button, onClickLabel = stringResource(R.string.chat_speed)) {
                        speed = when (speed) { 1f -> 1.5f; 1.5f -> 2f; else -> 1f }
                        if (playing) play()
                    },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(if (speed == 1.5f) "1.5×" else "${speed.toInt()}×", color = colors.accent, style = Jarvis.type.label)
                }
            }
            IconButton(onClick = close) { Icon(JarvisIcons.Close, stringResource(R.string.chat_stop_replay), Modifier.size(18.dp), tint = colors.textSecondary) }
        }
        if (duration > 0 && !failed) {
            Row(Modifier.padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(audioTime(position), style = Jarvis.type.label, color = colors.textSecondary)
                Slider(
                    value = position.toFloat().coerceIn(0f, duration.toFloat()),
                    valueRange = 0f..duration.toFloat(),
                    onValueChange = { dragging = true; position = it.toInt() },
                    onValueChangeFinished = {
                        runCatching { player.seekTo(position) }.onFailure { fail() }
                        dragging = false
                    },
                    colors = SliderDefaults.colors(thumbColor = colors.accent, activeTrackColor = colors.accent,
                        inactiveTrackColor = colors.control),
                    modifier = Modifier.weight(1f).semantics { contentDescription = progressDescription },
                )
                Text(audioTime(duration), style = Jarvis.type.label, color = colors.textSecondary)
            }
        }
    }
}
