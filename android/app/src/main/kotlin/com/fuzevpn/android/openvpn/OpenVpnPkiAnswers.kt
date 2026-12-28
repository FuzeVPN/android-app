package com.fuzevpn.android.openvpn

import com.fuzevpn.android.StoragePatience
import com.fuzevpn.android.VpnNativeException
import com.fuzevpn.android.startFailureIsTransient
import com.fuzevpn.android.transientStorageCode

/**
 * What one session answers when Core asks for the identity: its certificate, then a signature at every TLS
 * handshake, about one an hour. Without an answer Core ends the session for good, with
 * openvpn_external_pki_failed whatever the reason. A storage or a Keystore that fails for a moment says
 * nothing of the key: it is asked again shortly, twice. If it still fails, [code] names it instead, which a
 * recovery repairs.
 */
internal class OpenVpnPkiAnswers(private val sleep: (Long) -> Unit = Thread::sleep) {
    /** Why Core got no answer to its last request; null once it got one. */
    @Volatile
    private var refusal: String? = null

    /** Android no longer holds the key ([KEY_LOST]): only a renewal repairs it. */
    val keyLost: Boolean get() = refusal == KEY_LOST

    /** Never under a monitor: it waits up to [PAUSES_MS] in all, and the store adds nothing to that. Core waits too. */
    fun answer(read: () -> String?): String? {
        val pauses = PAUSES_MS.iterator()
        while (true) {
            try {
                return StoragePatience.atOnce(read).also { refusal = null }
            } catch (error: Exception) {
                val storage = error.transientStorageCode()
                if (storage == null || !pauses.hasNext()) {
                    refusal = storage ?: (error as? VpnNativeException)?.code
                    return null
                }
                sleep(pauses.next())
            }
        }
    }

    /** The cause of an error Core [reported]. */
    fun code(reported: String): String =
        refusal?.takeIf { reported == "openvpn_external_pki_failed" && startFailureIsTransient(it) } ?: reported

    companion object {
        const val KEY_LOST = "openvpn_identity_unavailable"
        private val PAUSES_MS = listOf(50L, 200L)
    }
}
