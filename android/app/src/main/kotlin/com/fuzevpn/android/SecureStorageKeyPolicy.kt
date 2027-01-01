package com.fuzevpn.android

/** A native-only, fully resolved encrypted-storage slot. */
internal data class SecureStorageSlot(
    val scope: String,
    val key: String,
)

/** What goes with another writer's records, in its own commit or not at all. [stored] runs once that commit is made. */
internal class RelatedRecords(
    val values: Map<SecureStorageSlot, String> = emptyMap(),
    val deleted: Set<SecureStorageSlot> = emptySet(),
    val stored: () -> Unit = {},
)

internal enum class SecureAppPreference(internal val storageKey: String) {
    THEME_MODE("fuzevpn.preference.ui.theme_mode"),
    LOCALE("fuzevpn.preference.ui.locale"),
    SELECTED_PROTOCOL("fuzevpn.preference.ui.selected_protocol"),
    SELECTED_LOCATION("fuzevpn.preference.ui.selected_location"),
    FAVORITE_LOCATIONS("fuzevpn.preference.ui.favorite_locations"),
    DIAGNOSTICS_AUTOMATIC_OPT_IN("fuzevpn.preference.diagnostics.automatic_opt_in"),
    VPN_DISCLOSURE_VERSION("fuzevpn.preference.vpn.disclosure_version"),
    // Successful connections and Google Play review requests, written by Flutter (opaque here).
    REVIEW_PROMPT("fuzevpn.preference.review.prompt"),
    REVIEW_PREVIOUS("fuzevpn.preference.review.previous"),
    // Apps kept out of the VPN (split tunneling): a JSON list of package names, see SplitTunnelPolicy.
    EXCLUDED_APPS("fuzevpn.preference.vpn.excluded_apps"),
}

/**
 * Typed storage contract used only by native business operations.
 *
 * This clean FuzeVPN identity deliberately uses a new key namespace. There is
 * no compatibility path for records created by an earlier product identity,
 * and no function accepts an arbitrary key from Flutter.
 */
internal object SecureStorageKeyPolicy {
    private const val SESSION_PENDING = "fuzevpn.session.pending"
    private const val SESSION_ACTIVE_USER = "fuzevpn.session.active_user"
    private const val SESSION_CURRENT = "fuzevpn.session.current"
    private const val SESSION_REFRESH = "fuzevpn.session.refresh"
    private const val SESSION_RENEWAL_PENDING = "fuzevpn.session.renewal_pending"
    private const val SESSION_LOGOUT_PENDING = "fuzevpn.session.logout_pending"
    private const val DEVICE_CURRENT = "fuzevpn.device.current"
    private const val DEVICE_LOCATION_MIGRATION_PREFIX = "fuzevpn.device.location_migration."
    private const val WIREGUARD_PRIVATE = "fuzevpn.wireguard.private"
    private const val AMNEZIA_PRIVATE = "fuzevpn.amneziawg.private"
    private const val PREPARED_WIREGUARD = "fuzevpn.prepared.wireguard"
    private const val PREPARED_AMNEZIA = "fuzevpn.prepared.amneziawg"
    private const val STEALTH_CURRENT = "fuzevpn.stealth.current"
    private const val VERIFICATION_NEEDED = "fuzevpn.preference.account.verification_needed"
    // Former global slots, named by their account identifier: read once to migrate, then deleted.
    private const val LEGACY_VERIFICATION_NEEDED_PREFIX = "fuzevpn.preference.account.verification_needed."
    private const val QUICK_TILE_PROFILE = "fuzevpn.vpn.quick_tile.last_validated_profile"
    private const val SYSTEM_VPN_RESUME = "fuzevpn.vpn.system_resume"
    private const val GUEST_CREDENTIAL = "fuzevpn.guest.credential"
    private const val GUEST_PENDING_CREDENTIAL = "fuzevpn.guest.pending_credential"
    private const val GUEST_AUTO_RESUME = "fuzevpn.guest.auto_resume"
    private const val GUEST_ONBOARDING_COMPLETED = "fuzevpn.preference.guest.onboarding_completed"
    // OpenVpnController names its records from the opaque identity of the device: "fuzevpn.openvpn.<identity>.csr".
    private const val OPENVPN_PREFIX = "fuzevpn.openvpn."
    private const val OPENVPN_CSR_SUFFIX = ".csr"
    private val CONFIRMED = setOf(WIREGUARD_PRIVATE, AMNEZIA_PRIVATE, SESSION_RENEWAL_PENDING,
        GUEST_CREDENTIAL, GUEST_PENDING_CREDENTIAL,
        SecureAppPreference.EXCLUDED_APPS.storageKey, SecureAppPreference.FAVORITE_LOCATIONS.storageKey,
        SecureAppPreference.REVIEW_PROMPT.storageKey)
    private val safeIdentifier = Regex("[A-Za-z0-9._-]{1,160}")
    private val accountScopePattern = Regex("account_[a-f0-9]{48}")
    private val globalSessionKeys = setOf(
        SESSION_PENDING, SESSION_ACTIVE_USER, QUICK_TILE_PROFILE, SYSTEM_VPN_RESUME,
        SecureAppPreference.DIAGNOSTICS_AUTOMATIC_OPT_IN.storageKey,
    )
    private val accountSessionKeys = setOf(
        SESSION_CURRENT, SESSION_REFRESH, SESSION_RENEWAL_PENDING, VERIFICATION_NEEDED,
        STEALTH_CURRENT, PREPARED_WIREGUARD, PREPARED_AMNEZIA,
    )

