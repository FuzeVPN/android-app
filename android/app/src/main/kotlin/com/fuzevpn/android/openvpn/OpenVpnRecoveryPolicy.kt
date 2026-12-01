package com.fuzevpn.android.openvpn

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

    @Synchronized fun newRequest(recoveryConsumed: Boolean = false): Long {
        replaceRequest(retryUsed = recoveryConsumed)
        return request
    }

    @Synchronized fun cancel() {
        replaceRequest(retryUsed = true)
    }

    /** Every earlier ticket becomes stale; nothing is proven, lost or claimed for the new one. */
    private fun replaceRequest(retryUsed: Boolean) {
        request += 1
        provenGeneration = 0L
        used = retryUsed
        lostGeneration = 0L
        networkClaimGeneration = 0L
        repeatedClaimGeneration = 0L
    }

    @Synchronized fun currentRequest() = request
    @Synchronized fun isCurrent(ticket: Long) = request == ticket

    /** The session [generation] reached CONNECTED for the current request. */
    @Synchronized fun isProven(generation: Long) = generation != 0L && generation == provenGeneration

    @Synchronized fun connected(generation: Long) {
        provenGeneration = generation
    }

    @Synchronized fun claim(generation: Long): Long? {
        if (used || generation == 0L || generation != provenGeneration) return null
        used = true
        return request
    }

    /** Marks an OS network loss for the proven session; false once a command cancelled it. */
    @Synchronized fun networkLost(generation: Long): Boolean {
        if (generation == 0L || generation != provenGeneration) return false
        lostGeneration = generation
        return true
    }

    /** One claim per proven generation that lost a network; [claim]'s retry is untouched. */
    @Synchronized fun claimNetworkChange(generation: Long): Long? {
        if (generation == 0L || generation != provenGeneration || lostGeneration != generation ||
            networkClaimGeneration == generation) return null
        networkClaimGeneration = generation
        return request
    }

    /**
     * An interruption of the proven session that neither a network change nor the failure retry
     * covers, once per session. Null for another session or once a command cancelled the request.
     */
    @Synchronized fun claimRepeated(generation: Long): Long? {
        if (generation == 0L || generation != provenGeneration || repeatedClaimGeneration == generation) return null
        repeatedClaimGeneration = generation
        return request
    }
}
