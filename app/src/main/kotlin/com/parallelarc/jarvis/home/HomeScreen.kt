package com.parallelarc.jarvis.home

import android.Manifest
import android.content.Context
import android.provider.ContactsContract
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.parallelarc.jarvis.R
import com.parallelarc.jarvis.band.BandLink
import com.parallelarc.jarvis.band.Bands
import com.parallelarc.jarvis.connection.GlassesService
import com.parallelarc.jarvis.core.connection.GlassesConnection
import com.parallelarc.jarvis.core.connection.hasCamera
import com.parallelarc.jarvis.core.connection.isDisplayBuild
import com.parallelarc.jarvis.core.connection.isDisplayProduct
import com.parallelarc.jarvis.core.connection.productId
import com.parallelarc.jarvis.core.design.Jarvis
import com.parallelarc.jarvis.core.identity.IdentityStore
import com.parallelarc.jarvis.core.media.Albums
import com.parallelarc.jarvis.core.media.Capture
import com.parallelarc.jarvis.core.media.LiveStream
import com.parallelarc.jarvis.core.media.MediaImport
import com.parallelarc.jarvis.core.session.LinkState
import com.parallelarc.jarvis.core.transport.LeKeeper
import com.parallelarc.jarvis.display.DisplayShelf
import com.parallelarc.jarvis.display.DisplayTool
import com.parallelarc.jarvis.gallery.rememberImportGate
import com.parallelarc.jarvis.jarvis.JARVIS_BOTTOM_BAR_HEIGHT
import com.parallelarc.jarvis.jarvis.JarvisBridge
import com.parallelarc.jarvis.jarvis.JarvisHomeCard
import com.parallelarc.jarvis.pairs.Looks
import com.parallelarc.jarvis.settings.ActionPill
import com.parallelarc.jarvis.settings.Need
import com.parallelarc.jarvis.settings.TextSheet
import com.parallelarc.jarvis.settings.openAppPage
import com.parallelarc.jarvis.stage.Choreography
import com.parallelarc.jarvis.stage.HOME_STRIP
import com.parallelarc.jarvis.stage.HOME_STRIP_SCALE
import com.parallelarc.jarvis.stage.LocalStage
import com.parallelarc.jarvis.stage.Mood
import com.parallelarc.jarvis.stage.SHEET_RADIUS
import com.parallelarc.jarvis.stage.STAGE_ASPECT
import com.parallelarc.jarvis.stage.StageDebug
import com.parallelarc.jarvis.stage.StageLight
import com.parallelarc.jarvis.stage.closedOf
import com.parallelarc.jarvis.stage.liveliness
import com.parallelarc.jarvis.stage.lookOf
import com.parallelarc.jarvis.stage.modelled
import com.parallelarc.jarvis.stage.moodOf
import com.parallelarc.jarvis.stage.sheetShape
import com.parallelarc.jarvis.stage.stageSpot
import com.parallelarc.jarvis.stage.turnsThePair
import com.parallelarc.jarvis.stage.variantsOf
import com.parallelarc.jarvis.ui.allows
import com.parallelarc.jarvis.ui.rememberHaptics
import com.parallelarc.jarvis.ui.rememberTrailingFold
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** An import as the home shows it: what was waiting when it began, how far it is, and the wait for Bluetooth after. */
data class ImportView(val set: List<Capture> = emptyList(), val progress: Float = 0f, val finished: Boolean = false, val settling: Boolean = false)

