package com.macedonga.visor.jarvis

import android.Manifest
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.macedonga.visor.connection.GlassesService
import com.macedonga.visor.core.connection.GlassesConnection
import com.macedonga.visor.core.design.Visor
import com.macedonga.visor.core.session.LinkState
import com.macedonga.visor.settings.ActionPill
import com.macedonga.visor.ui.VisorIcons
import com.macedonga.visor.ui.copy
import com.macedonga.visor.ui.rememberHaptics
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.delay

val JARVIS_BOTTOM_BAR_HEIGHT: Dp = 68.dp

private val ONLINE_GREEN = Color(0xFF30D158)
private val USER_BUBBLE_BG = Color(0xFF26262A)
private val AI_BUBBLE_BORDER = Color(0xFF252528)

@HiltViewModel
class JarvisChatViewModel @Inject constructor(
    val jarvis: JarvisBridge,
    val connection: GlassesConnection,
) : ViewModel()

/**
 * Tab 2: Unified AI Conversation Stream with Mac Codex Master Thread ("Jarvis · 眼镜主控").
 * Shows both spoken glasses voice turns and manually typed phone prompts, attached first-person photos,
 * live streaming output, and a bottom manual composer + voice/camera triggers.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun JarvisChatScreen(
    onOpenSettings: () -> Unit,
    bottomBarClearance: Dp = JARVIS_BOTTOM_BAR_HEIGHT,
    model: JarvisChatViewModel = hiltViewModel(),
) {
    val bridge = model.jarvis
    val cfg by bridge.config.collectAsStateWithLifecycle()
    val st by bridge.state.collectAsStateWithLifecycle()
    val turns by bridge.history.collectAsStateWithLifecycle()
    val loading by bridge.historyLoading.collectAsStateWithLifecycle()
    val totalTurns by bridge.totalMasterTurns.collectAsStateWithLifecycle()
    val profile by bridge.userProfile.collectAsStateWithLifecycle()
    val glassesState by model.connection.state.collectAsStateWithLifecycle()
    val glassesReady = glassesState.link == LinkState.READY

    val colors = Visor.colors
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val haptics = rememberHaptics()
    val density = LocalDensity.current
    val imeVisible = WindowInsets.ime.getBottom(density) > 0

    var inputText by rememberSaveable { mutableStateOf("") }
    var snapOnSend by rememberSaveable { mutableStateOf(false) }
    var photosOnly by rememberSaveable { mutableStateOf(false) }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var previewPhotoName by remember { mutableStateOf<String?>(null) }
    var copiedTurnId by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(bridge) {
        bridge.ensureStarted()
        bridge.refreshHistory()
    }

    LaunchedEffect(copiedTurnId) {
        if (copiedTurnId != null) {
            delay(1_600)
            copiedTurnId = null
        }
    }

    val filteredTurns = remember(turns, photosOnly, searchQuery) {
        val needle = searchQuery.trim().lowercase()
        turns.filter { t ->
            (!photosOnly || t.images.isNotEmpty() || t.hasVisualContext) &&
                (needle.isEmpty() || needle in t.question.lowercase() || needle in t.answer.lowercase())
        }
    }
    val photoTurnCount = remember(turns) { turns.count { it.images.isNotEmpty() || it.hasVisualContext } }

    val listState = rememberLazyListState()
    val lastTurnAnswerLen = filteredTurns.lastOrNull()?.answer?.length ?: 0
    LaunchedEffect(filteredTurns.size, lastTurnAnswerLen) {
        if (filteredTurns.isNotEmpty()) {
            val lastIdx = filteredTurns.lastIndex
            val nearBottom = !listState.canScrollForward ||
                (listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: lastIdx) >= (lastIdx - 2)
            if (nearBottom || filteredTurns.last().streaming) {
                listState.animateScrollToItem(lastIdx)
            }
        }
    }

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

    fun triggerVoiceToggle() {
        haptics.tick(0.6f, touch = true)
        if (!st.active && cfg.preferPhoneMic &&
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            micPerm.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            GlassesService.hearInBackground(context)
            bridge.requestToggle()
        }
    }

    fun submitTypedPrompt(prompt: String = inputText) {
        val clean = prompt.trim()
        if (clean.isEmpty()) return
        haptics.toggle()
        bridge.sendTextPrompt(clean, snapPhoto = snapOnSend && glassesReady)
        if (prompt == inputText) inputText = ""
        snapOnSend = false
        focusManager.clearFocus()
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(colors.canvas)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
            .padding(bottom = if (imeVisible) 0.dp else bottomBarClearance),
    ) {
        // 1. Top Header
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = 20.dp, end = 12.dp, top = 12.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("AI 对话", style = Visor.type.title, color = colors.textPrimary)
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 2.dp)) {
                    val dotColor = when {
                        !st.connected -> colors.signal
                        st.active -> colors.signal
                        else -> ONLINE_GREEN
                    }
                    Box(Modifier.size(7.dp).clip(CircleShape).background(dotColor))
                    Spacer(Modifier.width(6.dp))
                    val subText = when {
                        !cfg.configured -> "尚未配置 Mac 主控连接"
                        !st.connected -> "未连接 Mac · 点击右侧检查设置"
                        else -> "${st.masterThreadName} · 共 ${maxOf(totalTurns, turns.size)} 轮"
                    }
                    Text(subText, style = Visor.type.label, color = colors.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            HeaderIconBtn(
                icon = VisorIcons.Search,
                label = "搜索对话",
                active = searchOpen || searchQuery.isNotBlank(),
                onClick = {
                    haptics.tick(0.4f, touch = true)
                    searchOpen = !searchOpen
                    if (!searchOpen) searchQuery = ""
                },
            )
            HeaderIconBtn(
                icon = VisorIcons.Refresh,
                label = "同步对话",
                active = false,
                onClick = {
                    haptics.tick(0.4f, touch = true)
                    bridge.refreshHistory()
                },
            )
            if (!st.connected || !cfg.configured) {
                HeaderIconBtn(
                    icon = VisorIcons.Settings,
                    label = "连接设置",
                    active = true,
                    onClick = onOpenSettings,
                )
            }
        }

        // Expandable search bar
        AnimatedVisibility(
            visible = searchOpen,
            enter = fadeIn(tween(160)) + expandVertically(),
            exit = fadeOut(tween(140)) + shrinkVertically(),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(colors.raised)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(VisorIcons.Search, null, Modifier.size(16.dp), tint = colors.textSecondary)
                Spacer(Modifier.width(8.dp))
                BasicTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    singleLine = true,
                    textStyle = Visor.type.body.copy(color = colors.textPrimary),
                    cursorBrush = SolidColor(colors.textPrimary),
                    modifier = Modifier.weight(1f),
                    decorationBox = { inner ->
                        if (searchQuery.isEmpty()) Text("搜索历史语音或文字对话…", style = Visor.type.body, color = colors.textSecondary)
                        inner()
                    },
                )
                if (searchQuery.isNotEmpty()) {
                    Icon(
                        VisorIcons.Close,
                        "清空",
                        Modifier.size(16.dp).clickable { searchQuery = "" },
                        tint = colors.textSecondary,
                    )
                }
            }
        }

        // 2. Filter & Manual Output Mode Strip
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FilterChipPill(
                text = "全部 (${turns.size})",
                selected = !photosOnly,
                onClick = {
                    haptics.tick(0.35f, touch = true)
                    photosOnly = false
                },
            )
            if (photoTurnCount > 0 || photosOnly) {
                FilterChipPill(
                    text = "含实拍图 ($photoTurnCount)",
                    selected = photosOnly,
                    onClick = {
                        haptics.tick(0.35f, touch = true)
                        photosOnly = !photosOnly
                    },
                )
            }
            FilterChipPill(
                text = if (profile.speakTextReplies) "🔊 文字回复播报：开" else "🔇 文字回复静默",
                selected = profile.speakTextReplies,
                onClick = {
                    haptics.tick(0.4f, touch = true)
                    bridge.updateUserProfile { it.copy(speakTextReplies = !it.speakTextReplies) }
                },
            )
            FilterChipPill(
                text = if (profile.pushTextRepliesToHud) "镜片 HUD：同步" else "镜片 HUD：仅语音",
                selected = profile.pushTextRepliesToHud,
                onClick = {
                    haptics.tick(0.4f, touch = true)
                    bridge.updateUserProfile { it.copy(pushTextRepliesToHud = !it.pushTextRepliesToHud) }
                },
            )
        }

        // 3. Conversation Stream
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                filteredTurns.isEmpty() && loading -> {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("正在同步 Mac 主控会话记录…", style = Visor.type.body, color = colors.textSecondary)
                    }
                }
                filteredTurns.isEmpty() -> {
                    EmptyChatGuide(
                        connected = st.connected,
                        hasFilter = photosOnly || searchQuery.isNotBlank(),
                        onClearFilter = {
                            photosOnly = false
                            searchQuery = ""
                        },
                        onQuickPrompt = ::submitTypedPrompt,
                        onOpenSettings = onOpenSettings,
                    )
                }
                else -> {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(18.dp),
                    ) {
                        items(filteredTurns, key = { it.turnId }) { turn ->
                            ChatTurnItem(
                                turn = turn,
                                bridge = bridge,
                                copied = copiedTurnId == turn.turnId,
                                onOpenPhoto = { previewPhotoName = it },
                                onCopy = { txt ->
                                    haptics.tick(0.5f, touch = true)
                                    copy(context, txt, "Jarvis")
                                    copiedTurnId = turn.turnId
                                },
                                onSpeak = { txt ->
                                    haptics.tick(0.5f, touch = true)
                                    bridge.speakMessageOnGlasses(txt)
                                },
                                onPushHud = { txt ->
                                    haptics.tick(0.5f, touch = true)
                                    bridge.pushMessageToHud(txt)
                                },
                            )
                        }
                    }
                }
            }
        }

        // 4. Live Voice / Visual Attachment Status Strip above Composer
        AnimatedVisibility(
            visible = st.phase == JarvisPhase.RECORDING ||
                st.phase == JarvisPhase.STARTING ||
                snapOnSend ||
                st.queuedVisualCount > 0 ||
                st.lastError.isNotBlank(),
            enter = fadeIn(tween(150)) + expandVertically(),
            exit = fadeOut(tween(120)) + shrinkVertically(),
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(colors.surface)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (st.phase == JarvisPhase.RECORDING || st.phase == JarvisPhase.STARTING) {
                    val mm = elapsedSec / 60
                    val ss = elapsedSec % 60
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(colors.signal))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            if (st.phase == JarvisPhase.STARTING) "正在开启麦克风…" else "正在听 %02d:%02d".format(mm, ss),
                            style = Visor.type.label,
                            color = colors.textPrimary,
                            modifier = Modifier.weight(1f),
                        )
                        ActionPill("取消", bridge::requestCancel, quiet = true)
                        Spacer(Modifier.width(6.dp))
                        ActionPill("完成发送", ::triggerVoiceToggle, quiet = false)
                    }
                    if (st.transcript.isNotBlank()) {
                        Text(st.transcript, style = Visor.type.label, color = colors.textSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (snapOnSend) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(VisorIcons.Camera, null, Modifier.size(15.dp), tint = colors.signal)
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "发送文字时将自动抓拍眼镜当前视角并附上高清图",
                            style = Visor.type.label,
                            color = colors.textPrimary,
                            modifier = Modifier.weight(1f),
                        )
                        Icon(
                            VisorIcons.Close,
                            "取消抓拍",
                            Modifier.size(16.dp).clickable { snapOnSend = false },
                            tint = colors.textSecondary,
                        )
                    }
                }
                if (st.queuedVisualCount > 0) {
                    Text(
                        "📎 已异步排入 ${st.queuedVisualCount} 帧眼镜画面，下一条语音或文字会自动附带",
                        style = Visor.type.label,
                        color = colors.textSecondary,
                    )
                }
                if (st.lastError.isNotBlank() && st.phase == JarvisPhase.IDLE) {
                    Text("提示：${st.lastError}", style = Visor.type.label, color = colors.signal, maxLines = 2)
                }
            }
        }

        // 5. Bottom Manual Input & Direct Trigger Composer
        Row(
            Modifier
                .fillMaxWidth()
                .background(colors.canvas)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Camera attach toggle button
            ComposerCircleBtn(
                icon = VisorIcons.Camera,
                contentDesc = "附带眼镜抓拍",
                active = snapOnSend,
                enabled = glassesReady,
                onClick = {
                    haptics.tick(0.5f, touch = true)
                    snapOnSend = !snapOnSend
                },
            )
            // Voice mic toggle button right in Tab 2
            ComposerCircleBtn(
                icon = VisorIcons.Mic,
                contentDesc = "语音对话",
                active = st.phase == JarvisPhase.RECORDING || st.phase == JarvisPhase.STARTING,
                activeColor = colors.signal,
                enabled = st.connected && (st.active || cfg.preferPhoneMic || glassesReady),
                onClick = ::triggerVoiceToggle,
            )

            // Multi-line text input field
            BasicTextField(
                value = inputText,
                onValueChange = { inputText = it },
                textStyle = Visor.type.body.copy(color = colors.textPrimary),
                cursorBrush = SolidColor(colors.textPrimary),
                maxLines = 5,
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.Sentences,
                    imeAction = ImeAction.Default,
                ),
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 46.dp)
                    .clip(RoundedCornerShape(23.dp))
                    .background(colors.raised),
                decorationBox = { inner ->
                    Box(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (inputText.isEmpty()) {
                            Text(
                                if (st.connected) "输入内容，直接触发 Jarvis…" else "等待连接 Mac jarvisd…",
                                style = Visor.type.body,
                                color = colors.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        inner()
                    }
                },
            )

            // Send OR Interrupt button
            val canSend = inputText.isNotBlank() && cfg.configured
            val canInterrupt = inputText.isBlank() && (st.phase == JarvisPhase.THINKING || st.phase == JarvisPhase.SPEAKING)
            val sendBg by animateColorAsState(
                when {
                    canSend -> colors.textPrimary
                    canInterrupt -> colors.signal
                    else -> colors.control
                },
                tween(160),
                label = "send_bg",
            )
            Box(
                Modifier
                    .size(46.dp)
                    .clip(CircleShape)
                    .background(sendBg)
                    .clickable(
                        enabled = canSend || canInterrupt,
                        role = Role.Button,
                    ) {
                        if (canSend) submitTypedPrompt()
                        else if (canInterrupt) {
                            haptics.tick(0.6f, touch = true)
                            bridge.requestCancel()
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = if (canInterrupt) VisorIcons.Close else VisorIcons.Send,
                    contentDescription = if (canInterrupt) "打断当前回复" else "发送给 Jarvis",
                    modifier = Modifier.size(20.dp),
                    tint = if (canSend) Color.Black else colors.textPrimary,
                )
            }
        }
    }

    // Full-screen HD photo preview dialog
    previewPhotoName?.let { fname ->
        FullPhotoDialog(
            filename = fname,
            bridge = bridge,
            onDismiss = { previewPhotoName = null },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChatTurnItem(
    turn: JarvisChatTurn,
    bridge: JarvisBridge,
    copied: Boolean,
    onOpenPhoto: (String) -> Unit,
    onCopy: (String) -> Unit,
    onSpeak: (String) -> Unit,
    onPushHud: (String) -> Unit,
) {
    val colors = Visor.colors
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // User bubble (right-aligned)
        if (turn.question.isNotBlank() || turn.images.isNotEmpty()) {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
                if (turn.images.isNotEmpty()) {
                    Row(
                        modifier = Modifier.padding(bottom = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        turn.images.take(3).forEach { img ->
                            ChatPhotoThumb(
                                filename = img.filename,
                                bridge = bridge,
                                onClick = { if (img.exists) onOpenPhoto(img.filename) },
                            )
                        }
                    }
                } else if (turn.hasVisualContext) {
                    Text(
                        "📷 已附眼镜第一视角画面",
                        style = Visor.type.label,
                        color = colors.textSecondary,
                        modifier = Modifier.padding(bottom = 4.dp, end = 4.dp),
                    )
                }
                if (turn.question.isNotBlank()) {
                    Box(
                        Modifier
                            .widthIn(max = 310.dp)
                            .clip(RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomStart = 20.dp, bottomEnd = 6.dp))
                            .background(USER_BUBBLE_BG)
                            .clickable { onCopy(turn.question) }
                            .padding(horizontal = 15.dp, vertical = 11.dp),
                    ) {
                        Text(turn.question, style = Visor.type.body, color = colors.textPrimary)
                    }
                }
            }
        }

        // Jarvis assistant bubble (left-aligned)
        if (turn.answer.isNotBlank() || turn.streaming || turn.tools.isNotEmpty()) {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.Start) {
                FlowRow(
                    modifier = Modifier.padding(start = 4.dp, bottom = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text("JARVIS", style = Visor.type.label, color = colors.textSecondary, modifier = Modifier.padding(top = 2.dp))
                    turn.tools.take(4).forEach { toolName ->
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(50))
                                .background(colors.raised)
                                .padding(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text(toolName, style = Visor.type.label, color = colors.textSecondary)
                        }
                    }
                    if (turn.streaming) {
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(50))
                                .background(colors.signal.copy(alpha = 0.16f))
                                .padding(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text(
                                "◐ ${turn.activity.ifBlank { "正在生成回复…" }}",
                                style = Visor.type.label,
                                color = colors.signal,
                            )
                        }
                    }
                }

                Box(
                    Modifier
                        .fillMaxWidth(0.95f)
                        .clip(RoundedCornerShape(topStart = 6.dp, topEnd = 20.dp, bottomStart = 20.dp, bottomEnd = 20.dp))
                        .background(colors.surface)
                        .border(1.dp, AI_BUBBLE_BORDER, RoundedCornerShape(topStart = 6.dp, topEnd = 20.dp, bottomStart = 20.dp, bottomEnd = 20.dp))
                        .padding(horizontal = 16.dp, vertical = 13.dp),
                ) {
                    if (turn.answer.isNotBlank()) {
                        SelectionContainer {
                            Text(
                                text = if (turn.streaming) "${turn.answer} ▍" else turn.answer,
                                style = Visor.type.body,
                                color = colors.textPrimary,
                            )
                        }
                    } else {
                        Text(
                            turn.activity.ifBlank { "Jarvis 正在思考…" },
                            style = Visor.type.body,
                            color = colors.textSecondary,
                        )
                    }
                }

                if (!turn.streaming && turn.answer.isNotBlank()) {
                    Row(
                        Modifier.padding(start = 4.dp, top = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BubbleActionChip(VisorIcons.Speaker, "眼镜播报") { onSpeak(turn.answer) }
                        BubbleActionChip(VisorIcons.Glasses, "投送镜片") { onPushHud(turn.answer) }
                        BubbleActionChip(VisorIcons.Copy, if (copied) "已复制" else "复制") { onCopy(turn.answer) }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChatPhotoThumb(
    filename: String,
    bridge: JarvisBridge,
    onClick: () -> Unit,
) {
    val bitmap by produceState<ImageBitmap?>(null, filename) {
        value = bridge.loadChatPhoto(filename)
    }
    Box(
        Modifier
            .size(width = 112.dp, height = 144.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(Visor.colors.raised)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        val bmp = bitmap
        if (bmp != null) {
            Image(
                bitmap = bmp,
                contentDescription = "眼镜实拍图",
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        } else {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(VisorIcons.Camera, null, Modifier.size(20.dp), tint = Visor.colors.textSecondary)
                Spacer(Modifier.height(4.dp))
                Text("眼镜实拍", style = Visor.type.label, color = Visor.colors.textSecondary)
            }
        }
    }
}

@Composable
private fun FullPhotoDialog(
    filename: String,
    bridge: JarvisBridge,
    onDismiss: () -> Unit,
) {
    val bitmap by produceState<ImageBitmap?>(null, filename) {
        value = bridge.loadChatPhoto(filename)
    }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.94f))
                .clickable(onClick = onDismiss)
                .padding(16.dp),
            contentAlignment = Alignment.Center,
        ) {
            val bmp = bitmap
            if (bmp != null) {
                Image(
                    bitmap = bmp,
                    contentDescription = filename,
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)),
                    contentScale = ContentScale.Fit,
                )
            } else {
                Text("正在加载高清原图…", style = Visor.type.body, color = Visor.colors.textSecondary)
            }
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .statusBarsPadding()
                    .padding(8.dp)
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(Visor.colors.raised)
                    .clickable(onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) {
                Icon(VisorIcons.Close, "关闭", Modifier.size(20.dp), tint = Visor.colors.textPrimary)
            }
        }
    }
}

@Composable
private fun EmptyChatGuide(
    connected: Boolean,
    hasFilter: Boolean,
    onClearFilter: () -> Unit,
    onQuickPrompt: (String) -> Unit,
    onOpenSettings: () -> Unit,
) {
    val colors = Visor.colors
    Column(
        Modifier.fillMaxSize().padding(horizontal = 28.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(VisorIcons.Chat, null, Modifier.size(36.dp), tint = colors.textSecondary)
        Spacer(Modifier.height(14.dp))
        if (hasFilter) {
            Text("没有匹配的对话记录", style = Visor.type.heading, color = colors.textPrimary)
            Spacer(Modifier.height(8.dp))
            ActionPill("清除筛选条件", onClearFilter, quiet = true)
        } else if (!connected) {
            Text("尚未连接到 Mac 上的 Jarvis", style = Visor.type.heading, color = colors.textPrimary)
            Spacer(Modifier.height(6.dp))
            Text(
                "连接后可查看完整语音与文字历史对话，并支持在下方直接输入指令触发。",
                style = Visor.type.label,
                color = colors.textSecondary,
            )
            Spacer(Modifier.height(14.dp))
            ActionPill("打开连接设置", onOpenSettings, quiet = false)
        } else {
            Text("随时语音或打字与 Jarvis 对话", style = Visor.type.heading, color = colors.textPrimary)
            Spacer(Modifier.height(6.dp))
            Text(
                "眼镜上喊「Hey Jarvis」的语音对话会实时同步到这里；你也可以直接点按下方示例或输入文字触发：",
                style = Visor.type.label,
                color = colors.textSecondary,
            )
            Spacer(Modifier.height(16.dp))
            val starters = listOf(
                "看看眼镜当前的电量和连接状态",
                "拍张照看看我面前有什么",
                "列出我电脑上正在运行的 Codex 会话",
            )
            Column(verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                starters.forEach { sample ->
                    ActionPill(sample, { onQuickPrompt(sample) }, quiet = true)
                }
            }
        }
    }
}

@Composable
private fun HeaderIconBtn(
    icon: ImageVector,
    label: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    val colors = Visor.colors
    Box(
        Modifier
            .size(40.dp)
            .clip(CircleShape)
            .background(if (active) colors.raised else Color.Transparent)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, label, Modifier.size(20.dp), tint = if (active) colors.textPrimary else colors.textSecondary)
    }
}

@Composable
private fun FilterChipPill(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = Visor.colors
    val bg by animateColorAsState(if (selected) colors.textPrimary else colors.surface, tween(160), label = "chip_bg")
    val fg = if (selected) Color.Black else colors.textSecondary
    Box(
        Modifier
            .clip(RoundedCornerShape(50))
            .background(bg)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 13.dp, vertical = 7.dp),
    ) {
        Text(text, style = Visor.type.label, color = fg, maxLines = 1)
    }
}

@Composable
private fun ComposerCircleBtn(
    icon: ImageVector,
    contentDesc: String,
    active: Boolean,
    enabled: Boolean = true,
    activeColor: Color = Color.White,
    onClick: () -> Unit,
) {
    val colors = Visor.colors
    val bg by animateColorAsState(
        when {
            active -> activeColor
            else -> colors.surface
        },
        tween(160),
        label = "composer_btn",
    )
    val tint = when {
        active && activeColor == Color.White -> Color.Black
        active -> Color.White
        enabled -> colors.textPrimary
        else -> colors.textTertiary
    }
    Box(
        Modifier
            .size(46.dp)
            .clip(CircleShape)
            .background(bg)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDesc, Modifier.size(20.dp), tint = tint)
    }
}

@Composable
private fun BubbleActionChip(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
) {
    val colors = Visor.colors
    Row(
        Modifier
            .clip(RoundedCornerShape(50))
            .background(colors.surface)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(icon, null, Modifier.size(13.dp), tint = colors.textSecondary)
        Text(label, style = Visor.type.label, color = colors.textSecondary)
    }
}
