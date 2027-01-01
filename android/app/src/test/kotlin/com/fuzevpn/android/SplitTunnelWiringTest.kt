package com.fuzevpn.android

import android.content.pm.PackageManager
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Split tunneling where Android itself applies it. VpnService.Builder and PackageManager are not
 * available to JVM tests and the bridge-host suite fakes OpenVpnService, so this wiring is pinned
 * in the source.
 */
class SplitTunnelWiringTest {
    private fun source(path: String): String = listOf("src/main", "android/app/src/main")
        .map { File(it, path) }
        .first { it.isFile }
        .readText()

    private fun kotlin(name: String) = source("kotlin/com/fuzevpn/android/$name")

    // Google Play reserves QUERY_ALL_PACKAGES to apps whose core purpose needs it: the apps of the
    // phone's and the TV's launchers are visible through these two intents instead.
    @Test fun theManifestSeesOnlyTheLaunchersApps() {
        val manifest = source("AndroidManifest.xml").replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")
        assertFalse(manifest.contains("QUERY_ALL_PACKAGES"))
        val queries = Regex("<queries>(.*?)</queries>", RegexOption.DOT_MATCHES_ALL).findAll(manifest).toList()
        assertEquals(1, queries.size)
        val declared = queries.single().groupValues[1]
        assertEquals(listOf("android.intent.action.MAIN", "android.intent.category.LAUNCHER",
            "android.intent.action.MAIN", "android.intent.category.LEANBACK_LAUNCHER"),
            Regex("android:name=\"([^\"]+)\"").findAll(declared).map { it.groupValues[1] }.toList())
        assertFalse(declared.contains("<package"))
        assertFalse(declared.contains("<provider"))
    }

    // Each OpenVPN establish() excludes the apps of its connection, and a retained TUN is reused
    // only for a plan with the same apps.
    @Test fun eachOpenVpnInterfaceExcludesTheAppsOfItsConnection() {
        val establish = block(kotlin("OpenVpnService.kt"), "internal fun establishFromPlan(")
        val plan = establish.indexOf(".copy(excludedApplications = excludedApplications)")
        val reuse = establish.indexOf("reuseRetainedTun(validated, service)")
        val excluded = establish.indexOf("val accepted = acceptedExclusions(validated.excludedApplications) {")
        val disallowed = establish.indexOf("builder.addDisallowedApplication(it)")
        val established = establish.indexOf("builder.establish()")
        val noted = establish.indexOf("establishedExclusions = accepted")
        assertTrue(establish, plan in 0 until reuse)
        assertTrue(establish, excluded in 0 until disallowed)
        assertTrue(establish, disallowed in 0 until established)
        // Noted once Android created it: a refused or a reused interface keeps the list of the one in place.
        assertTrue(establish, established in 0 until noted)
        assertEquals("noted elsewhere", 1, Regex("""establishedExclusions = accepted""").findAll(kotlin("OpenVpnService.kt")).count())
        assertFalse(establish, establish.contains("addAllowedApplication"))
    }

    // An app removed since the bridge checked it does not fail the tunnel, and is not named as excluded.
    @Test fun onlyTheAppsAndroidAcceptsAreNamedAsExcluded() {
        val asked = mutableListOf<String>()
        val accepted = OpenVpnService.acceptedExclusions(listOf("a.one", "a.gone", "a.two")) {
            asked += it
            if (it == "a.gone") throw PackageManager.NameNotFoundException()
        }
        assertEquals(listOf("a.one", "a.gone", "a.two"), asked)
        assertEquals(listOf("a.one", "a.two"), accepted)
        // Any other refusal still fails the interface, never a tunnel with fewer exclusions than it says.
        assertThrows(UnsupportedOperationException::class.java) {
            OpenVpnService.acceptedExclusions(listOf("a.one")) { throw UnsupportedOperationException() }
        }
    }

    @Test fun theBridgeSetsTheListBeforeEachNewOpenVpnService() {
        val bridge = kotlin("AndroidVpnBridge.kt")
        val app = block(bridge, "private suspend fun connectOpenVpn(")
        val local = block(bridge, "private suspend fun reconnectOpenVpn(")
        assertTrue(app.contains("prepareOpenVpnServiceLocked(exclusions, restoring = false, reportFailure = true"))
        assertTrue(local.contains("prepareOpenVpnServiceLocked(exclusions, restoring, reportFailure = false)"))
        val service = block(bridge, "private fun prepareOpenVpnServiceLocked(")
        val excluded = service.indexOf(
            "OpenVpnService.excludeApplications(beginTunnelExclusions(startedByAndroid = restoring, before = exclusions))")
        assertTrue(excluded in 0 until service.indexOf("OpenVpnService.start(appContext)"))
        // Neither caller may start the service independently of the exclusion check.
        for (body in listOf(app, local)) assertFalse(body.contains("OpenVpnService.start("))
        val command = block(bridge, "private suspend fun connectWireGuard(")
        assertTrue(command.contains("startWireGuardLocked(round, connectionSession, restoring, timing, exclusions, tileStart)"))
        val wireGuard = block(bridge, "private fun startWireGuardLocked(")
        assertTrue(wireGuard.indexOf("val excludedApps = beginTunnelExclusions(startedByAndroid = restoring, before = exclusions)") in 0 until
            wireGuard.indexOf("tryWireGuardStages(round, excludedApps, timing, tileStart)"))
        val attempts = block(bridge, "private fun tryWireGuardStages(")
        assertTrue(attempts.contains("wireGuard.connect(attempt, excludedApps,"))
    }

    // Its pauses when the storage refuses it come with the tunnel in place still up, and before VpnService.prepare,
    // which ends another app's VPN.
    @Test fun theBridgeWaitsForTheListBeforeItStopsAnyVpn() {
        val bridge = kotlin("AndroidVpnBridge.kt")
        for (start in listOf("private suspend fun connectWireGuard(", "private suspend fun connectOpenVpn(",
            "private suspend fun reconnectOpenVpn(")) {
            val body = block(bridge, start)
            val read = body.indexOf("val exclusions = preferences.exclusionsBeforeStop()")
            val check = body.indexOf(if (start.contains(" connectOpenVpn(")) "checkRequest(" else "checkLocalStart(")
            val consent = body.indexOf("ensureVpnAuthorized(")
            val stop = body.indexOf("stopForReplacementLocked(")
            assertTrue(start, read in 0 until check && check < consent && consent < stop)
            assertFalse(start, body.contains("disconnectLocked("))
        }
        assertTrue(block(bridge, "private fun checkLocalStart(").contains("checkRequest(epoch)"))
        val stop = block(bridge, "private suspend fun stopForReplacementLocked(")
        assertTrue(stop.indexOf("invalidateResumeRecord()") in 0 until stop.indexOf("disconnectLocked("))
        val preferences = kotlin("BridgePreferences.kt")
        assertTrue(block(preferences, "fun beginTunnelExclusions(").contains("StoragePatience.atOnce"))
        assertFalse(block(bridge, "private fun beginTunnelExclusions(").contains(Regex("sleep|delay")))
    }

    private fun block(source: String, start: String): String {
        val at = source.indexOf(start)
        assertTrue("missing: $start", at >= 0)
        val open = source.indexOf('{', source.indexOf(')', at))
        var depth = 0
        for (index in open until source.length) {
            when (source[index]) {
                '{' -> depth += 1
                '}' -> if (--depth == 0) return source.substring(at, index + 1)
            }
        }
        throw AssertionError("unbalanced: $start")
    }
}
