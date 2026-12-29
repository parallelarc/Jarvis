package com.parallelarc.jarvis.settings

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation3.runtime.NavKey
import com.parallelarc.jarvis.AboutKey
import com.parallelarc.jarvis.AdvancedKey
import com.parallelarc.jarvis.AppsKey
import com.parallelarc.jarvis.AssistantSettingsKey
import com.parallelarc.jarvis.BackupKey
import com.parallelarc.jarvis.BuildConfig
import com.parallelarc.jarvis.DeviceKey
import com.parallelarc.jarvis.EventLogKey
import com.parallelarc.jarvis.FlagsKey
import com.parallelarc.jarvis.AccountsKey
import com.parallelarc.jarvis.GlassesKey
import com.parallelarc.jarvis.WifiNetworksKey
import com.parallelarc.jarvis.LanguageKey
import com.parallelarc.jarvis.LiveSettingsKey
import com.parallelarc.jarvis.OnboardingKey
import com.parallelarc.jarvis.NotifyAppsKey
import com.parallelarc.jarvis.PhoneAccessKey
import com.parallelarc.jarvis.R
import com.parallelarc.jarvis.SettingsGroupKey
import com.parallelarc.jarvis.TopicKey
import com.parallelarc.jarvis.connection.GLASSES_CAMERA_KEYS
import com.parallelarc.jarvis.connection.WebApps
import com.parallelarc.jarvis.core.assistant.AssistantConfig
import com.parallelarc.jarvis.core.assistant.AssistantConfigStore
import com.parallelarc.jarvis.core.assistant.Hearing
import com.parallelarc.jarvis.core.assistant.TtsPath
import com.parallelarc.jarvis.core.connection.GlassesConnection
import com.parallelarc.jarvis.core.connection.isDisplayProduct
import com.parallelarc.jarvis.core.design.Jarvis
import com.parallelarc.jarvis.core.media.Albums
import com.parallelarc.jarvis.core.media.LiveSettingsStore
import com.parallelarc.jarvis.core.media.MediaImport
import com.parallelarc.jarvis.core.settings.Control
import com.parallelarc.jarvis.core.settings.GlassesSettings
import com.parallelarc.jarvis.core.settings.SettingsState
import com.parallelarc.jarvis.core.settings.asBool
import com.parallelarc.jarvis.core.settings.offeredOn
import com.parallelarc.jarvis.features.Feature
import com.parallelarc.jarvis.features.Features
import com.parallelarc.jarvis.features.Standing
import com.parallelarc.jarvis.features.featureFace
import com.parallelarc.jarvis.gallery.ImportChoice
import com.parallelarc.jarvis.gallery.placesAllowed
import com.parallelarc.jarvis.gallery.title
import com.parallelarc.jarvis.home.LastSeen
import com.parallelarc.jarvis.home.StatusPill
import com.parallelarc.jarvis.jarvis.JARVIS_BOTTOM_BAR_HEIGHT
import com.parallelarc.jarvis.jarvis.JarvisBridge
import com.parallelarc.jarvis.jarvis.connectionMode
import com.parallelarc.jarvis.language.VOICE_KEY
import com.parallelarc.jarvis.language.languageOfVoice
import com.parallelarc.jarvis.language.voiceLanguageName
import com.parallelarc.jarvis.media.spanWords
import com.parallelarc.jarvis.notify.NotifyApps
import com.parallelarc.jarvis.notify.NotifyChoice
import com.parallelarc.jarvis.outside.DeveloperMode
import com.parallelarc.jarvis.outside.KitGrants
import com.parallelarc.jarvis.outside.KitNetwork
import com.parallelarc.jarvis.outside.NetworkClients
import com.parallelarc.jarvis.pairs.Looks
import com.parallelarc.jarvis.stage.Choreography
import com.parallelarc.jarvis.stage.LocalStage
import com.parallelarc.jarvis.stage.ProfileStage
import com.parallelarc.jarvis.stage.SHEET_RADIUS
import com.parallelarc.jarvis.stage.STAGE_ASPECT
import com.parallelarc.jarvis.stage.StageDebug
import com.parallelarc.jarvis.stage.closedOf
import com.parallelarc.jarvis.stage.modelled
import com.parallelarc.jarvis.stage.moodAway
import com.parallelarc.jarvis.stage.sheetShape
import com.parallelarc.jarvis.stage.variantsOf
import com.parallelarc.jarvis.ui.JarvisIcons
import com.parallelarc.jarvis.ui.rememberTrailingFold
import com.parallelarc.jarvis.ui.lineLimit
import com.parallelarc.jarvis.update.Updates
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import javax.inject.Inject
import kotlin.math.roundToInt

