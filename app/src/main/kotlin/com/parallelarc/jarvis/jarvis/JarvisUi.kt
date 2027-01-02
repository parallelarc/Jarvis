package com.parallelarc.jarvis.jarvis

import androidx.annotation.StringRes
import com.parallelarc.jarvis.appString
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
    val link by bridge.linkNotice.collectAsStateWithLifecycle()

    LaunchedEffect(bridge) { bridge.ensureStarted() }

    val colors = Jarvis.colors
    val status = when {
        st.phase == JarvisPhase.STARTING -> stringResource(R.string.status_starting)
        st.phase == JarvisPhase.RECORDING -> stringResource(R.string.status_listening)
        st.phase == JarvisPhase.THINKING -> stringResource(R.string.status_thinking)
        st.phase == JarvisPhase.SPEAKING -> stringResource(R.string.status_speaking)
        link == LinkNotice.STALLED -> stringResource(R.string.link_still_offline)
        link == LinkNotice.RETRYING -> stringResource(R.string.link_reconnecting)
        !st.connected -> stringResource(R.string.status_offline)
        !glassesReady -> stringResource(R.string.status_glasses)
        st.lastError.isNotBlank() -> stringResource(R.string.status_error)
        else -> stringResource(R.string.status_ready)
    }
    val detail = when {
        link == LinkNotice.STALLED && !st.active -> stringResource(R.string.link_check_chats)
        link == LinkNotice.RETRYING && !st.active -> null
        !st.connected -> st.connectionHint(cfg)
        !glassesReady -> stringResource(R.string.status_connect_glasses)
        st.phase == JarvisPhase.SPEAKING -> stringResource(R.string.status_stop_speaking)
        st.phase == JarvisPhase.THINKING -> stringResource(R.string.status_stop_thinking)
        st.active -> stringResource(R.string.status_cancel_recording)
        st.playbackError != null -> stringResource(R.string.status_playback_failed)
        st.lastError == OPTION_NOT_DELIVERED -> stringResource(R.string.link_option_failed)
        st.lastError == GLASSES_CAPTURE_INTERRUPTED -> stringResource(R.string.link_capture_lost)
        st.lastError.startsWith("CODEX_ERROR:") -> stringResource(R.string.status_check_host)
        st.lastError.isNotBlank() -> stringResource(R.string.status_check_link)
        st.autoConnected && cfg.routing == BridgeRouting.AUTOMATIC -> stringResource(R.string.status_switched)
        st.customWakePhrase.isNotBlank() -> stringResource(R.string.status_wake, st.customWakePhrase)
        else -> stringResource(R.string.status_add_wake)
    }
    val shape = RoundedCornerShape(20.dp)
    Column(modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier.fillMaxWidth().clip(shape).background(colors.surface).border(1.dp, colors.hairline, shape)
                .clickable(role = Role.Button, onClickLabel = stringResource(R.string.status_open), onClick = onSettings)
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
                if (detail != null) Text(detail, style = Jarvis.type.label, color = colors.textSecondary)
            }
            Icon(JarvisIcons.Chevron, null, Modifier.size(18.dp), tint = colors.textSecondary)
        }
    }
}

internal fun JarvisConfig.routingLabel(mode: BridgeRouting = routing): String = when (mode) {
    BridgeRouting.AUTOMATIC -> appString(R.string.link_auto)
    BridgeRouting.IPV6_ONLY -> appString(R.string.link_ipv6)
    BridgeRouting.DISCOVERY -> if (pairedTailnet.isNotBlank()) appString(R.string.link_tail) else appString(R.string.link_discovery)
}

internal fun JarvisState.connectionHint(cfg: JarvisConfig): String = when {
    cfg.ipv6Only -> appString(R.string.link_ipv6_status, discoveryHint?.text() ?: appString(R.string.link_connecting_direct))
    lastError == ACCESS_DENIED -> appString(R.string.link_token)
    else -> discoveryHint?.text().orEmpty().ifBlank { if (cfg.preferIpv6) appString(R.string.link_ipv6_connecting) else appString(R.string.link_search_tail) }
}

internal fun JarvisState.connectionMode(cfg: JarvisConfig? = null): String = when {
    !connected -> appString(R.string.link_offline)
    ipv6Connected -> appString(R.string.link_encrypted)
    autoConnected && cfg?.routing == BridgeRouting.AUTOMATIC -> appString(R.string.link_fallback)
    autoConnected -> appString(R.string.link_tail_auto)
    else -> appString(R.string.link_manual)
}

