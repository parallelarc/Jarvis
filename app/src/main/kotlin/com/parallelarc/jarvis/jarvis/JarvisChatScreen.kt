package com.parallelarc.jarvis.jarvis

import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import com.parallelarc.jarvis.appString
import com.parallelarc.jarvis.R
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
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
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
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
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
import com.parallelarc.jarvis.core.design.Jarvis
import com.parallelarc.jarvis.settings.ActionPill
import com.parallelarc.jarvis.settings.ConfirmSheet
import com.parallelarc.jarvis.settings.SearchField
import com.parallelarc.jarvis.ui.JarvisIcons
import com.parallelarc.jarvis.ui.copy
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

val JARVIS_BOTTOM_BAR_HEIGHT: Dp = 68.dp

private enum class CopyPart { QUESTION, ANSWER }

@HiltViewModel
class JarvisChatViewModel @Inject constructor(
    val jarvis: JarvisBridge,
) : ViewModel()

/** Keep the reading position, result list and selected context independent across tab changes. */
internal class ChatHistoryState(
    val search: MutableState<String>,
    val all: LazyListState,
    val matches: LazyListState,
    val finding: MutableState<Boolean>,
    val kind: MutableState<HistoryKind>,
    val selected: MutableState<String?>,
    val context: LazyListState,
    val resume: ReplayPosition,
) {
    val searching get() = finding.value || search.value.isNotEmpty() || kind.value != HistoryKind.ALL

    fun leaveSearch() {
        selected.value = null
        search.value = ""
        kind.value = HistoryKind.ALL
        finding.value = false
    }

    fun back() {
        if (selected.value != null) selected.value = null else leaveSearch()
    }
}

@Composable
internal fun rememberChatHistoryState(): ChatHistoryState {
    val search = rememberSaveable { mutableStateOf("") }
    val finding = rememberSaveable { mutableStateOf(false) }
    val kind = rememberSaveable { mutableStateOf(HistoryKind.ALL) }
    val selected = rememberSaveable { mutableStateOf<String?>(null) }
    val all = rememberLazyListState()
    val matches = key(search.value.trim(), kind.value) { rememberLazyListState() }
    val context = rememberLazyListState()
    val resume = remember { ReplayPosition() }
    return remember(all, matches) { ChatHistoryState(search, all, matches, finding, kind, selected, context, resume) }
}

@Composable
internal fun HistorySearchBack(history: ChatHistoryState) {
    val focus = LocalFocusManager.current
    BackHandler(enabled = history.searching) {
        history.back()
        focus.clearFocus()
    }
}

