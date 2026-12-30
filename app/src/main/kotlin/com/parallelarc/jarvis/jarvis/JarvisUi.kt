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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.parallelarc.jarvis.R
import com.parallelarc.jarvis.core.design.Jarvis
import com.parallelarc.jarvis.settings.ActionPill
import com.parallelarc.jarvis.settings.JarvisSheet
import com.parallelarc.jarvis.settings.RowFrame
import com.parallelarc.jarvis.settings.Rows
import com.parallelarc.jarvis.settings.SheetAnswers
import com.parallelarc.jarvis.settings.SheetBody
import com.parallelarc.jarvis.settings.SheetField
import com.parallelarc.jarvis.settings.SheetTitle
import com.parallelarc.jarvis.settings.PillsRow
import com.parallelarc.jarvis.settings.ValueRow
import com.parallelarc.jarvis.ui.JarvisIcons
import com.parallelarc.jarvis.ui.paste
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

    LaunchedEffect(bridge) { bridge.ensureStarted() }

    val colors = Jarvis.colors
    val status = when {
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
        !st.connected -> st.connectionHint(cfg)
        !glassesReady -> "Mac 已连接 · 请连接眼镜"
        st.phase == JarvisPhase.SPEAKING -> "轻点眼镜全屏页可停止播报"
        st.phase == JarvisPhase.THINKING -> "在眼镜全屏页按返回可退出等待"
        st.active -> "在眼镜全屏页按返回可取消收音"
        st.playbackError != null -> "播报中断，可前往「对话」查看回答"
        st.lastError == "选项未送达，请重新提问" || st.lastError == "眼镜收音中断" -> st.lastError
        st.lastError.startsWith("CODEX_ERROR:") -> "请在 Mac 上查看 Jarvis 状态"
        st.lastError.isNotBlank() -> "请重试或点此检查 Mac 连接"
        st.autoConnected && cfg.routing == BridgeRouting.AUTOMATIC -> "IPv6 暂不可用，已切换到 Tailscale"
        st.customWakePhrase.isNotBlank() -> "说「${st.customWakePhrase}」或长按右镜腿"
        else -> "长按右镜腿说话，或在「我的」录入唤醒词"
    }
    val shape = RoundedCornerShape(20.dp)
    Column(modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier.fillMaxWidth().clip(shape).background(colors.surface).border(1.dp, colors.hairline, shape)
                .clickable(role = Role.Button, onClickLabel = "打开 Mac 连接", onClick = onSettings)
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
    }
}

internal fun JarvisConfig.routingLabel(mode: BridgeRouting = routing): String = when (mode) {
    BridgeRouting.AUTOMATIC -> "自动"
    BridgeRouting.IPV6_ONLY -> "仅 IPv6"
    BridgeRouting.DISCOVERY -> if (pairedTailnet.isNotBlank()) "仅 Tailscale" else "发现优先"
}

internal fun JarvisState.connectionHint(cfg: JarvisConfig): String = when {
    cfg.ipv6Only -> "仅 IPv6 · " + discoveryHint.ifBlank { "正在直连" }
    lastError == "Token 校验失败" -> "请在高级网络设置中检查访问令牌"
    else -> discoveryHint.ifBlank { if (cfg.preferIpv6) "正在通过 IPv6 连接 Mac" else "正在通过 Tailscale 查找 Mac" }
}

internal fun JarvisState.connectionMode(cfg: JarvisConfig? = null): String = when {
    !connected -> "未连接"
    ipv6Connected -> "IPv6 加密直连"
    autoConnected && cfg?.routing == BridgeRouting.AUTOMATIC -> "已回退到 Tailscale · IPv6 暂不可用"
    autoConnected -> "Tailscale 自动连接"
    else -> "手动连接"
}

@Composable
private fun CurrentMac(bridge: JarvisBridge, cfg: JarvisConfig, st: JarvisState) {
    val scope = rememberCoroutineScope()
    val url = st.connectedUrl
    val macName = st.connectedMacName
    var probing by remember(url, macName) { mutableStateOf(false) }
    var result by remember(url, macName) { mutableStateOf<String?>(null) }
    var problem by remember(url, macName) { mutableStateOf<String?>(null) }
    val canRetry = cfg.autoDiscover || cfg.configured
    RowFrame(
        title = "当前 Mac",
        sub = if (st.connected) st.connectionMode(cfg) else "未连接 · ${st.connectionHint(cfg)}",
        below = if (st.connected) ({
            Text(macName.ifBlank { url }, style = Jarvis.type.heading, color = Jarvis.colors.accent)
            if (macName.isNotBlank()) {
                Text(url, style = Jarvis.type.label, color = Jarvis.colors.textSecondary, modifier = Modifier.padding(top = 4.dp))
            }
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
                    } catch (_: java.io.IOException) {
                        problem = "网络测试未通过，正在检查当前连接。断开后会自动重连"
                    } catch (_: Exception) {
                        problem = "测试失败，请检查网络后重试"
                    } finally {
                        probing = false
                    }
                }
            }, enabled = !probing, quiet = true)
        } else if (canRetry) {
            ActionPill(if (cfg.ipv6Only) "重试 IPv6" else if (cfg.autoDiscover) "重新查找" else "重试", bridge::retryConnection, quiet = true)
        }
    }
}