@HiltViewModel
class SettingsViewModel @Inject constructor(
    val settings: GlassesSettings,
    val connection: GlassesConnection,
    val importChoice: ImportChoice,
    val albums: Albums,
    val notifyChoice: NotifyChoice,
    val apps: NotifyApps,
    val assistant: AssistantConfigStore,
    val live: LiveSettingsStore,
    val pins: Pins,
    val toggles: JarvisToggles,
    val backups: Backups,
    val updates: Updates,
    val features: Features,
    val lastSeen: LastSeen,
    val looks: Looks,
    val hearing: Hearing,
    val developer: DeveloperMode,
    val kitGrants: KitGrants,
    val networkClients: NetworkClients,
    val kitNetwork: KitNetwork,
    val media: MediaImport,
    val webApps: WebApps,
    val jarvis: JarvisBridge,
) : ViewModel()

/** Settings & My Profile (Tab 3): the lit pair on the stage, personal profile card, search, pinned tiles and topics. */
@Composable
fun SettingsScreen(
    open: (NavKey) -> Unit,
    model: SettingsViewModel = hiltViewModel(),
) = SettingsHost(stage = LocalStage.current) {
    val glasses by model.connection.state.collectAsStateWithLifecycle()
    val state by model.settings.state.collectAsStateWithLifecycle()
    // So the pair's pages stay while it is away.
    val product = rememberProduct(model.settings, model.lastSeen)
    var query by rememberSaveable { mutableStateOf("") }
    val hits = if (query.isBlank()) null else searchHits(query, model, state, product)
    val list = rememberLazyListState()
    val focus = LocalFocusManager.current
    val stage = LocalStage.current
    val host = LocalHost.current
    val colors = Jarvis.colors
    val forced by StageDebug.mood.collectAsStateWithLifecycle()
    val mood = forced ?: moodAway(glasses, live = false, last = stage.mood)
    val posture by model.lastSeen.posture.collectAsStateWithLifecycle()
    val look by model.looks.look.collectAsStateWithLifecycle()
    val variant by StageDebug.variant.collectAsStateWithLifecycle()
    val pictures by model.looks.pictures.collectAsStateWithLifecycle()
    val current by model.connection.pair.collectAsStateWithLifecycle()
    val serial = glasses.target?.serial ?: glasses.info?.serial ?: current
    val picture = serial?.takeIf { !modelled(look) }?.let(pictures::get)
    SideEffect { stage.pose.variants = variant?.let(::listOf) ?: variantsOf(look) }
    Choreography(glasses, mood, stage.light, stage.pose, onConnected = host.haptics::connected, onShutter = host.haptics::shutter)

    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val stageHeight = maxWidth / STAGE_ASPECT
        val top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
        val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        val strip = top + BAR + STRIP + STRIP_GAP
        val fullPx = with(density) { stageHeight.toPx() }
        val stripPx = with(density) { strip.toPx() }
        val barPx = with(density) { (top + BAR).toPx() }
        val pairPx = with(density) { STRIP.toPx() }
        val scrollFold by rememberTrailingFold(fullPx - stripPx) {
            if (list.firstVisibleItemIndex == 0) list.firstVisibleItemScrollOffset.toFloat() else fullPx
        }
        LaunchedEffect(query.isNotBlank(), fullPx, stripPx) {
            if (query.isNotBlank()) list.scrollToItem(0, (fullPx - stripPx).toInt().coerceAtLeast(0))
        }
        fun restHeight() = fullPx - scrollFold * (fullPx - stripPx)
        val sheetTop = remember {
            derivedStateOf {
                list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == "stage" }?.let { (it.offset + it.size).toFloat() } ?: Float.NEGATIVE_INFINITY
            }
        }

        LazyColumn(
            state = list,
            modifier = Modifier
                .fillMaxSize()
                .imePadding()
                .graphicsLayer {
                    val restTop = maxOf(sheetTop.value, restHeight())
                    clip = true
                    shape = sheetShape(restTop, SHEET_RADIUS.toPx())
                }
                .drawBehind { drawRect(colors.surface) },
            contentPadding = PaddingValues(bottom = bottom + JARVIS_BOTTOM_BAR_HEIGHT + 40.dp),
        ) {
            item(key = "stage") { Spacer(Modifier.fillMaxWidth().height(stageHeight)) }
            item(key = "search") {
                SearchField(query, { query = it }, stringResource(R.string.settings_search), Modifier.padding(horizontal = 16.dp).padding(top = 10.dp, bottom = 18.dp))
            }
            if (hits == null) {
                item(key = "assistant") {
                    NavRow(
                        Topic.META_AI.icon, stringResource(Topic.META_AI.title), summary(Topic.META_AI, model, state, product),
                        onClick = { open(AssistantSettingsKey) },
                    )
                }
                item(key = "tiles") { Tiles(model, open) }
                item(key = "glasses") {
                    Column(Modifier.padding(top = 18.dp)) {
                        NavRow(JarvisIcons.Glasses, stringResource(R.string.glasses_title), null, onClick = { open(GlassesKey) })
                        // The VDK's home, up front: the apps, programs and agents that use the glasses.
                        NavRow(JarvisIcons.Apps, stringResource(R.string.apps_title), appsSummary(model), onClick = { open(AppsKey) })
                    }
                }
                // The Display's own pages, up front rather than inside the Glasses page (Accounts lives in My Profile above).
                if (isDisplayProduct(product)) item(key = "display") {
                    Column(Modifier.padding(top = 14.dp)) {
                        NavRow(JarvisIcons.Wifi, stringResource(R.string.wifi_networks), null, onClick = { open(WifiNetworksKey) })
                    }
                }
                for ((i, card) in Topic.CARDS.withIndex()) {
                    val topics = card.filter { it != Topic.META_AI && it.shownOn(product) }
                    if (topics.isEmpty()) continue
                    item(key = "card-$i") {
                        Column(Modifier.padding(top = 14.dp)) {
                            for (topic in topics) {
                                NavRow(topic.icon, stringResource(topic.title), summary(topic, model, state, product), onClick = { open(placeOf(topic)) })
                            }
                        }
                    }
                }
                item(key = "advanced") {
                    val all = allKeys(model.settings, state)
                    val changed = all.count { state.changed(it, model.settings.catalogue[it]) }
                    Column(Modifier.padding(top = 14.dp)) {
                        NavRow(JarvisIcons.Code, stringResource(R.string.advanced_title), pluralStringResource(R.plurals.advanced_group_sum_changed, all.size, all.size, changed), onClick = { open(AdvancedKey) })
                        AppLanguageRow()
                        val last by model.backups.last.collectAsStateWithLifecycle()
                        NavRow(
                            JarvisIcons.Archive, stringResource(R.string.backup_title),
                            last?.let { stringResource(R.string.backup_sum_last, dateWords(it)) } ?: stringResource(R.string.backup_sum_never),
                            onClick = { open(BackupKey()) },
                        )
                        val newer by model.updates.newer.collectAsStateWithLifecycle()
                        val version = BuildConfig.VERSION_NAME
                        NavRow(
                            JarvisIcons.Info, stringResource(R.string.about_title),
                            newer?.let { stringResource(R.string.about_sum_update, version, it.version) } ?: stringResource(R.string.about_sum, version),
                            onClick = { open(AboutKey) },
                        )
                    }
                }
            } else {
                searchResults(hits, model, product) { key ->
                    focus.clearFocus()
                    open(key)
                }
            }
        }

        // Where the stage is: a drag scrolls the sheet or turns the pair, a tap opens the Glasses page.
        val stageArea = Modifier
            .fillMaxWidth()
            .layout { measurable, constraints ->
                val h = restHeight().toInt()
                val placeable = measurable.measure(constraints.copy(minHeight = h, maxHeight = h))
                layout(placeable.width, h) { placeable.place(0, 0) }
            }
            .scrollable(list, Orientation.Vertical, reverseDirection = true)
            .clickable(
                interactionSource = remember { MutableInteractionSource() }, indication = null,
                onClickLabel = stringResource(R.string.glasses_title), role = Role.Button,
            ) { open(GlassesKey) }
        Box(stageArea) {
            ProfileStage(
                mood = mood,
                closed = closedOf(glasses, mood, posture.folded),
                picture = picture,
                height = stageHeight,
                foldedShift = barPx + pairPx / 2 - fullPx / 2,
                fold = { scrollFold },
                onDetent = { host.haptics.tick(0.35f) },
                modifier = Modifier.fillMaxSize(),
            )
            val remembered by model.lastSeen.battery.collectAsStateWithLifecycle()
            StatusPill(
                glasses, mood, remembered, onChangeOwner = { open(OnboardingKey(login = true, address = it)) },
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 26.dp).graphicsLayer { alpha = 1f - (scrollFold * 2.5f).coerceIn(0f, 1f) },
            )
        }
        TopBar("我的与设置", showBack = false)
    }
}

