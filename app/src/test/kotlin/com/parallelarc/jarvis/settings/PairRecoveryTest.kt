package com.parallelarc.jarvis.settings

import com.parallelarc.jarvis.core.identity.BundleState
import com.parallelarc.jarvis.core.identity.IdentityBundle
import com.parallelarc.jarvis.core.identity.provision.generateOwnerKey
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PairRecoveryTest {
    private val before = IdentityBundle(
        generateOwnerKey().pem, "AA:BB:CC:DD:EE:00", "selected", "2026-12-20T00:00:00Z",
        "change-owner", BundleState.EVICTED, ByteArray(64) { 3 },
    )
    private val fresh = generateOwnerKey().pem
    private fun encode(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)
    private fun item() = JSONObject()
        .put("serial", before.serial)
        .put("glasses_address", before.glassesAddress.lowercase())
        .put("device_public_key", encode(requireNotNull(before.devicePublicKey)))
        .put("private_key_pem", encode(fresh))
        .put("state", BundleState.VERIFIED)
        .put("created_at", "2026-12-21T00:00:00Z")

    private fun payload(vararg rows: JSONObject) = JSONObject()
        .put("visor", 1).put("assistant", JSONObject().put("enabled", false))
        .put("credentials", JSONObject().put("currentSerial", "other").put("metaLogin", "unrelated")
            .put("identities", JSONArray().apply { rows.forEach { put(it) } }))

    @Test fun onlyMatchingPairFromEncryptedFileNeedsARealConnectionToBeVerified() {
        val data = payload(item().put("serial", "other"), item())
        val phrase = "synthetic fixture only".toCharArray()
        val file = BackupCrypto.encrypt(data, phrase)
        val decrypted = BackupCrypto.decrypt(file, phrase)
        val update = recoveredPair(decrypted, before)
        assertEquals(before.copy(privateKeyPem = fresh, state = BundleState.UNVERIFIED, createdAt = "2026-12-21T00:00:00Z"), update)
    }

    @Test fun rejectsWrongDeviceAmbiguousOrEvictedPair() {
        for (input in listOf(
            payload(), payload(item(), item()),
            payload(item().put("serial", "other")),
            payload(item().put("glasses_address", "AA:BB:CC:DD:EE:01")),
            payload(item().put("device_public_key", encode(ByteArray(64)))),
            payload(item().put("state", BundleState.EVICTED)),
            payload(item().put("private_key_pem", encode(byteArrayOf(1)))),
            payload(item()).put("visor", 2),
        )) assertThrows(Exception::class.java) { recoveredPair(input, before) }
    }

    @Test fun keepDeviceIdentityWhenItIsMissingFromAnOlderExport() {
        val record = item().apply { remove("device_public_key") }
        assertEquals(recoveredPair(payload(item()), before), recoveredPair(payload(record), before))
    }

    @Test fun retriesMayChangeConnectionStateButNotTheChosenIdentity() {
        val next = recoveredPair(payload(item()), before)
        val change = PairUpdate(before, next)
        assertEquals(next, change.applyTo(before.copy(state = BundleState.UNVERIFIED)))
        assertThrows(IllegalArgumentException::class.java) { change.applyTo(before.copy(serial = "another")) }
        assertThrows(IllegalArgumentException::class.java) { change.applyTo(before.copy(privateKeyPem = fresh)) }
    }
}
