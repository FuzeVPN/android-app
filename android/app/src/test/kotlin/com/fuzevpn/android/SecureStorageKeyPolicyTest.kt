package com.fuzevpn.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SecureStorageKeyPolicyTest {
    @Test
    fun automaticDiagnosticsRequiresExplicitConsentInOwnEncryptedPreference() {
        val slot = SecureStorageKeyPolicy.preference(SecureAppPreference.DIAGNOSTICS_AUTOMATIC_OPT_IN)
        assertEquals(SecureStorageSlot(SecureKeystoreStore.GLOBAL_SCOPE,
            "fuzevpn.preference.diagnostics.automatic_opt_in"), slot)
        assertEquals(true, SecureStorageKeyPolicy.isSessionSlot(slot.scope, slot.key))
        val owner = SecureKeystoreStore.accountScope("user-a")
        assertEquals(true, SecureStorageKeyPolicy.automaticDiagnosticsEnabled(owner, "user-a"))
        for (value in listOf(null, "", "true", "false", "TRUE", "1", " true ", "corrupt", owner)) {
            assertEquals(false, SecureStorageKeyPolicy.automaticDiagnosticsEnabled(value, "user-b"))
        }
    }

    @Test
    fun resolvesAccountScopedSlotsWithoutAcceptingStorageKeys() {
        assertEquals(
            SecureStorageSlot(
                SecureKeystoreStore.accountScope("user-a"),
                "fuzevpn.device.location_migration.device-android",
            ),
            SecureStorageKeyPolicy.locationMigration("user-a", "device-android"),
        )
        assertEquals(
            SecureStorageSlot(
                SecureKeystoreStore.accountScope("user-a"),
                "fuzevpn.device.current",
            ),
            SecureStorageKeyPolicy.currentDevice("user-a"),
        )
    }

    @Test
    fun usesFuzeVpnNamespacedEncryptedSlots() {
        assertEquals(
            SecureStorageSlot(SecureKeystoreStore.GLOBAL_SCOPE, "fuzevpn.session.pending"),
            SecureStorageKeyPolicy.pendingSession(),
        )
        assertEquals(
            SecureStorageSlot(SecureKeystoreStore.GLOBAL_SCOPE, "fuzevpn.session.active_user"),
            SecureStorageKeyPolicy.activeUser(),
        )
        assertEquals(
            SecureStorageSlot(
                SecureKeystoreStore.accountScope("user-a"),
                "fuzevpn.session.current",
            ),
            SecureStorageKeyPolicy.accountSession("user-a"),
        )
        assertEquals(
            SecureStorageSlot(SecureKeystoreStore.GLOBAL_SCOPE, "fuzevpn.preference.ui.locale"),
            SecureStorageKeyPolicy.preference(SecureAppPreference.LOCALE),
        )
        assertEquals(
            SecureStorageSlot(
                SecureKeystoreStore.accountScope("user-a"),
                "fuzevpn.preference.account.verification_needed",
            ),
            SecureStorageKeyPolicy.verificationNeeded("user-a"),
        )
    }

    // The verification flag names no account in its stored key, and leaves with the session. Its former
    // global slots, which did, are purged with any session too.
    @Test
    fun verificationFlagKeepsTheAccountOutOfItsKeyAndIsPurgedWithTheSession() {
        val slot = SecureStorageKeyPolicy.verificationNeeded("user-a")
        val legacy = SecureStorageKeyPolicy.legacyVerificationNeeded("user-a")
        assertEquals(SecureStorageSlot(SecureKeystoreStore.GLOBAL_SCOPE,
            "fuzevpn.preference.account.verification_needed.user-a"), legacy)
        assertEquals(false, (slot.scope + ":" + slot.key).contains("user-a"))
        assertEquals(slot.key, SecureStorageKeyPolicy.verificationNeeded("user-b").key)
        assertEquals(false, slot.scope == SecureStorageKeyPolicy.verificationNeeded("user-b").scope)
        assertEquals(true, SecureStorageKeyPolicy.isSessionSlot(slot.scope, slot.key))
        assertEquals(true, SecureStorageKeyPolicy.isSessionSlot(legacy.scope, legacy.key))
        assertEquals(false, SecureStorageKeyPolicy.isSessionSlot(SecureKeystoreStore.GLOBAL_SCOPE, slot.key))
        val other = SecureStorageKeyPolicy.preference(SecureAppPreference.LOCALE)
        assertEquals(false, SecureStorageKeyPolicy.isSessionSlot(other.scope, other.key))
    }

    // Session renewal: the renewal grant and the pending request are account session slots,
    // erased by every session purge with the access they belong to.
    @Test
    fun renewalSlotsAreAccountSessionSlots() {
        val scope = SecureKeystoreStore.accountScope("user-a")
        assertEquals(SecureStorageSlot(scope, "fuzevpn.session.refresh"), SecureStorageKeyPolicy.accountSessionRefresh("user-a"))
        assertEquals(SecureStorageSlot(scope, "fuzevpn.session.renewal_pending"),
            SecureStorageKeyPolicy.accountSessionRenewalPending("user-a"))
        for (key in listOf("fuzevpn.session.current", "fuzevpn.session.refresh", "fuzevpn.session.renewal_pending")) {
            assertEquals(key, true, SecureStorageKeyPolicy.isSessionSlot(scope, key))
            assertEquals(key, false, SecureStorageKeyPolicy.isSessionSlot(SecureKeystoreStore.GLOBAL_SCOPE, key))
        }
        assertEquals(false, SecureStorageKeyPolicy.isSessionSlot(scope, "fuzevpn.session.refresh.old"))
    }

    // Stealth mode: the entries of the current device hold bearer secrets. One fixed key in the
    // account's scope, erased by every session purge (isSessionSlot's exact list).
    @Test
    fun stealthEntriesAreAnAccountSessionSlot() {
        val scope = SecureKeystoreStore.accountScope("user-a")
        val slot = SecureStorageKeyPolicy.stealthEntries("user-a")
        assertEquals(SecureStorageSlot(scope, "fuzevpn.stealth.current"), slot)
        assertEquals(false, (slot.scope + ":" + slot.key).contains("user-a"))
        assertEquals(true, SecureStorageKeyPolicy.isSessionSlot(slot.scope, slot.key))
        assertEquals(false, SecureStorageKeyPolicy.isSessionSlot(SecureKeystoreStore.GLOBAL_SCOPE, slot.key))
        assertEquals(false, SecureStorageKeyPolicy.isSessionSlot(scope, "fuzevpn.stealth.current.device-android"))
        assertEquals(false, SecureStorageKeyPolicy.isSessionSlot(scope, "fuzevpn.stealth.previous"))
        // The device and its WireGuard key outlive the session, as before.
        val device = SecureStorageKeyPolicy.currentDevice("user-a")
        assertEquals(false, SecureStorageKeyPolicy.isSessionSlot(device.scope, device.key))
        assertEquals(false, SecureStorageKeyPolicy.isSessionSlot(scope, "fuzevpn.wireguard.private"))
    }

    @Test
    fun preparedProfilesAreTwoFixedOpaqueSessionSlots() {
        val scope = SecureKeystoreStore.accountScope("user-a")
        for ((amnezia, protocol) in listOf(false to "wireguard", true to "amneziawg")) {
            val slot = SecureStorageKeyPolicy.preparedProfile("user-a", amnezia)
            assertEquals(SecureStorageSlot(scope, "fuzevpn.prepared.$protocol"), slot)
            assertEquals(false, slot.scope == SecureStorageKeyPolicy.preparedProfile("user-b", amnezia).scope)
            assertEquals(true, SecureStorageKeyPolicy.isSessionSlot(scope, slot.key))
            assertEquals(false, SecureStorageKeyPolicy.isSessionSlot(scope, slot.key + ".old"))
            assertEquals(false, SecureStorageKeyPolicy.isSessionSlot(SecureKeystoreStore.GLOBAL_SCOPE, slot.key))
        }
    }

    @Test
    fun amneziaPrivateKeyHasAnIndependentOpaqueAccountSlot() {
        val slot = SecureStorageKeyPolicy.amneziaPrivateKey("user-a")
        val other = SecureStorageKeyPolicy.amneziaPrivateKey("user-b")
        assertEquals(SecureStorageSlot(SecureKeystoreStore.accountScope("user-a"), "fuzevpn.amneziawg.private"), slot)
        assertEquals(false, slot.scope == other.scope)
        assertEquals(slot.key, other.key)
        assertEquals(true, SecureStorageKeyPolicy.isAmneziaPrivateKey(slot.key))
        assertEquals(false, SecureStorageKeyPolicy.isAmneziaPrivateKey("fuzevpn.wireguard.private"))
        assertEquals(false, SecureStorageKeyPolicy.isSessionSlot(slot.scope, slot.key))
        assertEquals(false, SecureStorageKeyPolicy.isSessionSlot(SecureKeystoreStore.GLOBAL_SCOPE, slot.key))
        assertEquals(false, SecureStorageKeyPolicy.isSessionSlot(slot.scope, slot.key + ".old"))
        assertThrows(IllegalArgumentException::class.java) { SecureStorageKeyPolicy.amneziaPrivateKey("") }
    }

    @Test
    fun rejectsMalformedDynamicIdentifiers() {
        assertCode("invalid_device_id") {
            SecureStorageKeyPolicy.locationMigration("user-a", "")
        }
        assertCode("invalid_account_id") {
            SecureStorageKeyPolicy.verificationNeeded("user/a")
        }
        assertCode("invalid_account_id") {
            SecureStorageKeyPolicy.legacyVerificationNeeded("user/a")
        }
    }

    private fun assertCode(expected: String, block: () -> Unit) {
        val error = assertThrows(VpnNativeException::class.java, block)
        assertEquals(expected, error.code)
    }
}