/** Where a topic's row leads. */
fun placeOf(topic: Topic): NavKey = when (topic) {
    Topic.META_AI -> AssistantSettingsKey
    Topic.LANGUAGE -> LanguageKey
    Topic.LIVE -> LiveSettingsKey
    Topic.PHONE -> PhoneAccessKey
    else -> TopicKey(topic.name)
}

/** The pinned tiles, three to a row: a tap acts, a hold opens details, a hold and drag reorders. */
@Composable
private fun Tiles(model: SettingsViewModel, open: (NavKey) -> Unit) {
    val host = LocalHost.current
    val ids by model.pins.ids.collectAsStateWithLifecycle()
    // A pin the chosen provider cannot use stays stored and shows again once it can.
    val unoffered by model.toggles.unoffered.collectAsStateWithLifecycle()
    val shown = ids.filter {
        when (val p = pinOf(it)) {
            is GlassesPin -> true
            is TogglePin -> model.toggles.byId(p.id) != null && p.id !in unoffered
            is FeaturePin -> Feature.byId(p.id) != null
            null -> false
        }
    }
    // A pinned feature's switches come in the glasses' configuration: read it once they are there.
    val features by model.features.state.collectAsStateWithLifecycle()
    LaunchedEffect(host.ready) {
        val pinned = shown.mapNotNull { (pinOf(it) as? FeaturePin)?.let { p -> Feature.byId(p.id) } }
        if (host.ready && !features.configRead && !features.busy && pinned.any { it.needsConfig }) model.features.check()
    }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        val gap = 10.dp
        val cellW = (maxWidth - gap * (COLUMNS - 1)) / COLUMNS
        // A large font gets taller tiles, so a tile's name and state still fit.
        val cellH = cellW * 0.86f * LocalDensity.current.fontScale.coerceIn(1f, 1.8f)
        val density = LocalDensity.current
        val stepX = with(density) { (cellW + gap).toPx() }
        val stepY = with(density) { (cellH + gap).toPx() }
        var dragging by remember { mutableStateOf<String?>(null) }
        var drag by remember { mutableStateOf(Offset.Zero) }
        val slots = shown.size + 1
        val rows = (slots + COLUMNS - 1) / COLUMNS
        Box(Modifier.fillMaxWidth().height(cellH * rows + gap * (rows - 1))) {
            // Keyed by id, so a tile being dragged keeps its gesture when it changes place.
            for ((i, id) in shown.withIndex()) key(id) {
                val col = i % COLUMNS
                val row = i / COLUMNS
                val lifted = dragging == id
                val order by rememberUpdatedState(shown)
                // Each tile glides to its slot; the lifted one rides the finger, and dropped, glides home from there.
                val slot = Offset(col * stepX, row * stepY)
                val place = remember { Animatable(slot, Offset.VectorConverter) }
                val following by rememberUpdatedState(slot)
                LaunchedEffect(lifted) {
                    if (lifted) snapshotFlow { following + drag }.collect { place.snapTo(it) }
                }
                LaunchedEffect(slot, lifted) {
                    if (!lifted) place.animateTo(slot, spring(dampingRatio = 0.78f, stiffness = 420f))
                }
                val lift by animateFloatAsState(if (lifted) 1.06f else 1f, spring(dampingRatio = 0.6f, stiffness = 500f), label = "lift")
                Box(
                    Modifier
                        .offset { IntOffset(place.value.x.roundToInt(), place.value.y.roundToInt()) }
                        .zIndex(if (lifted || place.value != slot) 1f else 0f)
                        .size(cellW, cellH)
                        .graphicsLayer {
                            scaleX = lift
                            scaleY = lift
                        },
                ) {
                    Tile(
                        id, model, open,
                        onLift = {
                            host.haptics.tick(0.6f)
                            dragging = id
                            drag = Offset.Zero
                        },
                        onMove = { amount ->
                            drag += amount
                            val from = order.indexOf(id)
                            val c = (from % COLUMNS + (drag.x / stepX).roundToInt()).coerceIn(0, COLUMNS - 1)
                            val r = (from / COLUMNS + (drag.y / stepY).roundToInt()).coerceIn(0, (order.size - 1) / COLUMNS)
                            val to = (r * COLUMNS + c).coerceIn(0, order.size - 1)
                            if (to != from) {
                                // The tile takes its new place; the finger keeps its grip on it.
                                drag -= Offset((to % COLUMNS - from % COLUMNS) * stepX, (to / COLUMNS - from / COLUMNS) * stepY)
                                val full = model.pins.ids.value
                                model.pins.move(full.indexOf(id), full.indexOf(order[to]))
                                host.haptics.tick(0.3f)
                            }
                        },
                        onDrop = { moved ->
                            if (moved < STILL_PX) host.openDetails(id)
                            dragging = null
                            drag = Offset.Zero
                        },
                    )
                }
            }
            // Where the next pin goes, saying how to make one.
            val i = shown.size
            Box(Modifier.offset { IntOffset(((i % COLUMNS) * stepX).roundToInt(), ((i / COLUMNS) * stepY).roundToInt()) }.size(cellW, cellH)) {
                HintTile(stringResource(R.string.tiles_hint), Modifier.fillMaxSize())
            }
        }
    }
}

