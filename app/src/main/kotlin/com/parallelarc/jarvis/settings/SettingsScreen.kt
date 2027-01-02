package com.parallelarc.jarvis.settings

import com.parallelarc.jarvis.AppLanguage
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation3.runtime.NavKey
import com.parallelarc.jarvis.AboutKey
import com.parallelarc.jarvis.AdvancedKey
import com.parallelarc.jarvis.AssistantSettingsKey
import com.parallelarc.jarvis.BackupKey
import com.parallelarc.jarvis.BuildConfig
import com.parallelarc.jarvis.GlassesKey
import com.parallelarc.jarvis.PhoneAccessKey
import com.parallelarc.jarvis.R
import com.parallelarc.jarvis.TopicKey
import com.parallelarc.jarvis.WakeWordKey
import com.parallelarc.jarvis.WifiNetworksKey
import com.parallelarc.jarvis.core.assistant.Hearing
import com.parallelarc.jarvis.core.connection.GlassesConnection
import com.parallelarc.jarvis.core.connection.isDisplayProduct
import com.parallelarc.jarvis.core.design.Jarvis
import com.parallelarc.jarvis.core.media.Albums
import com.parallelarc.jarvis.core.media.MediaImport
import com.parallelarc.jarvis.core.settings.GlassesSettings
import com.parallelarc.jarvis.features.Features
import com.parallelarc.jarvis.gallery.ImportChoice
import com.parallelarc.jarvis.home.LastSeen
import com.parallelarc.jarvis.home.StatusPill
import com.parallelarc.jarvis.jarvis.CodexReasoningEffort
import com.parallelarc.jarvis.jarvis.JARVIS_BOTTOM_BAR_HEIGHT
import com.parallelarc.jarvis.jarvis.JarvisBridge
import com.parallelarc.jarvis.jarvis.connectionMode
import com.parallelarc.jarvis.notify.NotifyApps
import com.parallelarc.jarvis.notify.NotifyChoice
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
import com.parallelarc.jarvis.update.Updates
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(
    val settings: GlassesSettings,
    val connection: GlassesConnection,
    val importChoice: ImportChoice,
    val albums: Albums,
    val notifyChoice: NotifyChoice,
    val apps: NotifyApps,
    val pins: Pins,
    val toggles: JarvisToggles,
    val backups: Backups,
    val updates: Updates,
    val features: Features,
    val lastSeen: LastSeen,
    val looks: Looks,
    val hearing: Hearing,
    val media: MediaImport,
    val jarvis: JarvisBridge,
) : ViewModel()

