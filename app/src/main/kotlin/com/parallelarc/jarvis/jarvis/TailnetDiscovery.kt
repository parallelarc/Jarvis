package com.parallelarc.jarvis.jarvis

import androidx.annotation.StringRes
import com.parallelarc.jarvis.appString
import com.parallelarc.jarvis.R
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.io.IOException
import java.io.InterruptedIOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.NoRouteToHostException
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/** The transport and credentials belong to a single route, including HTTP fallbacks. */
internal class BridgeRoute(
    val base: String,
    val client: OkHttpClient,
    private val token: String = "",
    val discovered: Boolean = false,
    val ipv6: Boolean = false,
) {
    val welcomeTimeoutMs: Long get() = if (discovered) RELAY_TIMEOUT_MS else 9_000L

    // A longer overall deadline alone would still lose to the shared client's 5 s TCP timeout.
    fun connectionClient(): OkHttpClient =
        if (discovered) client.newBuilder().connectTimeout(RELAY_CONNECT_MS, TimeUnit.MILLISECONDS).build()
        else client

    fun request(url: String): Request.Builder = Request.Builder().url(url).apply {
        if (discovered) header("X-Jarvis-Discovery", "1")
        applyJarvisClientAuth(if (discovered) "" else token)
    }

    fun acceptsWelcome(message: JSONObject): Boolean {
        if (message.optString("type") != "bridge.welcome") return false
        if (!discovered && !ipv6) return true
        val state = message.optJSONObject("state") ?: return false
        if (ipv6) return state.optBoolean("ok")
        return state.optBoolean("ok") && state.optJSONObject("endpoints")?.optString("tailscaleUrl") == base
    }
}

internal const val DISCOVERY_PORT = 18768
private const val MAX_PEERS = 32
private const val LAST_HOST_TIMEOUT_MS = 5_000L
private const val RELAY_CONNECT_MS = 15_000L
private const val RELAY_TIMEOUT_MS = 20_000L

/** Never expand a prefix. Tailscale installs individual peer routes on small Android networks. */
internal fun tailnetPeers(local: Set<String>, routes: List<Pair<String, Int>>): List<String> {
    fun peer(ip: String): Boolean {
        val octets = ip.split('.')
        return octets.size == 4 && octets[0] == "100" && octets[1].toIntOrNull() in 64..127 &&
            octets.all { it.toIntOrNull()?.let { n -> n in 0..255 && n.toString() == it } == true }
    }
    if (local.none(::peer)) return emptyList()
    return routes.mapNotNull { (ip, prefix) ->
        ip.takeIf { prefix == 32 && ip !in local && ip != "100.100.100.100" && peer(ip) }
    }.distinct()
}

internal fun discoveryHealth(body: String): Boolean = runCatching {
    val reply = JSONObject(body)
    // Older personal installations have no discovery field. They still require a verified
    // tailnet connection and must report the exact contacted address in bridge.welcome.
    reply.get("ok") == true && reply.getString("service") == "jarvisd" &&
        (!reply.has("phoneDiscovery") || reply.get("phoneDiscovery") == true)
}.getOrDefault(false)

/** Keep the reason, not a translation that can go stale while the host is offline. */
data class ConnectionHint(@StringRes val id: Int, val count: Int? = null, val directFailed: Boolean = false) {
    internal fun text(): String {
        val reason = if (count == null) appString(id) else appString(id, count)
        return if (directFailed) appString(R.string.link_direct_failed, reason) else reason
    }
}

internal data class DiscoveryResult(
    val route: BridgeRoute? = null,
    val hint: ConnectionHint? = null,
    val ambiguous: Boolean = false,
    val checkedPeers: Set<String> = emptySet(),
    val lastHostUnreachable: Boolean = false,
) {
    fun candidates(fallback: () -> List<BridgeRoute>): List<BridgeRoute> = when {
        ambiguous -> emptyList()
        route != null -> listOf(route)
        // Do not retry a rejected or inactive peer through the old token-bearing path.
        else -> fallback().filterNot { URI(it.base).host in checkedPeers }
    }
}

internal enum class BridgeHealthResult { READY, UNAVAILABLE, UNREACHABLE }

