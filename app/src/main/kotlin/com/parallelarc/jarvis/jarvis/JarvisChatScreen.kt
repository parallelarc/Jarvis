package com.parallelarc.jarvis.jarvis

import android.Manifest
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.parallelarc.jarvis.connection.GlassesService
import com.parallelarc.jarvis.core.connection.GlassesConnection
import com.parallelarc.jarvis.core.design.Jarvis
import com.parallelarc.jarvis.core.session.LinkState
import com.parallelarc.jarvis.settings.ActionPill
import com.parallelarc.jarvis.settings.JarvisSheet
import com.parallelarc.jarvis.settings.Rows
import com.parallelarc.jarvis.settings.SheetTitle
import com.parallelarc.jarvis.settings.ToggleRow
import com.parallelarc.jarvis.settings.ValueRow
import com.parallelarc.jarvis.ui.JarvisIcons
import com.parallelarc.jarvis.ui.copy
import com.parallelarc.jarvis.ui.rememberHaptics
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.Instant
import java.time.ZoneId
import javax.inject.Inject
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

val JARVIS_BOTTOM_BAR_HEIGHT: Dp = 68.dp

private val USER_BUBBLE_FILL = Color(0xFF162231)
private val USER_BUBBLE_BORDER = Color(0x2464D2FF)

@HiltViewModel
class JarvisChatViewModel @Inject constructor(
    val jarvis: JarvisBridge,
    val connection: GlassesConnection,
) : ViewModel()

/**
 * Tab 2: Flagship AI Conversation Workspace with Mac Codex Master Thread ("Jarvis · 眼镜主控").
 *
 * Designed after top-tier mobile AI apps (ChatGPT, Claude, Doubao):
 * - Minimalist, distraction-free top bar with clean settings sheet (zero noisy pill bars or cheap emojis);
 * - Unboxed assistant Markdown prose with syntax-styled copyable code blocks & collapsible humanized tool steps;
 * - Smart scroll lock that never fights user upward reading during streaming + floating scroll-to-bottom anchor;
 * - Unified multi-modal floating composer supporting phone gallery/screenshot uploads, 1-tap glasses POV capture,
 *   1-tap live voice conversation (with real mic waveform & live transcript), and press-and-hold Push-to-Talk.
 */
