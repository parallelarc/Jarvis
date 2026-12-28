package com.parallelarc.jarvis.jarvis

import com.parallelarc.jarvis.jarvis.BridgeHealth.Action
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
