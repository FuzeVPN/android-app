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
