package com.parallelarc.jarvis.setup

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.parallelarc.jarvis.R
import com.parallelarc.jarvis.connection.GlassesService
import com.parallelarc.jarvis.core.connection.GlassesTarget
import com.parallelarc.jarvis.core.design.Jarvis
import com.parallelarc.jarvis.core.identity.IdentityStore
import com.parallelarc.jarvis.core.identity.provision.ProvisionStep
import com.parallelarc.jarvis.log.EventLog
import com.parallelarc.jarvis.login.MetaLogin
import com.parallelarc.jarvis.settings.CARD_RADIUS
import com.parallelarc.jarvis.settings.Hairline
import com.parallelarc.jarvis.notify.NotifyChoice
import com.parallelarc.jarvis.settings.Need
import com.parallelarc.jarvis.settings.phoneNeeds
import com.parallelarc.jarvis.settings.ProgressBar
import com.parallelarc.jarvis.settings.Spinner
import com.parallelarc.jarvis.settings.WidePill
import com.parallelarc.jarvis.settings.openAppPage
import com.parallelarc.jarvis.settings.openListenerPage
import com.parallelarc.jarvis.stage.LocalStage
import com.parallelarc.jarvis.stage.SETTLE_EASE
import com.parallelarc.jarvis.stage.StageDebug
import com.parallelarc.jarvis.ui.JarvisIcons
import com.parallelarc.jarvis.ui.asHeading
import com.parallelarc.jarvis.ui.rememberHaptics
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The setup's pages, in order. */
enum class Page { WELCOME, ACCESS, LOGIN, PAIRING, LINKING }

