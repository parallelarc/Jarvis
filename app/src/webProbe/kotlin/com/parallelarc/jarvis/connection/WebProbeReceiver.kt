package com.parallelarc.jarvis.connection

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import com.parallelarc.jarvis.core.connection.GlassesConnection
import com.parallelarc.jarvis.core.connection.PrompterPhase
import com.parallelarc.jarvis.core.connection.Teleprompter
import com.parallelarc.jarvis.core.media.LiveStream
import com.parallelarc.jarvis.core.media.MediaImport
import com.parallelarc.jarvis.core.session.LinkState
import com.parallelarc.jarvis.core.settings.GlassesSettings
import com.parallelarc.jarvis.core.settings.asBool
import com.parallelarc.jarvis.jarvis.JarvisBridge
import com.parallelarc.jarvis.jarvis.LensImage
import com.parallelarc.jarvis.jarvis.LensFrame
import com.parallelarc.jarvis.jarvis.LensQuestion
import com.parallelarc.jarvis.jarvis.LiveLens
import com.parallelarc.jarvis.login.MetaLogin
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal const val WEB_PROBE_PREFS = "web_probe_only"

/** Shell-only registration and test cards. The wearer owns opening and closing the page. */
@AndroidEntryPoint
class WebProbeReceiver : BroadcastReceiver() {
    @Inject lateinit var paired: PairedLens
    @Inject lateinit var portal: LensPortal
    @Inject lateinit var linkCheck: LabLinkCheck
    @Inject lateinit var page: LabPage
    @Inject lateinit var direct: LabScanTransport
    @Inject lateinit var glasses: GlassesConnection
    @Inject lateinit var bridge: JarvisBridge
    @Inject lateinit var apps: WebApps
    @Inject lateinit var settings: GlassesSettings
    @Inject lateinit var login: MetaLogin
    @Inject lateinit var lens: LensImage
    @Inject lateinit var display: LiveLens
    @Inject lateinit var prompter: Teleprompter
    @Inject lateinit var live: LiveStream
    @Inject lateinit var imports: MediaImport

