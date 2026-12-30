package com.parallelarc.jarvis.jarvis

import java.net.InetAddress
import java.net.UnknownHostException
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class Ipv6RouteTest {
    private val base = "https://mac.example.org:18770"
    private val cfg = JarvisConfig(serverUrl = base, token = "fixture-only", preferIpv6 = true)
    private val http = OkHttpClient()

    @Test fun directModeRequiresTlsAndCredentialsAndDoesNotAcceptUnusableLiterals() {
        val literal = "https://[2001:db8::1]:18770"
        assertTrue(ipv6Endpoint(literal))
        assertEquals("wss://[2001:db8::1]:18770/ws/bridge", normalizeBridgeWsUrl(literal))
        assertTrue(ipv6Endpoint("wss://mac.example.org:18770/ws/bridge"))
        for (url in listOf("http://[2001:db8::1]:18770", "[2001:db8::1]", "https://[::]",
            "https://[fe80::1]", "https://[ff02::1]", "https://[::ffff:127.0.0.1]",
            "https://host@mac.example.org", "$base?token=bad", "$base:99999")) {
            assertFalse(url, isValidJarvisServerUrl(url))
        }
        for (url in listOf("https://100.64.0.1", "https://192.0.2.4", "http://mac.example.org",
            "https://mac.ts.net", "$base/subpath", "https://[fd7a:115c:a1e0::1]")) {
            assertFalse(url, cfg.copy(serverUrl = url).enforced().preferIpv6)
        }
        assertFalse(cfg.copy(token = "").enforced().preferIpv6)
        assertNull(cfg.copy(preferIpv6 = false).directRoute(http))
        assertTrue(cfg.requiresReconnect(cfg.copy(preferIpv6 = false), autoConnected = true))
        assertTrue(cfg.requiresReconnect(cfg.copy(serverUrl = literal), autoConnected = true))
    }

    @Test fun dnsSelectsOnlyIpv6AndFailsOnIpv4OnlyNetworks() {
        val v6 = InetAddress.getByName("2001:db8::1")
        val v4 = InetAddress.getByName("192.0.2.4")
        val dns = object : Dns {
            override fun lookup(hostname: String) = if (hostname == "dual") listOf(v4, v6) else listOf(v4)
        }
        val client = cfg.directRoute(http.newBuilder().dns(dns).build())!!.client
        assertEquals(listOf(v6), client.dns.lookup("dual"))
        assertThrows(UnknownHostException::class.java) { client.dns.lookup("ipv4-only") }
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
    }

    @Test fun triesDirectBeforeDiscoveryThenYieldsAndHonorsNetworkChanges() = runBlocking {
        val first = cfg.discoverConnection(http, directFailed = false) { error("VPN consulted first") }
        assertTrue(first!!.route!!.ipv6)
        val tail = BridgeRoute("http://100.64.0.1:18768", http, discovered = true)
        val result = cfg.discoverConnection(http, directFailed = true) { DiscoveryResult(tail) }
        assertEquals(tail, result!!.route)
        assertNull(cfg.discoverConnection(http, directFailed = true) { null })
        val waiting = cfg.discoverConnection(http, directFailed = true) { DiscoveryResult() }
        assertNull(waiting!!.route)
        assertTrue(waiting.hint.contains("IPv6"))
        val standard = cfg.copy(preferIpv6 = false).discoverConnection(http, false) { DiscoveryResult(tail) }
        assertEquals(tail, standard!!.route)
    }

    @Test fun directModeKeepsAuthSeparateFromDiscoveryAndReportsTheActualRoute() {
        val direct = cfg.directRoute(http)!!
        val tail = BridgeRoute("http://100.64.0.1:18768", http, discovered = true)
        assertEquals(listOf(base), bridgeRoutes(cfg, tail.base, "http://192.168.1.1:18768") { true })
        val request = direct.request(normalizeBridgeWsUrl(base)).build()
        assertEquals("Bearer " + cfg.token, request.header("Authorization"))
        assertNull(request.header("X-Jarvis-Discovery"))
        assertNull(tail.request(tail.base).build().header("Authorization"))
        val mode = JarvisState().withRoute(direct)
        assertEquals("IPv6 加密直连", mode.connectionMode(cfg))
        assertEquals("Tailscale 自动连接", mode.withRoute(tail).connectionMode(cfg))
        assertFalse(mode.withRoute(null).ipv6Connected)
        assertTrue(mode.copy(macIpv6Url = base).withRoute(tail).macIpv6Url.isEmpty())
        val welcome = JSONObject().put("type", "bridge.welcome")
        assertFalse(direct.acceptsWelcome(welcome))
        assertTrue(direct.acceptsWelcome(welcome.put("state", JSONObject().put("ok", true))))
    }
}
