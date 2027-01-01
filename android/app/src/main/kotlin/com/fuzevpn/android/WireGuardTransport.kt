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

/** Automatique's stages that can be tried now, in its usual order. */
internal fun automaticStages(hasAmnezia: Boolean, hasStealth: Boolean): List<AutomaticStage> = buildList {
    add(AutomaticStage.WIREGUARD)
    if (hasAmnezia) add(AutomaticStage.AMNEZIAWG)
    if (hasStealth) add(AutomaticStage.STEALTH)
}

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
        /** The last one that got through where these did not. */
        var proven: AutomaticStage? = null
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
        val available = automaticStages(hasAmnezia, hasStealth)
        val record = current(request.scope(), physical, nowMillis()) ?: return available
        // A stage not tried yet may freeze after its handshake, and its tunnel would not leave it.
        // A missing profile or expired entries must never turn a shortcut into a total lockout.
        return available.filterNot { it in record.stages }.sortedByDescending { it == record.proven }.ifEmpty { available }
    }

    /** [request] is the original preference, even when the attempted profile was AmneziaWG. */
    @Synchronized fun blocked(
        request: WireGuardRequest, stage: AutomaticStage, before: PhysicalNetworkSnapshot, after: PhysicalNetworkSnapshot,
    ) {
        if (stage != AutomaticStage.STEALTH && canLearn(request, before, after)) record(request.scope(), after).stages += stage
    }

    /**
     * A connection froze at once and tried, without an answer, every stage that its interface allows: [failed],
     * with those that had no handshake. The next one starts with the rest of [allowed]. Stealth counts here:
     * once every stage has failed, in one connection or several, nothing shows which one is blocked.
     */
    @Synchronized fun failedInPlace(
        request: WireGuardRequest, failed: Set<AutomaticStage>, allowed: List<AutomaticStage>,
        before: PhysicalNetworkSnapshot, after: PhysicalNetworkSnapshot,
    ) {
        if (!canLearn(request, before, after)) return
        val stages = record(request.scope(), after).stages
        stages += failed
        if (stages.containsAll(allowed)) blocked.remove(request.scope())
    }

    @Synchronized fun succeeded(
        request: WireGuardRequest, stage: AutomaticStage, before: PhysicalNetworkSnapshot, after: PhysicalNetworkSnapshot,
    ) {
        if (!canLearn(request, before, after)) return
        val scope = request.scope()
        val record = current(scope, after, nowMillis()) ?: return
        record.stages.remove(stage)
        record.proven = stage
        if (record.stages.isEmpty()) blocked.remove(scope)
    }

    /**
     * Every stage of [request] failed on this network: nothing shows that it blocks one of them. The
     * node, or the network itself, may have been down, so the next connection starts in the usual order.
     */
    @Synchronized fun allFailed(request: WireGuardRequest, before: PhysicalNetworkSnapshot, after: PhysicalNetworkSnapshot) {
        if (canLearn(request, before, after)) blocked.remove(request.scope())
    }

    fun canLearn(request: WireGuardRequest, before: PhysicalNetworkSnapshot, after: PhysicalNetworkSnapshot) =
        request.transport == WireGuardTransport.AUTO &&
            before.available && after.available && before.generation == after.generation

    private fun WireGuardRequest.scope() = Scope(accountId, deviceId, locationId)

    private fun record(scope: Scope, physical: PhysicalNetworkSnapshot): Blockage {
        val now = nowMillis()
        return current(scope, physical, now) ?: Blockage(now).also {
            if (blocked.size >= MAX_SCOPES) blocked.remove(blocked.keys.first())
            blocked[scope] = it
        }
    }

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
    val candidates: List<StealthCandidate> by lazy { entries.candidates(ipv6Route) }

    override fun toString() = "StealthPlan(redacted)"
}

/**
 * When a connected tunnel restarts its stealth outbound (furtif contract §2.4): once on entering
 * RECOVERING, or when the physical outage generation changes, never twice within [debounceMillis],
 * from the first candidate (the node's entry: the relay stays the last resort, stealth-api.md
 * « Ordre d'essai »); in RECOVERING without proof, the next candidate in that order every
 * [candidateMillis], back to the first after the last, and after a whole round the same with a
 * growing pause (reconnectBackoffMillis). A fresh proof cancels any restart still pending. Used under the
 * bridge's tunnel mutex, from its recovery refresh; a monotonic clock that stops while the device
 * sleeps, or a candidate would lose its window without having sent anything.
 */
