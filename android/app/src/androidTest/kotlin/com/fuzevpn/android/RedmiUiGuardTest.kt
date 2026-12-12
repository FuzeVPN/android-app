package com.fuzevpn.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure JVM checks. These doubles never start an Activity or invoke a device action. */
class RedmiUiGuardTest {
    @Test
    fun rejectsForeignDialogsAndStaleOrLockedAppWindowsWithoutTapping() {
        val app = RedmiUiGuard.PACKAGE_NAME
        var taps = 0
        for (other in listOf("com.android.vpndialogs", "android", "example.other", null)) {
            for ((owner, foreground) in listOf(other to other, app to other, other to app)) {
                assertThrows(IllegalStateException::class.java) {
                    RedmiUiGuard.perform(owner, foreground, false) { taps++ }
                }
            }
        }
        assertThrows(IllegalStateException::class.java) {
            RedmiUiGuard.perform(app, app, true) { taps++ }
        }
        assertEquals(0, taps)
        RedmiUiGuard.perform(app, app, false) { taps++ }
        assertEquals(1, taps)
    }

    @Test
    fun targetsWholeLabelsInMergedFlutterNodes() {
        fun matches(label: String, node: String) = RedmiUiGuard.line(label).matcher(node).matches()
        assertTrue(matches("Compte", "Compte\nOnglet 3 sur 3"))
        assertTrue(matches("Protocole · OpenVPN", "Options avancées\nProtocole · OpenVPN"))
        assertFalse(matches("Changement d’emplacement", "Changement d’emplacement…"))
        assertFalse(matches("WireGuard", "Utilise WireGuard."))
        assertFalse(matches("Frankfurt 1", "Frankfurt 10\nAllemagne"))
        assertFalse(matches("Connecté", "Déconnecté"))
    }

    @Test
    fun verifiesTheDestinationInTheActiveMetricEvenWhenTheTunnelLooksConnected() {
        fun matches(metric: String) = RedmiUiGuard.matchesActiveLocation(metric, "Frankfurt-02")
        assertTrue(matches("Emplacement actif\nFrankfurt 2"))
        assertTrue(matches("Emplacement actif\nFrankfurt 02"))
        assertTrue(matches("Emplacement actif\nFrankfurt-02"))
        assertFalse(matches("Emplacement actif\nFrankfurt 1"))
        assertFalse(matches("Emplacement actif\nFrankfurt 20"))
        assertFalse(matches("Emplacement actif\nFrankfurt 1\nFrankfurt 2"))
        assertFalse(matches("Emplacement sélectionné\nFrankfurt 2"))
    }
}
