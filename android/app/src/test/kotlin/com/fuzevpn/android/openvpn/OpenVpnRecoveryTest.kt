package com.fuzevpn.android.openvpn

import com.fuzevpn.android.PhysicalNetworkSignal
import com.fuzevpn.android.SecureStorageException
import com.fuzevpn.android.VpnNativeException
import com.fuzevpn.android.VpnStatus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class OpenVpnRecoveryTest {
    @Test fun commandCancellationWakesStartupWithoutWaitingForAnInFlightPkiCallback() = runTest {
        val events = OpenVpnSessionEvents()
        val generation = events.begin()
        val waiting = events.firstOutcome(generation)
        val signing = CountDownLatch(1)
        val releaseSigning = CountDownLatch(1)
        val callback = Thread {
            events.callback(generation, false) {
                signing.countDown()
                assertTrue(releaseSigning.await(2, TimeUnit.SECONDS))
                true
            }
        }.apply { isDaemon = true; start() }
        try {
            assertTrue(signing.await(2, TimeUnit.SECONDS))
            // The monitor is held by signing. Cancellation must still complete here.
            events.cancelPendingConnection()
            assertTrue(waiting.isCompleted)
            assertEquals("session_operation_cancelled", waiting.await().messageCode())
        } finally {
            releaseSigning.countDown()
            callback.join(2_000)
        }
        assertFalse(callback.isAlive)
        assertEquals(-1, events.callback(generation, -1) { fail("TUN created after cancellation"); 0 })
        events.publish(generation, OpenVpnNativeState.fromNative("connected", ""))
        assertFalse(events.confirmConnected(generation) { fail("Cancelled startup published protection") })
        events.requestStop()
        events.finish()
        val fresh = events.begin()
        assertFalse(events.firstOutcome(fresh).isCompleted)
        assertEquals(7, events.callback(fresh, -1) { 7 })
    }

    // Android reports a revoked permission or a lost network on the main thread, a stop comes from another one:
    // none waits for the Keystore, and what it signed meanwhile no longer reaches Core.
    @Test fun whatEndsASessionNeverWaitsForAKeystoreCallbackInFlight() {
        val endings = listOf<Pair<String, (OpenVpnSessionEvents) -> Unit>>(
            "revoked" to { it.interrupt("tun_permission_revoked", requireProof = false) },
            "stopped" to { it.requestStop() },
            "cancelled" to { it.cancelPendingConnection() },
            "replaced" to { it.requestStop(); it.finish(); it.begin() },
        )
        for ((name, end) in endings) {
            val events = OpenVpnSessionEvents()
            val generation = events.begin()
            assertEquals("signature", events.slowCallback(generation, null) { "signature" })
            val signing = CountDownLatch(1)
            val releaseSigning = CountDownLatch(1)
            val answer = CompletableFuture<String?>()
            Thread {
                answer.complete(events.slowCallback(generation, null) {
                    signing.countDown()
                    releaseSigning.await(10, TimeUnit.SECONDS)
                    "signature"
                })
            }.apply { isDaemon = true; start() }
            try {
                assertTrue(name, signing.await(2, TimeUnit.SECONDS))
                val ending = Thread { end(events) }.apply { isDaemon = true; start() }
                ending.join(2_000)
                assertFalse("$name: waits for the signature", ending.isAlive)
            } finally {
                releaseSigning.countDown()
            }
            assertNull("$name: a late signature", answer.get(2, TimeUnit.SECONDS))
            assertNull(events.slowCallback(generation, null) { fail("$name: signed for an ended session"); "" })
        }
    }

    // From its interruption to its stop, a session gets neither certificate nor signature: Core then reports
    // our own refusal, which must not end the recovery of a tunnel whose network was merely lost.
    @Test fun anIdentityRefusedToAnInterruptedSessionNeverEndsItsRecovery() {
        fun identityRefused() = OpenVpnNativeState.fromNative("error", "openvpn_external_pki_failed")
        val events = OpenVpnSessionEvents()
        val generation = events.begin()
        events.publish(generation, OpenVpnNativeState.fromNative("connected", ""))
        // Core renegotiates TLS as the network goes: the signature in flight comes too late.
        assertNull(events.slowCallback(generation, null) { events.interrupt("openvpn_reconnect_required"); "signature" })
        events.publish(generation, identityRefused())
        assertEquals("openvpn_reconnect_required", events.failureCode)
        assertTrue("The stop belongs to the recovery", events.requestStop())
        events.publish(generation, identityRefused()) // Core's worker ends with the same cause.
        assertEquals("openvpn_reconnect_required", events.failureCode)
        // The server's own refusal still ends it.
        events.publish(generation, OpenVpnNativeState.fromNative("error", "tls_certificate_revoked"))
        assertEquals("tls_certificate_revoked", events.failureCode)
        events.finish()

        // An identity that fails a session in progress is its definitive cause.
        val next = events.begin()
        events.publish(next, identityRefused())
        assertEquals("openvpn_external_pki_failed", events.failureCode)
    }

    @Test fun permissionRevocationDuringStartupCannotPublishConnected() {
        val events = OpenVpnSessionEvents()
        val generation = events.begin()
        events.interrupt("tun_permission_revoked", requireProof = false)
        events.publish(generation, OpenVpnNativeState.fromNative("connected", ""))
        assertFalse(events.confirmConnected(generation) { fail("Revoked permission published protection") })
        assertEquals("tun_permission_revoked", events.failureCode)
        assertEquals(-1, events.callback(generation, -1) { fail("TUN created after revocation"); 0 })
    }

    @Test fun theInterruptedSessionChoosesItsRecoveryBeforeSpendingTheFailureRetry() {
        val policy = OpenVpnRecoveryPolicy()
        policy.newRequest()
        policy.connected(1)
        assertTrue(policy.networkLost(1))
        assertEquals(RecoveryAction.STOP, policy.interruption(1, reconnect = false))
        assertEquals(RecoveryAction.NETWORK_CHANGE, policy.interruption(1, reconnect = true))
        policy.connected(2)
        assertEquals(RecoveryAction.STOP, policy.interruption(1, reconnect = true))
        assertEquals(RecoveryAction.SINGLE_RETRY, policy.interruption(2, reconnect = true))
        policy.connected(3)
        assertEquals(RecoveryAction.REPEATED, policy.interruption(3, reconnect = true))
        assertEquals(RecoveryAction.STOP, policy.interruption(3, reconnect = true))
        policy.cancel()
        assertEquals(RecoveryAction.STOP, policy.interruption(3, reconnect = true))
    }

    @Test fun onlyAnExplicitRequestRearmsRecovery() {
        val policy = OpenVpnRecoveryPolicy()
        policy.newRequest()
        assertNull(policy.claim(1)) // No initial native proof.
        policy.connected(1)
        assertNull(policy.claim(2)) // Stale or unrelated session.
        val ticket = policy.claim(1)!!
        assertTrue(policy.isCurrent(ticket))
        assertNull(policy.claim(1)) // Duplicate interruption.
        policy.connected(2) // Automatic recovery succeeded.
        assertNull(policy.claim(2)) // Second interruption stays terminal.
        policy.newRequest()
        policy.connected(3)
        assertNotNull(policy.claim(3))
    }

    @Test fun cancellationInvalidatesTheAccountDeviceLocationRequest() {
        val policy = OpenVpnRecoveryPolicy()
        val request = policy.newRequest()
        policy.connected(1)
        policy.cancel()
        assertFalse(policy.isCurrent(request))
        assertNull(policy.claim(1))
    }

    @Test fun restoredConsumedBudgetDoesNotRearmRecovery() {
        val policy = OpenVpnRecoveryPolicy()
        val request = policy.newRequest(recoveryConsumed = true)
        policy.connected(7)
        assertTrue(policy.isCurrent(request))
        assertNull(policy.claim(7))
    }

    @Test fun networkChangeIsFollowedOncePerProvenSessionAndKeepsTheFailureRetry() {
        val policy = OpenVpnRecoveryPolicy()
        val request = policy.newRequest()
        assertFalse(policy.networkLost(1)) // No native proof yet.
        assertNull(policy.claimNetworkChange(1))
        policy.connected(1)
        assertNull(policy.claimNetworkChange(1)) // No OS loss for this session.
        assertFalse(policy.networkLost(2)) // Stale or unrelated session.
        assertNull(policy.claimNetworkChange(2))
        assertTrue(policy.networkLost(1))
        assertEquals(request, policy.claimNetworkChange(1))
        assertTrue(policy.networkLost(1)) // A second callback for the same session...
        assertNull(policy.claimNetworkChange(1)) // ...claims nothing more.
        policy.connected(2) // The network recovery was proven.
        assertNull(policy.claimNetworkChange(2))
        assertTrue(policy.networkLost(2))
        assertEquals(request, policy.claimNetworkChange(2))
        assertNull(policy.claimNetworkChange(2))
        assertEquals(request, policy.claim(2)) // The failure retry was never spent.
        assertNull(policy.claim(2))
        assertTrue(policy.isCurrent(request))
    }

    @Test fun aRestoredConsumedBudgetStillFollowsANetworkChange() {
        val policy = OpenVpnRecoveryPolicy()
        val request = policy.newRequest(recoveryConsumed = true)
        policy.connected(7)
        assertTrue(policy.networkLost(7))
        assertEquals(request, policy.claimNetworkChange(7))
        policy.connected(8)
        assertNull(policy.claim(8))
    }

    // An interruption after the failure retry was spent ended the session. It is now a
    // repeated one, recovered once per proven session; never for another session, nor once a
    // command cancelled the request.
    @Test fun aRepeatedInterruptionIsClaimedOncePerProvenSession() {
        val policy = OpenVpnRecoveryPolicy()
        val request = policy.newRequest(recoveryConsumed = true)
        assertNull(policy.claimRepeated(1)) // No native proof yet.
        assertFalse(policy.isProven(1))
        policy.connected(1)
        assertTrue(policy.isProven(1))
        assertNull(policy.claim(1))
        assertEquals(request, policy.claimRepeated(1))
        assertNull(policy.claimRepeated(1)) // Duplicate interruption.
        assertNull(policy.claimRepeated(2)) // Another session.
        policy.connected(2)
        assertEquals(request, policy.claimRepeated(2))
        policy.connected(3)
        policy.cancel()
        assertNull(policy.claimRepeated(3))
        assertFalse(policy.isProven(3))
        assertFalse(policy.isProven(0))
    }

    @Test fun cancellationRefusesNetworkLossAndClaim() {
        val policy = OpenVpnRecoveryPolicy()
        policy.newRequest()
        policy.connected(1)
        assertTrue(policy.networkLost(1))
        policy.cancel()
        assertFalse(policy.networkLost(1))
        assertNull(policy.claimNetworkChange(1))
        assertNull(policy.claim(1))
        // A new request starts without the cancelled session's loss.
        policy.newRequest()
        policy.connected(1)
        assertNull(policy.claimNetworkChange(1))
    }

    @Test fun rapidControlEventsAreOrderedAndCannotRestoreOldProof() = runTest {
        val events = OpenVpnSessionEvents()
        val generation = events.begin()
        events.publish(generation, OpenVpnNativeState.fromNative("connected", ""))
        events.interrupt("openvpn_reconnect_required")
        assertFalse(events.confirmConnected(generation) { fail("Interrupted proof was published") })
        events.publish(generation, OpenVpnNativeState.fromNative("connected", ""))
        assertFalse(events.snapshot.isConnected())
        events.requestStop()
        events.finish()
        val received = events.flow.take(5).toList()
        assertEquals(listOf(VpnStatus.CONNECTING, VpnStatus.CONNECTED, VpnStatus.ERROR,
            VpnStatus.DISCONNECTING, VpnStatus.IDLE), received.map { it.state.toVpnStatus() })
        assertEquals("openvpn_reconnect_required", events.failureCode)
    }

    @Test fun staleStatesTunAndIdentityCallbacksAreRejected() = runTest {
        val events = OpenVpnSessionEvents()
        val old = events.begin()
        events.requestStop()
        events.finish()
        val fresh = events.begin()
        var operations = 0
        events.publish(old, OpenVpnNativeState.fromNative("connected", ""))
        events.publish(old, OpenVpnNativeState.error("tls_certificate_revoked"))
        assertEquals(-1, events.callback(old, -1) { ++operations })
        assertNull(events.callback<String?>(old, null) { operations++; "signature" })
        assertEquals(0, operations)
        assertNull(events.failureCode)
        assertFalse(events.firstOutcome(fresh).isCompleted)
        events.publish(fresh, OpenVpnNativeState.fromNative("connected", ""))
        assertFalse(events.confirmConnected(old) { fail("Old generation was published") })
        var published = false
        assertTrue(events.confirmConnected(fresh) { published = true })
        assertTrue(published)
        assertTrue(events.firstOutcome(fresh).await().isConnected())
        events.finish()
        events.publish(fresh, OpenVpnNativeState.fromNative("connected", ""))
        assertFalse(events.snapshot.isConnected())
    }

    @Test fun fatalCauseSurvivesTechnicalShutdownAndRecoverableDuplicates() {
        val events = OpenVpnSessionEvents()
        val id = events.begin()
        events.publish(id, OpenVpnNativeState.error("openvpn_reconnect_required"))
        events.publish(id, OpenVpnNativeState.error("tls_certificate_revoked"))
        events.requestStop()
        events.publish(id, OpenVpnNativeState.error("openvpn_reconnect_required"))
        events.finish()
        assertEquals("tls_certificate_revoked", events.failureCode)
    }

    // Android sees the network go before Core does. The stop of the recovery must tell Core, or Core takes
    // it for the user's and drops the server's refusal it receives meanwhile (openvpn_connection_state.h).
    // Whatever the order of the loss and of the refusal, the refusal is what the recovery then reads.
    @Test fun aRefusalReceivedAfterANetworkLossEndsTheRecoveryWhateverTheOrder() {
        val lost = "openvpn_reconnect_required"
        val refused = "tls_certificate_revoked"
        fun session(events: OpenVpnSessionEvents = OpenVpnSessionEvents()) = events.apply {
            publish(begin(), OpenVpnNativeState.fromNative("connected", ""))
        }
        fun OpenVpnSessionEvents.core(code: String) = publish(generation, OpenVpnNativeState.error(code))
        // Lost, stopped, then refused: only this stop has something to tell Core.
        session().run { interrupt(lost); assertTrue(requestStop()); core(refused); finish(); assertEquals(refused, failureCode) }
        session().run { interrupt(lost); core(refused); assertFalse(requestStop()); finish(); assertEquals(refused, failureCode) }
        session().run { core(refused); interrupt(lost); assertFalse(requestStop()); finish(); assertEquals(refused, failureCode) }
        session().run { interrupt(lost); assertTrue(requestStop()); core(lost); finish(); assertEquals(lost, failureCode) }
        // A user's stop of a healthy session has no interruption, nor does the one after it.
        session().run { assertFalse(requestStop()); finish(); assertFalse(requestStop()); assertNull(failureCode) }
    }

    // A recovery stops the interrupted session, then restarts. A restart refused before it began a
    // session (no usable network, an unreadable profile) publishes nothing into the finished one:
    // the bridge reads sessionFailure before the start's own code, and reported the stopped
    // session's openvpn_reconnect_required as the cause of the failed recovery.
    @Test fun aStartRefusedBeforeItsSessionDoesNotInheritTheFinishedSessionsFailure() = runTest {
        val events = OpenVpnSessionEvents()
        val generation = events.begin()
        events.publish(generation, OpenVpnNativeState.fromNative("connected", ""))
        events.interrupt("openvpn_reconnect_required")
        events.requestStop()
        events.finish()
        // The recovery's stop still reads what interrupted that session.
        assertEquals("openvpn_reconnect_required", events.failureCode)

        events.startRequested()
        events.publish(events.generation, OpenVpnNativeState.error("network_unavailable"))
        assertNull(events.failureCode)
        assertEquals(generation, events.generation)
        // Nothing of the refusal reaches the consumer of the finished session.
        assertEquals(listOf(VpnStatus.CONNECTING, VpnStatus.CONNECTED, VpnStatus.ERROR,
            VpnStatus.DISCONNECTING, VpnStatus.IDLE), events.flow.take(5).toList().map { it.state.toVpnStatus() })
        events.begin()
        assertEquals(VpnStatus.CONNECTING, events.flow.take(1).toList().single().state.toVpnStatus())
    }

    @Test fun aStartRequestLeavesTheFailureOfASessionThatIsNotFinished() {
        val events = OpenVpnSessionEvents()
        events.startRequested()
        assertNull(events.failureCode)
        val generation = events.begin()
        events.publish(generation, OpenVpnNativeState.error("tls_certificate_revoked"))
        events.startRequested()
        assertEquals("tls_certificate_revoked", events.failureCode)
        events.requestStop()
        events.startRequested()
        assertEquals("tls_certificate_revoked", events.failureCode)
    }

    @Test fun beforeTheFirstSessionNoCallbackIsServedAndAnErrorClosesTheGate() {
        // Generation 0 has no gate of its own yet: only its callbacks are refused.
        OpenVpnSessionEvents().let { unstarted ->
            unstarted.publish(0L, OpenVpnNativeState.fromNative("connected", ""))
            assertTrue(unstarted.confirmConnected(0L) {})
        }
        val events = OpenVpnSessionEvents()
        assertEquals(-1, events.callback(0L, -1) { fail("No session began"); 0 })
        events.interrupt("openvpn_reconnect_required") // No proof to interrupt.
        assertNull(events.failureCode)
        events.interrupt("tun_permission_revoked", requireProof = false)
        assertEquals("tun_permission_revoked", events.failureCode)
        events.publish(0L, OpenVpnNativeState.fromNative("connected", ""))
        assertFalse(events.snapshot.isConnected())
        assertFalse(events.confirmConnected(0L) { fail("An interrupted gate published protection") })
    }

    @Test fun aStopRequestedAfterTheEndPublishesNothing() = runTest {
        val events = OpenVpnSessionEvents()
        val generation = events.begin()
        events.finish()
        events.requestStop()
        events.publish(generation, OpenVpnNativeState.error("tls_certificate_revoked"))
        events.interrupt("tun_permission_revoked", requireProof = false)
        assertNull(events.failureCode)
        assertEquals(VpnStatus.IDLE, events.snapshot.toVpnStatus())
        val fresh = events.begin()
        assertEquals(listOf(generation to VpnStatus.CONNECTING, generation to VpnStatus.IDLE, fresh to VpnStatus.CONNECTING),
            events.flow.take(3).toList().map { it.generation to it.state.toVpnStatus() })
    }

    @Test fun anInterruptedSessionStillStopsAndIgnoresLaterInterruptions() = runTest {
        val events = OpenVpnSessionEvents()
        val generation = events.begin()
        events.publish(generation, OpenVpnNativeState.error("openvpn_reconnect_required"))
        // Interrupted, not stopping: a revoked permission is still published and becomes the cause.
        events.interrupt("tun_permission_revoked", requireProof = false)
        assertEquals("tun_permission_revoked", events.failureCode)
        events.requestStop()
        events.interrupt("vpn_host_destroyed", requireProof = false)
        assertEquals(-1, events.callback(generation, -1) { fail("Callback served while stopping"); 0 })
        events.publish(generation, OpenVpnNativeState.fromNative("connected", ""))
        events.finish()
        assertEquals(listOf(VpnStatus.CONNECTING, VpnStatus.ERROR, VpnStatus.ERROR, VpnStatus.DISCONNECTING, VpnStatus.IDLE),
            events.flow.take(5).toList().map { it.state.toVpnStatus() })
        assertEquals("tun_permission_revoked", events.failureCode)
    }

    /** One recovery as the bridge runs it: network waits and pauses go through [signal]. */
    private suspend fun recover(
        signal: PhysicalNetworkSignal<String>,
        network: () -> Boolean,
        restart: suspend () -> Unit,
        retry: Boolean = true,
        failure: String = "unused",
        isCurrent: () -> Boolean = { true },
        stop: suspend () -> Boolean = { true },
        firstPause: Long? = null,
        retryAfterMillis: (String) -> Long? = { null },
    ) = OpenVpnRecoveryAttempt().run(retry, failure, isCurrent, stop,
        awaitNetwork = { signal.awaitNetwork(isCurrent, network) }, restartLocal = restart,
        pause = { signal.pause(it) }, firstPause = firstPause, networkChanges = { signal.changeCount },
        retryAfterMillis = retryAfterMillis)

    @Test fun networkReturnWaitsTwoSecondsAndStopsBeforeRestart() = runTest {
        val order = mutableListOf<String>()
        var network = false
        val signal = PhysicalNetworkSignal<String>()
        val job = launch {
            recover(signal, { network }, { order += "restart" }, stop = { order += "stopped"; true })
        }
        runCurrent()
        assertEquals(listOf("stopped"), order)
        advanceTimeBy(1_999)
        network = true
        signal.report("wifi", true)
        runCurrent()
        assertEquals(listOf("stopped"), order)
        advanceUntilIdle()
        job.join()
        assertEquals(2_000L, currentTime)
        assertEquals(listOf("stopped", "restart"), order)
    }

    // 30 s without a network ended the recovery, which released the retained TUN. The
    // wait now has no deadline: only a report of the network's return restarts, at once.
    @Test fun noNetworkWaitsWithoutDeadlineUntilTheNetworkReturns() = runTest {
        var network = false
        var restarts = 0
        val signal = PhysicalNetworkSignal<String>()
        val job = launch { recover(signal, { network }, { restarts++ }) }
        advanceTimeBy(6L * 60L * 60L * 1_000L)
        runCurrent()
        assertTrue(job.isActive)
        assertEquals(0, restarts)
        signal.report("cellular", false) // a report without a usable network changes nothing
        runCurrent()
        assertEquals(0, restarts)
        network = true
        signal.report("wifi", true)
        runCurrent()
        assertEquals(1, restarts)
        assertTrue(job.isCompleted)
    }

    @Test fun cancellationDuringDelayAndNetworkWaitCannotRestart() = runTest {
        for (elapsed in listOf(1_000L, 5_000L)) {
            var network = false
            val signal = PhysicalNetworkSignal<String>()
            val job = launch { recover(signal, { network }, { fail("Cancelled request restarted") }) }
            advanceTimeBy(elapsed)
            job.cancelAndJoin()
            network = true
            signal.report("wifi", true)
            advanceUntilIdle()
        }
    }

    // A request replaced during the network wait never probes or restarts again.
    @Test fun aRequestReplacedWhileWaitingForTheNetworkEndsWithoutRestart() = runTest {
        var current = true
        var probes = 0
        val signal = PhysicalNetworkSignal<String>()
        val result = async {
            runCatching {
                recover(signal, { probes++; false }, { fail("A replaced request restarted") }, isCurrent = { current })
            }.exceptionOrNull()
        }
        advanceTimeBy(2_500)
        assertEquals(1, probes)
        current = false
        signal.report("wifi", true)
        advanceUntilIdle()
        assertTrue(result.await() is kotlinx.coroutines.CancellationException)
        assertEquals(1, probes)
    }

    @Test fun replacedRequestAndUnconfirmedStopCannotPrepareAnotherTunnel() = runTest {
        val signal = PhysicalNetworkSignal<String>()
        val stopped = runCatching {
            recover(signal, { true }, { fail("A second tunnel must not be created") }, stop = { false })
        }.exceptionOrNull() as VpnNativeException
        assertEquals("openvpn_stop_timeout", stopped.code)
        var current = true
        recover(signal, { true }, { fail("A replaced request must not restart") },
            isCurrent = { current }, stop = { current = false; true })
    }

    @Test fun fatalAndSecondInterruptionsStopWithoutRecovery() = runTest {
        for (code in listOf("tls_certificate_revoked", "vpn_permission_denied", "openvpn_recovery_exhausted")) {
            var stopped = false
            val failure = runCatching {
                recover(PhysicalNetworkSignal(), { true }, { fail("Terminal failures cannot restart") },
                    retry = false, failure = code, stop = { stopped = true; true })
            }.exceptionOrNull() as VpnNativeException
            assertTrue(stopped)
            assertEquals(code, failure.code)
        }
        assertEquals(0L, currentTime)
    }

    // One failed restart ended the recovery. A transient failure (no answer, transport
    // lost, no network for a renewal) is now tried again after 5 s, 10 s, 20 s, 40 s, then every
    // minute, while the retained TUN keeps dropping traffic.
    @Test fun transientRestartFailuresAreTriedAgainAfterABoundedBackoff() = runTest {
        val attempts = mutableListOf<Long>()
        val codes = listOf("openvpn_connection_timeout", "openvpn_reconnect_required", "network_unavailable",
            "openvpn_connection_timeout", "openvpn_connection_timeout", "openvpn_connection_timeout")
        val signal = PhysicalNetworkSignal<String>()
        recover(signal, { true }, {
            attempts += currentTime
            codes.getOrNull(attempts.size - 1)?.let { throw VpnNativeException(it) }
        })
        assertEquals(listOf(2_000L, 7_000L, 17_000L, 37_000L, 77_000L, 137_000L, 197_000L), attempts)
    }

    // A network change ends the pause at once; a report that changes no usable network does not.
    @Test fun aNetworkChangeEndsTheBackoffEarly() = runTest {
        val attempts = mutableListOf<Long>()
        val signal = PhysicalNetworkSignal<String>()
        val job = launch {
            recover(signal, { true }, {
                attempts += currentTime
                if (attempts.size == 1) throw VpnNativeException("openvpn_connection_timeout")
            })
        }
        advanceTimeBy(3_000)
        assertEquals(listOf(2_000L), attempts)
        signal.report("wifi", false) // not usable before either: no change
        runCurrent()
        assertEquals(listOf(2_000L), attempts)
        signal.report("cellular", true)
        runCurrent()
        assertEquals(listOf(2_000L, 3_000L), attempts)
        assertTrue(job.isCompleted)
    }

    // A network that came back (the restart waited for it) starts the backoff again: before, the
    // pause one minute long that a poor network earned also held the TUN on the working one.
    @Test fun aNetworkThatCameBackStartsTheBackoffAgain() = runTest {
        val attempts = mutableListOf<Long>()
        var network = true
        val signal = PhysicalNetworkSignal<String>()
        signal.report("wifi", true)
        val job = launch {
            recover(signal, { network }, {
                attempts += currentTime
                if (attempts.size <= 6) throw VpnNativeException("openvpn_connection_timeout")
            })
        }
        advanceTimeBy(80_000) // failures at 2, 7, 17, 37 and 77 s: a pause of one minute
        network = false
        signal.report("wifi", false) // the pause ends, the restart waits for a network
        advanceTimeBy(10_000)
        network = true
        signal.report("wifi", true)
        advanceUntilIdle()
        job.join()
        assertEquals(listOf(2_000L, 7_000L, 17_000L, 37_000L, 77_000L, 90_000L, 95_000L), attempts)
    }

    // A change of the usable networks during a pause starts the backoff again too.
    @Test fun aNetworkChangeStartsTheBackoffAgain() = runTest {
        val attempts = mutableListOf<Long>()
        val signal = PhysicalNetworkSignal<String>()
        signal.report("wifi", true)
        val job = launch {
            recover(signal, { true }, {
                attempts += currentTime
                if (attempts.size <= 5) throw VpnNativeException("openvpn_connection_timeout")
            })
        }
        advanceTimeBy(50_000) // failures at 2, 7, 17 and 37 s: a pause of 40 s
        signal.report("cellular", true)
        advanceUntilIdle()
        job.join()
        assertEquals(listOf(2_000L, 7_000L, 17_000L, 37_000L, 50_000L, 55_000L), attempts)
    }

    // A renewal the API holds (429) waits for its Retry-After with the TUN held, instead of
    // ending the recovery; it does not lengthen the backoff of the failures that follow.
    @Test fun aRateLimitedRenewalWaitsForItsRetryAfter() = runTest {
        val attempts = mutableListOf<Long>()
        val signal = PhysicalNetworkSignal<String>()
        recover(signal, { true }, {
            attempts += currentTime
            when (attempts.size) {
                1 -> throw VpnNativeException("openvpn_renewal_rate_limited")
                2 -> throw VpnNativeException("openvpn_connection_timeout")
            }
        }, retryAfterMillis = { if (it == "openvpn_renewal_rate_limited") 1_800_000L else null })
        assertEquals(listOf(2_000L, 1_802_000L, 1_807_000L), attempts)
    }

    @Test fun aDefinitiveRestartFailureEndsTheRecoveryAtOnce() = runTest {
        for (code in listOf("tls_certificate_revoked", "openvpn_auth_failed", "openvpn_profile_unavailable",
            "openvpn_renewal_required", "vpn_permission_required",
            "openvpn_service_start_failed", "openvpn_stop_timeout", "tun_establish_failed", "session_operation_cancelled")) {
            var attempts = 0
            val failure = runCatching {
                recover(PhysicalNetworkSignal(), { true }, { attempts++; throw VpnNativeException(code) })
            }.exceptionOrNull() as VpnNativeException
            assertEquals(code, failure.code)
            assertEquals(code, 1, attempts)
        }
    }

    // The storage or the Keystore that failed for a moment refused nothing: tried again as a lost network,
    // whichever exception carries it. What it can never read again ends the recovery at once.
    @Test fun aStorageFailureThatCanPassIsTriedAgain() = runTest {
        val read = SecureStorageException("secure_storage_read_failed")
        val failures = listOf(read, VpnNativeException("secure_storage_read_failed", read),
            VpnNativeException("openvpn_identity_clear_failed", SecureStorageException("secure_storage_write_failed")))
        val attempts = mutableListOf<Long>()
        recover(PhysicalNetworkSignal(), { true }, {
            attempts += currentTime
            failures.getOrNull(attempts.size - 1)?.let { throw it }
        })
        assertEquals(listOf(2_000L, 7_000L, 17_000L, 37_000L), attempts)
        for (final in listOf(SecureStorageException("secure_storage_read_failed", keyMissing = true),
            SecureStorageException("secure_storage_corrupt"),
            VpnNativeException("openvpn_identity_store_failed", SecureStorageException("secure_storage_corrupt")))) {
            var tries = 0
            val ended = runCatching { recover(PhysicalNetworkSignal(), { true }, { tries++; throw final }) }.exceptionOrNull()
            assertEquals(final, ended)
            assertEquals(1, tries)
        }
    }

    // A repeated interruption (the failure retry spent) waits 30 s, or for a network change, first.
    @Test fun aRepeatedInterruptionWaitsLongerOrForANetworkChangeBeforeItsFirstRestart() = runTest {
        for (change in listOf(false, true)) {
            val start = currentTime
            var restartedAt = -1L
            val signal = PhysicalNetworkSignal<String>()
            val job = launch { recover(signal, { true }, { restartedAt = currentTime }, firstPause = 30_000L) }
            advanceTimeBy(10_000)
            assertEquals(-1L, restartedAt)
            if (change) signal.report("wifi", true)
            advanceUntilIdle()
            job.join()
            assertEquals("network change: $change", if (change) 10_000L else 30_000L, restartedAt - start)
        }
    }

    // Only a session that was dropped soon after its proof (an accept-and-drop server) waits 30 s;
    // one that lasted five minutes or more settles as any other interruption.
    @Test fun aRepeatedInterruptionWaitsLongerOnlyAfterABriefSession() {
        assertEquals(30_000L, OpenVpnRecoveryAttempt.repeatedPause(null))
        assertEquals(30_000L, OpenVpnRecoveryAttempt.repeatedPause(0L))
        assertEquals(30_000L, OpenVpnRecoveryAttempt.repeatedPause(299_999L))
        assertNull(OpenVpnRecoveryAttempt.repeatedPause(300_000L))
        assertNull(OpenVpnRecoveryAttempt.repeatedPause(3_600_000L))
    }

    @Test fun unusableCertificateNeverAuthorizesLocalRecovery() {
        assertNull(OpenVpnRecoveryAttempt.profileFailure("valid", false))
        for (status in listOf("expired", "expiring", "valid")) {
            assertEquals("openvpn_renewal_required", OpenVpnRecoveryAttempt.profileFailure(status, true))
        }
        for (status in listOf("expired", "expiring")) {
            assertEquals("openvpn_renewal_required", OpenVpnRecoveryAttempt.profileFailure(status, false))
        }
        assertEquals("openvpn_profile_unavailable", OpenVpnRecoveryAttempt.profileFailure("missing", false))
    }

    // The bridge renews exactly the certificates a local restart refuses as due. A certificate
    // that is simply missing is never renewed: there is no profile to replace.
    @Test fun renewalIsDueExactlyWhenTheLocalRestartRefusesTheCertificateAsDue() {
        for (status in listOf("valid", "expiring", "expired", "missing")) for (pending in listOf(false, true)) {
            assertEquals("$status pending=$pending",
                OpenVpnRecoveryAttempt.profileFailure(status, pending) == "openvpn_renewal_required",
                OpenVpnCertificateStatus(status, null, pending).renewalDue)
        }
        assertFalse(OpenVpnCertificateStatus("valid", null, false).renewalDue)
        assertFalse(OpenVpnCertificateStatus("missing", null, false).renewalDue)
    }

    // A certificate that is due can wait for its renewal as long as it still proves this device: neither
    // expired, nor without its key, nor refused by the server.
    @Test fun onlyAnUnusableCertificateRequiresItsRenewal() {
        for (pending in listOf(false, true)) {
            assertFalse(OpenVpnCertificateStatus("expiring", null, pending).renewalRequired)
            assertTrue(OpenVpnCertificateStatus("expired", null, pending).renewalRequired)
            assertTrue(OpenVpnCertificateStatus("expiring", null, pending, presentable = false).renewalRequired)
            assertFalse(OpenVpnCertificateStatus("missing", null, pending).usable)
        }
        assertFalse(OpenVpnCertificateStatus("valid", null, true).renewalRequired)
        assertTrue(OpenVpnCertificateStatus("valid", null, true, presentable = false).renewalRequired)
        // Not due, it is started and the server's refusal is final, as before.
        assertFalse(OpenVpnCertificateStatus("valid", null, false, presentable = false).renewalRequired)
    }

    // One rule for the reported status, the local restart's refusals and the bridge's renewal.
    @Test fun theCertificateLifetimeNamesTheReportedStatusAndDecidesTheRenewal() {
        val now = Instant.parse("2026-11-12T08:00:00Z")
        val window = 7L * 24L * 60L * 60L
        fun lifetime(secondsLeft: Long) = OpenVpnCertificateLifetime.at(now, now.plusSeconds(secondsLeft))
        assertEquals(OpenVpnCertificateLifetime.EXPIRED, lifetime(-1))
        assertEquals(OpenVpnCertificateLifetime.EXPIRED, lifetime(0))
        assertEquals(OpenVpnCertificateLifetime.EXPIRING, lifetime(1))
        assertEquals(OpenVpnCertificateLifetime.EXPIRING, lifetime(window))
        assertEquals(OpenVpnCertificateLifetime.VALID, lifetime(window + 1))
        assertEquals(listOf("expired", "expiring", "valid"), OpenVpnCertificateLifetime.entries.map { it.status })
        for (entry in OpenVpnCertificateLifetime.entries) {
            assertEquals(entry.name, entry != OpenVpnCertificateLifetime.VALID, entry.renewalDue)
            assertEquals(entry.name, entry.renewalDue, OpenVpnCertificateStatus(entry.status, null, false).renewalDue)
            assertEquals(entry.name, entry.renewalDue, OpenVpnCertificateLifetime.renewalDue(entry.status, false))
            assertTrue(entry.name, OpenVpnCertificateLifetime.renewalDue(entry.status, true))
        }
        assertFalse(OpenVpnCertificateLifetime.renewalDue("missing", false))
        assertTrue(OpenVpnCertificateLifetime.renewalDue("missing", true))
    }
}
