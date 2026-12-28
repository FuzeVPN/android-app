package com.fuzevpn.android

import android.security.KeyStoreException
import android.security.NamedKeyStoreException
import android.security.keystore.KeyPermanentlyInvalidatedException
import java.security.InvalidKeyException
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The real store over a synthetic Keystore whose key is still listed but refuses to serve. The app must stop
 * saying « try again » once the key is lost for good, and never drop a key that may serve again.
 */
class StorageKeyTest {
    private val keystore = Keystore()
    private val encrypted = WireGuardWorkerFixture.Preferences()
    private var privacy = WireGuardWorkerFixture.Preferences()
    private var process = "process-1"

    /** The app is killed, then opened again: what the disk refused is gone. */
    private fun restart(next: String) { process = next; privacy = privacy.reopen() }

    private fun store() = SecureKeystoreStore(encrypted, privacy, StorageKey(privacy, keystore::get, keystore::renew,
        keystore::works, keystore::use, { (it as? Named)?.lost }, process))

    private val app = store().apply { write(SCOPE, SESSION, "session") }

    private fun failure(store: SecureKeystoreStore) = assertThrows(SecureStorageException::class.java) {
        store.read(SCOPE, SESSION, removeCorrupt = false)
    }.also { assertEquals("secure_storage_read_failed", it.code) }

    private fun assertStillPassing(case: String, store: SecureKeystoreStore) {
        repeat(3) {
            val failure = failure(store)
            assertFalse(case, failure.keyMissing)
            assertTrue(case, failure.isTransientStorageFailure())
            // A write asks for the same key: it must not take the place of one that may serve again.
            assertEquals(case, "secure_storage_write_failed",
                assertThrows(SecureStorageException::class.java) { store.write(SCOPE, "other", "value") }.code)
        }
        assertEquals(case, 0, keystore.renewals)
    }

    private fun assertLostThenReplaced(case: String, store: SecureKeystoreStore) {
        assertTrue(case, failure(store).keyMissing)
        assertFalse(case, failure(store).isTransientStorageFailure())
        // The VPN consent is asked again instead of blocking every connection.
        assertFalse(case, VpnDisclosurePolicy.acceptedRecord { store.read(SCOPE, SESSION, removeCorrupt = false) })
        assertEquals("$case: a read replaces nothing", 0, keystore.renewals)
        // Signed in again.
        store.write(SCOPE, SESSION, "session-2")
        store.write(SCOPE, "other", "value")
        assertEquals(case, 1, keystore.renewals)
        assertEquals(case, "session-2", store.read(SCOPE, SESSION))
    }

    // Android refuses such a key when it is asked for, or only when it is used.
    @Test fun aKeyThatAndroidSaysIsLostIsReplacedByTheNextWrite() {
        for (whenUsed in listOf(false, true)) {
            val case = if (whenUsed) "when used" else "when asked for"
            val test = StorageKeyTest()
            test.keystore.damage(whenUsed) { refused(Named(lost = true)) }
            test.assertLostThenReplaced(case, test.app)
        }
    }

    // Before Android 13 nothing tells a damaged key from a busy one: the same finding after a restart does.
    @Test fun withoutTheWordOfAndroidOnlyALaterProcessProvesTheLoss() {
        for (whenUsed in listOf(false, true)) {
            val case = if (whenUsed) "when used" else "when asked for"
            val test = StorageKeyTest()
            test.keystore.damage(whenUsed) { refused(null) }
            test.assertStillPassing("$case, first process", test.app)
            test.assertStillPassing("$case, another store of that process", test.store())
            test.restart("process-2")
            test.assertLostThenReplaced("$case, second process", test.store())
        }
    }

    @Test fun anyDoubtKeepsTheKeyAndItsValues() {
        val doubts = mapOf<String, StorageKeyTest.() -> Unit>(
            "Android says the failure passes" to { keystore.damage { refused(Named(lost = false)) } },
            "the whole Keystore is down" to { keystore.damage { refused(null) }; keystore.down = true },
            "the whole Keystore is down, whatever Android names" to {
                keystore.damage { refused(Named(lost = true)) }; keystore.down = true },
            "an error that does not name the key" to { keystore.damage { ProviderException("busy") } },
            "no evidence could be saved" to { keystore.damage { refused(null) }; privacy.full = true },
        )
        for ((case, doubt) in doubts) {
            val test = StorageKeyTest()
            test.doubt()
            for (number in 1..3) {
                val full = test.privacy.full
                test.restart("process-$number")
                test.privacy.full = full
                test.assertStillPassing("$case, process $number", test.store())
            }
            test.keystore.repair()
            assertEquals(case, "session", test.store().read(SCOPE, SESSION))
        }
    }

