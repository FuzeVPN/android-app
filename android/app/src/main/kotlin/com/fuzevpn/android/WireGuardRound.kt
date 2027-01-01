package com.fuzevpn.android

import android.net.Network

/**
 * One connection to one node, always under the tunnel mutex. Remembers which
 * paths failed on this network and whether a first handshake was confirmed by
 * traffic. Only the bridge may touch the engine or change the VPN interface.
 */
internal class WireGuardRound(
    val request: WireGuardRequest,
    val ticket: Long,
    val epoch: Long,
    val existingOnly: Boolean,
    stealth: StealthPlan?,
    private val alternate: WireGuardRequest?,
    physical: PhysicalNetworkSnapshot,
    private val routes: AutomaticRouteMemory<Network>,
    val profileUpdate: ProfileUpdate = ProfileUpdate.NORMAL,
    private val defaultNetwork: () -> Network?,
) {
    // A restoration may promote a newly available WG profile, or keep the AMNEZIA_ONLY
    // marker for a later attempt. The winning route never changes this decision.
    enum class ProfileUpdate { NORMAL, AMNEZIA_ONLY, REPLACE_PRIMARY }

    var connecting: VpnState? = null
    /** How Stealth last failed: its own refusal, or no answer. Null when it was not tried. */
    var stealthFailure: String? = null
    var stealth = stealth
        private set
    var physical = physical
        private set
    // The active VPN can hide the system default from the app's activeNetwork.
    private val network = if (request.transport == WireGuardTransport.AUTO)
        defaultNetwork().also(routes::observeDefault) else null
    var stages = plannedStages(stealth?.candidates?.isNotEmpty() == true)
        private set
    private var retriedNetwork = false
    private val failed = mutableSetOf<AutomaticStage>()

    // A route that froze immediately can try other paths on the same interface.
    private enum class Trial { NONE, SEARCHING, EXHAUSTED }
    private var trial = Trial.NONE
    private var nextPathAt = 0L
    private var pathFailures = 0
    private var pathGeneration = 0L

    /** A shortcut changes the order but never hides a usable path. */
    private fun plannedStages(hasStealth: Boolean): List<AutomaticStage> {
        val hasAmnezia = alternate != null
        val planned = routes.plan(request, physical, hasAmnezia, hasStealth)
        if (request.transport != WireGuardTransport.AUTO) return planned
        // There are at most three distinct stages.
        return planned + automaticStages(hasAmnezia, hasStealth).filterNot { it in planned }
    }

    // Only adjacent direct and stealth stages can share one call to the backend.
    val stage get() = stages.first()
    val combined get() = stage == AutomaticStage.WIREGUARD && stages.getOrNull(1) == AutomaticStage.STEALTH
    val attemptStealth get() = if (combined || stage == AutomaticStage.STEALTH) stealth else null
    // A combined attempt consumes the direct and stealth stages together.
    private val attemptStages get() = if (combined) 2 else 1
    val stagesLeftAfterStealth get() = attemptStealth != null && stages.size > attemptStages
    // Automatique may go on through Stealth later, without touching the interface.
    val stealthReady get() = stage == AutomaticStage.WIREGUARD && request.transport == WireGuardTransport.AUTO

    fun attempt() = when (stage) {
        AutomaticStage.WIREGUARD -> if (combined || alternate == null) request
            else request.copy(transport = WireGuardTransport.DIRECT)
        AutomaticStage.AMNEZIAWG -> alternate ?: request
        AutomaticStage.STEALTH -> request.copy(transport = WireGuardTransport.STEALTH)
    }

    fun connected(passed: AutomaticStage, after: PhysicalNetworkSnapshot) {
        if (routes.canLearn(request, physical, after)) {
            if (passed != stage) failed += stage
            learnRouteLocked(passed, after)
        } else {
            // A freeze after this handshake must not attribute earlier failures to another network.
            failed.clear()
        }
        physical = after
    }

    /** A default can change within one inventory. Fall back to the generation only if a reading is unknown. */
    private fun handover(after: PhysicalNetworkSnapshot): Boolean {
        val current = defaultNetwork()
        routes.observeDefault(current)
        return if (network != null && current != null) network != current else after.generation != physical.generation
    }

    /** At most one restart on handover. A second network beside the same Wi-Fi is not a handover. */
    fun retryOnHandover(after: PhysicalNetworkSnapshot, refreshStealth: () -> StealthPlan?): Boolean {
        if (retriedNetwork || request.transport != WireGuardTransport.AUTO || !after.available || !handover(after)) {
            return false
        }
        retriedNetwork = true
        failed.clear()
        physical = after
        stealth = refreshStealth()
        stages = plannedStages(stealth != null)
        return true
    }

    fun attemptFailed(
        after: PhysicalNetworkSnapshot,
        refreshStealth: () -> StealthPlan?,
    ) {
        if (retryOnHandover(after, refreshStealth)) return
        val count = attemptStages
        failed += stages.take(count)
        stages = stages.drop(count)
        if (stages.isEmpty()) routes.allFailed(request, physical, after)
    }

    fun frozen() { trial = Trial.SEARCHING }

    fun pathDue(networks: PhysicalNetworkSnapshot, now: Long): Boolean {
        if (networks.generation == pathGeneration) return now >= nextPathAt
        pathGeneration = networks.generation
        resetBackoff()
        return true
    }

    fun deferNextPath(now: Long) {
        nextPathAt = now + reconnectBackoffMillis(pathFailures++)
    }

    fun resetBackoff() {
        nextPathAt = 0L
        pathFailures = 0
    }

    // Only a move from direct needs a plan. An initial freeze also needs to know
    // which paths were available before recording a failure on this network.
    fun needsStealthPlan(current: AutomaticStage) = current == AutomaticStage.WIREGUARD || trial == Trial.SEARCHING

    fun stealthUnavailable() { failed += AutomaticStage.STEALTH }

    private fun AutomaticStage.sharesInterfaceWith(other: AutomaticStage) =
        (this == AutomaticStage.AMNEZIAWG) == (other == AutomaticStage.AMNEZIAWG)

    fun pathUnanswered(
        current: AutomaticStage, hasStealth: Boolean,
        requestEpoch: Long, networks: PhysicalNetworkSnapshot,
    ) {
        if (trial != Trial.SEARCHING) return
        failed += current
        if (requestEpoch != epoch || networks.generation != physical.generation) {
            trial = Trial.NONE
            return
        }
        val available = automaticStages(alternate != null, hasStealth)
        if (available.none { it !in failed && current.sharesInterfaceWith(it) }) {
            trial = Trial.EXHAUSTED
            routes.failedInPlace(request, failed, available, physical, networks)
        }
    }

    fun pathProven(current: AutomaticStage, networks: PhysicalNetworkSnapshot) {
        resetBackoff()
        val previous = trial
        trial = Trial.NONE
        when (previous) {
            Trial.NONE -> return
            Trial.SEARCHING -> learnRouteLocked(current, networks)
            // One of the exhausted paths answered. The node itself may have been unavailable.
            Trial.EXHAUSTED -> for (stage in failed) {
                if (current.sharesInterfaceWith(stage)) routes.succeeded(request, stage, physical, networks)
            }
        }
    }

    private fun learnRouteLocked(passed: AutomaticStage, networks: PhysicalNetworkSnapshot) {
        for (stage in failed) if (stage != passed) routes.blocked(request, stage, physical, networks)
        routes.succeeded(request, passed, physical, networks)
    }
}
