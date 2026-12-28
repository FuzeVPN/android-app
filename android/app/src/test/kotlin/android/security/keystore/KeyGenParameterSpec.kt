package android.security.keystore

import java.security.spec.AlgorithmParameterSpec

/**
 * Takes the place of Android's class in the JVM tests, where every method of the platform throws: the app then makes
 * its keys for real, down to a synthetic AndroidKeyStore that only needs the alias. With every setter the app calls.
 */
class KeyGenParameterSpec private constructor(val keystoreAlias: String) : AlgorithmParameterSpec {
    @Suppress("UNUSED_PARAMETER")
    class Builder(private val alias: String, purposes: Int) {
        fun setKeySize(bits: Int) = this
        fun setBlockModes(vararg modes: String) = this
        fun setEncryptionPaddings(vararg paddings: String) = this
        fun setRandomizedEncryptionRequired(required: Boolean) = this
        fun setUserAuthenticationRequired(required: Boolean) = this
        fun setAlgorithmParameterSpec(spec: AlgorithmParameterSpec) = this
        fun setDigests(vararg digests: String) = this
        fun build() = KeyGenParameterSpec(alias)
    }
}
