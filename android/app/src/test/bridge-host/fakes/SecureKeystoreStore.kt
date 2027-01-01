package com.fuzevpn.android

import android.content.Context
import com.fuzevpn.android.StoragePatience.Access
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/** In-memory store with the API used by the bridge; the real one needs Android Keystore. */
internal class SecureKeystoreStore(@Suppress("UNUSED_PARAMETER") context: Context) {
    fun <T> patiently(access: Access, action: () -> T): T = HarnessControl.patience.ask(access) { StoragePatience.atOnce(action) }
    fun <T> together(access: Access, action: () -> T): T =
        HarnessControl.patience.ask(access) { synchronized(this) { StoragePatience.atOnce(action) } }
    fun read(scope: String, key: String, removeCorrupt: Boolean = true): String? =
        HarnessControl.patience.ask(Access.READ) { readOnce(scope, key) }
    private fun readOnce(scope: String, key: String): String? {
        HarnessControl.readFailure?.let { throw SecureStorageException(it) }
        if (HarnessControl.readKeyMissing) throw SecureStorageException("secure_storage_read_failed", keyMissing = true)
        synchronized(HarnessControl) { HarnessControl.readFailureOnce.also { HarnessControl.readFailureOnce = null } }
            ?.let { throw SecureStorageException(it) }
        if (HarnessControl.failsNow(HarnessControl.failingRead)) throw SecureStorageException("secure_storage_read_failed")
        HarnessControl.storageRefusal(SecureStorageSlot(scope, key), write = false)?.let { throw SecureStorageException(it) }
        if (SecureStorageSlot(scope, key) in HarnessControl.corruptSlots) throw SecureStorageException("secure_storage_corrupt")
        val resume = SecureStorageKeyPolicy.systemVpnResume()
        if (scope == resume.scope && key == resume.key) {
            HarnessControl.resumeReadGate?.let { gate -> HarnessControl.resumeReadGate = null; gate.hold() }
        }
        val tileProfile = SecureStorageKeyPolicy.quickTileProfile()
        if (scope == tileProfile.scope && key == tileProfile.key) {
            HarnessControl.tileProfileReadGate?.let { gate -> HarnessControl.tileProfileReadGate = null; gate.hold() }
        }
        if (SecureStorageSlot(scope, key) in HarnessControl.unreadableSlots) {
            HarnessControl.onUnreadable()
            throw SecureStorageException("secure_storage_read_failed")
        }
        val value = synchronized(VALUES) { VALUES[scope to key] }
        HarnessControl.slotReadGate?.takeIf { it.first == SecureStorageSlot(scope, key) }
            ?.let { (_, gate) -> HarnessControl.slotReadGate = null; gate.hold() }
        return value
    }
    fun write(scope: String, key: String, value: String): Unit = HarnessControl.patience.ask(Access.WRITE) {
        HarnessControl.writeFailure?.let { throw SecureStorageException(it) }
        if (HarnessControl.failsNow(HarnessControl.failingWrite)) throw SecureStorageException("secure_storage_write_failed")
        val refused = refusedWrite(SecureStorageSlot(scope, key))
        holdWrite(setOf(SecureStorageSlot(scope, key)))
        synchronized(VALUES) {
            if (SecureStorageKeyPolicy.isAmneziaPrivateKey(key) && VALUES.containsKey(scope to key)) {
                throw SecureStorageException("secure_storage_write_failed")
            }
            committed(refused == null)
            VALUES[scope to key] = value
        }
        HarnessControl.corruptSlots -= SecureStorageSlot(scope, key)
        refused?.let { throw SecureStorageException(it) }
    }
    /** The refusal of this write: thrown before it changes anything, or returned to be thrown after (refusedWritesStay). */
    private fun refusedWrite(slot: SecureStorageSlot?): String? = HarnessControl.storageRefusal(slot, write = true)
        ?.also { if (!HarnessControl.refusedWritesStay) throw SecureStorageException(it) }
    private fun holdWrite(slots: Set<SecureStorageSlot>) {
        HarnessControl.slotWriteGate?.takeIf { it.first in slots }
            ?.let { (_, gate) -> HarnessControl.slotWriteGate = null; gate.hold() }
    }
    fun delete(scope: String, key: String): Unit = HarnessControl.patience.ask(Access.ERASE) {
        HarnessControl.deleteFailure?.let { throw SecureStorageException(it) }
        if (HarnessControl.failsNow(HarnessControl.failingWrite)) throw SecureStorageException("secure_storage_write_failed")
        val refused = refusedWrite(SecureStorageSlot(scope, key))
        holdWrite(setOf(SecureStorageSlot(scope, key)))
        synchronized(VALUES) { committed(refused == null); VALUES.remove(scope to key) }
        HarnessControl.corruptSlots -= SecureStorageSlot(scope, key)
        refused?.let { throw SecureStorageException(it) }
    }
    fun clearAmneziaIdentity(accountId: String) {
        updateSlotsAtomically(emptyMap(), setOf(
            SecureStorageKeyPolicy.amneziaPrivateKey(accountId),
            SecureStorageKeyPolicy.preparedProfile(accountId, amnezia = true),
        ))
    }
    fun deleteByKeyPrefix(scope: String, keyPrefix: String): Unit = HarnessControl.patience.ask(Access.ERASE) {
        HarnessControl.storageRefusal(null, write = true)?.let { throw SecureStorageException(it) }
        synchronized(VALUES) { VALUES.keys.removeAll { (s, k) -> s == scope && k.startsWith(keyPrefix) } }
        HarnessControl.corruptSlots.removeIf { it.scope == scope && it.key.startsWith(keyPrefix) }
    }
    fun updateSlotsAtomically(values: Map<SecureStorageSlot, String>, deletedSlots: Set<SecureStorageSlot> = emptySet()): Unit =
        HarnessControl.patience.ask(if (values.isEmpty()) Access.ERASE else Access.WRITE) { updateOnce(values, deletedSlots) }
    private fun updateOnce(values: Map<SecureStorageSlot, String>, deletedSlots: Set<SecureStorageSlot>) {
        HarnessControl.writeFailure?.let { throw SecureStorageException(it) }
        if (HarnessControl.failsNow(HarnessControl.failingWrite)) throw SecureStorageException("secure_storage_write_failed")
        val refused = refusedWrite(values.keys.firstOrNull())
        holdWrite(values.keys + deletedSlots)
        // The confirmed review prompt rolls back the entire reservation.
        if (refused != null && values.keys.any { it.key == SecureAppPreference.REVIEW_PROMPT.storageKey }) {
            throw SecureStorageException(refused)
        }
        synchronized(VALUES) {
            committed(refused == null)
            values.forEach { (slot, value) -> VALUES[slot.scope to slot.key] = value }
            deletedSlots.forEach { VALUES.remove(it.scope to it.key) }
        }
        HarnessControl.corruptSlots.removeAll(values.keys + deletedSlots)
        refused?.let { throw SecureStorageException(it) }
    }
    fun clearSessionMaterial(disableGuestAutoResume: Boolean = false): Unit = HarnessControl.patience.ask(Access.ERASE) {
        HarnessControl.purges += disableGuestAutoResume
        HarnessControl.deleteFailure?.let { throw SecureStorageException(it) }
        HarnessControl.storageRefusal(null, write = true)?.let { throw SecureStorageException(it) }
        synchronized(VALUES) {
            VALUES.keys.removeAll { (scope, key) -> SecureStorageKeyPolicy.isSessionSlot(scope, key) }
        }
        HarnessControl.purgeGate?.let { gate -> HarnessControl.purgeGate = null; gate.hold() }
    }
    fun abandonedReviewId(): String? = reviewMarker
    fun markAbandonedReview(id: String) {
        if (HarnessControl.reviewMarkerUnavailable) throw SecureStorageException("secure_storage_write_failed")
        reviewMarker = id
    }
    fun forgetAbandonedReview() { reviewMarker = null }

