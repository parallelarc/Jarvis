package com.parallelarc.jarvis.settings

import com.parallelarc.jarvis.core.identity.BundleState
import com.parallelarc.jarvis.core.identity.IdentityBundle
import com.parallelarc.jarvis.core.identity.provision.ownerKeyFromPem
import java.util.Base64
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