@HiltViewModel
class OnboardingViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    notifyChoice: NotifyChoice,
    val login: MetaLogin,
    val provisioner: Provisioner,
    private val nearby: NearbyGlasses,
    private val store: IdentityStore,
    private val log: EventLog,
) : ViewModel() {
    var page by mutableStateOf(Page.WELCOME)
        private set
    private val history = mutableListOf<Page>()

    // Nearby Wi-Fi is bundled with nearby devices in the Android dialog.
    val needs = phoneNeeds(notifyChoice.enabled.value) - Need.WIFI

    /** Needs already asked for once on the access page: the walk moves past them, granted or not. */
    var asked by mutableStateOf(emptySet<Need>())
    val heard = MutableStateFlow<List<NearbyPair>>(emptyList())
    var bonded by mutableStateOf(emptyList<NearbyPair>())
        private set
    var setUpHere by mutableStateOf(emptySet<String>())
        private set
    var bluetoothOff by mutableStateOf(false)
        private set
    var chosen by mutableStateOf<NearbyPair?>(null)
        private set
    var bonding by mutableStateOf(false)
        private set
    private var bondJob: Job? = null
    var bondFailure by mutableStateOf<BondFailed.Why?>(null)
        private set
    /** Meta's login page was opened from here: once logged in, the setup goes on by itself. */
    var loginOpened by mutableStateOf(false)
    var checkingPair by mutableStateOf(true)
        private set
    var protectedPair by mutableStateOf(false)
        private set
    var importing by mutableStateOf(false)
        private set
    var importFailed by mutableStateOf(false)
        private set
    var configRevision by mutableIntStateOf(0)
        private set
    private var watching: Job? = null
    private var firstRun = false
    private var pairCheckJob: Job? = null
    private var guardJob: Job? = null

    /** True once [begin] has run on this model. */
    var begun = false
        private set

    init {
        provisioner.reset()
        viewModelScope.launch {
            provisioner.status.collect { state ->
                if (state is Provisioner.Status.Failed && state.protectedPair) protect()
            }
        }
    }

    private fun checkPair() {
        pairCheckJob?.cancel()
        pairCheckJob = viewModelScope.launch {
            if (pairExists()) protect()
            checkingPair = false
        }
    }

    private suspend fun pairExists(): Boolean = withContext(Dispatchers.IO) {
        try {
            store.hasPairRecord()
        } catch (stop: CancellationException) {
            throw stop
        } catch (_: Exception) {
            true
        }
    }

    private fun guarded(action: () -> Unit) {
        if (protectedPair || importing) return
        guardJob?.cancel()
        guardJob = viewModelScope.launch {
            if (pairExists()) protect() else if (!protectedPair) action()
        }
    }

    private fun protect() {
        checkingPair = false
        protectedPair = true
        guardJob?.cancel()
        pairCheckJob?.cancel()
        watching?.cancel()
        watching = null
    }

    /** A fresh setup: from the welcome on the first run, otherwise from the first page with something to do. */
    fun begin(welcome: Boolean, changeOwner: Boolean) {
        begun = true
        history.clear()
        asked = emptySet()
        loginOpened = false
        chosen = null
        bondFailure = null
        login.refresh()
        firstRun = welcome
        page = when {
            welcome -> Page.WELCOME
            // An old navigation stack may still ask to open the login step.
            changeOwner -> Page.LOGIN
            else -> after(Page.WELCOME)
        }
        checkPair()
    }

    fun next() = go(after(page))

    fun go(to: Page) {
        if (to == page) return
        guarded {
            val allowed = when (to) {
                Page.PAIRING -> login.canProvision()
                Page.LINKING -> chosen != null
                else -> true
            }
            if (allowed) {
                history += page
                page = to
            }
        }
    }

    /** One page back; false when there is none, and the setup should close. */
    fun back(): Boolean {
        page = history.removeLastOrNull() ?: return false
        return true
    }

    private fun after(from: Page): Page = when {
        from == Page.WELCOME -> if (firstRun || !Need.NEARBY.granted(context)) Page.ACCESS else after(Page.ACCESS)
        from == Page.ACCESS && !login.canProvision() -> Page.LOGIN
        from.ordinal < Page.PAIRING.ordinal -> Page.PAIRING
        else -> Page.LINKING
    }

    /** Listens for glasses while the pairing page is up. */
    fun watch() {
        if (protectedPair) return
        watching?.cancel()
        watching = viewModelScope.launch {
            if (pairExists()) {
                protect()
                return@launch
            }
            bonded = withContext(Dispatchers.IO) { nearby.bonded() }
            setUpHere = withContext(Dispatchers.IO) { runCatching { listOfNotNull(store.chosen()?.glassesAddress?.uppercase()).toSet() }.getOrDefault(emptySet()) }
            var lastError: String? = null
            while (true) {
                if (!nearby.enabled) {
                    bluetoothOff = true
                    heard.value = emptyList()
                    delay(1_500)
                    continue
                }
                if (bluetoothOff) bonded = withContext(Dispatchers.IO) { nearby.bonded() }
                bluetoothOff = false
                try {
                    nearby.scan().collect { found ->
                        heard.value = found
                    }
                } catch (stop: CancellationException) {
                    throw stop
                } catch (failed: Exception) {
                    if (failed.message != lastError) {
                        lastError = failed.message
                        log.add("Setup: Bluetooth scan failed")
                    }
                    if (nearby.enabled) delay(3_000)
                }
            }
        }
    }

    fun stopWatching() {
        watching?.cancel()
        watching = null
    }

    fun choose(pair: NearbyPair) {
        if (bondJob?.isActive == true || provisioner.status.value is Provisioner.Status.Running) return
        chosen = pair
        guarded {
            if (chosen == pair) {
                if (page != Page.LINKING) {
                    history += page
                    page = Page.LINKING
                }
                linkNow(pair)
            }
        }
    }

    /** The pair is owned by another account: log out and back to the login, with back going to the pairing page. */
    fun otherAccount() {
        guarded {
            provisioner.reset()
            login.logOut()
            chosen = null
            page = Page.LOGIN
        }
    }

    fun connect(target: GlassesTarget) = GlassesService.start(context, target)

    fun openLogin(onLogin: () -> Unit) {
        guarded {
            loginOpened = true
            login.begin()
            onLogin()
        }
    }

    fun switchAccount(onLogin: () -> Unit) {
        guarded {
            login.logOut()
            loginOpened = true
            login.begin()
            onLogin()
        }
    }

    fun importConfig(uri: Uri) {
        if (importing || protectedPair) return
        importing = true
        importFailed = false
        viewModelScope.launch {
            try {
                if (pairExists()) {
                    protect()
                    return@launch
                }
                withContext(Dispatchers.IO) {
                    val input = context.contentResolver.openInputStream(uri) ?: throw IllegalStateException()
                    input.use { login.importPairingConfig(it) }
                }
                login.refresh()
                configRevision++
            } catch (stop: CancellationException) {
                throw stop
            } catch (_: Exception) {
                importFailed = true
            } finally {
                importing = false
            }
        }
    }

    /** Bond the chosen pair if it is not, then make this phone its owner. */
    fun link() {
        val pair = chosen ?: return
        if (bondJob?.isActive == true || provisioner.status.value is Provisioner.Status.Running) return
        guarded { if (chosen == pair) linkNow(pair) }
    }

    private fun linkNow(pair: NearbyPair) {
        if (!login.canProvision()) {
            page = Page.LOGIN
            return
        }
        if (bondJob?.isActive == true || provisioner.status.value is Provisioner.Status.Running) return
        bondFailure = null
        bondJob = viewModelScope.launch {
            bonding = true
            val address = try {
                if (pairExists()) {
                    protect()
                    return@launch
                }
                provisioner.reset()
                nearby.bond(pair.address, newLink = true)
            } catch (failed: BondFailed) {
                bondFailure = failed.why
                return@launch
            } finally {
                bonding = false
            }
            provisioner.start(address)
        }
    }

    /** Gives up a bond still waiting on the glasses. */
    fun stopBond() {
        guardJob?.cancel()
        if (!bonding) return
        bondJob?.cancel()
        chosen?.let { nearby.cancelBond(it.address) }
    }

    override fun onCleared() {
        try {
            login.clearPairingConfig()
        } finally {
            super.onCleared()
        }
    }
}