@HiltViewModel
class HomeViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val albums: Albums,
    private val store: IdentityStore,
    val connection: GlassesConnection,
    val live: LiveStream,
    val media: MediaImport,
    keeper: LeKeeper,
    val looks: Looks,
    val lastSeen: LastSeen,
    val band: BandLink,
    val bands: Bands,
    val jarvis: JarvisBridge,
) : ViewModel() {
    /** The LE link is up: the glasses are right here, whatever RFCOMM says. */
    val nearby = keeper.connected
    private val _paired = MutableStateFlow<Boolean?>(null)
    /** Null until the store has been read. */
    val paired: StateFlow<Boolean?> = _paired.asStateFlow()
    val shots = MutableStateFlow<List<PhoneShot>>(emptyList())
    val firstName = MutableStateFlow<String?>(null)
    val importView = MutableStateFlow(ImportView())

    init {
        viewModelScope.launch {
            connection.state.map { it.target != null }.distinctUntilChanged().collect { hasTarget ->
                if (hasTarget) _paired.value = true else refreshPaired()
            }
        }
        // Whatever is saved shows up here as soon as it lands.
        viewModelScope.launch { media.saved.collect { shots.value = recentShots(context, albums) } }
        viewModelScope.launch {
            var imported = false
            media.importing.collectLatest { on ->
                if (on) {
                    imported = true
                    val set = media.fresh.value
                    val total = set.size.coerceAtLeast(1)
                    importView.value = ImportView(set)
                    // Done captures plus the share of the one in flight, never going back.
                    combine(media.fresh, media.transfers) { fresh, transfers ->
                        val size = transfers.sumOf { it.size }
                        val file = if (size > 0) transfers.sumOf { it.received }.toFloat() / size else 0f
                        (((total - fresh.size).coerceIn(0, total) + file) / total).coerceIn(0f, 1f)
                    }.first { p ->
                        importView.update { it.copy(progress = maxOf(it.progress, p)) }
                        importView.value.progress >= 1f
                    }
                    delay(DONE_HOLD_MS)
                    importView.update { it.copy(finished = true) }
                } else if (imported) {
                    // Importing drops Bluetooth on purpose: until it is back the glasses still count as here.
                    importView.update { it.copy(progress = 0f, finished = false, settling = true) }
                    withTimeoutOrNull(SETTLE_MS) { connection.state.first { it.link == LinkState.READY } }
                    importView.update { it.copy(settling = false) }
                }
            }
        }
    }

    private suspend fun refreshPaired() {
        _paired.value = withContext(Dispatchers.IO) { runCatching { store.chosen() != null }.getOrDefault(false) }
    }

    fun refresh() {
        viewModelScope.launch { shots.value = recentShots(context, albums) }
        viewModelScope.launch { firstName.value = ownerFirstName(context) }
        viewModelScope.launch { refreshPaired() }
    }
}

/** How long after an import or a Live the glasses count as here while Bluetooth comes back. */
private const val SETTLE_MS = 25_000L
/** Held at 100% this long, the import is done as far as anyone looking can tell, relinked or not. */
private const val DONE_HOLD_MS = 2_000L

/** The phone owner's own contact card, first word of the name; null without one or without the permission. */
suspend fun ownerFirstName(context: Context): String? = withContext(Dispatchers.IO) {
    if (!context.allows(Manifest.permission.READ_CONTACTS)) return@withContext null
    runCatching {
        context.contentResolver.query(
            ContactsContract.Profile.CONTENT_URI, arrayOf(ContactsContract.Profile.DISPLAY_NAME_PRIMARY), null, null, null,
        )?.use { c -> if (c.moveToFirst()) c.getString(0)?.trim()?.substringBefore(' ')?.takeIf { it.isNotEmpty() } else null }
    }.getOrNull()
}

/** What the home reads coming back to it, set by the screens it opened. */
class HomeReturn {
    /** The home has played its entrance in this process; coming back to it plays nothing. */
    var entered = false
    /** The Live view left the pair where the open home has it: the home comes back scrolled to the top. */
    var toTop = false
    /** A Live stream has just closed: the home counts the glasses as here while Bluetooth comes back. */
    var fromLive = false
}