/** Browse the glasses history and explicitly start a fresh conversation. */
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
    val total by bridge.totalMasterTurns.collectAsStateWithLifecycle()
    val limit by bridge.historyLimit.collectAsStateWithLifecycle()
    val failed by bridge.historyRefreshFailed.collectAsStateWithLifecycle()
    val state by bridge.state.collectAsStateWithLifecycle()
    val link by bridge.linkNotice.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val colors = Jarvis.colors
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    val requester = remember { FocusRequester() }
    var focusSearch by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<String?>(null) }
    var copied by remember { mutableStateOf<Pair<String, CopyPart>?>(null) }
    var search by history.search
    var kind by history.kind
    var selected by history.selected
    var replay by remember { mutableStateOf<String?>(null) }
    var resetTarget by remember { mutableStateOf<String?>(null) }
    var resetting by remember { mutableStateOf(false) }
    val locale = LocalConfiguration.current.locales[0]
    val results = remember(turns, search, kind, locale) { filterHistory(turns, search, kind).asReversed() }
    val terms = remember(search) { historyTerms(search) }
    val selectedIndex = results.indexOfFirst { it.turnId == selected }
    val readingMatch = selectedIndex >= 0
    val inResults = history.searching && !readingMatch
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now(zone)
    fun time(turn: JarvisChatTurn) = historyTime(turn.startedAtMs, today, zone)
    fun open(turn: JarvisChatTurn) {
        val index = turns.indexOfFirst { it.turnId == turn.turnId }
        if (index < 0) return
        focus.clearFocus()
        history.context.requestScrollToItem(index)
        selected = turn.turnId
    }
    HistorySearchBack(history)
    resetTarget?.let { expected ->
        ConfirmSheet(
            stringResource(R.string.chat_reset_title),
            stringResource(R.string.chat_reset_detail),
            stringResource(R.string.chat_reset_confirm),
            onConfirm = {
                resetting = true
                scope.launch {
                    try {
                        val result = bridge.resetContext(expected)
                        android.widget.Toast.makeText(context, appString(result.notice), android.widget.Toast.LENGTH_LONG).show()
                    } finally {
                        resetting = false
                    }
                }
            },
            onDismiss = { resetTarget = null },
        )
    }
    LaunchedEffect(bridge) { bridge.refreshHistory() }
    LaunchedEffect(selected, readingMatch) {
        if (selected != null && !readingMatch && turns.isNotEmpty()) selected = null
    }
    LaunchedEffect(copied) {
        if (copied != null) {
            delay(1500)
            copied = null
        }
    }
    preview?.let { name -> FullPhotoDialog(name, bridge) { preview = null } }
    Column(
        Modifier.fillMaxSize().background(colors.canvas).statusBarsPadding()
            .navigationBarsPadding().imePadding().padding(bottom = bottomBarClearance),
    ) {
        when {
            readingMatch -> Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp).heightIn(min = 60.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                QuietIconAction(JarvisIcons.ChevronLeft, stringResource(R.string.chat_results), tint = colors.accent) { selected = null }
                Text(
                    "${selectedIndex + 1} / ${results.size}", Modifier.weight(1f), textAlign = TextAlign.Center,
                    style = Jarvis.type.label, color = colors.textSecondary,
                )
                IconButton(enabled = selectedIndex > 0, onClick = { open(results[selectedIndex - 1]) }) {
                    Icon(JarvisIcons.ChevronDown, stringResource(R.string.chat_previous), Modifier.size(20.dp).rotate(180f),
                        tint = if (selectedIndex > 0) colors.accent else colors.textTertiary)
                }
                IconButton(enabled = selectedIndex < results.lastIndex, onClick = { open(results[selectedIndex + 1]) }) {
                    Icon(JarvisIcons.ChevronDown, stringResource(R.string.chat_next), Modifier.size(20.dp),
                        tint = if (selectedIndex < results.lastIndex) colors.accent else colors.textTertiary)
                }
            }
            inResults -> {
                LaunchedEffect(focusSearch) {
                    if (focusSearch) {
                        requester.requestFocus()
                        focusSearch = false
                    }
                }
                Row(Modifier.padding(start = 16.dp, end = 6.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    SearchField(search, { search = it }, stringResource(R.string.chat_search_hint), Modifier.weight(1f).focusRequester(requester))
                    Text(stringResource(R.string.cancel), Modifier.clickable(role = Role.Button) { focus.clearFocus(); history.leaveSearch() }
                        .padding(12.dp), style = Jarvis.type.body, color = colors.accent)
                }
                HistoryFilters(kind) { kind = it; focus.clearFocus() }
                Row(Modifier.padding(start = 20.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    val status = when {
                        !state.connected -> stringResource(R.string.chat_offline)
                        loading -> stringResource(R.string.chat_syncing)
                        failed -> stringResource(R.string.chat_failed)
                        else -> ""
                    }
                    val counts = pluralStringResource(R.plurals.chat_result_count, results.size, results.size, turns.size)
                    Text(if (status.isEmpty()) counts else "$counts · $status", Modifier.weight(1f).padding(vertical = 4.dp),
                        style = Jarvis.type.label, color = colors.textSecondary)
                    if (total > limit && limit < 200 && state.connected) {
                        Text(if (failed) stringResource(R.string.try_again) else stringResource(R.string.chat_older), style = Jarvis.type.label, color = colors.accent,
                            modifier = Modifier.clickable(enabled = !loading, role = Role.Button) {
                                focus.clearFocus()
                                bridge.refreshHistory(includeEarlier = true)
                            }.padding(10.dp))
                    }
                }
            }
            else -> {
                HistoryHeader(state, turns.size, loading, failed, onSettings, onRefresh = { bridge.refreshHistory() },
                    resetting = resetting, onReset = { resetTarget = state.masterThreadId }) {
                    history.finding.value = true
                    focusSearch = true
                }
                if (link == LinkNotice.STALLED) {
                    Text(stringResource(R.string.link_chat_help), Modifier.padding(horizontal = 18.dp, vertical = 6.dp),
                        style = Jarvis.type.label, color = colors.textSecondary)
                }
            }
        }
        Box(Modifier.fillMaxWidth().weight(1f)) {
            if (turns.isEmpty() || (inResults && results.isEmpty())) {
                Column(Modifier.align(Alignment.Center).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Icon(if (inResults) JarvisIcons.Search else JarvisIcons.Chat, null, Modifier.size(30.dp), colors.textSecondary)
                    Text(when {
                        loading -> stringResource(R.string.chat_loading)
                        inResults && turns.isNotEmpty() -> stringResource(R.string.chat_no_match)
                        !state.connected -> stringResource(R.string.chat_no_cache)
                        failed -> stringResource(R.string.chat_no_sync)
                        else -> stringResource(R.string.chat_empty)
                    }, color = colors.textSecondary, style = Jarvis.type.body, textAlign = TextAlign.Center)
                    if (inResults && results.isEmpty() && turns.isNotEmpty()) {
                        ActionPill(stringResource(R.string.chat_clear_filters), { search = ""; kind = HistoryKind.ALL }, quiet = true)
                    } else if (!loading && (!state.connected || failed)) {
                        ActionPill(if (state.connected) stringResource(R.string.chat_resync) else stringResource(R.string.chat_connection),
                            { if (state.connected) bridge.refreshHistory() else onSettings() }, quiet = true)
                    }
                }
            } else if (inResults) {
                LaunchedEffect(history.matches) {
                    snapshotFlow { history.matches.isScrollInProgress }.collect { if (it) focus.clearFocus() }
                }
                LazyColumn(state = history.matches, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
                    items(results, key = { it.turnId }) { turn ->
                        HistoryResult(turn, terms, time(turn)) { open(turn) }
                    }
                }
            } else {
                val list = if (readingMatch) history.context else history.all
                val showLatest by remember(list) { derivedStateOf { list.firstVisibleItemIndex > 0 || list.firstVisibleItemScrollOffset > 180 } }
                key(readingMatch) {
                    LazyColumn(
                        state = list,
                        reverseLayout = !readingMatch,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(22.dp),
                    ) {
                        items(if (readingMatch) turns else turns.asReversed(), key = { it.turnId }) { turn ->
                            ChatTurnRow(
                                turn = turn,
                                time = time(turn),
                                selected = turn.turnId == selected,
                                terms = if (turn.turnId == selected) terms else emptyList(),
                                bridge = bridge,
                                copied = copied?.takeIf { it.first == turn.turnId }?.second,
                                playing = replay != null && replay == turn.audioName,
                                onReplay = { replay = if (replay == turn.audioName) null else turn.audioName },
                                onOpenPhoto = { preview = it },
                                onCopy = { part ->
                                    copy(context, if (part == CopyPart.QUESTION) turn.displayQuestion else readableAnswer(turn.answer), "Jarvis")
                                    copied = turn.turnId to part
                                },
                            )
                        }
                    }
                }
                if (!readingMatch && showLatest) {
                    Box(Modifier.align(Alignment.BottomEnd).padding(12.dp).size(46.dp).clip(CircleShape)
                        .background(colors.control).border(1.dp, colors.hairline, CircleShape)
                        .clickable(role = Role.Button) { scope.launch { list.animateScrollToItem(0) } },
                        contentAlignment = Alignment.Center) {
                        Icon(JarvisIcons.ArrowDown, stringResource(R.string.chat_latest), Modifier.size(20.dp), tint = colors.accent)
                    }
                }
            }
        }
        replay?.let { name ->
            val turn = turns.firstOrNull { it.audioName == name }
            if (turn != null) HistoryPlayback(turn, bridge, history.resume) { if (replay == name) replay = null }
            else LaunchedEffect(name) { replay = null }
        }
    }
}

