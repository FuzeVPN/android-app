package com.fuzevpn.android

import android.app.ActivityManager
import android.app.Instrumentation
import android.app.KeyguardManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import java.net.NetworkInterface
import java.util.Collections
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * End-to-end lifecycle validation for a signed-in physical Android device.
 *
 * The test deliberately drives only public UI semantics. It never reads the
 * encrypted session, profiles, certificates, keys, API responses, or logcat.
 * Host-side execution is provided by tools/test_redmi_vpn_lifecycle.ps1.
 */
@RunWith(AndroidJUnit4::class)
class RedmiVpnLifecycleInstrumentedTest {
    private val instrumentation: Instrumentation = InstrumentationRegistry.getInstrumentation()
    private val targetContext: Context = instrumentation.targetContext
    private val device: UiDevice = UiDevice.getInstance(instrumentation)
    private val connectivity: ConnectivityManager =
        targetContext.getSystemService(ConnectivityManager::class.java)
    private val activityManager: ActivityManager =
        targetContext.getSystemService(ActivityManager::class.java)
    private val keyguardManager: KeyguardManager =
        targetContext.getSystemService(KeyguardManager::class.java)

    private val arguments: Bundle = InstrumentationRegistry.getArguments()
    private val cycles: Int = arguments.getString("cycles")?.toIntOrNull()?.coerceIn(1, 10) ?: 3
    private val sourceLocation: String = safeLocationArgument("source_location", "Frankfurt-01")
    private val targetLocation: String = safeLocationArgument("target_location", "Frankfurt-02")
    private val connectionTimeoutMs: Long =
        arguments.getString("connection_timeout_seconds")
            ?.toLongOrNull()
            ?.coerceIn(30, 300)
            ?.times(1_000) ?: 120_000
    private val migrationTimeoutMs: Long =
        arguments.getString("migration_timeout_seconds")
            ?.toLongOrNull()
            ?.coerceIn(60, 600)
            ?.times(1_000) ?: 300_000

    private var launched = false

    @Before
    fun launchSignedInApplication() {
        // Never start the live matrix as part of an unfiltered connectedAndroidTest.
        assumeTrue(arguments.getString("redmi_lifecycle") == "true")
        device.wakeUp()
        check(!keyguardManager.isKeyguardLocked) {
            "device_locked: unlock the phone before starting the Redmi lifecycle test"
        }
        stage("PRECHECK device unlocked; launching application")
        check(targetContext.packageName == PACKAGE_NAME) { "unexpected_target_package" }
        check(targetContext.packageManager.getLaunchIntentForPackage(PACKAGE_NAME) != null) {
            "application_not_installed"
        }
        val launchResult = device.executeShellCommand(
            "am start -W -n $PACKAGE_NAME/${MainActivity::class.java.name}",
        )
        check(!launchResult.contains("Error", ignoreCase = true)) { "application_launch_failed" }
        assertTrue(
            "app_not_visible",
            device.wait(Until.hasObject(By.pkg(PACKAGE_NAME)), UI_TIMEOUT_MS),
        )
        launched = true
        requireSignedInHome()
        forceFrenchUi()
        ensureIdle()
    }

    @After
    fun leaveDeviceWithoutVpn() {
        if (!launched) return
        runCatching {
            if (hasActiveVpnService()) {
                navigateToConnection()
                clickText("Se déconnecter")
                waitForStopped(STOP_TIMEOUT_MS)
            }
        }
        stage("FINAL VPN network=${hasVpnNetwork()} service=${hasActiveVpnService()} tun=${hasTunnelInterface()}")
    }

    @Test
    fun runsRequestedVpnLifecycleMatrix() {
        stage("MATRIX cycles=$cycles source=$sourceLocation target=$targetLocation")

        repeat(cycles) { index ->
            connectAndDisconnect(
                Protocol.WIREGUARD,
                "WireGuard cycle ${index + 1}/$cycles",
                location = if (index == 0) sourceLocation else null,
            )
        }

        repeat(cycles) { index ->
            connectAndDisconnect(Protocol.OPENVPN, "OpenVPN cycle ${index + 1}/$cycles")
        }

        stage("HANDOFF WireGuard -> OpenVPN -> WireGuard")
        connectAndDisconnect(Protocol.WIREGUARD, "handoff WireGuard")
        connectAndDisconnect(Protocol.OPENVPN, "handoff OpenVPN")
        connectAndDisconnect(Protocol.WIREGUARD, "handoff WireGuard return")

        stage("LOCATION $sourceLocation -> $targetLocation using OpenVPN")
        connectAndDisconnect(Protocol.OPENVPN, "location source $sourceLocation", sourceLocation)
        connectAndDisconnect(Protocol.OPENVPN, "location target $targetLocation", targetLocation, requireChange = true)

        assertStopped("matrix completion")
        stage("PASS lifecycle matrix completed and VPN fully stopped")
    }

