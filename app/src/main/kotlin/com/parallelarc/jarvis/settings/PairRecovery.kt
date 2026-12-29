package com.parallelarc.jarvis.settings

import com.parallelarc.jarvis.core.identity.BundleState
import com.parallelarc.jarvis.core.identity.IdentityBundle
import com.parallelarc.jarvis.core.identity.provision.ownerKeyFromPem
import java.time.Instant
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject

/** Reject a stale confirmation if a different pair or key was selected while the sheet was up. */
internal class PairUpdate(private val before: IdentityBundle, val after: IdentityBundle) {
    fun applyTo(saved: IdentityBundle): IdentityBundle {
        require(before.copy(state = saved.state) == saved && after.serial == saved.serial)
        return after
    }
}

/** Only the entry for the selected glasses can leave the already decrypted backup. */
internal fun recoveredPair(payload: JSONObject, current: IdentityBundle): IdentityBundle {
    require(payload.optInt("visor") == 1 && current.serial.isNotBlank())
    val pairs = payload.getJSONObject("credentials").getJSONArray("identities")
    val selected = (0 until pairs.length()).asSequence()
        .mapNotNull { pairs.optJSONObject(it) }
        .single { it.optString("serial") == current.serial }
    val address = selected.getString("glasses_address")
    require(address.isNotBlank() && address.equals(current.glassesAddress, ignoreCase = true))
    require(selected.optString("state") != BundleState.EVICTED)
    val publicKey = selected.optString("device_public_key").takeIf { it.isNotBlank() }?.let {
        Base64.getDecoder().decode(it).also { key ->
            require(key.size == 64)
            require(current.devicePublicKey == null || key.contentEquals(current.devicePublicKey))
        }
    }
    val pem = Base64.getDecoder().decode(selected.getString("private_key_pem"))
    ownerKeyFromPem(pem) // Same validation as setting up an existing owner in Jarvis.
    return current.copy(
        privateKeyPem = pem,
        devicePublicKey = publicKey ?: current.devicePublicKey,
        createdAt = selected.optString("created_at").ifBlank { current.createdAt },
        state = BundleState.UNVERIFIED, // Only the real connection can verify the new pairing.
    )
}

private const val DEVICE_PUBLIC_KEY_BYTES = 64
private val MAC_ADDRESS = Regex("^(?:[0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")

/** The minimal legacy-shaped payload for one caller-confirmed, connected pairing. */
internal fun pairingBackup(pair: IdentityBundle): JSONObject {
    require(pair.state == BundleState.VERIFIED)
    require(pair.serial.isNotBlank() && pair.createdAt.isNotBlank() && pair.provenance.isNotBlank())
    require(MAC_ADDRESS.matches(pair.glassesAddress))
    ownerKeyFromPem(pair.privateKeyPem)
    pair.devicePublicKey?.let { require(it.size == DEVICE_PUBLIC_KEY_BYTES) }

    val identity = JSONObject()
        .put("serial", pair.serial)
        .put("glasses_address", pair.glassesAddress)
        .put("created_at", pair.createdAt)
        .put("state", pair.state)
        .put("provenance", pair.provenance)
        .put("private_key_pem", Base64.getEncoder().encodeToString(pair.privateKeyPem))
    pair.devicePublicKey?.let { identity.put("device_public_key", Base64.getEncoder().encodeToString(it)) }

    return JSONObject()
        .put("visor", 1)
        .put("saved", Instant.now().toString())
        .put("pairingOnly", true)
        .put(
            "credentials",
            JSONObject()
                .put("currentSerial", pair.serial)
                .put("identities", JSONArray().put(identity)),
        )
}

/** Select one pair from a decrypted legacy backup without carrying any other backup data forward. */
internal fun initialPair(payload: JSONObject): IdentityBundle {
    require(payload.optInt("visor") == 1)
    val credentials = payload.optJSONObject("credentials") ?: throw IllegalArgumentException("missing credentials")
    val identities = credentials.optJSONArray("identities") ?: throw IllegalArgumentException("missing identities")
    val rows = (0 until identities.length()).map {
        identities.optJSONObject(it) ?: throw IllegalArgumentException("malformed identity")
    }
    val currentValue = credentials.opt("currentSerial")
    val currentSerial = when (currentValue) {
        null, JSONObject.NULL -> null
        is String -> currentValue.takeIf { it.isNotBlank() }
        else -> throw IllegalArgumentException("malformed current serial")
    }
    val selected = if (currentSerial == null) {
        require(rows.size == 1)
        rows.single()
    } else {
        val matches = rows.filter { requiredText(it, "serial") == currentSerial }
        require(matches.size == 1)
        matches.single()
    }

    val serial = requiredText(selected, "serial")
    val address = requiredText(selected, "glasses_address")
    require(MAC_ADDRESS.matches(address))
    val state = requiredText(selected, "state")
    require(state == BundleState.VERIFIED || state == BundleState.UNVERIFIED)
    val privateKey = Base64.getDecoder().decode(requiredText(selected, "private_key_pem"))
    ownerKeyFromPem(privateKey)

    return IdentityBundle(
        privateKeyPem = privateKey,
        glassesAddress = address,
        serial = serial,
        createdAt = requiredText(selected, "created_at"),
        provenance = requiredText(selected, "provenance"),
        state = BundleState.UNVERIFIED,
        devicePublicKey = optionalDeviceKey(selected),
    )
}

private fun requiredText(item: JSONObject, field: String): String {
    val value = item.opt(field)
    require(value is String && value.isNotBlank()) { "missing or malformed $field" }
    return value
}

private fun optionalDeviceKey(item: JSONObject): ByteArray? = when (val value = item.opt("device_public_key")) {
    null, JSONObject.NULL -> null
    is String -> Base64.getDecoder().decode(value).also { require(it.size == DEVICE_PUBLIC_KEY_BYTES) }
    else -> throw IllegalArgumentException("malformed device public key")
}
