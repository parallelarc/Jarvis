@file:OptIn(KitInternal::class)

package com.macedonga.visor.display

import android.os.SystemClock
import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.macedonga.visor.R
import com.macedonga.visor.core.connection.GlassesConnection
import com.macedonga.visor.core.connection.isDisplayBuild
import com.macedonga.visor.core.connection.parseBuild
import com.macedonga.visor.core.session.LinkState
import com.macedonga.visor.kit.KitException
import com.macedonga.visor.kit.protocol.ErrorCode
import com.macedonga.visor.kit.protocol.KitInternal
import com.macedonga.visor.kit.protocol.LayoutEnd
import com.macedonga.visor.settings.ActionPill
import com.macedonga.visor.settings.Footnote
import com.macedonga.visor.settings.PillsRow
import com.macedonga.visor.settings.Rows
import com.macedonga.visor.settings.SectionLabel
import com.macedonga.visor.settings.SettingsPage
import com.macedonga.visor.settings.SheetField
import com.macedonga.visor.settings.ToggleRow
import com.macedonga.visor.settings.WidePill
import com.macedonga.visor.ui.copy
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

internal data class DisplayReading(
    val type: Pattern,
    val size: Int?,
    val status: Int,
    val start: Long,
    val ackMs: Long,
    val bytes: Int,
    val image: String?,
    val feedback: Int? = null,
    val reportedMs: Long = 0,
    val matches: Boolean? = null,
)

internal fun displayProblem(error: Exception): Int = when ((error as? KitException)?.reason) {
    "meta_config" -> R.string.hd_config
    "meta_login" -> R.string.hd_login
    "meta_network" -> R.string.hd_network
    "script_busy" -> R.string.hd_prompt_busy
    "script_failed" -> R.string.hd_rejected
    "setup_declined" -> R.string.hd_setup
    "no_toolkit_app", "unknown_model" -> R.string.hd_unavailable
    "band_away" -> R.string.hd_band
    "session_failed" -> R.string.hd_timeout
    "back" -> R.string.hd_ended
    else -> when ((error as? KitException)?.code) {
        ErrorCode.NOT_CONNECTED -> R.string.hd_offline
        ErrorCode.TIMEOUT -> R.string.hd_timeout
        else -> R.string.hd_failed
    }
}