/** One tile, with one gesture detector so a hold never also counts as a tap. */
@Composable
private fun Tile(id: String, model: SettingsViewModel, open: (NavKey) -> Unit, onLift: () -> Unit, onMove: (Offset) -> Unit, onDrop: (Float) -> Unit) {
    val host = LocalHost.current
    val pin = pinOf(id) ?: return
    val restriction = when (pin) {
        is GlassesPin -> languageRestriction(pin.key)
        is TogglePin -> languageRestriction(pin.id)
        is FeaturePin -> null
    }
    val blocked = restriction ?: stringResource(R.string.settings_locked)
    val refused = stringResource(R.string.settings_not_sent)
    var sheet by remember { mutableStateOf(false) }
    val title: String
    val state: String
    val on: Boolean?
    val locked: Boolean
    val lockedWords: String
    val busy: Boolean
    val act: () -> Unit
    when (pin) {
        is TogglePin -> {
            val toggle = model.toggles.byId(pin.id) ?: return
            val now by toggle.on.collectAsState()
            title = stringResource(toggle.label)
            on = now && restriction == null
            state = if (restriction != null) stringResource(R.string.ai_voice_phone) else stringResource(if (now) R.string.sum_on else R.string.sum_off)
            locked = restriction != null
            lockedWords = blocked
            busy = false
            act = { toggle.set(!now) }
        }
        is FeaturePin -> {
            val face = featureFace(Feature.byId(pin.id) ?: return, model.features, model.hearing, open)
            title = face.title
            on = face.on
            state = face.state
            locked = !host.ready
            lockedWords = blocked
            busy = face.busy
            act = face.act
        }
        is GlassesPin -> {
            val key = pin.key
            val info = host.settings.catalogue[key]
            val spec = specOf(host.settings, key)
            val value = host.state.valueOf(key, info)
            title = spec.label
            // Without RLDrive, a key with no svc31 field has nowhere to be written.
            val nowhere = info?.writable != true || (info.viaDrive && host.state.unserved)
            // A switch not read yet has no side to flip to.
            locked = !host.ready || nowhere || restriction != null || (spec.control == Control.Toggle && value == null)
            lockedWords = when {
                restriction != null || !host.ready -> blocked
                nowhere -> stringResource(R.string.settings_no_way_to_write)
                else -> stringResource(R.string.settings_not_read)
            }
            busy = key in host.state.pending
            on = if (spec.control == Control.Toggle) value?.let { asBool(it) != spec.invert } else null
            state = value?.let { spec.words(it) } ?: stringResource(if (host.state.unserved) R.string.settings_not_set else R.string.settings_not_read)
            // A slider, number or text opens the page that holds its editor.
            val place = Topic.of(key)?.takeIf { spec.offeredOn(host.product) }?.let(::placeOf) ?: SettingsGroupKey(spec.group)
            act = {
                if (on != null) {
                    if (!host.settings.write(key, boolWire(info, !on != spec.invert))) host.notice.show(refused)
                } else if (spec.control is Control.Choice) {
                    sheet = true
                } else {
                    open(place)
                }
            }
            LaunchedEffect(locked) { if (locked) sheet = false }
            val c = spec.control
            if (sheet && !locked && c is Control.Choice) {
                val current = value?.trim().orEmpty()
                ChoiceSheet(
                    spec.label, c.shown(current, host.product).map { Triple(it.value, it.label, it.detail) }, current,
                    onPick = { if (!host.settings.write(key, it)) host.notice.show(refused) }, onDismiss = { sheet = false },
                )
            }
        }
    }
    val tap by rememberUpdatedState {
        if (locked) {
            host.haptics.tick(0.3f)
            host.notice.show(lockedWords)
        } else {
            host.haptics.toggle()
            act()
        }
    }
    val lift by rememberUpdatedState(onLift)
    val move by rememberUpdatedState(onMove)
    val drop by rememberUpdatedState(onDrop)
    val lit = on == true
    val back by animateColorAsState(if (lit) Jarvis.colors.accent else Jarvis.colors.raised, tween(200), label = "tile")
    val ink = if (lit) Jarvis.colors.canvas else Jarvis.colors.textPrimary
    val dim by animateFloatAsState(if (locked) 0.45f else 1f, tween(200), label = "tile dim")
    Column(
        Modifier
            .fillMaxSize()
            .graphicsLayer { alpha = dim }
            .clip(RoundedCornerShape(CARD_RADIUS))
            .background(back)
            .semantics(mergeDescendants = true) {
                role = if (on != null) Role.Switch else Role.Button
                if (on != null) toggleableState = ToggleableState(on)
                onClick { tap(); true }
                onLongClick { host.openDetails(id); true }
            }
            .pointerInput(id) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val held = awaitLongPressOrCancellation(down.id)
                    if (held == null) {
                        val up = currentEvent.changes.firstOrNull { it.id == down.id }
                        if (up != null && !up.pressed && !up.isConsumed) {
                            up.consume()
                            tap()
                        }
                        return@awaitEachGesture
                    }
                    lift()
                    var moved = 0f
                    drag(held.id) { change ->
                        val d = change.positionChange()
                        moved += d.getDistance()
                        move(d)
                        change.consume()
                    }
                    drop(moved)
                }
            }
            .padding(14.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(tileIcon(id), null, Modifier.size(22.dp), tint = ink)
            Spacer(Modifier.weight(1f))
            // Sent to the glasses and not yet seen back.
            if (busy) ProgressRing(null, Modifier.size(16.dp), color = ink)
        }
        Column {
            Text(title, style = Jarvis.type.label, color = ink, maxLines = lineLimit(2), overflow = TextOverflow.Ellipsis)
            Text(state, style = Jarvis.type.label, color = if (lit) Color.Black.copy(alpha = 0.55f) else Jarvis.colors.textSecondary, maxLines = lineLimit(1), overflow = TextOverflow.Ellipsis)
        }
    }
}

