package com.fuzevpn.android

import com.fuzevpn.android.stealth.StealthEntries
import io.flutter.plugin.common.MethodCall
import java.time.Instant
import org.json.JSONObject

internal const val STEALTH_ENTRIES_UNAVAILABLE = "stealth_entries_unavailable"

/** Slots withdrawn atomically with the device, including its transports. */
private fun preparedDeviceSlots(accountId: String) = mutableSetOf(
    SecureStorageKeyPolicy.preparedProfile(accountId, amnezia = false),
    SecureStorageKeyPolicy.preparedProfile(accountId, amnezia = true),
    SecureStorageKeyPolicy.stealthEntries(accountId),
)

/** A cache operation must name an exact target. Only discovery may omit a location. */
internal class ProfileLocation(args: Map<String, Any?>) {
    val accountId = args.requiredString(ACCOUNT_ID)
    val deviceId = args.requiredString(DEVICE_ID)
    val locationId = args.requiredString(LOCATION_ID)
}

/**
 * Owns the current device's profiles and their storage commits. The bridge takes the tunnel
 * mutex for device and key changes. No stored profile is retained across calls.
 */
internal class DeviceProfiles(
    private val store: SecureKeystoreStore,
    wireGuard: WireGuardController,
    private val tile: QuickTileProfileStore,
    private val sessions: SessionStorage,
    private val lifecycle: SessionLifecycle,
    private val updateTile: () -> Unit,
) {
    private val prepared = PreparedProfiles(store, wireGuard)

    /** Local operations only. Decode arguments and open storage on the worker. */
    fun operation(call: MethodCall, ticket: Long): BridgeOperation? {
        fun write(change: (Map<String, Any?>) -> Unit) = call.writeArgs { args ->
            lifecycle.mutate(ticket) { change(args) }
        }
        fun migration() = call.requireMap().let {
            SecureStorageKeyPolicy.locationMigration(it.requiredString(ACCOUNT_ID), it.requiredString(DEVICE_ID))
        }
        return when (call.method) {
            "storageReadLocationMigration" -> BridgeOperation { store.readSlot(migration()) }
            "storageWriteLocationMigration" -> write(::storeLocationMigration)
            "storageClearLocationMigration" -> writeOperation { lifecycle.mutate(ticket) { store.deleteSlot(migration()) } }
            // Withdraw the tile before a possible move, restore it if the device stayed put.
            "leaveQuickTilePlace" -> write {
                tile.leavePlace(it.requiredString(ACCOUNT_ID), it.requiredString(DEVICE_ID), it.requiredString(LOCATION_ID))
            }
            "keepQuickTilePlace" -> write { tile.keepPlace(it.requiredString(ACCOUNT_ID), it.requiredString(DEVICE_ID)) }
            "stealthStatus" -> call.readArgs { args ->
                val device = args.requiredString(DEVICE_ID)
                sessionRead { storedStealthEntries(args.requiredString(ACCOUNT_ID)) }?.takeIf { it.deviceId == device }?.status()
            }
            else -> null
        }
    }

    // Account switches retain the device and its registered key. Removing the device erases both.
    fun clearProfiles(accountId: String, removeDevice: Boolean = false) {
        tile.clearIf(accountId, amnezia = true)
        val deleted = preparedDeviceSlots(accountId)
        if (removeDevice) {
            deleted += SecureStorageKeyPolicy.currentDevice(accountId)
            deleted += SecureStorageKeyPolicy.amneziaPrivateKey(accountId)
        }
        store.updateSlotsAtomically(emptyMap(), deleted)
    }

    /** Read the old binding before the commit fence and recheck the session at commit. */
    fun writeCurrentDevice(accountId: String, deviceId: String, enrolled: String?, ticket: Long, invalidateResume: () -> Unit) {
        val slot = SecureStorageKeyPolicy.currentDevice(accountId)
        var previous: String? = null
        var keepKey = false
        lifecycle.mutate(ticket, prepare = {
            previous = store.readStrict(slot)
            if (previous != deviceId) {
                keepKey = enrolled != null && prepared.holdsAmneziaKey(accountId, enrolled)
                invalidateResume()
            }
        }) {
            if (previous == deviceId) return@mutate store.writeSlot(slot, deviceId)
            val deleted = preparedDeviceSlots(accountId)
            // Keep a first enrollment's key or the key explicitly registered for this device.
            if (previous != null) {
                tile.clearIf(accountId, amnezia = true)
                if (!keepKey) deleted += SecureStorageKeyPolicy.amneziaPrivateKey(accountId)
            }
            try {
                store.updateSlotsAtomically(mapOf(slot to deviceId), deleted)
            } finally {
                // A failed disk write can already have changed the tile's view in memory.
                updateTile()
            }
        }
    }

    private fun currentDevice(accountId: String): String? =
        store.readStrict(SecureStorageKeyPolicy.currentDevice(accountId))

    private fun requireDevice(accountId: String, deviceId: String) {
        if (currentDevice(accountId) != deviceId) throw VpnNativeException("session_operation_cancelled")
    }

    /**
     * A confirmed move and a profile supplied for another place both invalidate the old tile.
     * Withdraw it in the same commit. A disk refusal can still change this process's view, so
     * request a redraw even on failure. A retry may no longer find anything to withdraw.
     */
    private inline fun commitAt(
        accountId: String, deviceId: String, locationId: String, write: (Set<SecureStorageSlot>) -> Unit,
    ) {
        val former = tile.slotOfAnotherPlace(accountId, deviceId, locationId)
        try { write(setOfNotNull(former)) }
        finally { if (former != null) tile.withdrawnByCommit() }
    }

    private fun storeLocationMigration(args: Map<String, Any?>) {
        val payload = args.requiredString(PAYLOAD)
        val accountId = args.requiredString(ACCOUNT_ID)
        val deviceId = args.requiredString(DEVICE_ID)
        commitAt(accountId, deviceId, JSONObject(payload).getString("target_location_id")) { deleted ->
            val slot = SecureStorageKeyPolicy.locationMigration(accountId, deviceId)
            store.updateSlotsAtomically(mapOf(slot to payload), deleted)
        }
    }

    fun cachePreparedProfile(request: WireGuardRequest, publicKey: String, ticket: Long) {
        sessions.requireAccountSession(ticket, request.accountId)
        lifecycle.current(ticket) {
            requireDevice(request.accountId, request.deviceId)
            commitAt(request.accountId, request.deviceId, request.locationId) { prepared.save(request, publicKey, it) }
        }
    }

    private fun hasProfile(place: ProfileLocation, amnezia: Boolean): Boolean =
        prepared.get(place.accountId, place.deviceId, place.locationId, amnezia) != null

    fun hasCachedProfile(place: ProfileLocation, amnezia: Boolean, ticket: Long): Boolean {
        val found = currentDevice(place.accountId) == place.deviceId && hasProfile(place, amnezia)
        lifecycle.check(ticket)
        return found
    }

    /** Recheck the session before a nonempty deletion. Keep enrolled keys. */
    fun discardPreparedProfile(place: ProfileLocation, amnezia: Boolean, ticket: Long) {
        requireDevice(place.accountId, place.deviceId)
        val deleted = buildSet {
            if (hasProfile(place, amnezia)) add(SecureStorageKeyPolicy.preparedProfile(place.accountId, amnezia))
            if (!amnezia) {
                val entries = storedStealthEntries(place.accountId)
                if (entries != null && entries.deviceId == place.deviceId && entries.locationId == place.locationId) {
                    add(SecureStorageKeyPolicy.stealthEntries(place.accountId))
                }
            }
        }
        if (deleted.isNotEmpty()) lifecycle.current(ticket) { store.updateSlotsAtomically(emptyMap(), deleted) }
    }

    /** A late import cannot recreate a retired device's entries. */
    fun importStealthEntries(place: ProfileLocation, destination: String, payload: String, ticket: Long): Map<String, Any> {
        sessions.requireAccountSession(ticket, place.accountId)
        return lifecycle.mutate(ticket) {
            requireDevice(place.accountId, place.deviceId)
            val entries = StealthEntries.fromApi(payload, place.deviceId, place.locationId, destination, Instant.now())
            store.writeSlot(SecureStorageKeyPolicy.stealthEntries(place.accountId), entries.encode())
            entries.importSummary()
        }
    }

    fun clearStealthEntries(accountId: String, ticket: Long) =
        lifecycle.mutate(ticket) { store.deleteSlot(SecureStorageKeyPolicy.stealthEntries(accountId)) }

    private fun storedStealthEntries(accountId: String): StealthEntries? {
        val slot = SecureStorageKeyPolicy.stealthEntries(accountId)
        val raw = store.readProfileSlot(slot) ?: return null
        return StealthEntries.decode(raw) ?: run {
            store.deleteSlot(slot)
            null
        }
    }

    /** Recheck the device, location, endpoint and expiry on every use, including recovery. */
    fun matchingStealthEntries(request: WireGuardRequest): StealthEntries? =
        storedStealthEntries(request.accountId)?.takeIf {
            it.usableFor(request.deviceId, request.locationId, request.endpoint, Instant.now())
        }

    /**
     * Check the encrypted entries and the build without probing any network. Explicit stealth
     * needs them. Automatic can still use the direct profiles after an absence or a refused read.
     */
    fun stealthEntriesFor(request: WireGuardRequest): StealthEntries? {
        if (request.transport == WireGuardTransport.DIRECT) return null
        if (request.amnezia != null) throw VpnNativeException("invalid_arguments")
        val required = request.transport == WireGuardTransport.STEALTH
        if (BuildConfig.STEALTH_ENGINE_VERSION.isEmpty()) {
            if (required) throw VpnNativeException("stealth_engine_unavailable")
            return null
        }
        if (required) return matchingStealthEntries(request) ?: throw VpnNativeException(STEALTH_ENTRIES_UNAVAILABLE)
        return try { matchingStealthEntries(request) } catch (_: Exception) { null }
    }

    /**
     * A cold start may be unable to contact /me. Discover only this session's current device.
     * A migration in progress makes the destination ambiguous until the API confirms it.
     * Only discovery may omit a location. A supplied destination always limits the lookup.
     */
    fun readPreparedTarget(args: Map<String, Any?>, ticket: Long): Map<String, String>? {
        lifecycle.check(ticket)
        val accountId = store.readStrict(SecureStorageKeyPolicy.activeUser()) ?: return null
        val deviceId = currentDevice(accountId) ?: return null
        sessions.localSession(accountId, deviceId)
        if (store.readStrict(SecureStorageKeyPolicy.locationMigration(accountId, deviceId)) != null) return null
        val locationId = if (args.containsKey(LOCATION_ID)) args.requiredString(LOCATION_ID) else null
        val target = preparedRequest(accountId, deviceId, locationId, args.requiredString("preference")) ?: return null
        if (target.transport == WireGuardTransport.STEALTH &&
            runCatching { stealthEntriesFor(target) }.getOrNull() == null) return null
        // Discovery returns metadata only. The profile, token and address stay native.
        lifecycle.check(ticket)
        return mapOf(ACCOUNT_ID to target.accountId, DEVICE_ID to target.deviceId,
            LOCATION_ID to target.locationId, LOCATION_NAME to target.locationName)
    }

    /** Start always rechecks the exact location, even when discovered through readPreparedTarget. */
    fun preparedRequest(place: ProfileLocation, preference: String, ticket: Long): WireGuardRequest {
        lifecycle.check(ticket)
        sessions.localSession(place.accountId, place.deviceId, identityMismatch = "session_operation_cancelled")
        return preparedRequest(place.accountId, place.deviceId, place.locationId, preference)
            ?: throw VpnNativeException("cached_profile_unavailable")
    }

    private fun preparedRequest(accountId: String, deviceId: String, locationId: String?, preference: String): WireGuardRequest? {
        fun profile(amnezia: Boolean) = prepared.get(accountId, deviceId, locationId, amnezia)
        return when (preference) {
            "automatic" -> profile(false)?.copy(transport = WireGuardTransport.AUTO) ?: profile(true)
            "wireguard" -> profile(false)
            "amneziawg" -> profile(true)
            "stealth" -> profile(false)?.copy(transport = WireGuardTransport.STEALTH)
            else -> throw VpnNativeException("invalid_arguments")
        }
    }

    /** Recheck under the connection mutex in case a profile was replaced or revoked after lookup. */
    fun isPreparedProfileCurrent(request: WireGuardRequest): Boolean =
        prepared.get(request.accountId, request.deviceId, request.locationId, request.amnezia != null) ==
            request.copy(transport = WireGuardTransport.DIRECT)

    // Both protocols identify the node by its literal IPv4, on distinct UDP ports.
    private fun sameNode(request: WireGuardRequest, amnezia: Boolean): WireGuardRequest? =
        prepared.get(request.accountId, request.deviceId, request.locationId, amnezia)
            ?.takeIf { it.endpoint.substringBefore(':') == request.endpoint.substringBefore(':') }

    fun sameNodeAmnezia(request: WireGuardRequest): WireGuardRequest? {
        if (request.transport != WireGuardTransport.AUTO) return null
        return try {
            sameNode(request, amnezia = true)
        } catch (_: SecureStorageException) {
            // An unreadable optional profile does not invalidate a usable primary profile.
            null
        }
    }

    fun sameNodePrimary(request: WireGuardRequest): WireGuardRequest? =
        sameNode(request, amnezia = false)?.copy(transport = WireGuardTransport.AUTO)

    /** Only the tile's last proven regular WireGuard profile, with the explicitly requested transport. */
    fun cachedWireGuardRequest(args: Map<String, Any?>): WireGuardRequest {
        val place = ProfileLocation(args)
        if (args[TRANSPORT] == null) throw VpnNativeException("invalid_arguments")
        val transport = args.transportArgument()
        // QuickTileProfile already binds this request to a WireGuard profile at the exact same place.
        val request = try { tile.read()?.wireGuardRequest } catch (_: SecureStorageException) { null }
        return request?.takeIf {
            it.amnezia == null && it.accountId == place.accountId &&
                it.deviceId == place.deviceId && it.locationId == place.locationId
        }?.copy(transport = transport) ?: throw VpnNativeException("cached_profile_unavailable")
    }
}
