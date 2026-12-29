package com.parallelarc.jarvis.jarvis

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.parallelarc.jarvis.core.design.Jarvis
import com.parallelarc.jarvis.core.media.ConfigBusy
import com.parallelarc.jarvis.outside.ROBUSTA
import com.parallelarc.jarvis.settings.ActionPill
import com.parallelarc.jarvis.settings.JarvisSheet
import com.parallelarc.jarvis.settings.PillsRow
import com.parallelarc.jarvis.settings.RowFrame
import com.parallelarc.jarvis.settings.Rows
import com.parallelarc.jarvis.settings.SectionLabel
import com.parallelarc.jarvis.settings.SheetAnswers
import com.parallelarc.jarvis.settings.SheetBody
import com.parallelarc.jarvis.settings.SheetField
import com.parallelarc.jarvis.settings.SheetTitle
import com.parallelarc.jarvis.settings.ToggleRow
import com.parallelarc.jarvis.settings.ValueRow
import com.parallelarc.jarvis.settings.row
import com.parallelarc.jarvis.ui.JarvisIcons
import com.parallelarc.jarvis.ui.paste
import com.parallelarc.jarvis.ui.rememberHaptics
import kotlinx.coroutines.launch

@Composable
fun JarvisHomeCard(
    bridge: JarvisBridge,
    glassesReady: Boolean,
    onSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cfg by bridge.config.collectAsStateWithLifecycle()
    val st by bridge.state.collectAsStateWithLifecycle()
    val haptics = rememberHaptics()

    LaunchedEffect(bridge) { bridge.ensureStarted() }

    val colors = Jarvis.colors
    val status = when {
        !cfg.enabled -> "已停用"
        st.phase == JarvisPhase.STARTING -> "准备收音"
        st.phase == JarvisPhase.RECORDING -> "正在听"
        st.phase == JarvisPhase.THINKING -> "正在思考"
        st.phase == JarvisPhase.SPEAKING -> "正在播报"
        !st.connected -> "Mac 未连接"
        !glassesReady -> "等待眼镜"
        st.lastError.isNotBlank() -> "上次对话遇到问题"
        else -> "可以提问"
    }
    val detail = when {
        !cfg.enabled -> "点此启用眼镜语音助手"
        !st.connected -> st.connectionHint(cfg)
        !glassesReady -> "Mac 已连接 · 请连接眼镜"
        st.active -> "Mac 已连接 · 按返回可打断"
        st.playbackError != null -> "播报中断，可前往「对话」查看回答"
        st.lastError == "选项未送达，请重新提问" || st.lastError == "眼镜收音中断" -> st.lastError
        st.lastError.startsWith("CODEX_ERROR:") -> "请在 Mac 上查看 Jarvis 状态"
        st.lastError.isNotBlank() -> "请重试或点此检查连接与语音设置"
        !cfg.handsFreeWake -> "Mac 已连接 · 语音唤醒已关闭"
        st.customWakePhrase.isNotBlank() -> "说「${st.customWakePhrase}」或长按右镜腿"
        else -> "长按右镜腿说话，或点此设置唤醒词"
    }
    val shape = RoundedCornerShape(20.dp)
    Column(modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier.fillMaxWidth().clip(shape).background(colors.surface).border(1.dp, colors.hairline, shape)
                .clickable(role = Role.Button, onClickLabel = "打开连接与语音设置", onClick = onSettings)
                .padding(horizontal = 14.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                JarvisIcons.Voice, null,
                Modifier.size(44.dp).background(if (st.connected) colors.accentDim else colors.raised, RoundedCornerShape(14.dp)).padding(10.dp),
                tint = if (st.connected) colors.accent else colors.textSecondary,
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Jarvis · $status", style = Jarvis.type.heading, color = colors.textPrimary)
                Text(detail, style = Jarvis.type.label, color = colors.textSecondary)
            }
            Icon(JarvisIcons.Chevron, null, Modifier.size(18.dp), tint = colors.textSecondary)
        }
        if (cfg.enabled && glassesReady && cfg.hudEnabled && st.hasMultiPageHud) {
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

private fun JarvisState.connectionHint(cfg: JarvisConfig): String = when {
    lastError == "Token 校验失败" -> if (cfg.autoDiscover) "请检查备用地址令牌" else "请检查访问令牌"
    cfg.autoDiscover -> discoveryHint.ifBlank { "正在通过 Tailscale 查找 Mac" }
    cfg.serverUrl.isBlank() -> "请设置手动地址或开启自动跟随"
    !cfg.configured -> "请检查手动地址和访问令牌"
    else -> "请检查网络，并在 Mac 上运行 jarvis start"
}

internal fun JarvisState.connectionMode(cfg: JarvisConfig): String = when {
    !connected -> "未连接"
    autoConnected -> "Tailscale 自动连接"
    cfg.autoDiscover -> "使用备用连接"
    else -> "手动连接"
}

@Composable
private fun CurrentMac(bridge: JarvisBridge, cfg: JarvisConfig, st: JarvisState) {
    val scope = rememberCoroutineScope()
    val url = st.connectedUrl
    var probing by remember(url) { mutableStateOf(false) }
    var result by remember(url) { mutableStateOf<String?>(null) }
    var problem by remember(url) { mutableStateOf<String?>(null) }
    val canRetry = cfg.autoDiscover || cfg.configured
    RowFrame(
        title = "当前 Mac 地址",
        sub = if (st.connected) st.connectionMode(cfg) else "未连接 · ${st.connectionHint(cfg)}",
        below = if (st.connected) ({
            Text(url, style = Jarvis.type.heading, color = Jarvis.colors.accent)
            result?.let { Text(it, style = Jarvis.type.label, color = Jarvis.colors.textSecondary, modifier = Modifier.padding(top = 4.dp)) }
        }) else null,
        busy = probing,
        problem = problem,
        onClick = null,
    ) {
        if (st.connected) {
            ActionPill("测试连接", {
                scope.launch {
                    probing = true
                    result = null
                    problem = null
                    try {
                        result = "往返 ${bridge.probe(url)} ms"
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        problem = "测试失败，请检查网络后重试"
                    } finally {
                        probing = false
                    }
                }
            }, enabled = !probing, quiet = true)
        } else if (canRetry) {
            ActionPill(if (cfg.autoDiscover) "重新查找" else "重试", bridge::retryConnection, quiet = true)
        }
    }
}

@Composable
fun JarvisSettingsSection(bridge: JarvisBridge, onOpenWakeWord: (() -> Unit)? = null) {
    val cfg by bridge.config.collectAsStateWithLifecycle()
    val st by bridge.state.collectAsStateWithLifecycle()
    val mc by bridge.configState.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var showBackup by rememberSaveable(cfg.autoDiscover) { mutableStateOf(false) }
    var editingUrl by remember { mutableStateOf(false) }
    var editingToken by remember { mutableStateOf(false) }
    val addressTitle = if (cfg.autoDiscover) "备用服务地址" else "手动服务地址"
    val tokenTitle = if (cfg.autoDiscover) "备用地址令牌" else "访问令牌"
    val voice by bridge.speechVoice.collectAsStateWithLifecycle()
    val previewAvailable by bridge.voicePreviewAvailable.collectAsStateWithLifecycle(initialValue = false)
    var armingRobusta by remember { mutableStateOf(false) }
    var robustaNote by remember { mutableStateOf<String?>(null) }
    var robustaProblem by remember { mutableStateOf<String?>(null) }

    Column {
        SectionLabel("连接 Mac")
        Rows(
            {
                ToggleRow(
                    title = "启用 Jarvis",
                    on = cfg.enabled,
                    onChange = { on -> bridge.updateConfig { it.copy(enabled = on) } },
                    sub = if (!cfg.enabled) "开启后可通过眼镜与 Mac 对话" else null,
                )
            },
            if (cfg.enabled) row { CurrentMac(bridge, cfg, st) } else null,
            if (cfg.enabled) row {
                ToggleRow(
                    title = "自动跟随 Mac",
                    on = cfg.autoDiscover,
                    onChange = { on -> bridge.updateConfig { it.copy(autoDiscover = on) } },
                    sub = if (cfg.autoDiscover) "通过 Tailscale 连接当前在线的 Mac，换机无需改 IP" else "仅使用手动配置的连接",
                )
            } else null,
            if (cfg.enabled && cfg.autoDiscover) row {
                RowFrame(
                    title = "备用连接",
                    value = when {
                        showBackup -> "收起"
                        cfg.serverUrl.isBlank() -> "选填"
                        !cfg.configured -> "待完善"
                        else -> "已设置"
                    },
                    sub = "找不到在线 Mac 时才尝试备用地址",
                    onClick = { showBackup = !showBackup },
                ) {
                    Icon(if (showBackup) JarvisIcons.ChevronDown else JarvisIcons.Chevron, null,
                        Modifier.padding(start = 8.dp).size(16.dp), tint = Jarvis.colors.textSecondary)
                }
            } else null,
            if (cfg.enabled && (!cfg.autoDiscover || showBackup)) row {
                ValueRow(
                    title = addressTitle,
                    value = cfg.serverUrl.ifBlank { "未设置" },
                    onClick = { editingUrl = true },
                )
            } else null,
            if (cfg.enabled && (!cfg.autoDiscover || (showBackup && cfg.serverUrl.isNotBlank()))) row {
                ValueRow(
                    title = tokenTitle,
                    value = when {
                        cfg.token.isNotBlank() -> "已设置"
                        cfg.isTailscaleTarget -> "可留空"
                        else -> "未设置"
                    },
                    sub = if (cfg.autoDiscover) "自动发现的 Mac 不会收到此令牌" else "经 Mac 核验的 Tailscale 设备可留空",
                    onClick = { editingToken = true },
                )
            } else null,
        )

        if (!cfg.enabled) return@Column
        SectionLabel("唤醒与对话")
        Rows(
            {
                ToggleRow(
                    title = "语音唤醒与自动发送",
                    on = cfg.handsFreeWake,
                    onChange = { on -> bridge.updateConfig { it.copy(handsFreeWake = on) } },
                    sub = "喊唤醒词或长按右镜腿。上扬音后说话，停顿后自动发送，下行音表示开始思考。单次最长 2 分钟",
                )
            },
            if (cfg.handsFreeWake && onOpenWakeWord != null) row {
                ValueRow(
                    title = "唤醒词",
                    value = st.customWakePhrase.ifBlank { "录入唤醒词" },
                    sub = "录制 3 遍后可在眼镜上离线唤醒，问答需要连接 Mac",
                    onClick = onOpenWakeWord,
                )
            } else null,
            if (cfg.handsFreeWake) row {
                ToggleRow(
                    title = "静音眼镜原生唤醒提示",
                    on = cfg.disableNativeHeyMeta,
                    onChange = { on -> bridge.updateConfig { it.copy(disableNativeHeyMeta = on) } },
                    sub = "保留 Jarvis 的收音提示音",
                )
            } else null,
            {
                ToggleRow(
                    title = "说话打断播报",
                    on = cfg.fullDuplexBargeIn,
                    onChange = { on -> bridge.updateConfig { it.copy(fullDuplexBargeIn = on) } },
                    sub = "播报时用眼镜麦克风检测插话，环境嘈杂时可关闭",
                )
            },
            {
                ToggleRow(
                    title = "连续追问",
                    on = cfg.continuousFollowUp,
                    onChange = { on -> bridge.updateConfig { it.copy(continuousFollowUp = on) } },
                    sub = "播完后可直接接着说，无需再次唤醒",
                )
            },
        )
        SectionLabel("播报与显示")
        Rows(
            {
                ToggleRow(
                    title = "镜片显示与翻页",
                    on = cfg.hudEnabled,
                    onChange = { on -> bridge.updateConfig { it.copy(hudEnabled = on) } },
                    sub = "显示收音状态和回答。长回答随播报自动翻页，也可在手机上手动翻页",
                )
            },
            if (bridge.neuAvailable || voice != SpeechVoice.XIAO_AI) row {
                PillsRow(
                    title = "播报音色",
                    options = SpeechVoice.entries.filter { bridge.neuAvailable || it == SpeechVoice.XIAO_AI }
                        .map { it to it.title },
                    selected = voice,
                    onPick = bridge::selectVoice,
                    locked = st.active,
                    sub = if (!bridge.neuAvailable && voice != SpeechVoice.XIAO_AI) "此安装包不支持所选音色" else voice.detail,
                )
            } else null,
            {
                ValueRow(
                    title = "眼镜试听",
                    value = when {
                        !previewAvailable -> "请先佩戴眼镜"
                        st.active -> "使用中"
                        else -> "试听"
                    },
                    sub = if (bridge.neuAvailable) null else voice.detail,
                    problem = st.playbackError,
                    onClick = if (previewAvailable && !st.active) bridge::previewVoice else null,
                )
            },
        )
        SectionLabel("眼镜相机")
        Rows(
            {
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
                    onClick = if (busy || robustaOn) null else ({
                        scope.launch {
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
                    }),
                )
            },
        )
    }

    if (editingUrl || editingToken) {
        ConnectionEditor(
            title = if (editingUrl) addressTitle else tokenTitle,
            cfg = cfg,
            st = st,
            token = editingToken,
            onSave = { value ->
                bridge.updateConfig { if (editingToken) it.copy(token = value) else it.copy(serverUrl = value) }
            },
            onDismiss = {
                editingUrl = false
                editingToken = false
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ConnectionEditor(
    title: String,
    cfg: JarvisConfig,
    st: JarvisState,
    token: Boolean,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val initial = if (token) cfg.token else cfg.serverUrl
    val canClear = if (token) cfg.isTailscaleTarget else cfg.autoDiscover
    var draft by remember { mutableStateOf(initial) }
    val value = draft.trim()
    val valid = when {
        value.isEmpty() -> canClear
        token -> value.length >= 8
        else -> isValidJarvisServerUrl(value)
    }
    val hint = when {
        token -> "从 Mac 复制 jarvis.token。经 Mac 核验的 Tailscale 设备可留空。"
        cfg.autoDiscover -> "找不到在线 Mac 时才尝试下方地址。清空并保存可移除备用地址。"
        else -> "填写 Mac 的地址和端口，访问令牌请单独设置。"
    }
    JarvisSheet(onDismiss) {
        SheetBody {
            SheetTitle(title, if (st.connected && !token) "当前连接  ${st.connectedUrl}\n$hint" else hint)
            SheetField(
                draft, { draft = it }, hint = if (token) "粘贴 jarvis.token" else "http://<主机地址>:18768",
                secret = token, keyboard = if (token) KeyboardType.Password else KeyboardType.Uri, focus = true,
            )
            if (!valid) {
                Text(
                    if (token) "请填写至少 8 个字符的令牌" else "请填写有效地址，不含令牌和查询参数",
                    style = Jarvis.type.label, color = Jarvis.colors.signal, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
            }
            FlowRow(
                Modifier.padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ActionPill("粘贴", { paste(context)?.let { draft = it.trim() } }, quiet = true)
                if (!token) {
                    if (st.macTailscaleUrl.isNotBlank()) ActionPill("Tailscale", { draft = st.macTailscaleUrl }, quiet = true)
                    if (st.macLanUrl.isNotBlank()) ActionPill("局域网", { draft = st.macLanUrl }, quiet = true)
                    ActionPill("USB", { draft = "http://127.0.0.1:18768" }, quiet = true)
                }
                if (canClear) ActionPill("清空", { draft = "" }, quiet = true, enabled = draft.isNotEmpty())
            }
        }
        SheetAnswers("保存", {
            onSave(value)
            onDismiss()
        }, "取消", onDismiss, enabled = valid && value != initial)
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
            modifier = Modifier.weight(1f).clickable(onClickLabel = "返回第一页", onClick = onFirst).padding(vertical = 12.dp),
        )
        IconButton(onClick = onPrev, enabled = pageIndex > 0) {
            Icon(JarvisIcons.ChevronLeft, "上一页", Modifier.size(20.dp), tint = if (pageIndex > 0) colors.accent else colors.textTertiary)
        }
        IconButton(onClick = onNext, enabled = pageIndex + 1 < pageCount) {
            Icon(JarvisIcons.Chevron, "下一页", Modifier.size(20.dp), tint = if (pageIndex + 1 < pageCount) colors.accent else colors.textTertiary)
        }
        ActionPill("关屏", onClose, quiet = true)
    }
}