    fun readAutomaticDiagnosticsConsent(accountId: String): Boolean {
        val slot = SecureStorageKeyPolicy.preference(SecureAppPreference.DIAGNOSTICS_AUTOMATIC_OPT_IN)
        return SecureStorageKeyPolicy.automaticDiagnosticsEnabled(read(slot.scope, slot.key), accountId)
    }
    fun writeAutomaticDiagnosticsConsent(accountId: String?) {
        val slot = SecureStorageKeyPolicy.preference(SecureAppPreference.DIAGNOSTICS_AUTOMATIC_OPT_IN)
        if (accountId == null) delete(slot.scope, slot.key) else write(slot.scope, slot.key, accountScope(accountId))
    }

    companion object {
        @Volatile private var reviewMarker: String? = null
        private val VALUES = HashMap<Pair<String, String>, String>()
        /** What the disk still holds since it refused a write this process keeps (refusedWritesStay). Null: the same. */
        private var onDisk: Map<Pair<String, String>, String>? = null
        /** Under VALUES, before a change: a commit the disk accepts writes the whole file, one it refuses changes nothing there. */
        private fun committed(accepted: Boolean) { onDisk = if (accepted) null else onDisk ?: HashMap(VALUES) }
        /** A new process reads the disk. */
        fun reload() { synchronized(VALUES) { onDisk?.let { VALUES.clear(); VALUES.putAll(it) }; onDisk = null } }
        /** The names of every slot that holds a value. */
        fun slots(): Set<String> = synchronized(VALUES) { VALUES.keys.map { (scope, key) -> "$scope:$key" }.toSortedSet() }
        fun raw(slot: SecureStorageSlot): String? = synchronized(VALUES) { VALUES[slot.scope to slot.key] }
        /** What the next process would read of [slot]. */
        fun stored(slot: SecureStorageSlot): String? = synchronized(VALUES) { (onDisk ?: VALUES)[slot.scope to slot.key] }
        fun put(slot: SecureStorageSlot, value: String) { synchronized(VALUES) { VALUES[slot.scope to slot.key] = value } }
        fun remove(slot: SecureStorageSlot) { synchronized(VALUES) { VALUES.remove(slot.scope to slot.key) } }
        fun clearAll() { synchronized(VALUES) { VALUES.clear(); onDisk = null; reviewMarker = null } }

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
