package com.fuzevpn.android

import com.fuzevpn.android.StoragePatience.Access
import java.security.MessageDigest
import org.json.JSONObject

/** Hash the text sent at enrolment, as for the identity loaded into the running tunnel. */
internal fun wireGuardIdentityFingerprint(publicKey: String): String = MessageDigest.getInstance("SHA-256")
    .digest(publicKey.toByteArray(Charsets.UTF_8))
    .toHexString()

/** The store removed a corrupt profile. A temporary Keystore refusal must reach the caller. */
internal fun SecureKeystoreStore.readProfileSlot(slot: SecureStorageSlot): String? = try {
    read(slot.scope, slot.key)
} catch (error: SecureStorageException) {
    if (error.code == "secure_storage_corrupt") null else throw error
}

/**
 * Two session-scoped, encrypted profiles for the current device. Reuse the tile codec
 * without writing a connection proof, a transport preference or a second copy of a
 * private key. [DeviceProfiles] checks the session and device before admitting use.
 */
internal class PreparedProfiles(
    private val store: SecureKeystoreStore,
    private val wireGuard: WireGuardController,
) {
    /** Whether [publicKey] is the AmneziaWG key stored here. An unreadable store refuses the binding. */
    fun holdsAmneziaKey(accountId: String, publicKey: String): Boolean = try {
        wireGuard.existingIdentityFingerprint(accountId, amnezia = true) == wireGuardIdentityFingerprint(publicKey)
    } catch (error: VpnNativeException) {
        if (error.code == "wireguard_identity_store_failed") throw error
        false
    }

    /** [superseded]: slots this profile makes unusable, erased by the same write. */
    fun save(request: WireGuardRequest, publicKey: String, superseded: Set<SecureStorageSlot> = emptySet()) {
        require(request.transport == WireGuardTransport.DIRECT)
        AmneziaParameters.requireServerPublicKey(request.serverPublicKey)
        val profile = QuickTileProfile(
            VpnProtocol.WIREGUARD, request.accountId, request.deviceId,
            request.locationId, request.locationName, wireGuardRequest = request,
        )
        val slot = SecureStorageKeyPolicy.preparedProfile(request.accountId, profile.amnezia)
        val fingerprint = wireGuardIdentityFingerprint(publicKey)
        val payload = JSONObject()
            .put("version", 1)
            .put("identity_fingerprint", fingerprint)
            .put("profile", profile.encode())
            .toString()
        // A delayed API response must never associate a configuration with a replacement key.
        store.together(Access.WRITE) {
            if (wireGuard.existingIdentityFingerprint(request.accountId, profile.amnezia) != fingerprint) {
                throw VpnNativeException("session_operation_cancelled")
            }
            store.updateSlotsAtomically(mapOf(slot to payload), superseded)
        }
    }

    fun get(
        accountId: String,
        deviceId: String,
        locationId: String?,
        amnezia: Boolean,
    ): WireGuardRequest? = store.together(Access.READ) { stored(accountId, deviceId, locationId, amnezia) }

    private fun stored(accountId: String, deviceId: String, locationId: String?, amnezia: Boolean): WireGuardRequest? {
        val slot = SecureStorageKeyPolicy.preparedProfile(accountId, amnezia)
        val payload = store.readProfileSlot(slot) ?: return null
        val (request, fingerprint) = try {
            val root = JSONObject(payload)
            require(root.length() == 3 && root.get("version") == 1)
            val profile = requireNotNull(QuickTileProfile.decode(root.get("profile") as String))
            val request = requireNotNull(profile.wireGuardRequest)
            require(request.accountId == accountId && profile.amnezia == amnezia)
            require(request.transport == WireGuardTransport.DIRECT)
            AmneziaParameters.requireServerPublicKey(request.serverPublicKey)
            request to (root.get("identity_fingerprint") as String)
        } catch (_: Exception) {
            store.delete(slot.scope, slot.key)
            return null
        }
        if (request.deviceId != deviceId || (locationId != null && request.locationId != locationId)) return null
        val current = try {
            wireGuard.existingIdentityFingerprint(accountId, amnezia)
        } catch (error: VpnNativeException) {
            (error.cause as? SecureStorageException)?.let { throw it }
            if (error.code != "wireguard_identity_unavailable" && error.code != "wireguard_identity_invalid") throw error
            null
        }
        if (current != fingerprint) {
            store.delete(slot.scope, slot.key)
            return null
        }
        return request
    }

    fun clear(accountId: String, amnezia: Boolean? = null) {
        val slots = buildSet {
            if (amnezia != true) add(SecureStorageKeyPolicy.preparedProfile(accountId, amnezia = false))
            if (amnezia != false) add(SecureStorageKeyPolicy.preparedProfile(accountId, amnezia = true))
        }
        store.updateSlotsAtomically(emptyMap(), slots)
    }
}
