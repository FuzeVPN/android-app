package com.fuzevpn.android

import com.fuzevpn.android.StealthOutboundRecovery.Action
import com.fuzevpn.android.WireGuardRecoveryPolicy.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * When a tunnel through the stealth engine replaces its outbound (furtif contract §2.4): on entering
 * RECOVERING or at a new outage, from the first candidate, never twice within the debounce; then,
 * without proof, the next candidate every 8 s, with a growing pause after each whole round.
 */
class StealthOutboundRecoveryTest {
    private var now = 0L
    private val recovery = StealthOutboundRecovery({ now })

    private fun at(millis: Long, state: State, outage: Long = 0, candidates: Int = 3, networks: Long = 0,
                   refused: Boolean = false): Action {
        now = millis
        val action = recovery.next(state, outage, networks)
        if (action != Action.NONE && !refused) {
            if (candidates == 0) recovery.unavailable() else {
                recovery.entriesReady(action == Action.NEXT, candidates)
                recovery.opened()
            }
        }
        return action
    }

    @Test fun aRefusedReadDefersTheAttemptWithoutUsingACandidate() {
        recovery.start(0)
        assertEquals(Action.RESTART, at(0, State.RECOVERING, refused = true))
        assertEquals(Action.NONE, at(4_999, State.RECOVERING))
        assertEquals(Action.RESTART, at(5_000, State.RECOVERING, candidates = 2))
        assertEquals(Action.NEXT, at(13_000, State.RECOVERING, refused = true))
        assertEquals(Action.NONE, at(20_999, State.RECOVERING))
        assertEquals(Action.NEXT, at(21_000, State.RECOVERING, candidates = 2))
        assertFalse(recovery.triedEveryCandidate)
        assertEquals(Action.NONE, at(28_999, State.RECOVERING))
        assertEquals(Action.NEXT, at(29_000, State.RECOVERING, candidates = 2))
        assertTrue(recovery.triedEveryCandidate)
    }

    @Test fun aRenewedListStartsWithAWholeWindowAfterTheSwitchCompletes() {
        recovery.follow(0)
        assertEquals(Action.NEXT, at(8_000, State.RECOVERING, candidates = 2))
        now = 16_000
        assertEquals(Action.NEXT, recovery.next(State.RECOVERING, 0))
        recovery.entriesReady(continued = false, candidates = 2)
        now += 4_000
        recovery.opened()
        assertFalse(recovery.triedEveryCandidate)
        assertEquals(Action.NONE, at(27_999, State.RECOVERING))
        assertEquals(Action.NEXT, at(28_000, State.RECOVERING, candidates = 2))
        assertFalse(recovery.triedEveryCandidate)
        assertEquals(Action.NEXT, at(36_000, State.RECOVERING, candidates = 2))
        assertTrue(recovery.triedEveryCandidate)
    }

    @Test fun aRefusedIpv6ListDoesNotEraseTheWindowOfTheIpv4CandidateStillInPlace() {
        recovery.start(0)
        assertEquals(Action.RESTART, at(0, State.RECOVERING, candidates = 1))
        now = 8_000L
        assertEquals(Action.NEXT, recovery.next(State.RECOVERING, 0))
        recovery.entriesReady(continued = false, candidates = 2)
        assertFalse(recovery.triedEveryCandidate)
        // The worker refused the new list (no opened call). The IPv6 route disappears
        // without a physical inventory change. Automatique need not reopen IPv4.
        assertEquals(Action.NONE, at(15_999L, State.RECOVERING))
        now = 16_000L
        assertEquals(Action.NEXT, recovery.next(State.RECOVERING, 0))
        recovery.entriesReady(continued = true, candidates = 1)
        assertTrue(recovery.triedEveryCandidate)
    }

    @Test fun onlyOpenedCandidatesCountAndTheLastWindowNeedsNoFurtherOpening() {
        recovery.start(0)
        assertEquals(Action.RESTART, at(0, State.RECOVERING, candidates = 2))
        for (time in listOf(8_000L, 16_000L, 24_000L)) {
            now = time
            assertEquals(Action.NEXT, recovery.next(State.RECOVERING, 0))
            recovery.entriesReady(continued = true, candidates = 2)
            assertFalse("the engine has not yet opened the second candidate", recovery.triedEveryCandidate)
        }
        recovery.opened()
        assertEquals(Action.NONE, at(31_999, State.RECOVERING))
        now = 32_000L
        assertEquals(Action.NEXT, recovery.next(State.RECOVERING, 0))
        recovery.entriesReady(continued = true, candidates = 2)
        assertTrue(recovery.triedEveryCandidate)
    }

