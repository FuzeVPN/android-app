package com.fuzevpn.android

import org.junit.Assert.*
import org.junit.Test

class WireGuardRecoveryPolicyTest {
    private var monotonicNanos = 1_000_000_000L
    private var nowMillis = 1_000L
        set(value) {
            monotonicNanos += (value - field).coerceAtLeast(1L) * 1_000_000L
            field = value
        }
    private val policy = WireGuardRecoveryPolicy(monotonicNanos = { monotonicNanos }) { nowMillis }
    private val networks = PhysicalNetworkTracker<String>(monotonicNanos = { monotonicNanos }) { nowMillis }
    private fun sample(rx: Long = 10, tx: Long = 20, handshake: Long? = 100) =
        policy.observe(1, networks.snapshot().generation, TunnelStatistics(rx, tx, handshake))
    private fun start() = startAt(100)
    private fun startAt(handshake: Long) {
        networks.update("wifi", true)
        policy.start(1, networks.snapshot(), TunnelStatistics(10, 20, handshake))
    }
    private fun outage() { networks.update("wifi", false); policy.updateNetwork(networks.snapshot()) }
    private fun restore() { networks.update("wifi", true); policy.updateNetwork(networks.snapshot()) }

    @Test fun lastPhysicalNetworkLossWaitsWithoutPeerProof() {
        start(); outage()
        assertEquals(WireGuardRecoveryPolicy.State.WAITING_NETWORK, policy.state)
        sample(rx = 100, handshake = 200)
        assertEquals(WireGuardRecoveryPolicy.State.WAITING_NETWORK, policy.state)
    }

    @Test fun losingWifiWithCellularAvailableDoesNotInterrupt() {
        start(); networks.update("cellular", true); outage()
        assertEquals(WireGuardRecoveryPolicy.State.CONNECTED, policy.state)
    }

    @Test fun onlyAProvenUnchangedPathCanReuseTheCachedInventory() {
        start()
        assertTrue(policy.stableOn(networks.snapshot()))
        networks.update("cellular", true)
        assertFalse("a queued callback", policy.stableOn(networks.snapshot()))
        policy.updateNetwork(networks.snapshot())
        assertFalse("still connected, waiting for proof", policy.stableOn(networks.snapshot()))
        sample(rx = 20)
        assertFalse(policy.stableOn(networks.snapshot()))
        sample(rx = 30)
        assertTrue(policy.stableOn(networks.snapshot()))
        networks.update("cellular", false)
        outage()
        assertFalse(policy.stableOn(networks.snapshot()))
        restore()
        assertFalse(policy.stableOn(networks.snapshot()))
    }

    /** Wi-Fi lost while cellular was already there: the tunnel stays, on a path nothing has proven yet. */
    private fun leaveWifiForCellular() {
        start(); networks.update("cellular", true); policy.updateNetwork(networks.snapshot()); outage()
    }

    @Test fun aPathTakenWithoutAnOutageHasToProveItself() {
        leaveWifiForCellular()
        assertTrue(policy.readDue)
        assertTrue(policy.probeDue())
        assertFalse("one probe at a time", policy.probeDue())
        sample(tx = 100)
        nowMillis += 5_000; sample(tx = 200)
        assertTrue(policy.probeDue())
        nowMillis += 5_000; sample(tx = 300)
        assertFalse(policy.probeDue())
        nowMillis += 4_000; sample(tx = 300)
        assertEquals(WireGuardRecoveryPolicy.State.CONNECTED, policy.state)
        nowMillis += 1_000; sample(tx = 400)
        assertEquals(WireGuardRecoveryPolicy.State.RECOVERING, policy.state)
        assertTrue("the window already spent counts", policy.unanswered)
        // The last reading is the reference: only something newer proves the tunnel.
        sample(tx = 500)
        assertEquals(WireGuardRecoveryPolicy.State.RECOVERING, policy.state)
        sample(rx = 11, tx = 500)
        assertEquals(WireGuardRecoveryPolicy.State.CONNECTED, policy.state)
        assertFalse(policy.unanswered)
        assertFalse(policy.probeDue())
    }

