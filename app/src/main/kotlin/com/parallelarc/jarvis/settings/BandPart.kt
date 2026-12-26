package com.parallelarc.jarvis.settings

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
    var actionFeedback by remember { mutableStateOf<String?>(null) }
    var actionProblem by remember { mutableStateOf<String?>(null) }

    val linkBusy = connecting || vb.linkState == LinkState.CONNECTING
    val statusText = when {
        !vb.enabled -> "已关闭"
        !glassesReady -> "等待眼镜蓝牙连接"
        vb.ready && vb.gesturesSubscribed -> "在线 · 手势已激活"
        vb.ready -> "子流已连接"
        linkBusy -> "正在连接…"
        else -> "待机未连接"
    }
    val subText = when {
        !vb.enabled -> "在手机内存中模拟硬件肌电手环（AirShield 子流 1），无需佩戴物理手环即可操控镜片 HUD"
        vb.lastNote.isNotBlank() -> vb.lastNote
        vb.ready -> "已发送 ${vb.sentCount} 次 · 眼镜确认 ${vb.ackCount} 次"
        else -> "佩戴眼镜点亮镜片后点击「连接手环」即可建立子流"
    }

    SectionLabel("软件虚拟手环")
    Rows(
        {
            ToggleRow(
                title = "启用软件虚拟手环",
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
                title = "虚拟手环链路",
                onClick = null,
                sub = if (vb.ready) {
                    "$statusText · 发送 ${vb.sentCount} / 确认 ${vb.ackCount}" +
                        if (vb.lastGesture.isNotBlank()) " · 最近：${vb.lastGesture}" else ""
                } else {
                    statusText
                },
                busy = linkBusy,
                problem = actionProblem,
            ) {
                ActionPill(
                    text = if (vb.ready) "重新连接" else "连接手环",
                    onClick = {
                        if (glassesReady && !linkBusy) {
                            host.haptics.tick(0.5f, touch = true)
                            actionProblem = null
                            scope.launch {
                                connecting = true
                                try {
                                    val res = bridge.connectVirtualBand()
                                    if (res.isSuccess) {
                                        actionFeedback = "虚拟手环子流已就绪"
                                    } else {
                                        actionProblem = res.exceptionOrNull()?.message ?: "虚拟手环连接失败"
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
                        actionFeedback = "已注入手势：${gesture.labelZh}"
                    } else {
                        actionProblem = res.exceptionOrNull()?.message ?: "手势发送失败"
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
                        actionFeedback = "已唤起镜片原生相机取景器"
                    } else {
                        actionProblem = res.exceptionOrNull()?.message ?: "唤起镜片相机失败"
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
                text = "镜片手势遥控面板",
                style = Jarvis.type.label,
                color = colors.textSecondary,
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                RemotePadKey("唤醒 / 休眠", padEnabled, primary = false, Modifier.weight(1f)) { fireGesture(VirtualGesture.WAKE) }
                RemotePadKey("▲ 上滑", padEnabled, primary = false, Modifier.weight(1f)) { fireGesture(VirtualGesture.SCROLL_UP) }
                RemotePadKey("应用抽屉", padEnabled, primary = false, Modifier.weight(1f)) { fireGesture(VirtualGesture.APPS) }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                RemotePadKey("◀ 左滑", padEnabled, primary = false, Modifier.weight(1f)) { fireGesture(VirtualGesture.SCROLL_LEFT) }
                RemotePadKey("● 确认", padEnabled, primary = true, Modifier.weight(1f)) { fireGesture(VirtualGesture.SELECT) }
                RemotePadKey("右滑 ▶", padEnabled, primary = false, Modifier.weight(1f)) { fireGesture(VirtualGesture.SCROLL_RIGHT) }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                RemotePadKey("↩ 返回", padEnabled, primary = false, Modifier.weight(1f)) { fireGesture(VirtualGesture.BACK) }
                RemotePadKey("▼ 下滑", padEnabled, primary = false, Modifier.weight(1f)) { fireGesture(VirtualGesture.SCROLL_DOWN) }
                RemotePadKey("镜片相机", padEnabled, primary = false, Modifier.weight(1f)) { fireOpenCamera() }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                RemotePadKey("双击唤起机内助手", padEnabled, primary = false, Modifier.fillMaxWidth()) { fireGesture(VirtualGesture.ASSISTANT) }
            }
        }

        val footerNote = when {
            actionProblem != null -> actionProblem!!
            actionFeedback != null -> actionFeedback!!
            !glassesReady -> "等待眼镜蓝牙就绪后即可注入虚拟手环手势"
            vb.ready -> "可在这里调试虚拟手环手势和镜片翻页"
            else -> "首次操控时将自动尝试连接虚拟手环子流（请确保眼镜已展开佩戴）"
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
