package com.parallelarc.jarvis.jarvis

import android.content.SharedPreferences
import java.net.URI

/** Discovery owns the default IPv4 endpoint. Custom ports, HTTPS, LAN and USB stay editable. */
internal fun isManualMacAddress(raw: String): Boolean {
    if (!isValidJarvisServerUrl(raw)) return false
    if (!isTailscaleServerUrl(raw)) return true
    val uri = URI(normalizeHttpBaseUrl(raw))
    val discovered = uri.scheme.equals("http", ignoreCase = true) && uri.port == DISCOVERY_PORT &&
        uri.host.all { it.isDigit() || it == '.' } && uri.rawPath.isNullOrEmpty()
    return !discovered
}

internal fun JarvisConfig.withAddress(value: String): JarvisConfig =
    if (value.trim() == serverUrl) this else copy(serverUrl = value.trim(), token = "",
        routing = if (ipv6Only) routing else BridgeRouting.DISCOVERY,
        pairedTailnet = "", ipv6Certificate = "")

internal fun SharedPreferences.Editor.saveNetwork(cfg: JarvisConfig) = apply {
    if (cfg.serverUrl.isBlank()) remove("server_url") else putString("server_url", cfg.serverUrl)
    if (cfg.token.isBlank()) remove("token") else putString("token", cfg.token)
    putString("bridge_routing", cfg.routing.name).remove("prefer_ipv6")
    if (cfg.pairedTailnet.isBlank()) remove("paired_tailnet").remove("ipv6_certificate")
    else putString("paired_tailnet", cfg.pairedTailnet).putString("ipv6_certificate", cfg.ipv6Certificate)
}

internal fun SharedPreferences.Editor.forgetRoutes() = remove("last_lan_url").remove("last_tailscale_url")

/** Never mix a build's token with another address or revive a discarded seed on the next launch. */
internal fun SharedPreferences.loadNetwork(seedUrl: String, seedToken: String): JarvisConfig {
    val savedUrl = getString("server_url", null)
    val savedToken = getString("token", null)
    val savedMode = getString("bridge_routing", null)
    val mode = BridgeRouting.entries.firstOrNull { it.name == savedMode }
        ?: if (getBoolean("prefer_ipv6", false)) BridgeRouting.AUTOMATIC else BridgeRouting.DISCOVERY
    val previousSeed = getString("last_applied_seed_sig", null)
    val seed = if (isManualMacAddress(seedUrl) && (seedToken.isNotBlank() || isTailscaleServerUrl(seedUrl))) {
        "$seedUrl#${seedToken.hashCode()}"
    } else null
    val useSeed = mode != BridgeRouting.IPV6_ONLY && seed != null && seed != previousSeed
    val address = if (useSeed) seedUrl else savedUrl.orEmpty().trim().takeIf(::isManualMacAddress).orEmpty()
    val token = when {
        address.isEmpty() -> ""
        useSeed -> seedToken
        else -> savedToken.orEmpty().trim()
    }
    val paired = !useSeed && ipv6Endpoint(address)
    val cfg = JarvisConfig(
        serverUrl = address, token = token, routing = if (useSeed) BridgeRouting.DISCOVERY else mode,
        pairedTailnet = if (paired) getString("paired_tailnet", null).orEmpty() else "",
        ipv6Certificate = if (paired) getString("ipv6_certificate", null).orEmpty() else "",
    ).enforced()
    val staleSeed = previousSeed != null && !isManualMacAddress(previousSeed.substringBefore('#'))
    val staleRoutes = address.isEmpty() && (contains("last_lan_url") || contains("last_tailscale_url"))
    if (useSeed || staleSeed || staleRoutes || savedUrl.orEmpty() != address ||
        savedToken.orEmpty() != token || savedMode != cfg.routing.name || contains("prefer_ipv6")
    ) {
        val editor = edit().saveNetwork(cfg)
        if (useSeed || address.isEmpty()) editor.forgetRoutes()
        if (useSeed) editor.putString("last_applied_seed_sig", seed)
        else if (staleSeed) editor.remove("last_applied_seed_sig")
        editor.apply()
    }
    return cfg
}