/** Device setup: welcome, access, login, pairing, then the change of owner. */
@Composable
fun OnboardingScreen(
    welcome: Boolean,
    login: Boolean,
    onLogin: () -> Unit,
    onRestore: () -> Unit = {},
    onEventLog: () -> Unit,
    onDone: (GlassesTarget) -> Unit,
    onLeave: () -> Unit,
    model: OnboardingViewModel = hiltViewModel(),
) {
    // Once per model: back from the login page it goes on where it was.
    if (!model.begun) model.begin(welcome, login)
    val debugPage by StageDebug.onboardingPage.collectAsStateWithLifecycle()
    LaunchedEffect(debugPage) { debugPage?.let { p -> Page.entries.firstOrNull { it.name == p }?.let(model::go) } }

    val page = model.page
    val intro = LocalStage.current.intro
    val haptics = rememberHaptics()
    val status by model.provisioner.status.collectAsStateWithLifecycle()
    val busy = page == Page.LINKING && status is Provisioner.Status.Running
    val done = status as? Provisioner.Status.Done
    // Back does nothing mid-handover, which it would cut half done; once the pair is owned it finishes, as Open does.
    BackHandler {
        when {
            model.protectedPair -> onLeave()
            busy -> Unit
            done != null && page == Page.LINKING -> {
                model.provisioner.reset()
                onDone(done.target)
            }
            else -> {
                model.stopBond()
                if (!model.back()) onLeave()
            }
        }
    }

    // The welcome opens on the mark: at launch it is already playing, opened later it plays again from here.
    val withMark = remember { welcome && page == Page.WELCOME }
    val replay = remember { (withMark && !intro.showing).also { if (it) intro.arm() } }
    LaunchedEffect(Unit) { if (replay) intro.play { haptics.tick(0.4f) } }

    val context = LocalContext.current
    var accessTick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        accessTick++
        onPauseOrDispose { }
    }
    val granted = remember(accessTick) { model.needs.count { it.granted(context) } }
    val failed = page == Page.LINKING && (model.bondFailure != null || status is Provisioner.Status.Failed)
    LaunchedEffect(done != null) { if (done != null) haptics.connected() }
    LaunchedEffect(failed) { if (failed) haptics.error() }
    LaunchedEffect(granted) {
        if (granted > 0 && page == Page.ACCESS) haptics.tick(0.6f)
    }

    Box(Modifier.fillMaxSize()) {
        val top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
        val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        val frame = Modifier.fillMaxSize().padding(top = top + 24.dp, bottom = bottom + 20.dp).padding(horizontal = 24.dp)
        if (model.checkingPair) {
            Box(frame, contentAlignment = Alignment.Center) { Spinner() }
        } else if (model.protectedPair) {
            ProtectedPage(onRestore, frame)
        } else {
            AnimatedContent(
                targetState = page,
                transitionSpec = {
                    (fadeIn(tween(520, delayMillis = 160)) + slideInVertically(tween(620, delayMillis = 160, easing = SETTLE_EASE)) { it / 14 })
                        .togetherWith(fadeOut(tween(200)))
                },
                label = "page",
            ) { shown ->
                when (shown) {
                    Page.WELCOME -> WelcomePage(welcome, frame, before = { if (withMark) intro.awaitLetGo() }, onBegin = { model.next() }, onRestore = onRestore)
                    Page.ACCESS -> AccessPage(model, accessTick, { accessTick++ }, frame)
                    Page.LOGIN -> LoginPage(model, onLogin, onEventLog, onRestore, frame)
                    Page.PAIRING -> PairingPage(model, frame)
                    Page.LINKING -> LinkingPage(model, status, onDone, frame)
                }
            }
        }
    }
}

