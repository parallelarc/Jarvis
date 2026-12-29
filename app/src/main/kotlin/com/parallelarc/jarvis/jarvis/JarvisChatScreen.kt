package com.parallelarc.jarvis.jarvis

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
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.parallelarc.jarvis.core.design.Jarvis
import com.parallelarc.jarvis.ui.JarvisIcons
import com.parallelarc.jarvis.ui.copy
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.delay

val JARVIS_BOTTOM_BAR_HEIGHT: Dp = 68.dp

private val USER_BUBBLE_FILL = Color(0xFF162231)
private val USER_BUBBLE_BORDER = Color(0x2464D2FF)

@HiltViewModel
class JarvisChatViewModel @Inject constructor(
    val jarvis: JarvisBridge,
) : ViewModel()

/** Read-only history of the glasses conversation. */
@Composable
fun JarvisChatScreen(
    bottomBarClearance: Dp = JARVIS_BOTTOM_BAR_HEIGHT,
    model: JarvisChatViewModel = hiltViewModel(),
) {
    val bridge = model.jarvis
    val turns by bridge.history.collectAsStateWithLifecycle()
    val loading by bridge.historyLoading.collectAsStateWithLifecycle()
    val colors = Jarvis.colors
    val context = LocalContext.current
    var preview by remember { mutableStateOf<String?>(null) }
    var copied by remember { mutableStateOf<String?>(null) }
    var search by rememberSaveable { mutableStateOf("") }
    var replay by remember { mutableStateOf<String?>(null) }
    val visible = remember(turns, search) {
        turns.filter { it.question.contains(search.trim(), true) || it.answer.contains(search.trim(), true) }
    }
    LaunchedEffect(bridge) { bridge.refreshHistory() }
    LaunchedEffect(copied) {
        if (copied != null) {
            delay(1500)
            copied = null
        }
    }
    replay?.let { name ->
        HistoryPlayback(name, bridge) { replay = null }
    }
    preview?.let { name -> FullPhotoDialog(name, bridge) { preview = null } }
    Column(
        Modifier.fillMaxSize().background(colors.canvas).statusBarsPadding()
            .navigationBarsPadding().imePadding().padding(bottom = bottomBarClearance),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("对话记录", style = Jarvis.type.body.copy(fontSize = 20.sp, fontWeight = FontWeight.Medium),
                color = colors.textPrimary, modifier = Modifier.weight(1f))
            if (loading) PulsingDot(colors.accent)
            else Text("刷新", color = colors.accent, modifier = Modifier.clickable { bridge.refreshHistory() }.padding(10.dp))
        }
        BasicTextField(
            value = search,
            onValueChange = { search = it },
            singleLine = true,
            textStyle = Jarvis.type.body.copy(color = colors.textPrimary),
            cursorBrush = SolidColor(colors.accent),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)
                .background(colors.surface, RoundedCornerShape(14.dp)).padding(12.dp),
            decorationBox = { inner ->
                if (search.isEmpty()) Text("搜索对话记录", color = colors.textTertiary, style = Jarvis.type.body)
                inner()
            },
        )
        if (visible.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(when {
                    loading -> "正在读取记录…"
                    search.isNotBlank() -> "没有匹配的对话"
                    else -> "通过眼镜与 Jarvis 对话后，可在这里查看记录"
                }, color = colors.textSecondary, style = Jarvis.type.body)
            }
        } else {
            LazyColumn(
                reverseLayout = true,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                itemsIndexed(visible.asReversed(), key = { _, it -> it.turnId }) { index, turn ->
                    ChatTurnRow(
                        turn = turn,
                        isLatest = index == 0,
                        bridge = bridge,
                        copied = copied == turn.turnId,
                        playing = replay != null && replay == turn.audioName,
                        onReplay = { replay = if (replay == turn.audioName) null else turn.audioName },
                        onOpenPhoto = { preview = it },
                        onCopy = { text ->
                            copy(context, text, "Jarvis")
                            copied = turn.turnId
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
    DisposableEffect(player) { onDispose { player.release() } }
    LaunchedEffect(player) {
        val recording = bridge.historyRecording(name)
        fun failed() {
            android.widget.Toast.makeText(context, "暂时无法回听这段录音", android.widget.Toast.LENGTH_SHORT).show()
            onEnd()
        }
        if (recording == null) {
            failed()
            return@LaunchedEffect
        }
        try {
            player.setOnPreparedListener { it.start() }
            player.setOnCompletionListener { onEnd() }
            player.setOnErrorListener { _, _, _ -> failed(); true }
            player.setDataSource(recording.absolutePath)
            player.prepareAsync()
        } catch (_: Exception) {
            failed()
        }
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
private fun ChatTurnRow(
    turn: JarvisChatTurn,
    isLatest: Boolean,
    bridge: JarvisBridge,
    copied: Boolean,
    playing: Boolean,
    onReplay: () -> Unit,
    onOpenPhoto: (String) -> Unit,
    onCopy: (String) -> Unit,
) {
    val colors = Jarvis.colors
    var toolsExpanded by rememberSaveable(turn.turnId) { mutableStateOf(false) }
    var showUserMenu by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        if (turn.question.isNotBlank() || turn.images.isNotEmpty() || turn.hasVisualContext) {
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
                            ChatPhotoThumb(
                                filename = img.filename,
                                single = single,
                                bridge = bridge,
                                onClick = { if (img.exists) onOpenPhoto(img.filename) },
                            )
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
                        }
                    }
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
                    }
                }
            }
        }
    }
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