@Composable
private fun HistoryHeader(
    state: JarvisState, count: Int, loading: Boolean, failed: Boolean,
    onSettings: () -> Unit, onRefresh: () -> Unit, resetting: Boolean, onReset: () -> Unit, onSearch: () -> Unit,
) {
    val colors = Jarvis.colors
    val status = when {
        !state.connected -> stringResource(R.string.chat_saved)
        loading -> stringResource(R.string.chat_syncing)
        failed -> stringResource(R.string.chat_sync_failed)
        else -> state.connectedMacName.ifBlank { stringResource(R.string.chat_connected) }
    }
    Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 8.dp, top = 8.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.home_place_history), style = Jarvis.type.heading, color = colors.textPrimary)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.size(6.dp).clip(CircleShape).background(
                    if (!state.connected) colors.textTertiary else if (failed && !loading) colors.signal else colors.accent))
                Text(status, Modifier.weight(1f, fill = false), style = Jarvis.type.label,
                    color = colors.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("· " + stringResource(R.string.chat_recent, count), style = Jarvis.type.label, color = colors.textSecondary)
            }
        }
        val canReset = state.connected && state.masterThreadId.isNotBlank() && !resetting
        Text(if (resetting) stringResource(R.string.chat_resetting) else stringResource(R.string.chat_reset),
            modifier = Modifier.clickable(enabled = canReset, role = Role.Button, onClick = onReset)
                .padding(horizontal = 6.dp, vertical = 15.dp),
            style = Jarvis.type.label, color = if (canReset) colors.accent else colors.textTertiary)
        IconButton(onClick = onSearch) {
            Icon(JarvisIcons.Search, stringResource(R.string.chat_search), Modifier.size(23.dp), tint = colors.textPrimary)
        }
        when {
            !state.connected -> QuietIconAction(JarvisIcons.Globe, stringResource(R.string.chat_connection), colors.accent, onClick = onSettings)
            loading -> Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) { PulsingDot(colors.accent) }
            failed -> QuietIconAction(JarvisIcons.Refresh, stringResource(R.string.try_again), colors.accent, onClick = onRefresh)
            else -> IconButton(onClick = onRefresh) {
                Icon(JarvisIcons.Refresh, stringResource(R.string.chat_refresh), Modifier.size(22.dp), tint = colors.textSecondary)
            }
        }
    }
    Box(Modifier.fillMaxWidth().height(0.5.dp).background(colors.hairline))
}