    @Test fun aPathThatAnswersIsProvenByTheSecondReadingAndLeftAlone() {
        leaveWifiForCellular()
        assertTrue(policy.probeDue())
        // What the previous path delivered last may be read first: no proof of the new one.
        sample(rx = 50, tx = 100)
        assertTrue(policy.readDue)
        nowMillis += 1_000; sample(rx = 60, tx = 100)
        assertFalse(policy.readDue)
        nowMillis += 59_000
        assertFalse(policy.readDue)
        assertFalse(policy.probeDue())
        nowMillis += 1_000
        assertTrue("read now and then", policy.readDue)
        assertEquals(WireGuardRecoveryPolicy.State.CONNECTED, policy.state)
    }

    // Some networks let handshakes through and nothing else: 92 bytes for each answer.
    @Test fun aHandshakeAloneDoesNotProveANewPath() {
        leaveWifiForCellular()
        sample(tx = 100)
        nowMillis += 5_000; sample(tx = 200)
        nowMillis += 5_000; sample(rx = 102, tx = 200, handshake = 101)
        assertEquals(WireGuardRecoveryPolicy.State.CONNECTED, policy.state)
        nowMillis += 5_000; sample(rx = 102, tx = 300, handshake = 101)
        assertEquals(WireGuardRecoveryPolicy.State.RECOVERING, policy.state)
        repeat(10) {
            nowMillis += 15_000; sample(rx = 194 + it * 92L, tx = 500 + it * 148L, handshake = 102L + it)
            nowMillis += 1_000; sample(rx = 194 + it * 92L, tx = 540 + it * 148L, handshake = 102L + it)
            assertEquals("handshake ${it + 1}", WireGuardRecoveryPolicy.State.RECOVERING, policy.state)
        }
        assertTrue(policy.unanswered)
        // The data that follows a handshake is what counts.
        sample(rx = 194 + 9 * 92L + 32, tx = 2_000, handshake = 111)
        assertEquals(WireGuardRecoveryPolicy.State.CONNECTED, policy.state)
    }

    // The node asks for a handshake of its own: what it sends then says no more.
    @Test fun anInitiationOfThePeerIsNoData() {
        val before = TunnelStatistics(10, 20, 100)
        assertFalse(before.copy(receivedBytes = 10 + 148).carriesDataSince(before))
        assertFalse(before.copy(receivedBytes = 10 + 3 * 148).carriesDataSince(before))
        assertFalse(before.copy(receivedBytes = 10 + 92 + 32, latestHandshakeMillis = 101).carriesDataSince(before))
        assertFalse(before.copy(sentBytes = 5_000).carriesDataSince(before))
        // The keepalive it owes 10 s after receiving data, then the shortest data.
        assertTrue(before.copy(receivedBytes = 10 + 32).carriesDataSince(before))
        assertTrue(before.copy(receivedBytes = 10 + 48).carriesDataSince(before))
    }

    // After an outage a handshake is enough, as before: the user is not left waiting. The data that
    // has to follow has its window, and without it this connection does not last.
    @Test fun aHandshakeAfterAnOutageStillHasToBeFollowedByData() {
        start(); outage(); restore(); sample(tx = 100); sample(rx = 102, tx = 200, handshake = 101)
        assertEquals(WireGuardRecoveryPolicy.State.CONNECTED, policy.state)
        assertTrue(policy.probeDue())
        sample(rx = 102, tx = 200, handshake = 101)
        repeat(3) { nowMillis += 5_000; sample(rx = 102, tx = 300L + it * 100, handshake = 101) }
        assertEquals(WireGuardRecoveryPolicy.State.RECOVERING, policy.state)
        nowMillis += 15_000; sample(rx = 194, tx = 700, handshake = 102)
        nowMillis += 1_000; sample(rx = 194, tx = 800, handshake = 102)
        assertEquals("only once", WireGuardRecoveryPolicy.State.RECOVERING, policy.state)
        // Another outage starts over.
        outage(); restore(); sample(rx = 194, tx = 800, handshake = 102); sample(rx = 286, tx = 900, handshake = 103)
        assertEquals(WireGuardRecoveryPolicy.State.CONNECTED, policy.state)
        sample(rx = 286, tx = 900, handshake = 103); sample(rx = 366, tx = 900, handshake = 103)
        assertFalse(policy.probeDue())
        nowMillis += 50_000; sample(rx = 366, tx = 900, handshake = 103)
        assertEquals(WireGuardRecoveryPolicy.State.CONNECTED, policy.state)
    }

