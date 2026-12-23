package com.fuzevpn.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceRadiosTest {
    private val settings = mutableMapOf("wifi_on" to "1", "mobile_data" to "0")
    private val commands = mutableListOf<String>()
    private var refused = emptySet<String>()
    private var ignored = emptySet<String>()
    private var dataSetting = "mobile_data"

    /** Android writes the setting shortly after the command: here, at the third pause. */
    private var slow = false
    private var pauses = 0
    private val pending = mutableMapOf<String, String>()

    private fun shell(command: String): String {
        if (command.startsWith("settings get global ")) return "${settings[command.substringAfterLast(' ')]}\n"
        commands += command
        check(command !in refused) { "shell refused" }
        val (radio, state) = command.removePrefix("svc ").split(' ')
        if (radio !in ignored) {
            (if (slow) pending else settings)[if (radio == "wifi") "wifi_on" else dataSetting] = if (state == "enable") "1" else "0"
        }
        return ""
    }

    private fun pause() {
        if (++pauses == 3) settings.putAll(pending)
    }

    private fun radios() = DeviceRadios.read(::pause, ::shell)

    @Test fun eachRadioReturnsToTheStateReadBeforeTheTest() {
        radios()!!.use { it.setAll(true) }
        assertEquals(listOf("svc wifi enable", "svc data enable", "svc wifi enable", "svc data disable"), commands)
        assertEquals(mapOf("wifi_on" to "1", "mobile_data" to "0"), settings.toMap())
    }

    @Test fun restorationWaitsForAndroidToWriteTheSetting() {
        val opened = radios()!!
        opened.setAll(true)
        slow = true
        opened.close()
        assertEquals(3, pauses)
        assertEquals("0", settings["mobile_data"])
    }

    @Test fun mobileDataOfAPhoneWithSeveralSimsIsThatOfItsDataSubscription() {
        dataSetting = "mobile_data2"
        settings.putAll(mapOf("mobile_data" to "1", "multi_sim_data_call" to "2", dataSetting to "0"))
        radios()!!.use { it.setAll(true) }
        assertEquals("svc data disable", commands.last())
        assertEquals("0", settings[dataSetting])
        settings[dataSetting] = "2"
        assertNull(radios())
    }

    @Test fun anUnreadableInitialStateChangesNothing() {
        for (setting in listOf("wifi_on", "mobile_data")) {
            for (value in listOf("null", "", "2", "3", "cmd: Can't find service: settings")) {
                settings.putAll(mapOf("wifi_on" to "1", "mobile_data" to "1"))
                settings[setting] = value
                assertNull("$setting=$value", radios())
            }
        }
        assertEquals(emptyList<String>(), commands)
    }

    @Test fun aFailedTestOrCleanupStillRestoresBothRadios() {
        val failure = assertThrows(IllegalStateException::class.java) {
            radios()!!.use {
                it.setAll(false)
                error("cleanup of the bridge failed")
            }
        }
        assertEquals("cleanup of the bridge failed", failure.message)
        assertEquals(listOf("svc wifi enable", "svc data disable"), commands.takeLast(2))
    }

    @Test fun aRadioThatCannotBeRestoredIsReportedWithoutSkippingTheOther() {
        settings["mobile_data"] = "1"
        val opened = radios()!!
        opened.setAll(false)
        refused = setOf("svc wifi enable")
        assertTrue(assertThrows(AssertionError::class.java) { opened.close() }.message!!.contains("wifi (shell refused)"))
        assertEquals("1", settings["mobile_data"])
        refused = emptySet()
        ignored = setOf("wifi")
        val message = assertThrows(AssertionError::class.java) { opened.close() }.message!!
        assertTrue(message, message.contains("wifi (still not enabled)") && !message.contains("data ("))
    }
}
