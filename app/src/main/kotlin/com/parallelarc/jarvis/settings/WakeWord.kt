package com.parallelarc.jarvis.settings

import android.Manifest
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.parallelarc.jarvis.R
import com.parallelarc.jarvis.core.assistant.Assistant
import com.parallelarc.jarvis.core.assistant.AssistantPhase
import com.parallelarc.jarvis.core.connection.GlassesConnection
import com.parallelarc.jarvis.core.design.Jarvis
import com.parallelarc.jarvis.core.settings.GlassesSettings
import com.parallelarc.jarvis.core.settings.asBool
import com.parallelarc.jarvis.jarvis.OwnerPolicy
import com.parallelarc.jarvis.jarvis.OwnerProfile
import com.parallelarc.jarvis.jarvis.OwnerVoice
import com.parallelarc.jarvis.jarvis.VoiceMode
import com.parallelarc.jarvis.language.VOICE_KEY
import com.parallelarc.jarvis.pairs.pairPrefs
import com.parallelarc.jarvis.stage.StoryPage
import com.parallelarc.jarvis.ui.JarvisIcons
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/** Where a custom wake word enrolment is. */
sealed interface WakeStep {
    data object Phrase : WakeStep
    data class Take(val index: Int, val recording: Boolean = false, val missed: Boolean = false, val owner: Boolean = false) : WakeStep
    data object CheckingVoice : WakeStep
    data object VoiceSaved : WakeStep
    data object Enrolling : WakeStep
    data class Enrolled(val phrase: String) : WakeStep

    /** [why] is the glasses' own words when they gave any, else [fallback]. */
    data class Failed(val why: String?, val fallback: Int) : WakeStep
}

