package com.fuzevpn.android

import kotlin.coroutines.cancellation.CancellationException

/**
 * A secure-storage failure that can succeed a moment later: the Keystore or the disk refused one
 * operation and nothing is lost. A corrupt value, or a key that is gone, is final. Callers wrap
 * storage failures in their own exceptions, so the causes are searched too.
 */
internal fun Throwable.isTransientStorageFailure(): Boolean {
    var current: Throwable? = this
    var depth = 0
    while (current != null && depth < 8) {
        if (current is CancellationException) return false
        if (current is SecureStorageException) {
            return !current.keyMissing &&
                (current.code == "secure_storage_read_failed" || current.code == "secure_storage_write_failed")
        }
        current = current.cause
        depth++
    }
    return false
}

internal fun messageCode(error: Throwable, fallback: String): String =
    (error as? VpnNativeException)?.code
        ?: (error as? SecureStorageException)?.code
        ?: (error as? SystemVpnResumeException)?.code
        ?: fallback

internal val STORAGE_REFUSAL_CODES =
    setOf("secure_storage_read_failed", "secure_storage_write_failed", "openvpn_identity_store_failed")

/** Never retry an unconfirmed stop. An identity failure with a known cause must be judged by it. */
internal fun storageRefused(error: Exception): Boolean {
    val code = (error as? VpnNativeException)?.code
    if (code == "wireguard_stop_timeout" || code == "openvpn_stop_timeout") return false
    return error.isTransientStorageFailure() || error.cause == null && code in STORAGE_REFUSAL_CODES
}

/** Report the storage's own code even when a controller wrapped it. */
internal fun storageRefusalCode(error: Exception): String {
    val refusal = generateSequence<Throwable>(error) { it.cause }.firstNotNullOfOrNull { it as? SecureStorageException }
    return messageCode(refusal ?: error, "system_vpn_resume_storage_failed")
}
