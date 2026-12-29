package com.parallelarc.jarvis.setup

import com.parallelarc.jarvis.core.identity.BundleState
import com.parallelarc.jarvis.core.identity.IdentityBundle
import com.parallelarc.jarvis.core.identity.IdentityStore
import com.parallelarc.jarvis.core.identity.Sealer
import com.parallelarc.jarvis.core.identity.provision.generateOwnerKey
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FirstPairTest {
    private class FakeSealer : Sealer {
        var unreadable = false
        var sealCount = 0

        override fun seal(data: ByteArray): ByteArray {
            sealCount++
            return data.copyOf()
        }

        override fun unseal(blob: ByteArray): ByteArray {
            if (unreadable) throw IllegalStateException("unreadable")
            return blob.copyOf()
        }
    }

    private fun bundle(serial: String): IdentityBundle = IdentityBundle(
        privateKeyPem = generateOwnerKey().pem,
        glassesAddress = "AA:BB:CC:DD:EE:${serial.takeLast(2)}",
        serial = serial,
        createdAt = "2026-12-20T00:00:00Z",
        provenance = "first-pair",
        state = BundleState.VERIFIED,
        devicePublicKey = ByteArray(64) { 7 },
    )

    @Test
    fun saveIfEmptyCreatesOnceAndNeverReplaces() {
        val dir = Files.createTempDirectory("jarvis-first-pair-save").toFile()
        try {
            val store = IdentityStore(dir, FakeSealer())
            val first = bundle("PAIR_01")
            val replacement = bundle("PAIR_02")

            assertFalse(store.hasPairRecord())
            assertTrue(store.saveIfEmpty(first))
            assertFalse(store.saveIfEmpty(replacement))
            assertEquals(listOf(first), store.all())
            assertEquals(first, store.chosen())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun provisionFirstDoesNothingForAnAlreadyPairedStore() = runBlocking {
        val dir = Files.createTempDirectory("jarvis-first-pair-protected").toFile()
        try {
            val sealer = FakeSealer()
            val store = IdentityStore(dir, sealer)
            val existing = bundle("PAIR_01")
            val replacement = bundle("PAIR_02")
            store.save(existing)
            val writes = sealer.sealCount
            var invoked = false

            val result = store.provisionFirst {
                invoked = true
                replacement
            }

            assertFalse(invoked)
            assertNull(result)
            assertEquals(writes, sealer.sealCount)
            assertEquals(existing, store.chosen())
            assertNull(store.load(replacement.serial))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun provisionFirstReservesEmptyStoreAndSavesReturnedBundle() = runBlocking {
        val dir = Files.createTempDirectory("jarvis-first-pair-reserved").toFile()
        try {
            val store = IdentityStore(dir, FakeSealer())
            val contender = bundle("PAIR_01")
            val provisioned = bundle("PAIR_02")
            var contenderRejected = false

            val result = store.provisionFirst {
                contenderRejected = !store.saveIfEmpty(contender)
                provisioned
            }

            assertTrue(contenderRejected)
            assertEquals(provisioned, result)
            assertEquals(listOf(provisioned), store.all())
            assertEquals(provisioned, store.chosen())
            assertNull(store.load(contender.serial))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun provisionFailureReleasesReservation() = runBlocking {
        val dir = Files.createTempDirectory("jarvis-first-pair-failure").toFile()
        try {
            val store = IdentityStore(dir, FakeSealer())
            val provisioned = bundle("PAIR_02")

            val failed = try {
                store.provisionFirst { throw IllegalStateException("provision failed") }
            } catch (_: IllegalStateException) {
                null
            }

            assertNull(failed)
            assertFalse(store.hasPairRecord())
            assertEquals(provisioned, store.provisionFirst { provisioned })
            assertEquals(provisioned, store.chosen())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun cancelledSetupReleasesReservationButAStaleSelectorProtectsTheDevice() = runBlocking {
        val dir = Files.createTempDirectory("jarvis-cancel-pair").toFile()
        try {
            val store = IdentityStore(dir, FakeSealer())
            val pair = bundle("PAIR_01")
            val failure = runCatching {
                store.provisionFirst { throw kotlinx.coroutines.CancellationException() }
            }.exceptionOrNull()
            assertTrue(failure is kotlinx.coroutines.CancellationException)
            assertTrue(store.saveIfEmpty(pair))
            store.remove(pair.serial)
            assertFalse(store.hasPairRecord())
            store.choose(pair.serial)
            assertTrue(store.hasPairRecord())
            assertFalse(store.saveIfEmpty(pair))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun unreadableStoreIsNotTreatedAsEmpty() {
        val dir = Files.createTempDirectory("jarvis-first-pair-unreadable").toFile()
        try {
            val sealer = FakeSealer()
            val store = IdentityStore(dir, sealer)
            val existing = bundle("PAIR_01")
            val replacement = bundle("PAIR_02")
            store.save(existing)
            val writes = sealer.sealCount
            check(dir.resolve("current").delete())
            sealer.unreadable = true

            assertTrue(store.hasPairRecord())
            assertFalse(store.saveIfEmpty(replacement))

            sealer.unreadable = false
            assertEquals(existing, store.chosen())
            assertEquals(writes, sealer.sealCount)
        } finally {
            dir.deleteRecursively()
        }
    }
}