    @Test
    fun releasesOpenVpnProfileBeforeDirectWireGuardLocationSwitch() {
        stage(
            "ROOT FLOW OpenVPN $sourceLocation -> WireGuard $targetLocation " +
                "without device migration",
        )

        // Establishing OpenVPN first guarantees that the logical device owns an
        // OpenVPN profile. A subsequent WireGuard move must revoke only that
        // profile and retry the direct registration once; it must never start a
        // whole-device location migration.
        connectAndDisconnect(Protocol.OPENVPN, "root-flow OpenVPN profile at $sourceLocation", sourceLocation)
        connectAndDisconnect(
            Protocol.WIREGUARD,
            "root-flow WireGuard at $targetLocation",
            targetLocation,
            requireChange = true,
            forbidLocationMigration = true,
        )
        stage("PASS OpenVPN to WireGuard location switch without migration banner")
    }

    private fun connectAndDisconnect(
        protocol: Protocol,
        label: String,
        location: String? = null,
        requireChange: Boolean = false,
        forbidLocationMigration: Boolean = false,
    ) {
        stage("START $label")
        navigateToConnection()
        selectProtocol(protocol)
        // The confirmation on the Locations tab starts a connection itself.
        val changed = location != null && changeLocationAndConnect(location)
        check(changed || !requireChange) { "location_change_expected" }
        if (!changed) clickText("Se connecter")
        val timeoutMs = if (changed && protocol == Protocol.OPENVPN) migrationTimeoutMs else connectionTimeoutMs
        waitForConnected(protocol, timeoutMs, forbidLocationMigration)
        // All cycles without a move run on the initial source server.
        verifyActiveLocation(location ?: sourceLocation)
        stage(
            "CONNECTED $label network=${hasVpnNetwork()} " +
                "service=${hasSharedVpnHost()} tun=${hasTunnelInterface()}",
        )
        clickText("Se déconnecter")
        waitForStopped(STOP_TIMEOUT_MS)
        assertStopped(label)
        stage("STOPPED $label network=false service=false tun=false")
    }