    fun pendingSession() = global(SESSION_PENDING)

    fun activeUser() = global(SESSION_ACTIVE_USER)

    // Recovery credentials survive an expired API session and are never part
    // of an account identity scope or the session-token cleanup family.
    fun guestCredential() = global(GUEST_CREDENTIAL)
    fun pendingGuestCredential() = global(GUEST_PENDING_CREDENTIAL)
    fun guestAutoResume() = global(GUEST_AUTO_RESUME)

    /** UI history only, retained when session tokens are erased. */
    fun guestOnboardingCompleted(accountId: String): SecureStorageSlot {
        val checked = checkedIdentifier(accountId, "invalid_account_id")
        if (checked.length > 128) throw VpnNativeException("invalid_account_id")
        return account(checked, GUEST_ONBOARDING_COMPLETED)
    }

    fun accountSession(accountId: String) = account(accountId, SESSION_CURRENT)

    /** Native only: the renewal grant of a converted session, never read by Flutter. */
    fun accountSessionRefresh(accountId: String) = account(accountId, SESSION_REFRESH)

    /** Native only: an upgrade or refresh request written before it is sent. */
    fun accountSessionRenewalPending(accountId: String) = account(accountId, SESSION_RENEWAL_PENDING)

    /**
     * Native only: logouts not yet answered by the server. Global and outside the session-token
     * family: it outlives the session end that it follows.
     */
    fun sessionLogoutPending() = global(SESSION_LOGOUT_PENDING)

    fun isSessionSlot(scope: String, key: String): Boolean =
        if (scope == SecureKeystoreStore.GLOBAL_SCOPE) {
            key in globalSessionKeys || key.startsWith(LEGACY_VERIFICATION_NEEDED_PREFIX)
        } else {
            accountScopePattern.matches(scope) && key in accountSessionKeys
        }

    fun currentDevice(accountId: String) = account(accountId, DEVICE_CURRENT)

    /** Native X25519 key of the account's WireGuard profiles. */
    fun wireGuardPrivateKey(accountId: String) = account(accountId, WIREGUARD_PRIVATE)

    /**
     * Native X25519 key for the account's current AmneziaWG profile. It is generated before
     * enrolment, when the logical device may have no id yet. Like WireGuard's separate key,
     * this outlives the API session until profile or device removal. The encrypted
     * prepared, tile and resume profiles leave with the session.
     */
    fun amneziaPrivateKey(accountId: String) = account(accountId, AMNEZIA_PRIVATE)

    fun isAmneziaPrivateKey(key: String): Boolean = key == AMNEZIA_PRIVATE

    /**
     * Records of no use until they are on the disk: a refused write takes them back to their last saved value.
     * They leave this device after their write (the private keys and OpenVPN requests whose public half is enrolled,
     * a renewal request, a guest credential), and the server remembers what it received: a value kept in memory
     * alone would be sent by the next try, then lost with the process. The app also takes the excluded apps and the
     * favorite locations back to their last saved list. A review reservation must reach disk before Play is
     * called. A refused reservation cannot be counted by a later write.
     *
     * Every other refused write keeps applying, and a later commit saves it: an answer of the server replaces a
     * value that is dead there (a renewed session, a device id), and the app says that a refused choice (theme,
     * language, protocol, location) is not saved.
     */
    fun isConfirmedRecord(key: String): Boolean = key in CONFIRMED ||
        (key.startsWith(OPENVPN_PREFIX) && key.endsWith(OPENVPN_CSR_SUFFIX))

    /** One encrypted profile per protocol for this account's current logical device. */
    fun preparedProfile(accountId: String, amnezia: Boolean) =
        account(accountId, if (amnezia) PREPARED_AMNEZIA else PREPARED_WIREGUARD)

    /**
     * Native only: the stealth entries of the account's current device (stealth/StealthEntries.kt),
     * bearer secrets included. One fixed key, so the session purge erases it with the session.
     */
    fun stealthEntries(accountId: String) = account(accountId, STEALTH_CURRENT)