/** Welcome actions appear as the launch mark fades. */
@Composable
private fun WelcomePage(firstRun: Boolean, modifier: Modifier, before: suspend () -> Unit, onBegin: () -> Unit, onRestore: () -> Unit) {
    val rise = remember { Animatable(if (firstRun) 0f else 1f) }
    LaunchedEffect(Unit) {
        before()
        rise.animateTo(1f, tween(900, easing = SETTLE_EASE))
    }
    Column(modifier, verticalArrangement = Arrangement.Center) {
        Column(Modifier.graphicsLayer { alpha = rise.value; translationY = (1f - rise.value) * 28.dp.toPx() }) {
            Text(stringResource(R.string.app_name), style = Jarvis.type.display, color = Jarvis.colors.textPrimary, modifier = Modifier.asHeading())
            Spacer(Modifier.height(36.dp))
            WidePill(stringResource(R.string.onboard_begin), onBegin, Modifier.fillMaxWidth())
            Spacer(Modifier.height(12.dp))
            WidePill(stringResource(R.string.onboard_restore), onRestore, Modifier.fillMaxWidth(), quiet = true)
        }
    }
}

/** An existing or unreadable pair record belongs to another setup. */
@Composable
private fun ProtectedPage(onRestore: () -> Unit, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.Center) {
        Text(stringResource(R.string.pair_protected_title), style = Jarvis.type.title, color = Jarvis.colors.textPrimary, modifier = Modifier.asHeading())
        Text(stringResource(R.string.pair_protected_message), style = Jarvis.type.body, color = Jarvis.colors.textSecondary, modifier = Modifier.padding(top = 10.dp))
        Spacer(Modifier.height(32.dp))
        WidePill(stringResource(R.string.pair_protected_restore), onRestore, Modifier.fillMaxWidth())
    }
}

/** What the phone is asked for, one at a time, each with its reason. */
@Composable
private fun AccessPage(model: OnboardingViewModel, tick: Int, onAnswered: () -> Unit, modifier: Modifier) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val given = remember(tick) { model.needs.filter { it.granted(context) }.toSet() }
    // Nearby devices stays first until it is given.
    val next = model.needs.firstOrNull {
        it !in given && (it == Need.NEARBY || it !in model.asked)
    }
    var asking by remember { mutableStateOf<Need?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        val need = asking
        // Refused for good, Android asks no more: Jarvis's own page is the way left.
        val refused = need == Need.NEARBY && Need.NEARBY.ask(context).none { result[it] == true }
        if (refused && activity?.shouldShowRequestPermissionRationale(Manifest.permission.BLUETOOTH_SCAN) == false) openAppPage(context)
        onAnswered()
    }
    fun ask(need: Need) {
        model.asked += need
        asking = need
        val wanted = need.ask(context) + if (need == Need.NEARBY) Need.WIFI.ask(context) else emptyArray()
        if (wanted.isEmpty()) openListenerPage(context) else launcher.launch(wanted)
    }

    Column(modifier) {
        Text(stringResource(R.string.onboard_access_title), style = Jarvis.type.title, color = Jarvis.colors.textPrimary, modifier = Modifier.asHeading())
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(top = 20.dp)) {
            for (need in model.needs) AccessRow(need, need in given, need == next, onClick = { ask(need) })
        }
        Row(Modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            // "Not now" slides in beside Allow for what can wait, and out again when only Continue is left.
            AnimatedVisibility(
                visible = next != null && next != Need.NEARBY,
                enter = fadeIn(tween(240)) + expandHorizontally(tween(320, easing = SETTLE_EASE)),
                exit = fadeOut(tween(160)) + shrinkHorizontally(tween(280, easing = SETTLE_EASE)),
            ) {
                Row {
                    WidePill(stringResource(R.string.onboard_skip), { next?.let { model.asked += it } }, quiet = true)
                    Spacer(Modifier.width(12.dp))
                }
            }
            if (next != null) WidePill(stringResource(R.string.allow), { ask(next) }, Modifier.weight(1f))
            else WidePill(stringResource(R.string.onboard_continue), { model.next() }, Modifier.weight(1f))
        }
    }
}