@Composable
private fun HistoryFilters(kind: HistoryKind, select: (HistoryKind) -> Unit) {
    val colors = Jarvis.colors
    Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 4.dp)) {
        HistoryKind.entries.forEach { item ->
            val chosen = kind == item
            Box(Modifier.selectable(chosen, role = Role.Tab, onClick = { select(item) })
                .padding(horizontal = 2.dp, vertical = 7.dp)) {
                Text(stringResource(item.title), style = Jarvis.type.label, color = if (chosen) colors.accent else colors.textSecondary,
                    modifier = Modifier.clip(CircleShape).background(if (chosen) colors.accentDim else colors.raised)
                        .padding(horizontal = 15.dp, vertical = 8.dp))
            }
        }
    }
}

@Composable
private fun HistoryResult(turn: JarvisChatTurn, terms: List<String>, time: String, onClick: () -> Unit) {
    val colors = Jarvis.colors
    val details = remember(turn, LocalConfiguration.current.locales[0]) { (turn.videoLabels + turn.tools.map(::humanizeToolName)).distinct().joinToString(" · ") }
    val summary = if (terms.any { details.contains(it, ignoreCase = true) }) details else readableAnswer(turn.answer).ifBlank { details }
    Column(Modifier.fillMaxWidth().clickable(onClickLabel = stringResource(R.string.chat_context), onClick = onClick)
        .padding(horizontal = 20.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val title = turn.displayQuestion.ifBlank { if (turn.images.isNotEmpty()) stringResource(R.string.chat_photo_question) else stringResource(R.string.chat_jarvis_answer) }
            Text(AnnotatedString(historyExcerpt(title, terms)).markTerms(terms, colors.accent), Modifier.weight(1f),
                maxLines = 2, overflow = TextOverflow.Ellipsis, style = Jarvis.type.body, color = colors.textPrimary)
            if (turn.audioName.isNotBlank()) Icon(JarvisIcons.Mic, stringResource(R.string.chat_contains_audio), Modifier.size(15.dp), tint = colors.textSecondary)
            if (turn.images.isNotEmpty()) Icon(JarvisIcons.Gallery, stringResource(R.string.chat_contains_image), Modifier.size(15.dp), tint = colors.textSecondary)
            Icon(JarvisIcons.Chevron, null, Modifier.size(16.dp), tint = colors.textTertiary)
        }
        if (summary.isNotBlank()) {
            Text(AnnotatedString(historyExcerpt(summary, terms)).markTerms(terms, colors.accent),
                maxLines = 3, overflow = TextOverflow.Ellipsis, style = Jarvis.type.label, color = colors.textSecondary)
        }
        if (time.isNotEmpty()) Text(time, style = Jarvis.type.label, color = colors.textTertiary)
    }
    Box(Modifier.padding(horizontal = 20.dp).fillMaxWidth().height(0.5.dp).background(colors.hairline))
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChatTurnRow(
    turn: JarvisChatTurn,
    time: String,
    selected: Boolean,
    terms: List<String>,
    bridge: JarvisBridge,
    copied: CopyPart?,
    playing: Boolean,
    onReplay: () -> Unit,
    onOpenPhoto: (String) -> Unit,
    onCopy: (CopyPart) -> Unit,
) {
    val colors = Jarvis.colors
    val blocks = remember(turn.answer, turn.streaming) { agentContent(turn.answer, turn.streaming) }
    val otherPhotos = remember(blocks, turn.images) {
        val embedded = blocks.filterIsInstance<AgentBlock.Figure>().mapNotNull { it.attachment(turn.images) }.toSet()
        turn.images.filterNot { it in embedded }
    }
    var toolsExpanded by rememberSaveable(turn.turnId, selected) {
        mutableStateOf(terms.any { term -> turn.tools.any { humanizeToolName(it).contains(term, ignoreCase = true) } })
    }

    Column(Modifier.fillMaxWidth()) {
        if (selected) {
            Text(stringResource(R.string.chat_focus), style = Jarvis.type.label, color = colors.accent,
                modifier = Modifier.align(Alignment.CenterHorizontally).padding(vertical = 8.dp))
        }
        if (turn.displayQuestion.isNotBlank() || turn.images.isNotEmpty() || turn.hasVisualContext || turn.audioName.isNotBlank()) {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
                turn.videoLabels.forEach { label ->
                    Text(label, modifier = Modifier.padding(bottom = 6.dp),
                        style = Jarvis.type.label, color = colors.textSecondary)
                }
                if (otherPhotos.isNotEmpty()) {
                    val single = otherPhotos.size == 1
                    FlowRow(
                        modifier = Modifier.padding(bottom = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        otherPhotos.forEach { img ->
                            key(img.filename, img.exists) {
                                ChatPhotoThumb(img, single, bridge::photoOrNull) { onOpenPhoto(img.filename) }
                            }
                        }
                    }
                } else if (turn.hasVisualContext && turn.images.isEmpty() && turn.videos.isEmpty()) {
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
                        Text(stringResource(R.string.chat_visual), style = Jarvis.type.label.copy(fontSize = 12.sp), color = colors.textSecondary)
                    }
                }

                if (turn.displayQuestion.isNotBlank()) {
                    val bubbleShape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomStart = 20.dp, bottomEnd = 5.dp)
                    Box(
                        Modifier
                            .widthIn(max = 308.dp)
                            .clip(bubbleShape)
                            .background(if (selected) colors.accentDim else colors.raised)
                            .border(0.5.dp, if (selected) colors.accent else colors.hairline, bubbleShape)
                            .padding(horizontal = 15.dp, vertical = 10.5.dp),
                    ) {
                        Text(
                            text = AnnotatedString(turn.displayQuestion).markTerms(terms, colors.accent),
                            style = Jarvis.type.body.copy(fontSize = 15.5.sp, lineHeight = 22.5.sp),
                            color = colors.textPrimary,
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (time.isNotEmpty()) Text(time, style = Jarvis.type.label.copy(fontSize = 12.sp),
                        color = colors.textSecondary, modifier = Modifier.weight(1f, fill = false).padding(end = 6.dp))
                    if (turn.audioName.isNotBlank()) {
                        QuietIconAction(
                            icon = if (playing) JarvisIcons.Stop else JarvisIcons.Play,
                            label = if (playing) stringResource(R.string.chat_stop_replay) else stringResource(R.string.chat_replay),
                            tint = if (playing) colors.accent else colors.textSecondary,
                            onClick = onReplay,
                        )
                    }
                    if (turn.displayQuestion.isNotBlank()) {
                        CopyAction(stringResource(R.string.chat_copy_question), copied == CopyPart.QUESTION) { onCopy(CopyPart.QUESTION) }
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
                    modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp),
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
                        val summary = remember(turn.tools, LocalConfiguration.current.locales[0]) { summarizeToolsLabel(turn.tools) }
                        val chevronRot by animateFloatAsState(if (toolsExpanded) 90f else 0f, tween(160), label = "tool_rot")
                        Row(
                            Modifier.weight(1f).heightIn(min = 44.dp).clickable(role = Role.Button) { toolsExpanded = !toolsExpanded },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = AnnotatedString(summary).markTerms(terms, colors.accent),
                                modifier = Modifier.weight(1f, fill = false),
                                style = Jarvis.type.label.copy(fontSize = 11.5.sp),
                                color = colors.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Icon(
                                imageVector = JarvisIcons.Chevron,
                                contentDescription = if (toolsExpanded) stringResource(R.string.chat_collapse) else stringResource(R.string.chat_expand),
                                modifier = Modifier.size(11.dp).rotate(chevronRot),
                                tint = colors.textTertiary,
                            )
                        }
                    } else {
                        Box(Modifier.weight(1f))
                    }
                    if (!turn.streaming && turn.answer.isNotBlank()) {
                        CopyAction(stringResource(R.string.chat_copy_answer), copied == CopyPart.ANSWER) { onCopy(CopyPart.ANSWER) }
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
                                    text = AnnotatedString(humanizeToolName(rawTool)).markTerms(terms, colors.accent),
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
                            text = activityLabel(turn.activity)?.let { stringResource(it) } ?: turn.activity,
                            style = Jarvis.type.body.copy(fontSize = 14.5.sp),
                            color = colors.textSecondary,
                        )
                    }
                }

                AgentAnswer(blocks, turn.streaming, turn.images, terms, bridge::photoOrNull, onOpenPhoto)
            }
        }
    }
}

