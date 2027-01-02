package com.parallelarc.jarvis

import androidx.compose.ui.res.stringResource
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberDecoratedNavEntries
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.scene.SceneInfo
import androidx.navigation3.scene.SinglePaneSceneStrategy
import androidx.navigation3.scene.rememberSceneState
import androidx.navigation3.ui.NavDisplay
import androidx.navigationevent.compose.rememberNavigationEventState
import com.parallelarc.jarvis.connection.GlassesService
import com.parallelarc.jarvis.core.connection.GlassesTarget
import com.parallelarc.jarvis.core.design.Jarvis
import com.parallelarc.jarvis.core.identity.IdentityStore
import com.parallelarc.jarvis.device.DeviceScreen
import com.parallelarc.jarvis.gallery.GalleryScreen
import com.parallelarc.jarvis.home.HomeReturn
import com.parallelarc.jarvis.home.HomeScreen
import com.parallelarc.jarvis.jarvis.JARVIS_BOTTOM_BAR_HEIGHT
import com.parallelarc.jarvis.jarvis.JarvisChatScreen
import com.parallelarc.jarvis.jarvis.JarvisChatViewModel
import com.parallelarc.jarvis.jarvis.rememberChatHistoryState
import com.parallelarc.jarvis.log.EventLogScreen
import com.parallelarc.jarvis.log.RequestLogScreen
import com.parallelarc.jarvis.login.NativeLoginPage
import com.parallelarc.jarvis.settings.AboutScreen
import com.parallelarc.jarvis.settings.AccountsScreen
import com.parallelarc.jarvis.settings.AdvancedScreen
import com.parallelarc.jarvis.settings.AdvancedNetworkScreen
import com.parallelarc.jarvis.settings.AssistantSettingsScreen
import com.parallelarc.jarvis.settings.BackupScreen
import com.parallelarc.jarvis.settings.FlagsScreen
import com.parallelarc.jarvis.settings.GlassesPage
import com.parallelarc.jarvis.settings.LocalBack
import com.parallelarc.jarvis.settings.PhoneAccessScreen
import com.parallelarc.jarvis.settings.SettingsGroupScreen
import com.parallelarc.jarvis.settings.SettingsScreen
import com.parallelarc.jarvis.settings.Topic
import com.parallelarc.jarvis.settings.TopicScreen
import com.parallelarc.jarvis.settings.WakeWordScreen
import com.parallelarc.jarvis.settings.WifiNetworksScreen
import com.parallelarc.jarvis.setup.OnboardingScreen
import com.parallelarc.jarvis.stage.LocalStage
import com.parallelarc.jarvis.stage.MarkOverlay
import com.parallelarc.jarvis.stage.SETTLE_EASE
import com.parallelarc.jarvis.stage.rememberStageHolder
import com.parallelarc.jarvis.ui.JarvisIcons
import com.parallelarc.jarvis.ui.rememberHaptics
import java.io.File
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable

@Serializable
data object HomeKey : NavKey

@Serializable
data object JarvisChatKey : NavKey

@Serializable
data object DeviceKey : NavKey

/** The setup: from the welcome on the first run, otherwise straight to what is left to do. */
@Serializable
data class OnboardingKey(val welcome: Boolean = false, val login: Boolean = false, val address: String? = null) : NavKey

@Serializable
data object LoginKey : NavKey

@Serializable
data object EventLogKey : NavKey

@Serializable
data object MediaKey : NavKey

@Serializable
data object SettingsKey : NavKey

@Serializable
data class SettingsGroupKey(val group: String) : NavKey

@Serializable
data object MetaAiKey : NavKey

@Serializable
data object LiveKey : NavKey

@Serializable
data object MirrorKey : NavKey

@Serializable
data object FlagsKey : NavKey

@Serializable
data object ConversationFocusKey : NavKey

@Serializable
data object HearingCorrectionKey : NavKey

@Serializable
data object HearingTestKey : NavKey

@Serializable
data object WakeWordKey : NavKey

@Serializable
data object LiveSettingsKey : NavKey