@Composable
private fun AccessRow(need: Need, given: Boolean, current: Boolean, onClick: () -> Unit) {
    val colors = Jarvis.colors
    val titleColour by animateColorAsState(if (given || current) colors.textPrimary else colors.textSecondary, tween(300), label = "title")
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).clickable(enabled = !given, onClick = onClick).padding(vertical = 13.dp),
        verticalAlignment = Alignment.Top,
    ) {
        val fill by animateFloatAsState(if (given) 1f else 0f, spring(dampingRatio = 0.55f, stiffness = 380f), label = "check")
        Box(
            Modifier.padding(top = 1.dp).size(22.dp)
                .border(1.5.dp, if (current) Color.White else colors.control, CircleShape)
                .graphicsLayer { scaleX = 0.6f + 0.4f * fill; scaleY = scaleX }
                .clip(CircleShape)
                .background(Color.White.copy(alpha = fill)),
            contentAlignment = Alignment.Center,
        ) {
            if (given) Icon(JarvisIcons.Check, stringResource(R.string.access_allowed), Modifier.size(16.dp), tint = Color.Black)
        }
        Column(Modifier.padding(start = 14.dp).weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(need.title), style = Jarvis.type.body, color = titleColour)
                if (need == Need.NEARBY && !given) {
                    Text(stringResource(R.string.onboard_needed), style = Jarvis.type.label, color = colors.textTertiary, modifier = Modifier.padding(start = 8.dp))
                }
            }
            AnimatedVisibility(current) {
                Text(stringResource(need.why), style = Jarvis.type.label, color = colors.textSecondary, modifier = Modifier.padding(top = 3.dp))
            }
        }
    }
}

/** The Meta login, on Meta's own page; back here it goes on by itself. */
@Composable
private fun LoginPage(model: OnboardingViewModel, onLogin: () -> Unit, onEventLog: () -> Unit, onRestore: () -> Unit, modifier: Modifier) {
    val status by model.login.status.collectAsStateWithLifecycle()
    val configured = remember(model.configRevision, status) {
        model.login.canSignIn() || model.login.canProvision()
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) model.importConfig(uri)
    }
    if (!configured) {
        Column(modifier) {
            Text(stringResource(R.string.pair_config_title), style = Jarvis.type.title, color = Jarvis.colors.textPrimary, modifier = Modifier.asHeading())
            Text(stringResource(R.string.pair_config_message), style = Jarvis.type.body, color = Jarvis.colors.textPrimary, modifier = Modifier.padding(top = 20.dp))
            if (model.importFailed) {
                Text(stringResource(R.string.pair_config_failed), style = Jarvis.type.label, color = Jarvis.colors.textSecondary, modifier = Modifier.padding(top = 12.dp))
            }
            Spacer(Modifier.weight(1f))
            WidePill(
                stringResource(if (model.importing) R.string.pair_config_importing else R.string.pair_config_import),
                { picker.launch(arrayOf("text/plain", "application/x-java-properties", "application/octet-stream")) },
                Modifier.fillMaxWidth(),
                busy = model.importing,
            )
            Spacer(Modifier.height(12.dp))
            WidePill(stringResource(R.string.onboard_restore), onRestore, Modifier.fillMaxWidth(), quiet = true)
        }
        return
    }
    LaunchedEffect(status, model.loginOpened) {
        if (model.loginOpened && status == MetaLogin.Status.LoggedIn) {
            delay(700)
            model.loginOpened = false
            model.next()
        }
    }
    val open = { model.openLogin(onLogin) }
    Column(modifier) {
        Text(stringResource(R.string.onboard_login_title), style = Jarvis.type.title, color = Jarvis.colors.textPrimary, modifier = Modifier.asHeading())
        val line = when (status) {
            MetaLogin.Status.LoggedIn -> stringResource(R.string.onboard_login_done)
            MetaLogin.Status.Failed -> stringResource(R.string.onboard_login_failed)
            MetaLogin.Status.Working, MetaLogin.Status.LoggedOut -> null
        }
        if (line != null) Text(line, style = Jarvis.type.body, color = Jarvis.colors.textPrimary, modifier = Modifier.padding(top = 20.dp))
        Spacer(Modifier.weight(1f))
        if (status == MetaLogin.Status.LoggedIn) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (model.login.canSignIn()) {
                    WidePill(stringResource(R.string.onboard_login_other), { model.switchAccount(onLogin) }, quiet = true)
                    Spacer(Modifier.width(12.dp))
                }
                WidePill(stringResource(R.string.onboard_continue), { model.next() }, Modifier.weight(1f))
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                // A login that failed or came back undone can be read in the log.
                if (status == MetaLogin.Status.Failed || (model.loginOpened && status == MetaLogin.Status.LoggedOut)) {
                    WidePill(stringResource(R.string.onboard_login_log), onEventLog, quiet = true)
                    Spacer(Modifier.width(12.dp))
                }
                WidePill(stringResource(R.string.onboard_login_button), open, Modifier.weight(1f), busy = status == MetaLogin.Status.Working)
            }
        }
    }
}