@Composable
internal fun AgentAnswer(
    blocks: List<AgentBlock>,
    streaming: Boolean,
    images: List<JarvisChatImage>,
    terms: List<String>,
    loadPhoto: suspend (String) -> ImageBitmap?,
    onOpenPhoto: (String) -> Unit,
) {
    val colors = Jarvis.colors
    Column(Modifier.fillMaxWidth().padding(start = 2.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        blocks.forEachIndexed { index, block ->
            key(block.start) {
                when (block) {
                    is AgentBlock.Prose -> JarvisMarkdownText(
                        block.markdown, streaming && index == blocks.lastIndex,
                        Modifier.fillMaxWidth(), terms,
                    )
                    is AgentBlock.Panel -> AgentPanel(block, terms)
                    is AgentBlock.Figure -> {
                        val image = block.attachment(images)
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (image != null) {
                                ChatPhotoThumb(image, true, loadPhoto, inline = true) { onOpenPhoto(image.filename) }
                            } else {
                                Text(if (streaming) stringResource(R.string.chat_image_sync) else stringResource(R.string.chat_image_missing),
                                    style = Jarvis.type.label, color = colors.textTertiary)
                            }
                            Text(AnnotatedString(block.caption).markTerms(terms, colors.accent),
                                style = Jarvis.type.body, color = colors.textSecondary)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CopyAction(label: String, copied: Boolean, onClick: () -> Unit) {
    IconButton(onClick = onClick) {
        Icon(if (copied) JarvisIcons.Check else JarvisIcons.Copy, if (copied) stringResource(R.string.mcp_copied) else label,
            Modifier.size(17.dp), tint = if (copied) Jarvis.colors.accent else Jarvis.colors.textSecondary)
    }
}

@Composable
private fun JarvisArcBadge(
    size: Dp,
    active: Boolean,
    online: Boolean,
) {
    val colors = Jarvis.colors
    val ringColor = if (active) {
        val pulseTransition = rememberInfiniteTransition(label = "arc_pulse")
        val pulse by pulseTransition.animateFloat(
            initialValue = 0.72f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(950, easing = FastOutSlowInEasing), RepeatMode.Reverse),
            label = "arc_alpha",
        )
        colors.accent.copy(alpha = pulse)
    } else if (online) colors.accent else colors.textTertiary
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

@Composable
private fun QuietIconAction(
    icon: ImageVector,
    label: String,
    tint: Color = Jarvis.colors.textSecondary,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(10.dp))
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
    loadPhoto: suspend (String) -> ImageBitmap?,
    inline: Boolean = false,
    onClick: () -> Unit,
) {
    var loading by remember(image) { mutableStateOf(image.exists) }
    var bitmap by remember(image) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(image) {
        if (image.exists) {
            bitmap = loadPhoto(image.filename)
            loading = false
        }
    }
    val colors = Jarvis.colors
    val shape = RoundedCornerShape(16.dp)
    Box(
        Modifier
            .then(if (inline) Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 300.dp)
                else Modifier.size(width = if (single) 136.dp else 100.dp, height = if (single) 172.dp else 128.dp))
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
                contentDescription = stringResource(R.string.chat_image),
                modifier = if (inline) Modifier.fillMaxWidth() else Modifier.fillMaxSize(),
                contentScale = if (inline) ContentScale.Fit else ContentScale.Crop,
            )
        } else if (!image.exists) {
            Text(stringResource(R.string.chat_image_gone), style = Jarvis.type.label, color = colors.textSecondary)
        } else if (loading) {
            PulsingDot(colors.accent)
        } else {
            Text(stringResource(R.string.chat_tap_retry), style = Jarvis.type.label, color = colors.accent)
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
                    contentDescription = stringResource(R.string.chat_preview),
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)),
                    contentScale = ContentScale.Fit,
                )
            } else if (failed) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text(stringResource(R.string.chat_preview_error), style = Jarvis.type.body, color = Jarvis.colors.textSecondary)
                    ActionPill(stringResource(R.string.try_again), { attempt++ })
                }
            } else {
                Text(stringResource(R.string.chat_preview_loading), style = Jarvis.type.body, color = Jarvis.colors.textSecondary)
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
                Icon(JarvisIcons.Close, stringResource(R.string.close), Modifier.size(20.dp), tint = Jarvis.colors.textPrimary)
            }
        }
    }
}
