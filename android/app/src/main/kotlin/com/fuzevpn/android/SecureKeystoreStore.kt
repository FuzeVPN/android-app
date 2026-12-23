package com.fuzevpn.android

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.core.content.edit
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
    private val keyProvider: (createIfAbsent: Boolean) -> SecretKey,
) {
    constructor(context: Context) : this(
        context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE),
        context.getSharedPreferences(PRIVACY_PREFERENCES_NAME, Context.MODE_PRIVATE),
        ::getKey,
    )

    @Synchronized
    fun read(scope: String, key: String, removeCorrupt: Boolean = true): String? {
        val storageKey = storageKey(scope, key)
        val encoded = encodedValue(storageKey) ?: return null
        return try {
            decrypt(storageKey, encoded)
        } catch (error: SecureStorageException) {
            // Only a failed authentication/format check proves corruption.
            // A temporarily unavailable Keystore must never destroy valid data.
            // Admission markers must survive a failed read: absence would unlock enrollment.
            if (removeCorrupt && error.code == "secure_storage_corrupt") {
                preferences.edit().remove(storageKey).commitEncryptedOrThrow()
            }
            throw error
        }
    }

    @Synchronized
    fun write(scope: String, key: String, value: String) {
        require(value.length <= MAX_VALUE_CHARS) { "storage_value_too_large" }
        val storageKey = storageKey(scope, key)
        val encoded = encrypt(storageKey, value)
        val amnezia = SecureStorageKeyPolicy.isAmneziaPrivateKey(key)
        if (storageKey in confirmedRecords || amnezia) {
            writeConfirmed(storageKey, encoded, createOnly = amnezia)
        } else {
            preferences.edit().putString(storageKey, encoded).commitEncryptedOrThrow()
        }
    }

    private fun encodedValue(record: String): String? = synchronized(encryptedCommitLock) {
        val pending = rollbacks[preferences]
        if (pending != null && pending.containsKey(record)) pending[record]
        else preferences.getString(record, null)
    }

    // SharedPreferences publishes changes in memory even if its disk commit fails.
    // Never return the public key for an AmneziaWG identity that was not committed. A second
    // creator must read the winner's pair on retry. Only explicit removal permits replacement.
    private fun writeConfirmed(record: String, encoded: String, createOnly: Boolean) {
        synchronized(encryptedCommitLock) {
            val previous = encodedValue(record)
            if (createOnly && previous != null) throw SecureStorageException("secure_storage_write_failed")
            try {
                preferences.edit().putString(record, encoded).commitEncryptedOrThrow(replacing = record)
            } catch (failure: Exception) {
                rollbacks.getOrPut(preferences) { mutableMapOf() }[record] = previous
                runCatching { preferences.edit().commitEncryptedOrThrow() }
                if (failure is SecureStorageException) throw failure
                throw SecureStorageException("secure_storage_write_failed", failure)
            }
        }
    }

    /**
     * Encrypts every value before touching preferences, then commits their
     * replacement in one editor transaction. This is used for a recovered
     * OpenVPN activation so a process failure cannot leave a mixture of old
     * and new node material visible to the next connection attempt.
     */
    @Synchronized
    fun writeAtomically(scope: String, values: Map<String, String>) {
        require(values.isNotEmpty()) { "storage_values_empty" }
        val encrypted = values.map { (key, value) ->
            require(value.length <= MAX_VALUE_CHARS) { "storage_value_too_large" }
            val storageKey = storageKey(scope, key)
            storageKey to encrypt(storageKey, value)
        }
        val editor = preferences.edit()
        encrypted.forEach { (storageKey, value) -> editor.putString(storageKey, value) }
        editor.commitEncryptedOrThrow()
    }

    /**
     * Commits a related replacement and cleanup as one durable operation.
     * OpenVPN renewal uses this to publish the new Keystore generation and
     * remove its pending marker without exposing an intermediate state.
     */
    @Synchronized
    fun updateAtomically(
        scope: String,
        values: Map<String, String>,
        deletedKeys: Set<String>,
    ) {
        require(values.isNotEmpty() || deletedKeys.isNotEmpty()) { "storage_update_empty" }
        require(values.keys.intersect(deletedKeys).isEmpty()) { "storage_update_conflict" }
        val encrypted = values.map { (key, value) ->
            require(value.length <= MAX_VALUE_CHARS) { "storage_value_too_large" }
            val storageKey = storageKey(scope, key)
            storageKey to encrypt(storageKey, value)
        }
        val deletedStorageKeys = deletedKeys.map { key -> storageKey(scope, key) }
        val editor = preferences.edit()
        encrypted.forEach { (storageKey, value) -> editor.putString(storageKey, value) }
        deletedStorageKeys.forEach(editor::remove)
        editor.commitEncryptedOrThrow()
    }

    @Synchronized
    fun delete(scope: String, key: String) {
        preferences.edit().remove(storageKey(scope, key)).commitEncryptedOrThrow()
    }

    /** Also valid if enrolment has not returned a device id or the Keystore is unavailable. */
    fun clearAmneziaIdentity(accountId: String) {
        val slot = SecureStorageKeyPolicy.amneziaPrivateKey(accountId)
        val profile = SecureStorageKeyPolicy.preparedProfile(accountId, amnezia = true)
        deleteAtomically(slot.scope, setOf(slot.key, profile.key))
    }

    /** Erase tokens even when the active-account pointer cannot be decrypted. */
    @Synchronized
    fun clearSessionMaterial(disableGuestAutoResume: Boolean = false) {
        val editor = preferences.edit()
        if (disableGuestAutoResume) {
            val slot = SecureStorageKeyPolicy.guestAutoResume()
            // Absence already means false. Revocation must not depend on a
            // working Keystore, and must be committed with the session purge.
            editor.remove(storageKey(slot.scope, slot.key))
        }
        preferences.all.keys.forEach { record ->
            val parts = record.split(':', limit = 3)
            if (parts.size == 3 && parts[0] == FORMAT_VERSION &&
                SecureStorageKeyPolicy.isSessionSlot(parts[1], parts[2])) editor.remove(record)
        }
        editor.commitEncryptedOrThrow()
    }

    /** Refusal is durable independently of the encrypted store/Keystore. */
    fun readAutomaticDiagnosticsConsent(accountId: String): Boolean = synchronized(consentLock) {
        val denied = try {
            privacyPreferences.getBoolean(DIAGNOSTICS_DENIED_KEY, false)
        } catch (_: ClassCastException) {
            true
        }
        if (denied) return@synchronized false
        val slot = SecureStorageKeyPolicy.preference(SecureAppPreference.DIAGNOSTICS_AUTOMATIC_OPT_IN)
        SecureStorageKeyPolicy.automaticDiagnosticsEnabled(read(slot.scope, slot.key, removeCorrupt = false), accountId)
    }

    /** A new explicit opt-in must persist before removing a previous refusal. */
    fun writeAutomaticDiagnosticsConsent(accountId: String?): Unit = synchronized(consentLock) {
        val slot = SecureStorageKeyPolicy.preference(SecureAppPreference.DIAGNOSTICS_AUTOMATIC_OPT_IN)
        if (accountId == null) {
            try {
                privacyPreferences.edit().putBoolean(DIAGNOSTICS_DENIED_KEY, true).commitOrThrow()
            } finally {
                // Attempt both independent writes even if the marker failed.
                // A durable marker alone is sufficient when deletion fails.
                runCatching { delete(slot.scope, slot.key) }
            }
            Unit
        } else {
            // Also cover a first opt-in: a failed encrypted commit may already
            // have published the owner in SharedPreferences memory.
            privacyPreferences.edit().putBoolean(DIAGNOSTICS_DENIED_KEY, true).commitOrThrow()
            write(slot.scope, slot.key, accountScope(accountId))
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
    @Synchronized
    fun updateSlotsAtomically(
        values: Map<SecureStorageSlot, String>,
        deletedSlots: Set<SecureStorageSlot> = emptySet(),
    ) {
        require(values.isNotEmpty() || deletedSlots.isNotEmpty()) { "storage_update_empty" }
        require(values.keys.intersect(deletedSlots).isEmpty()) { "storage_update_conflict" }
        val encrypted = values.map { (slot, value) ->
            require(value.length <= MAX_VALUE_CHARS) { "storage_value_too_large" }
            val storageKey = storageKey(slot.scope, slot.key)
            storageKey to encrypt(storageKey, value)
        }
        val deletedKeys = deletedSlots.map { storageKey(it.scope, it.key) }
        val editor = preferences.edit()
        encrypted.forEach { (storageKey, value) -> editor.putString(storageKey, value) }
        deletedKeys.forEach(editor::remove)
        editor.commitEncryptedOrThrow()
    }

    /** Removes one related record set in a single committed transaction. */
    @Synchronized
    fun deleteAtomically(scope: String, keys: Set<String>) {
        require(keys.isNotEmpty()) { "storage_keys_empty" }
        val storageKeys = keys.map { key -> storageKey(scope, key) }
        val editor = preferences.edit()
        storageKeys.forEach(editor::remove)
        editor.commitEncryptedOrThrow()
    }

    @Synchronized
    fun deleteScope(scope: String) {
        val prefix = "$FORMAT_VERSION:$scope:"
        val editor = preferences.edit()
        preferences.all.keys.filter { it.startsWith(prefix) }.forEach(editor::remove)
        editor.commitEncryptedOrThrow()
    }

    /**
     * Deletes only a native-owned family of records from an account scope.
     * This is deliberately narrower than [deleteScope]: Flutter's account
     * session/device envelope must survive an OpenVPN identity reset.
     */
    @Synchronized
    fun deleteByKeyPrefix(scope: String, keyPrefix: String) {
        require(SCOPE_PATTERN.matches(scope)) { "invalid_storage_scope" }
        require(KEY_PATTERN.matches(keyPrefix)) { "invalid_storage_key" }
        val storagePrefix = "$FORMAT_VERSION:$scope:$keyPrefix"
        val editor = preferences.edit()
        preferences.all.keys.filter { it.startsWith(storagePrefix) }.forEach(editor::remove)
        editor.commitEncryptedOrThrow()
    }

    private fun storageKey(scope: String, key: String): String {
        require(SCOPE_PATTERN.matches(scope)) { "invalid_storage_scope" }
        require(KEY_PATTERN.matches(key)) { "invalid_storage_key" }
        return "$FORMAT_VERSION:$scope:$key"
    }

    private fun encrypt(storageKey: String, value: String): String = try {
        val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, keyProvider(true))
        cipher.updateAAD(storageKey.toByteArray(StandardCharsets.UTF_8))
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(value.toByteArray(StandardCharsets.UTF_8))
        val packed = ByteBuffer.allocate(1 + iv.size + ciphertext.size)
            .put(iv.size.toByte())
            .put(iv)
            .put(ciphertext)
            .array()
        Base64.getEncoder().encodeToString(packed)
    } catch (error: Exception) {
        throw SecureStorageException("secure_storage_write_failed", error)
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
        cipher.init(Cipher.DECRYPT_MODE, keyProvider(false), GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(storageKey.toByteArray(StandardCharsets.UTF_8))
        String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8)
    } catch (error: SecureStorageException) {
        throw error
    } catch (error: AEADBadTagException) {
        throw SecureStorageException("secure_storage_corrupt", error)
    } catch (error: Exception) {
        throw SecureStorageException("secure_storage_read_failed", error)
    }

    // Other store instances (Google, OpenVPN) can flush the same preferences file.
    // If even a rollback failed, repair the affected records in the next commit.
    private fun SharedPreferences.Editor.commitEncryptedOrThrow(replacing: String? = null) {
        synchronized(encryptedCommitLock) {
            rollbacks[preferences]?.forEach { (record, previous) ->
                if (record != replacing) putString(record, previous) // null removes a first write
            }
            commitOrThrow()
            rollbacks.remove(preferences)
        }
    }

    private fun SharedPreferences.Editor.commitOrThrow() {
        if (!commit()) throw SecureStorageException("secure_storage_write_failed")
    }

    companion object {
        private const val PREFERENCES_NAME = "fuzevpn.secure.v1"
        private const val PRIVACY_PREFERENCES_NAME = "fuzevpn.privacy.v1"
        private const val DIAGNOSTICS_DENIED_KEY = "automatic_diagnostics_denied"
        private const val FORMAT_VERSION = "v1"
        private const val KEY_ALIAS = "fuzevpn.android.aesgcm.v1"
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

            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            generator.init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setKeySize(256)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setRandomizedEncryptionRequired(true)
                    .setUserAuthenticationRequired(false)
                    .build(),
            )
            generator.generateKey()
        }

        const val GLOBAL_SCOPE = "global"
        // The app takes these lists back to their last saved state when a write fails: the refused value must not
        // return with the next commit. It keeps applying any other refused choice and says so (theme, language,
        // protocol, location): a later commit may save that one.
        private val confirmedRecords = setOf(SecureAppPreference.EXCLUDED_APPS, SecureAppPreference.FAVORITE_LOCATIONS)
            .map { "$FORMAT_VERSION:$GLOBAL_SCOPE:${it.storageKey}" }
        private val encryptedCommitLock = Any()
        private val rollbacks = WeakHashMap<SharedPreferences, MutableMap<String, String?>>()

        /** A stable opaque scope, so account identifiers are not preference keys. */
        fun accountScope(accountId: String): String {
            require(
                accountId.isNotBlank() && accountId.length <= 128 &&
                    accountId.none { it == '\u0000' || it.isISOControl() },
            ) { "invalid_account_id" }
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
    /** The Keystore key is gone: no value stored before it can be decrypted again. */
    val keyMissing: Boolean = false,
) : Exception(code, cause)
