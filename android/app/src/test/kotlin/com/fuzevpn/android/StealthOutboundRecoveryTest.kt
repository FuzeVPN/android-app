package com.fuzevpn.android

import com.fuzevpn.android.StealthOutboundRecovery.Action
import com.fuzevpn.android.WireGuardRecoveryPolicy.State
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * When a tunnel through the stealth engine replaces its outbound (furtif contract §2.4): on entering
 * RECOVERING or at a new outage, from the first candidate, never twice within the debounce; then,
 * without proof, the next candidate every 20 s, with a growing pause after each whole round.
 */
class StealthOutboundRecoveryTest {
    private var now = 0L
    private val recovery = StealthOutboundRecovery({ now })

    private fun at(millis: Long, state: State, outage: Long = 0, candidates: Int = 3): Action {
        now = millis
        return recovery.next(state, outage, candidates)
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
        assertEquals(Action.NONE, at(20_999, State.RECOVERING))
        assertEquals(Action.NEXT, at(21_000, State.RECOVERING))
        assertEquals(Action.NEXT, at(41_000, State.RECOVERING))
        // The third switch completes a round of three: the pause then grows (20 s + 5 s, + 10 s...).
        assertEquals(Action.NEXT, at(61_000, State.RECOVERING))
        assertEquals(Action.NONE, at(85_999, State.RECOVERING))
        assertEquals(Action.NEXT, at(86_000, State.RECOVERING))
        // Proof again: the round starts over, and nothing moves while connected.
        assertEquals(Action.NONE, at(90_000, State.CONNECTED))
        assertEquals(Action.NONE, at(200_000, State.CONNECTED))
        assertEquals(Action.RESTART, at(201_000, State.RECOVERING))
        assertEquals(Action.NEXT, at(221_000, State.RECOVERING))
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
        assertEquals(Action.NEXT, at(21_000, State.RECOVERING))
        assertEquals(Action.NEXT, at(41_000, State.RECOVERING))
        assertEquals(Action.RESTART, at(50_000, State.RECOVERING, outage = 1))
        // Three switches from the first candidate before the round of three is complete.
        assertEquals(Action.NEXT, at(70_000, State.RECOVERING, outage = 1))
        assertEquals(Action.NEXT, at(90_000, State.RECOVERING, outage = 1))
        assertEquals(Action.NEXT, at(110_000, State.RECOVERING, outage = 1))
        assertEquals(Action.NONE, at(134_999, State.RECOVERING, outage = 1))
        assertEquals(Action.NEXT, at(135_000, State.RECOVERING, outage = 1))
    }

    // No usable candidate (entries past valid_until): the RESTART entering RECOVERING keeps the outbound
    // in place, so a NEXT must still come after a window without proof, for the bridge to act there
    // (Automatique goes back to its node, Stealth says that its recovery is stalled and keeps its
    // tunnel); a tunnel proven again in between gets none.
    @Test fun withoutAnyCandidateANextStillFollowsAWindowWithoutProof() {
        recovery.start(0)
        assertEquals(Action.NONE, at(0, State.CONNECTED, candidates = 0))
        assertEquals(Action.RESTART, at(1_000, State.RECOVERING, candidates = 0))
        assertEquals(Action.NONE, at(20_999, State.RECOVERING, candidates = 0))
        assertEquals(Action.NEXT, at(21_000, State.RECOVERING, candidates = 0))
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
