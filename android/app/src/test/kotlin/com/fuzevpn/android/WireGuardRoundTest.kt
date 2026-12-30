package com.fuzevpn.android

import android.net.Network
import com.fuzevpn.android.AutomaticStage.AMNEZIAWG
import com.fuzevpn.android.AutomaticStage.STEALTH
import com.fuzevpn.android.AutomaticStage.WIREGUARD
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WireGuardRoundTest {
    private val request = WireGuardRequest(
        accountId = "account", deviceId = "device", locationId = "node-id", locationName = "Node",
        address = "10.10.0.6/32", dns = listOf("1.1.1.1"),
        serverPublicKey = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() }),
        endpoint = "198.51.100.1:51820", allowedIps = listOf("0.0.0.0/0"),
        transport = WireGuardTransport.AUTO,
    )
    private val network = PhysicalNetworkSnapshot(true, 4)
    private val routes = AutomaticRouteMemory<Network> { 0L }

    // Only the presence of the alternative profile matters to route selection.
    private fun newRound() = WireGuardRound(
        request, ticket = 1, epoch = 5, existingOnly = true, stealth = null,
        alternate = request, physical = network, routes = routes, defaultNetwork = { null },
    )

    @Test fun onlyAChangeToStealthOrAnInitialFreezeNeedsThePlan() {
        val round = newRound()
        assertTrue(round.needsStealthPlan(WIREGUARD))
        assertFalse(round.needsStealthPlan(AMNEZIAWG))
        assertFalse(round.needsStealthPlan(STEALTH))
        round.frozen()
        assertTrue(round.needsStealthPlan(AMNEZIAWG))
        assertTrue(round.needsStealthPlan(STEALTH))
    }

    @Test fun anUnansweredHandoverRestartsThePlanOnlyOnce() {
        val round = newRound()
        var refreshes = 0
        round.attemptFailed(network.copy(generation = 5)) { refreshes++; null }
        assertEquals(listOf(WIREGUARD, AMNEZIAWG), round.stages)
        round.attemptFailed(network.copy(generation = 6)) { refreshes++; null }
        assertEquals(1, refreshes)
        assertEquals(listOf(AMNEZIAWG), round.stages)
    }

    @Test fun onlyAProofOnTheSameNetworkCanReorderTheNextStart() {
        val round = newRound()
        assertEquals(WireGuardTransport.DIRECT, round.attempt().transport)
        assertTrue(round.stealthReady)
        round.attemptFailed(network) { error("no handover") }
        assertEquals(AMNEZIAWG, round.stage)
        assertFalse(round.stealthReady)
        round.connected(AMNEZIAWG, network)
        assertEquals(listOf(AMNEZIAWG, WIREGUARD), newRound().stages)
        routes.clear()
        val another = newRound()
        another.attemptFailed(network) { error("no handover") }
        another.connected(AMNEZIAWG, network.copy(generation = 6))
        assertEquals(listOf(WIREGUARD, AMNEZIAWG), newRound().stages)
    }

    @Test fun aHandshakeDuringHandoverDoesNotCarryFailuresToTheNewNetwork() {
        val round = newRound()
        val next = network.copy(generation = 6)
        round.attemptFailed(network) { error("no handover yet") }
        round.connected(AMNEZIAWG, next)
        round.frozen()
        round.pathUnanswered(AMNEZIAWG, hasStealth = true, requestEpoch = 5, networks = next)
        assertEquals(listOf(WIREGUARD, STEALTH), routes.plan(request, next, hasAmnezia = true, hasStealth = true))
    }

    @Test fun anExhaustedInterfaceThatRecoversRestoresTheUsualOrder() {
        val round = newRound()
        round.frozen()
        round.pathUnanswered(WIREGUARD, hasStealth = false, requestEpoch = 5, networks = network)
        assertEquals(listOf(AMNEZIAWG, WIREGUARD), newRound().stages)
        round.pathProven(WIREGUARD, networks = network)
        assertEquals(listOf(WIREGUARD, AMNEZIAWG), newRound().stages)
    }

    @Test fun aNewNetworkAndAProvenPathEachResetThePause() {
        val round = newRound()
        val next = network.copy(generation = 6)
        assertTrue(round.pathDue(network, 100))
        round.deferNextPath(100)
        assertFalse(round.pathDue(network, 200))
        assertTrue(round.pathDue(next, 200))
        // A successful move to stealth returns without scheduling another pause.
        assertTrue(round.pathDue(next, 201))
        round.deferNextPath(201)
        assertFalse(round.pathDue(next, 300))
        round.pathProven(WIREGUARD, networks = next)
        assertTrue(round.pathDue(next, 300))
    }
}
