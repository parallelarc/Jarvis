package com.parallelarc.jarvis.jarvis

import com.parallelarc.jarvis.R
import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import okhttp3.CertificatePinner
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.json.JSONObject

/** Called only for a bracketed IPv6 literal. Never resolve a hostname on the UI thread. */
internal fun validIpv6Literal(host: String, https: Boolean): Boolean {
    if ('%' in host || ':' !in host) return false
    val address = runCatching { InetAddress.getByName(host) }.getOrNull() as? Inet6Address ?: return false
    if (address.isAnyLocalAddress || address.isMulticastAddress || address.isLinkLocalAddress) return false
    val uniqueLocal = (address.address[0].toInt() and 0xfe) == 0xfc
    return https || address.isLoopbackAddress || uniqueLocal
}

/** Manual endpoints use Android's system trust. A paired host has its own trust store. */
internal fun ipv6Endpoint(raw: String): Boolean {
    if (!isValidJarvisServerUrl(raw)) return false
    val url = normalizeHttpBaseUrl(raw).toHttpUrlOrNull() ?: return false
    if (!url.isHttps || url.encodedPath != "/" || isTailscaleServerUrl(raw)) return false
    val name = url.host
    if (name.startsWith("fd7a:115c:a1e0:")) return false
    return ':' in name || ('.' in name && name.substringAfterLast('.').any { it.isLetter() })
}

internal class Ipv6Dns(private val delegate: Dns) : Dns {
    override fun lookup(hostname: String): List<InetAddress> =
        delegate.lookup(hostname).filterIsInstance<Inet6Address>()
            .filterNot { it.isAnyLocalAddress || it.isLinkLocalAddress || it.isMulticastAddress ||
                it.hostAddress?.startsWith("fd7a:115c:a1e0:") == true }
            .ifEmpty {
                throw UnknownHostException("No IPv6 address for configured Mac")
            }
}

/** Only an accepted discovery welcome may provision the phone. Keep user-entered endpoints intact. */
internal fun JarvisConfig.pairIpv6(route: BridgeRoute, welcome: JSONObject): JarvisConfig {
    if (ipv6Only || !route.discovered || !route.acceptsWelcome(welcome) || !isTailscaleServerUrl(route.base)) return this
    if (serverUrl.isNotBlank() && pairedTailnet != route.base) return this
    val profile = welcome.optJSONObject("ipv6Pairing") ?: return this
    val url = profile.optString("url")
    val secret = profile.optString("token")
    val pem = profile.optString("certificate")
    if (!ipv6Endpoint(url) || !url.startsWith("https://[") || pem.length !in 100..8192 ||
        !secret.matches(Regex("[a-zA-Z0-9_-]{24,128}"))) return this
    val next = copy(serverUrl = url, token = secret, pairedTailnet = route.base, ipv6Certificate = pem,
        routing = if (serverUrl.isBlank()) BridgeRouting.AUTOMATIC else routing)
    if (next == this) return this
    return runCatching { next.pairedCertificate(); next }.getOrDefault(this)
}

private fun JarvisConfig.pairedCertificate(): X509Certificate {
    val host = requireNotNull(serverUrl.toHttpUrlOrNull()).host
    require(':' in host && validIpv6Literal(host, true))
    val ip = InetAddress.getByName(host)
    require(ip is Inet6Address && (ip.address[0].toInt() and 0xe0) == 0x20)
    val certificate = CertificateFactory.getInstance("X.509")
        .generateCertificate(ipv6Certificate.byteInputStream()) as X509Certificate
    certificate.checkValidity()
    require(certificate.subjectAlternativeNames.orEmpty().any { item ->
        val literal = item.getOrNull(1) as? String
        item.firstOrNull() == 7 && literal != null && ':' in literal && InetAddress.getByName(literal) == ip
    })
    return certificate
}

/** Scope trust to this IPv6 host and public key. OkHttp still verifies the hostname. */
private fun OkHttpClient.Builder.trustPairedHost(config: JarvisConfig) {
    val cert = config.pairedCertificate()
    val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null)
        setCertificateEntry("jarvis", cert)
    }
    val manager = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        .apply { init(store) }.trustManagers.filterIsInstance<X509TrustManager>().single()
    val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(manager), null) }
    sslSocketFactory(tls.socketFactory, manager)
    val host = requireNotNull(config.serverUrl.toHttpUrlOrNull()).host
    certificatePinner(CertificatePinner.Builder().add("[$host]", CertificatePinner.pin(cert)).build())
}

/** Try IPv6 once per round. Only automatic mode may fall back to discovery. */
internal fun JarvisConfig.directRoute(http: OkHttpClient): BridgeRoute? {
    if (!preferIpv6 || !ipv6Ready) return null
    val builder = http.newBuilder()
        .dns(Ipv6Dns(http.dns))
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(3, TimeUnit.SECONDS)
    if (pairedTailnet.isNotBlank() && runCatching { builder.trustPairedHost(this) }.isFailure) return null
    return BridgeRoute(normalizeHttpBaseUrl(serverUrl), builder.build(), token, ipv6 = true)
}

/** Keep the working fallback until the same host answers via authenticated IPv6 and is idle. */
internal fun BridgeRoute.readyForHandoff(tailnet: String): Boolean = ipv6 && runCatching {
    val probe = client.newBuilder().callTimeout(3, TimeUnit.SECONDS).build()
    probe.newCall(request("$base/api/v1/status").build()).execute().use { response ->
        if (!response.isSuccessful) return@use false
        val status = JSONObject(response.peekBody(128 * 1024).string())
        status.optBoolean("ok") && status.optString("phase") == "idle" &&
            !status.optBoolean("pendingWork", true) &&
            status.optJSONObject("endpoints")?.optString("tailscaleUrl") == tailnet
    }
}.getOrDefault(false)

internal fun JarvisConfig.connectionCandidates(
    discovery: DiscoveryResult,
    manual: () -> List<BridgeRoute>,
): List<BridgeRoute> {
    if (ipv6Only) return listOfNotNull(discovery.route?.takeIf { it.ipv6 })
    return discovery.candidates {
        if (preferIpv6 || pairedTailnet.isNotBlank()) emptyList() else manual()
    }.filter { pairedTailnet.isBlank() || it.ipv6 || it.base == pairedTailnet }
}

/** Decide before probing any peer. A strict route can fail, but cannot start VPN discovery. */
internal suspend fun JarvisConfig.discoverConnection(
    http: OkHttpClient,
    directFailed: Boolean,
    discoverVpn: suspend () -> DiscoveryResult?,
): DiscoveryResult? {
    if (!directFailed) directRoute(http)?.let { return DiscoveryResult(it, ConnectionHint(R.string.link_ipv6_connecting)) }
    if (ipv6Only) return DiscoveryResult(hint = when {
        !ipv6Endpoint(serverUrl) -> ConnectionHint(R.string.link_ipv6_address)
        !ipv6Ready -> ConnectionHint(R.string.link_token)
        directFailed -> ConnectionHint(R.string.link_ipv6_retry)
        else -> ConnectionHint(R.string.link_tls_unavailable)
    })
    val result = if (autoDiscover) discoverVpn() ?: return null else DiscoveryResult()
    if (!directFailed || result.route != null) return result
    return result.copy(hint = (result.hint ?: ConnectionHint(R.string.link_retry)).copy(directFailed = true))
}