internal suspend fun discoverBridge(
    peers: List<String>,
    client: OkHttpClient,
    lastConnectedBase: String? = null,
    recovering: Boolean = false,
    probe: suspend (BridgeRoute) -> BridgeHealthResult = {
        val timeout = when {
            it.base != lastConnectedBase -> 2_000L
            recovering -> RELAY_TIMEOUT_MS
            else -> LAST_HOST_TIMEOUT_MS
        }
        probeBridge(it, timeout)
    },
): DiscoveryResult {
    if (peers.isEmpty()) return DiscoveryResult(hint = ConnectionHint(R.string.link_waiting))
    if (peers.size > MAX_PEERS) return DiscoveryResult(hint = ConnectionHint(R.string.link_too_many, MAX_PEERS), ambiguous = true)
    val matches = mutableListOf<BridgeRoute>()
    var unreachable = 0
    var lastHostUnreachable = false
    // Check all the fast candidates before waiting on an extended recovery probe.
    val routes = peers.map { BridgeRoute("http://$it:$DISCOVERY_PORT", client, discovered = true) }
    val ordered = if (recovering) routes.sortedBy { it.base == lastConnectedBase } else routes
    for (batch in ordered.chunked(6)) {
        val found = coroutineScope {
            val previous = batch.firstOrNull { recovering && it.base == lastConnectedBase }
            val slow = previous?.let { async { probe(it) } }
            val others = batch.filterNot { it === previous }.map { route ->
                async { route to probe(route) }
            }.awaitAll()
            if (previous == null || slow == null) return@coroutineScope others
            // Keep looking for conflicts, but don't let a dead old Mac stall a handoff for 20 s.
            val result = if (matches.isNotEmpty() || others.any { it.second == BridgeHealthResult.READY }) {
                withTimeoutOrNull(LAST_HOST_TIMEOUT_MS) { slow.await() } ?: run {
                    slow.cancel()
                    BridgeHealthResult.UNREACHABLE
                }
            } else slow.await()
            others + (previous to result)
        }
        for ((route, result) in found) {
            when (result) {
                BridgeHealthResult.READY -> matches.add(route)
                BridgeHealthResult.UNREACHABLE -> {
                    unreachable++
                    if (route.base == lastConnectedBase) lastHostUnreachable = true
                }
                BridgeHealthResult.UNAVAILABLE -> Unit
            }
        }
        if (matches.size > 1) return DiscoveryResult(hint = ConnectionHint(R.string.link_multiple), ambiguous = true)
    }
    matches.singleOrNull()?.let { return DiscoveryResult(it, ConnectionHint(R.string.link_connecting)) }
    val hint = if (lastHostUnreachable) {
        ConnectionHint(R.string.link_previous)
    } else if (unreachable == peers.size) {
        ConnectionHint(R.string.link_lost)
    } else {
        ConnectionHint(R.string.link_inactive)
    }
    return DiscoveryResult(hint = hint, checkedPeers = peers.toSet(), lastHostUnreachable = lastHostUnreachable)
}

private suspend fun probeBridge(route: BridgeRoute, timeoutMs: Long): BridgeHealthResult = try {
    val probe = route.connectionClient().newBuilder().callTimeout(timeoutMs, TimeUnit.MILLISECONDS).build()
    val request = route.request("${route.base}/api/v1/health").build()
    val call = probe.newCall(request)
    coroutineScope {
        val result = async(Dispatchers.IO) {
            call.execute().use { response ->
                if (response.code == 200 && discoveryHealth(response.peekBody(4096).string())) BridgeHealthResult.READY
                else BridgeHealthResult.UNAVAILABLE
            }
        }
        try {
            result.await()
        } finally {
            // Coroutine cancellation alone does not interrupt a blocking socket read.
            if (!result.isCompleted) call.cancel()
        }
    }
} catch (_: InterruptedIOException) {
    BridgeHealthResult.UNREACHABLE
} catch (_: NoRouteToHostException) {
    BridgeHealthResult.UNREACHABLE
} catch (_: IOException) {
    BridgeHealthResult.UNAVAILABLE
} catch (_: SecurityException) {
    // Android can revoke VPN access while a batch is in flight.
    BridgeHealthResult.UNAVAILABLE
}

internal suspend fun discoverTailnet(
    context: Context,
    http: OkHttpClient,
    lastConnectedBase: String?,
    recovering: Boolean,
): DiscoveryResult {
    val manager = context.getSystemService(ConnectivityManager::class.java)
    val waiting = DiscoveryResult(hint = ConnectionHint(R.string.link_wait_phone))
    val network = manager.activeNetwork ?: return waiting
    if (manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true) return waiting
    val props = manager.getLinkProperties(network) ?: return waiting
    val addresses = props.linkAddresses.map { it.address }
    if (addresses.none { it is Inet6Address && it.hostAddress?.startsWith("fd7a:115c:a1e0:") == true } &&
        props.dnsServers.none { it.hostAddress == "100.100.100.100" }
    ) return waiting
    val local = addresses.filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress }.toSet()
    val routes = props.routes.mapNotNull { route ->
        val dest = route.destination
        if (route.hasGateway() || dest.address !is Inet4Address) null
        else dest.address.hostAddress?.let { it to dest.prefixLength }
    }
    val client = http.newBuilder().socketFactory(network.socketFactory)
        .followRedirects(false).followSslRedirects(false).build()
    val result = discoverBridge(tailnetPeers(local, routes), client, lastConnectedBase, recovering)
    return if (manager.activeNetwork == network) result else waiting
}

/** Use the Mac's tailnet endpoint across LAN, USB and VPN reconnects. */
internal fun voiceHost(tailnet: String?, fallback: String): String {
    val url = tailnet?.takeIf(::isTailscaleServerUrl) ?: fallback.takeIf(::isValidJarvisServerUrl) ?: return ""
    return normalizeHttpBaseUrl(url)
}