@Composable
fun JarvisChatScreen(
    bottomBarClearance: Dp = JARVIS_BOTTOM_BAR_HEIGHT,
    model: JarvisChatViewModel = hiltViewModel(),
) {
    val bridge = model.jarvis
    val cfg by bridge.config.collectAsStateWithLifecycle()
    val st by bridge.state.collectAsStateWithLifecycle()
    val micLevel by bridge.micLevel.collectAsStateWithLifecycle()
    val turns by bridge.history.collectAsStateWithLifecycle()
    val loading by bridge.historyLoading.collectAsStateWithLifecycle()
    val profile by bridge.userProfile.collectAsStateWithLifecycle()
    val glassesState by model.connection.state.collectAsStateWithLifecycle()
    val glassesReady = glassesState.link == LinkState.READY

    val colors = Jarvis.colors
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val haptics = rememberHaptics()
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val imeVisible = WindowInsets.ime.getBottom(density) > 0

    var inputText by rememberSaveable { mutableStateOf("") }
    var snapOnSend by rememberSaveable { mutableStateOf(false) }
    var holdToTalkMode by rememberSaveable { mutableStateOf(false) }
    var holdingPtt by remember { mutableStateOf(false) }
    var attachTrayOpen by rememberSaveable { mutableStateOf(false) }
    var optionsSheetOpen by rememberSaveable { mutableStateOf(false) }
    var photosOnly by rememberSaveable { mutableStateOf(false) }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var previewPhotoName by remember { mutableStateOf<String?>(null) }
    var previewLocalBitmap by remember { mutableStateOf<ImageBitmap?>(null) }
    var copiedTurnId by remember { mutableStateOf<String?>(null) }
    var pushedHudTurnId by remember { mutableStateOf<String?>(null) }
    var speakingTurnId by remember { mutableStateOf<String?>(null) }
    var submitScrollTick by remember { mutableIntStateOf(0) }

    val pendingAttachments = remember { mutableStateListOf<JarvisPendingAttachment>() }
    var preparingAttachment by remember { mutableStateOf(false) }

    val searchFocusRequester = remember { FocusRequester() }
    val inputFocusRequester = remember { FocusRequester() }

    val photoPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(maxItems = 3),
    ) { uris ->
        if (uris.isNotEmpty()) {
            attachTrayOpen = false
            scope.launch {
                preparingAttachment = true
                try {
                    for (uri in uris) {
                        if (pendingAttachments.size >= 3) break
                        val prepared = bridge.prepareChatAttachment(uri)
                        if (prepared != null) pendingAttachments.add(prepared)
                    }
                } finally {
                    preparingAttachment = false
                }
            }
        }
    }

    var pendingVoiceAutoEndpoint by remember { mutableStateOf(true) }
    val micPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            GlassesService.hearInBackground(context)
            bridge.requestStartVoice(autoEndpoint = pendingVoiceAutoEndpoint)
        }
    }

    fun startVoiceWithPermission(autoEndpoint: Boolean) {
        val usesPhoneMic = cfg.preferPhoneMic || !glassesReady
        if (usesPhoneMic && context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingVoiceAutoEndpoint = autoEndpoint
            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            GlassesService.hearInBackground(context)
            bridge.requestStartVoice(autoEndpoint = autoEndpoint)
        }
    }

    LaunchedEffect(bridge) {
        bridge.ensureStarted()
        bridge.refreshHistory()
    }

    LaunchedEffect(searchOpen) {
        if (searchOpen) {
            delay(80)
            runCatching { searchFocusRequester.requestFocus() }
        }
    }

    LaunchedEffect(copiedTurnId) {
        if (copiedTurnId != null) {
            delay(1_600)
            copiedTurnId = null
        }
    }

    LaunchedEffect(pushedHudTurnId) {
        if (pushedHudTurnId != null) {
            delay(2_200)
            pushedHudTurnId = null
        }
    }

    LaunchedEffect(st.phase) {
        if (st.phase != JarvisPhase.SPEAKING && speakingTurnId != null) {
            delay(250)
            if (st.phase != JarvisPhase.SPEAKING) speakingTurnId = null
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
    val isNearBottom by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val total = info.totalItemsCount
            if (total == 0) true
            else {
                val lastVisible = info.visibleItemsInfo.lastOrNull()
                lastVisible != null && lastVisible.index >= total - 2
            }
        }
    }

    // Scroll to bottom when first loading history or when the user submits a new prompt
    var initialScrolled by remember { mutableStateOf(false) }
    LaunchedEffect(filteredTurns.size, submitScrollTick) {
        if (filteredTurns.isNotEmpty()) {
            val lastIdx = filteredTurns.lastIndex
            if (!initialScrolled || submitScrollTick > 0) {
                initialScrolled = true
                listState.scrollToItem(lastIdx)
            } else if (isNearBottom && !listState.isScrollInProgress) {
                listState.animateScrollToItem(lastIdx)
            }
        }
    }

    // During live streaming deltas, smoothly follow ONLY if user hasn't scrolled away upward
    val lastTurnAnswerLen = filteredTurns.lastOrNull()?.answer?.length ?: 0
    LaunchedEffect(lastTurnAnswerLen) {
        if (filteredTurns.isNotEmpty() && isNearBottom && !listState.isScrollInProgress) {
            listState.scrollToItem(filteredTurns.lastIndex)
        }
    }

    var elapsedSec by remember(st.phase, st.recordingStartedElapsedMs) { mutableLongStateOf(0L) }
    LaunchedEffect(st.phase, st.recordingStartedElapsedMs) {
        while (st.phase == JarvisPhase.RECORDING && st.recordingStartedElapsedMs > 0L) {
            elapsedSec = (SystemClock.elapsedRealtime() - st.recordingStartedElapsedMs) / 1000L
            delay(250)
        }
    }

    fun submitComposer(overridePrompt: String? = null, overrideSnap: Boolean? = null) {
        val textToSend = (overridePrompt ?: inputText).trim()
        val snap = (overrideSnap ?: snapOnSend) && glassesReady
        val atts = if (overridePrompt != null) emptyList() else pendingAttachments.toList()
        if (textToSend.isEmpty() && !snap && atts.isEmpty()) return
        haptics.toggle()
        bridge.sendTextPrompt(
            text = textToSend,
            snapPhoto = snap,
            attachments = atts,
        )
        if (overridePrompt == null) {
            inputText = ""
            pendingAttachments.clear()
            snapOnSend = false
        }
        attachTrayOpen = false
        submitScrollTick++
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
        // 1. Minimalist Flagship Top Bar
        ChatTopBar(
            connected = st.connected,
            configured = cfg.configured,
            phase = st.phase,
            photosOnly = photosOnly,
            searchActive = searchOpen || searchQuery.isNotBlank(),
            optionsActive = profile.speakTextReplies || profile.pushTextRepliesToHud || photosOnly,
            onClearPhotoFilter = { photosOnly = false },
            onToggleSearch = {
                haptics.tick(0.4f, touch = true)
                searchOpen = !searchOpen
                if (!searchOpen) {
                    searchQuery = ""
                    focusManager.clearFocus()
                }
            },
            onOpenOptions = {
                haptics.tick(0.4f, touch = true)
                focusManager.clearFocus()
                optionsSheetOpen = true
            },
        )

        // Smooth inline search bar (shown only on demand)
        AnimatedVisibility(
            visible = searchOpen,
            enter = fadeIn(tween(160)) + expandVertically(),
            exit = fadeOut(tween(140)) + shrinkVertically(),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(colors.surface)
                    .border(0.5.dp, colors.hairline, RoundedCornerShape(14.dp))
                    .padding(horizontal = 13.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(JarvisIcons.Search, null, Modifier.size(16.dp), tint = colors.textSecondary)
                Spacer(Modifier.width(8.dp))
                BasicTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    singleLine = true,
                    textStyle = Jarvis.type.body.copy(fontSize = 15.sp, color = colors.textPrimary),
                    cursorBrush = SolidColor(colors.accent),
                    modifier = Modifier.weight(1f).focusRequester(searchFocusRequester),
                    decorationBox = { inner ->
                        if (searchQuery.isEmpty()) {
                            Text("搜索对话内容…", style = Jarvis.type.body.copy(fontSize = 15.sp), color = colors.textTertiary)
                        }
                        inner()
                    },
                )
                if (searchQuery.isNotEmpty()) {
                    Box(
                        Modifier
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(colors.control)
                            .clickable { searchQuery = "" },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(JarvisIcons.Close, "清空", Modifier.size(12.dp), tint = colors.textSecondary)
                    }
                }
            }
        }

        // 2. Main Conversation Stream + Floating Scroll-to-Bottom Anchor
        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .pointerInput(imeVisible, attachTrayOpen) {
                    if (imeVisible || attachTrayOpen) {
                        detectTapGestures {
                            if (imeVisible) focusManager.clearFocus()
                            if (attachTrayOpen) attachTrayOpen = false
                        }
                    }
                },
        ) {
            when {
                filteredTurns.isEmpty() && loading -> {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            PulsingDot(colors.accent)
                            Text("正在同步会话…", style = Jarvis.type.body, color = colors.textSecondary)
                        }
                    }
                }

                filteredTurns.isEmpty() -> {
                    FlagshipEmptyState(
                        connected = st.connected,
                        configured = cfg.configured,
                        displayName = profile.displayName,
                        glassesReady = glassesReady,
                        hasFilter = photosOnly || searchQuery.isNotBlank(),
                        onClearFilter = {
                            photosOnly = false
                            searchQuery = ""
                        },
                        onSelectStarter = { prompt, withSnap ->
                            submitComposer(overridePrompt = prompt, overrideSnap = withSnap)
                        },
                    )
                }

                else -> {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 20.dp),
                        verticalArrangement = Arrangement.spacedBy(24.dp),
                    ) {
                        itemsIndexed(filteredTurns, key = { _, it -> it.turnId }) { index, turn ->
                            val isSpeakingThisTurn =
                                st.phase == JarvisPhase.SPEAKING && (speakingTurnId == turn.turnId || st.turnId == turn.turnId)
                            ChatTurnRow(
                                turn = turn,
                                isLatest = index == filteredTurns.lastIndex,
                                bridge = bridge,
                                copied = copiedTurnId == turn.turnId,
                                pushedHud = pushedHudTurnId == turn.turnId,
                                speaking = isSpeakingThisTurn,
                                onOpenPhoto = { previewPhotoName = it },
                                onCopy = { txt ->
                                    haptics.tick(0.5f, touch = true)
                                    copy(context, txt, "Jarvis")
                                    copiedTurnId = turn.turnId
                                },
                                onEditQuestion = { q ->
                                    haptics.tick(0.45f, touch = true)
                                    holdToTalkMode = false
                                    inputText = q
                                },
                                onSpeak = { txt ->
                                    haptics.toggle()
                                    if (isSpeakingThisTurn) {
                                        speakingTurnId = null
                                        bridge.requestCancel()
                                    } else {
                                        speakingTurnId = turn.turnId
                                        bridge.speakMessageOnGlasses(txt)
                                    }
                                },
                                onPushHud = { txt ->
                                    haptics.toggle()
                                    pushedHudTurnId = turn.turnId
                                    bridge.pushMessageToHud(txt)
                                },
                            )
                        }
                    }
                }
            }

            // Floating Scroll-to-Bottom Button (like ChatGPT / Claude)
            val streamingBelow = filteredTurns.lastOrNull()?.streaming == true
            androidx.compose.animation.AnimatedVisibility(
                visible = !isNearBottom && filteredTurns.isNotEmpty(),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 10.dp),
                enter = fadeIn(tween(150)) + scaleIn(tween(150), initialScale = 0.85f),
                exit = fadeOut(tween(120)) + scaleOut(tween(120), targetScale = 0.85f),
            ) {
                Box(
                    Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(colors.raised.copy(alpha = 0.96f))
                        .border(
                            width = if (streamingBelow) 1.dp else 0.5.dp,
                            color = if (streamingBelow) colors.accent else colors.hairline,
                            shape = CircleShape,
                        )
                        .clickable(role = Role.Button) {
                            haptics.tick(0.35f, touch = true)
                            scope.launch {
                                if (filteredTurns.isNotEmpty()) {
                                    listState.animateScrollToItem(filteredTurns.lastIndex)
                                }
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = JarvisIcons.ArrowDown,
                        contentDescription = "回到底部",
                        modifier = Modifier.size(17.dp),
                        tint = if (streamingBelow) colors.accent else colors.textPrimary,
                    )
                }
            }
        }

        // 3. Multi-Page Glasses HUD Mini Control Bar (only when multi-page HUD deck is live on lens)
        AnimatedVisibility(
            visible = cfg.hudEnabled && st.hasMultiPageHud,
            enter = fadeIn(tween(150)) + expandVertically(),
            exit = fadeOut(tween(120)) + shrinkVertically(),
        ) {
            CompactHudControlStrip(
                pageIndex = st.hudPageIndex,
                pageCount = st.hudPageCount,
                onPrev = {
                    haptics.tick(0.45f, touch = true)
                    bridge.requestHudPage("prev")
                },
                onNext = {
                    haptics.tick(0.45f, touch = true)
                    bridge.requestHudPage("next")
                },
                onFirst = {
                    haptics.tick(0.45f, touch = true)
                    bridge.requestHudPage("first")
                },
                onClose = {
                    haptics.tick(0.45f, touch = true)
                    bridge.requestHudPage("close")
                },
            )
        }

        // Subtle inline error notice (only when idle and non-empty, dismissible)
        AnimatedVisibility(
            visible = st.lastError.isNotBlank() && st.phase == JarvisPhase.IDLE,
            enter = fadeIn(tween(140)) + expandVertically(),
            exit = fadeOut(tween(120)) + shrinkVertically(),
        ) {
            Text(
                text = st.lastError,
                style = Jarvis.type.label,
                color = colors.signal,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
            )
        }

        // 4. Expandable Multi-Modal Attachment Tray
        AnimatedVisibility(
            visible = attachTrayOpen && (st.phase == JarvisPhase.IDLE || holdingPtt),
            enter = fadeIn(tween(160)) + expandVertically(),
            exit = fadeOut(tween(130)) + shrinkVertically(),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 14.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AttachActionTile(
                    icon = JarvisIcons.Gallery,
                    label = "相册 / 截图",
                    active = pendingAttachments.isNotEmpty(),
                    enabled = pendingAttachments.size < 3 && !preparingAttachment,
                    onClick = {
                        haptics.tick(0.45f, touch = true)
                        photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    },
                )
                AttachActionTile(
                    icon = JarvisIcons.Camera,
                    label = if (snapOnSend) "已设随发抓拍" else "随发抓拍眼镜",
                    active = snapOnSend,
                    enabled = glassesReady,
                    onClick = {
                        haptics.tick(0.45f, touch = true)
                        snapOnSend = !snapOnSend
                        attachTrayOpen = false
                    },
                )
                if (glassesReady) {
                    AttachActionTile(
                        icon = JarvisIcons.LivePhoto,
                        label = if (st.asyncCapturingPhoto) "抓拍中…" else "立即拍眼前",
                        active = st.queuedVisualCount > 0,
                        enabled = !st.asyncCapturingPhoto,
                        onClick = {
                            haptics.tick(0.6f, touch = true)
                            bridge.queueAsyncPhotoForAi()
                            attachTrayOpen = false
                        },
                    )
                }
                AttachActionTile(
                    icon = if (profile.speakTextReplies) JarvisIcons.Speaker else JarvisIcons.SpeakerOff,
                    label = if (profile.speakTextReplies) "回复播报：开" else "回复播报：关",
                    active = profile.speakTextReplies,
                    enabled = true,
                    onClick = {
                        haptics.tick(0.4f, touch = true)
                        bridge.updateUserProfile { it.copy(speakTextReplies = !it.speakTextReplies) }
                    },
                )
                AttachActionTile(
                    icon = JarvisIcons.Glasses,
                    label = if (profile.pushTextRepliesToHud) "镜片同步：开" else "镜片同步：关",
                    active = profile.pushTextRepliesToHud,
                    enabled = true,
                    onClick = {
                        haptics.tick(0.4f, touch = true)
                        bridge.updateUserProfile { it.copy(pushTextRepliesToHud = !it.pushTextRepliesToHud) }
                    },
                )
            }
        }

        // 5. Unified Flagship Floating Pill Composer
        val inHandsFreeVoice = (st.phase == JarvisPhase.STARTING || st.phase == JarvisPhase.RECORDING) && !holdingPtt
        AnimatedContent(
            targetState = inHandsFreeVoice,
            transitionSpec = { fadeIn(tween(160)) togetherWith fadeOut(tween(130)) },
            label = "composer_mode",
        ) { liveVoice ->
            if (liveVoice) {
                LiveVoiceComposerBar(
                    phase = st.phase,
                    elapsedSec = elapsedSec,
                    micLevel = micLevel,
                    transcript = st.transcript,
                    usingPhoneMic = cfg.preferPhoneMic || !glassesReady,
                    onCancel = {
                        haptics.tick(0.55f, touch = true)
                        bridge.requestCancel()
                    },
                    onFinishAndSend = {
                        haptics.toggle()
                        bridge.requestStopVoice()
                        submitScrollTick++
                    },
                )
            } else {
                StandardMultiModalComposer(
                    inputText = inputText,
                    onInputChange = { inputText = it },
                    inputFocusRequester = inputFocusRequester,
                    connected = st.connected,
                    configured = cfg.configured,
                    glassesReady = glassesReady,
                    phase = st.phase,
                    holdToTalkMode = holdToTalkMode,
                    attachTrayOpen = attachTrayOpen,
                    snapOnSend = snapOnSend,
                    queuedVisualCount = st.queuedVisualCount,
                    preparingAttachment = preparingAttachment,
                    pendingAttachments = pendingAttachments,
                    onToggleAttachTray = {
                        haptics.tick(0.4f, touch = true)
                        attachTrayOpen = !attachTrayOpen
                    },
                    onToggleVoiceMode = {
                        haptics.tick(0.4f, touch = true)
                        attachTrayOpen = false
                        val next = !holdToTalkMode
                        holdToTalkMode = next
                        if (next) {
                            focusManager.clearFocus()
                        } else {
                            scope.launch {
                                delay(60)
                                runCatching { inputFocusRequester.requestFocus() }
                            }
                        }
                    },
                    onRemoveAttachment = { id ->
                        pendingAttachments.removeAll { it.id == id }
                    },
                    onPreviewAttachment = { bmp ->
                        previewLocalBitmap = bmp
                    },
                    onClearSnapOnSend = { snapOnSend = false },
                    onSubmit = { submitComposer() },
                    onInterrupt = {
                        haptics.tick(0.6f, touch = true)
                        bridge.requestCancel()
                    },
                    onStartHandsFreeVoice = {
                        haptics.toggle()
                        attachTrayOpen = false
                        focusManager.clearFocus()
                        startVoiceWithPermission(autoEndpoint = true)
                    },
                    onHoldStart = {
                        holdingPtt = true
                        haptics.tick(0.75f, touch = true)
                        startVoiceWithPermission(autoEndpoint = false)
                    },
                    onHoldReleaseSubmit = {
                        holdingPtt = false
                        haptics.toggle()
                        bridge.requestStopVoice()
                        submitScrollTick++
                    },
                    onHoldReleaseCancel = {
                        holdingPtt = false
                        haptics.tick(0.5f, touch = true)
                        bridge.requestCancel()
                    },
                    micLevel = micLevel,
                    liveTranscript = st.transcript,
                )
            }
        }
    }

    // Chat Options & Filter Bottom Sheet (replaces the cluttered filter pill strip!)
    if (optionsSheetOpen) {
        JarvisSheet(onDismiss = { optionsSheetOpen = false }) {
            SheetTitle(
                title = "对话偏好与显示",
                sub = if (st.connected) "当前直连 Mac 会话：${st.masterThreadName}" else "尚未连接 Mac jarvisd",
            )
            Column(Modifier.padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Rows(
                    {
                        ToggleRow(
                            title = "文字回复同步眼镜播报",
                            sub = "在手机输入文字提问时，也将 Jarvis 的回复通过眼镜扬声器播报出来",
                            on = profile.speakTextReplies,
                            onChange = { on -> bridge.updateUserProfile { it.copy(speakTextReplies = on) } },
                        )
                    },
                    {
                        ToggleRow(
                            title = "文字回复同步投送镜片",
                            sub = "将回复自动排版并投送到光波导 28sp 提词器",
                            on = profile.pushTextRepliesToHud,
                            onChange = { on -> bridge.updateUserProfile { it.copy(pushTextRepliesToHud = on) } },
                        )
                    },
                    {
                        ToggleRow(
                            title = "仅看含视觉画面的对话",
                            sub = "筛选附带眼镜实拍图或手机截图的对话轮次（共 $photoTurnCount 轮）",
                            on = photosOnly,
                            onChange = { photosOnly = it },
                        )
                    },
                    {
                        ValueRow(
                            title = "重新同步会话历史",
                            value = "共 ${turns.size} 轮",
                            onClick = {
                                haptics.tick(0.45f, touch = true)
                                bridge.refreshHistory()
                                optionsSheetOpen = false
                            },
                        )
                    },
                )
            }
        }
    }

    // Full-screen HD photo preview dialog (for server turn photos)
    previewPhotoName?.let { fname ->
        FullPhotoDialog(
            filename = fname,
            bridge = bridge,
            onDismiss = { previewPhotoName = null },
        )
    }

    // Full-screen preview dialog (for pending phone attachments before sending)
    previewLocalBitmap?.let { bmp ->
        LocalBitmapPreviewDialog(
            bitmap = bmp,
            onDismiss = { previewLocalBitmap = null },
        )
    }
}

