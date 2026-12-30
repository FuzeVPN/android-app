package com.fuzevpn.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class SystemVpnResumeTest {
    private val now = Instant.parse("2026-09-09T12:00:00Z")
    private val identity = "a".repeat(64)
    private val otherIdentity = "b".repeat(64)

    @Test fun rejectsMalformedRecordAndDoesNotTreatItAsMissing() {
        val registry = registryWithRaw("{bad")
        val error = assertThrows(SystemVpnResumeException::class.java) { registry.snapshot() }
        assertEquals("system_vpn_resume_corrupt", error.code)
        assertNull(SystemVpnResumeRecord.decode("{}"))
        assertNull(validateSystemVpnSessionPayload("{}", now))
    }

    @Test fun aLateReadCannotEraseAWriteFailureOrUndoDisarming() {
        val raw = registry().arm(profile(), session(), identity).encode()
        val display = ResumeDisplay {}
        display.noteDurable(raw)
        assertTrue(display.current.armed)
        var reads = 0
        val delayed = SystemVpnResumeRegistry(readRaw = {
            if (++reads == 1) {
                display.noteDurable(null)
                display.writeFailed(SecureStorageException("secure_storage_write_failed"))
            }
            raw
        }, writeRaw = { error("read only") })

        repeat(2) { display.refresh(delayed, tunnelUp = false) }
        assertEquals(1, reads)
        assertEquals(ResumeState.BLOCKED, display.current.state)
        assertEquals("secure_storage_write_failed", display.current.error)
        assertFalse(display.current.armed)
        display.noteDurable(raw)
        display.refresh(delayed, tunnelUp = false)
        assertEquals(2, reads)
        assertEquals(ResumeState.READY, display.current.state)
        assertNull(display.current.error)
        assertTrue(display.current.armed)
    }

    @Test fun reserveIsOneDurableClaimAcrossProcessRecreation() {
        val memory = Memory()
        val first = registry(memory)
        first.arm(profile(), session(), identity)
        val reserved = notNull(first.reserve(session(), identity))
        assertEquals(SystemVpnResumeStatus.RESERVED, reserved.status)

        val recreated = registry(memory)
        assertEquals(SystemVpnResumeStatus.RESERVED, recreated.snapshot()!!.status)
        assertNull(recreated.reserve(session(), identity))
    }

    @Test fun mismatchedSessionOrIdentityCannotClaimRecord() {
        val registry = registry()
        registry.arm(profile(), session(), identity)
        assertNull(registry.reserve(otherSession(), identity))
        assertNull(registry.reserve(session(), otherIdentity))
        assertEquals(SystemVpnResumeStatus.READY, registry.snapshot()!!.status)
    }

    @Test fun completionRequiresCurrentUnexpiredSessionAndRearmsFutureRestart() {
        val registry = registry()
        registry.arm(profile(), session(), identity)
        registry.reserve(session(), identity)
        assertNull(registry.complete(expiredSession(), identity))
        assertEquals(SystemVpnResumeStatus.RESERVED, registry.snapshot()!!.status)
        val ready = notNull(registry.complete(session(), identity))
        assertEquals(SystemVpnResumeStatus.READY, ready.status)
        assertTrue(ready.isResumable)
    }

    @Test fun logoutBeforeAReservedStartCompletesCannotRearmIt() {
        val lifecycle = SessionLifecycle()
        val ticket = lifecycle.ticket()
        val registry = registry()
        registry.arm(profile(), session(), identity)
        registry.reserve(session(), identity)

        lifecycle.beginEnd(expired = true)
        registry.invalidate() // The independently committed tombstone survives a later erase failure.

        assertThrows(VpnNativeException::class.java) { lifecycle.check(ticket) }
        assertNull(registry.complete(session(), identity))
        assertNull(registry.snapshot())
    }

    @Test fun oldSessionResponseCannotCompleteANewExplicitSession() {
        val registry = registry()
        registry.arm(profile(), session(), identity)
        registry.reserve(session(), identity)

        // A new proven explicit connection replaces the old reservation.
        registry.arm(profile(), otherSession(), identity)

        assertNull(registry.complete(session(), identity))
        assertEquals(SystemVpnResumeStatus.READY, registry.snapshot()!!.status)
        assertNull(registry.reserve(session(), identity))
        assertNotNull(registry.reserve(otherSession(), identity))
    }

    @Test fun blockPersistsUntilANewExplicitArm() {
        val registry = registry()
        registry.arm(profile(), session(), identity)
        val blocked = notNull(registry.block("openvpn_profile_unavailable"))
        assertEquals(SystemVpnResumeStatus.BLOCKED, blocked.status)
        assertEquals("openvpn_profile_unavailable", blocked.errorCode)
        assertNull(registry.reserve(session(), identity))

        val armed = registry.arm(profile(), session(), identity)
        assertEquals(SystemVpnResumeStatus.READY, armed.status)
        assertFalse(armed.recoveryConsumed)
    }

    // A proof written for a tunnel that was stopped before it could be shown: the record it replaced is back,
    // as it was, and what the proof had acknowledged is not.
    @Test fun aRecordPutBackIsTheOneTheUnshownProofReplaced() {
        val memory = Memory()
        val registry = registry(memory)
        registry.arm(profile(), session(), identity)
        val reserved = notNull(registry.reserve(session(), identity))
        val raw = memory.value
        notNull(registry.complete(session(), identity))
        assertEquals(SystemVpnResumeStatus.READY, registry.snapshot()!!.status)
        registry.putBack(reserved)
        assertEquals(raw, memory.value)
        assertEquals(SystemVpnResumeStatus.RESERVED, registry.snapshot()!!.status)
        assertNotNull(registry.complete(session(), identity))
    }

    // Audit of 24/12/2026 (D113, D114): the storage refused what a reserved start still had to read or write.
    // The next start is not to find an interrupted restore; every other record stays as it is.
    @Test fun aReservationGivenBackIsReadyAgainAndNothingElseIs() {
        val memory = Memory()
        val registry = registry(memory)
        registry.arm(openVpnProfile(), session(), identity)
        notNull(registry.consumeRecovery(session(), identity))
        val ready = memory.value
        val reserved = notNull(registry.reserve(session(), identity))
        registry.release(reserved)
        assertEquals(ready, memory.value)
        assertNotNull(registry(memory).reserve(session(), identity))
        registry.block("wireguard_stop_timeout")
        val blocked = memory.value
        registry.release(reserved)
        assertEquals(blocked, memory.value)
        registry.invalidate()
        val tombstone = memory.value
        registry.release(reserved)
        assertEquals(tombstone, memory.value)
        memory.value = null
        registry.release(reserved)
        assertNull(memory.value)
    }

    // READY as this process reads it, RESERVED on the disk that refused that write: given back, it is written all the
    // same, for the session the record names now, and an access refused is told.
    @Test fun aReservationGivenBackAsksTheDiskEachTime() {
        val memory = Memory()
        var refused = false
        val registry = countedRegistry(memory) { if (refused) throw SecureStorageException("secure_storage_write_failed") }
        registry.arm(profile(), session(), identity)
        val reserved = notNull(registry.reserve(session(), identity))
        registry.release(reserved)
        refused = true
        assertThrows(SecureStorageException::class.java) { registry.release(reserved) }
        refused = false
        registry.moveSession(session(), otherSession()) { memory.value = it }
        registry.release(reserved)
        assertEquals(SystemVpnResumeStatus.READY, registry.snapshot()!!.status)
        assertNotNull(registry.reserve(otherSession(), identity))
    }

    // A write the disk refused stays in this process's copy: READY there, RESERVED on the disk. The start that
    // tries again reserves it again, for the session the record names now, and never revives another record.
    @Test fun aRecordReadBackReadyAfterARefusedWriteIsReservedAgain() {
        val memory = Memory()
        val registry = registry(memory)
        registry.arm(profile(), session(), identity)
        val reserved = notNull(registry.reserve(session(), identity))
        val raw = memory.value
        registry.reserveAgain(reserved)
        assertEquals(raw, memory.value)
        notNull(registry.complete(session(), identity))
        registry.reserveAgain(reserved)
        assertEquals(raw, memory.value)
        registry.release(reserved)
        registry.moveSession(session(), otherSession()) { memory.value = it }
        registry.reserveAgain(reserved)
        assertEquals(SystemVpnResumeStatus.RESERVED, registry.snapshot()!!.status)
        assertNotNull(registry.complete(otherSession(), identity))
        registry.block("wireguard_stop_timeout")
        val blocked = memory.value
        registry.reserveAgain(reserved)
        assertEquals(blocked, memory.value)
        registry.invalidate()
        registry.reserveAgain(reserved)
        assertNull(registry.snapshot())
    }

    // Written again though it still reads RESERVED: a disk that refuses is known before a tunnel is raised for nothing.
    @Test fun reservingAgainAsksTheDiskEachTime() {
        val memory = Memory()
        var refused = false
        val registry = countedRegistry(memory) { if (refused) throw SecureStorageException("secure_storage_write_failed") }
        registry.arm(profile(), session(), identity)
        val reserved = notNull(registry.reserve(session(), identity))
        refused = true
        assertThrows(SecureStorageException::class.java) { registry.reserveAgain(reserved) }
        refused = false
        registry.reserveAgain(reserved)
        assertEquals(SystemVpnResumeStatus.RESERVED, registry.snapshot()!!.status)
    }

    // The restore renewed the certificate, then gives its record back: that record names the identity in place and the
    // network of its activation, or the next start would take it for another device's.
    @Test fun aRecordGivenBackAfterARenewalNamesItsNewIdentityAndNetwork() {
        val registry = registry()
        registry.arm(openVpnProfile(), session(), identity)
        registry.consumeRecovery(session(), identity)
        val reserved = notNull(registry.reserve(session(), identity))
        val network = TunnelNetworkSpec.ipv4("10.8.0.9/32", listOf("0.0.0.0/0"))
        registry.release(reserved.renewed(otherIdentity, network))
        val ready = notNull(SystemVpnResumeRecord.decode(registry.snapshot()!!.encode()))
        assertEquals(openVpnProfile().copy(openVpnNetwork = network), ready.profile)
        assertTrue("the spent recovery stays spent", ready.recoveryConsumed)
        assertNull(registry.reserve(session(), identity))
        assertNotNull(registry.reserve(session(), otherIdentity))
    }

    @Test fun openVpnRecoveryBudgetIsPersistedAndNeverResetByCompletion() {
        val registry = registry()
        registry.arm(openVpnProfile(), session(), identity)
        val consumed = notNull(registry.consumeRecovery(session(), identity))
        assertTrue(consumed.recoveryConsumed)
        assertNull(registry.consumeRecovery(session(), identity))
        registry.reserve(session(), identity)
        val completed = notNull(registry.complete(session(), identity))
        assertTrue(completed.recoveryConsumed)
    }

    @Test fun networkRecoveryAdmissionNeitherNeedsNorSpendsTheFailureBudget() {
        val memory = Memory()
        var writes = 0
        val registry = countedRegistry(memory) { writes += 1 }
        registry.arm(openVpnProfile(), session(), identity)
        assertFalse(notNull(registry.admitNetworkRecovery(session(), identity)).recoveryConsumed)
        notNull(registry.consumeRecovery(session(), identity))
        val raw = memory.value
        val before = writes
        val admitted = notNull(registry.admitNetworkRecovery(session(), identity))
        assertTrue(admitted.recoveryConsumed)
        assertEquals(raw, memory.value)
        assertEquals(before, writes)
        // A restored session (RESERVED) is admitted too, and still without a write.
        notNull(registry.reserve(session(), identity))
        val reserved = memory.value
        assertEquals(SystemVpnResumeStatus.RESERVED, notNull(registry.admitNetworkRecovery(session(), identity)).status)
        assertEquals(reserved, memory.value)
    }

    @Test fun networkRecoveryAdmissionRefusesBlockedInvalidatedOtherExpiredOrWireGuard() {
        val registry = registry()
        assertNull(registry.admitNetworkRecovery(session(), identity)) // No record.
        registry.arm(openVpnProfile(), session(), identity)
        assertNull(registry.admitNetworkRecovery(expiredSession(), identity))
        assertNull(registry.admitNetworkRecovery(otherSession(), identity))
        assertNull(registry.admitNetworkRecovery(session(), otherIdentity))
        registry.block("network_unavailable")
        assertNull(registry.admitNetworkRecovery(session(), identity))
        registry.arm(openVpnProfile(), session(), identity)
        registry.invalidate()
        assertNull(registry.admitNetworkRecovery(session(), identity))
        registry.arm(profile(), session(), identity)
        assertNull(registry.admitNetworkRecovery(session(), identity))
        registry.arm(openVpnProfile(), session(), identity)
        assertNotNull(registry.admitNetworkRecovery(session(), identity))
    }

    @Test fun invalidateWritesAnUnusableDurableRecord() {
        val memory = Memory()
        val registry = registry(memory)
        registry.arm(profile(), session(), identity)
        registry.invalidate()
        assertNull(registry.snapshot())
        assertNull(registry.reserve(session(), identity))

        val corrupt = Memory("{bad")
        registry(corrupt).invalidate()
        assertNotNull(corrupt.value)
        assertNull(registry(corrupt).snapshot())
    }

    @Test fun repeatedInvalidationInOneInstanceUsesItsConfirmedTombstone() {
        val memory = Memory()
        var writes = 0
        val registry = countedRegistry(memory) { writes += 1 }

        registry.invalidate()
        registry.invalidate()

        assertEquals(1, writes)
        assertNull(registry.snapshot())
    }

    @Test fun rearmingClearsConfirmedInvalidationBeforeTheNextInvalidation() {
        val memory = Memory()
        var writes = 0
        val registry = countedRegistry(memory) { writes += 1 }

        registry.invalidate()
        registry.arm(profile(), session(), identity)
        registry.invalidate()

        assertEquals(3, writes)
        assertNull(registry.snapshot())
    }

    @Test fun admissionsClearConfirmedInvalidationEvenWhenTheyDoNotWrite() {
        val memory = Memory()
        var writes = 0
        val registry = countedRegistry(memory) { writes += 1 }
        val external = registry(memory)

        fun replaceWithReady() = external.arm(profile(), session(), identity)

        registry.invalidate()
        assertNull(registry.reserve(session(), identity))
        replaceWithReady()
        registry.invalidate()

        assertNull(registry.complete(session(), identity))
        replaceWithReady()
        registry.invalidate()

        assertNull(registry.block("manual_stop"))
        replaceWithReady()
        registry.invalidate()

        assertNull(registry.consumeRecovery(session(), identity))
        replaceWithReady()
        registry.invalidate()

        assertNull(registry.admitNetworkRecovery(session(), identity))
        replaceWithReady()
        registry.invalidate()

        // One initial tombstone and one new tombstone after each admission.
        assertEquals(6, writes)
        assertNull(registry.snapshot())
    }

    @Test fun observingMissingOrCorruptStorageRevokesTheWriteAcknowledgement() {
        val memory = Memory()
        var writes = 0
        val registry = countedRegistry(memory) { writes += 1 }

        registry.invalidate()
        memory.value = null // External session-material cleanup: absent remains non-resumable.
        assertNull(registry.snapshot())
        registry.invalidate()

        memory.value = "{bad"
        val error = assertThrows(SystemVpnResumeException::class.java) { registry.snapshot() }
        assertEquals("system_vpn_resume_corrupt", error.code)
        registry.invalidate()

        assertEquals(3, writes)
        assertNull(registry.snapshot())
    }

    @Test fun recreatedRegistryDoesNotTrustAnotherInstancesAcknowledgement() {
        val memory = Memory()
        var writes = 0
        val first = countedRegistry(memory) { writes += 1 }
        first.invalidate()

        countedRegistry(memory) { writes += 1 }.invalidate()

        assertEquals(2, writes)
    }

    @Test fun failedInvalidationWriteNeverArmsTheSkip() {
        val memory = Memory()
        var attempts = 0
        var shouldFail = true
        val registry = SystemVpnResumeRegistry(
            readRaw = { memory.value },
            writeRaw = {
                attempts += 1
                if (shouldFail) throw IllegalStateException("write failed")
                memory.value = it
            },
            now = { now },
        )

        assertThrows(IllegalStateException::class.java) { registry.invalidate() }
        shouldFail = false
        registry.invalidate()
        registry.invalidate()

        assertEquals(2, attempts)
        assertNull(registry.snapshot())
    }

    @Test fun failedSnapshotReadRevokesTheWriteAcknowledgement() {
        val memory = Memory()
        var writes = 0
        var readFails = false
        val registry = SystemVpnResumeRegistry(
            readRaw = {
                if (readFails) throw IllegalStateException("read failed")
                memory.value
            },
            writeRaw = { value ->
                writes += 1
                memory.value = value
            },
            now = { now },
        )

        registry.invalidate()
        readFails = true
        assertThrows(IllegalStateException::class.java) { registry.snapshot() }
        readFails = false
        registry.invalidate()

        assertEquals(2, writes)
    }

    @Test fun storageFaultsPropagateWithoutFalseSuccess() {
        val error = assertThrows(IllegalStateException::class.java) {
            SystemVpnResumeRegistry(
                readRaw = { null },
                writeRaw = { throw IllegalStateException("write failed") },
                now = { now },
            ).arm(profile(), session(), identity)
        }
        assertEquals("write failed", error.message)
    }

    @Test fun guestRenewalRebasesOnlyTheSessionFingerprintAndKeepsTheProvenTunnelAndRecoveryBudget() {
        val memory = Memory()
        val registry = registry(memory)
        val proven = openVpnProfile()
        registry.arm(proven, session(), identity)
        registry.consumeRecovery(session(), identity)
        val previous = notNull(registry.snapshot())
        var durableCommits = 0
        assertTrue(registry.renewSession(session(), otherSession(), proven, identity) { encoded ->
            durableCommits++
            memory.value = encoded
        })
        val renewed = notNull(registry.snapshot())
        assertEquals(1, durableCommits)
        assertEquals(previous.profilePayload, renewed.profilePayload)
        assertEquals(previous.profileFingerprint, renewed.profileFingerprint)
        assertEquals(previous.identityFingerprint, renewed.identityFingerprint)
        assertTrue(renewed.recoveryConsumed)
        assertEquals(validateSystemVpnSessionPayload(otherSession(), now)!!.fingerprint, renewed.sessionFingerprint)
        assertNull(registry.reserve(session(), identity))
        assertNotNull(registry.reserve(otherSession(), identity))
    }

    @Test fun aRenewalWithoutMatchingNativeProofCannotArmAResume() {
        for ((proven, provenIdentity) in listOf(null to identity, profile() to null,
                profile() to otherIdentity, profile().copy(locationId = "frankfurt-02",
                    wireGuardRequest = profile().wireGuardRequest!!.copy(locationId = "frankfurt-02")) to identity,
                profile().copy(deviceId = "device-b", wireGuardRequest =
                    profile().wireGuardRequest!!.copy(deviceId = "device-b")) to identity,
                profile().copy(accountId = "account-b", wireGuardRequest =
                    profile().wireGuardRequest!!.copy(accountId = "account-b")) to identity,
                profile().copy(wireGuardRequest = profile().wireGuardRequest!!.copy(endpoint = "203.0.113.11:51820")) to identity)) {
            val memory = Memory()
            val registry = registry(memory)
            registry.arm(profile(), session(), identity)
            assertFalse(registry.renewSession(session(), otherSession(), proven, provenIdentity) { memory.value = it })
            assertNull(registry.snapshot())
            assertNull(registry.reserve(otherSession(), identity))
        }
    }

    @Test fun blockedReservedOrStaleSessionRecordsAreNotRearmedByTokenRenewal() {
        for (state in listOf("blocked", "reserved", "different-session", "invalidated")) {
            val memory = Memory()
            val registry = registry(memory)
            registry.arm(profile(), session(), identity)
            when (state) {
                "blocked" -> registry.block("manual_stop")
                "reserved" -> registry.reserve(session(), identity)
                "different-session" -> registry.arm(profile(), otherSession(), identity)
                "invalidated" -> registry.invalidate()
            }
            assertFalse(registry.renewSession(session(), otherSession(), profile(), identity) { memory.value = it })
            assertNull(registry.snapshot())
        }
    }

    @Test fun justExpiredPreviousTokenCanBeRebasedOnlyWithExactProvenProfileAndValidReplacement() {
        val memory = Memory()
        var clock = now
        val registry = SystemVpnResumeRegistry(readRaw = { memory.value },
            writeRaw = { memory.value = it }, now = { clock })
        val soonExpired = "{\"access_token\":\"token-old\",\"expires_at\":\"2026-09-09T12:00:01Z\"}"
        registry.arm(profile(), soonExpired, identity)
        clock = now.plusSeconds(2)
        assertTrue(registry.renewSession(soonExpired, otherSession(), profile(), identity) { memory.value = it })
        assertNotNull(registry.reserve(otherSession(), identity))
    }

    @Test fun failedAtomicSessionRenewalCannotInventADurableAcknowledgement() {
        val memory = Memory()
        val registry = registry(memory)
        registry.arm(profile(), session(), identity)
        val before = memory.value
        assertThrows(IllegalStateException::class.java) {
            registry.renewSession(session(), otherSession(), profile(), identity) {
                throw IllegalStateException("write failed")
            }
        }
        assertEquals(before, memory.value)
        assertEquals(validateSystemVpnSessionPayload(session(), now)!!.fingerprint, registry.snapshot()!!.sessionFingerprint)
    }

    @Test fun aVerifiedGuestRenewalAlreadyDueByTheDeviceClockAlsoCommitsAnInvalidation() {
        for (replacement in listOf(expiredSession(), """{"access_token":"token-b","expires_at":"$now"}""")) {
            val memory = Memory()
            val registry = registry(memory)
            registry.arm(profile(), session(), identity)
            var commits = 0
            assertFalse(registry.renewSession(session(), replacement, profile(), identity) { encoded ->
                memory.value = encoded
                commits++
            })
            assertEquals(1, commits)
            assertNull(registry.snapshot())
            assertNull(registry.reserve(session(), identity))
            assertNull(registry.reserve(replacement, identity))
            assertThrows(SystemVpnResumeException::class.java) { registry.arm(profile(), replacement, identity) }
        }
    }

    // The credential on the device opens that session again: a clock ahead takes nothing away.
    @Test fun aGuestRenewalAlreadyDueByTheDeviceClockKeepsATunnelItsCredentialCanRenew() {
        val memory = Memory()
        val registry = SystemVpnResumeRegistry(readRaw = { memory.value }, writeRaw = { memory.value = it }, now = { now },
            renewableUntil = { Instant.MAX })
        registry.arm(profile(), session(), identity)
        assertTrue(registry.renewSession(session(), expiredSession(), profile(), identity) { memory.value = it })
        assertNotNull(registry.reserve(expiredSession(), identity))
    }

    @Test fun malformedReplacementSessionNeverInvokesTheDurableCommit() {
        val registry = registry()
        registry.arm(profile(), session(), identity)
        var committed = false
        for (replacement in listOf("{}", "{bad", """{"access_token":"token-b","expires_at":"bad"}""")) {
            assertThrows(SystemVpnResumeException::class.java) {
                registry.renewSession(session(), replacement, profile(), identity) { committed = true }
            }
        }
        assertFalse(committed)
        assertEquals(SystemVpnResumeStatus.READY, registry.snapshot()!!.status)
    }

    // Campaign 74018 (P2): a process death is followed by a restore only from a READY record.
    @Test fun processRestartIsKeptOnlyForAReadyRecord() {
        val memory = Memory()
        val registry = registry(memory)
        registry.arm(profile(), session(), identity)
        assertTrue(systemVpnResumeKeepsProcessRestart(memory.value))
        registry.reserve(session(), identity)
        assertFalse("an interrupted restore is never retried", systemVpnResumeKeepsProcessRestart(memory.value))
        registry.complete(session(), identity)
        assertTrue(systemVpnResumeKeepsProcessRestart(memory.value))
        registry.block("system_vpn_resume_failed")
        assertFalse(systemVpnResumeKeepsProcessRestart(memory.value))
        registry.arm(profile(), session(), identity)
        registry.invalidate()
        assertFalse("tombstone", systemVpnResumeKeepsProcessRestart(memory.value))
        assertFalse(systemVpnResumeKeepsProcessRestart(null))
        assertFalse(systemVpnResumeKeepsProcessRestart("{}"))
        assertFalse(systemVpnResumeKeepsProcessRestart("not json"))
    }

    // Campaign 26/11 (D1): a process restart that waits for a network keeps the restart armed while
    // its host runs (isAlwaysOn() answers only for an established VPN), the record still READY.
    // VM, 23/12/2026: a tunnel established without the permanent VPN is armed too.
    @Test fun processRestartArmedTruthTable() {
        var armed = 0
        var whileWaiting = 0
        for (sdk in listOf(28, 29, 36)) for (patched in listOf(false, true)) for (holds in listOf(0, 1, 2))
            for (resumable in listOf(false, true)) for (alwaysOn in listOf(null, false, true))
                for (waiting in listOf(false, true)) {
                    val expected = sdk >= 29 && patched && holds == 0 && resumable && (alwaysOn != null || waiting)
                    assertEquals("$sdk $patched $holds $resumable $alwaysOn $waiting", expected,
                        processRestartArmed(sdk, patched, holds, resumable, alwaysOn, waiting))
                    if (expected) armed += 1
                    if (expected && alwaysOn == null) whileWaiting += 1
                }
        assertEquals(10, armed)
        assertEquals("only a waiting restart arms before any tunnel of this process", 2, whileWaiting)
        assertFalse(processRestartArmed(36, true, 0, true, null))
        assertTrue(processRestartArmed(36, true, 0, true, true))
        assertTrue(processRestartArmed(36, true, 0, true, false))
        // Never for a record that is not READY, a hold in progress, Android 8-9 or the debug runtime.
        assertFalse(processRestartArmed(36, true, 0, false, null, true))
        assertFalse(processRestartArmed(36, true, 1, true, null, true))
        assertFalse(processRestartArmed(28, true, 0, true, null, true))
        assertFalse(processRestartArmed(36, false, 0, true, null, true))
    }

    // Session renewal: a converted session's one-hour access expires while the VPN keeps running.
    // Its expired access stays usable while the account's renewal grant is valid.
    @Test fun anExpiredAccessStaysUsableOnlyWhileItsSessionCanBeRenewed() {
        val memory = Memory()
        var renewableUntil: Instant? = now.plusSeconds(3_600)
        val registry = SystemVpnResumeRegistry(readRaw = { memory.value }, writeRaw = { memory.value = it },
            now = { now }, renewableUntil = { account -> assertEquals("account-a", account); renewableUntil })
        registry.arm(openVpnProfile(), expiredSession(), identity)
        assertNotNull(registry.reserve(expiredSession(), identity))
        assertNotNull(registry.complete(expiredSession(), identity))
        assertNotNull(registry.admitNetworkRecovery(expiredSession(), identity))
        assertNotNull(registry.consumeRecovery(expiredSession(), identity))
        // The grant is over, or the session is classic: as before, an expired access is refused.
        for (until in listOf(now, now.minusSeconds(1), null)) {
            renewableUntil = until
            assertNull(registry.admitNetworkRecovery(expiredSession(), identity))
            assertNull(registry.reserve(expiredSession(), identity))
            assertThrows(SystemVpnResumeException::class.java) { registry.arm(profile(), expiredSession(), identity) }
        }
        // Without the hook (the default), nothing changes.
        assertThrows(SystemVpnResumeException::class.java) { registry().arm(profile(), expiredSession(), identity) }
        // The format check stays: exactly the two keys.
        assertNull(validateSystemVpnSessionPayload("{\"access_token\":\"t\",\"expires_at\":\"2020-01-02T03:04:05Z\",\"x\":1}",
            now, now.plusSeconds(60)))
        assertNotNull(validateSystemVpnSessionPayload(expiredSession(), now, now.plusSeconds(60)))
        assertNull(validateSystemVpnSessionPayload(expiredSession(), now, now))
    }

    // A rotation keeps the server session: the record follows the new access whatever its status.
    @Test fun aRotationMovesTheRecordOfThePreviousAccessAndNothingElse() {
        for (state in listOf("ready", "reserved", "blocked", "consumed")) {
            val memory = Memory()
            val registry = registry(memory)
            registry.arm(openVpnProfile(), session(), identity)
            when (state) {
                "reserved" -> registry.reserve(session(), identity)
                "blocked" -> registry.block("network_unavailable")
                "consumed" -> registry.consumeRecovery(session(), identity)
            }
            val before = notNull(registry.snapshot())
            var committed: String? = null
            assertTrue(state, registry.moveSession(session(), otherSession()) { committed = it; memory.value = it })
            val moved = notNull(registry.snapshot())
            assertEquals(state, memory.value, committed)
            assertEquals(state, before.copy(sessionFingerprint = validateSystemVpnSessionPayload(otherSession(), now)!!.fingerprint),
                moved)
        }
        // Absent, invalidated, naming another session or unreadable: commit(null), the record is left as it is.
        for (state in listOf("absent", "invalidated", "other-session", "corrupt")) {
            val memory = Memory()
            val registry = registry(memory)
            when (state) {
                "invalidated" -> { registry.arm(profile(), session(), identity); registry.invalidate() }
                "other-session" -> registry.arm(profile(), otherSession(), identity)
                "corrupt" -> memory.value = "{bad"
            }
            val before = memory.value
            var calls = 0
            assertFalse(state, registry.moveSession(session(), otherSession()) { calls++; assertNull(state, it) })
            assertEquals(state, 1, calls)
            assertEquals(state, before, memory.value)
        }
        // An access already over can be moved: a follow-up renewal replaces it at once.
        val memory = Memory()
        val registry = registry(memory)
        registry.arm(profile(), session(), identity)
        assertTrue(registry.moveSession(session(), expiredSession()) { memory.value = it })
        assertThrows(SystemVpnResumeException::class.java) { registry.moveSession(session(), "{}") { } }
    }

    // The tile's profile inside the record keeps the transport asked for; a direct one is written as before.
    @Test fun theRecordKeepsTheTransportAskedForAndADirectProfileIsUnchanged() {
        for (transport in WireGuardTransport.entries) {
            val asked = profile().copy(wireGuardRequest = profile().wireGuardRequest!!.copy(transport = transport))
            val memory = Memory()
            registry(memory).arm(asked, session(), identity)
            val restored = registry(memory).snapshot()!!.profile
            assertEquals(asked, restored)
            assertEquals(transport, restored.wireGuardRequest!!.transport)
            // A restore compares the whole request: another transport is another profile.
            if (transport != WireGuardTransport.DIRECT) assertTrue(restored.wireGuardRequest != profile().wireGuardRequest)
        }
        assertFalse(profile().encode().contains("transport"))
    }

    @Test fun aDecodedProfileIsSharedOnlyWithinItsOwnRecord() {
        val registry = registry()
        registry.arm(openVpnProfile(), session(), identity)
        val saved = registry.snapshot()!!
        val original = saved.profile
        assertSame(original, saved.profile)
        val next = TunnelNetworkSpec.ipv4("10.8.0.3/32", listOf("0.0.0.0/0"))
        val renewed = saved.renewed(otherIdentity, next)
        assertEquals(next, renewed.profile.openVpnNetwork)
        assertEquals(openVpnProfile(), saved.profile)
        assertEquals(renewed.profile, SystemVpnResumeRecord.decode(renewed.encode())!!.profile)

        val bad = "{}"
        val fingerprint = java.security.MessageDigest.getInstance("SHA-256").digest(bad.toByteArray()).toHexString()
        assertNull(SystemVpnResumeRecord.decode(saved.copy(profilePayload = bad, profileFingerprint = fingerprint).encode()))
    }

    private fun registryWithRaw(raw: String): SystemVpnResumeRegistry =
        SystemVpnResumeRegistry(readRaw = { raw }, writeRaw = { }, now = { now })

    private fun registry(memory: Memory = Memory()): SystemVpnResumeRegistry =
        SystemVpnResumeRegistry(readRaw = { memory.value }, writeRaw = { memory.value = it }, now = { now })

    private fun countedRegistry(memory: Memory, onWrite: () -> Unit): SystemVpnResumeRegistry =
        SystemVpnResumeRegistry(
            readRaw = { memory.value },
            writeRaw = { value ->
                onWrite()
                memory.value = value
            },
            now = { now },
        )

    private fun session() = "{\"access_token\":\"token-a\",\"expires_at\":\"2027-01-02T03:04:05Z\"}"
    private fun otherSession() = "{\"access_token\":\"token-b\",\"expires_at\":\"2027-01-02T03:04:05Z\"}"
    private fun expiredSession() = "{\"access_token\":\"token-a\",\"expires_at\":\"2020-01-02T03:04:05Z\"}"

    private fun profile(): QuickTileProfile = QuickTileProfile(
        protocol = VpnProtocol.WIREGUARD,
        accountId = "account-a",
        deviceId = "device-a",
        locationId = "frankfurt-01",
        locationName = "Frankfurt",
        wireGuardRequest = WireGuardRequest(
            accountId = "account-a",
            deviceId = "device-a",
            locationId = "frankfurt-01",
            locationName = "Frankfurt",
            address = "10.0.0.2/32",
            dns = listOf("1.1.1.1"),
            serverPublicKey = "server-key",
            endpoint = "203.0.113.10:51820",
            allowedIps = listOf("0.0.0.0/0"),
        ),
    )

    private fun openVpnProfile(): QuickTileProfile = QuickTileProfile(
        protocol = VpnProtocol.OPENVPN,
        accountId = "account-a",
        deviceId = "device-a",
        locationId = "frankfurt-01",
        locationName = "Frankfurt",
        openVpnNetwork = TunnelNetworkSpec.ipv4("10.8.0.2/32", listOf("0.0.0.0/0")),
    )

    private fun <T : Any> notNull(value: T?): T {
        assertNotNull(value)
        return value!!
    }

    private class Memory(var value: String? = null)
}