/** Minimal companion profile screen: 3D glasses stage and only the essentials. */
@Composable
fun SettingsScreen(
    open: (NavKey) -> Unit,
    list: LazyListState = rememberLazyListState(),
    model: SettingsViewModel = hiltViewModel(),
) = SettingsHost(stage = LocalStage.current) {
    val context = LocalContext.current
    val glasses by model.connection.state.collectAsStateWithLifecycle()
    val product = rememberProduct(model.settings, model.lastSeen)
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

    val jCfg by model.jarvis.config.collectAsStateWithLifecycle()
    val jSt by model.jarvis.state.collectAsStateWithLifecycle()
    var pickingReasoning by remember { mutableStateOf(false) }
    val reasoningEffort = CodexReasoningEffort.fromWire(jCfg.reasoningEffort)
    val missingAccess by rememberOnResume { phoneNeeds().count { !it.granted(context) } }
    val lastBackup by model.backups.last.collectAsStateWithLifecycle()
    val newer by model.updates.newer.collectAsStateWithLifecycle()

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
                .graphicsLayer {
                    val restTop = maxOf(sheetTop.value, restHeight())
                    clip = true
                    shape = sheetShape(restTop, SHEET_RADIUS.toPx())
                }
                .drawBehind { drawRect(colors.surface) },
            contentPadding = PaddingValues(bottom = bottom + JARVIS_BOTTOM_BAR_HEIGHT + 40.dp),
        ) {
            item(key = "stage") { Spacer(Modifier.fillMaxWidth().height(stageHeight)) }
            item(key = "jarvis") {
                Column(Modifier.padding(top = 12.dp)) {
                    val macSummary = if (jSt.connected) {
                        stringResource(R.string.status_link, jSt.connectionMode())
                    } else {
                        stringResource(R.string.status_finding)
                    }
                    NavRow(
                        JarvisIcons.Globe,
                        stringResource(R.string.mac_connection_title),
                        macSummary,
                        onClick = { open(AssistantSettingsKey) },
                    )
                    NavRow(
                        JarvisIcons.Bolt,
                        stringResource(R.string.reasoning_effort_title),
                        stringResource(reasoningEffort.label),
                        onClick = { pickingReasoning = true },
                    )
                    NavRow(
                        JarvisIcons.Mic,
                        stringResource(R.string.wake_word_row_title),
                        jSt.customWakePhrase.ifBlank { stringResource(R.string.wake_word_unset) },
                        onClick = { open(WakeWordKey) },
                    )
                }
            }
            item(key = "glasses") {
                Column(Modifier.padding(top = 14.dp)) {
                    NavRow(JarvisIcons.Glasses, stringResource(R.string.glasses_title), null, onClick = { open(GlassesKey) })
                    if (isDisplayProduct(product)) {
                        NavRow(JarvisIcons.Wifi, stringResource(R.string.wifi_networks), null, onClick = { open(WifiNetworksKey) })
                    }
                }
            }
            item(key = "system") {
                Column(Modifier.padding(top = 14.dp)) {
                    NavRow(
                        JarvisIcons.Phone,
                        stringResource(R.string.topic_phone),
                        if (missingAccess == 0) stringResource(R.string.sum_access_all)
                        else pluralStringResource(R.plurals.sum_access_missing, missingAccess, missingAccess),
                        onClick = { open(PhoneAccessKey) },
                    )
                    NavRow(
                        JarvisIcons.Archive,
                        stringResource(R.string.pair_backup_screen_title),
                        lastBackup?.let { stringResource(R.string.backup_sum_last, dateWords(it)) } ?: stringResource(R.string.backup_sum_never),
                        onClick = { open(BackupKey()) },
                    )
                    AppLanguageRow()
                    NavRow(JarvisIcons.Pulse, stringResource(R.string.advanced_title), null, onClick = { open(AdvancedKey) })
                    val version = BuildConfig.VERSION_NAME
                    NavRow(
                        JarvisIcons.Info,
                        stringResource(R.string.about_title),
                        newer?.let { stringResource(R.string.about_sum_update, version, it.version) } ?: stringResource(R.string.about_sum, version),
                        onClick = { open(AboutKey) },
                    )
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
                glasses, mood, remembered, onRecoverPair = { open(BackupKey()) },
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 26.dp).graphicsLayer { alpha = 1f - (scrollFold * 2.5f).coerceIn(0f, 1f) },
            )
        }
        TopBar(stringResource(R.string.nav_profile), showBack = false)
    }
    if (pickingReasoning) {
        ChoiceSheet(
            title = stringResource(R.string.reasoning_effort_title),
            options = CodexReasoningEffort.entries.map { Triple(it, stringResource(it.label), stringResource(it.detail)) },
            selected = reasoningEffort,
            onPick = { picked ->
                host.haptics.tick(0.45f, touch = true)
                model.jarvis.setReasoningEffort(picked)
            },
            onDismiss = { pickingReasoning = false },
            sub = stringResource(R.string.reasoning_effort_sub),
        )
    }
}

/** Where a topic's row leads (used by debug-only sub-pages). */
fun placeOf(topic: Topic): NavKey = when (topic) {
    Topic.META_AI -> AssistantSettingsKey
    Topic.PHONE -> PhoneAccessKey
    else -> TopicKey(topic.name)
}

/** The exact top-level destinations exposed on the Profile (stringResource(R.string.nav_profile)) screen for a given product. */
internal fun profilePages(product: Int?): List<NavKey> = buildList {
    add(AssistantSettingsKey)
    add(WakeWordKey)
    add(GlassesKey)
    if (isDisplayProduct(product)) add(WifiNetworksKey)
    add(PhoneAccessKey)
    add(BackupKey())
    add(AdvancedKey)
    add(AboutKey)
}

/** The strip the profile stage folds into under the bar. */
private val STRIP = 148.dp
/** Under the folded pair, before the sheet. */
private val STRIP_GAP = 20.dp

internal fun dateWords(at: Long): String = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(AppLanguage.locale.value).withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(at))
