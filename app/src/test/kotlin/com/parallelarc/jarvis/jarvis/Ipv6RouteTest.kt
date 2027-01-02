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

class Ipv6RouteTest : LocalizedTest() {
    private val base = "https://mac.example.org:18770"
    private val cfg = JarvisConfig(serverUrl = base, token = "fixture-only", routing = BridgeRouting.AUTOMATIC)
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
        assertNull(cfg.copy(routing = BridgeRouting.DISCOVERY).directRoute(http))
        assertTrue(cfg.requiresReconnect(cfg.copy(routing = BridgeRouting.DISCOVERY), autoConnected = true))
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
        assertTrue(waiting.hint!!.text().contains("IPv6"))
        val standard = cfg.copy(routing = BridgeRouting.DISCOVERY).discoverConnection(http, false) { DiscoveryResult(tail) }
        assertEquals(tail, standard!!.route)
    }

    @Test fun strictModeNeverDiscoversOrDialsOtherRoutesEvenWithoutCredentials() = runBlocking {
        val only = cfg.copy(routing = BridgeRouting.IPV6_ONLY)
        val tail = BridgeRoute("http://100.64.0.1:18768", http, discovered = true)
        val direct = only.discoverConnection(http, false) { error("VPN discovery") }!!
        assertTrue(only.connectionCandidates(direct) { error("manual fallback") }.single().ipv6)
        assertTrue(only.requiresReconnect(cfg, autoConnected = false))
        assertTrue(cfg.requiresReconnect(only, autoConnected = true))
        assertTrue(only.connectionCandidates(DiscoveryResult(tail)) { error("manual fallback") }.isEmpty())
        assertTrue(bridgeRoutes(only, tail.base, "http://192.168.1.2:18768") { true }.isEmpty())
        val cases = listOf(only, only.copy(token = ""), only.withAddress(""),
            only.copy(serverUrl = "https://192.0.2.1"), only.copy(serverUrl = tail.base),
            only.copy(pairedTailnet = tail.base, ipv6Certificate = "invalid"))
        for ((index, value) in cases.withIndex()) {
            val strict = value.enforced()
            assertTrue(strict.ipv6Only)
            val failed = strict.discoverConnection(http, directFailed = index == 0) { error("VPN discovery") }!!
            assertTrue(strict.connectionCandidates(failed) { error("manual fallback") }.isEmpty())
            assertTrue(failed.hint!!.text().isNotBlank())
            assertTrue(JarvisState(discoveryHint = failed.hint).connectionHint(strict).contains("仅 IPv6"))
        }
        assertEquals("仅 IPv6", only.routingLabel())
        assertTrue(JarvisState().withRoute(tail).connectionMode(cfg).contains("回退"))
    }

    @Test fun directDnsRejectsTailnetIpv6Answers() {
        val tail = InetAddress.getByName("fd7a:115c:a1e0::1")
        val client = Ipv6Dns(object : Dns {
            override fun lookup(hostname: String) = listOf(tail)
        })
        assertThrows(UnknownHostException::class.java) { client.lookup("bridge.example.org") }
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
        assertEquals("IPv6 加密直连", mode.connectionMode())
        assertEquals("Tailscale 自动连接", mode.withRoute(tail).connectionMode())
        assertFalse(mode.withRoute(null).ipv6Connected)
        assertTrue(mode.copy(macIpv6Url = base).withRoute(tail).macIpv6Url.isEmpty())
        val welcome = JSONObject().put("type", "bridge.welcome")
        assertFalse(direct.acceptsWelcome(welcome))
        assertTrue(direct.acceptsWelcome(welcome.put("state", JSONObject().put("ok", true))))
    }

    @Test fun onlyValidatedTailnetWelcomePairsTheMatchingIpv6Certificate() {
        val cert = """
            -----BEGIN CERTIFICATE-----
            MIIBPDCB5KADAgECAgEvMAoGCCqGSM49BAMCMBcxFTATBgNVBAMMDHRlc3QtZml4
            dHVyZTAgFw0yMDAxMDEwMDAwMDBaGA8yMTIwMDEwMTAwMDAwMFowFzEVMBMGA1UE
            AwwMdGVzdC1maXh0dXJlMFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAErHjrnLu9
            rLFtEgudOuJ4GWJTcb5exGv4ozJ6zAoxUBrXQ6+AnGeG+P/FPZqJy+TxQ5VQ/sqG
            +tfF43IMOQC8tKMfMB0wGwYDVR0RBBQwEocQIAENuAAAAAAAAAAAAAAABzAKBggq
            hkjOPQQDAgNHADBEAiAd1NXHcXd9lR/9VnVFDrErSuP1/+npVFpUVh1PQfF6zQIg
            UpHcNcGP3x/k79QYVtgOep15DwUpWo6OCeTRNk+u85o=
            -----END CERTIFICATE-----
        """.trimIndent()
        val literal = "https://[2001:db8::7]:18770"
        val tail = BridgeRoute("http://100.64.0.1:18768", http, discovered = true)
        val profile = JSONObject().put("url", literal).put("token", "test-secret-0123456789abcdef")
            .put("certificate", cert)
        val welcome = JSONObject().put("type", "bridge.welcome").put("ipv6Pairing", profile)
            .put("state", JSONObject().put("ok", true).put("endpoints", JSONObject().put("tailscaleUrl", tail.base)))
        val empty = JarvisConfig()
        val paired = empty.pairIpv6(tail, welcome)
        assertTrue(paired.preferIpv6)
        assertEquals(tail.base, paired.pairedTailnet)
        val direct = requireNotNull(paired.directRoute(http))
        assertTrue(direct.ipv6)
        assertFalse(direct.client.followRedirects)
        assertEquals(literal, direct.base)
        assertNull(tail.request(tail.base).build().header("Authorization"))
        assertFalse(paired.copy(routing = BridgeRouting.DISCOVERY).pairIpv6(tail, welcome).preferIpv6)
        assertEquals("", paired.withAddress(base).ipv6Certificate)
        assertNull(paired.copy(ipv6Certificate = "invalid").directRoute(http))
        assertEquals(cfg, cfg.pairIpv6(tail, welcome))
        assertEquals(empty, empty.pairIpv6(BridgeRoute(tail.base, http), welcome))
        for (bad in listOf("https://[2001:db8::8]:18770", "http://[2001:db8::7]:18770",
            "https://127.0.0.1", "https://bad.example.org")) {
            profile.put("url", bad)
            assertEquals(empty, empty.pairIpv6(tail, welcome))
        }
    }
}
