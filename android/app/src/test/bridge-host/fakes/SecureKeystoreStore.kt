package com.fuzevpn.android

import android.content.Context
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/** In-memory store with the API used by the bridge; the real one needs Android Keystore. */
internal class SecureKeystoreStore(@Suppress("UNUSED_PARAMETER") context: Context) {
    fun read(scope: String, key: String, removeCorrupt: Boolean = true): String? {
        HarnessControl.readFailure?.let { throw SecureStorageException(it) }
        if (HarnessControl.readKeyMissing) throw SecureStorageException("secure_storage_read_failed", keyMissing = true)
        synchronized(HarnessControl) { HarnessControl.readFailureOnce.also { HarnessControl.readFailureOnce = null } }
            ?.let { throw SecureStorageException(it) }
        if (SecureStorageSlot(scope, key) in HarnessControl.corruptSlots) throw SecureStorageException("secure_storage_corrupt")
        val resume = SecureStorageKeyPolicy.systemVpnResume()
        if (scope == resume.scope && key == resume.key) {
            HarnessControl.resumeReadGate?.let { gate -> HarnessControl.resumeReadGate = null; gate.hold() }
        }
        val tileProfile = SecureStorageKeyPolicy.quickTileProfile()
        if (scope == tileProfile.scope && key == tileProfile.key) {
            HarnessControl.tileProfileReadGate?.let { gate -> HarnessControl.tileProfileReadGate = null; gate.hold() }
        }
        val value = synchronized(VALUES) { VALUES[scope to key] }
        HarnessControl.slotReadGate?.takeIf { it.first == SecureStorageSlot(scope, key) }
            ?.let { (_, gate) -> HarnessControl.slotReadGate = null; gate.hold() }
        return value
    }
    fun write(scope: String, key: String, value: String) {
        HarnessControl.writeFailure?.let { throw SecureStorageException(it) }
        holdWrite(setOf(SecureStorageSlot(scope, key)))
        synchronized(VALUES) {
            if (SecureStorageKeyPolicy.isAmneziaPrivateKey(key) && VALUES.containsKey(scope to key)) {
                throw SecureStorageException("secure_storage_write_failed")
            }
            VALUES[scope to key] = value
        }
        HarnessControl.corruptSlots -= SecureStorageSlot(scope, key)
    }
    private fun holdWrite(slots: Set<SecureStorageSlot>) {
        HarnessControl.slotWriteGate?.takeIf { it.first in slots }
            ?.let { (_, gate) -> HarnessControl.slotWriteGate = null; gate.hold() }
    }
    fun delete(scope: String, key: String) {
        HarnessControl.deleteFailure?.let { throw SecureStorageException(it) }
        holdWrite(setOf(SecureStorageSlot(scope, key)))
        synchronized(VALUES) { VALUES.remove(scope to key) }
        HarnessControl.corruptSlots -= SecureStorageSlot(scope, key)
    }
    fun clearAmneziaIdentity(accountId: String) {
        updateSlotsAtomically(emptyMap(), setOf(
            SecureStorageKeyPolicy.amneziaPrivateKey(accountId),
            SecureStorageKeyPolicy.preparedProfile(accountId, amnezia = true),
        ))
    }
    fun deleteByKeyPrefix(scope: String, keyPrefix: String) {
        synchronized(VALUES) { VALUES.keys.removeAll { (s, k) -> s == scope && k.startsWith(keyPrefix) } }
        HarnessControl.corruptSlots.removeIf { it.scope == scope && it.key.startsWith(keyPrefix) }
    }
    fun updateSlotsAtomically(values: Map<SecureStorageSlot, String>, deletedSlots: Set<SecureStorageSlot> = emptySet()) {
        HarnessControl.writeFailure?.let { throw SecureStorageException(it) }
        holdWrite(values.keys + deletedSlots)
        synchronized(VALUES) {
            values.forEach { (slot, value) -> VALUES[slot.scope to slot.key] = value }
            deletedSlots.forEach { VALUES.remove(it.scope to it.key) }
        }
        HarnessControl.corruptSlots.removeAll(values.keys + deletedSlots)
    }
    fun clearSessionMaterial(disableGuestAutoResume: Boolean = false) {
        HarnessControl.purges += disableGuestAutoResume
        HarnessControl.deleteFailure?.let { throw SecureStorageException(it) }
        synchronized(VALUES) {
            VALUES.keys.removeAll { (scope, key) -> SecureStorageKeyPolicy.isSessionSlot(scope, key) }
        }
        HarnessControl.purgeGate?.let { gate -> HarnessControl.purgeGate = null; gate.hold() }
    }
    fun readAutomaticDiagnosticsConsent(accountId: String): Boolean {
        val slot = SecureStorageKeyPolicy.preference(SecureAppPreference.DIAGNOSTICS_AUTOMATIC_OPT_IN)
        return SecureStorageKeyPolicy.automaticDiagnosticsEnabled(raw(slot), accountId)
    }
    fun writeAutomaticDiagnosticsConsent(accountId: String?) {
        val slot = SecureStorageKeyPolicy.preference(SecureAppPreference.DIAGNOSTICS_AUTOMATIC_OPT_IN)
        if (accountId == null) remove(slot) else put(slot, accountScope(accountId))
    }

    companion object {
        private val VALUES = HashMap<Pair<String, String>, String>()
        fun raw(slot: SecureStorageSlot): String? = synchronized(VALUES) { VALUES[slot.scope to slot.key] }
        fun put(slot: SecureStorageSlot, value: String) { synchronized(VALUES) { VALUES[slot.scope to slot.key] = value } }
        fun remove(slot: SecureStorageSlot) { synchronized(VALUES) { VALUES.remove(slot.scope to slot.key) } }
        fun clearAll() { synchronized(VALUES) { VALUES.clear() } }

        const val GLOBAL_SCOPE = "global"
        fun accountScope(accountId: String): String {
            require(accountId.isNotBlank() && accountId.length <= 128 &&
                accountId.none { it == '\u0000' || it.isISOControl() }) { "invalid_account_id" }
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(accountId.toByteArray(StandardCharsets.UTF_8))
                .joinToString(separator = "") { "%02x".format(it.toInt() and 0xff) }
            return "account_${digest.take(48)}"
        }
    }
}

internal class SecureStorageException(
    val code: String,
    cause: Throwable? = null,
    val keyMissing: Boolean = false,
) : Exception(code, cause)
