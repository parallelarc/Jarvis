package com.parallelarc.jarvis.connection

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import com.parallelarc.jarvis.band.VirtualBand
import com.parallelarc.jarvis.band.VirtualGesture
import com.parallelarc.jarvis.core.assistant.Assistant
import com.parallelarc.jarvis.core.connection.GlassesConnection
import com.parallelarc.jarvis.core.connection.PrompterPhase
import com.parallelarc.jarvis.core.connection.Teleprompter
import com.parallelarc.jarvis.core.media.Screencast
import com.parallelarc.jarvis.core.media.GlassesConfig
import com.parallelarc.jarvis.core.media.SCREENCAST_FLAG
import com.parallelarc.jarvis.core.media.LiveStream
import com.parallelarc.jarvis.core.media.MediaImport
import com.parallelarc.jarvis.core.protocol.Wire
import com.parallelarc.jarvis.core.session.LinkState
import com.parallelarc.jarvis.core.settings.GlassesSettings
import com.parallelarc.jarvis.core.settings.asBool
import com.parallelarc.jarvis.jarvis.JarvisBridge
import com.parallelarc.jarvis.jarvis.LensImage
import com.parallelarc.jarvis.login.MetaLogin
import dagger.hilt.android.AndroidEntryPoint
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** Disposable, explicit ADB probes. No listeners remain alive after a command. */
@AndroidEntryPoint
class WebProbeReceiver : BroadcastReceiver() {
    @Inject lateinit var glasses: GlassesConnection
    @Inject lateinit var bridge: JarvisBridge
    @Inject lateinit var band: VirtualBand
    @Inject lateinit var assistant: Assistant
    @Inject lateinit var apps: WebApps
    @Inject lateinit var settings: GlassesSettings
    @Inject lateinit var login: MetaLogin
    @Inject lateinit var lens: LensImage
    @Inject lateinit var prompter: Teleprompter
    @Inject lateinit var screen: Screencast
    @Inject lateinit var config: GlassesConfig
    @Inject lateinit var live: LiveStream
    @Inject lateinit var imports: MediaImport