@Composable
private fun CurrentMac(bridge: JarvisBridge, cfg: JarvisConfig, st: JarvisState) {
    val scope = rememberCoroutineScope()
    val url = st.connectedUrl
    val macName = st.connectedMacName
    var probing by remember(url, macName) { mutableStateOf(false) }
    var result by remember(url, macName) { mutableStateOf<Long?>(null) }
    var problem by remember(url, macName) { mutableStateOf<Int?>(null) }
    val canRetry = cfg.autoDiscover || cfg.configured
    RowFrame(
        title = stringResource(R.string.link_current),
        sub = if (st.connected) st.connectionMode(cfg) else stringResource(R.string.link_search_status, st.connectionHint(cfg)),
        below = if (st.connected) ({
            Text(macName.ifBlank { url }, style = Jarvis.type.heading, color = Jarvis.colors.accent)
            if (macName.isNotBlank()) {
                Text(url, style = Jarvis.type.label, color = Jarvis.colors.textSecondary, modifier = Modifier.padding(top = 4.dp))
            }
            result?.let { Text(stringResource(R.string.link_latency, it), style = Jarvis.type.label, color = Jarvis.colors.textSecondary, modifier = Modifier.padding(top = 4.dp)) }
        }) else null,
        busy = probing,
        problem = problem?.let { stringResource(it) },
        onClick = null,
    ) {
        if (st.connected) {
            ActionPill(stringResource(R.string.link_test), {
                scope.launch {
                    probing = true
                    result = null
                    problem = null
                    try {
                        result = bridge.probe(url)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: java.io.IOException) {
                        problem = R.string.link_probe_failed
                    } catch (_: Exception) {
                        problem = R.string.link_probe_retry
                    } finally {
                        probing = false
                    }
                }
            }, enabled = !probing, quiet = true)
        } else if (canRetry) {
            ActionPill(if (cfg.ipv6Only) stringResource(R.string.link_try_direct) else if (cfg.autoDiscover) stringResource(R.string.link_find_again) else stringResource(R.string.try_again), bridge::retryConnection, quiet = true)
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

private enum class NetworkField(@StringRes val title: Int) {
    ADDRESS(R.string.link_address), TOKEN(R.string.link_access_token),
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
                title = stringResource(R.string.link_mode),
                options = modes.map { it to cfg.routingLabel(it) },
                selected = cfg.routing,
                locked = st.active || (!cfg.ipv6Ready && !cfg.ipv6Only),
                sub = when {
                    st.active -> stringResource(R.string.link_wait_turn)
                    cfg.ipv6Only && !cfg.ipv6Ready -> stringResource(R.string.link_need_direct)
                    !cfg.ipv6Ready -> stringResource(R.string.link_need_token)
                    cfg.ipv6Only -> stringResource(R.string.link_only_detail)
                    cfg.preferIpv6 -> stringResource(R.string.link_auto_detail)
                    cfg.pairedTailnet.isNotBlank() -> stringResource(R.string.link_tail_detail)
                    else -> stringResource(R.string.link_discovery_detail)
                },
                onPick = { mode -> bridge.updateConfig { it.copy(routing = mode) } },
            )
        },
        {
            ValueRow(
                title = stringResource(NetworkField.ADDRESS.title),
                value = cfg.serverUrl.ifBlank { stringResource(R.string.link_unset) },
                onClick = { editing = NetworkField.ADDRESS },
            )
        },
        {
            ValueRow(
                title = stringResource(NetworkField.TOKEN.title),
                value = when {
                    cfg.token.isNotBlank() -> stringResource(R.string.link_set)
                    cfg.isTailscaleTarget -> stringResource(R.string.link_optional)
                    else -> stringResource(R.string.link_unset)
                },
                locked = cfg.serverUrl.isBlank(),
                onClick = { editing = NetworkField.TOKEN },
            )
        },
    )
    editing?.let { field ->
        ConnectionEditor(
            title = stringResource(field.title),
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
        waitForIdle -> stringResource(R.string.link_busy)
        token && cfg.ipv6Only -> stringResource(R.string.link_clear_strict)
        token && cfg.pairedTailnet.isNotBlank() -> stringResource(R.string.link_paired)
        token -> stringResource(R.string.link_clear_token)
        else -> stringResource(R.string.link_enter_address)
    }
    JarvisSheet(onDismiss) {
        SheetBody {
            SheetTitle(title, hint)
            SheetField(
                draft, { draft = it }, hint = if (token) stringResource(R.string.link_paste_token) else "https://mac.example.org:18770",
                secret = token, keyboard = if (token) KeyboardType.Password else KeyboardType.Uri, focus = true,
            )
            if (!valid) {
                Text(
                    when {
                        token -> stringResource(R.string.link_invalid_token)
                        isTailscaleServerUrl(value) -> stringResource(R.string.link_detected)
                        else -> stringResource(R.string.link_invalid)
                    },
                    style = Jarvis.type.label, color = Jarvis.colors.signal, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
            }
            FlowRow(
                Modifier.padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ActionPill(stringResource(R.string.ai_paste), { paste(context)?.let { draft = it.trim() } }, quiet = true)
                if (!token) {
                    if (st.macIpv6Url.isNotBlank()) ActionPill("IPv6", { draft = st.macIpv6Url }, quiet = true)
                    if (st.macLanUrl.isNotBlank()) ActionPill(stringResource(R.string.link_lan), { draft = st.macLanUrl }, quiet = true)
                    ActionPill("USB", { draft = "http://127.0.0.1:18768" }, quiet = true)
                }
                ActionPill(stringResource(R.string.settings_clear), { draft = "" }, quiet = true, enabled = draft.isNotEmpty())
            }
        }
        SheetAnswers(stringResource(R.string.settings_save), {
            onSave(value)
            onDismiss()
        }, stringResource(R.string.cancel), onDismiss, enabled = !waitForIdle && valid && value != initial)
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
            text = stringResource(R.string.display_page, pageIndex + 1, pageCount),
            style = Jarvis.type.label,
            color = colors.textPrimary,
            modifier = Modifier.weight(1f).clickable(onClickLabel = stringResource(R.string.display_beginning), onClick = onFirst).padding(vertical = 12.dp),
        )
        IconButton(onClick = onPrev, enabled = pageIndex > 0) {
            Icon(JarvisIcons.ChevronLeft, stringResource(R.string.display_previous), Modifier.size(20.dp), tint = if (pageIndex > 0) colors.accent else colors.textTertiary)
        }
        IconButton(onClick = onNext, enabled = pageIndex + 1 < pageCount) {
            Icon(JarvisIcons.Chevron, stringResource(R.string.display_next), Modifier.size(20.dp), tint = if (pageIndex + 1 < pageCount) colors.accent else colors.textTertiary)
        }
        ActionPill(stringResource(R.string.display_close), onClose, quiet = true)
    }
}
