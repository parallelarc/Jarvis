package com.parallelarc.jarvis.jarvis

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.parallelarc.jarvis.core.design.Jarvis
import com.parallelarc.jarvis.core.media.ConfigBusy
import com.parallelarc.jarvis.outside.ROBUSTA
import com.parallelarc.jarvis.settings.ActionPill
import com.parallelarc.jarvis.settings.Footnote
import com.parallelarc.jarvis.settings.Rows
import com.parallelarc.jarvis.settings.SectionLabel
import com.parallelarc.jarvis.settings.TextSheet
import com.parallelarc.jarvis.settings.ToggleRow
import com.parallelarc.jarvis.settings.ValueRow
import com.parallelarc.jarvis.ui.paste
import com.parallelarc.jarvis.ui.rememberHaptics
import kotlinx.coroutines.launch

@Composable
fun JarvisHomeCard(
    bridge: JarvisBridge,
    glassesReady: Boolean,
    modifier: Modifier = Modifier,
) {
    val cfg by bridge.config.collectAsStateWithLifecycle()
    val st by bridge.state.collectAsStateWithLifecycle()
    val haptics = rememberHaptics()

    LaunchedEffect(bridge) { bridge.ensureStarted() }

    if (!cfg.enabled) return

    Column(modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val wakeHint = when {
            !cfg.handsFreeWake -> "语音唤醒已关闭"
            st.customWakePhrase.isNotBlank() -> "直接喊「${st.customWakePhrase}」或长按右镜腿说话"
            else -> "长按右镜腿直接说话（可在「我的」录入唤醒词）"
        }
        val error = if (st.lastError.startsWith("CODEX_ERROR:")) "Jarvis 暂时无法回答，请在电脑上查看" else st.lastError
        val statusLine = when {
            !st.connected && cfg.autoDiscover -> st.discoveryHint.ifBlank { "正在通过 Tailscale 查找 Jarvis" }
            !cfg.configured && !st.connected -> "请在「我的」配置 Mac 或开启自动跟随"
            !st.connected -> "未连接 Mac" + if (error.isNotBlank()) " · $error" else ""
            !glassesReady -> "已连接 Mac，等待眼镜连接"
            st.phase == JarvisPhase.RECORDING -> "正在通过眼镜收音"
            st.phase == JarvisPhase.THINKING -> "正在等待 Jarvis 回答"
            st.phase == JarvisPhase.SPEAKING -> "正在通过眼镜播报"
            error.isNotBlank() -> "提示：$error"
            else -> "已连接 ${st.masterThreadName} · $wakeHint"
        }
        Footnote(statusLine)

        if (glassesReady && cfg.hudEnabled && st.hasMultiPageHud) {
            JarvisHudPageBar(
                pageIndex = st.hudPageIndex,
                pageCount = st.hudPageCount,
                onPrev = {
                    haptics.tick(0.5f, touch = true)
                    bridge.requestHudPage("prev")
                },
                onNext = {
                    haptics.tick(0.5f, touch = true)
                    bridge.requestHudPage("next")
                },
                onFirst = {
                    haptics.tick(0.5f, touch = true)
                    bridge.requestHudPage("first")
                },
                onClose = {
                    haptics.tick(0.5f, touch = true)
                    bridge.requestHudPage("close")
                },
            )
        }
    }
}