    @Test fun aStalledManualRecoverySpacesItsReadsWithoutCompletingAnyRound() {
        recovery.start(0)
        val reads = (0 until 600).filter { second ->
            val action = at(second * 1_000L, State.RECOVERING, candidates = 0)
            assertFalse(recovery.triedEveryCandidate)
            action != Action.NONE
        }
        assertEquals(listOf(0, 8, 21, 39, 67, 115, 183, 251, 319, 387, 455, 523, 591), reads)
        assertEquals(Action.NONE, at(600_000L, State.RECOVERING, networks = 1))
        assertEquals(Action.NONE, at(607_999L, State.RECOVERING, networks = 1))
        assertEquals(Action.NEXT, at(608_000L, State.RECOVERING, networks = 1))
    }

    @Test fun expiryOnTheWorkerKeepsTheReadPauseUntilACandidateOpens() {
        recovery.start(0)
        assertEquals(Action.RESTART, at(0, State.RECOVERING, candidates = 0))
        for (time in listOf(8_000L, 21_000L)) {
            now = time
            assertEquals(Action.NEXT, recovery.next(State.RECOVERING, 0))
            recovery.entriesReady(continued = false, candidates = 2)
            recovery.unavailable()
        }
        assertEquals(Action.NONE, at(38_999, State.RECOVERING))
        assertEquals(Action.NEXT, at(39_000, State.RECOVERING, candidates = 2))
        assertFalse(recovery.triedEveryCandidate)
        assertEquals(Action.NONE, at(46_999, State.RECOVERING))
        assertEquals(Action.NEXT, at(47_000, State.RECOVERING, candidates = 2))
        assertFalse(recovery.triedEveryCandidate)
    }

    /** Two rounds without an answer, the last switch at 63 s: the next one would come 18 s later. */
    private fun twoRoundsWithoutProof() {
        recovery.start(0)
        assertEquals(Action.RESTART, at(1_000, State.RECOVERING, candidates = 1))
        assertEquals(Action.NEXT, at(9_000, State.RECOVERING, candidates = 1))
        assertEquals(Action.NEXT, at(63_000, State.RECOVERING, candidates = 1))
        assertEquals(Action.NONE, at(80_000, State.RECOVERING, candidates = 1))
    }

    // The pauses grew on a network that blocked every candidate, and say nothing of another one.
    @Test fun anotherNetworkWithoutAnOutageGivesEachCandidateAPlainWindowAgain() {
        twoRoundsWithoutProof()
        assertTrue(recovery.triedEveryCandidate)
        assertEquals(Action.NONE, at(80_500, State.RECOVERING, networks = 1))
        assertFalse(recovery.triedEveryCandidate)
        // The candidate in place first has its own window there.
        assertEquals(Action.NONE, at(88_499, State.RECOVERING, networks = 1))
        assertEquals(Action.NEXT, at(88_500, State.RECOVERING, networks = 1))
        assertEquals(Action.NEXT, at(96_500, State.RECOVERING, networks = 1))
        // Networks that come and go do not put the next candidate off for ever.
        assertEquals(Action.NONE, at(100_000, State.RECOVERING, networks = 2))
        assertEquals(Action.NEXT, at(104_500, State.RECOVERING, networks = 3))
        // Two switches on network 1 cannot count towards the three needed on network 3.
        assertFalse(recovery.triedEveryCandidate)
        assertEquals(Action.NEXT, at(112_500, State.RECOVERING, networks = 3))
        assertEquals(Action.NEXT, at(120_500, State.RECOVERING, networks = 3))
        assertTrue(recovery.triedEveryCandidate)
    }

    @Test fun theNetworkAfterAnOutageStartsWithoutTheEarlierPauses() {
        twoRoundsWithoutProof()
        assertEquals(Action.NONE, at(81_000, State.WAITING_NETWORK, outage = 1, networks = 1))
        // The restart that the outage calls for is not put off either.
        assertEquals(Action.RESTART, at(82_000, State.RECOVERING, outage = 1, networks = 2))
        assertEquals(Action.NONE, at(89_999, State.RECOVERING, outage = 1, networks = 2))
        assertEquals(Action.NEXT, at(90_000, State.RECOVERING, outage = 1, networks = 2))
    }

