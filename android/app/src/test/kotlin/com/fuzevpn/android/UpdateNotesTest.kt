package com.fuzevpn.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

/** Android 16 VM, 26/12/2026: updated with its VPN on, the app had no network left until the device restarted. */
class UpdateNotesTest {
    private val installed = 1_790_000_000_000L
    private val started = installed + 86_400_000
    private val updated = started + 3_600_000

    private fun maybeCut(sdk: Int = 36, installedMs: Long = installed, updatedMs: Long = updated, startedMs: Long = started, kept: Long = 0) =
        UpdateNotes.maybeCut(sdk, installedMs, updatedMs, startedMs, kept)

    private fun source(name: String) = String(Files.readAllBytes(Path.of("src/main/kotlin/com/fuzevpn/android", name)), Charsets.UTF_8).replace("\r\n", "\n")

    @Test fun nothingAnsweredSinceTheUpdate() {
        for (sdk in 29..36) assertTrue("$sdk", maybeCut(sdk))
        // Kept by an earlier update only.
        assertTrue(maybeCut(kept = installed))
        assertTrue(maybeCut(kept = updated - 1))
    }

    @Test fun anAnswerARestartOrAFirstInstallRulesItOut() {
        assertFalse("answered since", maybeCut(kept = updated))
        assertFalse("the device restarted since", maybeCut(startedMs = updated + 1))
        assertFalse("never updated", maybeCut(installedMs = updated))
        // Android 8 and 9 have no such rule, and Android 17 no longer sets it.
        for (sdk in listOf(26, 27, 28, 37)) assertFalse("$sdk", maybeCut(sdk))
    }

    @Test fun theNotificationSaysItBelowItsOwnWords() {
        val shown = source("VpnForegroundService.kt").substringAfter("internal fun notificationFor(").substringBefore("private fun ensureChannel(")
        assertTrue(shown, shown.contains("(status == VpnStatus.CONNECTING || status == VpnStatus.ERROR) &&\n" +
            "                UpdateNotes.triedInVain && UpdateNotes.networkMaybeCut(context)"))
        assertTrue(shown, shown.contains(".setContentText(words.text(localized))"))
        assertTrue(shown, shown.contains(".bigText(words.text(localized) + \"\\n\" + localized.getString(R.string.vpn_network_cut_by_update))"))
        // Never before a try: an app updated with its VPN off has only not asked anything yet.
        assertTrue(source("AndroidVpnBridge.kt").contains("if (code != \"network_unavailable\") UpdateNotes.unanswered(appContext)"))
        // Nor after one that found no network. A silent OpenVPN server ends with either code.
        assertTrue(source("UpdateNotes.kt").contains("fun unanswered(context: Context) {\n        if (networkMaybeCut(context)) triedInVain = true"))
        assertTrue(source("openvpn/OpenVpnController.kt").contains(
            "if (terminal?.isConnected() != true && (code == \"openvpn_connection_timeout\" || code == \"openvpn_reconnect_required\")) {\n" +
                "            UpdateNotes.unanswered(appContext)\n        }\n        return failAndStopLocked(code)"))
    }

    @Test fun theNotesAreReadWithoutAnyRiskForTheApp() {
        val notes = source("UpdateNotes.kt")
        assertEquals(3, notes.split("} catch (_: Exception) {").size - 1)
        // Android's own check of a network that is not the tunnel: without it, the network itself may be at fault.
        assertTrue(notes, notes.contains("getSystemService(ConnectivityManager::class.java)?.physicalApiNetwork()\n"))
        assertTrue(notes, notes.contains("fun networkMaybeCut(context: Context): Boolean = cutNetwork(context) != null\n"))
        // The first answer, whoever got it, takes the advice off the notification of a start that failed.
        assertTrue(notes, notes.contains("""
                preferences(context).edit { putLong(KEPT_SINCE, updated) }
                if (triedInVain) {
                    runCatching { VpnForegroundService.relocalize(context) }
                    runCatching { WireGuardForegroundNotifier.relocalize() }
                }
""".trimStart('\n')))
        // A restart mark is no answer: a restore that still waits for a network leaves one too.
        assertFalse(notes, notes.substringAfter("fun markLeft(").substringBefore("\n    }").contains("networkKept("))
        val device = source("DeviceProfile.kt")
        assertTrue(device, device.contains("\"networkMaybeCut\" -> result.success(UpdateNotes.networkMaybeCut(appContext))"))
        assertTrue(device, device.contains("UpdateNotes.networkKept(appContext)\n                    result.success(null)"))
    }

    @Test fun whateverAnswersRulesItOutWithoutTheAppEverBeingOpened() {
        assertTrue(source("AndroidVpnBridge.kt").contains("androidVpn.established(tunnelInstanceEpoch.get())"))
        assertTrue(source("AndroidVpnProtection.kt").contains(
            "if (establishedTunnel.get()?.instance == instance) return\n        UpdateNotes.networkKept(appContext)\n        " +
            "establishedTunnel.set(Established(instance))"))
        for (api in listOf("SessionRenewalApi.kt", "openvpn/OpenVpnRenewalApi.kt")) {
            assertTrue(api, source(api).contains("val status = connection.responseCode\n            UpdateNotes.networkKept(appContext)"))
        }
        // Nor can Android have cut anything when the update found no tunnel up, unless an earlier one already had.
        val sentinel = source("SystemVpnResumeSentinel.kt")
        assertTrue(sentinel.contains("if (!marked && !updateSettled && updateFoundNoTunnel(context)) UpdateNotes.networkKept(context)"))
        // Android 10 tells neither.
        assertTrue(sentinel.contains("private fun updateFoundNoTunnel(context: Context): Boolean {\n" +
            "            val exits = pastExits(context) ?: return false"))
        assertTrue(sentinel.contains("return updateEndedNoTunnel(exits, main, updated) &&\n" +
            "                !earlierUpdateMayHaveCut(exits, main, updated, UpdateNotes.deviceStartedMs(), UpdateNotes.keptSince(context))"))
    }

    @Test fun aRestoreLetsTheDeviceStopBeforeItReservesAgain() {
        assertTrue(source("SharedVpnHost.kt").contains(
            "AndroidVpnBridge.obtain(applicationContext).onDeviceStopping()\n                val answer = goAsync()"))
        val bridge = source("AndroidVpnBridge.kt")
        val restore = bridge.substringAfter("private suspend fun restoreReserved(").substringBefore("private suspend fun connectReserved(")
        val wait = restore.indexOf("val waited = attempt.awaitNetwork(target)")
        val stops = restore.indexOf("val heldBack = letDeviceStop()")
        val reserve = restore.indexOf("val reserveAgain = pause != null || heldBack")
        val connect = restore.indexOf("attempt.access { connectReserved(reserved, reserveAgain) }")
        assertTrue(restore, wait >= 0 && wait < stops && stops < reserve && reserve < connect)
        val start = bridge.substringAfter("private suspend fun connectReserved(").substringBefore("private suspend fun returnAfterRefusal(")
        val claim = start.substringBefore("when (target.protocol)")
        assertTrue(start, claim != start)
        val locked = claim.substringAfter("if (reserveAgain) withTunnelOperation {").substringBefore("}")
        assertTrue(claim, claim.contains("if (reserveAgain) withTunnelOperation {"))
        assertEquals(listOf("checkStillOurs()", "resumeRegistry.reserveAgain(reserved)", "giveBackAsDeviceStops()"),
            locked.trim().lines().map { it.trim() })
    }
}