@HiltViewModel
internal class DisplayLabModel @Inject constructor(
    val glasses: GlassesConnection,
    private val output: DisplayOutput,
) : ViewModel() {
    var path by mutableStateOf(DisplayPath.TEXT)
        private set
    var size by mutableStateOf(28)
        private set

    fun select(value: DisplayPath) {
        if (!open && !busy) {
            path = value
            notice = R.string.hd_idle
        }
    }
    private var sending: Job? = null
    var pattern by mutableStateOf(Pattern.READ)
        private set
    var sample by mutableStateOf(SampleList())
        private set
    var digits by mutableStateOf("")
        private set
    var answer by mutableStateOf("")
        private set
    var history by mutableStateOf(emptyList<DisplayReading>())
        private set
    var notice by mutableStateOf(R.string.hd_idle)
        private set
    var busy by mutableStateOf(false)
        private set
    var open by mutableStateOf(false)
        private set

    init {
        viewModelScope.launch {
            glasses.state.collect { state ->
                if ((open || busy) && state.link != LinkState.READY) close(R.string.hd_offline)
            }
        }
        viewModelScope.launch {
            output.promptState.collect {
                if (path == DisplayPath.TEXT && open && !busy && !output.ownsPrompt) close(R.string.hd_ended)
            }
        }
        viewModelScope.launch {
            output.delivered.collect { card ->
                if (card != null && card === output.preview && path == DisplayPath.BRIEFING && open) {
                    val record = history.firstOrNull() ?: return@collect
                    val elapsed = SystemClock.elapsedRealtime() - record.start
                    history = listOf(record.copy(status = R.string.hd_card_sent, ackMs = elapsed)) + history.drop(1)
                    Log.i(TAG, "briefing sent after ${elapsed}ms")
                }
            }
        }
        viewModelScope.launch {
            output.toolkit.state(DisplayOutput.OWNER).drop(1).collect { event ->
                if (path == DisplayPath.TOOLKIT && !event.showing && event.reason != LayoutEnd.CLOSED) {
                    close(R.string.hd_ended)
                    Log.i(TAG, "ended ${event.reason}")
                }
            }
        }
    }

    fun send(type: Pattern = pattern, list: SampleList = sample, renew: Boolean = false, font: Int = size) {
        if (busy) return
        val started = SystemClock.elapsedRealtime()
        val code = if (renew || !open) nextDigits(digits) else digits
        busy = true
        answer = ""
        sending = viewModelScope.launch {
            try {
                val result = output.render(path, type, code, list, font)
                val reading = DisplayReading(type, font.takeIf { path == DisplayPath.TEXT }, result.status,
                    started, SystemClock.elapsedRealtime() - started, result.bytes, result.image)
                size = font
                pattern = type
                sample = list
                digits = code
                open = true
                history = (listOf(reading) + history).take(24)
                val firmware = parseBuild(glasses.state.value.info?.build)?.firmware
                Log.i(TAG, "request $path $type status=${reading.status} ${reading.ackMs}ms ${reading.bytes}B firmware=$firmware ${reading.image.orEmpty()}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                open = false
                notice = displayProblem(e)
                Log.i(TAG, "failed $type ${(e as? KitException)?.reason ?: e.javaClass.simpleName}")
                output.close()
            } finally {
                busy = false
            }
        }
    }

    fun enter(value: String) {
        answer = value.filter { it in '0'..'9' }.take(4)
    }

    fun checkDigits() {
        val record = history.firstOrNull() ?: return
        if (!open || busy || record.matches != null || answer.length != 4) return
        val correct = answer == digits
        history = listOf(record.copy(matches = correct)) + history.drop(1)
        Log.i(TAG, "readback matches=$correct")
    }

    fun feedback(label: Int) {
        val record = history.firstOrNull() ?: return
        if (!open || busy) return
        val elapsed = SystemClock.elapsedRealtime() - record.start
        history = listOf(record.copy(feedback = label, reportedMs = elapsed)) + history.drop(1)
        val outcome = when (label) {
            R.string.hd_visible -> "clear"
            R.string.hd_blank -> "blank"
            R.string.hd_ghost -> "ghosting"
            else -> "clipped"
        }
        Log.i(TAG, "wearer $pattern $outcome ${elapsed}ms")
    }

    fun close() = close(R.string.hd_closed)

    private fun close(message: Int) {
        sending?.cancel()
        open = false
        notice = message
        output.close()
    }

    override fun onCleared() = output.close()

    private companion object { const val TAG = "JarvisDisplay" }
}

@Composable
internal fun DisplayLabScreen(model: DisplayLabModel = hiltViewModel()) {
    val glasses by model.glasses.state.collectAsStateWithLifecycle()
    val ready = glasses.link == LinkState.READY && isDisplayBuild(glasses.info?.build)
    val reading = model.history.firstOrNull()?.takeIf { model.open }
    val active = ready && !model.busy
    val textOnly = model.path == DisplayPath.TEXT
    SettingsPage(stringResource(R.string.display_lab), actions = {
        if (model.open || model.busy) ActionPill(stringResource(R.string.hd_close), model::close, quiet = true)
    }) {
        item {
            if (reading == null && !model.busy) Rows({
                PillsRow(stringResource(R.string.hd_path), DisplayPath.entries.map { it to stringResource(it.label) },
                    model.path, model::select)
            })
            Footnote(stringResource(model.path.hint))
            val firmware = listOfNotNull(
                glasses.info?.wearablesRelease?.takeIf { it.matches(Regex("[0-9.]{1,40}")) }?.let { "v$it" },
                parseBuild(glasses.info?.build)?.firmware,
            ).joinToString(" · ")
            if (firmware.isNotEmpty()) Footnote(stringResource(R.string.hd_firmware, firmware))
            when {
                model.busy -> Footnote(stringResource(R.string.hd_wait))
                !ready -> Footnote(stringResource(R.string.hd_offline))
                reading == null -> Footnote(stringResource(model.notice))
                else -> {
                    Footnote(stringResource(R.string.hd_measure, stringResource(reading.status), reading.ackMs, reading.bytes))
                    reading.image?.let { Footnote(it) }
                    Footnote(stringResource(if (textOnly && reading.type == Pattern.NATIVE) R.string.hd_native_hint else reading.type.hint))
                }
            }
            if (reading == null) {
                WidePill(
                    stringResource(if (model.notice == R.string.hd_idle) R.string.hd_start else R.string.hd_retry),
                    { model.send(Pattern.READ, renew = true) },
                    Modifier.fillMaxWidth().padding(16.dp), enabled = active, busy = model.busy,
                )
            }
        }
        if (reading == null && !model.busy) item(key = "calibration") { WebCalibration() }
        if (reading != null) {
            if (reading.type == Pattern.READ) item {
                if (reading.matches == null) {
                    SheetField(model.answer, model::enter, stringResource(R.string.hd_answer), keyboard = KeyboardType.Number)
                } else {
                    Footnote(if (reading.matches) stringResource(R.string.hd_correct) else stringResource(R.string.hd_wrong, model.digits))
                }
                Controls {
                    if (reading.matches == null) ActionPill(stringResource(R.string.hd_check), model::checkDigits,
                        enabled = active && model.answer.length == 4)
                    ActionPill(stringResource(R.string.hd_update), { model.send(renew = true) }, quiet = true, enabled = active)
                }
            }
            item {
                Rows({
                    PillsRow(stringResource(R.string.hd_cards), Pattern.entries.filter {
                        !textOnly || it in listOf(Pattern.READ, Pattern.NATIVE, Pattern.LIST)
                    }.map { it to stringResource(it.label) },
                        model.pattern, { if (active) model.send(it) }, busy = model.busy)
                })
            }
            if (textOnly) item {
                Rows({
                    PillsRow(stringResource(R.string.hd_route_size), listOf(28, 35, 44, 56).map { it to it.toString() },
                        model.size, { if (active) model.send(font = it) })
                })
            }
            if (reading.type == Pattern.LIST) item { SampleControls(model, active) }
            item {
                SectionLabel(stringResource(R.string.hd_feedback))
                Controls {
                    for (label in listOf(R.string.hd_visible, R.string.hd_missing, R.string.hd_blank, R.string.hd_ghost)) {
                        ActionPill(stringResource(label), { model.feedback(label) }, quiet = reading.feedback != label, enabled = active)
                    }
                }
            }
        }
        if (model.history.isNotEmpty()) item {
            SectionLabel(stringResource(R.string.hd_history))
            Column {
                for (record in model.history) {
                    val outcome = record.feedback?.let { stringResource(R.string.hd_result, stringResource(it), record.reportedMs) }
                    val metrics = stringResource(R.string.hd_measure, stringResource(record.type.label), record.ackMs, record.bytes)
                    val status = stringResource(record.status) + (record.size?.let { " · $it sp" } ?: "")
                    Footnote(listOfNotNull(status, metrics, record.image, outcome).joinToString("\n"))
                }
            }
        }
    }
}

/** This test uses the official companion app. No Jarvis session, account or network access is needed here. */
@Composable
private fun WebCalibration() {
    val context = LocalContext.current
    var digits by rememberSaveable { mutableStateOf("") }
    var answer by rememberSaveable { mutableStateOf("") }
    var checked by rememberSaveable { mutableStateOf(false) }
    SectionLabel(stringResource(R.string.hd_web_title))
    Footnote(stringResource(R.string.hd_web_hint))
    Controls {
        ActionPill(stringResource(if (digits.isEmpty()) R.string.hd_web_copy else R.string.hd_web_recopy), {
            if (digits.isEmpty()) digits = nextDigits("")
            copy(context, CalibrationPage.url(digits), "Jarvis PNG", sensitive = true)
        }, quiet = true)
        if (digits.isNotEmpty()) ActionPill(stringResource(R.string.hd_web_end), {
            digits = ""
            answer = ""
            checked = false
        }, quiet = true)
    }
    if (digits.isEmpty()) return
    Footnote(stringResource(R.string.hd_web_steps))
    if (!checked) {
        SheetField(answer, { answer = it.filter { c -> c in '0'..'9' }.take(4) },
            stringResource(R.string.hd_answer), keyboard = KeyboardType.Number)
        Controls {
            ActionPill(stringResource(R.string.hd_check), { checked = true }, enabled = answer.length == 4)
        }
    } else {
        Footnote(if (answer == digits) stringResource(R.string.hd_web_match) else stringResource(R.string.hd_wrong, digits))
    }
    Footnote(stringResource(R.string.hd_web_remove))
}

@Composable
private fun SampleControls(model: DisplayLabModel, active: Boolean) {
    val list = model.sample
    fun update(value: SampleList) { if (active) model.send(list = value) }
    if (model.path == DisplayPath.TEXT && list.titlePage != null) {
        val page = list.titlePage
        val count = list.titles.size
        Footnote(stringResource(R.string.hd_title_page, page + 1, count))
        Controls {
            if (count > 1) ActionPill(stringResource(R.string.hd_flip),
                { update(list.copy(titlePage = (page + 1) % count)) }, enabled = active)
            ActionPill(stringResource(R.string.hd_list_return), { update(list.copy(titlePage = null)) }, enabled = active)
        }
        return
    }
    Footnote(stringResource(R.string.hd_pages, list.first / 3 + 1, list.focus % 3 + 1))
    Controls {
        ActionPill(stringResource(R.string.hd_up), { update(list.move(-1)) }, quiet = true, enabled = active && list.focus > 0)
        ActionPill(stringResource(R.string.hd_down), { update(list.move(1)) }, quiet = true, enabled = active && list.focus < 5)
        ActionPill(stringResource(R.string.hd_flip), { update(list.flip()) }, quiet = true, enabled = active)
        if (model.path == DisplayPath.TEXT) ActionPill(stringResource(R.string.hd_title_full),
            { update(list.copy(titlePage = 0)) }, quiet = true, enabled = active)
        ActionPill(stringResource(R.string.hd_choose), { update(list.copy(selected = list.focus)) }, enabled = active)
    }
    if (model.path != DisplayPath.TEXT) Rows({
        ToggleRow(stringResource(R.string.hd_raster), list.raster, { update(list.copy(raster = it)) })
    }, {
        PillsRow(stringResource(R.string.hd_inset), listOf(12, 24, 36, 48).map { it to it.toString() },
            list.inset, { update(list.copy(inset = it)) })
    })
}

@Composable
private fun Controls(content: @Composable () -> Unit) {
    FlowRow(Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
}