/** A custom wake word enrolled on the glasses: the phrase, three takes on their microphone, their answer. Each visit starts over. */
@HiltViewModel
class WakeWordModel @Inject constructor(
    private val assistant: Assistant,
    val settings: GlassesSettings,
    private val connection: GlassesConnection,
    @ApplicationContext private val context: Context,
) : ViewModel() {
    // Enrolled on the glasses: each pair has its own phrase.
    private val prefs = pairPrefs(context, PREFS, connection.pair.value)

    private val _enrolled = MutableStateFlow(prefs.getString(ENROLLED, null)?.ifBlank { null })

    /** The phrase last enrolled from here. */
    val enrolled: StateFlow<String?> = _enrolled.asStateFlow()

    private val _step = MutableStateFlow<WakeStep>(WakeStep.Phrase)
    val step: StateFlow<WakeStep> = _step.asStateFlow()

    private val _phrase = MutableStateFlow(prefs.getString(ENROLLED, null)?.ifBlank { null } ?: "Hey Jarvis")
    val phrase: StateFlow<String> = _phrase.asStateFlow()

    /** How loud the voice is in the take under way, 0 to 1. */
    val level: StateFlow<Float> = assistant.wakeWord.level

    val phase: StateFlow<AssistantPhase> = assistant.phase

    private var ownerPair: String? = null
    internal val pair = connection.pair
    internal val voiceMode = MutableStateFlow(OwnerProfile.mode(context, connection.pair.value))

    fun useSpeechOnly(pair: String) {
        if (pair != connection.pair.value) return
        if (_starting.value || _step.value != WakeStep.Phrase) return
        if (runCatching { OwnerProfile.useSpeechOnly(context, pair) }.isFailure) {
            _step.value = WakeStep.Failed(null, R.string.ww_change_failed)
        }
        voiceMode.value = OwnerProfile.mode(context, pair)
    }

    private val clips = mutableListOf<ByteArray>()
    private var session: String? = null
    private val _starting = MutableStateFlow(false)
    val starting = _starting.asStateFlow()
    private var recording: Job? = null
    private var closing: Job? = null
    private var visit = 0
    private var submittedId: String? = null
    private var submittedVisit = -1
    private var submittedPhrase = ""
    private val deciding = MutableStateFlow(false)
    val confirmingDiscard = deciding.asStateFlow()

    init {
        viewModelScope.launch {
            connection.pair.collect { pair ->
                if (ownerPair != null && ownerPair != pair) retry()
                voiceMode.value = OwnerProfile.mode(context, pair)
            }
        }
        // An answer arriving after a timeout belongs only to that submission.
        viewModelScope.launch {
            assistant.wakeWord.results.collect { result ->
                val id = submittedId ?: return@collect
                if (!result.success || !result.matches(id, submittedPhrase)) return@collect
                val name = result.wakeword.ifEmpty { submittedPhrase }
                keep(name)
                if (submittedVisit == visit && _step.value is WakeStep.Failed) _step.value = WakeStep.Enrolled(name)
            }
        }
    }

    private fun keep(name: String) {
        prefs.edit().putString(ENROLLED, name).apply()
        assistant.customWakePhrase = name
        _enrolled.value = name
    }

    fun turnOff() {
        settings.write(CWW_KEY, "false")
    }

    /** Ensure the glasses' low-power wake-word DSP HAL (`wakeword_enabled`) is powered on without changing the app-scoped wake chime. */
    fun enableHardwareWakeEngine() {
        settings.write("assistant_enabled", "true")
        settings.write("wakeword_enabled", "true")
        if (settings.value(VOICE_KEY)?.startsWith("en_US") != true) {
            settings.write(VOICE_KEY, "en_US.mai_03")
        }
    }

    fun enter() {
        if (_step.value == WakeStep.Enrolling) return
        retry()
        // A session left open by process death can prevent hardware wake.
        if (closing?.isActive != true) prefs.getStringSet(OPEN, null).orEmpty().forEach { close(it) }
    }

    fun leave() {
        visit++
        val active = recording
        recording = null
        active?.cancel()
        deciding.value = false
        ownerPair = null
        clips.forEach { it.fill(0) }
        clips.clear()
        endSession(active)
    }

    private fun endSession(after: Job? = null) {
        val id = session ?: return
        session = null
        close(id, after)
    }

    private fun close(id: String, after: Job? = null) {
        val previous = closing
        closing = lasting.launch {
            previous?.join()
            after?.join()
            if (assistant.wakeWord.end(id)) mark(id, open = false)
        }
    }

    private fun opened(id: String) = mark(id, open = true)

    private fun mark(id: String, open: Boolean) = synchronized(prefs) {
        val ids = prefs.getStringSet(OPEN, null).orEmpty()
        prefs.edit().putStringSet(OPEN, if (open) ids + id else ids - id).apply()
    }

    override fun onCleared() = leave()

    fun setPhrase(text: String) {
        if (!_starting.value && _step.value == WakeStep.Phrase) _phrase.value = text.trim()
    }

    fun begin(owner: Boolean = false) {
        val text = if (owner) "Hey Meta" else _phrase.value
        if (_step.value != WakeStep.Phrase || !validPhrase(text) || _starting.value) return
        if (owner) {
            ownerPair = connection.pair.value?.takeIf { it.isNotBlank() } ?: return
        } else enableHardwareWakeEngine()
        val origin = visit
        _starting.value = true
        viewModelScope.launch {
            try {
                closing?.join()
                if (origin != visit) return@launch
                val id = withContext(NonCancellable) { assistant.wakeWord.begin(text) }?.also(::opened)
                if (!isActive || origin != visit) {
                    if (id != null) close(id)
                    return@launch
                }
                session = id
                _step.value = if (id == null) WakeStep.Failed(null, R.string.ww_no_link) else WakeStep.Take(0, owner = owner)
            } finally {
                _starting.value = false
            }
        }
    }

    fun confirmDiscard(show: Boolean) {
        deciding.value = show
    }

    fun record() {
        val take = _step.value as? WakeStep.Take ?: return
        if (take.recording || session == null) return
        val origin = visit
        _step.value = take.copy(recording = true, missed = false)
        recording = viewModelScope.launch {
            val clip = if (take.owner) assistant.wakeWord.record(5_000L) else assistant.wakeWord.record()
            // The last sample must not submit while the user is choosing whether to discard.
            deciding.first { !it }
            if (!isActive || visit != origin) return@launch
            if (clip == null || clip.size < MIN_BYTES) {
                _step.value = take.copy(recording = false, missed = true)
                return@launch
            }
            clips += clip
            val total = if (take.owner) OwnerPolicy.ENROLLMENT_STEPS else TAKES
            when {
                clips.size < total -> _step.value = WakeStep.Take(clips.size, owner = take.owner)
                take.owner -> saveOwner()
                else -> enroll()
            }
        }
    }

    private suspend fun saveOwner() {
        val pair = ownerPair ?: return
        _step.value = WakeStep.CheckingVoice
        endSession()
        val samples = clips.toList()
        clips.clear()
        try {
            val vector = withContext(Dispatchers.Default) { OwnerVoice.enrollment(context, samples) }
            deciding.first { !it }
            if (pair != connection.pair.value || pair != ownerPair) return
            if (vector == null) {
                _step.value = WakeStep.Failed(null, R.string.ww_owner_failed)
                return
            }
            withContext(Dispatchers.IO) { OwnerProfile.save(context, pair, vector) }
            voiceMode.value = VoiceMode.OWNER
            _step.value = WakeStep.VoiceSaved
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Throwable) {
            _step.value = WakeStep.Failed(null, R.string.ww_owner_unavailable)
        } finally {
            samples.forEach { it.fill(0) }
        }
    }

    private suspend fun enroll() {
        _step.value = WakeStep.Enrolling
        val text = _phrase.value
        recording = null
        val id = UUID.randomUUID().toString()
        submittedId = id
        submittedVisit = visit
        submittedPhrase = text
        val samples = clips.toList()
        clips.clear()
        val result = try {
            assistant.wakeWord.enroll(text, samples, id)
        } finally {
            endSession()
        }
        if (result?.success == true) {
            val name = result.wakeword.ifEmpty { text }
            keep(name)
            settings.writeQuietly(CWW_KEY, "true")
            settings.writeQuietly("assistant_enabled", "true")
            settings.writeQuietly("wakeword_enabled", "true")
            _step.value = WakeStep.Enrolled(name)
        } else if (_step.value is WakeStep.Enrolling) {
            _step.value = WakeStep.Failed(result?.error?.ifEmpty { null }, R.string.ww_failed_body)
        }
    }

    fun retry() {
        leave()
        _step.value = WakeStep.Phrase
    }

    companion object {
        const val TAKES = 3
        const val MIN_LETTERS = 4
        const val PREFS = "wake_word"

        /** Any phrase the wearer records, one word or several, of at least [MIN_LETTERS] letters. */
        fun validPhrase(text: String): Boolean = text.trim().length >= MIN_LETTERS
        // A quarter second of 16 kHz 16-bit audio: anything shorter is no phrase.
        private const val MIN_BYTES = 8_000
        const val ENROLLED = "enrolled"
        private const val OPEN = "open_sessions"
        private val lasting = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }
}

