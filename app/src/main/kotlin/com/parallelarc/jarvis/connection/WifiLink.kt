package com.parallelarc.jarvis.connection

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import com.parallelarc.jarvis.core.connection.GlassesConnection
import com.parallelarc.jarvis.core.connection.GlassesLink
import com.parallelarc.jarvis.core.connection.GlassesTarget
import com.parallelarc.jarvis.core.connection.GlassesWifi
import com.parallelarc.jarvis.core.media.BAND_2GHZ
import com.parallelarc.jarvis.core.media.BW_20MHZ
import com.parallelarc.jarvis.core.media.BW_UNSPECIFIED
import com.parallelarc.jarvis.core.media.ImportProblem
import com.parallelarc.jarvis.core.media.ImportWifi
import com.parallelarc.jarvis.core.media.JoinResult
import com.parallelarc.jarvis.core.media.LiveStream
import com.parallelarc.jarvis.core.media.MT_LEAVE_ACCESS_POINT
import com.parallelarc.jarvis.core.media.PhoneGroup
import com.parallelarc.jarvis.core.media.SVC_ATC
import com.parallelarc.jarvis.core.media.Screencast
import com.parallelarc.jarvis.core.media.ScreencastPhase
import com.parallelarc.jarvis.core.media.WifiUnavailable
import com.parallelarc.jarvis.core.media.joinGlasses
import com.parallelarc.jarvis.core.media.wifiDirectAllowed
import com.parallelarc.jarvis.core.media.wifiIsOn
import com.parallelarc.jarvis.core.session.LinkState
import com.parallelarc.jarvis.jarvis.LiveLens
import com.parallelarc.jarvis.log.EventLog
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Owns the secondary transport used by both svc41107 leases and high-resolution imports. */
@Singleton
class WifiLink @Inject constructor(
    @ApplicationContext private val context: Context,
    private val connection: GlassesConnection,
    private val networks: GlassesWifi,
    private val live: Provider<LiveStream>,
    private val mirror: Provider<Screencast>,
    private val log: EventLog,
    private val lens: LiveLens,
) : ImportWifi {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> say("failed: $e") })
    private val users = WifiUsers(
        connected = { connection.onAddedWifi && connection.state.value.link == LinkState.READY },
        open = ::attach,
        close = ::detach,
    )
    private var group: PhoneGroup? = null

    // Guarded by [users]; a watcher acts only while its move is the latest.
    private var moves = 0
    private var watcher: Job? = null

    /** Why the phone cannot give a Wi-Fi link now, or null when it can. */
    fun refusal(): String? = when {
        !wifiIsOn(context) -> "the phone's Wi-Fi is off"
        connection.state.value.link != LinkState.READY -> "the glasses are not connected"
        live.get().running.value -> "the Live view is using Wi-Fi"
        // Mirror runs its own Wi-Fi Direct session, which a lease's move would end.
        mirror.get().state.value.phase.let { it == ScreencastPhase.STARTING || it == ScreencastPhase.LIVE } -> "the mirror is using Wi-Fi"
        else -> null
    }

    /** Lease messages arrive on DataX. No setup, teardown or waiting on that reader. */
    @Synchronized fun hold(id: String, allowLocalPage: Boolean = false) {
        val lease = users.hold(id)
        val session = connection.link
        scope.launch {
            try {
                users.connectIfNeeded(lease) {
                    val local = allowLocalPage && lens.awaitLocalPage()
                    val expired = session !== connection.link || connection.state.value.link != LinkState.READY
                    Log.d("JarvisLink", "lease localPage=$local sessionChanged=$expired")
                    local || expired
                }
            } catch (failure: WifiUnavailable) {
                say("Keeping Bluetooth: ${failure.kind}")
            }
        }
    }

    @Synchronized fun release(id: String) {
        if (!users.release(id)) return
        // Wait for an active import under the shared lock, then recheck for new leases.
        scope.launch { users.closeIfIdle() }
    }

    override suspend fun transfer(receive: suspend () -> Boolean) = users.transfer(receive)

    private suspend fun attach(forImport: Boolean) {
        refusal()?.let { throw WifiUnavailable(it, ImportProblem.Kind.NO_WIFI_SESSION) }
        val serial = connection.state.value.target?.serial ?: throw WifiUnavailable("no glasses connected")
        // A watcher for a previous transport can still be waiting for the same lock.
        watcher?.cancel()
        val gen = ++moves
        var attached = false
        try {
            group?.remove()
            group = null
            val joined = if (forImport) {
                val direct = PhoneGroup(context, ::say)
                group = direct
                direct.create()
                val result = joinGlasses(connection, direct.ssid, direct.passphrase, BW_20MHZ, IMPORT_JOIN_MS)
                if (result?.ok != true) throw WifiUnavailable(
                    "Wi-Fi Direct join failed (${result?.statusName ?: "no reply"})", ImportProblem.Kind.GLASSES_DID_NOT_JOIN,
                )
                result
            } else {
                sameNetwork() ?: phoneGroup() ?: throw WifiUnavailable("could not join Wi-Fi")
            }
            if (connection.state.value.target?.serial != serial) {
                throw WifiUnavailable("glasses changed", ImportProblem.Kind.NO_WIFI_SESSION)
            }
            val target = GlassesTarget(GlassesLink.Wifi(checkNotNull(joined.address), joined.port), serial)
            val added = connection.addWifi(target)
            if (!added.ok) throw WifiUnavailable(added.detail, ImportProblem.Kind.NO_WIFI_SESSION)
            attached = true
            say("Wi-Fi attached alongside Bluetooth")
            watcher = scope.launch {
                connection.state.first { it.link != LinkState.READY || !connection.onAddedWifi }
                users.lost({ moves == gen }) {
                    group?.remove()
                    group = null
                }
            }
        } finally {
            if (!attached) withContext(NonCancellable) {
                group?.remove()
                group = null
            }
        }
    }

    private suspend fun detach() {
        watcher?.cancel()
        watcher = null
        ++moves
        val direct = group
        val session = connection.link
        try {
            if (connection.onAddedWifi) {
                val move = connection.dropWifi()
                say(move.detail)
                if (move.ok && direct != null && session != null) {
                    // submit queues work, even across reconnects. Never send a late leave to a new session.
                    val result = awaitWifiDeparture(
                        sendLeave = {
                            suspendCancellableCoroutine { done ->
                                connection.submit { link ->
                                    if (!done.isActive) return@submit
                                    val current = connection.link === session && !connection.onAddedWifi &&
                                        connection.state.value.link == LinkState.READY
                                    done.resume(current && runCatching {
                                        link.sendOnService(SVC_ATC, MT_LEAVE_ACCESS_POINT, ByteArray(0))
                                    }.isSuccess)
                                }
                            }
                        },
                        hasClients = direct::hasClients,
                    )
                    Log.d("JarvisLink", "direct departure=$result")
                }
            }
        } finally {
            group = null
            direct?.remove()
        }
    }

    /** The glasses joined to the network the phone is on, when they keep its passphrase. */
    private suspend fun sameNetwork(): JoinResult? {
        val ssid = phoneSsid() ?: return null
        val key = networks.keyOf(ssid) ?: return null
        return join(ssid, key, BW_UNSPECIFIED)?.also { say("the glasses are on $ssid with the phone") }
    }

    /** The glasses joined to a Wi-Fi Direct group of the phone's. */
    private suspend fun phoneGroup(): JoinResult? {
        if (!wifiDirectAllowed(context)) {
            say("Wi-Fi Direct is not allowed")
            return null
        }
        val g = PhoneGroup(context) { say(it) }
        try {
            g.create(BAND_2GHZ)
        } catch (unavailable: WifiUnavailable) {
            say("Wi-Fi Direct did not come up: ${unavailable.message}")
            return null
        }
        group = g
        val joined = join(g.ssid, g.passphrase, BW_20MHZ)
        if (joined == null) {
            g.remove()
            group = null
        }
        return joined
    }

    // Fresh out of a group, or of a Wi-Fi restart, the glasses answer INTERNAL_ERROR for a while.
    private suspend fun join(ssid: String, passphrase: String, bandwidth: Int): JoinResult? {
        for (attempt in 1..JOIN_TRIES) {
            if (attempt > 1) delay(RETRY_MS)
            val result = joinGlasses(connection, ssid, passphrase, bandwidth, JOIN_MS)
            if (result?.ok == true) return result
            say(if (result == null) "the glasses did not answer the join to $ssid" else "the glasses could not join $ssid (${result.statusName})")
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun phoneSsid(): String? =
        context.getSystemService(WifiManager::class.java)?.connectionInfo?.ssid?.removeSurrounding("\"")?.takeIf { it.isNotEmpty() && it != UNKNOWN_SSID }

    private fun say(text: String) = log.add("Wi-Fi link: $text")

    private companion object {
        const val IMPORT_JOIN_MS = 45_000L
        const val JOIN_MS = 30_000L
        const val RETRY_MS = 4_000L
        const val JOIN_TRIES = 3
        const val UNKNOWN_SSID = "<unknown ssid>"
    }
}

// LeaveAccessPoint has no acknowledgement. Check the actual group membership off the
// session reader, while WifiUsers still serializes the next transfer and group teardown.
internal enum class WifiDeparture { LEFT, NOT_SENT, TIMED_OUT, UNKNOWN }

internal suspend fun awaitWifiDeparture(
    sendLeave: suspend () -> Boolean,
    hasClients: suspend () -> Boolean?,
    timeoutMs: Long = 3_000L,
): WifiDeparture = try {
    withTimeoutOrNull(timeoutMs) {
        if (!sendLeave()) return@withTimeoutOrNull WifiDeparture.NOT_SENT
        while (hasClients() != false) delay(100)
        WifiDeparture.LEFT
    } ?: WifiDeparture.TIMED_OUT
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: SecurityException) {
    WifiDeparture.UNKNOWN
} catch (_: IllegalStateException) {
    WifiDeparture.UNKNOWN
}

// The Display requests bandwidth before it says which web app it is opening. The paired page
// arrives over the phone's existing tunnel, even before a Wi-Fi Direct group could be joined.
internal suspend fun LiveLens.awaitLocalPage(timeoutMs: Long = 5_000L): Boolean {
    if (!enabled) return false
    if (active()) return true
    return withTimeoutOrNull(timeoutMs) { leaseUntil.first { active() } } != null
}
