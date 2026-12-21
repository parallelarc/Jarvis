package com.macedonga.visor.core.assistant

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LabTransportTest {
    @Test fun privateNetworks() {
        listOf("10.0.0.1", "192.168.1.2", "172.16.0.2", "172.31.255.20").forEach {
            assertTrue(it, labPrivateAddress(it))
        }
    }
    @Test fun noPublicIpUrlDnsOrAmbiguousNotation() {
        listOf("192.169.1.2", "172.15.0.1", "172.32.0.1", "10.0.0.256", "10.0.0.-1",
            "8.8.8.8", "127.0.0.1", "0.0.0.0", "localhost", "192.168.1.1:123",
            "010.0.0.1", "10.1", "10.0.+1.2", "http://192.168.0.1").forEach {
            assertFalse(it, labPrivateAddress(it))
        }
    }
}