/** Wake word enrolment: the phrase, three takes, the glasses' answer. */
@Composable
fun WakeWordScreen(model: WakeWordModel = hiltViewModel()) = SettingsHost() {
    val step by model.step.collectAsStateWithLifecycle()
    val phrase by model.phrase.collectAsStateWithLifecycle()
    val host = LocalHost.current
    var editing by remember { mutableStateOf(false) }
    DisposableEffect(model) {
        model.enter()
        onDispose { model.leave() }
    }

    // A take that came back with nothing, a take that counted, the end either way.
    val beat = when (val s = step) {
        is WakeStep.Take -> if (s.missed) "missed-${s.index}" else "take-${s.index}"
        else -> s::class.simpleName.orEmpty()
    }
    LaunchedEffect(beat) {
        when (val s = step) {
            is WakeStep.Take -> when {
                s.missed -> host.haptics.error()
                s.index > 0 && !s.recording -> host.haptics.tick(0.7f)
            }
            is WakeStep.Enrolled -> host.haptics.connected()
            is WakeStep.Failed -> host.haptics.error()
            else -> Unit
        }
    }

    val back = LocalBack.current
    val discarding by model.confirmingDiscard.collectAsStateWithLifecycle()
    var leaving by remember(step) { mutableStateOf(false) }
    val goBack: () -> Unit = {
        when (val current = model.step.value) {
            is WakeStep.Take -> if (current.recording || current.index > 0) model.confirmDiscard(true) else model.retry()
            WakeStep.Enrolling -> leaving = true
            WakeStep.CheckingVoice -> Unit
            else -> back()
        }
    }
    BackHandler(onBack = goBack)
    CompositionLocalProvider(LocalBack provides goBack) {
        StoryPage(
            stringResource(R.string.ww_title), step,
            key = { it::class to (it as? WakeStep.Take)?.index },
        ) { shown ->
            WakeStepContent(shown, phrase, model) { editing = true }
        }
    }
    if (discarding) {
        // ConfirmSheet dismisses before invoking onConfirm. Resolve this decision atomically.
        JarvisSheet(onDismiss = { model.confirmDiscard(false) }) {
            SheetBody { SheetTitle(stringResource(R.string.ww_discard_title), null) }
            SheetAnswers(stringResource(R.string.ww_discard), model::retry, stringResource(R.string.ww_keep), { model.confirmDiscard(false) })
        }
    }
    if (leaving) {
        ConfirmSheet(
            stringResource(R.string.ww_leave_title), stringResource(R.string.ww_leave_body),
            stringResource(R.string.ww_leave), onConfirm = back, onDismiss = { leaving = false },
            dismiss = stringResource(R.string.ww_wait),
        )
    }
    if (editing) {
        TextSheet(
            stringResource(R.string.ww_phrase), phrase, onSave = model::setPhrase, onDismiss = { editing = false },
            hint = "Hey Jarvis", valid = { WakeWordModel.validPhrase(it) },
        )
    }
}

