package com.fuzevpn.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import java.io.InputStream
import java.io.OutputStream
import java.lang.reflect.InvocationTargetException
import java.security.Key
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.ProviderException
import java.security.SecureRandom
import java.security.Security
import java.security.UnrecoverableKeyException
import java.security.cert.Certificate
import java.security.spec.AlgorithmParameterSpec
import java.time.Instant
import java.util.Collections
import java.util.Date
import java.util.Enumeration
import javax.crypto.KeyGenerator
import javax.crypto.KeyGeneratorSpi
import javax.crypto.SecretKey
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Real AES-GCM with a synthetic key provider; no device/user Keystore access. */
class SecureKeystoreStoreTest {
    private val account = "storage-fixture-account"
    private val scope = SecureKeystoreStore.accountScope(account)
    private val googleRecord = "v1:global:fuzevpn.google.pending_authentication"
    private val googlePending = """{"version":1,"request_id":"request-fixture","purpose":"claim","stage":"continuation",""" +
        """"ticket":"ticket-fixture","context":"context-fixture","expires_at":"2099-01-01T00:00:00Z","generation":1}"""

    @Test fun transientKeyReadFailurePreservesValidIdentityUntilProviderRecovers() {
        val fixture = Fixture()
        fixture.store.write(scope, "wireguard.private_key", "fixture-identity")
        val committed = fixture.encrypted.commits
        fixture.keys.unavailable = true
        assertCode("secure_storage_read_failed") { fixture.store.read(scope, "wireguard.private_key") }
        assertEquals(committed, fixture.encrypted.commits)
        fixture.keys.unavailable = false
        assertEquals("fixture-identity", fixture.store.read(scope, "wireguard.private_key"))
    }

    @Test fun decryptionRequestsExistingKeyAndDoesNotCreateOneWhenItIsMissing() {
        val fixture = Fixture()
        fixture.store.write(scope, "identity", "fixture-identity")
        fixture.keys.missing = true
        assertCode("secure_storage_read_failed") { fixture.store.read(scope, "identity") }
        assertEquals(false, fixture.keys.requests.last())
        assertEquals(0, fixture.keys.replacements)
        fixture.keys.missing = false
        assertEquals("fixture-identity", fixture.store.read(scope, "identity"))
    }

    @Test fun authenticatedCorruptionIsRemovedButStrictReaderPreservesItsMarker() {
        val fixture = Fixture()
        val other = SecureKeystoreStore.accountScope("second-fixture-account")
        fixture.store.write(scope, "identity", "first")
        fixture.store.write(other, "identity", "second")
        fixture.encrypted.putRaw("v1:$other:identity", fixture.encrypted.getString("v1:$scope:identity", null)!!)
        assertCode("secure_storage_corrupt") { fixture.store.read(other, "identity", removeCorrupt = false) }
        assertTrue(fixture.encrypted.contains("v1:$other:identity"))
        assertCode("secure_storage_corrupt") { fixture.store.read(other, "identity") }
        assertFalse(fixture.encrypted.contains("v1:$other:identity"))
        assertEquals("first", fixture.store.read(scope, "identity"))
    }

    @Test fun malformedCiphertextIsClassifiedAsCorruptAndCleanupIsDurable() {
        val fixture = Fixture()
        for (raw in listOf("not base64!", "AA==", "DBERERERERERERERERERERERERER")) {
            fixture.encrypted.putRaw("v1:$scope:identity", raw)
            assertCode("secure_storage_corrupt") { fixture.store.read(scope, "identity") }
            assertFalse(fixture.encrypted.reopen().contains("v1:$scope:identity"))
        }
    }

