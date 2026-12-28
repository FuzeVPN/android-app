package com.fuzevpn.android

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/** The tile's slot in the real encrypted store: which OpenVPN identity its profile was proven with. */
class QuickTileProfileStoreTest {
    private val fixture = WireGuardWorkerFixture()
    private val store = fixture.store()
    private val slot = SecureStorageKeyPolicy.quickTileProfile()
    private var changes = 0
    private val tile = QuickTileProfileStore(store) { changes++ }
    private val network = network("10.9.0.2/32")
    private val paris = QuickTileProfile(VpnProtocol.OPENVPN, "account-1", "device-1", "paris", "Paris", openVpnNetwork = network)
    private val first = "a".repeat(64)
    private val second = "b".repeat(64)

    private fun network(address: String) =
        TunnelNetworkSpec.from(mapOf("address" to address, "allowed_ips" to listOf("0.0.0.0/0")))
    private fun refusal(identity: String, profile: QuickTileProfile = paris): String =
        assertThrows(VpnNativeException::class.java) { tile.requireOpenVpnIdentity(profile, identity) }.code
    private fun following(location: String, identity: String, spec: TunnelNetworkSpec = network, of: Int = 1) =
        tile.followingOpenVpnIdentity("account-$of", "device-$of", location, spec, identity)
    /** As the activation's own commit (OpenVpnController.persistActivation). */
    private fun activated(location: String, identity: String, spec: TunnelNetworkSpec = network, of: Int = 1) {
        val related = following(location, identity, spec, of)
        if (related.values.isNotEmpty() || related.deleted.isNotEmpty()) store.updateSlotsAtomically(related.values, related.deleted)
        related.stored()
    }

    @After fun close() = fixture.close()

    @Test fun aProfileOnlyStartsTheIdentityItWasProvenWith() {
        tile.write(paris, first)
        assertEquals(paris, tile.read())
        tile.requireOpenVpnIdentity(paris, first)
        assertEquals("system_vpn_resume_identity_changed", refusal(second))
        // Read before another proof replaced it.
        assertEquals("quick_tile_profile_unavailable", refusal(first, paris.copy(locationId = "lyon", locationName = "Lyon")))
    }

    @Test fun anActivationOfTheSamePlaceTakesTheTileAlongAndAnotherLeavesItRefused() {
        tile.write(paris, first)
        val renewed = network("10.9.0.7/32")
        activated("paris", second, renewed)
        assertEquals(paris.copy(openVpnNetwork = renewed), tile.read())
        tile.requireOpenVpnIdentity(tile.read()!!, second)
        val before = changes
        activated("paris", second, renewed)
        assertEquals("nothing to write again", before, changes)
        activated("lyon", first)
        assertEquals("Paris", tile.read()!!.locationName)
        assertEquals("system_vpn_resume_identity_changed", refusal(first, tile.read()!!))
    }

    // Asked before the storage accepts the activation: refused, nothing of the tile has changed.
    @Test fun anActivationThatIsNeverStoredLeavesTheTileAsItIs() {
        tile.write(paris, first)
        val before = changes
        following("paris", second, network("10.9.0.7/32"))
        assertEquals(paris, tile.read())
        tile.requireOpenVpnIdentity(paris, first)
        store.write(slot.scope, slot.key, paris.encode())
        following("lyon", second)
        assertEquals("kept until the other place is stored", paris, tile.read())
        assertEquals(before, changes)
    }

    @Test fun aTileOfAnotherDeviceOrAccountIsLeftAsItIs() {
        val other = paris.copy(deviceId = "device-2")
        tile.write(other)
        val before = changes
        activated("lyon", second)
        activated("lyon", second, of = 2)
        assertEquals(other, tile.read())
        assertEquals(before, changes)
    }

    // 1.4.0 and earlier stored no identity: good until another place's activation replaces the only profile.
    @Test fun aProfileOfAnEarlierVersionStaysUsableUntilAnotherPlaceIsActivated() {
        store.write(slot.scope, slot.key, paris.encode())
        tile.requireOpenVpnIdentity(paris, first)
        activated("lyon", second)
        assertNull(tile.read())
        assertEquals("quick_tile_profile_unavailable", refusal(second))
        store.write(slot.scope, slot.key, paris.encode())
        activated("paris", second)
        tile.requireOpenVpnIdentity(paris, second)
        assertEquals("system_vpn_resume_identity_changed", refusal(first))
    }

    /** The tile on a disk that can be full: a commit is refused then, and this process keeps what it changed. */
    private inner class OnDisk {
        private val disk = WireGuardWorkerFixture.Preferences()
        var now = 0L
        val tile = QuickTileProfileStore(on(disk), { now })
        /** As the next process reads it. */
        val stored: QuickTileProfile? get() = QuickTileProfileStore(on(disk.reopen())).read()
        private fun on(disk: WireGuardWorkerFixture.Preferences) =
            SecureKeystoreStore(disk, WireGuardWorkerFixture.Preferences(), fixture.keys::get)
        fun leave(location: String = "lyon") = tile.leavePlace("account-1", "device-1", location)
        fun keep() = tile.keepPlace("account-1", "device-1")
        fun refused(action: () -> Unit) {
            disk.full = true
            assertEquals("secure_storage_write_failed", assertThrows(SecureStorageException::class.java) { action() }.code)
            disk.full = false
        }
    }

    // The app asks again what the storage refused: it finds the place gone from this process already, or not yet back.
    @Test fun aPlaceAFullDiskRefusedToEraseThenToStoreComesBackOnceAskedAgain() = OnDisk().run {
        tile.write(paris, first)
        refused { leave() }
        assertNull("no longer offered here", tile.read())
        assertEquals("the disk refused", paris, stored)
        leave()
        assertNull(stored)
        refused { keep() }
        keep()
        assertEquals(paris, stored)
        tile.requireOpenVpnIdentity(paris, first)
    }

    // The app asks again after a second at most. Later, the first request has left and its answer was lost: this other one
    // is refused, but the device may have moved already.
    @Test fun aRefusedWithdrawalIsTheSameRequestForAMomentOnly() {
        for ((what, later, location, back) in listOf(
            listOf("asked again", 4_999L, "lyon", paris),
            listOf("another request", 5_000L, "lyon", null),
            listOf("another place", 1L, "oslo", null),
        )) OnDisk().run {
            tile.write(paris, first)
            now += 60_000L
            refused { leave() }
            now += later as Long
            leave(location as String)
            keep()
            assertEquals("$what", back, tile.read())
        }
    }

    // The identity stays beside the profile, which an earlier version still reads as its own.
    @Test fun theStoredValueIsTheProfileWithItsIdentity() {
        tile.write(paris, first)
        val stored = store.read(slot.scope, slot.key)!!
        assertEquals(paris, QuickTileProfile.decode(stored))
        assertEquals(first, JSONObject(stored).getString("identity_fingerprint"))
        assertFalse(paris.encode().contains("identity_fingerprint"))
        for (damaged in listOf<Any>("", "A".repeat(64), "a".repeat(63), 7)) {
            store.write(slot.scope, slot.key, JSONObject(paris.encode()).put("identity_fingerprint", damaged).toString())
            assertNull("$damaged", tile.read())
            assertNull("removed", store.read(slot.scope, slot.key))
        }
    }
}
