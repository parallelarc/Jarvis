package com.parallelarc.jarvis.settings

import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import com.parallelarc.jarvis.appString
import com.parallelarc.jarvis.R
import com.parallelarc.jarvis.band.BandNotice
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.parallelarc.jarvis.band.VirtualGesture
import com.parallelarc.jarvis.core.design.Jarvis
import com.parallelarc.jarvis.core.session.LinkState
import com.parallelarc.jarvis.jarvis.JarvisBridge
import com.parallelarc.jarvis.jarvis.JarvisHudPageBar
import kotlinx.coroutines.launch

/** Debug controls for the internal virtual band. */
@Composable
internal fun BandPart(model: SettingsViewModel) {
    val glasses by model.connection.state.collectAsStateWithLifecycle()
    VirtualBandSection(bridge = model.jarvis, glassesReady = glasses.link == LinkState.READY)
}

@Composable
private fun VirtualBandSection(bridge: JarvisBridge, glassesReady: Boolean) {
    val host = LocalHost.current
    val scope = rememberCoroutineScope()
    val vb by bridge.virtualBandState.collectAsStateWithLifecycle()
    val jState by bridge.state.collectAsStateWithLifecycle()
    val jCfg by bridge.config.collectAsStateWithLifecycle()

    var connecting by remember { mutableStateOf(false) }
    var actionBusy by remember { mutableStateOf(false) }
    var actionFeedback by remember { mutableStateOf<BandNotice?>(null) }
    var actionProblem by remember(LocalConfiguration.current.locales) { mutableStateOf<String?>(null) }

    val linkBusy = connecting || vb.linkState == LinkState.CONNECTING
    val statusText = when {
        !vb.enabled -> stringResource(R.string.band_off)
        !glassesReady -> stringResource(R.string.band_waiting)
        vb.ready && vb.gesturesSubscribed -> stringResource(R.string.band_online)
        vb.ready -> stringResource(R.string.band_linked)
        linkBusy -> stringResource(R.string.band_linking)
        else -> stringResource(R.string.band_standby)
    }
    val subText = when {
        !vb.enabled -> stringResource(R.string.band_summary)
        vb.lastNote.isNotBlank() -> vb.lastNote
        vb.ready -> stringResource(R.string.band_counts, vb.sentCount, vb.ackCount)
        else -> stringResource(R.string.band_instructions)
    }

    SectionLabel(stringResource(R.string.band_title))
    Rows(
        {
            ToggleRow(
                title = stringResource(R.string.band_enable),
                on = vb.enabled,
                onChange = { turnOn ->
                    actionProblem = null
                    actionFeedback = null
                    scope.launch {
                        if (turnOn) {
                            connecting = true
                            try {
                                val res = bridge.connectVirtualBand()
                                res.exceptionOrNull()?.message?.let { actionProblem = it }
                            } finally {
                                connecting = false
                            }
                        } else {
                            bridge.disconnectVirtualBand()
                        }
                    }
                },
                sub = subText,
                busy = linkBusy,
            )
        },
        if (vb.enabled) row {
            RowFrame(
                title = stringResource(R.string.band_status),
                onClick = null,
                sub = if (vb.ready) {
                    stringResource(R.string.band_connection_stats, statusText, vb.sentCount, vb.ackCount) +
                        if (vb.lastGesture.isNotBlank()) {
                            val last = when (vb.lastGesture) {
                                "open_camera" -> stringResource(R.string.band_remote_camera)
                                "async_photo" -> stringResource(R.string.band_take_photo)
                                else -> VirtualGesture.of(vb.lastGesture)?.let { stringResource(it.labelId) } ?: vb.lastGesture
                            }
                            " · " + stringResource(R.string.band_recent, last)
                        } else ""
                } else {
                    statusText
                },
                busy = linkBusy,
                problem = actionProblem,
            ) {
                ActionPill(
                    text = if (vb.ready) stringResource(R.string.band_reconnect) else stringResource(R.string.band_connect),
                    onClick = {
                        if (glassesReady && !linkBusy) {
                            host.haptics.tick(0.5f, touch = true)
                            actionProblem = null
                            scope.launch {
                                connecting = true
                                try {
                                    val res = bridge.connectVirtualBand()
                                    if (res.isSuccess) {
                                        actionFeedback = BandNotice(R.string.band_now_ready)
                                    } else {
                                        actionProblem = res.exceptionOrNull()?.message ?: appString(R.string.band_connect_failed)
                                    }
                                } finally {
                                    connecting = false
                                }
                            }
                        }
                    },
                    enabled = glassesReady && !linkBusy,
                    quiet = vb.ready,
                    modifier = Modifier.padding(start = 12.dp),
                )
            }
        } else null,
    )

    if (vb.enabled) {
        fun fireGesture(gesture: VirtualGesture) {
            if (!glassesReady || actionBusy) return
            host.haptics.tick(0.7f, touch = true)
            actionProblem = null
            scope.launch {
                actionBusy = true
                try {
                    val res = bridge.triggerVirtualGesture(gesture)
                    if (res.isSuccess) {
                        actionFeedback = BandNotice(R.string.band_injected, gesture)
                    } else {
                        actionProblem = res.exceptionOrNull()?.message ?: appString(R.string.band_send_failed)
                    }
                } finally {
                    actionBusy = false
                }
            }
        }

        fun fireOpenCamera() {
            if (!glassesReady || actionBusy) return
            host.haptics.tick(0.75f, touch = true)
            actionProblem = null
            scope.launch {
                actionBusy = true
                try {
                    val res = bridge.openCameraViaVirtualBand()
                    if (res.isSuccess) {
                        actionFeedback = BandNotice(R.string.band_viewfinder)
                    } else {
                        actionProblem = res.exceptionOrNull()?.message ?: appString(R.string.band_viewfinder_failed)
                    }
                } finally {
                    actionBusy = false
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        if (jCfg.hudEnabled && jState.hasMultiPageHud) {
            JarvisHudPageBar(
                pageIndex = jState.hudPageIndex,
                pageCount = jState.hudPageCount,
                onPrev = {
                    host.haptics.tick(0.5f, touch = true)
                    bridge.requestHudPage("prev")
                },
                onNext = {
                    host.haptics.tick(0.5f, touch = true)
                    bridge.requestHudPage("next")
                },
                onFirst = {
                    host.haptics.tick(0.5f, touch = true)
                    bridge.requestHudPage("first")
                },
                onClose = {
                    host.haptics.tick(0.5f, touch = true)
                    bridge.requestHudPage("close")
                },
                modifier = Modifier.padding(horizontal = SIDE).padding(bottom = 10.dp),
            )
        }

        val colors = Jarvis.colors
        val padEnabled = glassesReady && !actionBusy
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = SIDE)
                .clip(RoundedCornerShape(CARD_RADIUS))
                .background(colors.raised)
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.band_remote),
                style = Jarvis.type.label,
                color = colors.textSecondary,
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                RemotePadKey(stringResource(R.string.band_remote_power), padEnabled, primary = false, Modifier.weight(1f)) { fireGesture(VirtualGesture.WAKE) }
                RemotePadKey(stringResource(R.string.band_remote_up), padEnabled, primary = false, Modifier.weight(1f)) { fireGesture(VirtualGesture.SCROLL_UP) }
                RemotePadKey(stringResource(R.string.band_remote_apps), padEnabled, primary = false, Modifier.weight(1f)) { fireGesture(VirtualGesture.APPS) }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                RemotePadKey(stringResource(R.string.band_remote_left), padEnabled, primary = false, Modifier.weight(1f)) { fireGesture(VirtualGesture.SCROLL_LEFT) }
                RemotePadKey(stringResource(R.string.band_remote_select), padEnabled, primary = true, Modifier.weight(1f)) { fireGesture(VirtualGesture.SELECT) }
                RemotePadKey(stringResource(R.string.band_remote_right), padEnabled, primary = false, Modifier.weight(1f)) { fireGesture(VirtualGesture.SCROLL_RIGHT) }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                RemotePadKey(stringResource(R.string.band_remote_back), padEnabled, primary = false, Modifier.weight(1f)) { fireGesture(VirtualGesture.BACK) }
                RemotePadKey(stringResource(R.string.band_remote_down), padEnabled, primary = false, Modifier.weight(1f)) { fireGesture(VirtualGesture.SCROLL_DOWN) }
                RemotePadKey(stringResource(R.string.band_remote_camera), padEnabled, primary = false, Modifier.weight(1f)) { fireOpenCamera() }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                RemotePadKey(stringResource(R.string.band_remote_assistant), padEnabled, primary = false, Modifier.fillMaxWidth()) { fireGesture(VirtualGesture.ASSISTANT) }
            }
        }

        val footerNote = when {
            actionProblem != null -> actionProblem!!
            actionFeedback != null -> actionFeedback!!.text()
            !glassesReady -> stringResource(R.string.band_wait_hint)
            vb.ready -> stringResource(R.string.band_debug_hint)
            else -> stringResource(R.string.band_first_hint)
        }
        Footnote(footerNote, color = if (actionProblem != null) colors.signal else colors.textSecondary)
    }
}

@Composable
private fun RemotePadKey(
    label: String,
    enabled: Boolean,
    primary: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val colors = Jarvis.colors
    val bg = if (primary) colors.accentDim else colors.control
    val borderColor = if (primary) colors.accent else colors.hairline
    val textColor = if (primary) colors.accent else colors.textPrimary
    Box(
        modifier
            .height(46.dp)
            .alpha(if (enabled) 1f else 0.42f)
            .clip(RoundedCornerShape(14.dp))
            .background(bg)
            .border(width = if (primary) 1.dp else 0.5.dp, color = borderColor, shape = RoundedCornerShape(14.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = Jarvis.type.label,
            color = textColor,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
