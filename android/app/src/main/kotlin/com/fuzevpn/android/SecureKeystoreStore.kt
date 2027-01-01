package com.fuzevpn.android

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.core.content.edit
import com.fuzevpn.android.StoragePatience.Access
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import java.util.WeakHashMap
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Small encrypted key/value store for data that must not be held in Flutter
 * preferences. Values are AES-GCM encrypted with an app-only Android Keystore
 * key and authenticated with their storage slot as additional data, preventing
 * ciphertext swapping between accounts or keys.
 *
 * WireGuard, AmneziaWG and OpenVPN private keys are only read by native code. The
 * typed method-channel contract in [AndroidVpnBridge] exposes only dedicated
 * business operations; native slot names are never accepted from Dart.
 */
internal class SecureKeystoreStore(
    private val preferences: SharedPreferences,
    private val privacyPreferences: SharedPreferences,
    private val secretKey: StorageKey<SecretKey>,
    private val patience: StoragePatience = StoragePatience.none,
) {
    /** A key that can be absent, but whose damage is never judged. */
    constructor(
        preferences: SharedPreferences,
        privacyPreferences: SharedPreferences,
        keyProvider: (createIfAbsent: Boolean) -> SecretKey,
    ) : this(preferences, privacyPreferences, StorageKey(privacyPreferences, keyProvider,
        renew = { keyProvider(true) }, keystoreWorks = { false }, use = ::useKey))

    constructor(context: Context, patience: StoragePatience = StoragePatience.shared) : this(
        context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE),
        context.getSharedPreferences(PRIVACY_PREFERENCES_NAME, Context.MODE_PRIVATE),
        StorageKey(context.getSharedPreferences(PRIVACY_PREFERENCES_NAME, Context.MODE_PRIVATE), ::getKey,
            renew = { generateKey(KEY_ALIAS) }, keystoreWorks = ::keystoreWorks, use = ::useKey),
        patience,
    )

    /** One access under this store's monitor, never its waits: another thread may read meanwhile. */
    private fun <T> ask(access: Access, action: () -> T): T = patience.ask(access) { synchronized(this, action) }

    /** [action] with the waits of an [access], which hold nothing: for one that takes a lock of its caller, and then this store. */
    fun <T> patiently(access: Access, action: () -> T): T = patience.ask(access) { StoragePatience.atOnce(action) }

    /**
     * Accesses that hold together: no other thread changes this store between them, and a refusal of any of them, for a
     * moment, starts all of [action] again.
     */
    fun <T> together(access: Access, action: () -> T): T = ask(access) { StoragePatience.atOnce(action) }

    fun read(scope: String, key: String, removeCorrupt: Boolean = true): String? =
        ask(Access.READ) { readOnce(scope, key, removeCorrupt) }

    private fun readOnce(scope: String, key: String, removeCorrupt: Boolean): String? {
        val storageKey = storageKey(scope, key)
        val encoded = encodedValue(storageKey) ?: return null
        return try {
            decrypt(storageKey, encoded)
        } catch (error: SecureStorageException) {
            // Only a failed authentication/format check proves corruption.
            // A temporarily unavailable Keystore must never destroy valid data.
            // Admission markers must survive a failed read: absence would unlock enrollment.
            // A disk that refuses to erase it changes nothing to what was read: the next commit erases it.
            if (removeCorrupt && error.code == "secure_storage_corrupt") {
                runCatching { commitRecords(mapOf(storageKey to null)) }
            }
            throw error
        }
    }

    fun write(scope: String, key: String, value: String) {
        // Another creator's key stays: waiting would not change that.
        if (!ask(Access.WRITE) { writeOnce(scope, key, value) }) throw SecureStorageException("secure_storage_write_failed")
    }

    /** False: refused, as an AmneziaWG key is already stored there. */
    private fun writeOnce(scope: String, key: String, value: String): Boolean {
        require(value.length <= MAX_VALUE_CHARS) { "storage_value_too_large" }
        val storageKey = storageKey(scope, key)
        val encoded = encrypt(storageKey, value)
        synchronized(encryptedCommitLock) {
            // A second creator must read the winner's pair on retry. Only explicit removal permits replacement.
            if (SecureStorageKeyPolicy.isAmneziaPrivateKey(key) && encodedValue(storageKey) != null) return false
            commitRecords(mapOf(storageKey to encoded))
        }
        return true
    }

    private fun encodedValue(record: String): String? = synchronized(encryptedCommitLock) {
        val pending = rollbacks[preferences]
        if (pending != null && pending.containsKey(record)) pending[record]
        else preferences.getString(record, null)
    }

    /**
     * The only commit of this store: one transaction that gives each record of [changes] its new value, or
     * removes it (null). SharedPreferences publishes changes in memory even if its disk commit fails, and another
     * store instance (Google, OpenVPN) can flush the same file later. A refused change that writes a record of
     * [SecureStorageKeyPolicy.isConfirmedRecord] is therefore undone as a whole. If even that rollback fails,
     * every later commit repairs the records it owes, except those it changes itself.
     */
    private fun commitRecords(changes: Map<String, String?>) {
        synchronized(encryptedCommitLock) {
            val confirmed = changes.any { (record, value) ->
                value != null && SecureStorageKeyPolicy.isConfirmedRecord(record.substringAfterLast(':'))
            }
            val previous = if (confirmed) changes.keys.associateWith(::encodedValue) else emptyMap()
            val owed = rollbacks[preferences].orEmpty()
            try {
                val editor = preferences.edit()
                (owed + changes).forEach { (record, value) -> editor.putString(record, value) } // null removes
                editor.commitOrThrow()
                rollbacks.remove(preferences)
            } catch (failure: Exception) {
                if (confirmed) {
                    rollbacks[preferences] = owed + previous
                    runCatching { commitRecords(emptyMap()) }
                } else if (owed.isNotEmpty()) {
                    rollbacks[preferences] = owed + changes.filterKeys(owed::containsKey)
                }
                if (failure is SecureStorageException) throw failure
                throw SecureStorageException("secure_storage_write_failed", failure)
            }
        }
    }

    /** Every record this process sees, those of an owed rollback included. */
    private fun recordNames(): Set<String> = synchronized(encryptedCommitLock) {
        preferences.all.keys + rollbacks[preferences].orEmpty().keys
    }

    /**
     * Encrypts every value before touching preferences, then commits their
     * replacement in one editor transaction. This is used for a recovered
     * OpenVPN activation so a process failure cannot leave a mixture of old
     * and new node material visible to the next connection attempt.
     */
    fun writeAtomically(scope: String, values: Map<String, String>) = ask(Access.WRITE) {
        require(values.isNotEmpty()) { "storage_values_empty" }
        commitUpdate(values, emptySet()) { storageKey(scope, it) }
    }

    /**
     * Commits a related replacement and cleanup as one durable operation.
     * OpenVPN renewal uses this to publish the new Keystore generation and
     * remove its pending marker without exposing an intermediate state.
     */
    fun updateAtomically(
        scope: String,
        values: Map<String, String>,
        deletedKeys: Set<String>,
    ) = ask(if (values.isEmpty()) Access.ERASE else Access.WRITE) {
        commitUpdate(values, deletedKeys) { storageKey(scope, it) }
    }

    /** Prepare the whole batch under the caller's lock, before publishing any change. */
    private fun <K> commitUpdate(values: Map<K, String>, deleted: Set<K>, recordName: (K) -> String) {
        require(values.isNotEmpty() || deleted.isNotEmpty()) { "storage_update_empty" }
        require(deleted.none(values::containsKey)) { "storage_update_conflict" }
        val changes = mutableMapOf<String, String?>()
        for ((key, value) in values) {
            require(value.length <= MAX_VALUE_CHARS) { "storage_value_too_large" }
            val record = recordName(key)
            changes[record] = encrypt(record, value)
        }
        for (key in deleted) changes[recordName(key)] = null
        commitRecords(changes)
    }

    fun delete(scope: String, key: String) = ask(Access.ERASE) {
        commitRecords(mapOf(storageKey(scope, key) to null))
    }

    /** Also valid if enrolment has not returned a device id or the Keystore is unavailable. */
    fun clearAmneziaIdentity(accountId: String) {
        val slot = SecureStorageKeyPolicy.amneziaPrivateKey(accountId)
        val profile = SecureStorageKeyPolicy.preparedProfile(accountId, amnezia = true)
        deleteAtomically(slot.scope, setOf(slot.key, profile.key))
    }

    /** Erase tokens even when the active-account pointer cannot be decrypted. */
    fun clearSessionMaterial(disableGuestAutoResume: Boolean = false) = ask(Access.ERASE) {
        val deleted = mutableSetOf<String>()
        if (disableGuestAutoResume) {
            val slot = SecureStorageKeyPolicy.guestAutoResume()
            // Absence already means false. Revocation must not depend on a
            // working Keystore, and must be committed with the session purge.
            deleted += storageKey(slot.scope, slot.key)
        }
        recordNames().forEach { record ->
            val parts = record.split(':', limit = 3)
            if (parts.size == 3 && parts[0] == FORMAT_VERSION &&
                SecureStorageKeyPolicy.isSessionSlot(parts[1], parts[2])) deleted += record
        }
        commitRecords(deleted.associateWith { null })
    }

    // Only the random ID of an abandoned Play reservation can outlive a failed
    // rollback here. Its counter, date and previous value stay encrypted.
    fun abandonedReviewId(): String? = privacyPreferences.getString(REVIEW_ABANDONED_KEY, null)

    fun markAbandonedReview(id: String) {
        privacyPreferences.edit().putString(REVIEW_ABANDONED_KEY, id).commitOrThrow()
    }

    fun forgetAbandonedReview() {
        // The encrypted undo record is already gone. A leftover ID has no effect.
        if (privacyPreferences.contains(REVIEW_ABANDONED_KEY)) {
            privacyPreferences.edit { remove(REVIEW_ABANDONED_KEY) }
        }
    }

    /** Refusal is durable independently of the encrypted store/Keystore. */
    fun readAutomaticDiagnosticsConsent(accountId: String): Boolean = patience.ask(Access.READ) { readConsentOnce(accountId) }

    private fun readConsentOnce(accountId: String): Boolean = synchronized(consentLock) {
        val denied = try {
            privacyPreferences.getBoolean(DIAGNOSTICS_DENIED_KEY, false)
        } catch (_: ClassCastException) {
            true
        }
        if (denied) return@synchronized false
        val slot = SecureStorageKeyPolicy.preference(SecureAppPreference.DIAGNOSTICS_AUTOMATIC_OPT_IN)
        SecureStorageKeyPolicy.automaticDiagnosticsEnabled(readOnce(slot.scope, slot.key, removeCorrupt = false), accountId)
    }

    /** A new explicit opt-in must persist before removing a previous refusal. */
    fun writeAutomaticDiagnosticsConsent(accountId: String?) = patience.ask(Access.WRITE) { writeConsentOnce(accountId) }

    private fun writeConsentOnce(accountId: String?): Unit = synchronized(consentLock) {
        val slot = SecureStorageKeyPolicy.preference(SecureAppPreference.DIAGNOSTICS_AUTOMATIC_OPT_IN)
        if (accountId == null) {
            try {
                privacyPreferences.edit().putBoolean(DIAGNOSTICS_DENIED_KEY, true).commitOrThrow()
            } finally {
                // Attempt both independent writes even if the marker failed.
                // A durable marker alone is sufficient when deletion fails.
                runCatching { commitRecords(mapOf(storageKey(slot.scope, slot.key) to null)) }
            }
            Unit
        } else {
            // Also cover a first opt-in: a failed encrypted commit may already
            // have published the owner in SharedPreferences memory.
            privacyPreferences.edit().putBoolean(DIAGNOSTICS_DENIED_KEY, true).commitOrThrow()
            writeOnce(slot.scope, slot.key, accountScope(accountId))
            try {
                privacyPreferences.edit().remove(DIAGNOSTICS_DENIED_KEY).commitOrThrow()
            } catch (error: Exception) {
                // SharedPreferences changes memory before reporting a failed
                // disk commit. Keep this process denied as well as the disk.
                runCatching { privacyPreferences.edit(commit = true) { putBoolean(DIAGNOSTICS_DENIED_KEY, true) } }
                throw error
            }
        }
    }

    /** One durable commit across native-owned slots, including account and
     * global resume metadata. Values are encrypted before any record changes. */
    fun updateSlotsAtomically(
        values: Map<SecureStorageSlot, String>,
        deletedSlots: Set<SecureStorageSlot> = emptySet(),
    ) = ask(if (values.isEmpty()) Access.ERASE else Access.WRITE) {
        commitUpdate(values, deletedSlots) { storageKey(it.scope, it.key) }
    }

    /** Removes one related record set in a single committed transaction. */
    fun deleteAtomically(scope: String, keys: Set<String>) = ask(Access.ERASE) {
        require(keys.isNotEmpty()) { "storage_keys_empty" }
        commitRecords(keys.associate { key -> storageKey(scope, key) to null })
    }

    fun deleteScope(scope: String) = ask(Access.ERASE) {
        val prefix = "$FORMAT_VERSION:$scope:"
        commitRecords(recordNames().filter { it.startsWith(prefix) }.associateWith { null })
    }

    /**
     * Deletes only a native-owned family of records from an account scope.
     * This is deliberately narrower than [deleteScope]: Flutter's account
     * session/device envelope must survive an OpenVPN identity reset.
     */
    fun deleteByKeyPrefix(scope: String, keyPrefix: String) = ask(Access.ERASE) {
        require(SCOPE_PATTERN.matches(scope)) { "invalid_storage_scope" }
        require(KEY_PATTERN.matches(keyPrefix)) { "invalid_storage_key" }
        val storagePrefix = "$FORMAT_VERSION:$scope:$keyPrefix"
        commitRecords(recordNames().filter { it.startsWith(storagePrefix) }.associateWith { null })
    }

    private fun storageKey(scope: String, key: String): String {
        require(SCOPE_PATTERN.matches(scope)) { "invalid_storage_scope" }
        require(KEY_PATTERN.matches(key)) { "invalid_storage_key" }
        return "$FORMAT_VERSION:$scope:$key"
    }

    private fun encrypt(storageKey: String, value: String): String = try {
        try {
            encryptWith(secretKey.get(createIfAbsent = true), storageKey, value)
        } catch (error: Exception) {
            // What a lost key protected can never be read again: a new one makes the app usable.
            encryptWith(secretKey.afterRefusedWrite(error) ?: throw error, storageKey, value)
        }.also { secretKey.worked() }
    } catch (error: Exception) {
        throw SecureStorageException("secure_storage_write_failed", error)
    }

    private fun encryptWith(secret: SecretKey, storageKey: String, value: String): String {
        val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secret)
        cipher.updateAAD(storageKey.toByteArray(StandardCharsets.UTF_8))
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(value.toByteArray(StandardCharsets.UTF_8))
        val packed = ByteBuffer.allocate(1 + iv.size + ciphertext.size)
            .put(iv.size.toByte())
            .put(iv)
            .put(ciphertext)
            .array()
        return Base64.getEncoder().encodeToString(packed)
    }

    private fun decrypt(storageKey: String, encoded: String): String = try {
        val packed = try {
            Base64.getDecoder().decode(encoded)
        } catch (_: IllegalArgumentException) {
            throw SecureStorageException("secure_storage_corrupt")
        }
        if (packed.size < 1 + GCM_TAG_BYTES) {
            throw SecureStorageException("secure_storage_corrupt")
        }
        val buffer = ByteBuffer.wrap(packed)
        val ivLength = buffer.get().toInt() and 0xff
        if (ivLength !in 12..16 || buffer.remaining() < ivLength + GCM_TAG_BYTES) {
            throw SecureStorageException("secure_storage_corrupt")
        }
        val iv = ByteArray(ivLength)
        buffer.get(iv)
        val ciphertext = ByteArray(buffer.remaining())
        buffer.get(ciphertext)
        val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey.get(createIfAbsent = false), GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(storageKey.toByteArray(StandardCharsets.UTF_8))
        String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8).also { secretKey.worked() }
    } catch (error: SecureStorageException) {
        throw error
    } catch (error: AEADBadTagException) {
        throw SecureStorageException("secure_storage_corrupt", error)
    } catch (error: Exception) {
        throw SecureStorageException("secure_storage_read_failed", error, keyMissing = secretKey.isLost(error))
    }

    private fun SharedPreferences.Editor.commitOrThrow() {
        if (!commit()) throw SecureStorageException("secure_storage_write_failed")
    }

    companion object {
        private const val PREFERENCES_NAME = "fuzevpn.secure.v1"
        /** Not encrypted: what must stay readable without the Keystore, never a value of the user's. */
        const val PRIVACY_PREFERENCES_NAME = "fuzevpn.privacy.v1"
        private const val DIAGNOSTICS_DENIED_KEY = "automatic_diagnostics_denied"
        private const val REVIEW_ABANDONED_KEY = "abandoned_review_id"
        private const val FORMAT_VERSION = "v1"
        private const val KEY_ALIAS = "fuzevpn.android.aesgcm.v1"
        private const val TRIAL_KEY_ALIAS = "fuzevpn.android.aesgcm.trial"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val CIPHER_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val GCM_TAG_BYTES = 16
        private const val MAX_VALUE_CHARS = 256 * 1024
        private val SCOPE_PATTERN = Regex("[a-z0-9_-]{1,80}")
        // Typed dynamic suffixes accept up to 160 characters; a location
        // migration slot is 194 characters. Keep existing slot names stable.
        private val KEY_PATTERN = Regex("[A-Za-z0-9_.-]{1,256}")
        private val keyCreationLock = Any()
        private val consentLock = Any()

        private fun getKey(createIfAbsent: Boolean): SecretKey = synchronized(keyCreationLock) {
            // Separate store instances still share the same process-owned key.
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
            if (existing != null) return@synchronized existing
            if (!createIfAbsent) throw SecureStorageException("secure_storage_read_failed", keyMissing = true)
            generateKey(KEY_ALIAS)
        }

        /** Android puts the new key in place of the one that this alias may already name. */
        private fun generateKey(alias: String): SecretKey {
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            generator.init(
                KeyGenParameterSpec.Builder(
                    alias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setKeySize(256)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setRandomizedEncryptionRequired(true)
                    .setUserAuthenticationRequired(false)
                    .build(),
            )
            return generator.generateKey()
        }

        private fun keystoreWorks(): Boolean = try {
            useKey(generateKey(TRIAL_KEY_ALIAS))
            KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }.deleteEntry(TRIAL_KEY_ALIAS)
            true
        } catch (_: Exception) {
            false
        }

        private fun useKey(secret: SecretKey) {
            val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, secret) }
            val sealed = cipher.doFinal(ByteArray(1))
            Cipher.getInstance(CIPHER_TRANSFORMATION)
                .apply { init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(GCM_TAG_BITS, cipher.iv)) }.doFinal(sealed)
        }

        const val GLOBAL_SCOPE = "global"
        private val encryptedCommitLock = Any()
        private val rollbacks = WeakHashMap<SharedPreferences, Map<String, String?>>()

        /** A stable opaque scope, so account identifiers are not preference keys. */
        fun accountScope(accountId: String): String {
            require(
                accountId.isNotBlank() && accountId.length <= 128 &&
                    accountId.none { it == '\u0000' || it.isISOControl() },
            ) { "invalid_account_id" }
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(accountId.toByteArray(StandardCharsets.UTF_8))
                .toHexString()
            return "account_${digest.take(48)}"
        }
    }
}

internal class SecureStorageException(
    val code: String,
    cause: Throwable? = null,
    /** The Keystore key is gone or proven damaged ([StorageKey]): no value stored before it can be decrypted again. */
    val keyMissing: Boolean = false,
) : Exception(code, cause)