/** A topic in a few words: where its main settings stand now. */
@Composable
private fun summary(topic: Topic, model: SettingsViewModel, state: SettingsState, product: Int?): String {
    val context = LocalContext.current
    val settings = model.settings
    @Composable fun shown(key: String): String? = state.valueOf(key, settings.catalogue[key])?.let { specOf(settings, key).words(it) }
    fun isOn(key: String): Boolean? = state.valueOf(key, settings.catalogue[key])?.let { asBool(it) != specOf(settings, key).invert }
    val changed = topic.keys.count { state.changed(it, settings.catalogue[it]) }
    val base = when (topic) {
        Topic.META_AI -> {
            val jCfg by model.jarvis.config.collectAsStateWithLifecycle()
            val jSt by model.jarvis.state.collectAsStateWithLifecycle()
            if (!jCfg.enabled) {
                "已停用"
            } else {
                if (jSt.connected) "Mac 已连接 · ${jSt.connectionMode(jCfg)}"
                else if (jCfg.autoDiscover) "Mac 未连接 · Tailscale 自动跟随"
                else "Mac 未连接 · 手动连接"
            }
        }
        Topic.LANGUAGE -> {
            val voice = settings.value(VOICE_KEY)
            val language = languageOfVoice(voice)
            listOfNotNull(
                language?.nativeName() ?: voice?.let(::voiceLanguageName),
                if (language?.partner == true) stringResource(R.string.ai_voice_phone)
                else language?.voices?.firstOrNull { it.id == voice }?.label(),
            ).joinToString(" · ")
        }
        Topic.NOTIFICATIONS -> {
            val on by model.notifyChoice.enabled.collectAsStateWithLifecycle()
            val muted by model.apps.muted.collectAsStateWithLifecycle()
            if (!on) stringResource(R.string.sum_notify_off)
            else listOfNotNull(
                if (muted.isEmpty()) stringResource(R.string.sum_notify_all) else pluralStringResource(R.plurals.sum_notify_muted, muted.size, muted.size),
                stringResource(R.string.sum_dnd).takeIf { isOn("sg_do_not_disturb") == true },
            ).joinToString(" · ")
        }
        Topic.CONTROLS -> listOfNotNull(
            shown("capture_mode")?.let { stringResource(R.string.sum_controls_press, it) },
            shown("tap_and_hold_mapping")?.let { stringResource(R.string.sum_controls_hold, it) },
        ).joinToString(" · ")
        Topic.BAND -> {
            val vb by model.jarvis.virtualBandState.collectAsStateWithLifecycle()
            when {
                vb.ready -> "虚拟手环在线"
                vb.enabled -> "虚拟手环待机"
                else -> "虚拟手环调试"
            }
        }
        Topic.SOUND -> listOfNotNull(
            shown("notification_volume")?.let { stringResource(R.string.sum_sound_volume, it) },
            stringResource(R.string.sum_headphone).takeIf { isOn("sg_headphone_mode_enabled") == true },
        ).joinToString(" · ")
        Topic.HEARING -> {
            val features by model.features.state.collectAsStateWithLifecycle()
            val hearing = Feature.entries.filter { it.topic == Topic.HEARING && it.offeredOn(product) }
            // Nothing read yet says nothing rather than all off.
            val known = hearing.any { (features.standings[it] ?: Standing.UNKNOWN) != Standing.UNKNOWN }
            hearing.filter { features.standings[it] == Standing.ON }
                .map { stringResource(it.title) }.joinToString(" · ").ifEmpty { if (known) stringResource(R.string.sum_all_off) else "" }
        }
        Topic.WEAR -> listOfNotNull(
            stringResource(R.string.sum_wear_detection).takeIf { isOn("wear_detection_enabled") == true },
            stringResource(R.string.sum_battery_saver).takeIf { isOn("battery_saver_mode_enabled") == true },
        ).joinToString(" · ")
        Topic.CAMERA -> listOfNotNull(shown("resolution_and_framerate"), shown("video_duration_ms")).joinToString(" · ")
        Topic.PHOTOS -> {
            val mode by model.importChoice.mode.collectAsStateWithLifecycle()
            val places by rememberOnResume { placesAllowed(context) }
            listOf(stringResource(R.string.sum_import, stringResource(mode.title).lowercase(LocalLocale.current.platformLocale)), stringResource(if (places) R.string.sum_places_on else R.string.sum_places_off)).joinToString(" · ")
        }
        Topic.LIVE -> {
            val live by model.live.settings.collectAsStateWithLifecycle()
            listOf(
                if (live.manual) live.quality.label else stringResource(R.string.live_auto),
                stringResource(R.string.sum_replay, spanWords(live.replaySeconds.toLong())),
            ).joinToString(" · ")
        }
        Topic.PRIVACY -> when (isOn("location_global_enabled")) {
            true -> stringResource(R.string.sum_location_on)
            false -> stringResource(R.string.sum_location_off)
            null -> ""
        }
        Topic.PHONE -> {
            val missing by rememberOnResume { missingNeeds(context).size }
            if (missing == 0) stringResource(R.string.sum_access_all) else pluralStringResource(R.plurals.sum_access_missing, missing, missing)
        }
    }
    val words = if (changed > 0) listOf(base, pluralStringResource(R.plurals.sum_changed, changed, changed)).filter { it.isNotEmpty() }.joinToString(" · ") else base
    // A model id keeps its own case.
    return if (topic == Topic.META_AI) words else words.replaceFirstChar { it.titlecase(LocalLocale.current.platformLocale) }
}