    @Test fun aKeyThatServesAgainStartsTheProofOver() {
        keystore.damage { refused(null) }
        assertStillPassing("first process", app)
        keystore.repair()
        restart("process-2")
        assertEquals("session", store().read(SCOPE, SESSION))
        keystore.damage { refused(null) }
        assertStillPassing("damaged again", store())
        restart("process-3")
        assertLostThenReplaced("damaged since the last process", store())
    }

    // The disk refuses to forget the finding at the first success: any later one makes it forget.
    @Test fun aSuccessVoidsAFindingThatTheDiskWasSlowToForget() {
        for (roomBeforeTheEnd in listOf(true, false)) {
            val test = StorageKeyTest()
            test.keystore.damage { refused(null) }
            test.assertStillPassing("first process", test.app)
            test.keystore.repair()
            test.privacy.full = true
            repeat(3) { assertEquals("session", test.app.read(SCOPE, SESSION)) }
            // A failure meanwhile starts a new finding, not a second one.
            test.keystore.damage { refused(null) }
            test.assertStillPassing("damaged again, no room", test.app)
            test.keystore.repair()
            assertEquals("session", test.app.read(SCOPE, SESSION))
            if (!roomBeforeTheEnd) test.restart("process-2")
            test.privacy.full = false
            assertEquals("session", test.store().read(SCOPE, SESSION))
            test.restart("process-3")
            test.keystore.damage { refused(null) }
            test.assertStillPassing("one finding since a success, room before the end: $roomBeforeTheEnd", test.store())
        }
    }

    // The failure and its proof are two tries: a key that serves at the second one is not lost.
    @Test fun aKeyThatServesAtTheSecondTryIsNotLost() {
        for (lost in listOf(null, true)) {
            val test = StorageKeyTest()
            test.keystore.damage { refused(lost?.let(::Named)).also { test.keystore.repair() } }
            assertFalse(failure(test.app).keyMissing)
            assertEquals("session", test.app.read(SCOPE, SESSION))
            assertEquals(0, test.keystore.renewals)
        }
    }

    // It has served all the same: what an earlier process found against it is void, also when this one ends there.
    @Test fun aSecondTryThatServesVoidsAnEarlierFinding() {
        keystore.damage { refused(null) }
        assertStillPassing("first process", app)
        restart("process-2")
        keystore.damage { refused(null).also { keystore.repair() } }
        assertFalse(failure(store()).keyMissing)
        restart("process-3")
        keystore.damage { refused(null) }
        assertStillPassing("one finding since it served", store())
    }

    // The trial takes time, and a Keystore busy until then serves the trial key: the key it refused before serves
    // again too. Two such moments in a row, without any other success, are no loss.
    @Test fun aKeyThatServesAgainAfterTheTrialIsNotLost() {
        for (lost in listOf(null, true)) {
            val test = StorageKeyTest()
            for (number in 1..3) {
                val case = "lost=$lost, process $number"
                test.restart("process-$number")
                test.keystore.damage { refused(lost?.let(::Named)) }
                test.keystore.onTrial = { test.keystore.repair() }
                assertFalse(case, failure(test.store()).keyMissing)
            }
            test.restart("process-4")
            test.keystore.damage { refused(lost?.let(::Named)) }
            test.keystore.onTrial = { test.keystore.repair() }
            // A write goes on with the key in place.
            test.store().write(SCOPE, "other", "value")
            assertEquals(0, test.keystore.renewals)
            assertEquals("session", test.store().read(SCOPE, SESSION))
        }
    }

    // Google sign-in, OpenVPN and the bridge each have their store: one replacement serves them all.
    @Test fun anotherStoreOfTheProcessTakesTheNewKeyInsteadOfReplacingItAgain() {
        val other = store()
        keystore.damage(whenUsed = true) { refused(Named(lost = true)) }
        assertTrue(failure(other).keyMissing)
        app.write(SCOPE, SESSION, "session-2")
        other.write(SCOPE, "other", "value")
        assertEquals(1, keystore.renewals)
        assertEquals("session-2", other.read(SCOPE, SESSION))
        assertEquals("value", app.read(SCOPE, "other"))
    }

    @Test fun aKeyReplacedWhileAnotherStoreProvedTheLossIsKept() {
        keystore.damage { refused(Named(lost = true)) }
        keystore.onTrial = { app.write(SCOPE, SESSION, "session-2") }
        store().write(SCOPE, "other", "value")
        assertEquals(1, keystore.renewals)
        assertEquals("session-2", app.read(SCOPE, SESSION))
    }

