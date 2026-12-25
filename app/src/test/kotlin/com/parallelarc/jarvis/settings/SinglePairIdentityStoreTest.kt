package com.parallelarc.jarvis.settings

import com.parallelarc.jarvis.core.identity.BundleState
import com.parallelarc.jarvis.core.identity.IdentityBundle
import com.parallelarc.jarvis.core.identity.IdentityStore
import com.parallelarc.jarvis.core.identity.Sealer
import com.parallelarc.jarvis.core.identity.provision.generateOwnerKey
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SinglePairIdentityStoreTest {
    private val passthrough = object : Sealer {
        override fun seal(data: ByteArray): ByteArray = data.copyOf()
        override fun unseal(blob: ByteArray): ByteArray = blob.copyOf()
    }

    private fun bundle(serial: String, address: String, createdAt: String): IdentityBundle = IdentityBundle(
        privateKeyPem = generateOwnerKey().pem,
        glassesAddress = address,
        serial = serial,
        createdAt = createdAt,
        provenance = "change-owner",
        state = BundleState.VERIFIED,
        devicePublicKey = ByteArray(64) { 7 },
    )

    @Test
    fun savingNewGlassesReplacesExistingGlassesInsteadOfAccumulating() {
        val dir = Files.createTempDirectory("jarvis-single-pair").toFile()
        try {
            val store = IdentityStore(dir, passthrough)
            val first = bundle("PAIR_ONE", "AA:BB:CC:DD:EE:01", "2026-12-20T00:00:00Z")
            val second = bundle("PAIR_TWO", "AA:BB:CC:DD:EE:02", "2026-12-21T00:00:00Z")

            store.save(first)
            assertEquals(listOf(first), store.all())
            assertEquals(first, store.chosen())
            assertEquals("PAIR_ONE", store.currentSerial())

            store.save(second)
            assertEquals(listOf(second), store.all())
            assertEquals(second, store.chosen())
            assertNull(store.load("PAIR_ONE"))
            assertEquals(second, store.load("PAIR_TWO"))
            assertEquals("PAIR_TWO", store.currentSerial())

            store.remove("PAIR_TWO")
            assertEquals(emptyList<IdentityBundle>(), store.all())
            assertNull(store.chosen())
            assertNull(store.currentSerial())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun importingMultiPairBackupKeepsOnlySelectedOrNewestSinglePair() {
        val dir = Files.createTempDirectory("jarvis-import-single").toFile()
        try {
            val store = IdentityStore(dir, passthrough)
            val older = bundle("PAIR_OLD", "AA:BB:CC:DD:EE:11", "2026-12-10T00:00:00Z")
            val newer = bundle("PAIR_NEW", "AA:BB:CC:DD:EE:22", "2026-12-22T00:00:00Z")

            store.importAll(listOf(older, newer), current = "PAIR_OLD")
            assertEquals(listOf(older), store.all())
            assertEquals("PAIR_OLD", store.currentSerial())

            store.importAll(listOf(older, newer), current = null)
            assertEquals(listOf(newer), store.all())
            assertEquals("PAIR_NEW", store.currentSerial())
        } finally {
            File(dir.absolutePath).deleteRecursively()
        }
    }
}
