package com.fuzevpn.android

import com.fuzevpn.android.stealth.StealthCandidate
import com.fuzevpn.android.stealth.StealthEntries

/**
 * How a WireGuard tunnel reaches its node, as Flutter asks it (connectWireGuard "transport"). This
 * is the preference the tile and the resume record keep, never the transport that won: DIRECT the
 * node's endpoint only; STEALTH through the stealth engine only; AUTO lets the bridge choose between
 * the two direct profiles and then the stealth engine, always on the selected node.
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

internal enum class AutomaticStage { WIREGUARD, AMNEZIAWG, STEALTH }

/**
 * Shortcuts for the next automatic connection, in memory for the current physical network only.
 * The tracker generation changes even if the set of physical networks changed between two attempts
 * and then returned to its original value. The default may also change within an unchanged set.
 * Neither an SSID nor an address is needed. A stealth attempt always starts at the node.
 */
internal class AutomaticRouteMemory<T : Any>(private val nowMillis: () -> Long) {
    private data class Scope(val account: String, val device: String, val location: String) {
        override fun toString() = "Scope(redacted)"
    }

    private class Blockage(val since: Long) {
        val stages = mutableSetOf<AutomaticStage>()
    }

    private val blocked = linkedMapOf<Scope, Blockage>()
    private var generation: Long? = null
    private var physicalDefault: T? = null

    /** A VPN or an unavailable reading hides the default. Neither denotes a physical change. */
    @Synchronized fun observeDefault(network: T?) {
        if (network == null) return
        if (physicalDefault != null && physicalDefault != network) blocked.clear()
        physicalDefault = network
    }

    @Synchronized fun clear() {
        blocked.clear()
        generation = null
        physicalDefault = null
    }

    @Synchronized fun plan(
        request: WireGuardRequest, physical: PhysicalNetworkSnapshot, hasAmnezia: Boolean, hasStealth: Boolean,
    ): List<AutomaticStage> {
        when (request.transport) {
            WireGuardTransport.DIRECT -> return listOf(
                if (request.amnezia == null) AutomaticStage.WIREGUARD else AutomaticStage.AMNEZIAWG,
            )
            WireGuardTransport.STEALTH -> return listOf(AutomaticStage.STEALTH)
            WireGuardTransport.AUTO -> Unit
        }
        val available = buildList {
            add(AutomaticStage.WIREGUARD)
            if (hasAmnezia) add(AutomaticStage.AMNEZIAWG)
            if (hasStealth) add(AutomaticStage.STEALTH)
        }
        val skipped = current(request.scope(), physical, nowMillis())?.stages ?: return available
        // A missing profile or expired entries must never turn a shortcut into a total lockout.
        return available.filterNot { it in skipped }.ifEmpty { available }
    }

    /** [request] is the original preference, even when the attempted profile was AmneziaWG. */
    @Synchronized fun blocked(
        request: WireGuardRequest, stage: AutomaticStage, before: PhysicalNetworkSnapshot, after: PhysicalNetworkSnapshot,
    ) {
        if (!canLearn(request, stage, before, after)) return
        val now = nowMillis()
        val scope = request.scope()
        val record = current(scope, after, now) ?: Blockage(now).also {
            if (blocked.size >= MAX_SCOPES) blocked.remove(blocked.keys.first())
            blocked[scope] = it
        }
        record.stages.add(stage)
    }

    @Synchronized fun succeeded(
        request: WireGuardRequest, stage: AutomaticStage, before: PhysicalNetworkSnapshot, after: PhysicalNetworkSnapshot,
    ) {
        if (!canLearn(request, stage, before, after)) return
        val scope = request.scope()
        val record = current(scope, after, nowMillis()) ?: return
        record.stages.remove(stage)
        if (record.stages.isEmpty()) blocked.remove(scope)
    }

    private fun canLearn(
        request: WireGuardRequest, stage: AutomaticStage, before: PhysicalNetworkSnapshot, after: PhysicalNetworkSnapshot,
    ) = request.transport == WireGuardTransport.AUTO && stage != AutomaticStage.STEALTH &&
        before.available && after.available && before.generation == after.generation

    private fun WireGuardRequest.scope() = Scope(accountId, deviceId, locationId)

    private fun current(scope: Scope, physical: PhysicalNetworkSnapshot, now: Long): Blockage? {
        if (generation != physical.generation || !physical.available) {
            generation = physical.generation
            blocked.clear()
        }
        val record = blocked[scope] ?: return null
        // Neither retries nor a later AmneziaWG failure push back the daily WireGuard retry.
        if (now - record.since in 0L until RESET_MS) return record
        blocked.remove(scope)
        return null
    }

    private companion object {
        const val RESET_MS = 24 * 60 * 60 * 1000L
        const val MAX_SCOPES = 64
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
        const val CANDIDATE_MS = 8_000L
    }
}