@Composable
internal fun assistantWords(config: AssistantConfig): String {
    val configured = config.hasModel
    return when {
        !config.enabled -> stringResource(R.string.sum_ai_off)
        !configured -> stringResource(R.string.sum_ai_unset)
        else -> listOfNotNull(
            modelWords(config.answerModel),
            modelWords(config.effectiveLiveModel.removePrefix("models/")).takeIf { config.hasLiveModel },
            stringResource(R.string.sum_ai_glasses_voice).takeIf { config.tts == TtsPath.GLASSES },
        ).filter { it.isNotEmpty() }.joinToString(" · ")
    }
}

/** "claude-sonnet-5-5" as "Sonnet 5.5"; anything else as it is. */
fun modelWords(id: String): String {
    if (!id.startsWith("claude-")) return id
    val parts = id.removePrefix("claude-").split('-')
    val name = parts.firstOrNull { it.any(Char::isLetter) }?.replaceFirstChar { it.uppercase() } ?: return id
    val version = parts.filter { p -> p.all(Char::isDigit) && p.length <= 2 }.joinToString(".")
    return if (version.isEmpty()) name else "$name $version"
}

/** What a search finds: pages (title, words, place), Jarvis's own switches and glasses settings. */
private class SearchHits(val pages: List<Triple<Int, Int?, NavKey>>, val toggles: List<JarvisToggle>, val keys: List<String>)

