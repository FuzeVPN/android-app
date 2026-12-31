package com.fuzevpn.android

import com.wireguard.crypto.Key
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/** Real encrypted store and X25519 identities. No Android Keystore, network or tunnel. */
class PreparedProfilesTest {
    private val fixture = WireGuardWorkerFixture()
    private val account = fixture.account
    private val store = fixture.store()
    private val controller = fixture.track(WireGuardController(fixture.context(), store, {}, { fixture.engine }))
    private val profiles = PreparedProfiles(store, controller)
    private val wireGuard = fixture.request()
    private val amnezia = wireGuard.copy(
        endpoint = "198.51.100.1:51821",
        amnezia = AmneziaParameters(Key.fromBytes(ByteArray(32) { (it + 1).toByte() }).toBase64()),
    )
    private val wg = SecureStorageKeyPolicy.preparedProfile(account, amnezia = false)
    private val awg = SecureStorageKeyPolicy.preparedProfile(account, amnezia = true)

    @After fun close() = fixture.close()

    private fun saveBoth() {
        profiles.save(wireGuard, controller.getOrCreatePublicKey(account))
        profiles.save(amnezia, controller.getOrCreatePublicKey(account, amnezia = true))
    }

    private fun cached(amnezia: Boolean) = profiles.get(account, wireGuard.deviceId, wireGuard.locationId, amnezia)

    @Test fun bothProfilesSurviveReopeningWithoutArmingTileOrResume() {
        val tile = SecureStorageKeyPolicy.quickTileProfile()
        val resume = SecureStorageKeyPolicy.systemVpnResume()
        store.write(tile.scope, tile.key, "previous-proof")
        saveBoth()
        val reopened = PreparedProfiles(store, controller)
        for (request in listOf(wireGuard, amnezia)) {
            assertEquals(request, reopened.get(account, request.deviceId, request.locationId, request.amnezia != null))
        }
        assertEquals("previous-proof", store.read(tile.scope, tile.key))
        assertNull(store.read(resume.scope, resume.key))
        assertEquals(0, fixture.engine.startCalls.get())
    }

    // The profile of a new place takes away, in one write, what it makes unusable: the tile's of the former place.
    @Test fun aProfileOfAnotherPlaceErasesTheTileOfTheFormerOne() {
        val tile = QuickTileProfileStore(store)
        fun of(request: WireGuardRequest) = QuickTileProfile(VpnProtocol.WIREGUARD, request.accountId, request.deviceId,
            request.locationId, request.locationName, wireGuardRequest = request)
        for (former in listOf(wireGuard, amnezia)) {
            tile.write(of(former))
            assertNull(tile.slotOfAnotherPlace(account, former.deviceId, former.locationId))
            assertNull(tile.slotOfAnotherPlace(account, "other-device", "another-node"))
            assertNull(tile.slotOfAnotherPlace("other-account", former.deviceId, "another-node"))
            val superseded = tile.slotOfAnotherPlace(account, former.deviceId, "another-node")
            assertEquals(SecureStorageKeyPolicy.quickTileProfile(), superseded)
            val moved = wireGuard.copy(locationId = "another-node", locationName = "Berlin")
            profiles.save(moved, controller.getOrCreatePublicKey(account), setOfNotNull(superseded))
            assertNull(tile.read())
            assertEquals(moved, profiles.get(account, moved.deviceId, moved.locationId, amnezia = false))
        }
        assertNull("no tile", tile.slotOfAnotherPlace(account, wireGuard.deviceId, "another-node"))
    }

    @Test fun missesForAnotherDeviceAccountOrNodeNeverRedirectOrDestroyTheSelectedProfiles() {
        saveBoth()
        for (protocol in listOf(false, true)) {
            assertNull(profiles.get("other-account", wireGuard.deviceId, wireGuard.locationId, protocol))
            assertNull(profiles.get(account, "other-device", wireGuard.locationId, protocol))
            assertNull(profiles.get(account, wireGuard.deviceId, "another-node", protocol))
        }
        assertEquals(wireGuard, cached(false))
        assertEquals(amnezia, cached(true))
    }

    @Test fun lateOrCrossProtocolResponsesCannotOverwriteTheEnrolledConfiguration() {
        saveBoth()
        val otherKey = controller.getOrCreatePublicKey(account, amnezia = true)
        val error = assertThrows(VpnNativeException::class.java) {
            profiles.save(wireGuard.copy(endpoint = "198.51.100.2:51820"), otherKey)
        }
        assertEquals("session_operation_cancelled", error.code)
        assertFalse(error.toString().contains(otherKey))
        assertEquals(wireGuard, cached(false))
        assertEquals(amnezia, cached(true))
    }

