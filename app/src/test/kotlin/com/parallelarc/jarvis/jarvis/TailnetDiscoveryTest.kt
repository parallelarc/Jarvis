package com.parallelarc.jarvis.jarvis

import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TailnetDiscoveryTest {
    private val local = "100.64.0.3"
    private val first = "100.64.0.1"
    private val second = "100.64.0.2"
    private val client = OkHttpClient()
    private fun base(ip: String) = "http://$ip:18768"

    @Test fun macNameBelongsToTheAcceptedWelcomeEvenWhenTwoHostsShareAnAddress() {
        val route = BridgeRoute(base(second), client, discovered = true)
        val welcome = JSONObject().put("type", "bridge.welcome").put("state", JSONObject()
            .put("ok", true).put("endpoints", JSONObject().put("tailscaleUrl", route.base)))
        assertTrue(route.acceptsWelcome(welcome))
        val firstMac = JarvisState().withRoute(route, welcome.put("macName", "  书房 Mac  "))
        assertEquals("书房 Mac", firstMac.connectedMacName)
        assertEquals(route.base, firstMac.connectedUrl)
        assertEquals("", firstMac.withRoute(null).connectedMacName)

        val usb = BridgeRoute("http://127.0.0.1:18768", client)
        val switched = firstMac.withRoute(usb, welcome.put("macName", "studio-mini"))
        assertEquals("studio-mini", switched.connectedMacName)
        assertEquals(usb.base, switched.connectedUrl)
        assertEquals("", switched.withRoute(usb, JSONObject().put("type", "bridge.welcome")).connectedMacName)
    }

    @Test fun unusableMacNamesNeverReplaceTheConnectionAddressOrRetainTheOldName() {
        val route = BridgeRoute("https://example.invalid", client, ipv6 = true)
        val state = JarvisState(connectedMacName = "previous")
        for (raw in listOf(JSONObject.NULL, "null", 42, " ", "bad\nname", "bad\u202ename", "x".repeat(64))) {
            val welcome = JSONObject().put("type", "bridge.welcome")
                .put("state", JSONObject().put("ok", true)).put("macName", raw)
            assertTrue(route.acceptsWelcome(welcome))
            val next = state.withRoute(route, welcome)
            assertEquals("", next.connectedMacName)
            assertEquals(route.base, next.connectedUrl)
        }
    }

    @Test fun activeAddressFollowsAcceptedSocketAndNeverUsesSavedOrAdvertisedAddress() {
        val cfg = JarvisConfig(serverUrl = base(first))
        val state = JarvisState().withRoute(BridgeRoute(base(second), client, discovered = true))
            .copy(macLanUrl = "http://192.0.2.1:18768", macTailscaleUrl = base(second))
        assertTrue(state.connected)
        assertEquals(base(second), state.connectedUrl)
        assertEquals("Tailscale 自动连接", state.connectionMode(cfg))
        assertEquals(base(first), cfg.serverUrl)

        val disconnected = state.withRoute(null)
        assertFalse(disconnected.connected)
        assertFalse(disconnected.autoConnected)
        assertEquals("", disconnected.connectedUrl)
        assertEquals("", disconnected.macLanUrl)
        assertEquals("", disconnected.macTailscaleUrl)
        assertEquals("未连接", disconnected.connectionMode(cfg))

        val returned = disconnected.withRoute(BridgeRoute(base(first), client, discovered = true))
        assertEquals(base(first), returned.connectedUrl)
        assertEquals("Tailscale 自动连接", returned.connectionMode(cfg))
    }

    @Test fun fallbackAndManualConnectionsReportTheTransportActuallyUsed() {
        val cfg = JarvisConfig(serverUrl = base(first))
        val usb = "http://127.0.0.1:18768"
        val state = JarvisState().withRoute(BridgeRoute(usb, client)).copy(macTailscaleUrl = base(first))
        assertEquals(usb, state.connectedUrl)
        assertEquals("使用备用连接", state.connectionMode(cfg))
        assertEquals("手动连接", state.connectionMode(cfg.copy(autoDiscover = false)))
    }

    @Test fun editingBackupDoesNotDisconnectAnAutomaticSession() {
        val cfg = JarvisConfig(serverUrl = base(first))
        for (change in listOf(cfg.copy(serverUrl = ""), cfg.copy(serverUrl = base(second)), cfg.copy(token = "example"))) {
            assertFalse(cfg.requiresReconnect(change, autoConnected = true))
            assertTrue(cfg.requiresReconnect(change, autoConnected = false))
        }
        assertTrue(cfg.requiresReconnect(cfg.copy(enabled = false), autoConnected = true))
        assertTrue(cfg.requiresReconnect(cfg.copy(autoDiscover = false), autoConnected = true))
        assertFalse(cfg.requiresReconnect(cfg.copy(hudEnabled = false), autoConnected = false))
    }

    @Test fun exactVpnDeviceRoutesOnly() {
        val routes = listOf(
            local to 32, first to 32, first to 32, second to 32,
            "100.100.100.100" to 32, "100.64.0.0" to 10, "100.68.2.0" to 24,
            "100.128.1.2" to 32, "100.63.1.2" to 32, "192.168.1.3" to 32,
            "100.69.1.2:18769" to 32, "100.64.1.03" to 32, "100.64.1.300" to 32,
        )
        assertEquals(listOf(first, second), tailnetPeers(setOf(local), routes))
        assertTrue(tailnetPeers(setOf("192.168.1.2"), routes).isEmpty())
        assertTrue(tailnetPeers(setOf(local), listOf("100.64.0.0" to 10)).isEmpty())
    }

    @Test fun initialDiscoveryAndBothDirectionsOfHandoffNeedNoSavedUrl() = runBlocking {
        val defaults = JarvisConfig()
        assertTrue(defaults.autoDiscover)
        assertFalse(defaults.configured)
        val peers = listOf(first, second)
        var online = ""
        suspend fun find() = discoverBridge(peers, client) {
            if (it.base == online) BridgeHealthResult.READY else BridgeHealthResult.UNAVAILABLE
        }
        assertNull(find().route)
        for (ip in listOf(first, second, first)) {
            online = base(ip)
            val result = find()
            assertEquals(online, result.route?.base)
            assertTrue(result.route!!.discovered)
        }
        assertTrue(discoverBridge(peers, client) { BridgeHealthResult.READY }.ambiguous)
        assertTrue(discoverBridge(List(33) { "100.64.5.$it" }, client) { error("no calls") }.ambiguous)
    }

    @Test fun tailnetTimeoutGivesNetworkGuidanceAndStillAllowsAutomaticRecovery() = runBlocking {
        val peers = listOf(first, second)
        val transport = client.newBuilder().addInterceptor { throw SocketTimeoutException() }.build()
        val down = discoverBridge(peers, transport)
        assertNull(down.route)
        assertTrue(down.hint.contains("Tailscale"))
        assertFalse(down.hint.contains("jarvis start"))
        assertTrue(down.candidates { listOf(BridgeRoute(base(first), client)) }.isEmpty())

        val offline = discoverBridge(peers, client) { BridgeHealthResult.UNAVAILABLE }
        assertTrue(offline.hint.contains("jarvis start"))
        val recovered = discoverBridge(peers, client) {
            if (it.base == base(second)) BridgeHealthResult.READY else BridgeHealthResult.UNREACHABLE
        }
        assertEquals(base(second), recovered.route?.base)
    }

    @Test fun slowRelayGetsMoreTimeOnlyForLastHostStillOnTheVpn() = runBlocking {
        val deadlines = java.util.concurrent.ConcurrentHashMap<String, Long>()
        val transport = client.newBuilder().addInterceptor { chain ->
            val request = chain.request()
            val host = request.url.host
            val deadline = chain.call().timeout().timeoutNanos() / 1_000_000L
            deadlines[host] = deadline
            check(request.header("Authorization") == null && request.header("X-Jarvis-Discovery") == "1")
            if (host == second || deadline < 2_700) throw SocketTimeoutException()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"ok":true,"service":"jarvisd","phoneDiscovery":true}""".toResponseBody()).build()
        }.build()

        val recovered = discoverBridge(listOf(first, second), transport, lastConnectedBase = base(first))
        assertEquals(base(first), recovered.route?.base)
        assertEquals(mapOf(first to 5_000L, second to 2_000L), deadlines)
        assertEquals(client.callTimeoutMillis, recovered.route!!.client.callTimeoutMillis)

        deadlines.clear()
        val missing = discoverBridge(listOf(second), transport, lastConnectedBase = base(first))
        assertNull(missing.route)
        assertFalse(missing.lastHostUnreachable)
        assertEquals(mapOf(second to 2_000L), deadlines)
        val stalled = discoverBridge(listOf(second), transport, lastConnectedBase = base(second))
        assertTrue(stalled.lastHostUnreachable)
    }

    @Test fun timeoutOnPreviousMacWithOtherOfflinePeersExtendsOnlyThatRoute() = runBlocking {
        val transport = client.newBuilder().connectTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val request = chain.request()
                val budget = chain.call().timeout().timeoutNanos() / 1_000_000L
                if (request.url.host == second) {
                    check(budget == 2_000L)
                    throw java.net.ConnectException("refused")
                }
                if (budget < 14_000 || chain.connectTimeoutMillis() < 8_000) throw SocketTimeoutException()
                check(request.header("Authorization") == null && request.header("X-Jarvis-Discovery") == "1")
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body("""{"ok":true,"service":"jarvisd","phoneDiscovery":true}""".toResponseBody()).build()
            }.build()
        val peers = listOf(first, second)
        val down = discoverBridge(peers, transport, base(first))
        assertTrue(down.lastHostUnreachable)
        assertTrue(down.hint.contains("自动重连"))
        assertFalse(down.hint.contains("jarvis start"))
        val result = discoverBridge(peers, transport, base(first), recovering = down.lastHostUnreachable)
        val route = checkNotNull(result.route)
        assertEquals(base(first), route.base)
        assertEquals(20_000L, route.welcomeTimeoutMs)
        assertEquals(15_000, route.connectionClient().connectTimeoutMillis)
        assertEquals(5_000, transport.connectTimeoutMillis)
        assertEquals(9_000L, BridgeRoute(base(first), transport).welcomeTimeoutMs)
        assertNull(discoverBridge(listOf(second), transport, base(first), recovering = true).route)
    }

    @Test fun changeCancelsAStalledHttpReadAndRediscoversImmediately() = runBlocking {
        val changes = Channel<Unit>(Channel.CONFLATED)
        val stalled = CompletableDeferred<Unit>()
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 6_000
            val transport = client.newBuilder().addInterceptor { chain ->
                val request = chain.request().newBuilder()
                    .url("http://127.0.0.1:${server.localPort}/api/v1/health").build()
                chain.proceed(request)
            }.build()
            val peer = async(Dispatchers.IO) {
                repeat(2) { index ->
                    server.accept().use { socket ->
                        socket.soTimeout = 6_000
                        val input = socket.getInputStream().bufferedReader()
                        while (!input.readLine().isNullOrEmpty()) Unit
                        if (index == 0) {
                            stalled.complete(Unit)
                            assertEquals(-1, input.read())
                        } else {
                            val body = """{"ok":true,"service":"jarvisd","phoneDiscovery":true}"""
                            socket.getOutputStream().write(
                                ("HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body").toByteArray(),
                            )
                        }
                    }
                }
            }
            val ready = async {
                changes.untilChange { discoverBridge(listOf(first), transport, base(first), recovering = true) }
                    ?: changes.untilChange { discoverBridge(listOf(second), transport, base(first)) }
            }
            withTimeout(3_000) { stalled.await() }
            changes.send(Unit)
            assertEquals(base(second), withTimeout(2_000) { ready.await() }?.route?.base)
            peer.await()
        }
    }

    @Test fun lastHostCannotOverrideHandoffOrAmbiguity() = runBlocking {
        val peers = listOf(first, second)
        val switched = discoverBridge(peers, client, lastConnectedBase = base(first), recovering = true) {
            if (it.base == base(second)) BridgeHealthResult.READY else BridgeHealthResult.UNREACHABLE
        }
        assertEquals(base(second), switched.route?.base)
        val conflict = discoverBridge(peers, client, lastConnectedBase = base(first), recovering = true) { BridgeHealthResult.READY }
        assertTrue(conflict.ambiguous)
        assertNull(conflict.route)
    }

    @Test fun slowPreviousMacDoesNotBlockAHandOffInALaterBatch() = runBlocking {
        val peers = listOf(first) + (10..14).map { "100.64.0.$it" } + second
        val stalled = CompletableDeferred<Unit>()
        val result = withTimeout(8_000) {
            discoverBridge(peers, client, base(first), recovering = true) {
                when (it.base) {
                    base(first) -> try {
                        kotlinx.coroutines.awaitCancellation()
                    } finally {
                        stalled.complete(Unit)
                    }
                    base(second) -> BridgeHealthResult.READY
                    else -> BridgeHealthResult.UNAVAILABLE
                }
            }
        }
        assertTrue(stalled.isCompleted)
        assertEquals(base(second), result.route?.base)
    }

    @Test fun rejectOtherServicesOfflineOrDeniedPhonesAndAcceptLegacyPersonalMac() {
        val ok = """{"ok":true,"service":"jarvisd"}"""
        assertTrue(discoveryHealth(ok))
        assertTrue(discoveryHealth(JSONObject(ok).put("phoneDiscovery", true).toString()))
        assertFalse(discoveryHealth(JSONObject(ok).put("phoneDiscovery", false).toString()))
        assertFalse(discoveryHealth(JSONObject(ok).put("phoneDiscovery", "true").toString()))
        assertFalse(discoveryHealth("""{"ok":false,"service":"jarvisd"}"""))
        assertFalse(discoveryHealth("""{"ok":true,"service":"something else"}"""))
        assertFalse(discoveryHealth("not JSON"))
    }

    @Test fun rejectedPeerIsNeverRetriedWithSavedCredentials() = runBlocking {
        val transport = client.newBuilder().addInterceptor { chain ->
            val request = chain.request()
            check(request.url.encodedPath == "/api/v1/health")
            check(request.header("Authorization") == null && request.header("X-Jarvis-Discovery") == "1")
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"ok":true,"service":"jarvisd","phoneDiscovery":false}""".toResponseBody()).build()
        }.build()
        val stale = BridgeRoute(base(first), client, "stale")
        val usb = BridgeRoute("http://127.0.0.1:18768", client, "manual")
        val rejected = discoverBridge(listOf(first), transport)
        assertEquals(listOf(usb), rejected.candidates { listOf(stale, usb) })
        assertEquals(listOf(stale, usb), DiscoveryResult().candidates { listOf(stale, usb) })
        val live = discoverBridge(listOf(second), client) { BridgeHealthResult.READY }
        assertEquals(base(second), live.candidates { error("do not read manual credentials") }.single().base)
        val split = discoverBridge(listOf(first, second), client) { BridgeHealthResult.READY }
        assertTrue(split.candidates { error("do not choose a host") }.isEmpty())
    }

    @Test fun automaticHttpAndSocketRequestsNeverInheritTheConfiguredToken() {
        val route = BridgeRoute(base(second), client, "old", discovered = true)
        for (url in listOf(normalizeBridgeWsUrl(route.base), "${route.base}/api/v1/history")) {
            val request = route.request(url).build()
            assertNull(request.header("Authorization"))
            assertEquals("1", request.header("X-Jarvis-Discovery"))
        }
        val manual = BridgeRoute(base(first), client, "old")
        assertEquals("Bearer old", manual.request(manual.base).build().header("Authorization"))
        assertNull(manual.request(manual.base).build().header("X-Jarvis-Discovery"))
    }

    @Test fun welcomeMustMatchTheContactedDevice() {
        val route = BridgeRoute(base(first), client, discovered = true)
        val msg = JSONObject().put("type", "bridge.welcome")
        assertFalse(route.acceptsWelcome(msg))
        val endpoints = JSONObject().put("tailscaleUrl", base(second))
        msg.put("state", JSONObject().put("ok", true).put("endpoints", endpoints))
        assertFalse(route.acceptsWelcome(msg))
        endpoints.put("tailscaleUrl", base(first))
        assertTrue(route.acceptsWelcome(msg))
        msg.put("type", "state.sync")
        assertFalse(route.acceptsWelcome(msg))
    }

    @Test fun unsentAndLegacyVoiceStayWithTheirOriginalMac() {
        val home = Files.createTempDirectory("outbox-switch").toFile()
        try {
            val old = voiceHost(base(first), "http://127.0.0.1:18768")
            val other = voiceHost(base(second), "http://127.0.0.1:18768")
            val box = VoiceOutbox(home)
            box.enqueue("legacy", """{"turnId":"legacy"}""")
            box.enqueueForHost("new", JSONObject().put("turnId", "new"), old)
            val restored = VoiceOutbox(home)
            for (file in restored.pending()) {
                assertNull(restored.readForHost(file, other, old))
                val msg = restored.readForHost(file, old, old)!!
                assertEquals(file.nameWithoutExtension, msg.getString("turnId"))
                assertFalse(msg.has("host"))
            }
            assertEquals(2, restored.pending().size)
        } finally {
            home.deleteRecursively()
        }
    }
}