@Composable
private fun ChatTopBar(
    connected: Boolean,
    configured: Boolean,
    phase: JarvisPhase,
    photosOnly: Boolean,
    searchActive: Boolean,
    optionsActive: Boolean,
    onClearPhotoFilter: () -> Unit,
    onToggleSearch: () -> Unit,
    onOpenOptions: () -> Unit,
) {
    val colors = Jarvis.colors
    val statusWord = when {
        !configured -> "未配置主控"
        !connected -> "离线"
        phase == JarvisPhase.STARTING -> "唤醒麦克风"
        phase == JarvisPhase.RECORDING -> "正在聆听"
        phase == JarvisPhase.THINKING -> "思考中"
        phase == JarvisPhase.SPEAKING -> "播报中"
        else -> null
    }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 18.dp, end = 10.dp, top = 8.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            JarvisArcBadge(
                size = 20.dp,
                active = phase != JarvisPhase.IDLE,
                online = connected,
            )
            Text(
                text = "Jarvis",
                style = Jarvis.type.heading.copy(fontSize = 19.sp, fontWeight = FontWeight.SemiBold),
                color = colors.textPrimary,
            )
            if (statusWord != null) {
                val isError = !configured || !connected
                Box(
                    Modifier
                        .clip(RoundedCornerShape(50))
                        .background(if (isError) colors.signal.copy(alpha = 0.14f) else colors.accentDim)
                        .padding(horizontal = 8.dp, vertical = 2.5.dp),
                ) {
                    Text(
                        text = statusWord,
                        style = Jarvis.type.label.copy(fontSize = 11.5.sp),
                        color = if (isError) colors.signal else colors.accent,
                    )
                }
            }
            if (photosOnly) {
                Row(
                    Modifier
                        .clip(RoundedCornerShape(50))
                        .background(colors.raised)
                        .clickable(onClick = onClearPhotoFilter)
                        .padding(horizontal = 8.dp, vertical = 2.5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text("仅附图", style = Jarvis.type.label.copy(fontSize = 11.5.sp), color = colors.textSecondary)
                    Icon(JarvisIcons.Close, "取消筛选", Modifier.size(11.dp), tint = colors.textSecondary)
                }
            }
        }

        TopBarIconButton(
            icon = JarvisIcons.Search,
            contentDesc = "搜索对话",
            highlighted = searchActive,
            badgeDot = false,
            onClick = onToggleSearch,
        )
        TopBarIconButton(
            icon = JarvisIcons.Settings,
            contentDesc = "对话设置与筛选",
            highlighted = false,
            badgeDot = optionsActive,
            onClick = onOpenOptions,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
private fun ChatTurnRow(
    turn: JarvisChatTurn,
    isLatest: Boolean,
    bridge: JarvisBridge,
    copied: Boolean,
    pushedHud: Boolean,
    speaking: Boolean,
    onOpenPhoto: (String) -> Unit,
    onCopy: (String) -> Unit,
    onEditQuestion: (String) -> Unit,
    onSpeak: (String) -> Unit,
    onPushHud: (String) -> Unit,
) {
    val colors = Jarvis.colors
    var toolsExpanded by rememberSaveable(turn.turnId) { mutableStateOf(false) }
    var showUserMenu by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        // 1. User message (right-aligned rounded capsule, long-press for Copy / Re-edit)
        if (turn.question.isNotBlank() || turn.images.isNotEmpty() || turn.hasVisualContext) {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
                if (turn.images.isNotEmpty()) {
                    val single = turn.images.size == 1
                    Row(
                        modifier = Modifier.padding(bottom = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        turn.images.take(3).forEach { img ->
                            ChatPhotoThumb(
                                filename = img.filename,
                                single = single,
                                bridge = bridge,
                                onClick = { if (img.exists) onOpenPhoto(img.filename) },
                            )
                        }
                    }
                } else if (turn.hasVisualContext) {
                    Row(
                        Modifier
                            .padding(bottom = 6.dp)
                            .clip(RoundedCornerShape(50))
                            .background(colors.surface)
                            .border(0.5.dp, colors.hairline, RoundedCornerShape(50))
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Icon(JarvisIcons.Camera, null, Modifier.size(12.dp), tint = colors.accent)
                        Text("第一视角画面", style = Jarvis.type.label.copy(fontSize = 12.sp), color = colors.textSecondary)
                    }
                }

                if (turn.question.isNotBlank()) {
                    val bubbleShape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomStart = 20.dp, bottomEnd = 5.dp)
                    Box(
                        Modifier
                            .widthIn(max = 308.dp)
                            .clip(bubbleShape)
                            .background(USER_BUBBLE_FILL)
                            .border(0.5.dp, USER_BUBBLE_BORDER, bubbleShape)
                            .combinedClickable(
                                onClick = { if (showUserMenu) showUserMenu = false },
                                onLongClick = { showUserMenu = !showUserMenu },
                            )
                            .padding(horizontal = 15.dp, vertical = 10.5.dp),
                    ) {
                        Text(
                            text = turn.question,
                            style = Jarvis.type.body.copy(fontSize = 15.5.sp, lineHeight = 22.5.sp),
                            color = colors.textPrimary,
                        )
                    }
                    AnimatedVisibility(
                        visible = showUserMenu,
                        enter = fadeIn(tween(130)) + expandVertically(),
                        exit = fadeOut(tween(110)) + shrinkVertically(),
                    ) {
                        Row(
                            Modifier.padding(top = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            QuietIconAction(JarvisIcons.Copy, "复制提问") {
                                onCopy(turn.question)
                                showUserMenu = false
                            }
                            QuietIconAction(JarvisIcons.Rename, "重新编辑") {
                                onEditQuestion(turn.question)
                                showUserMenu = false
                            }
                        }
                    }
                }
            }
        }

        // 2. Assistant response (unboxed prose on obsidian canvas, Claude/ChatGPT style)
        if (turn.answer.isNotBlank() || turn.streaming || turn.tools.isNotEmpty()) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(end = 6.dp),
                horizontalAlignment = Alignment.Start,
            ) {
                // Subtle identity & collapsible tool execution header
                Row(
                    modifier = Modifier.padding(bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    JarvisArcBadge(size = 15.dp, active = turn.streaming, online = true)
                    Text(
                        text = "Jarvis",
                        style = Jarvis.type.label.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                        color = colors.textSecondary,
                    )

                    if (turn.tools.isNotEmpty()) {
                        val summary = remember(turn.tools) { summarizeToolsLabel(turn.tools) }
                        val chevronRot by animateFloatAsState(if (toolsExpanded) 90f else 0f, tween(160), label = "tool_rot")
                        Row(
                            Modifier
                                .clip(RoundedCornerShape(50))
                                .background(colors.surface)
                                .border(0.5.dp, colors.hairline, RoundedCornerShape(50))
                                .clickable { toolsExpanded = !toolsExpanded }
                                .padding(horizontal = 9.dp, vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = summary,
                                style = Jarvis.type.label.copy(fontSize = 11.5.sp),
                                color = colors.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Icon(
                                imageVector = JarvisIcons.Chevron,
                                contentDescription = "展开工具详情",
                                modifier = Modifier.size(11.dp).rotate(chevronRot),
                                tint = colors.textTertiary,
                            )
                        }
                    }
                }

                // Expanded humanized tool chips
                AnimatedVisibility(
                    visible = toolsExpanded && turn.tools.isNotEmpty(),
                    enter = fadeIn(tween(150)) + expandVertically(),
                    exit = fadeOut(tween(120)) + shrinkVertically(),
                ) {
                    FlowRow(
                        modifier = Modifier.padding(bottom = 10.dp, start = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        turn.tools.forEach { rawTool ->
                            Box(
                                Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(colors.surface)
                                    .border(0.5.dp, colors.hairline, RoundedCornerShape(8.dp))
                                    .padding(horizontal = 9.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    text = humanizeToolName(rawTool),
                                    style = Jarvis.type.label.copy(fontSize = 12.sp),
                                    color = colors.textSecondary,
                                )
                            }
                        }
                    }
                }

                // Live activity step indicator (when streaming and waiting for prose or executing tool)
                if (turn.streaming && (turn.answer.isBlank() || turn.activity.isNotBlank())) {
                    Row(
                        modifier = Modifier.padding(start = 2.dp, bottom = if (turn.answer.isNotBlank()) 8.dp else 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PulsingDot(colors.accent)
                        Text(
                            text = turn.activity.ifBlank { "正在思考…" },
                            style = Jarvis.type.body.copy(fontSize = 14.5.sp),
                            color = colors.textSecondary,
                        )
                    }
                }

                // Unboxed Markdown prose
                if (turn.answer.isNotBlank()) {
                    JarvisMarkdownText(
                        markdown = turn.answer,
                        streaming = turn.streaming,
                        modifier = Modifier.fillMaxWidth().padding(start = 2.dp),
                    )
                }

                // Clean borderless icon action bar underneath completed response
                if (!turn.streaming && turn.answer.isNotBlank()) {
                    val alphaTint = if (isLatest) colors.textSecondary else colors.textTertiary
                    Row(
                        Modifier.padding(top = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        QuietIconAction(
                            icon = if (copied) JarvisIcons.Check else JarvisIcons.Copy,
                            label = if (copied) "已复制" else "复制",
                            tint = if (copied) colors.accent else alphaTint,
                            highlighted = copied,
                            onClick = { onCopy(turn.answer) },
                        )
                        QuietIconAction(
                            icon = if (speaking) JarvisIcons.Stop else JarvisIcons.Speaker,
                            label = if (speaking) "停止播报" else "播报",
                            tint = if (speaking) colors.accent else alphaTint,
                            highlighted = speaking,
                            onClick = { onSpeak(turn.answer) },
                        )
                        QuietIconAction(
                            icon = if (pushedHud) JarvisIcons.Check else JarvisIcons.Glasses,
                            label = if (pushedHud) "已投屏" else "投屏",
                            tint = if (pushedHud) colors.accent else alphaTint,
                            highlighted = pushedHud,
                            onClick = { onPushHud(turn.answer) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StandardMultiModalComposer(
    inputText: String,
    onInputChange: (String) -> Unit,
    inputFocusRequester: FocusRequester,
    connected: Boolean,
    configured: Boolean,
    glassesReady: Boolean,
    phase: JarvisPhase,
    holdToTalkMode: Boolean,
    attachTrayOpen: Boolean,
    snapOnSend: Boolean,
    queuedVisualCount: Int,
    preparingAttachment: Boolean,
    pendingAttachments: List<JarvisPendingAttachment>,
    onToggleAttachTray: () -> Unit,
    onToggleVoiceMode: () -> Unit,
    onRemoveAttachment: (String) -> Unit,
    onPreviewAttachment: (ImageBitmap) -> Unit,
    onClearSnapOnSend: () -> Unit,
    onSubmit: () -> Unit,
    onInterrupt: () -> Unit,
    onStartHandsFreeVoice: () -> Unit,
    onHoldStart: () -> Unit,
    onHoldReleaseSubmit: () -> Unit,
    onHoldReleaseCancel: () -> Unit,
    micLevel: Float,
    liveTranscript: String,
) {
    val colors = Jarvis.colors
    val hasAttachments = pendingAttachments.isNotEmpty() || snapOnSend || queuedVisualCount > 0 || preparingAttachment
    val canSend = configured && (inputText.isNotBlank() || pendingAttachments.isNotEmpty() || snapOnSend)
    val canInterrupt = !canSend && (phase == JarvisPhase.THINKING || phase == JarvisPhase.SPEAKING)
    val plusRotation by animateFloatAsState(if (attachTrayOpen) 45f else 0f, tween(180), label = "plus_rot")

    val outerShape = RoundedCornerShape(26.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .clip(outerShape)
            .background(colors.raised)
            .border(0.5.dp, colors.hairline, outerShape)
            .padding(horizontal = 8.dp, vertical = 7.dp),
    ) {
        // Pending attachments preview shelf inside the unified pill container
        AnimatedVisibility(
            visible = hasAttachments,
            enter = fadeIn(tween(150)) + expandVertically(),
            exit = fadeOut(tween(120)) + shrinkVertically(),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(start = 4.dp, end = 4.dp, top = 3.dp, bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                pendingAttachments.forEach { att ->
                    Box(Modifier.size(62.dp)) {
                        Image(
                            bitmap = att.preview,
                            contentDescription = "待发图片",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .fillMaxSize()
                                .clip(RoundedCornerShape(12.dp))
                                .border(0.5.dp, colors.hairline, RoundedCornerShape(12.dp))
                                .clickable { onPreviewAttachment(att.preview) },
                        )
                        Box(
                            Modifier
                                .align(Alignment.TopEnd)
                                .padding(3.dp)
                                .size(18.dp)
                                .clip(CircleShape)
                                .background(Color.Black.copy(alpha = 0.72f))
                                .clickable { onRemoveAttachment(att.id) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(JarvisIcons.Close, "移除图片", Modifier.size(11.dp), tint = Color.White)
                        }
                    }
                }

                if (preparingAttachment) {
                    Box(
                        Modifier
                            .size(62.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.surface),
                        contentAlignment = Alignment.Center,
                    ) {
                        PulsingDot(colors.accent)
                    }
                }

                if (snapOnSend) {
                    Row(
                        Modifier
                            .height(36.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.accentDim)
                            .border(0.5.dp, colors.accent.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                            .padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(JarvisIcons.Camera, null, Modifier.size(14.dp), tint = colors.accent)
                        Text("发送时抓拍眼镜视角", style = Jarvis.type.label.copy(fontSize = 12.sp), color = colors.accent)
                        Icon(
                            JarvisIcons.Close,
                            "取消抓拍",
                            Modifier.size(13.dp).clickable(onClick = onClearSnapOnSend),
                            tint = colors.accent,
                        )
                    }
                }

                if (queuedVisualCount > 0) {
                    Row(
                        Modifier
                            .height(36.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.surface)
                            .border(0.5.dp, colors.hairline, RoundedCornerShape(12.dp))
                            .padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(JarvisIcons.LivePhoto, null, Modifier.size(14.dp), tint = colors.accent)
                        Text("已就绪 $queuedVisualCount 帧眼镜画面", style = Jarvis.type.label.copy(fontSize = 12.sp), color = colors.textSecondary)
                    }
                }
            }
        }

        // Primary composer control row
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            // 1. Left '+' multi-modal attachment trigger
            Box(
                Modifier
                    .size(38.dp)
                    .clip(CircleShape)
                    .background(if (attachTrayOpen) colors.control else colors.surface)
                    .clickable(role = Role.Button, onClick = onToggleAttachTray),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = JarvisIcons.Plus,
                    contentDescription = "添加图片或相机抓拍",
                    modifier = Modifier.size(19.dp).rotate(plusRotation),
                    tint = colors.textPrimary,
                )
            }

            // 2. Typing <-> Hold-to-Talk mode switcher (WeChat / Doubao muscle memory)
            Box(
                Modifier
                    .size(38.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClick = onToggleVoiceMode),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = if (holdToTalkMode) JarvisIcons.Keyboard else JarvisIcons.Mic,
                    contentDescription = if (holdToTalkMode) "切换为键盘输入" else "切换为按住说话",
                    modifier = Modifier.size(19.dp),
                    tint = colors.textSecondary,
                )
            }

            // 3. Center area: Multi-line Text Field OR Tactile Hold-to-Talk Bar
            if (holdToTalkMode) {
                HoldToTalkPill(
                    enabled = connected,
                    phase = phase,
                    micLevel = micLevel,
                    liveTranscript = liveTranscript,
                    onHoldStart = onHoldStart,
                    onHoldReleaseSubmit = onHoldReleaseSubmit,
                    onHoldReleaseCancel = onHoldReleaseCancel,
                    modifier = Modifier.weight(1f),
                )
            } else {
                BasicTextField(
                    value = inputText,
                    onValueChange = onInputChange,
                    textStyle = Jarvis.type.body.copy(
                        fontSize = 15.5.sp,
                        lineHeight = 22.sp,
                        color = colors.textPrimary,
                    ),
                    cursorBrush = SolidColor(colors.accent),
                    maxLines = 6,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Sentences,
                        imeAction = ImeAction.Default,
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 38.dp)
                        .focusRequester(inputFocusRequester),
                    decorationBox = { inner ->
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 6.dp, vertical = 8.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            if (inputText.isEmpty()) {
                                val placeholder = when {
                                    !configured -> "请先在「我的」配置 Mac 主控…"
                                    !connected -> "正在连接 Mac jarvisd…"
                                    pendingAttachments.isNotEmpty() || snapOnSend -> "补充说明，或直接点右侧发送…"
                                    glassesReady -> "发消息，或点右侧开启眼镜语音…"
                                    else -> "发消息，或点右侧语音对话…"
                                }
                                Text(
                                    text = placeholder,
                                    style = Jarvis.type.body.copy(fontSize = 15.sp),
                                    color = colors.textTertiary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            inner()
                        }
                    },
                )
            }

            // 4. Right Primary Action Button (Send ↑ | Interrupt ■ | 1-Tap Voice Waveform)
            val actionBg by animateColorAsState(
                when {
                    canSend -> colors.accent
                    canInterrupt -> colors.textPrimary
                    connected -> colors.accentDim
                    else -> colors.control
                },
                tween(150),
                label = "primary_action_bg",
            )
            val actionTint = when {
                canSend -> Color.Black
                canInterrupt -> colors.canvas
                connected -> colors.accent
                else -> colors.textTertiary
            }
            val actionIcon = when {
                canSend -> JarvisIcons.Send
                canInterrupt -> JarvisIcons.Stop
                else -> JarvisIcons.Voice
            }
            val actionDesc = when {
                canSend -> "发送"
                canInterrupt -> "停止生成"
                else -> "开启语音对话"
            }

            Box(
                Modifier
                    .size(38.dp)
                    .clip(CircleShape)
                    .background(actionBg)
                    .clickable(
                        enabled = canSend || canInterrupt || connected,
                        role = Role.Button,
                    ) {
                        when {
                            canSend -> onSubmit()
                            canInterrupt -> onInterrupt()
                            connected -> onStartHandsFreeVoice()
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = actionIcon,
                    contentDescription = actionDesc,
                    modifier = Modifier.size(if (canInterrupt) 16.dp else 19.dp),
                    tint = actionTint,
                )
            }
        }
    }
}

@Composable
private fun HoldToTalkPill(
    enabled: Boolean,
    phase: JarvisPhase,
    micLevel: Float,
    liveTranscript: String,
    onHoldStart: () -> Unit,
    onHoldReleaseSubmit: () -> Unit,
    onHoldReleaseCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = Jarvis.colors
    val density = LocalDensity.current
    val cancelThresholdPx = with(density) { 46.dp.toPx() }
    var pressed by remember { mutableStateOf(false) }
    var cancelling by remember { mutableStateOf(false) }

    val fill by animateColorAsState(
        when {
            cancelling -> colors.signal.copy(alpha = 0.22f)
            pressed -> colors.accentDim
            else -> colors.surface
        },
        tween(120),
        label = "ptt_fill",
    )
    val borderColor = when {
        cancelling -> colors.signal
        pressed -> colors.accent
        else -> colors.hairline
    }

    Box(
        modifier
            .height(38.dp)
            .clip(RoundedCornerShape(19.dp))
            .background(fill)
            .border(0.5.dp, borderColor, RoundedCornerShape(19.dp))
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    pressed = true
                    cancelling = false
                    onHoldStart()
                    val startY = down.position.y
                    var releasedNormally = true
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: event.changes.firstOrNull()
                            if (change == null || !change.pressed) break
                            val dy = startY - change.position.y
                            cancelling = dy >= cancelThresholdPx
                            change.consume()
                        }
                    } catch (_: Exception) {
                        releasedNormally = false
                    }
                    val shouldCancel = !releasedNormally || cancelling
                    pressed = false
                    cancelling = false
                    if (shouldCancel) onHoldReleaseCancel() else onHoldReleaseSubmit()
                }
            }
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        when {
            !enabled -> Text("等待连接 Mac…", style = Jarvis.type.label, color = colors.textTertiary)
            cancelling -> Text("松开手指 · 取消发送", style = Jarvis.type.label.copy(fontWeight = FontWeight.Medium), color = colors.signal)
            pressed && phase == JarvisPhase.STARTING -> {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PulsingDot(colors.accent)
                    Text("正在唤醒麦克风…", style = Jarvis.type.label, color = colors.accent)
                }
            }
            pressed -> {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LiveWaveformBars(level = micLevel, color = colors.accent)
                    Text(
                        text = liveTranscript.ifBlank { "松开发送 · 上滑取消" },
                        style = Jarvis.type.label,
                        color = colors.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            else -> Text("按住 说话", style = Jarvis.type.body.copy(fontSize = 14.5.sp, fontWeight = FontWeight.Medium), color = colors.textPrimary)
        }
    }
}

/**
 * Morphing live voice conversation bar (shown during 1-tap hands-free voice turns).
 * Strictly honors Hardware Redline #3: displays "正在唤醒麦克风…" during [JarvisPhase.STARTING]
 * and renders waveform / "正在聆听" only after [JarvisPhase.RECORDING] confirms real first PCM frames.
 */
@Composable
private fun LiveVoiceComposerBar(
    phase: JarvisPhase,
    elapsedSec: Long,
    micLevel: Float,
    transcript: String,
    usingPhoneMic: Boolean,
    onCancel: () -> Unit,
    onFinishAndSend: () -> Unit,
) {
    val colors = Jarvis.colors
    val mm = elapsedSec / 60
    val ss = elapsedSec % 60
    val shape = RoundedCornerShape(26.dp)

    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .clip(shape)
            .background(colors.raised)
            .border(1.dp, colors.accent.copy(alpha = 0.45f), shape)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (phase == JarvisPhase.RECORDING && transcript.isNotBlank()) {
            Text(
                text = transcript,
                style = Jarvis.type.body.copy(fontSize = 14.5.sp, lineHeight = 20.sp),
                color = colors.textPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
            )
        }

        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                Modifier
                    .size(38.dp)
                    .clip(CircleShape)
                    .background(colors.surface)
                    .clickable(role = Role.Button, onClick = onCancel),
                contentAlignment = Alignment.Center,
            ) {
                Icon(JarvisIcons.Close, "取消收音", Modifier.size(18.dp), tint = colors.textSecondary)
            }

            Row(
                Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (phase == JarvisPhase.STARTING) {
                    PulsingDot(colors.accent)
                    Text(
                        text = if (usingPhoneMic) "正在开启手机麦克风…" else "正在开启眼镜麦克风…",
                        style = Jarvis.type.body.copy(fontSize = 14.5.sp),
                        color = colors.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    LiveWaveformBars(level = micLevel, color = colors.accent)
                    Text(
                        text = "%02d:%02d".format(mm, ss),
                        style = Jarvis.type.label.copy(fontWeight = FontWeight.Medium),
                        color = colors.accent,
                    )
                    Text(
                        text = if (transcript.isBlank()) {
                            if (usingPhoneMic) "手机麦正在听，说完自动发送…" else "眼镜麦正在听，说完自动发送…"
                        } else {
                            "点右侧立即发送"
                        },
                        style = Jarvis.type.label,
                        color = colors.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Box(
                Modifier
                    .size(38.dp)
                    .clip(CircleShape)
                    .background(if (phase == JarvisPhase.RECORDING) colors.accent else colors.control)
                    .clickable(
                        enabled = phase == JarvisPhase.RECORDING,
                        role = Role.Button,
                        onClick = onFinishAndSend,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = JarvisIcons.Send,
                    contentDescription = "立即发送语音",
                    modifier = Modifier.size(18.dp),
                    tint = if (phase == JarvisPhase.RECORDING) Color.Black else colors.textTertiary,
                )
            }
        }
    }
}

@Composable
private fun CompactHudControlStrip(
    pageIndex: Int,
    pageCount: Int,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onFirst: () -> Unit,
    onClose: () -> Unit,
) {
    val colors = Jarvis.colors
    val shape = RoundedCornerShape(16.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 2.dp)
            .clip(shape)
            .background(colors.surface)
            .border(0.5.dp, colors.hairline, shape)
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(JarvisIcons.Glasses, null, Modifier.size(16.dp), tint = colors.accent)
        Text(
            text = "镜片显示 ${pageIndex + 1} / $pageCount",
            style = Jarvis.type.label.copy(color = colors.textPrimary),
            modifier = Modifier.weight(1f).clickable(onClick = onFirst),
        )
        MiniStripIconBtn(JarvisIcons.ChevronLeft, "上一页", enabled = pageIndex > 0, onClick = onPrev)
        MiniStripIconBtn(JarvisIcons.Chevron, "下一页", enabled = pageIndex + 1 < pageCount, onClick = onNext)
        MiniStripIconBtn(JarvisIcons.Close, "关闭镜片", enabled = true, onClick = onClose)
    }
}

@Composable
private fun MiniStripIconBtn(
    icon: ImageVector,
    desc: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = Jarvis.colors
    Box(
        Modifier
            .size(28.dp)
            .clip(CircleShape)
            .background(colors.raised)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, desc, Modifier.size(14.dp), tint = if (enabled) colors.textPrimary else colors.textTertiary)
    }
}

@Composable
private fun AttachActionTile(
    icon: ImageVector,
    label: String,
    active: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = Jarvis.colors
    val shape = RoundedCornerShape(14.dp)
    Row(
        Modifier
            .clip(shape)
            .background(if (active) colors.accentDim else colors.surface)
            .border(0.5.dp, if (active) colors.accent.copy(alpha = 0.5f) else colors.hairline, shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            modifier = Modifier.size(16.dp),
            tint = when {
                !enabled -> colors.textTertiary
                active -> colors.accent
                else -> colors.textSecondary
            },
        )
        Text(
            text = label,
            style = Jarvis.type.label.copy(fontSize = 12.5.sp),
            color = when {
                !enabled -> colors.textTertiary
                active -> colors.accent
                else -> colors.textPrimary
            },
        )
    }
}

@Composable
private fun FlagshipEmptyState(
    connected: Boolean,
    configured: Boolean,
    displayName: String,
    glassesReady: Boolean,
    hasFilter: Boolean,
    onClearFilter: () -> Unit,
    onSelectStarter: (prompt: String, withSnap: Boolean) -> Unit,
) {
    val colors = Jarvis.colors
    val hour = remember { Instant.ofEpochMilli(System.currentTimeMillis()).atZone(ZoneId.systemDefault()).hour }
    val period = when (hour) {
        in 5..11 -> "上午好"
        in 12..17 -> "下午好"
        else -> "晚上好"
    }
    val greeting = if (displayName.isNotBlank()) "$period，${displayName.trim()}" else "$period，有什么可以帮您？"

    Column(
        Modifier
            .fillMaxSize()
            .padding(horizontal = 22.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        JarvisArcBadge(size = 46.dp, active = false, online = connected)
        Spacer(Modifier.height(16.dp))

        if (hasFilter) {
            Text("没有匹配的对话记录", style = Jarvis.type.heading, color = colors.textPrimary)
            Spacer(Modifier.height(10.dp))
            ActionPill("清除筛选条件", onClearFilter, quiet = true)
            return
        }

        Text(
            text = greeting,
            style = Jarvis.type.heading.copy(fontSize = 21.sp, fontWeight = FontWeight.SemiBold),
            color = colors.textPrimary,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = when {
                !configured -> "前往底部「我的」完成 Mac 服务配置后即可开始对话"
                !connected -> "正在等待 Mac 上的 jarvisd 上线…"
                glassesReady -> "眼镜已就绪，可直接开口、上传截图或点选场景开始"
                else -> "支持文字、手机截图分析或手机麦克风语音直连 Mac 主控"
            },
            style = Jarvis.type.label.copy(fontSize = 13.sp),
            color = colors.textSecondary,
            textAlign = TextAlign.Center,
        )

        if (connected) {
            Spacer(Modifier.height(26.dp))
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    StarterSuggestionCard(
                        icon = JarvisIcons.Camera,
                        title = "第一视角识物",
                        subtitle = if (glassesReady) "静默抓拍眼前画面并分析" else "分析最近实拍画面",
                        onClick = { onSelectStarter("看看我面前有什么", glassesReady) },
                        modifier = Modifier.weight(1f),
                    )
                    StarterSuggestionCard(
                        icon = JarvisIcons.Code,
                        title = "电脑会话总控",
                        subtitle = "巡检 Mac 活跃 Codex 任务",
                        onClick = { onSelectStarter("列出我电脑上正在运行的 Codex 会话进展", false) },
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    StarterSuggestionCard(
                        icon = JarvisIcons.Lines,
                        title = "镜片提词速览",
                        subtitle = "整理今日日程与通知要点",
                        onClick = { onSelectStarter("帮我汇总今天的日程和重要通知，精炼投送到镜片上", false) },
                        modifier = Modifier.weight(1f),
                    )
                    StarterSuggestionCard(
                        icon = JarvisIcons.Glasses,
                        title = "设备状态巡检",
                        subtitle = "检查眼镜电量与链路状态",
                        onClick = { onSelectStarter("查看当前眼镜电量、佩戴状态和连接健康度", false) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun StarterSuggestionCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = Jarvis.colors
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier
            .clip(shape)
            .background(colors.surface)
            .border(0.5.dp, colors.hairline, shape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 13.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(icon, null, Modifier.size(18.dp), tint = colors.accent)
        Spacer(Modifier.height(2.dp))
        Text(
            text = title,
            style = Jarvis.type.body.copy(fontSize = 14.5.sp, fontWeight = FontWeight.Medium),
            color = colors.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = subtitle,
            style = Jarvis.type.label.copy(fontSize = 12.sp, lineHeight = 16.sp),
            color = colors.textSecondary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Bespoke concentric Arc-HUD geometric mark drawn natively on Canvas. */
@Composable
private fun JarvisArcBadge(
    size: Dp,
    active: Boolean,
    online: Boolean,
) {
    val colors = Jarvis.colors
    val pulseTransition = rememberInfiniteTransition(label = "arc_pulse")
    val pulse by pulseTransition.animateFloat(
        initialValue = 0.72f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(950, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "arc_alpha",
    )
    val ringColor = when {
        !online -> colors.textTertiary
        active -> colors.accent.copy(alpha = pulse)
        else -> colors.accent
    }
    Canvas(Modifier.size(size)) {
        val stroke = (this.size.minDimension * 0.09f).coerceAtLeast(1.8f)
        val radius = (this.size.minDimension - stroke) / 2f
        drawCircle(
            color = ringColor.copy(alpha = 0.25f),
            radius = radius,
            style = Stroke(width = stroke),
        )
        drawArc(
            color = ringColor,
            startAngle = -50f,
            sweepAngle = 240f,
            useCenter = false,
            style = Stroke(width = stroke, cap = StrokeCap.Round),
        )
        drawCircle(
            color = ringColor,
            radius = this.size.minDimension * 0.17f,
            center = Offset(this.size.width / 2f, this.size.height / 2f),
        )
    }
}

@Composable
private fun PulsingDot(color: Color) {
    val inf = rememberInfiniteTransition(label = "dot_pulse")
    val alpha by inf.animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(750, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "dot_a",
    )
    Box(
        Modifier
            .size(7.dp)
            .clip(CircleShape)
            .background(color.copy(alpha = alpha)),
    )
}

/** 5-bar real-time audio level visualizer driven by actual 16kHz PCM RMS level. */
@Composable
private fun LiveWaveformBars(
    level: Float,
    color: Color,
) {
    val weights = remember { floatArrayOf(0.42f, 0.78f, 1.0f, 0.72f, 0.48f) }
    val clamped = level.coerceIn(0.08f, 1f)
    Row(
        modifier = Modifier.height(18.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.5.dp),
    ) {
        weights.forEach { w ->
            val targetFrac = (0.22f + clamped * w * 0.78f).coerceIn(0.22f, 1f)
            val animFrac by animateFloatAsState(targetFrac, tween(70), label = "wave_bar")
            Box(
                Modifier
                    .width(2.5.dp)
                    .height((18f * animFrac).dp)
                    .clip(RoundedCornerShape(50))
                    .background(color),
            )
        }
    }
}

@Composable
private fun TopBarIconButton(
    icon: ImageVector,
    contentDesc: String,
    highlighted: Boolean,
    badgeDot: Boolean,
    onClick: () -> Unit,
) {
    val colors = Jarvis.colors
    Box(
        Modifier
            .size(38.dp)
            .clip(CircleShape)
            .background(if (highlighted) colors.raised else Color.Transparent)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box {
            Icon(
                imageVector = icon,
                contentDescription = contentDesc,
                modifier = Modifier.size(19.dp),
                tint = if (highlighted) colors.accent else colors.textSecondary,
            )
            if (badgeDot) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(colors.accent),
                )
            }
        }
    }
}

@Composable
private fun QuietIconAction(
    icon: ImageVector,
    label: String,
    tint: Color = Jarvis.colors.textTertiary,
    highlighted: Boolean = false,
    onClick: () -> Unit,
) {
    val colors = Jarvis.colors
    Row(
        Modifier
            .heightIn(min = 34.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (highlighted) colors.accentDim else Color.Transparent)
            .clickable(
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 9.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(icon, label, Modifier.size(15.dp), tint = tint)
        Text(label, style = Jarvis.type.label.copy(fontSize = 12.5.sp), color = tint)
    }
}

@Composable
private fun ChatPhotoThumb(
    filename: String,
    single: Boolean,
    bridge: JarvisBridge,
    onClick: () -> Unit,
) {
    val bitmap by produceState<ImageBitmap?>(null, filename) {
        value = bridge.loadChatPhoto(filename)
    }
    val colors = Jarvis.colors
    val shape = RoundedCornerShape(16.dp)
    Box(
        Modifier
            .size(width = if (single) 136.dp else 100.dp, height = if (single) 172.dp else 128.dp)
            .clip(shape)
            .background(colors.raised)
            .border(0.5.dp, colors.hairline, shape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        val bmp = bitmap
        if (bmp != null) {
            Image(
                bitmap = bmp,
                contentDescription = "对话附图",
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        } else {
            Icon(JarvisIcons.Gallery, null, Modifier.size(20.dp), tint = colors.textTertiary)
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
    LocalBitmapPreviewDialog(bitmap = bitmap, onDismiss = onDismiss)
}

@Composable
private fun LocalBitmapPreviewDialog(
    bitmap: ImageBitmap?,
    onDismiss: () -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.95f))
                .clickable(onClick = onDismiss)
                .padding(16.dp),
            contentAlignment = Alignment.Center,
        ) {
            if (bitmap != null) {
                Image(
                    bitmap = bitmap,
                    contentDescription = "高清预览",
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)),
                    contentScale = ContentScale.Fit,
                )
            } else {
                Text("正在加载高清图像…", style = Jarvis.type.body, color = Jarvis.colors.textSecondary)
            }
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .statusBarsPadding()
                    .padding(8.dp)
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(Jarvis.colors.raised)
                    .clickable(onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) {
                Icon(JarvisIcons.Close, "关闭", Modifier.size(20.dp), tint = Jarvis.colors.textPrimary)
            }
        }
    }
}