    @Test fun aPauseOfTheProcessIsNoSilence() {
        leaveWifiForCellular()
        sample(tx = 100)
        nowMillis += 3_600_000; sample(tx = 200); policy.observe(1, networks.snapshot().generation, null)
        sample(tx = 200)
        assertEquals(WireGuardRecoveryPolicy.State.CONNECTED, policy.state)
        sample(tx = 200)
        assertEquals(WireGuardRecoveryPolicy.State.RECOVERING, policy.state)
    }

    // The keepalive sends every 25 s: a network that does not even take it away carries nothing.
    @Test fun aTunnelThatCannotSendHasLongerToProveItself() {
        leaveWifiForCellular()
        repeat(12) { sample(); nowMillis += 5_000 }
        assertEquals(WireGuardRecoveryPolicy.State.CONNECTED, policy.state)
        sample()
        assertEquals(WireGuardRecoveryPolicy.State.RECOVERING, policy.state)
    }

    @Test fun sleepDoesNotCountInTheWindow() {
        var awake = 0L
        val policy = WireGuardRecoveryPolicy({ monotonicNanos }, { awake }) { nowMillis }
        val statistics = TunnelStatistics(10, 20, 100)
        networks.update("wifi", true); networks.update("cellular", true)
        policy.start(1, networks.snapshot(), statistics)
        networks.update("wifi", false); policy.updateNetwork(networks.snapshot())
        fun read(tx: Long) = policy.observe(1, networks.snapshot().generation, statistics.copy(sentBytes = tx))
        read(100)
        repeat(5) { nowMillis += 600_000; awake += 1_000; read(200) }
        assertEquals(WireGuardRecoveryPolicy.State.CONNECTED, policy.state)
        awake += 10_000; read(200)
        assertEquals(WireGuardRecoveryPolicy.State.RECOVERING, policy.state)
    }

    @Test fun aPeerSilentForThreeMinutesIsAskedForAProof() {
        start()
        nowMillis += 60_000; assertTrue(policy.readDue); sample(tx = 100)
        assertFalse(policy.readDue)
        nowMillis += 60_000; sample(tx = 200)
        nowMillis += 59_000; sample(tx = 300)
        assertFalse(policy.probeDue())
        nowMillis += 1_000; sample(tx = 300)
        assertTrue(policy.probeDue())
        assertEquals(WireGuardRecoveryPolicy.State.CONNECTED, policy.state)
        // It answers: three more minutes from here.
        sample(tx = 400); sample(rx = 11, tx = 400)
        assertFalse(policy.probeDue())
        nowMillis += 179_000; sample(rx = 11, tx = 500)
        assertFalse(policy.probeDue())
    }

