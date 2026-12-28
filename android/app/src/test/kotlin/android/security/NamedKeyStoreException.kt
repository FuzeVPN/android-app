package android.security

import android.security.KeyStoreException // the platform's: no source of this project declares it

/** A Keystore failure as Android 13 and later describe it; the constructors of the platform class are hidden. */
class NamedKeyStoreException(private val code: Int, private val passing: Boolean) : KeyStoreException() {
    override fun getNumericErrorCode() = code
    override fun isTransientFailure() = passing
}
