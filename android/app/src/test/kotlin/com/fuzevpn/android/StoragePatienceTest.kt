package com.fuzevpn.android

import com.fuzevpn.android.StoragePatience.Access
import java.security.UnrecoverableKeyException
import java.util.Base64
import javax.crypto.KeyGenerator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class StoragePatienceTest {
    private val waits = mutableListOf<Long>()
    private var mainThread = false
    private var now = 5_000_000L
    private val patience = StoragePatience({ !mainThread }, { now }) { waits += it }

    /** Answers with the next of these: an error thrown, anything else returned. The last one stays. */
    private class Answers(private vararg val answers: Any?) : () -> Any? {
        var asked = 0
        override fun invoke(): Any? = answers[minOf(asked++, answers.lastIndex)].also { if (it is Exception) throw it }
    }

    private fun refused(code: String = "secure_storage_read_failed", keyMissing: Boolean = false) =
        SecureStorageException(code, keyMissing = keyMissing)

    private fun assertThrown(expected: Exception, access: Access, answers: Answers) =
        assertTrue(expected === assertThrows(Exception::class.java) { patience.ask(access, answers) })

    @Test fun oneRefusalIsAskedAgainAndNeverTold() {
        for ((access, code) in mapOf(Access.READ to "secure_storage_read_failed", Access.WRITE to "secure_storage_write_failed",
            Access.ERASE to "secure_storage_write_failed")) {
            waits.clear()
            assertEquals("stored", patience.ask(access, Answers(refused(code), "stored")))
            // The refusal may come wrapped in the code of what needed the value.
            assertEquals("stored", patience.ask(access, Answers(VpnNativeException("openvpn_identity_unavailable", refused(code)), "stored")))
            assertEquals(listOf(150L, 150L), waits)
        }
    }

    @Test fun whatWaitingCannotRepairIsToldAtOnce() {
        for (final in listOf(refused("secure_storage_corrupt"), refused(keyMissing = true),
            VpnNativeException("openvpn_identity_unavailable"), IllegalArgumentException("invalid_storage_key"))) {
            val answers = Answers(final)
            assertThrown(final, Access.READ, answers)
            assertEquals(1, answers.asked)
        }
        assertTrue(waits.isEmpty())
    }

    // A storage that stays refused is told once these waits are over, and the caller's own pauses go on from
    // there: the next accesses add none, or a restore that makes twenty of them would last half a minute more.
    @Test fun anOutageCostsItsWaitsOnlyOnceUntilTheStorageServesAgain() {
        val outage = refused()
        val lasting = Answers(outage)
        assertThrown(outage, Access.READ, lasting)
        assertEquals(StoragePatience.PAUSES_MS, waits)
        assertEquals(4, lasting.asked)
        repeat(20) { assertThrown(outage, Access.READ, Answers(outage)) }
        assertEquals(StoragePatience.PAUSES_MS, waits)
        // Nothing stored there: neither the key nor the disk was asked.
        assertNull(patience.ask(Access.READ, Answers(null)))
        assertThrown(outage, Access.READ, Answers(outage))
        assertEquals(StoragePatience.PAUSES_MS, waits)
        // An erasure needs no key: it says nothing of the reads, nor they of it.
        val full = refused("secure_storage_write_failed")
        assertEquals("erased", patience.ask(Access.ERASE, Answers(full, "erased")))
        assertThrown(outage, Access.READ, Answers(outage))
        assertEquals(StoragePatience.PAUSES_MS + 150L, waits)
        // Served again, the next refusal is a passing one once more.
        assertEquals("stored", patience.ask(Access.READ, Answers("stored")))
        assertEquals("stored", patience.ask(Access.READ, Answers(outage, "stored")))
        assertEquals(StoragePatience.PAUSES_MS + 150L + 150L, waits)
    }

    // Nothing may have been asked since an outage that ended: its last refusal says nothing of the next one, later, which
    // was final all the same. Up to then, each refusal says that the outage goes on.
    @Test fun anOutageIsOverSomeTimeAfterItsLastRefusal() {
        val full = refused("secure_storage_write_failed")
        assertThrown(full, Access.WRITE, Answers(full))
        assertEquals(StoragePatience.PAUSES_MS, waits)
        waits.clear()
        repeat(5) {
            now += StoragePatience.OUTAGE_MS - 1
            assertThrown(full, Access.WRITE, Answers(full, "stored"))
        }
        assertTrue("$waits", waits.isEmpty())
        now += StoragePatience.OUTAGE_MS
        assertEquals("stored", patience.ask(Access.WRITE, Answers(full, "stored")))
        assertEquals(StoragePatience.PAUSES_MS.take(1), waits)
        // The same length as for the accesses that Flutter asks (lib/core/storage_retry.dart).
        assertEquals(10_000L, StoragePatience.OUTAGE_MS)
    }

    // The Keystore can refuse one key and serve another: neither says anything of the other.
    @Test fun anOutageOfOneKeyIsItsOwn() {
        val outage = refused()
        val damaged = { patience.ask(Access.READ, "identity", Answers(outage)) }
        assertTrue(outage === assertThrows(Exception::class.java) { damaged() })
        assertEquals(StoragePatience.PAUSES_MS, waits)
        assertEquals("stored", patience.ask(Access.READ, Answers("stored")))
        assertTrue(outage === assertThrows(Exception::class.java) { damaged() })
        assertEquals("the store served, not that key", StoragePatience.PAUSES_MS, waits)
        waits.clear()
        assertEquals("stored", patience.ask(Access.READ, Answers(outage, "stored")))
        assertEquals("other", patience.ask(Access.READ, "other identity", Answers(outage, "other")))
        assertEquals(listOf(150L, 150L), waits)
    }

    // A recovery pauses longer than an outage is remembered: a try that follows a refusal waits for nothing, on whatever
    // thread it goes on, and the others wait as before.
    @Test fun aTryAfterARefusalNeverWaits() = runBlocking {
        val outage = refused()
        for (refusedBefore in listOf(true, false)) {
            waits.clear()
            StoragePatience.afterRefusal(refusedBefore) {
                withContext(Dispatchers.Default) {
                    val answer = runCatching { patience.ask(Access.READ, Answers(outage, "stored")) }
                    assertEquals(if (refusedBefore) Result.failure(outage) else Result.success<Any?>("stored"), answer)
                    assertEquals(if (refusedBefore) emptyList() else listOf(150L), waits)
                    // The storage answers again: a refusal alone is asked again as anywhere else, but for what still fails.
                    waits.clear()
                    assertEquals("stored", patience.ask(Access.READ, Answers("stored")))
                    assertEquals("stored", patience.ask(Access.READ, Answers(outage, "stored")))
                    assertEquals(listOf(150L), waits)
                    runCatching { patience.ask(Access.WRITE, Answers(outage, "stored")) }
                    assertEquals(if (refusedBefore) listOf(150L) else listOf(150L, 150L), waits)
                }
            }
        }
        waits.clear()
        assertEquals("stored", patience.ask(Access.READ, Answers(outage, "stored")))
        assertEquals("it ends with that try", listOf(150L), waits)
    }

    @Test fun theMainThreadIsNeverHeld() {
        mainThread = true
        val outage = refused()
        assertThrown(outage, Access.READ, Answers(outage, "stored"))
        assertTrue(waits.isEmpty())
        // Its refusal alone proves no outage: another thread still waits.
        mainThread = false
        assertEquals("stored", patience.ask(Access.READ, Answers(outage, "stored")))
        assertEquals(listOf(150L), waits)
    }

    // The render of the tile, or the time between two tunnels: nothing waits there, whatever is asked inside.
    @Test fun whatIsAskedAtOnceNeverWaits() {
        val outage = refused()
        StoragePatience.atOnce {
            assertThrown(outage, Access.READ, Answers(outage, "stored"))
            StoragePatience.atOnce { assertThrown(outage, Access.READ, Answers(outage, "stored")) }
            assertThrown(outage, Access.READ, Answers(outage, "stored"))
        }
        assertThrows(IllegalStateException::class.java) { StoragePatience.atOnce { error("ended") } }
        assertTrue(waits.isEmpty())
        // It proves no outage, and ends with its caller.
        assertEquals("stored", patience.ask(Access.READ, Answers(outage, "stored")))
        assertEquals(listOf(150L), waits)
    }

    // The store as it asks its key: refused once, it answers all the same. Another thread may use it during the wait,
    // even when several accesses hold together: all of them start again after it.
    @Test fun theStoreWaitsForItsKeyWithoutHoldingAnyoneElse() {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        var refusals = 0
        lateinit var store: SecureKeystoreStore
        val preferences = WireGuardWorkerFixture.Preferences()
        store = SecureKeystoreStore(preferences, preferences, StorageKey(preferences, {
            if (refusals > 0) { refusals--; throw UnrecoverableKeyException("busy") }
            key
        }, { key }, { false }, { }), StoragePatience({ true }) {
            assertFalse("held during the wait", Thread.holdsLock(store))
            waits += it
        })
        fun <T> refusedOnce(action: () -> T): T {
            refusals = 1
            waits.clear()
            return action().also { assertEquals(listOf(150L), waits); assertEquals(0, refusals) }
        }
        refusedOnce { store.write("global", "first", "1") }
        assertEquals("1", refusedOnce { store.read("global", "first") })
        refusedOnce { store.updateSlotsAtomically(mapOf(SecureStorageSlot("global", "second") to "2")) }
        var tries = 0
        waits.clear()
        val both = store.together(Access.READ) {
            tries++
            assertTrue("not alone", Thread.holdsLock(store))
            val first = store.read("global", "first")
            if (tries == 1) refusals = 1
            "$first ${store.read("global", "second")}"
        }
        assertEquals("1 2", both)
        assertEquals("read again as one", 2, tries)
        assertEquals(listOf(150L), waits)
    }

    // Each way the app writes to its store or erases from it, refused once by the disk.
    @Test fun everyChangeOfTheStoreIsAskedAgain() {
        val amnezia = SecureStorageKeyPolicy.amneziaPrivateKey("account")
        val changes = mapOf<String, (SecureKeystoreStore) -> Unit>(
            "write" to { it.write("global", "two", "2"); assertEquals("2", it.read("global", "two")) },
            // Refused by the disk, that key stays in memory: asked again, it is not taken for the key of another creator.
            "an AmneziaWG key" to { it.write(amnezia.scope, amnezia.key, "key"); assertEquals("key", it.read(amnezia.scope, amnezia.key)) },
            "writeAtomically" to { it.writeAtomically("global", mapOf("two" to "2")) },
            "updateAtomically" to { it.updateAtomically("global", mapOf("two" to "2"), setOf("one")) },
            "updateSlotsAtomically" to { it.updateSlotsAtomically(mapOf(amnezia to "key")) },
            "a change under a lock of its caller" to { it.patiently(Access.WRITE) { it.write("global", "two", "2") } },
            "delete" to { it.delete("global", "one") },
            "deleteAtomically" to { it.deleteAtomically("global", setOf("one")) },
            "deleteScope" to { it.deleteScope("global") },
            "deleteByKeyPrefix" to { it.deleteByKeyPrefix("global", "on") },
            "clearAmneziaIdentity" to { it.clearAmneziaIdentity("account") },
            "clearSessionMaterial" to { it.clearSessionMaterial() },
            "diagnostics refused" to { it.writeAutomaticDiagnosticsConsent(null); assertFalse(it.readAutomaticDiagnosticsConsent("account")) },
            "diagnostics accepted" to { it.writeAutomaticDiagnosticsConsent("account"); assertTrue(it.readAutomaticDiagnosticsConsent("account")) },
        )
        val ended = changes.mapValues { (_, make) ->
            val file = WireGuardWorkerFixture.Preferences()
            val privacy = WireGuardWorkerFixture.Preferences()
            waits.clear()
            val store = store(file, privacy) { waits += it; file.full = false; privacy.full = false }
            store.write("global", "one", "1")
            file.full = true
            privacy.full = true
            runCatching { make(store); assertEquals(StoragePatience.PAUSES_MS.take(1), waits) }.exceptionOrNull()
        }.filterValues { it != null }
        assertTrue("ended by one refusal: $ended", ended.isEmpty())
    }

    // Read under a lock of its own, which holds no wait, that consent is asked again too.
    @Test fun aConsentTheKeystoreRefusesForAMomentIsReadAgain() {
        var refusals = 0
        val file = WireGuardWorkerFixture.Preferences()
        val store = store(file, file, { if (refusals-- > 0) throw UnrecoverableKeyException("busy") }) { waits += it }
        store.writeAutomaticDiagnosticsConsent("account")
        refusals = 1
        assertTrue(store.readAutomaticDiagnosticsConsent("account"))
        assertEquals(StoragePatience.PAUSES_MS.take(1), waits)
    }

    // A corrupt value that the disk refuses to erase is told as corrupt, not as « try again ».
    @Test fun aCorruptValueTheDiskKeepsIsStillCorrupt() {
        val file = WireGuardWorkerFixture.Preferences()
        val store = store(file, file) { waits += it }
        store.write("global", "one", "1")
        file.edit().putString(file.all.keys.single(), Base64.getEncoder().encodeToString(ByteArray(40))).commit()
        file.full = true
        val failure = assertThrows(SecureStorageException::class.java) { store.read("global", "one") }
        assertEquals("secure_storage_corrupt", failure.code)
        assertTrue("$waits", waits.isEmpty())
    }

    private fun store(file: WireGuardWorkerFixture.Preferences, privacy: WireGuardWorkerFixture.Preferences,
        keystore: () -> Unit = { }, wait: (Long) -> Unit): SecureKeystoreStore {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        return SecureKeystoreStore(file, privacy, StorageKey(privacy, { keystore(); key }, { key }, { false }, { }), StoragePatience({ true }, wait = wait))
    }

    @Test fun aCancelledCallKeepsItsInterruptionAndTellsTheRefusal() {
        val outage = refused()
        val interrupted = StoragePatience({ true }) { throw InterruptedException() }
        assertTrue(outage === assertThrows(Exception::class.java) { interrupted.ask(Access.WRITE, Answers(outage, "stored")) })
        assertTrue(Thread.interrupted())
        assertFalse(Thread.currentThread().isInterrupted)
    }
}