    // A network that starts to let only handshakes through: one every 15 s, 92 bytes for each answer.
    @Test fun handshakesRepeatedWithoutDataAreNoAnswer() {
        val at = nowMillis
        startAt(at)
        fun read(count: Int) = sample(rx = 10L + 92 * count, tx = 20L + 5_000 * count, handshake = at + 15_000L * count)
        nowMillis += 60_000; assertTrue(policy.readDue); read(4)
        assertEquals(WireGuardRecoveryPolicy.State.CONNECTED, policy.state)
        assertTrue(policy.probeDue())
        repeat(16) { nowMillis += 1_000; read(4 + it / 15) }
        assertEquals(WireGuardRecoveryPolicy.State.RECOVERING, policy.state)
        // Only the data that comes back ends it.
        nowMillis += 15_000; read(6); nowMillis += 1_000; read(6)
        assertEquals(WireGuardRecoveryPolicy.State.RECOVERING, policy.state)
        sample(rx = 10L + 92 * 6 + 32, tx = 90_000, handshake = at + 15_000L * 6)
        assertEquals(WireGuardRecoveryPolicy.State.CONNECTED, policy.state)
    }

    @Test fun aSessionRenewedInTimeIsAnAnswer() {
        val at = nowMillis
        startAt(at)
        repeat(10) {
            nowMillis += 60_000; sample(rx = 10L + 92 * (it / 2), tx = 20L + 100 * it, handshake = at + 119_000L * (it / 2))
            assertFalse("reading ${it + 1}", policy.probeDue())
        }
        assertEquals(WireGuardRecoveryPolicy.State.CONNECTED, policy.state)
    }

    // One handshake was lost, or the node restarted: the tunnel is asked, answers, and stays connected.
    @Test fun anEarlyHandshakeFollowedByDataChangesNothing() {
        val at = nowMillis
        startAt(at)
        nowMillis += 60_000; sample(rx = 5_000, tx = 900, handshake = at + 40_000)
        assertTrue(policy.probeDue())
        nowMillis += 1_000; sample(rx = 5_000, tx = 1_000, handshake = at + 40_000)
        nowMillis += 1_000; sample(rx = 5_400, tx = 1_000, handshake = at + 40_000)
        assertFalse(policy.readDue); assertFalse(policy.probeDue())
        assertEquals(WireGuardRecoveryPolicy.State.CONNECTED, policy.state)
    }

    @Test fun aTunnelThatSentNothingIsNotSilent() {
        start()
        repeat(10) { nowMillis += 60_000; sample() }
        assertFalse(policy.probeDue())
        assertEquals(WireGuardRecoveryPolicy.State.CONNECTED, policy.state)
    }

    @Test fun aSuspectedTunnelRecoversUntilSomethingNewer() {
        start()
        policy.suspect(TunnelStatistics(10, 500, 100))
        assertEquals(WireGuardRecoveryPolicy.State.RECOVERING, policy.state)
        assertTrue(policy.probeDue())
        assertFalse(policy.unanswered)
        sample(tx = 500)
        assertEquals(WireGuardRecoveryPolicy.State.RECOVERING, policy.state)
        sample(rx = 11, tx = 500)
        assertEquals(WireGuardRecoveryPolicy.State.CONNECTED, policy.state)
        // Without a network, the wait for it is what the user has to see.
        outage(); policy.suspect()
        assertEquals(WireGuardRecoveryPolicy.State.WAITING_NETWORK, policy.state)
    }

    @Test fun oldHandshakeAndOutgoingTrafficCannotConfirmRecovery() {
        start(); outage(); restore(); sample(); sample(tx = 1_000)
        assertEquals(WireGuardRecoveryPolicy.State.RECOVERING, policy.state)
        policy.observe(1, networks.snapshot().generation, null)
        assertEquals(WireGuardRecoveryPolicy.State.RECOVERING, policy.state)
    }

    @Test fun freshHandshakeConfirmsExistingTunnel() {
        start(); outage(); restore(); sample(); sample(handshake = 101)
        assertEquals(WireGuardRecoveryPolicy.State.CONNECTED, policy.state)
    }

    @Test fun newAuthenticatedReceivedBytesConfirmExistingTunnel() {
        start(); outage(); restore(); sample(); sample(rx = 11)
        assertEquals(WireGuardRecoveryPolicy.State.CONNECTED, policy.state)
    }

