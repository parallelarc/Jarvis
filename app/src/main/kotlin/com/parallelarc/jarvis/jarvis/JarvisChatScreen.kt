package com.parallelarc.jarvis.jarvis

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.parallelarc.jarvis.core.design.Jarvis
import com.parallelarc.jarvis.settings.ActionPill
import com.parallelarc.jarvis.settings.SearchField
import com.parallelarc.jarvis.ui.JarvisIcons
import com.parallelarc.jarvis.ui.copy
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

val JARVIS_BOTTOM_BAR_HEIGHT: Dp = 68.dp

internal fun filterHistory(turns: List<JarvisChatTurn>, search: String): List<JarvisChatTurn> {
    val term = search.trim()
    if (term.isEmpty()) return turns
    return turns.filter { it.question.contains(term, ignoreCase = true) || it.answer.contains(term, ignoreCase = true) }
}

private enum class CopyPart { QUESTION, ANSWER }

@HiltViewModel
class JarvisChatViewModel @Inject constructor(
    val jarvis: JarvisBridge,
) : ViewModel()

/** Held above the tab back stack. Filtering never overwrites the unfiltered scroll position. */
internal class ChatHistoryState(
    val search: MutableState<String>,
    val all: LazyListState,
    val matches: LazyListState,
)

@Composable
internal fun rememberChatHistoryState(): ChatHistoryState {
    val search = rememberSaveable { mutableStateOf("") }
    val all = rememberLazyListState()
    val matches = key(search.value.trim()) { rememberLazyListState() }
    return remember(all, matches) { ChatHistoryState(search, all, matches) }
}

@Composable
internal fun HistorySearchBack(history: ChatHistoryState) {
    val focus = LocalFocusManager.current
    BackHandler(enabled = history.search.value.isNotEmpty()) {
        history.search.value = ""
        focus.clearFocus()
    }
}

/** Read-only history of the glasses conversation. */
@Composable
internal fun JarvisChatScreen(
    history: ChatHistoryState,
    onSettings: () -> Unit,
    bottomBarClearance: Dp = JARVIS_BOTTOM_BAR_HEIGHT,
    model: JarvisChatViewModel = hiltViewModel(),
) {
    val bridge = model.jarvis
    val turns by bridge.history.collectAsStateWithLifecycle()
    val loading by bridge.historyLoading.collectAsStateWithLifecycle()
    val failed by bridge.historyRefreshFailed.collectAsStateWithLifecycle()
    val state by bridge.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val colors = Jarvis.colors
    val context = LocalContext.current
    var preview by remember { mutableStateOf<String?>(null) }
    var copied by remember { mutableStateOf<Pair<String, CopyPart>?>(null) }
    var search by history.search
    HistorySearchBack(history)
    var replay by remember { mutableStateOf<String?>(null) }
    val visible = remember(turns, search) { filterHistory(turns, search) }
    val list = if (search.isBlank()) history.all else history.matches
    val status = when {
        loading -> "正在同步"
        !state.connected -> "离线 · 本地记录"
        failed -> "同步失败"
        else -> "Mac 已连接"
    }
    val count = if (search.isBlank()) "近期 ${turns.size} 条" else "匹配 ${visible.size} / ${turns.size} 条"
    LaunchedEffect(bridge) { bridge.refreshHistory() }
    LaunchedEffect(copied) {
        if (copied != null) {
            delay(1500)
            copied = null
        }
    }
    replay?.let { name ->
        HistoryPlayback(name, bridge) { if (replay == name) replay = null }
    }
    preview?.let { name -> FullPhotoDialog(name, bridge) { preview = null } }
    Column(
        Modifier.fillMaxSize().background(colors.canvas).statusBarsPadding()
            .navigationBarsPadding().imePadding().padding(bottom = bottomBarClearance),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 18.dp, end = 8.dp, top = 10.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text("对话记录", style = Jarvis.type.heading, color = colors.textPrimary)
                Text("$status · $count", style = Jarvis.type.label, color = colors.textSecondary)
            }
            if (visible.isNotEmpty() && list.canScrollBackward) {
                QuietIconAction(JarvisIcons.ChevronDown, "最新", tint = colors.accent) {
                    scope.launch { list.animateScrollToItem(0) }
                }
            }
            if (loading) {
                Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) { PulsingDot(colors.accent) }
            } else {
                Box(
                    Modifier.clip(CircleShape).clickable(role = Role.Button) {
                        if (state.connected) bridge.refreshHistory() else onSettings()
                    }
                        .heightIn(min = 48.dp).padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    val action = when {
                        !state.connected -> "连接设置"
                        failed -> "重试"
                        else -> "刷新"
                    }
                    Text(action, style = Jarvis.type.body, color = colors.accent)
                }
            }
        }
        SearchField(search, { search = it }, "搜索近期提问和回答", Modifier.padding(horizontal = 16.dp))
        if (visible.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Text(when {
                    loading -> "正在读取记录…"
                    search.isNotBlank() -> "没有匹配的对话，试试其他关键词"
                    !state.connected -> "暂无本地记录，连接 Mac 后会自动同步"
                    failed -> "暂时无法同步对话，请点右上角重试"
                    else -> "通过眼镜与 Jarvis 对话后，可在这里查看记录"
                }, color = colors.textSecondary, style = Jarvis.type.body)
            }
        } else {
            LazyColumn(
                state = list,
                reverseLayout = true,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp),
            ) {
                items(visible.asReversed(), key = { it.turnId }) { turn ->
                    ChatTurnRow(
                        turn = turn,
                        bridge = bridge,
                        copied = copied?.takeIf { it.first == turn.turnId }?.second,
                        playing = replay != null && replay == turn.audioName,
                        onReplay = { replay = if (replay == turn.audioName) null else turn.audioName },
                        onOpenPhoto = { preview = it },
                        onCopy = { part ->
                            copy(context, if (part == CopyPart.QUESTION) turn.question else turn.answer, "Jarvis")
                            copied = turn.turnId to part
                        },
                    )
                }
            }
        }
    }
}