@Serializable
data object LanguageKey : NavKey

@Serializable
data object AssistantSettingsKey : NavKey

@Serializable
data object AdvancedNetworkKey : NavKey

@Serializable
data object MemoriesKey : NavKey

@Serializable
data object IntegrationsKey : NavKey

@Serializable
data class IntegrationKey(val id: String) : NavKey

@Serializable
data class LiveSessionKey(val conversation: String) : NavKey

@Serializable
data class TopicKey(val name: String) : NavKey

@Serializable
data object GlassesKey : NavKey

@Serializable
data object AdvancedKey : NavKey

@Serializable
data object AppsKey : NavKey

@Serializable
data class BackupKey(val onboarding: Boolean = false) : NavKey

@Serializable
data object AboutKey : NavKey

@Serializable
data object PhoneAccessKey : NavKey

@Serializable
data object NotifyAppsKey : NavKey

@Serializable
data object PrompterKey : NavKey

@Serializable
data object GesturesKey : NavKey

@Serializable
data object CaptionsKey : NavKey

@Serializable
data object RequestLogKey : NavKey

@Serializable
data object WifiNetworksKey : NavKey

@Serializable
data object AccountsKey : NavKey

/** The app's graph: the home, and every screen it opens. */
@Composable
internal fun JarvisNav(opens: Flow<OpenRequest>, markAtLaunch: Boolean) {
    val context = LocalContext.current
    val backStack = rememberNavBackStack(*remember { if (firstRun(context)) arrayOf(HomeKey, OnboardingKey(welcome = true)) else arrayOf(HomeKey) })
    val stage = rememberStageHolder(markAtLaunch)
    val homeReturn = remember { HomeReturn() }
    val haptics = rememberHaptics()
    LaunchedEffect(stage) { if (stage.intro.showing) stage.intro.play { haptics.tick(0.4f) } }
    val chatHistory = rememberChatHistoryState()
    val settingsList = rememberLazyListState()
    var requestedMedia by rememberSaveable { mutableStateOf<String?>(null) }
    fun showMedia(target: String?) {
        requestedMedia = target
        backStack.openOnce(MediaKey)
    }

    // A notification, a launcher shortcut or the tile opens its place over whatever is showing.
    LaunchedEffect(Unit) {
        opens.collect { request ->
            val key: NavKey = when (request.place) {
                MainActivity.OPEN_GALLERY -> {
                    showMedia(request.media)
                    return@collect
                }
                MainActivity.OPEN_JARVIS_CHAT, MainActivity.OPEN_META_AI -> JarvisChatKey
                MainActivity.OPEN_ACCOUNTS -> if (BuildConfig.DEBUG) AccountsKey else return@collect
                else -> return@collect
            }
            if (backStack.lastOrNull() == key) return@collect
            if (key == JarvisChatKey) {
                backStack.retainAll { it == HomeKey }
                if (backStack.isEmpty()) backStack.add(HomeKey)
                backStack.add(JarvisChatKey)
                return@collect
            }
            backStack.add(key)
        }
    }

    val open: (NavKey) -> Unit = { backStack.openOnce(it) }
    // Keeps the last screen: a second tap on back during the pop fade must not empty the stack.
    val back: () -> Unit = { if (backStack.size > 1) backStack.removeLastOrNull() }
    val selectRootTab: (NavKey) -> Unit = { target ->
        if (backStack.lastOrNull() != target) {
            haptics.tick(0.45f, touch = true)
            backStack.retainAll { it == HomeKey }
            if (backStack.isEmpty()) backStack.add(HomeKey)
            if (target != HomeKey) backStack.add(target)
        }
    }
    val navChatModel: JarvisChatViewModel = hiltViewModel()
    val jarvisNavState by navChatModel.jarvis.state.collectAsStateWithLifecycle()
    val currentKey = backStack.lastOrNull()
    val isRootTab = currentKey == HomeKey || currentKey == JarvisChatKey || currentKey == SettingsKey
    val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0

    CompositionLocalProvider(LocalStage provides stage) {
        Box(Modifier.fillMaxSize().background(Jarvis.colors.canvas)) {
            JarvisNavDisplay(
                backStack = backStack,
                onBack = back,
                entryProvider = entryProvider {
                    entry<HomeKey>(metadata = crossFade(SETTINGS_FADE_MS)) {
                        HomeScreen(
                            returning = homeReturn,
                            onSetUp = { open(OnboardingKey()) },
                            onRecoverPair = { open(BackupKey()) },
                            onMedia = ::showMedia,
                            onJarvisSettings = { open(AssistantSettingsKey) },
                        )
                    }
                    entry<JarvisChatKey>(metadata = crossFade(SETTINGS_FADE_MS)) {
                        JarvisChatScreen(
                            onSettings = { open(AssistantSettingsKey) },
                            history = chatHistory,
                            bottomBarClearance = if (imeVisible) 0.dp else JARVIS_BOTTOM_BAR_HEIGHT,
                        )
                    }
                    entry<DeviceKey> { DeviceScreen() }
                    entry<OnboardingKey> { key ->
                        val leave = LocalBack.current
                        OnboardingScreen(
                            welcome = key.welcome,
                            login = key.login,
                            onLogin = { open(LoginKey) },
                            onRestore = { open(BackupKey(onboarding = true)) },
                            onEventLog = { open(EventLogKey) },
                            onDone = { target ->
                                onboarded(context)
                                finishSetUp(context, backStack, target)
                            },
                            onLeave = {
                                onboarded(context)
                                leave()
                            },
                        )
                    }
                    entry<LoginKey> { NativeLoginPage(onDone = LocalBack.current) }
                    entry<EventLogKey> { EventLogScreen() }
                    entry<RequestLogKey> {
                        if (BuildConfig.DEBUG) RequestLogScreen() else LaunchedEffect(Unit) { back() }
                    }
                    entry<MediaKey> {
                        GalleryScreen(requestedMedia, onHandled = { requestedMedia = null })
                    }
                    entry<SettingsKey>(metadata = crossFade(SETTINGS_FADE_MS)) {
                        SettingsScreen(open = open, list = settingsList)
                    }
                    entry<TopicKey> { key ->
                        val topic = Topic.entries.firstOrNull { it.name == key.name }
                        if (BuildConfig.DEBUG && topic == Topic.BAND) TopicScreen(key.name, open)
                        else LaunchedEffect(Unit) { back() }
                    }
                    entry<AdvancedKey> { AdvancedScreen(open) }
                    entry<SettingsGroupKey> {
                        if (BuildConfig.DEBUG) SettingsGroupScreen(it.group) else LaunchedEffect(Unit) { back() }
                    }
                    entry<GlassesKey> { GlassesPage(open) }
                    entry<BackupKey> { key ->
                        BackupScreen(
                            onboarding = key.onboarding,
                            onContinue = {
                                onboarded(context)
                                backStack.retainAll { it == HomeKey }
                                if (backStack.isEmpty()) backStack.add(HomeKey)
                            },
                        )
                    }
                    entry<AboutKey> { AboutScreen() }
                    entry<PhoneAccessKey> { PhoneAccessScreen() }
                    // An Android saved back stack may still contain a retired screen.
                    entry<NotifyAppsKey> { LaunchedEffect(Unit) { back() } }
                    entry<PrompterKey> { LaunchedEffect(Unit) { back() } }
                    entry<AppsKey> { LaunchedEffect(Unit) { back() } }
                    entry<GesturesKey> { LaunchedEffect(Unit) { back() } }
                    entry<CaptionsKey> { LaunchedEffect(Unit) { back() } }
                    entry<WifiNetworksKey> { WifiNetworksScreen() }
                    entry<AccountsKey> {
                        if (BuildConfig.DEBUG) AccountsScreen() else LaunchedEffect(Unit) { back() }
                    }
                    // Old back stacks can still contain the standalone assistant and its tools.
                    entry<MetaAiKey> { LaunchedEffect(Unit) { back() } }
                    entry<MemoriesKey> { LaunchedEffect(Unit) { back() } }
                    entry<LiveSessionKey> { LaunchedEffect(Unit) { back() } }
                    entry<LiveKey> { LaunchedEffect(Unit) { back() } }
                    entry<LiveSettingsKey> { LaunchedEffect(Unit) { back() } }
                    entry<MirrorKey> { LaunchedEffect(Unit) { back() } }
                    entry<LanguageKey> { LaunchedEffect(Unit) { back() } }
                    entry<FlagsKey> {
                        if (BuildConfig.DEBUG) FlagsScreen() else LaunchedEffect(Unit) { back() }
                    }
                    entry<ConversationFocusKey> { LaunchedEffect(Unit) { back() } }
                    entry<HearingCorrectionKey> { LaunchedEffect(Unit) { back() } }
                    entry<HearingTestKey> { LaunchedEffect(Unit) { back() } }
                    entry<WakeWordKey> { WakeWordScreen() }
                    entry<AssistantSettingsKey> { AssistantSettingsScreen(onNetwork = { open(AdvancedNetworkKey) }) }
                    entry<AdvancedNetworkKey> { AdvancedNetworkScreen() }
                    entry<IntegrationsKey> { LaunchedEffect(Unit) { back() } }
                    entry<IntegrationKey> { LaunchedEffect(Unit) { back() } }
                },
            )
            AnimatedVisibility(
                visible = isRootTab && !imeVisible,
                modifier = Modifier.align(Alignment.BottomCenter),
                enter = fadeIn(tween(180)) + slideInVertically(tween(220)) { it / 2 },
                exit = fadeOut(tween(140)) + slideOutVertically(tween(180)) { it / 2 },
            ) {
                JarvisBottomBar(
                    current = currentKey,
                    chatActive = jarvisNavState.active,
                    onSelect = { if (isRootTab && !imeVisible) selectRootTab(it) },
                )
            }
            MarkOverlay(stage)
        }
    }
}

