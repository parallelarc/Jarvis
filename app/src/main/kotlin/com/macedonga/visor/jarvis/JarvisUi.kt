package com.macedonga.visor.jarvis

import android.Manifest
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.macedonga.visor.band.VirtualGesture
import com.macedonga.visor.connection.GlassesService
import com.macedonga.visor.core.design.Visor
import com.macedonga.visor.core.media.ConfigBusy
import com.macedonga.visor.outside.ROBUSTA
import com.macedonga.visor.settings.ActionPill
import com.macedonga.visor.settings.CARD_RADIUS
import com.macedonga.visor.settings.Footnote
import com.macedonga.visor.settings.Rows
import com.macedonga.visor.settings.SectionLabel
import com.macedonga.visor.settings.TextSheet
import com.macedonga.visor.settings.ToggleRow
import com.macedonga.visor.settings.ValueRow
import com.macedonga.visor.settings.WidePill
import com.macedonga.visor.ui.VisorIcons
import com.macedonga.visor.ui.paste
import com.macedonga.visor.ui.rememberHaptics
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun JarvisHomeCard(
    bridge: JarvisBridge,
    glassesReady: Boolean,
    modifier: Modifier = Modifier,
    onOpenWakeWord: (() -> Unit)? = null,
    onOpenChat: (() -> Unit)? = null,
) {
    val cfg by bridge.config.collectAsStateWithLifecycle()
    val st by bridge.state.collectAsStateWithLifecycle()
    val history by bridge.history.collectAsStateWithLifecycle()
    val totalTurns by bridge.totalMasterTurns.collectAsStateWithLifecycle()
    val vb by bridge.virtualBandState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptics = rememberHaptics()
    var showBandPad by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(bridge) { bridge.ensureStarted() }

    if (!cfg.enabled) return

    var elapsedSec by remember(st.phase, st.recordingStartedElapsedMs) { mutableLongStateOf(0L) }
    LaunchedEffect(st.phase, st.recordingStartedElapsedMs) {
        while (st.phase == JarvisPhase.RECORDING && st.recordingStartedElapsedMs > 0L) {
            elapsedSec = (SystemClock.elapsedRealtime() - st.recordingStartedElapsedMs) / 1000L
            delay(300)
        }
    }

    val micPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            GlassesService.hearInBackground(context)
            bridge.requestToggle()
        }
    }

    val mm = elapsedSec / 60
    val ss = elapsedSec % 60
    val buttonLabel = when (st.phase) {
        JarvisPhase.STARTING -> "正在开启麦克风…"
        JarvisPhase.RECORDING -> "● 正在收音 %02d:%02d · 点击发送".format(mm, ss)
        JarvisPhase.THINKING -> "◐ Jarvis 思考中 · 点击打断"
        JarvisPhase.SPEAKING -> "▶ 正在播报 · 点击打断并重说"
        JarvisPhase.IDLE -> if (cfg.preferPhoneMic) "对 Jarvis 说话（手机麦）" else "对 Jarvis 说话"
    }

    val canAct = st.connected && (st.active || cfg.preferPhoneMic || glassesReady)

    Column(modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        WidePill(
            text = buttonLabel,
            onClick = {
                if (!st.active && cfg.preferPhoneMic &&
                    context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
                ) {
                    micPerm.launch(Manifest.permission.RECORD_AUDIO)
                } else {
                    GlassesService.hearInBackground(context)
                    bridge.requestToggle()
                }
            },
            modifier = Modifier.fillMaxWidth(),
            enabled = canAct,
            busy = st.phase == JarvisPhase.STARTING,
        )

        if (st.phase == JarvisPhase.RECORDING || st.phase == JarvisPhase.STARTING) {
            WidePill(
                text = "取消本轮收音",
                onClick = bridge::requestCancel,
                modifier = Modifier.fillMaxWidth(),
                quiet = true,
            )
        }

        val wakeHint = when {
            !cfg.handsFreeWake -> "支持锁屏与手动点击开麦"
            st.customWakePhrase.isNotBlank() -> "免掏手机：直接喊「${st.customWakePhrase}」或长按右镜腿说话（原生 Hey Meta 已移除）"
            else -> "免掏手机：点击下方录入「Hey Jarvis」唤醒词，或长按右镜腿直接说话"
        }
        val statusLine = when {
            !cfg.configured -> "尚未配置 Mac 服务地址与令牌（前往 Jarvis 设置配置）"
            !st.connected -> "未连接 Mac 上的 jarvisd（${cfg.serverUrl}）" + if (st.lastError.isNotBlank()) " · ${st.lastError}" else ""
            !glassesReady && !cfg.preferPhoneMic -> "Mac 已连接 · 等待眼镜蓝牙就绪"
            st.phase == JarvisPhase.RECORDING -> "正在听（免掏手机唤醒说完停顿 ~1.6 秒即自动发送，长口述已续接 ${st.rolloverCount} 次）"
            st.lastError.isNotBlank() -> "提示：${st.lastError}"
            else -> "已连接 ${st.masterThreadName} · $wakeHint"
        }
        Footnote(statusLine)

        val latestTurn = history.lastOrNull()
        val previewQ = st.transcript.ifBlank { latestTurn?.question.orEmpty() }
        val previewA = st.lastAnswerSummary.ifBlank { latestTurn?.answer.orEmpty() }.replace('\n', ' ').trim()
        if (onOpenChat != null && (previewQ.isNotBlank() || previewA.isNotBlank() || totalTurns > 0)) {
            val colors = Visor.colors
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(CARD_RADIUS))
                    .background(colors.raised)
                    .clickable(onClick = onOpenChat)
                    .padding(horizontal = 16.dp, vertical = 13.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(VisorIcons.Chat, null, Modifier.size(15.dp), tint = colors.textSecondary)
                    Spacer(Modifier.width(6.dp))
                    Text(
                        "最近对话" + if (totalTurns > 0) " · 共 $totalTurns 轮" else "",
                        style = Visor.type.label,
                        color = colors.textSecondary,
                        modifier = Modifier.weight(1f),
                    )
                    Text("进入对话流 ›", style = Visor.type.label, color = colors.textPrimary)
                }
                if (previewQ.isNotBlank()) {
                    Text("我：$previewQ", style = Visor.type.label, color = colors.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (previewA.isNotBlank()) {
                    Text("Jarvis：$previewA", style = Visor.type.body, color = colors.textPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (onOpenWakeWord != null && cfg.handsFreeWake) {
                ActionPill(
                    text = if (st.customWakePhrase.isNotBlank()) {
                        "🎙 唤醒词 · ${st.customWakePhrase}"
                    } else {
                        "🎙 录入「Hey Jarvis」唤醒词"
                    },
                    onClick = {
                        haptics.tick(0.6f, touch = true)
                        onOpenWakeWord()
                    },
                    quiet = st.customWakePhrase.isNotBlank(),
                )
            }
            ActionPill(
                text = when {
                    showBandPad -> "收起虚拟手环"
                    vb.ready -> "虚拟手环 · 已连接"
                    else -> "虚拟手环遥控"
                },
                onClick = {
                    haptics.tick(0.5f, touch = true)
                    val nextOpen = !showBandPad
                    showBandPad = nextOpen
                    if (nextOpen && glassesReady && !vb.ready) {
                        scope.launch { bridge.connectVirtualBand() }
                    }
                },
                quiet = !vb.ready,
            )
        }
        if (showBandPad) {
            fun tapGesture(g: VirtualGesture) {
                if (!glassesReady) return
                haptics.tick(0.7f, touch = true)
                scope.launch { bridge.triggerVirtualGesture(g) }
            }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionPill("唤醒/休眠", { tapGesture(VirtualGesture.WAKE) }, enabled = glassesReady, quiet = true)
                    ActionPill("▲ 上滑", { tapGesture(VirtualGesture.SCROLL_UP) }, enabled = glassesReady, quiet = true)
                    ActionPill("应用抽屉", { tapGesture(VirtualGesture.APPS) }, enabled = glassesReady, quiet = true)
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionPill("◀ 左滑", { tapGesture(VirtualGesture.SCROLL_LEFT) }, enabled = glassesReady, quiet = true)
                    ActionPill("● 确认", { tapGesture(VirtualGesture.SELECT) }, enabled = glassesReady, quiet = false)
                    ActionPill("右滑 ▶", { tapGesture(VirtualGesture.SCROLL_RIGHT) }, enabled = glassesReady, quiet = true)
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionPill("↩ 返回", { tapGesture(VirtualGesture.BACK) }, enabled = glassesReady, quiet = true)
                    ActionPill("▼ 下滑", { tapGesture(VirtualGesture.SCROLL_DOWN) }, enabled = glassesReady, quiet = true)
                    ActionPill(
                        text = if (vb.ready) "已连接(${vb.ackCount})" else "连接手环",
                        onClick = { if (glassesReady) scope.launch { bridge.connectVirtualBand() } },
                        enabled = glassesReady,
                        quiet = true,
                    )
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionPill(
                        text = if (st.asyncCapturingPhoto) "拍照入队中…" else "📷 异步拍图喂AI",
                        onClick = {
                            if (glassesReady && !st.asyncCapturingPhoto) {
                                haptics.tick(0.8f, touch = true)
                                bridge.queueAsyncPhotoForAi()
                            }
                        },
                        enabled = glassesReady && !st.asyncCapturingPhoto,
                        quiet = false,
                    )
                    ActionPill(
                        text = if (st.asyncRecordingVideo) "⏹ 结束录像喂AI" else "🎥 异步录视频喂AI",
                        onClick = {
                            if (glassesReady) {
                                haptics.tick(0.8f, touch = true)
                                bridge.toggleAsyncVideoForAi()
                            }
                        },
                        enabled = glassesReady,
                        quiet = !st.asyncRecordingVideo,
                    )
                }
                if (st.queuedVisualCount > 0 || st.asyncRecordingVideo) {
                    val qNote = if (st.asyncRecordingVideo) {
                        "● 后台静默录像中（不打断对话，再点一次结束并注入 AI 上下文）"
                    } else {
                        "📎 已异步排入 AI 上下文：${st.queuedVisualCount} 帧画面（开口说话自动附带）"
                    }
                    Footnote(qNote)
                }
                val bandTip = when {
                    !glassesReady -> "等待眼镜蓝牙就绪…"
                    vb.lastNote.isNotBlank() -> vb.lastNote
                    vb.ready -> "虚拟手环在线，可点按操控镜片 HUD"
                    else -> "戴上眼镜后点击「连接手环」激活 HUD 控制"
                }
                Footnote("虚拟手环 · $bandTip")
            }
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
    var showVoicePicker by rememberSaveable { mutableStateOf(false) }
    var probing by remember { mutableStateOf(false) }
    var probeInfo by remember { mutableStateOf<String?>(null) }
    var probeProblem by remember { mutableStateOf<String?>(null) }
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
                    sub = if (st.connected) "已连接 · ${st.masterThreadName}" else if (cfg.enabled) "等待连接到 jarvisd" else "已停用",
                )
            },
            if (cfg.enabled) ({
                ValueRow(
                    title = "Mac 服务地址",
                    value = cfg.serverUrl.ifBlank { "未设置" },
                    onClick = { editingUrl = true },
                    sub = if (st.macTailscaleUrl.isNotBlank()) {
                        "已检测到 Mac Tailscale 5G 地址：${st.macTailscaleUrl}（点击可一键切换）"
                    } else {
                        "局域网 http://<Mac-IP>:18768、USB 127.0.0.1:18768 或 Tailscale 100.x.y.z:18768"
                    },
                )
            }) else null,
            if (cfg.enabled) ({
                val maskedTok = if (cfg.token.length > 8) "${cfg.token.take(4)}••••${cfg.token.takeLast(4)}" else if (cfg.token.isNotBlank()) "已设置" else "未设置"
                ValueRow(
                    title = "访问令牌 (Token)",
                    value = maskedTok,
                    onClick = { editingToken = true },
                )
            }) else null,
            if (cfg.enabled && cfg.configured) ({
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
                                bridge.restartConnection()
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
                    sub = "锁屏揣兜直接喊唤醒词或长按眼镜右镜腿即可对话（播报中也可直接唤醒打断），说完自动发送，反问后 6 秒免唤醒词续听",
                )
            }) else null,
            if (cfg.enabled) ({
                ToggleRow(
                    title = "全双工免唤醒词开口插话",
                    on = cfg.fullDuplexBargeIn,
                    onChange = { on -> bridge.updateConfig { it.copy(fullDuplexBargeIn = on) } },
                    sub = "AI 播报期间直接开口说「等等 / 不对…」即可实时打断并保留开头 0.5 秒预卷语音（带反回声文本过滤；嘈杂环境建议关闭）",
                )
            }) else null,
            if (cfg.enabled && cfg.handsFreeWake && onOpenWakeWord != null) ({
                ValueRow(
                    title = "眼镜离线自定义唤醒词",
                    value = st.customWakePhrase.ifBlank { "点击录入 Hey Jarvis" },
                    sub = "由眼镜低功耗离线芯片监听（录制 3 遍「嘿 贾维斯 / Hey Jarvis」，录入后自动关闭原生 Hey Meta）",
                    onClick = onOpenWakeWord,
                )
            }) else null,
            if (cfg.enabled && cfg.handsFreeWake) ({
                ToggleRow(
                    title = "静音并秒关原生 Meta 浮层",
                    on = cfg.disableNativeHeyMeta,
                    onChange = { on -> bridge.updateConfig { it.copy(disableNativeHeyMeta = on) } },
                    sub = "默认开启：保持底层离线唤醒芯片常驻监听 Hey Jarvis，同时关闭原生唤醒叮咚音、停用旧版 Meta AI 并在 0ms 秒关原生浮层",
                )
            }) else null,
            if (cfg.enabled) ({
                ToggleRow(
                    title = "镜片 28sp 实时字幕与摘要",
                    on = cfg.hudEnabled,
                    onChange = { on -> bridge.updateConfig { it.copy(hudEnabled = on) } },
                    sub = "通过原生提词器显示实时听写和三行回答结论",
                )
            }) else null,
            if (cfg.enabled) ({
                val modeDesc = if (st.ttsMode == "local") {
                    "纯本机 8-bit 离线语音大模型"
                } else {
                    "96kbps 在线高拟真流式神经语音 + 本机 8-bit 自动离线兜底"
                }
                ValueRow(
                    title = "贾维斯播报音色",
                    value = st.voiceLabel,
                    sub = "$modeDesc（点击展开切换女声 / 男声或试听）",
                    onClick = { showVoicePicker = !showVoicePicker },
                )
            }) else null,
            if (cfg.enabled) ({
                ToggleRow(
                    title = "使用手机麦克风代替眼镜",
                    on = cfg.preferPhoneMic,
                    onChange = { on -> bridge.updateConfig { it.copy(preferPhoneMic = on) } },
                    sub = "默认关闭（优先使用眼镜麦克风并支持跨 60 秒自动续流）",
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
                    else -> "蓝牙实时抓拍"
                }
                ValueRow(
                    title = "远程拍照模式",
                    value = valueLabel,
                    problem = robustaProblem,
                    busy = busy,
                    sub = if (robustaOn) {
                        "已启用原生 Robusta 实体快门（拍照落盘眼镜相册，失败时自动回退蓝牙抓拍）"
                    } else {
                        "无需重启即可通过蓝牙实时抓拍并存入手机相册；点击可一键写入实体快门开关（蓝牙读取约 2~3 分钟，完成后重启一次眼镜生效）"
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
        if (cfg.enabled && showVoicePicker) {
            val voices = st.availableVoices.ifEmpty { DEFAULT_JARVIS_VOICES }
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Footnote("选择贾维斯默认播报音色（实时同步到 Mac 主控）：")
                voices.chunked(2).forEach { pair ->
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        pair.forEach { v ->
                            val selected = st.voiceId == v.id
                            ActionPill(
                                text = (if (selected) "✓ " else "") + v.shortLabel,
                                onClick = { bridge.setVoice(voiceId = v.id, preview = true) },
                                enabled = st.connected,
                                quiet = !selected,
                            )
                        }
                    }
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val isAuto = st.ttsMode != "local"
                    ActionPill(
                        text = if (isAuto) "✓ 在线高拟真+离线兜底" else "切回在线高拟真",
                        onClick = { bridge.setVoice(ttsMode = "auto", preview = false) },
                        enabled = st.connected,
                        quiet = !isAuto,
                    )
                    ActionPill(
                        text = if (!isAuto) "✓ 纯本机 8-bit 离线" else "纯本机 8-bit 离线",
                        onClick = { bridge.setVoice(ttsMode = "local", preview = false) },
                        enabled = st.connected,
                        quiet = isAuto,
                    )
                    ActionPill(
                        text = "▶ 试听",
                        onClick = { bridge.setVoice(voiceId = st.voiceId, ttsMode = st.ttsMode, preview = true) },
                        enabled = st.connected && !st.active,
                        quiet = false,
                    )
                }
            }
        }
    }

    if (editingUrl) {
        TextSheet(
            title = "Mac 服务地址",
            initial = cfg.serverUrl,
            onSave = { v -> bridge.updateConfig { it.copy(serverUrl = v.trim()) } },
            onDismiss = { editingUrl = false },
            sub = "支持局域网 IP、USB 127.0.0.1 或 Tailscale 虚拟 IP",
            hint = "http://192.168.1.16:18768",
            keyboard = KeyboardType.Uri,
            valid = { it.trim().isNotEmpty() },
            extra = { set ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (st.macTailscaleUrl.isNotBlank()) {
                        ActionPill("Tailscale 5G", { set(st.macTailscaleUrl) }, quiet = false)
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
            sub = "在 Mac 终端运行 server/jarvis/jarvis.sh status 查看",
            hint = "粘贴 jarvis.token",
            secret = true,
            valid = { it.trim().length >= 8 },
            extra = { set ->
                ActionPill("粘贴", { paste(context)?.trim()?.let(set) }, quiet = true)
            },
        )
    }
}

/**
 * Top section of Tab 3 ("我的与设置"): Personal Profile, AI Persona/Addressing preferences,
 * live Jarvis session stats, quick voice switcher, and personal shortcuts.
 */
@Composable
fun JarvisMyProfileSection(
    bridge: JarvisBridge,
    fallbackOwnerName: String?,
    glassesConnected: Boolean,
    glassesBattery: Int?,
    onOpenChat: () -> Unit,
    onOpenJarvisConfig: () -> Unit,
    onOpenWakeWord: () -> Unit,
    onOpenAccounts: () -> Unit,
    onOpenMedia: () -> Unit,
) {
    val st by bridge.state.collectAsStateWithLifecycle()
    val profile by bridge.userProfile.collectAsStateWithLifecycle()
    val totalTurns by bridge.totalMasterTurns.collectAsStateWithLifecycle()
    val turns by bridge.history.collectAsStateWithLifecycle()
    val colors = Visor.colors

    var editingName by remember { mutableStateOf(false) }
    var editingPersona by remember { mutableStateOf(false) }
    var expandVoices by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(bridge) { bridge.ensureStarted() }

    val shownName = profile.displayName.ifBlank { fallbackOwnerName.orEmpty() }.ifBlank { "设置我的称呼" }
    val avatarChar = shownName.firstOrNull()?.uppercase() ?: "J"
    val count = maxOf(totalTurns, turns.size)

    Column(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(top = 18.dp, bottom = 6.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 1. Personal Identity & AI Persona Card
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(CARD_RADIUS))
                .background(colors.raised)
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(50.dp)
                        .clip(CircleShape)
                        .background(colors.control)
                        .clickable { editingName = true },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(avatarChar, style = Visor.type.heading, color = colors.textPrimary)
                }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f).clickable { editingName = true }) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(shownName, style = Visor.type.heading, color = colors.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.width(6.dp))
                        Icon(VisorIcons.Rename, "修改称呼", Modifier.size(13.dp), tint = colors.textSecondary)
                    }
                    Text(
                        text = profile.personaNote.ifBlank { "点击下方设置 Jarvis 对你的专属记忆与回答偏好" },
                        style = Visor.type.label,
                        color = colors.textSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            // 3 Quick Personal Stat Cells
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ProfileStatCell(
                    label = "主控连接",
                    value = if (st.connected) "在线" else "未连接",
                    highlight = st.connected,
                    onClick = onOpenJarvisConfig,
                    modifier = Modifier.weight(1f),
                )
                ProfileStatCell(
                    label = "AI 对话流",
                    value = "${count} 轮",
                    highlight = false,
                    onClick = onOpenChat,
                    modifier = Modifier.weight(1f),
                )
                ProfileStatCell(
                    label = "随身眼镜",
                    value = when {
                        glassesConnected && glassesBattery != null -> "$glassesBattery%"
                        glassesConnected -> "已连接"
                        else -> "待机"
                    },
                    highlight = glassesConnected,
                    onClick = onOpenMedia,
                    modifier = Modifier.weight(1f),
                )
            }

            // Quick Personal Action Pills
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ActionPill("偏好备注", { editingPersona = true }, quiet = true)
                ActionPill(
                    text = "音色 · ${st.voiceLabel.substringBefore(' ').trim()}",
                    onClick = { expandVoices = !expandVoices },
                    quiet = !expandVoices,
                )
                ActionPill("关联账号", onOpenAccounts, quiet = true)
            }

            if (expandVoices) {
                val voices = st.availableVoices.ifEmpty { DEFAULT_JARVIS_VOICES }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    voices.chunked(2).forEach { pair ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            pair.forEach { v ->
                                val selected = st.voiceId == v.id
                                ActionPill(
                                    text = (if (selected) "✓ " else "") + v.shortLabel,
                                    onClick = { bridge.setVoice(voiceId = v.id, preview = true) },
                                    enabled = st.connected,
                                    quiet = !selected,
                                )
                            }
                        }
                    }
                }
            }
        }

        // 2. Quick Jarvis Assistant Entry Rows right under My Profile
        Rows(
            {
                ValueRow(
                    title = "Jarvis · Mac 主控与网络配置",
                    value = if (st.connected) "已连接" else "去配置",
                    sub = if (st.connected) "${st.masterThreadName} · 局域网 / USB / Tailscale" else "配置服务地址、令牌、全双工打断与拍照模式",
                    onClick = onOpenJarvisConfig,
                )
            },
            {
                ValueRow(
                    title = "我的离线唤醒词",
                    value = st.customWakePhrase.ifBlank { "录入 Hey Jarvis" },
                    sub = "免掏手机唤醒眼镜直接与 Jarvis 对话",
                    onClick = onOpenWakeWord,
                )
            },
        )
    }

    if (editingName) {
        TextSheet(
            title = "Jarvis 怎么称呼你",
            initial = profile.displayName.ifBlank { fallbackOwnerName.orEmpty() },
            onSave = { v -> bridge.updateUserProfile { it.copy(displayName = v.trim()) } },
            onDismiss = { editingName = false },
            sub = "例如：先生、阿杰、老板（会在对话时同步给 Jarvis）",
            hint = "输入你的称呼",
            valid = { true },
        )
    }

    if (editingPersona) {
        TextSheet(
            title = "我的个人偏好与助手备注",
            initial = profile.personaNote,
            onSave = { v -> bridge.updateUserProfile { it.copy(personaNote = v.trim()) } },
            onDismiss = { editingPersona = false },
            sub = "告诉 Jarvis 你的日常习惯、回答风格或常用项目背景",
            hint = "例如：回答尽量精炼直接，涉及开发任务优先调度对应 Codex 会话",
            valid = { true },
        )
    }
}

@Composable
private fun ProfileStatCell(
    label: String,
    value: String,
    highlight: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = Visor.colors
    Column(
        modifier
            .clip(RoundedCornerShape(14.dp))
            .background(colors.surface)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Text(label, style = Visor.type.label, color = colors.textSecondary, maxLines = 1)
        Spacer(Modifier.height(4.dp))
        Text(
            value,
            style = Visor.type.label,
            color = if (highlight) Color(0xFF30D158) else colors.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