@Composable
private fun WakeStepContent(step: WakeStep, phrase: String, model: WakeWordModel, edit: () -> Unit) {
    val back = LocalBack.current
    // The step that is shown, not the newest: a take keeps its own words while the next one comes in.
    val current by model.step.collectAsStateWithLifecycle()
    when (step) {
        WakeStep.Phrase -> {
            val phase by model.phase.collectAsStateWithLifecycle()
            val starting by model.starting.collectAsStateWithLifecycle()
            val state by model.settings.state.collectAsStateWithLifecycle()
            val linked = phase == AssistantPhase.LISTENING || phase == AssistantPhase.THINKING || phase == AssistantPhase.SPEAKING
            val currentVoice = state.stored[VOICE_KEY] ?: model.settings.value(VOICE_KEY)
            val isEnUsWakeEngine = currentVoice?.startsWith("en_US") == true
            // Automatically ensure the glasses' low-power wake engine is ready without exposing technical switches.
            LaunchedEffect(linked, isEnUsWakeEngine) {
                if (linked && !isEnUsWakeEngine) model.enableHardwareWakeEngine()
            }
            StoryWords(stringResource(R.string.ww_phrase_title), null)
            Box(Modifier.padding(top = 20.dp)) {
                ChoicePill(phrase.ifEmpty { stringResource(R.string.ww_phrase) }) { if (!starting) edit() }
            }
            Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("Hey Jarvis", "Hi Jarvis", "Okay Jarvis").forEach { preset ->
                    ActionPill(
                        text = preset,
                        onClick = { model.setPhrase(preset) },
                        quiet = !phrase.equals(preset, ignoreCase = true),
                        enabled = !starting,
                    )
                }
            }
            Text(
                text = stringResource(R.string.ww_setup_tip),
                style = Jarvis.type.label,
                color = Jarvis.colors.textSecondary,
                modifier = Modifier.padding(top = 10.dp),
            )
            // The headset fallback records with the phone's microphone permission: ask before the first take (#175).
            val context = LocalContext.current
            val offerSettings = rememberPermissionSettings()
            var denied by remember { mutableStateOf(false) }
            var ownerRequest by remember { mutableStateOf(false) }
            val pair by model.pair.collectAsStateWithLifecycle()
            var deleting by remember(pair) { mutableStateOf(false) }
            val mode by model.voiceMode.collectAsStateWithLifecycle()
            val hasOwner = mode == VoiceMode.OWNER
            val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
                if (result[Manifest.permission.RECORD_AUDIO] == true && Need.MIC.granted(context)) {
                    denied = false
                    model.begin(ownerRequest)
                } else if (result.isNotEmpty()) {
                    denied = true
                    offerSettings(result)
                }
            }
            val begin: (Boolean) -> Unit = { owner ->
                ownerRequest = owner
                if (Need.MIC.granted(context)) model.begin(owner) else askMic.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
            }
            if (denied && !Need.MIC.granted(context)) {
                Text(stringResource(R.string.ww_mic_required), style = Jarvis.type.label, color = Jarvis.colors.textSecondary)
            }
            Row(Modifier.padding(top = 28.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                WidePill(
                    stringResource(R.string.ww_record_wake), { begin(false) }, Modifier.weight(1f), quiet = true,
                    enabled = !starting && linked && WakeWordModel.validPhrase(phrase), busy = starting,
                )
            }
            Text(
                when (mode) {
                    VoiceMode.OWNER -> stringResource(R.string.ww_owner_on)
                    VoiceMode.SPEECH_ONLY -> stringResource(R.string.ww_owner_off)
                    VoiceMode.UNCONFIGURED -> stringResource(R.string.ww_owner_setup)
                },
                style = Jarvis.type.label, color = Jarvis.colors.textSecondary, modifier = Modifier.padding(vertical = 12.dp),
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                WidePill(if (hasOwner) stringResource(R.string.ww_owner_reset) else stringResource(R.string.ww_owner_add), { begin(true) }, Modifier.weight(1f), enabled = linked && !starting)
                if (mode != VoiceMode.SPEECH_ONLY) ActionPill(
                    if (hasOwner) stringResource(R.string.ww_owner_remove) else stringResource(R.string.ww_speech_only),
                    { deleting = true }, quiet = true, enabled = linked && !starting && pair != null,
                )
            }
            val target = pair
            if (deleting && target != null) ConfirmSheet(
                if (hasOwner) stringResource(R.string.ww_owner_confirm_delete) else stringResource(R.string.ww_speech_confirm),
                stringResource(R.string.ww_owner_warning),
                if (hasOwner) stringResource(R.string.ww_owner_delete) else stringResource(R.string.ww_speech_only),
                onConfirm = { model.useSpeechOnly(target) }, onDismiss = { deleting = false },
            )
            when (phase) {
                AssistantPhase.OFF -> R.string.ww_no_link
                AssistantPhase.WAITING -> R.string.settings_locked
                else -> null
            }?.let { Text(stringResource(it), style = Jarvis.type.label, color = Jarvis.colors.textSecondary, modifier = Modifier.padding(top = 12.dp)) }
        }
        is WakeStep.Take -> {
            val live = (current as? WakeStep.Take)?.takeIf { it.index == step.index } ?: step
            val total = if (live.owner) OwnerPolicy.ENROLLMENT_STEPS else WakeWordModel.TAKES
            val testing = live.owner && live.index == OwnerPolicy.TAKES
            val count = stringResource(R.string.ww_take_count, live.index + 1, total)
            TakeDots(live.index, total, Modifier.padding(bottom = 14.dp).clearAndSetSemantics { contentDescription = count })
            if (live.recording) {
                val level by model.level.collectAsStateWithLifecycle()
                ProgressBar(level, Modifier.padding(bottom = 12.dp))
            }
            StoryWords(
                if (testing) stringResource(R.string.ww_sample_test)
                else if (live.owner) stringResource(listOf(R.string.ww_sample_1, R.string.ww_sample_2, R.string.ww_sample_3)[live.index])
                else stringResource(R.string.ww_take_title, phrase),
                when {
                    live.recording -> stringResource(R.string.ww_listening)
                    live.missed -> stringResource(R.string.ww_missed)
                    testing -> stringResource(R.string.ww_try_sample)
                    live.owner -> stringResource(R.string.ww_record_tip)
                    else -> null
                },
            ) {
                WidePill(stringResource(R.string.ww_record), model::record, Modifier.fillMaxWidth(), enabled = !live.recording)
            }
        }
        WakeStep.CheckingVoice -> StoryWords(stringResource(R.string.ww_owner_checking), null)
        WakeStep.VoiceSaved -> StoryWords(stringResource(R.string.ww_owner_saved), stringResource(R.string.ww_owner_saved_tip)) {
            WidePill(stringResource(R.string.done), back, Modifier.fillMaxWidth())
        }
        WakeStep.Enrolling -> StoryWords(stringResource(R.string.ww_enrolling), null)
        is WakeStep.Enrolled -> StoryWords(stringResource(R.string.ww_done_title), stringResource(R.string.ww_done_body, step.phrase)) {
            WidePill(stringResource(R.string.done), back, Modifier.fillMaxWidth())
        }
        is WakeStep.Failed -> StoryWords(stringResource(R.string.ww_failed_title), step.why ?: stringResource(step.fallback)) {
            WidePill(stringResource(R.string.try_again), model::retry, Modifier.fillMaxWidth())
        }
    }
}