/** Pairing instructions and nearby glasses. */
@Composable
private fun PairingPage(model: OnboardingViewModel, modifier: Modifier) {
    DisposableEffect(model) {
        model.watch()
        onDispose { model.stopWatching() }
    }
    val heard by model.heard.collectAsStateWithLifecycle()
    val pairs = remember(heard, model.bonded) {
        val byAddress = heard.associateBy { it.address }
        // First heard first, so rows do not swap under the finger as signal strength moves.
        heard.sortedByDescending { it.pairing } +
            model.bonded.filter { it.address !in byAddress }
    }
    var waited by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(HELP_AFTER_MS)
        waited = true
    }
    val context = LocalContext.current
    // Highlight the three instructions and count down the button hold without a frame callback.
    val debugTime by StageDebug.demoAt.collectAsStateWithLifecycle()
    var elapsed by remember { mutableIntStateOf(0) }
    LaunchedEffect(debugTime, elapsed) {
        if (debugTime == null) {
            delay(1_000)
            elapsed = (elapsed + 1) % PAIRING_LOOP_SECONDS
        }
    }
    val second = debugTime?.toInt() ?: elapsed
    val line = PAIRING_STEPS.indexOfLast { it <= second }
    val seconds = if (line == 1) PAIRING_STEPS[2] - second else null

    Column(modifier) {
        Text(stringResource(R.string.onboard_pair_title), style = Jarvis.type.title, color = Jarvis.colors.textPrimary, modifier = Modifier.asHeading())
        Column(Modifier.padding(top = 16.dp)) {
            val lines = listOf(R.string.onboard_pair_fold, R.string.onboard_pair_hold, R.string.onboard_pair_blink)
            lines.forEachIndexed { i, text ->
                StepLine(i + 1, stringResource(text), i == line, if (i == 1) seconds else null) { elapsed = PAIRING_STEPS[i] }
            }
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(top = 18.dp)) {
            when {
                model.bluetoothOff -> Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.onboard_bluetooth_off), style = Jarvis.type.body, color = Jarvis.colors.textPrimary, modifier = Modifier.weight(1f))
                    WidePill(stringResource(R.string.onboard_turn_on), {
                        runCatching { context.startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    }, Modifier.width(140.dp))
                }
                pairs.isEmpty() -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Spinner()
                        Text(stringResource(R.string.onboard_looking), style = Jarvis.type.body, color = Jarvis.colors.textSecondary, modifier = Modifier.padding(start = 12.dp))
                    }
                    AnimatedVisibility(waited, enter = fadeIn(tween(600))) {
                        Text(stringResource(R.string.onboard_not_found), style = Jarvis.type.label, color = Jarvis.colors.textTertiary, modifier = Modifier.padding(top = 12.dp))
                    }
                }
                else -> {
                    Text(stringResource(R.string.onboard_nearby), style = Jarvis.type.label, color = Jarvis.colors.textSecondary, modifier = Modifier.asHeading().padding(bottom = 8.dp))
                    Column(Modifier.clip(RoundedCornerShape(CARD_RADIUS)).background(Jarvis.colors.raised)) {
                        pairs.forEachIndexed { i, pair ->
                            if (i > 0) Hairline()
                            PairRow(pair, pair.address.uppercase() in model.setUpHere) { model.choose(pair) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StepLine(index: Int, text: String, current: Boolean, seconds: Int?, onClick: () -> Unit) {
    val colors = Jarvis.colors
    val colour by animateColorAsState(if (current) colors.textPrimary else colors.textTertiary, tween(400), label = "line")
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 6.dp), verticalAlignment = Alignment.Top) {
        Text("$index", style = Jarvis.type.label, color = colour, modifier = Modifier.width(22.dp).padding(top = 3.dp))
        Text(text, style = Jarvis.type.body, color = colour, modifier = Modifier.weight(1f))
        if (seconds != null && current) {
            Text(stringResource(R.string.onboard_pair_seconds, seconds), style = Jarvis.type.label, color = colors.textPrimary, modifier = Modifier.padding(start = 10.dp, top = 3.dp))
        }
    }
}

@Composable
private fun PairRow(pair: NearbyPair, setUpHere: Boolean, onClick: () -> Unit) {
    val colors = Jarvis.colors
    val state = when {
        setUpHere -> R.string.onboard_set_up_here
        pair.pairing -> R.string.onboard_ready_to_pair
        pair.bonded -> R.string.onboard_paired_here
        else -> R.string.onboard_not_pairing
    }
    val dim = !pair.pairing && !pair.bonded && !setUpHere
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 14.dp).alpha(if (dim) 0.5f else 1f),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(pair.name, style = Jarvis.type.body, color = colors.textPrimary)
            Text(stringResource(state), style = Jarvis.type.label, color = if (state == R.string.onboard_ready_to_pair) colors.textPrimary else colors.textSecondary, modifier = Modifier.padding(top = 2.dp))
        }
        pair.rssi?.let { SignalBars(it) }
        Icon(JarvisIcons.Chevron, null, Modifier.padding(start = 10.dp).size(16.dp), tint = colors.textTertiary)
    }
}