    override fun onReceive(context: Context, intent: Intent) {
        val result = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val prefs = context.getSharedPreferences("web_probe_only", Context.MODE_PRIVATE)
                result.resultData = when {
                    intent.getStringExtra("op") == "status" -> status(prefs)
                    !gate.tryLock() -> "busy"
                    else -> try {
                        withTimeoutOrNull(8_500) { runProbe(context.applicationContext, prefs, intent) } ?: "timed out"
                    } finally {
                        gate.unlock()
                    }
                }
            } catch (e: Exception) {
                result.resultData = "failed " + e.javaClass.simpleName
            } finally {
                result.finish()
            }
        }
    }

    private fun status(prefs: SharedPreferences): String {
        val s = settings.state.value
        val g = glasses.state.value
        val list = apps.apps.value
        val index = list.indexOfFirst { it.url == prefs.getString("url", null) && it.name == NAME }
        return "link=${g.link} worn=${g.device?.mount} sleep=${band.displayAsleep} band=${band.state.value.ready}" +
            " phase=${bridge.state.value.phase} hud=${prompter.state.value.phase} image=${lens.active}" +
            " login=${login.status.value.javaClass.simpleName} cached=${login.source.hasCachedLogin}" +
            " read=${s.readAt != null} reading=${s.reading} count=${list.size} labIndex=$index" +
            " dev=${asBool(settings.value(DEV))} appPending=${LIST in s.pending} devPending=${DEV in s.pending}" +
            " listRejected=${LIST in s.kept} devRejected=${DEV in s.kept} saved=${prefs.contains("url")}"
    }

    private fun idle(): Boolean {
        val g = glasses.state.value
        return g.link == LinkState.READY && !bridge.state.value.active && !lens.active &&
            !bridge.state.value.hudActive && prompter.state.value.phase == PrompterPhase.IDLE &&
            g.device?.camera !in setOf("CAPTURE_VIDEO_STARTED", "CAPTURE_PREVIEW_STARTED", "CAPTURE_READY_PREVIEW_ON")
    }

    private suspend fun runProbe(context: Context, prefs: SharedPreferences, intent: Intent): String {
        val op = intent.getStringExtra("op")
        if (op == "mirror-stop") return LensFeed.stop()
        if (op == "mirror-state") return LensFeed.status() + " addedWifi=" + glasses.onAddedWifi
        if (!idle()) return "busy or offline"
        val s = settings.state.value
        if (s.readAt == null || s.unserved || s.reading || LIST in s.pending || DEV in s.pending) return "wait for settings"
        val saved = prefs.getString("url", null)
        val list = apps.apps.value
        val mine = list.singleOrNull { it.url == saved && it.name == NAME }
        if (op == "read") {
            settings.read(full = true)
            return "requested fresh settings"
        }
        if (op == "remove") {
            if (mine == null) return "no matching entry"
            return if (apps.remove(mine.key)) "removal requested" else "not removed"
        }
        if (op == "restore") {
            if (saved == null || list.any { it.url == saved } || prefs.getInt("count", -1) != list.size) return "check list"
            val previous = prefs.getBoolean("dev", false)
            if (previous != asBool(settings.value(DEV))) {
                return if (settings.write(DEV, previous.toString())) "restore requested" else "restore failed"
            }
            return if (prefs.edit().clear().commit()) "restored" else "prefs error"
        }
        if (login.source.hasCachedLogin || login.status.value !is MetaLogin.Status.LoggedOut) return "not signed out"
        val url = intent.getStringExtra("url") ?: saved
        if (op == "add" || op == "url") {
            if (url == null || !LAB_URL.matches(url)) return "invalid lab URL"
            if (op == "add") {
                if (saved != null || list.any { it.url == url || it.name == NAME }) return "already present"
                if (!prefs.edit().putString("url", url).putInt("count", list.size)
                        .putBoolean("dev", asBool(settings.value(DEV))).commit()) return "prefs error"
                return apps.add(NAME, url).name
            }
        }
        if (glasses.state.value.device?.mount != "DON") return "not worn"
        return when (op) {
            "mirror-separate" -> {
                val cfg = config.state.value
                if (!intent.getBooleanExtra("allowPause", false)) return "pause not authorized"
                if (cfg.busy != null || SCREENCAST_FLAG !in cfg.params || cfg.values[SCREENCAST_FLAG] != true) {
                    return "not enabled"
                }
                if (glasses.onWifi || live.running.value || imports.importing.value) return "media busy"
                LensFeed.separate(screen)
            }
            "mirror", "mirror-wifi" -> LensFeed.start(glasses, screen, bridge, lens,
                live, imports, context.takeIf { op == "mirror-wifi" })
            "url" -> {
                val response = assistant.callDisplayTool("openUrl", JSONObject().put("url", url), timeoutMs = 3_000L)
                when {
                    !response.isError -> "tool answered"
                    response.text.contains("no MCP answer", true) -> "tool unanswered"
                    else -> "tool error"
                }
            }
            "open" -> if (mine == null) "no lab" else open(mine)
            "apps", "wake", "back", "left", "right", "up", "down", "select" -> {
                val gesture = when (op) {
                    "apps" -> VirtualGesture.APPS
                    "wake" -> VirtualGesture.WAKE
                    "back" -> VirtualGesture.BACK
                    "left" -> VirtualGesture.SCROLL_LEFT
                    "right" -> VirtualGesture.SCROLL_RIGHT
                    "up" -> VirtualGesture.SCROLL_UP
                    "down" -> VirtualGesture.SCROLL_DOWN
                    else -> if (mine != null && intent.getBooleanExtra("focusConfirmed", false)) VirtualGesture.SELECT
                        else return "confirm focus first"
                }
                if (band.sendGesture(gesture, readyOnly = true).isSuccess) "gesture sent" else "unavailable"
            }
            else -> "unknown operation"
        }
    }

    // WebappManageAppsRequest, only for the temporary entry confirmed in partner_app_settings.
    private suspend fun open(app: WebApp): String = coroutineScope {
        val id = UUID.randomUUID().toString().encodeToByteArray()
        val body = Wire.fieldBytes(1, id) + Wire.fieldVarint(2, 5) + Wire.fieldString(3, app.name) +
            Wire.fieldString(4, app.url) + Wire.fieldString(5, app.key)
        val reply = CompletableDeferred<String>()
        val data = launch(start = CoroutineStart.UNDISPATCHED) {
            glasses.serviceData.collect {
                if (it.serviceId == WebApps.SVC && it.messageType == 16) {
                    val fields = runCatching { Wire.parse(it.payload) }.getOrNull()
                    if (fields != null && fields.bytes(1).contentEquals(id)) reply.complete("response=${fields.varint(2)}")
                }
            }
        }
        val errors = launch(start = CoroutineStart.UNDISPATCHED) {
            glasses.errors.collect {
                if (it.serviceId == WebApps.SVC && it.errorId != 0) reply.complete("service status=0x${it.errorId.toString(16)}")
            }
        }
        try {
            glasses.submit { mux ->
                if (reply.isActive && idle() && glasses.state.value.device?.mount == "DON") {
                    runCatching { mux.sendOnService(WebApps.SVC, 15, body) }.onFailure { reply.complete("send failed") }
                }
            }
            withTimeoutOrNull(4_000) { reply.await() } ?: "no reply"
        } finally {
            reply.cancel()
            data.cancel()
            errors.cancel()
        }
    }

    private companion object {
        const val LIST = "partner_app_settings"
        const val DEV = "developer_mode"
        const val NAME = "Jarvis Lab"
        val gate = Mutex()
        val LAB_URL = Regex("""https://[a-z0-9-]+\.(?:trycloudflare\.com|(?:app\.)?lhr\.life)/[a-f0-9]{24}/""")
    }
}