private val assistantKeywords = listOf(
    "jarvis", "mac", "ip", "tailscale", "usb", "token", "连接", "自动跟随", "备用", "地址", "令牌", "局域网",
    "唤醒词", "插话", "打断", "追问", "试听", "小爱", "提示音", "音色", "播报", "翻页", "远程拍照",
)

internal fun matchesAssistantSettings(query: String): Boolean {
    val term = query.trim().lowercase()
    return term.isNotEmpty() && assistantKeywords.any { term in it || it in term }
}

/** Search over every page, Jarvis's own switches and every glasses setting. */
@Composable
private fun searchHits(query: String, model: SettingsViewModel, state: SettingsState, product: Int?): SearchHits {
    val needle = query.trim().lowercase()
    // A word may be a stem, which then also catches the whole word typed out.
    val pages = pageHits(product).filter { (title, words, key) ->
        (key == AssistantSettingsKey && matchesAssistantSettings(needle)) ||
            needle in stringResource(title).lowercase() ||
            words?.let { stringResource(it).split(',') }.orEmpty().any { needle in it || (it.length >= 4 && it in needle) } ||
            (key == TopicKey(Topic.BAND.name) && listOf("虚拟手环", "手环", "neuroband", "virtual band").any { needle in it || it in needle })
    }
    val unoffered by model.toggles.unoffered.collectAsStateWithLifecycle()
    val toggles = model.toggles.all.filter { t ->
        t.id !in unoffered && (needle in stringResource(t.label).lowercase() || (t.note?.let { needle in stringResource(it).lowercase() } ?: false))
    }
    val display = isDisplayProduct(product)
    val keys = remember(needle, state.stored.keys, product) {
        // The glasses' camera switches follow Jarvis's own, which the toggles above find.
        allKeys(model.settings, state).filter { key ->
            val spec = specOf(model.settings, key)
            key !in GLASSES_CAMERA_KEYS &&
                (needle in spec.label.lowercase() || needle.replace(' ', '_') in key || needle in spec.note.orEmpty().lowercase() || needle in spec.group.lowercase())
        }.sortedWith(compareBy({ Topic.of(it) == null || !specOf(model.settings, it).offeredOn(product) }, { specOf(model.settings, it).group in DISPLAY_GROUPS && !display }, { specOf(model.settings, it).label }))
            .take(MAX_RESULTS)
    }
    return SearchHits(pages.sortedByDescending { it.third == AssistantSettingsKey }, toggles, keys)
}

