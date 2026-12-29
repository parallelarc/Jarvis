package com.parallelarc.jarvis.login

import com.parallelarc.jarvis.login.PairingClients.Role
import java.io.ByteArrayInputStream
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class PairingClientsTest {
    private fun synthetic(prefix: String): String = prefix + UUID.randomUUID().toString().replace("-", "")

    private fun properties(
        family: String,
        hardware: String = synthetic("HW|"),
        ar: String = synthetic("AR|"),
        frl: String = synthetic("FRL|"),
    ): String = buildString {
        appendLine("${family}META_HW_TOKEN=$hardware")
        appendLine("${family}META_AR_TOKEN=$ar")
        appendLine("${family}META_FRL_TOKEN=$frl")
    }

    private fun rejected(block: () -> Unit): IllegalArgumentException {
        try {
            block()
        } catch (error: IllegalArgumentException) {
            return error
        }
        throw AssertionError("expected the pairing config to be rejected")
    }

    @Test
    fun importsEitherAuthorizedFamily() {
        listOf("JARVIS_", "VISOR_").forEach { family ->
            val hardware = synthetic("HW|")
            val ar = synthetic("AR|")
            val frl = synthetic("FRL|")
            val clients = PairingClients()
            clients.load(properties(family, hardware, ar, frl).byteInputStream())
            assertEquals(hardware, clients.token(Role.HARDWARE))
            assertEquals(ar, clients.token(Role.AR))
            assertEquals(frl, clients.token(Role.FRL))
        }
    }

    @Test
    fun rejectsIncompleteMixedDuplicateUnrelatedAndPlaceholderConfigs() {
        val clients = PairingClients()
        rejected { clients.load("JARVIS_META_HW_TOKEN=${synthetic("HW|")}\nJARVIS_META_AR_TOKEN=${synthetic("AR|")}\n".byteInputStream()) }
        rejected { clients.load((properties("JARVIS_") + "VISOR_META_HW_TOKEN=${synthetic("HW|")}\n").byteInputStream()) }
        rejected { clients.load((properties("JARVIS_") + "JARVIS_META_HW_TOKEN=${synthetic("HW|")}\n").byteInputStream()) }
        rejected { clients.load((properties("JARVIS_") + "UNRELATED=${synthetic("OTHER|")}\n").byteInputStream()) }
        rejected { clients.load(properties("JARVIS_", hardware = "...").byteInputStream()) }
        assertNull(clients.token(Role.HARDWARE))
        assertNull(clients.token(Role.AR))
        assertNull(clients.token(Role.FRL))
    }

    @Test
    fun rejectsWrongRoleWithoutRepeatingTheValue() {
        val value = synthetic("AR|")
        val error = rejected { PairingClients().load(properties("JARVIS_", hardware = value).byteInputStream()) }
        assertFalse(error.message.orEmpty().contains(value))
    }

    @Test
    fun failedImportKeepsTheCurrentConfig() {
        val clients = PairingClients()
        val hardware = synthetic("HW|")
        clients.load(properties("JARVIS_", hardware = hardware).byteInputStream())
        rejected { clients.load(properties("VISOR_", hardware = synthetic("AR|")).byteInputStream()) }
        assertEquals(hardware, clients.token(Role.HARDWARE))
    }

    @Test
    fun clearForgetsOnlyTheImportedConfig() {
        val clients = PairingClients()
        clients.load(properties("JARVIS_").byteInputStream())
        clients.clear()
        assertNull(clients.token(Role.HARDWARE))
        assertNull(clients.token(Role.AR))
        assertNull(clients.token(Role.FRL))
    }

    @Test
    fun rejectsInputLargerThanEightKiB() {
        val clients = PairingClients()
        rejected { clients.load(ByteArrayInputStream(ByteArray(PairingClients.MAX_BYTES + 1))) }
        assertNull(clients.token(Role.HARDWARE))
    }
}