/** Only a deliberate tap on a saved question can play its original recording on the phone. */
@Composable
private fun HistoryPlayback(name: String, bridge: JarvisBridge, onEnd: () -> Unit) {
    val context = LocalContext.current
    val player = remember(name) { android.media.MediaPlayer() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
        player.setOnPreparedListener(null)
        player.setOnCompletionListener(null)
        player.setOnErrorListener(null)
        player.reset()
        onEnd()
    }
    DisposableEffect(player) {
        onDispose {
            player.setOnPreparedListener(null)
            player.setOnCompletionListener(null)
            player.setOnErrorListener(null)
            player.release()
        }
    }
    LaunchedEffect(player) {
        val recording = bridge.historyRecording(name)
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            onEnd()
            return@LaunchedEffect
        }
        fun failed() {
            android.widget.Toast.makeText(context, "暂时无法回听这段录音", android.widget.Toast.LENGTH_SHORT).show()
            onEnd()
        }
        if (recording == null) {
            failed()
            return@LaunchedEffect
        }
        try {
            player.setOnPreparedListener {
                if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) it.start() else onEnd()
            }
            player.setOnCompletionListener { onEnd() }
            player.setOnErrorListener { _, _, _ -> failed(); true }
            player.setDataSource(recording.absolutePath)
            player.prepareAsync()
        } catch (_: Exception) {
            failed()
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChatTurnRow(
    turn: JarvisChatTurn,
    bridge: JarvisBridge,
    copied: CopyPart?,
    playing: Boolean,
    onReplay: () -> Unit,
    onOpenPhoto: (String) -> Unit,
    onCopy: (CopyPart) -> Unit,
) {
    val colors = Jarvis.colors
    var toolsExpanded by rememberSaveable(turn.turnId) { mutableStateOf(false) }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        if (turn.question.isNotBlank() || turn.images.isNotEmpty() || turn.hasVisualContext || turn.audioName.isNotBlank()) {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
                turn.videoLabels.forEach { label ->
                    Text(label, modifier = Modifier.padding(bottom = 6.dp),
                        style = Jarvis.type.label, color = colors.textSecondary)
                }
                if (turn.images.isNotEmpty()) {
                    val single = turn.images.size == 1
                    FlowRow(
                        modifier = Modifier.padding(bottom = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        turn.images.forEach { img ->
                            key(img.filename, img.exists) {
                                ChatPhotoThumb(img, single, bridge) { onOpenPhoto(img.filename) }
                            }
                        }
                    }
                } else if (turn.hasVisualContext && turn.videoLabels.isEmpty()) {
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
                            .background(colors.raised)
                            .border(0.5.dp, colors.hairline, bubbleShape)
                            .padding(horizontal = 15.dp, vertical = 10.5.dp),
                    ) {
                        Text(
                            text = turn.question,
                            style = Jarvis.type.body.copy(fontSize = 15.5.sp, lineHeight = 22.5.sp),
                            color = colors.textPrimary,
                        )
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (turn.question.isNotBlank()) {
                        CopyAction("复制提问", copied == CopyPart.QUESTION) { onCopy(CopyPart.QUESTION) }
                    }
                    if (turn.audioName.isNotBlank()) {
                        QuietIconAction(
                            icon = if (playing) JarvisIcons.Stop else JarvisIcons.Speaker,
                            label = if (playing) "停止回听" else "回听原声",
                            onClick = onReplay,
                        )
                    }
                }
            }
        }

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
                                contentDescription = if (toolsExpanded) "收起工具详情" else "展开工具详情",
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

                if (!turn.streaming && turn.answer.isNotBlank()) {
                    CopyAction("复制回答", copied == CopyPart.ANSWER) { onCopy(CopyPart.ANSWER) }
                }
            }
        }
    }
}

