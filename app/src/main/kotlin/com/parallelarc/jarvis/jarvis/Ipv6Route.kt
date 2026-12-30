package com.parallelarc.jarvis.jarvis

import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient

/** Called only for a bracketed IPv6 literal. Never resolve a hostname on the UI thread. */
internal fun validIpv6Literal(host: String, https: Boolean): Boolean {
    if ('%' in host || ':' !in host) return false
    val address = runCatching { InetAddress.getByName(host) }.getOrNull() as? Inet6Address ?: return false
    if (address.isAnyLocalAddress || address.isMulticastAddress || address.isLinkLocalAddress) return false
    val uniqueLocal = (address.address[0].toInt() and 0xfe) == 0xfc
    return https || address.isLoopbackAddress || uniqueLocal
}

/** Public endpoints always use Android's normal certificate and hostname checks. */
internal fun ipv6Endpoint(raw: String): Boolean {
    if (!isValidJarvisServerUrl(raw)) return false
    val url = normalizeHttpBaseUrl(raw).toHttpUrlOrNull() ?: return false
    if (!url.isHttps || url.encodedPath != "/" || isTailscaleServerUrl(raw)) return false
    val name = url.host
    return ':' in name || ('.' in name && name.substringAfterLast('.').any { it.isLetter() })
}

internal class Ipv6Dns(private val delegate: Dns) : Dns {
    override fun lookup(hostname: String): List<InetAddress> =
        delegate.lookup(hostname).filterIsInstance<Inet6Address>()
            .filterNot { it.isAnyLocalAddress || it.isLinkLocalAddress || it.isMulticastAddress }
            .ifEmpty {
                throw UnknownHostException("No IPv6 address for configured Mac")
            }
}

/** Try IPv6 once per round. A failed attempt yields to normal discovery without sharing its token. */
internal fun JarvisConfig.directRoute(http: OkHttpClient): BridgeRoute? {
    if (!preferIpv6 || !ipv6Ready) return null
    val client = http.newBuilder()
        .dns(Ipv6Dns(http.dns))
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
    return BridgeRoute(normalizeHttpBaseUrl(serverUrl), client, token, ipv6 = true)
}

/** A failed direct handshake yields to the VPN without an intermediate retry or a second manual dial. */
internal suspend fun JarvisConfig.discoverConnection(
    http: OkHttpClient,
    directFailed: Boolean,
    discoverVpn: suspend () -> DiscoveryResult?,
): DiscoveryResult? {
    if (!directFailed) directRoute(http)?.let { return DiscoveryResult(it, "正在通过 IPv6 连接 Mac") }
    val result = if (autoDiscover) discoverVpn() ?: return null else DiscoveryResult()
    if (!directFailed || result.route != null) return result
    return result.copy(hint = "IPv6 直连失败，" + result.hint.ifBlank { "正在重试" })
}