@Composable
fun JarvisSettingsSection(bridge: JarvisBridge, onNetwork: () -> Unit) {
    val cfg by bridge.config.collectAsStateWithLifecycle()
    val st by bridge.state.collectAsStateWithLifecycle()
    Rows(
        { CurrentMac(bridge, cfg, st) },
        { ValueRow(stringResource(R.string.advanced_network_title), value = cfg.routingLabel(), onClick = onNetwork) },
    )
}

private enum class NetworkField(val title: String) {
    ADDRESS("直连地址"), TOKEN("访问令牌"),
}

@Composable
internal fun AdvancedNetworkSection(bridge: JarvisBridge) {
    val cfg by bridge.config.collectAsStateWithLifecycle()
    val st by bridge.state.collectAsStateWithLifecycle()
    var editing by rememberSaveable { mutableStateOf<NetworkField?>(null) }
    Rows(
        {
            val modes = listOf(BridgeRouting.AUTOMATIC, BridgeRouting.IPV6_ONLY, BridgeRouting.DISCOVERY)
            PillsRow(
                title = "连接方式",
                options = modes.map { it to cfg.routingLabel(it) },
                selected = cfg.routing,
                locked = st.active || (!cfg.ipv6Ready && !cfg.ipv6Only),
                sub = when {
                    st.active -> "对话结束后可切换连接方式"
                    cfg.ipv6Only && !cfg.ipv6Ready -> "请补全直连地址和访问令牌。当前不会使用 Tailscale"
                    !cfg.ipv6Ready -> "配置 HTTPS 直连地址和访问令牌后，可选择 IPv6"
                    cfg.ipv6Only -> "只使用 IPv6 加密直连。连接失败时持续重试，不使用 Tailscale"
                    cfg.preferIpv6 -> "优先使用 IPv6，失败时切到 Tailscale，恢复后空闲时切回"
                    cfg.pairedTailnet.isNotBlank() -> "仅通过 Tailscale 连接已配对的主机"
                    else -> "先通过 Tailscale 查找主机，找不到时尝试手动地址"
                },
                onPick = { mode -> bridge.updateConfig { it.copy(routing = mode) } },
            )
        },
        {
            ValueRow(
                title = NetworkField.ADDRESS.title,
                value = cfg.serverUrl.ifBlank { "未设置" },
                onClick = { editing = NetworkField.ADDRESS },
            )
        },
        {
            ValueRow(
                title = NetworkField.TOKEN.title,
                value = when {
                    cfg.token.isNotBlank() -> "已设置"
                    cfg.isTailscaleTarget -> "可留空"
                    else -> "未设置"
                },
                locked = cfg.serverUrl.isBlank(),
                onClick = { editing = NetworkField.TOKEN },
            )
        },
    )
    editing?.let { field ->
        ConnectionEditor(
            title = field.title,
            cfg = cfg,
            st = st,
            token = field == NetworkField.TOKEN,
            onSave = { value ->
                bridge.updateConfig {
                    if (field == NetworkField.TOKEN) it.copy(token = value) else it.withAddress(value)
                }
            },
            onDismiss = { editing = null },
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
    var draft by remember { mutableStateOf(initial) }
    val value = draft.trim()
    val valid = when {
        value.isEmpty() -> true
        token -> value.length >= 8 && value.all { it in '!'..'~' }
        else -> isManualMacAddress(value)
    }
    val waitForIdle = st.active && (cfg.preferIpv6 || !st.autoConnected)
    val hint = when {
        waitForIdle -> "修改当前连接会触发重连，请在对话空闲时保存。"
        token && cfg.ipv6Only -> "清空令牌会暂停 IPv6 直连，不会切换到 Tailscale。"
        token && cfg.pairedTailnet.isNotBlank() -> "手机令牌由已配对的主机提供。请勿填入主机管理令牌。"
        token -> "从目标 Mac 复制 jarvis.token。清空令牌会关闭优先 IPv6 直连。"
        else -> "填写 Mac 的 HTTPS 域名或带方括号的 IPv6 地址。更改或清空地址会同时清除访问令牌。"
    }
    JarvisSheet(onDismiss) {
        SheetBody {
            SheetTitle(title, hint)
            SheetField(
                draft, { draft = it }, hint = if (token) "粘贴 jarvis.token" else "https://mac.example.org:18770",
                secret = token, keyboard = if (token) KeyboardType.Password else KeyboardType.Uri, focus = true,
            )
            if (!valid) {
                Text(
                    when {
                        token -> "请填写至少 8 个可见 ASCII 字符的令牌"
                        isTailscaleServerUrl(value) -> "此地址由 Tailscale 自动发现，无需填写"
                        else -> "请检查地址和端口，公网 IPv6 需使用 HTTPS"
                    },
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
                    if (st.macIpv6Url.isNotBlank()) ActionPill("IPv6", { draft = st.macIpv6Url }, quiet = true)
                    if (st.macLanUrl.isNotBlank()) ActionPill("局域网", { draft = st.macLanUrl }, quiet = true)
                    ActionPill("USB", { draft = "http://127.0.0.1:18768" }, quiet = true)
                }
                ActionPill("清空", { draft = "" }, quiet = true, enabled = draft.isNotEmpty())
            }
        }
        SheetAnswers("保存", {
            onSave(value)
            onDismiss()
        }, "取消", onDismiss, enabled = !waitForIdle && valid && value != initial)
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
