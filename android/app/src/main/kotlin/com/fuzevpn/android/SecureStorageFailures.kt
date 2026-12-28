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
