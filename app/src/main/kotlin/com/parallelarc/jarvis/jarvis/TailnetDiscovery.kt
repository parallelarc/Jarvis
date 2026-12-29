package com.parallelarc.jarvis.jarvis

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
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/** The transport and credentials belong to a single route, including HTTP fallbacks. */
internal class BridgeRoute(
    val base: String,
    val client: OkHttpClient,
    private val token: String = "",
    val discovered: Boolean = false,
) {
    fun request(url: String): Request.Builder = Request.Builder().url(url).apply {
        if (discovered) header("X-Jarvis-Discovery", "1")
        applyJarvisClientAuth(if (discovered) "" else token)
    }

    fun acceptsWelcome(message: JSONObject): Boolean {
        if (message.optString("type") != "bridge.welcome") return false
        if (!discovered) return true
        val state = message.optJSONObject("state") ?: return false
        return state.optBoolean("ok") && state.optJSONObject("endpoints")?.optString("tailscaleUrl") == base
    }
}

private const val MAX_PEERS = 32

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

internal data class DiscoveryResult(
    val route: BridgeRoute? = null,
    val hint: String = "",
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
    probe: suspend (BridgeRoute) -> BridgeHealthResult = { probeBridge(it, it.base == lastConnectedBase) },
): DiscoveryResult {
    if (peers.isEmpty()) return DiscoveryResult(hint = "等待 Tailscale 提供设备地址")
    if (peers.size > MAX_PEERS) return DiscoveryResult(hint = "设备较多，请关闭自动跟随并指定 Mac", ambiguous = true)
    val matches = mutableListOf<BridgeRoute>()
    var unreachable = 0
    var lastHostUnreachable = false
    for (batch in peers.chunked(6)) {
        val found = coroutineScope {
            batch.map { ip ->
                async {
                    val route = BridgeRoute("http://$ip:18768", client, discovered = true)
                    route to probe(route)
                }
            }.awaitAll()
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
        if (matches.size > 1) return DiscoveryResult(hint = "多台 Jarvis 在线，请在目标 Mac 执行 jarvis start", ambiguous = true)
    }
    matches.singleOrNull()?.let { return DiscoveryResult(it, "正在连接在线 Mac") }
    val hint = if (unreachable == peers.size) {
        "设备均未响应，请检查手机网络和 Tailscale。恢复后会自动重连"
    } else {
        "未找到在线 Mac，请检查 Tailscale 并确认已运行 jarvis start"
    }
    return DiscoveryResult(hint = hint, checkedPeers = peers.toSet(), lastHostUnreachable = lastHostUnreachable)
}

private suspend fun probeBridge(route: BridgeRoute, reconnecting: Boolean): BridgeHealthResult = try {
    // A cold relay can need several round trips. Extend only the previous host's deadline,
    // without adding it to the VPN routes or preferring it over another live Connector.
    val probe = route.client.newBuilder().callTimeout(if (reconnecting) 5L else 2L, TimeUnit.SECONDS).build()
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
): DiscoveryResult {
    val manager = context.getSystemService(ConnectivityManager::class.java)
    val waiting = DiscoveryResult(hint = "等待手机连接 Tailscale")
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
    val result = discoverBridge(tailnetPeers(local, routes), client, lastConnectedBase)
    return if (manager.activeNetwork == network) result else waiting
}

/** Use the Mac's tailnet endpoint across LAN, USB and VPN reconnects. */
internal fun voiceHost(tailnet: String?, fallback: String): String {
    val url = tailnet?.takeIf(::isTailscaleServerUrl) ?: fallback.takeIf(::isValidJarvisServerUrl) ?: return ""
    return normalizeHttpBaseUrl(url)
}
