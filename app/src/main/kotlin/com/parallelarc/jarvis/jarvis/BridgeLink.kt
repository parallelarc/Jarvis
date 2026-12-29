package com.parallelarc.jarvis.jarvis

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URI
import java.util.Collections
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull

/** Only locally reachable, previously advertised addresses may augment the configured Mac. */
internal fun bridgeRoutes(
    config: JarvisConfig,
    tailscale: String?,
    lan: String?,
    onLink: (String) -> Boolean,
): List<String> {
    if (!config.configured) return emptyList()
    val primary = normalizeHttpBaseUrl(config.serverUrl)
    return buildList {
        add(primary)
        if (config.token.isNotBlank() && !lan.isNullOrBlank() && isValidJarvisServerUrl(lan)) {
            val normalized = normalizeHttpBaseUrl(lan)
            val host = URI(normalized).host
            if (onLink(host)) add(normalized)
        }
        if (!tailscale.isNullOrBlank() && isTailscaleServerUrl(tailscale)) add(normalizeHttpBaseUrl(tailscale))
        if (config.token.isNotBlank()) add("http://127.0.0.1:18768")
    }.distinct()
}

internal fun sameWifiSubnet(host: String, local: ByteArray, prefix: Int): Boolean {
    if (prefix !in 1..32 || local.size != 4) return false
    val ip = host.split('.').map { s ->
        s.toIntOrNull()?.takeIf { it in 0..255 && s == it.toString() } ?: return false
    }
    if (ip.size != 4 || ip.first() !in 1..223 || ip.first() == 127) return false
    return local.indices.all { i ->
        val bits = (prefix - i * 8).coerceIn(0, 8)
        (ip[i] xor (local[i].toInt() and 255)) ushr (8 - bits) == 0
    }
}

internal fun onLocalWifi(host: String): Boolean = runCatching {
    Collections.list(NetworkInterface.getNetworkInterfaces()).any { net ->
        net.isUp && (net.name.startsWith("wlan") || net.name.startsWith("en")) &&
            net.interfaceAddresses.any { a ->
                a.address is Inet4Address && sameWifiSubnet(host, a.address.address, a.networkPrefixLength.toInt())
            }
    }
}.getOrDefault(false)

/** A network change asks the existing bridge to prove liveness. It never replaces a working socket. */
internal class BridgeSignals(context: Context) : AutoCloseable {
    private val signals = Channel<Unit>(Channel.CONFLATED)
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private val observer = object : ConnectivityManager.NetworkCallback() {
        private var current: Network? = null
        private var transports: List<Boolean>? = null
        private var routes: Set<android.net.IpPrefix>? = null

        override fun onAvailable(network: Network) {
            current = network
            transports = null
            routes = null
            notifyChange()
        }

        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
            if (network != current) return
            val next = properties.routes.mapTo(mutableSetOf()) { it.destination }
            if (routes != null && routes != next) notifyChange()
            routes = next
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (current != network) return
            val next = listOf(
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
            )
            if (transports != null && transports != next) notifyChange()
            transports = next
        }

        override fun onLost(network: Network) {
            if (current != network) return
            current = null
            notifyChange()
        }
    }

    fun start() { runCatching { manager.registerDefaultNetworkCallback(observer) } }
    fun notifyChange() { signals.trySend(Unit) }
    suspend fun await(ms: Long) = withTimeoutOrNull(ms) { signals.receive(); true } == true
    override fun close() { runCatching { manager.unregisterNetworkCallback(observer) } }
}

/** Allow two missed application-level replies before giving up. Do not count time asleep as a failed probe. */
internal class BridgeHealth(private val now: () -> Long = SystemClock::uptimeMillis) {
    enum class Action { WAIT, PING, RECONNECT }
    private var sent = 0L
    private var attempts = 0
    private var lastRx = now()

    @Synchronized fun received() {
        lastRx = now()
        attempts = 0
    }

    @Synchronized fun delayMs() = if (attempts == 0) 12_000L else (sent + 8_000L - now()).coerceAtLeast(1L)

    @Synchronized fun check(changed: Boolean, interactive: Boolean, uploading: Boolean): Action {
        val time = now()
        if (attempts == 0) {
            if (!changed && (!interactive || time - lastRx < 10_000L)) return Action.WAIT
        } else {
            if (time - sent < 8_000L) return Action.WAIT
            if (attempts >= (if (uploading) 4 else 2)) return Action.RECONNECT
        }
        sent = time
        attempts++
        return Action.PING
    }
}