/** Three bars for how loud the glasses are heard. */
@Composable
private fun SignalBars(rssi: Int) {
    val level = when {
        rssi > -60 -> 3
        rssi > -75 -> 2
        else -> 1
    }
    val on = Jarvis.colors.textPrimary
    val off = Jarvis.colors.control
    Canvas(Modifier.size(16.dp)) {
        val w = size.width / 5
        for (i in 0 until 3) {
            val h = size.height * (0.4f + 0.3f * i)
            drawRoundRect(
                if (i < level) on else off,
                topLeft = Offset(i * 2 * w, size.height - h),
                size = Size(w, h),
                cornerRadius = CornerRadius(w / 2),
            )
        }
    }
}

/** Bonding and ownership transfer progress, result and recovery actions. */
@Composable
private fun LinkingPage(model: OnboardingViewModel, status: Provisioner.Status, onDone: (GlassesTarget) -> Unit, modifier: Modifier) {
    val colors = Jarvis.colors
    val bondFailure = model.bondFailure
    val done = status as? Provisioner.Status.Done
    val failure = status as? Provisioner.Status.Failed
    val reached = (status as? Provisioner.Status.Running)?.reached.orEmpty()
    val enable = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { if (it.resultCode == Activity.RESULT_OK) model.link() }
    Column(modifier, verticalArrangement = Arrangement.Center) {
        when {
            done != null -> {
                Text(stringResource(R.string.onboard_ready), style = Jarvis.type.display, color = colors.textPrimary, modifier = Modifier.asHeading())
                Text(
                    stringResource(R.string.onboard_ready_sub, model.chosen?.name ?: stringResource(R.string.glasses_default_name)),
                    style = Jarvis.type.body, color = colors.textSecondary, modifier = Modifier.padding(top = 10.dp),
                )
                Spacer(Modifier.height(32.dp))
                LaunchedEffect(done.target) { model.connect(done.target) }
                val open = {
                    model.provisioner.reset()
                    onDone(done.target)
                }
                WidePill(stringResource(R.string.onboard_open), open, Modifier.fillMaxWidth())
            }
            bondFailure != null || failure != null -> {
                Text(stringResource(R.string.onboard_failed), style = Jarvis.type.title, color = colors.textPrimary, modifier = Modifier.asHeading())
                val reason = when (bondFailure) {
                    BondFailed.Why.REFUSED -> stringResource(R.string.onboard_bond_refused)
                    BondFailed.Why.NO_ANSWER -> stringResource(R.string.onboard_bond_no_answer)
                    BondFailed.Why.BLUETOOTH_OFF -> stringResource(R.string.onboard_bluetooth_off)
                    null -> if (failure?.wrongOwner == true) {
                        stringResource(R.string.onboard_wrong_owner)
                    } else {
                        failure?.reached?.lastOrNull()?.let { stringResource(R.string.onboard_stopped_at, stringResource(it.label())) }.orEmpty()
                    }
                }
                if (reason.isNotEmpty()) Text(reason, style = Jarvis.type.body, color = colors.textSecondary, modifier = Modifier.padding(top = 10.dp))
                Spacer(Modifier.height(32.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    WidePill(stringResource(R.string.onboard_choose_again), {
                        model.provisioner.reset()
                        model.back()
                    }, quiet = true)
                    Spacer(Modifier.width(12.dp))
                    when {
                        failure?.wrongOwner == true -> WidePill(stringResource(R.string.onboard_login_other), model::otherAccount, Modifier.weight(1f))
                        bondFailure == BondFailed.Why.BLUETOOTH_OFF -> WidePill(stringResource(R.string.onboard_turn_on), {
                            runCatching { enable.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) }
                        }, Modifier.weight(1f))
                        else -> WidePill(stringResource(R.string.try_again), { model.link() }, Modifier.weight(1f))
                    }
                }
            }
            else -> {
                val bonding = model.bonding || status == Provisioner.Status.Idle
                Text(
                    stringResource(if (bonding) R.string.onboard_linking_title else R.string.onboard_owning_title),
                    style = Jarvis.type.title, color = colors.textPrimary, modifier = Modifier.asHeading(),
                )
                AnimatedContent(
                    targetState = if (bonding) R.string.onboard_confirm else reached.lastOrNull()?.label() ?: R.string.onboard_step_connect,
                    transitionSpec = { fadeIn(tween(300, delayMillis = 120)) togetherWith fadeOut(tween(120)) },
                    label = "step",
                ) { text -> Text(stringResource(text), style = Jarvis.type.body, color = colors.textSecondary, modifier = Modifier.padding(top = 10.dp)) }
                val progress by animateFloatAsState(if (bonding) 0.04f else (reached.size + 0.5f) / ProvisionStep.entries.size, tween(600, easing = SETTLE_EASE), label = "progress")
                ProgressBar(progress, Modifier.padding(top = 22.dp))
                Text(stringResource(R.string.onboard_keep_close), style = Jarvis.type.label, color = colors.textTertiary, modifier = Modifier.padding(top = 14.dp))
            }
        }
    }
}

private fun ProvisionStep.label(): Int = when (this) {
    ProvisionStep.TOKEN -> R.string.onboard_step_meta
    ProvisionStep.CONNECT, ProvisionStep.SECURE_LINK, ProvisionStep.IDENTITY, ProvisionStep.SKIP_CHALLENGE -> R.string.onboard_step_connect
    ProvisionStep.PAIR_REQUEST, ProvisionStep.START_CHANGE_OWNER, ProvisionStep.PAIR, ProvisionStep.FINISH_CHANGE_OWNER -> R.string.onboard_step_finish
    ProvisionStep.PRESS_BUTTON -> R.string.onboard_step_press
}

private val PAIRING_STEPS = intArrayOf(0, 3, 8)
private const val PAIRING_LOOP_SECONDS = 13
private const val HELP_AFTER_MS = 25_000L
