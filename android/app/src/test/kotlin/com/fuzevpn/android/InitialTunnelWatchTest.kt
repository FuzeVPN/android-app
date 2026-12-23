package com.fuzevpn.android

import com.fuzevpn.android.InitialTunnelWatch.Action
import org.junit.Assert.assertEquals
import org.junit.Test

class InitialTunnelWatchTest {
    private val activation = TunnelStatistics(receivedBytes = 20, sentBytes = 40, latestHandshakeMillis = 100)
    private val sent = activation.copy(sentBytes = 80)
    private val received = sent.copy(receivedBytes = 50)
    private var time = 0L
    private var watch = InitialTunnelWatch(activation) { time }

    private fun at(millis: Long, stats: TunnelStatistics?, expected: Action) {
        time = millis
        assertEquals("at $millis ms", expected, watch.sample(stats))
    }

    @Test fun outgoingProbesWithoutAnyResponseFreezeAfterFifteenSeconds() {
        at(1_000, sent, Action.WAIT)
        at(4_999, sent, Action.WAIT)
        at(5_000, sent, Action.PROBE)
        at(5_001, sent.copy(sentBytes = 100), Action.WAIT)
        at(10_000, sent.copy(sentBytes = 100), Action.PROBE)
        at(14_999, sent.copy(sentBytes = 120), Action.WAIT)
        at(15_000, sent.copy(sentBytes = 120), Action.FROZEN)
    }

    @Test fun anIdlePeerDoesNotFailEvenWhenNoProbeCouldBeSent() {
        at(5_000, activation, Action.PROBE)
        at(10_000, activation, Action.PROBE)
        at(15_000, activation, Action.HEALTHY)
    }

    @Test fun lateTransmissionDoesNotInheritIdleTime() {
        at(5_000, activation, Action.PROBE)
        at(10_000, activation, Action.PROBE)
        at(11_000, sent, Action.WAIT)
        at(15_000, sent, Action.WAIT)
        at(25_000, sent, Action.FROZEN)
    }

    @Test fun anEarlyReplyFollowedBySilenceStartsAFreshWindow() {
        at(1_000, received, Action.WAIT)
        at(5_000, received, Action.PROBE)
        val pending = received.copy(sentBytes = 120)
        at(6_000, pending, Action.WAIT)
        at(10_000, pending, Action.PROBE)
        at(19_999, pending, Action.WAIT)
        at(20_000, pending, Action.FROZEN)
    }

    @Test fun successfulTrafficStopsMonitoringEarly() {
        at(1_000, received, Action.WAIT)
        at(2_000, received.copy(receivedBytes = 70), Action.WAIT)
        at(5_000, received.copy(receivedBytes = 80), Action.HEALTHY)
    }

    @Test fun replyAtTheDeadlineWinsOverTheTimer() {
        at(1_000, sent, Action.WAIT)
        at(15_000, received, Action.HEALTHY)
    }

    @Test fun missingPeerOrTransientFailureAtTheDeadlineIsNotAFailure() {
        at(1_000, sent, Action.WAIT)
        at(15_000, null, Action.WAIT)
        at(16_000, TunnelStatistics(), Action.WAIT)
        at(17_000, received, Action.HEALTHY)
    }

    @Test fun aMissingSampleDoesNotEraseUnansweredTraffic() {
        at(1_000, sent, Action.WAIT)
        at(5_000, null, Action.PROBE)
        at(10_000, TunnelStatistics(), Action.PROBE)
        at(15_000, sent, Action.FROZEN)
    }

    @Test fun withoutAnActivationReadingFirstSampleIsOnlyABaseline() {
        watch = InitialTunnelWatch(null) { time }
        at(1_000, sent, Action.WAIT)
        at(15_000, sent, Action.HEALTHY)
    }

    @Test fun changedOutboundNeverInheritsAFreeze() {
        at(1_000, sent, Action.WAIT)
        at(15_000, sent.copy(outboundGeneration = 1), Action.HEALTHY)
    }

    @Test fun resettingEitherCounterDiscardsOldTraffic() {
        at(1_000, sent, Action.WAIT)
        at(15_000, sent.copy(receivedBytes = 0, sentBytes = 180), Action.HEALTHY)
    }

    @Test fun delayedObserverDoesNotSendCatchUpProbes() {
        at(11_000, sent, Action.PROBE)
        at(11_001, sent, Action.WAIT)
        at(15_000, sent, Action.FROZEN)
    }

    // Some networks let handshakes through and nothing else: the answer to a new one is no traffic.
    @Test fun aHandshakeAloneIsNoAnswer() {
        at(1_000, sent, Action.WAIT)
        at(5_000, sent, Action.PROBE)
        at(10_000, sent, Action.PROBE)
        val again = sent.copy(receivedBytes = 112, sentBytes = 228, latestHandshakeMillis = 200)
        at(14_000, again, Action.WAIT)
        at(15_000, again, Action.FROZEN)
    }

    // The process was paused between two samples: what the second one shows as sent may have left a
    // moment ago, and its answer is still to come.
    @Test fun aSingleSampleNeverEstablishesAFreeze() {
        at(1_000, activation, Action.WAIT)
        at(29_000, sent, Action.WAIT)
        at(30_000, received, Action.HEALTHY)
    }

    @Test fun aPausedObserverStillSeesAFreeze() {
        at(1_000, activation, Action.WAIT)
        at(29_000, sent, Action.WAIT)
        at(30_000, sent, Action.FROZEN)
    }

    @Test fun unavailableStatisticsCannotKeepTheInitialObserverAliveForever() {
        at(1_000, sent, Action.WAIT)
        at(15_000, null, Action.WAIT)
        at(30_000, null, Action.HEALTHY)
    }
}