@Composable
private fun JarvisBottomBar(
    current: NavKey?,
    chatActive: Boolean,
    onSelect: (NavKey) -> Unit,
) {
    val colors = Jarvis.colors
    Box(
        Modifier
            .fillMaxWidth()
            .background(colors.canvas.copy(alpha = 0.94f))
            .border(width = 0.5.dp, color = colors.hairline)
            .navigationBarsPadding()
            .height(JARVIS_BOTTOM_BAR_HEIGHT)
            .padding(horizontal = 16.dp, vertical = 6.dp),
    ) {
        Row(
            Modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BottomTabItem(
                icon = JarvisIcons.Glasses,
                label = stringResource(R.string.nav_home),
                selected = current == HomeKey,
                badgeDot = false,
                onClick = { onSelect(HomeKey) },
                modifier = Modifier.weight(1f),
            )
            BottomTabItem(
                icon = JarvisIcons.Chat,
                label = stringResource(R.string.nav_chat),
                selected = current == JarvisChatKey,
                badgeDot = chatActive,
                onClick = { onSelect(JarvisChatKey) },
                modifier = Modifier.weight(1f),
            )
            BottomTabItem(
                icon = JarvisIcons.People,
                label = stringResource(R.string.nav_profile),
                selected = current == SettingsKey,
                badgeDot = false,
                onClick = { onSelect(SettingsKey) },
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun BottomTabItem(
    icon: ImageVector,
    label: String,
    selected: Boolean,
    badgeDot: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = Jarvis.colors
    val pillBg by animateColorAsState(
        if (selected) colors.accentDim else Color.Transparent,
        tween(180),
        label = "tab_bg",
    )
    val tint by animateColorAsState(
        if (selected) colors.accent else colors.textSecondary,
        tween(180),
        label = "tab_tint",
    )
    Column(
        modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(18.dp))
            .background(pillBg)
            .clickable(role = Role.Tab, onClick = onClick)
            .semantics { this.selected = selected }
            .padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box {
            Icon(icon, null, Modifier.size(21.dp), tint = tint)
            if (badgeDot) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(colors.signal),
                )
            }
        }
        Spacer(Modifier.height(3.dp))
        Text(label, style = Jarvis.type.label, color = tint, maxLines = 1)
    }
}

private const val SETTINGS_FADE_MS = 220
private const val ENTER_MS = 420
private const val LEAVE_MS = 180
private const val OVERLAP_MS = 90

internal fun NavBackStack<NavKey>.openOnce(key: NavKey) {
    if (lastOrNull() != key) add(key)
}

@Composable
internal fun JarvisNavDisplay(
    backStack: NavBackStack<NavKey>,
    onBack: () -> Unit,
    entryProvider: (NavKey) -> NavEntry<NavKey>,
) {
    val current = backStack.last()
    val latestBack by rememberUpdatedState(onBack)
    val entries = rememberDecoratedNavEntries(
        backStack = backStack,
        entryDecorators = listOf(rememberSaveableStateHolderNavEntryDecorator()),
        entryProvider = { key ->
            val entry = entryProvider(key)
            NavEntry(navEntry = entry) {
                val lifecycle = LocalLifecycleOwner.current.lifecycle
                // A fading page or a late completion (e.g. forgetting glasses) no longer owns Back.
                val leave = remember(key, lifecycle) {
                    {
                        if (backStack.lastOrNull() == key && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                            latestBack()
                        }
                    }
                }
                CompositionLocalProvider(LocalBack provides leave) {
                    // Catch hits in the gaps so a tap never reaches a page below the current one.
                    Box(Modifier.fillMaxSize().pointerInput(key) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                if (backStack.lastOrNull() != key) event.changes.forEach { it.consume() }
                            }
                        }
                    }) { entry.Content() }
                }
            }
        },
    )
    val scenes = rememberSceneState(
        entries = entries,
        sceneStrategies = listOf(SinglePaneSceneStrategy()),
        onBack = onBack,
    )
    // Only committed back events change the stack. Keep gesture progress out of NavDisplay
    // so dragging cannot compose the previous screen or restart its effects.
    // Register before the screen so its own back handler (e.g. gallery selection) wins.
    BackHandler(enabled = backStack.size > 1) {
        if (backStack.lastOrNull() == current) onBack()
    }
    NavDisplay(
        sceneState = scenes,
        navigationEventState = rememberNavigationEventState(SceneInfo(scenes.currentScene)),
        transitionSpec = {
            (fadeIn(tween(ENTER_MS, delayMillis = OVERLAP_MS, easing = SETTLE_EASE)) +
                scaleIn(tween(ENTER_MS, delayMillis = OVERLAP_MS, easing = SETTLE_EASE), initialScale = 0.96f))
                .togetherWith(fadeOut(tween(LEAVE_MS)) + scaleOut(tween(LEAVE_MS), targetScale = 1.02f))
        },
        popTransitionSpec = {
            (EnterTransition.None togetherWith fadeOut(tween(LEAVE_MS, easing = SETTLE_EASE)))
                .apply { targetContentZIndex = -1f }
        },
    )
}

private fun crossFade(ms: Int) =
    NavDisplay.transitionSpec { fadeIn(tween(ms)) togetherWith fadeOut(tween(ms)) }

/** The first launch, before any glasses are set up or the setup was ever closed: it opens on the welcome. */
private fun firstRun(context: Context): Boolean =
    !context.getSharedPreferences(ONBOARDING, Context.MODE_PRIVATE).getBoolean(DONE, false) &&
        File(context.filesDir, IdentityStore.DIRECTORY).list().isNullOrEmpty()

private fun onboarded(context: Context) {
    context.getSharedPreferences(ONBOARDING, Context.MODE_PRIVATE).edit().putBoolean(DONE, true).apply()
}

private const val ONBOARDING = "onboarding"
private const val DONE = "done"

/** Back home with nothing above it, connecting to the glasses just set up. */
private fun finishSetUp(context: Context, backStack: NavBackStack<NavKey>, target: GlassesTarget) {
    backStack.retainAll { it == HomeKey }
    if (backStack.isEmpty()) backStack.add(HomeKey)
    GlassesService.start(context, target)
}