    @Test fun nothingHappensWhileConnectedOnTheSameNetworkOrBeforeTheStart() {
        assertEquals(Action.NONE, at(0, State.RECOVERING))
        recovery.start(outageGeneration = 0)
        for (time in 0L..600_000L step 1_000L) assertEquals(Action.NONE, at(time, State.CONNECTED))
    }

    @Test fun enteringRecoveringRestartsFromTheFirstCandidateThenMovesOnWithoutProof() {
        recovery.start(0)
        assertEquals(Action.NONE, at(0, State.CONNECTED))
        assertEquals(Action.RESTART, at(1_000, State.RECOVERING))
        assertEquals(Action.NONE, at(8_999, State.RECOVERING))
        assertEquals(Action.NEXT, at(9_000, State.RECOVERING))
        assertEquals(Action.NEXT, at(17_000, State.RECOVERING))
        // The third window completes the round: the pause then grows (8 s + 5 s, + 10 s...).
        assertEquals(Action.NEXT, at(25_000, State.RECOVERING))
        assertEquals(Action.NONE, at(37_999, State.RECOVERING))
        assertEquals(Action.NEXT, at(38_000, State.RECOVERING))
        // Proof again: the round starts over, and nothing moves while connected.
        assertEquals(Action.NONE, at(90_000, State.CONNECTED))
        assertEquals(Action.NONE, at(200_000, State.CONNECTED))
        assertEquals(Action.RESTART, at(201_000, State.RECOVERING))
        assertEquals(Action.NEXT, at(209_000, State.RECOVERING))
    }

    // Automatique leaves the engine only then (AndroidVpnBridge.tryOtherPathLocked).
    @Test fun everyCandidateIsTriedOnceTheLastOneHadItsWindow() {
        recovery.start(0)
        assertEquals(Action.RESTART, at(1_000, State.RECOVERING))
        assertEquals(Action.NEXT, at(9_000, State.RECOVERING))
        assertEquals(Action.NEXT, at(17_000, State.RECOVERING))
        assertEquals(Action.NONE, at(24_999, State.RECOVERING))
        assertFalse(recovery.triedEveryCandidate)
        assertEquals(Action.NEXT, at(25_000, State.RECOVERING))
        assertTrue(recovery.triedEveryCandidate)
        // Another network: each one has its window again.
        assertEquals(Action.RESTART, at(60_000, State.RECOVERING, outage = 1))
        assertFalse(recovery.triedEveryCandidate)
        // The same after a proof, on the same network.
        assertEquals(Action.NEXT, at(73_000, State.RECOVERING, outage = 1, candidates = 1))
        assertTrue(recovery.triedEveryCandidate)
        assertEquals(Action.NONE, at(75_000, State.CONNECTED, outage = 1))
        assertEquals(Action.RESTART, at(90_000, State.RECOVERING, outage = 1))
        assertFalse(recovery.triedEveryCandidate)
    }

    // A tunnel that already recovers, on the network it has: its candidate has not to be opened again.
    @Test fun aCandidateJustOpenedInARecoveryHasItsWholeWindow() {
        now = 100_000
        recovery.follow(outageGeneration = 2)
        assertEquals(Action.NONE, at(107_999, State.RECOVERING, outage = 2))
        assertEquals(Action.NEXT, at(108_000, State.RECOVERING, outage = 2))
        assertEquals(Action.NEXT, at(116_000, State.RECOVERING, outage = 2))
        assertFalse(recovery.triedEveryCandidate)
        assertEquals(Action.NEXT, at(124_000, State.RECOVERING, outage = 2))
        assertTrue(recovery.triedEveryCandidate)
        recovery.follow(outageGeneration = 2)
        assertFalse(recovery.triedEveryCandidate)
        // A new outage opens the first one again, as for any other tunnel.
        assertEquals(Action.NONE, at(126_000, State.WAITING_NETWORK, outage = 3))
        assertEquals(Action.RESTART, at(130_000, State.RECOVERING, outage = 3))
    }

    @Test fun aCandidateThatFrozeLeavesItsTurnAtOnce() {
        now = 100_000
        recovery.follow(outageGeneration = 0, waitedMillis = 15_000)
        assertEquals(Action.NEXT, at(100_000, State.RECOVERING))
        assertEquals(Action.NONE, at(107_999, State.RECOVERING))
        assertEquals(Action.NEXT, at(108_000, State.RECOVERING))
    }

