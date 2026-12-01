package com.fuzevpn.android

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Campaign 26/11 (N4, D2, Android 14): after the crash, `dumpsys activity services` still listed
 * GoBackend$VpnService with `app=null`, `isForeground=true foregroundId=10101`, no restart
 * scheduled, and its notification « Reconnexion… · OpenVPN · trafic bloqué » stayed with no tunnel.
 *
 * Review of D2 (27/11): ActivityManager never lists such a record to the app. Without
 * REAL_GET_TASKS, getRunningServiceInfoLocked keeps only `sr.app != null && sr.app.uid ==
 * callingUid`: the app sees its records that have a process, never one a dead process left. The
 * first rule looked for a listed record without a process, which never comes: on a device it
 * released nothing. Each host class no process of the app runs is now stopped by its component.
 */
class OrphanedVpnHostTest {
    private val hosts = setOf(HOST, COMPANION)

    @Test fun withNothingListedEveryHostClassIsStoppedByItsComponent() {
        // What the app receives after a death that left the host's record: nothing of it.
        assertEquals(setOf(HOST, COMPANION), vpnHostsToRelease(emptyList(), hostHere = false, hosts))
        val others = listOf(ListedService(SENTINEL, 4242), ListedService(TILE, 4242))
        assertEquals(setOf(HOST, COMPANION), vpnHostsToRelease(others, hostHere = false, hosts))
    }

    @Test fun aHostClassListedWithAProcessIsNeverStopped() {
        // This process's own host, or one Android is creating in it (its process is set before onCreate).
        assertEquals(setOf(COMPANION), vpnHostsToRelease(listOf(ListedService(HOST, 4242)), hostHere = false, hosts))
        assertEquals(emptySet<String>(),
            vpnHostsToRelease(listOf(ListedService(HOST, 4242), ListedService(COMPANION, 4242)), hostHere = false, hosts))
    }

    @Test fun nothingIsStoppedWhileAHostRunsHere() {
        assertEquals(emptySet<String>(), vpnHostsToRelease(emptyList(), hostHere = true, hosts))
        assertEquals(emptySet<String>(), vpnHostsToRelease(listOf(ListedService(HOST, 4242)), hostHere = true, hosts))
    }

    @Test fun aRecordListedWithoutAProcessIsStoppedToo() {
        // Only a privileged caller sees one: a dead process's record, stopped as the unlisted one.
        assertEquals(setOf(HOST, COMPANION), vpnHostsToRelease(listOf(ListedService(HOST, 0)), hostHere = false, hosts))
    }

    @Test fun onlyTheGivenHostClassesAreEverStopped() {
        assertEquals(emptySet<String>(), vpnHostsToRelease(emptyList(), hostHere = false, emptySet()))
        assertEquals(setOf(HOST), vpnHostsToRelease(listOf(ListedService(SENTINEL, 0)), hostHere = false, setOf(HOST)))
    }

    private companion object {
        const val HOST = "com.wireguard.android.backend.GoBackend\$VpnService"
        const val COMPANION = "com.fuzevpn.android.VpnForegroundService"
        const val SENTINEL = "com.fuzevpn.android.SystemVpnResumeSentinel"
        const val TILE = "com.fuzevpn.android.VpnQuickTileService"
    }
}