/** Include the independent test only for speaker enrollment. */
@Composable
private fun TakeDots(done: Int, total: Int, modifier: Modifier) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (k in 0 until total) {
            val fill by animateColorAsState(if (k < done) Color.White else Jarvis.colors.control, tween(300), label = "dot")
            Box(Modifier.size(width = 22.dp, height = 4.dp).clip(RoundedCornerShape(2.dp)).background(fill))
        }
    }
}

/**
 * The custom wake word's row on the Meta AI page. The glasses' own switch says whether there is one (they set it when
 * an enrolment takes); the phrase is what Jarvis kept from that enrolment, if it saw the answer.
 */
@Composable
fun WakeWordRow(onClick: () -> Unit, model: WakeWordModel = hiltViewModel()) {
    val enrolled by model.enrolled.collectAsStateWithLifecycle()
    val state by model.settings.state.collectAsStateWithLifecycle()
    val on = (state.stored[CWW_KEY] ?: model.settings.value(CWW_KEY))?.let { asBool(it) }
    val value = when (on) {
        true -> enrolled ?: stringResource(R.string.ww_on)
        false -> stringResource(R.string.settings_not_set)
        null -> enrolled ?: stringResource(R.string.settings_not_set)
    }
    NavRow(JarvisIcons.Mic, stringResource(R.string.ww_title), value, onClick = onClick, onCard = true)
}

/** Tells the assistant the phrase enrolled on the connected pair, so the phone hears it as a wake word too. */
fun keepCustomWakePhrase(scope: CoroutineScope, context: Context, connection: GlassesConnection, assistant: Assistant) {
    scope.launch {
        connection.pair.collect { serial ->
            assistant.customWakePhrase = pairPrefs(context, WakeWordModel.PREFS, serial).getString(WakeWordModel.ENROLLED, null)
        }
    }
}

private const val CWW_KEY = "custom_wake_word_enabled"
