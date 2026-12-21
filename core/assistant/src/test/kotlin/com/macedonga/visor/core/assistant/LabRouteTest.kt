package com.macedonga.visor.core.assistant

import org.junit.Assert.*
import org.junit.Test

class LabRouteTest {
    @Test fun meshRequiresCanonicalSharedSpaceAndExplicitChoice() {
        for (ip in listOf("100.64.0.1", "100.88.42.17", "100.127.255.254")) {
            assertTrue(ip, labMeshAddress(ip))
            assertFalse(ip, labPrivateAddress(ip))
        }
        for (ip in listOf("100.64.0.0", "100.127.255.255", "100.100.100.100", "100.63.255.255", "100.128.0.1",
            "100.64.0.1 ", "100.080.0.1", "100.65.1", "100.66.1.-1", "100.66.1.256", "100.66.1.+2",
            "100.66.1.2:18768", "100.66.1.2/32", "host.ts.net", "", "127.0.0.1", "192.168.1.2", "::1")) {
            assertFalse(ip, labMeshAddress(ip))
        }
    }

    @Test fun missingMeshNeverFallsBackToLanOrUsb() {
        val lan = LabRoute(LabNetwork.LAN, "10.2.3.4")
        val missing = lan.copy(network = LabNetwork.MESH)
        assertFalse(missing.valid)
        assertEquals("", missing.address)
        val mesh = missing.copy(meshIp = "100.88.42.17")
        assertTrue(mesh.valid)
        assertEquals(mesh.meshIp, mesh.address)
        assertEquals(lan.ip, mesh.copy(network = LabNetwork.LAN).address)
        assertNull(mesh.copy(network = LabNetwork.USB).address)
    }
}