    @Test fun repeatedOutageRequiresANewBaseline() {
        start(); outage(); restore(); sample(); outage(); restore(); sample(rx = 50)
        assertEquals(WireGuardRecoveryPolicy.State.RECOVERING, policy.state)
        sample(rx = 51)
        assertEquals(WireGuardRecoveryPolicy.State.CONNECTED, policy.state)
    }

    @Test fun fastLossAndReturnAreNotHiddenByQueuedCallbacks() {
        start(); networks.update("wifi", false); networks.update("wifi", true)
        policy.updateNetwork(networks.snapshot())
        assertEquals(WireGuardRecoveryPolicy.State.RECOVERING, policy.state)
    }

    @Test fun samplesFromStoppedOrReplacedTunnelCannotRestoreConnection() {
        start(); outage(); restore(); sample(); policy.stop(); sample(rx = 100)
        assertEquals(WireGuardRecoveryPolicy.State.RECOVERING, policy.state)
        policy.start(2, networks.snapshot()); outage(); restore(); sample(rx = 200)
        assertEquals(WireGuardRecoveryPolicy.State.RECOVERING, policy.state)
    }

    @Test fun networkChangeDuringSamplingRejectsOldProof() {
        start(); outage(); restore(); sample()
        val before = networks.snapshot().generation
        networks.update("wifi", false); networks.update("wifi", true)
        policy.updateNetwork(networks.snapshot())
        policy.observe(1, before, TunnelStatistics(999, 999, 999))
        assertEquals(WireGuardRecoveryPolicy.State.RECOVERING, policy.state)
    }

    @Test fun inventoryRemovesAnUnobservedStartupNetwork() {
        start(); networks.update("startup-outside-callback-scope", true)
        networks.update("wifi", false)
        assertTrue(networks.snapshot().available)
        assertTrue(networks.reconcile(networks.snapshot().generation, emptySet()))
        policy.updateNetwork(networks.snapshot())
        assertEquals(WireGuardRecoveryPolicy.State.WAITING_NETWORK, policy.state)
    }

    @Test fun inventoryCannotOverwriteANewerNetworkCallback() {
        start()
        val before = networks.snapshot().generation
        networks.update("cellular", true)
        assertFalse(networks.reconcile(before, emptySet()))
        assertTrue(networks.snapshot().available)
        outage()
        assertEquals(WireGuardRecoveryPolicy.State.CONNECTED, policy.state)
    }

    // An outage begins with any change that leaves no usable network, seen by a callback or by
    // an inventory; no other change counts one.
    @Test fun aCallbackAndAnInventoryCountAnOutageAlike() {
        fun outages() = networks.snapshot().outageGeneration
        fun inventory(vararg usable: String) = assertTrue(networks.reconcile(networks.snapshot().generation, setOf(*usable)))
        networks.update("wifi", false)                  // never usable: no change
        inventory()                                     // empty before and after: no change
        assertEquals(0L, networks.snapshot().generation)
        assertEquals(0L, outages())
        networks.update("wifi", true); networks.update("cellular", true)
        networks.update("wifi", false)
        assertEquals(0L, outages())
        networks.update("cellular", false)
        assertEquals(1L, outages())
        inventory("wifi", "cellular")
        inventory("cellular")
        inventory("ethernet")
        assertEquals(1L, outages())
        inventory()
        assertEquals(2L, outages())
        inventory("wifi")
        networks.update("wifi", false)
        assertEquals(3L, outages())
        assertEquals(10L, networks.snapshot().generation)
    }

    @Test fun inventoryDetectsLossAndReturnWithoutCallbacks() {
        start()
        networks.reconcile(networks.snapshot().generation, emptySet())
        policy.updateNetwork(networks.snapshot())
        assertEquals(WireGuardRecoveryPolicy.State.WAITING_NETWORK, policy.state)
        networks.reconcile(networks.snapshot().generation, setOf("wifi-returned"))
        policy.updateNetwork(networks.snapshot())
        sample(); sample(tx = 50)
        assertEquals(WireGuardRecoveryPolicy.State.RECOVERING, policy.state)
        sample(rx = 11)
        assertEquals(WireGuardRecoveryPolicy.State.CONNECTED, policy.state)
    }