/** The hits as rows, one lazy item each; rows work right where they are found. */
private fun LazyListScope.searchResults(
    hits: SearchHits,
    model: SettingsViewModel,
    product: Int?,
    open: (NavKey) -> Unit,
) {
    if (hits.pages.isEmpty() && hits.toggles.isEmpty() && hits.keys.isEmpty()) {
        item(key = "nothing") {
            Text(stringResource(R.string.nothing_found), style = Jarvis.type.body, color = Jarvis.colors.textSecondary, modifier = Modifier.padding(horizontal = SIDE, vertical = 12.dp))
        }
        return
    }
    items(hits.pages, key = { "p:${it.first}" }) { (title, _, key) -> NavRow(null, stringResource(title), null, onClick = { open(key) }) }
    if (hits.toggles.isNotEmpty()) {
        if (hits.pages.isNotEmpty()) item(key = "toggles-gap") { Spacer(Modifier.height(14.dp)) }
        cardItems(hits.toggles, { "v:" + it.id }) { t -> JarvisToggleRow(t, overline = stringResource(t.topic.title)) }
    }
    if (hits.keys.isNotEmpty()) {
        if (hits.pages.isNotEmpty() || hits.toggles.isNotEmpty()) item(key = "keys-gap") { Spacer(Modifier.height(14.dp)) }
        cardItems(hits.keys, { "g:$it" }) { key ->
            // A row the Meta app keeps for other glasses lives in Advanced only.
            val topic = Topic.of(key)?.takeIf { specOf(model.settings, key).offeredOn(product) }
            GlassesRow(key, overline = topic?.let { stringResource(it.title) } ?: "${stringResource(R.string.advanced_title)} · ${groupTitle(specOf(model.settings, key).group)}")
        }
    }
}

private fun displayPages(product: Int?): List<Triple<Int, Int?, NavKey>> = if (!isDisplayProduct(product)) emptyList() else listOf(
    Triple(R.string.wifi_networks, R.string.search_words_wifi, WifiNetworksKey),
    Triple(R.string.webapps_row, R.string.search_words_webapps, AppsKey),
    Triple(R.string.accounts_title, R.string.search_words_accounts, AccountsKey),
)

/** The pages search can find by name or by the comma-separated words they hold. */
private fun pageHits(product: Int?): List<Triple<Int, Int?, NavKey>> =
    Topic.entries.filter { it.shownOn(product) }.map { Triple(it.title, if (it == Topic.HEARING) R.string.search_words_hearing else null, placeOf(it)) } +
        displayPages(product) + listOf(
            Triple(R.string.glasses_title, R.string.search_words_glasses, GlassesKey),
            Triple(R.string.apps_title, R.string.search_words_apps, AppsKey),
            Triple(R.string.advanced_title, R.string.search_words_advanced, AdvancedKey),
            Triple(R.string.backup_title, R.string.search_words_backup, BackupKey()),
            Triple(R.string.about_title, R.string.search_words_about, AboutKey),
            Triple(R.string.notify_apps_title, R.string.search_words_notify_apps, NotifyAppsKey),
            Triple(R.string.settings_flags, R.string.search_words_flags, FlagsKey),
            Triple(R.string.settings_diagnostics, R.string.search_words_diagnostics, DeviceKey),
            Triple(R.string.settings_event_log, R.string.search_words_event_log, EventLogKey),
        )

private const val MAX_RESULTS = 60
private const val COLUMNS = 3
private const val STILL_PX = 24f
/** The strip the profile stage folds into under the bar. */
private val STRIP = 148.dp
/** Under the folded pair, before the sheet. */
private val STRIP_GAP = 20.dp

internal fun dateWords(at: Long): String = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(at))
