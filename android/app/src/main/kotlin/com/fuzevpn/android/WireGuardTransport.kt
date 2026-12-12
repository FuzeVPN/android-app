package com.fuzevpn.android

import com.fuzevpn.android.stealth.StealthCandidate
import com.fuzevpn.android.stealth.StealthEntries

/**
 * How a WireGuard tunnel reaches its node, as Flutter asks it (connectWireGuard "transport"). This
 * is the preference the tile and the resume record keep, never the transport that won: DIRECT the
 * node's endpoint only; STEALTH through the stealth engine only; AUTO the endpoint first, then the
 * stealth engine in the same tunnel when no handshake came, as DIRECT without usable entries.
 */
internal enum class WireGuardTransport(val wireValue: String) {
    DIRECT("direct"),
    STEALTH("stealth"),
    AUTO("auto"),
    ;

    companion object {
        fun fromWireValue(value: String?): WireGuardTransport? = entries.firstOrNull { it.wireValue == value }
    }
}

/**
 * What one connection may try through the stealth engine: the account's entries, usable for the
 * request's device, location and endpoint, as the bridge read them from their encrypted slot.
 */
internal class StealthPlan(
    val entries: StealthEntries,
    /** The physical network has an IPv6 default route: the entries' IPv6 addresses are tried too. */
    val ipv6Route: Boolean,
    /** A physical network is present (INTERNET and NOT_VPN, validated or not). */
    val networkPresent: () -> Boolean,
) {
    val candidates: List<StealthCandidate> get() = entries.candidates(ipv6Route)

    override fun toString() = "StealthPlan(redacted)"
}

/**
 * When a connected tunnel restarts its stealth outbound (furtif contract §2.4): once on entering
 * RECOVERING, or when the physical outage generation changes, never twice within [debounceMillis],
 * from the first candidate (the node's entry: the relay stays the last resort, stealth-api.md
 * « Ordre d'essai »); in RECOVERING without proof, the next candidate in that order every
 * [candidateMillis], back to the first after the last, and after a whole round the same with a
 * growing pause (reconnectBackoffMillis). A fresh proof cancels any restart still pending. Used under the
 * bridge's tunnel mutex, from its recovery refresh; a monotonic clock.
 */
internal class StealthOutboundRecovery(
    private val nowMillis: () -> Long,
    private val debounceMillis: Long = DEBOUNCE_MS,
    private val candidateMillis: Long = CANDIDATE_MS,
) {
    /** RESTART: the first candidate again; NEXT: the one after the current candidate. */
    enum class Action { NONE, RESTART, NEXT }

    private var outageGeneration: Long? = null
    private var recovering = false
    private var restartPending = false
    private var lastActionAt: Long? = null
    private var switchesThisRound = 0
    private var rounds = 0

    fun start(outageGeneration: Long) {
        this.outageGeneration = outageGeneration
        recovering = false
        restartPending = false
        lastActionAt = null
        switchesThisRound = 0
        rounds = 0
    }

    fun stop() {
        outageGeneration = null
    }

    /** What to do now: [state] is the tunnel's recovery state, [candidates] how many the tunnel can try. */
    fun next(state: WireGuardRecoveryPolicy.State, outage: Long, candidates: Int): Action {
        val known = outageGeneration ?: return Action.NONE
        val now = nowMillis()
        if (outage != known) {
            outageGeneration = outage
            restartPending = true
        }
        when (state) {
            WireGuardRecoveryPolicy.State.CONNECTED -> {
                // The bridge observes the peer before asking for an action. Even a new outage may
                // already have a fresh proof. A deferred RESTART would replace that working path
                // and leave its unproven replacement labelled CONNECTED, without a NEXT.
                restartPending = false
                recovering = false
                switchesThisRound = 0
                rounds = 0
                return Action.NONE
            }
            WireGuardRecoveryPolicy.State.WAITING_NETWORK -> {
                // Nothing reaches an entry without a network: act once it is back.
                recovering = false
                return Action.NONE
            }
            WireGuardRecoveryPolicy.State.RECOVERING -> if (!recovering) {
                recovering = true
                restartPending = true
            }
        }
        val since = lastActionAt?.let { now - it }
        if (restartPending) {
            if (since != null && since < debounceMillis) return Action.NONE
            restartPending = false
            lastActionAt = now
            // Back to the first candidate: a round counts from there.
            switchesThisRound = 0
            return Action.RESTART
        }
        if (!recovering || since == null) return Action.NONE
        val pause = candidateMillis + if (rounds == 0) 0L else reconnectBackoffMillis(rounds - 1)
        if (since < pause) return Action.NONE
        lastActionAt = now
        if (++switchesThisRound >= candidates.coerceAtLeast(1)) {
            switchesThisRound = 0
            rounds++
        }
        return Action.NEXT
    }

    private companion object {
        const val DEBOUNCE_MS = 5_000L
        const val CANDIDATE_MS = 20_000L
    }
}
