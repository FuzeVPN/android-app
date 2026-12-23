package com.fuzevpn.android

import com.fuzevpn.android.AutomaticStage.AMNEZIAWG
import com.fuzevpn.android.AutomaticStage.STEALTH
import com.fuzevpn.android.AutomaticStage.WIREGUARD
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Test

class AutomaticRouteMemoryTest {
    private var now = 100L
    private val tracker = PhysicalNetworkTracker<String>({ now * 1_000_000L }, { now })
        .apply { update("wifi", true) }
    private val memory = AutomaticRouteMemory<String> { now }
    private val request = WireGuardRequest(
        accountId = "account", deviceId = "device", locationId = "node-id", locationName = "Node",
        address = "10.10.0.6/32", dns = listOf("1.1.1.1"),
        serverPublicKey = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() }),
        endpoint = "198.51.100.1:51820", allowedIps = listOf("0.0.0.0/0"),
        transport = WireGuardTransport.AUTO,
    )
    private val full = listOf(WIREGUARD, AMNEZIAWG, STEALTH)

    private fun plan(profile: WireGuardRequest = request, amnezia: Boolean = true, stealth: Boolean = true) =
        memory.plan(profile, tracker.snapshot(), amnezia, stealth)

    private fun fail(stage: AutomaticStage, profile: WireGuardRequest = request) =
        memory.blocked(profile, stage, tracker.snapshot(), tracker.snapshot())

    @Test fun onlyBlockedDirectStagesAreSkipped() {
        assertEquals(full, plan())
        fail(WIREGUARD)
        assertEquals(listOf(AMNEZIAWG, STEALTH), plan())
        fail(AMNEZIAWG)
        memory.succeeded(request, STEALTH, tracker.snapshot(), tracker.snapshot())
        assertEquals(listOf(STEALTH), plan())
        fail(STEALTH)
        assertEquals(listOf(STEALTH), plan())
        // Expired stealth entries: reconnecting may retry the two direct profiles.
        assertEquals(listOf(WIREGUARD, AMNEZIAWG), plan(stealth = false))
        memory.succeeded(request, WIREGUARD, tracker.snapshot(), tracker.snapshot())
        assertEquals(listOf(WIREGUARD, STEALTH), plan())
    }

    @Test fun aSequenceThatFailedEntirelyBlocksNothing() {
        fail(WIREGUARD); fail(AMNEZIAWG)
        val wifi = tracker.snapshot()
        // A manual choice, another node, or a failure without a network, says nothing of Automatique's here.
        memory.allFailed(request.copy(transport = WireGuardTransport.STEALTH), wifi, wifi)
        memory.allFailed(request.copy(locationId = "second-node"), wifi, wifi)
        val offline = wifi.copy(available = false)
        memory.allFailed(request, offline, offline)
        assertEquals(listOf(STEALTH), plan())
        memory.allFailed(request, wifi, wifi)
        assertEquals(full, plan())
    }

    private fun failInPlace(vararg failed: AutomaticStage, allowed: List<AutomaticStage> = full, profile: WireGuardRequest = request) =
        memory.failedInPlace(profile, failed.toSet(), allowed, tracker.snapshot(), tracker.snapshot())

    // A connected tunnel never changes its interface: what it could not try comes first in the next connection.
    @Test fun theStagesAFrozenTunnelTriedLeaveTheirPlaceToTheOthers() {
        failInPlace(WIREGUARD, STEALTH)
        assertEquals(listOf(AMNEZIAWG), plan())
        // Without that profile any more, a shortcut is no lockout.
        assertEquals(listOf(WIREGUARD, STEALTH), plan(amnezia = false))
        // One of them answers after all.
        memory.succeeded(request, STEALTH, tracker.snapshot(), tracker.snapshot())
        assertEquals(listOf(STEALTH, AMNEZIAWG), plan())
        memory.clear()
        failInPlace(WIREGUARD, AMNEZIAWG)
        assertEquals(listOf(STEALTH), plan())
        memory.succeeded(request, AMNEZIAWG, tracker.snapshot(), tracker.snapshot())
        assertEquals(listOf(AMNEZIAWG, STEALTH), plan())
    }

    // Changing its interface is no longer a way out of a stage that freezes: the one known to work goes first.
    @Test fun theStageThatGotThroughComesBeforeThoseNotTriedYet() {
        fail(WIREGUARD)
        memory.succeeded(request, STEALTH, tracker.snapshot(), tracker.snapshot())
        assertEquals(listOf(STEALTH, AMNEZIAWG), plan())
        assertEquals(listOf(AMNEZIAWG), plan(stealth = false))
        // It no longer does, and another one takes its place.
        memory.succeeded(request, AMNEZIAWG, tracker.snapshot(), tracker.snapshot())
        assertEquals(listOf(AMNEZIAWG, STEALTH), plan())
        memory.succeeded(request, STEALTH, tracker.snapshot(), tracker.snapshot())
        failInPlace(STEALTH, WIREGUARD)
        assertEquals(listOf(AMNEZIAWG), plan())
        // Another network, or a day later, the usual order is back.
        memory.succeeded(request, STEALTH, tracker.snapshot(), tracker.snapshot())
        now += 24 * 60 * 60 * 1000L
        assertEquals(full, plan())
    }

    @Test fun onceTheStageThatWasLeftFailedTooNothingIsRemembered() {
        failInPlace(WIREGUARD, STEALTH)
        failInPlace(AMNEZIAWG)
        assertEquals(full, plan())
        // The same in one connection, and with the only stages that this device can try.
        failInPlace(WIREGUARD, AMNEZIAWG, STEALTH)
        assertEquals(full, plan())
        failInPlace(WIREGUARD, STEALTH, allowed = listOf(WIREGUARD, STEALTH))
        assertEquals(full, plan())
        // WireGuard was blocked, as another connection had shown, then AmneziaWG: Stealth is left.
        fail(WIREGUARD)
        failInPlace(AMNEZIAWG)
        assertEquals(listOf(STEALTH), plan())
    }

    @Test fun aFrozenTunnelTeachesNothingOfAnotherChoiceNodeOrNetwork() {
        failInPlace(WIREGUARD, STEALTH, profile = request.copy(transport = WireGuardTransport.STEALTH))
        failInPlace(WIREGUARD, STEALTH, profile = request.copy(locationId = "second-node"))
        assertEquals(full, plan())
        val wifi = tracker.snapshot()
        val offline = wifi.copy(available = false)
        memory.failedInPlace(request, setOf(WIREGUARD, STEALTH), full, offline, offline)
        assertEquals(full, plan())
        tracker.reconcile(wifi.generation, setOf("mobile"))
        memory.failedInPlace(request, setOf(WIREGUARD, STEALTH), full, wifi, tracker.snapshot())
        assertEquals(full, plan())
        failInPlace(WIREGUARD, STEALTH)
        tracker.reconcile(tracker.snapshot().generation, setOf("wifi"))
        assertEquals(full, plan())
        failInPlace(WIREGUARD, STEALTH)
        now += 86_400_000L
        assertEquals(full, plan())
    }

    @Test fun anUnavailableProfileIsNotRecordedAsBlocked() {
        fail(WIREGUARD)
        assertEquals(listOf(STEALTH), plan(amnezia = false))
        assertEquals(listOf(WIREGUARD), plan(amnezia = false, stealth = false))
        assertEquals(listOf(AMNEZIAWG, STEALTH), plan())
    }

    @Test fun manualChoicesNeitherUseNorChangeAutomaticShortcuts() {
        fail(WIREGUARD)
        val direct = request.copy(transport = WireGuardTransport.DIRECT)
        val amnezia = direct.copy(endpoint = "198.51.100.1:51821", amnezia = AmneziaParameters(
            Base64.getEncoder().encodeToString(ByteArray(32) { (it + 1).toByte() }),
        ))
        assertEquals(listOf(WIREGUARD), plan(direct))
        assertEquals(listOf(AMNEZIAWG), plan(amnezia))
        assertEquals(listOf(STEALTH), plan(request.copy(transport = WireGuardTransport.STEALTH), stealth = false))
        memory.succeeded(direct, WIREGUARD, tracker.snapshot(), tracker.snapshot())
        fail(AMNEZIAWG, amnezia)
        assertEquals(listOf(AMNEZIAWG, STEALTH), plan())
    }

    @Test fun anotherAccountDeviceOrNodeDoesNotInheritABlockageAndLogoutClearsIt() {
        fail(WIREGUARD)
        assertEquals(full, plan(request.copy(accountId = "second-account")))
        assertEquals(full, plan(request.copy(deviceId = "second-device")))
        assertEquals(full, plan(request.copy(locationId = "second-node")))
        assertEquals(listOf(AMNEZIAWG, STEALTH), plan())
        memory.clear()
        assertEquals(full, plan())
    }

    @Test fun laterFailuresDoNotExtendTheDailyDeadline() {
        fail(WIREGUARD)
        now += 86_399_999L
        fail(AMNEZIAWG)
        assertEquals(listOf(STEALTH), plan())
        now++
        assertEquals(full, plan())
        fail(WIREGUARD)
        now = 0L
        assertEquals(full, plan())
    }

    @Test fun thePhysicalNetworkCanChangeWithoutChangingTheCount() {
        fail(WIREGUARD)
        tracker.reconcile(tracker.snapshot().generation, setOf("wifi"))
        assertEquals(listOf(AMNEZIAWG, STEALTH), plan())
        tracker.reconcile(tracker.snapshot().generation, setOf("mobile"))
        assertEquals(full, plan())
        fail(WIREGUARD)
        tracker.update("mobile", false)
        tracker.update("mobile", true)
        assertEquals(full, plan())
    }

    @Test fun aDefaultSwitchWithinTheSameSetResetsShortcutsButAVpnDoesNot() {
        tracker.update("mobile", true)
        memory.observeDefault("wifi")
        fail(WIREGUARD)
        memory.observeDefault(null)
        assertEquals(listOf(AMNEZIAWG, STEALTH), plan())
        memory.observeDefault("wifi")
        assertEquals(listOf(AMNEZIAWG, STEALTH), plan())
        memory.observeDefault("mobile")
        assertEquals(full, plan())
        memory.observeDefault("wifi")
        assertEquals(full, plan())
    }

    @Test fun failuresAcrossNetworkChangesOrWithoutANetworkAreNotLearned() {
        val wifi = tracker.snapshot()
        tracker.reconcile(wifi.generation, setOf("mobile"))
        memory.blocked(request, WIREGUARD, wifi, tracker.snapshot())
        assertEquals(full, plan())
        val offline = tracker.snapshot().copy(available = false)
        memory.blocked(request, WIREGUARD, offline, offline)
        assertEquals(full, plan())
    }
}