    @Test fun unchangedInventoryDoesNotInvalidateRecoveryBaseline() {
        start(); outage(); restore(); sample()
        val before = networks.snapshot().generation
        networks.reconcile(before, setOf("wifi"))
        assertEquals(before, networks.snapshot().generation)
        sample(rx = 11)
        assertEquals(WireGuardRecoveryPolicy.State.CONNECTED, policy.state)
    }

    @Test fun handshakeCompletedBeforeFirstRecoverySampleIsAccepted() {
        start(); outage(); restore()
        nowMillis++
        sample(handshake = nowMillis)
        assertEquals(WireGuardRecoveryPolicy.State.CONNECTED, policy.state)
    }

    @Test fun firstRecoverySampleRejectsTheHandshakeFromBeforeTheNetworkReturn() {
        start(); outage()
        nowMillis = 2_000
        restore()
        sample(rx = 100, handshake = 1_999)
        sample(rx = 100, tx = 10_000, handshake = 1_999)
        assertEquals(WireGuardRecoveryPolicy.State.RECOVERING, policy.state)
    }

    @Test fun delayedBridgeWorkUsesTheCallbackTimeRatherThanTheSampleTime() {
        start(); outage()
        nowMillis = 2_000
        networks.update("wifi", true)
        nowMillis = 10_000 // bridge processing was queued after the callback
        policy.updateNetwork(networks.snapshot())
        sample(handshake = 2_001)
        assertEquals(WireGuardRecoveryPolicy.State.CONNECTED, policy.state)
    }

    @Test fun aNewGenerationCannotUseThePreviousReturnHandshakeOnItsFirstSample() {
        start(); outage(); restore()
        nowMillis = 2_000
        networks.update("cellular", true)
        policy.updateNetwork(networks.snapshot())
        sample(handshake = 1_500)
        assertEquals(WireGuardRecoveryPolicy.State.RECOVERING, policy.state)
        nowMillis++
        sample(handshake = 2_001)
        assertEquals(WireGuardRecoveryPolicy.State.CONNECTED, policy.state)
    }

    @Test fun firstRecoverySampleWithNoTimestampStillNeedsDifferentialProof() {
        policy.start(1, PhysicalNetworkSnapshot(true, 1))
        policy.updateNetwork(PhysicalNetworkSnapshot(false, 2, 1))
        policy.updateNetwork(PhysicalNetworkSnapshot(true, 3, 1))
        policy.observe(1, 3, TunnelStatistics(100, 200, Long.MAX_VALUE))
        assertEquals(WireGuardRecoveryPolicy.State.RECOVERING, policy.state)
        policy.observe(1, 3, TunnelStatistics(101, 200, Long.MAX_VALUE))
        assertEquals(WireGuardRecoveryPolicy.State.CONNECTED, policy.state)
    }

    @Test fun noOpInventoryAndCallbacksPreserveTheNetworkTimestamp() {
        start()
        val before = networks.snapshot()
        nowMillis = 2_000
        networks.update("wifi", true)
        assertTrue(networks.reconcile(before.generation, setOf("wifi")))
        assertEquals(before, networks.snapshot())
        networks.reconcile(before.generation, emptySet())
        assertEquals(2_000L, networks.snapshot().changedAtMillis)
    }

    @Test fun inventoryReturnCanProveAnAlreadyCompletedHandshakeOnItsFirstRead() {
        start()
        networks.reconcile(networks.snapshot().generation, emptySet())
        policy.updateNetwork(networks.snapshot())
        nowMillis = 2_000
        networks.reconcile(networks.snapshot().generation, setOf("cellular"))
        policy.updateNetwork(networks.snapshot())
        nowMillis++
        sample(handshake = 2_001)
        assertEquals(WireGuardRecoveryPolicy.State.CONNECTED, policy.state)
    }

