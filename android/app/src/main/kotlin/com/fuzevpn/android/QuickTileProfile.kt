package com.fuzevpn.android

import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject

/** A fresh identity per tunnel start, even when reconnecting the same account, device and location. */
internal class TunnelTarget(
    val accountId: String, val deviceId: String, val locationId: String, val locationName: String,
) {
    fun matches(account: String, device: String) = accountId == account && deviceId == device
    // A new display name alone does not change the tunnel.
    fun matches(profile: QuickTileProfile) = matches(profile.accountId, profile.deviceId) && locationId == profile.locationId
    fun openVpnProfile(network: TunnelNetworkSpec) =
        QuickTileProfile(VpnProtocol.OPENVPN, accountId, deviceId, locationId, locationName, openVpnNetwork = network)
}

/** The tile's slot: its profile, with the OpenVPN identity that profile's tunnel was proven with. */
internal class SavedQuickTile(val profile: QuickTileProfile, val openVpnIdentity: String?) {
    fun encode(): String = if (openVpnIdentity == null) profile.encode()
        else JSONObject(profile.encode()).put(IDENTITY_FINGERPRINT, openVpnIdentity).toString()

    companion object {
        // Beside the profile, never inside it: the resume record holds the same profile and names its own identity.
        private const val IDENTITY_FINGERPRINT = "identity_fingerprint"
        private val fingerprint = Regex("[0-9a-f]{64}")

        fun decode(value: String): SavedQuickTile? {
            val profile = QuickTileProfile.decode(value) ?: return null
            if (profile.protocol != VpnProtocol.OPENVPN) return SavedQuickTile(profile, null)
            val identity = JSONObject(value).opt(IDENTITY_FINGERPRINT) ?: return SavedQuickTile(profile, null)
            return if (identity is String && fingerprint.matches(identity)) SavedQuickTile(profile, identity) else null
        }
    }
}

/**
 * The last tunnel that reached a native connected proof. It is encrypted by
 * [SecureKeystoreStore] and is the only profile the Quick Settings tile may
 * reconnect. No token, private key, OpenVPN certificate, CSR, or canonical
 * OpenVPN profile is duplicated into this record. The AmneziaWG node's
 * header key is stored here only for the lifetime of the encrypted profile.
 */
