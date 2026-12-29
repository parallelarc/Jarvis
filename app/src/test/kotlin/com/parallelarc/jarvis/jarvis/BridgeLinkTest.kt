package com.parallelarc.jarvis.jarvis

import com.parallelarc.jarvis.jarvis.BridgeHealth.Action
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeLinkTest {
    private var time = 0L
    private val health = BridgeHealth { time }
    private val ts = "http://100.69.0.10:18768"
    private val lan = "http://192.168.2.7:18768"

    @Test fun knownAddressesAreDeduplicatedAndUnrelatedWifiIsSkipped() {
        val cfg = JarvisConfig(serverUrl = ts, token = "test")
        assertEquals(listOf(ts, lan, "http://127.0.0.1:18768"), bridgeRoutes(cfg, "ws://100.69.0.10:18768/ws/bridge", lan) { true })
        assertEquals(listOf(ts, "http://127.0.0.1:18768"), bridgeRoutes(cfg, ts, lan) { false })
        assertEquals(listOf(ts), bridgeRoutes(cfg.copy(token = ""), ts, lan) { true })
        assertEquals(emptyList<String>(), bridgeRoutes(cfg.copy(serverUrl = lan, token = ""), ts, lan) { true })
    }

    @Test fun subnetUsesActualPrefixAndNoDns() {
        val local = byteArrayOf(192.toByte(), 168.toByte(), 2, 10)
        assertTrue(sameWifiSubnet("192.168.3.2", local, 23))
        assertFalse(sameWifiSubnet("192.168.3.2", local, 24))
        assertFalse(sameWifiSubnet("192.168.2.256", local, 24))
        assertFalse(sameWifiSubnet("other.test", local, 24))
        assertFalse(sameWifiSubnet("192.168.2.1", local, 0))
    }

    @Test fun healthyOrIdleConnectionsAreLeftAlone() {
        time = 600_000
        assertEquals(Action.WAIT, health.check(false, false, false))
        assertEquals(Action.PING, health.check(true, false, false))
        time += 3_000
        assertEquals(Action.WAIT, health.check(true, true, false))
        time += 5_000
        assertEquals(Action.PING, health.check(false, true, false))
        health.received()
        time += 9_000
        assertEquals(Action.WAIT, health.check(false, true, false))
    }

    @Test fun idleTailnetSessionChecksForAStalledRelayWithoutNetworkCallbacks() {
        val tailnet = BridgeHealth(monitorIdle = true) { time }
        assertEquals(5_000L, tailnet.delayMs())
        time += tailnet.delayMs()
        assertEquals(Action.PING, tailnet.check(false, false, false))
        repeat(2) {
            time += 1_000
            assertEquals(Action.WAIT, tailnet.check(true, false, false))
        }
        time += tailnet.delayMs()
        assertEquals(Action.PING, tailnet.check(false, false, false))
        time += tailnet.delayMs()
        assertEquals(Action.PING, tailnet.check(false, false, false))
        assertEquals(8_000L, tailnet.delayMs())
        time += tailnet.delayMs()
        assertEquals(Action.RECONNECT, tailnet.check(false, false, false))
        assertEquals(19_000L, time)
    }

    @Test fun idleTailnetSessionKeepsASocketWithRecentTrafficOrALateReply() {
        val tailnet = BridgeHealth(monitorIdle = true) { time }
        time = 9_000
        tailnet.received()
        time = 12_000
        assertEquals(Action.WAIT, tailnet.check(false, false, false))
        assertEquals(2_000L, tailnet.delayMs())
        time += tailnet.delayMs()
        assertEquals(Action.PING, tailnet.check(false, false, false))
        time += tailnet.delayMs()
        assertEquals(Action.PING, tailnet.check(false, false, false))
        time += tailnet.delayMs()
        assertEquals(Action.PING, tailnet.check(false, false, false))
        time += 7_999
        tailnet.received()
        time += 1_000
        assertEquals(Action.WAIT, tailnet.check(false, false, false))
        assertEquals(4_000L, tailnet.delayMs())
    }

    @Test fun aWakeStartsCheckingTheOldSocketImmediatelyAndProtectsUploads() {
        val tailnet = BridgeHealth(monitorIdle = true) { time }
        assertEquals(Action.PING, tailnet.check(true, true, false))
        assertEquals(3_000L, tailnet.delayMs())
        time += tailnet.delayMs()
        assertEquals(Action.PING, tailnet.check(false, true, false))
        time += tailnet.delayMs()
        assertEquals(Action.PING, tailnet.check(false, true, false))
        time += tailnet.delayMs()
        assertEquals(Action.RECONNECT, tailnet.check(false, true, false))
        assertEquals(14_000L, time)
        tailnet.received()
        repeat(4) {
            assertEquals(Action.PING, tailnet.check(true, true, true))
            assertEquals(8_000L, tailnet.delayMs())
            time += tailnet.delayMs()
        }
        assertEquals(Action.RECONNECT, tailnet.check(false, true, true))
    }

    @Test fun slowDiscoveryCountsTowardsBackoffAndNeverSpins() {
        assertEquals(6_000L, discoveryPauseMs(6_000, 0, recovering = false))
        assertEquals(4_000L, discoveryPauseMs(6_000, 2_000, recovering = false))
        assertEquals(2_000L, discoveryPauseMs(6_000, 0, recovering = true))
        assertEquals(1_000L, discoveryPauseMs(6_000, 5_000, recovering = true))
        assertEquals(500L, discoveryPauseMs(1_000, 12_000, recovering = true))
    }

    @Test fun newRouteAbandonsPendingWelcomeButDoesNotCancelTheNextHandshake() = runBlocking {
        val changes = Channel<Unit>(Channel.CONFLATED)
        val pending = CompletableDeferred<Boolean>()
        val started = CompletableDeferred<Unit>()
        val waiting = async {
            changes.untilChange {
                started.complete(Unit)
                pending.await()
            }
        }
        started.await()
        changes.send(Unit)
        assertEquals(null, withTimeout(1_000) { waiting.await() })
        pending.complete(true)
        assertEquals(true, changes.untilChange { true })
    }

    @Test fun missingRepliesCauseOneRetryBeforeReconnecting() {
        time += 12_000
        assertEquals(Action.PING, health.check(false, true, false))
        time += 8_000
        assertEquals(Action.PING, health.check(false, true, false))
        time += 7_999
        assertEquals(Action.WAIT, health.check(false, true, false))
        assertEquals(1L, health.delayMs())
        time++
        assertEquals(Action.RECONNECT, health.check(false, true, false))
    }

    @Test fun largeOutgoingQueueGetsABoundedGracePeriod() {
        repeat(4) {
            assertEquals(Action.PING, health.check(true, true, true))
            time += 8_000
        }
        assertEquals(Action.RECONNECT, health.check(false, true, true))
    }

    @Test fun networkCallbacksCannotExhaustTheRetryBudgetAndALateReplyRecovers() {
        assertEquals(Action.PING, health.check(true, true, false))
        repeat(7) {
            time += 1_000
            assertEquals(Action.WAIT, health.check(true, true, false))
        }
        time += 1_000
        assertEquals(Action.PING, health.check(false, true, false))
        time += 7_999
        health.received()
        time++
        assertEquals(Action.WAIT, health.check(false, true, false))
        assertEquals(12_000L, health.delayMs())
    }

    @Test fun configuredLanRemainsFirstAndDuplicateUsbIsNeverRetried() {
        val cfg = JarvisConfig(serverUrl = lan, token = "test")
        assertEquals(listOf(lan, ts, "http://127.0.0.1:18768"), bridgeRoutes(cfg, ts, lan) { true })
        val loopback = "http://127.0.0.1:18768"
        assertEquals(listOf(loopback, ts), bridgeRoutes(cfg.copy(serverUrl = loopback), ts, lan) { false })
    }
}