    @Test fun aPreviousHandshakeInTheFutureAfterClockRollbackCannotProveTheFirstReturnSample() {
        start(); outage()
        nowMillis = 100
        restore()
        nowMillis = 200
        sample(handshake = 1_000)
        sample(tx = 1_000, handshake = 1_000)
        assertEquals(WireGuardRecoveryPolicy.State.RECOVERING, policy.state)
        sample(rx = 11, handshake = 1_000)
        assertEquals(WireGuardRecoveryPolicy.State.CONNECTED, policy.state)
    }

    @Test fun handshakeInTheSameMillisecondAsTheReturnIsAmbiguousAndNeedsMoreProof() {
        start(); outage(); restore()
        sample(handshake = nowMillis)
        assertEquals(WireGuardRecoveryPolicy.State.RECOVERING, policy.state)
        sample(rx = 11, handshake = nowMillis)
        assertEquals(WireGuardRecoveryPolicy.State.CONNECTED, policy.state)
    }

    @Test fun firstFreshHandshakeStillRequiresTheCurrentInstanceAndNetworkGeneration() {
        start(); outage(); restore()
        nowMillis++
        val physical = networks.snapshot()
        val fresh = TunnelStatistics(100, 200, nowMillis)
        policy.observe(2, physical.generation, fresh)
        assertEquals(WireGuardRecoveryPolicy.State.RECOVERING, policy.state)
        policy.observe(1, physical.generation - 1, fresh)
        assertEquals(WireGuardRecoveryPolicy.State.RECOVERING, policy.state)
        policy.observe(1, physical.generation, fresh)
        assertEquals(WireGuardRecoveryPolicy.State.CONNECTED, policy.state)
    }

    @Test fun aConnectedReadReplacesStaleActivationStatisticsAsThePreLossVeto() {
        start()                                         // activation handshake 100
        sample(rx = 50, handshake = 5_000)              // UI read: a stamp ahead of this clock
        outage()
        nowMillis = 2_000
        restore()
        nowMillis = 6_001
        sample(rx = 50, handshake = 5_000)
        assertEquals(WireGuardRecoveryPolicy.State.RECOVERING, policy.state)
        sample(rx = 51, handshake = 5_000)
        assertEquals(WireGuardRecoveryPolicy.State.CONNECTED, policy.state)
    }

    @Test fun aConnectedReadRightAfterStartKeepsTheFirstReadProof() {
        start()
        sample(rx = 50, handshake = 150)                // read before any network update
        outage()
        nowMillis = 2_000
        restore()
        nowMillis++
        sample(rx = 50, handshake = nowMillis)
        assertEquals(WireGuardRecoveryPolicy.State.CONNECTED, policy.state)
    }

    @Test fun staleActivationStatisticsAndAStepWhileConnectedCannotProveTheFirstRead() {
        start()                                         // activation handshake 100 at 1 000
        networks.update("cellular", true); policy.updateNetwork(networks.snapshot())
        nowMillis = 5_000                               // a rekey stamped 5 000 is never read
        policy.updateNetwork(networks.snapshot())
        nowMillis = 3_000                               // 2 s backward step while CONNECTED
        policy.updateNetwork(networks.snapshot())
        networks.update("wifi", false); policy.updateNetwork(networks.snapshot())
        assertEquals(WireGuardRecoveryPolicy.State.CONNECTED, policy.state)
        networks.update("cellular", false); policy.updateNetwork(networks.snapshot())
        nowMillis = 4_000
        restore()
        nowMillis = 5_500
        sample(handshake = 5_000)
        assertEquals(WireGuardRecoveryPolicy.State.RECOVERING, policy.state)
        sample(rx = 11, handshake = 5_000)
        assertEquals(WireGuardRecoveryPolicy.State.CONNECTED, policy.state)
    }
}
