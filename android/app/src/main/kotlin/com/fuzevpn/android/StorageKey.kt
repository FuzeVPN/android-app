package com.fuzevpn.android

import android.annotation.SuppressLint
import android.content.SharedPreferences
import android.os.Build
import android.security.KeyStoreException
import android.security.keystore.KeyPermanentlyInvalidatedException
import androidx.core.content.edit
import java.security.InvalidKeyException
import java.security.Key
import java.security.UnrecoverableKeyException
import java.util.UUID

/**
 * The Keystore key of [SecureKeystoreStore], or of an OpenVPN identity, and the proof that it is lost although
 * Android still lists it.
 *
 * A damaged key fails every read and every write with an error that a busy Keystore also gives: the app would
 * say « try again » for ever. Replacing a key that still works would lose the session and the VPN keys, so a
 * failure proves a loss only when this key fails again before and after the trial of a new key, made for the
 * occasion, that works, and when Android names the loss (Android 13 and later) or an earlier process already found
 * the same, with no success since. Any doubt leaves the failure transient, and nothing is erased.
 */
internal class StorageKey<K : Key>(
    private val evidence: SharedPreferences,
    private val provide: (createIfAbsent: Boolean) -> K,
    /** Makes a new key in place of the lost one. */
    private val renew: () -> K,
    /** Whether a throwaway key can be made and used right now. */
    private val keystoreWorks: () -> Boolean,
    /** Encrypts and decrypts with a key, or signs with it, or throws. */
    private val use: (K) -> Unit,
    private val statement: (Throwable) -> Boolean? = ::keyLossStatement,
    private val process: String = PROCESS,
    /** Where [evidence] keeps what was found against this key. */
    private val record: String = FOUND_BY,
) {
    fun get(createIfAbsent: Boolean): K = provide(createIfAbsent)

    /**
     * The key has just served, or a new one took its place: an earlier finding against it is void. A disk that
     * refuses to forget it gives it back to the next process: the memory keeps [VOID] in its place, for the next
     * success to erase it there too.
     */
    @SuppressLint("UseKtx") // Its extension does not say whether the disk took the change.
    fun worked() {
        if (!evidence.contains(record)) return
        if (!evidence.edit().remove(record).commit()) evidence.edit { putString(record, VOID) }
    }

    /** Proven lost by this process or an earlier one, with no success since. Nothing is tried. */
    fun wasLost(): Boolean = evidence.getString(record, null)?.endsWith(PROVEN) == true

    fun isLost(failure: Exception): Boolean = synchronized(lock) { judge(failure) == Verdict.LOST }

    /**
     * The key that a refused write goes on with: a new one in place of a lost one, or the one that serves again after
     * the trial, which another store of this process may have put there meanwhile. Null when the failure may pass.
     */
    fun afterRefusedWrite(failure: Exception): K? = synchronized(lock) {
        when (judge(failure)) {
            Verdict.LOST -> replace()
            Verdict.SERVES_AGAIN -> get(false)
            Verdict.DOUBTFUL -> null
        }
    }

    private enum class Verdict { LOST, SERVES_AGAIN, DOUBTFUL }

    private fun judge(failure: Exception): Verdict {
        val causes = generateSequence<Throwable>(failure) { it.cause }.take(MAX_CAUSES).toList()
        val stated = causes.firstNotNullOfOrNull(statement)
        if (stated == false) return Verdict.DOUBTFUL
        // Another failure (memory, a missing algorithm) says nothing about the key.
        if (stated == null && causes.none { it is UnrecoverableKeyException || it is InvalidKeyException }) return Verdict.DOUBTFUL
        val finding = evidence.getString(record, null)?.takeIf { it != VOID }
        if (finding == process + PROVEN) return Verdict.LOST
        if (stated == null && finding == process) return Verdict.DOUBTFUL
        if (isUsable() || !keystoreWorks()) return Verdict.DOUBTFUL
        // The trial takes time: a Keystore busy until then serves the new key, and this one again.
        if (isUsable()) return Verdict.SERVES_AGAIN
        val lost = stated == true || (finding != null && finding != process)
        // Proven once for this process: its other reads fail at once, without a new trial. A refused commit only
        // delays the proof of the next process.
        evidence.edit(commit = true) { putString(record, if (lost) process + PROVEN else process) }
        return if (lost) Verdict.LOST else Verdict.DOUBTFUL
    }

    /** After a proven loss. Another store of this process may have replaced the key already. */
    private fun replace(): K {
        if (!isUsable()) renew()
        worked()
        return get(true)
    }

    private fun isUsable(): Boolean = try {
        use(get(false))
        worked()
        true
    } catch (_: Exception) {
        false
    }

    companion object {
        private const val FOUND_BY = "storage_key_unusable"
        private const val PROVEN = ":lost"
        private const val VOID = "void"
        private const val MAX_CAUSES = 8
        private val PROCESS = UUID.randomUUID().toString()
        // Every store instance of the process shares the key, its file of evidence and its replacement.
        private val lock = Any()
    }
}

/** What Android says of a Keystore failure: true for a key lost for good, false for a passing one, null when it does not say. */
@SuppressLint("NewApi") // Lint does not follow a parameter: [sdk] is checked before any call of Android 13.
internal fun keyLossStatement(cause: Throwable, sdk: Int = Build.VERSION.SDK_INT): Boolean? = when {
    cause is KeyPermanentlyInvalidatedException -> true
    sdk >= Build.VERSION_CODES.TIRAMISU && cause is KeyStoreException -> when {
        cause.isTransientFailure -> false
        cause.numericErrorCode == KeyStoreException.ERROR_KEY_CORRUPTED ||
            cause.numericErrorCode == KeyStoreException.ERROR_KEY_DOES_NOT_EXIST -> true
        else -> null // RETRY_NEVER alone also covers errors that Android could not name.
    }
    else -> null
}