internal class StealthOutboundRecovery(
    private val nowMillis: () -> Long,
    private val debounceMillis: Long = DEBOUNCE_MS,
    private val candidateMillis: Long = CANDIDATE_MS,
) {
    /** RESTART: the first candidate again; NEXT: the one after the current candidate. */
    enum class Action { NONE, RESTART, NEXT }

    private var outageGeneration: Long? = null
    private var networkGeneration: Long? = null
    private var restartOnRecovery = true
    private var lastActionAt: Long? = null
    private var openedThisRound = 0
    private var rounds = 0
    private var missingWindows = 0
    private var replacingList = false

    /** Every candidate had its window without proof on this network, since the last RESTART or [follow]. */
    val triedEveryCandidate get() = !replacingList && rounds > 0

    fun start(outageGeneration: Long) {
        this.outageGeneration = outageGeneration
        networkGeneration = null
        lastActionAt = null
        awaitRestart()
    }

    /**
     * As [start], for a tunnel that already recovers without a change of network: its candidate was just
     * opened, or had [waitedMillis] without an answer. Nothing restarts it: its window ends as any other.
     */
    fun follow(outageGeneration: Long, waitedMillis: Long = 0L) {
        start(outageGeneration)
        restartOnRecovery = false
        openedThisRound = 1
        lastActionAt = nowMillis() - waitedMillis
    }

    fun stop() {
        outageGeneration = null
        awaitRestart()
    }

    /**
     * Reserve a time for the attempt, even if the stored entries cannot be read. A refused
     * read leaves the same action due after the pause, without counting another candidate.
     */
    fun next(state: WireGuardRecoveryPolicy.State, outage: Long, networks: Long = 0L): Action {
        val known = outageGeneration ?: return Action.NONE
        val now = nowMillis()
        if (outage != known) {
            outageGeneration = outage
            awaitRestart()
        }
        if (networks != networkGeneration) {
            networkGeneration = networks
            // A completed round on another network cannot authorize leaving stealth here.
            // Restart a growing pause at the plain window. Flapping networks must never
            // keep pushing a plain window forward, or NEXT would never run.
            if (rounds > 0 || missingWindows > 0) lastActionAt = now
            // Only the candidate in place can have a window on this network.
            openedThisRound = if (restartOnRecovery || missingWindows > 0) 0 else 1
            replacingList = false
            rounds = 0
            missingWindows = 0
        }
        // A fresh proof cancels any deferred restart. Never touch a working outbound or
        // open a candidate offline. A future recovery begins at the first candidate.
        if (state != WireGuardRecoveryPolicy.State.RECOVERING) {
            awaitRestart()
            return Action.NONE
        }
        val since = lastActionAt?.let { now - it }
        if (restartOnRecovery) {
            if (since != null && since < debounceMillis) return Action.NONE
            lastActionAt = now
            return Action.RESTART
        }
        if (since == null) return Action.NONE
        val pauses = maxOf(rounds, missingWindows)
        val pause = candidateMillis + if (pauses == 0) 0L else reconnectBackoffMillis(pauses - 1)
        if (since < pause) return Action.NONE
        lastActionAt = now
        return Action.NEXT
    }

    /**
     * After a successful read, before asking the worker to open anything. A NEXT on the same
     * list ends the last candidate's window even if the first one cannot be reopened.
     * Automatique can leave here. A new list or a RESTART needs its own full round.
     */
    fun entriesReady(continued: Boolean, candidates: Int) {
        // A refused replacement leaves the engine's list in place. If it becomes the usable
        // list again, its candidates keep the windows they already had.
        replacingList = !continued
        if (continued && openedThisRound >= candidates) {
            openedThisRound = 0
            rounds++
        }
    }

    /** A switch can itself take seconds. Only an actual opening starts another window. */
    fun opened() {
        lastActionAt = nowMillis()
        restartOnRecovery = false
        // A list may still expire on the worker after a successful read.
        missingWindows = 0
        if (replacingList) {
            openedThisRound = 1
            rounds = 0
            replacingList = false
        } else openedThisRound++
    }

    /** Give the existing outbound one window, then space out reads without inventing a round. */
    fun unavailable() {
        if (!restartOnRecovery) missingWindows++
        restartOnRecovery = false
        replacingList = false
        openedThisRound = 0
        rounds = 0
    }

    private fun awaitRestart() {
        restartOnRecovery = true
        replacingList = false
        openedThisRound = 0
        rounds = 0
        missingWindows = 0
    }

    private companion object {
        const val DEBOUNCE_MS = 5_000L
        const val CANDIDATE_MS = 8_000L
    }
}
