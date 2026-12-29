package com.parallelarc.jarvis.settings

import com.parallelarc.jarvis.core.identity.BundleState
import com.parallelarc.jarvis.core.identity.IdentityBundle
import com.parallelarc.jarvis.core.identity.provision.generateOwnerKey
import com.parallelarc.jarvis.core.identity.provision.ownerKeyFromPem
import java.time.Instant
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PairArchiveTest {
    private val address = "02:00:00:00:00:01"
    private val pair = IdentityBundle(
        generateOwnerKey().pem,
        address,
        "fixture-pair",
        "2026-12-20T00:00:00Z",
        "change-owner",
        BundleState.VERIFIED,
        ByteArray(64) { 7 },
    )
    private val base64 = Regex("^[A-Za-z0-9+/]+={0,2}$")

    private fun encode(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)

    private fun record(bundle: IdentityBundle) = JSONObject()
        .put("serial", bundle.serial)
        .put("glasses_address", bundle.glassesAddress)
        .put("created_at", bundle.createdAt)
        .put("state", bundle.state)
        .put("provenance", bundle.provenance)
        .put("private_key_pem", encode(bundle.privateKeyPem))
        .put("device_public_key", encode(requireNotNull(bundle.devicePublicKey)))

    private fun payload(rows: List<JSONObject>, currentSerial: String? = null) = JSONObject()
        .put("visor", 1)
        .put("credentials", JSONObject().apply {
            if (currentSerial != null) put("currentSerial", currentSerial)
            put("identities", JSONArray().apply { rows.forEach(::put) })
        })

    @Test fun pairingArchiveHasOnlyLegacyPairingFieldsAndSurvivesEncryption() {
        val backup = pairingBackup(pair)
        val credentials = backup.getJSONObject("credentials")
        val identity = credentials.getJSONArray("identities").getJSONObject(0)

        assertEquals(setOf("visor", "saved", "pairingOnly", "credentials"), backup.keys().asSequence().toSet())
        assertEquals(setOf("currentSerial", "identities"), credentials.keys().asSequence().toSet())
        assertEquals(
            setOf(
                "serial", "glasses_address", "created_at", "state", "provenance",
                "private_key_pem", "device_public_key",
            ),
            identity.keys().asSequence().toSet(),
        )
        assertEquals(1, backup.getInt("visor"))
        assertTrue(backup.getBoolean("pairingOnly"))
        Instant.parse(backup.getString("saved"))
        assertEquals(pair.serial, credentials.getString("currentSerial"))
        assertEquals(1, credentials.getJSONArray("identities").length())
        assertTrue(identity.getString("private_key_pem").matches(base64))
        assertTrue(identity.getString("device_public_key").matches(base64))
        ownerKeyFromPem(Base64.getDecoder().decode(identity.getString("private_key_pem")))
        assertEquals(64, Base64.getDecoder().decode(identity.getString("device_public_key")).size)

        val phrase = "synthetic fixture only".toCharArray()
        val decrypted = BackupCrypto.decrypt(BackupCrypto.encrypt(backup, phrase), phrase)
        assertEquals(pair.copy(state = BundleState.UNVERIFIED), initialPair(decrypted))
    }

    @Test fun pairingArchiveRejectsAnythingNotYetVerifiedOrMalformed() {
        val rejected = listOf(
            pair.copy(state = BundleState.UNVERIFIED),
            pair.copy(state = BundleState.EVICTED),
            pair.copy(privateKeyPem = byteArrayOf(1)),
            pair.copy(devicePublicKey = ByteArray(63)),
            pair.copy(glassesAddress = ""),
            pair.copy(glassesAddress = "fixture-address"),
        )
        rejected.forEach { assertThrows(Exception::class.java) { pairingBackup(it) } }
    }

    @Test fun fullBackupSelectionIsExplicitAndCarriesNoUnrelatedData() {
        val other = pair.copy(
            privateKeyPem = generateOwnerKey().pem,
            glassesAddress = "02:00:00:00:00:02",
            serial = "fixture-other",
            devicePublicKey = ByteArray(64) { 9 },
        )
        val fullBackup = payload(listOf(record(other), record(pair)), pair.serial)
            .put("assistant", JSONObject().put("enabled", false))
            .put("accounts", JSONObject().put("login", "fixture-account"))
        fullBackup.getJSONObject("credentials").put("metaLogin", "fixture-login")

        assertEquals(pair.copy(state = BundleState.UNVERIFIED), initialPair(fullBackup))
    }

    @Test fun uniquePairMayBeRecoveredWithoutAnExplicitCurrentSerial() {
        val backup = payload(listOf(record(pair)))
        assertEquals(pair.copy(state = BundleState.UNVERIFIED), initialPair(backup))
    }

    @Test fun initialRecoveryFailsClosedForTargetAndPairingProblems() {
        val other = pair.copy(serial = "fixture-other", glassesAddress = "02:00:00:00:00:02")
        val rejected = listOf(
            payload(emptyList()),
            payload(listOf(record(pair), record(other))),
            payload(listOf(record(other)), pair.serial),
            payload(listOf(record(pair), record(pair)), pair.serial),
            payload(listOf(record(pair.copy(glassesAddress = "")))),
            payload(listOf(record(pair.copy(glassesAddress = "fixture-address")))),
            payload(listOf(record(pair).put("private_key_pem", encode(byteArrayOf(1))))),
            payload(listOf(record(pair).put("private_key_pem", "not base64"))),
            payload(listOf(record(pair).put("device_public_key", encode(ByteArray(63))))),
            payload(listOf(record(pair).put("state", BundleState.EVICTED))),
            payload(listOf(record(pair).put("state", "unknown"))),
            payload(listOf(record(pair))).put("visor", 2),
        )
        rejected.forEach { assertThrows(Exception::class.java) { initialPair(it) } }
    }

    @Test fun olderPairingWithoutDeviceKeyRemainsRecoverable() {
        val record = record(pair).apply { remove("device_public_key") }
        assertEquals(
            pair.copy(state = BundleState.UNVERIFIED, devicePublicKey = null),
            initialPair(payload(listOf(record))),
        )
    }
}
