package com.fuzevpn.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class VerificationNeededStorageTest {
    private val slot = SecureStorageKeyPolicy.verificationNeeded("user-a")
    private val legacy = SecureStorageKeyPolicy.legacyVerificationNeeded("user-a")

    @Test fun writesTheAccountSlotAndDeletesTheFormerOneInOneCommit() {
        val memory = Memory()
        memory.values[legacy] = "true"
        memory.storage().write("user-a", false)
        assertEquals(mapOf(slot to "false"), memory.values)
        assertEquals(listOf(mapOf(slot to "false") to setOf(legacy)), memory.updates)
        assertEquals(false, memory.storage().read("user-a"))
        assertNull(memory.storage().read("user-b"))
    }

    @Test fun aFormerFlagMovesOnItsFirstReadAndIsNeverReadAgain() {
        for (value in listOf("true", "false")) {
            val memory = Memory()
            memory.values[legacy] = value
            assertEquals(value.toBoolean(), memory.storage().read("user-a"))
            assertEquals(mapOf(slot to value), memory.values)
            assertEquals(listOf(mapOf(slot to value) to setOf(legacy)), memory.updates)
            memory.reads.clear()
            assertEquals(value.toBoolean(), memory.storage().read("user-a"))
            assertEquals(listOf(slot), memory.reads)
        }
    }

    @Test fun theAccountSlotWinsOverAFormerFlag() {
        val memory = Memory()
        memory.values[slot] = "false"
        memory.values[legacy] = "true"
        assertEquals(false, memory.storage().read("user-a"))
        assertEquals(listOf(slot), memory.reads)
        assertTrue(memory.updates.isEmpty())
        // The flag settled, the former slots go.
        assertEquals(mapOf(slot to "false"), memory.values)
        memory.storage().write("user-a", true)
        assertEquals(mapOf(slot to "true"), memory.values)
    }

    @Test fun anUnrecognizedFormerFlagIsCorruptAndDeleted() {
        val memory = Memory()
        memory.values[legacy] = "yes"
        val error = assertThrows(SecureStorageException::class.java) { memory.storage().read("user-a") }
        assertEquals("secure_storage_corrupt", error.code)
        assertTrue(memory.values.isEmpty())
        assertNull(memory.storage().read("user-a"))
    }

    @Test fun anUnrecognizedAccountFlagIsCorruptAndKept() {
        val memory = Memory()
        memory.values[slot] = "TRUE"
        val error = assertThrows(SecureStorageException::class.java) { memory.storage().read("user-a") }
        assertEquals("secure_storage_corrupt", error.code)
        assertEquals(mapOf(slot to "TRUE"), memory.values)
    }

    @Test fun aFailedMoveStillAnswersAndIsRetried() {
        val memory = Memory()
        memory.values[legacy] = "true"
        memory.failUpdates = true
        assertEquals(true, memory.storage().read("user-a"))
        assertEquals(mapOf(legacy to "true"), memory.values)
        memory.failUpdates = false
        assertEquals(true, memory.storage().read("user-a"))
        assertEquals(mapOf(slot to "true"), memory.values)
    }

    // The bridge moves a former flag only while the session admits writes: a refused move writes
    // nothing, leaves the former slot to the purge, and the value read still answers.
    @Test fun aRefusedMoveWritesNothingAndStillAnswers() {
        val memory = Memory()
        memory.values[legacy] = "true"
        assertEquals(true, memory.storage().read("user-a") { throw VpnNativeException("session_operation_cancelled") })
        assertEquals(mapOf(legacy to "true"), memory.values)
        assertTrue(memory.updates.isEmpty())
        assertEquals(0, memory.formerDeletes)
    }

    // A flag written between the read of the former slot and its move stands: only the former slot leaves.
    @Test fun aFlagWrittenBeforeTheMoveStands() {
        val memory = Memory()
        memory.values[legacy] = "true"
        val storage = memory.storage()
        assertEquals(true, storage.read("user-a") { move -> storage.write("user-a", false); move() })
        assertEquals(mapOf(slot to "false"), memory.values)
        assertEquals(mapOf<SecureStorageSlot, String>() to setOf(legacy), memory.updates.last())
    }

    // No account signed in: no flag to keep, and every former slot leaves, once per process.
    @Test fun withoutAnAccountEveryFormerSlotLeaves() {
        val memory = Memory()
        memory.values[legacy] = "true"
        memory.values[SecureStorageKeyPolicy.legacyVerificationNeeded("user-b")] = "false"
        val storage = memory.storage()
        storage.deleteFormerSlots()
        storage.deleteFormerSlots()
        assertTrue(memory.values.isEmpty())
        assertEquals(1, memory.formerDeletes)
    }

    @Test fun aFailedWriteIsReported() {
        val memory = Memory()
        memory.failUpdates = true
        val error = assertThrows(SecureStorageException::class.java) { memory.storage().write("user-a", true) }
        assertEquals("secure_storage_write_failed", error.code)
        assertTrue(memory.values.isEmpty())
    }

    // Only the active account's session is stored, and a new sign-in writes its own flag: once the
    // flag asked for is settled, the former slots of every other account go, once per process.
    @Test fun otherAccountsFormerSlotsGoOnceTheFlagAskedForIsSettled() {
        val memory = Memory()
        val otherLegacy = SecureStorageKeyPolicy.legacyVerificationNeeded("user-b")
        memory.values[legacy] = "true"
        memory.values[otherLegacy] = "false"
        val storage = memory.storage()
        assertEquals(true, storage.read("user-a"))
        assertEquals(mapOf(slot to "true"), memory.values)
        assertEquals(1, memory.formerDeletes)
        assertEquals(true, storage.read("user-a"))
        storage.write("user-a", false)
        assertEquals(1, memory.formerDeletes)
        // A fresh process with no flag stored for the account asked for: nothing of it to lose.
        memory.values[otherLegacy] = "false"
        assertNull(memory.storage().read("user-c"))
        assertEquals(mapOf(slot to "false"), memory.values)
        assertEquals(2, memory.formerDeletes)
    }

    @Test fun otherAccountsFormerSlotsStayWhileTheFlagAskedForCannotMove() {
        val memory = Memory()
        val otherLegacy = SecureStorageKeyPolicy.legacyVerificationNeeded("user-b")
        memory.values[legacy] = "true"
        memory.values[otherLegacy] = "false"
        memory.failUpdates = true
        val storage = memory.storage()
        assertEquals(true, storage.read("user-a"))
        assertEquals(0, memory.formerDeletes)
        memory.failUpdates = false
        memory.failFormerDeletes = true
        assertEquals(true, storage.read("user-a"))
        assertEquals(mapOf(slot to "true", otherLegacy to "false"), memory.values)
        memory.failFormerDeletes = false
        assertEquals(true, storage.read("user-a"))
        assertEquals(mapOf(slot to "true"), memory.values)
        assertEquals(1, memory.formerDeletes)
    }

    @Test fun invalidIdentifiersDoNotTouchStorage() {
        val memory = Memory()
        for (account in listOf("user/a", "user a", "invité")) {
            assertEquals("invalid_account_id",
                assertThrows(VpnNativeException::class.java) { memory.storage().read(account) }.code)
            assertEquals("invalid_account_id",
                assertThrows(VpnNativeException::class.java) { memory.storage().write(account, true) }.code)
        }
        assertTrue(memory.reads.isEmpty())
        assertTrue(memory.updates.isEmpty())
    }

    private class Memory {
        val values = mutableMapOf<SecureStorageSlot, String>()
        val reads = mutableListOf<SecureStorageSlot>()
        val updates = mutableListOf<Pair<Map<SecureStorageSlot, String>, Set<SecureStorageSlot>>>()
        var failUpdates = false
        var failFormerDeletes = false
        var formerDeletes = 0
        fun storage() = VerificationNeededStorage(readSlot = { reads.add(it); values[it] }, update = { added, deleted ->
            if (failUpdates) throw SecureStorageException("secure_storage_write_failed")
            updates.add(added to deleted)
            values.putAll(added)
            deleted.forEach(values::remove)
        }, deleteFormer = {
            if (failFormerDeletes) throw SecureStorageException("secure_storage_write_failed")
            formerDeletes++
            values.keys.removeAll {
                it.scope == SecureKeystoreStore.GLOBAL_SCOPE &&
                    it.key.startsWith(SecureStorageKeyPolicy.legacyVerificationNeededPrefix())
            }
        })
    }
}