internal data class QuickTileProfile(
    val protocol: VpnProtocol,
    val accountId: String,
    val deviceId: String,
    val locationId: String,
    val locationName: String,
    val wireGuardRequest: WireGuardRequest? = null,
    val openVpnNetwork: TunnelNetworkSpec? = null,
    // If only AWG was ready, retry the normal Auto order once WG has been prepared.
    val automaticAmnezia: Boolean = false,
) {
    init {
        require(!automaticAmnezia || amnezia)
        requireIdentifier(accountId)
        requireIdentifier(deviceId)
        requireIdentifier(locationId)
        requireDisplayName(locationName)
        require((protocol == VpnProtocol.WIREGUARD) == (wireGuardRequest != null))
        require(protocol == VpnProtocol.OPENVPN || openVpnNetwork == null)
        wireGuardRequest?.let {
            require(it.accountId == accountId && it.deviceId == deviceId)
            require(it.locationId == locationId && it.locationName == locationName)
        }
    }

    val amnezia: Boolean get() = wireGuardRequest?.amnezia != null

    override fun toString() = "QuickTileProfile(protocol=$protocol, amnezia=$amnezia, redacted=true)"

    fun encode(): String = JSONObject().apply {
        put("version", FORMAT_VERSION)
        // An older app must reject this profile, never open it as ordinary WireGuard.
        put("protocol", if (amnezia) AmneziaParameters.PROTOCOL else protocol.wireValue)
        put("account_id", accountId)
        put("device_id", deviceId)
        put("location_id", locationId)
        put("location_name", locationName)
        openVpnNetwork?.let { put("openvpn_network", JSONObject(it.encode())) }
        wireGuardRequest?.let { request ->
            if (request.amnezia != null) {
                request.amnezia.writeTile(this, request)
                if (automaticAmnezia) put("automatic_amnezia", true)
                return@let
            }
            put("wireguard", JSONObject().apply {
                put("address", request.address)
                put("dns", JSONArray(request.dns))
                put("server_public_key", request.serverPublicKey)
                put("endpoint", request.endpoint)
                put("allowed_ips", JSONArray(request.allowedIps))
                put("addresses", JSONArray(request.network.addresses))
                put("ip_families", JSONArray(request.network.ipFamilies))
                // The preference, never the transport that won. Absent: direct, so a direct
                // profile reads as it always did, and a version without the stealth mode ignores it.
                if (request.transport != WireGuardTransport.DIRECT) put("transport", request.transport.wireValue)
            })
        }
    }.toString()

    companion object {
        private const val FORMAT_VERSION = 1
        private val identifier = Regex("[A-Za-z0-9._-]{1,160}")

        fun decode(value: String): QuickTileProfile? = runCatching {
            require(value.length in 2..MAX_ENCODED_LENGTH)
            val root = JSONObject(value)
            require(root.getInt("version") == FORMAT_VERSION)
            if (root.get("protocol") == AmneziaParameters.PROTOCOL) {
                require(root.get("version") == FORMAT_VERSION)
                val automatic = root.has("automatic_amnezia")
                if (automatic) require(root.remove("automatic_amnezia") == true)
                val request = AmneziaParameters.readTile(root)
                return@runCatching QuickTileProfile(
                    VpnProtocol.WIREGUARD, request.accountId, request.deviceId,
                    request.locationId, request.locationName, wireGuardRequest = request, automaticAmnezia = automatic,
                )
            }
            require(!root.has("automatic_amnezia"))
            require(!root.has("parameters") && !root.has("protocol_version") && !root.has("schema_version"))
            val protocol = VpnProtocol.fromWireValue(root.getString("protocol"))
                ?: error("invalid_protocol")
            val accountId = root.getString("account_id").also(::requireIdentifier)
            val deviceId = root.getString("device_id").also(::requireIdentifier)
            val locationId = root.getString("location_id").also(::requireIdentifier)
            val locationName = root.getString("location_name").also(::requireDisplayName)
            val request = if (protocol == VpnProtocol.WIREGUARD) {
                val wireGuard = root.getJSONObject("wireguard")
                WireGuardRequest(
                    accountId = accountId,
                    deviceId = deviceId,
                    locationId = locationId,
                    locationName = locationName,
                    address = wireGuard.requiredText("address"),
                    dns = wireGuard.requiredList("dns", 8),
                    serverPublicKey = wireGuard.requiredText("server_public_key"),
                    endpoint = wireGuard.requiredText("endpoint"),
                    allowedIps = wireGuard.requiredList("allowed_ips", 16),
                    network = TunnelNetworkSpec.from(buildMap {
                        put("address", wireGuard.requiredText("address"))
                        put("allowed_ips", wireGuard.requiredList("allowed_ips", 16))
                        if (wireGuard.has("addresses")) put("addresses", wireGuard.requiredList("addresses", 2))
                        if (wireGuard.has("ip_families")) put("ip_families", wireGuard.requiredList("ip_families", 2))
                    }),
                    transport = if (wireGuard.has("transport")) {
                        requireNotNull(WireGuardTransport.fromWireValue(wireGuard.getString("transport")))
                    } else WireGuardTransport.DIRECT,
                )
            } else {
                require(!root.has("wireguard"))
                null
            }
            QuickTileProfile(
                protocol = protocol,
                accountId = accountId,
                deviceId = deviceId,
                locationId = locationId,
                locationName = locationName,
                wireGuardRequest = request,
                openVpnNetwork = if (root.has("openvpn_network")) TunnelNetworkSpec.decode(root.getJSONObject("openvpn_network").toString()) else null,
            )
        }.getOrNull()

        private fun JSONObject.requiredText(key: String): String = getString(key).also { value ->
            require(value.isNotBlank() && value.length <= MAX_FIELD_LENGTH)
            require(value.none { it == '\n' || it == '\r' || it == '\u0000' })
        }

        private fun JSONObject.requiredList(key: String, maximum: Int): List<String> {
            val values = getJSONArray(key)
            require(values.length() in 1..maximum)
            return List(values.length()) { index ->
                values.getString(index).also { value ->
                    require(value.isNotBlank() && value.length <= MAX_FIELD_LENGTH)
                    require(value.none { it == '\n' || it == '\r' || it == '\u0000' })
                }
            }
        }

        fun requireIdentifier(value: String) {
            require(identifier.matches(value))
        }

        fun requireDisplayName(value: String) {
            require(value.isNotBlank() && value.length <= 96)
            require(value.none(Char::isISOControl))
        }

        private const val MAX_FIELD_LENGTH = 2_048
        private const val MAX_ENCODED_LENGTH = 16_384
    }
}