/** The single paired glasses under their light, held at the top while the feed scrolls beneath them. */
@Composable
fun HomeScreen(
    returning: HomeReturn,
    onSetUp: () -> Unit,
    onChangeOwner: (address: String?) -> Unit,
    onMedia: () -> Unit,
    onLive: () -> Unit,
    onDisplayTool: (DisplayTool) -> Unit = {},
    model: HomeViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val state by model.connection.state.collectAsStateWithLifecycle()
    val running by model.connection.running.collectAsStateWithLifecycle()
    val live by model.live.running.collectAsStateWithLifecycle()
    val captures by model.media.captures.collectAsStateWithLifecycle()
    val previews by model.media.previews.collectAsStateWithLifecycle()
    val importing by model.media.importing.collectAsStateWithLifecycle()
    val problem by model.media.problem.collectAsStateWithLifecycle()
    val overBluetooth by model.media.overBluetooth.collectAsStateWithLifecycle()
    val shots by model.shots.collectAsStateWithLifecycle()
    val lastBattery by model.lastSeen.battery.collectAsStateWithLifecycle()
    val firstName by model.firstName.collectAsStateWithLifecycle()
    val lastPosture by model.lastSeen.posture.collectAsStateWithLifecycle()
    val nearby by model.nearby.collectAsStateWithLifecycle()
    val paired by model.paired.collectAsStateWithLifecycle()
    val seen by model.lastSeen.seen.collectAsStateWithLifecycle()
    val pictures by model.looks.pictures.collectAsStateWithLifecycle()
    val current by model.connection.pair.collectAsStateWithLifecycle()
    val selectedProduct by model.lastSeen.product.collectAsStateWithLifecycle()
    val band by model.band.state.collectAsStateWithLifecycle()
    val bands by model.bands.all.collectAsStateWithLifecycle()
    val serial = state.target?.serial ?: state.info?.serial ?: current
    val ours = band.takeIf { b -> b.battery != null && bands.any { it.serial == b.serial && it.glasses == serial } }
    val currentSeen = serial?.let(seen::get)
    val lastFacts = currentSeen?.facts ?: GlassesFacts()
    var renaming by remember { mutableStateOf<String?>(null) }
    val forced by StageDebug.mood.collectAsStateWithLifecycle()
    val variant by StageDebug.variant.collectAsStateWithLifecycle()
    val haptics = rememberHaptics()
    val stage = LocalStage.current
    // Only the launch gets an entrance: coming back from another screen, the home is simply there as it was.
    val firstVisit = remember { !returning.entered }
    LaunchedEffect(Unit) { returning.entered = true }
    val entrance = rememberEntrance(firstVisit)

    var allowed by remember { mutableStateOf(context.allows(Manifest.permission.BLUETOOTH_CONNECT)) }
    val activity = LocalActivity.current
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        allowed = context.allows(Manifest.permission.BLUETOOTH_CONNECT)
        // Refused for good, Android asks no more: Jarvis's own page is the way left.
        val connect = Manifest.permission.BLUETOOTH_CONNECT
        if (!allowed && result[connect] == false && activity?.shouldShowRequestPermissionRationale(connect) == false) openAppPage(context)
    }
    LifecycleResumeEffect(Unit) {
        allowed = context.allows(Manifest.permission.BLUETOOTH_CONNECT)
        model.refresh()
        onPauseOrDispose { }
    }
    // The glasses push their battery only when the percentage moves, so the home in view asks for it every minute.
    val ready = state.link == LinkState.READY
    val scope = rememberCoroutineScope()
    LifecycleResumeEffect(ready) {
        val job = if (ready) scope.launch {
            while (true) {
                model.connection.refreshDeviceState()
                delay(REFRESH_MS)
            }
        } else null
        onPauseOrDispose { job?.cancel() }
    }
    // Reach the glasses as soon as there are glasses to reach.
    LaunchedEffect(allowed, paired, running) {
        if (allowed && paired == true && !running && !GlassesService.stoppedByUser) GlassesService.start(context)
    }
    // Disconnected by hand: the pill offers Connect.
    val disconnected = allowed && paired == true && !running && GlassesService.stoppedByUser

    val fresh by model.media.fresh.collectAsStateWithLifecycle()
    val imp by model.importView.collectAsStateWithLifecycle()
    var leaving by remember { mutableStateOf(false) }
    val transferring = importing && !imp.finished
    // The waiting page stays while there is something to import; before it goes it slides out of sight.
    val wantsWaiting = transferring || (!importing && fresh.isNotEmpty())
    var hadWaiting by remember { mutableStateOf(wantsWaiting) }
    LaunchedEffect(wantsWaiting) {
        if (hadWaiting && !wantsWaiting) leaving = true
        hadWaiting = wantsWaiting
    }
    val gate = rememberImportGate()
    val onImport = { haptics.toggle(); gate { model.media.importAllNew() } }

    // Sticky: the session clears its failure at every retry, so only a ready link clears this.
    var unanswered by remember { mutableStateOf(false) }
    LaunchedEffect(state.link, state.failure) {
        if (state.link == LinkState.READY) unanswered = false
        else if (state.failure != null || state.link == LinkState.LOST) unanswered = true
    }
    // The Live view pauses Bluetooth too; until it is back the glasses are as present as they were on Wi-Fi.
    val backFromLive = remember { returning.fromLive.also { returning.fromLive = false } }
    var liveSettling by remember { mutableStateOf(backFromLive) }
    var wasLive by remember { mutableStateOf(live || backFromLive) }
    LaunchedEffect(live) {
        if (wasLive && !live) {
            liveSettling = true
            withTimeoutOrNull(SETTLE_MS) { model.connection.state.first { it.link == LinkState.READY } }
            liveSettling = false
        }
        wasLive = live
    }
    val mood = forced ?: when {
        paired == false -> Mood.ABSENT
        transferring -> Mood.IMPORTING
        live && state.link != LinkState.READY -> Mood.RECORDING
        (importing || imp.settling || liveSettling) && state.link != LinkState.READY -> Mood.CONNECTED
        disconnected -> restingMood(lastPosture, nearby)
        // Once a try goes unanswered, the home keeps one word, from how the glasses were when they went quiet.
        state.link != LinkState.READY && state.target != null && unanswered -> restingMood(lastPosture, nearby)
        else -> moodOf(state, live)
    }
    val colors = Jarvis.colors
    // At launch the light comes up from dark.
    LaunchedEffect(stage) { if (firstVisit) stage.light.dark() }
    StageLight(lookOf(mood, colors))
    val look by model.looks.look.collectAsStateWithLifecycle()
    // The model is a Wayfarer: another frame shows as Meta pictures it, once Meta has.
    val picture = serial?.takeIf { !modelled(look) }?.let(pictures::get)
    SideEffect {
        stage.pose.variants = variant?.let(::listOf) ?: variantsOf(look)
        stage.picture = picture
        stage.mood = mood
        stage.lastFolded = lastPosture.folded
    }
    Choreography(state, mood, stage.light, stage.pose, haptics::connected, haptics::shutter)

    val list = rememberLazyListState()
    LaunchedEffect(Unit) {
        if (returning.toTop) {
            returning.toTop = false
            list.requestScrollToItem(0)
        }
    }
    val density = LocalDensity.current
    // The pair is the one stage's, under this screen: the home leaves it a hole at the top and says where it goes.
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val stageHeight = maxWidth / STAGE_ASPECT
        val top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
        val strip = top + HOME_STRIP
        val fullPx = with(density) { stageHeight.toPx() }
        val stripPx = with(density) { strip.toPx() }
        val topPx = with(density) { top.toPx() }
        val screenPx = with(density) { maxHeight.toPx() }
        // How folded the stage is: it trails the feed and settles after it.
        val fold by rememberTrailingFold(fullPx - stripPx) {
            if (list.firstVisibleItemIndex == 0) list.firstVisibleItemScrollOffset.toFloat() else fullPx
        }
        // Folded, the pair sits small in the middle of the strip, clear of the camera cut-out; at launch it fades in.
        val spot = stageSpot(
            closed = closedOf(state, mood, lastPosture.folded),
            liveliness = liveliness(mood),
        ) {
            folding(fullPx, stripPx, fold, HOME_STRIP_SCALE, topPx + (stripPx - topPx) / 2)
            alpha = entranceAlpha(entrance, STAGE_FADE_FROM_MS, STAGE_FADE_MS)
        }
        val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        val sheetTop = remember {
            derivedStateOf {
                list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == "stage" }?.let { (it.offset + it.size).toFloat() } ?: Float.NEGATIVE_INFINITY
            }
        }
        LazyColumn(
            state = list,
            // The sheet: its rounded top rides on the cards up to the stage, then docks under the stage's edge.
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    val restTop = maxOf(sheetTop.value, fullPx - fold * (fullPx - stripPx))
                    // Down while another screen has the pair, coming up as it comes back here.
                    translationY = (1f - stage.shown(spot)) * (screenPx - restTop)
                    clip = true
                    shape = sheetShape(restTop, SHEET_RADIUS.toPx())
                }
                .drawBehind { drawRect(colors.surface) },
            contentPadding = PaddingValues(bottom = bottom + JARVIS_BOTTOM_BAR_HEIGHT + 24.dp),
        ) {
            // The open stage's room as the first item, so the feed moves only with the finger, never with the fold.
            item(key = "stage") { Spacer(Modifier.fillMaxWidth().height(stageHeight)) }
            // At rest the moments and the four numbers fill the screen under the stage; the rest of the feed waits below.
            val memories = moments(shots)
            val waitingPage: (@Composable (Modifier) -> Unit)? = if (wantsWaiting || leaving) {
                { m ->
                    val waiting = if (importing || leaving) imp.set else fresh
                    WaitingCard(waiting, previews, transferring || leaving, if (leaving) 1f else imp.progress, onImport, m, problem, overBluetooth, ready)
                }
            } else null
            item(key = "jarvis_talk") { JarvisHomeCard(model.jarvis, ready) }
            item(key = "hero") {
                val here = (ready && state.device != null) || importing
                val lastCapture = listOfNotNull(shots.firstOrNull()?.takenAt, captures.mapNotNull { it.takenAtMillis }.maxOrNull()).maxOrNull()
                val pages = memories.isNotEmpty() || waitingPage != null
                // With no moments yet, the first waiting page grows the block to the screen; the last one going shrinks it back.
                Column(
                    Modifier
                        .fillMaxWidth()
                        .animateContentSize(spring(dampingRatio = 0.9f, stiffness = 220f))
                        .then(if (pages) Modifier.height(maxHeight - stageHeight) else Modifier),
                ) {
                    AnimatedVisibility(
                        visible = pages,
                        modifier = Modifier.weight(1f, fill = false),
                        enter = fadeIn(tween(420, delayMillis = 120)) + expandVertically(spring(dampingRatio = 0.9f, stiffness = 220f)),
                        exit = fadeOut(tween(200)) + shrinkVertically(spring(dampingRatio = 0.9f, stiffness = 220f)),
                    ) {
                        Memories(
                            memories, onMedia, Modifier.fillMaxSize().padding(top = GAP).appear(entrance, 1), waitingPage,
                            waitingCount = fresh.size, leaving = leaving, onLeft = { leaving = false },
                        )
                    }
                    // Nothing to describe with no pair set up.
                    AnimatedVisibility(
                        visible = paired != false,
                        enter = fadeIn(tween(220)) + expandVertically(spring(dampingRatio = 0.9f, stiffness = 220f)),
                        exit = fadeOut(tween(160)) + shrinkVertically(spring(dampingRatio = 0.9f, stiffness = 220f)),
                    ) {
                        Facts(lastFacts, live = here, lastCapture = lastCapture, modifier = Modifier.padding(top = GAP).appear(entrance, 2))
                    }
                    Spacer(Modifier.height(FOOT))
                }
            }
            // The Display's tools, for a Display: known by its build while connected, by what it last said while away.
            if (isDisplayBuild(state.info?.build) || isDisplayProduct(selectedProduct)) {
                item(key = "display") { DisplayShelf(onDisplayTool, Modifier.padding(top = 4.dp, bottom = 8.dp).appear(entrance, 4)) }
            }
            item(key = "places") {
                val camera = hasCamera(productId(state.info?.build) ?: selectedProduct)
                Places(onMedia, onLive, Modifier.appear(entrance, 5), camera = camera)
            }
        }

        // Where the stage is: the feed's room above the sheet, where a drag scrolls the feed or turns the pair.
        Box(
            Modifier
                .fillMaxWidth()
                .layout { measurable, constraints ->
                    val h = (fullPx - fold * (fullPx - stripPx)).toInt()
                    val placeable = measurable.measure(constraints.copy(minHeight = h, maxHeight = h))
                    layout(placeable.width, h) { placeable.place(0, 0) }
                }
                .scrollable(list, Orientation.Vertical, reverseDirection = true)
                .turnsThePair { haptics.tick(0.35f) },
        ) {
            val fade = Modifier.graphicsLayer { alpha = (1f - (fold * 2.5f).coerceIn(0f, 1f)) * stage.shown(spot) }
            Column(Modifier.align(Alignment.TopStart).statusBarsPadding().padding(horizontal = 24.dp, vertical = 12.dp).then(fade).appear(entrance, 0)) {
                Greeting(firstName)
                if (serial != null && paired != false) {
                    PairName(pairName(currentSeen, look), { renaming = serial }, Modifier.padding(top = 2.dp))
                }
            }
            Column(
                Modifier.align(Alignment.BottomCenter).padding(bottom = 26.dp).then(fade).appear(entrance, 0),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (disconnected) {
                    ActionPill(stringResource(R.string.glasses_connect), {
                        haptics.toggle()
                        GlassesService.start(context)
                    })
                } else {
                    StatusPill(
                        state, mood, lastBattery, paired = paired, allowed = allowed,
                        onAllow = { ask.launch(Need.NEARBY.ask(context)) }, onSetUp = onSetUp, onChangeOwner = onChangeOwner,
                        band = state.device?.bandBattery ?: ours?.battery,
                        bandCharging = state.device?.bandCharging ?: (ours?.charging == true),
                    )
                }
            }
            renaming?.let { targetSerial ->
                TextSheet(
                    stringResource(R.string.glasses_name), seen[targetSerial]?.name.orEmpty(),
                    onSave = { model.lastSeen.rename(targetSerial, it.trim()) },
                    onDismiss = { renaming = null },
                    hint = pairName(null, look),
                    valid = { it.isNotBlank() },
                    filter = { it.take(LastSeen.NAME_MAX) },
                )
            }
        }
    }
}

private const val STAGE_FADE_FROM_MS = 60f
private const val STAGE_FADE_MS = 900f
/** Space between blocks on the sheet. */
private val GAP = 16.dp
/** The air under the four numbers when they close the screen. */
private val FOOT = 20.dp
private const val REFRESH_MS = 60_000L