@Composable
fun JarvisSettingsSection(bridge: JarvisBridge, onOpenWakeWord: (() -> Unit)? = null) {
    val cfg by bridge.config.collectAsStateWithLifecycle()
    val st by bridge.state.collectAsStateWithLifecycle()
    val mc by bridge.configState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var editingUrl by remember { mutableStateOf(false) }
    var editingToken by remember { mutableStateOf(false) }
    val previewAvailable by bridge.voicePreviewAvailable.collectAsStateWithLifecycle(initialValue = false)
    var probing by remember { mutableStateOf(false) }
    var probeInfo by remember { mutableStateOf<String?>(null) }
    var probeProblem by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(st.connected, st.macTailscaleUrl, cfg.serverUrl) {
        probeInfo = null
        probeProblem = null
    }
    var armingRobusta by remember { mutableStateOf(false) }
    var robustaNote by remember { mutableStateOf<String?>(null) }
    var robustaProblem by remember { mutableStateOf<String?>(null) }

    Column {
        SectionLabel("Jarvis · Mac 主控连接")
        Rows(
            {
                ToggleRow(
                    title = "启用 Jarvis 眼镜桥",
                    on = cfg.enabled,
                    onChange = { on -> bridge.updateConfig { it.copy(enabled = on) } },
                    sub = if (st.connected) "已连接 · ${st.masterThreadName}" else if (cfg.enabled) "等待连接到 Mac" else "已停用",
                )
            },
            if (cfg.enabled) ({
                ToggleRow(
                    title = "通过 Tailscale 自动跟随 Mac",
                    on = cfg.autoDiscover,
                    onChange = { on -> bridge.updateConfig { it.copy(autoDiscover = on) } },
                    sub = when {
                        !cfg.autoDiscover -> "使用手动设置的地址"
                        st.connected && st.autoConnected -> "已自动连接 · ${st.macTailscaleUrl}"
                        st.connected -> "已通过备用地址连接"
                        else -> st.discoveryHint.ifBlank { "正在查找在线的 Jarvis" }
                    },
                )
            }) else null,
            if (cfg.enabled) ({
                ValueRow(
                    title = if (cfg.autoDiscover) "备用服务地址" else "Mac 服务地址",
                    value = cfg.serverUrl.ifBlank { if (cfg.autoDiscover) "选填" else "未设置" },
                    onClick = { editingUrl = true },
                    sub = if (cfg.autoDiscover) "自动连接无需填写。局域网和 USB 可手动配置" else "可选择局域网、USB 或 Tailscale 地址",
                )
            }) else null,
            if (cfg.enabled && (!cfg.autoDiscover || cfg.serverUrl.isNotBlank())) ({
                val maskedTok = when {
                    cfg.token.isNotBlank() -> "已设置"
                    cfg.isTailscaleTarget -> "Tailscale 免令牌"
                    else -> "未设置"
                }
                ValueRow(
                    title = if (cfg.autoDiscover) "备用地址令牌" else "访问令牌 (Token)",
                    value = maskedTok,
                    sub = if (cfg.autoDiscover) "自动发现的 Mac 不会收到此令牌" else "Mac 核验通过的 Tailscale 设备可留空，其他连接需要令牌",
                    onClick = { editingToken = true },
                )
            }) else null,
            if (cfg.enabled && (st.connected || cfg.configured)) ({
                ValueRow(
                    title = "测试 Mac 连接",
                    value = probeInfo ?: if (st.connected) "在线" else "点击测试",
                    problem = probeProblem,
                    busy = probing,
                    onClick = {
                        if (!probing) scope.launch {
                            probing = true
                            probeProblem = null
                            try {
                                val ms = bridge.probe(cfg)
                                probeInfo = "${ms} ms"
                                if (!st.connected) bridge.restartConnection()
                            } catch (e: Exception) {
                                probeInfo = null
                                probeProblem = "连接失败：${e.message}"
                            } finally {
                                probing = false
                            }
                        }
                    },
                )
            }) else null,
            if (cfg.enabled) ({
                ToggleRow(
                    title = "免掏手机语音唤醒与自动提交",
                    on = cfg.handsFreeWake,
                    onChange = { on -> bridge.updateConfig { it.copy(handsFreeWake = on) } },
                    sub = "喊唤醒词或长按右镜腿。上扬音表示正在听，下行音表示开始思考。停顿后自动发送，单次最长 2 分钟",
                )
            }) else null,
            if (cfg.enabled) ({
                ToggleRow(
                    title = "全双工免唤醒词开口插话",
                    on = cfg.fullDuplexBargeIn,
                    onChange = { on -> bridge.updateConfig { it.copy(fullDuplexBargeIn = on) } },
                    sub = "播报时通过眼镜麦克风检测插话，嘈杂时可关闭",
                )
            }) else null,
            if (cfg.enabled) ({
                ToggleRow(
                    title = "连续多轮免唤醒追问",
                    on = cfg.continuousFollowUp,
                    onChange = { on -> bridge.updateConfig { it.copy(continuousFollowUp = on) } },
                    sub = "播完后可直接追问，Jarvis 提问后会多等一会儿。无人接话时保留镜片回答",
                )
            }) else null,
            if (cfg.enabled && cfg.handsFreeWake && onOpenWakeWord != null) ({
                ValueRow(
                    title = "眼镜离线自定义唤醒词",
                    value = st.customWakePhrase.ifBlank { "点击录入 Hey Jarvis" },
                    sub = "按提示录制 3 遍唤醒词。眼镜本地监听，问答需要连接 Mac",
                    onClick = onOpenWakeWord,
                )
            }) else null,
            if (cfg.enabled && cfg.handsFreeWake) ({
                ToggleRow(
                    title = "静音原生唤醒提示音",
                    on = cfg.disableNativeHeyMeta,
                    onChange = { on -> bridge.updateConfig { it.copy(disableNativeHeyMeta = on) } },
                    sub = "只静音眼镜原生提示音，保留自定义唤醒词和 Jarvis 的收音提示音",
                )
            }) else null,
            if (cfg.enabled) ({
                ToggleRow(
                    title = "镜片收音提示与回答翻页",
                    on = cfg.hudEnabled,
                    onChange = { on -> bridge.updateConfig { it.copy(hudEnabled = on) } },
                    sub = "显示收音状态和回答。长回答随播报自动翻页，也可在手机上手动翻页",
                )
            }) else null,
            if (cfg.enabled) ({
                ValueRow(
                    title = st.voiceLabel,
                    value = when {
                        !previewAvailable -> "请先佩戴眼镜"
                        st.active -> "使用中"
                        else -> "▶ 试听"
                    },
                    sub = "通过眼镜试听中文播报。小爱可能联网合成",
                    problem = st.playbackError,
                    onClick = if (previewAvailable && !st.active) bridge::previewVoice else null,
                )
            }) else null,
            if (cfg.enabled) ({
                val robustaOn = mc.values[ROBUSTA] == true
                val busy = armingRobusta || mc.busy != null
                val valueLabel = when {
                    mc.busy == ConfigBusy.READING || mc.busy == ConfigBusy.READING_FULL -> "读取固件中…"
                    mc.busy == ConfigBusy.SENDING -> "写入中…"
                    robustaNote != null -> robustaNote!!
                    robustaOn -> "实体快门已开启"
                    else -> "未确认原生快门"
                }
                ValueRow(
                    title = "远程拍照模式",
                    value = valueLabel,
                    problem = robustaProblem,
                    busy = busy,
                    sub = if (robustaOn) {
                        "已写入原生快门设置。重启眼镜后可尝试拍摄，识图时可能需要 Wi-Fi 传图"
                    } else {
                        "点击可读取配置并写入原生快门设置，完成后请重启眼镜"
                    },
                    onClick = {
                        if (!busy && !robustaOn) scope.launch {
                            armingRobusta = true
                            robustaProblem = null
                            try {
                                val err = bridge.enableRobustaShutter()
                                if (err == null) {
                                    robustaNote = "已写入，请重启眼镜"
                                } else {
                                    robustaProblem = err
                                }
                            } finally {
                                armingRobusta = false
                            }
                        }
                    },
                )
            }) else null,
        )
    }

    if (editingUrl) {
        TextSheet(
            title = "Mac 服务地址",
            initial = cfg.serverUrl,
            onSave = { v -> bridge.updateConfig { it.copy(serverUrl = v.trim()) } },
            onDismiss = { editingUrl = false },
            sub = "填写局域网、USB 或 Tailscale 地址和端口。请在令牌栏单独填写凭据",
            hint = "http://192.168.1.16:18768",
            keyboard = KeyboardType.Uri,
            valid = { (cfg.autoDiscover && it.isBlank()) || isValidJarvisServerUrl(it) },
            extra = { set ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (st.macTailscaleUrl.isNotBlank()) {
                        ActionPill("Tailscale", { set(st.macTailscaleUrl) }, quiet = false)
                    }
                    if (st.macLanUrl.isNotBlank()) {
                        ActionPill("局域网", { set(st.macLanUrl) }, quiet = true)
                    }
                    ActionPill("USB 本机", { set("http://127.0.0.1:18768") }, quiet = true)
                    ActionPill("粘贴", { paste(context)?.let(set) }, quiet = true)
                }
            },
        )
    }

    if (editingToken) {
        TextSheet(
            title = "Bearer 访问令牌",
            initial = cfg.token,
            onSave = { v -> bridge.updateConfig { it.copy(token = v.trim()) } },
            onDismiss = { editingToken = false },
            sub = "Mac 核验通过的 Tailscale 设备可留空。其他连接请从 Mac 项目的 secrets/jarvis.token 安全复制令牌",
            hint = if (cfg.isTailscaleTarget) "Tailscale 内网可留空，或粘贴 jarvis.token" else "粘贴 jarvis.token",
            secret = true,
            valid = { v ->
                val t = v.trim()
                t.length >= 8 || (t.isEmpty() && cfg.isTailscaleTarget)
            },
            extra = { set ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionPill("粘贴", { paste(context)?.trim()?.let(set) }, quiet = true)
                    if (cfg.isTailscaleTarget) {
                        ActionPill("留空免填", { set("") }, quiet = true)
                    }
                }
            },
        )
    }
}

@Composable
fun JarvisHudPageBar(
    pageIndex: Int,
    pageCount: Int,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onFirst: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = Jarvis.colors
    Row(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(colors.raised)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = "镜片 ${pageIndex + 1}/$pageCount 页",
            style = Jarvis.type.label,
            color = colors.textPrimary,
            modifier = Modifier.weight(1f).clickable(onClick = onFirst),
        )
        ActionPill("◀ 上页", onPrev, enabled = pageIndex > 0, quiet = true)
        ActionPill("下页 ▶", onNext, enabled = pageIndex + 1 < pageCount, quiet = pageIndex + 1 >= pageCount)
        ActionPill("关屏", onClose, quiet = true)
    }
}