internal class QuickTileProfileStore(
    private val secureStore: SecureKeystoreStore,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    // An active tile is refreshed only on request (A09-services-01).
    private val onChanged: () -> Unit = {},
) {
    private val slot = SecureStorageKeyPolicy.quickTileProfile()

    /** What [leavePlace] withdrew, until [keepPlace] or any later change of the tile. Never stored. */
    @Volatile private var left: SavedQuickTile? = null

    /** The last [leavePlace], and when, if the storage refused its erasure. Its callers hold one lock. */
    private var refusedLeave: Pair<List<String>, Long>? = null

    fun read(): QuickTileProfile? = readSaved()?.profile

    private fun readSaved(): SavedQuickTile? {
        val raw = secureStore.read(slot.scope, slot.key) ?: return null
        return SavedQuickTile.decode(raw) ?: run {
            secureStore.delete(slot.scope, slot.key)
            null
        }
    }

    /** [openVpnIdentity]: the identity an OpenVPN [profile] was just proven with. */
    fun write(profile: QuickTileProfile, openVpnIdentity: String? = null) {
        left = null
        secureStore.write(slot.scope, slot.key, SavedQuickTile(profile, openVpnIdentity).encode())
        onChanged()
    }

    /**
     * A device has one stored OpenVPN profile, that of its last activation, whatever the place it was for.
     * [profile], read from here, may only start it while [currentIdentity] is the one it was proven with.
     * Stored by 1.4.0 or earlier, it names none: it is good until an activation replaces the identity
     * ([followingOpenVpnIdentity]).
     */
    fun requireOpenVpnIdentity(profile: QuickTileProfile, currentIdentity: String) {
        val saved = readSaved()
        if (saved?.profile != profile) throw VpnNativeException("quick_tile_profile_unavailable")
        if (saved.openVpnIdentity != null && saved.openVpnIdentity != currentIdentity) {
            throw VpnNativeException("system_vpn_resume_identity_changed")
        }
    }

    /**
     * An activation for [locationId] is about to make [identity] the stored OpenVPN identity of this device,
     * before its tunnel is proven: what the tile becomes, for the commit that stores that identity. Written
     * apart, it would name an identity the storage then refused, or the former one. The profile of that place
     * follows it: it would start that same place. The one of another place keeps the identity it names, no
     * longer the stored one; without any, it is removed. So is a WireGuard one of another place
     * ([slotOfAnotherPlace]).
     */
    fun followingOpenVpnIdentity(accountId: String, deviceId: String, locationId: String,
        network: TunnelNetworkSpec, identity: String): RelatedRecords {
        val unchanged = RelatedRecords()
        val saved = try {
            readSaved()
        } catch (error: SecureStorageException) {
            // Removed by that read, or replaced by the next proven tunnel: nothing a click could start.
            if (error.code == "secure_storage_corrupt") return unchanged
            throw error
        } ?: return unchanged
        val stored = { left = null; onChanged() }
        val profile = saved.profile
        return when {
            profile.accountId != accountId || profile.deviceId != deviceId -> unchanged
            profile.locationId != locationId ->
                if (saved.openVpnIdentity == null) RelatedRecords(deleted = setOf(slot), stored = stored) else unchanged
            profile.protocol != VpnProtocol.OPENVPN -> unchanged
            saved.openVpnIdentity == identity && profile.openVpnNetwork == network -> unchanged
            else -> RelatedRecords(mapOf(slot to SavedQuickTile(profile.copy(openVpnNetwork = network), identity).encode()), stored = stored)
        }
    }

    /** A device commit removed this slot outside this store. */
    fun withdrawnByCommit() {
        left = null
        onChanged()
    }

    /**
     * This slot, when it holds a profile of the same device for another place than [locationId]. A device has one
     * place on the server: once it is moved to [locationId], the node of the former no longer knows it.
     */
    fun slotOfAnotherPlace(accountId: String, deviceId: String, locationId: String): SecureStorageSlot? = try {
        slot.takeIf { read()?.let { it.accountId == accountId && it.deviceId == deviceId && it.locationId != locationId } == true }
    } catch (error: SecureStorageException) {
        // Removed by that read.
        if (error.code == "secure_storage_corrupt") null else throw error
    }

    /**
     * A request about to leave may move this device to [locationId]. Its profile of another place is no longer
     * offered from now on, whatever becomes of the answer, of the request or of this process.
     *
     * Refused by the disk alone, the erasure already holds in this process: asked again, the same request finds an
     * empty slot, and [left] still says what it withdrew. Later, it is another request: the first may have left since
     * and moved the device.
     */
    fun leavePlace(accountId: String, deviceId: String, locationId: String) {
        val request = listOf(accountId, deviceId, locationId)
        val again = refusedLeave?.let { (refused, at) -> refused == request && clock() - at < ASKED_AGAIN_MS } == true
        refusedLeave = null
        if (!again || left == null) {
            left = null
            slotOfAnotherPlace(accountId, deviceId, locationId) ?: return
            left = readSaved()
        }
        try {
            erase()
        } catch (error: Exception) {
            refusedLeave = request to clock()
            throw error
        }
    }

    /**
     * The request [leavePlace] was called for moved nothing. Its profile comes back, unless the tile or this
     * device's identity changed since: a late refusal says nothing of what came after its request. That includes
     * what changed while the storage was waited for. Forgotten only once stored: refused, it can be asked again.
     */
    fun keepPlace(accountId: String, deviceId: String) {
        secureStore.patiently(StoragePatience.Access.WRITE) {
            left?.takeIf { it.profile.accountId == accountId && it.profile.deviceId == deviceId }?.let { saved ->
                secureStore.write(slot.scope, slot.key, saved.encode())
                left = null
                onChanged()
            }
        }
    }

    fun clear() {
        left = null
        erase()
    }

    /** Shown even if refused: when the disk alone refuses, this process no longer reads the profile. */
    private fun erase() = try {
        secureStore.delete(slot.scope, slot.key)
    } finally {
        onChanged()
    }

    fun clearIf(
        accountId: String,
        deviceId: String? = null,
        protocol: VpnProtocol? = null,
        amnezia: Boolean? = null,
    ) {
        left = null
        val profile = read() ?: return
        if (profile.accountId == accountId &&
            (deviceId == null || profile.deviceId == deviceId) &&
            (protocol == null || profile.protocol == protocol) &&
            (amnezia == null || profile.amnezia == amnezia)
        ) clear()
    }

    private companion object {
        /** The app asks again after a second at most (lib/core/storage_retry.dart), and another command can hold it back. */
        const val ASKED_AGAIN_MS = 5_000L
    }
}