    fun locationMigration(accountId: String, deviceId: String): SecureStorageSlot = account(
        accountId,
        DEVICE_LOCATION_MIGRATION_PREFIX + checkedIdentifier(deviceId, "invalid_device_id"),
    )

    fun preference(preference: SecureAppPreference) = global(preference.storageKey)

    /** The old unbound "true" has no verifiable owner and must be renewed explicitly. */
    fun automaticDiagnosticsEnabled(value: String?, accountId: String): Boolean =
        value == SecureKeystoreStore.accountScope(accountId)

    fun quickTileProfile() = global(QUICK_TILE_PROFILE)
    fun systemVpnResume() = global(SYSTEM_VPN_RESUME)

    /** UI state of the signed-in account, in its opaque scope: purged with the session. */
    fun verificationNeeded(accountId: String) = account(verificationAccount(accountId), VERIFICATION_NEEDED)

    fun legacyVerificationNeeded(accountId: String) =
        global(LEGACY_VERIFICATION_NEEDED_PREFIX + verificationAccount(accountId))

    /** The key prefix every former global slot of that flag starts with, whatever account it names. */
    fun legacyVerificationNeededPrefix() = LEGACY_VERIFICATION_NEEDED_PREFIX

    private fun verificationAccount(accountId: String): String {
        // Validating the account scope ensures the identifier obeys the same
        // contract as account-scoped encrypted records.
        SecureKeystoreStore.accountScope(accountId)
        return checkedIdentifier(accountId, "invalid_account_id")
    }

    private fun global(key: String) = SecureStorageSlot(SecureKeystoreStore.GLOBAL_SCOPE, key)

    private fun account(accountId: String, key: String) = SecureStorageSlot(
        SecureKeystoreStore.accountScope(accountId),
        key,
    )

    private fun checkedIdentifier(value: String, errorCode: String): String {
        if (!safeIdentifier.matches(value)) throw VpnNativeException(errorCode)
        return value
    }
}

/**
 * Whether the account's address awaits confirmation ("true" or "false"). A flag still in its former
 * global slot moves to the account slot on its first read; every write deletes that former slot.
 * Once the flag of the account asked for is settled, or with no account signed in
 * ([deleteFormerSlots]), [deleteFormer] removes the former slots of every other account, once per
 * process: only the active account's session is stored, and a new sign-in writes its own flag.
 */
internal class VerificationNeededStorage(
    private val readSlot: (SecureStorageSlot) -> String?,
    private val update: (Map<SecureStorageSlot, String>, Set<SecureStorageSlot>) -> Unit,
    private val deleteFormer: () -> Unit = {},
) {
    @Volatile private var formerDeleted = false

    /**
     * [commit] runs the move of a former flag where writes are serialized and admitted (the bridge:
     * the session's mutation fence). A refused move leaves it to the next read, or to the purge.
     */
    fun read(accountId: String, commit: (() -> Unit) -> Unit = { it() }): Boolean? {
        val slot = SecureStorageKeyPolicy.verificationNeeded(accountId)
        readSlot(slot)?.let { stored -> return parse(stored).also { deleteFormerOnce() } }
        val legacy = SecureStorageKeyPolicy.legacyVerificationNeeded(accountId)
        val value = readSlot(legacy)
        if (value == null) {
            deleteFormerOnce()
            return null
        }
        val needed = try {
            parse(value)
        } catch (corrupt: SecureStorageException) {
            // Never readable: nothing to move. A failed deletion is retried by the next read or purge.
            try { update(emptyMap(), setOf(legacy)) } catch (_: Exception) {}
            throw corrupt
        }
        // The value read stands even if the move fails: the next read or write retries it.
        try {
            commit {
                // A flag written since the read above stands: only the former slot leaves.
                update(if (readSlot(slot) == null) mapOf(slot to value) else emptyMap(), setOf(legacy))
            }
            deleteFormerOnce()
        } catch (_: Exception) {}
        return needed
    }

    fun write(accountId: String, value: Boolean) {
        update(
            mapOf(SecureStorageKeyPolicy.verificationNeeded(accountId) to value.toString()),
            setOf(SecureStorageKeyPolicy.legacyVerificationNeeded(accountId)),
        )
        deleteFormerOnce()
    }

    /** No account is signed in: no flag to keep, and the former slots name their accounts. */
    fun deleteFormerSlots() = deleteFormerOnce()

    private fun deleteFormerOnce() {
        if (formerDeleted) return
        try {
            deleteFormer()
            formerDeleted = true
        } catch (_: Exception) {
            // Retried by the next read or write, and done by the next session purge in any case.
        }
    }

    private fun parse(value: String): Boolean = when (value) {
        "true" -> true
        "false" -> false
        else -> throw SecureStorageException("secure_storage_corrupt")
    }
}
