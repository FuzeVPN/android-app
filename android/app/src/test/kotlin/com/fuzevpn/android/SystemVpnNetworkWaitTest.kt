package com.fuzevpn.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SystemVpnNetworkWaitTest {
    private val signal = PhysicalNetworkSignal<String>()

    @Test fun initialNetworkReturnsWithoutDelay() = runTest {
        var probes = 0
        awaitSystemVpnNetwork(isCurrent = { true }, hasNetwork = { ++probes; true }, signal = signal)
        assertEquals(1, probes)
        assertEquals(0L, currentTime)
    }

    // No polling: the network is checked again only when a callback reports one, at once.
    @Test fun aNetworkIsCheckedAgainOnlyAtAReport() = runTest {
        var network = false
        var probes = 0
        val result = async { awaitSystemVpnNetwork(isCurrent = { true }, hasNetwork = { ++probes; network }, signal = signal) }
        advanceTimeBy(29_750L)
        assertEquals(1, probes)
        network = true
        runCurrent()
        assertEquals(1, probes)
        signal.report("wifi", true)
        runCurrent()
        result.await()
        assertEquals(2, probes)
        assertEquals(29_750L, currentTime)
    }

    // The restore after the host start blocked the record after 30 s without a network, and a process
    // restart gave up after 30 s (D1, campaign 26/11). No wait has a deadline any more: it lasts for
    // as long as the request stays current, and the network back is seen at its report.
    @Test fun withoutDeadlineAnAbsentNetworkIsAwaitedIndefinitely() = runTest {
        var network = false
        val job = async { awaitSystemVpnNetwork(isCurrent = { true }, hasNetwork = { network }, signal = signal) }
        advanceTimeBy(24L * 60L * 60L * 1_000L)
        runCurrent()
        assertTrue(job.isActive)
        network = true
        signal.report("wifi", true)
        runCurrent()
        assertTrue("it had to wait", job.await())
        assertEquals(24L * 60L * 60L * 1_000L, currentTime)
    }

    @Test fun cancellingWaitingJobDoesNotContinuePolling() = runTest {
        var probes = 0
        val job = launch {
            awaitSystemVpnNetwork(isCurrent = { true }, hasNetwork = { ++probes; false }, signal = signal)
        }
        runCurrent()
        assertEquals(1, probes)
        job.cancelAndJoin()
        signal.report("wifi", true)
        advanceUntilIdle()
        assertTrue(job.isCancelled)
        assertEquals(1, probes)
    }

    @Test fun staleRequestBeforeStartDoesNotProbeNetwork() = runTest {
        var probes = 0
        val failure = runCatching {
            awaitSystemVpnNetwork(isCurrent = { false }, hasNetwork = { ++probes; true }, signal = signal)
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(0, probes)
    }

    @Test fun replacedContextDuringWaitDoesNotProbeOrStartAgain() = runTest {
        var current = true
        var probes = 0
        val result = async {
            runCatching {
                awaitSystemVpnNetwork(isCurrent = { current }, hasNetwork = { ++probes; false }, signal = signal)
            }.exceptionOrNull()
        }
        runCurrent()
        current = false
        signal.nudge()
        advanceUntilIdle()
        assertTrue(result.await() is CancellationException)
        assertEquals(1, probes)
        assertEquals(0L, currentTime)
    }

    @Test fun replacementDuringNetworkProbeCannotStart() = runTest {
        var current = true
        var probes = 0
        val failure = runCatching {
            awaitSystemVpnNetwork(
                isCurrent = { current },
                hasNetwork = { ++probes; current = false; true },
                signal = signal,
            )
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(1, probes)
    }

    // Every report wakes a network wait; only a change of the usable networks ends a pause early.
    @Test fun aPauseEndsEarlyOnlyWhenTheUsableNetworksChange() = runTest {
        signal.report("wifi", true)
        val pause = launch { signal.pause(60_000L) }
        runCurrent()
        signal.report("wifi", true) // a capability update of a network already usable
        signal.report("cellular", false) // one that was never usable
        signal.nudge()
        runCurrent()
        assertTrue(pause.isActive)
        signal.report("wifi", false)
        runCurrent()
        assertTrue(pause.isCompleted)
        assertEquals(0L, currentTime)
        signal.pause(5_000L)
        assertEquals(5_000L, currentTime)
    }

    // A report that lands between the check and the wait is not lost.
    @Test fun aReportDuringTheCheckIsNotLost() = runTest {
        var network = false
        var probes = 0
        val result = async {
            awaitSystemVpnNetwork(isCurrent = { true }, hasNetwork = {
                ++probes
                if (probes == 1) { network = true; signal.report("wifi", true); false } else network
            }, signal = signal)
        }
        runCurrent()
        result.await()
        assertEquals(2, probes)
    }

    // A renewal the API holds (429) is waited out too: its Retry-After, not a definitive refusal.
    @Test fun onlyAPathToTheServerInDoubtIsTransientAndTheBackoffIsBounded() {
        for (code in listOf("network_unavailable", "openvpn_connection_timeout", "openvpn_reconnect_required",
            "wireguard_handshake_timeout", "openvpn_renewal_rate_limited", "stealth_handshake_timeout",
        )) assertTrue(code, startFailureIsTransient(code))
        for (code in listOf(null, "tls_certificate_revoked", "openvpn_auth_failed", "openvpn_profile_unavailable",
            "openvpn_renewal_required", "vpn_permission_required", "openvpn_stop_timeout",
            "wireguard_stop_timeout", "system_vpn_resume_identity_changed", "session_operation_cancelled",
            "tun_establish_failed", "connection_failed", "stealth_entries_unavailable", "stealth_engine_unavailable",
            "cached_profile_unavailable")) assertFalse("$code", startFailureIsTransient(code))
        assertEquals(listOf(5_000L, 10_000L, 20_000L, 40_000L, 60_000L, 60_000L),
            (0..5).map { reconnectBackoffMillis(it) })
        assertEquals(5_000L, reconnectBackoffMillis(-1))
        assertEquals(60_000L, reconnectBackoffMillis(Int.MAX_VALUE))
    }

    // A wait says whether the network had to come back: a recovery or a restore then counts its
    // failures from the first again.
    @Test fun aNetworkWaitTellsWhetherItHadToWait() = runTest {
        assertFalse(awaitSystemVpnNetwork(isCurrent = { true }, hasNetwork = { true }, signal = signal))
        var network = false
        val waited = async { awaitSystemVpnNetwork(isCurrent = { true }, hasNetwork = { network }, signal = signal) }
        runCurrent()
        network = true
        signal.nudge() // a legacy look: no usable set is known, the network came back all the same
        assertTrue(waited.await())
        assertFalse(signal.awaitNetwork({ true }) { true })
    }

    // VM campaign of 28/11, E1: a restore shows its wait for a network as that wait begins, once, and never
    // when a network is there (a pause between attempts is no wait).
    @Test fun aNetworkWaitSaysOnceThatItBegins() = runTest {
        var begun = 0
        assertFalse(awaitSystemVpnNetwork(isCurrent = { true }, hasNetwork = { true }, signal = signal, onWaiting = { begun++ }))
        assertEquals(0, begun)
        var network = false
        var probes = 0
        val waited = async {
            awaitSystemVpnNetwork(isCurrent = { true }, hasNetwork = { ++probes; network }, signal = signal,
                onWaiting = { assertEquals("said after the first look", 1, probes); begun++ })
        }
        runCurrent()
        assertEquals(1, begun)
        signal.report("wifi", false)
        runCurrent()
        assertEquals("a look that finds none again says nothing more", 2, probes)
        assertEquals(1, begun)
        network = true
        signal.report("wifi", true)
        assertTrue(waited.await())
        assertEquals(1, begun)
    }

    // The backoff grew to a minute on one network: one that came back (a wait) or a change of the
    // usable networks starts it again at 5 s. Reports that change nothing keep it growing.
    @Test fun theBackoffStartsAgainAfterTheNetworkCameBackOrChanged() {
        val backoff = ReconnectBackoff { signal.changeCount }
        assertEquals(listOf(5_000L, 10_000L, 20_000L, 40_000L, 60_000L, 60_000L), List(6) { backoff.next(waited = false) })
        assertEquals(5_000L, backoff.next(waited = true))
        assertEquals(10_000L, backoff.next(waited = false))
        signal.report("wifi", true)
        assertEquals(5_000L, backoff.next(waited = false))
        assertEquals(10_000L, backoff.next(waited = false))
        signal.report("wifi", true) // a capability update of a network already usable
        signal.report("cellular", false) // one that was never usable
        signal.nudge()
        assertEquals(20_000L, backoff.next(waited = false))
        signal.report("wifi", false)
        assertEquals(5_000L, backoff.next(waited = false))
    }

    // Android 11 fallback of OpenVpnController.hasUsableNetwork: only the default network's info.
    @Test fun legacyDefaultNetworkNeedsAPresentPhysicalDefault() {
        assertFalse(legacyDefaultNetworkUsable(present = false, vpn = false, connected = false, blocked = false))
        assertFalse(legacyDefaultNetworkUsable(present = true, vpn = true, connected = true, blocked = false))
        assertFalse(legacyDefaultNetworkUsable(present = true, vpn = true, connected = false, blocked = true))
    }

    @Test fun legacyDefaultNetworkIsUsableWhenConnectedOrOnlyBlockedForThisApp() {
        assertTrue(legacyDefaultNetworkUsable(present = true, vpn = false, connected = true, blocked = false))
        // Doze, Battery Saver and Data Saver block the uid, not the network.
        assertTrue(legacyDefaultNetworkUsable(present = true, vpn = false, connected = false, blocked = true))
        assertFalse(legacyDefaultNetworkUsable(present = true, vpn = false, connected = false, blocked = false))
    }

    @Test fun userStopRequiresSettingsForAlwaysOnAndUnknownOnly() {
        assertTrue(userStopRequiresSettings(true))
        assertTrue(userStopRequiresSettings(null))
        assertFalse(userStopRequiresSettings(false))
    }

    // Review of D2 (27/11): a restore waiting with no tunnel said « non protégé » under lockdown too.
    // Android 8 to 11 tell the lockdown of the permanent VPN app they name; only ours counts.
    @Test fun theLockdownSettingCountsOnlyForThisAppAsThePermanentVpn() {
        assertTrue(systemLockdownBlocks(OWN, "1", OWN))
        assertFalse(systemLockdownBlocks(OWN, "0", OWN))
        assertFalse(systemLockdownBlocks(OWN, null, OWN))
        assertFalse(systemLockdownBlocks("com.example.othervpn", "1", OWN))
        assertFalse(systemLockdownBlocks(null, "1", OWN))
        assertFalse(systemLockdownBlocks(OWN, "true", OWN))
    }

    // Review of D1 and D2, second pass (27/11): Android 12+ refuse always_on_vpn_app (not @Readable)
    // but let every app read always_on_vpn_lockdown (@Readable), stored as `mAlwaysOn && mLockdown ?
    // 1 : 0`. The bridge read the refused key first: under lockdown, Android 12+ said « non protégé ».
    @Test fun android12PlusReadTheLockdownAloneAndAndroid11ThePairForThisApp() {
        val refusesTheApp = { key: String ->
            if (key == ALWAYS_ON_VPN_APP_KEY) throw SecurityException("not readable") else "1"
        }
        assertEquals(true, systemLockdownSetting(31, OWN, refusesTheApp))
        assertEquals(true, systemLockdownSetting(34, OWN, settings(app = "com.example.othervpn", lockdown = "1")))
        assertEquals(false, systemLockdownSetting(34, OWN, settings(app = OWN, lockdown = "0")))
        assertEquals(false, systemLockdownSetting(36, OWN, settings(app = null, lockdown = null)))
        assertEquals(null, systemLockdownSetting(34, OWN) { throw SecurityException("not readable") })
        // Android 8 to 11: only this app's lockdown counts.
        assertEquals(true, systemLockdownSetting(30, OWN, settings(app = OWN, lockdown = "1")))
        assertEquals(false, systemLockdownSetting(30, OWN, settings(app = "com.example.othervpn", lockdown = "1")))
        assertEquals(null, systemLockdownSetting(30, OWN, refusesTheApp))
    }

    @Test fun thePermanentVpnAppIsReadOnlyWhereAndroidLetsIt() {
        var asked = false
        assertEquals(null, systemAlwaysOnSetting(31, OWN) { asked = true; OWN })
        assertFalse("never asked on Android 12+", asked)
        assertEquals(true, systemAlwaysOnSetting(30, OWN, settings(app = OWN, lockdown = null)))
        assertEquals(false, systemAlwaysOnSetting(29, OWN, settings(app = "com.example.othervpn", lockdown = null)))
        assertEquals(false, systemAlwaysOnSetting(26, OWN, settings(app = null, lockdown = null)))
        assertEquals(null, systemAlwaysOnSetting(30, OWN) { throw SecurityException("not readable") })
    }

    // Second pass (27/11): Android answers a host with no established VPN false, knowing nothing.
    // While a system start waits without a tunnel, that false is never published: the settings
    // answer, or nothing. A lockdown the settings tell is published without a tunnel, as the
    // notification shows it; with a tunnel, Android's own answers stand. Fifth review (27/11): nor is
    // it outside a system start's state, without a tunnel (a host kept by a restore's or an explicit
    // connection's ERROR, by a plain disconnect); without a host, nothing is known there.
    @Test fun thePublishedFlagsNeverClaimAFalseAndroidDidNotKnow() {
        val none = { null as Boolean? }
        // The wait, Android 12+: lockdown readable, the permanent VPN app not.
        assertEquals(null to true, publishedSystemFlags(false to false, tunnel = false, restoreWithoutTunnel = true, none) { true })
        assertEquals(null to false, publishedSystemFlags(false to false, tunnel = false, restoreWithoutTunnel = true, none) { false })
        assertEquals(null to null, publishedSystemFlags(false to false, tunnel = false, restoreWithoutTunnel = true, none, none))
        // The wait, Android 8 to 11: both settings readable.
        assertEquals(true to true, publishedSystemFlags(false to false, tunnel = false, restoreWithoutTunnel = true, { true }) { true })
        assertEquals(false to false, publishedSystemFlags(null to null, tunnel = false, restoreWithoutTunnel = true, { false }) { false })
        // True is always known.
        assertEquals(true to true, publishedSystemFlags(true to true, tunnel = false, restoreWithoutTunnel = true, { false }) { false })
        // Outside a system start, without a tunnel: a running host's false is no answer either, the
        // settings answer (Android 12+: the lockdown alone; Android 8 to 11: both), or nothing.
        assertEquals(null to false, publishedSystemFlags(false to false, tunnel = false, restoreWithoutTunnel = false, none) { false })
        assertEquals(null to true, publishedSystemFlags(false to false, tunnel = false, restoreWithoutTunnel = false, none) { true })
        assertEquals(true to true, publishedSystemFlags(false to false, tunnel = false, restoreWithoutTunnel = false, { true }) { true })
        assertEquals(false to false, publishedSystemFlags(false to false, tunnel = false, restoreWithoutTunnel = false, { false }) { false })
        assertEquals(null to null, publishedSystemFlags(false to false, tunnel = false, restoreWithoutTunnel = false, none, none))
        // Without a host there, nothing is known: the settings tell only a lockdown.
        assertEquals(null to null, publishedSystemFlags(null to null, tunnel = false, restoreWithoutTunnel = false, none, none))
        assertEquals(null to null, publishedSystemFlags(null to null, tunnel = false, restoreWithoutTunnel = false, { true }) { false })
        assertEquals(null to true, publishedSystemFlags(null to null, tunnel = false, restoreWithoutTunnel = false, { true }) { true })
        // With a tunnel, the settings are not even read.
        val unread = { throw AssertionError("read with a tunnel") }
        assertEquals(true to false, publishedSystemFlags(true to false, tunnel = true, restoreWithoutTunnel = false, unread, unread))
        assertEquals(false to false, publishedSystemFlags(false to false, tunnel = true, restoreWithoutTunnel = false, unread, unread))
    }

    private fun settings(app: String?, lockdown: String?): (String) -> String? = { key ->
        when (key) {
            ALWAYS_ON_VPN_APP_KEY -> app
            ALWAYS_ON_VPN_LOCKDOWN_KEY -> lockdown
            else -> null
        }
    }

    private companion object {
        const val OWN = "com.fuzevpn"
    }
}
