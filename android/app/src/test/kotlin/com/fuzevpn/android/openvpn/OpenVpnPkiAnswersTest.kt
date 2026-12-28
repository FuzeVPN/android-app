package com.fuzevpn.android.openvpn

import com.fuzevpn.android.SecureStorageException
import com.fuzevpn.android.StoragePatience
import com.fuzevpn.android.VpnNativeException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What Core gets for its certificate and its signatures; OpenVpnControllerWiringTest pins that both ask here. */
class OpenVpnPkiAnswersTest {
    private val pauses = mutableListOf<Long>()
    private val pki = OpenVpnPkiAnswers { pauses += it }
    private var asked = 0

    private fun busy() = SecureStorageException("secure_storage_read_failed", IllegalStateException("keystore busy"))

    /** Asks for a signature the Keystore refuses [times] times first. */
    private fun ask(times: Int, failure: () -> Exception = ::busy): String? {
        asked = 0
        return pki.answer { if (asked++ < times) throw failure() else "signature" }
    }

    // One refusal of the Keystore at a TLS renegotiation, about one an hour, ended the tunnel for good.
    @Test fun aKeystoreThatFailsForAMomentIsAskedAgain() {
        for (times in 0..2) {
            pauses.clear()
            assertEquals("signature", ask(times))
            assertEquals(times + 1, asked)
            assertEquals(times, pauses.size)
            assertEquals("openvpn_external_pki_failed", pki.code("openvpn_external_pki_failed"))
        }
        assertTrue("Core's thread waits too long: $pauses", pauses.sum() <= 500)
    }

    // The store has waits of its own for the rest of the app: Core never pays for both.
    @Test fun theWaitsOfTheStoreAreNotAddedToThese() {
        val store = StoragePatience({ true }) { throw AssertionError("the store waited $it ms") }
        assertNull(pki.answer { store.ask(StoragePatience.Access.READ) { throw busy() } })
        assertEquals(2, pauses.size)
    }

    // It keeps failing: Core ends the session with its own refusal, which the storage's code replaces. Any
    // other cause Core reports stays as it is.
    @Test fun aLastingFailureOfTheStorageNamesTheRefusalOfCore() {
        assertNull(ask(Int.MAX_VALUE))
        assertEquals(3, asked)
        assertFalse(pki.keyLost)
        assertEquals("secure_storage_read_failed", pki.code("openvpn_external_pki_failed"))
        assertEquals("tls_certificate_revoked", pki.code("tls_certificate_revoked"))
        // Answered since: the storage explains nothing any more.
        assertEquals("signature", ask(0))
        assertEquals("openvpn_external_pki_failed", pki.code("openvpn_external_pki_failed"))
    }

    @Test fun aLostKeyIsToldApartAndNeverAskedAgain() {
        assertNull(ask(Int.MAX_VALUE) { VpnNativeException(OpenVpnPkiAnswers.KEY_LOST) })
        assertEquals(1, asked)
        assertTrue(pki.keyLost)
        assertEquals("openvpn_external_pki_failed", pki.code("openvpn_external_pki_failed"))
    }

    // The storage's own key gone, a corrupt or an absent value, a request that is not served: final, as before.
    @Test fun whatNoLaterAnswerRepairsStaysFinal() {
        for (failure in listOf(SecureStorageException("secure_storage_read_failed", keyMissing = true),
            SecureStorageException("secure_storage_corrupt"))) {
            assertNull(ask(Int.MAX_VALUE) { failure })
            assertEquals(1, asked)
            assertFalse(pki.keyLost)
            assertEquals("openvpn_external_pki_failed", pki.code("openvpn_external_pki_failed"))
        }
        assertNull(pki.answer { null })
        assertEquals("openvpn_external_pki_failed", pki.code("openvpn_external_pki_failed"))
        assertTrue(pauses.isEmpty())
    }
}