    @Test fun amneziaKeyIsEncryptedAndCannotReplaceWireGuardOrAnotherAccount() {
        val fixture = Fixture()
        val slot = SecureStorageKeyPolicy.amneziaPrivateKey(account)
        val other = SecureStorageKeyPolicy.amneziaPrivateKey("other-account")
        val wg = SecureStorageSlot(scope, "fuzevpn.wireguard.private")
        val identity = java.util.Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })
        fixture.store.write(slot.scope, slot.key, identity)
        val ciphertext = fixture.encrypted.getString("v1:$scope:${slot.key}", null)!!
        assertFalse(ciphertext.contains(identity))
        for (target in listOf(other, wg)) {
            fixture.encrypted.putRaw("v1:${target.scope}:${target.key}", ciphertext)
            assertCode("secure_storage_corrupt") { fixture.store.read(target.scope, target.key) }
        }
        assertCode("secure_storage_write_failed") { fixture.store.write(scope, slot.key, "other-creator") }
        assertEquals(identity, fixture.reopen().read(scope, slot.key))
    }

    @Test fun amneziaRemovalOnlyClearsItsOwnKeyAndCacheWithoutRequiringADeviceOrKeystore() {
        val fixture = Fixture()
        val slot = SecureStorageKeyPolicy.amneziaPrivateKey(account)
        val profile = SecureStorageKeyPolicy.preparedProfile(account, amnezia = true)
        val kept = listOf(
            SecureStorageKeyPolicy.amneziaPrivateKey("other-account"),
            SecureStorageKeyPolicy.preparedProfile("other-account", amnezia = true),
            SecureStorageKeyPolicy.preparedProfile(account, amnezia = false),
            SecureStorageSlot(scope, "fuzevpn.wireguard.private"),
            SecureStorageSlot(scope, "fuzevpn.openvpn.device.profile"),
            SecureStorageKeyPolicy.accountSession(account),
            SecureStorageKeyPolicy.stealthEntries(account),
            SecureStorageKeyPolicy.preference(SecureAppPreference.VPN_DISCLOSURE_VERSION),
        )
        fixture.store.writeAutomaticDiagnosticsConsent(account)
        (kept + slot + profile).forEach { fixture.store.write(it.scope, it.key, "fixture") }
        fixture.keys.unavailable = true
        repeat(2) { fixture.store.clearAmneziaIdentity(account) }
        fixture.keys.unavailable = false
        val reopened = fixture.reopen()
        assertNull(reopened.read(scope, slot.key))
        assertNull(reopened.read(scope, profile.key))
        kept.forEach { assertEquals("fixture", reopened.read(it.scope, it.key)) }
        assertTrue(reopened.readAutomaticDiagnosticsConsent(account))
        reopened.write(scope, slot.key, "renewed")
        assertEquals("renewed", reopened.read(scope, slot.key))
    }

    @Test fun anUnreadableAmneziaIdentityCannotBeReplacedBeforeExplicitRemoval() {
        val fixture = Fixture()
        val slot = SecureStorageKeyPolicy.amneziaPrivateKey(account)
        fixture.encrypted.putRaw("v1:$scope:${slot.key}", "malformed")
        val original = fixture.encrypted.commits
        assertCode("secure_storage_corrupt") { fixture.store.read(scope, slot.key, removeCorrupt = false) }
        assertCode("secure_storage_write_failed") { fixture.store.write(scope, slot.key, "replacement") }
        assertEquals(original, fixture.encrypted.commits)
        fixture.store.clearAmneziaIdentity(account)
        assertNull(fixture.reopen().read(scope, slot.key))
    }

    @Test fun rejectedAmneziaCreationDoesNotBecomeAnIdentityAfterAnUnrelatedWrite() {
        val fixture = Fixture()
        val slot = SecureStorageKeyPolicy.amneziaPrivateKey(account)
        val second = SecureKeystoreStore(fixture.encrypted, fixture.privacy, fixture.keys::get)
        fixture.encrypted.failNextCommit = true
        fixture.encrypted.throwBeforeCommit = fixture.encrypted.commits + 2
        assertCode("secure_storage_write_failed") { fixture.store.write(scope, slot.key, "failed") }
        assertNull(second.read(scope, slot.key))
        second.write(scope, "fuzevpn.wireguard.private", "wireguard")
        assertNull(fixture.reopen().read(scope, slot.key))
        fixture.store.write(scope, slot.key, "new")
        assertEquals("new", fixture.reopen().read(scope, slot.key))
        assertEquals("wireguard", fixture.reopen().read(scope, "fuzevpn.wireguard.private"))
    }

    // What leaves this device is remembered by the server: a key, a request identifier or a credential the disk
    // refused would be sent by the next try, then lost with the process. Every write of the store is concerned.
    @Test fun aRecordToSendIsNeverTakenFromARefusedWrite() {
        val csr = SecureStorageSlot(scope, "fuzevpn.openvpn.${"a".repeat(40)}.csr")
        val records = listOf(
            SecureStorageKeyPolicy.wireGuardPrivateKey(account), SecureStorageKeyPolicy.amneziaPrivateKey(account),
            SecureStorageKeyPolicy.accountSessionRenewalPending(account), csr, csr.copy(key = csr.key.replace(".csr", ".b.csr")),
            SecureStorageKeyPolicy.guestCredential(), SecureStorageKeyPolicy.pendingGuestCredential(),
        )
        val beside = "fuzevpn.openvpn.beside.renewal_pending"
        val writes = mapOf<String, SecureKeystoreStore.(SecureStorageSlot, String) -> Unit>(
            "write" to { slot, value -> write(slot.scope, slot.key, value) },
            "writeAtomically" to { slot, value -> writeAtomically(slot.scope, mapOf(slot.key to value, beside to "b")) },
            "updateAtomically" to { slot, value ->
                updateAtomically(slot.scope, mapOf(slot.key to value, beside to "b"), setOf("former")) },
            "updateSlotsAtomically" to { slot, value ->
                updateSlotsAtomically(mapOf(slot to value, SecureStorageSlot(slot.scope, beside) to "b"),
                    setOf(SecureStorageSlot(slot.scope, "former"))) },
        )
        for (slot in records) for ((name, write) in writes) for (rollbackThrows in listOf(false, true)) {
            val case = "${slot.key} by $name, rollback ${if (rollbackThrows) "impossible" else "in memory"}"
            val fixture = Fixture()
            val other = SecureKeystoreStore(fixture.encrypted, fixture.privacy, fixture.keys::get)
            fixture.store.write(slot.scope, "former", "kept")
            fixture.encrypted.full = true
            if (rollbackThrows) fixture.encrypted.throwBeforeCommit = fixture.encrypted.commits + 2
            assertCode("secure_storage_write_failed") { fixture.store.write(slot, "never-on-disk") }
            assertNull(case, fixture.store.read(slot.scope, slot.key))
            assertNull(case, other.read(slot.scope, slot.key))
            // One change as a whole: what was to come and go with it stays as it was.
            assertNull(case, fixture.store.read(slot.scope, beside))
            assertEquals(case, "kept", fixture.store.read(slot.scope, "former"))
            fixture.encrypted.full = false
            other.write(scope, "another.preference", "saved")
            assertNull(case, fixture.reopen().read(slot.scope, slot.key))
            assertEquals(case, "kept", fixture.reopen().read(slot.scope, "former"))
            fixture.store.write(slot, "on-disk")
            assertEquals(case, "on-disk", fixture.reopen().read(slot.scope, slot.key))
        }
    }

    // The other way round, an answer already received replaces what the disk still holds: the former value is dead
    // on the server. This process goes on with it, and its next write saves it.
    @Test fun anAnswerOfTheServerOutlivesItsRefusedWrite() {
        val answers = listOf(
            SecureStorageKeyPolicy.accountSession(account), SecureStorageKeyPolicy.accountSessionRefresh(account),
            SecureStorageKeyPolicy.pendingSession(), SecureStorageKeyPolicy.currentDevice(account),
            SecureStorageKeyPolicy.locationMigration(account, "device"), SecureStorageKeyPolicy.stealthEntries(account),
            SecureStorageKeyPolicy.sessionLogoutPending(),
            SecureStorageSlot(SecureKeystoreStore.GLOBAL_SCOPE, "fuzevpn.google.pending_authentication"),
            SecureStorageSlot(scope, "fuzevpn.openvpn.device.certificate"),
            SecureStorageSlot(scope, "fuzevpn.openvpn.device.revocation_pending"),
        )
        val pending = SecureStorageKeyPolicy.accountSessionRenewalPending(account)
        for (slot in answers) {
            val fixture = Fixture()
            fixture.store.updateSlotsAtomically(mapOf(slot to "former", pending to "request"))
            fixture.encrypted.full = true
            assertCode("secure_storage_write_failed") { fixture.store.updateSlotsAtomically(mapOf(slot to "answer"), setOf(pending)) }
            assertEquals(slot.key, "answer", fixture.store.read(slot.scope, slot.key))
            assertNull(slot.key, fixture.store.read(pending.scope, pending.key))
            assertEquals(slot.key, "former", fixture.reopen().read(slot.scope, slot.key))
            assertEquals(slot.key, "request", fixture.reopen().read(pending.scope, pending.key))
            fixture.encrypted.full = false
            fixture.store.write(scope, "another.preference", "saved")
            assertEquals(slot.key, "answer", fixture.reopen().read(slot.scope, slot.key))
            assertNull(slot.key, fixture.reopen().read(pending.scope, pending.key))
        }
    }

    // The rollback of a refused write never comes back over what was asked since.
    @Test fun aLaterChangeWinsOverARollbackStillOwed() {
        val slot = SecureStorageKeyPolicy.preference(SecureAppPreference.EXCLUDED_APPS)
        fun owed() = Fixture().apply {
            store.write(slot.scope, slot.key, "original")
            encrypted.full = true
            encrypted.throwBeforeCommit = encrypted.commits + 2
            assertCode("secure_storage_write_failed") { store.write(slot.scope, slot.key, "refused") }
            assertEquals("original", store.read(slot.scope, slot.key))
        }
        val removed = owed()
        assertCode("secure_storage_write_failed") { removed.store.delete(slot.scope, slot.key) }
        assertNull(removed.store.read(slot.scope, slot.key))
        removed.encrypted.full = false
        removed.store.write(scope, "another.preference", "saved")
        assertNull(removed.reopen().read(slot.scope, slot.key))

        // Removed with the refused change and owed again, a record still leaves with the family it belongs to.
        val families = mapOf<String, SecureKeystoreStore.() -> Unit>(
            "clearSessionMaterial" to { clearSessionMaterial() },
            "deleteScope" to { deleteScope(scope) },
            "deleteByKeyPrefix" to { deleteByKeyPrefix(scope, "fuzevpn.session.") },
        )
        val session = SecureStorageKeyPolicy.accountSession(account)
        val request = SecureStorageKeyPolicy.accountSessionRenewalPending(account)
        for ((name, purge) in families) {
            val purged = Fixture()
            purged.store.write(session.scope, session.key, "session")
            purged.encrypted.full = true
            purged.encrypted.throwBeforeCommit = purged.encrypted.commits + 2
            assertCode("secure_storage_write_failed") { purged.store.updateSlotsAtomically(mapOf(request to "r"), setOf(session)) }
            assertEquals(name, "session", purged.store.read(session.scope, session.key))
            purged.encrypted.full = false
            purged.store.purge()
            purged.store.write(scope, "another.preference", "saved")
            for (slot in listOf(session, request)) {
                assertNull(name, purged.store.read(slot.scope, slot.key))
                assertNull(name, purged.reopen().read(slot.scope, slot.key))
            }
        }

        val replaced = owed()
        replaced.encrypted.full = false
        replaced.store.updateSlotsAtomically(mapOf(slot to "replacement"))
        assertEquals("replacement", replaced.store.read(slot.scope, slot.key))
        assertEquals("replacement", replaced.reopen().read(slot.scope, slot.key))
    }

    // A second request for one renewal grant ends the session on the server: the request is on the disk before it
    // leaves, also when the first try could not write it.
    @Test fun aRenewalRequestLeavesOnlyOnceItIsOnTheDisk() {
        val server = RenewalServer()
        val fixture = renewableSession()
        val process = SessionProcess(fixture.store, server)
        fixture.encrypted.full = true
        repeat(3) { assertCode("secure_storage_write_failed") { process.ensureFresh() } }
        assertEquals("requests that are not on the disk", 0, server.requests)

        // Killed there, then opened again with room on the disk.
        val restarted = SessionProcess(fixture.reopen(), server)
        assertTrue(restarted.ensureFresh().contains("access-2"))
        assertFalse("the server ended the session", server.ended)
        assertEquals(1, server.requests)
    }

    // The pair the disk refused is the only one the server still knows: the process goes on with it, and its written
    // request gives it back to the next one.
    @Test fun aRenewedSessionTheDiskRefusedIsKeptAndFoundAgain() {
        val server = RenewalServer()
        val fixture = renewableSession()
        val process = SessionProcess(fixture.store, server)
        fixture.encrypted.failOnCommit = fixture.encrypted.commits + 2
        assertCode("secure_storage_write_failed") { process.ensureFresh() }
        assertEquals(1, server.requests)
        val access = SecureStorageKeyPolicy.accountSession(account)
        assertTrue(fixture.store.read(access.scope, access.key)!!.contains("access-2"))
        assertTrue(process.ensureFresh().contains("access-2"))

        assertTrue(fixture.reopen().read(access.scope, access.key)!!.contains("access-1"))
        assertTrue(SessionProcess(fixture.reopen(), server).ensureFresh().contains("access-2"))
        assertFalse("the server ended the session", server.ended)
    }

    @Test fun expiryAndLogoutRemoveAmneziaParametersButPreserveTheRegisteredIdentity() {
        val slot = SecureStorageKeyPolicy.amneziaPrivateKey(account)
        val profiles = listOf(
            SecureStorageKeyPolicy.quickTileProfile(), SecureStorageKeyPolicy.systemVpnResume(),
            SecureStorageKeyPolicy.preparedProfile(account, amnezia = true),
            SecureStorageKeyPolicy.preparedProfile(account, amnezia = false),
        )
        for (voluntary in listOf(false, true)) {
            val fixture = Fixture()
            fixture.store.write(slot.scope, slot.key, "registered-key")
            fixture.store.updateSlotsAtomically(profiles.associateWith { "profile-with-secret-parameters" })
            fixture.keys.unavailable = true
            fixture.store.clearSessionMaterial(disableGuestAutoResume = voluntary)
            fixture.keys.unavailable = false
            val reopened = fixture.reopen()
            assertEquals("registered-key", reopened.read(slot.scope, slot.key))
            profiles.forEach { assertNull(reopened.read(it.scope, it.key)) }
            reopened.clearAmneziaIdentity(account)
            assertNull(fixture.reopen().read(slot.scope, slot.key))
        }
    }

    @Test fun sessionPurgeDisablesGuestResumeInOneCommitWithoutUsingAnyKey() {
        val fixture = Fixture()
        val tokens = listOf(SecureStorageKeyPolicy.pendingSession(), SecureStorageKeyPolicy.activeUser(),
            SecureStorageKeyPolicy.accountSession(account), SecureStorageKeyPolicy.quickTileProfile(),
            SecureStorageKeyPolicy.systemVpnResume())
        val autoResume = SecureStorageKeyPolicy.guestAutoResume()
        val credential = SecureStorageKeyPolicy.guestCredential()
        fixture.store.updateSlotsAtomically((tokens + autoResume + credential).associateWith { "fixture" })
        fixture.store.write(scope, "wireguard.private_key", "fixture-identity")
        val committed = fixture.encrypted.commits
        val keyRequests = fixture.keys.requests.size
        fixture.keys.unavailable = true

        fixture.store.clearSessionMaterial(disableGuestAutoResume = true)

        assertEquals(committed + 1, fixture.encrypted.commits)
        assertEquals(keyRequests, fixture.keys.requests.size)
        val reopened = fixture.reopen()
        (tokens + autoResume).forEach { assertNull(reopened.read(it.scope, it.key)) }
        fixture.keys.unavailable = false
        assertEquals("fixture", reopened.read(credential.scope, credential.key))
        assertEquals("fixture-identity", reopened.read(scope, "wireguard.private_key"))
    }

    @Test fun expiryPurgeRetainsGuestResumeAndRecovery() {
        val fixture = Fixture()
        val autoResume = SecureStorageKeyPolicy.guestAutoResume()
        fixture.store.updateSlotsAtomically(mapOf(autoResume to "true",
            SecureStorageKeyPolicy.accountSession(account) to "fixture-session"))
        fixture.keys.unavailable = true
        fixture.store.clearSessionMaterial(disableGuestAutoResume = false)
        fixture.keys.unavailable = false
        assertEquals("true", fixture.store.read(autoResume.scope, autoResume.key))
    }

    @Test fun explicitGuestResumeRefusalUsesDeletionEvenWhenKeystoreIsUnavailable() {
        val fixture = Fixture()
        val guests = GuestCredentialStorage(
            read = { fixture.store.read(it.scope, it.key, removeCorrupt = false) },
            update = fixture.store::updateSlotsAtomically,
        )
        guests.writeAutoResume(true)
        val requests = fixture.keys.requests.size
        fixture.keys.unavailable = true
        guests.writeAutoResume(false)
        assertEquals(requests, fixture.keys.requests.size)
        assertFalse(guests.readAutoResume())
    }

    @Test fun allSupportedMigrationIdentifiersKeepTheirExistingSlotNamesAndRoundTrip() {
        val fixture = Fixture()
        for (length in listOf(1, 158, 159, 160)) {
            val deviceId = "d".repeat(length)
            val slot = SecureStorageKeyPolicy.locationMigration(account, deviceId)
            assertEquals("fuzevpn.device.location_migration.$deviceId", slot.key)
            fixture.store.write(slot.scope, slot.key, "fixture-migration")
            assertEquals("fixture-migration", fixture.store.read(slot.scope, slot.key))
        }
        assertThrows(VpnNativeException::class.java) {
            SecureStorageKeyPolicy.locationMigration(account, "d".repeat(161))
        }
    }

    @Test fun failedFirstExclusionCannotAffectTheNextTunnelOrAnUnrelatedWrite() {
        val fixture = Fixture()
        val slot = SecureStorageKeyPolicy.preference(SecureAppPreference.EXCLUDED_APPS)
        val own = "com.fuzevpn"
        val payload = SplitTunnelPolicy.encode(listOf("org.example.bank"), own)
        fun exclusions(store: SecureKeystoreStore) = SplitTunnelPolicy.forTunnel(
            SplitTunnelPolicy.decode(store.read(slot.scope, slot.key), own), own,
        ) { true }

        fixture.encrypted.failNextCommit = true
        assertCode("secure_storage_write_failed") { fixture.store.write(slot.scope, slot.key, payload) }
        assertTrue(exclusions(fixture.store).isEmpty())
        assertTrue(exclusions(fixture.reopen()).isEmpty())
        fixture.store.write(scope, "another.preference", "saved")
        val reopened = fixture.reopen()
        assertTrue(exclusions(reopened).isEmpty())
        assertEquals("saved", reopened.read(scope, "another.preference"))
    }

    @Test fun failedExclusionReplacementAndFailedRollbackKeepTheLastConfirmedListUntilSuccessfulRetry() {
        val fixture = Fixture()
        val slot = SecureStorageKeyPolicy.preference(SecureAppPreference.EXCLUDED_APPS)
        val original = """["org.example.one"]"""
        val replacement = """["org.example.two"]"""
        fixture.store.write(slot.scope, slot.key, original)
        fixture.encrypted.failNextCommit = true
        fixture.encrypted.failOnCommit = fixture.encrypted.commits + 2
        assertCode("secure_storage_write_failed") { fixture.store.write(slot.scope, slot.key, replacement) }
        assertEquals(original, fixture.store.read(slot.scope, slot.key))
        assertEquals(original, fixture.reopen().read(slot.scope, slot.key))

        fixture.store.write(slot.scope, slot.key, replacement)
        fixture.store.write(scope, "another.preference", "saved")
        assertEquals(replacement, fixture.store.read(slot.scope, slot.key))
        assertEquals(replacement, fixture.reopen().read(slot.scope, slot.key))
    }

    @Test fun anotherStoreCannotRepublishRejectedExclusionsEvenIfRollbackCouldNotTouchMemory() {
        val fixture = Fixture()
        val other = SecureKeystoreStore(fixture.encrypted, fixture.privacy, fixture.keys::get)
        val slot = SecureStorageKeyPolicy.preference(SecureAppPreference.EXCLUDED_APPS)
        val original = """["org.example.one"]"""
        fixture.store.write(slot.scope, slot.key, original)
        fixture.encrypted.failNextCommit = true
        fixture.encrypted.throwBeforeCommit = fixture.encrypted.commits + 2
        assertCode("secure_storage_write_failed") {
            fixture.store.write(slot.scope, slot.key, """["org.example.two"]""")
        }
        assertEquals(original, other.read(slot.scope, slot.key))
        other.writeAtomically(scope, mapOf("profile" to "saved"))
        val reopened = fixture.reopen()
        assertEquals(original, reopened.read(slot.scope, slot.key))
        assertEquals("saved", reopened.read(scope, "profile"))
    }

    @Test fun aRefusedFavoriteChangeCannotReturnWithAnUnrelatedWrite() {
        val fixture = Fixture()
        val other = SecureKeystoreStore(fixture.encrypted, fixture.privacy, fixture.keys::get)
        val slot = SecureStorageKeyPolicy.preference(SecureAppPreference.FAVORITE_LOCATIONS)
        val theme = SecureStorageKeyPolicy.preference(SecureAppPreference.THEME_MODE)
        val original = FavoriteLocations.encode(listOf("fr-01"))
        val changed = FavoriteLocations.encode(listOf("fr-01", "us-02"))
        fixture.store.write(slot.scope, slot.key, original)
        fixture.encrypted.failNextCommit = true
        assertCode("secure_storage_write_failed") { fixture.store.write(slot.scope, slot.key, changed) }
        assertEquals(original, fixture.store.read(slot.scope, slot.key))
        assertEquals(original, other.read(slot.scope, slot.key))

        fixture.store.write(theme.scope, theme.key, "dark")
        val reopened = fixture.reopen()
        assertEquals("dark", reopened.read(theme.scope, theme.key))
        assertEquals(original, reopened.read(slot.scope, slot.key))

        fixture.store.write(slot.scope, slot.key, changed)
        assertEquals(changed, fixture.reopen().read(slot.scope, slot.key))
    }

    @Test fun aRefusedFirstFavoriteLeavesNoneEvenIfItsRollbackFailedToo() {
        val fixture = Fixture()
        val slot = SecureStorageKeyPolicy.preference(SecureAppPreference.FAVORITE_LOCATIONS)
        fixture.encrypted.failNextCommit = true
        fixture.encrypted.failOnCommit = fixture.encrypted.commits + 2
        assertCode("secure_storage_write_failed") {
            fixture.store.write(slot.scope, slot.key, FavoriteLocations.encode(listOf("fr-01")))
        }
        assertEquals(null, fixture.store.read(slot.scope, slot.key))
        fixture.store.write(scope, "another.preference", "saved")
        val reopened = fixture.reopen()
        assertEquals(null, reopened.read(slot.scope, slot.key))
        assertEquals("saved", reopened.read(scope, "another.preference"))
    }

    @Test fun anUncommittedReviewReservationCannotBeSavedByAnUnrelatedWrite() {
        val fixture = Fixture()
        val slot = SecureStorageKeyPolicy.preference(SecureAppPreference.REVIEW_PROMPT)
        val other = SecureKeystoreStore(fixture.encrypted, fixture.privacy, fixture.keys::get)
        fixture.store.write(slot.scope, slot.key, "before")
        fixture.encrypted.full = true
        // Even the rollback fails before it can restore SharedPreferences memory.
        fixture.encrypted.throwBeforeCommit = fixture.encrypted.commits + 2
        assertCode("secure_storage_write_failed") { fixture.store.write(slot.scope, slot.key, "reserved") }
        assertEquals("before", other.read(slot.scope, slot.key))
        fixture.encrypted.full = false
        other.write(scope, "another.preference", "saved")
        assertEquals("before", fixture.reopen().read(slot.scope, slot.key))
        fixture.store.write(slot.scope, slot.key, "reserved")
        assertEquals("reserved", fixture.reopen().read(slot.scope, slot.key))
    }

    @Test fun anAbandonedReviewSurvivesFailedRollbackAndRecreationWithoutCancellingAnotherAttempt() = runBlocking {
        val fixture = Fixture()
        val reviews = ReviewPromptStorage(fixture.store)
        val slot = SecureStorageKeyPolicy.preference(SecureAppPreference.REVIEW_PROMPT)
        reviews.write("previous schedule")
        val launched = reviews.launch("reserved schedule", { true }) {
            // The token was ready but the activity left during the commit.
            fixture.encrypted.full = true
            null
        }
        assertFalse(launched)
        val reopened = fixture.reopen()
        assertEquals("reserved schedule", reopened.read(slot.scope, slot.key))
        val marker = requireNotNull(reopened.abandonedReviewId())
        assertEquals(marker, java.util.UUID.fromString(marker).toString())
        assertFalse(fixture.privacy.reopen().getAll().toString().contains("schedule"))
        val recovered = ReviewPromptStorage(reopened)
        assertEquals("previous schedule", recovered.read())

        // Even a new reservation with identical bytes gets its own ID.
        assertTrue(recovered.launch("reserved schedule", { true }) { kotlinx.coroutines.CompletableDeferred(Unit) })
        assertEquals("reserved schedule", ReviewPromptStorage(fixture.reopen()).read())
        recovered.write("next count")
        assertEquals("next count", ReviewPromptStorage(fixture.reopen()).read())
        assertNull(fixture.reopen().abandonedReviewId())
        val undo = SecureStorageKeyPolicy.preference(SecureAppPreference.REVIEW_PREVIOUS)
        assertNull(fixture.reopen().read(undo.scope, undo.key))
    }

    // The app keeps such a choice applied and says it is not saved yet, unlike the favorites and exclusions
    // it takes back: a later write may then save it.
    @Test fun aRefusedChoiceTheAppKeepsApplyingIsSavedByTheNextWrite() {
        val fixture = Fixture()
        val theme = SecureStorageKeyPolicy.preference(SecureAppPreference.THEME_MODE)
        fixture.store.write(theme.scope, theme.key, "light")
        fixture.encrypted.failNextCommit = true
        assertCode("secure_storage_write_failed") { fixture.store.write(theme.scope, theme.key, "dark") }
        assertEquals("light", fixture.reopen().read(theme.scope, theme.key))
        fixture.store.write(scope, "another.preference", "saved")
        assertEquals("dark", fixture.reopen().read(theme.scope, theme.key))
    }

    @Test fun emptyOrConflictingBatchesFailBeforeEncryption() {
        val fixture = Fixture()
        val slot = SecureStorageKeyPolicy.accountSession(account)
        fun rejected(code: String, action: () -> Unit) {
            assertEquals(code, assertThrows(IllegalArgumentException::class.java, action).message)
        }
        with(fixture.store) {
            rejected("storage_values_empty") { writeAtomically(scope, emptyMap()) }
            rejected("storage_update_empty") { updateAtomically(scope, emptyMap(), emptySet()) }
            rejected("storage_update_empty") { updateSlotsAtomically(emptyMap()) }
            rejected("storage_update_conflict") { updateAtomically(scope, mapOf(slot.key to "new"), setOf(slot.key)) }
            rejected("storage_update_conflict") { updateSlotsAtomically(mapOf(slot to "new"), setOf(slot)) }
        }
        assertTrue(fixture.keys.requests.isEmpty())
        assertEquals(0, fixture.encrypted.commits)
    }

    @Test fun updatesOfTheSameKeyInDifferentScopesCommitTogetherOrNotAtAll() {
        val fixture = Fixture()
        val former = SecureStorageKeyPolicy.accountSession(account)
        val current = SecureStorageKeyPolicy.accountSession("other-account")
        fixture.store.write(former.scope, former.key, "old")
        val invalid = assertThrows(IllegalArgumentException::class.java) {
            fixture.store.updateSlotsAtomically(mapOf(current to "new"), setOf(former, former.copy(key = ":")))
        }
        assertEquals("invalid_storage_key", invalid.message)
        assertEquals(1, fixture.encrypted.commits)
        assertEquals("old", fixture.store.read(former.scope, former.key))
        assertNull(fixture.store.read(current.scope, current.key))

        fixture.store.updateSlotsAtomically(mapOf(current to "new"), setOf(former))
        assertEquals(2, fixture.encrypted.commits)
        val reopened = fixture.reopen()
        assertNull(reopened.read(former.scope, former.key))
        assertEquals("new", reopened.read(current.scope, current.key))
    }

    @Test fun failedEncryptionNeverPartiallyPublishesAnAtomicReplacement() {
        val fixture = Fixture()
        fixture.store.writeAtomically(scope, mapOf("profile" to "old-profile", "certificate" to "old-cert"))
        fixture.keys.failOnRequest = fixture.keys.requests.size + 2
        assertCode("secure_storage_write_failed") {
            fixture.store.writeAtomically(scope, mapOf("profile" to "new-profile", "certificate" to "new-cert"))
        }
        fixture.keys.failOnRequest = -1
        assertEquals("old-profile", fixture.store.read(scope, "profile"))
        assertEquals("old-cert", fixture.store.read(scope, "certificate"))
    }

    @Test fun diagnosticsRefusalSurvivesProviderFailureCleanupFailureAndRecreation() {
        val fixture = Fixture()
        fixture.store.writeAutomaticDiagnosticsConsent(account)
        assertTrue(fixture.store.readAutomaticDiagnosticsConsent(account))
        fixture.keys.unavailable = true
        fixture.encrypted.failNextCommit = true
        fixture.store.writeAutomaticDiagnosticsConsent(null)
        assertFalse(fixture.reopen().readAutomaticDiagnosticsConsent(account))
        fixture.keys.unavailable = false
        assertFalse(fixture.reopen().readAutomaticDiagnosticsConsent(account))
        val consent = SecureStorageKeyPolicy.preference(SecureAppPreference.DIAGNOSTICS_AUTOMATIC_OPT_IN)
        assertEquals(scope, fixture.reopen().read(consent.scope, consent.key))
    }

    @Test fun anUnboundConsentNeedsANewExplicitOptIn() {
        val fixture = Fixture()
        val slot = SecureStorageKeyPolicy.preference(SecureAppPreference.DIAGNOSTICS_AUTOMATIC_OPT_IN)
        fixture.store.write(slot.scope, slot.key, "true")
        assertFalse(fixture.reopen().readAutomaticDiagnosticsConsent(account))
        fixture.store.writeAutomaticDiagnosticsConsent(account)
        assertTrue(fixture.reopen().readAutomaticDiagnosticsConsent(account))
        assertFalse(fixture.reopen().readAutomaticDiagnosticsConsent("other"))
        fixture.store.writeAutomaticDiagnosticsConsent(null)
        assertFalse(fixture.reopen().readAutomaticDiagnosticsConsent(account))
    }

    @Test fun failedOptInCannotRemoveDurableRefusalButExplicitSuccessfulOptInCan() {
        val fixture = Fixture()
        fixture.store.writeAutomaticDiagnosticsConsent(null)
        fixture.keys.unavailable = true
        assertCode("secure_storage_write_failed") { fixture.store.writeAutomaticDiagnosticsConsent(account) }
        assertFalse(fixture.reopen().readAutomaticDiagnosticsConsent(account))
        fixture.keys.unavailable = false
        fixture.store.writeAutomaticDiagnosticsConsent(account)
        assertTrue(fixture.reopen().readAutomaticDiagnosticsConsent(account))
    }

    @Test fun failedRefusalCommitReportsFailureAndStillDeniesCurrentProcess() {
        val fixture = Fixture()
        fixture.store.writeAutomaticDiagnosticsConsent(account)
        fixture.privacy.failNextCommit = true
        assertCode("secure_storage_write_failed") { fixture.store.writeAutomaticDiagnosticsConsent(null) }
        assertFalse(fixture.store.readAutomaticDiagnosticsConsent(account))
        // The second independent write still removed the encrypted owner.
        assertFalse(fixture.reopen().readAutomaticDiagnosticsConsent(account))
    }

    @Test fun failureOfBothRefusalWritesNeverConsentsForAnotherAccount() {
        val fixture = Fixture()
        fixture.store.writeAutomaticDiagnosticsConsent(account)
        fixture.privacy.failNextCommit = true
        fixture.encrypted.failNextCommit = true
        assertCode("secure_storage_write_failed") { fixture.store.writeAutomaticDiagnosticsConsent(null) }
        assertFalse(fixture.store.readAutomaticDiagnosticsConsent(account))
        // With both writes lost, the previous owner remains on disk.
        val reopened = fixture.reopen()
        assertTrue(reopened.readAutomaticDiagnosticsConsent(account))
        assertFalse(reopened.readAutomaticDiagnosticsConsent("other"))
        // Ending the session removes that consent with the session material.
        reopened.clearSessionMaterial()
        assertFalse(fixture.reopen().readAutomaticDiagnosticsConsent(account))
    }

    @Test fun failedOptInMarkerRemovalRestoresRefusalInMemoryAndOnDisk() {
        val fixture = Fixture()
        fixture.store.writeAutomaticDiagnosticsConsent(null)
        fixture.privacy.failOnCommit = fixture.privacy.commits + 2
        assertCode("secure_storage_write_failed") { fixture.store.writeAutomaticDiagnosticsConsent(account) }
        assertFalse(fixture.store.readAutomaticDiagnosticsConsent(account))
        assertFalse(fixture.reopen().readAutomaticDiagnosticsConsent(account))
        fixture.store.writeAutomaticDiagnosticsConsent(account)
        assertTrue(fixture.reopen().readAutomaticDiagnosticsConsent(account))
    }

    @Test fun failedFirstOptInEncryptedCommitCannotPublishConsentInMemoryOrAfterRecreation() {
        val fixture = Fixture()
        fixture.encrypted.failNextCommit = true
        assertCode("secure_storage_write_failed") { fixture.store.writeAutomaticDiagnosticsConsent(account) }
        assertFalse(fixture.store.readAutomaticDiagnosticsConsent(account))
        assertFalse(fixture.reopen().readAutomaticDiagnosticsConsent(account))
    }

    @Test fun malformedRefusalMarkerDeniesInsteadOfConsenting() {
        val fixture = Fixture()
        fixture.store.writeAutomaticDiagnosticsConsent(account)
        fixture.privacy.putRaw("automatic_diagnostics_denied", "wrong-type")
        assertFalse(fixture.store.readAutomaticDiagnosticsConsent(account))
    }

    // C5-03: the Google continuation, read as GoogleAuthBridge reads it, is
    // corrupt when it can never be decrypted again, so Dart may drop it; an
    // unavailable Keystore stays a recoverable failure.
    @Test fun undecryptableGoogleContinuationIsCorruptButAnUnavailableKeystoreIsNot() {
        val fixture = Fixture()
        val pending = googleContinuation(fixture.store)
        pending.write(googlePending)
        fixture.keys.unavailable = true
        assertGoogleCode("secure_storage_failed") { pending.read() }
        fixture.keys.unavailable = false
        assertEquals(googlePending, pending.read())
        fixture.store.write(scope, "identity", "fixture-identity")
        for (raw in listOf(fixture.encrypted.getString("v1:$scope:identity", null)!!, "not base64!", "AA==")) {
            fixture.encrypted.putRaw(googleRecord, raw)
            assertGoogleCode("secure_storage_corrupt") { pending.read() }
            assertEquals(raw, fixture.encrypted.getString(googleRecord, null))
        }
    }

    @Test fun googleContinuationWhoseKeystoreKeyIsGoneIsCorruptAndDroppedWithoutAKey() {
        val fixture = Fixture()
        googleContinuation(fixture.store).write(googlePending)
        val keyless = googleContinuation(SecureKeystoreStore(fixture.encrypted, fixture.privacy, ::keyFromEmptyAndroidKeyStore))
        assertGoogleCode("secure_storage_corrupt") { keyless.read() }
        assertTrue(fixture.encrypted.contains(googleRecord))
        keyless.clear()
        assertFalse(fixture.encrypted.contains(googleRecord))
    }

    // The store as the app builds it, down to Android's Keystore: the trial key, the word of Android on the failure,
    // the evidence between two processes and the new key are the real ones.
    @Test fun theStoreOfTheAppReplacesADamagedKeyAndNoOther() {
        val lost = { UnrecoverableKeyException().initCause(KeyPermanentlyInvalidatedException()) }
        val busy = { UnrecoverableKeyException() }
        val context = StoredContext()
        AndroidKeystore().use { keystore ->
            val app = SecureKeystoreStore(context, StoragePatience.none)
            app.write(scope, "identity", "first")
            val first = keystore.keys.getValue(STORAGE_KEY)
            fun assertPassing(case: String) {
                assertFalse(case, assertThrows(SecureStorageException::class.java) { app.read(scope, "identity") }.keyMissing)
                assertCode("secure_storage_write_failed") { app.write(scope, "other", "value") }
                assertSame(case, first, keystore.keys[STORAGE_KEY])
            }
            // The whole Keystore is down: no trial key either, whatever Android says of the key.
            keystore.refusal = lost
            keystore.down = true
            assertPassing("Keystore down")
            keystore.down = false
            keystore.refusal = busy
            assertPassing("nothing says that the key is lost")
            assertEquals("the trial key is erased", setOf(STORAGE_KEY), keystore.keys.keys)

            // An earlier process had found the same, with no success since.
            context.privacy.edit().putString("storage_key_unusable", "an earlier process").commit()
            assertTrue(assertThrows(SecureStorageException::class.java) { app.read(scope, "identity") }.keyMissing)
            keystore.refusal = null
            assertEquals("first", app.read(scope, "identity"))
            assertFalse(context.privacy.contains("storage_key_unusable"))

            keystore.refusal = lost
            assertTrue(assertThrows(SecureStorageException::class.java) { app.read(scope, "identity") }.keyMissing)
            assertSame("a read replaces nothing", first, keystore.keys[STORAGE_KEY])
            app.clearSessionMaterial()
            app.write(scope, "identity", "second")
            assertNotSame(first, keystore.keys[STORAGE_KEY])
            assertEquals("the trial key is erased", setOf(STORAGE_KEY), keystore.keys.keys)
            assertEquals("second", SecureKeystoreStore(context).read(scope, "identity"))
        }
    }

    // Built without a word about its patience, as everywhere in the app: a Keystore busy for a moment is asked again.
    @Test fun theStoreOfTheAppAsksAgainABusyKeystore() {
        AndroidKeystore().use { keystore ->
            val app = SecureKeystoreStore(StoredContext())
            app.write(scope, "identity", "first")
            fun busyOnce() { keystore.refusal = { keystore.refusal = null; UnrecoverableKeyException("busy") } }
            busyOnce()
            assertEquals("first", app.read(scope, "identity"))
            busyOnce()
            app.write(scope, "identity", "second")
            assertEquals("second", app.read(scope, "identity"))
            assertNull("no access was refused", keystore.refusal)
        }
    }

    private fun assertCode(code: String, block: () -> Unit) {
        assertEquals(code, assertThrows(SecureStorageException::class.java, block).code)
    }

    private fun assertGoogleCode(code: String, block: () -> Unit) {
        assertEquals(code, assertThrows(GoogleAuthException::class.java, block).code)
    }

    private fun googleContinuation(store: SecureKeystoreStore) = GooglePendingAuthStorage(
        read = { slot -> store.read(slot.scope, slot.key, removeCorrupt = false) },
        update = store::updateSlotsAtomically,
    )

    /** The production key lookup, against an AndroidKeyStore that no longer holds the key. */
    private fun keyFromEmptyAndroidKeyStore(createIfAbsent: Boolean): SecretKey {
        val provider = object : Provider("AndroidKeyStore", 1.0, "empty test keystore") {
            init {
                putService(object : Provider.Service(this, "KeyStore", "AndroidKeyStore", EmptyKeyStore::class.java.name, null, null) {
                    override fun newInstance(constructorParameter: Any?): Any = EmptyKeyStore()
                })
            }
        }
        Security.insertProviderAt(provider, 1)
        try {
            return SecureKeystoreStore.Companion::class.java.getDeclaredMethod("getKey", Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(SecureKeystoreStore.Companion, createIfAbsent) as SecretKey
        } catch (error: InvocationTargetException) {
            throw error.targetException
        } finally {
            Security.removeProvider("AndroidKeyStore")
        }
    }

    private class StoredContext : ContextWrapper(null) {
        private val files = mutableMapOf<String, MemoryPreferences>()
        val privacy get() = files.getValue("fuzevpn.privacy.v1")
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = files.getOrPut(name) { MemoryPreferences() }
    }

    /** AndroidKeyStore, whose key of the store can be refused ([refusal]), and that can stop making keys ([down]). */
    private class AndroidKeystore : EmptyKeyStore(), AutoCloseable {
        val keys = mutableMapOf<String, SecretKey>()
        var refusal: (() -> Throwable)? = null
        var down = false
        override fun engineGetKey(alias: String?, password: CharArray?): Key? {
            if (alias == STORAGE_KEY) refusal?.let { throw it() }
            return keys[alias]
        }
        override fun engineDeleteEntry(alias: String?) { keys.remove(alias) }

        private inner class Generator : KeyGeneratorSpi() {
            private lateinit var alias: String
            override fun engineInit(random: SecureRandom?) = Unit
            override fun engineInit(size: Int, random: SecureRandom?) = Unit
            override fun engineInit(params: AlgorithmParameterSpec?, random: SecureRandom?) {
                alias = (params as KeyGenParameterSpec).keystoreAlias
            }
            override fun engineGenerateKey(): SecretKey {
                if (down) throw ProviderException("down")
                if (alias == STORAGE_KEY) refusal = null
                return KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { keys[alias] = it }
            }
        }

        init {
            // Last: the other algorithms of the JVM stay those of its own providers.
            Security.addProvider(object : Provider("AndroidKeyStore", 1.0, "synthetic keystore") {
                init {
                    putService(object : Provider.Service(this, "KeyStore", "AndroidKeyStore", EmptyKeyStore::class.java.name, null, null) {
                        override fun newInstance(constructorParameter: Any?): Any = this@AndroidKeystore
                    })
                    putService(object : Provider.Service(this, "KeyGenerator", "AES", Generator::class.java.name, null, null) {
                        override fun newInstance(constructorParameter: Any?): Any = Generator()
                    })
                }
            })
        }

        override fun close() = Security.removeProvider("AndroidKeyStore")
    }

    private companion object {
        const val STORAGE_KEY = "fuzevpn.android.aesgcm.v1"
    }

    private open class EmptyKeyStore : KeyStoreSpi() {
        override fun engineGetKey(alias: String?, password: CharArray?): Key? = null
        override fun engineGetCertificateChain(alias: String?): Array<Certificate>? = null
        override fun engineGetCertificate(alias: String?): Certificate? = null
        override fun engineGetCreationDate(alias: String?): Date? = null
        override fun engineSetKeyEntry(alias: String?, key: Key?, password: CharArray?, chain: Array<out Certificate>?) = Unit
        override fun engineSetKeyEntry(alias: String?, key: ByteArray?, chain: Array<out Certificate>?) = Unit
        override fun engineSetCertificateEntry(alias: String?, cert: Certificate?) = Unit
        override fun engineDeleteEntry(alias: String?) = Unit
        override fun engineAliases(): Enumeration<String> = Collections.emptyEnumeration()
        override fun engineContainsAlias(alias: String?) = false
        override fun engineSize() = 0
        override fun engineIsKeyEntry(alias: String?) = false
        override fun engineIsCertificateEntry(alias: String?) = false
        override fun engineGetCertificateAlias(cert: Certificate?): String? = null
        override fun engineStore(stream: OutputStream?, password: CharArray?) = Unit
        override fun engineLoad(stream: InputStream?, password: CharArray?) = Unit
    }

    /** A converted session whose access has expired. */
    private fun renewableSession() = Fixture().apply {
        store.updateSlotsAtomically(mapOf(
            SecureStorageKeyPolicy.accountSession(account) to AccessGrant("access-1", Instant.parse("2020-01-01T00:00:00Z")).encode(),
            SecureStorageKeyPolicy.accountSessionRefresh(account) to
                RefreshGrant("refresh-1", Instant.parse("2099-01-01T00:00:00Z")).encode(),
        ))
    }

    /** One process of the app: the real renewal over [store]. */
    private inner class SessionProcess(private val store: SecureKeystoreStore, server: RenewalServer) {
        private val renewal = SessionRenewal(
            transport = server,
            baseUrl = "https://api.invalid/",
            slots = { SessionRenewalSlots(SecureStorageKeyPolicy.accountSession(it),
                SecureStorageKeyPolicy.accountSessionRefresh(it), SecureStorageKeyPolicy.accountSessionRenewalPending(it)) },
            read = { store.read(it.scope, it.key, removeCorrupt = false) },
            write = { slot, value -> store.write(slot.scope, slot.key, value) },
            delete = { store.delete(it.scope, it.key) },
            background = {},
            log = {},
            pause = {},
            monotonicNanos = System::nanoTime,
        )
        private val host = object : SessionRenewalHost {
            override suspend fun <T> locked(block: () -> T): T = block()
            override fun checkCurrent() = Unit
            override fun commit(rotation: SessionRotation) = store.updateSlotsAtomically(
                mapOf(rotation.slots.access to rotation.access, rotation.slots.refresh to checkNotNull(rotation.refresh)), setOf(rotation.slots.pending))
            override val physical = false
            override fun isCurrent() = true
        }
        fun ensureFresh(): String = runBlocking { renewal.ensureFresh(account, host) }.payload
    }

    /** One request per grant: the same one again gets the same pair, another one for that grant ends the session. */
    private class RenewalServer : SessionRenewalTransport {
        var requests = 0
        var ended = false
        private var grant = "refresh-1"
        private var answered: Triple<String, String, Pair<String, String>>? = null
        override suspend fun send(request: SessionRenewalContract.Request, physical: Boolean,
            isCurrent: () -> Boolean): SessionRenewalContract.Response {
            requests++
            val presented = request.headers.getValue("authorization").removePrefix("Bearer ")
            val id = JSONObject(String(request.body)).getString("request_id")
            val pair = answered?.takeIf { it.first == presented && it.second == id }?.third
                ?: if (presented == grant && !ended) ("access-${requests + 1}" to "refresh-${requests + 1}").also {
                    grant = it.second
                    answered = Triple(presented, id, it)
                } else null
            if (pair == null) {
                ended = true
                return SessionRenewalContract.Response(401, "no-store", null, """{"error":"unauthorized"}""".toByteArray())
            }
            return SessionRenewalContract.Response(200, "no-store", null, JSONObject(mapOf(
                "access_token" to pair.first, "expires_at" to "2098-01-01T00:00:00Z",
                "refresh_token" to pair.second, "refresh_expires_at" to "2099-01-01T00:00:00Z")).toString().toByteArray())
        }
    }

    private class Fixture {
        val encrypted = MemoryPreferences()
        val privacy = MemoryPreferences()
        val keys = SyntheticKeyProvider()
        val store = SecureKeystoreStore(encrypted, privacy, keys::get)
        fun reopen() = SecureKeystoreStore(encrypted.reopen(), privacy.reopen(), keys::get)
    }

    private class SyntheticKeyProvider {
        private val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        var unavailable = false
        var missing = false
        var replacements = 0
        var failOnRequest = -1
        val requests = mutableListOf<Boolean>()
        fun get(createIfAbsent: Boolean): SecretKey {
            requests += createIfAbsent
            if (unavailable || requests.size == failOnRequest || (missing && !createIfAbsent)) {
                throw UnrecoverableKeyException("synthetic-provider-unavailable")
            }
            if (missing) { replacements++; missing = false }
            return key
        }
    }

    /** Models Android's memory update before commit acknowledgement. */
    private class MemoryPreferences(private val disk: MutableMap<String, Any?> = mutableMapOf()) : SharedPreferences {
        private val memory = disk.toMutableMap()
        var commits = 0
        var failNextCommit = false
        var failOnCommit = -1
        var throwBeforeCommit = -1
        /** No room left on the disk: every commit is refused, what it changed in memory stays. */
        var full = false
        fun reopen() = MemoryPreferences(disk)
        fun putRaw(key: String, value: Any) { memory[key] = value; disk[key] = value }
        override fun getAll(): MutableMap<String, *> = memory.toMutableMap()
        override fun contains(key: String) = memory.containsKey(key)
        override fun getString(key: String, defValue: String?): String? = if (contains(key)) memory[key] as String? else defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
            if (contains(key)) (memory[key] as Set<String>?)?.toMutableSet() else defValues
        override fun getInt(key: String, defValue: Int) = if (contains(key)) memory[key] as Int else defValue
        override fun getLong(key: String, defValue: Long) = if (contains(key)) memory[key] as Long else defValue
        override fun getFloat(key: String, defValue: Float) = if (contains(key)) memory[key] as Float else defValue
        override fun getBoolean(key: String, defValue: Boolean) = if (contains(key)) memory[key] as Boolean else defValue
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val changes = mutableMapOf<String, Any?>()
            private var clear = false
            override fun putString(key: String, value: String?) = apply { changes[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?) = apply { changes[key] = values?.toSet() }
            override fun putInt(key: String, value: Int) = apply { changes[key] = value }
            override fun putLong(key: String, value: Long) = apply { changes[key] = value }
            override fun putFloat(key: String, value: Float) = apply { changes[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { changes[key] = value }
            override fun remove(key: String) = apply { changes[key] = null }
            override fun clear() = apply { clear = true }
            override fun apply() { commit() }
            override fun commit(): Boolean {
                commits++
                if (commits == throwBeforeCommit) throw IllegalStateException("synthetic commit unavailable")
                if (clear) memory.clear()
                changes.forEach { (key, value) -> if (value == null) memory.remove(key) else memory[key] = value }
                if (full || failNextCommit || commits == failOnCommit) { failNextCommit = false; return false }
                disk.clear(); disk.putAll(memory)
                return true
            }
        }
    }
}