    @Test fun aNewOutageRestartsOnceTheNetworkIsBackAndNeverWithinTheDebounce() {
        recovery.start(0)
        assertEquals(Action.NONE, at(0, State.CONNECTED))
        // No network: nothing reaches an entry, the restart waits for the network.
        assertEquals(Action.NONE, at(1_000, State.WAITING_NETWORK, outage = 1))
        assertEquals(Action.RESTART, at(2_000, State.RECOVERING, outage = 1))
        // Another outage right after: debounced, then done once the debounce has passed.
        assertEquals(Action.NONE, at(3_000, State.WAITING_NETWORK, outage = 2))
        assertEquals(Action.NONE, at(4_000, State.RECOVERING, outage = 2))
        assertEquals(Action.RESTART, at(7_000, State.RECOVERING, outage = 2))
        // The bridge can see a new outage and prove the same path again in a single reading.
        assertEquals(Action.NONE, at(8_000, State.CONNECTED, outage = 2))
        assertEquals(Action.NONE, at(30_000, State.CONNECTED, outage = 3))
        assertEquals(Action.NONE, at(60_000, State.CONNECTED, outage = 3))
    }

    @Test fun proofDuringTheDebounceCancelsTheDeferredRestartOnly() {
        recovery.start(0)
        assertEquals(Action.RESTART, at(0, State.RECOVERING, outage = 1))
        assertEquals(Action.NEXT, at(20_000, State.RECOVERING, outage = 1))
        assertEquals(Action.NONE, at(21_000, State.WAITING_NETWORK, outage = 2))
        assertEquals(Action.NONE, at(22_000, State.RECOVERING, outage = 2))
        assertEquals(Action.NONE, at(23_000, State.CONNECTED, outage = 2))
        assertEquals(Action.NONE, at(25_000, State.CONNECTED, outage = 2))
        assertEquals(Action.NONE, at(60_000, State.CONNECTED, outage = 2))
        assertEquals(Action.RESTART, at(61_000, State.RECOVERING, outage = 3))
    }

    // A restart goes back to the first candidate: the round counts from there, the switches made
    // before it are not part of it.
    @Test fun aRestartWithinARoundStartsTheRoundOver() {
        recovery.start(0)
        assertEquals(Action.NONE, at(0, State.CONNECTED))
        assertEquals(Action.RESTART, at(1_000, State.RECOVERING))
        assertEquals(Action.NEXT, at(9_000, State.RECOVERING))
        assertEquals(Action.NEXT, at(17_000, State.RECOVERING))
        assertEquals(Action.RESTART, at(50_000, State.RECOVERING, outage = 1))
        // Three switches from the first candidate before the round of three is complete.
        assertEquals(Action.NEXT, at(58_000, State.RECOVERING, outage = 1))
        assertEquals(Action.NEXT, at(66_000, State.RECOVERING, outage = 1))
        assertEquals(Action.NEXT, at(74_000, State.RECOVERING, outage = 1))
        assertEquals(Action.NONE, at(86_999, State.RECOVERING, outage = 1))
        assertEquals(Action.NEXT, at(87_000, State.RECOVERING, outage = 1))
    }

    // No usable candidate (entries past valid_until): the RESTART entering RECOVERING keeps the outbound
    // in place, so a NEXT must still come after a window without proof, for the bridge to act there
    // (Automatique goes back to its node, Stealth says that its recovery is stalled and keeps its
    // tunnel); a tunnel proven again in between gets none.
    @Test fun withoutAnyCandidateANextStillFollowsAWindowWithoutProof() {
        recovery.start(0)
        assertEquals(Action.NONE, at(0, State.CONNECTED, candidates = 0))
        assertEquals(Action.RESTART, at(1_000, State.RECOVERING, candidates = 0))
        assertEquals(Action.NONE, at(8_999, State.RECOVERING, candidates = 0))
        assertEquals(Action.NEXT, at(9_000, State.RECOVERING, candidates = 0))
        assertEquals(Action.RESTART, at(30_000, State.RECOVERING, outage = 1, candidates = 0))
        assertEquals(Action.NONE, at(40_000, State.CONNECTED, outage = 1, candidates = 0))
        for (time in 41_000L..600_000L step 1_000L) {
            assertEquals(Action.NONE, at(time, State.CONNECTED, outage = 1, candidates = 0))
        }
    }

    @Test fun stoppedItDecidesNothing() {
        recovery.start(0)
        recovery.stop()
        assertEquals(Action.NONE, at(1_000, State.RECOVERING, outage = 4))
        assertEquals(Action.NONE, at(60_000, State.RECOVERING, outage = 4))
    }
}