    private fun waitForConnected(
        protocol: Protocol,
        timeoutMs: Long,
        forbidLocationMigration: Boolean = false,
    ) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            requireAppWindow()
            // The generic "Changement d’emplacement…" button is shown during
            // every switch. Only the exact banner title denotes a migration on WireGuard.
            if (forbidLocationMigration && hasLabel("Changement d’emplacement")) {
                error("unexpected_device_location_migration_for_wireguard")
            }
            val uiConnected = hasLabel("Connecté")
            if (uiConnected && hasLabel(protocol.banner) && hasVpnNetwork() &&
                hasSharedVpnHost() && hasTunnelInterface()
            ) return
            failIfVisibleNotice()
            Thread.sleep(POLL_MS)
        }
        error(
            "connection_timeout_${protocol.code}: ui=${hasLabel("Connecté")} " +
                "network=${hasVpnNetwork()} service=${hasSharedVpnHost()} " +
                "tun=${hasTunnelInterface()} services=${runningVpnServices().joinToString()}",
        )
    }

    private fun waitForStopped(timeoutMs: Long) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            requireAppWindow()
            val uiIdle = hasLabel("Déconnecté")
            if (uiIdle && !hasVpnNetwork() && !hasActiveVpnService() && !hasTunnelInterface()) return
            Thread.sleep(POLL_MS)
        }
        error(
            "vpn_stop_timeout: network=${hasVpnNetwork()} service=${hasActiveVpnService()} " +
                "tun=${hasTunnelInterface()} services=${runningVpnServices().joinToString()}",
        )
    }

    private fun assertStopped(stage: String) {
        assertFalse("$stage: VPN transport is still active", hasVpnNetwork())
        assertFalse("$stage: VPN foreground service is still active", hasActiveVpnService())
        assertFalse("$stage: TUN interface is still active", hasTunnelInterface())
    }

    private fun ensureIdle() {
        navigateToConnection()
        if (!hasVpnNetwork() && !hasActiveVpnService() && !hasTunnelInterface()) return
        check(hasActiveVpnService()) { "preexisting_vpn_active" }
        clickText("Se déconnecter")
        waitForStopped(STOP_TIMEOUT_MS)
    }

    private fun requireSignedInHome() {
        check(waitForAnyText(ACCOUNT_LABELS) != null) {
            "signed_in_session_required: sign in and load locations before running this test"
        }
    }

    private fun forceFrenchUi() {
        if (hasLabel("Compte")) return
        clickClickable(waitForAnyText(ACCOUNT_LABELS) ?: error("account_tab_not_found"))
        clickClickable(findWithScroll { LANGUAGE_LABELS.firstNotNullOfOrNull(::findLabel) }
            ?: error("language_selector_not_found"))
        clickText("Français")
        check(waitForAnyText(listOf("Compte")) != null) { "french_locale_not_applied" }
    }

    private fun navigateToConnection() {
        if (hasLabel("Votre connexion")) return
        clickClickable(waitForAnyText(listOf("Connexion")) ?: error("connection_tab_not_found"))
        check(findWithScroll(towardsTop = true) { findLabel("Votre connexion") } != null) {
            "connection_page_not_visible"
        }
    }

    private fun selectProtocol(protocol: Protocol) {
        if (hasLabel(protocol.banner)) return
        val advanced = findWithScroll { findLabel("Options avancées") }
            ?: error("advanced_options_not_found")
        // The expansion can survive a tab change. The protocol options carry
        // their own labels, separate from the "Protocole · …" subtitle.
        if (!hasLabel("Protocole") && !hasLabel(protocol.uiLabel)) clickClickable(advanced)
        val node = findWithScroll { findLabel(protocol.uiLabel) }
            ?: error("protocol_not_available_${protocol.code}")
        clickClickable(node)
        // Leave the expansion in its initial state for the next protocol
        // switch. It persists across changes of tab and can extend offscreen.
        clickClickable(findWithScroll(towardsTop = true) { findLabel("Options avancées") }
            ?: error("advanced_options_not_found"))
        navigateToConnection()
        check(waitForAnyText(listOf(protocol.banner)) != null) { "protocol_not_selected_${protocol.code}" }
    }

    /** Returns true only if a confirmation actually started a connection. */
    private fun changeLocationAndConnect(location: String): Boolean {
        clickText("Emplacements")
        val field = findWithScroll(towardsTop = true) {
            device.findObject(By.pkg(PACKAGE_NAME).clazz("android.widget.EditText"))
        } ?: error("location_search_not_found")
        // Search presents a flat list of servers. Match a whole row title,
        // never a city group, the text field, or Frankfurt 10 for Frankfurt 1.
        val names = RedmiUiGuard.locationNames(location)
        val query = location.replace(Regex("-[0-9]+$"), "").replace('-', ' ')
        appGesture(field) { field.text = query }
        Thread.sleep(UI_SETTLE_MS)
        val target = findWithScroll {
            names.firstNotNullOfOrNull { name ->
                findLabel(name)?.takeUnless { it.className == "android.widget.EditText" }
            }
        } ?: error("location_not_available_$location")
        if (target.isSelected || labelValue(target).contains("Emplacement sélectionné")) {
            navigateToConnection()
            return false
        }
        clickClickable(target)
        check(waitForAnyText(listOf("Changer d’emplacement ?")) != null &&
            names.any { hasLabel("Le VPN va tenter une connexion à $it.") }
        ) { "location_confirmation_mismatch" }
        clickText("Changer et se connecter")
        return true
    }

    private fun verifyActiveLocation(expected: String) {
        val details = "Détails de la connexion"
        clickText(details)
        // The metric has its own merged semantics node. A destination elsewhere
        // on the page (e.g. the progress banner) is not evidence of its activation.
        val active = findWithScroll { findLabel("Emplacement actif") }
            ?: error("active_location_metric_not_found")
        check(RedmiUiGuard.matchesActiveLocation(labelValue(active), expected)) {
            "unexpected_active_location_expected_$expected"
        }
        stage("ACTIVE location=$expected")
        clickClickable(findWithScroll(towardsTop = true) { findLabel(details) }
            ?: error("connection_details_not_found"))
        navigateToConnection()
    }

    private fun failIfVisibleNotice() {
        if (device.hasObject(By.pkg(PACKAGE_NAME).textContains("Code diagnostic")) ||
            device.hasObject(By.pkg(PACKAGE_NAME).descContains("Code diagnostic"))
        ) error("vpn_notice")
    }

    private fun clickText(text: String) {
        clickClickable(findWithScroll { findLabel(text) } ?: error("ui_action_not_found_$text"))
    }

    private fun waitForAnyText(labels: List<String>): UiObject2? {
        val deadline = SystemClock.elapsedRealtime() + UI_TIMEOUT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            requireAppWindow()
            labels.firstNotNullOfOrNull(::findLabel)?.let { return it }
            Thread.sleep(POLL_MS)
        }
        return null
    }

    private fun labelValue(node: UiObject2): String =
        node.text?.takeIf { it.isNotBlank() } ?: node.contentDescription ?: ""

    private fun hasLabel(label: String): Boolean = findLabel(label) != null

    private fun findLabel(label: String): UiObject2? {
        val pattern = RedmiUiGuard.line(label)
        return device.findObject(By.pkg(PACKAGE_NAME).text(pattern))
            ?: device.findObject(By.pkg(PACKAGE_NAME).desc(pattern))
    }

    private fun findWithScroll(towardsTop: Boolean = false, lookup: () -> UiObject2?): UiObject2? {
        val deadline = SystemClock.elapsedRealtime() + UI_TIMEOUT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            requireAppWindow()
            lookup()?.let { return it }
            // Constrain the gesture to the app's visible scrollable content.
            device.findObject(By.pkg(PACKAGE_NAME).scrollable(true))?.let { list ->
                appGesture(list) {
                    list.scroll(if (towardsTop) Direction.UP else Direction.DOWN, 0.6f)
                }
            }
            Thread.sleep(UI_SETTLE_MS)
        }
        return null
    }

    private fun clickClickable(objectFound: UiObject2) {
        check(objectFound.isEnabled) { "ui_action_disabled" }
        var current: UiObject2? = objectFound
        repeat(6) {
            val candidate = current ?: error("clickable_ancestor_not_found")
            if (candidate.isClickable && candidate.isEnabled) {
                appGesture(candidate) { candidate.click() }
                Thread.sleep(UI_SETTLE_MS)
                return
            }
            current = candidate.parent
        }
        error("clickable_ancestor_not_found")
    }

    private fun requireAppWindow() {
        check(!keyguardManager.isKeyguardLocked && device.currentPackageName == PACKAGE_NAME) {
            "unexpected_window: pre-authorize VPN and notifications before the test"
        }
    }

    private fun appGesture(target: UiObject2, perform: () -> Unit) {
        RedmiUiGuard.perform(target.applicationPackage, device.currentPackageName, keyguardManager.isKeyguardLocked, perform)
    }

    // `am instrument` can start this process right after a VPN teardown: on Android 11 its
    // ConnectivityManager may then answer for package android (bind race, campaign vm31i) and
    // refuse capabilities until the process dies. The legacy type of a network has no such check.
    @Suppress("DEPRECATION")
    private fun hasVpnNetwork(): Boolean = connectivity.allNetworks.any { network ->
        try {
            connectivity.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        } catch (_: SecurityException) {
            connectivity.getNetworkInfo(network)?.type == ConnectivityManager.TYPE_VPN
        }
    }

    private fun hasTunnelInterface(): Boolean = runCatching {
        Collections.list(NetworkInterface.getNetworkInterfaces()).any { networkInterface ->
            networkInterface.isUp && TUN_INTERFACE.matches(networkInterface.name)
        }
    }.getOrDefault(false)

    @Suppress("DEPRECATION")
    private fun runningVpnServices(): List<String> =
        activityManager.getRunningServices(256)
            .map { it.service.className }
            .filter { it == VPN_HOST || it == "com.fuzevpn.android.VpnForegroundService" }
            .sorted()

    private fun hasActiveVpnService(): Boolean = runningVpnServices().isNotEmpty()

    private fun hasSharedVpnHost(): Boolean = VPN_HOST in runningVpnServices()

    private fun safeLocationArgument(key: String, fallback: String): String {
        val value = arguments.getString(key) ?: fallback
        require(SAFE_LOCATION.matches(value)) { "unsafe_$key" }
        return value
    }

    private fun stage(message: String) {
        val safe = message.replace(Regex("[^A-Za-z0-9 _./:=\\-]"), "?").take(300)
        instrumentation.sendStatus(
            2,
            Bundle().apply { putString(Instrumentation.REPORT_KEY_STREAMRESULT, "\n[FUZEVPN] $safe\n") },
        )
    }

    private enum class Protocol(val code: String, val uiLabel: String) {
        WIREGUARD("wireguard", "WireGuard"),
        OPENVPN("openvpn", "OpenVPN");

        val banner: String get() = "Protocole · $uiLabel"
    }

    private companion object {
        const val PACKAGE_NAME = RedmiUiGuard.PACKAGE_NAME
        const val VPN_HOST = "com.wireguard.android.backend.GoBackend\$VpnService"
        const val UI_TIMEOUT_MS = 20_000L
        const val STOP_TIMEOUT_MS = 30_000L
        const val POLL_MS = 500L
        const val UI_SETTLE_MS = 800L

        val SAFE_LOCATION = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
        val TUN_INTERFACE = Regex("^(?:tun[0-9]+|wg[0-9]+|vpn[A-Za-z0-9._-]*)$", RegexOption.IGNORE_CASE)
        val ACCOUNT_LABELS = listOf("Compte", "Account", "Cuenta", "Konto")
        val LANGUAGE_LABELS = listOf("Langue", "Language", "Idioma", "Sprache")
    }
}