    @Test fun changedOrMissingKeyInvalidatesOnlyItsProfileAndIsNeverRegeneratedOnRead() {
        saveBoth()
        store.delete(wg.scope, "fuzevpn.wireguard.private")
        controller.getOrCreatePublicKey(account)
        assertNull(cached(false))
        assertNull(store.read(wg.scope, wg.key))
        assertEquals(amnezia, cached(true))
        val key = SecureStorageKeyPolicy.amneziaPrivateKey(account)
        store.delete(key.scope, key.key)
        assertNull(cached(true))
        assertNull(store.read(awg.scope, awg.key))
        assertNull(store.read(key.scope, key.key))
    }

    @Test fun clearingTheWireGuardIdentityAlsoRemovesItsProfileAndStealthEntriesButKeepsAmnezia() {
        saveBoth()
        val entries = SecureStorageKeyPolicy.stealthEntries(account)
        store.write(entries.scope, entries.key, "prepared-entries")
        val amneziaKey = controller.existingIdentityFingerprint(account, amnezia = true)
        controller.clearAccountIdentity(account)
        assertNull(store.read(wg.scope, "fuzevpn.wireguard.private"))
        assertNull(store.read(wg.scope, wg.key))
        assertNull(store.read(entries.scope, entries.key))
        assertEquals(amnezia, cached(true))
        assertEquals(amneziaKey, controller.existingIdentityFingerprint(account, amnezia = true))
    }

    @Test fun corruptedOrMislabeledProfilesCannotBeUsedAsAnotherProtocol() {
        saveBoth()
        val awgPayload = requireNotNull(store.read(awg.scope, awg.key))
        val wgPayload = requireNotNull(store.read(wg.scope, wg.key))
        val forged = JSONObject(awgPayload).put("identity_fingerprint", JSONObject(wgPayload).get("identity_fingerprint"))
        for (payload in listOf("corrupt", forged.toString(), JSONObject(wgPayload).put("version", 2).toString())) {
            store.write(wg.scope, wg.key, payload)
            assertNull(cached(false))
            assertNull(store.read(wg.scope, wg.key))
            assertEquals(amnezia, cached(true))
        }
    }

    @Test fun invalidPeerKeyAndTransportPreferencesCannotEnterTheCache() {
        val publicKey = controller.getOrCreatePublicKey(account)
        val zeroKey = Key.fromBytes(ByteArray(32)).toBase64()
        for (request in listOf(
            wireGuard.copy(serverPublicKey = "malformed"),
            wireGuard.copy(serverPublicKey = zeroKey),
            wireGuard.copy(transport = WireGuardTransport.STEALTH),
            wireGuard.copy(transport = WireGuardTransport.AUTO),
        )) {
            assertThrows(IllegalArgumentException::class.java) { profiles.save(request, publicKey) }
        }
        assertNull(cached(false))
    }

    @Test fun revocationCanClearJustOneProfileOrBothWithoutGeneratingNewKeys() {
        val lifecycle = SessionLifecycle()
        val device = DeviceProfiles(store, controller, QuickTileProfileStore(store),
            SessionStorage(store, lifecycle, ResumeDisplay {}), lifecycle) {}
        val place = ProfileLocation(mapOf("account_id" to account, "device_id" to wireGuard.deviceId,
            "location_id" to wireGuard.locationId))
        store.writeSlot(SecureStorageKeyPolicy.currentDevice(account), wireGuard.deviceId)
        saveBoth()
        val key = controller.existingIdentityFingerprint(account)
        val amneziaKey = controller.existingIdentityFingerprint(account, amnezia = true)
        device.discardPreparedProfile(place, amnezia = true, lifecycle.ticket())
        assertNull(cached(true))
        assertEquals(wireGuard, cached(false))
        saveBoth()
        device.discardPreparedProfile(place, amnezia = false, lifecycle.ticket())
        assertNull(cached(false))
        assertEquals(amnezia, cached(true))
        saveBoth()
        device.clearProfiles(account)
        assertNull(cached(false))
        assertNull(cached(true))
        assertEquals(key, controller.existingIdentityFingerprint(account))
        assertEquals(amneziaKey, controller.existingIdentityFingerprint(account, amnezia = true))
    }
}
