package com.parallelarc.jarvis.connection

import com.parallelarc.jarvis.core.connection.GlassesConnection
import com.parallelarc.jarvis.core.media.WifiUnavailable
import com.parallelarc.jarvis.core.session.LinkState
import com.parallelarc.jarvis.core.settings.GlassesSettings
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

/** Only fresh settings reads, using the exact transfer gate an import would use. */
@Singleton
class LabLinkCheck @Inject constructor(
    private val wifi: WifiLink,
    private val connection: GlassesConnection,
    private val settings: GlassesSettings,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile var status = "idle"
        private set
    val busy get() = status in listOf("attaching", "reading", "sharing", "returning")

    private suspend fun read(): Boolean {
        val since = settings.state.value.readAt
        settings.read(full = true)
        val fresh = withTimeoutOrNull(18_000) {
            settings.state.first { !it.reading && it.readAt != since && !it.unserved }
        }
        return fresh != null && connection.onAddedWifi
    }

    // Join while the import owns the group, then let the idle timer expire during the next transfer.
    private suspend fun check(shared: Boolean): Boolean {
        val lease = "jarvis-lab-read-only"
        try {
            val first = wifi.transfer {
                status = "reading"
                read().also { if (it && shared) wifi.hold(lease) }
            }
            if (!first || !shared) return first
            if (!connection.onAddedWifi) return false
            return wifi.transfer {
                status = "sharing"
                wifi.release(lease)
                delay(31_000)
                connection.onAddedWifi && read()
            }
        } finally {
            if (shared) wifi.release(lease)
            status = "returning"
        }
    }

    @Synchronized fun start(shared: Boolean): String {
        if (busy) return "busy"
        val session = connection.link ?: return "offline"
        status = "attaching"
        scope.launch {
            status = try {
                val ok = withTimeout(if (shared) 115_000L else 75_000L) { check(shared) }
                if (shared && ok) withTimeoutOrNull(6_000) {
                    while (connection.onAddedWifi) delay(150)
                }
                when {
                    !ok -> "read-failed"
                    connection.state.value.link != LinkState.READY || connection.link !== session -> "session-changed"
                    shared && connection.onAddedWifi -> "still-leased"
                    shared -> "shared-passed"
                    else -> "passed"
                }
            } catch (failure: WifiUnavailable) {
                failure.kind.name
            } catch (failure: Exception) {
                failure.javaClass.simpleName
            }
        }
        return "started"
    }
}