@Composable
private fun CopyAction(label: String, copied: Boolean, onClick: () -> Unit) {
    QuietIconAction(
        icon = if (copied) JarvisIcons.Check else JarvisIcons.Copy,
        label = if (copied) "已复制" else label,
        tint = if (copied) Jarvis.colors.accent else Jarvis.colors.textSecondary,
        highlighted = copied,
        onClick = onClick,
    )
}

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
private fun QuietIconAction(
    icon: ImageVector,
    label: String,
    tint: Color = Jarvis.colors.textSecondary,
    highlighted: Boolean = false,
    onClick: () -> Unit,
) {
    val colors = Jarvis.colors
    Row(
        Modifier
            .heightIn(min = 48.dp)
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
        Icon(icon, null, Modifier.size(15.dp), tint = tint)
        Text(label, style = Jarvis.type.label.copy(fontSize = 12.5.sp), color = tint)
    }
}

private suspend fun JarvisBridge.photoOrNull(filename: String): ImageBitmap? = try {
    loadChatPhoto(filename)
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
}

@Composable
private fun ChatPhotoThumb(
    image: JarvisChatImage,
    single: Boolean,
    bridge: JarvisBridge,
    onClick: () -> Unit,
) {
    val bitmap by produceState<ImageBitmap?>(null, image) {
        if (image.exists) value = bridge.photoOrNull(image.filename)
    }
    val colors = Jarvis.colors
    val shape = RoundedCornerShape(16.dp)
    Box(
        Modifier
            .size(width = if (single) 136.dp else 100.dp, height = if (single) 172.dp else 128.dp)
            .clip(shape)
            .background(colors.raised)
            .border(0.5.dp, colors.hairline, shape)
            .clickable(enabled = image.exists, onClick = onClick),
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
        } else if (!image.exists) {
            Text("图片已失效", style = Jarvis.type.label, color = colors.textSecondary)
        } else {
            Icon(JarvisIcons.Gallery, "查看图片", Modifier.size(20.dp), tint = colors.textTertiary)
        }
    }
}

@Composable
private fun FullPhotoDialog(
    filename: String,
    bridge: JarvisBridge,
    onDismiss: () -> Unit,
) {
    var attempt by remember(filename) { mutableStateOf(0) }
    var bitmap by remember(filename) { mutableStateOf<ImageBitmap?>(null) }
    var failed by remember(filename) { mutableStateOf(false) }
    LaunchedEffect(filename, attempt) {
        failed = false
        bitmap = bridge.photoOrNull(filename)
        failed = bitmap == null
    }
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
            val photo = bitmap
            if (photo != null) {
                Image(
                    bitmap = photo,
                    contentDescription = "高清预览",
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)),
                    contentScale = ContentScale.Fit,
                )
            } else if (failed) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text("图片加载失败，请检查 Mac 连接", style = Jarvis.type.body, color = Jarvis.colors.textSecondary)
                    ActionPill("重试", { attempt++ })
                }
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