    @Test fun aReplacementThatFailsIsTriedAgainByTheNextWrite() {
        keystore.damage { refused(Named(lost = true)) }
        keystore.refuseRenewal = true
        assertThrows(SecureStorageException::class.java) { app.write(SCOPE, SESSION, "session-2") }
        assertTrue(failure(app).keyMissing)
        keystore.refuseRenewal = false
        app.write(SCOPE, SESSION, "session-2")
        assertEquals("session-2", app.read(SCOPE, SESSION))
        assertEquals(1, keystore.renewals)
    }

    // The loss was proven, but the key serves again when the next write is refused: it is tried once more, never replaced.
    @Test fun aKeyThatServesAgainAfterItsLossWasProvenIsKept() {
        keystore.damage { refused(Named(lost = true)) }
        assertTrue(failure(app).keyMissing)
        keystore.damage { refused(null).also { keystore.repair() } }
        app.write(SCOPE, "other", "value")
        assertEquals(0, keystore.renewals)
        assertEquals("session", app.read(SCOPE, SESSION))
    }

    // The app reads dozens of records at its start: a throwaway key is not made for each of them.
    @Test fun oneTrialIsEnoughForAProcess() {
        for (lost in listOf(null, true)) {
            val test = StorageKeyTest()
            test.keystore.damage { refused(lost?.let(::Named)) }
            repeat(20) { failure(test.app) }
            assertEquals("lost=$lost", 1, test.keystore.trials)
        }
    }

    @Test fun anErrorThatAndroidDoesNotNameSaysNothing() {
        for (error in listOf(UnrecoverableKeyException(), InvalidKeyException(), ProviderException())) {
            assertNull(keyLossStatement(error))
        }
    }

    // The codes that Android 13 and later put on a Keystore failure: only two say that the key itself is lost.
    @Test fun onlyTheCodesOfALostKeySayThatItIsLost() {
        fun said(code: Int, passing: Boolean = false, sdk: Int = 33) = keyLossStatement(NamedKeyStoreException(code, passing), sdk)
        for (code in listOf(KeyStoreException.ERROR_KEY_CORRUPTED, KeyStoreException.ERROR_KEY_DOES_NOT_EXIST)) {
            assertEquals("$code", true, said(code))
            assertEquals("$code, but it passes", false, said(code, passing = true))
            assertNull("$code before Android 13", said(code, sdk = 32))
        }
        for (code in listOf(KeyStoreException.ERROR_OTHER, KeyStoreException.ERROR_INTERNAL_SYSTEM_ERROR,
            KeyStoreException.ERROR_KEYSTORE_FAILURE, KeyStoreException.ERROR_KEYMINT_FAILURE)) {
            assertNull("$code", said(code))
            assertEquals("$code, passing", false, said(code, passing = true))
        }
        assertEquals(true, keyLossStatement(KeyPermanentlyInvalidatedException(), sdk = 26))
    }

    /** What a cause of the failure says, as android.security.KeyStoreException does from Android 13 on. */
    private class Named(val lost: Boolean) : Exception()

    /** Keys as Android gives them: a damaged one is refused when it is asked for, or when it is used. */
    private class Keystore {
        private var key: SecretKey = newKey()
        private var refusal: (() -> Exception)? = null
        private var whenUsed = false
        var down = false
        var refuseRenewal = false
        var renewals = 0
        var trials = 0
        var onTrial: (() -> Unit)? = null

        fun damage(whenUsed: Boolean = false, refusal: () -> Exception) {
            this.whenUsed = whenUsed
            this.refusal = refusal
        }

        fun repair() { refusal = null; down = false }

        @Suppress("UNUSED_PARAMETER")
        fun get(createIfAbsent: Boolean): SecretKey {
            val refusal = refusal ?: return key
            if (whenUsed) return RefusedKey(refusal)
            throw refusal()
        }

        fun use(key: SecretKey) { Cipher.getInstance("AES/GCM/NoPadding").init(Cipher.ENCRYPT_MODE, key) }

        fun works(): Boolean {
            trials++
            onTrial?.also { onTrial = null }?.invoke()
            return !down
        }

        fun renew(): SecretKey {
            if (refuseRenewal) throw ProviderException("refused")
            renewals++
            refusal = null
            return newKey().also { key = it }
        }

        private fun newKey() = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    }

    /** Refused by Cipher.init, which reports what the provider throws for that key. */
    private class RefusedKey(private val refusal: () -> Exception) : SecretKey {
        override fun getAlgorithm() = "AES"
        override fun getFormat() = "RAW"
        override fun getEncoded(): ByteArray = throw refusal()
    }

    private companion object {
        const val SCOPE = "global"
        const val SESSION = "fuzevpn.session.active_user"
        fun refused(statement: Named?) = UnrecoverableKeyException("refused").apply { if (statement != null) initCause(statement) }
    }
}
