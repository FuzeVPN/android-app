package com.fuzevpn.android.openvpn

internal enum class RecoveryAction(val trace: String? = null) {
    NETWORK_CHANGE("OpenVPN recovery: network change"),
    SINGLE_RETRY("OpenVPN recovery: interruption, single retry"),
    REPEATED("OpenVPN recovery: repeated interruption"),
    STOP,
}

/**
 * The failure retry belongs to a user request, never to a successful automatic
 * restart. A physical network change is followed at most once per proven
 * session; the next CONNECTED proof makes the next one possible. Any other
 * interruption of a proven session is a repeated one: still recovered, once per
 * session, after a longer first wait (see AndroidVpnBridge.handleOpenVpnFailure).
 */
internal class OpenVpnRecoveryPolicy {
    private var request = 0L
    private var provenGeneration = 0L
    private var used = true
    private var lostGeneration = 0L
    private var networkClaimGeneration = 0L
    private var repeatedClaimGeneration = 0L

    /** Every earlier ticket becomes stale. No session is proven, lost or claimed yet. */
    @Synchronized fun newRequest(recoveryConsumed: Boolean = false): Long {
        request++
        provenGeneration = 0L
        used = recoveryConsumed
        lostGeneration = 0L
        networkClaimGeneration = 0L
        repeatedClaimGeneration = 0L
        return request
    }

    fun cancel() { newRequest(recoveryConsumed = true) }

    @Synchronized fun currentRequest() = request
    @Synchronized fun isCurrent(ticket: Long) = request == ticket

    /** The session [generation] reached CONNECTED for the current request. */
    @Synchronized fun isProven(generation: Long) = generation != 0L && generation == provenGeneration

    @Synchronized fun connected(generation: Long) {
        provenGeneration = generation
    }

    /** A network change leaves the single failure retry available. Only later failures wait longer. */
    @Synchronized fun interruption(generation: Long, reconnect: Boolean): RecoveryAction = when {
        !reconnect -> RecoveryAction.STOP
        claimNetworkChange(generation) != null -> RecoveryAction.NETWORK_CHANGE
        claim(generation) != null -> RecoveryAction.SINGLE_RETRY
        claimRepeated(generation) != null -> RecoveryAction.REPEATED
        else -> RecoveryAction.STOP
    }

    @Synchronized fun claim(generation: Long): Long? {
        if (used || !isProven(generation)) return null
        used = true
        return request
    }

    /** Marks an OS network loss for the proven session; false once a command cancelled it. */
    @Synchronized fun networkLost(generation: Long): Boolean {
        if (!isProven(generation)) return false
        lostGeneration = generation
        return true
    }

    /** One claim per proven generation that lost a network; [claim]'s retry is untouched. */
    @Synchronized fun claimNetworkChange(generation: Long): Long? {
        if (!isProven(generation) || lostGeneration != generation || networkClaimGeneration == generation) return null
        networkClaimGeneration = generation
        return request
    }

    /**
     * An interruption of the proven session that neither a network change nor the failure retry
     * covers, once per session. Null for another session or once a command cancelled the request.
     */
    @Synchronized fun claimRepeated(generation: Long): Long? {
        if (!isProven(generation) || repeatedClaimGeneration == generation) return null
        repeatedClaimGeneration = generation
        return request
    }
}