    override fun onReceive(context: Context, intent: Intent) {
        val reply = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                reply.resultData = gate.withLock {
                    command(context.getSharedPreferences(WEB_PROBE_PREFS, Context.MODE_PRIVATE), intent)
                }
            } catch (e: Exception) {
                reply.resultData = "failed " + e.javaClass.simpleName
            } finally {
                reply.finish()
            }
        }
    }

    private fun stopLab(): String {
        portal.stop()
        page.stop()
        direct.stop()
        return lab.stop()
    }

    private fun command(prefs: SharedPreferences, intent: Intent): String {
        val op = intent.getStringExtra("op")
        if (op == "stop") return stopLab()
        if (op == "sample") return portal.sample(intent.getStringExtra("counts"))
        val s = settings.state.value
        val g = glasses.state.value
        val list = apps.apps.value
        val saved = prefs.getString("url", null)
        val mine = list.singleOrNull { it.url == saved && it.name == NAME }
        val dev = asBool(settings.value(DEV))
        val signedOut = !login.source.hasCachedLogin && login.status.value is MetaLogin.Status.LoggedOut
        val ready = g.link == LinkState.READY && s.readAt != null && !s.reading && !s.unserved &&
            LIST !in s.pending && DEV !in s.pending
        if (op == "live-measure" || op == "live-finish") {
            paired.measurement.reset(op == "live-measure")
            return paired.measurement.status()
        }
        if (op == "live-status") {
            return "entry=${list.any { it.url == paired.url }} dev=$dev ${portal.status()} " + paired.status() + " choice=$choice " + paired.measurement.status()
        }
        if (op == "live-choice") return synchronized(display) {
            if (!display.active()) return "open Jarvis"
            if (display.frames.value.mode != "home" || lens.active || bridge.state.value.active ||
                bridge.state.value.hudActive || imports.importing.value || live.running.value) return "busy"
            val question = LensQuestion("周末你想去哪儿？", listOf("海边散步", "山里徒步", "在家看电影"))
            val result = CompletableDeferred<Int?>()
            val screen = display
            choice = "waiting"
            screen.present(question.frame("").copy(localSelection = result))
            CoroutineScope(Dispatchers.Default).launch {
                val index = withTimeoutOrNull(60_000L) { result.await() }
                val receipt = synchronized(screen) {
                    if (screen.frames.value.localSelection !== result) return@launch
                    if (index == null) {
                        choice = if (result.isCompleted) "cancelled" else "expired"
                        screen.clear()
                        return@launch
                    }
                    choice = (index + 1).toString()
                    screen.present(LensFrame("notice", "已选择第 ${index + 1} 项\n${question.options[index]}"))
                    screen.frames.value.revision
                }
                delay(3_000L)
                synchronized(screen) { if (screen.frames.value.revision == receipt) screen.clear() }
            }
            "choice=waiting"
        }
        if (op == "live-prepare") return paired.prepare()
        if (op == "live-calibrate") {
            val pattern = intent.getStringExtra("pattern") ?: "ruler"
            val next = when (pattern) {
                "off" -> LensFrame()
                "home" -> LensFrame("guide-home")
                "read" -> LensFrame("guide-read", LensCalibration.lines)
                else -> {
                    val svg = LensCalibration.render(pattern, intent.getStringExtra("margins")) ?: return "invalid"
                    val data = android.util.Base64.encodeToString(svg.toByteArray(), android.util.Base64.NO_WRAP)
                    LensFrame("calibrate", picture = "data:image/svg+xml;base64,$data")
                }
            }
            return synchronized(display) {
                if (!display.enabled) return "unavailable"
                if (display.frames.value.mode !in setOf("home", "calibrate", "guide-home", "guide-read") || lens.active ||
                    bridge.state.value.active || bridge.state.value.hudActive || imports.importing.value ||
                    live.running.value) return "busy"
                display.present(next)
                "mode=${next.mode} revision=${display.frames.value.revision}"
            }
        }
        if (op == "status") {
            return "portal=${portal.active} ${portal.status()} link=${g.link} signedOut=$signedOut ready=$ready dev=$dev count=${list.size}" +
                " saved=${saved != null} registered=${mine != null} voice=${bridge.state.value.phase} " +
                "wifi=${glasses.onAddedWifi} check=${linkCheck.status} " +
                (page.status() ?: direct.status() ?: "mode=relay " + lab.status())
        }
        if (!ready) return "wait for settings"
        if (op == "next" && page.status() != null) return "page check only"
        if (op == "next") return if (mine != null && signedOut) direct.next() ?: lab.next() else "unavailable"
        if (bridge.state.value.active || bridge.state.value.hudActive || lens.active ||
            prompter.state.value.phase != PrompterPhase.IDLE || imports.importing.value || live.running.value ||
            g.device?.led?.privacyLedActive == true) return "busy"
        if (op == "live-add") {
            if (saved != null || list.any { it.name == "Jarvis" && it.url != paired.url }) return "entry in use"
            val address = paired.install()
            if (list.any { it.url == address }) return "updated"
            return apps.add("Jarvis", address).name
        }
        if (op == "live-remove") {
            val entry = list.singleOrNull { it.url == paired.url }
            if (entry != null && !apps.remove(entry.key)) return "not removed"
            paired.remove()
            return "removed"
        }
        if (op == "portal") {
            if (!signedOut || linkCheck.busy) return "unavailable"
            portal.page(mine?.url)
            return portal.start()
        }
        if (op == "check-link" || op == "check-shared") {
            if (!signedOut || saved != null || glasses.onWifi) return "busy"
            return linkCheck.start(shared = op == "check-shared")
        }
        if (linkCheck.busy) return "busy"
        when (op) {
            "read" -> {
                settings.read(full = true)
                return "requested fresh settings"
            }
            "remove" -> {
                stopLab()
                if (mine == null) return "no matching entry"
                return if (apps.remove(mine.key)) "removal requested" else "not removed"
            }
            "restore" -> {
                stopLab()
                if (saved == null || list.any { it.url == saved } || prefs.getInt("count", -1) != list.size) return "check list"
                val previous = prefs.getBoolean("dev", false)
                if (previous != dev) {
                    return if (settings.write(DEV, previous.toString())) "restore requested" else "restore failed"
                }
                return if (prefs.edit().clear().commit()) "restored" else "prefs error"
            }
        }
        if (!signedOut) return "not signed out"
        if (op == "start") {
            if (mine == null || !dev || !labUrl(mine.url)) return "unavailable"
            if (mine.url.startsWith(LabPage.BASE)) return page.start(mine.url)
            return if (mine.url.endsWith("/local/")) direct.start(mine.url) else lab.start(mine.url)
        }
        if (op != "add") return "unknown operation"
        val url = intent.getStringExtra("url") ?: return "missing URL"
        if (!labUrl(url)) return "invalid lab URL"
        if (saved != null || list.any { it.url == url || it.name == NAME }) return "already present"
        if (!prefs.edit().putString("url", url).putInt("count", list.size).putBoolean("dev", dev).commit()) return "prefs error"
        portal.page(url)
        return apps.add(NAME, url).name
    }

    private companion object {
        @Volatile var choice = "none"
        const val LIST = "partner_app_settings"
        const val DEV = "developer_mode"
        const val NAME = "Jarvis Lab"
        val gate = Mutex()
        val lab by lazy { WebLab() }

        fun labUrl(value: String): Boolean {
            val url = value.toHttpUrlOrNull() ?: return false
            return url.isHttps && url.username.isEmpty() && url.password.isEmpty() &&
                url.query == null && url.fragment == null && url.toString() == value &&
                Regex("/lab/[0-9a-f]{24}/(?:local/)?").matches(url.encodedPath)
        }
    }
}
