package com.fuzevpn.android

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.CellularNetwork
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import android.net.SystemPackageConnectivityManager
import android.net.VpnService
import android.os.UserManager
import com.fuzevpn.android.stealth.StealthAddressFamily
import com.fuzevpn.android.stealth.StealthEntries
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.android.HarnessMain
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

internal class HostContext : Context()

internal class ResultProbe : MethodChannel.Result {
    private val done = CountDownLatch(1)
    @Volatile var value: Any? = null
    @Volatile var error: String? = null
    @Volatile var details: Any? = null
    override fun success(value: Any?) { this.value = value; done.countDown() }
    override fun error(code: String, message: String?, details: Any?) { error = code; this.details = details; done.countDown() }
    override fun notImplemented() { error = "not_implemented"; done.countDown() }
    fun await(): ResultProbe { check(done.await(20, TimeUnit.SECONDS)) { "method result never delivered" }; return this }
    val pending: Boolean get() = done.count > 0
}

/** Read by the test thread while the main thread delivers: iterations take a snapshot. */
internal class EventProbe : EventChannel.EventSink {
    val events: MutableList<String> = CopyOnWriteArrayList()
    val terminations: MutableList<Map<*, *>> = CopyOnWriteArrayList()
    /** always_on/lockdown of each event, in order: "status:always_on/lockdown". */
    val protections: MutableList<String> = CopyOnWriteArrayList()
    /** Each event and its resume_state, in order: "status/protocol/message_code:resume_state". */
    val steps: MutableList<String> = CopyOnWriteArrayList()
    /** host_without_tunnel of each event, in order: "status:true", or "status:null" without it. */
    val hosts: MutableList<String> = CopyOnWriteArrayList()
    /** transport of each event, in order: "status:stealth", or "status:null" without it. */
    val transports: MutableList<String> = CopyOnWriteArrayList()
    override fun success(event: Any?) {
        val map = event as Map<*, *>
        events += "${map["status"]}/${map["protocol"]}/${map["message_code"]}"
        protections += "${map["status"]}:" + (map["system_protection"] as? Map<*, *>).let { "${it?.get("always_on")}/${it?.get("lockdown")}" }
        steps += "${map["status"]}/${map["protocol"]}/${map["message_code"]}:" + (map["system_protection"] as? Map<*, *>)?.get("resume_state")
        hosts += "${map["status"]}:${map["host_without_tunnel"]}"
        transports += "${map["status"]}:${map["transport"]}"
        (map["session_termination"] as? Map<*, *>)?.let { terminations += it }
    }
    override fun error(code: String, message: String?, details: Any?) {}
    override fun endOfStream() {}
}

/**
 * Every exception that reaches a thread's uncaught handler during the suite (the main-thread double, a coroutine
 * without a handler of its own, an IO worker): printed as the JVM prints it, and kept until the harness checks
 * (end of setUp, end of tearDown), which then fails that test. Work a test leaves running past its tearDown
 * fails the next test.
 */
internal object HarnessUncaught {
    private val caught: MutableList<Throwable> = Collections.synchronizedList(mutableListOf())
    private val handler = Thread.UncaughtExceptionHandler { thread, error ->
        caught += error
        System.err.print("Exception in thread \"${thread.name}\" ")
        error.printStackTrace()
    }

    /** Before each test: a test may install its own (backgroundFailureNeverReachesTheProcessUncaughtHandler). */
    fun install() = Thread.setDefaultUncaughtExceptionHandler(handler)

    fun assertNone(moment: String) {
        val errors = synchronized(caught) { caught.toList().also { caught.clear() } }
        if (errors.isEmpty()) return
        throw AssertionError("${errors.size} uncaught exception(s) on a harness thread $moment: ${errors.first()}",
            errors.first()).apply { errors.drop(1).forEach(::addSuppressed) }
    }
}

/**
 * Compiles the real AndroidVpnBridge, VpnQuickTileService and their policies
 * with Android, Flutter, storage and engine doubles (run.ps1). Each test states
 * the corrected behaviour of one audit finding.
 */
class AndroidVpnBridgeHostTest {
    private val context = HostContext()
    private val activity = object : Activity() {}
    private val sink = EventProbe()
    private lateinit var bridge: AndroidVpnBridge
    private val tileCallbacks: MutableList<String?> = Collections.synchronizedList(mutableListOf())
    private val profile = QuickTileProfile(VpnProtocol.WIREGUARD, ACCOUNT, DEVICE, "location-1", "Paris",
        wireGuardRequest = WireGuardRequest(ACCOUNT, DEVICE, "location-1", "Paris", "10.8.0.2/32",
            listOf("10.8.0.1"), "server-public-key", "203.0.113.10:51820", listOf("0.0.0.0/0")))

    @Before fun setUp() {
        HarnessUncaught.install()
        HarnessControl.reset()
        SecureKeystoreStore.clearAll()
        VpnService.reset()
        TileService.reset()
        SharedVpnHost.flags = false to false
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        android.os.Build.VERSION.SDK_INT = 34
        ContextCompat.granted = true
        context.services[ConnectivityManager::class.java] = ConnectivityManager()
        ConnectivityManager.reset()
        android.provider.Settings.Secure.reset()
        context.services[UserManager::class.java] = UserManager()
        retained(null)
        bridge = AndroidVpnBridge.obtain(context)
        HarnessMain.run { AndroidVpnBridge.obtain(context, activity, object : BinaryMessenger {}) }
        HarnessMain.run { bridge.onListen(null, sink) }
        // The listed Wi-Fi gains or loses its validation, as Android reports it to the network callback.
        HarnessControl.networkReport = { validated ->
            (context.services[ConnectivityManager::class.java] as ConnectivityManager).callbacks.toList().forEach {
                it.onCapabilitiesChanged(ConnectivityManager.physical,
                    if (validated) NetworkCapabilities() else NetworkCapabilities.unvalidated)
            }
        }
        settleProcessStart()
        HarnessUncaught.assertNone("before this test: in its setUp, or after the tearDown of the test before")
    }

    /**
     * Waits for what the bridge's process start launched (obtain: the read of the logouts owed, the
     * release of a host a dead process left) to end. A test begins once they are over: a one-shot
     * double (HarnessControl.readFailureOnce) is then spent by the read the test makes, never by that
     * read of the logouts, which a cold JVM's class loading could delay past the test's first steps.
     */
    private fun settleProcessStart() {
        val scope = AndroidVpnBridge::class.java.getDeclaredField("operationScope").apply { isAccessible = true }
            .get(bridge) as CoroutineScope
        kotlinx.coroutines.runBlocking {
            kotlinx.coroutines.withTimeout(15_000) {
                while (true) {
                    val running = scope.coroutineContext[kotlinx.coroutines.Job]!!.children.filter { it.isActive }.toList()
                    if (running.isEmpty()) break
                    running.forEach { it.join() }
                }
            }
        }
        HarnessMain.drain()
    }

    /**
     * The test's process ends: nothing it started may act once retained(null) has cleared its bridge, nor in the
     * next test. The bridge's work first, cancelled, then awaited as in processDeath: what a cancelled job still
     * runs publishes (a cancelled system start's cleanup shows IDLE, under NonCancellable), and a publication
     * refreshes a listening tile. Then the tile services, destroyed, and the snapshot one was still reading on the
     * IO dispatcher, which onDestroy cannot interrupt: that read obtains the process's bridge, and read after
     * retained(null) it built one on the tile's own context, which holds no service double. The next test then
     * began with Â« service double missing: android.net.ConnectivityManager Â» on the main thread (the pause of a
     * restore that onAndroid9TheTileOfARestoresPauseSaysItInItsLabel leaves, review of the E1-E3 repair).
     */
    @After fun tearDown() {
        val scopes = listOf("operationScope", "observerScope").map { name ->
            AndroidVpnBridge::class.java.getDeclaredField(name).apply { isAccessible = true }.get(bridge) as CoroutineScope
        }
        scopes.forEach { it.cancel() }
        awaitEnded("the bridge's cancelled work", scopes.map { it.coroutineContext[kotlinx.coroutines.Job]!! })
        HarnessMain.drain()
        awaitEnded("the tile services' work", TileService.reset().filterIsInstance<VpnQuickTileService>().map(::tileJob))
        HarnessMain.drain()
        retained(null)
        HarnessUncaught.assertNone("during this test")
    }

    /** Waits until each of [jobs], cancelled, has completed: what it still runs included. */
    private fun awaitEnded(what: String, jobs: List<kotlinx.coroutines.Job>) {
        val ended = kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeoutOrNull(30_000) { jobs.forEach { it.join() } } }
        check(ended != null) { "$what never ended" }
    }

    /** The job of a tile service's scope: its snapshot reads, and their deliveries, are its children. */
    private fun tileJob(service: VpnQuickTileService): kotlinx.coroutines.Job =
        (VpnQuickTileService::class.java.getDeclaredField("tileScope").apply { isAccessible = true }.get(service)
            as CoroutineScope).coroutineContext[kotlinx.coroutines.Job]!!

    // LANG4: without a language chosen in the app, the notification and the tile follow Android's. A tunnel that
    // changes nothing drew neither again, and both stayed in the former language.
    @Test fun aChangeOfAndroidsLanguageDrawsTheNotificationAndTheTileAgain() {
        signIn()
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        listeningTile(TILE_CONNECTED)
        fun relocalizations() = HarnessControl.notifications.count { it == "relocalize" } to HarnessControl.serviceRelocalizations
        HarnessMain.run { bridge.onSystemLanguages("fr-FR") }
        assertEquals("the languages the process started with", 0 to 0, relocalizations())
        val events = settledEvents()
        var renders = TileService.updates.size
        HarnessMain.run { bridge.onSystemLanguages("de-DE,fr-FR") }
        assertEquals(1 to 1, relocalizations())
        eventually("the tile drawn again") { TileService.updates.size > renders }
        settleTile()
        renders = TileService.updates.size
        // Another configuration change (rotation, night mode) keeps the languages.
        HarnessMain.run { bridge.onSystemLanguages("de-DE,fr-FR") }
        settleTile()
        assertEquals(1 to 1, relocalizations())
        assertEquals(renders, TileService.updates.size)
        // Android calls it on the main thread: a notification that cannot be drawn never ends the process.
        HarnessControl.relocalizeFailure = "wireguard_foreground_service_unavailable"
        HarnessMain.run { bridge.onSystemLanguages("ar-EG") }
        eventually("the tile alone") { TileService.updates.size > renders }
        assertEquals("a language is no state of the VPN", events, settledEvents())
        assertEquals("only the app chooses its own", emptyList<String?>(), HarnessControl.locales.toList())
    }

    // C2-R-gles-d-ex-cution-Android-12--01: a tile refresh must never call
    // VpnService.prepare, which revokes another app's non-permanent VPN.
    @Test fun tileSnapshotNeverPreparesTheVpnService() {
        signIn()
        storeTileProfile()
        val ready = bridge.quickTileSnapshot()
        assertEquals("quickTileSnapshot probed VpnService.prepare", 0, VpnService.prepareCalls.get())
        assertTrue(ready.canConnect)
        SecureKeystoreStore.remove(SecureStorageKeyPolicy.quickTileProfile())
        assertFalse(bridge.quickTileSnapshot().canConnect)
        storeTileProfile()
        SecureKeystoreStore.remove(SecureStorageKeyPolicy.preference(SecureAppPreference.VPN_DISCLOSURE_VERSION))
        assertFalse(bridge.quickTileSnapshot().canConnect)
        assertEquals(0, VpnService.prepareCalls.get())
    }

    @Test fun activeTileRefreshNeverPreparesTheVpnServiceButAClickStillChecksIt() {
        signIn()
        storeTileProfile()
        val service = VpnQuickTileService()
        HarnessMain.run { service.onStartListening() }
        eventually("tile rendered") { TileService.updates.isNotEmpty() }
        assertEquals(0, VpnService.prepareCalls.get())
        // An explicit connection still verifies Android's consent before any engine.
        VpnService.consentIntent = Intent("android.net.vpn.CONSENT")
        val done = clickTile()
        await(done, "tile callback")
        assertEquals(1, VpnService.prepareCalls.get())
        assertEquals(0, HarnessControl.wireGuardConnects)
        assertEquals(listOf<String?>("vpn_permission_required"), tileCallbacks.toList())
        assertEquals(VpnStatus.IDLE, bridge.quickTileState().status)
        assertFalse(settledEvents().any { it.startsWith("error/") })
    }

    @Test fun anOpenVpnTileChecksPermissionSilentlyBeforeItsLocalReconnect() {
        connectOpenVpn()
        assertNull(call("disconnect").await().error)
        val before = settledEvents()
        val notifications = HarnessControl.notifications.toList()
        VpnService.reset()
        VpnService.consentIntent = Intent("android.net.vpn.CONSENT")
        await(clickTile(), "refused tile callback")
        assertEquals(listOf<String?>("vpn_permission_required"), tileCallbacks.toList())
        assertEquals(1, VpnService.prepareCalls.get())
        assertEquals(0, HarnessControl.openVpnReconnects)
        assertEquals(before, settledEvents())
        assertEquals(notifications, HarnessControl.notifications.toList())
        VpnService.consentIntent = null
        await(clickTile(), "accepted tile callback")
        assertEquals(listOf("vpn_permission_required", null), tileCallbacks.toList())
        assertEquals(2, VpnService.prepareCalls.get())
        assertEquals(1, HarnessControl.openVpnReconnects)
        assertEquals(OPENVPN_CONNECTED, published())
    }

    // VM campaigns of 13/12 and 14/12, A7: between the stop of a tunnel and the command that starts the
    // next one, the app is still exchanging with the API. The tile then offers nothing, and a click read
    // before it said so connects nothing: the saved profile is the one that request is replacing.
    @Test fun theTileYieldsToAConnectionRequestOfTheApplication() {
        connectOpenVpn()
        assertNull(call("disconnect").await().error)
        VpnService.reset()
        assertFalse(bridge.quickTileSnapshot().appBusy)
        assertNull(call("setAppRequest", mapOf("pending" to true)).await().error)
        assertTrue(bridge.appRequestPending())
        assertTrue(bridge.quickTileSnapshot().appBusy)
        val before = settledEvents()
        await(clickTile(), "tile callback during the application's request")
        assertEquals(listOf<String?>(null), tileCallbacks.toList())
        assertEquals(0, VpnService.prepareCalls.get())
        assertEquals(0, HarnessControl.openVpnReconnects)
        assertEquals(before, settledEvents())
        assertNull(call("setAppRequest", mapOf("pending" to false)).await().error)
        assertFalse(bridge.quickTileSnapshot().appBusy)
        await(clickTile(), "tile callback after the application's request")
        assertEquals(1, HarnessControl.openVpnReconnects)
        assertEquals(OPENVPN_CONNECTED, published())
        // A live tunnel is shown as it is, whatever the application is doing.
        assertNull(call("setAppRequest", mapOf("pending" to true)).await().error)
        assertFalse(bridge.quickTileSnapshot().appBusy)
        assertNull(call("setAppRequest", mapOf("pending" to false)).await().error)
    }

    // SYS02: the tile said « Prêt » for clicks that its own local checks then refused. Both ask the same question.
    @Test fun theTileNeverOffersWhatItsClickRefuses() {
        val session = SecureStorageKeyPolicy.accountSession(ACCOUNT)
        val device = SecureStorageKeyPolicy.currentDevice(ACCOUNT)
        fun refused(code: String, arrange: () -> Unit) {
            signIn()
            storeTileProfile()
            assertTrue("$code: usable before", bridge.quickTileSnapshot().canConnect)
            arrange()
            assertFalse("$code: offered", bridge.quickTileSnapshot().canConnect)
            await(clickTile(), code)
            assertEquals(code, tileCallbacks.last())
        }
        refused("system_vpn_resume_session_invalid") { SecureKeystoreStore.put(session, access(Duration.ofHours(-2))) }
        refused("system_vpn_resume_session_invalid") { SecureKeystoreStore.remove(session) }
        refused("system_vpn_resume_identity_changed") { SecureKeystoreStore.put(device, "device-2") }
        refused("wireguard_identity_unavailable") { HarnessControl.identityFailure = "wireguard_identity_unavailable" }
        HarnessControl.identityFailure = null
        refused("stealth_entries_unavailable") { storeTileProfile(WireGuardTransport.STEALTH) }
        assertEquals("a refused click changed nothing", VpnStatus.IDLE, bridge.quickTileState().status)
        assertEquals(0, VpnService.prepareCalls.get())
        assertEquals(0, HarnessControl.wireGuardConnects)

        // What a click can start stays offered: an expired access that can be renewed, and an automatic
        // profile without stealth entries, which has its direct attempts.
        renewableSignIn(Duration.ofHours(-2))
        storeTileProfile(WireGuardTransport.AUTO)
        assertTrue(bridge.quickTileSnapshot().canConnect)
        await(clickTile(), "automatic profile")
        assertEquals(null, tileCallbacks.last())
    }

    // An active tile is read on request only: what changes the answer asks for a new render.
    @Test fun theTileFollowsItsDeviceAndItsStealthEntries() {
        signIn()
        storeTileProfile(WireGuardTransport.STEALTH)
        listeningTile(TILE_SETUP)
        assertNull(stealthImport().await().error)
        eventually("ready with entries") { TileService.updates.lastOrNull() == TILE_READY_STEALTH }
        assertNull(call("storageClearStealthEntries", mapOf("account_id" to ACCOUNT)).await().error)
        eventually("setup without entries") { TileService.updates.lastOrNull() == TILE_SETUP }

        storeTileProfile()
        VpnQuickTileService.requestUpdate(context)
        eventually("ready for the current device") { TileService.updates.lastOrNull() == TILE_READY }
        val other = mapOf("account_id" to ACCOUNT, "device_id" to "device-2")
        assertNull(call("storageWriteCurrentDevice", other).await().error)
        eventually("setup for another device") { TileService.updates.lastOrNull() == TILE_SETUP }
        assertNull(call("storageWriteCurrentDevice", other + ("device_id" to DEVICE)).await().error)
        eventually("ready again") { TileService.updates.lastOrNull() == TILE_READY }
        assertNull(call("storageClearCurrentDevice", mapOf("account_id" to ACCOUNT)).await().error)
        eventually("setup without a device") { TileService.updates.lastOrNull() == TILE_SETUP }
        assertEquals(0, VpnService.prepareCalls.get())
    }

    // The same for an OpenVPN renewal the API holds (429), until its delay ends.
    @Test fun theTileIsReadyAgainWhenTheApiAcceptsARenewal() {
        connectOpenVpn()
        assertNull(call("disconnect").await().error)
        HarnessControl.openVpnCertificate = "expiring"
        listeningTile(TILE_READY_OPENVPN)
        val defer = mapOf("account_id" to ACCOUNT, "device_id" to DEVICE, "retry_after_seconds" to 2)
        assertNull(call("deferOpenVpnProfileRequests", defer).await().error)
        eventually("held by the API") { TileService.updates.lastOrNull() == TILE_SETUP }
        eventually("ready after the delay") { TileService.updates.lastOrNull() == TILE_READY_OPENVPN }
        await(clickTile(), "tile callback")
        assertEquals(listOf<String?>(null), tileCallbacks.toList())
        assertEquals(1, HarnessControl.renewalRequests.size)
    }

    @Test fun tileShowsSetupWhenAnExplicitCheckFoundNoAndroidConsent() {
        signIn()
        storeTileProfile()
        VpnService.consentIntent = Intent("android.net.vpn.CONSENT")
        val status = call("getVpnDisclosureStatus").await()
        assertEquals(false, (status.value as Map<*, *>)["android_permission"])
        val before = VpnService.prepareCalls.get()
        assertFalse(bridge.quickTileSnapshot().canConnect)
        assertEquals(before, VpnService.prepareCalls.get())
    }

    // A disclosure record that can never be decrypted again (lost Keystore key, corrupt ciphertext) is
    // no consent: the disclosure is asked again, and its acceptance overwrites the record, instead of
    // every connection failing on the record until the app data is cleared.
    @Test fun anUnreadableDisclosureRecordIsAskedAgainAndOverwritten() {
        signIn()
        val consent = SecureStorageKeyPolicy.preference(SecureAppPreference.VPN_DISCLOSURE_VERSION)
        HarnessControl.corruptSlots += consent
        val status = call("getVpnDisclosureStatus").await()
        assertNull(status.error)
        assertEquals(false, (status.value as Map<*, *>)["accepted"])
        assertEquals("vpn_disclosure_required", call("connectWireGuard", wireGuardArguments()).await().error)
        assertEquals("vpn_disclosure_required",
            call("requestVpnPermission", mapOf("disclosure_accepted" to false)).await().error)
        assertEquals(0, HarnessControl.wireGuardConnects)
        assertEquals(true, call("requestVpnPermission", mapOf("disclosure_accepted" to true)).await().value)
        assertEquals(VpnDisclosurePolicy.CURRENT_VERSION, SecureKeystoreStore.raw(consent))
        assertEquals(true, (call("getVpnDisclosureStatus").await().value as Map<*, *>)["accepted"])
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
    }

    // An unavailable Keystore is not a refusal: the read failure is still reported.
    @Test fun anUnavailableKeystoreStillFailsTheDisclosureRead() {
        signIn()
        HarnessControl.readFailureOnce = "secure_storage_read_failed"
        assertEquals("secure_storage_read_failed", call("getVpnDisclosureStatus").await().error)
        assertEquals(true, (call("getVpnDisclosureStatus").await().value as Map<*, *>)["accepted"])
    }

    // Audit 9/12, B6: VpnService.prepare revokes another app's VPN, and Flutter shows the disclosure
    // only once getVpnDisclosureStatus has answered. Android's consent kept from an earlier install,
    // the disclosure not accepted (an older install, an unreadable record, a new disclosure version):
    // neither that read nor a request without the acceptance asks Android. The acceptance does.
    @Test fun nothingPreparesTheVpnServiceBeforeTheDisclosureIsAccepted() {
        signIn()
        val consent = SecureStorageKeyPolicy.preference(SecureAppPreference.VPN_DISCLOSURE_VERSION)
        SecureKeystoreStore.remove(consent)
        val status = call("getVpnDisclosureStatus").await().value as Map<*, *>
        assertEquals(false, status["accepted"])
        assertEquals("without the disclosure, no answer of Android", false, status["android_permission"])
        assertEquals("vpn_disclosure_required",
            call("requestVpnPermission", mapOf("disclosure_accepted" to false)).await().error)
        assertEquals("vpn_disclosure_required", call("requestVpnPermission").await().error)
        assertEquals("prepare called before the disclosure was accepted", 0, VpnService.prepareCalls.get())
        assertEquals(true, call("requestVpnPermission", mapOf("disclosure_accepted" to true)).await().value)
        assertTrue(VpnService.prepareCalls.get() > 0)
        assertEquals(VpnDisclosurePolicy.CURRENT_VERSION, SecureKeystoreStore.raw(consent))
        assertEquals(true, (call("getVpnDisclosureStatus").await().value as Map<*, *>)["android_permission"])
    }

    // C2-R-gles-d-ex-cution-Android-12--02: Android 13 before QPR3 rejects
    // requestListeningState for a process outside the current user.
    @Test fun vpnPermissionRequestSurvivesTileListeningFailure() {
        signIn()
        TileService.listeningFailure = IllegalArgumentException("User 10 is not the current user")
        VpnService.consentIntent = Intent("android.net.vpn.CONSENT")
        val first = call("requestVpnPermission", mapOf("disclosure_accepted" to true))
        eventually("consent activity") { activity.startedActivities.any { it.action == "android.net.vpn.CONSENT" } }
        assertTrue("permission RPC must wait for the consent result", first.pending)
        VpnService.consentIntent = null
        answerConsent(Activity.RESULT_OK)
        assertNull(first.await().error)
        assertEquals(true, first.value)
        val second = call("requestVpnPermission", mapOf("disclosure_accepted" to true)).await()
        assertEquals(true, second.value)
    }

    // The permanent VPN of another app (VM Android 17, 20/11/2026): Android answers the consent
    // request at once, refused. The published state names the cause, so that Flutter keeps it when it
    // reads the state again on a resume; without another VPN the refusal stays the user's.
    @Test fun aPermissionRefusedWhileAnotherAppsVpnIsActiveSaysSo() {
        signIn()
        ConnectivityManager.vpn = Network()
        VpnService.consentIntent = Intent("android.net.vpn.CONSENT")
        val first = call("requestVpnPermission", mapOf("disclosure_accepted" to true))
        eventually("consent activity") { activity.startedActivities.count { it.action == "android.net.vpn.CONSENT" } == 1 }
        answerConsent(Activity.RESULT_CANCELED)
        assertEquals(false, first.await().value)
        assertEquals(VpnStatus.ERROR, bridge.quickTileState().status)
        assertEquals("vpn_permission_other_vpn", bridge.quickTileState().messageCode)
        ConnectivityManager.vpn = null
        val second = call("requestVpnPermission", mapOf("disclosure_accepted" to true))
        eventually("second consent activity") { activity.startedActivities.count { it.action == "android.net.vpn.CONSENT" } == 2 }
        answerConsent(Activity.RESULT_CANCELED)
        assertEquals(false, second.await().value)
        assertEquals("vpn_permission_denied", bridge.quickTileState().messageCode)
    }

    @Test fun connectionAndStateEventsSurviveTileListeningFailure() {
        signIn()
        TileService.listeningFailure = IllegalArgumentException("User 10 is not the current user")
        val connected = call("connectWireGuard", wireGuardArguments()).await()
        assertNull(connected.error)
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
        HarnessMain.run { bridge.onRequestPermissionsResult(9812, emptyArray<String>(), intArrayOf(-1)) }
        assertEquals("notifications_denied", bridge.quickTileState().messageCode)
        assertNull(call("setNotificationLocale", mapOf("language_code" to "de")).await().error)
        assertEquals(listOf<String?>("de"), HarnessControl.locales.toList())
    }

    // Android 13+, notifications refused: the answer arrives on every connection, during its
    // transition. It never republishes that transition (which would replace CONNECTED once the
    // connection proves it) nor an error's cause.
    @Test fun aNotificationRefusalLeavesATransitionAndAnErrorAsTheyAre() {
        signIn()
        val handshake = Gate("handshake").also { HarnessControl.wireGuardConnectGate = it }
        val connecting = call("connectWireGuard", wireGuardArguments())
        try {
            handshake.awaitReached()
            assertEquals(VpnStatus.CONNECTING, bridge.quickTileState().status)
            HarnessMain.run { bridge.onRequestPermissionsResult(9812, emptyArray<String>(), intArrayOf(-1)) }
            assertEquals(VpnStatus.CONNECTING, bridge.quickTileState().status)
            assertNull(bridge.quickTileState().messageCode)
        } finally { handshake.open() }
        assertNull(connecting.await().error)
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
        assertNull(bridge.quickTileState().messageCode)
        assertNull(call("disconnect").await().error)
        HarnessControl.wireGuardConnect = { false }
        assertEquals("wireguard_handshake_timeout", call("connectWireGuard", wireGuardArguments()).await().error)
        HarnessMain.run { bridge.onRequestPermissionsResult(9812, emptyArray<String>(), intArrayOf(-1)) }
        assertEquals(VpnStatus.ERROR, bridge.quickTileState().status)
        assertEquals("wireguard_handshake_timeout", bridge.quickTileState().messageCode)
        assertFalse(settledEvents().toString(), settledEvents().any { it.endsWith("/notifications_denied") })
    }

    // The answer read a settled state, then a connection published CONNECTED before the answer's own
    // publication: that stale state never replaces CONNECTED.
    @Test fun aNotificationRefusalNeverOverwritesAStatePublishedMeanwhile() {
        signIn()
        assertEquals(VpnStatus.IDLE, bridge.quickTileState().status)
        val key = Gate("key request").also { HarnessControl.publicKeyGate = it }
        val annotation = Gate("refusal publication").also { HarnessControl.mainSystemFlagsGate = it }
        val keyRequest = call("getOrCreateWireGuardPublicKey", mapOf("account_id" to ACCOUNT))
        var connecting: ResultProbe? = null
        try {
            key.awaitReached()
            // Queued behind the key request, which holds the tunnel mutex: nothing is published yet.
            connecting = call("connectWireGuard", wireGuardArguments())
            HarnessMain.post { bridge.onRequestPermissionsResult(9812, emptyArray<String>(), intArrayOf(-1)) }
            annotation.awaitReached()
            key.open()
            eventually("connected") { bridge.quickTileState().status == VpnStatus.CONNECTED }
        } finally { key.open(); annotation.open() }
        assertNull(keyRequest.await().error)
        assertNull(connecting!!.await().error)
        val events = settledEvents()
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
        assertNull(bridge.quickTileState().messageCode)
        assertEquals(events.toString(), WIREGUARD_CONNECTED, events.last())
        assertFalse(events.toString(), events.any { it.endsWith("/notifications_denied") })
    }

    @Test fun accountSignOutCompletesDespiteTileListeningFailure() {
        signIn()
        TileService.listeningFailure = IllegalArgumentException("User 10 is not the current user")
        val ending = try { call("storageClearSession", mapOf("session_expired" to false)) }
            catch (error: ExecutionException) { throw AssertionError("storageClearSession threw on the main thread", error.cause) }
        val termination = ending.await().value as Map<*, *>
        assertEquals(true, termination["tunnel_stopped"])
        assertEquals(true, termination["session_cleared"])
        assertEquals(listOf(true), HarnessControl.purges.toList())
        val retry = call("storageClearSession", mapOf("session_expired" to false)).await()
        assertNotNull(retry.value)
    }

    @Test fun backgroundFailureNeverReachesTheProcessUncaughtHandler() {
        signIn()
        storeTileProfile()
        HarnessControl.wireGuardConnect = { false }
        HarnessControl.errorNotificationFailure = "wireguard_foreground_service_unavailable"
        val uncaught = Collections.synchronizedList(mutableListOf<Throwable>())
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error -> uncaught += error }
        try {
            await(clickTile(), "tile callback")
            Thread.sleep(300)
            assertTrue("uncaught: $uncaught", uncaught.isEmpty())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }

    // C3-Contrat-des-canaux-Dart-Kotlin-01: Dart sends {} (or only trace ids)
    // for "system language"; the native preference must follow it.
    @Test fun systemLanguageReachesTheNativeNotificationLocale() {
        assertNull(call("setNotificationLocale", mapOf("language_code" to "de")).await().error)
        assertNull(call("setNotificationLocale", emptyMap<String, Any?>()).await().error)
        assertNull(call("setNotificationLocale", mapOf("diagnostic_trace_id" to "0123456789abcdef0123456789abcdef",
            "diagnostic_span_id" to "0123456789abcdef")).await().error)
        assertNull(call("setNotificationLocale", mapOf("language_code" to null)).await().error)
        assertEquals(listOf("de", null, null, null), HarnessControl.locales.toList())
        assertEquals("invalid_arguments", call("setNotificationLocale", mapOf("language_code" to 42)).await().error)
        assertEquals("invalid_arguments", call("setNotificationLocale", mapOf("language_code" to "xx-unknown")).await().error)
        assertEquals(4, HarnessControl.locales.size)
    }

    // A08-vpn-bridge-03: a user cancellation during the WireGuard handshake is
    // not a handshake timeout.
    @Test fun cancelledWireGuardHandshakeIsNotReportedAsTimeout() {
        signIn()
        HarnessControl.wireGuardConnect = { isCurrent ->
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (isCurrent() && System.nanoTime() < deadline) Thread.sleep(5)
            false
        }
        val connecting = call("connectWireGuard", wireGuardArguments())
        eventually("handshake wait") { HarnessControl.wireGuardConnects == 1 }
        val stop = call("disconnect").await()
        assertNull(stop.error)
        assertEquals("session_operation_cancelled", connecting.await().error)
        HarnessMain.drain()
        assertFalse(sink.events.toString(), sink.events.any { it.endsWith("/wireguard_handshake_timeout") })
        assertEquals(VpnStatus.IDLE, bridge.quickTileState().status)
        assertNull(bridge.quickTileState().messageCode)
    }

    @Test fun realWireGuardHandshakeTimeoutIsStillReported() {
        signIn()
        HarnessControl.wireGuardConnect = { false }
        assertEquals("wireguard_handshake_timeout", call("connectWireGuard", wireGuardArguments()).await().error)
        assertEquals(VpnStatus.ERROR, bridge.quickTileState().status)
        assertEquals("wireguard_handshake_timeout", bridge.quickTileState().messageCode)
    }

    private fun registeredWireGuardKey() =
        call("getOrCreateWireGuardPublicKey", mapOf("account_id" to ACCOUNT)).await().value as String

    private fun renewWireGuardKey(key: String, account: String = ACCOUNT, device: String = DEVICE) =
        call("renewRevokedWireGuardKey", mapOf("account_id" to account, "device_id" to device, "public_key" to key))

    @Test fun aRevokedWireGuardAttachmentRotatesOnlyItsKeyAndDiscardsItsRecoveryProfiles() {
        signIn()
        registerAmnezia()
        val amnezia = amneziaKey()
        val oldKey = registeredWireGuardKey()
        storeTileProfile()
        armResume()
        val result = renewWireGuardKey(oldKey).await()
        assertNull(result.error)
        assertNotEquals(oldKey, result.value)
        assertEquals(registeredWireGuardKey(), result.value)
        assertEquals("session_operation_cancelled", renewWireGuardKey(oldKey).await().error)
        assertEquals(result.value, registeredWireGuardKey())
        assertNull(SecureKeystoreStore.raw(SecureStorageKeyPolicy.quickTileProfile()))
        assertNull(registry().snapshot())
        assertEquals(amnezia, amneziaKey())
        assertEquals(ACCOUNT, SecureKeystoreStore.raw(SecureStorageKeyPolicy.activeUser()))
        assertEquals(SESSION, SecureKeystoreStore.raw(SecureStorageKeyPolicy.accountSession(ACCOUNT)))
        assertEquals(DEVICE, SecureKeystoreStore.raw(SecureStorageKeyPolicy.currentDevice(ACCOUNT)))
        assertEquals(0, VpnService.prepareCalls.get())
    }

    @Test fun aRejectedWireGuardKeyLeavesOtherAccountsAndProtocolsRecoverable() {
        signIn()
        registerAmnezia()
        val request = AmneziaParameters.parseRequest(amneziaArguments())
        val profiles = listOf(
            profile.copy(wireGuardRequest = request),
            QuickTileProfile(VpnProtocol.OPENVPN, ACCOUNT, DEVICE, "location-1", "Paris"),
            profile.copy(accountId = "account-2", wireGuardRequest = profile.wireGuardRequest!!.copy(accountId = "account-2")),
        )
        for (saved in profiles) {
            SecureKeystoreStore.put(SecureStorageKeyPolicy.quickTileProfile(), saved.encode())
            val identity = if (saved.amnezia) WireGuardController.AMNEZIA_IDENTITY else WireGuardController.IDENTITY
            registry().arm(saved, SESSION, identity)
            val resume = SecureKeystoreStore.raw(SecureStorageKeyPolicy.systemVpnResume())
            val key = registeredWireGuardKey()
            val renewed = renewWireGuardKey(key).await()
            assertNull(renewed.error)
            assertNotEquals(key, renewed.value)
            assertEquals(saved.encode(), SecureKeystoreStore.raw(SecureStorageKeyPolicy.quickTileProfile()))
            assertEquals(resume, SecureKeystoreStore.raw(SecureStorageKeyPolicy.systemVpnResume()))
            assertNotNull(amneziaKey())
            assertEquals(WireGuardController.IDENTITY, HarnessControl.openVpnIdentity)
        }
    }

    @Test fun anObsoleteWireGuardRefusalDoesNotChangeTheIdentityOrItsResume() {
        signIn()
        storeTileProfile()
        armResume()
        val otherKey = "hSDwCYkwp1R0i33ctD73Wg2/Og0mOBr066SpjqqbTmo="
        assertEquals("wireguard_identity_unavailable", renewWireGuardKey(otherKey).await().error)
        val key = registeredWireGuardKey()
        assertEquals("invalid_arguments", renewWireGuardKey("").await().error)
        assertEquals("invalid_arguments", renewWireGuardKey("invalid").await().error)
        assertEquals("session_operation_cancelled", renewWireGuardKey(key, account = "account-2").await().error)
        assertEquals("session_operation_cancelled", renewWireGuardKey(key, device = "device-2").await().error)
        assertEquals("session_operation_cancelled", renewWireGuardKey(otherKey).await().error)
        SecureKeystoreStore.put(SecureStorageKeyPolicy.accountSession(ACCOUNT), access(Duration.ofDays(-1)))
        assertEquals("system_vpn_resume_session_invalid", renewWireGuardKey(key).await().error)
        signIn()
        assertEquals(key, registeredWireGuardKey())
        assertEquals(profile.encode(), SecureKeystoreStore.raw(SecureStorageKeyPolicy.quickTileProfile()))
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
    }

    @Test fun aWireGuardKeyCannotBeRotatedUnderAnActiveAmneziaTunnel() {
        connectAmnezia()
        val key = registeredWireGuardKey()
        assertEquals("wireguard_identity_in_use", renewWireGuardKey(key).await().error)
        assertEquals(0, HarnessControl.wireGuardStops)
        assertEquals("amneziawg", stateRead()["protocol"])
        assertTrue(registry().snapshot()!!.profile.amnezia)
        assertEquals(key, registeredWireGuardKey())
    }

    @Test fun aWireGuardKeyRotationInterruptedDuringIdentityCheckLeavesTheStoredKeyAlone() {
        signIn()
        val key = registeredWireGuardKey()
        val checking = Gate("identity verification").also { HarnessControl.identityGate = it }
        val renewal = renewWireGuardKey(key)
        val newer = try {
            checking.awaitReached()
            call("prepareTunnelRequest", mapOf("account_id" to ACCOUNT))
        } finally { checking.open() }
        assertEquals("session_operation_cancelled", renewal.await().error)
        assertNull(newer.await().error)
        assertEquals(key, registeredWireGuardKey())
    }

    @Test fun anUnconfirmedWireGuardStopOrFailedResumeCleanupPreservesTheOldKey() {
        signIn()
        val key = registeredWireGuardKey()
        storeTileProfile()
        armResume()
        HarnessControl.wireGuardUp = true
        assertEquals("wireguard_identity_in_use", renewWireGuardKey(key).await().error)
        HarnessControl.wireGuardUp = false
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        HarnessControl.writeFailure = "secure_storage_write_failed"
        assertEquals("secure_storage_write_failed", renewWireGuardKey(key).await().error)
        HarnessControl.writeFailure = null
        assertEquals(key, registeredWireGuardKey())
        assertEquals(profile.encode(), SecureKeystoreStore.raw(SecureStorageKeyPolicy.quickTileProfile()))
    }

    private fun amneziaArguments() = mapOf(
        "account_id" to ACCOUNT, "device_id" to DEVICE, "location_id" to "location-1", "location_name" to "Paris",
        "schema_version" to 1, "protocol" to "amneziawg", "protocol_version" to "3.1", "state" to "ready",
        "endpoint" to "203.0.113.10:51821", "server_public_key" to "hSDwCYkwp1R0i33ctD73Wg2/Og0mOBr066SpjqqbTmo=",
        "addresses" to listOf("10.240.0.2/32"), "ip_families" to listOf("ipv4"),
        "dns" to listOf("10.240.0.1"), "allowed_ips" to listOf("0.0.0.0/0"),
        "mtu" to 1280, "persistent_keepalive_seconds" to 25,
        "parameters" to mapOf(
            "S1" to 16, "S2" to 16, "S3" to 16, "S4" to 16,
            "H1" to "1", "H2" to "2", "H3" to "3", "H4" to "4",
            "RandomTrailers" to true, "DisableCookies" to false,
            "HeaderProtectionKey" to "3p7bfXt9wbTTW2HC7OQ1Nz+DQ8hbeGdNrfx+FG+IK08=",
        ),
    )

    private fun amneziaKey() = SecureKeystoreStore.raw(SecureStorageKeyPolicy.amneziaPrivateKey(ACCOUNT))
    private fun registerAmnezia() {
        assertEquals(WireGuardController.AMNEZIA_PUBLIC_KEY,
            call("getOrCreateAmneziaPublicKey", mapOf("account_id" to ACCOUNT)).await().value)
        assertNotNull(amneziaKey())
    }

    // Asked before a phone with no device is prepared in the background: an AmneziaWG key already here may
    // have made one whose answer was lost. The question creates nothing, and an unreadable store is no answer.
    @Test fun askingForAnAmneziaKeyCreatesNoneAndNeverGuesses() {
        val account = mapOf("account_id" to ACCOUNT)
        fun asked() = call("hasAmneziaIdentity", account).await().let { it.value to it.error }
        assertEquals(null to "session_operation_cancelled", asked())
        signIn()
        registeredWireGuardKey()
        assertEquals(false to null, asked())
        assertNull(amneziaKey())
        registerAmnezia()
        assertEquals(true to null, asked())
        assertEquals("session_operation_cancelled",
            call("hasAmneziaIdentity", mapOf("account_id" to "account-2")).await().error)
        HarnessControl.identityFailure = "wireguard_identity_store_failed"
        assertEquals(null to "wireguard_identity_store_failed", asked())
    }

    private fun connectAmnezia() {
        signIn()
        registerAmnezia()
        assertNull(call("connectAmneziaWg", amneziaArguments()).await().error)
    }

    private fun clearAmnezia(device: String? = DEVICE) =
        call("clearAmneziaIdentity", mapOf("account_id" to ACCOUNT, "device_id" to device)).await().error

    @Test fun amneziaRequiresTheCurrentAccountDeviceAndExistingKeyBeforeAndroidPermission() {
        val account = mapOf("account_id" to ACCOUNT)
        assertEquals("session_operation_cancelled", call("getOrCreateAmneziaPublicKey", account).await().error)
        signIn()
        assertEquals(44, registeredWireGuardKey().length)
        assertEquals("wireguard_identity_unavailable", call("connectAmneziaWg", amneziaArguments()).await().error)
        assertNull(amneziaKey())
        registerAmnezia()
        assertEquals("system_vpn_resume_identity_changed",
            call("connectAmneziaWg", amneziaArguments() + ("device_id" to "device-2")).await().error)
        assertEquals(0, VpnService.prepareCalls.get())
        assertEquals(0, HarnessControl.wireGuardConnects)
    }

    @Test fun amneziaRejectsIncompleteProfilesAndStealthWithoutStartingAnyEngine() {
        signIn()
        registerAmnezia()
        for (changes in listOf(
            mapOf("state" to "activating"), mapOf("protocol" to "wireguard"),
            mapOf("transport" to "auto"), mapOf("transport" to "stealth"),
            mapOf("parameters" to emptyMap<String, Any>()),
        )) {
            assertEquals("invalid_arguments", call("connectAmneziaWg", amneziaArguments() + changes).await().error)
        }
        assertEquals(0, VpnService.prepareCalls.get())
        assertEquals(0, HarnessControl.wireGuardConnects)
        assertNull(registry().snapshot())
        assertNull(SecureKeystoreStore.raw(SecureStorageKeyPolicy.quickTileProfile()))
    }

    @Test fun amneziaKeepsItsOwnIdentityAndProtocolForFlutterAndTheTile() {
        connectAmnezia()
        val state = stateRead()
        assertEquals("amneziawg", state["protocol"])
        assertEquals(listOf("ipv4"), state["ip_families"])
        assertNull(state["transport"])
        assertFalse(state.toString().contains("HeaderProtectionKey"))
        assertTrue(settledEvents().containsAll(listOf(
            "preparing/amneziawg/null", "connecting/amneziawg/null", "connected/amneziawg/null")))
        val saved = registry().snapshot()!!
        assertEquals(WireGuardController.AMNEZIA_IDENTITY, saved.identityFingerprint)
        assertTrue(saved.profile.amnezia)
        assertTrue(bridge.quickTileState().amnezia)
        val request = HarnessControl.wireGuardRequests.single()
        assertNotNull(request.amnezia)
        assertEquals(WireGuardTransport.DIRECT, request.transport)
        assertNull(HarnessControl.wireGuardStealthPlans.single())
        assertNull(call("disconnect").await().error)
        assertFalse(bridge.quickTileState().amnezia)
        await(clickTile(), "Amnezia tile callback")
        assertNull(tileCallbacks.single())
        assertEquals(request, HarnessControl.wireGuardRequests.last())
        assertEquals("amneziawg", stateRead()["protocol"])
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        assertEquals("wireguard", stateRead()["protocol"])
        assertFalse(bridge.quickTileState().amnezia)
        assertEquals(WireGuardController.IDENTITY, registry().snapshot()!!.identityFingerprint)
    }

    @Test fun anAmneziaTileIsNeverARegularCachedWireGuardProfile() {
        connectAmnezia()
        assertNull(call("disconnect").await().error)
        val target = mapOf("account_id" to ACCOUNT, "device_id" to DEVICE, "location_id" to "location-1")
        for (transport in listOf("auto", "stealth")) {
            assertEquals("cached_profile_unavailable",
                call("connectCachedWireGuard", target + ("transport" to transport)).await().error)
        }
        assertEquals(1, HarnessControl.wireGuardConnects)
    }

    @Test fun anAmneziaTimeoutKeepsItsProtocolWithoutAnyFallback() {
        signIn()
        registerAmnezia()
        HarnessControl.wireGuardConnect = { false }
        assertEquals("wireguard_handshake_timeout", call("connectAmneziaWg", amneziaArguments()).await().error)
        assertEquals("error/amneziawg/wireguard_handshake_timeout", settledEvents().last())
        assertEquals(1, HarnessControl.wireGuardConnects)
        assertNull(HarnessControl.wireGuardStealthPlans.single())
        assertNull(registry().snapshot())
    }

    @Test fun anAmneziaTunnelRemainsIdentifiableThroughNetworkLossAndAnUnexpectedStop() {
        connectAmnezia()
        loseAndRecoverThePhysicalNetwork()
        assertTrue(eventsUpTo("connecting/amneziawg/wireguard_recovering")
            .contains("connecting/amneziawg/wireguard_waiting_network"))
        WireGuardController.current!!.tunnelWentDown()
        eventually("Amnezia interruption") { sink.events.contains("error/amneziawg/tunnel_disconnected") }
        assertEquals("amneziawg", stateRead()["protocol"])
    }

    @Test fun aProcessRestartRestoresTheRegisteredAmneziaProfileAfterGuestRenewal() {
        armed { connectAmnezia(); "connected/amneziawg/null" }
        val renewed = access(Duration.ofDays(1))
        assertNull(call("storageReplaceGuestSession", mapOf("account_id" to ACCOUNT, "payload" to renewed)).await().error)
        val saved = registry().snapshot()!!
        assertEquals(WireGuardController.AMNEZIA_IDENTITY, saved.identityFingerprint)
        assertEquals(fingerprint(renewed), saved.sessionFingerprint)
        processDeath()
        SharedVpnHost.flags = true to false
        processRestart()
        eventually("Amnezia restored", seconds = 10) { sink.events.contains("connected/amneziawg/null") }
        assertTrue(sink.events.contains("connecting/amneziawg/system_vpn_restoring"))
        assertEquals(2, HarnessControl.wireGuardConnects)
        assertEquals(saved.profile.wireGuardRequest, HarnessControl.wireGuardRequests.last())
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
    }

    @Test fun amneziaRevocationChecksTheAccountAndDeviceBeforeStoppingTheTunnel() {
        connectAmnezia()
        assertEquals("invalid_arguments", call("clearAmneziaIdentity", mapOf("account_id" to ACCOUNT)).await().error)
        assertEquals("session_operation_cancelled", clearAmnezia(null))
        assertEquals("session_operation_cancelled", clearAmnezia("device-2"))
        assertEquals("session_operation_cancelled",
            call("clearAmneziaIdentity", mapOf("account_id" to "account-2", "device_id" to DEVICE)).await().error)
        assertEquals(0, HarnessControl.wireGuardStops)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        assertNotNull(amneziaKey())

        HarnessControl.wireGuardStopResult = false
        assertEquals("wireguard_stop_timeout", clearAmnezia())
        assertNotNull(amneziaKey())
        HarnessControl.wireGuardStopResult = true
        assertNull(clearAmnezia())
        assertFalse(HarnessControl.wireGuardUp)
        assertNull(amneziaKey())
        assertNull(registry().snapshot())
        assertNull(SecureKeystoreStore.raw(SecureStorageKeyPolicy.quickTileProfile()))
        assertEquals(DEVICE, SecureKeystoreStore.raw(SecureStorageKeyPolicy.currentDevice(ACCOUNT)))
    }

    @Test fun revokingOnlyAmneziaPreservesTheWireGuardTunnelTileAndResume() {
        signIn()
        registerAmnezia()
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        val before = SecureKeystoreStore.raw(SecureStorageKeyPolicy.quickTileProfile())
        assertNotNull(before)
        assertNull(clearAmnezia())
        assertNull(amneziaKey())
        assertEquals(before, SecureKeystoreStore.raw(SecureStorageKeyPolicy.quickTileProfile()))
        assertEquals(WireGuardController.IDENTITY, registry().snapshot()!!.identityFingerprint)
        assertEquals(WIREGUARD_CONNECTED, published())
        assertEquals(0, HarnessControl.wireGuardStops)
    }

    @Test fun aNewAmneziaKeySurvivesOnlyTheFirstBindingAndTheSameDevice() {
        signIn()
        val account = mapOf("account_id" to ACCOUNT)
        val binding = account + ("device_id" to DEVICE)
        assertNull(call("storageClearCurrentDevice", account).await().error)
        registerAmnezia()
        assertNull(clearAmnezia(null))
        assertNull(amneziaKey())
        registerAmnezia()
        assertNull(call("storageWriteCurrentDevice", binding).await().error)
        assertNull(call("storageWriteCurrentDevice", binding).await().error)
        assertNotNull(amneziaKey())
        assertNull(call("connectAmneziaWg", amneziaArguments()).await().error)
        assertNull(call("storageWriteCurrentDevice", account + ("device_id" to "device-2")).await().error)
        assertFalse(HarnessControl.wireGuardUp)
        assertNull(amneziaKey())
        assertNull(registry().snapshot())
        assertNull(SecureKeystoreStore.raw(SecureStorageKeyPolicy.quickTileProfile()))
        registerAmnezia()
        assertNull(call("storageClearCurrentDevice", account).await().error)
        assertNull(amneziaKey())
    }

    @Test fun aReplacedDeviceKeepsTheAmneziaKeyItWasRegisteredWithForItsFirstStartAndItsResume() {
        val device = mapOf("account_id" to ACCOUNT, "device_id" to "device-2")
        armed {
            // device-1 was removed elsewhere: Flutter registered device-2 with this key, then binds it.
            prepareProfiles(stealth = false)
            storeTileProfile()
            val key = amneziaKey()
            assertNull(call("storageWriteCurrentDevice",
                device + ("amnezia_public_key" to WireGuardController.AMNEZIA_PUBLIC_KEY)).await().error)
            assertEquals(key, amneziaKey())
            assertEquals("device-2", SecureKeystoreStore.raw(SecureStorageKeyPolicy.currentDevice(ACCOUNT)))
            // Only the key moves to the new device: the profiles of the previous one leave with it.
            for (amnezia in listOf(false, true)) {
                assertNull(SecureKeystoreStore.raw(SecureStorageKeyPolicy.preparedProfile(ACCOUNT, amnezia)))
            }
            assertNull(call("connectAmneziaWg", amneziaArguments() + device).await().error)
            "connected/amneziawg/null"
        }
        processDeath()
        SharedVpnHost.flags = true to false
        processRestart()
        eventually("Amnezia restored", seconds = 10) { sink.events.contains("connected/amneziawg/null") }
        assertEquals(2, HarnessControl.wireGuardConnects)
        assertEquals("device-2", HarnessControl.wireGuardRequests.last().deviceId)
    }

    @Test fun aReplacedDeviceNeverKeepsAnAmneziaKeyItWasNotRegisteredWith() {
        for (presented in listOf(null, "hSDwCYkwp1R0i33ctD73Wg2/Og0mOBr066SpjqqbTmo=")) {
            connectAmnezia()
            assertNull(call("storageWriteCurrentDevice", buildMap {
                put("account_id", ACCOUNT)
                put("device_id", "device-2")
                if (presented != null) put("amnezia_public_key", presented)
            }).await().error)
            assertNull(amneziaKey())
            assertFalse(HarnessControl.wireGuardUp)
            assertNull(SecureKeystoreStore.raw(SecureStorageKeyPolicy.quickTileProfile()))
            assertNull(call("storageWriteCurrentDevice", mapOf("account_id" to ACCOUNT, "device_id" to DEVICE)).await().error)
        }
    }

    @Test fun aReplacedDeviceWithoutAStoredAmneziaKeyIsBoundAllTheSame() {
        signIn()
        assertNull(call("storageWriteCurrentDevice", mapOf("account_id" to ACCOUNT, "device_id" to "device-2",
            "amnezia_public_key" to WireGuardController.AMNEZIA_PUBLIC_KEY)).await().error)
        assertEquals("device-2", SecureKeystoreStore.raw(SecureStorageKeyPolicy.currentDevice(ACCOUNT)))
        assertNull(amneziaKey())
        assertEquals("invalid_arguments", call("storageWriteCurrentDevice", mapOf("account_id" to ACCOUNT,
            "device_id" to "device-3", "amnezia_public_key" to 7)).await().error)
        assertEquals("device-2", SecureKeystoreStore.raw(SecureStorageKeyPolicy.currentDevice(ACCOUNT)))
    }

    @Test fun switchingAccountsClearsAmneziaProfilesAndIsolatesTheRegisteredKeys() {
        connectAmnezia()
        val key = amneziaKey()
        assertNull(call("storageWriteAccountSession", mapOf("account_id" to "account-2", "payload" to SESSION)).await().error)
        assertFalse(HarnessControl.wireGuardUp)
        assertNull(registry().snapshot())
        assertNull(SecureKeystoreStore.raw(SecureStorageKeyPolicy.quickTileProfile()))
        assertEquals("session_operation_cancelled", clearAmnezia())
        assertEquals("session_operation_cancelled",
            call("getOrCreateAmneziaPublicKey", mapOf("account_id" to ACCOUNT)).await().error)
        assertEquals("system_vpn_resume_identity_changed", call("connectAmneziaWg", amneziaArguments()).await().error)
        assertEquals("session_operation_cancelled",
            call("storageClearCurrentDevice", mapOf("account_id" to ACCOUNT)).await().error)
        assertEquals("session_operation_cancelled", call("storageWriteCurrentDevice",
            mapOf("account_id" to ACCOUNT, "device_id" to "device-2")).await().error)
        assertEquals(DEVICE, SecureKeystoreStore.raw(SecureStorageKeyPolicy.currentDevice(ACCOUNT)))
        assertNull(SecureKeystoreStore.raw(SecureStorageKeyPolicy.amneziaPrivateKey("account-2")))
        assertEquals(key, amneziaKey())
        assertNull(call("storageWriteAccountSession", mapOf("account_id" to ACCOUNT, "payload" to SESSION)).await().error)
        assertNull(call("connectAmneziaWg", amneziaArguments()).await().error)
    }

    @Test fun clearingAccountIdentityErasesTheAmneziaKeyWhileLogoutKeepsOnlyTheKey() {
        connectAmnezia()
        assertNull(call("clearAccountIdentity", mapOf("account_id" to ACCOUNT, "expected_device_id" to DEVICE)).await().error)
        assertNull(amneziaKey())
        assertNull(SecureKeystoreStore.raw(SecureStorageKeyPolicy.quickTileProfile()))
        registerAmnezia()
        assertNull(call("connectAmneziaWg", amneziaArguments()).await().error)
        assertEquals(true, (call("storageClearSession", mapOf("reason" to "voluntary")).await().value as Map<*, *>)["session_cleared"])
        assertNotNull(amneziaKey())
        assertEquals("session_operation_cancelled",
            call("getOrCreateAmneziaPublicKey", mapOf("account_id" to ACCOUNT)).await().error)
        assertNull(SecureKeystoreStore.raw(SecureStorageKeyPolicy.quickTileProfile()))
        assertNull(registry().snapshot())
    }

    private val preparedTarget = mapOf("account_id" to ACCOUNT, "device_id" to DEVICE, "location_id" to "location-1")

    private fun cacheDirect(key: String = registeredWireGuardKey(), device: String = DEVICE) =
        call("cacheWireGuardProfile", wireGuardArguments() + mapOf(
            "public_key" to key, "device_id" to device,
            "server_public_key" to "hSDwCYkwp1R0i33ctD73Wg2/Og0mOBr066SpjqqbTmo=",
        )).await()

    private fun cacheAmnezia(endpoint: String = "203.0.113.10:51821") = call("cacheAmneziaProfile",
        amneziaArguments() + mapOf("public_key" to WireGuardController.AMNEZIA_PUBLIC_KEY, "endpoint" to endpoint)).await()

    private fun hasPrepared(amnezia: Boolean, location: String = "location-1"): Boolean {
        val result = call("hasCachedProfile", preparedTarget + mapOf("amnezia" to amnezia, "location_id" to location)).await()
        assertNull(result.error)
        return result.value as Boolean
    }

    private fun prepared(preference: String = "automatic", location: String = "location-1") =
        call("connectPreparedProfile", preparedTarget + mapOf("preference" to preference, "location_id" to location))

    private fun readTarget(preference: String = "automatic", location: String? = null): Any? {
        val result = call("readPreparedTarget", buildMap {
            put("preference", preference)
            if (location != null) put("location_id", location)
        }).await()
        assertNull(result.error)
        return result.value
    }

    private fun prepareProfiles(stealth: Boolean = true) {
        signIn()
        assertNull(cacheDirect().error)
        registerAmnezia()
        assertNull(cacheAmnezia().error)
        if (stealth) assertNull(stealthImport(nodeAndRelayPayload()).await().error)
    }

    private fun assertAttempts(vararg expected: String) {
        assertEquals(0, HarnessControl.openVpnConnects)
        assertEquals(expected.toList(), HarnessControl.wireGuardRequests.map {
            assertEquals(ACCOUNT, it.accountId)
            assertEquals(DEVICE, it.deviceId)
            assertEquals("location-1", it.locationId)
            assertEquals("Paris", it.locationName)
            assertEquals(if (it.amnezia == null) "203.0.113.10:51820" else "203.0.113.10:51821", it.endpoint)
            when {
                it.amnezia != null -> "amneziawg"
                it.transport == WireGuardTransport.STEALTH -> "stealth"
                else -> "wireguard"
            }
        })
    }

    /** The device moved to Berlin: the app stores the profile the API gave it there. */
    private fun cacheBerlin() = call("cacheWireGuardProfile", wireGuardArguments("Berlin") + mapOf(
        "public_key" to registeredWireGuardKey(), "location_id" to "location-2", "endpoint" to BERLIN_ENDPOINT,
        "server_public_key" to "hSDwCYkwp1R0i33ctD73Wg2/Og0mOBr066SpjqqbTmo=")).await()

    /** Proven in Paris, then moved to Berlin, whose node answers when [reached]; Paris's knows the device no more. */
    private fun movedToBerlin(preference: String, reached: Boolean) {
        prepareProfiles()
        assertNull(prepared(preference).await().error)
        assertNull(call("disconnect").await().error)
        listeningTile(TILE_READY)
        assertNull(clearAmnezia(DEVICE))
        assertNull(call("storageWriteCurrentDevice", mapOf("account_id" to ACCOUNT, "device_id" to DEVICE)).await().error)
        assertNull(cacheBerlin().error)
        HarnessControl.wireGuardConnect = { reached && HarnessControl.wireGuardRequests.last().endpoint == BERLIN_ENDPOINT }
    }

    private fun assertTheTileNoLongerTriesParis() {
        val attempts = HarnessControl.wireGuardRequests.size
        eventually("the tile asks to open the app") { TileService.updates.lastOrNull() == TILE_SETUP }
        tileCallbacks.clear()
        await(clickTile(), "tile callback")
        assertEquals(listOf<String?>("quick_tile_profile_unavailable"), tileCallbacks.toList())
        assertTrue(quickTileFailureOpensApplication(tileCallbacks.single()))
        assertEquals("Paris was tried again", attempts, HarnessControl.wireGuardRequests.size)
    }

    // T1-4: once the server had moved the device, a handshake in the new place that failed left the tile on the
    // former one. Each click tried a node that no longer knew the device, and never opened the app.
    @Test fun aMoveThatDoesNotConnectLeavesNoTileForTheFormerPlace() {
        movedToBerlin("wireguard", reached = false)
        assertEquals("wireguard_handshake_timeout", prepared("wireguard", "location-2").await().error)
        assertTheTileNoLongerTriesParis()
    }

    @Test fun anAutomaticMoveThatDoesNotConnectLeavesNoTileForTheFormerPlace() {
        movedToBerlin("automatic", reached = false)
        assertNotNull(prepared("automatic", "location-2").await().error)
        assertTheTileNoLongerTriesParis()
    }

    @Test fun aCancelledMoveLeavesNoTileForTheFormerPlace() {
        movedToBerlin("wireguard", reached = false)
        HarnessControl.wireGuardConnect = { isCurrent ->
            eventually("cancelled") { !isCurrent() }
            false
        }
        val attempts = HarnessControl.wireGuardConnects
        val connecting = prepared("wireguard", "location-2")
        eventually("Berlin's handshake") { HarnessControl.wireGuardConnects > attempts }
        assertNull(call("disconnect").await().error)
        assertEquals("session_operation_cancelled", connecting.await().error)
        assertTheTileNoLongerTriesParis()
    }

    // The same for a move whose first connection is OpenVPN: its activation is Berlin's.
    @Test fun anOpenVpnActivationElsewhereLeavesNoWireGuardTileForTheFormerPlace() {
        signIn()
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        assertNull(call("disconnect").await().error)
        listeningTile(TILE_READY)
        HarnessControl.openVpnActivated = OTHER_IDENTITY
        HarnessControl.openVpnConnect = { false }
        assertEquals("openvpn_connection_timeout", call("connectOpenVpn", lyonArguments).await().error)
        assertTheTileNoLongerTriesParis()
    }

    /** The server accepted to move the device to [target]: the app stores that migration before it waits for its end. */
    private fun migrationAccepted(target: String) = call("storageWriteLocationMigration", mapOf(
        "account_id" to ACCOUNT, "device_id" to DEVICE, "payload" to """{"migration_id":"migration-1","device_id":"$DEVICE",
            "source_location_id":"location-1","target_location_id":"$target","status":"draining"}""")).await().error

    // The other way to move a device: a migration the server ends by itself. Cancelled before its first
    // connection, it left the tile on the former place, whatever the protocol proven there.
    @Test fun anAcceptedMigrationLeavesNoTileForTheFormerPlace() {
        for (protocol in listOf("WireGuard", "OpenVPN")) {
            if (protocol == "OpenVPN") connectOpenVpn()
            else { signIn(); assertNull(call("connectWireGuard", wireGuardArguments()).await().error) }
            assertNull(call("disconnect").await().error)
            assertTrue(protocol, bridge.quickTileSnapshot().canConnect)
            val service = listeningTile("1:string#11[$protocol, Paris]")
            assertNull(migrationAccepted("location-1"))
            assertTrue("$protocol: a move to its own place", bridge.quickTileSnapshot().canConnect)
            assertNull(migrationAccepted("location-2"))
            assertTheTileNoLongerTriesParis()
            // The end of that migration, followed in the background without any connection, brings nothing back.
            assertNull(call("storageClearLocationMigration", mapOf("account_id" to ACCOUNT, "device_id" to DEVICE)).await().error)
            assertFalse(protocol, bridge.quickTileSnapshot().canConnect)
            HarnessMain.run { service.dispatchStopListening() }
        }
        assertEquals(0, HarnessControl.openVpnReconnects)
    }

    /** The app is about to ask the service to move the device to [target]. */
    private fun leavePlace(target: String) = call("leaveQuickTilePlace",
        mapOf("account_id" to ACCOUNT, "device_id" to DEVICE, "location_id" to target)).await().error

    /** The service refused that move, or the request never reached it. */
    private fun keepPlace() = call("keepQuickTilePlace", mapOf("account_id" to ACCOUNT, "device_id" to DEVICE)).await().error

    // The answer to a request that may move the device can be lost or cancelled, or come after the process:
    // until it is known, the tile offers no place that the server may have left.
    @Test fun aRequestThatMayMoveTheDeviceLeavesNoTileForTheFormerPlace() {
        signIn()
        storeTileProfile()
        listeningTile(TILE_READY)
        assertNull(leavePlace("location-1"))
        assertTrue("a request for its own place", bridge.quickTileSnapshot().canConnect)
        assertNull(leavePlace("location-2"))
        assertTheTileNoLongerTriesParis()
        processDeath()
        assertFalse("after the process", bridge.quickTileSnapshot().canConnect)
        assertNull(keepPlace())
        assertFalse("nothing left to give back", bridge.quickTileSnapshot().canConnect)
    }

    @Test fun aRefusedMoveGivesTheTileItsProfileBack() {
        for (protocol in listOf("WireGuard", "OpenVPN")) {
            if (protocol == "OpenVPN") connectOpenVpn()
            else { signIn(); assertNull(call("connectWireGuard", wireGuardArguments()).await().error) }
            assertNull(call("disconnect").await().error)
            val tile = SecureKeystoreStore.raw(SecureStorageKeyPolicy.quickTileProfile())
            val service = listeningTile("1:string#11[$protocol, Paris]")
            assertNull(leavePlace("location-2"))
            assertFalse(protocol, bridge.quickTileSnapshot().canConnect)
            assertNull(keepPlace())
            assertEquals(protocol, tile, SecureKeystoreStore.raw(SecureStorageKeyPolicy.quickTileProfile()))
            eventually("$protocol offered again") { TileService.updates.lastOrNull() == "1:string#11[$protocol, Paris]" }
            HarnessMain.run { service.dispatchStopListening() }
        }
    }

    // A refusal can come late: what happened to the tile, or to the device, since then stands.
    @Test fun aLateRefusalGivesNothingBackOverWhatCameSince() {
        val since = mapOf<String, () -> Unit>(
            "another request, still unanswered" to { assertNull(leavePlace("location-3")) },
            "a tunnel proven elsewhere" to {
                assertNull(call("connectWireGuard", wireGuardArguments("Berlin") + ("location_id" to "location-2")).await().error)
                assertNull(call("disconnect").await().error)
            },
            "another device" to { assertNull(call("storageWriteCurrentDevice",
                mapOf("account_id" to ACCOUNT, "device_id" to "device-2")).await().error) },
            "an identity erased" to { assertNull(call("clearAccountIdentity",
                mapOf("account_id" to ACCOUNT, "expected_device_id" to DEVICE)).await().error) },
        )
        for ((what, happen) in since) {
            signIn()
            storeTileProfile()
            assertNull(leavePlace("location-2"))
            happen()
            val tile = SecureKeystoreStore.raw(SecureStorageKeyPolicy.quickTileProfile())
            keepPlace()
            assertEquals(what, tile, SecureKeystoreStore.raw(SecureStorageKeyPolicy.quickTileProfile()))
            assertFalse(what, tile != null && QuickTileProfile.decode(tile)?.locationId == "location-1")
        }
    }

    @Test fun aMigrationThatCannotBeStoredLeavesTheTileAsItIs() {
        signIn()
        storeTileProfile()
        HarnessControl.writeFailure = "secure_storage_write_failed"
        assertEquals("secure_storage_write_failed", migrationAccepted("location-2"))
        HarnessControl.writeFailure = null
        assertTrue(bridge.quickTileSnapshot().canConnect)
        assertNull(SecureKeystoreStore.raw(SecureStorageKeyPolicy.locationMigration(ACCOUNT, DEVICE)))
    }

    @Test fun theTileFollowsAMoveOnceItConnects() {
        movedToBerlin("wireguard", reached = true)
        assertNull(prepared("wireguard", "location-2").await().error)
        assertNull(call("disconnect").await().error)
        eventually("ready in Berlin") { TileService.updates.lastOrNull() == "1:string#11[WireGuard, Berlin]" }
        await(clickTile(), "tile callback")
        assertEquals(listOf<String?>(null), tileCallbacks.toList())
        assertEquals("Berlin", bridge.quickTileState().locationName)
    }

    // The profile of another place is stored with the removal of the tile's, or not at all.
    @Test fun aMoveThatCannotBeStoredLeavesTheTileAsItIs() {
        prepareProfiles()
        assertNull(prepared("wireguard").await().error)
        assertNull(call("disconnect").await().error)
        val tile = SecureKeystoreStore.raw(SecureStorageKeyPolicy.quickTileProfile())
        val key = registeredWireGuardKey()
        HarnessControl.writeFailure = "secure_storage_write_failed"
        assertEquals("secure_storage_write_failed", call("cacheWireGuardProfile", wireGuardArguments("Berlin") + mapOf(
            "public_key" to key, "location_id" to "location-2", "endpoint" to BERLIN_ENDPOINT,
            "server_public_key" to "hSDwCYkwp1R0i33ctD73Wg2/Og0mOBr066SpjqqbTmo=")).await().error)
        HarnessControl.writeFailure = null
        assertEquals(tile, SecureKeystoreStore.raw(SecureStorageKeyPolicy.quickTileProfile()))
        assertTrue(hasPrepared(amnezia = false))
        assertFalse(hasPrepared(amnezia = false, location = "location-2"))
    }

    @Test fun preparingBothProfilesNeitherStartsAnEngineNorOverwritesTheProvenTileOrResume() {
        signIn()
        storeTileProfile()
        armResume()
        val resume = SecureKeystoreStore.raw(SecureStorageKeyPolicy.systemVpnResume())
        prepareProfiles()
        assertTrue(hasPrepared(amnezia = false))
        assertTrue(hasPrepared(amnezia = true))
        assertFalse(hasPrepared(amnezia = false, location = "location-2"))
        assertFalse(hasPrepared(amnezia = true, location = "location-2"))
        assertEquals(profile.encode(), SecureKeystoreStore.raw(SecureStorageKeyPolicy.quickTileProfile()))
        assertEquals(resume, SecureKeystoreStore.raw(SecureStorageKeyPolicy.systemVpnResume()))
        assertEquals(0, VpnService.prepareCalls.get())
        assertAttempts()
    }

    @Test fun aColdStartReadsOnlyPreparedTargetMetadataAndKeepsTheSelectedLocation() {
        prepareProfiles()
        val slots = listOf(SecureStorageKeyPolicy.preparedProfile(ACCOUNT, false),
            SecureStorageKeyPolicy.preparedProfile(ACCOUNT, true), SecureStorageKeyPolicy.stealthEntries(ACCOUNT))
        val before = slots.map { SecureKeystoreStore.raw(it) }
        processDeath()
        val expected = preparedTarget + ("location_name" to "Paris")
        for (preference in listOf("automatic", "wireguard", "amneziawg", "stealth")) {
            assertEquals(expected, readTarget(preference))
            assertEquals(expected, readTarget(preference, "location-1"))
            assertNull(readTarget(preference, "location-2"))
        }
        assertEquals("invalid_arguments", call("readPreparedTarget", mapOf("preference" to "openvpn")).await().error)
        assertEquals(before, slots.map { SecureKeystoreStore.raw(it) })
        assertNull(SecureKeystoreStore.raw(SecureStorageKeyPolicy.quickTileProfile()))
        assertNull(registry().snapshot())
        assertEquals(0, VpnService.prepareCalls.get())
        assertAttempts()
    }

    @Test fun aColdStartOnlyOffersStealthWithItsMatchingWireGuardProfileAndUsableEntries() {
        signIn()
        assertNull(readTarget())
        assertNull(cacheDirect().error)
        val expected = preparedTarget + ("location_name" to "Paris")
        assertEquals(expected, readTarget())
        assertEquals(expected, readTarget("wireguard"))
        assertNull(readTarget("amneziawg"))
        assertNull(readTarget("stealth"))
        assertNull(stealthImport(destination = "203.0.113.11:51820").await().error)
        assertNull(readTarget("stealth"))
        assertNull(stealthImport(expiredStealthPayload()).await().error)
        assertNull(readTarget("stealth"))
        assertNull(stealthImport().await().error)
        assertEquals(expected, readTarget("stealth"))
        SecureKeystoreStore.remove(SecureStorageKeyPolicy.preparedProfile(ACCOUNT, false))
        registerAmnezia()
        assertNull(cacheAmnezia().error)
        assertNull(readTarget("stealth"))
        assertNull(readTarget("wireguard"))
        assertEquals(expected, readTarget("amneziawg"))
        assertEquals(expected, readTarget())
        assertAttempts()
    }

    @Test fun aPendingMigrationHidesThePreparedTargetOnlyForItsOwnDevice() {
        prepareProfiles()
        val pending = SecureStorageKeyPolicy.locationMigration(ACCOUNT, DEVICE)
        SecureKeystoreStore.put(SecureStorageKeyPolicy.locationMigration(ACCOUNT, "device-2"), "pending")
        val expected = preparedTarget + ("location_name" to "Paris")
        assertEquals(expected, readTarget())
        SecureKeystoreStore.put(pending, "pending")
        for (preference in listOf("automatic", "wireguard", "amneziawg", "stealth")) {
            assertNull(readTarget(preference))
            assertNull(readTarget(preference, "location-1"))
        }
        assertEquals("pending", SecureKeystoreStore.raw(pending))
        SecureKeystoreStore.remove(pending)
        assertEquals(expected, readTarget())
        assertAttempts()
    }

    @Test fun aColdStartRequiresTheCurrentAccountDeviceAndAValidSessionBeforeReturningATarget() {
        prepareProfiles()
        val active = SecureStorageKeyPolicy.activeUser()
        val device = SecureStorageKeyPolicy.currentDevice(ACCOUNT)
        SecureKeystoreStore.remove(active)
        assertNull(readTarget())
        SecureKeystoreStore.put(active, "account-2")
        SecureKeystoreStore.put(SecureStorageKeyPolicy.accountSession("account-2"), SESSION)
        SecureKeystoreStore.put(SecureStorageKeyPolicy.currentDevice("account-2"), DEVICE)
        assertNull(readTarget())
        SecureKeystoreStore.put(active, ACCOUNT)
        SecureKeystoreStore.remove(device)
        assertNull(readTarget())
        SecureKeystoreStore.put(device, "device-2")
        assertNull(readTarget())
        SecureKeystoreStore.put(device, DEVICE)
        SecureKeystoreStore.put(SecureStorageKeyPolicy.accountSession(ACCOUNT), access(Duration.ofDays(-1)))
        val expired = call("readPreparedTarget", mapOf("preference" to "automatic")).await()
        assertEquals("system_vpn_resume_session_invalid", expired.error)
        assertNull(expired.value)
        signIn()
        assertEquals(preparedTarget + ("location_name" to "Paris"), readTarget())
        assertEquals(0, VpnService.prepareCalls.get())
        assertAttempts()
    }

    /** An hour after the last launch, on a network that blocks the API: Flutter offers what is accepted here. */
    @Test fun aColdStartStartsAPreparedTunnelWithAnExpiredAccessWhileTheSessionIsStillRenewable() {
        prepareProfiles()
        renewableSignIn(Duration.ofMinutes(-30))
        processDeath()
        assertEquals(preparedTarget + ("location_name" to "Paris"), readTarget("wireguard"))
        assertNull(prepared("wireguard").await().error)
        assertAttempts("wireguard")
    }

    @Test fun preparedChannelsRejectAnotherDeviceLocationAndOpenVpnBeforePermission() {
        prepareProfiles()
        assertEquals("session_operation_cancelled", cacheDirect(device = "device-2").error)
        assertEquals("session_operation_cancelled", call("connectPreparedProfile", preparedTarget +
            mapOf("device_id" to "device-2", "preference" to "automatic")).await().error)
        assertEquals("cached_profile_unavailable", prepared(location = "location-2").await().error)
        assertEquals("invalid_arguments", prepared("openvpn").await().error)
        assertEquals("invalid_arguments", call("connectPreparedProfile", preparedTarget).await().error)
        assertEquals("invalid_arguments", call("cacheWireGuardProfile", wireGuardArguments()).await().error)
        assertEquals("invalid_arguments", call("cacheAmneziaProfile", amneziaArguments()).await().error)
        assertEquals(0, VpnService.prepareCalls.get())
        assertAttempts()
    }

    @Test fun replacingTheWireGuardKeyRejectsOldResponsesAndKeepsOnlyTheAmneziaProfile() {
        prepareProfiles()
        val rejected = registeredWireGuardKey()
        assertNull(renewWireGuardKey(rejected).await().error)
        assertFalse(hasPrepared(amnezia = false))
        assertTrue(hasPrepared(amnezia = true))
        assertNull(storedStealth())
        assertEquals("session_operation_cancelled", cacheDirect(rejected).error)
        assertFalse(hasPrepared(amnezia = false))
        assertNull(cacheDirect().error)
        assertNull(stealthImport().await().error)
        assertNull(clearAmnezia())
        assertTrue(hasPrepared(amnezia = false))
        assertFalse(hasPrepared(amnezia = true))
        assertNotNull(storedStealth())
        assertAttempts()
    }

    @Test fun preparedCredentialsLeaveWithTheDeviceAndTheSession() {
        fun assertRemoved() {
            for (amnezia in listOf(false, true)) {
                assertNull(SecureKeystoreStore.raw(SecureStorageKeyPolicy.preparedProfile(ACCOUNT, amnezia)))
            }
            assertNull(storedStealth())
        }
        prepareProfiles()
        assertNull(call("storageWriteCurrentDevice", preparedTarget + ("device_id" to "device-2")).await().error)
        assertRemoved()
        prepareProfiles()
        val clearing = call("storageClearSession", mapOf("reason" to "voluntary")).await()
        assertEquals(true, (clearing.value as Map<*, *>)["session_cleared"])
        assertRemoved()
        assertAttempts()
    }

    @Test fun discardingAPreparedProfileIsScopedAndWithdrawsStealthOnlyWithItsWireGuardProfile() {
        prepareProfiles()
        fun discard(amnezia: Boolean, location: String = "location-1") = call("discardPreparedProfile",
            preparedTarget + mapOf("amnezia" to amnezia, "location_id" to location)).await().error
        assertNull(discard(false, "location-2"))
        assertTrue(hasPrepared(amnezia = false))
        assertNotNull(storedStealth())
        assertNull(discard(true))
        assertFalse(hasPrepared(amnezia = true))
        assertTrue(hasPrepared(amnezia = false))
        assertNotNull(storedStealth())
        assertNull(cacheAmnezia().error)
        assertNull(discard(false))
        assertFalse(hasPrepared(amnezia = false))
        assertNull(storedStealth())
        assertTrue(hasPrepared(amnezia = true))
        assertAttempts()
        // The only remaining profile is AWG. Its win must not permanently force manual AWG.
        assertNull(prepared().await().error)
        assertTrue(registry().snapshot()!!.profile.automaticAmnezia)
        assertNull(call("disconnect").await().error)
        assertNull(cacheDirect().error)
        await(clickTile(), "automatic tile after WG preparation")
        assertNull(tileCallbacks.single())
        assertAttempts("amneziawg", "wireguard")
        assertEquals(WireGuardTransport.AUTO, registry().snapshot()!!.profile.wireGuardRequest!!.transport)
    }

    @Test fun preparedAutomaticStopsAtTheFirstWireGuardHandshake() {
        prepareProfiles()
        assertNull(prepared().await().error)
        assertAttempts("wireguard")
        assertEquals(WireGuardTransport.DIRECT, HarnessControl.wireGuardRequests.single().transport)
        assertNull(HarnessControl.wireGuardStealthPlans.single())
        assertEquals("wireguard", stateRead()["protocol"])
        assertNull(stateRead()["transport"])
        assertEquals(WireGuardTransport.AUTO, registry().snapshot()!!.profile.wireGuardRequest!!.transport)
    }

    @Test fun automaticAmneziaWinKeepsTheAutomaticPreferenceForTheTileAndRetriesDirectAfterOneDay() {
        prepareProfiles()
        HarnessControl.wireGuardConnect = { HarnessControl.wireGuardRequests.last().amnezia != null }
        assertNull(prepared().await().error)
        assertAttempts("wireguard", "amneziawg")
        assertEquals("amneziawg", stateRead()["protocol"])
        assertNull(stateRead()["transport"])
        assertTrue(bridge.quickTileState().amnezia)
        val saved = registry().snapshot()!!
        assertEquals(WireGuardTransport.AUTO, saved.profile.wireGuardRequest!!.transport)
        assertEquals(WireGuardController.IDENTITY, saved.identityFingerprint)
        assertEquals(saved.profile, QuickTileProfile.decode(SecureKeystoreStore.raw(SecureStorageKeyPolicy.quickTileProfile())!!))
        assertFalse(settledEvents().any { it.startsWith("error/") || it == WIREGUARD_CONNECTED })
        assertNull(call("disconnect").await().error)
        await(clickTile(), "automatic tile callback")
        assertNull(tileCallbacks.single())
        assertAttempts("wireguard", "amneziawg", "amneziawg")
        assertNull(call("disconnect").await().error)
        android.os.SystemClock.advancedMillis += TimeUnit.DAYS.toMillis(1) + 1
        HarnessControl.wireGuardConnect = { true }
        assertNull(prepared().await().error)
        assertAttempts("wireguard", "amneziawg", "amneziawg", "wireguard")
    }

    @Test fun automaticRemembersTheBlockedStagesButNeverStartsStealthAtTheRelay() {
        prepareProfiles()
        HarnessControl.wireGuardStealthWinner = 3
        HarnessControl.wireGuardConnect = { HarnessControl.wireGuardRequests.last().transport == WireGuardTransport.STEALTH }
        assertNull(prepared().await().error)
        assertAttempts("wireguard", "amneziawg", "stealth")
        assertEquals("stealth", stateRead()["transport"])
        assertEquals("relay", WireGuardController.current!!.stealthCandidate()!!.entryId)
        assertNull(call("disconnect").await().error)
        HarnessControl.wireGuardStealthWinner = 0
        assertNull(prepared().await().error)
        assertAttempts("wireguard", "amneziawg", "stealth", "stealth")
        val expected = listOf("node/raw/ipv4", "node/xhttp/ipv4", "relay/raw/ipv4", "relay/xhttp/ipv4")
        assertEquals(listOf(expected, expected), HarnessControl.wireGuardStealthPlans.filterNotNull().map(::candidateNames))
        assertEquals("node", WireGuardController.current!!.stealthCandidate()!!.entryId)
    }

    @Test fun automaticRetriesDirectAfterWiFiIsReplacedByCellular() {
        prepareProfiles()
        HarnessControl.wireGuardConnect = { HarnessControl.wireGuardConnects != 1 }
        assertNull(prepared().await().error)
        assertAttempts("wireguard", "amneziawg")
        assertNull(call("disconnect").await().error)
        listNetworks(ConnectivityManager.cellular)
        val callbacks = (context.services[ConnectivityManager::class.java] as ConnectivityManager).callbacks.toList()
        callbacks.forEach { it.onLost(ConnectivityManager.physical) }
        callbacks.forEach { it.onCapabilitiesChanged(ConnectivityManager.cellular, NetworkCapabilities()) }
        assertNull(prepared().await().error)
        assertAttempts("wireguard", "amneziawg", "wireguard")
    }

    @Test fun automaticCanUseAmneziaEvenWithoutAUsableStealthPlan() {
        prepareProfiles(stealth = false)
        assertEquals("stealth_entries_unavailable", prepared("stealth").await().error)
        assertAttempts()
        HarnessControl.wireGuardConnect = { HarnessControl.wireGuardRequests.last().amnezia != null }
        assertNull(prepared().await().error)
        assertAttempts("wireguard", "amneziawg")
        assertEquals("amneziawg", stateRead()["protocol"])
        assertNull(call("disconnect").await().error)
        val previous = settledEvents().size
        HarnessControl.wireGuardConnect = { false }
        assertEquals("wireguard_handshake_timeout", prepared().await().error)
        // WireGuard was skipped; it has its turn before the connection fails.
        assertAttempts("wireguard", "amneziawg", "amneziawg", "wireguard")
        assertEquals(listOf("error/wireguard/wireguard_handshake_timeout"),
            settledEvents().drop(previous).filter { it.startsWith("error/") })
    }

    @Test fun manualPreparedProfilesNeverTryAnotherProtocolAfterFailure() {
        prepareProfiles()
        HarnessControl.wireGuardConnect = { false }
        assertEquals("wireguard_handshake_timeout", prepared("wireguard").await().error)
        assertEquals("wireguard_handshake_timeout", prepared("amneziawg").await().error)
        assertEquals("stealth_handshake_timeout", prepared("stealth").await().error)
        assertAttempts("wireguard", "amneziawg", "stealth")
        assertEquals(listOf(WireGuardTransport.DIRECT, WireGuardTransport.DIRECT, WireGuardTransport.STEALTH),
            HarnessControl.wireGuardRequests.map { it.transport })
        assertNull(registry().snapshot())
        HarnessControl.wireGuardConnect = { true }
        assertNull(prepared().await().error)
        assertAttempts("wireguard", "amneziawg", "stealth", "wireguard")
    }

    @Test fun preparedStealthNeedsTheMatchingWireGuardProfileEvenWithAmneziaAndEntries() {
        signIn()
        registerAmnezia()
        assertNull(cacheAmnezia().error)
        assertNull(stealthImport().await().error)
        assertEquals("cached_profile_unavailable", prepared("stealth").await().error)
        assertEquals("cached_profile_unavailable", prepared("wireguard").await().error)
        assertEquals(0, VpnService.prepareCalls.get())
        assertNull(prepared("amneziawg").await().error)
        assertAttempts("amneziawg")
    }

    @Test fun automaticNeverUsesAnAmneziaEndpointOnAnotherNode() {
        signIn()
        assertNull(cacheDirect().error)
        registerAmnezia()
        assertNull(cacheAmnezia("203.0.113.99:51821").error)
        HarnessControl.wireGuardConnect = { false }
        assertEquals("wireguard_handshake_timeout", prepared().await().error)
        assertAttempts("wireguard")
    }

    @Test fun exhaustedAutomaticReportsTheFinalTimeoutAndNeverStartsOpenVpn() {
        prepareProfiles()
        HarnessControl.wireGuardConnect = { false }
        assertEquals("stealth_handshake_timeout", prepared().await().error)
        assertAttempts("wireguard", "amneziawg", "stealth")
        assertEquals(listOf("error/wireguard/stealth_handshake_timeout"), settledEvents().filter { it.startsWith("error/") })
        assertFalse(HarnessControl.wireGuardUp)
        assertNull(registry().snapshot())
        assertNull(SecureKeystoreStore.raw(SecureStorageKeyPolicy.quickTileProfile()))
    }

    @Test fun cancellingTheInitialAttemptNeverStartsAnAutomaticFallback() {
        prepareProfiles()
        HarnessControl.wireGuardConnect = { isCurrent ->
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (isCurrent() && System.nanoTime() < deadline) Thread.sleep(5)
            false
        }
        val starting = prepared()
        eventually("waiting for direct handshake") { HarnessControl.wireGuardConnects == 1 }
        assertNull(call("disconnect").await().error)
        assertEquals("session_operation_cancelled", starting.await().error)
        assertAttempts("wireguard")
        assertFalse(settledEvents().any { it.endsWith("_handshake_timeout") })
        assertEquals(VpnStatus.IDLE, bridge.quickTileState().status)
    }

    @Test fun anUnconfirmedStopPreventsAnAutomaticFallback() {
        prepareProfiles()
        HarnessControl.wireGuardConnect = { false }
        HarnessControl.wireGuardStopResult = false
        try {
            assertEquals("wireguard_stop_timeout", prepared().await().error)
            assertAttempts("wireguard")
        } finally {
            HarnessControl.wireGuardStopResult = true
            assertNull(call("disconnect").await().error)
        }
    }

    @Test fun anAutomaticHandshakeFollowedByUnansweredTrafficLeavesAmneziaToTheNextConnection() =
        assertAutomaticFreezeLeavesAmneziaToTheNextConnection()

    @Test fun automaticDetectsAFrozenTunnelWhenOnlyTheNetworkCallbackIsDenied() {
        context.services[ConnectivityManager::class.java] = object : ConnectivityManager() {
            override fun registerNetworkCallback(request: android.net.NetworkRequest, callback: NetworkCallback) {
                throw SecurityException("callback denied")
            }
        }
        processDeath()
        assertAutomaticFreezeLeavesAmneziaToTheNextConnection()
    }

    @Test fun automaticDetectsAFrozenTunnelWhenNetworkCapabilitiesAreAlsoUnknown() {
        poisonedProcessDeath()
        // A network that cannot be identified: nothing is remembered about it.
        assertAutomaticFreezeLeavesAmneziaToTheNextConnection(next = "wireguard")
    }

    private fun assertAutomaticFreezeLeavesAmneziaToTheNextConnection(next: String = "amneziawg") {
        prepareProfiles()
        val peer = PeerTraffic(handshakes = setOf("wireguard"))
        assertNull(prepared().await().error)
        eventually("first automatic probe") { HarnessControl.tunnelProbes > 0 }
        assertAttempts("wireguard")
        watchTheInterface()
        android.os.SystemClock.advancedMillis += 16_000L
        // Stealth shares the engine of WireGuard: it has its turn, the interface in place.
        eventually("through Stealth") { bridge.quickTileState().stealth }
        peer.passes = setOf("amneziawg")
        everyPathInPlaceTried()
        timeGoesOn(60)
        assertAttempts("wireguard")
        assertTheInterfaceWasNeverTouched()
        assertEquals("connecting/wireguard/wireguard_recovering", settledEvents().last())
        assertFalse(settledEvents().any { it.endsWith("/wireguard_waiting_network") })
        assertNothingEnded()
        assertNull(call("disconnect").await().error)
        peer.handshakes = emptySet()
        peer.passes = setOf("wireguard", "amneziawg")
        assertNull(prepared().await().error)
        assertAttempts("wireguard", next)
        assertNull(call("disconnect").await().error)
    }

    @Test fun anInitiallyFrozenManualStealthConnectionContinuesAtTheNextCandidate() {
        prepareProfiles()
        val peer = PeerTraffic(handshakes = setOf("stealth"))
        assertNull(prepared("stealth").await().error)
        assertAttempts("stealth")
        watchTheInterface()
        freezeTheInitialConnection()
        eventually("next stealth candidate") { HarnessControl.stealthRestarts.toList() == listOf("next") }
        assertEquals("connecting/wireguard/wireguard_recovering", published())
        peer.passes = setOf("stealth")
        eventually("proven by its data") { published() == WIREGUARD_CONNECTED }
        // The same tunnel, its interface untouched: only the outbound of the engine changed.
        assertAttempts("stealth")
        assertTheInterfaceWasNeverTouched()
        val plan = HarnessControl.wireGuardStealthPlans.last()!!
        assertEquals("node/xhttp/ipv4", candidateNames(plan)[1])
        assertEquals(plan.candidates[1], WireGuardController.current!!.stealthCandidate())
        assertNull(call("disconnect").await().error)
    }

    /**
     * The peer, as the engine counts it: each reading has sent more, and only a path in [passes] brings
     * data. Those in [handshakes] let handshakes through and nothing else: wireguard-go starts one after
     * 15 s without an answer, whose reply counts 92 bytes.
     */
    private class PeerTraffic(passes: Set<String> = emptySet(), handshakes: Set<String> = emptySet()) {
        @Volatile var passes = passes
        @Volatile var handshakes = handshakes
        private var received = 92L
        private var sent = 148L
        private var handshake: Long? = System.currentTimeMillis()
        private var handshookAt = android.os.SystemClock.uptimeMillis()

        init {
            HarnessControl.wireGuardBaseline = TunnelStatistics(received, sent, handshake)
            HarnessControl.wireGuardStatistics = ::read
            HarnessControl.wireGuardConnect = {
                val asked = HarnessControl.wireGuardRequests.last()
                val answered = this.passes + this.handshakes
                HarnessControl.wireGuardAutoDirectWins = "wireguard" in answered
                when {
                    asked.amnezia != null -> "amneziawg" in answered
                    asked.transport == WireGuardTransport.STEALTH -> "stealth" in answered
                    // WireGuard then Stealth, one after the other, are a single attempt of the engine.
                    else -> "wireguard" in answered || (HarnessControl.wireGuardStealthPlans.last() != null && "stealth" in answered)
                }
            }
        }

        private fun handshakeNow() {
            received += 92
            handshake = maxOf((handshake ?: 0L) + 1, System.currentTimeMillis())
            handshookAt = android.os.SystemClock.uptimeMillis()
        }

        @Synchronized private fun read(): TunnelStatistics {
            sent += 148
            val path = WireGuardController.current!!.path()
            if (path in passes && handshake != null) received += 208
            else if ((path in passes || path in handshakes) &&
                android.os.SystemClock.uptimeMillis() - handshookAt >= 15_000L) handshakeNow()
            return TunnelStatistics(receivedBytes = received, sentBytes = sent, latestHandshakeMillis = handshake)
        }
    }

    /** The tunnel just connected gets no answer for the whole initial observation. */
    private fun freezeTheInitialConnection() {
        eventually("first probe") { HarnessControl.tunnelProbes > 0 }
        android.os.SystemClock.advancedMillis += 16_000L
    }

    /** Simulated time goes on, about eight seconds between two readings. */
    private fun timeGoesOn(seconds: Int) = repeat(seconds) {
        android.os.SystemClock.advancedMillis += 1_000L
        Thread.sleep(140)
    }

    private fun whileTimeGoesOn(what: String, seconds: Int = 200, condition: () -> Boolean) {
        for (second in 0 until seconds) if (condition()) return else timeGoesOn(1)
        assertTrue("$what after $seconds s: ${published()}, ${settledEvents().takeLast(6)}", condition())
    }

    /** The stealth candidates, then the node again: a frozen tunnel has no other path without another interface. */
    private fun everyPathInPlaceTried() {
        whileTimeGoesOn("back to the node") { HarnessControl.stealthReturnsToNode.isNotEmpty() }
        assertEquals("each candidate had its turn", 4, HarnessControl.stealthRestarts.size)
    }

    /** From here on, what holds the interface of the tunnel is journaled at each change. */
    private fun watchTheInterface() {
        assertEquals("engine", HarnessControl.interfaceOwner)
        HarnessControl.interfaceOwners.clear()
    }

    private fun assertTheInterfaceWasNeverTouched() =
        assertEquals(emptyList<String?>(), HarnessControl.interfaceOwners.toList())

    /** Since the first proof, the tunnel was only connected or recovering. */
    private fun assertNothingEnded() = settledEvents().dropWhile { !it.startsWith("connected/") }.let { shown ->
        assertTrue("$shown", shown.isNotEmpty() && shown.all { it.startsWith("connected/") || it.contains("/wireguard_") })
        assertFalse("$shown", shown.any { it.startsWith("error/") })
    }

    private fun assertFreezeWithoutAnotherAttemptRecoversInPlace(preference: String, label: String,
        path: String, vararg attempts: String) {
        val peer = PeerTraffic(handshakes = setOf(path))
        assertNull(prepared(preference).await().error)
        assertEquals(WIREGUARD_CONNECTED, published())
        watchTheInterface()
        val stops = HarnessControl.wireGuardStops
        freezeTheInitialConnection()
        eventually("recovering") { published() == "connecting/wireguard/wireguard_recovering" }
        eventually("the recovery shown") { HarnessControl.shownNotifications.lastOrNull() == "string#1 / string#16[$label]" }
        // Handshakes still get through, one every 15 s: they prove nothing any more.
        val recovering = settledEvents().size
        timeGoesOn(24)
        assertEquals(emptyList<String>(), settledEvents().drop(recovering).filter { it.startsWith("connected/") })
        assertEquals("connecting/wireguard/wireguard_recovering", published())
        assertTrue("the interface still holds the traffic", HarnessControl.wireGuardUp)
        assertEquals("a freeze is no reason to stop the tunnel", stops, HarnessControl.wireGuardStops)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        // The path answers again: the same tunnel is proven, without another start.
        peer.passes = setOf(path)
        eventually("proven again") { published() == WIREGUARD_CONNECTED }
        assertAttempts(*attempts)
        assertEquals(stops, HarnessControl.wireGuardStops)
        assertTheInterfaceWasNeverTouched()
        assertNothingEnded()
        assertNull(call("disconnect").await().error)
        assertEquals("idle/null/null", published())
        assertFalse(HarnessControl.wireGuardUp)
    }

    @Test fun aFrozenWireGuardConnectionRecoversInPlace() {
        prepareProfiles()
        assertFreezeWithoutAnotherAttemptRecoversInPlace("wireguard", "WireGuard", "wireguard", "wireguard")
    }

    @Test fun aFrozenAmneziaConnectionRecoversInPlace() {
        prepareProfiles()
        assertFreezeWithoutAnotherAttemptRecoversInPlace("amneziawg", "AmneziaWG", "amneziawg", "amneziawg")
    }

    @Test fun aFrozenLastStealthCandidateRecoversInPlace() {
        prepareProfiles()
        HarnessControl.wireGuardStealthWinner = 3
        assertFreezeWithoutAnotherAttemptRecoversInPlace("stealth", "Stealth", "stealth", "stealth")
        // After the last candidate comes the node's entry again.
        assertEquals("next", HarnessControl.stealthRestarts.first())
        assertTrue(HarnessControl.stealthReturnsToNode.isEmpty())
    }

    @Test fun aFrozenConnectionRecoversInPlaceWithoutNetworkCallback() {
        context.services[ConnectivityManager::class.java] = object : ConnectivityManager() {
            override fun registerNetworkCallback(request: android.net.NetworkRequest, callback: NetworkCallback) {
                throw SecurityException("callback denied")
            }
        }
        processDeath()
        prepareProfiles()
        assertFreezeWithoutAnotherAttemptRecoversInPlace("wireguard", "WireGuard", "wireguard", "wireguard")
    }

    /** Automatique's connection just froze: only [handshakes] had answered, for its handshake. */
    private fun freezeAutomatic(handshakes: String, stealth: Boolean = true): PeerTraffic {
        prepareProfiles(stealth)
        val peer = PeerTraffic(handshakes = setOf(handshakes))
        assertNull(prepared().await().error)
        watchTheInterface()
        freezeTheInitialConnection()
        return peer
    }

    @Test fun aFrozenAutomaticConnectionGoesThroughStealthWithoutTouchingItsInterface() {
        val peer = freezeAutomatic("wireguard")
        peer.passes = setOf("stealth")
        eventually("through Stealth") { sink.transports.contains("connecting:stealth") }
        eventually("proven") { published() == WIREGUARD_CONNECTED }
        assertEquals("stealth", stateRead()["transport"])
        assertEquals(listOf("203.0.113.10:51820"), HarnessControl.stealthMoves.toList())
        assertAttempts("wireguard")
        assertEquals(0, HarnessControl.wireGuardStops)
        assertTheInterfaceWasNeverTouched()
        assertNothingEnded()
        assertEquals(WireGuardTransport.AUTO, registry().snapshot()!!.profile.wireGuardRequest!!.transport)
        assertNull(call("disconnect").await().error)
        // Stealth got through where WireGuard did not: this network blocks WireGuard. Stealth goes first, then
        // the stage that was never tried.
        peer.handshakes = setOf("wireguard", "amneziawg")
        peer.passes = setOf("amneziawg")
        assertNull(prepared().await().error)
        assertAttempts("wireguard", "stealth", "amneziawg")
    }

    /**
     * AmneziaWG has a handshake there too, and no data. Its interface leaves no way to Stealth: the next
     * connection starts with the path that got through, not with one that would freeze again.
     */
    @Test fun theNextConnectionStartsWithTheStealthThatGotAFrozenOneThrough() {
        val peer = freezeAutomatic("wireguard")
        peer.handshakes = setOf("wireguard", "amneziawg", "stealth")
        peer.passes = setOf("stealth")
        eventually("through Stealth") { sink.transports.contains("connecting:stealth") }
        eventually("proven") { published() == WIREGUARD_CONNECTED }
        assertNull(call("disconnect").await().error)
        assertNull(prepared().await().error)
        assertAttempts("wireguard", "stealth")
        assertEquals(WIREGUARD_CONNECTED, published())
        assertNull(call("disconnect").await().error)
    }

    /** A phone at rest asks for no data: without a probe, a candidate that gets through would not show it. */
    private fun assertEachStealthCandidateIsProbed() {
        freezeAutomatic("wireguard")
        eventually("through Stealth") { sink.transports.contains("connecting:stealth") }
        val probes = java.util.Collections.synchronizedList(mutableListOf(0))
        WireGuardController.current!!.beforeStealthSwitch = { probes += HarnessControl.tunnelProbes }
        everyPathInPlaceTried()
        assertEquals(5, probes.size)
        assertTrue("probes sent before the end of each window: $probes", probes.zipWithNext().all { (before, after) -> after > before })
        assertNull(call("disconnect").await().error)
    }

    @Test fun eachStealthCandidateOfAFrozenConnectionIsProbed() = assertEachStealthCandidateIsProbed()

    /** The bridge gives up on each change, that the engine worker still completes. */
    @Test fun eachStealthCandidateOpenedAfterItsCallExpiredIsProbed() {
        HarnessControl.stealthRestartsExpire = true
        assertEachStealthCandidateIsProbed()
    }

    /**
     * WireGuard's handshake gets through, its data does not, and Stealth is blocked: only AmneziaWG is left. It
     * needs another interface, and Android lets packets out of the VPN while one replaces the other: the
     * tunnel keeps its own, however long it takes, and the next connection starts with AmneziaWG.
     */
    @Test fun aFrozenAutomaticConnectionNeverReplacesItsInterface() {
        val peer = freezeAutomatic("wireguard")
        everyPathInPlaceTried()
        peer.passes = setOf("amneziawg")
        timeGoesOn(300)
        assertAttempts("wireguard")
        assertEquals(0, HarnessControl.wireGuardStops)
        assertTheInterfaceWasNeverTouched()
        assertEquals("connecting/wireguard/wireguard_recovering", published())
        // It still goes from one path of its engine to the other, and says which one it is on.
        HarnessControl.shownNotifications.last().let {
            assertTrue(it, it == "string#1 / string#16[WireGuard]" || it == "string#1 / string#16[Stealth]")
        }
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        assertNothingEnded()
        assertNull(call("disconnect").await().error)
        assertNull(HarnessControl.interfaceOwner)
        assertNull(prepared().await().error)
        assertAttempts("wireguard", "amneziawg")
        assertEquals("connected/amneziawg/null", settledEvents().last())
        // It works: the next one starts there too.
        assertNull(call("disconnect").await().error)
        assertNull(prepared().await().error)
        assertAttempts("wireguard", "amneziawg", "amneziawg")
        assertNull(call("disconnect").await().error)
    }

    /** Without Stealth, WireGuard is the only path of its interface. */
    @Test fun aFrozenWireGuardTunnelWithoutStealthLeavesAmneziaToTheNextConnection() {
        val peer = freezeAutomatic("wireguard", stealth = false)
        eventually("recovering") { published() == "connecting/wireguard/wireguard_recovering" }
        peer.passes = setOf("amneziawg")
        timeGoesOn(40)
        assertAttempts("wireguard")
        assertTheInterfaceWasNeverTouched()
        assertNull(call("disconnect").await().error)
        assertNull(prepared().await().error)
        assertAttempts("wireguard", "amneziawg")
        assertNull(call("disconnect").await().error)
    }

    /** The stage that was left freezes too: every one failed on this network, and nothing is remembered. */
    @Test fun theStageLeftToTheNextConnectionForgetsTheOthersWhenItFreezesToo() {
        val peer = freezeAutomatic("wireguard")
        everyPathInPlaceTried()
        assertNull(call("disconnect").await().error)
        peer.handshakes = setOf("wireguard", "amneziawg")
        HarnessControl.tunnelProbes = 0
        assertNull(prepared().await().error)
        assertAttempts("wireguard", "amneziawg")
        watchTheInterface()
        freezeTheInitialConnection()
        eventually("recovering") { settledEvents().last() == "connecting/amneziawg/wireguard_recovering" }
        timeGoesOn(24)
        assertAttempts("wireguard", "amneziawg")
        assertTheInterfaceWasNeverTouched()
        assertNull(call("disconnect").await().error)
        assertNull(prepared().await().error)
        assertAttempts("wireguard", "amneziawg", "wireguard")
        assertNull(call("disconnect").await().error)
        // The usual order again, and Stealth counts for no failure either: it comes before WireGuard, blocked since.
        HarnessControl.wireGuardConnect = { lastStage() == "amneziawg" }
        assertNull(prepared().await().error)
        assertAttempts("wireguard", "amneziawg", "wireguard", "wireguard", "amneziawg")
        assertNull(call("disconnect").await().error)
        HarnessControl.wireGuardConnect = { lastStage() == "stealth" }
        assertNull(prepared().await().error)
        assertAttempts("wireguard", "amneziawg", "wireguard", "wireguard", "amneziawg", "amneziawg", "stealth")
    }

    /** The same when the stage that was left has no answer at all: the connection tries the others, then forgets. */
    @Test fun theStageLeftToTheNextConnectionForgetsTheOthersWhenNothingAnswers() {
        val peer = freezeAutomatic("wireguard")
        everyPathInPlaceTried()
        assertNull(call("disconnect").await().error)
        peer.handshakes = emptySet()
        assertEquals("stealth_handshake_timeout", prepared().await().error)
        assertAttempts("wireguard", "amneziawg", "wireguard")
        peer.passes = setOf("wireguard")
        assertNull(prepared().await().error)
        assertAttempts("wireguard", "amneziawg", "wireguard", "wireguard")
    }

    /** The node was down, and answers again while Stealth has its turn: WireGuard is not blocked here, nor Stealth. */
    @Test fun aNodeThatAnswersAfterEveryPathWasTriedLeavesNothingRemembered() {
        val peer = freezeAutomatic("wireguard")
        everyPathInPlaceTried()
        whileTimeGoesOn("through Stealth again") { bridge.quickTileState().stealth }
        peer.passes = setOf("wireguard", "stealth", "amneziawg")
        eventually("proven") { published() == WIREGUARD_CONNECTED }
        assertEquals("stealth", stateRead()["transport"])
        assertAttempts("wireguard")
        assertTheInterfaceWasNeverTouched()
        assertNothingEnded()
        assertNull(call("disconnect").await().error)
        assertNull(prepared().await().error)
        assertAttempts("wireguard", "wireguard")
    }

    /** Another command, or another network, came before every path was tried: nothing is remembered. */
    @Test fun aFrozenConnectionThatANewerCommandFollowsRemembersNothing() {
        val peer = freezeAutomatic("wireguard")
        eventually("through Stealth") { bridge.quickTileState().stealth }
        assertNull(call("prepareTunnelRequest", mapOf("account_id" to ACCOUNT)).await().error)
        everyPathInPlaceTried()
        timeGoesOn(60)
        assertNull(call("disconnect").await().error)
        peer.passes = setOf("wireguard", "amneziawg")
        assertNull(prepared().await().error)
        assertAttempts("wireguard", "wireguard")
    }

    @Test fun aFrozenConnectionThatChangesNetworkRemembersNothing() {
        val peer = freezeAutomatic("wireguard")
        eventually("through Stealth") { bridge.quickTileState().stealth }
        moveToMobileData(peer)
        timeGoesOn(150)
        assertNull(call("disconnect").await().error)
        peer.passes = setOf("wireguard", "amneziawg")
        assertNull(prepared().await().error)
        assertAttempts("wireguard", "wireguard")
    }

    /** The Wi-Fi stays the default: another network that comes is enough, the paths were not tried on the same ones. */
    @Test fun aFrozenConnectionThatSeesAnotherNetworkComeRemembersNothing() {
        val peer = freezeAutomatic("wireguard")
        eventually("through Stealth") { bridge.quickTileState().stealth }
        cellularArrives()
        everyPathInPlaceTried()
        timeGoesOn(60)
        assertTheInterfaceWasNeverTouched()
        assertNull(call("disconnect").await().error)
        peer.passes = setOf("wireguard", "amneziawg")
        assertNull(prepared().await().error)
        assertAttempts("wireguard", "wireguard")
        assertNull(call("disconnect").await().error)
    }

    /** Cancelled while Stealth still had candidates: it ends at once, and nothing counts as blocked. */
    @Test fun aFrozenConnectionCancelledBeforeEveryPathWasTriedRemembersNothing() {
        val peer = freezeAutomatic("wireguard")
        eventually("through Stealth") { bridge.quickTileState().stealth }
        val asked = System.nanoTime()
        assertNull(call("disconnect").await().error)
        val took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - asked)
        assertTrue("$took ms", took < 2_000)
        assertEquals("idle/null/null", published())
        peer.passes = setOf("wireguard", "amneziawg")
        assertNull(prepared().await().error)
        assertAttempts("wireguard", "wireguard")
        assertNull(call("disconnect").await().error)
    }

    /** Asked for over the frozen tunnel, without a stop before: the next connection starts with the stage left too. */
    @Test fun aConnectionAskedOverAFrozenTunnelStartsWithTheStageThatWasLeft() {
        val peer = freezeAutomatic("wireguard")
        everyPathInPlaceTried()
        assertNull(call("prepareTunnelRequest", mapOf("account_id" to ACCOUNT)).await().error)
        assertTheInterfaceWasNeverTouched()
        peer.passes = setOf("amneziawg")
        assertNull(prepared().await().error)
        assertAttempts("wireguard", "amneziawg")
        assertEquals("connected/amneziawg/null", settledEvents().last())
        assertNull(call("disconnect").await().error)
    }

    /** What a session learned of a network leaves with it. */
    @Test fun theEndOfTheSessionForgetsWhatAFrozenConnectionLeft() {
        val peer = freezeAutomatic("wireguard")
        everyPathInPlaceTried()
        val ended = call("storageClearSession", mapOf("reason" to "voluntary")).await().value as Map<*, *>
        assertEquals(true, ended["session_cleared"])
        assertNull(call("storageWriteAccountSession", mapOf("account_id" to ACCOUNT, "payload" to SESSION)).await().error)
        prepareProfiles()
        peer.passes = setOf("wireguard", "amneziawg")
        assertNull(prepared().await().error)
        assertAttempts("wireguard", "wireguard")
        assertNull(call("disconnect").await().error)
    }

    /** Only a connection that froze at once says something of its network: this tunnel had worked there. */
    @Test fun aTunnelThatWorkedBeforeItsSilenceRemembersNothing() {
        val peer = healthyConnection("automatic", "wireguard")
        peer.passes = emptySet()
        repeat(4) { android.os.SystemClock.advancedMillis += 61_000L; Thread.sleep(1_500) }
        whileTimeGoesOn("back to the node") { HarnessControl.stealthReturnsToNode.isNotEmpty() }
        timeGoesOn(60)
        assertTheInterfaceWasNeverTouched()
        assertNull(call("disconnect").await().error)
        peer.passes = setOf("wireguard", "amneziawg")
        assertNull(prepared().await().error)
        assertAttempts("wireguard", "wireguard")
    }

    /** What the engine of an earlier tunnel reports late ends nothing of the one in place. */
    @Test fun aLateReportOfAnEarlierTunnelEndsNothing() {
        prepareProfiles()
        PeerTraffic(passes = setOf("wireguard"))
        assertNull(prepared().await().error)
        watchTheInterface()
        reportALateStop(WireGuardController.current!!)
        Thread.sleep(1_500)
        assertEquals(WIREGUARD_CONNECTED, published())
        assertTheInterfaceWasNeverTouched()
        assertNothingEnded()
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        assertNull(call("disconnect").await().error)
    }

    private fun reportALateStop(controller: WireGuardController) = WireGuardController::class.java
        .getDeclaredField("onUnexpectedTunnelDown").apply { isAccessible = true }
        .let { @Suppress("UNCHECKED_CAST") (it.get(controller) as () -> Unit)() }

    /** AmneziaWG won, then froze. WireGuard had no answer, and Stealth needs its engine: the next connection starts there. */
    @Test fun aFrozenAmneziaTunnelOfAutomaticLeavesStealthToTheNextConnection() {
        val peer = freezeAutomatic("amneziawg")
        eventually("recovering") { settledEvents().last() == "connecting/amneziawg/wireguard_recovering" }
        assertEquals("string#1 / string#16[AmneziaWG]", HarnessControl.shownNotifications.last())
        peer.handshakes = setOf("wireguard")
        peer.passes = setOf("stealth")
        timeGoesOn(150)
        assertAttempts("wireguard", "amneziawg")
        assertTrue(HarnessControl.stealthMoves.isEmpty())
        assertTheInterfaceWasNeverTouched()
        assertEquals("connecting/amneziawg/wireguard_recovering", settledEvents().last())
        assertNothingEnded()
        assertNull(call("disconnect").await().error)
        assertNull(prepared().await().error)
        assertEquals("stealth", stateRead()["transport"])
        assertAttempts("wireguard", "amneziawg", "stealth")
        assertNull(call("disconnect").await().error)
    }

    /** The network blocks WireGuard, as a connection of AmneziaWG has shown, then AmneziaWG too. */
    @Test fun anAmneziaTunnelThatFreezesWhereWireGuardIsBlockedLeavesItsTurnToStealth() {
        prepareProfiles()
        val peer = PeerTraffic(passes = setOf("amneziawg"))
        assertNull(prepared().await().error)
        assertNull(call("disconnect").await().error)
        peer.passes = emptySet()
        peer.handshakes = setOf("amneziawg")
        HarnessControl.tunnelProbes = 0
        assertNull(prepared().await().error)
        watchTheInterface()
        freezeTheInitialConnection()
        eventually("recovering") { settledEvents().last() == "connecting/amneziawg/wireguard_recovering" }
        timeGoesOn(24)
        assertTheInterfaceWasNeverTouched()
        assertNull(call("disconnect").await().error)
        peer.passes = setOf("stealth")
        assertNull(prepared().await().error)
        assertAttempts("wireguard", "amneziawg", "amneziawg", "stealth")
        assertNull(call("disconnect").await().error)
    }

    /** The AmneziaWG tunnel answers again: this network does not block it, and still blocks WireGuard. */
    @Test fun aFrozenAmneziaTunnelThatAnswersAgainIsNotRememberedAsBlocked() {
        val peer = freezeAutomatic("amneziawg")
        eventually("recovering") { settledEvents().last() == "connecting/amneziawg/wireguard_recovering" }
        timeGoesOn(24)
        peer.passes = setOf("amneziawg")
        whileTimeGoesOn("proven") { settledEvents().last() == "connected/amneziawg/null" }
        assertTheInterfaceWasNeverTouched()
        assertNull(call("disconnect").await().error)
        assertNull(prepared().await().error)
        assertAttempts("wireguard", "amneziawg", "amneziawg")
        assertNull(call("disconnect").await().error)
    }

    /** Neither has another stage left: every one failed on this network. */
    @Test fun aFrozenAmneziaTunnelWithoutStealthRemembersNothing() {
        val peer = freezeAutomatic("amneziawg", stealth = false)
        eventually("recovering") { settledEvents().last() == "connecting/amneziawg/wireguard_recovering" }
        timeGoesOn(24)
        assertTheInterfaceWasNeverTouched()
        assertNull(call("disconnect").await().error)
        peer.passes = setOf("wireguard", "amneziawg")
        assertNull(prepared().await().error)
        assertAttempts("wireguard", "amneziawg", "wireguard")
    }

    /** Stealth, the last stage, froze: its other candidates, then the node, in the same tunnel. */
    @Test fun aFrozenLastStageOfAutomaticRecoversInPlace() {
        HarnessControl.wireGuardStealthWinner = 3
        val peer = freezeAutomatic("stealth")
        whileTimeGoesOn("back to the node") { HarnessControl.stealthReturnsToNode.isNotEmpty() }
        assertEquals(List(4) { "next" }, HarnessControl.stealthRestarts.toList())
        eventually("shown without Stealth") { sink.transports.last() == "connecting:null" }
        peer.passes = setOf("wireguard")
        eventually("proven") { published() == WIREGUARD_CONNECTED }
        assertAttempts("wireguard", "amneziawg", "stealth")
        assertTheInterfaceWasNeverTouched()
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        assertNull(call("disconnect").await().error)
        // Every stage had failed on this network: none counts as blocked.
        assertNull(prepared().await().error)
        assertAttempts("wireguard", "amneziawg", "stealth", "wireguard")
    }

    @Test fun cancellingAFrozenAutomaticConnectionEndsIt() {
        freezeAutomatic("wireguard")
        everyPathInPlaceTried()
        val asked = System.nanoTime()
        assertNull(call("disconnect").await().error)
        val took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - asked)
        assertTrue("$took ms", took < 2_000)
        assertEquals("idle/null/null", published())
        assertNull(HarnessControl.interfaceOwner)
        timeGoesOn(24)
        assertAttempts("wireguard")
        assertEquals("idle/null/null", published())
    }

    @Test fun theLossOfTheHostEndsAFrozenConnection() {
        freezeAutomatic("wireguard")
        eventually("through Stealth") { bridge.quickTileState().stealth }
        HarnessMain.run { bridge.onVpnHostLost("tun_permission_revoked", bridge.captureHostLoss().first) }
        eventually("ended") { bridge.quickTileState().status == VpnStatus.ERROR && HarnessControl.interfaceOwner == null }
        timeGoesOn(60)
        assertAttempts("wireguard")
        assertEquals("error/wireguard/tun_permission_revoked", published())
    }

    /** A new command prepares itself without ending the tunnel: its recovery goes on, without another engine. */
    @Test fun aFrozenConnectionSurvivesACommandThatOnlyPreparesItself() {
        val peer = freezeAutomatic("wireguard")
        eventually("through Stealth") { bridge.quickTileState().stealth }
        assertNull(call("prepareTunnelRequest", mapOf("account_id" to ACCOUNT)).await().error)
        whileTimeGoesOn("back to the node") { HarnessControl.stealthReturnsToNode.isNotEmpty() }
        timeGoesOn(60)
        assertAttempts("wireguard")
        assertTheInterfaceWasNeverTouched()
        peer.passes = setOf("wireguard", "stealth")
        eventually("proven") { published() == WIREGUARD_CONNECTED }
        assertNothingEnded()
        assertNull(call("disconnect").await().error)
    }

    /** The session or the profile of the command is gone: no engine starts, and none is stopped either. */
    @Test fun aFrozenTunnelWhoseCredentialsAreGoneKeepsItsInterface() {
        val peer = freezeAutomatic("wireguard")
        eventually("through Stealth") { bridge.quickTileState().stealth }
        SecureKeystoreStore.put(SecureStorageKeyPolicy.accountSession(ACCOUNT),
            """{"access_token":"host-test-token","expires_at":"2001-01-01T00:00:00Z"}""")
        timeGoesOn(150)
        assertAttempts("wireguard")
        assertTheInterfaceWasNeverTouched()
        assertEquals("connecting/wireguard/wireguard_recovering", published())
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        peer.passes = setOf("wireguard", "stealth")
        eventually("proven") { published() == WIREGUARD_CONNECTED }
        assertNothingEnded()
    }

    /** Its entries have expired: nothing is taken down, and it still says that it is Stealth. */
    @Test fun aFrozenStealthConnectionWithoutUsableEntriesSaysThatItIsStalled() {
        prepareProfiles()
        val peer = PeerTraffic(handshakes = setOf("stealth"))
        assertNull(prepared("stealth").await().error)
        watchTheInterface()
        SecureKeystoreStore.put(SecureStorageKeyPolicy.stealthEntries(ACCOUNT), "{}")
        freezeTheInitialConnection()
        whileTimeGoesOn("stalled") { published() == STEALTH_STALLED }
        timeGoesOn(40)
        assertEquals(STEALTH_STALLED, published())
        assertEquals("stealth", stateRead()["transport"])
        assertAttempts("stealth")
        assertTheInterfaceWasNeverTouched()
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        // The outbound in place may still come back.
        peer.passes = setOf("stealth")
        eventually("proven") { published() == WIREGUARD_CONNECTED }
        assertNull(call("disconnect").await().error)
    }

    /**
     * A connection refused before it stops the tunnel in place: that tunnel still holds the traffic and
     * keeps its resume record. The error shown is that of the connection, as for any other tunnel.
     */
    @Test fun aConnectionRefusedDuringARecoveryLeavesTheInterfaceInPlace() {
        val peer = freezeAutomatic("wireguard")
        eventually("through Stealth") { bridge.quickTileState().stealth }
        val entries = SecureKeystoreStore.raw(SecureStorageKeyPolicy.stealthEntries(ACCOUNT))!!
        SecureKeystoreStore.put(SecureStorageKeyPolicy.stealthEntries(ACCOUNT), "{}")
        assertEquals("stealth_entries_unavailable", prepared("stealth").await().error)
        SecureKeystoreStore.put(SecureStorageKeyPolicy.stealthEntries(ACCOUNT), entries)
        timeGoesOn(24)
        assertEquals("error/wireguard/stealth_entries_unavailable", published())
        assertFalse(HarnessControl.notifications.toString(), HarnessControl.notifications.any { it.endsWith("action=true)") })
        assertAttempts("wireguard")
        assertTheInterfaceWasNeverTouched()
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        peer.passes = setOf("stealth")
        assertNull(prepared("stealth").await().error)
        assertEquals(WIREGUARD_CONNECTED, published())
        assertAttempts("wireguard", "stealth")
        assertNull(call("disconnect").await().error)
        assertNull(HarnessControl.interfaceOwner)
    }

    /** The connection froze on the Wi-Fi: once elsewhere, its tunnel still has both paths of its engine. */
    @Test fun aFrozenConnectionThatChangesNetworkKeepsItsEngine() {
        val peer = freezeAutomatic("wireguard")
        eventually("through Stealth") { bridge.quickTileState().stealth }
        moveToMobileData(peer)
        timeGoesOn(150)
        assertAttempts("wireguard")
        assertTheInterfaceWasNeverTouched()
        peer.passes = setOf("wireguard", "stealth")
        whileTimeGoesOn("proven", 90) { published() == WIREGUARD_CONNECTED }
        assertNothingEnded()
        assertNull(call("disconnect").await().error)
        // Nothing was learned about a network that the connection had left.
        assertNull(prepared().await().error)
        assertAttempts("wireguard", "wireguard")
    }

    /** Handshakes get through everywhere, and data nowhere: never « connected » again, never a loop. */
    @Test fun automaticOnANetworkThatOnlyLetsHandshakesThroughNeverSaysConnectedAgain() {
        val peer = freezeAutomatic("wireguard")
        peer.handshakes = setOf("wireguard", "amneziawg", "stealth")
        timeGoesOn(300)
        assertEquals(1, settledEvents().count { it.startsWith("connected/") })
        assertAttempts("wireguard")
        assertTheInterfaceWasNeverTouched()
        assertNothingEnded()
        assertNull(call("disconnect").await().error)
    }

    /** The host as Android starts it for the permanent VPN, on a path that freezes at once. */
    private fun systemStartThatFreezes() {
        SharedVpnHost.flags = true to false
        systemStart()
        settleSystemJob()
        assertEquals(WIREGUARD_CONNECTED, published())
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        freezeTheInitialConnection()
        eventually("recovering") { published() == "connecting/wireguard/wireguard_recovering" }
        Thread.sleep(1_500)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
    }

    private fun assertTheNextSystemStartConnects() {
        HarnessControl.wireGuardConnect = { true }
        val connects = HarnessControl.wireGuardConnects
        processDeath()
        SharedVpnHost.flags = true to false
        systemStart()
        settleSystemJob()
        assertEquals(connects + 1, HarnessControl.wireGuardConnects)
        assertEquals(WIREGUARD_CONNECTED, published())
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
    }

    @Test fun aFreezeAfterASystemStartKeepsTheResumeOfAManualProtocol() {
        signIn(); storeTileProfile(); armResume()
        PeerTraffic(handshakes = setOf("wireguard"))
        systemStartThatFreezes()
        assertTrue(HarnessControl.wireGuardUp)
        assertTheNextSystemStartConnects()
    }

    @Test fun aFreezeAfterASystemStartKeepsTheResumeOfAutomatic() {
        prepareProfiles()
        val peer = PeerTraffic(passes = setOf("wireguard"))
        assertNull(prepared().await().error)
        processDeath()
        HarnessControl.tunnelProbes = 0
        peer.passes = emptySet()
        peer.handshakes = setOf("wireguard")
        systemStartThatFreezes()
        everyPathInPlaceTried()
        timeGoesOn(24)
        assertAttempts("wireguard", "wireguard")
        assertEquals("engine", HarnessControl.interfaceOwner)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        assertTheNextSystemStartConnects()
    }

    /** No engine could start any more, nor stop: a frozen tunnel asks for neither, and never ends on its own. */
    @Test fun aFrozenTunnelIsNeverStoppedToTryAnotherEngine() {
        prepareProfiles(stealth = false)
        PeerTraffic(handshakes = setOf("wireguard"))
        assertNull(prepared().await().error)
        watchTheInterface()
        HarnessControl.wireGuardConnect = { throw VpnNativeException("wireguard_start_failed") }
        HarnessControl.wireGuardStopResult = false
        try {
            freezeTheInitialConnection()
            eventually("recovering") { published() == "connecting/wireguard/wireguard_recovering" }
            timeGoesOn(90)
            assertAttempts("wireguard")
            assertEquals(0, HarnessControl.wireGuardStops)
            assertTheInterfaceWasNeverTouched()
            assertEquals("connecting/wireguard/wireguard_recovering", published())
            assertEquals("string#1 / string#16[WireGuard]", HarnessControl.shownNotifications.last())
            assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
            assertNothingEnded()
        } finally {
            HarnessControl.wireGuardStopResult = true
            assertNull(call("disconnect").await().error)
        }
        assertNull(HarnessControl.interfaceOwner)
    }

    /** Which stage the engine was last asked for, as [assertAttempts] names it. */
    private fun lastStage() = HarnessControl.wireGuardRequests.last().let {
        if (it.amnezia != null) "amneziawg" else if (it.transport == WireGuardTransport.STEALTH) "stealth" else "wireguard"
    }

    @Test fun automaticStartsAgainWithWireGuardAfterEveryStageFailed() {
        prepareProfiles()
        HarnessControl.wireGuardConnect = { false }
        assertEquals("stealth_handshake_timeout", prepared().await().error)
        // The node, or the network behind it, is back: Android saw no change.
        HarnessControl.wireGuardConnect = { true }
        assertNull(prepared().await().error)
        assertAttempts("wireguard", "amneziawg", "stealth", "wireguard")
        assertEquals("wireguard", stateRead()["protocol"])
        assertNull(stateRead()["transport"])
    }

    @Test fun automaticTriesTheStagesItSkippedBeforeItFails() {
        prepareProfiles()
        HarnessControl.wireGuardConnect = { lastStage() == "stealth" }
        assertNull(prepared().await().error)
        assertNull(call("disconnect").await().error)
        // The network now refuses the only stage it let through.
        HarnessControl.wireGuardConnect = { lastStage() == "wireguard" }
        assertNull(prepared().await().error)
        assertAttempts("wireguard", "amneziawg", "stealth", "stealth", "wireguard")
        assertNull(call("disconnect").await().error)
        // WireGuard is no longer skipped.
        assertNull(prepared().await().error)
        assertAttempts("wireguard", "amneziawg", "stealth", "stealth", "wireguard", "wireguard")
    }

    /** A tunnel past its initial observation, with traffic both ways. */
    private fun healthyConnection(preference: String, path: String): PeerTraffic {
        prepareProfiles()
        val peer = PeerTraffic(passes = setOf(path))
        assertNull(prepared(preference).await().error)
        eventually("end of the initial observation", seconds = 15) { bridgeField("initialConnection") == null }
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
        watchTheInterface()
        return peer
    }

    private fun networkCallbacks() =
        (context.services[ConnectivityManager::class.java] as ConnectivityManager).callbacks.toList()

    private fun cellularArrives() {
        ConnectivityManager.change { physicalNetworks += cellular; if (physical !in physicalNetworks) defaultNetwork = cellular }
        networkCallbacks().forEach { it.onCapabilitiesChanged(ConnectivityManager.cellular, NetworkCapabilities()) }
    }

    private fun wiFiLeaves() {
        ConnectivityManager.change {
            physicalNetworks -= physical
            defaultNetwork = cellular.takeIf { it in physicalNetworks }
        }
        networkCallbacks().forEach { it.onLost(ConnectivityManager.physical) }
    }

    /** Wi-Fi lost while mobile data was already on: no moment without a network. */
    private fun leaveWiFiForActiveMobileData() {
        cellularArrives()
        Thread.sleep(1_200)
        wiFiLeaves()
    }

    /** The mobile network answers nothing, or only the [handshakes] of the tunnel. */
    private fun assertMuteMobileDataIsSeen(preference: String, path: String, connected: String, handshakes: Boolean = false) {
        val peer = healthyConnection(preference, path)
        peer.passes = emptySet()
        if (handshakes) peer.handshakes = setOf(path)
        val probes = HarnessControl.tunnelProbes
        leaveWiFiForActiveMobileData()
        eventually("a proof asked for") { HarnessControl.tunnelProbes > probes }
        Thread.sleep(3_500)
        // Not before the whole window: a slow path is still a path.
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
        android.os.SystemClock.advancedMillis += 15_000L
        eventually("recovering") { bridge.quickTileState().messageCode == "wireguard_recovering" }
        val recovering = settledEvents().size
        timeGoesOn(40)
        assertEquals(emptyList<String>(), settledEvents().drop(recovering).filter { it.startsWith("connected/") })
        peer.passes = setOf(path)
        whileTimeGoesOn("proven again") { settledEvents().last() == connected }
        assertEquals(1, HarnessControl.wireGuardConnects)
        assertEquals(0, HarnessControl.wireGuardStops)
        assertTheInterfaceWasNeverTouched()
        assertNothingEnded()
        assertNull(call("disconnect").await().error)
    }

    @Test fun wireGuardOnMuteMobileDataNoLongerSaysConnected() =
        assertMuteMobileDataIsSeen("wireguard", "wireguard", "connected/wireguard/null")

    @Test fun amneziaOnMuteMobileDataNoLongerSaysConnected() =
        assertMuteMobileDataIsSeen("amneziawg", "amneziawg", "connected/amneziawg/null")

    @Test fun automaticOnMuteMobileDataNoLongerSaysConnected() =
        assertMuteMobileDataIsSeen("automatic", "wireguard", "connected/wireguard/null")

    @Test fun mobileDataThatOnlyLetsHandshakesThroughNoLongerSaysConnected() =
        assertMuteMobileDataIsSeen("wireguard", "wireguard", "connected/wireguard/null", handshakes = true)

    @Test fun mobileDataThatAnswersKeepsTheTunnelConnected() {
        healthyConnection("wireguard", "wireguard")
        val probes = HarnessControl.tunnelProbes
        val before = settledEvents().size
        leaveWiFiForActiveMobileData()
        eventually("a proof asked for") { HarnessControl.tunnelProbes > probes }
        Thread.sleep(3_000)
        val asked = HarnessControl.tunnelProbes
        android.os.SystemClock.advancedMillis += 30_000L
        Thread.sleep(2_500)
        assertEquals("once proven, nothing more is sent", asked, HarnessControl.tunnelProbes)
        assertEquals(WIREGUARD_CONNECTED, published())
        assertEquals(emptyList<String>(), settledEvents().drop(before).filterNot { it == WIREGUARD_CONNECTED })
        assertAttempts("wireguard")
    }

    /** Without any change of network: the node stops, or a filter starts. */
    @Test fun aPeerSilentForMinutesNoLongerSaysConnected() {
        val peer = healthyConnection("wireguard", "wireguard")
        peer.passes = emptySet()
        android.os.SystemClock.advancedMillis += 61_000L
        Thread.sleep(2_500)
        // A minute without any answer is ordinary for an idle tunnel.
        assertEquals(WIREGUARD_CONNECTED, published())
        val probes = HarnessControl.tunnelProbes
        repeat(3) { android.os.SystemClock.advancedMillis += 61_000L; Thread.sleep(1_500) }
        eventually("a proof asked for") { HarnessControl.tunnelProbes > probes }
        assertEquals(WIREGUARD_CONNECTED, published())
        Thread.sleep(3_500)
        android.os.SystemClock.advancedMillis += 15_000L
        eventually("recovering") { published() == "connecting/wireguard/wireguard_recovering" }
        peer.passes = setOf("wireguard")
        eventually("proven again") { published() == WIREGUARD_CONNECTED }
        assertAttempts("wireguard")
    }

    /** The network of the tunnel is lost, and another one comes, that lets only [passes] through. */
    private fun moveToMobileData(peer: PeerTraffic, vararg passes: String) {
        peer.passes = passes.toSet()
        wiFiLeaves()
        eventually("waiting for a network") { bridge.quickTileState().messageCode == "wireguard_waiting_network" }
        cellularArrives()
        eventually("recovering") { bridge.quickTileState().messageCode == "wireguard_recovering" }
    }

    @Test fun automaticReachesStealthOnANetworkThatBlocksWireGuard() {
        val peer = healthyConnection("automatic", "wireguard")
        moveToMobileData(peer, "stealth")
        Thread.sleep(3_500)
        assertTrue("the path in place has its whole window", HarnessControl.stealthMoves.isEmpty())
        whileTimeGoesOn("through Stealth") { bridge.quickTileState().stealth }
        // Its proof takes two readings of one candidate: simulated time stops, or a busy machine skips them.
        eventually("proven") { published() == WIREGUARD_CONNECTED }
        assertEquals("stealth", stateRead()["transport"])
        assertEquals("connected:stealth", sink.transports.last())
        assertAttempts("wireguard")
        assertEquals(0, HarnessControl.wireGuardStops)
        assertTheInterfaceWasNeverTouched()
        assertEquals(WireGuardTransport.AUTO, registry().snapshot()!!.profile.wireGuardRequest!!.transport)
        assertNothingEnded()
        assertNull(call("disconnect").await().error)
        assertNull(HarnessControl.interfaceOwner)
        // It had worked elsewhere, and nothing was learned about this network.
        peer.passes = setOf("wireguard")
        assertNull(prepared().await().error)
        assertAttempts("wireguard", "wireguard")
    }

    @Test fun automaticLeavesStealthOnceEachCandidateHadItsTurn() {
        val peer = healthyConnection("automatic", "stealth")
        moveToMobileData(peer, "wireguard")
        whileTimeGoesOn("proven") { published() == WIREGUARD_CONNECTED }
        assertEquals(listOf("restart", "next", "next", "next"), HarnessControl.stealthRestarts.take(4))
        assertNull(stateRead()["transport"])
        assertAttempts("wireguard", "amneziawg", "stealth")
        assertTheInterfaceWasNeverTouched()
        assertNull(call("disconnect").await().error)
    }

    /**
     * No path answers for ten minutes, as when the node stops: both paths have their turn, less and
     * less often, and the interface never moves. AmneziaWG alone would get through: another connection
     * reaches it, never this tunnel on its own.
     */
    @Test fun aTunnelOfAutomaticThatWorkedNeverReplacesItsInterface() {
        val peer = healthyConnection("automatic", "wireguard")
        moveToMobileData(peer, "amneziawg")
        timeGoesOn(150)
        val early = HarnessControl.stealthMoves.size
        assertTrue("$early moves", early in 2..3)
        timeGoesOn(300)
        val later = HarnessControl.stealthMoves.size - early
        assertTrue("$later moves in twice that time", later in 1..4)
        assertAttempts("wireguard")
        assertTheInterfaceWasNeverTouched()
        assertEquals("connecting/wireguard/wireguard_recovering", published())
        // Back on a network that answers: its first window is enough, whatever the pauses had become.
        peer.passes = setOf("wireguard")
        whileTimeGoesOn("proven", 90) { published() == WIREGUARD_CONNECTED }
        assertNothingEnded()
        assertNull(call("disconnect").await().error)
    }

    @Test fun aConnectedAmneziaTunnelOfAutomaticStaysOnItsEngine() {
        val peer = healthyConnection("automatic", "amneziawg")
        moveToMobileData(peer, "stealth")
        timeGoesOn(150)
        assertEquals("connecting/amneziawg/wireguard_recovering", settledEvents().last())
        assertAttempts("wireguard", "amneziawg")
        assertTrue(HarnessControl.stealthMoves.isEmpty())
        assertTheInterfaceWasNeverTouched()
        assertNull(call("disconnect").await().error)
        assertNull(prepared().await().error)
        assertEquals("stealth", stateRead()["transport"])
        assertNull(call("disconnect").await().error)
    }

    /**
     * The node stops for a few minutes, on the network where it had answered: no other engine is started,
     * and when it answers while Stealth has its turn, WireGuard does not count as blocked here.
     */
    @Test fun anOutageOfTheNodeNeitherReplacesTheEngineNorBlocksAStage() {
        val peer = healthyConnection("automatic", "wireguard")
        peer.passes = setOf("amneziawg")
        repeat(4) { android.os.SystemClock.advancedMillis += 61_000L; Thread.sleep(1_500) }
        whileTimeGoesOn("back to the node") { HarnessControl.stealthReturnsToNode.isNotEmpty() }
        whileTimeGoesOn("through Stealth again") { bridge.quickTileState().stealth }
        assertAttempts("wireguard")
        assertTheInterfaceWasNeverTouched()
        peer.passes = setOf("wireguard", "amneziawg", "stealth")
        eventually("proven") { published() == WIREGUARD_CONNECTED }
        assertEquals("stealth", stateRead()["transport"])
        assertNull(call("disconnect").await().error)
        assertNull(prepared().await().error)
        assertAttempts("wireguard", "wireguard")
    }

    /** The bridge gives up on the move, that the engine worker still completes: the tunnel is followed as it is. */
    @Test fun aMoveToStealthThatExpiredYetCompletedIsPublishedAsStealth() {
        val peer = healthyConnection("automatic", "wireguard")
        HarnessControl.stealthMoveExpires = true
        moveToMobileData(peer, "stealth")
        whileTimeGoesOn("the call expired") { !HarnessControl.stealthMoveExpires }
        // Before another move is due: what is in place says it.
        eventually("proven") { published() == WIREGUARD_CONNECTED }
        eventsUpTo(WIREGUARD_CONNECTED)
        assertEquals("connected:stealth", sink.transports.last())
        assertEquals(1, HarnessControl.stealthMoves.size)
        assertAttempts("wireguard")
        assertNull(call("disconnect").await().error)
    }

    /** The stealth engine does not start: it had its turn, and the next connection starts with AmneziaWG. */
    @Test fun aStealthEngineThatDoesNotStartLeavesItsTurnToAmnezia() {
        HarnessControl.stealthMoveFailure = "stealth_engine_unavailable"
        val peer = freezeAutomatic("wireguard")
        peer.passes = setOf("amneziawg")
        timeGoesOn(60)
        assertAttempts("wireguard")
        assertTheInterfaceWasNeverTouched()
        assertNothingEnded()
        assertNull(call("disconnect").await().error)
        assertNull(prepared().await().error)
        assertAttempts("wireguard", "amneziawg")
        assertNull(call("disconnect").await().error)
    }

    @Test fun aManualProtocolNeverChangesOnANetworkThatBlocksIt() {
        val peer = healthyConnection("wireguard", "wireguard")
        moveToMobileData(peer, "amneziawg", "stealth")
        timeGoesOn(90)
        assertEquals("connecting/wireguard/wireguard_recovering", published())
        assertAttempts("wireguard")
        assertTrue(HarnessControl.stealthMoves.isEmpty())
        assertTheInterfaceWasNeverTouched()
        assertNull(call("disconnect").await().error)
    }

    /** A healthy peer whose answer is only read after the device slept: sleep is no silence. */
    private fun assertSleepIsNotAFreeze(preference: String) {
        prepareProfiles()
        val reads = java.util.concurrent.atomic.AtomicInteger()
        HarnessControl.wireGuardBaseline = TunnelStatistics(receivedBytes = 92, sentBytes = 180)
        HarnessControl.wireGuardStatistics = {
            when (val read = reads.incrementAndGet()) {
                1 -> TunnelStatistics(receivedBytes = 92, sentBytes = 180)
                2 -> {
                    android.os.SystemClock.deepSleepNanos += TimeUnit.MINUTES.toNanos(10)
                    TunnelStatistics(receivedBytes = 92, sentBytes = 328)
                }
                else -> TunnelStatistics(receivedBytes = 92L + 100L * read, sentBytes = 328L + 100L * read)
            }
        }
        try {
            assertNull(prepared(preference).await().error)
            eventually("end of the initial observation", seconds = 20) { bridgeField("initialConnection") == null }
            Thread.sleep(500)
            assertTrue("observed past the sleep: ${reads.get()} readings", reads.get() >= 5)
            assertEquals(WIREGUARD_CONNECTED, published())
            assertAttempts("wireguard")
            assertEquals(0, HarnessControl.wireGuardStops)
        } finally { android.os.SystemClock.deepSleepNanos = 0L }
    }

    @Test fun aSleepDuringTheInitialObservationIsNoFreezeOfAManualProtocol() = assertSleepIsNotAFreeze("wireguard")

    @Test fun aSleepDuringTheInitialObservationIsNoFreezeOfAutomatic() = assertSleepIsNotAFreeze("automatic")

    // A09-services-01: an active tile is refreshed only when asked; clearing
    // its profile without a state publication must ask for that refresh.
    @Test fun clearingTheTileProfileRefreshesTheActiveTile() {
        signIn()
        storeTileProfile()
        val profilePresentAtRefresh = Collections.synchronizedList(mutableListOf<Boolean>())
        TileService.onListeningRequest = {
            profilePresentAtRefresh += SecureKeystoreStore.raw(SecureStorageKeyPolicy.quickTileProfile()) != null
        }
        assertNull(call("clearAccountIdentity", mapOf("account_id" to ACCOUNT, "expected_device_id" to DEVICE)).await().error)
        assertNull(SecureKeystoreStore.raw(SecureStorageKeyPolicy.quickTileProfile()))
        assertEquals("no tile refresh after the profile was cleared", false, profilePresentAtRefresh.lastOrNull())
    }

    @Test fun clearingTheOpenVpnTileProfileRefreshesTheActiveTile() {
        signIn()
        SecureKeystoreStore.put(SecureStorageKeyPolicy.quickTileProfile(),
            QuickTileProfile(VpnProtocol.OPENVPN, ACCOUNT, DEVICE, "location-2", "Lyon").encode())
        val profilePresentAtRefresh = Collections.synchronizedList(mutableListOf<Boolean>())
        TileService.onListeningRequest = {
            profilePresentAtRefresh += SecureKeystoreStore.raw(SecureStorageKeyPolicy.quickTileProfile()) != null
        }
        assertNull(clearOpenVpnIdentity(openVpnIdentityUse()).await().error)
        assertNull(SecureKeystoreStore.raw(SecureStorageKeyPolicy.quickTileProfile()))
        assertEquals(false, profilePresentAtRefresh.lastOrNull())
        assertEquals(1, HarnessControl.openVpnIdentityClears)
    }

    // Flutter clears the local OpenVPN keys once the server has revoked their profile, to free the
    // location for WireGuard. The answer can take its time: the user cancels and connects again, and
    // the cleanup of the first attempt then stopped the new OpenVPN tunnel, or took its resume record
    // from the new WireGuard tunnel. The cleanup is bound to the keys as they were at that request.
    @Test fun aLateOpenVpnCleanupLeavesTheTunnelConnectedSinceAlone() {
        signIn()
        val revoked = openVpnIdentityUse()
        connectOpenVpn()
        val record = SecureKeystoreStore.raw(SecureStorageKeyPolicy.systemVpnResume())
        assertNull(clearOpenVpnIdentity(revoked).await().error)
        assertTrue(engine().isConnected())
        assertEquals(OPENVPN_CONNECTED, published())
        assertEquals(record, SecureKeystoreStore.raw(SecureStorageKeyPolicy.systemVpnResume()))
        assertEquals("ready" to null, shownResume())
        assertNotNull("its tile profile", SecureKeystoreStore.raw(SecureStorageKeyPolicy.quickTileProfile()))
        assertEquals("the keys in use were removed", 0, HarnessControl.openVpnIdentityClears)
        // Its recovery is untouched too.
        loseNetwork()
        eventually("reconnected") { HarnessControl.openVpnReconnects == 1 && published() == OPENVPN_CONNECTED }
    }

    // The same while the new connection still prepares its keys: they are not taken from under it.
    @Test fun aLateOpenVpnCleanupLeavesTheKeysPreparedSinceAlone() {
        signIn()
        val revoked = openVpnIdentityUse()
        assertNull(call("getOrCreateOpenVpnCsr", mapOf("account_id" to ACCOUNT, "device_id" to DEVICE, "renewal" to true)).await().error)
        assertNull(clearOpenVpnIdentity(revoked).await().error)
        assertEquals(0, HarnessControl.openVpnIdentityClears)
    }

    // A WireGuard tunnel connected since, or still connecting, uses none of the revoked keys: they are
    // removed, and nothing of that tunnel changes.
    @Test fun anOpenVpnCleanupNeverTouchesAWireGuardTunnelOrItsResume() {
        signIn()
        val revoked = openVpnIdentityUse()
        val handshake = Gate("WireGuard handshake").also { HarnessControl.wireGuardConnectGate = it }
        val connect = call("connectWireGuard", wireGuardArguments())
        val clear: ResultProbe
        try {
            handshake.awaitReached()
            clear = clearOpenVpnIdentity(revoked)
            HarnessMain.drain()
        } finally { handshake.open() }
        assertNull("the connection was cancelled", connect.await().error)
        assertNull(clear.await().error)
        assertEquals(1, HarnessControl.openVpnIdentityClears)
        assertEquals(WIREGUARD_CONNECTED, published())
        assertEquals(0, HarnessControl.wireGuardStops)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()?.status)
        assertEquals("ready" to null, shownResume())
        assertNotNull("its tile profile", SecureKeystoreStore.raw(SecureStorageKeyPolicy.quickTileProfile()))
    }

    // The witness: nothing used the keys since, the revoked profile leaves with all that names it.
    @Test fun anOpenVpnCleanupOfTheKeysStillInUseStopsTheirTunnel() {
        connectOpenVpn()
        assertNull(clearOpenVpnIdentity(openVpnIdentityUse()).await().error)
        assertFalse(engine().isConnected())
        assertEquals("idle/null/null", published())
        assertNull(registry().snapshot())
        assertNull(SecureKeystoreStore.raw(SecureStorageKeyPolicy.quickTileProfile()))
        assertEquals(1, HarnessControl.openVpnIdentityClears)
        assertEquals("invalid_arguments",
            call("clearOpenVpnIdentity", mapOf("account_id" to ACCOUNT, "device_id" to DEVICE)).await().error)
    }

    private fun openVpnIdentityUse(): Any = call("getOpenVpnIdentityUse").await().value!!
    private fun clearOpenVpnIdentity(use: Any): ResultProbe =
        call("clearOpenVpnIdentity", mapOf("account_id" to ACCOUNT, "device_id" to DEVICE, "identity_use" to use))

    // A11-03: outside a session, "open the app first" must open the app; local
    // refusals open it without publishing a global ERROR state.
    @Test fun signedOutTileClickOpensTheApplication() {
        signIn()
        storeTileProfile()
        assertNotNull(call("storageClearSession", mapOf("session_expired" to false)).await().value)
        val eventsBefore = settledEvents()
        val service = VpnQuickTileService()
        HarnessMain.run { service.onClick() }
        eventually("application opened") { TileService.launches.isNotEmpty() }
        assertEquals(listOf("pending:launch:com.fuzevpn.android"), TileService.launches.toList())
        assertEquals(eventsBefore, settledEvents())
    }

    @Test fun localTileRefusalOpensTheApplicationWithoutAGlobalError() {
        signIn()
        val eventsBefore = settledEvents()
        val notificationsBefore = HarnessControl.notifications.toList()
        val service = VpnQuickTileService()
        HarnessMain.run { service.onClick() }
        eventually("application opened") { TileService.launches.isNotEmpty() }
        assertEquals(listOf("pending:launch:com.fuzevpn.android"), TileService.launches.toList())
        assertEquals(eventsBefore, settledEvents())
        assertEquals(notificationsBefore, HarnessControl.notifications.toList())
        assertEquals(VpnStatus.IDLE, bridge.quickTileState().status)
        // QT-REVOKE-OVPN-01 precondition: VpnService.prepare would revoke another app's VPN.
        assertEquals(0, VpnService.prepareCalls.get())
    }

    @Test fun tileEngineFailureStillPublishesItsError() {
        signIn()
        storeTileProfile()
        HarnessControl.wireGuardConnect = { false }
        await(clickTile(), "tile callback")
        HarnessMain.drain()
        assertEquals(VpnStatus.ERROR, bridge.quickTileState().status)
        assertEquals("wireguard_handshake_timeout", bridge.quickTileState().messageCode)
        assertTrue(HarnessControl.notifications.contains("startProtocol(WIREGUARD,ERROR,reconnecting=false,action=true)"))
    }

    // C2-R-gles-d-ex-cution-Android-12--03: the settings branch must use the
    // tile's own launcher (BAL) and tolerate a missing settings activity.
    @Test fun tileSettingsBranchUsesTheTileLauncher() {
        retainedEngineAfterStopTimeout()
        SharedVpnHost.flags = true to false
        val service = VpnQuickTileService()
        HarnessMain.run { service.onClick() }
        HarnessMain.drain()
        assertEquals(listOf("pending:android.settings.VPN_SETTINGS"), TileService.launches.toList())
        assertTrue(context.startedActivities.none { it.action == "android.settings.VPN_SETTINGS" })
    }

    @Test fun missingVpnSettingsActivityDoesNotCrashTheTile() {
        retainedEngineAfterStopTimeout()
        SharedVpnHost.flags = true to false
        context.missingActivity = "android.settings.VPN_SETTINGS"
        TileService.missingLaunch = "android.settings.VPN_SETTINGS"
        val service = VpnQuickTileService()
        try { HarnessMain.run { service.onClick() } }
        catch (error: ExecutionException) { throw AssertionError("tile click threw", error.cause) }
        HarnessMain.drain()
        assertTrue(TileService.launches.isEmpty())
    }

    // H-E22-N01-01 (with A08-vpn-bridge-01): a refused system resume must not
    // stop, block or overwrite an explicit tile connection queued behind it.
    private fun refusedSystemStartLeavesQueuedTileConnected(refusal: String) {
        signIn()
        storeTileProfile()
        armResume()
        if (refusal == "blocked") registry().block("tunnel_disconnected")
        val tileReads = Gate("tile identity")
        HarnessControl.identityGate = tileReads
        val tile = clickTile()
        tileReads.awaitReached()
        val systemHoldsMutex = Gate("system resume read")
        HarnessControl.resumeReadGate = systemHoldsMutex
        systemStart()
        systemHoldsMutex.awaitReached()
        tileReads.open()
        Thread.sleep(300) // the tile worker is now queued on the transition mutex
        if (refusal == "identity") HarnessControl.identityFailure = "secure_storage_read_failed"
        systemHoldsMutex.open()
        await(tile, "tile callback")
        settleSystemJob()
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
        assertEquals(VpnProtocol.WIREGUARD, bridge.quickTileState().protocol)
        assertEquals("the refused system job stopped the explicit tunnel", 0, HarnessControl.wireGuardStops)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()?.status)
        assertEquals(listOf<String?>(null), tileCallbacks.toList())
        val events = settledEvents()
        val connected = events.indexOfLast { it.startsWith("connected/") }
        assertTrue(events.toString(), connected >= 0 && events.drop(connected + 1).none { it.startsWith("error/") || it.startsWith("idle/") })
    }
    @Test fun blockedSystemResumeDoesNotStopTheQueuedTile() = refusedSystemStartLeavesQueuedTileConnected("blocked")
    @Test fun identityFailureOfSystemResumeDoesNotStopTheQueuedTile() = refusedSystemStartLeavesQueuedTileConnected("identity")

    @Test fun refusedSystemStartFinishedFirstStillReportsAndTheTileConnects() {
        signIn()
        storeTileProfile()
        armResume()
        registry().block("tunnel_disconnected")
        val tileReads = Gate("tile identity")
        HarnessControl.identityGate = tileReads
        val tile = clickTile()
        tileReads.awaitReached()
        systemStart()
        settleSystemJob()
        assertEquals(VpnStatus.ERROR, bridge.quickTileState().status)
        tileReads.open()
        await(tile, "tile callback")
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
        assertEquals(0, HarnessControl.wireGuardStops)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()?.status)
    }

    // H-E22-N01-02: an older tile click is attempted once the newer admitted
    // system resume has failed and no longer owns the engine. A definitive failure:
    // a handshake without answer is tried again by the restore.
    @Test fun tileConnectsAfterTheNewerAdmittedSystemResumeFailed() {
        signIn()
        storeTileProfile()
        armResume()
        var attempts = 0
        HarnessControl.wireGuardConnect = {
            if (++attempts == 1) throw VpnNativeException("wireguard_start_failed")
            true
        }
        val tileReads = Gate("tile identity")
        HarnessControl.identityGate = tileReads
        val tile = clickTile()
        tileReads.awaitReached()
        systemStart()
        settleSystemJob()
        assertEquals(VpnStatus.ERROR, bridge.quickTileState().status)
        tileReads.open()
        await(tile, "tile callback")
        assertEquals(2, HarnessControl.wireGuardConnects)
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
        assertEquals(listOf<String?>(null), tileCallbacks.toList())
    }

    @Test fun tileQueuedDuringTheSystemFailureStillConnects() {
        signIn()
        storeTileProfile()
        armResume()
        var attempts = 0
        HarnessControl.wireGuardConnect = { ++attempts > 1 }
        val tileReads = Gate("tile identity")
        HarnessControl.identityGate = tileReads
        val tile = clickTile()
        tileReads.awaitReached()
        val systemEngine = Gate("system engine")
        HarnessControl.wireGuardConnectGate = systemEngine
        systemStart()
        systemEngine.awaitReached()
        tileReads.open()
        Thread.sleep(300) // the tile worker is queued on the mutex held by the failing system start
        systemEngine.open()
        await(tile, "tile callback")
        settleSystemJob()
        assertEquals(2, HarnessControl.wireGuardConnects)
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()?.status)
        assertEquals(listOf<String?>(null), tileCallbacks.toList())
    }

    // A restore whose handshake found no answer pauses before its next attempt; that failure lets
    // the older tile click it held back connect. The tile's connection ends the restore at once:
    // it no longer wakes after its pause over the tile's tunnel, showing resume_state "restoring".
    @Test fun anOlderTileReleasedByATransientRestoreFailureEndsThatRestore() {
        signIn()
        storeTileProfile()
        armResume()
        var attempts = 0
        HarnessControl.wireGuardConnect = { ++attempts > 1 }
        val tileReads = Gate("tile identity")
        HarnessControl.identityGate = tileReads
        val tile = clickTile()
        tileReads.awaitReached()
        systemStart()
        eventually("first restore attempt failed") {
            attempts == 1 && published() == "connecting/wireguard/system_vpn_restoring"
        }
        tileReads.open()
        await(tile, "tile callback")
        settleSystemJob(timeoutMillis = 3_000)
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
        assertEquals(listOf<String?>(null), tileCallbacks.toList())
        Thread.sleep(5_500) // past the restore's pause
        assertEquals(2, HarnessControl.wireGuardConnects)
        assertEquals(WIREGUARD_CONNECTED, settledEvents().last())
        assertEquals("ready" to null, shownResume())
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()?.status)
    }

    // The same restore connects at its next attempt while the older tile click is still reading its
    // profile: the restore owns the engine again, and that click does not restart its tunnel.
    @Test fun aRestoreConnectedAfterATransientFailureStillWinsOverAnOlderTile() {
        signIn()
        storeTileProfile()
        armResume()
        var attempts = 0
        HarnessControl.wireGuardConnect = { ++attempts > 1 }
        val tileReads = Gate("tile identity")
        HarnessControl.identityGate = tileReads
        val tile = clickTile()
        tileReads.awaitReached()
        systemStart()
        eventually("first restore attempt failed") {
            attempts == 1 && published() == "connecting/wireguard/system_vpn_restoring"
        }
        awaitRecoveryPause()
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("restored", seconds = 3) { sink.events.contains(WIREGUARD_CONNECTED) }
        settleSystemJob()
        tileReads.open()
        await(tile, "tile callback")
        Thread.sleep(300)
        assertEquals(2, HarnessControl.wireGuardConnects)
        assertEquals(WIREGUARD_CONNECTED, settledEvents().last())
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()?.status)
    }

    @Test fun newerSuccessfulSystemResumeStillWinsOverAnOlderFailingTile() {
        signIn()
        storeTileProfile()
        armResume()
        val tileReads = Gate("tile identity")
        HarnessControl.identityGate = tileReads
        val tile = clickTile()
        tileReads.awaitReached()
        systemStart()
        settleSystemJob()
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
        HarnessControl.identityFailure = "secure_storage_read_failed"
        tileReads.open()
        await(tile, "tile callback")
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
        assertEquals(1, HarnessControl.wireGuardConnects)
        assertEquals(listOf<String?>(null), tileCallbacks.toList())
    }

    // A08-vpn-bridge-02: a command that cancels an admitted system resume
    // without publishing must not leave CONNECTING/system_vpn_restoring. Admitted: the
    // network goes right after the look that precedes the reservation (audit 9/12, A3:
    // without one at that look, the start reserves nothing and is not admitted).
    @Test fun cancelledRestoreDuringNetworkWaitIsNotLeftConnecting() {
        signIn()
        storeTileProfile()
        armResume()
        systemStartWaitingOnceReserved()
        assertNull(call("prepareTunnelRequest", mapOf("account_id" to ACCOUNT)).await().error)
        settleSystemJob()
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        Thread.sleep(400)
        val state = bridge.quickTileState()
        assertFalse("orphan restoring state: $state", state.status == VpnStatus.CONNECTING)
        assertNull(state.messageCode)
        assertEquals(0, HarnessControl.wireGuardConnects)
    }

    // Transactional preparation (26/11/2026): a preparation disarmed the live tunnel's recovery and
    // resume record at once. When its request was abandoned (a superseded renewal), the tunnel stayed
    // up with neither: the next interruption ended it (openvpn_recovery_exhausted) and a process death
    // restored nothing. They now stay armed until the command that stops or replaces the tunnel commits.
    @Test fun anAbandonedPreparationLeavesTheLiveTunnelsRecoveryAndResumeArmed() {
        connectOpenVpn()
        assertNull(call("prepareTunnelRequest", mapOf("account_id" to ACCOUNT)).await().error)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()?.status)
        engine().coreReconnectRequired()
        eventually("recovered") { sink.events.count { it == OPENVPN_CONNECTED } == 2 }
        val events = settledEvents()
        assertEquals(events.toString(), listOf(OPENVPN_CONNECTED, RECONNECTING, OPENVPN_CONNECTED),
            events.filter { it == OPENVPN_CONNECTED || it == RECONNECTING })
        assertFalse(events.toString(), events.any { it.startsWith("error/") })
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()?.status)
        // The command that replaces the tunnel still invalidates and stops it.
        assertNull(call("disconnect").await().error)
        assertNull("tombstone", registry().snapshot())
    }

    // Audit 9/12, B5: a connection ended the resume record and state of the tunnel in place as soon as
    // it was admitted. Refused before it stops that tunnel (the VPN consent gone, a location name
    // refused), it left that tunnel up without them: a process death restored nothing, and the app
    // showed no resume. A refused connection now leaves both; an accepted one still ends them before
    // it stops that tunnel. Its OpenVPN recovery is still withdrawn at receipt (known limit).
    @Test fun anOpenVpnConnectionRefusedBeforeStoppingTheTunnelKeepsItsResume() {
        armed { connectOpenVpn(); OPENVPN_CONNECTED }
        val stored = SecureKeystoreStore.raw(SecureStorageKeyPolicy.systemVpnResume())
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()?.status)
        val stops = HarnessControl.openVpnStops
        val other = openVpnArguments() + mapOf("location_id" to "location-2", "location_name" to "Lyon")
        VpnService.consentIntent = Intent("android.net.vpn.CONSENT")
        assertEquals("vpn_permission_required", call("connectOpenVpn", other).await().error)
        VpnService.consentIntent = null
        assertEquals("invalid_arguments",
            call("connectOpenVpn", other + mapOf("location_name" to "P".repeat(97))).await().error)
        assertEquals("the tunnel in place was stopped", stops, HarnessControl.openVpnStops)
        assertTrue(engine().isConnected())
        assertEquals("the record of the tunnel in place", stored, SecureKeystoreStore.raw(SecureStorageKeyPolicy.systemVpnResume()))
        assertEquals("ready" to null, shownResume())
        eventually("restart armed again once refused") { HarnessControl.sentinel.lastOrNull() == true }
        // Accepted, the connection still ends them before it stops that tunnel.
        val stop = Gate("engine stop").also { HarnessControl.openVpnStopGate = it }
        val next = call("connectOpenVpn", other)
        try {
            stop.awaitReached()
            assertNull("tombstone before the stop", registry().snapshot())
        } finally { stop.open() }
        assertNull(next.await().error)
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
        assertEquals("Lyon", registry().snapshot()?.profile?.locationName)
    }

    // Known limit of the same audit (B5): the OpenVPN recovery of the tunnel in place is withdrawn at
    // the receipt of a connection, before its checks. Refused, that connection leaves the tunnel up with
    // its resume record, but the next interruption of that tunnel is not recovered: it ends it.
    @Test fun aRefusedConnectionStillWithdrawsTheOpenVpnRecoveryOfTheTunnelInPlace() {
        connectOpenVpn()
        VpnService.consentIntent = Intent("android.net.vpn.CONSENT")
        val other = openVpnArguments() + mapOf("location_id" to "location-2", "location_name" to "Lyon")
        assertEquals("vpn_permission_required", call("connectOpenVpn", other).await().error)
        VpnService.consentIntent = null
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()?.status)
        engine().coreReconnectRequired()
        eventually("the tunnel in place ended") {
            published() == "error/openvpn/openvpn_recovery_exhausted" && !engine().isConnected() &&
                registry().snapshot()?.status == SystemVpnResumeStatus.BLOCKED
        }
        assertEquals("recovered", 0, HarnessControl.openVpnReconnects)
    }

    // The same for WireGuard: refused before it stops the tunnel in place, the connection leaves it its
    // resume record, the state shown and the restart armed, and a process death restores that tunnel.
    @Test fun aWireGuardConnectionRefusedBeforeStoppingTheTunnelKeepsItsResume() {
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        val stored = SecureKeystoreStore.raw(SecureStorageKeyPolicy.systemVpnResume())
        VpnService.consentIntent = Intent("android.net.vpn.CONSENT")
        assertEquals("vpn_permission_required", call("connectWireGuard", wireGuardArguments("Lyon")).await().error)
        assertEquals("the tunnel in place was stopped", 0, HarnessControl.wireGuardStops)
        assertEquals("the record of the tunnel in place", stored, SecureKeystoreStore.raw(SecureStorageKeyPolicy.systemVpnResume()))
        assertEquals("ready" to null, shownResume())
        eventually("restart armed again once refused") { HarnessControl.sentinel.lastOrNull() == true }
        VpnService.consentIntent = null
        processDeath()
        SharedVpnHost.flags = true to false
        processRestart()
        eventually("restored", seconds = 10) { sink.events.contains(WIREGUARD_CONNECTED) }
        assertEquals(2, HarnessControl.wireGuardConnects)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()?.status)
    }

    // The admitted restore, reserved, leaves its wait and queues on the mutex for its connection.
    @Test fun cancelledRestoreWaitingForTheMutexIsNotLeftConnecting() {
        signIn()
        storeTileProfile()
        armResume()
        systemStartWaitingOnceReserved()
        cancelledWhileQueuedOnTheMutexIsNotLeftConnecting(systemJob()!!)
    }

    // The same order before the reservation (audit 9/12, A3): Android's own start, its record READY,
    // leaves its wait and queues on the mutex for its reservation, which the preparation's receipt ended.
    @Test fun cancelledSystemStartWaitingForTheMutexBeforeItsReservationIsNotLeftConnecting() {
        cancelledWhileQueuedOnTheMutexIsNotLeftConnecting(androidsStartWaitingBeforeItsReservation())
        assertNull("the preparation ended the record", registry().snapshot())
        assertNull(bridgeField("systemStartReadyWait"))
        assertEquals(false, HarnessControl.sentinel.lastOrNull())
    }

    private fun cancelledWhileQueuedOnTheMutexIsNotLeftConnecting(start: kotlinx.coroutines.Job) {
        val keyHoldsMutex = Gate("public key")
        HarnessControl.publicKeyGate = keyHoldsMutex
        val key = call("getOrCreateWireGuardPublicKey", mapOf("account_id" to ACCOUNT))
        keyHoldsMutex.awaitReached()
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        Thread.sleep(700) // the restoring connection leaves its network wait and queues on the mutex
        val prepare = call("prepareTunnelRequest", mapOf("account_id" to ACCOUNT))
        keyHoldsMutex.open()
        assertNull(key.await().error)
        assertNull(prepare.await().error)
        joinJob(start)
        settleSystemJob()
        Thread.sleep(200)
        val state = bridge.quickTileState()
        assertFalse("orphan restoring state: $state", state.status == VpnStatus.CONNECTING)
        assertEquals(0, HarnessControl.wireGuardConnects)
    }

    // C4-03 (Helper1 request): Dart must know whether the stored session is a
    // signed-in account or a pending registered admission; a strict read never erases.
    @Test fun storedSessionBindingNamesItsSlotWithoutErasingIt() {
        assertNull(call("storageReadSessionBinding").await().error)
        assertNull(call("storageReadSessionBinding").await().value)
        SecureKeystoreStore.put(SecureStorageKeyPolicy.pendingSession(), SESSION)
        assertEquals("pending", call("storageReadSessionBinding").await().value)
        signIn()
        assertEquals("account", call("storageReadSessionBinding").await().value)
        HarnessControl.readFailure = "secure_storage_read_failed"
        assertEquals("secure_storage_read_failed", call("storageReadSessionBinding").await().error)
        HarnessControl.readFailure = null
        assertEquals(ACCOUNT, SecureKeystoreStore.raw(SecureStorageKeyPolicy.activeUser()))
        assertEquals(SESSION, SecureKeystoreStore.raw(SecureStorageKeyPolicy.pendingSession()))
        assertEquals("account", call("storageReadSessionBinding").await().value)
    }

    // The "address to confirm" flag is kept in the account's opaque scope, never under a key that
    // names the account, and leaves with the session. A flag in its former global slot moves on its
    // first read, and the former slots of other accounts go with it; any left leave with the purge.
    @Test fun theVerificationFlagNamesNoAccountAndLeavesWithTheSession() {
        signIn()
        val prefix = "fuzevpn.preference.account.verification_needed"
        val former = SecureStorageSlot(SecureKeystoreStore.GLOBAL_SCOPE, "$prefix.$ACCOUNT")
        val otherFormer = SecureStorageSlot(SecureKeystoreStore.GLOBAL_SCOPE, "$prefix.account-2")
        val flag = SecureStorageSlot(SecureKeystoreStore.accountScope(ACCOUNT), prefix)
        SecureKeystoreStore.put(former, "true")
        SecureKeystoreStore.put(otherFormer, "false")
        assertEquals(true, call("storageReadVerificationNeeded", mapOf("account_id" to ACCOUNT)).await().value)
        assertNull(SecureKeystoreStore.raw(former))
        assertNull(SecureKeystoreStore.raw(otherFormer))
        assertEquals("true", SecureKeystoreStore.raw(flag))
        assertNull(call("storageWriteVerificationNeeded", mapOf("account_id" to ACCOUNT, "value" to false)).await().error)
        assertEquals("false", SecureKeystoreStore.raw(flag))
        assertEquals(false, call("storageReadVerificationNeeded", mapOf("account_id" to ACCOUNT)).await().value)
        SecureKeystoreStore.put(otherFormer, "false") // as if its deletion had failed
        val ended = call("storageClearSession", mapOf("reason" to "voluntary")).await().value as Map<*, *>
        assertEquals(true, ended["session_cleared"])
        assertNull(SecureKeystoreStore.raw(flag))
        assertNull(SecureKeystoreStore.raw(otherFormer))
    }

    // Signed out (an install updated after a sign-out): the startup's session read finds no account,
    // and the former flag slots, which name their accounts, leave.
    @Test fun aSignedOutStartRemovesTheFormerFlagSlots() {
        val former = SecureStorageSlot(SecureKeystoreStore.GLOBAL_SCOPE, "fuzevpn.preference.account.verification_needed.$ACCOUNT")
        SecureKeystoreStore.put(former, "true")
        val read = call("storageReadSession").await()
        assertNull(read.error)
        assertNull(read.value)
        assertNull(SecureKeystoreStore.raw(former))
    }

    // A read that moves a former flag while the session ends never writes it back after the purge.
    @Test fun aFormerFlagReadDuringASessionEndIsNotWrittenBackAfterThePurge() {
        signIn()
        val prefix = "fuzevpn.preference.account.verification_needed"
        val former = SecureStorageSlot(SecureKeystoreStore.GLOBAL_SCOPE, "$prefix.$ACCOUNT")
        val flag = SecureStorageSlot(SecureKeystoreStore.accountScope(ACCOUNT), prefix)
        SecureKeystoreStore.put(former, "true")
        val read = Gate("former flag read").also { HarnessControl.slotReadGate = former to it }
        val reading = call("storageReadVerificationNeeded", mapOf("account_id" to ACCOUNT))
        try {
            read.awaitReached()
            val ended = call("storageClearSession", mapOf("reason" to "voluntary")).await().value as Map<*, *>
            assertEquals(true, ended["session_cleared"])
        } finally { read.open() }
        assertEquals(true, reading.await().value)
        assertNull(SecureKeystoreStore.raw(flag))
        assertNull(SecureKeystoreStore.raw(former))
    }

    // A connection that fails outside the bridge's own codes (here a WireGuard request the engine's
    // contract refuses) publishes the generic code its result carries, not a system-restore failure.
    @Test fun anUnclassifiedConnectionFailureIsPublishedWithItsResultCode() {
        signIn()
        val refused = call("connectWireGuard", wireGuardArguments() + ("endpoint" to "203.0.113.10:51821")).await()
        assertEquals("native_operation_failed", refused.error)
        assertEquals(VpnStatus.ERROR, bridge.quickTileState().status)
        assertEquals("native_operation_failed", bridge.quickTileState().messageCode)
        assertEquals(0, HarnessControl.wireGuardConnects)
    }

    // A05-models-01 / C5-05 (R1 request): the bridge refuses, before any engine,
    // the labels the Dart catalogue drops, and the tile profile keeps an
    // accepted one unchanged (vectors of NativeInputContractTest).
    @Test fun bridgeLabelBoundsMatchTheDartCatalogue() {
        signIn()
        for ((name, label) in REFUSED_LABELS) {
            assertEquals(name, "invalid_arguments", call("connectWireGuard", wireGuardArguments(label)).await().error)
            assertEquals(name, "invalid_arguments", call("connectOpenVpn", mapOf("account_id" to ACCOUNT,
                "device_id" to DEVICE, "location_id" to "location-2", "location_name" to label)).await().error)
        }
        assertEquals(0, HarnessControl.wireGuardConnects)
        for ((name, label) in ACCEPTED_LABELS) {
            assertNull(name, call("connectWireGuard", wireGuardArguments(label)).await().error)
            val stored = SecureKeystoreStore.raw(SecureStorageKeyPolicy.quickTileProfile())
            assertEquals(name, label, stored?.let(QuickTileProfile::decode)?.locationName)
            assertNull(name, call("disconnect").await().error)
        }
    }

    // P1 of the lot S review (root decision, option 2): storageClearSession takes
    // an explicit cause. Only "expired" is published as an expiry; only
    // "voluntary" revokes automatic guest recovery.
    @Test fun clearSessionReasonDecidesRecoveryAndExpiry() {
        for ((reason, revoke, expired) in listOf(Triple("voluntary", true, false),
            Triple("expired", false, true), Triple("abandoned", false, false))) {
            for (legacy in listOf(false, true)) {
                val case = "$reason legacy=$legacy"
                signIn()
                HarnessControl.purges.clear()
                sink.terminations.clear()
                val arguments = if (legacy) mapOf("reason" to reason, "session_expired" to (reason != "voluntary"))
                    else mapOf("reason" to reason)
                val result = call("storageClearSession", arguments).await().value as Map<*, *>
                HarnessMain.drain()
                assertEquals(case, listOf(revoke), HarnessControl.purges.toList())
                assertEquals(case, expired, result["session_expired"])
                assertTrue(case, sink.terminations.isNotEmpty())
                assertTrue("$case ${sink.terminations}", sink.terminations.all { it["session_expired"] == expired })
            }
        }
    }

    @Test fun clearSessionRequestsJoiningOneEndMergeTheirCauses() {
        for ((reasons, revoke, expired) in listOf(
            Triple(listOf("voluntary", "expired"), true, true),
            Triple(listOf("expired", "voluntary"), true, true),
            Triple(listOf("abandoned", "voluntary"), true, false),
            Triple(listOf("expired", "abandoned"), false, true),
            Triple(listOf("abandoned", "expired", "voluntary"), true, true),
        )) {
            val case = reasons.joinToString("+")
            signIn()
            // A new session admits tunnel commands again after the previous end.
            assertNull(case, call("storageWriteAccountSession", mapOf("account_id" to ACCOUNT, "payload" to SESSION)).await().error)
            HarnessControl.purges.clear()
            // A connection holds the tunnel mutex: every request joins the same end.
            val gate = Gate("connect").also { HarnessControl.wireGuardConnectGate = it }
            val connecting = call("connectWireGuard", wireGuardArguments())
            gate.awaitReached()
            val ends = reasons.map { call("storageClearSession", mapOf("reason" to it)) }
            gate.open()
            connecting.await()
            val results = ends.map { it.await().value as Map<*, *> }
            assertEquals(case, listOf(revoke), HarnessControl.purges.toList())
            assertTrue("$case $results", results.all { it["session_expired"] == expired })
        }
    }

    @Test fun voluntaryJoiningAnAbandonedEndAfterItsEraseStillRevokes() {
        signIn()
        val purge = Gate("purge").also { HarnessControl.purgeGate = it }
        val abandoned = call("storageClearSession", mapOf("reason" to "abandoned"))
        purge.awaitReached()
        val voluntary = call("storageClearSession", mapOf("reason" to "voluntary"))
        purge.open()
        val first = abandoned.await().value as Map<*, *>
        val second = voluntary.await().value as Map<*, *>
        assertEquals(listOf(false, true), HarnessControl.purges.toList())
        assertEquals(true, first["session_cleared"])
        assertEquals(false, first["session_expired"])
        assertEquals(false, second["session_expired"])
    }

    @Test fun clearSessionWithoutReasonKeepsTheLegacyFlag() {
        for ((arguments, revoke, expired) in listOf(Triple(mapOf("session_expired" to true), false, true),
            Triple(mapOf("session_expired" to false), true, false), Triple(emptyMap<String, Any?>(), true, false))) {
            signIn()
            HarnessControl.purges.clear()
            val result = call("storageClearSession", arguments).await().value as Map<*, *>
            assertEquals("$arguments", listOf(revoke), HarnessControl.purges.toList())
            assertEquals("$arguments", expired, result["session_expired"])
        }
    }

    @Test fun unknownClearSessionReasonIsRefusedBeforeAnyEnd() {
        signIn()
        for (reason in listOf<Any>("logout", 42, "")) {
            assertEquals("$reason", "invalid_arguments",
                call("storageClearSession", mapOf("reason" to reason)).await().error)
        }
        assertTrue(HarnessControl.purges.isEmpty())
        assertEquals(SESSION, SecureKeystoreStore.raw(SecureStorageKeyPolicy.accountSession(ACCOUNT)))
    }

    // P6 of the lot S review (root decision): a Keystore key that is gone leaves
    // the stored session permanently undecryptable. Session reads report it as
    // corrupt, as for the Google slot (C5-03); an unavailable Keystore stays transient.
    @Test fun sessionReadsReportAMissingKeystoreKeyAsCorrupt() {
        signIn()
        HarnessControl.readKeyMissing = true
        for ((method, arguments) in listOf("storageReadSession" to null, "storageReadSessionBinding" to null,
            "storageReadCurrentDevice" to mapOf("account_id" to ACCOUNT))) {
            assertEquals(method, "secure_storage_corrupt", call(method, arguments).await().error)
        }
        HarnessControl.readKeyMissing = false
        HarnessControl.readFailure = "secure_storage_read_failed"
        assertEquals("secure_storage_read_failed", call("storageReadSession").await().error)
        HarnessControl.readFailure = null
        assertEquals(SESSION, call("storageReadSession").await().value)
        assertEquals(SESSION, SecureKeystoreStore.raw(SecureStorageKeyPolicy.accountSession(ACCOUNT)))
    }

    // Final reaudit A2/B11 (A08-vpn-bridge-02 variant): a command that publishes
    // nothing cancels the restore inside connectWireGuard, after its PREPARING and
    // CONNECTING, where the real engine throws session_operation_cancelled.
    @Test fun restoreCancelledBeforeItsHandshakeWaitEndsIdle() {
        signIn()
        storeTileProfile()
        armResume()
        val backend = Gate("backend").also { HarnessControl.wireGuardConnectGate = it }
        HarnessControl.wireGuardConnect = { isCurrent ->
            if (!isCurrent()) throw VpnNativeException("session_operation_cancelled")
            true
        }
        systemStart()
        backend.awaitReached()
        val prepare = call("prepareTunnelRequest", mapOf("account_id" to ACCOUNT))
        backend.open()
        assertNull(prepare.await().error)
        settleSystemJob()
        assertEquals(VpnStatus.IDLE, bridge.quickTileState().status)
        eventually("idle delivered") { settledEvents().last().startsWith("idle/") }
    }

    // Same finding: cancelled while connectWireGuard still checks the restore's
    // identity, before PREPARING, by a preparation (no engine). The
    // restore is admitted and reserved: its network went right after the look before
    // its reservation, whose own identity read has passed by then.
    @Test fun restoreCancelledInsideConnectBeforePreparingEndsIdle() {
        signIn()
        storeTileProfile()
        armResume()
        systemStartWaitingOnceReserved()
        val identity = Gate("restore identity").also { HarnessControl.identityGate = it }
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        identity.awaitReached()
        val preparation = call("prepareTunnelRequest", mapOf("account_id" to ACCOUNT))
        identity.open()
        assertNull(preparation.await().error)
        settleSystemJob()
        assertEquals(VpnStatus.IDLE, bridge.quickTileState().status)
        assertEquals(0, HarnessControl.wireGuardConnects)
    }

    // Same window, but a host loss publishes its ERROR first: it is kept, not replaced by IDLE.
    @Test fun hostLossInsideACancelledRestoreKeepsItsError() {
        signIn()
        storeTileProfile()
        armResume()
        val backend = Gate("backend").also { HarnessControl.wireGuardConnectGate = it }
        HarnessControl.wireGuardConnect = { isCurrent ->
            if (!isCurrent()) throw VpnNativeException("session_operation_cancelled")
            true
        }
        systemStart()
        backend.awaitReached()
        bridge.onVpnHostLost("vpn_permission_revoked", bridge.captureHostLoss().first)
        backend.open()
        settleSystemJob()
        Thread.sleep(300)
        val state = bridge.quickTileState()
        assertEquals(VpnStatus.ERROR, state.status)
        assertEquals("vpn_permission_revoked", state.messageCode)
    }

    // Final reaudit A3/B16 (A11-03 variant): signed out with an engine retained
    // after a stop timeout, the tile reads "Open the app first"; a click opens it
    // without any state change, notification or stop attempt from the tile.
    @Test fun signedOutTileWithRetainedEngineOpensTheApplication() {
        retainedEngineAfterStopTimeout()
        val end = call("storageClearSession", mapOf("reason" to "voluntary")).await().value as Map<*, *>
        assertEquals(false, end["tunnel_stopped"])
        assertEquals(true, end["session_cleared"])
        assertNull(SecureKeystoreStore.raw(SecureStorageKeyPolicy.quickTileProfile()))
        val eventsBefore = settledEvents()
        val notificationsBefore = HarnessControl.notifications.toList()
        val stopsBefore = HarnessControl.wireGuardStops
        val service = VpnQuickTileService()
        HarnessMain.run { service.onClick() }
        eventually("application opened") { TileService.launches.isNotEmpty() }
        assertEquals(listOf("pending:launch:com.fuzevpn.android"), TileService.launches.toList())
        assertEquals(eventsBefore, settledEvents())
        assertEquals(notificationsBefore, HarnessControl.notifications.toList())
        assertEquals(stopsBefore, HarnessControl.wireGuardStops)
    }

    // Final reaudit A4/B20 (H-E22-N01-02 variant B): the admitted restore fails in
    // its own session check, inside its mutex hold, while an older tile click
    // waits behind it. A one-shot Keystore failure is consumed by the restore.
    @Test fun restoreFailingInItsSessionCheckLetsTheQueuedTileConnect() {
        val (tile, key) = queueTileBehindARestoreHeldByAKeyRequest()
        HarnessControl.readFailureOnce = "secure_storage_read_failed"
        releaseKeyRequest()
        assertNull(key.await().error)
        await(tile, "tile callback")
        settleSystemJob()
        assertNull("one-shot failure not consumed", HarnessControl.readFailureOnce)
        assertEquals(1, HarnessControl.wireGuardConnects)
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
        assertEquals(listOf<String?>(null), tileCallbacks.toList())
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()?.status)
    }

    // Same order, but the tile's own reads fail as well: its failure is reported.
    @Test fun restoreFailingInItsSessionCheckReportsTheQueuedTileFailure() {
        val (tile, key) = queueTileBehindARestoreHeldByAKeyRequest()
        HarnessControl.readFailure = "secure_storage_read_failed"
        releaseKeyRequest()
        key.await()
        await(tile, "tile callback")
        settleSystemJob()
        HarnessControl.readFailure = null
        assertEquals(0, HarnessControl.wireGuardConnects)
        assertEquals(listOf<String?>("secure_storage_read_failed"), tileCallbacks.toList())
    }

    // Final reaudit B15 (A09-services-01 variant): the active tile reads
    // vpnPermissionMissing, so any VpnService.prepare call that changes it refreshes the tile.
    @Test fun vpnPermissionChangeRefreshesTheActiveTile() {
        signIn()
        val before = TileService.listeningRequests.get()
        VpnService.consentIntent = Intent()
        assertEquals(false, (call("getVpnDisclosureStatus").await().value as Map<*, *>)["android_permission"])
        assertEquals(before + 1, TileService.listeningRequests.get())
        call("getVpnDisclosureStatus").await()
        assertEquals("unchanged permission", before + 1, TileService.listeningRequests.get())
        VpnService.consentIntent = null
        assertEquals(true, (call("getVpnDisclosureStatus").await().value as Map<*, *>)["android_permission"])
        assertEquals(before + 2, TileService.listeningRequests.get())
    }

    // Final reaudit B31: a refused clear-session request (unknown reason) cancels nothing.
    @Test fun unknownClearSessionReasonLeavesASystemStartRunning() {
        signIn()
        storeTileProfile()
        armResume()
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        systemStart()
        eventually("restoring published") { bridge.quickTileState().messageCode == "system_vpn_restoring" }
        assertEquals("invalid_arguments", call("storageClearSession", mapOf("reason" to "logout")).await().error)
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        settleSystemJob()
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
        assertEquals(1, HarnessControl.wireGuardConnects)
    }

    // Final reaudit B33: guest reads map a missing Keystore key to
    // secure_storage_corrupt, as session reads do (P6); an unavailable Keystore stays transient.
    @Test fun guestReadsReportAMissingKeystoreKeyAsCorrupt() {
        signIn()
        HarnessControl.readKeyMissing = true
        for (method in listOf("storageReadGuestCredential", "storageReadPendingGuestCredential",
            "storageReadGuestAutoResume")) {
            assertEquals(method, "secure_storage_corrupt", call(method).await().error)
        }
        HarnessControl.readKeyMissing = false
        HarnessControl.readFailure = "secure_storage_read_failed"
        assertEquals("secure_storage_read_failed", call("storageReadGuestAutoResume").await().error)
        assertEquals("secure_storage_read_failed", call("storageReadPendingGuestCredential").await().error)
    }

    // Final reaudit B19 (A10-wireguard-02, composition C1-01): an engine whose stop
    // timed out refuses its key, as the real controller does while uncertain;
    // signing out must still purge the session.
    @Test fun signOutWithAnUncertainEngineStillPurgesTheSession() {
        retainedEngineAfterStopTimeout()
        HarnessControl.publicKeyFailure = "wireguard_operation_pending"
        assertEquals("wireguard_operation_pending",
            call("getOrCreateWireGuardPublicKey", mapOf("account_id" to ACCOUNT)).await().error)
        val end = call("storageClearSession", mapOf("reason" to "voluntary")).await().value as Map<*, *>
        assertEquals(false, end["tunnel_stopped"])
        assertEquals(true, end["session_cleared"])
        assertEquals(listOf(true), HarnessControl.purges.toList())
        assertNull(SecureKeystoreStore.raw(SecureStorageKeyPolicy.accountSession(ACCOUNT)))
    }

    // QT-REVOKE-OVPN-01 (VM campaign of bc30a13): the active tile re-reads the
    // bridge only in onStartListening. SystemUI drops a START while the tile
    // listens and stops it after each updateTile, so a host-loss burst froze it
    // on "Disconnecting..." (UNAVAILABLE: SystemUI drops its clicks).
    @Test fun hostLossBurstWhileTheTileListensStillReachesTheTile() {
        signIn()
        storeTileProfile()
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        TileService.systemUi = true
        TileService.holdStops = true
        val service = VpnQuickTileService()
        val stop = Gate("engine stop").also { HarnessControl.wireGuardStopGate = it }
        try {
            HarnessMain.run { bridge.onVpnHostLost("tun_permission_revoked", bridge.captureHostLoss().first) }
            stop.awaitReached()
            assertEquals(VpnStatus.DISCONNECTING, bridge.quickTileState().status)
            // The tile reads the bridge inside the DISCONNECTING window and stays listening.
            TileService.bound = service
            HarnessMain.run { service.dispatchStartListening() }
            eventually("disconnecting tile") { TileService.updates.lastOrNull() == TILE_DISCONNECTING }
        } finally { stop.open() }
        eventually("final host-loss error") { bridge.quickTileState().status == VpnStatus.ERROR }
        HarnessMain.drain()
        TileService.holdStops = false
        TileService.releaseStops()
        eventually("tile shows the interruption") { TileService.updates.lastOrNull() == TILE_INTERRUPTED }
        settleTile()
        assertEquals(TILE_INTERRUPTED, TileService.updates.last())
        assertEquals(VpnStatus.ERROR, bridge.quickTileState().status)
    }

    // Same race on a tile disconnect (api31): the IDLE request is dropped while
    // the tile still listens, then SystemUI stops it before the click completes.
    @Test fun tileDisconnectClickReachesTheFinalStateAfterTheStop() {
        signIn()
        storeTileProfile()
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        val service = listeningTile(TILE_CONNECTED)
        TileService.holdStopAfterUpdate = TILE_DISCONNECTING
        TileService.afterListeningRequest = {
            if (bridge.quickTileState().status == VpnStatus.IDLE) {
                TileService.holdStopAfterUpdate = null
                TileService.releaseStops()
            }
        }
        val stop = Gate("engine stop").also { HarnessControl.wireGuardStopGate = it }
        try {
            HarnessMain.run { service.dispatchClick() }
            eventually("disconnecting tile") { TileService.updates.lastOrNull() == TILE_DISCONNECTING }
        } finally { stop.open() }
        eventually("tile shows ready") { TileService.updates.lastOrNull() == TILE_READY }
        settleTile()
        assertEquals(TILE_READY, TileService.updates.last())
        assertEquals(VpnStatus.IDLE, bridge.quickTileState().status)
        assertEquals(1, HarnessControl.wireGuardStops)
    }

    // A refused click publishes nothing: its busy render must not stay on the
    // tile once SystemUI has stopped it (the read started before the click is discarded).
    @Test fun refusedTileClickDoesNotLeaveTheBusyTile() {
        signIn()
        val service = VpnQuickTileService()
        TileService.systemUi = true
        TileService.bound = service
        val read = Gate("tile profile read").also { HarnessControl.tileProfileReadGate = it }
        try {
            HarnessMain.run { service.dispatchStartListening() }
            read.awaitReached()
            HarnessMain.run { service.onClick() }
            eventually("application opened") { TileService.launches.isNotEmpty() }
            assertEquals(listOf("pending:launch:com.fuzevpn.android"), TileService.launches.toList())
        } finally { read.open() }
        eventually("tile leaves the busy state") { TileService.updates.lastOrNull() == TILE_SETUP }
        settleTile()
        assertEquals(TILE_SETUP, TileService.updates.last())
    }

    // QT-REVOKE-OVPN-01 precondition: a click that can only open the app must
    // not call VpnService.prepare, which revokes another app's VPN (C2-01).
    @Test fun refusedTileClickNeverCallsVpnServicePrepare() {
        signIn()
        await(clickTile(), "tile callback")
        assertEquals(listOf<String?>("quick_tile_profile_unavailable"), tileCallbacks.toList())
        assertEquals("a click without profile prepared the VPN service", 0, VpnService.prepareCalls.get())
        storeTileProfile()
        HarnessControl.identityFailure = "wireguard_identity_unavailable"
        await(clickTile(), "tile callback")
        assertEquals(listOf<String?>("quick_tile_profile_unavailable", "wireguard_identity_unavailable"),
            tileCallbacks.toList())
        assertEquals("a click without identity prepared the VPN service", 0, VpnService.prepareCalls.get())
        assertEquals(0, HarnessControl.wireGuardConnects)
    }

    // A STOP (shade closed) that discards the tile's read must not lose the update.
    @Test fun stopThatDiscardsTheTileReadIsReconciled() {
        signIn()
        storeTileProfile()
        val service = listeningTile(TILE_READY)
        val read = Gate("tile profile read").also { HarnessControl.tileProfileReadGate = it }
        try {
            SecureKeystoreStore.remove(SecureStorageKeyPolicy.quickTileProfile())
            VpnQuickTileService.requestUpdate(context)
            read.awaitReached()
            HarnessMain.run { service.dispatchStopListening() }
        } finally { read.open() }
        eventually("tile shows the missing profile") { TileService.updates.lastOrNull() == TILE_SETUP }
        settleTile()
        assertEquals(TILE_SETUP, TileService.updates.last())
    }

    // Android 17 Compose QS or an OEM SystemUI may never stop the tile after an
    // update: every later START is dropped, so the listening instance must refresh itself.
    @Test fun tileThatSystemUiNeverStopsStillReceivesTheUpdates() {
        signIn()
        storeTileProfile()
        TileService.noStopAfterUpdate = true
        val service = listeningTile(TILE_READY)
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        eventually("tile shows connected") { TileService.updates.lastOrNull() == TILE_CONNECTED }
        settleTile()
        assertEquals(TILE_CONNECTED, TileService.updates.last())
        assertTrue(TileService.swallowedStarts.get() > 0)
        // A destroyed instance is never reloaded.
        TileService.bound = null
        HarnessMain.run { service.onDestroy() }
        val rendered = TileService.updates.toList()
        assertNull(call("disconnect").await().error)
        settleTile()
        assertEquals(rendered, TileService.updates.toList())
    }

    // Double-tap guard: until the first publication of a click the tile stays
    // busy (UNAVAILABLE), so SystemUI drops a second click.
    @Test fun busyTileDropsASecondClickBeforeTheFirstPublication() {
        signIn()
        storeTileProfile()
        val service = listeningTile(TILE_READY)
        // Connect: the first click waits in its identity read.
        val reads = Gate("tile identity").also { HarnessControl.identityGate = it }
        try {
            HarnessMain.run { service.dispatchClick() }
            reads.awaitReached()
            settleTile()
            assertEquals(TILE_BUSY, TileService.updates.last())
            HarnessMain.run { service.dispatchClick() }
        } finally { reads.open() }
        eventually("tile shows connected") { TileService.updates.lastOrNull() == TILE_CONNECTED }
        settleTile()
        assertEquals(1, TileService.droppedClicks.get())
        assertEquals(1, TileService.updates.count { it == TILE_BUSY })
        assertEquals(1, HarnessControl.wireGuardConnects)
        // Disconnect: the first click waits for the tunnel mutex held by a key request.
        val key = Gate("public key").also { HarnessControl.publicKeyGate = it }
        val keyRequest = call("getOrCreateWireGuardPublicKey", mapOf("account_id" to ACCOUNT))
        try {
            key.awaitReached()
            HarnessMain.run { service.dispatchClick() }
            settleTile()
            assertEquals(TILE_BUSY, TileService.updates.last())
            HarnessMain.run { service.dispatchClick() }
        } finally { key.open() }
        assertNull(keyRequest.await().error)
        eventually("tile shows ready") { TileService.updates.lastOrNull() == TILE_READY }
        settleTile()
        assertEquals(2, TileService.droppedClicks.get())
        assertEquals(2, TileService.updates.count { it == TILE_BUSY })
        assertEquals(1, HarnessControl.wireGuardStops)
        assertEquals(VpnStatus.IDLE, bridge.quickTileState().status)
    }

    /** Runs [body] as [millis] after the device started, neither the app shown nor the tile touched since then. */
    private fun soonAfterTheDeviceStarted(millis: Long, body: () -> Unit) {
        val advanced = android.os.SystemClock.advancedMillis
        tileFlag("systemUiSettled", false)
        try {
            android.os.SystemClock.advancedMillis = advanced - android.os.SystemClock.elapsedRealtime() + millis
            body()
        } finally {
            android.os.SystemClock.advancedMillis = advanced
            // A request still waiting for the 90 s must not reach a later test.
            val wait = VpnQuickTileService::class.java.getDeclaredField("afterDeviceStart").apply { isAccessible = true }
            (wait.get(null) as kotlinx.coroutines.CoroutineScope).coroutineContext.cancelChildren()
            (VpnQuickTileService::class.java.getDeclaredField("waitingForSystemUi").apply { isAccessible = true }
                .get(null) as java.util.concurrent.atomic.AtomicBoolean).set(false)
        }
    }

    private fun tileFlag(name: String, value: Boolean) =
        VpnQuickTileService::class.java.getDeclaredField(name).apply { isAccessible = true }.setBoolean(null, value)

    // While the device starts, SystemUI may leave behind the tile a request would bind: the requests of its first
    // 90 s become one, made once they are over, and the tile then shows the latest state.
    @Test fun whileTheDeviceStartsTheTileIsRequestedOnceAndLater() {
        signIn()
        storeTileProfile()
        listeningTile(TILE_READY)
        val before = TileService.listeningRequests.get()
        soonAfterTheDeviceStarted(86_000) {
            // SystemUI is not listening: only a request brings the tile back.
            HarnessMain.run { TileService.bound!!.dispatchStopListening() }
            assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
            VpnQuickTileService.requestUpdate(context)
            HarnessMain.drain()
            assertEquals("requested while SystemUI starts", before, TileService.listeningRequests.get())
            assertEquals(TILE_READY, TileService.updates.last())
            eventually("tile shows connected") { TileService.updates.lastOrNull() == TILE_CONNECTED }
        }
        settleTile()
        assertEquals(TILE_CONNECTED, TileService.updates.last())
        val requests = TileService.listeningRequests.get() - before
        assertTrue("listening requests: $requests", requests in 1..2)
    }

    // Android 15 VM, 23/12/2026: with that wait alone, a stop made in the app left « connected » on the tile.
    @Test fun theAppOnScreenShowsItsStateOnTheTileWhileTheDeviceStarts() {
        signIn()
        storeTileProfile()
        listeningTile(TILE_READY)
        soonAfterTheDeviceStarted(30_000) {
            HarnessMain.run { TileService.bound!!.dispatchStopListening() }
            assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
            HarnessMain.drain()
            assertEquals(TILE_READY, TileService.updates.last())
            HarnessMain.run { bridge.onActivityResumed() }
            eventually("the waiting request is made") { TileService.updates.lastOrNull() == TILE_CONNECTED }
            assertNull(call("disconnect").await().error)
            eventually("tile shows the stop") { TileService.updates.lastOrNull() == TILE_READY }
        }
    }

    // SystemUI stops the tile after its busy render and drops a click on it: held back like the others, the
    // outcome of a click made then would leave the tile grey, and the tunnel without its stop.
    @Test fun aClickWhileTheDeviceStartsShowsItsOutcomeAtOnce() {
        signIn()
        storeTileProfile()
        soonAfterTheDeviceStarted(30_000) {
            // SystemUI binds the tile by itself while it starts.
            val service = listeningTile(TILE_READY)
            val before = TileService.listeningRequests.get()
            HarnessMain.run { service.dispatchClick() }
            eventually("tile shows the connection") { TileService.updates.lastOrNull() == TILE_CONNECTED }
            settleTile()
            HarnessMain.run { service.dispatchClick() }
            eventually("tile shows the stop") { TileService.updates.lastOrNull() == TILE_READY }
            settleTile()
            assertEquals("a request would hold a tile left behind", before, TileService.listeningRequests.get())
        }
    }

    // unlockAndRun goes through the tile of the first binding: left behind and released, it never answers.
    @Test fun aClickOnAnUnlockedDeviceDoesNotDependOnTheFirstTile() {
        signIn()
        storeTileProfile()
        val service = listeningTile(TILE_READY)
        TileService.unlockLost = true
        HarnessMain.run { service.dispatchClick() }
        eventually("tile shows the connection") { TileService.updates.lastOrNull() == TILE_CONNECTED }
        settleTile()
        // A locked device is unlocked first: nothing is stopped as long as Android has not answered.
        TileService.locked = true
        HarnessMain.run { service.dispatchClick() }
        settleTile()
        assertEquals(TILE_CONNECTED, TileService.updates.last())
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
        TileService.unlockLost = false
        HarnessMain.run { service.dispatchClick() }
        eventually("unlocked, the click stops the VPN") { TileService.updates.lastOrNull() == TILE_READY }
    }

    // Android 14+ opens nothing for a tile left behind, without an error, and nothing tells it from the visible
    // one: a stop made in settings that did open is that stop, a loss of the tunnel past a minute is not.
    @Test fun settingsOpenedWhileTheDeviceStartsNoteABriefVisit() {
        val visit = { bridgeField("settingsStopDeadline") as Long - android.os.SystemClock.elapsedRealtime() }
        retainedEngineAfterStopTimeout()
        SharedVpnHost.flags = true to false
        soonAfterTheDeviceStarted(30_000) {
            HarnessMain.run { VpnQuickTileService().onClick() }
            assertEquals(listOf("pending:android.settings.VPN_SETTINGS"), TileService.launches.toList())
            assertTrue("noted", (bridgeField("settingsStopInstance") as java.util.concurrent.atomic.AtomicLong).get() != -1L)
            assertTrue("a brief visit: ${visit()}", visit() in 50_000L..60_000L)
        }
        HarnessMain.run { VpnQuickTileService().onClick() }
        assertEquals(2, TileService.launches.size)
        assertTrue("a visit as usual later: ${visit()}", visit() > 200_000L)
    }

    // The answer to Android as the device stops waits for the tile: not for one that cannot be drawn.
    @Test fun aRemovedOrMissingTileDoesNotHoldTheStopOfTheDevice() {
        signIn()
        storeTileProfile()
        val service = listeningTile(TILE_READY)
        assertTrue("drawn by this process", VpnQuickTileService.tileDrawn)
        val told = java.util.concurrent.atomic.AtomicInteger()
        try {
            TileService.tile = null
            HarnessMain.run { VpnQuickTileService.onDeviceStopping(context) { told.incrementAndGet() } }
            eventually("told without a tile") { told.get() == 1 }
            HarnessMain.run { service.onTileRemoved() }
            assertFalse("removed by the user", VpnQuickTileService.tileDrawn)
        } finally { tileFlag("deviceStopping", false) }
    }

    // The instance SystemUI bound while it started may draw on a tile left behind (Android 15 VM, 23/12/2026):
    // nothing is requested as long as it lives, which would keep the visible tile on it, and its end is
    // followed by one request, whose new instance draws on the visible tile.
    @Test fun theInstanceBoundWhileTheDeviceStartsIsReplacedOnceReleased() {
        signIn()
        storeTileProfile()
        soonAfterTheDeviceStarted(30_000) {
            val first = listeningTile(TILE_READY)
            val before = TileService.listeningRequests.get()
            HarnessMain.run { bridge.onActivityResumed() }
            assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
            eventually("the first instance draws by itself") { TileService.updates.lastOrNull() == TILE_CONNECTED }
            settleTile()
            assertEquals("requested while the first instance lives", before, TileService.listeningRequests.get())
            val renders = TileService.updates.size
            // SystemUI binds the visible tile on request, which creates the service again.
            TileService.onListeningRequest = { TileService.onListeningRequest = null; TileService.bound = VpnQuickTileService() }
            HarnessMain.run { TileService.bound = null; first.onDestroy() }
            eventually("the new instance draws") { TileService.updates.size > renders }
            settleTile()
            assertEquals(TILE_CONNECTED, TileService.updates.last())
            assertEquals(before + 1, TileService.listeningRequests.get())
        }
    }

    // A SystemUI that never lets that instance go is asked as usual again.
    @Test fun anInstanceKeptLongAfterTheDeviceStartedIsRequestedAgain() {
        signIn()
        storeTileProfile()
        soonAfterTheDeviceStarted(30_000) {
            listeningTile(TILE_READY)
            val before = TileService.listeningRequests.get()
            android.os.SystemClock.advancedMillis += 121_000L
            assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
            eventually("tile shows connected") { TileService.updates.lastOrNull() == TILE_CONNECTED }
            assertTrue(TileService.listeningRequests.get() > before)
        }
    }

    // SystemUI saves the tile and shows it after the next start, when the tunnel is long gone.
    @Test fun theTileSavedAsTheDeviceStopsNamesNoTunnel() {
        signIn()
        storeTileProfile()
        listeningTile(TILE_READY)
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        eventually("tile shows connected") { TileService.updates.lastOrNull() == TILE_CONNECTED }
        try {
            // A busy device: the answer to Android waits for the tile, not for a fixed time.
            val drawn = java.util.concurrent.atomic.AtomicInteger()
            val read = Gate("tile profile read").also { HarnessControl.tileProfileReadGate = it }
            try {
                soonAfterTheDeviceStarted(30_000) {
                    HarnessMain.run { VpnQuickTileService.onDeviceStopping(context) { drawn.incrementAndGet() } }
                    read.awaitReached()
                    HarnessMain.drain()
                    assertEquals("the tile still names the tunnel", 0, drawn.get())
                }
            } finally { read.open(); HarnessControl.tileProfileReadGate = null }
            eventually("tile without a tunnel") { TileService.updates.lastOrNull() == TILE_READY }
            eventually("told once drawn") { drawn.get() == 1 }
            // The network goes away before the tunnel: nothing published meanwhile comes back on the tile.
            VpnQuickTileService.requestUpdate(context)
            settleTile()
            assertEquals(TILE_READY, TileService.updates.last())
            assertEquals("told once", 1, drawn.get())
            assertEquals("the tunnel is left to Android", VpnStatus.CONNECTED, bridge.quickTileState().status)
            // The stop of a secondary user, called off with this process alive: its tunnel shows again.
            HarnessMain.run { bridge.onActivityResumed() }
            eventually("tile shows the tunnel again") { TileService.updates.lastOrNull() == TILE_CONNECTED }
        } finally { tileFlag("deviceStopping", false) }
    }

    // No loop: each publication costs at most one reconciling request, and the
    // requests stop once the tile shows the bridge state.
    @Test fun continuousPublicationsKeepTheTileRequestsBounded() {
        signIn()
        storeTileProfile()
        val service = listeningTile(TILE_READY)
        val before = TileService.listeningRequests.get()
        repeat(PUBLICATIONS) { VpnQuickTileService.requestUpdate(context) }
        settleTile()
        val requests = TileService.listeningRequests.get() - before
        assertTrue("listening requests: $requests", requests in PUBLICATIONS..2 * PUBLICATIONS)
        assertEquals(TILE_READY, TileService.updates.last())
        // Without a Tile object nothing renders; a STOP must not restart the cycle.
        TileService.tile = null
        val withoutTile = TileService.listeningRequests.get()
        repeat(PUBLICATIONS) { VpnQuickTileService.requestUpdate(context) }
        HarnessMain.run { service.dispatchStopListening() }
        settleTile()
        val settled = TileService.listeningRequests.get()
        assertTrue("listening requests: ${settled - withoutTile}", settled - withoutTile in PUBLICATIONS..2 * PUBLICATIONS + 1)
        Thread.sleep(500)
        HarnessMain.drain()
        assertEquals("tile requests kept growing", settled, TileService.listeningRequests.get())
    }

    // LANG5: a clicked tile changed its subtitle and kept the state a screen reader says: « Prêt · … » while the
    // operation ran. Below Android 10, where the label says it, it kept the one of the restore being stopped.
    @Test fun aBusyTileSaysTheSameToAScreenReader() {
        android.os.Build.VERSION.SDK_INT = 30
        signIn()
        storeTileProfile()
        val service = listeningTile(TILE_READY)
        assertEquals("string#11[WireGuard, Paris]", TileService.descriptions.last())
        val identity = Gate("tile identity").also { HarnessControl.identityGate = it }
        try {
            HarnessMain.run { service.dispatchClick() }
            identity.awaitReached()
            settleTile()
            assertEquals(TILE_BUSY, TileService.updates.last())
            assertEquals("string#3", TileService.descriptions.last())
        } finally { identity.open() }
        eventually("tile shows connected") { TileService.updates.lastOrNull() == TILE_CONNECTED }
        assertEquals("string#4[WireGuard, Paris]", TileService.descriptions.last())
    }

    @Test fun onAndroid9ABusyTileNoLongerSaysTheRestoreItStops() {
        val service = restorePausedOnAndroid9()
        val before = TileService.updates.size
        HarnessMain.run { service.dispatchClick() }
        eventually("a new render") { TileService.updates.size > before }
        assertEquals("0:null string#2", "${TileService.updates[before]} ${TileService.labels[before]}")
        eventually("stopped in the app") { published() == "idle/null/null" }
        assertTrue(TileService.launches.toString(), TileService.launches.isEmpty())
    }

    // Busy guard: the read that the click's own START began completes while
    // SystemUI still holds the STOP after the busy render; it must not make
    // the tile clickable again before the click's first publication.
    @Test fun busyTileIgnoresTheReadItsOwnClickStarted() {
        signIn()
        storeTileProfile()
        val service = listeningTile(TILE_READY)
        TileService.holdStopAfterUpdate = TILE_BUSY
        val identity = Gate("tile identity").also { HarnessControl.identityGate = it }
        try {
            val read = HarnessMain.run { service.dispatchClick(); pendingTileRead(service) }
            identity.awaitReached()
            kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeout(20_000) { read.join() } }
            assertFalse("the click's own read was cancelled", read.isCancelled)
            settleTile()
            assertEquals(TILE_BUSY, TileService.updates.last())
            HarnessMain.run { service.dispatchClick() }
            assertEquals(1, TileService.droppedClicks.get())
        } finally { identity.open() }
        eventually("tile shows connected") { TileService.updates.lastOrNull() == TILE_CONNECTED }
        settleTile()
        assertEquals(1, TileService.updates.count { it == TILE_BUSY })
        assertEquals(1, HarnessControl.wireGuardConnects)
    }

    // SystemUI unbinds the listening tile without a STOP: the publication it
    // missed while its read was held reaches the instance bound after it.
    @Test fun destroyedTileHandsAMissedPublicationToTheNextInstance() {
        signIn()
        storeTileProfile()
        val old = listeningTile(TILE_READY)
        val next = VpnQuickTileService()
        val before = TileService.listeningRequests.get()
        val read = Gate("tile profile read").also { HarnessControl.tileProfileReadGate = it }
        try {
            HarnessMain.run { old.dispatchStartListening() }
            read.awaitReached()
            SecureKeystoreStore.remove(SecureStorageKeyPolicy.quickTileProfile())
            // One main-thread turn: no read of the old tile can deliver before its destroy.
            HarnessMain.run {
                VpnQuickTileService.requestUpdate(context)
                TileService.bound = next
                old.onDestroy()
            }
        } finally { read.open() }
        eventually("next tile shows the missing profile") { TileService.updates.lastOrNull() == TILE_SETUP }
        settleTile()
        assertEquals(TILE_SETUP, TileService.updates.last())
        assertEquals("SystemUI dropped the publication's START", 1, TileService.swallowedStarts.get())
        assertEquals("the publication plus one request from the destroy", before + 2, TileService.listeningRequests.get())
    }

    // Without a Tile object, a read begun before the click must not move the
    // rendered revision back: the next STOP would request listening in vain.
    @Test fun staleReadWithoutATileRequestsNoListeningAgain() {
        signIn()
        storeTileProfile()
        val service = listeningTile(TILE_READY)
        TileService.tile = null
        val read = Gate("tile profile read").also { HarnessControl.tileProfileReadGate = it }
        val identity = Gate("tile identity").also { HarnessControl.identityGate = it }
        try {
            val stale = HarnessMain.run { service.dispatchStartListening(); pendingTileRead(service) }
            read.awaitReached()
            // A publication after that read began, then a click before the tile refreshes itself.
            TileService.afterListeningRequest = {
                TileService.afterListeningRequest = null
                HarnessMain.post { service.onClick() }
            }
            VpnQuickTileService.requestUpdate(context)
            identity.awaitReached()
            read.open()
            kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeout(20_000) { stale.join() } }
            assertFalse("the stale read was cancelled", stale.isCancelled)
            val requests = TileService.listeningRequests.get()
            HarnessMain.run { service.dispatchStopListening() }
            settleTile()
            assertEquals("a STOP requested listening again", requests, TileService.listeningRequests.get())
        } finally { read.open(); identity.open() }
        eventually("click connected") { bridge.quickTileState().status == VpnStatus.CONNECTED }
        settleTile()
    }

    // OpenVPN network loss (Android 16 VM): onLost decides alone. getAllNetworks
    // can still list the departing network as VALIDATED while the callback runs.
    @Test fun openVpnLossIsHandledWhileTheFrameworkStillListsTheLostNetwork() {
        connectOpenVpn()
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        loseNetwork()
        loseNetwork()
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        eventually("reconnecting published") { sink.events.contains(RECONNECTING) }
        Thread.sleep(2_500) // past the 2 s delay, inside the network wait
        assertEquals(sink.events.toString(), 1, settledEvents().count { it == RECONNECTING })
        assertEquals(0, HarnessControl.openVpnReconnects)
        assertFalse("the TUN hold was released during the wait", "stop" in HarnessControl.openVpnService)
        assertNull(call("disconnect").await().error)
        assertEquals(VpnStatus.IDLE, bridge.quickTileState().status)
        assertEquals("stop", HarnessControl.openVpnService.lastOrNull())
        assertEquals(0, HarnessControl.openVpnReconnects)
    }

    // Wi-Fi to cellular handover: another validated network remains, but Core's
    // socket was connected through the lost one. The restart keeps the TUN held.
    @Test fun openVpnReconnectsWhenWifiIsLostAndCellularRemains() {
        connectOpenVpn()
        loseNetwork()
        eventually("reconnected") { sink.events.count { it == OPENVPN_CONNECTED } == 2 }
        val events = settledEvents()
        assertEquals(events.toString(), listOf(RECONNECTING, OPENVPN_CONNECTED), events.takeLast(2))
        assertEquals(1, HarnessControl.openVpnReconnects)
        assertFalse(registry().snapshot()!!.recoveryConsumed)
        assertEquals(listOf("start(reconnecting=false)", "start(reconnecting=true)"),
            HarnessControl.openVpnService.toList())
    }

    // Repeated outages: each proven reconnect makes the next network change possible.
    @Test fun repeatedNetworkChangesNeverExhaustOpenVpnRecovery() {
        connectOpenVpn()
        for (cycle in 1..3) {
            loseNetwork()
            eventually("reconnect $cycle") { sink.events.count { it == OPENVPN_CONNECTED } == cycle + 1 }
        }
        assertEquals(3, HarnessControl.openVpnReconnects)
        val events = settledEvents()
        assertFalse(events.toString(), events.any { it.endsWith("/openvpn_recovery_exhausted") })
        assertFalse(registry().snapshot()!!.recoveryConsumed)
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
    }

    // A network change never re-arms Core's own failure retry: one per explicit connection. A later
    // interruption ended the session (openvpn_recovery_exhausted) and released the TUN.
    // It now keeps the TUN and waits longer before its restart (30 s), or for a network change.
    @Test fun coreInterruptionsKeepASingleRetryAfterNetworkChanges() {
        connectOpenVpn()
        loseNetwork()
        eventually("network reconnect") { sink.events.count { it == OPENVPN_CONNECTED } == 2 }
        assertFalse(registry().snapshot()!!.recoveryConsumed)
        engine().coreReconnectRequired()
        eventually("failure retry") { sink.events.count { it == OPENVPN_CONNECTED } == 3 }
        assertTrue(registry().snapshot()!!.recoveryConsumed)
        engine().coreReconnectRequired()
        eventually("repeated interruption published") { settledEvents().last() == RECONNECTING }
        Thread.sleep(2_500) // past the 2 s of the single retry
        assertEquals(2, HarnessControl.openVpnReconnects)
        assertFalse("the TUN hold was released", HarnessControl.openVpnService.lastOrNull() == "stop")
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("repeated interruption reconnected", seconds = 3) { sink.events.count { it == OPENVPN_CONNECTED } == 4 }
        assertEquals(3, HarnessControl.openVpnReconnects)
        assertTrue("a repeated interruption gave the failure retry back", registry().snapshot()!!.recoveryConsumed)
        val events = settledEvents()
        assertFalse(events.toString(), events.any { it.endsWith("/openvpn_recovery_exhausted") })
        assertFalse("stop" in HarnessControl.openVpnService)
    }

    // A loss between Core's start and the published CONNECTED is acted on at the proof.
    @Test fun lossDuringOpenVpnStartIsDeliveredOnceProven() {
        signIn()
        val start = Gate("openvpn start").also { HarnessControl.openVpnStartGate = it }
        val connecting = call("connectOpenVpn", openVpnArguments())
        start.awaitReached()
        loseNetwork()
        start.open()
        assertNull(connecting.await().error)
        eventually("reconnected after the proof") { sink.events.count { it == OPENVPN_CONNECTED } == 2 }
        val events = settledEvents()
        assertEquals(events.toString(), listOf(OPENVPN_CONNECTED, RECONNECTING, OPENVPN_CONNECTED),
            events.filter { it == OPENVPN_CONNECTED || it == RECONNECTING })
        assertEquals(1, HarnessControl.openVpnReconnects)
    }

    // Retained TUN (26/11/2026): 2 s, then 30 s without a validated network ended the session and
    // released the TUN, so about 32 s offline sent traffic outside the VPN. The retained TUN now
    // keeps dropping traffic for as long as no network is validated, the resume stays ready, and
    // the network's return (its callback, no polling) reconnects on that interface.
    @Test fun openVpnOutageKeepsTheTunUntilTheNetworkReturns() {
        connectOpenVpn()
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        loseNetwork()
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        eventually("reconnecting published") { sink.events.contains(RECONNECTING) }
        Thread.sleep(33_000) // past the former 2 s + 30 s limit
        assertEquals(0, HarnessControl.openVpnReconnects)
        assertFalse("the TUN hold was released during the outage", "stop" in HarnessControl.openVpnService)
        assertEquals(RECONNECTING, settledEvents().last())
        assertFalse(HarnessControl.notifications.toString(), HarnessControl.notifications.any { it.contains(",ERROR,") })
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("reconnected", seconds = 3) { sink.events.count { it == OPENVPN_CONNECTED } == 2 }
        assertEquals(1, HarnessControl.openVpnReconnects)
        assertEquals(listOf("start(reconnecting=false)", "start(reconnecting=true)"), HarnessControl.openVpnService.toList())
        assertFalse("a network change spent the failure retry", registry().snapshot()!!.recoveryConsumed)
    }

    // A restart that finds no answer (a network blocking the server) used to end the session at
    // its first failure. The TUN stays held: the next try follows a pause (5 s, then longer) that a
    // validated network appearing ends at once.
    @Test fun aFailedRecoveryRestartKeepsTheTunAndTriesAgainAfterANetworkChange() {
        connectOpenVpn()
        HarnessControl.openVpnReconnect = { false }
        loseNetwork()
        eventually("first restart failed") { HarnessControl.openVpnReconnects == 1 }
        awaitRecoveryPause()
        Thread.sleep(500)
        assertEquals(1, HarnessControl.openVpnReconnects)
        assertFalse("the TUN hold was released after a failed restart", "stop" in HarnessControl.openVpnService)
        assertEquals(RECONNECTING, settledEvents().last())
        HarnessControl.openVpnReconnect = { true }
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("reconnected before the 5 s pause ended", seconds = 3) { sink.events.count { it == OPENVPN_CONNECTED } == 2 }
        assertEquals(2, HarnessControl.openVpnReconnects)
        assertEquals(listOf("start(reconnecting=false)", "start(reconnecting=true)", "start(reconnecting=true)"),
            HarnessControl.openVpnService.toList())
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
    }

    // Without a network change, a failed restart is tried again after the pause alone.
    @Test fun aFailedRecoveryRestartIsTriedAgainAfterItsPause() {
        connectOpenVpn()
        HarnessControl.openVpnReconnect = { HarnessControl.openVpnReconnects > 1 }
        loseNetwork()
        eventually("first restart failed") { HarnessControl.openVpnReconnects == 1 }
        eventually("tried again after 5 s", seconds = 9) { sink.events.count { it == OPENVPN_CONNECTED } == 2 }
        assertEquals(2, HarnessControl.openVpnReconnects)
        assertFalse("stop" in HarnessControl.openVpnService)
    }

    // The pause grew with the failures in a row, across networks: a restart that failed after a
    // change of the usable networks paused 10 s, TUN held, on the network just found. It counts
    // from the first again: 5 s.
    @Test fun aRecoveryStartsItsBackoffAgainAfterANetworkChange() {
        connectOpenVpn()
        HarnessControl.openVpnReconnect = { HarnessControl.openVpnReconnects > 2 }
        loseNetwork()
        eventually("first restart failed") { HarnessControl.openVpnReconnects == 1 }
        awaitRecoveryPause() // inside the 5 s pause
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("second restart at the network change", seconds = 3) { HarnessControl.openVpnReconnects == 2 }
        val failedAt = System.nanoTime()
        eventually("reconnected after 5 s, not 10 s", seconds = 8) { sink.events.count { it == OPENVPN_CONNECTED } == 2 }
        val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - failedAt)
        assertTrue("reconnected $elapsed ms after the second failure", elapsed >= 4_000)
        assertEquals(3, HarnessControl.openVpnReconnects)
        assertFalse("stop" in HarnessControl.openVpnService)
    }

    // endOpenVpnRecoveryLocked publishes the state before notifying on the bridge thread.
    // Observing the new tile state alone does not mean that startProtocol has run.
    private fun awaitOpenVpnRecoveryErrorNotification(requiresAction: Boolean) {
        val expected = "startProtocol(OPENVPN,ERROR,reconnecting=false,action=$requiresAction)"
        eventually("notification $expected") { HarnessControl.notifications.contains(expected) }
    }

    // A definitive refusal still ends the session at once and says so: TUN released, resume blocked.
    @Test fun aDefinitiveFailureDuringTheRecoveryStillEndsTheSession() {
        connectOpenVpn()
        HarnessControl.openVpnCertificate = "missing"
        loseNetwork()
        eventually("TUN hold released") { HarnessControl.openVpnService.lastOrNull() == "stop" }
        eventually("error published") { bridge.quickTileState().messageCode == "openvpn_profile_unavailable" }
        assertEquals(VpnStatus.ERROR, bridge.quickTileState().status)
        awaitOpenVpnRecoveryErrorNotification(requiresAction = true)
        assertEquals(0, HarnessControl.openVpnReconnects)
        val record = registry().snapshot()!!
        assertEquals(SystemVpnResumeStatus.BLOCKED, record.status)
        assertEquals("openvpn_profile_unavailable", record.errorCode)
    }

    // The user's stop, another VPN taking the place and a sign-out each end a recovery waiting
    // for a network at once, and release the retained TUN.
    @Test fun aStopARevocationOrASignOutReleasesTheTunHeldForANetwork() {
        for (end in listOf("disconnect", "revocation", "sign-out")) {
            HarnessControl.openVpnService.clear()
            connectOpenVpn()
            com.fuzevpn.android.openvpn.OpenVpnController.network = false
            loseNetwork()
            eventually("$end: reconnecting published") { bridge.quickTileState().messageCode == "openvpn_reconnecting" }
            Thread.sleep(2_500) // past the 2 s settling: waiting for a network
            assertFalse(end, "stop" in HarnessControl.openVpnService)
            when (end) {
                "disconnect" -> assertNull(call("disconnect").await().error)
                "revocation" -> bridge.onVpnHostLost("tun_permission_revoked", bridge.captureHostLoss().first)
                else -> call("storageClearSession", mapOf("reason" to "voluntary")).await()
            }
            eventually("$end: TUN hold released", seconds = 3) { HarnessControl.openVpnService.lastOrNull() == "stop" }
            eventually("$end: tunnel ended", seconds = 3) {
                bridge.quickTileState().status.let { it == VpnStatus.IDLE || it == VpnStatus.ERROR }
            }
            com.fuzevpn.android.openvpn.OpenVpnController.network = true
            Thread.sleep(300)
            assertEquals(end, 0, HarnessControl.openVpnReconnects)
            assertNotEquals(end, VpnStatus.CONNECTING, bridge.quickTileState().status)
        }
    }

    // Another device stored for the account cancels the recovery without a tunnel command: the
    // retained TUN would have held the traffic for good, with nothing left to reconnect it. That
    // tunnel ends and says so; the network's return restarts nothing.
    @Test fun anotherDeviceStoredDuringTheNetworkWaitReleasesTheTun() {
        connectOpenVpn()
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        loseNetwork()
        eventually("reconnecting published") { published() == RECONNECTING }
        Thread.sleep(2_500) // past the 2 s settling: waiting for a network
        assertNull(call("storageWriteCurrentDevice", mapOf("account_id" to ACCOUNT, "device_id" to "device-2")).await().error)
        eventually("TUN hold released", seconds = 3) { HarnessControl.openVpnService.lastOrNull() == "stop" }
        eventually("tunnel ended") { published() == "error/openvpn/openvpn_recovery_exhausted" }
        awaitOpenVpnRecoveryErrorNotification(requiresAction = true)
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        Thread.sleep(300)
        assertEquals(0, HarnessControl.openVpnReconnects)
        assertNull("the device change invalidated the record", registry().snapshot())
    }

    // Core gives up on a server that never answers after ten seconds without a packet, long before the
    // controller's own 30 s: that code is the connection's answer and the error shown, whose text says so.
    // Nothing was proven, so there is nothing to recover and no TUN to hold.
    @Test fun aConnectionToAServerThatNeverAnswersEndsWithThatCause() {
        signIn()
        HarnessControl.openVpnConnect = { false }
        HarnessControl.openVpnFailedStartEvent = "openvpn_reconnect_required"
        assertEquals("openvpn_reconnect_required", call("connectOpenVpn", openVpnArguments()).await().error)
        Thread.sleep(300) // Core's late report handled meanwhile
        assertEquals("error/openvpn/openvpn_reconnect_required", settledEvents().last())
        assertEquals("no other cause meanwhile", setOf("error/openvpn/openvpn_reconnect_required"),
            settledEvents().filter { it.startsWith("error/") }.toSet())
        assertEquals(0, HarnessControl.openVpnReconnects)
        assertFalse(HarnessControl.openVpnService.toString(), "reconnecting" in HarnessControl.openVpnService)
        assertNull("nothing to resume", registry().snapshot())
    }

    // The session can also be lost between Core's CONNECTED and its confirmation: still a failed start.
    @Test fun aConnectionLostBeforeItsProofEndsWithThatCause() {
        signIn()
        HarnessControl.beforeOpenVpnProof = { engine().coreReconnectRequired() }
        assertEquals("openvpn_reconnect_required", call("connectOpenVpn", openVpnArguments()).await().error)
        eventually("the failure shown") { published() == "error/openvpn/openvpn_reconnect_required" }
        assertEquals(listOf("error/openvpn/openvpn_reconnect_required"), settledEvents().filter { it.startsWith("error/") }.distinct())
        assertNull("a recovery was started", bridgeField("recoveryJob"))
    }

    // A restart that found no answer may be reported by Core once that restart gave up: the
    // recovery's own failed start, not an interruption of a session it proved. It neither ends the
    // recovery (formerly openvpn_recovery_exhausted, TUN released) nor starts a second one.
    @Test fun aLateReportOfAFailedRecoveryRestartKeepsTheTun() {
        connectOpenVpn()
        HarnessControl.openVpnReconnect = { false }
        HarnessControl.openVpnFailedStartEvent = "openvpn_reconnect_required"
        loseNetwork()
        eventually("first restart failed") { HarnessControl.openVpnReconnects == 1 }
        awaitRecoveryPause()
        Thread.sleep(600) // both reports handled meanwhile
        assertFalse("the TUN hold was released", "stop" in HarnessControl.openVpnService)
        assertEquals(RECONNECTING, settledEvents().last())
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        HarnessControl.openVpnReconnect = { true }
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("reconnected before the 5 s pause ended", seconds = 3) { sink.events.count { it == OPENVPN_CONNECTED } == 2 }
        assertEquals(2, HarnessControl.openVpnReconnects)
        assertFalse("stop" in HarnessControl.openVpnService)
    }

    // A restart renewed a certificate that was due, then found no answer: the renewed identity
    // was already active, while the resume record and the tile still named the previous one. The
    // next restart (local: the certificate is no longer due) re-arms them for the renewed
    // identity, so the following interruption still recovers instead of releasing the TUN.
    @Test fun aRecoveryRenewalWhoseStartFailedIsArmedByTheNextRestart() {
        connectOpenVpn()
        HarnessControl.openVpnCertificate = "expiring"
        HarnessControl.openVpnConnect = { false }
        loseNetwork()
        eventually("renewal sent and its start failed") {
            HarnessControl.renewalRequests.size == 1 && HarnessControl.openVpnConnects == 2
        }
        awaitRecoveryPause()
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("reconnected locally", seconds = 3) { sink.events.count { it == OPENVPN_CONNECTED } == 2 }
        assertEquals(1, HarnessControl.openVpnReconnects)
        val record = registry().snapshot()!!
        assertEquals(SystemVpnResumeStatus.READY, record.status)
        assertEquals(HarnessControl.RENEWED_OPENVPN_IDENTITY, record.identityFingerprint)
        assertFalse("a network change spent the failure retry", record.recoveryConsumed)
        engine().coreReconnectRequired()
        eventually("the next interruption recovered") { sink.events.count { it == OPENVPN_CONNECTED } == 3 }
        assertFalse("stop" in HarnessControl.openVpnService)
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
        assertEquals(1, HarnessControl.renewalRequests.size)
    }

    // An API that cannot be reached (transport error, timeout) while a due certificate is renewed
    // during a recovery is tried again like a missing network, with the TUN held; it formerly ended
    // the session (openvpn_renewal_required) and released the TUN.
    @Test fun anUnreachableRenewalApiDuringARecoveryKeepsTheTun() {
        connectOpenVpn()
        HarnessControl.openVpnCertificate = "expiring"
        var refusals = 0
        HarnessControl.renewalResponse = {
            if (++refusals == 1) throw com.fuzevpn.android.openvpn.OpenVpnRenewalRefused(
                com.fuzevpn.android.openvpn.OpenVpnRenewalRefused.TRANSPORT)
            HarnessControl.renewedActivation(it)
        }
        loseNetwork()
        eventually("first renewal refused") { refusals == 1 }
        awaitRecoveryPause()
        assertFalse("the TUN hold was released", "stop" in HarnessControl.openVpnService)
        assertEquals(RECONNECTING, settledEvents().last())
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("renewed and reconnected", seconds = 3) { sink.events.count { it == OPENVPN_CONNECTED } == 2 }
        assertEquals(2, HarnessControl.renewalRequests.size)
        assertEquals(HarnessControl.RENEWED_OPENVPN_IDENTITY, registry().snapshot()!!.identityFingerprint)
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
    }

    // A gateway answering 503, 502 or 504 for the API (the backend proxy can) is an API out of
    // reach too: the recovery keeps the TUN and tries again. It formerly ended the session
    // (openvpn_renewal_required), released the TUN and blocked the resume.
    @Test fun aGatewayRefusalOfTheRenewalDuringARecoveryKeepsTheTun() {
        connectOpenVpn()
        HarnessControl.openVpnCertificate = "expiring"
        // Each request is answered by its rank: 503, 502, 504, then the renewed certificate.
        val refusals = listOf(503, 502, 504)
        HarnessControl.renewalResponse = { device ->
            refusals.getOrNull(HarnessControl.renewalRequests.size - 1)?.let { it to "" } ?: HarnessControl.renewedActivation(device)
        }
        loseNetwork()
        for (sent in 1..refusals.size) {
            // The first one after the 2 s settling, each next one at the network change (or, on a machine
            // too slow for that change to find the recovery in its pause, after that pause).
            eventually("renewal $sent refused", seconds = 20) { HarnessControl.renewalRequests.size == sent }
            // One network change (its validation lost, then gained), the recovery's next look held
            // across both reports. Reached, that look shows the refusal was tried again as a missing
            // network: nothing released, nothing published, no other request meanwhile.
            val look = Gate("network look after refusal $sent").also { HarnessControl.networkCheckGate = it }
            com.fuzevpn.android.openvpn.OpenVpnController.network = false
            com.fuzevpn.android.openvpn.OpenVpnController.network = true
            look.awaitReached()
            try {
                assertFalse("the TUN hold was released after $sent", "stop" in HarnessControl.openVpnService)
                assertEquals(RECONNECTING, settledEvents().last())
                assertEquals("one request per network change", sent, HarnessControl.renewalRequests.size)
            } finally {
                look.open()
            }
        }
        eventually("renewed and reconnected", seconds = 3) { sink.events.count { it == OPENVPN_CONNECTED } == 2 }
        assertEquals(4, HarnessControl.renewalRequests.size)
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
        val record = registry().snapshot()!!
        assertEquals(SystemVpnResumeStatus.READY, record.status)
        assertEquals(HarnessControl.RENEWED_OPENVPN_IDENTITY, record.identityFingerprint)
    }

    // Under "Block connections without VPN" (lockdown), Android holds the traffic back after a
    // definitive failure: the error notification does not claim it is unprotected.
    @Test fun aRecoveryFailureUnderLockdownDoesNotClaimTheTrafficIsUnprotected() {
        connectOpenVpn()
        SharedVpnHost.flags = true to true
        HarnessControl.openVpnCertificate = "missing"
        loseNetwork()
        eventually("error published") { bridge.quickTileState().messageCode == "openvpn_profile_unavailable" }
        awaitOpenVpnRecoveryErrorNotification(requiresAction = false)
        assertFalse(HarnessControl.notifications.toString(),
            HarnessControl.notifications.any { it.contains(",ERROR,") && it.endsWith("action=true)") })
    }

    // A connection to another location that fails before it stops the tunnel up (here the VPN
    // consent is gone) leaves that tunnel carrying the traffic: its error notification said the
    // traffic was not protected. Without a tunnel, the same failure still says so.
    @Test fun aConnectionRefusedBeforeStoppingTheTunnelDoesNotClaimTheTrafficIsUnprotected() {
        connectOpenVpn()
        val stops = HarnessControl.openVpnStops
        VpnService.consentIntent = Intent("android.net.vpn.CONSENT")
        HarnessControl.notifications.clear()
        val other = openVpnArguments() + mapOf("location_id" to "location-2", "location_name" to "Lyon")
        assertEquals("vpn_permission_required", call("connectOpenVpn", other).await().error)
        assertEquals("the previous tunnel was stopped", stops, HarnessControl.openVpnStops)
        assertTrue(engine().isConnected())
        assertTrue(HarnessControl.notifications.toString(),
            HarnessControl.notifications.contains("startProtocol(OPENVPN,ERROR,reconnecting=false,action=false)"))
        assertFalse(HarnessControl.notifications.toString(), HarnessControl.notifications.any { it.endsWith("action=true)") })
        VpnService.consentIntent = null
        assertNull(call("disconnect").await().error)
        VpnService.consentIntent = Intent("android.net.vpn.CONSENT")
        HarnessControl.notifications.clear()
        assertEquals("vpn_permission_required", call("connectOpenVpn", other).await().error)
        assertTrue(HarnessControl.notifications.toString(),
            HarnessControl.notifications.contains("startProtocol(OPENVPN,ERROR,reconnecting=false,action=true)"))
    }

    // OpenVPN certificates last 90 days. One that was due (7 days or less left, expired, or a
    // renewal left pending) ended every recovery, tile click and system restore in
    // openvpn_renewal_required until the user opened the application. They now renew it
    // themselves, and the resume is armed again for the identity the renewal created.
    @Test fun networkChangeRenewsACertificateThatIsDue() {
        connectOpenVpn()
        HarnessControl.openVpnCertificate = "expiring"
        loseNetwork()
        eventually("reconnected") { sink.events.count { it == OPENVPN_CONNECTED } == 2 }
        val events = settledEvents()
        assertEquals(events.toString(), listOf(RECONNECTING, OPENVPN_CONNECTED), events.takeLast(2))
        assertEquals(listOf("https://api.fuzevpn.com/v1/devices/$DEVICE/profiles/openvpn/renew Bearer host-test-token"),
            HarnessControl.renewalRequests.toList())
        assertEquals(1, HarnessControl.openVpnCsrRequests)
        assertEquals("the renewed activation did not start Core", 2, HarnessControl.openVpnConnects)
        assertEquals("a local restart used the certificate that was due", 0, HarnessControl.openVpnReconnects)
        // The recovery restart keeps the TUN hold, as a local restart does.
        assertEquals(listOf("start(reconnecting=false)", "start(reconnecting=true)"),
            HarnessControl.openVpnService.toList())
        val record = registry().snapshot()!!
        assertEquals(SystemVpnResumeStatus.READY, record.status)
        assertEquals(HarnessControl.RENEWED_OPENVPN_IDENTITY, record.identityFingerprint)
        assertFalse("a network change spent the failure retry", record.recoveryConsumed)
        // The certificate is valid again: the next change restarts locally, without the API.
        loseNetwork()
        eventually("second reconnect") { sink.events.count { it == OPENVPN_CONNECTED } == 3 }
        assertEquals(1, HarnessControl.renewalRequests.size)
        assertEquals(1, HarnessControl.openVpnReconnects)
    }

    // Arming the resume again for the renewed identity must not give the failure retry back.
    @Test fun aRenewalDuringTheFailureRetryKeepsThatRetrySpent() {
        connectOpenVpn()
        HarnessControl.openVpnCertificate = "expired"
        engine().coreReconnectRequired()
        eventually("renewed and reconnected") { sink.events.count { it == OPENVPN_CONNECTED } == 2 }
        assertEquals(1, HarnessControl.renewalRequests.size)
        val record = registry().snapshot()!!
        assertEquals(HarnessControl.RENEWED_OPENVPN_IDENTITY, record.identityFingerprint)
        assertTrue("re-arming after the renewal gave the failure retry back", record.recoveryConsumed)
        engine().coreReconnectRequired()
        // A repeated interruption: the TUN stays held and the restart waits (30 s or a network change).
        eventually("repeated interruption published") { settledEvents().last() == RECONNECTING }
        Thread.sleep(2_500)
        assertEquals(2, HarnessControl.openVpnConnects)
        assertFalse("stop" in HarnessControl.openVpnService)
        assertEquals(1, HarnessControl.renewalRequests.size)
        assertTrue(registry().snapshot()!!.recoveryConsumed)
    }

    // A tunnel that stays connected until its certificate's end is refused at the next TLS
    // renegotiation, and Core gives that alert as a final failure. The certificate is due: this is
    // one interruption more to renew after, with the interface kept.
    @Test fun aCertificateThatExpiresUnderAConnectedTunnelIsRenewedWithTheInterfaceKept() {
        deviceWithoutAPermanentVpn()
        connectOpenVpn()
        HarnessControl.openVpnCertificate = "expired"
        engine().coreFailure("tls_certificate_expired")
        eventually("renewed and reconnected") { sink.events.count { it == OPENVPN_CONNECTED } == 2 }
        val events = settledEvents()
        assertEquals(events.toString(), listOf(RECONNECTING, OPENVPN_CONNECTED), events.takeLast(2))
        assertFalse("the interface was released", "stop" in HarnessControl.openVpnService)
        assertEquals(1, HarnessControl.renewalRequests.size)
        val record = registry().snapshot()!!
        assertEquals(SystemVpnResumeStatus.READY, record.status)
        assertEquals(HarnessControl.RENEWED_OPENVPN_IDENTITY, record.identityFingerprint)
        // The renewed certificate refused too: nothing here is due any longer, the refusal is final.
        engine().coreFailure("tls_certificate_expired")
        eventually("refusal published") { published() == "error/openvpn/tls_certificate_expired" }
        eventually("interface released") { HarnessControl.openVpnService.lastOrNull() == "stop" }
        assertEquals(1, HarnessControl.renewalRequests.size)
        assertEquals("blocked" to "tls_certificate_expired", shownResume())
    }

    // The witness: a certificate this device holds for valid (a wrong clock on either side) cannot
    // be renewed into an accepted one. The server's refusal stays final.
    @Test fun aRefusalOfACertificateThatIsNotDueStaysFinal() {
        connectOpenVpn()
        engine().coreFailure("tls_certificate_expired")
        eventually("refusal published") { published() == "error/openvpn/tls_certificate_expired" }
        eventually("interface released") { HarnessControl.openVpnService.lastOrNull() == "stop" }
        assertFalse(settledEvents().toString(), settledEvents().contains(RECONNECTING))
        assertEquals(0, HarnessControl.renewalRequests.size)
        assertEquals(SystemVpnResumeStatus.BLOCKED, registry().snapshot()!!.status)
    }

    // The same alert can reach the session while its recovery stops it, after a loss of network: the
    // recovery that is about to renew the certificate must not end on it.
    @Test fun aCertificateRefusedWhileTheRecoveryStopsItsSessionIsStillRenewed() {
        connectOpenVpn()
        HarnessControl.openVpnCertificate = "expired"
        HarnessControl.duringOpenVpnStop = { engine().coreFailure("tls_certificate_expired") }
        loseNetwork()
        eventually("renewed and reconnected") { sink.events.count { it == OPENVPN_CONNECTED } == 2 }
        assertFalse("the interface was released", "stop" in HarnessControl.openVpnService)
        assertEquals(1, HarnessControl.renewalRequests.size)
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
    }

    // The witness: any other final failure received during that stop ends the recovery, whatever the
    // loss of network said first.
    @Test fun aFinalRefusalReceivedWhileTheRecoveryStopsItsSessionEndsIt() {
        connectOpenVpn()
        HarnessControl.duringOpenVpnStop = { engine().coreFailure("tls_alert_bad_certificate") }
        loseNetwork()
        eventually("refusal published") { published() == "error/openvpn/tls_alert_bad_certificate" }
        eventually("interface released") { HarnessControl.openVpnService.lastOrNull() == "stop" }
        assertEquals(0, HarnessControl.openVpnReconnects)
        assertEquals("blocked" to "tls_alert_bad_certificate", shownResume())
    }

    // The interrupted session is refused its signature here, which says nothing of the identity: its recovery
    // goes on. The same refusal of the restarted session is the identity's own, and ends it at once.
    @Test fun anIdentityRefusedToTheRestartedSessionEndsTheRecovery() {
        connectOpenVpn()
        HarnessControl.duringOpenVpnStop = { engine().coreFailure("openvpn_external_pki_failed") }
        HarnessControl.openVpnReconnect = { false }
        HarnessControl.openVpnFailedStartEvent = "openvpn_external_pki_failed"
        loseNetwork()
        eventually("refusal published") { published() == "error/openvpn/openvpn_external_pki_failed" }
        assertIdentityRefusalIsFinal()
    }

    @Test fun anIdentityRefusedAfterARecoveryEndsTheTunnel() {
        connectOpenVpn()
        loseNetwork()
        eventually("reconnected") { sink.events.count { it == OPENVPN_CONNECTED } == 2 }
        engine().coreFailure("openvpn_external_pki_failed")
        eventually("refusal published") { published() == "error/openvpn/openvpn_external_pki_failed" }
        assertIdentityRefusalIsFinal()
    }

    private fun assertIdentityRefusalIsFinal() {
        eventually("interface released") { HarnessControl.openVpnService.lastOrNull() == "stop" }
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        Thread.sleep(2_500) // past the settling delay of a recovery
        assertEquals("started again after the refusal", 1, HarnessControl.openVpnReconnects)
        assertEquals("error/openvpn/openvpn_external_pki_failed", published())
        assertEquals("blocked" to "openvpn_external_pki_failed", shownResume())
    }

    // Whatever the server refuses (a 4xx other than 429) ends as before the automatic renewal: the
    // session stops with a notice and the resume is blocked. The active identity and the pending
    // CSR are kept, so the next start (here the tile) presents the same CSR and never needs the
    // application either.
    @Test fun aRefusedRenewalEndsInRenewalRequiredAndTheNextStartRenewsWithThePendingCsr() {
        connectOpenVpn()
        HarnessControl.openVpnCertificate = "expiring"
        HarnessControl.renewalResponse = { 403 to """{"error":"forbidden","message":"m"}""" }
        loseNetwork()
        eventually("renewal refused") { bridge.quickTileState().messageCode == "openvpn_renewal_required" }
        eventually("TUN hold released") { HarnessControl.openVpnService.lastOrNull() == "stop" }
        awaitOpenVpnRecoveryErrorNotification(requiresAction = true)
        val events = settledEvents()
        assertEquals(events.toString(), "error/openvpn/openvpn_renewal_required", events.last())
        val record = registry().snapshot()!!
        assertEquals(SystemVpnResumeStatus.BLOCKED, record.status)
        assertEquals("openvpn_renewal_required", record.errorCode)
        assertEquals("the active identity changed without a certificate", WireGuardController.IDENTITY, HarnessControl.openVpnIdentity)
        assertTrue("the pending CSR was dropped", HarnessControl.openVpnRenewalPending)
        assertEquals(1, HarnessControl.openVpnConnects)
        assertEquals(0, HarnessControl.openVpnReconnects)
        HarnessControl.renewalResponse = { HarnessControl.renewedActivation(it) }
        await(clickTile(), "tile callback")
        assertEquals(listOf<String?>(null), tileCallbacks.toList())
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
        assertEquals(2, HarnessControl.renewalRequests.size)
        assertEquals(0, HarnessControl.openVpnReconnects)
        assertEquals(HarnessControl.RENEWED_OPENVPN_IDENTITY, registry().snapshot()!!.identityFingerprint)
    }

    @Test fun aTileClickRenewsAnExpiredCertificateInsteadOfOpeningTheApplication() {
        connectOpenVpn()
        assertNull(call("disconnect").await().error)
        HarnessControl.openVpnCertificate = "expired"
        HarnessControl.renewalResponse = { HarnessControl.renewedActivation(it, "10.9.0.7/32") }
        await(clickTile(), "tile callback")
        assertEquals(listOf<String?>(null), tileCallbacks.toList())
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
        assertEquals(VpnProtocol.OPENVPN, bridge.quickTileState().protocol)
        assertEquals(1, HarnessControl.renewalRequests.size)
        assertEquals(0, HarnessControl.openVpnReconnects)
        assertTrue(TileService.launches.toString(), TileService.launches.isEmpty())
        // The tile and the resume describe the tunnel network of the renewed activation.
        val stored = QuickTileProfile.decode(SecureKeystoreStore.raw(SecureStorageKeyPolicy.quickTileProfile())!!)!!
        assertEquals(TunnelNetworkSpec.ipv4("10.9.0.7/32", listOf("0.0.0.0/0")), stored.openVpnNetwork)
        val record = registry().snapshot()!!
        assertEquals(SystemVpnResumeStatus.READY, record.status)
        assertEquals(stored, record.profile)
        assertEquals(HarnessControl.RENEWED_OPENVPN_IDENTITY, record.identityFingerprint)
        assertFalse(record.recoveryConsumed)
    }

    // The renewal needs a physical network of its own: without one the notice names the network.
    @Test fun aRenewalWithoutAPhysicalNetworkIsReportedAsNetworkUnavailable() {
        connectOpenVpn()
        assertNull(call("disconnect").await().error)
        HarnessControl.openVpnCertificate = "expired"
        HarnessControl.renewalResponse = {
            throw com.fuzevpn.android.openvpn.OpenVpnRenewalRefused(com.fuzevpn.android.openvpn.OpenVpnRenewalRefused.NETWORK)
        }
        await(clickTile(), "tile callback")
        assertEquals(listOf<String?>("network_unavailable"), tileCallbacks.toList())
        assertEquals(VpnStatus.ERROR, bridge.quickTileState().status)
        assertEquals("network_unavailable", bridge.quickTileState().messageCode)
        assertEquals(1, HarnessControl.openVpnConnects)
        assertTrue("the pending CSR was dropped", HarnessControl.openVpnRenewalPending)
    }

    // A slow server must not hold the tunnel mutex against the user: the request is abandoned
    // at the receipt of the next command, and its CSR stays pending for the next attempt.
    @Test fun aStopReceivedDuringTheRenewalRequestIsNotKeptWaiting() {
        connectOpenVpn()
        HarnessControl.openVpnCertificate = "expiring"
        HarnessControl.renewalHold = true
        try {
            loseNetwork()
            eventually("renewal request sent") { HarnessControl.renewalRequests.size == 1 }
            assertNull(call("disconnect").await().error)
            assertEquals(VpnStatus.IDLE, bridge.quickTileState().status)
        } finally { HarnessControl.renewalHold = false }
        assertEquals(1, HarnessControl.openVpnConnects)
        assertNull("tombstone", registry().snapshot())
        assertTrue("the pending CSR was dropped", HarnessControl.openVpnRenewalPending)
        Thread.sleep(300)
        val events = settledEvents()
        assertEquals(events.toString(), "idle/null/null", events.last())
        assertFalse(events.toString(), events.any { it.endsWith("/openvpn_renewal_required") })
    }

    // « Se déconnecter » ended the resume record first: on a full device, or with a Keystore that fails, that
    // write was refused and the engine never stopped, press after press, from the app as from the tile. The
    // tunnel stops whatever the storage answers. A Keystore that cannot encrypt still deletes the record: the
    // stop then succeeds, nothing left to restore. On a full device the error says so, without a tunnel.
    @Test fun aStopEndsTheTunnelWhateverTheStorageAnswers() {
        for (openVpn in listOf(false, true)) for (command in listOf("disconnectByUser", "tile")) {
            for (fullDevice in listOf(false, true)) {
                val case = "openVpn=$openVpn $command fullDevice=$fullDevice"
                deviceWithoutAPermanentVpn()
                val protocol = if (openVpn) "openvpn" else "wireguard"
                if (openVpn) connectOpenVpn() else {
                    signIn()
                    assertNull(case, call("connectWireGuard", wireGuardArguments()).await().error)
                }
                val stops = HarnessControl.openVpnStops to HarnessControl.wireGuardStops
                HarnessControl.writeFailure = "secure_storage_write_failed"
                if (fullDevice) HarnessControl.deleteFailure = "secure_storage_write_failed"
                tileCallbacks.clear()
                val error = if (command == "tile") {
                    await(clickTile(), "tile callback")
                    tileCallbacks.single()
                } else call(command).await().error
                assertEquals(case, "secure_storage_write_failed".takeIf { fullDevice }, error)
                assertNull(case, bridgeField("activeProtocol"))
                assertEquals(case, 1, if (openVpn) HarnessControl.openVpnStops - stops.first else HarnessControl.wireGuardStops - stops.second)
                assertEquals(case, if (fullDevice) "error/$protocol/secure_storage_write_failed" else "idle/null/null", published())
                assertNull("$case: an error that still names a tunnel", bridge.quickTileState().locationId)
                assertEquals(case, if (fullDevice) "blocked" to "secure_storage_write_failed" else "unavailable" to null, shownResume())
                assertEquals(case, fullDevice, SecureKeystoreStore.raw(SecureStorageKeyPolicy.systemVpnResume()) != null)
                HarnessMain.drain()
                assertNotEquals("$case: a restart armed", true, HarnessControl.sentinel.lastOrNull())
                HarnessControl.writeFailure = null
                HarnessControl.deleteFailure = null
                assertNull(case, call("disconnect").await().error)
                assertEquals(case, "idle/null/null", published())
                assertNull("$case: left to restore", registry().snapshot())
            }
        }
    }

    // The same stop made in Android's VPN settings, where « Se déconnecter » leads on Android 8 and 9 and
    // with a permanent VPN: Android closed the interface, the engine stayed active behind it.
    @Test fun aStopMadeInAndroidsSettingsEndsTheEngineWhateverTheStorageAnswers() {
        for (openVpn in listOf(false, true)) for (sdk in listOf(28, 34)) for (fullDevice in listOf(false, true)) {
            val case = "openVpn=$openVpn sdk=$sdk fullDevice=$fullDevice"
            deviceWithoutAPermanentVpn()
            android.os.Build.VERSION.SDK_INT = sdk
            SharedVpnHost.flags = if (sdk == 28) null to null else true to false
            val protocol = if (openVpn) "openvpn" else "wireguard"
            if (openVpn) connectOpenVpn() else {
                signIn()
                assertNull(case, call("connectWireGuard", wireGuardArguments()).await().error)
            }
            val stops = HarnessControl.openVpnStops to HarnessControl.wireGuardStops
            assertNull(case, call("openVpnSettings").await().error)
            HarnessControl.writeFailure = "secure_storage_write_failed"
            if (fullDevice) HarnessControl.deleteFailure = "secure_storage_write_failed"
            HarnessMain.run { bridge.onVpnHostLost("tun_permission_revoked", bridge.captureHostLoss().first) }
            eventually("$case: the engine stopped") { bridgeField("activeProtocol") == null }
            HarnessControl.hostRunning = false
            hostDestroyed() // a revoked service is destroyed next
            val end = if (fullDevice) "error/$protocol/secure_storage_write_failed" else "idle/null/null"
            eventually("$case: $end, not ${published()}") { published() == end }
            assertEquals(case, 1, if (openVpn) HarnessControl.openVpnStops - stops.first else HarnessControl.wireGuardStops - stops.second)
            HarnessMain.drain()
            assertNotEquals("$case: a restart armed", true, HarnessControl.sentinel.lastOrNull())
            HarnessControl.writeFailure = null
            HarnessControl.deleteFailure = null
            assertNull(case, call("disconnect").await().error)
            assertEquals(case, "idle/null/null", published())
        }
    }

    // The stop that comes before a change of tunnel is not the user's: refused by the storage, it leaves the
    // tunnel in place, with its record, rather than no protection and nothing that could be connected.
    @Test fun aStopBeforeAChangeTheStorageRefusesLeavesTheTunnelInPlace() {
        for (openVpn in listOf(false, true)) {
            if (openVpn) connectOpenVpn() else {
                signIn()
                assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
            }
            val connected = published()
            HarnessControl.writeFailure = "secure_storage_write_failed"
            assertEquals("secure_storage_write_failed", call("disconnect").await().error)
            assertEquals(connected, published())
            assertNotNull(bridgeField("activeProtocol"))
            HarnessControl.writeFailure = null
            assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
            assertNull(call("disconnect").await().error)
        }
    }

    // The receipt of a stop withdraws the recovery at once. A stop that then failed on its resume record
    // stopped nothing, and nothing was left to end or to reconnect the tunnel: « Reconnexion… » and the
    // traffic held for good, even with the network back. The stop ends that tunnel itself, and the withdrawn
    // recovery, over before or after its answer, with a copy of the interface or without one, adds nothing.
    @Test fun aStopTheStorageRefusesEndsTheRecoveryThatEndedBeforeItsAnswer() =
        aStopTheStorageRefusesDuringARecovery(recoveryEndsFirst = true, interfaceHeld = true)
    @Test fun aStopTheStorageRefusesEndsTheRecoveryThatEndsAfterItsAnswer() =
        aStopTheStorageRefusesDuringARecovery(recoveryEndsFirst = false, interfaceHeld = true)
    @Test fun aStopTheStorageRefusesEndsTheRecoveryWithoutItsInterface() =
        aStopTheStorageRefusesDuringARecovery(recoveryEndsFirst = true, interfaceHeld = false)
    @Test fun aStopTheStorageKeepsRefusingEndsTheRecoveryWithThatCause() =
        aStopTheStorageRefusesDuringARecovery(recoveryEndsFirst = true, interfaceHeld = true, storageBack = false)

    private fun aStopTheStorageRefusesDuringARecovery(recoveryEndsFirst: Boolean, interfaceHeld: Boolean, storageBack: Boolean = true) {
        deviceWithoutAPermanentVpn()
        connectOpenVpn()
        HarnessControl.openVpnHoldsInterface = interfaceHeld
        val look = Gate("the recovery's first look").also { HarnessControl.networkCheckGate = it }
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        loseNetwork()
        look.awaitReached()
        val recovery = bridgeField("recoveryJob") as kotlinx.coroutines.Job
        HarnessControl.writeFailure = "secure_storage_write_failed"
        HarnessControl.deleteFailure = "secure_storage_write_failed"
        val stop = ResultProbe()
        val answer = Gate("the stop's answer, not delivered yet")
        try {
            HarnessMain.post {
                bridge.onMethodCall(MethodCall("disconnectByUser", null), stop)
                answer.hold()
            }
            answer.awaitReached()
            if (recoveryEndsFirst) {
                look.open()
                eventually("withdrawn recovery ended") { recovery.isCompleted }
                Thread.sleep(200) // its cleanup, queued behind the stop
            }
        } finally { answer.open() }
        assertEquals("secure_storage_write_failed", stop.await().error)
        if (storageBack) HarnessControl.writeFailure = null
        if (storageBack) HarnessControl.deleteFailure = null
        look.open()
        eventually("the tunnel ended") {
            published().startsWith("error/openvpn/") && HarnessControl.openVpnService.lastOrNull() == "stop"
        }
        if (!storageBack) assertEquals("error/openvpn/secure_storage_write_failed", published())
        assertNull(bridgeField("activeProtocol"))
        assertFalse(engine().isConnected())
        assertEquals("blocked", shownResume().first)
        HarnessControl.writeFailure = null
        HarnessControl.deleteFailure = null
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        Thread.sleep(300)
        assertEquals("reconnected after the stop", 0, HarnessControl.openVpnReconnects)
        assertTrue(published(), published().startsWith("error/openvpn/"))
        assertEquals(0, (bridgeField("processRestartHolds") as java.util.concurrent.atomic.AtomicInteger).get())
        assertNull(call("disconnect").await().error)
        assertEquals("idle/null/null", published())
        assertNull("nothing left to restore", registry().snapshot())
    }

    // The stop that comes before a change still ends its record first. Refused there during a recovery, it
    // stops nothing itself: the recovery it withdrew ends the tunnel, before or after that answer.
    @Test fun aStopBeforeAChangeTheStorageRefusesEndsTheRecoveryItWithdrew() {
        for ((endsFirst, held, back) in listOf(Triple(true, true, true), Triple(false, true, true), Triple(true, false, true), Triple(true, true, false))) {
            val case = "endsFirst=$endsFirst held=$held back=$back"
            deviceWithoutAPermanentVpn()
            com.fuzevpn.android.openvpn.OpenVpnController.network = true
            HarnessControl.openVpnHoldsInterface = true
            connectOpenVpn()
            HarnessControl.openVpnService.clear()
            HarnessControl.openVpnHoldsInterface = held
            val look = Gate("the recovery's first look").also { HarnessControl.networkCheckGate = it }
            com.fuzevpn.android.openvpn.OpenVpnController.network = false
            loseNetwork()
            look.awaitReached()
            val recovery = bridgeField("recoveryJob") as kotlinx.coroutines.Job
            HarnessControl.writeFailure = "secure_storage_write_failed"
            val stop = ResultProbe()
            val answer = Gate("the stop's answer, not delivered yet")
            try {
                HarnessMain.post { bridge.onMethodCall(MethodCall("disconnect", null), stop); answer.hold() }
                answer.awaitReached()
                if (endsFirst) {
                    look.open()
                    eventually("$case: withdrawn recovery ended") { recovery.isCompleted }
                    Thread.sleep(200) // its cleanup, queued behind the stop
                }
            } finally { answer.open() }
            assertEquals(case, "secure_storage_write_failed", stop.await().error)
            if (back) HarnessControl.writeFailure = null
            look.open()
            eventually("$case: the tunnel ended") {
                published().startsWith("error/openvpn/") && HarnessControl.openVpnService.lastOrNull() == "stop"
            }
            assertNull(case, bridgeField("activeProtocol"))
            assertEquals(case, "blocked", shownResume().first)
            HarnessControl.writeFailure = null
            assertNull(case, call("disconnect").await().error)
        }
    }

    // The same stop from the tile, which publishes the failure itself: that error stayed over a tunnel
    // nobody ended, its interface dropping all traffic.
    @Test fun aTileStopTheStorageRefusesEndsTheRecoveryItWithdrew() {
        deviceWithoutAPermanentVpn()
        connectOpenVpn()
        openVpnRecoveryWaitingForANetwork()
        HarnessControl.writeFailure = "secure_storage_write_failed"
        HarnessControl.deleteFailure = "secure_storage_write_failed"
        await(clickTile(), "tile callback")
        HarnessControl.writeFailure = null
        HarnessControl.deleteFailure = null
        assertEquals(listOf<String?>("secure_storage_write_failed"), tileCallbacks.toList())
        eventually("the tunnel ended") { HarnessControl.openVpnService.lastOrNull() == "stop" }
        eventually("activity ended") { bridgeField("activeProtocol") == null }
        HarnessMain.drain()
        assertEquals("error/openvpn/secure_storage_write_failed", published())
        assertEquals("blocked", shownResume().first)
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        Thread.sleep(300)
        assertEquals("reconnected after the stop", 0, HarnessControl.openVpnReconnects)
    }

    // A stop received as the recovery begins withdraws a job that has not run yet, and never will: a
    // cleanup written at the end of that job would never happen. Every thread of the bridge's pool is
    // busy between the recovery's announcement and its first step.
    @Test fun aRecoveryWithdrawnBeforeItRanIsEndedAllTheSame() {
        connectOpenVpn()
        val busy = java.util.concurrent.CountDownLatch(1)
        HarnessControl.onOpenVpnServiceUpdate = {
            val pool = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO)
            repeat(maxOf(64, Runtime.getRuntime().availableProcessors())) { pool.launch { busy.await(20, TimeUnit.SECONDS) } }
        }
        val stop: ResultProbe
        try {
            loseNetwork()
            eventually("reconnecting published") { published() == RECONNECTING }
            eventually("recovery launched") { bridgeField("recoveryJob") != null }
            HarnessControl.writeFailure = "secure_storage_write_failed"
            stop = call("disconnect")
        } finally { busy.countDown() }
        assertEquals("secure_storage_write_failed", stop.await().error)
        HarnessControl.writeFailure = null
        eventually("the tunnel ended") {
            published().startsWith("error/openvpn/") && HarnessControl.openVpnService.lastOrNull() == "stop"
        }
        assertEquals("stopped once", 1, HarnessControl.openVpnStops)
        assertEquals(0, HarnessControl.openVpnReconnects)
    }

    // A connection refused before it stopped anything leaves the tunnel in place its record (audit
    // 9/12, B5): a tunnel being recovered keeps its recovery too. It stayed withdrawn, the interface
    // held and dropping all traffic with nothing left to reconnect it.
    @Test fun aRefusedConnectionLeavesTheTunnelInPlaceItsRecovery() {
        deviceWithoutAPermanentVpn()
        connectOpenVpn()
        openVpnRecoveryWaitingForANetwork()
        val target = mapOf("account_id" to ACCOUNT, "device_id" to DEVICE, "location_id" to "location-1", "transport" to "auto")
        assertEquals("cached_profile_unavailable", call("connectCachedWireGuard", target).await().error)
        eventually("the recovery goes on") { published() == RECONNECTING }
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("reconnected") { published() == OPENVPN_CONNECTED }
        assertFalse("the interface was released", "stop" in HarnessControl.openVpnService)
        assertEquals(1, HarnessControl.openVpnReconnects)
        // That tunnel is protected again as before: its next loss of network is followed too.
        loseNetwork()
        eventually("reconnected again") { HarnessControl.openVpnReconnects == 2 && published() == OPENVPN_CONNECTED }
    }

    // The same refusal while a recovery that renewed the certificate waits to try again: the resume record
    // still names the replaced identity, and the recovery that goes on is the one that must arm the new one.
    @Test fun aRefusedConnectionLeavesARenewedRecoveryGoingOn() {
        deviceWithoutAPermanentVpn()
        connectOpenVpn()
        HarnessControl.openVpnCertificate = "expiring"
        HarnessControl.openVpnConnect = { false }
        loseNetwork()
        eventually("renewal sent and its start failed") {
            HarnessControl.renewalRequests.size == 1 && HarnessControl.openVpnConnects == 2
        }
        awaitRecoveryPause()
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        assertEquals("cached_profile_unavailable", call("connectCachedWireGuard", refusedConnection()).await().error)
        assertRenewedRecoveryGoesOn()
    }

    // It can also come while that recovery's restart awaits its handshake, the renewed identity already stored:
    // the wait it withdraws ends without an answer, as the controller's does.
    @Test fun aRefusedConnectionDuringARenewedRestartLeavesTheRecoveryGoingOn() {
        deviceWithoutAPermanentVpn()
        connectOpenVpn()
        HarnessControl.openVpnCertificate = "expiring"
        val handshake = Gate("the renewed restart's handshake")
        HarnessControl.openVpnConnect = { handshake.hold(); throw kotlinx.coroutines.CancellationException("withdrawn") }
        loseNetwork()
        handshake.awaitReached()
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        val refused = call("connectCachedWireGuard", refusedConnection())
        handshake.open()
        assertEquals("cached_profile_unavailable", refused.await().error)
        assertRenewedRecoveryGoesOn()
    }

    // The same refusal while the recovery pauses after a restart that a silent server left without an answer:
    // Core's own timeout is the last session's failure, and no refusal that ends the recovery going on.
    @Test fun aRefusedConnectionAfterARestartWithoutAnAnswerLeavesTheRecoveryGoingOn() {
        deviceWithoutAPermanentVpn()
        connectOpenVpn()
        HarnessControl.openVpnReconnect = { false }
        HarnessControl.openVpnFailedStartEvent = "openvpn_connection_timeout"
        loseNetwork()
        eventually("restart left without an answer") { HarnessControl.openVpnReconnects == 1 }
        awaitRecoveryPause()
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        HarnessControl.openVpnReconnect = { true }
        assertEquals("cached_profile_unavailable", call("connectCachedWireGuard", refusedConnection()).await().error)
        eventually("the recovery starts again") { published() == RECONNECTING }
        Thread.sleep(500) // the time of that recovery to stop the engine
        assertEquals("the recovery goes on", RECONNECTING, settledEvents().last())
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("reconnected") { published() == OPENVPN_CONNECTED }
        assertFalse("the interface was released", "stop" in HarnessControl.openVpnService)
    }

    /** A connection refused before it stops anything: no profile is kept for it. */
    private fun refusedConnection() =
        mapOf("account_id" to ACCOUNT, "device_id" to DEVICE, "location_id" to "location-1", "transport" to "auto")

    /** Without a network: the recovery whose restart renewed the identity waits for one, then proves and arms that identity. */
    private fun assertRenewedRecoveryGoesOn() {
        eventually("the recovery starts again") { published() == RECONNECTING }
        Thread.sleep(500) // the time of that recovery to be admitted
        assertEquals("the recovery goes on", RECONNECTING, settledEvents().last())
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("reconnected") { sink.events.count { it == OPENVPN_CONNECTED } == 2 }
        assertEquals("renewed once", 1, HarnessControl.renewalRequests.size)
        assertFalse("the interface was released", "stop" in HarnessControl.openVpnService)
        assertEquals("only the refusal is shown", listOf("error/openvpn/cached_profile_unavailable"),
            settledEvents().filter { it.startsWith("error/") })
        val record = registry().snapshot()!!
        assertEquals(SystemVpnResumeStatus.READY, record.status)
        assertEquals(HarnessControl.RENEWED_OPENVPN_IDENTITY, record.identityFingerprint)
        // Armed for the renewed identity, the tunnel follows its next loss of network too.
        loseNetwork()
        eventually("the next loss recovered") { sink.events.count { it == OPENVPN_CONNECTED } == 3 }
    }

    // The user's stop wins over a connection refused after it: nothing starts again.
    @Test fun aRefusedConnectionAfterAFailedStopRestartsNothing() {
        deviceWithoutAPermanentVpn()
        connectOpenVpn()
        openVpnRecoveryWaitingForANetwork()
        HarnessControl.writeFailure = "secure_storage_write_failed"
        val target = mapOf("account_id" to ACCOUNT, "device_id" to DEVICE, "location_id" to "location-1", "transport" to "auto")
        val stop = call("disconnect")
        assertNotNull(call("connectCachedWireGuard", target).await().error)
        assertNotNull(stop.await().error)
        HarnessControl.writeFailure = null
        eventually("the tunnel ended") { HarnessControl.openVpnService.lastOrNull() == "stop" }
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        Thread.sleep(2_500) // past the settling delay of a recovery
        assertEquals("the stopped tunnel came back", 0, HarnessControl.openVpnReconnects)
        assertTrue(published(), published().startsWith("error/"))
    }

    // The cleanup of a withdrawn recovery can come late, here once another tunnel took the place and lost
    // its own network: it must not end the recovery of that one.
    @Test fun theCleanupOfAWithdrawnRecoveryLeavesTheRecoveryOfTheNextTunnelAlone() {
        connectOpenVpn()
        val late = Gate("the first recovery's look").also { HarnessControl.networkCheckGate = it }
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        loseNetwork()
        late.awaitReached()
        val withdrawn = bridgeField("recoveryJob") as kotlinx.coroutines.Job
        try {
            assertNull(call("connectOpenVpn", openVpnArguments()).await().error)
            loseNetwork()
            eventually("the second tunnel recovers") { published() == RECONNECTING }
        } finally { late.open() }
        joinJob(withdrawn)
        Thread.sleep(300)
        assertEquals(RECONNECTING, published())
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("reconnected") { published() == OPENVPN_CONNECTED }
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
    }

    // It can also come between the loss of that tunnel's session and its report: that report recovers it.
    @Test fun theCleanupOfAWithdrawnRecoveryLeavesTheNextTunnelToItsOwnFailure() {
        connectOpenVpn()
        val late = Gate("the first recovery's look").also { HarnessControl.networkCheckGate = it }
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        loseNetwork()
        late.awaitReached()
        val withdrawn = bridgeField("recoveryJob") as kotlinx.coroutines.Job
        try {
            assertNull(call("connectOpenVpn", openVpnArguments() + ("location_id" to "location-2")).await().error)
            com.fuzevpn.android.openvpn.OpenVpnController.network = true
            HarnessControl.openVpnCoreConnected = false
        } finally { late.open() }
        joinJob(withdrawn)
        Thread.sleep(300)
        assertEquals(OPENVPN_CONNECTED, published())
        HarnessControl.openVpnCoreConnected = true
        engine().coreReconnectRequired()
        eventually("the second tunnel recovered") { HarnessControl.openVpnReconnects == 1 && published() == OPENVPN_CONNECTED }
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
    }

    // The API counts six profile creations or renewals an hour per device. Its 429 now names the
    // seconds left in that hour (Retry-After): nothing is sent before, neither by the next
    // recovery, tile click or restore nor by the application, which reads the same deadline. A
    // tile click (no recovery, no restore) publishes the refusal with that deadline.
    @Test fun aRateLimitedRenewalSendsNothingBeforeItsRetryAfter() {
        connectOpenVpn()
        assertNull(call("disconnect").await().error)
        HarnessControl.openVpnCertificate = "expiring"
        HarnessControl.renewalResponse = { 429 to """{"error":"rate_limited","message":"m"}""" }
        HarnessControl.renewalRetryAfter = "2"
        await(clickTile(), "tile callback")
        assertEquals(listOf<String?>("openvpn_renewal_rate_limited"), tileCallbacks.toList())
        assertEquals(1, HarnessControl.renewalRequests.size)
        val events = settledEvents()
        assertEquals(events.toString(), "error/openvpn/openvpn_renewal_rate_limited", events.last())
        // Flutter says how long to wait: the deadline travels with the error.
        val retryAt = (call("getState").await().value as Map<*, *>)["retry_at"] as? Long
        val now = System.currentTimeMillis()
        assertTrue("retry_at $retryAt", retryAt != null && retryAt in now..now + 2_000)
        assertTrue("the pending CSR was dropped", HarnessControl.openVpnRenewalPending)
        val status = call("getOpenVpnCertificateStatus", mapOf("account_id" to ACCOUNT, "device_id" to DEVICE)).await()
        assertTrue(status.value.toString(), ((status.value as Map<*, *>)["retry_after_seconds"] as? Int) in 1..2)
        HarnessControl.renewalResponse = { HarnessControl.renewedActivation(it) }
        await(clickTile(), "second tile callback")
        assertEquals(listOf("openvpn_renewal_rate_limited", "openvpn_renewal_rate_limited"), tileCallbacks.toList())
        assertEquals("a renewal was sent before Retry-After", 1, HarnessControl.renewalRequests.size)
        Thread.sleep(2_100)
        await(clickTile(), "third tile callback")
        assertEquals(listOf("openvpn_renewal_rate_limited", "openvpn_renewal_rate_limited", null), tileCallbacks.toList())
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
        assertEquals(2, HarnessControl.renewalRequests.size)
        val open = call("getOpenVpnCertificateStatus", mapOf("account_id" to ACCOUNT, "device_id" to DEVICE)).await()
        assertFalse(open.value.toString(), (open.value as Map<*, *>).containsKey("retry_after_seconds"))
    }

    // The same 429 during a recovery ended it: TUN released, resume blocked, traffic outside the
    // VPN for a wait the client could sit out. The TUN now stays held until the Retry-After, a
    // network change sends nothing earlier, and the renewal sent then reconnects.
    @Test fun aRateLimitedRenewalDuringARecoveryWaitsForItsRetryAfterWithTheTunHeld() {
        connectOpenVpn()
        HarnessControl.openVpnCertificate = "expiring"
        HarnessControl.renewalResponse = { 429 to """{"error":"rate_limited","message":"m"}""" }
        HarnessControl.renewalRetryAfter = "3"
        loseNetwork()
        eventually("renewal refused") { HarnessControl.renewalRequests.size == 1 }
        val refusedAt = System.nanoTime()
        Thread.sleep(300)
        HarnessControl.renewalResponse = { HarnessControl.renewedActivation(it) }
        assertFalse("the TUN hold was released", "stop" in HarnessControl.openVpnService)
        assertEquals(RECONNECTING, settledEvents().last())
        // A network change ends no wait the API set: the next restart finds the deadline and waits again.
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        Thread.sleep(1_000)
        assertEquals("a renewal was sent before Retry-After", 1, HarnessControl.renewalRequests.size)
        assertFalse("the TUN hold was released", "stop" in HarnessControl.openVpnService)
        eventually("renewed and reconnected after Retry-After", seconds = 6) {
            sink.events.count { it == OPENVPN_CONNECTED } == 2
        }
        assertTrue("reconnected before Retry-After", System.nanoTime() - refusedAt >= TimeUnit.MILLISECONDS.toNanos(2_500))
        assertEquals(2, HarnessControl.renewalRequests.size)
        assertFalse("stop" in HarnessControl.openVpnService)
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
        val record = registry().snapshot()!!
        assertEquals(SystemVpnResumeStatus.READY, record.status)
        assertEquals(HarnessControl.RENEWED_OPENVPN_IDENTITY, record.identityFingerprint)
    }

    // A 429 the application received holds the renewals made without it, for that device only.
    @Test fun aDeadlineTheApplicationReceivedHoldsTheRenewalsMadeWithoutIt() {
        connectOpenVpn()
        assertNull(call("disconnect").await().error)
        HarnessControl.openVpnCertificate = "expired"
        val defer = mapOf("account_id" to ACCOUNT, "device_id" to DEVICE, "retry_after_seconds" to 1_800)
        assertNull(call("deferOpenVpnProfileRequests", defer).await().error)
        val status = call("getOpenVpnCertificateStatus", mapOf("account_id" to ACCOUNT, "device_id" to DEVICE)).await()
        assertTrue(status.value.toString(), ((status.value as Map<*, *>)["retry_after_seconds"] as? Int) in 1_799..1_800)
        val other = call("getOpenVpnCertificateStatus", mapOf("account_id" to ACCOUNT, "device_id" to "device-2")).await()
        assertFalse(other.value.toString(), (other.value as Map<*, *>).containsKey("retry_after_seconds"))
        await(clickTile(), "tile callback")
        assertEquals(listOf<String?>("openvpn_renewal_rate_limited"), tileCallbacks.toList())
        assertEquals(0, HarnessControl.renewalRequests.size)
        assertEquals(VpnStatus.ERROR, bridge.quickTileState().status)
        for (seconds in listOf(0, -1, "60", null)) {
            val refused = call("deferOpenVpnProfileRequests", defer + ("retry_after_seconds" to seconds)).await()
            assertEquals("$seconds", "invalid_arguments", refused.error)
        }
    }

    // SYS04: a click that such a delay refuses had already revoked another app's VPN (prepare), stopped the
    // resume record and started the service. The delay is known before all that.
    @Test fun aClickHeldByAKnownDelayPreparesNothingAndStartsNothing() {
        connectOpenVpn()
        assertNull(call("disconnectByUser").await().error)
        HarnessControl.openVpnCertificate = "expiring"
        val defer = mapOf("account_id" to ACCOUNT, "device_id" to DEVICE, "retry_after_seconds" to 600)
        assertNull(call("deferOpenVpnProfileRequests", defer).await().error)
        HarnessControl.openVpnService.clear()
        val prepared = VpnService.prepareCalls.get()
        await(clickTile(), "tile callback")
        assertEquals(listOf<String?>("openvpn_renewal_rate_limited"), tileCallbacks.toList())
        assertEquals("another app's VPN was revoked for nothing", prepared, VpnService.prepareCalls.get())
        assertEquals("the service was started for nothing", emptyList<String>(), HarnessControl.openVpnService.toList())
        assertTrue(HarnessControl.renewalRequests.isEmpty())
        // The user still learns why, and when.
        assertEquals("error/openvpn/openvpn_renewal_rate_limited", settledEvents().last())
        val retryAt = (call("getState").await().value as Map<*, *>)["retry_at"] as? Long
        assertTrue("retry_at $retryAt", retryAt != null && retryAt > System.currentTimeMillis() + 500_000)

        // The same delay holds nothing that does not renew.
        HarnessControl.openVpnCertificate = "valid"
        await(clickTile(), "second tile callback")
        assertEquals(null, tileCallbacks.last())
        assertEquals(1, HarnessControl.openVpnReconnects)
        assertTrue(HarnessControl.renewalRequests.isEmpty())
    }

    // Held by such a delay, the tile says « Ouvrez d'abord l'application »: its click does, and the app says until when.
    @Test fun aClickOnATileHeldByAKnownDelayOpensTheApplication() {
        connectOpenVpn()
        assertNull(call("disconnectByUser").await().error)
        HarnessControl.openVpnCertificate = "expiring"
        val service = listeningTile(TILE_READY_OPENVPN)
        val defer = mapOf("account_id" to ACCOUNT, "device_id" to DEVICE, "retry_after_seconds" to 600)
        assertNull(call("deferOpenVpnProfileRequests", defer).await().error)
        eventually("held by the API") { TileService.updates.lastOrNull() == TILE_SETUP }
        HarnessMain.run { service.dispatchClick() }
        eventually("application opened") { TileService.launches.isNotEmpty() }
        assertEquals(listOf("pending:launch:com.fuzevpn.android"), TileService.launches.toList())
        assertEquals("error/openvpn/openvpn_renewal_rate_limited", published())
    }

    // The same for a restore: its record stays reserved for the delay, and Android's service only starts after it.
    @Test fun aRestoreHeldByAKnownDelayStartsTheServiceOnlyAfterIt() {
        armed { connectOpenVpn(); OPENVPN_CONNECTED }
        processDeath()
        HarnessControl.openVpnCertificate = "expiring"
        val defer = mapOf("account_id" to ACCOUNT, "device_id" to DEVICE, "retry_after_seconds" to 2)
        assertNull(call("deferOpenVpnProfileRequests", defer).await().error)
        val heldAt = System.nanoTime()
        HarnessControl.openVpnService.clear()
        systemStart()
        Thread.sleep(1_000)
        assertEquals("the service was started for nothing", emptyList<String>(), HarnessControl.openVpnService.toList())
        assertTrue(HarnessControl.renewalRequests.isEmpty())
        eventually("restored after the delay", seconds = 10) { sink.events.contains(OPENVPN_CONNECTED) }
        assertTrue(System.nanoTime() - heldAt >= TimeUnit.MILLISECONDS.toNanos(1_900))
        assertEquals(1, HarnessControl.renewalRequests.size)
        assertEquals(HarnessControl.RENEWED_OPENVPN_IDENTITY, registry().snapshot()!!.identityFingerprint)
    }

    // A renewal whose answer was lost, retried once its certificate had expired: the API no longer
    // finds that profile and now answers 409 openvpn_renewal_expired instead of a 503 each time.
    // That CSR can never renew again: a new key is created and renewed at once, only once.
    @Test fun anExpiredRenewalIsRenewedAgainWithANewKey() {
        connectOpenVpn()
        assertNull(call("disconnect").await().error)
        HarnessControl.openVpnCertificate = "expired"
        HarnessControl.openVpnRenewalPending = true
        val answers = java.util.concurrent.atomic.AtomicInteger()
        HarnessControl.renewalResponse = {
            if (answers.getAndIncrement() == 0) 409 to """{"error":"openvpn_renewal_expired","message":"m"}"""
            else HarnessControl.renewedActivation(it)
        }
        await(clickTile(), "tile callback")
        assertEquals(listOf<String?>(null), tileCallbacks.toList())
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
        assertEquals(2, HarnessControl.renewalRequests.size)
        assertEquals(com.fuzevpn.android.openvpn.OpenVpnController.RENEWAL_CSR, HarnessControl.renewalCsrs[0])
        assertNotEquals("the expired CSR was presented again", HarnessControl.renewalCsrs[0], HarnessControl.renewalCsrs[1])
        assertEquals(HarnessControl.RENEWED_OPENVPN_IDENTITY, registry().snapshot()!!.identityFingerprint)

        // A new key that the API also finds expired is not renewed a third time.
        assertNull(call("disconnect").await().error)
        HarnessControl.openVpnCertificate = "expired"
        HarnessControl.renewalRequests.clear()
        HarnessControl.renewalResponse = { 409 to """{"error":"openvpn_renewal_expired","message":"m"}""" }
        await(clickTile(), "second tile callback")
        assertEquals(listOf(null, "openvpn_renewal_required"), tileCallbacks.toList())
        assertEquals(2, HarnessControl.renewalRequests.size)
    }

    private val lyonArguments get() = openVpnArguments() + mapOf("location_id" to "location-2", "location_name" to "Lyon")

    // SYS01: the activation of another place replaces the stored identity before Core starts. Once that start
    // failed, the tile still held Paris: it said « Prêt · Paris » and connected Lyon's profile as « Paris ».
    @Test fun theTileNeverConnectsTheProfileOfAnotherPlaceUnderItsFormerName() {
        connectOpenVpn()
        assertNull(call("disconnect").await().error)
        assertTrue(bridge.quickTileSnapshot().canConnect)
        HarnessControl.openVpnActivated = OTHER_IDENTITY
        HarnessControl.openVpnConnect = { false }
        assertEquals("openvpn_connection_timeout", call("connectOpenVpn", lyonArguments).await().error)
        assertEquals("Lyon is the stored profile now", OTHER_IDENTITY, HarnessControl.openVpnIdentity)
        val prepared = VpnService.prepareCalls.get()
        assertFalse("the tile offers Paris", bridge.quickTileSnapshot().canConnect)
        await(clickTile(), "tile callback")
        assertEquals(listOf<String?>("system_vpn_resume_identity_changed"), tileCallbacks.toList())
        assertTrue("the application repairs it", quickTileFailureOpensApplication(tileCallbacks.last()))
        assertEquals(0, HarnessControl.openVpnReconnects)
        assertEquals("another app's VPN was revoked for nothing", prepared, VpnService.prepareCalls.get())
        assertNull(registry().snapshot())

        // Lyon proven from the application: the tile follows it.
        HarnessControl.openVpnConnect = { true }
        assertNull(call("connectOpenVpn", lyonArguments).await().error)
        assertNull(call("disconnect").await().error)
        assertTrue(bridge.quickTileSnapshot().canConnect)
        await(clickTile(), "tile callback for Lyon")
        assertEquals(null, tileCallbacks.last())
        assertEquals(1, HarnessControl.openVpnReconnects)
        assertEquals("Lyon", bridge.quickTileState().locationName)
        assertEquals("location-2", registry().snapshot()!!.profile.locationId)
    }

    // The same for a tile profile that names no identity, as 1.4.0 and earlier stored it: it stays usable
    // until another place replaces the identity, and goes with it.
    @Test fun aTileProfileWithoutItsIdentityGoesWithTheIdentityOfItsPlace() {
        connectOpenVpn()
        assertNull(call("disconnect").await().error)
        val slot = SecureStorageKeyPolicy.quickTileProfile()
        SecureKeystoreStore.put(slot, QuickTileProfile.decode(SecureKeystoreStore.raw(slot)!!)!!.encode())
        await(clickTile(), "tile callback")
        assertEquals(listOf<String?>(null), tileCallbacks.toList())
        assertEquals(1, HarnessControl.openVpnReconnects)
        assertNull(call("disconnect").await().error)

        SecureKeystoreStore.put(slot, QuickTileProfile.decode(SecureKeystoreStore.raw(slot)!!)!!.encode())
        HarnessControl.openVpnActivated = OTHER_IDENTITY
        HarnessControl.openVpnConnect = { false }
        assertEquals("openvpn_connection_timeout", call("connectOpenVpn", lyonArguments).await().error)
        assertFalse("the tile offers Paris", bridge.quickTileSnapshot().canConnect)
        await(clickTile(), "second tile callback")
        assertEquals("quick_tile_profile_unavailable", tileCallbacks.last())
        assertEquals(1, HarnessControl.openVpnReconnects)
    }

    // An activation of the tile's own place that ends without a tunnel (a renewal, a new connection) leaves
    // it usable: the identity it replaced is the one of that place, and the tile follows it.
    @Test fun theTileFollowsTheIdentityOfItsOwnPlace() {
        connectOpenVpn()
        assertNull(call("disconnect").await().error)
        HarnessControl.openVpnCertificate = "expired"
        HarnessControl.openVpnConnect = { false }
        await(clickTile(), "renewal without a tunnel")
        assertEquals(listOf<String?>("openvpn_connection_timeout"), tileCallbacks.toList())
        assertEquals(HarnessControl.RENEWED_OPENVPN_IDENTITY, HarnessControl.openVpnIdentity)
        await(clickTile(), "click after the renewal")
        assertEquals(null, tileCallbacks.last())
        assertEquals(1, HarnessControl.renewalRequests.size)
        assertEquals(1, HarnessControl.openVpnReconnects)
        assertEquals("Paris", bridge.quickTileState().locationName)
        assertNull(call("disconnect").await().error)

        HarnessControl.openVpnActivated = OTHER_IDENTITY
        assertEquals("openvpn_connection_timeout", call("connectOpenVpn", openVpnArguments()).await().error)
        assertTrue(bridge.quickTileSnapshot().canConnect)
        await(clickTile(), "click after the application's own attempt")
        assertEquals(null, tileCallbacks.last())
        assertEquals(OTHER_IDENTITY, registry().snapshot()!!.identityFingerprint)
        assertEquals("Paris", registry().snapshot()!!.profile.locationName)
    }

    @Test fun wireGuardSessionNeverTriggersOpenVpnLoss() {
        signIn()
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        loseNetwork()
        Thread.sleep(300)
        HarnessMain.drain()
        assertEquals(0, HarnessControl.openVpnNetworkLosses)
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
        assertEquals(VpnProtocol.WIREGUARD, bridge.quickTileState().protocol)
    }

    /**
     * A tile click waits in its reads while a restore is admitted and waits for
     * the network; a key request then holds the mutex, the network returns, the
     * restore queues on the mutex and the tile queues behind it.
     */
    // Campaign 74018 (P2): the permanent VPN came back neither after a SIGKILL nor after
    // am crash. Android unbinds the dead VPN host and then never restarts it; an unbound
    // sticky service is restarted instead, and it restores only what Android would.
    @Test fun alwaysOnEnabledAfterConnectArmsTheRestartAnchor() {
        // Android's answer is unknown at first: nothing says yet that this process holds an established VPN.
        SharedVpnHost.flags = null to null
        signIn()
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        eventually("connected delivered") { sink.events.contains(WIREGUARD_CONNECTED) }
        Thread.sleep(300)
        assertFalse(HarnessControl.sentinel.toString(), HarnessControl.sentinel.contains(true))
        // Android sends no event when the permanent VPN is enabled for a connected app.
        SharedVpnHost.flags = true to false
        eventually("armed after the late enable", seconds = 6) { HarnessControl.sentinel.lastOrNull() == true }
    }

    /** A tunnel connected in the app, Android's permanent VPN off: the restart is armed all the same. */
    private fun armedWithoutThePermanentVpn() {
        SharedVpnHost.flags = false to false
        signIn()
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        eventually("connected delivered") { sink.events.contains(WIREGUARD_CONNECTED) }
        eventually("restart armed", seconds = 6) { HarnessControl.sentinel.lastOrNull() == true }
    }

    // VM, 23/12/2026 (Android 15): the process killed while connected, without the permanent VPN. Nothing
    // brought the VPN back: its notification still said that it was active, and the traffic left outside it.
    @Test fun aDeathWithoutThePermanentVpnIsRestored() {
        armedWithoutThePermanentVpn()
        processDeath(leftHost = "startProtocol(WIREGUARD,CONNECTED,reconnecting=false,action=false)")
        // Android answers isAlwaysOn() again once the restored VPN is established.
        SharedVpnHost.flags = false to false
        processRestart()
        eventually("restored", seconds = 10) { sink.events.contains(WIREGUARD_CONNECTED) }
        assertEquals(2, HarnessControl.wireGuardConnects)
        assertEquals(1, HarnessControl.hostStarts)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        eventually("armed again", seconds = 6) { HarnessControl.sentinel.lastOrNull() == true }
    }

    // Android 10 and 11 tell that there is no permanent VPN: the tunnel was the user's own, and comes back.
    @Test fun aDeathWithoutThePermanentVpnIsRestoredWhereAndroidTellsIt() {
        android.os.Build.VERSION.SDK_INT = 30
        android.provider.Settings.Secure.readable = true
        armedWithoutThePermanentVpn()
        processDeath()
        processRestart()
        eventually("restored", seconds = 10) { sink.events.contains(WIREGUARD_CONNECTED) }
        assertEquals(2, HarnessControl.wireGuardConnects)
        // The permanent VPN given to another app meanwhile: that app's, never taken over.
        android.provider.Settings.Secure.alwaysOnVpnApp = "com.example.othervpn"
        processDeath()
        processRestart()
        settleSystemJob()
        assertEquals(2, HarnessControl.wireGuardConnects)
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
    }

    // The permanent VPN withdrawn in the settings while its restart waits for a network: still not restored.
    @Test fun aPermanentVpnSwitchedOffDuringTheWaitIsNotRestored() {
        android.os.Build.VERSION.SDK_INT = 30
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        processDeath()
        android.provider.Settings.Secure.readable = true
        android.provider.Settings.Secure.alwaysOnVpnApp = context.packageName
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        processRestart()
        eventually("the wait shown") { published() == "connecting/wireguard/system_vpn_restoring" }
        android.provider.Settings.Secure.alwaysOnVpnApp = null
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        settleSystemJob()
        assertEquals(1, HarnessControl.wireGuardConnects)
        assertEquals(VpnStatus.IDLE, bridge.quickTileState().status)
        assertEquals(false, HarnessControl.sentinel.lastOrNull())
    }

    @Test fun aUserStopWithoutThePermanentVpnDisarmsTheRestart() {
        armedWithoutThePermanentVpn()
        assertNull(call("disconnectByUser").await().error)
        assertEquals(false, HarnessControl.sentinel.lastOrNull())
        processDeath()
        processRestart()
        settleSystemJob()
        assertEquals(1, HarnessControl.wireGuardConnects)
        assertEquals(0, HarnessControl.hostStarts)
        assertTrue(settledEvents().toString(), settledEvents().isEmpty())
    }

    /** What the notification said while [end] was stopping the host: Android's settings are asked for only on a host that stays. */
    private fun assertNoSettingsAskedWhileTheHostStops(end: () -> Unit) {
        armedWithoutThePermanentVpn()
        val asks = "startProtocol(null,IDLE,reconnecting=false,action=true)"
        var shown: List<String>? = null
        HarnessControl.duringHostStop = { shown = HarnessControl.notifications.toList() }
        end()
        assertNotNull("the host was not stopped", shown)
        assertFalse(shown.toString(), asks in shown!!)
        assertTrue("a host that stays says it", asks in HarnessControl.notifications)
    }

    // Android 15 VM, 22/12/2026: "Action required in the Android settings" flashed on every stop from the tile.
    @Test fun aStopDoesNotAskForAndroidsSettingsWhileItsHostStops() =
        assertNoSettingsAskedWhileTheHostStops { assertNull(call("disconnectByUser").await().error) }

    @Test fun aSignOutDoesNotAskForAndroidsSettingsWhileItsHostStops() =
        assertNoSettingsAskedWhileTheHostStops { assertNull(call("storageClearSession", mapOf("reason" to "voluntary")).await().error) }

    /** Every write and deletion refused (a full device) during [end]: its record stays READY on the disk. */
    private fun assertNoRestartAfter(end: () -> Unit) {
        armedWithoutThePermanentVpn()
        HarnessControl.writeFailure = "secure_storage_write_failed"
        HarnessControl.deleteFailure = "secure_storage_write_failed"
        end()
        eventually("the tunnel ended") { bridgeField("activeProtocol") == null }
        eventually("no hold left") { (bridgeField("processRestartHolds") as java.util.concurrent.atomic.AtomicInteger).get() == 0 }
        HarnessControl.writeFailure = null
        HarnessControl.deleteFailure = null
        Thread.sleep(300)
        HarnessMain.drain()
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        assertEquals(HarnessControl.sentinel.toString(), false, HarnessControl.sentinel.lastOrNull())
    }

    // Review of 23/12/2026: the record left READY by a refused write armed the restart again without a tunnel.
    @Test fun aSignOutTheStorageRefusesArmsNoRestart() =
        assertNoRestartAfter { call("storageClearSession", mapOf("reason" to "voluntary")).await() }

    @Test fun aHostLostWhileTheStorageRefusesArmsNoRestart() =
        assertNoRestartAfter { bridge.onVpnHostLost("tun_permission_revoked", bridge.captureHostLoss().first) }

    @Test fun aSessionRenewedAfterAStopTheStorageRefusedArmsNoRestart() {
        assertNoRestartAfter { assertEquals("secure_storage_write_failed", call("disconnectByUser").await().error) }
        assertNull(call("sessionUpgrade", mapOf("account_id" to ACCOUNT)).await().error)
        HarnessMain.drain()
        assertEquals("the record moved with its session", SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        assertEquals(HarnessControl.sentinel.toString(), false, HarnessControl.sentinel.lastOrNull())
    }

    // After a boot, or a restart that restored nothing: the record is READY, but nobody asked this process for a tunnel.
    @Test fun aReadyRecordWithoutATunnelOfThisProcessArmsNothing() {
        armedWithoutThePermanentVpn()
        processDeath()
        HarnessControl.sentinel.clear()
        assertNull(call("getState").await().error)
        Thread.sleep(1_500)
        HarnessMain.drain()
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        assertFalse(HarnessControl.sentinel.toString(), HarnessControl.sentinel.contains(true))
    }

    @Test fun processRestartRestoresTheReadyWireGuardTunnel() {
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        processDeath()
        // Android answers isAlwaysOn() again once the restored VPN is established.
        SharedVpnHost.flags = true to false
        processRestart()
        eventually("restored", seconds = 10) { sink.events.contains(WIREGUARD_CONNECTED) }
        val restoring = sink.events.indexOf("connecting/wireguard/system_vpn_restoring")
        assertTrue(sink.events.toString(), restoring >= 0 && restoring < sink.events.indexOf(WIREGUARD_CONNECTED))
        assertEquals(2, HarnessControl.wireGuardConnects)
        assertEquals(1, HarnessControl.hostStarts)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        eventually("re-armed once Android reports the permanent VPN", seconds = 6) {
            HarnessControl.sentinel.lastOrNull() == true
        }
    }

    @Test fun processRestartRestoresTheReadyOpenVpnTunnel() {
        armed { connectOpenVpn(); OPENVPN_CONNECTED }
        processDeath()
        processRestart()
        eventually("restored", seconds = 10) { sink.events.contains(OPENVPN_CONNECTED) }
        assertEquals(1, HarnessControl.openVpnReconnects)
        assertEquals(1, HarnessControl.hostStarts)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
    }

    // The permanent VPN of a phone left alone for weeks: the restore renews a certificate that
    // is due instead of blocking until the application is opened, and stays restorable.
    @Test fun processRestartRenewsACertificateThatIsDue() {
        armed { connectOpenVpn(); OPENVPN_CONNECTED }
        HarnessControl.openVpnCertificate = "expiring"
        processDeath()
        processRestart()
        eventually("restored", seconds = 10) { sink.events.contains(OPENVPN_CONNECTED) }
        assertEquals(1, HarnessControl.renewalRequests.size)
        assertEquals("a local restart used the certificate that was due", 0, HarnessControl.openVpnReconnects)
        assertEquals(1, HarnessControl.hostStarts)
        val record = registry().snapshot()!!
        assertEquals(SystemVpnResumeStatus.READY, record.status)
        assertEquals(HarnessControl.RENEWED_OPENVPN_IDENTITY, record.identityFingerprint)
        assertFalse(record.recoveryConsumed)
    }

    @Test fun aRefusedRenewalDuringARestoreBlocksLikeAnyFailedRestore() {
        armed { connectOpenVpn(); OPENVPN_CONNECTED }
        HarnessControl.openVpnCertificate = "expired"
        HarnessControl.renewalResponse = { 401 to """{"error":"unauthorized"}""" }
        processDeath()
        processRestart()
        settleSystemJob()
        val record = registry().snapshot()!!
        assertEquals(SystemVpnResumeStatus.BLOCKED, record.status)
        assertEquals("openvpn_renewal_required", record.errorCode)
        assertTrue(settledEvents().toString(), settledEvents().contains("error/openvpn/openvpn_renewal_required"))
        assertTrue(HarnessControl.notifications.toString(),
            HarnessControl.notifications.contains("startProtocol(OPENVPN,ERROR,reconnecting=false,action=true)"))
        assertEquals(1, HarnessControl.renewalRequests.size)
        assertEquals(0, HarnessControl.openVpnReconnects)
        assertEquals("the active identity changed without a certificate", WireGuardController.IDENTITY, HarnessControl.openVpnIdentity)
        assertTrue("the pending CSR was dropped", HarnessControl.openVpnRenewalPending)
    }

    @Test fun userDisconnectDisarmsAtReceiptAndTheRestartRestoresNothing() {
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        val keyHoldsMutex = Gate("public key").also { HarnessControl.publicKeyGate = it }
        val key = call("getOrCreateWireGuardPublicKey", mapOf("account_id" to ACCOUNT))
        keyHoldsMutex.awaitReached()
        val stop = call("disconnect")
        // Disarmed at receipt while the stop still waits for the mutex.
        assertEquals(false, HarnessControl.sentinel.lastOrNull())
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        keyHoldsMutex.open()
        key.await()
        assertNull(stop.await().error)
        assertNull("tombstone", registry().snapshot())
        assertEquals(false, HarnessControl.sentinel.lastOrNull())
        processDeath()
        processRestart()
        settleSystemJob()
        assertEquals(0, HarnessControl.hostStarts)
        assertTrue(settledEvents().toString(), settledEvents().isEmpty())
    }

    @Test fun nothingReArmsWhileAStopIsPending() {
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        val keyHoldsMutex = Gate("public key").also { HarnessControl.publicKeyGate = it }
        val key = call("getOrCreateWireGuardPublicKey", mapOf("account_id" to ACCOUNT))
        keyHoldsMutex.awaitReached()
        val stop = call("disconnect")
        val atReceipt = HarnessControl.sentinel.size
        // The tunnel is still CONNECTED behind the mutex: new samples must not re-arm.
        SharedVpnHost.flags = false to false
        Thread.sleep(2_500)
        SharedVpnHost.flags = true to false
        Thread.sleep(2_500)
        val duringStop = HarnessControl.sentinel.subList(atReceipt, HarnessControl.sentinel.size).toList()
        assertFalse(duringStop.toString(), duringStop.contains(true))
        keyHoldsMutex.open()
        key.await()
        assertNull(stop.await().error)
        assertEquals(false, HarnessControl.sentinel.lastOrNull())
        assertNull("tombstone", registry().snapshot())
    }

    // Google Play review (In-App Review API): Flutter keeps its own opaque state in one preference.
    @Test fun reviewPromptStateRoundTripsInItsOwnPreference() {
        assertNull(call("storageReadReviewPrompt").await().value)
        assertNull(call("storageWriteReviewPrompt", mapOf("value" to "{\"v\":1}")).await().error)
        assertEquals("{\"v\":1}", call("storageReadReviewPrompt").await().value)
        assertEquals("{\"v\":1}",
            SecureKeystoreStore.raw(SecureStorageKeyPolicy.preference(SecureAppPreference.REVIEW_PROMPT)))
        assertEquals("invalid_arguments", call("storageWriteReviewPrompt", mapOf("value" to 1)).await().error)
    }

    // The flow needs the activity on screen; Play's answer is only Â« launched or not Â».
    @Test fun reviewFlowIsLaunchedOnlyFromTheActivityOnScreen() {
        assertEquals(true, call("requestInAppReview").await().value)
        assertEquals(1, HarnessControl.reviewLaunches)
        HarnessControl.reviewLaunched = false
        assertEquals(false, call("requestInAppReview").await().value)
        assertEquals(2, HarnessControl.reviewLaunches)
        activity.isFinishing = true
        assertEquals(false, call("requestInAppReview").await().value)
        assertEquals(2, HarnessControl.reviewLaunches)
    }

    // Android refused the VPN permission: Flutter asks whether another app's VPN carries this app,
    // as the permanent VPN of another app does (VM Android 17, 20/11/2026). Never this app's tunnel.
    @Test fun anotherAppsVpnIsReportedOnlyWhileItCarriesThisAppWithoutATunnelOfItsOwn() {
        signIn()
        assertEquals(false, call("anotherVpnActive").await().value)
        ConnectivityManager.vpn = Network()
        assertEquals(true, call("anotherVpnActive").await().value)
        ConnectivityManager.vpnCoversApp = false
        assertEquals(false, call("anotherVpnActive").await().value)
        ConnectivityManager.vpnCoversApp = true
        ConnectivityManager.vpn = null
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        eventually("connected") { bridge.quickTileState().status == VpnStatus.CONNECTED }
        // This app's own tunnel is then the VPN of its default network.
        ConnectivityManager.vpn = Network()
        assertEquals(false, call("anotherVpnActive").await().value)
    }

    // Only whether Android's Private DNS names a provider for this app's own VPN: never which one, and
    // nothing about another app's VPN or the physical network.
    @Test fun aPrivateDnsProviderIsReportedOnlyOnThisAppsVpn() {
        signIn()
        val provider = LinkProperties(privateDnsServerName = "dns.example")
        val vpn = Network()
        ConnectivityManager.linkProperties[vpn] = provider
        ConnectivityManager.linkProperties[ConnectivityManager.physical] = provider
        fun reported() = call("privateDnsProviderOnVpn").await().value
        assertEquals(false, reported())
        ConnectivityManager.vpn = vpn
        assertEquals(false, reported())
        ConnectivityManager.vpn = null
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        eventually("connected") { bridge.quickTileState().status == VpnStatus.CONNECTED }
        assertEquals(false, reported())
        ConnectivityManager.vpn = vpn
        assertEquals(true, reported())
        ConnectivityManager.linkProperties[vpn] = LinkProperties()
        assertEquals(false, reported())
        ConnectivityManager.linkProperties[vpn] = provider
        android.os.Build.VERSION.SDK_INT = 27
        assertEquals(false, reported())
    }

    @Test fun onlyTheActiveAccountCanOptIntoAutomaticDiagnosticsAndAnyoneCanRefuse() {
        signIn()
        val owner = mapOf("account_id" to ACCOUNT)
        val other = mapOf("account_id" to "other")
        assertEquals(false, call("storageReadAutomaticDiagnostics", owner).await().value)
        assertEquals("invalid_arguments", call("storageWriteAutomaticDiagnostics", mapOf("value" to true)).await().error)
        assertNull(call("storageWriteAutomaticDiagnostics", owner + ("value" to true)).await().error)
        assertEquals(true, call("storageReadAutomaticDiagnostics", owner).await().value)
        assertEquals(false, call("storageReadAutomaticDiagnostics", other).await().value)
        assertEquals("session_operation_cancelled",
            call("storageWriteAutomaticDiagnostics", other + ("value" to true)).await().error)
        SecureKeystoreStore.remove(SecureStorageKeyPolicy.activeUser())
        assertEquals(false, call("storageReadAutomaticDiagnostics", owner).await().value)
        assertNull(call("storageWriteAutomaticDiagnostics", mapOf("value" to false)).await().error)
        signIn()
        assertEquals(false, call("storageReadAutomaticDiagnostics", owner).await().value)
    }

    // Split tunneling: the apps kept out of the VPN, saved as package names in their own preference,
    // sorted and without duplicates. FuzeVPN itself, or anything else than a package name, is refused.
    @Test fun excludedAppsRoundTripInTheirOwnPreferenceAndNeverExcludeThisApp() {
        assertEquals(emptyList<String>(), call("storageReadExcludedApps").await().value)
        assertNull(call("storageWriteExcludedApps", mapOf("value" to listOf(BANK, GAME, BANK))).await().error)
        assertEquals(listOf(GAME, BANK), call("storageReadExcludedApps").await().value)
        assertEquals("[\"$GAME\",\"$BANK\"]", SecureKeystoreStore.raw(excludedAppsSlot()))
        for (refused in listOf(listOf(context.packageName), listOf("not a package"), listOf("bank"), listOf(1), "x")) {
            assertEquals("$refused", "invalid_arguments",
                call("storageWriteExcludedApps", mapOf("value" to refused)).await().error)
        }
        assertEquals(listOf(GAME, BANK), call("storageReadExcludedApps").await().value)
        // Unreadable data excludes nothing: every app stays in the VPN, as the screen then shows.
        SecureKeystoreStore.put(excludedAppsSlot(), "{")
        assertEquals(emptyList<String>(), call("storageReadExcludedApps").await().value)
    }

    // The apps offered are those of the launcher (manifest queries); an icon is a bounded PNG.
    @Test fun launchableAppsAndTheirIconsAreReadOffTheMainThread() {
        HarnessControl.installedApps += listOf(BANK, GAME)
        val apps = call("listLaunchableApps").await().value as List<*>
        assertEquals(listOf(BANK, GAME), apps.map { (it as Map<*, *>)["package"] })
        assertNotNull(call("getAppIcon", mapOf("package" to BANK, "size" to 96)).await().value)
        assertNull(call("getAppIcon", mapOf("package" to REMOVED, "size" to 96)).await().value)
        assertEquals("invalid_arguments", call("getAppIcon", mapOf("package" to BANK, "size" to 4)).await().error)
        assertEquals("invalid_arguments", call("getAppIcon", mapOf("package" to "../x", "size" to 96)).await().error)
        assertEquals("invalid_arguments", call("getAppIcon", mapOf("package" to BANK)).await().error)
    }

    // Each WireGuard start excludes the saved apps still installed (Android refuses an unknown package),
    // and the state distinguishes what reached the engine from what was skipped at startup.
    @Test fun wireGuardExcludesTheSavedAppsStillInstalledFromTheNextConnection() {
        signIn()
        HarnessControl.installedApps += listOf(BANK, GAME)
        assertNull(call("storageWriteExcludedApps", mapOf("value" to listOf(BANK, GAME, REMOVED))).await().error)
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        assertEquals(listOf(listOf(GAME, BANK)), HarnessControl.wireGuardExclusions.toList())
        assertEquals(listOf(GAME, BANK), publishedExclusions())
        assertEquals(listOf(REMOVED), publishedSkippedExclusions())
        assertNull(call("storageWriteExcludedApps", mapOf("value" to listOf(BANK))).await().error)
        assertEquals("a saved list never restarts the tunnel", 1, HarnessControl.wireGuardConnects)
        assertEquals(listOf(GAME, BANK), publishedExclusions())
        assertEquals(listOf(REMOVED), publishedSkippedExclusions())
        assertNull(call("disconnect").await().error)
        assertNull("only a connected tunnel names its list", publishedExclusions())
        assertNull(publishedSkippedExclusions())
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        assertEquals(listOf(BANK), HarnessControl.wireGuardExclusions.last())
        assertEquals(listOf(BANK), publishedExclusions())
        assertNull(publishedSkippedExclusions())
    }

    // The permanent VPN and the tile start tunnels without Flutter: they apply the list saved then.
    @Test fun permanentVpnAndTileStartsExcludeTheListSavedWhenTheyStart() {
        signIn()
        storeTileProfile()
        armResume()
        HarnessControl.installedApps += listOf(BANK, GAME)
        SecureKeystoreStore.put(excludedAppsSlot(), "[\"$BANK\"]")
        systemStart()
        settleSystemJob()
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
        assertEquals(listOf(listOf(BANK)), HarnessControl.wireGuardExclusions.toList())
        assertNull(call("disconnect").await().error)
        SecureKeystoreStore.put(excludedAppsSlot(), "[\"$GAME\"]")
        await(clickTile(), "tile callback")
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
        assertEquals(listOf(listOf(BANK), listOf(GAME)), HarnessControl.wireGuardExclusions.toList())
        assertEquals(listOf(GAME), publishedExclusions())
    }

    // OpenVPN: the service gets the list before each new connection; Core's restarts after a network
    // change keep the list of their connection, even when another one was saved meanwhile.
    @Test fun openVpnExcludesTheSavedAppsAndItsRecoveriesKeepTheirList() {
        HarnessControl.installedApps += listOf(BANK, GAME)
        SecureKeystoreStore.put(excludedAppsSlot(), "[\"$BANK\",\"$REMOVED\"]")
        connectOpenVpn()
        assertEquals(listOf(listOf(BANK)), HarnessControl.openVpnExclusions.toList())
        SecureKeystoreStore.put(excludedAppsSlot(), "[\"$GAME\"]")
        loseNetwork()
        eventually("reconnected") { sink.events.count { it == OPENVPN_CONNECTED } == 2 }
        assertEquals(listOf("start(reconnecting=false)", "start(reconnecting=true)"), HarnessControl.openVpnService.toList())
        assertEquals(listOf(listOf(BANK)), HarnessControl.openVpnExclusions.toList())
        assertEquals(listOf(BANK), publishedExclusions())
        assertEquals(listOf(REMOVED), publishedSkippedExclusions())
        assertNull(call("disconnect").await().error)
        assertNull(call("connectOpenVpn", openVpnArguments()).await().error)
        assertEquals(listOf(listOf(BANK), listOf(GAME)), HarnessControl.openVpnExclusions.toList())
        assertEquals(listOf(GAME), publishedExclusions())
    }

    // An app removed after the bridge checked it: Android refuses it when the interface is created, and
    // the state names only what that interface excludes, also when a recovery creates a new one.
    @Test fun openVpnNamesOnlyTheAppsItsInterfaceExcludes() {
        HarnessControl.installedApps += listOf(BANK, GAME)
        HarnessControl.appsGoneAtEstablish += GAME
        SecureKeystoreStore.put(excludedAppsSlot(), "[\"$BANK\",\"$GAME\",\"$REMOVED\"]")
        connectOpenVpn()
        assertEquals(listOf(listOf(GAME, BANK)), HarnessControl.openVpnExclusions.toList())
        assertEquals(listOf(BANK), publishedExclusions())
        assertEquals(setOf(GAME, REMOVED), (publishedSkippedExclusions() as List<*>).toSet())
        // The recovery keeps the interface: so does what it excludes, whatever Android would answer now.
        HarnessControl.appsGoneAtEstablish.apply { clear(); add(BANK) }
        loseNetwork()
        eventually("reconnected") { sink.events.count { it == OPENVPN_CONNECTED } == 2 }
        assertEquals(listOf(BANK), publishedExclusions())
        assertEquals(setOf(GAME, REMOVED), (publishedSkippedExclusions() as List<*>).toSet())
        // This one had to create an interface: the reinstalled app is excluded, the one gone since is not.
        HarnessControl.openVpnHoldsInterface = false
        loseNetwork()
        eventually("reconnected again") { sink.events.count { it == OPENVPN_CONNECTED } == 3 }
        assertEquals(listOf(GAME), publishedExclusions())
        assertEquals(setOf(BANK, REMOVED), (publishedSkippedExclusions() as List<*>).toSet())
    }

    // An app found gone by a start asked by the user leaves the saved list with it: installed again later,
    // it stays in the VPN until it is chosen again. The state still names it for the tunnel that skipped it.
    @Test fun anAppUninstalledSinceItWasChosenIsNotExcludedAgainOnceReinstalled() {
        signIn()
        storeTileProfile()
        val starts = mapOf<String, () -> Unit>(
            "wireguard" to { assertNull(call("connectWireGuard", wireGuardArguments()).await().error) },
            "openvpn" to { assertNull(call("connectOpenVpn", openVpnArguments()).await().error) },
            "tile" to { await(clickTile(), "tile callback") },
        )
        for ((start, connect) in starts) {
            HarnessControl.installedApps.apply { clear(); add(GAME) }
            assertNull(call("storageWriteExcludedApps", mapOf("value" to listOf(BANK, GAME))).await().error)
            connect()
            assertEquals(start, listOf(GAME), publishedExclusions())
            assertEquals(start, listOf(BANK), publishedSkippedExclusions())
            assertEquals(start, listOf(GAME), call("storageReadExcludedApps").await().value)
            assertNull(call("disconnect").await().error)
            HarnessControl.installedApps += BANK
            connect()
            assertEquals(start, listOf(GAME), publishedExclusions())
            assertNull(start, publishedSkippedExclusions())
            assertNull(call("disconnect").await().error)
            assertNull(call("storageWriteExcludedApps", mapOf("value" to listOf(BANK, GAME))).await().error)
            connect()
            assertEquals(start, listOf(GAME, BANK), publishedExclusions())
            assertNull(call("disconnect").await().error)
        }
    }

    // Only a connected tunnel names what it skipped. Forgotten by a start that failed, the app is named by no
    // state: Flutter reads the saved list again at each connection.
    @Test fun aStartThatFailsForgetsAnUninstalledAppThatNoStateThenNames() {
        signIn()
        HarnessControl.installedApps += GAME
        assertNull(call("storageWriteExcludedApps", mapOf("value" to listOf(BANK, GAME))).await().error)
        HarnessControl.wireGuardConnect = { false }
        assertNotNull(call("connectWireGuard", wireGuardArguments()).await().error)
        assertNull(publishedSkippedExclusions())
        assertEquals(listOf(GAME), call("storageReadExcludedApps").await().value)
        HarnessControl.wireGuardConnect = { true }
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        assertEquals(listOf(GAME), publishedExclusions())
        assertNull(publishedSkippedExclusions())
    }

    // Nothing else proves that an app is gone: Android starts the permanent VPN before the apps of a removable
    // storage may be there, and its answer can fail. The choice stays, skipped for this tunnel only.
    @Test fun anAppNotFoundWithoutProofOfItsRemovalKeepsItsExclusion() {
        signIn()
        storeTileProfile()
        armResume()
        SecureKeystoreStore.put(excludedAppsSlot(), "[\"$BANK\"]")
        systemStart()
        settleSystemJob()
        assertEquals(listOf(BANK), publishedSkippedExclusions())
        assertEquals(listOf(BANK), call("storageReadExcludedApps").await().value)
        assertNull(call("disconnect").await().error)
        HarnessControl.onInstalledCheck = { throw IllegalStateException("package manager died") }
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        assertEquals(listOf(BANK), publishedSkippedExclusions())
        assertEquals(listOf(BANK), call("storageReadExcludedApps").await().value)
        HarnessControl.onInstalledCheck = null
        assertNull(call("disconnect").await().error)
        // Nor does a list that cannot be saved stop the connection.
        HarnessControl.onInstalledCheck = { HarnessControl.writeFailure = "secure_storage_write_failed" }
        HarnessControl.wireGuardConnect = { HarnessControl.writeFailure = null; true }
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        assertEquals(listOf(BANK), call("storageReadExcludedApps").await().value)
    }

    // A start by Android stays one while a stop ends it: cancelled as it reads the list, it still proves nothing.
    @Test fun aStartByAndroidCancelledWhileItReadsTheListForgetsNoApp() {
        val starts = mapOf<String, () -> String>(
            "wireguard" to { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED },
            "openvpn" to { assertNull(call("connectOpenVpn", openVpnArguments()).await().error); OPENVPN_CONNECTED },
        )
        for ((start, connect) in starts) {
            armed(connect)
            processDeath()
            SecureKeystoreStore.put(excludedAppsSlot(), "[\"$BANK\"]")
            val list = Gate("list read")
            HarnessControl.onInstalledCheck = { list.hold() }
            systemStart()
            list.awaitReached()
            assertEquals(start, true, bridgeField("systemStartInFlight"))
            val stop = call("disconnect")
            eventually("$start: the stop received") { bridgeField("systemStartInFlight") == false }
            list.open()
            assertNull(start, stop.await().error)
            HarnessControl.onInstalledCheck = null
            assertEquals(start, listOf(BANK), call("storageReadExcludedApps").await().value)
        }
    }

    // A choice made while a tunnel starts is never lost to what that start forgets.
    @Test fun aChoiceSavedWhileAStartForgetsAnAppWins() {
        signIn()
        HarnessControl.installedApps += GAME
        assertNull(call("storageWriteExcludedApps", mapOf("value" to listOf(BANK))).await().error)
        var choice: ResultProbe? = null
        HarnessControl.onInstalledCheck = {
            if (choice == null) {
                choice = call("storageWriteExcludedApps", mapOf("value" to listOf(GAME)))
                Thread.sleep(300)
            }
        }
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        assertNull(choice!!.await().error)
        assertEquals(listOf(GAME), call("storageReadExcludedApps").await().value)
    }

    @Test fun revokedHostDisarmsAndTheRestartRestoresNothing() {
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        bridge.onVpnHostLost("tun_permission_revoked", bridge.captureHostLoss().first)
        eventually("blocked") { registry().snapshot()?.status == SystemVpnResumeStatus.BLOCKED }
        eventually("disarmed") { HarnessControl.sentinel.lastOrNull() == false }
        processDeath()
        processRestart()
        settleSystemJob()
        assertEquals(0, HarnessControl.hostStarts)
        assertTrue(settledEvents().toString(), settledEvents().isEmpty())
    }

    // Android runs a publication of the main thread at once, ahead of what a worker has only posted to it:
    // delivered after the loss, the CONNECTED published before it would show a tunnel that is gone.
    @Test fun aStateStillQueuedWhenTheHostIsLostIsNotDeliveredAfterTheLoss() {
        signIn()
        val engine = Gate("engine start")
        HarnessControl.wireGuardConnect = { engine.hold(); true }
        val connect = call("connectWireGuard", wireGuardArguments())
        engine.awaitReached()
        HarnessMain.run {
            engine.open()
            // Its delivery is posted before the notification is refreshed: it waits behind this block.
            eventually("connected published") { HarnessControl.notifications.lastOrNull()?.contains("CONNECTED") == true }
            assertEquals(WIREGUARD_CONNECTED, published())
            bridge.onVpnHostLost("tun_permission_revoked", bridge.captureHostLoss().first)
        }
        connect.await()
        eventually("the loss handled") { !HarnessControl.wireGuardUp && bridgeField("activeProtocol") == null }
        val events = settledEvents()
        assertTrue(events.toString(), events.contains("error/wireguard/tun_permission_revoked"))
        assertFalse(events.toString(), events.dropWhile { it != "error/wireguard/tun_permission_revoked" }.contains(WIREGUARD_CONNECTED))
    }

    // D1 (VM campaign on Android 8 to 10, 15/11/2026): where the app cannot stop its tunnel
    // (Android 8-9, or a permanent VPN) the user is sent to Android's VPN settings. The
    // revocation, then the host destruction, that follow are that stop: IDLE, not an error.
    @Test fun aStopMadeInAndroidVpnSettingsEndsIdle() {
        android.os.Build.VERSION.SDK_INT = 28
        SharedVpnHost.flags = null to null
        signIn()
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        eventually("connected delivered") { sink.events.contains(WIREGUARD_CONNECTED) }
        assertNull(call("disconnectByUser").await().error)
        assertTrue(context.startedActivities.any { it.action == "android.settings.VPN_SETTINGS" })
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
        sink.events.clear()
        val loss = bridge.captureHostLoss()
        // Android revokes the VPN: the backend reports its tunnel down, the host its revocation.
        WireGuardController.current!!.tunnelWentDown()
        HarnessMain.run { bridge.onVpnHostLost("tun_permission_revoked", loss.first) }
        HarnessMain.run { bridge.onVpnHostLost("vpn_host_destroyed", loss.first) }
        eventually("idle") { bridge.quickTileState().status == VpnStatus.IDLE }
        Thread.sleep(300)
        val events = settledEvents()
        assertEquals(VpnStatus.IDLE, bridge.quickTileState().status)
        assertNull(bridge.quickTileState().messageCode)
        assertFalse(events.toString(), events.any { it.startsWith("error/") })
    }

    // Flutter's stop opens the settings itself when the permanent VPN is unknown (Android 8-9)
    // or on: requestUserDisconnect calls openVpnSettings, never disconnectByUser (VM, 15/11).
    @Test fun aStopMadeAfterFlutterOpenedAndroidVpnSettingsEndsIdle() {
        android.os.Build.VERSION.SDK_INT = 28
        SharedVpnHost.flags = null to null
        signIn()
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        eventually("connected delivered") { sink.events.contains(WIREGUARD_CONNECTED) }
        assertNull(call("openVpnSettings").await().error)
        assertTrue(context.startedActivities.any { it.action == "android.settings.VPN_SETTINGS" })
        sink.events.clear()
        val loss = bridge.captureHostLoss()
        WireGuardController.current!!.tunnelWentDown()
        HarnessMain.run { bridge.onVpnHostLost("tun_permission_revoked", loss.first) }
        eventually("idle") { bridge.quickTileState().status == VpnStatus.IDLE }
        Thread.sleep(300)
        val events = settledEvents()
        assertNull(bridge.quickTileState().messageCode)
        assertFalse(events.toString(), events.any { it.startsWith("error/") })
    }

    @Test fun aTileStopMadeInAndroidVpnSettingsEndsIdle() {
        android.os.Build.VERSION.SDK_INT = 28
        SharedVpnHost.flags = null to null
        signIn()
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        eventually("connected delivered") { sink.events.contains(WIREGUARD_CONNECTED) }
        val service = VpnQuickTileService()
        HarnessMain.run { service.onClick() }
        HarnessMain.drain()
        assertEquals(listOf("intent:android.settings.VPN_SETTINGS"), TileService.launches.toList())
        sink.events.clear()
        HarnessMain.run { bridge.onVpnHostLost("tun_permission_revoked", bridge.captureHostLoss().first) }
        WireGuardController.current!!.tunnelWentDown()
        eventually("idle") { bridge.quickTileState().status == VpnStatus.IDLE }
        Thread.sleep(300)
        val events = settledEvents()
        assertNull(bridge.quickTileState().messageCode)
        assertFalse(events.toString(), events.any { it.startsWith("error/") })
    }

    @Test fun aStopMadeInAndroidVpnSettingsWithThePermanentVpnRestoresNothing() {
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        assertNull(call("disconnectByUser").await().error)
        assertTrue(context.startedActivities.any { it.action == "android.settings.VPN_SETTINGS" })
        bridge.onVpnHostLost("tun_permission_revoked", bridge.captureHostLoss().first)
        eventually("idle") { bridge.quickTileState().status == VpnStatus.IDLE }
        assertNull(bridge.quickTileState().messageCode)
        eventually("disarmed") { HarnessControl.sentinel.lastOrNull() == false }
        processDeath()
        processRestart()
        settleSystemJob()
        assertEquals(0, HarnessControl.hostStarts)
        assertTrue(settledEvents().toString(), settledEvents().isEmpty())
    }

    // OpenVPN: the revocation also interrupts the session (tun_permission_revoked), which must not
    // end the stop in an error or start a recovery.
    @Test fun anOpenVpnStopMadeInAndroidVpnSettingsEndsIdle() {
        android.os.Build.VERSION.SDK_INT = 28
        SharedVpnHost.flags = null to null
        connectOpenVpn()
        assertNull(call("disconnectByUser").await().error)
        assertTrue(context.startedActivities.any { it.action == "android.settings.VPN_SETTINGS" })
        sink.events.clear()
        HarnessMain.run { bridge.onVpnHostLost("tun_permission_revoked", bridge.captureHostLoss().first) }
        eventually("idle") { bridge.quickTileState().status == VpnStatus.IDLE }
        Thread.sleep(300)
        val events = settledEvents()
        assertEquals(VpnStatus.IDLE, bridge.quickTileState().status)
        assertNull(bridge.quickTileState().messageCode)
        assertFalse(events.toString(), events.any { it.startsWith("error/") })
        assertEquals(0, HarnessControl.openVpnReconnects)
    }

    // A stop sent to the settings that the user does not make there keeps the OpenVPN recovery.
    @Test fun aStopSentToSettingsKeepsTheOpenVpnRecovery() {
        android.os.Build.VERSION.SDK_INT = 28
        SharedVpnHost.flags = null to null
        connectOpenVpn()
        assertNull(call("disconnectByUser").await().error)
        engine().coreReconnectRequired()
        eventually("failure retry") { sink.events.count { it == OPENVPN_CONNECTED } == 2 }
        assertEquals(1, HarnessControl.openVpnReconnects)
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
    }

    // Without a stop sent to Android's settings, a revocation is still reported as such.
    @Test fun aRevocationWithoutAStopInSettingsStaysAnError() {
        android.os.Build.VERSION.SDK_INT = 28
        SharedVpnHost.flags = null to null
        signIn()
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        eventually("connected delivered") { sink.events.contains(WIREGUARD_CONNECTED) }
        bridge.onVpnHostLost("tun_permission_revoked", bridge.captureHostLoss().first)
        eventually("revoked") { bridge.quickTileState().messageCode == "tun_permission_revoked" }
        Thread.sleep(300)
        HarnessMain.drain()
        assertEquals(VpnStatus.ERROR, bridge.quickTileState().status)
        assertEquals("tun_permission_revoked", bridge.quickTileState().messageCode)
    }

    // The stop sent to the settings belongs to its tunnel: a later tunnel revoked is an error.
    @Test fun aStopInSettingsCoversOnlyItsOwnTunnel() {
        android.os.Build.VERSION.SDK_INT = 28
        SharedVpnHost.flags = null to null
        signIn()
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        eventually("connected delivered") { sink.events.contains(WIREGUARD_CONNECTED) }
        assertNull(call("disconnectByUser").await().error)
        assertNull(call("disconnect").await().error)
        assertEquals(VpnStatus.IDLE, bridge.quickTileState().status)
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        eventually("connected again") { bridge.quickTileState().status == VpnStatus.CONNECTED }
        bridge.onVpnHostLost("tun_permission_revoked", bridge.captureHostLoss().first)
        eventually("revoked") { bridge.quickTileState().messageCode == "tun_permission_revoked" }
        Thread.sleep(300)
        HarnessMain.drain()
        assertEquals(VpnStatus.ERROR, bridge.quickTileState().status)
    }

    // The settings visit ends when the app is on screen again, whatever button opened it (the
    // protection guide opens them too): another app's VPN taking the place later is reported as such.
    @Test fun aSettingsVisitEndsWhenTheAppIsBackOnScreen() {
        android.os.Build.VERSION.SDK_INT = 28
        SharedVpnHost.flags = null to null
        signIn()
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        eventually("connected delivered") { sink.events.contains(WIREGUARD_CONNECTED) }
        assertNull(call("openVpnSettings").await().error)
        appResumed()
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
        HarnessMain.run { bridge.onVpnHostLost("tun_permission_revoked", bridge.captureHostLoss().first) }
        eventually("revoked") { bridge.quickTileState().messageCode == "tun_permission_revoked" }
        Thread.sleep(300)
        HarnessMain.drain()
        assertEquals(VpnStatus.ERROR, bridge.quickTileState().status)
        assertEquals("tun_permission_revoked", bridge.quickTileState().messageCode)
    }

    // Settings that could not be opened are no visit: a revocation keeps its cause.
    @Test fun settingsThatCannotOpenNoteNoStop() {
        android.os.Build.VERSION.SDK_INT = 28
        SharedVpnHost.flags = null to null
        signIn()
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        eventually("connected delivered") { sink.events.contains(WIREGUARD_CONNECTED) }
        context.missingActivity = "android.settings.VPN_SETTINGS"
        assertEquals("vpn_settings_unavailable", call("openVpnSettings").await().error)
        HarnessMain.run { bridge.onVpnHostLost("tun_permission_revoked", bridge.captureHostLoss().first) }
        eventually("revoked") { bridge.quickTileState().messageCode == "tun_permission_revoked" }
        Thread.sleep(300)
        HarnessMain.drain()
        assertEquals(VpnStatus.ERROR, bridge.quickTileState().status)
    }

    // Nor are settings the tile could not open.
    @Test fun tileSettingsThatCannotOpenNoteNoStop() {
        android.os.Build.VERSION.SDK_INT = 28
        SharedVpnHost.flags = null to null
        signIn()
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        eventually("connected delivered") { sink.events.contains(WIREGUARD_CONNECTED) }
        TileService.missingLaunch = "android.settings.VPN_SETTINGS"
        val service = VpnQuickTileService()
        HarnessMain.run { service.onClick() }
        HarnessMain.drain()
        assertTrue(TileService.launches.isEmpty())
        HarnessMain.run { bridge.onVpnHostLost("tun_permission_revoked", bridge.captureHostLoss().first) }
        eventually("revoked") { bridge.quickTileState().messageCode == "tun_permission_revoked" }
        Thread.sleep(300)
        HarnessMain.drain()
        assertEquals(VpnStatus.ERROR, bridge.quickTileState().status)
        assertEquals("tun_permission_revoked", bridge.quickTileState().messageCode)
    }

    // VM campaign of 11/12/2026 (Android 9, its VPN settings disabled, as on Android TV builds that have
    // none): the user stop of a connected tunnel was sent to settings that could not open, and the tunnel
    // stayed up; disconnectByUser answered vpn_settings_unavailable and stopped nothing. Where the settings
    // cannot open, it now stops in the app, as without a permanent VPN: IDLE without an error, the engine
    // stopped, no visit noted, the restart's hold released, nothing left to restore. Below Android 10 the
    // app stops no host: it stays, and its notification says Android's settings require an action.
    @Test fun aUserStopWhoseVpnSettingsCannotOpenStopsWireGuardInTheApp() =
        userStopWhoseVpnSettingsCannotOpen(VpnProtocol.WIREGUARD)

    @Test fun aUserStopWhoseVpnSettingsCannotOpenStopsOpenVpnInTheApp() =
        userStopWhoseVpnSettingsCannotOpen(VpnProtocol.OPENVPN)

    private fun userStopWhoseVpnSettingsCannotOpen(protocol: VpnProtocol) {
        android.os.Build.VERSION.SDK_INT = 28
        SharedVpnHost.flags = null to null
        if (protocol == VpnProtocol.OPENVPN) connectOpenVpn() else {
            signIn()
            assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
            eventually("connected delivered") { sink.events.contains(WIREGUARD_CONNECTED) }
        }
        context.missingActivity = "android.settings.VPN_SETTINGS"
        HarnessControl.notifications.clear()
        val wireGuardStops = HarnessControl.wireGuardStops
        assertNull(call("disconnectByUser").await().error)
        eventually("stopped in the app") { published() == "idle/null/null" }
        Thread.sleep(200)
        HarnessMain.drain()
        assertTrue(context.startedActivities.none { it.action == "android.settings.VPN_SETTINGS" })
        assertEquals("idle/null/null", published())
        assertNull(bridgeField("activeProtocol"))
        if (protocol == VpnProtocol.OPENVPN) {
            assertEquals("stop", HarnessControl.openVpnService.lastOrNull())
            assertFalse(engine().isConnected())
        } else {
            assertEquals(wireGuardStops + 1, HarnessControl.wireGuardStops)
            assertFalse("the WireGuard tunnel is down", HarnessControl.wireGuardUp)
        }
        assertEquals("no visit noted", -1L, (bridgeField("settingsStopInstance") as java.util.concurrent.atomic.AtomicLong).get())
        assertEquals("the restart's hold released", 0,
            (bridgeField("processRestartHolds") as java.util.concurrent.atomic.AtomicInteger).get())
        assertEquals("Android 9: the app stops no host", 0, HarnessControl.hostStops)
        assertTrue(HarnessControl.notifications.toString(),
            HarnessControl.notifications.contains("startProtocol(null,IDLE,reconnecting=false,action=true)"))
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
        assertNull("nothing left to restore", registry().snapshot())
    }

    // The same on Android 10+ (Google TV 16 has no VPN settings either, same campaign): the stop Flutter sends
    // for an IDLE it still shows, Android's answer unknown without a host, ended in vpn_settings_unavailable,
    // an error in the app. It now ends in the app: IDLE, with nothing to stop.
    @Test fun aUserStopOfAnOrdinaryIdleWithoutAHostStaysIdleWithoutVpnSettings() {
        signIn()
        HarnessControl.flagsNeedAHost = true
        context.missingActivity = "android.settings.VPN_SETTINGS"
        HarnessMain.drain()
        assertEquals("idle/null/null", published())
        assertNull(call("disconnectByUser").await().error)
        Thread.sleep(200)
        HarnessMain.drain()
        assertTrue(context.startedActivities.none { it.action == "android.settings.VPN_SETTINGS" })
        assertEquals("idle/null/null", published())
        assertEquals(0, HarnessControl.wireGuardStops)
        assertEquals(0, HarnessControl.hostStops)
        assertEquals("no visit noted", -1L, (bridgeField("settingsStopInstance") as java.util.concurrent.atomic.AtomicLong).get())
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
    }

    // A visit the app never comes back from (the tile's, left for the home screen) ends after a few
    // minutes all the same: another app's VPN taking the place later keeps its cause.
    @Test fun aSettingsVisitWithoutTheAppEndsAfterAFewMinutes() {
        android.os.Build.VERSION.SDK_INT = 28
        SharedVpnHost.flags = null to null
        signIn()
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        eventually("connected delivered") { sink.events.contains(WIREGUARD_CONNECTED) }
        val service = VpnQuickTileService()
        HarnessMain.run { service.onClick() }
        HarnessMain.drain()
        assertEquals(listOf("intent:android.settings.VPN_SETTINGS"), TileService.launches.toList())
        android.os.SystemClock.advancedMillis = 6 * 60_000L
        HarnessMain.run { bridge.onVpnHostLost("tun_permission_revoked", bridge.captureHostLoss().first) }
        eventually("revoked") { bridge.quickTileState().messageCode == "tun_permission_revoked" }
        Thread.sleep(300)
        HarnessMain.drain()
        assertEquals(VpnStatus.ERROR, bridge.quickTileState().status)
        assertEquals("tun_permission_revoked", bridge.quickTileState().messageCode)
    }

    // A stop made in the settings stays that stop when the app comes back while it is still being
    // handled: the engine's own report, queued behind it, does not turn it into an error.
    @Test fun aStopMadeInSettingsStaysThatStopWhenTheAppReturnsDuringIt() {
        android.os.Build.VERSION.SDK_INT = 28
        SharedVpnHost.flags = null to null
        signIn()
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        eventually("connected delivered") { sink.events.contains(WIREGUARD_CONNECTED) }
        assertNull(call("openVpnSettings").await().error)
        sink.events.clear()
        val key = Gate("key request").also { HarnessControl.publicKeyGate = it }
        val keyRequest = call("getOrCreateWireGuardPublicKey", mapOf("account_id" to ACCOUNT))
        try {
            key.awaitReached()
            val loss = bridge.captureHostLoss()
            WireGuardController.current!!.tunnelWentDown()
            Thread.sleep(200) // the engine's report queues on the tunnel mutex first
            HarnessMain.run { bridge.onVpnHostLost("tun_permission_revoked", loss.first) }
            appResumed()
        } finally { key.open() }
        assertNull(keyRequest.await().error)
        eventually("idle") { bridge.quickTileState().status == VpnStatus.IDLE }
        Thread.sleep(300)
        val events = settledEvents()
        assertEquals(VpnStatus.IDLE, bridge.quickTileState().status)
        assertNull(bridge.quickTileState().messageCode)
        assertFalse(events.toString(), events.any { it.startsWith("error/") })
    }

    // A connection held by the tunnel mutex until its handshake (here a tile click) does not hold
    // getState: past a short wait, the state last published answers.
    @Test fun getStateAnswersWhileAConnectionHoldsTheTunnel() {
        signIn()
        storeTileProfile()
        val handshake = Gate("handshake").also { HarnessControl.wireGuardConnectGate = it }
        val tile = clickTile()
        try {
            handshake.awaitReached()
            val state = call("getState")
            eventually("getState answered", seconds = 4) { !state.pending }
            assertNull(state.error)
            val map = state.value as Map<*, *>
            assertEquals("connecting", map["status"])
            assertEquals("wireguard", map["protocol"])
            assertNotNull(map["system_protection"])
        } finally { handshake.open() }
        await(tile, "tile callback")
        assertEquals("connected", (call("getState").await().value as Map<*, *>)["status"])
    }

    // A brief hold is waited out: getState then reads the durable state itself.
    @Test fun getStateWaitsOutABriefHoldOfTheTunnel() {
        signIn()
        armResume()
        val key = Gate("key request").also { HarnessControl.publicKeyGate = it }
        val keyRequest = call("getOrCreateWireGuardPublicKey", mapOf("account_id" to ACCOUNT))
        var state: ResultProbe? = null
        try {
            key.awaitReached()
            state = call("getState")
            Thread.sleep(100)
            assertTrue(state.pending)
        } finally { key.open() }
        assertNull(keyRequest.await().error)
        assertEquals("ready", ((state!!.await().value as Map<*, *>)["system_protection"] as Map<*, *>)["resume_state"])
    }

    /** How many of ten getState with a live tunnel read [slot]: a one-shot gate, already open, goes with the first read. */
    private fun readsOfTenPolls(slot: SecureStorageSlot): Int = (1..10).count {
        HarnessControl.slotReadGate = slot to Gate("poll").also { it.open() }
        assertEquals("connected", (call("getState").await().value as Map<*, *>)["status"])
        (HarnessControl.slotReadGate == null).also { HarnessControl.slotReadGate = null }
    }

    // T3-2: the application polls a live tunnel each second, with OpenVPN in the background too. Each poll opened
    // the Keystore twice for the account and the device this tunnel runs for.
    @Test fun aPollOfALiveTunnelDecryptsNothing() {
        fun polled(protocol: String) {
            for (slot in listOf(SecureStorageKeyPolicy.activeUser(), SecureStorageKeyPolicy.currentDevice(ACCOUNT),
                SecureStorageKeyPolicy.systemVpnResume())) assertEquals("$protocol, ${slot.key}", 0, readsOfTenPolls(slot))
        }
        signIn()
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        polled("WireGuard")
        assertNull(call("disconnect").await().error)
        connectOpenVpn()
        polled("OpenVPN")
        // It still finds the revocation a cleanup left to finish for this device.
        val digest = "c".repeat(64)
        HarnessControl.openVpnRevocationMarker = digest
        val revocation = (call("getState").await().value as Map<*, *>)["openvpn_revocation"] as Map<*, *>
        assertEquals(digest, revocation["csr_sha256"])
    }

    // Opening the app during that connection: the startup restoration, in its order, reads what it
    // needs and rewrites the session it read without waiting for the handshake. A write that changes
    // the session still waits for the connection.
    @Test fun theStartupRestorationAnswersWhileAConnectionHoldsTheTunnel() {
        signIn()
        storeTileProfile()
        val digest = "c".repeat(64)
        HarnessControl.openVpnRevocationMarker = digest
        val other = """{"access_token":"other-token","expires_at":"2099-01-01T00:00:00Z"}"""
        val handshake = Gate("handshake").also { HarnessControl.wireGuardConnectGate = it }
        val tile = clickTile()
        var replacing: ResultProbe? = null
        try {
            handshake.awaitReached()
            fun answered(method: String, arguments: Any? = null): ResultProbe = call(method, arguments).also { probe ->
                eventually("$method answered", seconds = 4) { !probe.pending }
                assertNull(method, probe.error)
            }
            assertEquals("connecting", (answered("getState").value as Map<*, *>)["status"])
            assertEquals(SESSION, answered("storageReadSession").value)
            answered("storageWriteAccountSession", mapOf("account_id" to ACCOUNT, "payload" to SESSION))
            assertEquals(DEVICE, answered("storageReadCurrentDevice", mapOf("account_id" to ACCOUNT)).value)
            val revocation = answered("getOpenVpnRevocation", mapOf("account_id" to ACCOUNT, "device_id" to DEVICE))
            assertEquals(digest, (revocation.value as Map<*, *>)["csr_sha256"])
            answered("storageReadVerificationNeeded", mapOf("account_id" to ACCOUNT))
            replacing = call("storageWriteAccountSession", mapOf("account_id" to ACCOUNT, "payload" to other))
            Thread.sleep(1_500)
            assertTrue(replacing.pending)
            assertEquals(SESSION, SecureKeystoreStore.raw(SecureStorageKeyPolicy.accountSession(ACCOUNT)))
        } finally { handshake.open() }
        await(tile, "tile callback")
        assertNull(replacing!!.await().error)
        assertEquals(other, SecureKeystoreStore.raw(SecureStorageKeyPolicy.accountSession(ACCOUNT)))
        assertEquals(digest, ((call("getOpenVpnRevocation", mapOf("account_id" to ACCOUNT, "device_id" to DEVICE))
            .await().value) as Map<*, *>)["csr_sha256"])
    }

    // Another app's VPN takes the place (VM Android 17, 20/11/2026): Android calls onRevoke(), then
    // onDestroy() while the stop started by the revocation is still running. Both callbacks report
    // the same loss: one error, the revocation, never vpn_host_destroyed, which Flutter sends as an
    // automatic diagnostic report.
    @Test fun aVpnTakenByAnotherAppIsOneLossNotAHostDestruction() {
        signIn()
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        eventually("connected delivered") { sink.events.contains(WIREGUARD_CONNECTED) }
        sink.events.clear()
        val stop = Gate("engine stop").also { HarnessControl.wireGuardStopGate = it }
        try {
            HarnessMain.run { bridge.onVpnHostLost("tun_permission_revoked", bridge.captureHostLoss().first) }
            stop.awaitReached()
            HarnessMain.run { bridge.onVpnHostLost("vpn_host_destroyed", bridge.captureHostLoss().first) }
        } finally { stop.open() }
        eventually("stopped") { HarnessControl.wireGuardStops == 1 && bridge.quickTileState().status == VpnStatus.ERROR }
        Thread.sleep(300)
        val events = settledEvents()
        assertFalse(events.toString(), events.any { it.contains("vpn_host_destroyed") })
        assertEquals(VpnStatus.ERROR, bridge.quickTileState().status)
        assertEquals("tun_permission_revoked", bridge.quickTileState().messageCode)
        assertEquals(1, HarnessControl.wireGuardStops)
    }

    @Test fun restoreInterruptedByDeathIsNotRetried() {
        signIn()
        armResume()
        assertNotNull(registry().reserve(SESSION, WireGuardController.IDENTITY))
        processDeath()
        processRestart()
        settleSystemJob()
        assertEquals(0, HarnessControl.hostStarts)
        assertEquals(SystemVpnResumeStatus.RESERVED, registry().snapshot()!!.status)
        assertTrue(settledEvents().toString(), settledEvents().isEmpty())
        assertEquals(false, HarnessControl.sentinel.lastOrNull())
    }

    @Test fun refusedHostStartKeepsTheRecordReadyAndShowsNothing() {
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        processDeath()
        HarnessControl.hostStartFailure = "vpn_host_unavailable"
        processRestart()
        settleSystemJob()
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        assertEquals(0, HarnessControl.hostStarts)
        assertEquals(1, HarnessControl.wireGuardConnects)
        assertTrue(settledEvents().toString(), settledEvents().isEmpty())
        assertFalse(HarnessControl.notifications.toString(), HarnessControl.notifications.any { it.contains(",ERROR,") })
    }

    @Test fun foreignVpnOrMissingConsentSkipsWithoutSideEffects() {
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        processDeath()
        // prepare() would take the VPN over from the app the user chose meanwhile.
        ConnectivityManager.vpn = Network()
        VpnService.reset()
        processRestart()
        settleSystemJob()
        assertEquals(0, VpnService.prepareCalls.get())
        assertEquals(0, HarnessControl.hostStarts)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        assertTrue(settledEvents().toString(), settledEvents().isEmpty())
        ConnectivityManager.vpn = null
        VpnService.consentIntent = Intent()
        processRestart()
        settleSystemJob()
        assertEquals(1, VpnService.prepareCalls.get())
        assertEquals(0, HarnessControl.hostStarts)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
    }

    // Campaign 26/11 (N4, D1 and D2, Android 14): OpenVPN connected, permanent VPN on, all networks
    // off, then a crash. Android restarted the process; the restart waited 30 s for a network, gave
    // up and disarmed, and when the network came back nothing restored the tunnel: traffic left
    // outside the VPN, while the dead process's Â« Reconnexionâ€¦ Â· trafic bloquÃ© Â» stayed shown. The
    // restart now waits for as long as it takes, its host in the foreground, the record READY and
    // the restart armed; its notification says the traffic is not protected; the network back, it
    // restores the tunnel.
    @Test fun aProcessRestartWithoutNetworkWaitsForItThenRestores() {
        armed { connectOpenVpn(); OPENVPN_CONNECTED }
        processDeath(leftHost = DEAD_PROCESS_RECONNECTING)
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        processRestart()
        eventually("the wait shown") { published() == "connecting/openvpn/system_vpn_restoring" }
        assertEquals("its own host, in the foreground", 1, HarnessControl.hostStarts)
        assertNull("the dead process's notification stayed", HarnessControl.orphanedHostNotification)
        assertEquals("startProtocol(OPENVPN,CONNECTING,reconnecting=false,action=true)", HarnessControl.notifications.last())
        assertEquals("waiting_network", shownResume().first)
        assertEquals("nothing reserved before a network", SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        eventually("armed for another death while it waits") { HarnessControl.sentinel.lastOrNull() == true }
        // Past the 30 s after which the restart used to give up.
        Thread.sleep(31_000)
        assertTrue("the restart gave up", systemJob()?.isActive == true)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        assertEquals(true, HarnessControl.sentinel.lastOrNull())
        assertEquals(0, HarnessControl.openVpnReconnects)
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("restored once the network is back", seconds = 10) { sink.events.contains(OPENVPN_CONNECTED) }
        settleSystemJob()
        assertEquals(1, HarnessControl.openVpnReconnects)
        assertEquals(1, HarnessControl.hostStarts)
        assertEquals(0, HarnessControl.hostStops)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
        assertFalse("Â« trafic bloquÃ© Â» without a retained TUN", HarnessControl.notifications.any { it.contains("reconnecting=true") })
    }

    // Killed again while it waits (memory, a crash): the record is still READY and the restart
    // armed, so the next restart waits and restores the same way. A RESERVED record is never
    // retried: none is left by a death before a network.
    @Test fun aDeathWhileTheRestartWaitsIsRestoredByTheNextRestart() {
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        processDeath()
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        processRestart()
        eventually("the wait shown") { published() == "connecting/wireguard/system_vpn_restoring" }
        eventually("armed while it waits") { HarnessControl.sentinel.lastOrNull() == true }
        processDeath(leftHost = "startProtocol(WIREGUARD,CONNECTING,reconnecting=false,action=true)")
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        processRestart()
        eventually("the wait shown again") { published() == "connecting/wireguard/system_vpn_restoring" }
        eventually("armed again") { HarnessControl.sentinel.lastOrNull() == true }
        SharedVpnHost.flags = true to false
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("restored", seconds = 10) { sink.events.contains(WIREGUARD_CONNECTED) }
        settleSystemJob()
        assertEquals("the connection before the deaths, then one restore", 2, HarnessControl.wireGuardConnects)
        assertEquals("one host per process", 2, HarnessControl.hostStarts)
        assertNull(HarnessControl.orphanedHostNotification)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        eventually("re-armed once Android reports the permanent VPN", seconds = 6) { HarnessControl.sentinel.lastOrNull() == true }
    }

    // While the restart waits, another app's VPN came up: prepare() would take it over. The network
    // back, the checks run again and the restart is skipped as before: nothing prepared, reserved
    // or published as an error, its host stopped, nothing left shown, the restart disarmed.
    @Test fun aWaitingRestartNeverTakesOverAnotherVpnAndLeavesNothingShown() {
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        processDeath(leftHost = "startProtocol(WIREGUARD,CONNECTING,reconnecting=true,action=false)")
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        processRestart()
        eventually("the wait shown") { published() == "connecting/wireguard/system_vpn_restoring" }
        VpnService.reset()
        ConnectivityManager.vpn = Network()
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        settleSystemJob()
        assertEquals(0, VpnService.prepareCalls.get())
        assertEquals("only the connection before the death", 1, HarnessControl.wireGuardConnects)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        assertEquals(1, HarnessControl.hostStops)
        assertFalse(HarnessControl.hostRunning)
        assertNull(HarnessControl.orphanedHostNotification)
        assertEquals(VpnStatus.IDLE, bridge.quickTileState().status)
        assertEquals("startProtocol(null,IDLE,reconnecting=false,action=false)", HarnessControl.notifications.last())
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
        assertEquals(false, HarnessControl.sentinel.lastOrNull())
    }

    // Android 10 and 11 tell which app is the permanent VPN: moved to another app during the wait,
    // it is not restored, and the restart ends as above.
    @Test fun aPermanentVpnMovedToAnotherAppDuringTheWaitIsNotRestored() {
        android.os.Build.VERSION.SDK_INT = 30
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        processDeath()
        android.provider.Settings.Secure.readable = true
        android.provider.Settings.Secure.alwaysOnVpnApp = context.packageName
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        processRestart()
        eventually("the wait shown") { published() == "connecting/wireguard/system_vpn_restoring" }
        VpnService.reset()
        android.provider.Settings.Secure.alwaysOnVpnApp = "com.example.othervpn"
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        settleSystemJob()
        assertEquals(0, VpnService.prepareCalls.get())
        assertEquals(1, HarnessControl.wireGuardConnects)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        assertEquals(1, HarnessControl.hostStops)
        assertEquals(VpnStatus.IDLE, bridge.quickTileState().status)
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
        assertEquals(false, HarnessControl.sentinel.lastOrNull())
    }

    // A stop from the app ends the wait at once, the host with it: nothing is restored when the
    // network comes back.
    @Test fun anExplicitStopEndsAWaitingRestartAtOnce() {
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        processDeath()
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        processRestart()
        eventually("the wait shown") { published() == "connecting/wireguard/system_vpn_restoring" }
        // The waiting host is no established VPN: Android answers isAlwaysOn() false, the app stops it itself.
        SharedVpnHost.flags = false to false
        assertNull(call("disconnectByUser").await().error)
        settleSystemJob()
        assertEquals(VpnStatus.IDLE, bridge.quickTileState().status)
        assertNull("tombstone", registry().snapshot())
        assertEquals(1, HarnessControl.hostStops)
        assertFalse(HarnessControl.hostRunning)
        assertEquals(false, HarnessControl.sentinel.lastOrNull())
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        Thread.sleep(500)
        assertEquals("only the connection before the death", 1, HarnessControl.wireGuardConnects)
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
    }

    // The end of the session ends the wait at once too, and nothing is restored afterwards.
    @Test fun aSessionEndEndsAWaitingRestartAtOnce() {
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        processDeath()
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        processRestart()
        eventually("the wait shown") { published() == "connecting/wireguard/system_vpn_restoring" }
        SharedVpnHost.flags = false to false
        assertNotNull(call("storageClearSession", mapOf("reason" to "voluntary")).await().value)
        settleSystemJob()
        assertEquals(VpnStatus.IDLE, bridge.quickTileState().status)
        assertNull(registry().snapshot())
        assertFalse(HarnessControl.hostRunning)
        assertEquals(false, HarnessControl.sentinel.lastOrNull())
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        Thread.sleep(500)
        assertEquals(1, HarnessControl.wireGuardConnects)
    }

    // The host start refused while there is no network: nothing waits, nothing is shown or written,
    // the record stays READY, as for a host refused with a network.
    @Test fun aHostRefusedForTheWaitKeepsTheRecordReadyAndShowsNothing() {
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        processDeath()
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        HarnessControl.hostStartFailure = "vpn_host_unavailable"
        processRestart()
        settleSystemJob()
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        assertEquals(0, HarnessControl.hostStarts)
        assertTrue(settledEvents().toString(), settledEvents().isEmpty())
        assertEquals("startProtocol(null,IDLE,reconnecting=false,action=false)", HarnessControl.notifications.last())
        assertEquals(false, HarnessControl.sentinel.lastOrNull())
    }

    // Campaign 26/11 (D2): the dead process's host record kept its last notification, with no
    // tunnel and no restore (here without the permanent VPN, the process started for the tile).
    // The next process releases it once nothing of its own uses a host.
    @Test fun aHostLeftByADeadProcessIsReleasedWhenTheNextProcessStarts() {
        connectOpenVpn()
        processDeath(leftHost = DEAD_PROCESS_RECONNECTING)
        eventually("released") { HarnessControl.orphanedHostNotification == null }
        assertTrue(HarnessControl.orphanReleases >= 1)
        assertEquals(0, HarnessControl.hostStarts)
        assertTrue(settledEvents().toString(), settledEvents().isEmpty())
        // After a stop, a restart has nothing to restore: it leaves nothing shown either.
        assertNull(call("disconnect").await().error)
        processDeath(leftHost = "startProtocol(null,IDLE,reconnecting=false,action=false)")
        processRestart()
        settleSystemJob()
        assertNull(HarnessControl.orphanedHostNotification)
        assertEquals(0, HarnessControl.hostStarts)
        assertTrue(settledEvents().toString(), settledEvents().isEmpty())
    }

    // Review of D1 and D2 (27/11): an internal disconnect (an identity change, a revoked device)
    // keeps the host and shows IDLE. When it ended before the waiting restart's cleanup, that
    // cleanup saw something else shown and left the host it had started only to wait in the
    // foreground: no tunnel, no restore, no restart armed. The restart is held here in its look at
    // the network until the disconnect has ended, the order a device may take.
    @Test fun aPlainDisconnectEndingBeforeTheWaitingRestartStillStopsItsHost() {
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        processDeath()
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        processRestart()
        eventually("the wait shown") { published() == "connecting/wireguard/system_vpn_restoring" }
        eventually("armed while it waits") { HarnessControl.sentinel.lastOrNull() == true }
        SharedVpnHost.flags = false to false
        val restart = systemJob()!!
        val look = Gate("network look").also { HarnessControl.networkCheckGate = it }
        HarnessControl.networkReport?.invoke(false)
        look.awaitReached()
        try {
            assertNull(call("disconnect").await().error)
            assertEquals("the disconnect ended first", VpnStatus.IDLE, bridge.quickTileState().status)
            assertTrue(HarnessControl.hostRunning)
        } finally {
            look.open()
        }
        kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeout(10_000) { restart.join() } }
        HarnessMain.drain()
        assertFalse("the waiting host stayed in the foreground", HarnessControl.hostRunning)
        assertEquals(1, HarnessControl.hostStops)
        assertEquals(VpnStatus.IDLE, bridge.quickTileState().status)
        assertEquals(false, HarnessControl.sentinel.lastOrNull())
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
    }

    // Review of D1 and D2 (27/11): Android's own start (the permanent VPN chosen again in the
    // settings) supersedes the waiting restart. The superseded restart's cleanup showed IDLE
    // (Â« DÃ©connectÃ© Â», an IDLE notification) before Android's start showed its own restore. That
    // start is held here before anything of its own, so the superseded restart ends first.
    @Test fun androidStartDuringTheWaitShowsNoIdleAndKeepsTheHost() {
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        processDeath()
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        processRestart()
        eventually("the wait shown") { published() == "connecting/wireguard/system_vpn_restoring" }
        eventually("armed while it waits") { HarnessControl.sentinel.lastOrNull() == true }
        val restart = systemJob()!!
        val androidStart = holdNextSystemStart()
        val events = settledEvents().size
        val notes = HarnessControl.notifications.size
        systemStart()
        try {
            androidStart.awaitReached()
            kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeout(10_000) { restart.join() } }
            val shown = settledEvents().drop(events)
            val notified = HarnessControl.notifications.toList().drop(notes)
            assertFalse("IDLE while Android's start took over: $shown / $notified",
                shown.any { it.startsWith("idle/") } || notified.any { it.contains("IDLE") })
            assertEquals("connecting/wireguard/system_vpn_restoring", published())
            assertTrue("the host Android's start received", HarnessControl.hostRunning)
        } finally {
            androidStart.open()
        }
        context.services[UserManager::class.java] = UserManager()
        SharedVpnHost.flags = true to false
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("restored", seconds = 10) { sink.events.contains(WIREGUARD_CONNECTED) }
        settleSystemJob()
        assertEquals(settledEvents().toString(), 1, settledEvents().count { it == WIREGUARD_CONNECTED })
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("idle/") || it.startsWith("error/") })
        assertEquals(2, HarnessControl.wireGuardConnects)
        assertEquals(1, HarnessControl.hostStarts)
        assertEquals(0, HarnessControl.hostStops)
    }

    // Review of D1 and D2 (27/11): what the superseded restart showed is Android's start's to end. A
    // preparation (which publishes nothing) cancels that start before it showed anything: the wait
    // is not left shown as a restore that no longer runs.
    @Test fun androidStartThatTookOverTheWaitLeavesNothingShownWhenCancelledFirst() {
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        processDeath()
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        processRestart()
        eventually("the wait shown") { published() == "connecting/wireguard/system_vpn_restoring" }
        val restart = systemJob()!!
        val androidStart = holdNextSystemStart()
        systemStart()
        val takeover = try {
            androidStart.awaitReached()
            kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeout(10_000) { restart.join() } }
            systemJob()!!.also { assertNull(call("prepareTunnelRequest", mapOf("account_id" to ACCOUNT)).await().error) }
        } finally {
            androidStart.open()
        }
        kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeout(10_000) { takeover.join() } }
        HarnessMain.drain()
        assertEquals("left shown as a restore", VpnStatus.IDLE, bridge.quickTileState().status)
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
        assertEquals("only the connection before the death", 1, HarnessControl.wireGuardConnects)
    }

    // Review of D1 (27/11): the host started for the wait may reach the foreground after
    // HOST_RUNNING_WAIT_MS (a busy main thread). Android refuses the sentinel's start to an idle
    // uid, and the result of that wait was ignored: a death during the wait was then not restored.
    // The restart is armed again once that host runs, and still restores at the network's return.
    @Test fun aWaitingHostLateInTheForegroundIsArmedOnceItRuns() {
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        processDeath()
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        HarnessControl.hostLateChecks = 1
        processRestart()
        eventually("the wait shown") { published() == "connecting/wireguard/system_vpn_restoring" }
        eventually("armed once the host runs") { HarnessControl.sentinel.lastOrNull() == true }
        assertEquals("refused while the host was not in the foreground", 1, HarnessControl.sentinelRefusals)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        SharedVpnHost.flags = true to false
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("restored", seconds = 10) { sink.events.contains(WIREGUARD_CONNECTED) }
        settleSystemJob()
        assertEquals(2, HarnessControl.wireGuardConnects)
        assertEquals(1, HarnessControl.hostStarts)
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
    }

    // Review of D2 (27/11): with Â« Bloquer les connexions sans VPN Â», the wait said Â« non protÃ©gÃ© Â»
    // while Android blocked the traffic. A host that established no VPN cannot ask Android (it
    // answers false, knowing nothing); Android 8 to 11 let the app read the setting for the app they
    // name. Second pass (27/11): the published state, which the app shows, said Â« non protÃ©gÃ© Â» and
    // Â« VPN permanent inactif Â» meanwhile; it now says what the settings say, as the notification.
    @Test fun underALockdownAndroid11ShowsTheWaitNeverSaysUnprotected() {
        android.os.Build.VERSION.SDK_INT = 30
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        processDeath()
        android.provider.Settings.Secure.readable = true
        android.provider.Settings.Secure.alwaysOnVpnApp = context.packageName
        android.provider.Settings.Secure.alwaysOnVpnLockdown = "1"
        SharedVpnHost.flags = false to false
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        processRestart()
        eventually("the wait shown") { published() == "connecting/wireguard/system_vpn_restoring" }
        assertEquals("startProtocol(WIREGUARD,CONNECTING,reconnecting=false,action=false)", HarnessControl.notifications.last())
        assertFalse(HarnessControl.notifications.toString(), HarnessControl.notifications.any { it.contains("action=true") })
        assertEquals("the app says what the notification says", true to true, publishedFlags())
        assertEquals(true to true, readFlags())
        SharedVpnHost.flags = true to true
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("restored", seconds = 10) { sink.events.contains(WIREGUARD_CONNECTED) }
        settleSystemJob()
        assertFalse(HarnessControl.notifications.toString(), HarnessControl.notifications.any { it.contains("action=true") })
    }

    // Review of D1 and D2, second pass (27/11): Android 12+ refuse always_on_vpn_app but let every
    // app read always_on_vpn_lockdown (@Readable), which Android stores as "1" exactly when the
    // permanent VPN blocks traffic without it. The bridge read the refused key first: under
    // lockdown, the Android 14 wait said Â« non protÃ©gÃ© Â» for as long as it lasted, while Android
    // blocked the traffic. It no longer does, and the published state says the same.
    @Test fun underALockdownAndroid14TheWaitNeverSaysUnprotected() {
        waitOnAndroid14(lockdown = "1")
        assertEquals("startProtocol(WIREGUARD,CONNECTING,reconnecting=false,action=false)", HarnessControl.notifications.last())
        assertFalse(HarnessControl.notifications.toString(), HarnessControl.notifications.any { it.contains("action=true") })
        assertEquals("lockdown known, the permanent VPN app unreadable", null to true, publishedFlags())
        assertEquals(null to true, readFlags())
        SharedVpnHost.flags = true to true
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("restored", seconds = 10) { sink.events.contains(WIREGUARD_CONNECTED) }
        settleSystemJob()
        assertFalse(HarnessControl.notifications.toString(), HarnessControl.notifications.any { it.contains("action=true") })
        assertEquals(true to true, publishedFlags())
    }

    // The same wait without the lockdown: nothing holds the traffic back, both still say so. Android
    // answers the waiting host false (no established VPN): never published as Â« VPN permanent
    // inactif Â», which it does not know (second pass, 27/11).
    @Test fun withoutLockdownAndroid14TheWaitSaysUnprotectedAndNoFalsePermanentVpn() {
        waitOnAndroid14(lockdown = "0")
        assertEquals("startProtocol(WIREGUARD,CONNECTING,reconnecting=false,action=true)", HarnessControl.notifications.last())
        assertEquals("never a false Android did not know", null to false, publishedFlags())
        assertEquals(null to false, readFlags())
        assertNull(call("disconnect").await().error)
        settleSystemJob()
    }

    // Second pass (27/11): with the permanent VPN unknown, Flutter's stop opens Android's settings. A
    // restore waiting has no tunnel the settings could stop, and on Android 12+ a permanent VPN only
    // switched off there is not seen (known limit): the stop must end the wait in the app, whatever
    // Android answers. Here it answers nothing at all (flags unknown, as on Android 8 and 9).
    @Test fun aUserStopDuringTheWaitEndsItInTheAppWhileThePermanentVpnIsUnknown() {
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        processDeath()
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        processRestart()
        eventually("the wait shown") { published() == "connecting/wireguard/system_vpn_restoring" }
        assertNull(publishedFlags().first)
        assertNull(call("disconnectByUser").await().error)
        settleSystemJob()
        assertTrue(context.startedActivities.none { it.action == "android.settings.VPN_SETTINGS" })
        assertEquals(VpnStatus.IDLE, bridge.quickTileState().status)
        assertNull("tombstone", registry().snapshot())
        assertEquals(1, HarnessControl.hostStops)
        assertFalse(HarnessControl.hostRunning)
        assertEquals(false, HarnessControl.sentinel.lastOrNull())
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        Thread.sleep(500)
        assertEquals("only the connection before the death", 1, HarnessControl.wireGuardConnects)
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
    }

    // Second pass (27/11): a waiting restart skipped at the network's return (another VPN, gone
    // again since) gave way to Android's own start only until its cleanup began. A start Android
    // sent during that cleanup (FuzeVPN chosen again as the permanent VPN) was refused, then the
    // cleanup showed IDLE and stopped the host that start reached: nothing restored. The cleanup is
    // held here behind a key request holding the tunnel mutex, once the restart is over.
    @Test fun androidStartDuringTheCleanupOfASkippedWaitRestores() {
        waitingWireGuardRestart()
        SharedVpnHost.flags = false to false
        val restart = systemJob()!!
        val identity = Gate("reservation identity").also { HarnessControl.identityGate = it }
        ConnectivityManager.vpn = Network()
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        val key = Gate("key request")
        try {
            identity.awaitReached() // the reservation holds the tunnel mutex
            HarnessControl.publicKeyGate = key
            val keyRequest = call("getOrCreateWireGuardPublicKey", mapOf("account_id" to ACCOUNT))
            Thread.sleep(300) // queued on the mutex behind the reservation
            identity.open()
            key.awaitReached() // the skipped restart's cleanup now queues behind the key request
            eventually("the restart is over, its cleanup waits") { bridgeField("systemStartInFlight") == false }
            ConnectivityManager.vpn = null
            val events = settledEvents().size
            systemStart()
            key.open()
            assertNull(keyRequest.await().error)
            eventually("restored", seconds = 10) { sink.events.contains(WIREGUARD_CONNECTED) }
            joinJob(restart)
            settleSystemJob()
            assertFalse("IDLE shown while Android's start took over", settledEvents().drop(events).any { it.startsWith("idle/") })
        } finally { identity.open(); key.open() }
        assertEquals(1, settledEvents().count { it == WIREGUARD_CONNECTED })
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
        assertEquals("the host Android's start reached was kept", 0, HarnessControl.hostStops)
        assertEquals(1, HarnessControl.hostStarts)
    }

    // Second pass (27/11): Android's own start reached the waiting restart's host while the cleanup
    // of that skipped restart stopped it: refused, then ended with the host. It is deferred to the
    // end of the stop, then started again on a host of the app's own.
    @Test fun androidStartDuringTheWaitingHostStopIsStartedAgain() {
        waitingWireGuardRestart()
        SharedVpnHost.flags = false to false
        val restart = systemJob()!!
        HarnessControl.duringHostStop = {
            ConnectivityManager.vpn = null // the other VPN gone, FuzeVPN the permanent VPN again
            androidStartOnHost(hostGone = false)
        }
        HarnessControl.afterHostStop = { hostDestroyed() }
        ConnectivityManager.vpn = Network()
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        joinJob(restart)
        eventually("restored", seconds = 10) { sink.events.contains(WIREGUARD_CONNECTED) }
        settleSystemJob()
        assertEquals(1, settledEvents().count { it == WIREGUARD_CONNECTED })
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
        assertEquals("the waiting host stopped, then the app's own for Android's start", 1, HarnessControl.hostStops)
        assertEquals(2, HarnessControl.hostStarts)
        assertTrue(HarnessControl.hostRunning)
    }

    // Second pass (27/11): a command (here a preparation) ends the waiting restart, whose cleanup
    // stops its host. Android's own start, reaching that host as it stopped, was killed with it and
    // reported twice as vpn_host_destroyed (an automatic diagnostic report). It is started again
    // instead, on a host of the bridge's own, as if it came just after: the command, whichever of
    // the two takes the tunnel mutex first, then ends it as any start it follows (the record it
    // ended, or its admission), and nothing is reported as a host loss.
    @Test fun androidStartDuringTheStopThatFollowsACommandIsNoHostLoss() {
        waitingWireGuardRestart()
        SharedVpnHost.flags = false to false
        val restart = systemJob()!!
        HarnessControl.duringHostStop = { androidStartOnHost(hostGone = false) }
        HarnessControl.afterHostStop = { hostDestroyed() }
        assertNull(call("prepareTunnelRequest", mapOf("account_id" to ACCOUNT)).await().error)
        joinJob(restart)
        Thread.sleep(300)
        settleSystemJob()
        Thread.sleep(300)
        HarnessMain.drain()
        val events = settledEvents()
        assertFalse(events.toString(), events.any { it.endsWith("/vpn_host_destroyed") })
        assertTrue(events.toString(), events.last() in setOf("idle/null/null", "error/null/system_vpn_resume_unavailable"))
        assertEquals("the waiting host stopped, then the bridge's own for Android's start", 1, HarnessControl.hostStops)
        assertEquals(2, HarnessControl.hostStarts)
        assertTrue("the host Android's start needs", HarnessControl.hostRunning)
        assertNull("the command ended the record", registry().snapshot())
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        Thread.sleep(500)
        assertEquals("only the connection before the death", 1, HarnessControl.wireGuardConnects)
    }

    // Second pass (27/11): Android started its permanent VPN between the listing and the stop of an
    // orphan release (FuzeVPN chosen again in the settings): the stop ended the record Android had
    // just created, and the start posted for its host found it gone. Nothing restored until the next
    // trigger. The start, counted when the host received it, is started again on the app's own host.
    @Test fun androidStartBetweenTheListingAndTheStopOfAnOrphanReleaseRestores() {
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        HarnessControl.duringOrphanRelease = { androidStartOnHost(hostGone = true) }
        processDeath(leftHost = "startProtocol(WIREGUARD,CONNECTED,reconnecting=false,action=false)")
        // The release runs as the process starts: what it publishes may precede processDeath's journal reset.
        eventually("restored", seconds = 10) { published() == WIREGUARD_CONNECTED }
        settleSystemJob()
        assertTrue(HarnessControl.orphanReleases >= 1)
        assertEquals("the connection before the death, then the restore", 2, HarnessControl.wireGuardConnects)
        assertEquals(1, HarnessControl.hostStarts)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
    }

    // Second pass (27/11): the restart found the network at its look under the tunnel mutex, and the
    // network was gone at the first look of its wait: a wait with no deadline, no host, no state, the
    // restart not armed, the dead process's notification kept. The reservation now looks again under
    // the mutex just before, and a network gone takes the wait with its host.
    @Test fun aNetworkLostRightAfterTheRestartsLookIsWaitedForWithItsHost() {
        armed { connectOpenVpn(); OPENVPN_CONNECTED }
        processDeath()
        HarnessControl.afterNetworkCheck = { com.fuzevpn.android.openvpn.OpenVpnController.network = false }
        processRestart()
        eventually("the wait shown") { published() == "connecting/openvpn/system_vpn_restoring" }
        assertEquals("its own host, in the foreground", 1, HarnessControl.hostStarts)
        assertEquals("waiting_network", shownResume().first)
        assertEquals("nothing reserved before a network", SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        eventually("armed while it waits") { HarnessControl.sentinel.lastOrNull() == true }
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("restored once the network is back", seconds = 10) { sink.events.contains(OPENVPN_CONNECTED) }
        settleSystemJob()
        assertEquals(1, HarnessControl.openVpnReconnects)
        assertEquals(1, HarnessControl.hostStarts)
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
    }

    // Second pass (27/11): a wait ended without a restore left resume_state "waiting_network" in the
    // IDLE its cleanup published, the record READY and nothing waiting any more.
    @Test fun aWaitEndedWithoutARestorePublishesTheRecordStateAgain() {
        waitingWireGuardRestart()
        assertEquals("waiting_network", bridge.quickTileState().systemProtection["resume_state"])
        VpnService.reset()
        ConnectivityManager.vpn = Network()
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        settleSystemJob()
        assertEquals(VpnStatus.IDLE, bridge.quickTileState().status)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        assertEquals("ready", bridge.quickTileState().systemProtection["resume_state"])
    }

    // Third review of D1 and D2 (27/11): the IDLE ending a wait skipped at the network's return (here
    // the stored session expired during a long wait, FuzeVPN still the permanent VPN with lockdown) was
    // published while the waiting host still ran. Android answers such a host that the permanent VPN is
    // off, knowing nothing: the app then showed Â« Protection systÃ¨me inactive Â» until it was on screen
    // again. The host now stops first, and the IDLE says what is known without it.
    @Test fun theIdleEndingASkippedWaitNeverSaysThePermanentVpnOffOnAndroid14() =
        skippedWaitUnderLockdown(sdk = 34, during = null to true)

    @Test fun theIdleEndingASkippedWaitNeverSaysThePermanentVpnOffOnAndroid11() =
        skippedWaitUnderLockdown(sdk = 30, during = true to true)

    // Same review: Â« Annuler Â» during that wait published IDLE while the waiting host still ran, then
    // stopped it, and Android's false stayed published. The stop is held here to end before the
    // restart's cleanup: the IDLE is published again once the host is gone.
    @Test fun aUserStopDuringTheWaitLeavesNoPermanentVpnOffPublished() {
        waitOnAndroid14(lockdown = "1")
        HarnessControl.flagsNeedAHost = true
        assertEquals(null to true, publishedFlags())
        val restart = systemJob()!!
        val look = Gate("network look").also { HarnessControl.networkCheckGate = it }
        HarnessControl.networkReport?.invoke(false)
        look.awaitReached()
        try {
            assertNull(call("disconnectByUser").await().error)
            assertEquals("the stop ended first", VpnStatus.IDLE, bridge.quickTileState().status)
            assertFalse(HarnessControl.hostRunning)
            assertEquals("unknown once the host is gone, the lockdown read", null to true, publishedFlags())
        } finally {
            look.open()
        }
        joinJob(restart)
        settleSystemJob()
        assertEquals(VpnStatus.IDLE, bridge.quickTileState().status)
        assertEquals(null to true, publishedFlags())
        assertEquals("idle:null/true", sink.protections.last())
        assertEquals(null to true, readFlags())
        assertTrue(context.startedActivities.none { it.action == "android.settings.VPN_SETTINGS" })
    }

    // Same review: Android's own start (FuzeVPN chosen again as the permanent VPN) superseded a skipped
    // restart while its cleanup read the record again. That cleanup had decided to show IDLE before the
    // read, and showed it after: Â« DÃ©connectÃ© Â» in the app, the tile and the notification while
    // Android's restore ran. The decision and the IDLE are now one step with Android's start.
    @Test fun androidStartDuringTheCleanupsRecordReadShowsNoIdle() {
        waitingWireGuardRestart()
        SharedVpnHost.flags = false to false
        val restart = systemJob()!!
        val identity = Gate("reservation identity").also { HarnessControl.identityGate = it }
        ConnectivityManager.vpn = Network()
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        val read = Gate("cleanup record read")
        try {
            identity.awaitReached()
            HarnessControl.resumeReadGate = read
            identity.open()
            read.awaitReached() // the restart is over, its cleanup reads the record again
            ConnectivityManager.vpn = null
            val events = settledEvents().size
            val notes = HarnessControl.notifications.size
            systemStart()
            assertNotSame("Android's start superseded the restart", restart, systemJob())
            read.open()
            joinJob(restart)
            eventually("restored", seconds = 10) { sink.events.contains(WIREGUARD_CONNECTED) }
            settleSystemJob()
            val shown = settledEvents().drop(events)
            val notified = HarnessControl.notifications.toList().drop(notes)
            assertFalse("IDLE while Android's start took over: $shown / $notified",
                shown.any { it.startsWith("idle/") } || notified.any { it.contains("IDLE") })
        } finally { identity.open(); read.open() }
        assertEquals(1, settledEvents().count { it == WIREGUARD_CONNECTED })
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
    }

    // Same review: a reservation that could not be written (Keystore) reserved nothing, yet the restart
    // refused Android's own start for the rest of its cleanup, as if it had. A start reaching the
    // waiting host as the cleanup stopped it was replayed on a new host, then refused: that host stayed
    // in the foreground with nothing restored. With nothing reserved, the restart gives way again.
    @Test fun androidStartDuringTheStopAfterAnUnwrittenReservationRestores() {
        waitingWireGuardRestart()
        SharedVpnHost.flags = false to false
        val restart = systemJob()!!
        HarnessControl.duringHostStop = {
            HarnessControl.writeFailure = null
            androidStartOnHost(hostGone = false)
        }
        HarnessControl.afterHostStop = { hostDestroyed() }
        HarnessControl.writeFailure = "secure_storage_write_failed"
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        joinJob(restart)
        eventually("restored", seconds = 10) { sink.events.contains(WIREGUARD_CONNECTED) }
        settleSystemJob()
        assertEquals(1, settledEvents().count { it == WIREGUARD_CONNECTED })
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
        assertEquals("the waiting host stopped, then the app's own for Android's start", 1, HarnessControl.hostStops)
        assertEquals(2, HarnessControl.hostStarts)
        assertEquals(2, HarnessControl.wireGuardConnects)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
    }

    // Same review: a skipped restart gave up its place to Android's own start only at the end of its
    // cleanup, its job still running its last lines (the log, the sentinel's sync): a start arriving
    // then was refused, and Android never sends it again. The ended restart no longer holds the place.
    @Test fun androidStartAtTheVeryEndOfASkippedRestartRestores() {
        waitingWireGuardRestart()
        SharedVpnHost.flags = false to false
        val restart = systemJob()!!
        var restartRunning: Boolean? = null
        HarnessControl.onSentinelSync = {
            (HarnessControl.hostStops >= 1).also { last ->
                if (last) {
                    ConnectivityManager.vpn = null
                    restartRunning = restart.isActive
                    HarnessMain.run { bridge.onSystemVpnStart() }
                }
            }
        }
        ConnectivityManager.vpn = Network()
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        joinJob(restart)
        eventually("restored", seconds = 10) { sink.events.contains(WIREGUARD_CONNECTED) }
        settleSystemJob()
        assertEquals("Android's start came while the restart still ran", true, restartRunning)
        assertEquals(1, settledEvents().count { it == WIREGUARD_CONNECTED })
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
        assertEquals(2, HarnessControl.wireGuardConnects)
    }

    // Third review of D1 and D2 (27/11): a command ended the waiting restart, whose cleanup replayed
    // Android's own start received during its host's stop and left its wait to that start. A second
    // command cancels the replayed start before it showed anything: the wait was left shown as a
    // restore that no longer runs. The replayed start inherits that wait, and ends it.
    @Test fun aReplayedStartCancelledBeforeShowingAnythingEndsTheWaitItInherited() {
        waitingWireGuardRestart()
        SharedVpnHost.flags = false to false
        val restart = systemJob()!!
        val androidStart = holdNextSystemStart()
        HarnessControl.duringHostStop = { androidStartOnHost(hostGone = false) }
        HarnessControl.afterHostStop = { hostDestroyed() }
        assertNull(call("prepareTunnelRequest", mapOf("account_id" to ACCOUNT)).await().error)
        try {
            androidStart.awaitReached() // the replayed start, held at its first step
            joinJob(restart)
            val replayed = systemJob()!!
            assertNull(call("prepareTunnelRequest", mapOf("account_id" to ACCOUNT)).await().error)
            androidStart.open()
            joinJob(replayed)
        } finally {
            androidStart.open()
        }
        Thread.sleep(100)
        val events = settledEvents()
        assertEquals("left shown as a restore: $events", "idle/null/null", published())
        assertFalse(events.toString(), events.any { it.startsWith("error/") })
        assertEquals("the waiting host, then the bridge's own for Android's start", 2, HarnessControl.hostStarts)
        assertEquals(1, HarnessControl.hostStops)
        assertNull("the commands ended the record", registry().snapshot())
        assertEquals("only the connection before the death", 1, HarnessControl.wireGuardConnects)
    }

    /**
     * Android [sdk], FuzeVPN the permanent VPN with lockdown, the wait shown ([during]: the flags it
     * publishes), then skipped at the network's return: the session expired meanwhile. The host is
     * modelled as Android answers it (HarnessControl.flagsNeedAHost): false while it runs without an
     * established VPN, nothing once it is gone.
     */
    private fun skippedWaitUnderLockdown(sdk: Int, during: Pair<Any?, Any?>) {
        android.os.Build.VERSION.SDK_INT = sdk
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        processDeath()
        android.provider.Settings.Secure.readable = true
        android.provider.Settings.Secure.alwaysOnVpnApp = context.packageName
        android.provider.Settings.Secure.alwaysOnVpnLockdown = "1"
        HarnessControl.flagsNeedAHost = true
        SharedVpnHost.flags = false to false
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        processRestart()
        eventually("the wait shown") { published() == "connecting/wireguard/system_vpn_restoring" }
        assertEquals(during, publishedFlags())
        val mark = sink.protections.size
        SecureKeystoreStore.put(SecureStorageKeyPolicy.accountSession(ACCOUNT),
            """{"access_token":"expired-during-the-wait","expires_at":"2001-01-01T00:00:00Z"}""")
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        settleSystemJob()
        assertEquals(VpnStatus.IDLE, bridge.quickTileState().status)
        assertFalse(HarnessControl.hostRunning)
        assertEquals(1, HarnessControl.hostStops)
        val delivered = sink.protections.drop(mark)
        assertTrue("the end of the wait delivered: $delivered", delivered.any { it.startsWith("idle:") })
        assertFalse("Â« VPN permanent inactif Â» delivered: $delivered", delivered.any { it.contains(":false/") })
        assertEquals("unknown, the lockdown read", null to true, publishedFlags())
        assertEquals(null to true, readFlags())
        assertEquals("only the connection before the death", 1, HarnessControl.wireGuardConnects)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
    }

    // Fourth review of D1 and D2 (27/11): the cleanup of a skipped wait stops the waiting host before
    // the IDLE that ends the wait. In between, the wait was still shown and Android, its host gone,
    // answered nothing: Â« Annuler Â» (Flutter's disconnectByUser for a restore waiting) opened Android's
    // VPN settings, where nothing stops a restore. What a system start shows without a tunnel is now
    // ended in the app up to the state that replaces it, and nothing is restored afterwards.
    @Test fun aUserStopOnceTheWaitingHostIsGoneEndsTheWaitInTheApp() {
        val restart = skippedWaitAtTheNetworksReturn()
        var shownAtTap: String? = null
        var tap: ResultProbe? = null
        HarnessControl.afterHostStop = {
            shownAtTap = published()
            tap = call("disconnectByUser")
        }
        ConnectivityManager.vpn = Network()
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        joinJob(restart)
        assertEquals("the wait still shown, its host gone", "connecting/wireguard/system_vpn_restoring", shownAtTap)
        assertNull(tap!!.await().error)
        assertStoppedInTheAppWithoutTheSettings()
    }

    // Control of the above: the same stop while the waiting host still runs (inside its stop).
    @Test fun aUserStopWhileTheWaitingHostStopsEndsTheWaitInTheApp() {
        val restart = skippedWaitAtTheNetworksReturn()
        var shownAtTap: String? = null
        var tap: ResultProbe? = null
        HarnessControl.duringHostStop = {
            shownAtTap = published()
            tap = call("disconnectByUser")
        }
        ConnectivityManager.vpn = Network()
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        joinJob(restart)
        assertEquals("connecting/wireguard/system_vpn_restoring", shownAtTap)
        assertNull(tap!!.await().error)
        assertStoppedInTheAppWithoutTheSettings()
    }

    // Same review: the tile clicked in that window followed the same path (VpnQuickTileService).
    @Test fun aTileClickOnceTheWaitingHostIsGoneEndsTheWaitInTheApp() {
        val restart = skippedWaitAtTheNetworksReturn()
        var shownAtTap: String? = null
        HarnessControl.afterHostStop = {
            shownAtTap = published()
            HarnessMain.run { VpnQuickTileService().onClick() }
        }
        ConnectivityManager.vpn = Network()
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        joinJob(restart)
        assertEquals("connecting/wireguard/system_vpn_restoring", shownAtTap)
        assertTrue("the tile opened the VPN settings: ${TileService.launches}", TileService.launches.none { it.contains("VPN_SETTINGS") })
        assertStoppedInTheAppWithoutTheSettings()
    }

    // Control of the above: the tile clicked during the wait, its host running, opens nothing either.
    @Test fun aTileClickDuringTheWaitNeverOpensTheSettings() {
        skippedWaitAtTheNetworksReturn()
        HarnessMain.run { VpnQuickTileService().onClick() }
        Thread.sleep(300)
        HarnessMain.drain()
        assertTrue(TileService.launches.toString(), TileService.launches.none { it.contains("VPN_SETTINGS") })
        assertTrue(context.startedActivities.none { it.action == "android.settings.VPN_SETTINGS" })
    }

    // Same review: a click on the tile during the wait (one rendered before it, SystemUI drops a click
    // on the unavailable tile of the wait) did nothing, and the restore went on. It ends the wait in the
    // app, as Â« Annuler Â» does.
    @Test fun aTileClickDuringTheWaitEndsItInTheApp() {
        skippedWaitAtTheNetworksReturn()
        HarnessMain.run { VpnQuickTileService().onClick() }
        assertStoppedInTheAppWithoutTheSettings()
    }

    // Same review: Flutter's stop of a restore waiting reads the protection, then sends disconnectByUser.
    // Both in the window after the waiting host's stop: the permanent VPN read as unknown, never off,
    // and the stop ends the wait in the app, with no visit to the settings noted.
    @Test fun flutterStopSequenceOnceTheWaitingHostIsGoneNeverOpensTheSettings() {
        val restart = skippedWaitAtTheNetworksReturn()
        var flagsAtTap: Pair<Any?, Any?>? = null
        var tap: ResultProbe? = null
        HarnessControl.afterHostStop = {
            flagsAtTap = readFlags()
            tap = call("disconnectByUser")
        }
        ConnectivityManager.vpn = Network()
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        joinJob(restart)
        assertEquals("the permanent VPN unknown, never off; the lockdown as the setting tells it", null to false, flagsAtTap)
        assertNull(tap!!.await().error)
        assertStoppedInTheAppWithoutTheSettings()
        assertEquals("no visit to the settings noted", -1L, (bridgeField("settingsStopInstance") as java.util.concurrent.atomic.AtomicLong).get())
    }

    // Control of the above: the same sequence while the waiting host still runs.
    @Test fun flutterStopSequenceWhileTheWaitingHostStopsNeverOpensTheSettings() {
        val restart = skippedWaitAtTheNetworksReturn()
        var tap: ResultProbe? = null
        HarnessControl.duringHostStop = {
            readFlags()
            tap = call("disconnectByUser")
        }
        ConnectivityManager.vpn = Network()
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        joinJob(restart)
        assertNull(tap!!.await().error)
        assertStoppedInTheAppWithoutTheSettings()
    }

    // Same review: the relecture made while the waiting host stops (the restart over, its wait still
    // shown) answered Android's false for that host: Â« VPN permanent inactif Â» for a moment.
    @Test fun theWaitShownDuringItsHostStopNeverReadsThePermanentVpnOff() {
        val restart = skippedWaitAtTheNetworksReturn()
        var shownAtRead: String? = null
        var flagsAtRead: Pair<Any?, Any?>? = null
        HarnessControl.duringHostStop = {
            shownAtRead = published()
            flagsAtRead = readFlags()
        }
        ConnectivityManager.vpn = Network()
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        joinJob(restart)
        settleSystemJob()
        assertEquals("connecting/wireguard/system_vpn_restoring", shownAtRead)
        assertEquals("unknown, never off; the lockdown as the setting tells it", null to false, flagsAtRead)
        assertEquals(VpnStatus.IDLE, bridge.quickTileState().status)
    }

    // Same review: a disconnectByUser that Flutter sent for the wait it still showed reaches native code
    // once the cleanup's IDLE is published (Flutter has not read it yet): it opened the settings. The IDLE
    // that ended a system start's state is still that start's, until anything else is published.
    @Test fun aUserStopSentBeforeFlutterReadTheIdleEndingTheWaitEndsItInTheApp() {
        val restart = skippedWaitAtTheNetworksReturn()
        ConnectivityManager.vpn = Network()
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        joinJob(restart)
        settleSystemJob()
        assertEquals("idle/null/null", published())
        assertEquals("the skipped restart leaves the record", SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        assertNull(call("disconnectByUser").await().error)
        assertStoppedInTheAppWithoutTheSettings()
    }

    // Control of the above: an IDLE that ended no system start (an explicit stop) follows Android's
    // answer, here none at all without a host: the settings, as before.
    @Test fun aUserStopOfAnIdleThatEndedNoRestoreFollowsAndroidsAnswer() {
        signIn()
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        assertNull(call("disconnect").await().error)
        HarnessControl.flagsNeedAHost = true
        assertEquals("idle/null/null", published())
        assertNull(call("disconnectByUser").await().error)
        HarnessMain.drain()
        assertEquals(1, context.startedActivities.count { it.action == "android.settings.VPN_SETTINGS" })
    }

    // Fourth review of D1 and D2 (27/11), found before it (major for one reviewer): a restore that
    // fails for good keeps its host for Android's permanent VPN. Its ERROR was published while the
    // restore still ran, with what the settings say; every relecture afterwards (getState,
    // getSystemVpnProtection: a cold start, a return to the foreground) took Android's false for that
    // host with no established VPN: Â« Protection systÃ¨me inactive Â» while FuzeVPN stayed the permanent
    // VPN with lockdown, and the notification did not say Â« non protÃ©gÃ© Â». Here the wait ends with the
    // network, the restore reserves on the waiting host, then the WireGuard identity is invalid.
    @Test fun aRestoreThatFailsForGoodAfterTheWaitNeverReadsThePermanentVpnOffOnAndroid14() =
        restoreFailedForGoodAfterTheWait(sdk = 34, permanent = null to true)

    @Test fun aRestoreThatFailsForGoodAfterTheWaitNeverReadsThePermanentVpnOffOnAndroid11() =
        restoreFailedForGoodAfterTheWait(sdk = 30, permanent = true to true)

    // Same finding: Android starts its permanent VPN at boot on its own host, the stored session expired.
    @Test fun androidsStartThatFailsAtBootNeverReadsThePermanentVpnOffOnAndroid14() =
        androidsStartFailsOnItsHost(sdk = 34, permanent = null to true, record = true)

    @Test fun androidsStartThatFailsAtBootNeverReadsThePermanentVpnOffOnAndroid11() =
        androidsStartFailsOnItsHost(sdk = 30, permanent = true to true, record = true)

    // Same finding: FuzeVPN chosen as the permanent VPN (or a reboot) with no READY record, the user
    // disconnected: ERROR system_vpn_resume_unavailable, Android's host kept.
    @Test fun androidsStartWithoutARecordNeverReadsThePermanentVpnOffOnAndroid14() =
        androidsStartFailsOnItsHost(sdk = 34, permanent = null to true, record = false)

    @Test fun androidsStartWithoutARecordNeverReadsThePermanentVpnOffOnAndroid11() =
        androidsStartFailsOnItsHost(sdk = 30, permanent = true to true, record = false)

    // Control of the above: an explicit connection that fails for good before its engine started a host
    // keeps none; its ERROR reads what is known without one, as before.
    @Test fun anExplicitConnectionThatFailsForGoodReadsWhatIsKnownWithoutAHost() {
        signIn()
        deviceLikeLockdown(34)
        HarnessControl.wireGuardConnect = { throw VpnNativeException("wireguard_identity_invalid") }
        assertEquals("wireguard_identity_invalid", call("connectWireGuard", wireGuardArguments()).await().error)
        HarnessMain.drain()
        assertEquals("error/wireguard/wireguard_identity_invalid", published())
        assertFalse(HarnessControl.hostRunning)
        assertEquals(null to true, publishedFlags())
        assertEquals(null to true, readFlags())
        assertEquals(null to true, (call("getState").await().value as Map<*, *>)["system_protection"].let {
            (it as Map<*, *>)["always_on"] to it["lockdown"]
        })
    }

    // Third review of D1 and D2 (27/11), behaviour pinned by the fourth and the fifth: an internal
    // disconnect (a change of identity, a revoked device) ends the wait first and shows IDLE while the
    // waiting host still runs, which Android answers false: that IDLE says what the settings say instead
    // (publishedSystemFlags). The restart's cleanup then stops that host and publishes that IDLE again
    // when what is known without it differs (Â« else if (release != null) republishIdleAfterHostStop() Â»):
    // on Android 11, the settings answered with the host, nothing does without it.
    @Test fun anInternalDisconnectDuringTheWaitIsPublishedAgainOnceItsHostIsGoneOnAndroid14() =
        internalDisconnectDuringTheWait(sdk = 34, withHost = "idle:null/true")

    @Test fun anInternalDisconnectDuringTheWaitIsPublishedAgainOnceItsHostIsGoneOnAndroid11() =
        internalDisconnectDuringTheWait(sdk = 30, withHost = "idle:true/true")

    // Same review, behaviour pinned by the fourth: a reservation refused (the record names another
    // identity by then) reserved nothing, so the restart gives way to Android's own start again up to
    // the end of its cleanup. A start reaching the waiting host as that cleanup stops it is replayed.
    @Test fun androidStartDuringTheStopAfterARefusedReservationRestores() {
        waitingWireGuardRestart()
        SharedVpnHost.flags = false to false
        val restart = systemJob()!!
        val identity = Gate("reservation identity").also { HarnessControl.identityGate = it }
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        try {
            identity.awaitReached() // the reservation read the READY record, then this device's identity
            registry().arm(profile, SESSION, OTHER_IDENTITY)
        } finally {
            HarnessControl.duringHostStop = {
                registry().arm(profile, SESSION, WireGuardController.IDENTITY)
                androidStartOnHost(hostGone = false)
            }
            HarnessControl.afterHostStop = { hostDestroyed() }
            identity.open()
        }
        joinJob(restart)
        eventually("restored", seconds = 10) { sink.events.contains(WIREGUARD_CONNECTED) }
        settleSystemJob()
        assertEquals(1, settledEvents().count { it == WIREGUARD_CONNECTED })
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
        assertEquals("the waiting host stopped, then the app's own for Android's start", 1, HarnessControl.hostStops)
        assertEquals(2, HarnessControl.hostStarts)
        assertEquals(2, HarnessControl.wireGuardConnects)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
    }

    // Same review, behaviour pinned by the fourth: a restart that reserved, then could not start its host,
    // gives the record back and gives way again. Android's own start reaching a host during the release
    // of a dead process's host record that follows is replayed, and restores from that record.
    @Test fun androidStartDuringTheReleaseAfterARecordGivenBackRestores() {
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        processDeath()
        // The release at this process's start is over: the next one follows the skipped restart.
        eventually("the release at the process start") {
            HarnessControl.orphanReleases >= 2 && bridgeField("hostReleaseInProgress") == false
        }
        val releases = HarnessControl.orphanReleases
        HarnessControl.hostStartFailure = "vpn_host_unavailable"
        HarnessControl.duringOrphanRelease = {
            HarnessControl.hostStartFailure = null
            androidStartOnHost(hostGone = true)
        }
        processRestart()
        eventually("restored", seconds = 10) { sink.events.contains(WIREGUARD_CONNECTED) }
        settleSystemJob()
        assertTrue(HarnessControl.orphanReleases > releases)
        assertEquals(1, settledEvents().count { it == WIREGUARD_CONNECTED })
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
        assertEquals("the connection before the death, then the restore", 2, HarnessControl.wireGuardConnects)
        assertEquals("only the host started for Android's start", 1, HarnessControl.hostStarts)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
    }

    // Fifth review of D1 and D2 (27/11), three findings of one cause, older than the fourth review: Android
    // answers false to a host with no established VPN, whatever the settings. The fourth review kept that
    // false out of what a system start shows, not out of what replaces it while that host still runs:
    // after the ERROR of a restore that kept Android's host, a plain disconnect (a change of location,
    // Â« Renouveler Â» refused again, Â« Annuler Â» of Â« Se connecter Â») showed IDLE with that host kept, and
    // every read said Â« Protection systÃ¨me inactive Â» while FuzeVPN stayed the permanent VPN with lockdown
    // (Android 11 even let the app read that it did). Without a tunnel of this app, a running host's
    // false is never published: the settings answer, or nothing (unknown).
    @Test fun aPlainDisconnectAfterTheErrorThatKeptItsHostNeverReadsThePermanentVpnOffOnAndroid14() =
        androidsStartFailsOnItsHost(sdk = 34, permanent = null to true, record = false) {
            assertNull(call("disconnect").await().error)
            "idle/null/null"
        }

    @Test fun aPlainDisconnectAfterTheErrorThatKeptItsHostNeverReadsThePermanentVpnOffOnAndroid11() =
        androidsStartFailsOnItsHost(sdk = 30, permanent = true to true, record = false) {
            assertNull(call("disconnect").await().error)
            "idle/null/null"
        }

    // Same review: Â« Se connecter Â» then Â« Annuler Â» after a restore failed for good past the wait
    // (Flutter prepares the request, then cancels with a plain disconnect).
    @Test fun aCancelledConnectionAfterARestoreThatFailedForGoodNeverReadsThePermanentVpnOff() =
        restoreFailedForGoodAfterTheWait(sdk = 34, permanent = null to true) {
            assertNull(call("prepareTunnelRequest", mapOf("account_id" to ACCOUNT)).await().error)
            assertNull(call("disconnect").await().error)
            "idle/null/null"
        }

    // Same review: from that ERROR, Â« Se connecter Â» fails for good on the host Android started; its
    // PREPARING, CONNECTING and ERROR said Â« VPN permanent inactif Â».
    @Test fun anExplicitConnectionFailingOnTheHostARestoreKeptNeverReadsThePermanentVpnOffOnAndroid14() =
        androidsStartFailsOnItsHost(sdk = 34, permanent = null to true, record = false, command = this::explicitConnectionRefused)

    @Test fun anExplicitConnectionFailingOnTheHostARestoreKeptNeverReadsThePermanentVpnOffOnAndroid11() =
        androidsStartFailsOnItsHost(sdk = 30, permanent = true to true, record = false, command = this::explicitConnectionRefused)

    // Same review, the general case: an explicit connection whose engine started the common host, then
    // found no handshake (a change of server timing out), keeps that host with its ERROR, no restore at all.
    @Test fun anExplicitConnectionWhoseEngineStartedTheHostNeverReadsThePermanentVpnOffOnAndroid14() =
        explicitConnectionStartingTheHostFails(sdk = 34, permanent = null to true)

    @Test fun anExplicitConnectionWhoseEngineStartedTheHostNeverReadsThePermanentVpnOffOnAndroid11() =
        explicitConnectionStartingTheHostFails(sdk = 30, permanent = true to true)

    // Fifth review (27/11), a branch of the fourth that no behaviour pinned (Â« status != CONNECTED && restoreView
    // == SHOWN && systemStartInFlight Â»): once a restore no longer runs, a command's state replaces the
    // ERROR that kept its host. A user stop then follows Android's answer, as for any explicit
    // connection's error: here none at all, Android's host gone meanwhile, so Android's VPN settings.
    @Test fun anExplicitConnectionsErrorAfterARestoresErrorFollowsAndroidsAnswer() {
        signIn()
        storeTileProfile()
        deviceLikeLockdown(34)
        HarnessControl.hostRunning = true // the host Android started for its permanent VPN
        systemStart()
        eventually("error shown", seconds = 15) { bridge.quickTileState().status == VpnStatus.ERROR }
        settleSystemJob()
        assertEquals("error/null/system_vpn_resume_unavailable", published())
        // That host destroyed (stopped by Android, say: neither the permanent VPN turned off nor given to another
        // app stops a host whose VPN was never established): no restore runs, the same ERROR stays shown
        // (published again without that host since the campaign of 28/11, E2).
        HarnessControl.hostRunning = false
        hostDestroyed()
        HarnessMain.drain()
        assertEquals("error/null/system_vpn_resume_unavailable", published())
        assertEquals("error/wireguard/wireguard_identity_invalid", explicitConnectionRefused())
        HarnessMain.drain()
        assertEquals("error/wireguard/wireguard_identity_invalid", published())
        assertNull(call("disconnectByUser").await().error)
        HarnessMain.drain()
        assertEquals(1, context.startedActivities.count { it.action == "android.settings.VPN_SETTINGS" })
    }

    // Fifth review (27/11), a branch of the fourth that no behaviour pinned: the IDLE that ended a system
    // start's state stays that start's for every IDLE that follows it, until anything else is published.
    // On Android 11 the IDLE of an internal disconnect during the wait is published twice (with the
    // waiting host, then once it is gone); a stop Flutter sent for the wait it still showed reaches native
    // code after both, the host gone: it ends in the app, never in Android's settings.
    @Test fun aUserStopAfterTheIdleEndingTheWaitWasPublishedAgainEndsInTheApp() {
        internalDisconnectDuringTheWait(sdk = 30, withHost = "idle:true/true")
        assertNull(call("disconnectByUser").await().error)
        HarnessMain.drain()
        Thread.sleep(200)
        HarnessMain.drain()
        assertTrue("the stop opened Android's VPN settings", context.startedActivities.none { it.action == "android.settings.VPN_SETTINGS" })
        assertEquals("idle/null/null", published())
        assertEquals(1, HarnessControl.hostStops)
        assertEquals("only the connection before the death", 1, HarnessControl.wireGuardConnects)
    }

    // Fifth review (27/11), a branch of the fourth that no behaviour pinned (Â« activeProtocol == null Â»): a
    // restore that fails for good while the stop of its engine fails too keeps that engine, which may
    // still hold a TUN. A user stop follows Android's answer, as for a connected tunnel: here the
    // permanent VPN on, so Android's VPN settings, never a stop in the app.
    @Test fun aRestoreWhoseEngineStopFailedFollowsAndroidsAnswerForTheUserStop() {
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        processDeath()
        deviceLikeLockdown(34)
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        processRestart()
        eventually("the wait shown") { published() == "connecting/wireguard/system_vpn_restoring" }
        HarnessControl.wireGuardConnect = { throw VpnNativeException("wireguard_identity_invalid") }
        HarnessControl.wireGuardStopResult = false
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        HarnessControl.networkReport?.invoke(true)
        eventually("error shown", seconds = 15) { bridge.quickTileState().status == VpnStatus.ERROR }
        settleSystemJob()
        assertEquals(false, bridgeField("systemStartInFlight"))
        assertEquals("the engine a failed stop kept", VpnProtocol.WIREGUARD, bridgeField("activeProtocol"))
        assertEquals("error/wireguard/wireguard_stop_timeout", published())
        SharedVpnHost.flags = true to true // Android: the permanent VPN on, for that host
        assertNull(call("disconnectByUser").await().error)
        HarnessMain.drain()
        assertEquals(1, context.startedActivities.count { it.action == "android.settings.VPN_SETTINGS" })
    }

    // Fifth review (27/11), a guard of the fourth that no test reached: the tile decides its click stops what a
    // restore shows, then the bridge decides again; a host loss ended that restore in between (its waiting
    // host destroyed, here during the busy render). The stop finds nothing left to stop: it connects
    // nothing (the tile's profile would otherwise connect), and opens nothing.
    @Test fun aTileStopThatFindsTheWaitEndedMeanwhileConnectsNothing() {
        val restart = skippedWaitAtTheNetworksReturn()
        var shownAtDecision: String? = null
        TileService.onTileUpdate = {
            val release = bridge.holdProcessRestart()
            val loss = bridge.captureHostLoss()
            HarnessControl.hostRunning = false
            bridge.onVpnHostLost("vpn_host_destroyed", loss.first, release)
            shownAtDecision = published()
        }
        HarnessMain.run { VpnQuickTileService().onClick() }
        assertEquals("error/null/vpn_host_destroyed", shownAtDecision)
        joinJob(restart)
        settleSystemJob()
        Thread.sleep(300)
        HarnessMain.drain()
        assertEquals("only the connection before the death", 1, HarnessControl.wireGuardConnects)
        assertFalse(settledEvents().toString(), settledEvents().contains(WIREGUARD_CONNECTED))
        assertTrue(TileService.launches.toString(), TileService.launches.none { it.contains("VPN_SETTINGS") })
        assertTrue(context.startedActivities.none { it.action == "android.settings.VPN_SETTINGS" })
        assertTrue(bridge.quickTileState().status != VpnStatus.CONNECTED)
    }

    // Sixth review of D1 and D2 (27/11), constat 1: a connection holds its host before Android established
    // its VPN (Core establishes OpenVPN's TUN only once connected, up to 30 s per try; GoBackend its
    // interface before the handshake). The flags took the running host's answers as soon as the engine
    // was marked active: every relecture during that handshake (getState, getSystemVpnProtection: a cold
    // start, a return to the foreground) said Â« Protection systÃ¨me inactive Â» (false, false), the
    // diagnostic always_on:false, while FuzeVPN stayed the permanent VPN with lockdown and the
    // notification said otherwise. Android's false counts only once the VPN is established (its
    // CONNECTED): before, the settings answer (Android 11) or Â« inconnu Â» (Android 14), the lockdown
    // as the setting tells it; once connected, Android's answers.
    @Test fun anOpenVpnRestoreAttemptBeforeCoreConnectsNeverReadsThePermanentVpnOffOnAndroid14() =
        openVpnRestoreAttemptReads(sdk = 34, during = null to true)

    @Test fun anOpenVpnRestoreAttemptBeforeCoreConnectsNeverReadsThePermanentVpnOffOnAndroid11() =
        openVpnRestoreAttemptReads(sdk = 30, during = true to true)

    @Test fun anExplicitOpenVpnConnectionBeforeCoreConnectsNeverReadsThePermanentVpnOffOnAndroid14() =
        explicitOpenVpnHandshakeReads(sdk = 34, during = null to true)

    @Test fun anExplicitOpenVpnConnectionBeforeCoreConnectsNeverReadsThePermanentVpnOffOnAndroid11() =
        explicitOpenVpnHandshakeReads(sdk = 30, during = true to true)

    // Same constat, WireGuard: an explicit connection on Android 14 and a restore after a death on
    // Android 11, both held at their handshake while Android still answers their host false.
    @Test fun anExplicitWireGuardConnectionBeforeItsHandshakeNeverReadsThePermanentVpnOffOnAndroid14() {
        signIn()
        deviceLikeLockdown(34)
        HarnessControl.hostRunning = true // GoBackend starts the common host first
        HarnessMain.drain()
        val since = sink.protections.size
        val handshake = Gate("WireGuard handshake").also { HarnessControl.wireGuardConnectGate = it }
        val connect = call("connectWireGuard", wireGuardArguments())
        handshake.awaitReached()
        try {
            HarnessMain.drain()
            assertEquals("connecting/wireguard/null", published())
            assertHandshakeReads(null to true, since)
        } finally {
            SharedVpnHost.flags = true to true // established: Android answers for it
            handshake.open()
        }
        assertNull(connect.await().error)
        assertConnectedReads()
    }

    @Test fun aWireGuardRestoreBeforeItsHandshakeNeverReadsThePermanentVpnOffOnAndroid11() {
        android.os.Build.VERSION.SDK_INT = 30
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        processDeath()
        deviceLikeLockdown(30)
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        val handshake = Gate("WireGuard handshake").also { HarnessControl.wireGuardConnectGate = it }
        val since = sink.protections.size
        processRestart()
        handshake.awaitReached()
        try {
            HarnessMain.drain()
            assertEquals(VpnProtocol.WIREGUARD, bridgeField("activeProtocol"))
            assertHandshakeReads(true to true, since)
        } finally {
            SharedVpnHost.flags = true to true
            handshake.open()
        }
        eventually("restored", seconds = 10) { sink.events.contains(WIREGUARD_CONNECTED) }
        settleSystemJob()
        assertConnectedReads()
    }

    /** An OpenVPN restore after a death on Android [sdk], the network there, held before Core's CONNECTED. */
    private fun openVpnRestoreAttemptReads(sdk: Int, during: Pair<Any?, Any?>) {
        android.os.Build.VERSION.SDK_INT = sdk
        armed { connectOpenVpn(); OPENVPN_CONNECTED }
        processDeath()
        deviceLikeLockdown(sdk)
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        val core = Gate("Core start").also { HarnessControl.openVpnStartGate = it }
        val since = sink.protections.size
        processRestart()
        core.awaitReached()
        try {
            HarnessMain.drain()
            assertEquals("connecting/openvpn/null", published())
            assertEquals("the restore's attempt holds its engine", VpnProtocol.OPENVPN, bridgeField("activeProtocol"))
            assertTrue(HarnessControl.hostRunning)
            assertHandshakeReads(during, since)
        } finally {
            SharedVpnHost.flags = true to true // Core established the TUN: Android answers for it
            core.open()
        }
        eventually("restored", seconds = 10) { sink.events.contains(OPENVPN_CONNECTED) }
        settleSystemJob()
        assertConnectedReads()
    }

    /** An explicit OpenVPN connection on Android [sdk], its host running (OpenVpnService.start), held before Core's CONNECTED. */
    private fun explicitOpenVpnHandshakeReads(sdk: Int, during: Pair<Any?, Any?>) {
        signIn()
        deviceLikeLockdown(sdk)
        HarnessControl.hostRunning = true
        HarnessMain.drain()
        val since = sink.protections.size
        val core = Gate("Core start").also { HarnessControl.openVpnStartGate = it }
        val connect = call("connectOpenVpn", openVpnArguments())
        core.awaitReached()
        try {
            HarnessMain.drain()
            assertEquals("connecting/openvpn/null", published())
            assertHandshakeReads(during, since)
        } finally {
            SharedVpnHost.flags = true to true
            core.open()
        }
        assertNull(connect.await().error)
        assertConnectedReads()
    }

    /** During a handshake: every read says [during], never Android's false, and so did every state delivered since [since]. */
    private fun assertHandshakeReads(during: Pair<Any?, Any?>, since: Int) {
        assertEquals("getSystemVpnProtection", during, readFlags())
        assertEquals("getState (the last state published, the mutex held)", during, getStateFlags())
        val delivered = sink.protections.drop(since)
        assertFalse("Â« VPN permanent inactif Â» delivered: $delivered", delivered.any { it.contains(":false/") || it.endsWith("/false") })
    }

    /** Once connected, Android's answers for the established VPN. */
    private fun assertConnectedReads() {
        HarnessMain.drain()
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
        assertEquals("connected:true/true", sink.protections.last())
        assertEquals(true to true, readFlags())
        assertEquals(true to true, getStateFlags())
    }

    private fun getStateFlags(): Pair<Any?, Any?> = (call("getState").await().value as Map<*, *>)["system_protection"].let {
        (it as Map<*, *>)["always_on"] to it["lockdown"]
    }

    // Sixth review of D1 and D2 (27/11), constat 2: the view of the ERROR of a restore that kept its host
    // (Â« restore = activeProtocol == null Â») was pinned by no behaviour. That host destroyed afterwards
    // (stopped by Android, say), no tunnel, no restore: the same ERROR stays shown (since the
    // campaign of 28/11, E2, published again without that host), its reads tell the settings (Android 11)
    // or Â« inconnu Â» (Android 14), and the user's
    // stop of it (Flutter sends disconnectByUser for an error that left no tunnel) ends it in the app,
    // never in Android's VPN settings where nothing is left to stop.
    @Test fun aUserStopOfTheErrorThatKeptItsHostOnceThatHostIsGoneEndsItInTheAppOnAndroid14() =
        keptHostErrorThenHostGone(sdk = 34, permanent = null to true)

    @Test fun aUserStopOfTheErrorThatKeptItsHostOnceThatHostIsGoneEndsItInTheAppOnAndroid11() =
        keptHostErrorThenHostGone(sdk = 30, permanent = true to true)

    private fun keptHostErrorThenHostGone(sdk: Int, permanent: Pair<Any?, Any?>) {
        signIn()
        storeTileProfile()
        deviceLikeLockdown(sdk)
        HarnessControl.hostRunning = true // the host Android started for its permanent VPN
        systemStart()
        eventually("error shown", seconds = 15) { bridge.quickTileState().status == VpnStatus.ERROR }
        settleSystemJob()
        assertEquals("error/null/system_vpn_resume_unavailable", published())
        assertEquals(false, bridgeField("systemStartInFlight"))
        HarnessControl.hostRunning = false
        hostDestroyed()
        HarnessMain.drain()
        Thread.sleep(200)
        HarnessMain.drain()
        assertEquals("the same ERROR, without its host", "error/null/system_vpn_resume_unavailable", published())
        assertEquals(permanent, readFlags())
        assertEquals(permanent, getStateFlags())
        assertNull(call("disconnectByUser").await().error)
        eventually("stopped in the app") { bridge.quickTileState().status == VpnStatus.IDLE }
        settleSystemJob()
        Thread.sleep(200)
        HarnessMain.drain()
        assertTrue("the stop opened Android's VPN settings", context.startedActivities.none { it.action == "android.settings.VPN_SETTINGS" })
        assertEquals("idle/null/null", published())
        assertEquals("known without the host", null to true, readFlags())
        assertEquals(0, HarnessControl.wireGuardConnects)
    }

    // Same review, constat 4: the term Â« shown Â» of restoreWithoutTunnel was pinned by no behaviour. Once the
    // waiting host is stopped and before the cleanup's IDLE (the wait still shown, no restore running, no
    // host), the reads tell the settings: on Android 14 the lockdown as always_on_vpn_lockdown says it
    // (here off), never nothing; on Android 11 the permanent VPN and its lockdown.
    @Test fun theWaitShownOnceItsHostIsGoneReadsTheLockdownSettingOnAndroid14() =
        assertEquals(null to false, flagsOnceTheWaitingHostIsGone(sdk = 34, lockdown = "0"))

    @Test fun theWaitShownOnceItsHostIsGoneReadsTheSettingsOnAndroid11() =
        assertEquals(true to true, flagsOnceTheWaitingHostIsGone(sdk = 30, lockdown = "1"))

    /**
     * Android [sdk], FuzeVPN the permanent VPN, always_on_vpn_lockdown [lockdown]: a WireGuard restart waits,
     * another app's VPN skips it at the network's return. Returns the flags read once its cleanup stopped
     * the waiting host, the wait still shown.
     */
    private fun flagsOnceTheWaitingHostIsGone(sdk: Int, lockdown: String): Pair<Any?, Any?>? {
        android.os.Build.VERSION.SDK_INT = sdk
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        processDeath()
        deviceLikeLockdown(sdk)
        android.provider.Settings.Secure.alwaysOnVpnLockdown = lockdown
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        processRestart()
        eventually("the wait shown") { published() == "connecting/wireguard/system_vpn_restoring" }
        val restart = systemJob()!!
        var shown: String? = null
        var flags: Pair<Any?, Any?>? = null
        HarnessControl.afterHostStop = {
            shown = published()
            flags = readFlags()
        }
        ConnectivityManager.vpn = Network()
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        joinJob(restart)
        settleSystemJob()
        assertEquals("the wait still shown, its host gone", "connecting/wireguard/system_vpn_restoring", shown)
        assertFalse(HarnessControl.hostRunning)
        assertEquals(VpnStatus.IDLE, bridge.quickTileState().status)
        return flags
    }

    // Same review, constat 3: below Android 10 the app cannot stop a host (SharedVpnHost.stopIfNotPermanent
    // stops nothing there, as the double now models). Android's own start at boot fails at once on its
    // host (no READY record): the ERROR of a restore that no longer runs reads what the settings say
    // (Android 9 lets the app read them), and its Â« Se dÃ©connecter Â» opens Android's VPN settings, as
    // before that ERROR was tracked: a stop in the app said Â« DÃ©connectÃ© Â» while the permanent VPN's host
    // stayed in the foreground with Â« Action requise dans les rÃ©glages Android Â».
    @Test fun onAndroid9TheStopOfTheErrorOfAFinishedRestoreOpensAndroidsVpnSettings() {
        signIn()
        storeTileProfile()
        deviceLikeLockdown(28)
        HarnessControl.hostRunning = true // the host Android started for its permanent VPN
        systemStart()
        eventually("error shown", seconds = 15) { bridge.quickTileState().status == VpnStatus.ERROR }
        settleSystemJob()
        assertEquals("error/null/system_vpn_resume_unavailable", published())
        assertEquals(false, bridgeField("systemStartInFlight"))
        assertEquals(true to true, publishedFlags())
        assertEquals(true to true, readFlags())
        assertEquals(true to true, getStateFlags())
        assertNull(call("disconnectByUser").await().error)
        HarnessMain.drain()
        Thread.sleep(200)
        HarnessMain.drain()
        assertEquals(1, context.startedActivities.count { it.action == "android.settings.VPN_SETTINGS" })
        assertEquals("error/null/system_vpn_resume_unavailable", published())
        assertTrue("the permanent VPN's host stays", HarnessControl.hostRunning)
        assertEquals(0, HarnessControl.hostStops)
    }

    // Same review, constat 3: while a restore still runs, a stop in the app stays the rule below Android 10
    // too (it ends the restore). Android's own start waits for a network on its host: Â« Annuler Â» ends that
    // wait in the app and nothing is restored afterwards, but the permanent VPN's host stays, with the
    // notification that asks for Android's settings.
    @Test fun onAndroid9AUserStopDuringAndroidsWaitEndsItInTheAppAndLeavesItsHost() {
        android.os.Build.VERSION.SDK_INT = 28
        SharedVpnHost.flags = null to null
        signIn()
        storeTileProfile()
        armResume()
        HarnessControl.hostRunning = true // the host Android started for its permanent VPN
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        systemStart()
        eventually("the wait shown") { published() == "connecting/wireguard/system_vpn_restoring" }
        assertNull(call("disconnectByUser").await().error)
        settleSystemJob()
        HarnessMain.drain()
        assertTrue("the stop opened Android's VPN settings", context.startedActivities.none { it.action == "android.settings.VPN_SETTINGS" })
        assertEquals("idle/null/null", published())
        assertTrue("Android 9: the app cannot stop the permanent VPN's host", HarnessControl.hostRunning)
        assertEquals(0, HarnessControl.hostStops)
        assertTrue(HarnessControl.notifications.toString(),
            HarnessControl.notifications.contains("startProtocol(null,IDLE,reconnecting=false,action=true)"))
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        Thread.sleep(500)
        assertEquals("nothing restored afterwards", 0, HarnessControl.wireGuardConnects)
        assertNull(registry().snapshot())
    }

    // Same review, point 6: Flutter now sends disconnectByUser for an IDLE it shows (an image still on screen
    // once it read the IDLE ending a wait). An IDLE that ended no system start, without a host, follows
    // Android's answer: unknown, so Android's VPN settings; nothing is stopped and the state stays.
    @Test fun aUserStopOfAnOrdinaryIdleWithoutAHostOpensAndroidsVpnSettings() {
        signIn()
        HarnessControl.flagsNeedAHost = true
        HarnessMain.drain()
        assertEquals("idle/null/null", published())
        assertNull(call("disconnectByUser").await().error)
        HarnessMain.drain()
        assertEquals(1, context.startedActivities.count { it.action == "android.settings.VPN_SETTINGS" })
        assertEquals("idle/null/null", published())
        assertEquals(0, HarnessControl.wireGuardStops)
        assertEquals(0, HarnessControl.hostStops)
    }

    // Seventh review of D1 and D2 (27/11): the established VPN of the sixth review (vpnEstablished) was pinned
    // by behaviour on the handshake's side only; never set, never ended, or ended by every recovery, it
    // passed the whole suite. Set by the tunnel's CONNECTED: without a permanent VPN on Android 14, a connected
    // tunnel reads Android's own answers, (false, false), never Â« inconnu Â» (Flutter stops a connected
    // tunnel in the app only when the permanent VPN reads off).
    @Test fun aConnectedWireGuardTunnelWithoutAPermanentVpnReadsAndroidsAnswersOnAndroid14() {
        signIn()
        deviceWithoutAPermanentVpn()
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        assertConnectedWithoutAPermanentVpn()
    }

    @Test fun aConnectedOpenVpnTunnelWithoutAPermanentVpnReadsAndroidsAnswersOnAndroid14() {
        deviceWithoutAPermanentVpn()
        connectOpenVpn()
        assertConnectedWithoutAPermanentVpn()
    }

    // Same review. Ended when a stop begins: FuzeVPN the permanent VPN with lockdown, an internal stop (a
    // change of location, a sign-out) its engine never confirms. Its interface going with the stop, Android
    // answers the host false again: the reads during the stop and the durable ERROR that follows tell the
    // settings (Android 11) or Â« inconnu Â» and the lockdown read (Android 14), never Â« Protection systÃ¨me
    // inactive Â».
    @Test fun anUnconfirmedStopOfThePermanentVpnNeverReadsItOffOnAndroid14() =
        unconfirmedStopOfThePermanentVpn(sdk = 34, expected = null to true)

    @Test fun anUnconfirmedStopOfThePermanentVpnNeverReadsItOffOnAndroid11() =
        unconfirmedStopOfThePermanentVpn(sdk = 30, expected = true to true)

    private fun unconfirmedStopOfThePermanentVpn(sdk: Int, expected: Pair<Any?, Any?>) {
        connectWireGuardAsThePermanentVpn(sdk)
        val since = sink.protections.size
        HarnessControl.wireGuardStopResult = false
        val engine = Gate("engine stop").also { HarnessControl.wireGuardStopGate = it }
        val stop = call("disconnect")
        engine.awaitReached()
        try {
            SharedVpnHost.flags = false to false // its interface is going: Android finds no established VPN
            HarnessMain.drain()
            assertEquals("disconnecting/wireguard/null", published())
            assertEquals("getSystemVpnProtection during the stop", expected, readFlags())
        } finally {
            engine.open()
        }
        assertEquals("wireguard_stop_timeout", stop.await().error)
        HarnessMain.drain()
        assertEquals("error/wireguard/wireguard_stop_timeout", published())
        assertEquals("the engine an unconfirmed stop kept", VpnProtocol.WIREGUARD, bridgeField("activeProtocol"))
        assertEquals(expected, publishedFlags())
        assertEquals(expected, readFlags())
        assertEquals(expected, getStateFlags())
        val delivered = sink.protections.drop(since)
        assertFalse("Â« VPN permanent inactif Â» delivered: $delivered", delivered.any { it.contains(":false/") })
        // Known limit, kept as before the sixth review: its interface gone, Android answers the host false
        // even for the permanent VPN, and the user's stop of that ERROR (Flutter sends it to native code)
        // is tried again in the app, where an engine is left to stop, not in Android's VPN settings.
        HarnessControl.wireGuardStopResult = true
        assertNull(call("disconnectByUser").await().error)
        HarnessMain.drain()
        assertTrue("the stop opened Android's VPN settings", context.startedActivities.none { it.action == "android.settings.VPN_SETTINGS" })
        assertEquals("idle/null/null", published())
        assertNull(bridgeField("activeProtocol"))
    }

    // Same review, the stop Flutter now sends to native code for an error that may still hold a tunnel: no
    // permanent VPN, Android 14, a user stop its engine does not confirm. The ERROR that keeps the engine
    // reads Â« inconnu Â» (no longer Android's false: the interface may be gone), which sent Flutter's next
    // Â« Se dÃ©connecter Â» to Android's VPN settings. Native code decides it from Android's own answer for
    // the host, off: the stop is tried again in the app, and no settings open.
    @Test fun aUserStopAfterAnUnconfirmedWireGuardStopIsTriedAgainInTheAppOnAndroid14() =
        userStopAfterAnUnconfirmedStop(VpnProtocol.WIREGUARD)

    @Test fun aUserStopAfterAnUnconfirmedOpenVpnStopIsTriedAgainInTheAppOnAndroid14() =
        userStopAfterAnUnconfirmedStop(VpnProtocol.OPENVPN)

    private fun userStopAfterAnUnconfirmedStop(protocol: VpnProtocol) {
        deviceWithoutAPermanentVpn()
        if (protocol == VpnProtocol.OPENVPN) connectOpenVpn()
        else { signIn(); assertNull(call("connectWireGuard", wireGuardArguments()).await().error) }
        assertConnectedWithoutAPermanentVpn()
        val since = sink.protections.size
        val code = "${protocol.wireValue}_stop_timeout"
        if (protocol == VpnProtocol.OPENVPN) HarnessControl.openVpnStopResult = false else HarnessControl.wireGuardStopResult = false
        assertEquals(code, call("disconnectByUser").await().error)
        Thread.sleep(300) // what the engine still reports of that stop (OpenVPN) is handled meanwhile
        HarnessMain.drain()
        assertEquals("error/${protocol.wireValue}/$code", published())
        assertEquals("the engine an unconfirmed stop kept", protocol, bridgeField("activeProtocol"))
        assertTrue(context.startedActivities.none { it.action == "android.settings.VPN_SETTINGS" })
        assertEquals(null to false, publishedFlags())
        assertEquals(null to false, readFlags())
        assertEquals(null to false, getStateFlags())
        val delivered = sink.protections.drop(since)
        assertFalse("Android's false for an interface that may be gone: $delivered", delivered.any { it.contains(":false/") })
        if (protocol == VpnProtocol.OPENVPN) HarnessControl.openVpnStopResult = true else HarnessControl.wireGuardStopResult = true
        assertNull(call("disconnectByUser").await().error)
        HarnessMain.drain()
        assertTrue("the stop opened Android's VPN settings", context.startedActivities.none { it.action == "android.settings.VPN_SETTINGS" })
        assertEquals("idle/null/null", published())
        assertNull(bridgeField("activeProtocol"))
    }

    // Same review. Kept by a recovery that keeps its interface: an OpenVPN recovery waiting for a network on
    // its retained TUN, no permanent VPN, Android 14. Android's answers still stand, (false, false): Â« Annuler Â»
    // (Flutter sends it to native code) stops in the app, as Flutter's own reading did before.
    @Test fun anOpenVpnRecoveryThatKeepsItsInterfaceKeepsAndroidsAnswersOnAndroid14() {
        deviceWithoutAPermanentVpn()
        connectOpenVpn()
        assertConnectedWithoutAPermanentVpn()
        val since = sink.protections.size
        openVpnRecoveryWaitingForANetwork()
        assertEquals(false to false, readFlags())
        assertEquals(false to false, getStateFlags())
        assertEquals(listOf("connecting:false/false"), sink.protections.drop(since))
        assertRecoveryStoppedInTheApp()
    }

    // Same review. Ended by a recovery that holds no copy of its interface (the duplicate failed at
    // establish(): the double answers so on demand): Core stopped, no VPN stays established, and Android's
    // false tells nothing. The reads say Â« inconnu Â», and Â« Annuler Â» still stops in the app (Android's own
    // answer for the host, off), where Flutter's reading of that Â« inconnu Â» opened the settings.
    @Test fun anOpenVpnRecoveryWithoutACopyOfItsInterfaceReadsThePermanentVpnUnknownOnAndroid14() {
        deviceWithoutAPermanentVpn()
        connectOpenVpn()
        assertConnectedWithoutAPermanentVpn()
        HarnessControl.openVpnHoldsInterface = false
        openVpnRecoveryWaitingForANetwork()
        assertEquals(null to false, readFlags())
        assertEquals(null to false, getStateFlags())
        assertRecoveryStoppedInTheApp()
    }

    // Same review. Ended when the host is lost, from its capture on Android's callback thread: the permanent
    // VPN's host revoked while its OpenVPN recovery waits on the retained TUN (Android 14). Android answers
    // the revoked host false; neither the reads before that loss is handled nor any state it publishes say
    // Â« VPN permanent inactif Â».
    @Test fun aHostRevokedDuringAnOpenVpnRecoveryOfThePermanentVpnNeverReadsItOffOnAndroid14() {
        connectOpenVpnAsThePermanentVpn(34)
        openVpnRecoveryWaitingForANetwork()
        assertEquals("its interface kept: Android's answers", true to true, readFlags())
        val since = sink.protections.size
        SharedVpnHost.flags = false to false
        val release = bridge.holdProcessRestart()
        val loss = bridge.captureHostLoss()
        assertEquals("captured, not handled yet", RECONNECTING, published())
        assertEquals("captured, not handled yet", null to true, readFlags())
        HarnessMain.post(Runnable { bridge.onVpnHostLost("tun_permission_revoked", loss.first, release) })
        eventually("the loss handled") { bridge.quickTileState().status == VpnStatus.ERROR && bridgeField("activeProtocol") == null }
        Thread.sleep(300)
        HarnessMain.drain()
        val delivered = sink.protections.drop(since)
        assertTrue(delivered.toString(), delivered.isNotEmpty())
        assertFalse("Â« VPN permanent inactif Â» delivered: $delivered", delivered.any { it.contains(":false/") })
        assertEquals(null to true, publishedFlags())
        assertEquals(null to true, readFlags())
        assertEquals(null to true, getStateFlags())
    }

    // Same review, the same capture for a connected WireGuard tunnel on Android 11: between the loss Android
    // reports and its handling (posted to the main thread), the reads tell the settings.
    @Test fun aHostLossCapturedBeforeItIsHandledNeverReadsThePermanentVpnOffOnAndroid11() {
        connectWireGuardAsThePermanentVpn(30)
        val since = sink.protections.size
        SharedVpnHost.flags = false to false // Android revoked the VPN: the host still answers, false again
        val release = bridge.holdProcessRestart()
        val loss = bridge.captureHostLoss()
        assertEquals("captured, not handled yet", "connected/wireguard/null", published())
        assertEquals(true to true, readFlags())
        assertEquals(true to true, getStateFlags())
        HarnessMain.post(Runnable { bridge.onVpnHostLost("tun_permission_revoked", loss.first, release) })
        eventually("the loss handled") { bridge.quickTileState().status == VpnStatus.ERROR && bridgeField("activeProtocol") == null }
        Thread.sleep(300)
        HarnessMain.drain()
        val delivered = sink.protections.drop(since)
        assertTrue(delivered.toString(), delivered.isNotEmpty())
        assertFalse("Â« VPN permanent inactif Â» delivered: $delivered", delivered.any { it.contains(":false/") })
        assertEquals(true to true, readFlags())
    }

    // Same review. An OpenVPN recovery of the permanent VPN whose stop of the interrupted engine is never
    // confirmed (Android 14): Core may already have closed its interface, Android then answers false. The
    // recovery ends on the ERROR of that stop, which reads Â« inconnu Â» and the lockdown read, never
    // Â« Protection systÃ¨me inactive Â».
    @Test fun anOpenVpnRecoveryEndingOnAnUnconfirmedStopNeverReadsThePermanentVpnOffOnAndroid14() {
        connectOpenVpnAsThePermanentVpn(34)
        val since = sink.protections.size
        HarnessControl.openVpnStopResult = false
        val engine = Gate("engine stop").also { HarnessControl.openVpnStopGate = it }
        loseNetwork()
        engine.awaitReached()
        SharedVpnHost.flags = false to false
        engine.open()
        eventually("the recovery ended") { published() == "error/openvpn/openvpn_stop_timeout" }
        Thread.sleep(400) // what the engine still reports of its two unconfirmed stops is handled meanwhile
        HarnessMain.drain()
        assertEquals("error/openvpn/openvpn_stop_timeout", published())
        assertEquals("the engine an unconfirmed stop kept", VpnProtocol.OPENVPN, bridgeField("activeProtocol"))
        assertEquals(null to true, publishedFlags())
        assertEquals(null to true, readFlags())
        assertEquals(null to true, getStateFlags())
        val delivered = sink.protections.drop(since)
        assertFalse("Â« VPN permanent inactif Â» delivered: $delivered", delivered.any { it.contains(":false/") })
    }

    // Same review. Ended when a recovery that kept its interface ends for good (its restart refused: the
    // certificate is gone) and the stop that ends it is not confirmed, the interface going with it (Android
    // 14, the permanent VPN): the stop of the interrupted engine had been confirmed, so only the recovery's
    // own end is left to say that Android's false tells nothing. Its ERROR reads Â« inconnu Â» and the
    // lockdown read. Second review of the seventh (28/11), constat D: so do the reads made during that
    // final stop, held while the interface goes, which depend on the end being marked before it.
    @Test fun anOpenVpnRecoveryEndingForGoodOverAnUnconfirmedStopNeverReadsThePermanentVpnOffOnAndroid14() {
        connectOpenVpnAsThePermanentVpn(34)
        val since = sink.protections.size
        HarnessControl.openVpnCertificate = "missing"
        val look = Gate("the recovery's first look").also { HarnessControl.networkCheckGate = it }
        val engine = Gate("the recovery's final stop")
        loseNetwork()
        look.awaitReached()
        try {
            try {
                assertEquals("the interrupted engine's stop, confirmed", 1, HarnessControl.openVpnStops)
                assertEquals("its interface kept: Android's answers", true to true, readFlags())
                HarnessControl.openVpnStopResult = false
                HarnessControl.openVpnStopGate = engine
            } finally {
                look.open()
            }
            engine.awaitReached()
            assertReadsDuringTheHeldStop(engine, RECONNECTING) // released with the recovery's end
        } finally {
            engine.open()
        }
        eventually("the recovery ended") { published() == "error/openvpn/openvpn_stop_timeout" }
        Thread.sleep(300) // what the engine still reports of that unconfirmed stop is handled meanwhile
        HarnessMain.drain()
        assertEquals("error/openvpn/openvpn_stop_timeout", published())
        assertEquals("no restart was tried", 0, HarnessControl.openVpnReconnects)
        assertEquals("the engine an unconfirmed stop kept", VpnProtocol.OPENVPN, bridgeField("activeProtocol"))
        assertEquals(null to true, publishedFlags())
        assertEquals(null to true, readFlags())
        assertEquals(null to true, getStateFlags())
        val delivered = sink.protections.drop(since)
        assertFalse("Â« VPN permanent inactif Â» delivered: $delivered", delivered.any { it.contains(":false/") })
    }

    // Same review. Ended when a recovery finds itself replaced once its restart has reconnected: Â« Annuler Â»
    // received while Core restarts (no permanent VPN, Android 14). The recovery stops the engine it just
    // restarted and leaves the rest to that command; this stop held, the interface going with it, the reads
    // say Â« inconnu Â», no longer the answers Android gave for the interface the recovery kept.
    @Test fun anOpenVpnRecoveryReplacedDuringItsRestartNoLongerHoldsItsVpnEstablished() {
        deviceWithoutAPermanentVpn()
        connectOpenVpn()
        assertConnectedWithoutAPermanentVpn()
        val core = Gate("Core restart").also { HarnessControl.openVpnStartGate = it }
        val engine = Gate("the stop of the restarted engine")
        loseNetwork()
        core.awaitReached()
        val stop = try {
            assertEquals(1, HarnessControl.openVpnReconnects)
            assertEquals("its interface kept: Android's answers", false to false, readFlags())
            // Flutter's Â« Annuler Â» of a tunnel recovery: the command cancels the recovery, then waits for its turn.
            call("disconnectByUser").also {
                HarnessControl.openVpnStopResult = false
                HarnessControl.openVpnStopGate = engine
            }
        } finally {
            core.open()
        }
        engine.awaitReached()
        try {
            assertEquals("the command has not published yet", RECONNECTING, published())
            assertEquals(null to false, readFlags())
        } finally {
            engine.open()
        }
        assertEquals("openvpn_stop_timeout", stop.await().error)
        Thread.sleep(300) // what the engine still reports of its unconfirmed stops is handled meanwhile
        val events = settledEvents()
        assertEquals("error/openvpn/openvpn_stop_timeout", published())
        assertFalse("the replaced recovery published its restart: $events", events.count { it == OPENVPN_CONNECTED } > 1)
        assertTrue(context.startedActivities.none { it.action == "android.settings.VPN_SETTINGS" })
        assertEquals(null to false, readFlags())
    }

    // Same review. Ended when the cleanup of a revoked OpenVPN identity stops its tunnel (the server revoked
    // the certificate of the permanent VPN's connected tunnel, Android 14): that stop not confirmed, its
    // interface going with it, Android answers the host false. What the cleanup publishes from its stop on
    // (still in progress, then its ERROR) and every read say Â« inconnu Â» and the lockdown read, never
    // Â« Protection systÃ¨me inactive Â».
    @Test fun theCleanupOfARevokedOpenVpnIdentityNeverReadsThePermanentVpnOffOnAndroid14() {
        connectOpenVpnAsThePermanentVpn(34)
        val since = sink.protections.size
        HarnessControl.openVpnStopResult = false
        val engine = Gate("engine stop").also { HarnessControl.openVpnStopGate = it }
        val cleanup = call("cleanRevokedOpenVpnIdentity",
            mapOf("account_id" to ACCOUNT, "device_id" to DEVICE, "csr_sha256" to "c".repeat(64)))
        engine.awaitReached()
        try {
            SharedVpnHost.flags = false to false // its interface is going: Android finds no established VPN
            HarnessMain.drain()
            assertEquals("disconnecting/openvpn/openvpn_identity_cleanup_pending", published())
            assertEquals("getSystemVpnProtection during the stop", null to true, readFlags())
        } finally {
            engine.open()
        }
        val result = cleanup.await()
        assertNull(result.error)
        assertEquals("openvpn_stop_timeout", (result.value as Map<*, *>)["stop_error"])
        Thread.sleep(300) // what the engine still reports of that stop is handled meanwhile
        HarnessMain.drain()
        assertEquals("error/openvpn/openvpn_stop_timeout", published())
        assertEquals("the engine an unconfirmed stop kept", VpnProtocol.OPENVPN, bridgeField("activeProtocol"))
        assertEquals(null to true, publishedFlags())
        assertEquals(null to true, readFlags())
        assertEquals(null to true, getStateFlags())
        val delivered = sink.protections.drop(since)
        assertTrue("its stop published while in progress: $delivered", delivered.contains("disconnecting:null/true"))
        assertFalse("Â« VPN permanent inactif Â» delivered: $delivered", delivered.any { it.contains(":false/") })
    }

    // Same review. Ended when the tunnel ends on its own (wireguard-go down behind the bridge): the stop that
    // must confirm it is not confirmed, Android answers the host false. The ERROR that keeps the engine reads
    // Â« inconnu Â» and the lockdown read (Android 14), never Â« Protection systÃ¨me inactive Â».
    @Test fun aTunnelOfThePermanentVpnThatEndedOnItsOwnNeverReadsItOffOnAndroid14() {
        connectWireGuardAsThePermanentVpn(34)
        val since = sink.protections.size
        HarnessControl.wireGuardStopResult = false
        SharedVpnHost.flags = false to false // its interface is gone: Android finds no established VPN
        WireGuardController.current!!.tunnelWentDown()
        eventually("the end shown") { published() == "error/wireguard/wireguard_stop_timeout" }
        HarnessMain.drain()
        assertEquals("the engine an unconfirmed stop kept", VpnProtocol.WIREGUARD, bridgeField("activeProtocol"))
        assertEquals(null to true, publishedFlags())
        assertEquals(null to true, readFlags())
        assertEquals(null to true, getStateFlags())
        val delivered = sink.protections.drop(since)
        assertFalse("Â« VPN permanent inactif Â» delivered: $delivered", delivered.any { it.contains(":false/") })
    }

    // Same review. Ended when a step that follows the tunnel's CONNECTED fails: the state is published, its
    // VPN held established, then Android refuses the notification of that CONNECTED (a foreground service
    // start from the background). The connection is stopped; that stop not confirmed, its interface going
    // with it, Android answers the host false again. The ERROR that keeps the engine reads Â« inconnu Â» and
    // the lockdown read (Android 14), never Â« Protection systÃ¨me inactive Â» for the permanent VPN: an
    // explicit WireGuard connection, an explicit OpenVPN one, and the OpenVPN connection of a tile click.
    // Second review of the seventh (28/11), constat D: the reads are also made during that stop, held while
    // the interface goes. They depend on the end being marked before the engine is stopped: marked once the
    // stop has answered, they read Android's false (Â« Protection systÃ¨me inactive Â») all along the stop.
    @Test fun aWireGuardConnectionFailingAfterItsConnectedNeverReadsThePermanentVpnOffOnAndroid14() {
        signIn()
        permanentVpnDeviceWhoseConnectedNotificationIsRefused()
        HarnessControl.wireGuardStopResult = false
        val handshake = Gate("WireGuard handshake").also { HarnessControl.wireGuardConnectGate = it }
        val engine = Gate("engine stop").also { HarnessControl.wireGuardStopGate = it }
        val since = sink.protections.size
        val connect = call("connectWireGuard", wireGuardArguments())
        handshake.awaitReached()
        SharedVpnHost.flags = true to true // established: Android answers for it
        handshake.open()
        engine.awaitReached()
        assertReadsDuringTheHeldStop(engine, "connected/wireguard/null")
        assertEquals("wireguard_stop_timeout", connect.await().error)
        assertFailedAfterItsConnected(VpnProtocol.WIREGUARD, since)
    }

    @Test fun anOpenVpnConnectionFailingAfterItsConnectedNeverReadsThePermanentVpnOffOnAndroid14() {
        signIn()
        permanentVpnDeviceWhoseConnectedNotificationIsRefused()
        HarnessControl.openVpnStopResult = false
        val core = Gate("Core start").also { HarnessControl.openVpnStartGate = it }
        val engine = Gate("engine stop").also { HarnessControl.openVpnStopGate = it }
        val since = sink.protections.size
        val connect = call("connectOpenVpn", openVpnArguments())
        core.awaitReached()
        SharedVpnHost.flags = true to true // Core establishes the TUN just before its CONNECTED
        core.open()
        engine.awaitReached()
        assertReadsDuringTheHeldStop(engine, OPENVPN_CONNECTED)
        assertEquals("openvpn_stop_timeout", connect.await().error)
        assertFailedAfterItsConnected(VpnProtocol.OPENVPN, since)
    }

    @Test fun aTilesOpenVpnConnectionFailingAfterItsConnectedNeverReadsThePermanentVpnOffOnAndroid14() {
        connectOpenVpn() // proves the profile the tile connects
        assertNull(call("disconnect").await().error)
        HarnessMain.drain()
        assertEquals("idle/null/null", published())
        permanentVpnDeviceWhoseConnectedNotificationIsRefused()
        HarnessControl.openVpnStopResult = false
        val core = Gate("Core start").also { HarnessControl.openVpnStartGate = it }
        val engine = Gate("engine stop").also { HarnessControl.openVpnStopGate = it }
        val since = sink.protections.size
        val click = clickTile()
        core.awaitReached()
        SharedVpnHost.flags = true to true
        core.open()
        engine.awaitReached()
        assertReadsDuringTheHeldStop(engine, OPENVPN_CONNECTED)
        await(click, "tile click")
        assertEquals(listOf<String?>("openvpn_stop_timeout"), tileCallbacks.toList())
        assertFailedAfterItsConnected(VpnProtocol.OPENVPN, since)
    }

    /** Android 14, FuzeVPN the permanent VPN with lockdown, its host running; Android refuses the notification of a CONNECTED tunnel. */
    private fun permanentVpnDeviceWhoseConnectedNotificationIsRefused() {
        deviceLikeLockdown(34)
        HarnessControl.hostRunning = true
        HarnessControl.connectedNotificationRefused = true
    }

    /**
     * The engine stop [engine] holds, nothing published since [shown]: its interface going, Android answers
     * the host false again, and getSystemVpnProtection and getState (the last state published, once the
     * tunnel mutex stays held a second) read Â« inconnu Â» and the lockdown read (Android 14). Opens [engine].
     */
    private fun assertReadsDuringTheHeldStop(engine: Gate, shown: String) {
        try {
            SharedVpnHost.flags = false to false // its interface is going: Android finds no established VPN
            HarnessMain.drain()
            assertEquals("nothing published during the stop", shown, published())
            assertEquals("getSystemVpnProtection during the stop", null to true, readFlags())
            assertEquals("getState during the stop", null to true, getStateFlags())
        } finally {
            engine.open()
        }
    }

    /**
     * The connection was published CONNECTED with Android's answers, (true, true), then failed and kept its
     * engine over an unconfirmed stop: nothing published or read since says Â« VPN permanent inactif Â».
     */
    private fun assertFailedAfterItsConnected(protocol: VpnProtocol, since: Int) {
        val code = "${protocol.wireValue}_stop_timeout"
        Thread.sleep(300) // what the engine still reports of that stop (OpenVPN) is handled meanwhile
        HarnessMain.drain()
        assertEquals("error/${protocol.wireValue}/$code", published())
        assertEquals("the engine an unconfirmed stop kept", protocol, bridgeField("activeProtocol"))
        val delivered = sink.protections.drop(since)
        assertTrue("its CONNECTED was published first: $delivered", delivered.contains("connected:true/true"))
        assertFalse("Â« VPN permanent inactif Â» delivered: $delivered", delivered.any { it.contains(":false/") })
        assertEquals("error:null/true", delivered.last())
        assertEquals(null to true, publishedFlags())
        assertEquals(null to true, readFlags())
        assertEquals(null to true, getStateFlags())
    }

    // Same review: the answer to a refused notification permission reads the state on the main thread,
    // outside the tunnel mutex, then publishes it again. It read CONNECTED just as a stop began (the stop's
    // DISCONNECTING publication held on Android's answer, the VPN no longer held established), and its
    // republication marked that VPN established again before being discarded: the stop then timing out,
    // its ERROR read Android's false for an interface gone, Â« Protection systÃ¨me inactive Â» for the
    // permanent VPN with lockdown. Only the tunnel's own CONNECTED marks its VPN established.
    @Test fun aRefusedNotificationPermissionReadAsAStopBeginsNeverMarksItsVpnEstablishedAgain() {
        connectWireGuardAsThePermanentVpn(34)
        endPermanentVpnSampler()
        val since = sink.protections.size
        HarnessControl.wireGuardStopResult = false
        val answer = Gate("Android's answer inside the DISCONNECTING publication").also { HarnessControl.workerSystemFlagsGate = it }
        val annotation = Gate("Android's answer inside the refusal's publication")
        val stop = call("disconnect")
        answer.awaitReached()
        try {
            assertEquals("the stop has not published yet", WIREGUARD_CONNECTED, published())
            HarnessControl.mainSystemFlagsGate = annotation
            HarnessMain.post { bridge.onRequestPermissionsResult(9812, emptyArray<String>(), intArrayOf(-1)) }
            annotation.awaitReached()
            SharedVpnHost.flags = false to false // the interface goes with the stop
            answer.open()
            // The stop never waits for that publication: it may already have gone past DISCONNECTING.
            eventually("the stop published") { bridge.quickTileState().status != VpnStatus.CONNECTED }
        } finally {
            answer.open()
            annotation.open()
        }
        assertEquals("wireguard_stop_timeout", stop.await().error)
        val events = settledEvents()
        assertEquals("error/wireguard/wireguard_stop_timeout", published())
        assertFalse("the republication landed over the stop: $events", events.any { it.endsWith("/notifications_denied") })
        assertEquals(null to true, publishedFlags())
        assertEquals(null to true, readFlags())
        assertEquals(null to true, getStateFlags())
        val delivered = sink.protections.drop(since)
        assertFalse("Â« VPN permanent inactif Â» delivered: $delivered", delivered.any { it.contains(":false/") })
    }

    // Seventh review, the exception of Android 8 and 9 (userStopEndsSystemRestore): its boundary, its
    // restriction to the ERROR and the rule Â« while the restore runs Â» were pinned by no behaviour. Android
    // 10 is the first version where the app stops a host: the ERROR that kept its host, that host gone, is
    // stopped in the app there as on Android 11 and 14.
    @Test fun aUserStopOfTheErrorThatKeptItsHostOnceThatHostIsGoneEndsItInTheAppOnAndroid10() =
        keptHostErrorThenHostGone(sdk = 29, permanent = true to true)

    // Same review: on Android 9 only the ERROR of a finished restore goes to Android's settings. The IDLE that
    // ended Android's wait (an internal disconnect), then the stop Flutter had sent for that wait: it stays
    // in the app, opens nothing, and nothing is restored afterwards.
    @Test fun onAndroid9AUserStopOfTheIdleThatEndedAndroidsWaitStaysInTheApp() {
        android.os.Build.VERSION.SDK_INT = 28
        SharedVpnHost.flags = null to null
        signIn()
        storeTileProfile()
        armResume()
        HarnessControl.hostRunning = true // the host Android started for its permanent VPN
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        systemStart()
        eventually("the wait shown") { published() == "connecting/wireguard/system_vpn_restoring" }
        assertNull(call("disconnect").await().error)
        settleSystemJob()
        HarnessMain.drain()
        assertEquals("idle/null/null", published())
        assertEquals(false, bridgeField("systemStartInFlight"))
        assertNull(call("disconnectByUser").await().error)
        HarnessMain.drain()
        Thread.sleep(200)
        HarnessMain.drain()
        assertTrue("the stop opened Android's VPN settings", context.startedActivities.none { it.action == "android.settings.VPN_SETTINGS" })
        assertEquals("idle/null/null", published())
        assertTrue("Android 9: the app cannot stop the permanent VPN's host", HarnessControl.hostRunning)
        assertEquals(0, HarnessControl.hostStops)
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        Thread.sleep(500)
        assertEquals("nothing restored afterwards", 0, HarnessControl.wireGuardConnects)
    }

    // Same review: while a restore still runs, a user stop stays in the app on every version, with its engine
    // active too (its attempt held at the WireGuard handshake here; Flutter sends the stop of a connection
    // Android has not established to native code). On Android 9, where Android's answer is unknown, the
    // settings would open and the restore go on to CONNECTED: a stop followed by a restoration.
    @Test fun onAndroid9AUserStopDuringARestoresAttemptEndsItInTheApp() {
        android.os.Build.VERSION.SDK_INT = 28
        SharedVpnHost.flags = null to null
        signIn()
        storeTileProfile()
        armResume()
        HarnessControl.hostRunning = true // the host Android started for its permanent VPN
        val handshake = Gate("WireGuard handshake").also { HarnessControl.wireGuardConnectGate = it }
        systemStart()
        handshake.awaitReached()
        val stop = try {
            HarnessMain.drain()
            assertEquals("the restore's attempt holds its engine", VpnProtocol.WIREGUARD, bridgeField("activeProtocol"))
            assertEquals(true, bridgeField("systemStartInFlight"))
            call("disconnectByUser")
        } finally {
            handshake.open()
        }
        assertNull(stop.await().error)
        settleSystemJob()
        HarnessMain.drain()
        Thread.sleep(300)
        val events = settledEvents()
        assertTrue("the stop opened Android's VPN settings", context.startedActivities.none { it.action == "android.settings.VPN_SETTINGS" })
        assertEquals("idle/null/null", published())
        assertNull(bridgeField("activeProtocol"))
        assertFalse("a stop followed by a restoration: $events", events.contains(WIREGUARD_CONNECTED))
        assertNull("nothing left to restore", registry().snapshot())
        assertTrue("Android 9: the app cannot stop the permanent VPN's host", HarnessControl.hostRunning)
    }

    // Second review of the seventh (28/11), constat A: the end a recovery's unconfirmed stop of the interrupted
    // engine marks (stopOld) was said to be one no behaviour could tell apart from the recovery's own end, and was
    // pinned by the wiring test alone. Between the two the tunnel mutex is free: an operation already queued behind
    // that stop takes it first (a key request here; Flutter's getState, which waits for it up to a second, or a
    // session renewal would too), and what is read meanwhile depends on that end alone. Read while that operation
    // holds the mutex, the recovery's end still waiting: Â« inconnu Â» and the lockdown read (Android 14), the
    // settings (Android 11), never Android's false for the permanent VPN with lockdown.
    @Test fun aReadWhileAQueuedOperationHoldsTheTunnelBetweenARecoverysUnconfirmedStopAndItsEndOnAndroid14() =
        readBetweenARecoverysUnconfirmedStopAndItsEnd(sdk = 34, expected = null to true)

    @Test fun aReadWhileAQueuedOperationHoldsTheTunnelBetweenARecoverysUnconfirmedStopAndItsEndOnAndroid11() =
        readBetweenARecoverysUnconfirmedStopAndItsEnd(sdk = 30, expected = true to true)

    private fun readBetweenARecoverysUnconfirmedStopAndItsEnd(sdk: Int, expected: Pair<Any?, Any?>) {
        connectOpenVpnAsThePermanentVpn(sdk)
        endPermanentVpnSampler()
        val since = sink.protections.size
        HarnessControl.openVpnStopResult = false
        val engine = Gate("the stop of the interrupted engine").also { HarnessControl.openVpnStopGate = it }
        val key = Gate("a key request queued behind that stop").also { HarnessControl.publicKeyGate = it }
        loseNetwork()
        engine.awaitReached()
        val request = call("getOrCreateWireGuardPublicKey", mapOf("account_id" to ACCOUNT))
        try {
            try {
                awaitTunnelMutexWaiters(1)
            } finally {
                SharedVpnHost.flags = false to false // Core may already have closed its interface: Android answers false
                engine.open()
            }
            key.awaitReached()
            HarnessMain.drain()
            assertEquals("the recovery's end waits for its turn", RECONNECTING, published())
            assertEquals("getSystemVpnProtection between the two ends", expected, readFlags())
            assertEquals("getState between the two ends", expected, getStateFlags())
        } finally {
            key.open()
        }
        assertNull(request.await().error)
        eventually("the recovery ended") { published() == "error/openvpn/openvpn_stop_timeout" }
        Thread.sleep(300) // what the engine still reports of its unconfirmed stops is handled meanwhile
        HarnessMain.drain()
        assertEquals("error/openvpn/openvpn_stop_timeout", published())
        assertEquals(expected, publishedFlags())
        val delivered = sink.protections.drop(since)
        assertFalse("Â« VPN permanent inactif Â» delivered: $delivered", delivered.any { it.contains(":false/") })
    }

    // Same review, constat B: a read (getSystemVpnProtection: Flutter's on a return to the foreground, or before a
    // user stop) found the VPN established, then asked Android. A stop that began meanwhile, its interface gone by
    // the time Android answered, left that read Android's false with the VPN read as established: Â« Protection
    // systÃ¨me inactive Â» for the permanent VPN with lockdown, which Flutter applies over the stop's own states.
    // Android's false now counts only if the same tunnel's VPN was established before Android was asked and still
    // is once it answered: the read held on Android's answer across a whole stop (WireGuard and OpenVPN, confirmed
    // or not, Android 14; OpenVPN on Android 11) answers what the settings tell, as a fresh read does.
    @Test fun aReadHeldOnAndroidsAnswerAcrossAWireGuardStopNeverReadsThePermanentVpnOffOnAndroid14() =
        readHeldOnAndroidsAnswerAcrossAStop(VpnProtocol.WIREGUARD, confirmed = true, sdk = 34)

    @Test fun aReadHeldOnAndroidsAnswerAcrossAnUnconfirmedWireGuardStopNeverReadsThePermanentVpnOffOnAndroid14() =
        readHeldOnAndroidsAnswerAcrossAStop(VpnProtocol.WIREGUARD, confirmed = false, sdk = 34)

    @Test fun aReadHeldOnAndroidsAnswerAcrossAnOpenVpnStopNeverReadsThePermanentVpnOffOnAndroid14() =
        readHeldOnAndroidsAnswerAcrossAStop(VpnProtocol.OPENVPN, confirmed = true, sdk = 34)

    @Test fun aReadHeldOnAndroidsAnswerAcrossAnUnconfirmedOpenVpnStopNeverReadsThePermanentVpnOffOnAndroid14() =
        readHeldOnAndroidsAnswerAcrossAStop(VpnProtocol.OPENVPN, confirmed = false, sdk = 34)

    @Test fun aReadHeldOnAndroidsAnswerAcrossAnOpenVpnStopNeverReadsThePermanentVpnOffOnAndroid11() =
        readHeldOnAndroidsAnswerAcrossAStop(VpnProtocol.OPENVPN, confirmed = true, sdk = 30)

    private fun readHeldOnAndroidsAnswerAcrossAStop(protocol: VpnProtocol, confirmed: Boolean, sdk: Int) {
        if (protocol == VpnProtocol.OPENVPN) connectOpenVpnAsThePermanentVpn(sdk) else connectWireGuardAsThePermanentVpn(sdk)
        endPermanentVpnSampler()
        val expected: Pair<Any?, Any?> = if (sdk >= 31) null to true else true to true
        val code = if (confirmed) null else "${protocol.wireValue}_stop_timeout"
        val since = sink.protections.size
        val answer = Gate("Android's answer inside getSystemVpnProtection").also { HarnessControl.workerSystemFlagsGate = it }
        val read = call("getSystemVpnProtection")
        try {
            answer.awaitReached()
            if (!confirmed) {
                if (protocol == VpnProtocol.OPENVPN) HarnessControl.openVpnStopResult = false else HarnessControl.wireGuardStopResult = false
            }
            val engine = Gate("engine stop")
            if (protocol == VpnProtocol.OPENVPN) HarnessControl.openVpnStopGate = engine else HarnessControl.wireGuardStopGate = engine
            val stop = call("disconnect")
            try {
                engine.awaitReached()
                SharedVpnHost.flags = false to false // its interface goes with the stop
            } finally {
                engine.open()
            }
            assertEquals(code, stop.await().error)
            Thread.sleep(300) // what the engine still reports of that stop (OpenVPN) is handled meanwhile
            HarnessMain.drain()
            assertEquals(if (confirmed) "idle/null/null" else "error/${protocol.wireValue}/$code", published())
            assertTrue("the read answered before Android did", read.pending)
        } finally {
            answer.open()
        }
        val straddling = (read.await().value as Map<*, *>).let { it["always_on"] to it["lockdown"] }
        assertEquals("the read held across the stop", expected, straddling)
        assertEquals("a fresh read", expected, readFlags())
        assertEquals(expected, publishedFlags())
        val delivered = sink.protections.drop(since)
        assertFalse("Â« VPN permanent inactif Â» delivered: $delivered", delivered.any { it.contains(":false/") })
    }

    // Same review: a read held on Android's answer while nothing ends the VPN (a republication of the connected
    // state and a getState meanwhile) still reads Android's own answers, (false, false) without a permanent VPN on
    // Android 14, never Â« inconnu Â», from which Flutter would send the stop of that tunnel to the settings.
    @Test fun aReadHeldOnAndroidsAnswerWithoutAStopStillReadsAndroidsAnswersOnAndroid14() {
        deviceWithoutAPermanentVpn()
        connectOpenVpn()
        assertConnectedWithoutAPermanentVpn()
        endPermanentVpnSampler()
        val answer = Gate("Android's answer inside getSystemVpnProtection").also { HarnessControl.workerSystemFlagsGate = it }
        val read = call("getSystemVpnProtection")
        try {
            answer.awaitReached()
            HarnessMain.run { bridge.onRequestPermissionsResult(9812, emptyArray<String>(), intArrayOf(-1)) }
            HarnessMain.drain()
            assertEquals("connected/openvpn/notifications_denied", published())
            assertEquals(false to false, getStateFlags())
            assertTrue("the read answered before Android did", read.pending)
        } finally {
            answer.open()
        }
        assertEquals("the read held meanwhile", false to false, (read.await().value as Map<*, *>).let { it["always_on"] to it["lockdown"] })
        assertEquals(false to false, readFlags())
    }

    // Same review, constat C: Â« Annuler Â» during an OpenVPN recovery that holds no copy of its interface (its duplicate
    // failed at establish(), EMFILE for instance). Core stopped, no VPN stays established: Android answers the host
    // false knowing nothing, for the permanent VPN as for any other. Native code decided that stop (Flutter sends it
    // there since the sixth review) on that false, and stopped in the app FuzeVPN's permanent VPN and its host, no
    // settings opened. That false is no answer now: Android 10 and 11 read the permanent VPN app in the settings,
    // Android 12+ the lockdown (on for whichever app, so taken for this one's), or else the answer Android gave
    // while this tunnel's VPN was established. FuzeVPN the permanent VPN, the app and the tile send the stop to
    // Android's VPN settings, the recovery going on with its host (Android 14 with and without lockdown, Android 11);
    // without it, the app stops it in the app (Android 11, and Android 14 as before), and so does the tile since the
    // campaign of 28/11 (E3: an active tile that left the recovery alone would mislead).
    @Test fun annulerOfAnOpenVpnRecoveryWithoutItsInterfaceOfThePermanentVpnWithLockdownOpensTheSettingsOnAndroid14() {
        connectOpenVpnOnAndroid(34, answered = true to true) { alwaysOnVpnApp = null; alwaysOnVpnLockdown = "1" }
        openVpnRecoveryWithoutItsInterface(expected = null to true)
        assertRecoveryStopSentToTheSettings(tile = false, answered = true to true)
    }

    @Test fun aTileClickOnAnOpenVpnRecoveryWithoutItsInterfaceOfThePermanentVpnWithLockdownOpensTheSettingsOnAndroid14() {
        connectOpenVpnOnAndroid(34, answered = true to true) { alwaysOnVpnApp = null; alwaysOnVpnLockdown = "1" }
        openVpnRecoveryWithoutItsInterface(expected = null to true)
        assertRecoveryStopSentToTheSettings(tile = true, answered = true to true)
    }

    @Test fun annulerOfAnOpenVpnRecoveryWithoutItsInterfaceOfThePermanentVpnWithoutLockdownOpensTheSettingsOnAndroid14() {
        connectOpenVpnOnAndroid(34, answered = true to false) { alwaysOnVpnApp = null; alwaysOnVpnLockdown = "0" }
        openVpnRecoveryWithoutItsInterface(expected = null to false)
        assertRecoveryStopSentToTheSettings(tile = false, answered = true to false)
    }

    @Test fun aTileClickOnAnOpenVpnRecoveryWithoutItsInterfaceOfThePermanentVpnWithoutLockdownOpensTheSettingsOnAndroid14() {
        connectOpenVpnOnAndroid(34, answered = true to false) { alwaysOnVpnApp = null; alwaysOnVpnLockdown = "0" }
        openVpnRecoveryWithoutItsInterface(expected = null to false)
        assertRecoveryStopSentToTheSettings(tile = true, answered = true to false)
    }

    @Test fun annulerOfAnOpenVpnRecoveryWithoutItsInterfaceOfThePermanentVpnOpensTheSettingsOnAndroid11() {
        connectOpenVpnOnAndroid(30, answered = true to true) { alwaysOnVpnApp = context.packageName; alwaysOnVpnLockdown = "1" }
        openVpnRecoveryWithoutItsInterface(expected = true to true)
        assertRecoveryStopSentToTheSettings(tile = false, answered = true to true)
    }

    @Test fun aTileClickOnAnOpenVpnRecoveryWithoutItsInterfaceOfThePermanentVpnOpensTheSettingsOnAndroid11() {
        connectOpenVpnOnAndroid(30, answered = true to true) { alwaysOnVpnApp = context.packageName; alwaysOnVpnLockdown = "1" }
        openVpnRecoveryWithoutItsInterface(expected = true to true)
        assertRecoveryStopSentToTheSettings(tile = true, answered = true to true)
    }

    @Test fun annulerOfAnOpenVpnRecoveryWithoutItsInterfaceWithoutAPermanentVpnStopsInTheAppOnAndroid11() {
        connectOpenVpnOnAndroid(30, answered = false to false) { alwaysOnVpnApp = null; alwaysOnVpnLockdown = "0" }
        openVpnRecoveryWithoutItsInterface(expected = false to false)
        assertRecoveryStoppedInTheApp()
        assertFalse("the host of a VPN that is not the permanent one stops", HarnessControl.hostRunning)
        assertEquals(1, HarnessControl.hostStops)
    }

    @Test fun aTileClickOnAnOpenVpnRecoveryWithoutItsInterfaceWithoutAPermanentVpnStopsItInTheAppOnAndroid11() {
        connectOpenVpnOnAndroid(30, answered = false to false) { alwaysOnVpnApp = null; alwaysOnVpnLockdown = "0" }
        openVpnRecoveryWithoutItsInterface(expected = false to false)
        assertTileClickStopsTheRecoveryInTheApp()
    }

    @Test fun aTileClickOnAnOpenVpnRecoveryWithoutItsInterfaceWithoutAPermanentVpnStopsItInTheAppOnAndroid14() {
        connectOpenVpnOnAndroid(34, answered = false to false) { alwaysOnVpnApp = null; alwaysOnVpnLockdown = "0" }
        openVpnRecoveryWithoutItsInterface(expected = null to false)
        assertTileClickStopsTheRecoveryInTheApp()
    }

    // Same review: what the settings tell now decides, before the answer Android gave while the VPN was established.
    // FuzeVPN chosen in Android's settings as the permanent VPN during the recovery (Android starts it on the running
    // host, refused while a tunnel is active): with lockdown on Android 14, without on Android 11, Â« Annuler Â» opens
    // the settings, where the answer of the CONNECTED (no permanent VPN then) would have stopped it in the app.
    @Test fun annulerOfAnOpenVpnRecoveryWithoutItsInterfaceOnceTheLockdownIsSetOpensTheSettingsOnAndroid14() {
        connectOpenVpnOnAndroid(34, answered = false to false) { alwaysOnVpnApp = null; alwaysOnVpnLockdown = "0" }
        openVpnRecoveryWithoutItsInterface(expected = null to false)
        android.provider.Settings.Secure.alwaysOnVpnLockdown = "1"
        systemStart()
        assertRecoveryStopSentToTheSettings(tile = false, answered = true to true)
    }

    @Test fun annulerOfAnOpenVpnRecoveryWithoutItsInterfaceOnceThisAppIsThePermanentVpnOpensTheSettingsOnAndroid11() {
        connectOpenVpnOnAndroid(30, answered = false to false) { alwaysOnVpnApp = null; alwaysOnVpnLockdown = "0" }
        openVpnRecoveryWithoutItsInterface(expected = false to false)
        android.provider.Settings.Secure.alwaysOnVpnApp = context.packageName
        systemStart()
        assertRecoveryStopSentToTheSettings(tile = false, answered = true to false)
    }

    // Same review: below Android 10 nothing changes. Android's answer is never read there and the app stops no host:
    // Â« Annuler Â» of that recovery opens Android's VPN settings, as for every tunnel of this app (Android 9).
    @Test fun onAndroid9AnnulerOfAnOpenVpnRecoveryWithoutItsInterfaceOpensTheSettings() {
        connectOpenVpnOnAndroid(28, answered = null to null) { alwaysOnVpnApp = null; alwaysOnVpnLockdown = "0" }
        openVpnRecoveryWithoutItsInterface(expected = null to null)
        assertRecoveryStopSentToTheSettings(tile = false, answered = null to null)
    }

    // Same review: only a recovery's stop reads the permanent VPN the app knows. The cancellation of a connection
    // Android has not established yet (an explicit OpenVPN connection held before Core's CONNECTED, no permanent VPN,
    // Android 14: Android never answered for an established VPN of this app) still follows Android's answer for the
    // host, off: Â« Annuler Â» stops it in the app, never in Android's VPN settings.
    @Test fun annulerOfAnOpenVpnHandshakeWithoutAPermanentVpnStillStopsInTheAppOnAndroid14() {
        signIn()
        deviceWithoutAPermanentVpn()
        HarnessMain.drain()
        val core = Gate("Core start").also { HarnessControl.openVpnStartGate = it }
        val connect = call("connectOpenVpn", openVpnArguments())
        core.awaitReached()
        val stop = try {
            HarnessMain.drain()
            assertEquals("connecting/openvpn/null", published())
            assertEquals(null to false, readFlags())
            call("disconnectByUser")
        } finally {
            core.open()
        }
        assertNull(stop.await().error)
        connect.await()
        eventually("stopped in the app") { bridge.quickTileState().status == VpnStatus.IDLE && bridgeField("activeProtocol") == null }
        Thread.sleep(200)
        HarnessMain.drain()
        assertTrue("the stop opened Android's VPN settings", context.startedActivities.none { it.action == "android.settings.VPN_SETTINGS" })
        assertEquals("idle/null/null", published())
    }

    // Same review: the bridge's sample of the permanent VPN (every two seconds while connected) counts only an answer
    // given for the established VPN (Android 12+ reads it for that stop without lockdown). Held on Android's answer
    // while an OpenVPN recovery without a copy of its interface begins (FuzeVPN the permanent VPN without lockdown,
    // Android 14), it keeps the answer of the CONNECTED: Â« Annuler Â» still opens Android's VPN settings, never stops
    // that permanent VPN in the app on the false Android gave once the interface was gone.
    @Test fun aPermanentVpnSampleStraddlingARecoveryWithoutItsInterfaceKeepsAndroidsLastAnswerOnAndroid14() {
        connectOpenVpnOnAndroid(34, answered = true to false) { alwaysOnVpnApp = null; alwaysOnVpnLockdown = "0" }
        val sample = Gate("Android's answer inside the sample of the permanent VPN").also { HarnessControl.workerSystemFlagsGate = it }
        try {
            sample.awaitReached()
            openVpnRecoveryWithoutItsInterface(expected = null to false)
        } finally {
            sample.open()
        }
        joinJob(bridgeField("alwaysOnSampler") as kotlinx.coroutines.Job?)
        assertRecoveryStopSentToTheSettings(tile = false, answered = true to false)
    }

    // Third review of the seventh (28/11): an OpenVPN recovery without a copy of its interface (its duplicate failed at
    // establish(), EMFILE for instance) stops Core, which holds the only descriptor and closes it during that stop: the
    // interface goes, and Android answers its host false. The end of that VPN was marked only once that stop had
    // returned: the reads made meanwhile took Android's false for the permanent VPN with lockdown (Â« Protection systÃ¨me
    // inactive Â»), and Â« Annuler Â» stopped FuzeVPN's permanent VPN and its host in the app, no settings opened. It is
    // marked before that stop now: read while the stop is held, Â« inconnu Â» and the lockdown read (Android 14), the
    // settings (Android 11), and Â« Annuler Â» opens Android's VPN settings, the recovery going on with its host.
    @Test fun readsAndAnnulerWhileARecoveryStopsCoreWithoutACopyOfItsInterfaceNeverTakeAndroidsFalseOnAndroid14() =
        readsAndAnnulerWhileARecoveryStopsCoreWithoutACopy(sdk = 34, expected = null to true) {
            alwaysOnVpnApp = null; alwaysOnVpnLockdown = "1"
        }

    @Test fun readsAndAnnulerWhileARecoveryStopsCoreWithoutACopyOfItsInterfaceNeverTakeAndroidsFalseOnAndroid11() =
        readsAndAnnulerWhileARecoveryStopsCoreWithoutACopy(sdk = 30, expected = true to true) {
            alwaysOnVpnApp = context.packageName; alwaysOnVpnLockdown = "1"
        }

    private fun readsAndAnnulerWhileARecoveryStopsCoreWithoutACopy(sdk: Int, expected: Pair<Any?, Any?>,
        settings: android.provider.Settings.Secure.() -> Unit) {
        connectOpenVpnOnAndroid(sdk, answered = true to true, settings = settings)
        endPermanentVpnSampler()
        val since = sink.protections.size
        HarnessControl.openVpnHoldsInterface = false
        val engine = Gate("the recovery's stop of Core").also { HarnessControl.openVpnStopGate = it }
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        loseNetwork()
        engine.awaitReached()
        val user = try {
            SharedVpnHost.flags = false to false // Core closes the only descriptor: Android finds no established VPN
            HarnessMain.drain()
            assertEquals("the recovery is shown", RECONNECTING, published())
            assertEquals("getSystemVpnProtection during that stop", expected, readFlags())
            assertEquals("getState during that stop", expected, getStateFlags())
            val stop = call("disconnectByUser")
            eventually("Â« Annuler Â» during that stop opens Android's VPN settings") {
                context.startedActivities.any { it.action == "android.settings.VPN_SETTINGS" }
            }
            stop
        } finally {
            engine.open()
        }
        assertNull(user.await().error)
        Thread.sleep(300) // the recovery goes on to its wait for a network meanwhile
        HarnessMain.drain()
        assertEquals(1, context.startedActivities.count { it.action == "android.settings.VPN_SETTINGS" })
        assertEquals("the recovery goes on", RECONNECTING, published())
        assertEquals(VpnProtocol.OPENVPN, bridgeField("activeProtocol"))
        assertTrue("the permanent VPN's host stays", HarnessControl.hostRunning)
        assertEquals(0, HarnessControl.hostStops)
        assertEquals("only the recovery stopped the engine", 1, HarnessControl.openVpnStops)
        assertEquals(expected, readFlags())
        val delivered = sink.protections.drop(since)
        assertFalse("Â« VPN permanent inactif Â» delivered: $delivered", delivered.any { it.contains(":false/") })
        SharedVpnHost.flags = true to true // Core establishes a new TUN just before its CONNECTED
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("the recovery reconnected", seconds = 15) { published() == OPENVPN_CONNECTED }
    }

    // Same review: a recovery that kept its copy at the stop of the interrupted engine restarts Core, and that start
    // fails. The controller stops the failed start, unconfirmed (OpenVpnController.failAndStopLocked), releases the
    // copy and publishes openvpn_stop_timeout, which ends the recovery: the interface, never handed to that Core, goes,
    // and Android answers its host false. The restart threw without reading the copy again, and the VPN stayed
    // established up to the recovery's end, which waits for the tunnel mutex: an operation already queued behind the
    // restart (a key request here; Flutter's getState or a session renewal would too) takes it first. The reads say
    // Android's answers while the restart keeps the copy, then, while that operation holds the mutex, Â« inconnu Â» and
    // the lockdown read (Android 14) or the settings (Android 11), never Android's false for the permanent VPN.
    @Test fun aReadWhileAQueuedOperationHoldsTheTunnelAfterARecoverysFailedRestartReleasedItsCopyOnAndroid14() =
        readAfterARecoverysFailedRestartReleasedItsCopy(sdk = 34, expected = null to true)

    @Test fun aReadWhileAQueuedOperationHoldsTheTunnelAfterARecoverysFailedRestartReleasedItsCopyOnAndroid11() =
        readAfterARecoverysFailedRestartReleasedItsCopy(sdk = 30, expected = true to true)

    private fun readAfterARecoverysFailedRestartReleasedItsCopy(sdk: Int, expected: Pair<Any?, Any?>) {
        connectOpenVpnAsThePermanentVpn(sdk)
        endPermanentVpnSampler()
        val since = sink.protections.size
        HarnessControl.openVpnReconnect = { false }
        HarnessControl.openVpnFailedStartEvent = "openvpn_stop_timeout"
        val start = Gate("the restart's start").also { HarnessControl.openVpnStartGate = it }
        val key = Gate("a key request queued behind that start").also { HarnessControl.publicKeyGate = it }
        loseNetwork()
        start.awaitReached()
        val request = call("getOrCreateWireGuardPublicKey", mapOf("account_id" to ACCOUNT))
        try {
            try {
                awaitTunnelMutexWaiters(1)
                HarnessMain.drain()
                assertEquals("the restart's VPN stands on the copy", true to true, readFlags())
            } finally {
                // The failed start's unconfirmed stop: the copy released, the interface gone, Android answers false.
                HarnessControl.openVpnHoldsInterface = false
                SharedVpnHost.flags = false to false
                start.open()
            }
            key.awaitReached()
            HarnessMain.drain()
            assertEquals("the recovery's end waits for its turn", RECONNECTING, published())
            assertEquals("getSystemVpnProtection after the failed restart", expected, readFlags())
            assertEquals("getState after the failed restart", expected, getStateFlags())
        } finally {
            key.open()
        }
        assertNull(request.await().error)
        eventually("the recovery ended") { published() == "error/openvpn/openvpn_stop_timeout" }
        Thread.sleep(300) // what the engine still reports of that failed start is handled meanwhile
        HarnessMain.drain()
        assertEquals("error/openvpn/openvpn_stop_timeout", published())
        assertEquals(expected, publishedFlags())
        val delivered = sink.protections.drop(since)
        assertFalse("Â« VPN permanent inactif Â» delivered: $delivered", delivered.any { it.contains(":false/") })
    }

    // Same review, the transient variant: Core's own CONNECTION_TIMEOUT first (openvpn_connection_timeout, the session
    // failure the bridge throws), then the unconfirmed stop of that failed start releasing the copy. The recovery pauses
    // before trying again, with no interface: its reads said Android's false, and Â« Annuler Â» stopped FuzeVPN's
    // permanent VPN and its host in the app. Now they say Â« inconnu Â» and the lockdown read, Â« Annuler Â» opens Android's
    // VPN settings, the recovery goes on with its host and reconnects (Android 14).
    @Test fun annulerDuringThePauseOfARecoveryWhoseRestartReleasedItsCopyOpensTheSettingsOnAndroid14() {
        connectOpenVpnAsThePermanentVpn(34)
        endPermanentVpnSampler()
        val since = sink.protections.size
        HarnessControl.openVpnFailedStartEvent = "openvpn_connection_timeout"
        HarnessControl.openVpnReconnect = {
            HarnessControl.openVpnHoldsInterface = false // the stop of that failed start releases the copy
            SharedVpnHost.flags = false to false
            false
        }
        loseNetwork()
        eventually("the restart failed") { HarnessControl.openVpnReconnects == 1 }
        awaitRecoveryPause()
        HarnessMain.drain()
        assertEquals("the recovery pauses before trying again", RECONNECTING, published())
        assertEquals("getSystemVpnProtection during the pause", null to true, readFlags())
        assertEquals("getState during the pause", null to true, getStateFlags())
        assertNull(call("disconnectByUser").await().error)
        Thread.sleep(200)
        HarnessMain.drain()
        assertEquals(1, context.startedActivities.count { it.action == "android.settings.VPN_SETTINGS" })
        assertEquals("the recovery goes on", RECONNECTING, published())
        assertEquals(VpnProtocol.OPENVPN, bridgeField("activeProtocol"))
        assertTrue("the permanent VPN's host stays", HarnessControl.hostRunning)
        assertEquals(0, HarnessControl.hostStops)
        assertEquals("only the recovery stopped the engine", 1, HarnessControl.openVpnStops)
        HarnessControl.openVpnReconnect = { true }
        SharedVpnHost.flags = true to true // Core establishes a new TUN just before its CONNECTED
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("the recovery reconnected", seconds = 15) { published() == OPENVPN_CONNECTED }
        assertEquals(true to true, readFlags())
        val delivered = sink.protections.drop(since)
        assertFalse("Â« VPN permanent inactif Â» delivered: $delivered", delivered.any { it.contains(":false/") })
    }

    // Same review: only a failed restart that left no copy ends the VPN. One that keeps its copy (Core's confirmed stop
    // of a start that found no answer, the common case) keeps the VPN established on it during the pause: without a
    // permanent VPN, the reads still say Android's answers, (false, false), never Â« inconnu Â» (Â« Protection systÃ¨me Ã 
    // vÃ©rifier Â» instead of Â« inactive Â»), and Â« Annuler Â» stops that recovery in the app, no settings opened, nothing
    // reconnected afterwards (Android 14).
    @Test fun aRecoverysFailedRestartThatKeepsItsCopyStillReadsAndroidsAnswersDuringItsPauseOnAndroid14() {
        deviceWithoutAPermanentVpn()
        connectOpenVpn()
        assertConnectedWithoutAPermanentVpn()
        endPermanentVpnSampler()
        HarnessControl.openVpnFailedStartEvent = "openvpn_connection_timeout"
        HarnessControl.openVpnReconnect = { false }
        loseNetwork()
        eventually("the restart failed") { HarnessControl.openVpnReconnects == 1 }
        awaitRecoveryPause()
        HarnessMain.drain()
        assertEquals("the recovery pauses before trying again", RECONNECTING, published())
        assertTrue("the copy of the interface is kept", HarnessControl.openVpnHoldsInterface)
        assertEquals("getSystemVpnProtection during the pause", false to false, readFlags())
        assertEquals("getState during the pause", false to false, getStateFlags())
        assertNull(call("disconnectByUser").await().error)
        eventually("stopped in the app") { bridge.quickTileState().status == VpnStatus.IDLE && bridgeField("activeProtocol") == null }
        Thread.sleep(200)
        HarnessMain.drain()
        assertTrue("the stop opened Android's VPN settings", context.startedActivities.none { it.action == "android.settings.VPN_SETTINGS" })
        assertEquals("idle/null/null", published())
        HarnessControl.openVpnReconnect = { true }
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        Thread.sleep(300)
        assertEquals("nothing reconnected afterwards", 1, HarnessControl.openVpnReconnects)
    }

    // Same review: hostAnswers reads Â« established Â» before asking Android, a half no behaviour pinned (a mutant that
    // keeps only the read after the answer passed the whole suite). A read (getSystemVpnProtection: Flutter's on a
    // return to the foreground) asked during an OpenVPN connection's handshake (FuzeVPN the permanent VPN with
    // lockdown, Android 14) gets the answer Android gave before the VPN was established, false, returned once the
    // tunnel's CONNECTED has marked that VPN established: it reads what the settings tell, Â« inconnu Â» and the
    // lockdown, never Â« Protection systÃ¨me inactive Â».
    @Test fun aReadAskedDuringAnOpenVpnHandshakeAndAnsweredOnceConnectedNeverReadsThePermanentVpnOffOnAndroid14() {
        signIn()
        deviceLikeLockdown(34)
        HarnessControl.hostRunning = true
        val core = Gate("Core start").also { HarnessControl.openVpnStartGate = it }
        val connect = call("connectOpenVpn", openVpnArguments())
        core.awaitReached()
        HarnessMain.drain()
        assertEquals("connecting/openvpn/null", published())
        val answer = Gate("Android's answer inside getSystemVpnProtection").also { HarnessControl.workerSystemFlagsGate = it }
        val read = call("getSystemVpnProtection")
        try {
            answer.awaitReached()
            SharedVpnHost.flags = true to true // Core establishes the TUN just before its CONNECTED
            core.open()
            assertNull(connect.await().error)
            eventually("connected delivered") { sink.events.contains(OPENVPN_CONNECTED) }
            HarnessMain.drain()
            endPermanentVpnSampler()
            assertEquals(OPENVPN_CONNECTED, published())
            assertTrue("the read answered before Android did", read.pending)
            SharedVpnHost.flags = false to false // the answer held: the one Android gave during the handshake
        } finally {
            answer.open()
        }
        val straddling = (read.await().value as Map<*, *>).let { it["always_on"] to it["lockdown"] }
        assertEquals("the read asked during the handshake", null to true, straddling)
        SharedVpnHost.flags = true to true
        assertEquals("a fresh read", true to true, readFlags())
    }

    // Same review: Android 10 and 11 take an unreadable permanent VPN app for this one's (recoveryPermanentVpn:
    // alwaysOnSetting() != false), a branch only the wiring test pinned. FuzeVPN the permanent VPN on Android 11, the
    // settings unreadable once connected (no AOSP release refuses that read to an ordinary app; a manufacturer's build
    // might): the reads of a recovery without its interface say Â« inconnu Â», and Â« Annuler Â» opens Android's VPN
    // settings, never stops that permanent VPN and its host in the app.
    @Test fun annulerOfAnOpenVpnRecoveryWithoutItsInterfaceWithUnreadableSettingsOpensTheSettingsOnAndroid11() {
        connectOpenVpnOnAndroid(30, answered = true to true) { alwaysOnVpnApp = context.packageName; alwaysOnVpnLockdown = "1" }
        android.provider.Settings.Secure.readable = false
        openVpnRecoveryWithoutItsInterface(expected = null to null)
        assertRecoveryStopSentToTheSettings(tile = false, answered = true to true)
    }

    /**
     * Android [sdk] with the settings [settings] leaves (Settings.Secure, readable on Android 8 to 11), the host
     * running: an OpenVPN tunnel connects while Android answers [answered] for its established VPN.
     */
    private fun connectOpenVpnOnAndroid(sdk: Int, answered: Pair<Boolean?, Boolean?>,
        settings: android.provider.Settings.Secure.() -> Unit) {
        signIn()
        android.os.Build.VERSION.SDK_INT = sdk
        android.provider.Settings.Secure.readable = true
        android.provider.Settings.Secure.settings()
        HarnessControl.flagsNeedAHost = true
        HarnessControl.hostRunning = true
        SharedVpnHost.flags = false to false
        val core = Gate("Core start").also { HarnessControl.openVpnStartGate = it }
        val connect = call("connectOpenVpn", openVpnArguments())
        core.awaitReached()
        SharedVpnHost.flags = answered // Core establishes the TUN just before its CONNECTED
        core.open()
        assertNull(connect.await().error)
        eventually("connected delivered") { sink.events.contains(OPENVPN_CONNECTED) }
        HarnessMain.drain()
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
    }

    /**
     * The connected OpenVPN tunnel's recovery holds no copy of its interface: Core stopped, no VPN established,
     * Android answers its host false. Its reads tell [expected], what the settings tell (Â« inconnu Â» on Android
     * 12+), never Android's false for the permanent VPN.
     */
    private fun openVpnRecoveryWithoutItsInterface(expected: Pair<Any?, Any?>) {
        HarnessControl.openVpnHoldsInterface = false
        openVpnRecoveryWaitingForANetwork()
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) SharedVpnHost.flags = false to false
        assertEquals(expected, readFlags())
        assertEquals(expected, getStateFlags())
    }

    /**
     * Â« Annuler Â» of that recovery, or a click on the tile ([tile]): sent to Android's VPN settings, nothing
     * stopped, the recovery going on with its host; the network back, it reconnects, Android answering [answered].
     */
    private fun assertRecoveryStopSentToTheSettings(tile: Boolean, answered: Pair<Boolean?, Boolean?>) {
        if (tile) HarnessMain.run { VpnQuickTileService().onClick() }
        else assertNull(call("disconnectByUser").await().error)
        Thread.sleep(200)
        HarnessMain.drain()
        if (tile) {
            assertEquals(1, TileService.launches.count { it.endsWith(":android.settings.VPN_SETTINGS") })
        } else {
            assertEquals(1, context.startedActivities.count { it.action == "android.settings.VPN_SETTINGS" })
        }
        assertEquals("the recovery goes on", RECONNECTING, published())
        assertEquals(VpnProtocol.OPENVPN, bridgeField("activeProtocol"))
        assertTrue("the permanent VPN's host stays", HarnessControl.hostRunning)
        assertEquals(0, HarnessControl.hostStops)
        assertEquals("only the recovery stopped the engine", 1, HarnessControl.openVpnStops)
        assertFalse("the TUN hold was released", "stop" in HarnessControl.openVpnService)
        SharedVpnHost.flags = answered // Core establishes a new TUN just before its CONNECTED
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("the recovery reconnected", seconds = 15) { published() == OPENVPN_CONNECTED }
    }

    /**
     * A click on the tile during that recovery, without a permanent VPN: stopped in the app as Â« Annuler Â» stops it,
     * the TUN released and the host of a VPN that is not the permanent one stopped, no settings opened.
     */
    private fun assertTileClickStopsTheRecoveryInTheApp() {
        HarnessMain.run { VpnQuickTileService().onClick() }
        eventually("stopped in the app") { published() == "idle/null/null" && bridgeField("activeProtocol") == null }
        Thread.sleep(200)
        HarnessMain.drain()
        assertTrue(TileService.launches.toString(), TileService.launches.none { it.contains("VPN_SETTINGS") })
        assertTrue(context.startedActivities.none { it.action == "android.settings.VPN_SETTINGS" })
        assertEquals("stop", HarnessControl.openVpnService.lastOrNull())
        assertFalse(HarnessControl.hostRunning)
        assertEquals(1, HarnessControl.hostStops)
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        Thread.sleep(300)
        assertEquals("nothing reconnected afterwards", 0, HarnessControl.openVpnReconnects)
    }

    /**
     * Waits until [count] operations wait for the bridge's tunnel mutex behind its holder: the permits of
     * kotlinx.coroutines' mutex, one less its holder and each waiter, read as it counts them.
     */
    private fun awaitTunnelMutexWaiters(count: Int) {
        val mutex = bridgeField("tunnelOperationMutex")!!
        var type: Class<*>? = mutex.javaClass
        while (type != null && type.declaredFields.none { it.name.startsWith("_availablePermits") }) type = type.superclass
        val permits = type!!.declaredFields.first { it.name.startsWith("_availablePermits") }.apply { isAccessible = true }
        eventually("$count queued on the tunnel mutex (permits: ${permits.getInt(mutex)})") { permits.getInt(mutex) == -count }
    }

    /** Android 14, no permanent VPN: the running host answers (false, false), truly once its VPN is established. */
    private fun deviceWithoutAPermanentVpn() {
        android.os.Build.VERSION.SDK_INT = 34
        android.provider.Settings.Secure.alwaysOnVpnApp = null
        android.provider.Settings.Secure.alwaysOnVpnLockdown = "0"
        HarnessControl.flagsNeedAHost = true
        HarnessControl.hostRunning = true
        SharedVpnHost.flags = false to false
    }

    /** Connected without a permanent VPN: every read is Android's answer for the established VPN. */
    private fun assertConnectedWithoutAPermanentVpn() {
        HarnessMain.drain()
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
        assertEquals("connected:false/false", sink.protections.last())
        assertEquals(false to false, publishedFlags())
        assertEquals(false to false, readFlags())
        assertEquals(false to false, getStateFlags())
    }

    /** Android [sdk], FuzeVPN the permanent VPN with lockdown, WireGuard connected: Android answers (true, true) from the establishment. */
    private fun connectWireGuardAsThePermanentVpn(sdk: Int) {
        signIn()
        deviceLikeLockdown(sdk)
        HarnessControl.hostRunning = true
        val handshake = Gate("WireGuard handshake").also { HarnessControl.wireGuardConnectGate = it }
        val connect = call("connectWireGuard", wireGuardArguments())
        handshake.awaitReached()
        SharedVpnHost.flags = true to true
        handshake.open()
        assertNull(connect.await().error)
        assertConnectedReads()
    }

    /** The same with OpenVPN: Core establishes the TUN just before its CONNECTED. */
    private fun connectOpenVpnAsThePermanentVpn(sdk: Int) {
        signIn()
        deviceLikeLockdown(sdk)
        HarnessControl.hostRunning = true
        val core = Gate("Core start").also { HarnessControl.openVpnStartGate = it }
        val connect = call("connectOpenVpn", openVpnArguments())
        core.awaitReached()
        SharedVpnHost.flags = true to true
        core.open()
        assertNull(connect.await().error)
        eventually("connected delivered") { sink.events.contains(OPENVPN_CONNECTED) }
        assertConnectedReads()
    }

    /**
     * The connected OpenVPN tunnel loses its network: its recovery stops Core (OpenVpnService keeps the TUN,
     * or not: HarnessControl.openVpnHoldsInterface), lets the network settle, then waits for one. Returns
     * once that wait began: the recovery's first look at the network, which only follows the stop.
     */
    private fun openVpnRecoveryWaitingForANetwork() {
        val look = Gate("the recovery's first look").also { HarnessControl.networkCheckGate = it }
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        loseNetwork()
        look.awaitReached()
        look.open()
        HarnessMain.drain()
        assertEquals(RECONNECTING, published())
        assertEquals(1, HarnessControl.openVpnStops)
        assertFalse("the TUN hold was released", "stop" in HarnessControl.openVpnService)
        assertEquals(HarnessControl.openVpnHoldsInterface,
            (call("getState").await().value as Map<*, *>)["openvpn_interface_held"])
    }

    /** Â« Annuler Â» of that recovery, as Flutter sends it: stopped in the app, the TUN released, no settings. */
    private fun assertRecoveryStoppedInTheApp() {
        assertNull(call("disconnectByUser").await().error)
        HarnessMain.drain()
        assertTrue("the stop opened Android's VPN settings", context.startedActivities.none { it.action == "android.settings.VPN_SETTINGS" })
        assertEquals("idle/null/null", published())
        assertNull(bridgeField("activeProtocol"))
        assertEquals("stop", HarnessControl.openVpnService.lastOrNull())
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        Thread.sleep(300)
        assertEquals("nothing reconnected afterwards", 0, HarnessControl.openVpnReconnects)
    }

    /**
     * Ends the bridge's sampler of the permanent VPN (a read of the host every two seconds while connected):
     * the next read of the host off the main thread is then the one the test holds
     * (HarnessControl.workerSystemFlagsGate).
     */
    private fun endPermanentVpnSampler() {
        val sampler = bridgeField("alwaysOnSampler") as kotlinx.coroutines.Job?
        sampler?.cancel()
        joinJob(sampler)
    }

    /**
     * Waits until a recovery sits in its pause (PhysicalNetworkSignal.pause collects the changes of the
     * usable networks): a change reported from here on ends that pause early. Reported before, the pause
     * would have seen it already, and the next try would only follow the whole pause.
     */
    private fun awaitRecoveryPause() {
        val signal = bridgeField("physicalNetworkSignal")!!
        val changes = signal.javaClass.getDeclaredField("changes").apply { isAccessible = true }.get(signal)
            as kotlinx.coroutines.flow.MutableStateFlow<*>
        eventually("the recovery in its pause") { changes.subscriptionCount.value > 0 }
    }

    /**
     * A WireGuard restart waiting with its own host, Android answering that host as on a device
     * (HarnessControl.flagsNeedAHost): false while it runs without an established VPN, nothing once it
     * is gone. Another app's VPN at the network's return skips it; its cleanup stops the waiting host
     * before the IDLE that ends the wait. Returns the restart.
     */
    private fun skippedWaitAtTheNetworksReturn(): kotlinx.coroutines.Job {
        waitingWireGuardRestart()
        HarnessControl.flagsNeedAHost = true
        SharedVpnHost.flags = false to false
        return systemJob()!!
    }

    /** The wait ended by a user stop in the app: IDLE, no visit to the settings, nothing restored afterwards. */
    private fun assertStoppedInTheAppWithoutTheSettings() {
        HarnessMain.drain()
        assertTrue("the stop opened Android's VPN settings", context.startedActivities.none { it.action == "android.settings.VPN_SETTINGS" })
        assertTrue("the tile opened Android's VPN settings: ${TileService.launches}", TileService.launches.none { it.contains("VPN_SETTINGS") })
        eventually("the stop ended the wait in the app (record ended)") { registry().snapshot() == null }
        settleSystemJob()
        Thread.sleep(200)
        HarnessMain.drain()
        assertTrue(context.startedActivities.toString(), context.startedActivities.none { it.action == "android.settings.VPN_SETTINGS" })
        assertTrue(TileService.launches.toString(), TileService.launches.none { it.contains("VPN_SETTINGS") })
        assertEquals("idle/null/null", published())
        assertFalse(HarnessControl.hostRunning)
        assertEquals(1, HarnessControl.hostStops)
        assertEquals(false, HarnessControl.sentinel.lastOrNull())
        ConnectivityManager.vpn = null
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        Thread.sleep(500)
        assertEquals("only the connection before the death", 1, HarnessControl.wireGuardConnects)
        assertNull("nothing restored afterwards", registry().snapshot())
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
    }

    /** Android [sdk] as on a device: FuzeVPN the permanent VPN with lockdown, its host answered as Android answers it. */
    private fun deviceLikeLockdown(sdk: Int) {
        android.os.Build.VERSION.SDK_INT = sdk
        android.provider.Settings.Secure.readable = true
        android.provider.Settings.Secure.alwaysOnVpnApp = context.packageName
        android.provider.Settings.Secure.alwaysOnVpnLockdown = "1"
        HarnessControl.flagsNeedAHost = true
        SharedVpnHost.flags = false to false
    }

    /**
     * The ERROR shown with its host kept reads [permanent] (always_on, lockdown) whatever reads it, never
     * Android's false, until the settings change; the user's stop (Flutter sends disconnectByUser for an
     * error that left no tunnel) then ends it in the app, its host with it, and the reads are normal again.
     */
    private fun assertKeptHostErrorReadsTheSettingsUntilStopped(sdk: Int, permanent: Pair<Any?, Any?>, error: String,
        since: Int = sink.protections.size) {
        assertEquals(error, published())
        assertTrue("its host kept for Android's permanent VPN", HarnessControl.hostRunning)
        val delivered = sink.protections.drop(since)
        assertFalse("Â« VPN permanent inactif Â» delivered: $delivered", delivered.any { it.contains(":false/") })
        assertEquals(permanent, publishedFlags())
        assertEquals(permanent, readFlags())
        assertEquals(permanent, (call("getState").await().value as Map<*, *>)["system_protection"].let {
            (it as Map<*, *>)["always_on"] to it["lockdown"]
        })
        Thread.sleep(300)
        assertEquals("still, later", permanent, readFlags())
        if (sdk < 31) {
            // The settings changed (the permanent VPN moved to another app): their answer is read.
            android.provider.Settings.Secure.alwaysOnVpnApp = "org.example.othervpn"
            assertEquals(false to false, readFlags())
            android.provider.Settings.Secure.alwaysOnVpnApp = context.packageName
            assertEquals(permanent, readFlags())
        }
        assertFalse(HarnessControl.notifications.toString(), HarnessControl.notifications.any { it.contains("action=true") })
        val stops = HarnessControl.hostStops
        assertNull(call("disconnectByUser").await().error)
        eventually("stopped in the app") { bridge.quickTileState().status == VpnStatus.IDLE && !HarnessControl.hostRunning }
        settleSystemJob()
        assertTrue(context.startedActivities.none { it.action == "android.settings.VPN_SETTINGS" })
        assertEquals(stops + 1, HarnessControl.hostStops)
        assertEquals("idle:null/true", sink.protections.last())
        assertEquals("known without the host", null to true, readFlags())
        assertNull("nothing restored afterwards", registry().snapshot())
    }

    /**
     * [command] replaces the ERROR [error] that kept its host (or the one shown), without establishing a
     * tunnel, while that host still runs: what it shows (its return) reads [permanent] as that ERROR
     * did, and so did every state delivered meanwhile; the user's stop still ends it in the app.
     */
    private fun commandOnTheKeptHost(sdk: Int, permanent: Pair<Any?, Any?>, error: String, command: () -> String) {
        assertEquals(error, published())
        assertEquals(permanent, publishedFlags())
        val since = sink.protections.size
        val shown = command()
        eventually("$shown shown") { published() == shown }
        HarnessMain.drain()
        assertKeptHostErrorReadsTheSettingsUntilStopped(sdk, permanent, shown, since)
    }

    /** The command of a failed explicit connection (Â« Se connecter Â»), its engine refusing the identity. */
    private fun explicitConnectionRefused(): String {
        HarnessControl.wireGuardConnect = { throw VpnNativeException("wireguard_identity_invalid") }
        assertEquals("wireguard_identity_invalid", call("connectWireGuard", wireGuardArguments()).await().error)
        return "error/wireguard/wireguard_identity_invalid"
    }

    private fun restoreFailedForGoodAfterTheWait(sdk: Int, permanent: Pair<Any?, Any?>, command: (() -> String)? = null) {
        android.os.Build.VERSION.SDK_INT = sdk
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        processDeath()
        deviceLikeLockdown(sdk)
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        processRestart()
        eventually("the wait shown") { published() == "connecting/wireguard/system_vpn_restoring" }
        assertEquals(permanent, publishedFlags())
        HarnessControl.wireGuardConnect = { throw VpnNativeException("wireguard_identity_invalid") }
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        HarnessControl.networkReport?.invoke(true)
        eventually("error shown", seconds = 15) { bridge.quickTileState().status == VpnStatus.ERROR }
        settleSystemJob()
        assertEquals(false, bridgeField("systemStartInFlight"))
        assertEquals(SystemVpnResumeStatus.BLOCKED, registry().snapshot()!!.status)
        val error = "error/wireguard/wireguard_identity_invalid"
        if (command == null) assertKeptHostErrorReadsTheSettingsUntilStopped(sdk, permanent, error)
        else commandOnTheKeptHost(sdk, permanent, error, command)
    }

    private fun androidsStartFailsOnItsHost(sdk: Int, permanent: Pair<Any?, Any?>, record: Boolean,
        command: (() -> String)? = null) {
        signIn()
        storeTileProfile()
        if (record) {
            armResume()
            SecureKeystoreStore.put(SecureStorageKeyPolicy.accountSession(ACCOUNT),
                """{"access_token":"expired","expires_at":"2001-01-01T00:00:00Z"}""")
        }
        deviceLikeLockdown(sdk)
        HarnessControl.hostRunning = true // the host Android started for its permanent VPN
        systemStart()
        eventually("error shown", seconds = 15) { bridge.quickTileState().status == VpnStatus.ERROR }
        settleSystemJob()
        assertEquals(false, bridgeField("systemStartInFlight"))
        val error = if (record) "error/wireguard/system_vpn_resume_session_invalid" else "error/null/system_vpn_resume_unavailable"
        if (command == null) assertKeptHostErrorReadsTheSettingsUntilStopped(sdk, permanent, error)
        else commandOnTheKeptHost(sdk, permanent, error, command)
    }

    /**
     * Android [sdk], FuzeVPN the permanent VPN with lockdown, no system start: an explicit connection whose
     * engine starts the common host, as GoBackend.setStateInternal(UP) does, then finds no handshake.
     * Nothing stops that host (the app owns its lifetime): its ERROR keeps it, as a restore's does.
     */
    private fun explicitConnectionStartingTheHostFails(sdk: Int, permanent: Pair<Any?, Any?>) {
        signIn()
        deviceLikeLockdown(sdk)
        HarnessMain.drain()
        val since = sink.protections.size
        HarnessControl.wireGuardConnect = { HarnessControl.hostRunning = true; false }
        assertEquals("wireguard_handshake_timeout", call("connectWireGuard", wireGuardArguments()).await().error)
        eventually("error shown") { published() == "error/wireguard/wireguard_handshake_timeout" }
        HarnessMain.drain()
        assertTrue(sink.protections.drop(since).toString(), sink.protections.drop(since).any { it.startsWith("connecting:") })
        assertKeptHostErrorReadsTheSettingsUntilStopped(sdk, permanent, "error/wireguard/wireguard_handshake_timeout", since)
    }

    /**
     * Android [sdk]: an internal disconnect during the wait shows IDLE, its flags [withHost] while the
     * waiting host still runs; once the restart's cleanup stopped it, the IDLE says what is known
     * without it, published again only when that differs.
     */
    private fun internalDisconnectDuringTheWait(sdk: Int, withHost: String) {
        android.os.Build.VERSION.SDK_INT = sdk
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        processDeath()
        deviceLikeLockdown(sdk)
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        processRestart()
        eventually("the wait shown") { published() == "connecting/wireguard/system_vpn_restoring" }
        val restart = systemJob()!!
        val look = Gate("network look").also { HarnessControl.networkCheckGate = it }
        HarnessControl.networkReport?.invoke(false)
        look.awaitReached()
        var idles = -1
        try {
            assertNull(call("disconnect").await().error)
            HarnessMain.drain()
            assertEquals("the internal disconnect ended first", VpnStatus.IDLE, bridge.quickTileState().status)
            assertTrue("an internal disconnect keeps the host", HarnessControl.hostRunning)
            assertEquals("the settings, never Android's false for the host still running", withHost, sink.protections.last())
            idles = sink.protections.count { it.startsWith("idle:") }
        } finally {
            look.open()
        }
        joinJob(restart)
        settleSystemJob()
        assertFalse(HarnessControl.hostRunning)
        assertEquals(1, HarnessControl.hostStops)
        assertEquals("what is known once the host is gone", "idle:null/true", sink.protections.last())
        assertEquals("published again only when that differs", idles + if (withHost == "idle:null/true") 0 else 1,
            sink.protections.count { it.startsWith("idle:") })
        assertFalse(sink.protections.toString(), sink.protections.any { it.startsWith("idle:false/") })
        assertEquals(null to true, publishedFlags())
        assertEquals(null to true, readFlags())
        assertTrue(context.startedActivities.none { it.action == "android.settings.VPN_SETTINGS" })
    }

    // Retained TUN (26/11/2026): a restore was single-shot, and one handshake that found no answer
    // blocked the record, refusing every later restore until an explicit connection. The record now
    // stays reserved and the same start runs again when a network change (or a bounded pause) comes.
    // An attempt that fails so publishes no error: the restore shows itself again, and while no
    // tunnel holds traffic back its notification says the traffic is not protected.
    @Test fun handshakeFailureAfterTheHostStartIsTriedAgainLikeTheBootPath() {
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        processDeath()
        HarnessControl.wireGuardConnect = { false }
        processRestart()
        eventually("first handshake failed") { HarnessControl.wireGuardConnects == 2 }
        eventually("restoring again") { settledEvents().last() == "connecting/wireguard/system_vpn_restoring" }
        awaitRecoveryPause()
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("second handshake failed before the 5 s pause ended", seconds = 3) { HarnessControl.wireGuardConnects == 3 }
        eventually("restoring again") { settledEvents().last() == "connecting/wireguard/system_vpn_restoring" }
        assertEquals(SystemVpnResumeStatus.RESERVED, registry().snapshot()!!.status)
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
        assertFalse(HarnessControl.notifications.toString(), HarnessControl.notifications.any { it.contains(",ERROR,") })
        assertEquals("startProtocol(WIREGUARD,CONNECTING,reconnecting=false,action=true)",
            HarnessControl.notifications.last())
        HarnessControl.wireGuardConnect = { true }
        awaitRecoveryPause()
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("restored before the 10 s pause ended", seconds = 3) { sink.events.contains(WIREGUARD_CONNECTED) }
        settleSystemJob()
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        assertEquals("the connection before the death, then three restore attempts", 4, HarnessControl.wireGuardConnects)
        assertEquals(1, HarnessControl.hostStarts)
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
    }

    // Under "Block connections without VPN" (lockdown), Android holds the traffic back: the
    // restore's notification does not claim it is unprotected.
    @Test fun aRestoreUnderLockdownDoesNotClaimTheTrafficIsUnprotected() {
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        processDeath()
        // Android starts the permanent VPN at boot: its host tells the lockdown.
        SharedVpnHost.flags = true to true
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        systemStart()
        eventually("restoring published") { published() == "connecting/wireguard/system_vpn_restoring" }
        eventually("its notification") {
            HarnessControl.notifications.contains("startProtocol(WIREGUARD,CONNECTING,reconnecting=false,action=false)") }
        assertFalse(HarnessControl.notifications.toString(), HarnessControl.notifications.any { it.endsWith("action=true)") })
        assertNull(call("disconnect").await().error)
    }

    // The same for OpenVPN, whose failed handshake Core may also report as an error event: neither
    // that event nor the failed start publishes an error, and the record stays reserved.
    @Test fun anOpenVpnRestoreWithoutAnswerIsTriedAgainWithoutAnError() {
        armed { connectOpenVpn(); OPENVPN_CONNECTED }
        processDeath()
        HarnessControl.openVpnReconnect = { false }
        HarnessControl.openVpnFailedStartEvent = "openvpn_reconnect_required"
        processRestart()
        eventually("first start failed") { HarnessControl.openVpnReconnects == 1 }
        Thread.sleep(500) // the late Core event is handled meanwhile
        eventually("restoring again") { settledEvents().last() == "connecting/openvpn/system_vpn_restoring" }
        assertEquals(SystemVpnResumeStatus.RESERVED, registry().snapshot()!!.status)
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
        HarnessControl.openVpnReconnect = { true }
        awaitRecoveryPause()
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("restored before the 5 s pause ended", seconds = 3) { sink.events.contains(OPENVPN_CONNECTED) }
        settleSystemJob()
        assertEquals(2, HarnessControl.openVpnReconnects)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
    }

    // A restore renewed a certificate that was due, then its start found no answer: the renewed
    // identity was already active, and the reserved record still named the previous one. The next
    // attempt (local: the certificate is no longer due) proves the renewed identity and re-arms for
    // it, instead of failing as a changed identity.
    @Test fun aRestoreRenewalWhoseStartFailedIsProvenByTheNextAttempt() {
        armed { connectOpenVpn(); OPENVPN_CONNECTED }
        HarnessControl.openVpnCertificate = "expiring"
        processDeath()
        HarnessControl.openVpnConnect = { false }
        processRestart()
        eventually("renewal sent and its start failed") {
            HarnessControl.renewalRequests.size == 1 && HarnessControl.openVpnConnects == 2
        }
        eventually("restoring again") { settledEvents().last() == "connecting/openvpn/system_vpn_restoring" }
        assertEquals(HarnessControl.RENEWED_OPENVPN_IDENTITY, HarnessControl.openVpnIdentity)
        assertEquals(SystemVpnResumeStatus.RESERVED, registry().snapshot()!!.status)
        awaitRecoveryPause()
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("restored before the 5 s pause ended", seconds = 3) { sink.events.contains(OPENVPN_CONNECTED) }
        settleSystemJob()
        assertEquals(1, HarnessControl.openVpnReconnects)
        assertEquals(1, HarnessControl.renewalRequests.size)
        val record = registry().snapshot()!!
        assertEquals(SystemVpnResumeStatus.READY, record.status)
        assertEquals(HarnessControl.RENEWED_OPENVPN_IDENTITY, record.identityFingerprint)
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
    }

    // A gateway answering 502 for the renewal API blocked the restore (openvpn_renewal_required) as
    // a refusal would. It is an API out of reach: the record stays reserved and the restore runs
    // again, without an error.
    @Test fun aGatewayRefusalOfTheRenewalDuringARestoreIsTriedAgain() {
        armed { connectOpenVpn(); OPENVPN_CONNECTED }
        HarnessControl.openVpnCertificate = "expiring"
        processDeath()
        HarnessControl.renewalResponse = { 502 to "" }
        processRestart()
        eventually("first renewal refused") { HarnessControl.renewalRequests.size == 1 }
        eventually("restoring again") { settledEvents().last() == "connecting/openvpn/system_vpn_restoring" }
        assertEquals(SystemVpnResumeStatus.RESERVED, registry().snapshot()!!.status)
        HarnessControl.renewalResponse = { HarnessControl.renewedActivation(it) }
        awaitRecoveryPause()
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("restored before the 5 s pause ended", seconds = 3) { sink.events.contains(OPENVPN_CONNECTED) }
        settleSystemJob()
        assertEquals(2, HarnessControl.renewalRequests.size)
        val record = registry().snapshot()!!
        assertEquals(SystemVpnResumeStatus.READY, record.status)
        assertEquals(HarnessControl.RENEWED_OPENVPN_IDENTITY, record.identityFingerprint)
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
    }

    // The restore's pause grows with its failures in a row, and kept growing across networks: after a
    // change of the usable networks, a failure paused 10 s instead of 5 s on the network just found.
    @Test fun aRestoreStartsItsBackoffAgainAfterANetworkChange() {
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        processDeath()
        HarnessControl.wireGuardConnect = { HarnessControl.wireGuardConnects > 3 }
        processRestart()
        eventually("first attempt failed") { HarnessControl.wireGuardConnects == 2 }
        awaitRecoveryPause()
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("second attempt at the network change", seconds = 3) { HarnessControl.wireGuardConnects == 3 }
        val failedAt = System.nanoTime()
        eventually("restored after 5 s, not 10 s", seconds = 8) { sink.events.contains(WIREGUARD_CONNECTED) }
        val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - failedAt)
        assertTrue("restored $elapsed ms after the second failure", elapsed >= 4_000)
        settleSystemJob()
        assertEquals(4, HarnessControl.wireGuardConnects)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
    }

    // A definitive failure after the host start still blocks, as the boot path does.
    @Test fun aDefinitiveFailureAfterTheHostStartBlocksLikeTheBootPath() {
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        processDeath()
        HarnessControl.wireGuardConnect = { throw VpnNativeException("wireguard_configuration_invalid") }
        processRestart()
        settleSystemJob()
        assertEquals(SystemVpnResumeStatus.BLOCKED, registry().snapshot()!!.status)
        assertTrue(settledEvents().toString(), settledEvents().last() == "error/wireguard/wireguard_configuration_invalid")
        assertTrue(HarnessControl.notifications.toString(),
            HarnessControl.notifications.contains("startProtocol(WIREGUARD,ERROR,reconnecting=false,action=true)"))
        assertEquals("the connection before the death, then one restore attempt", 2, HarnessControl.wireGuardConnects)
        assertEquals(1, HarnessControl.hostStarts)
    }

    @Test fun androidSystemStartSupersedesAPendingProcessRestart() {
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        processDeath()
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        processRestart()
        Thread.sleep(500)
        systemStart()
        Thread.sleep(500)
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("restored", seconds = 10) { sink.events.contains(WIREGUARD_CONNECTED) }
        settleSystemJob()
        assertEquals(settledEvents().toString(), 1, settledEvents().count { it == WIREGUARD_CONNECTED })
        assertEquals(2, HarnessControl.wireGuardConnects)
        // The host the restart started to wait for a network is the one Android's start received: kept.
        assertEquals(1, HarnessControl.hostStarts)
        assertEquals(0, HarnessControl.hostStops)
    }

    @Test fun processRestartDefersToARunningSystemStart() {
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        processDeath()
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        systemStart()
        eventually("restoring published") { bridge.quickTileState().messageCode == "system_vpn_restoring" }
        // Android's start waits before its reservation (audit 9/12, A3): the refused restart leaves
        // it armed, its record READY.
        val start = systemJob()!!
        eventually("waiting before its reservation") { bridgeField("systemStartReadyWait") === start }
        eventually("armed while Android's start waits") { HarnessControl.sentinel.lastOrNull() == true }
        processRestart()
        assertSame("the restart replaced Android's start", start, systemJob())
        assertEquals("the refused restart disarmed", true, HarnessControl.sentinel.lastOrNull())
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("restored", seconds = 10) { sink.events.contains(WIREGUARD_CONNECTED) }
        settleSystemJob()
        assertEquals(settledEvents().toString(), 1, settledEvents().count { it == WIREGUARD_CONNECTED })
        assertEquals(2, HarnessControl.wireGuardConnects)
        assertEquals(0, HarnessControl.hostStarts)
    }

    @Test fun android9NeverArms() {
        android.os.Build.VERSION.SDK_INT = 28
        SharedVpnHost.flags = null to null
        signIn()
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        eventually("connected delivered") { sink.events.contains(WIREGUARD_CONNECTED) }
        Thread.sleep(2_500)
        assertFalse(HarnessControl.sentinel.toString(), HarnessControl.sentinel.contains(true))
    }

    @Test fun aVpnOfAnotherProfileDoesNotBlockTheRestore() {
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        processDeath()
        ConnectivityManager.vpn = Network()
        ConnectivityManager.vpnCoversApp = false
        SharedVpnHost.flags = true to false
        processRestart()
        eventually("restored", seconds = 10) { sink.events.contains(WIREGUARD_CONNECTED) }
        assertEquals(1, HarnessControl.hostStarts)
    }

    @Test fun aPermanentVpnMovedToAnotherAppIsNotTakenOverWhereAndroidSaysSo() {
        // Android 10 and 11 say so (always_on_vpn_app); Android 12+ refuse that read.
        android.os.Build.VERSION.SDK_INT = 30
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        processDeath()
        android.provider.Settings.Secure.readable = true
        android.provider.Settings.Secure.alwaysOnVpnApp = "com.example.othervpn"
        VpnService.reset()
        processRestart()
        settleSystemJob()
        assertEquals(0, VpnService.prepareCalls.get())
        assertEquals(0, HarnessControl.hostStarts)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        assertTrue(settledEvents().toString(), settledEvents().isEmpty())
        android.provider.Settings.Secure.alwaysOnVpnApp = context.packageName
        SharedVpnHost.flags = true to false
        processRestart()
        eventually("restored", seconds = 10) { sink.events.contains(WIREGUARD_CONNECTED) }
        assertEquals(1, HarnessControl.hostStarts)
    }

    @Test fun androidStartDuringTheRestartReservationRestoresOnce() {
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        processDeath()
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        processRestart()
        Thread.sleep(500) // the read-only checks passed; the restart waits for a network
        val identity = Gate("restart identity").also { HarnessControl.identityGate = it }
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        identity.awaitReached() // inside the reservation step, which checks everything again, holding the tunnel mutex
        systemStart()
        identity.open()
        eventually("restored", seconds = 10) { sink.events.contains(WIREGUARD_CONNECTED) }
        settleSystemJob()
        assertEquals(settledEvents().toString(), 1, settledEvents().count { it == WIREGUARD_CONNECTED })
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        // Only the host started for the wait, which Android's start received.
        assertEquals(1, HarnessControl.hostStarts)
        assertEquals(0, HarnessControl.hostStops)
    }

    // Campaign vm31i (Android 11 VM, release build: 10 crashes in 40 cold starts): a proxy
    // update left the process-wide ConnectivityManager on package android. The bridge is built
    // in Application.onCreate, and no decision may wait for a network the process cannot observe.
    @Test fun systemPackageManagerStillBuildsTheBridgeAndKeepsWireGuardConnected() {
        poisonedProcessDeath()
        signIn()
        storeTileProfile()
        val tile = bridge.quickTileSnapshot()
        assertEquals(VpnStatus.IDLE, tile.state.status)
        assertTrue(tile.canConnect)
        assertEquals("idle", (call("getState").await().value as Map<*, *>)["status"])
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        Thread.sleep(2_500) // past two runs of the 1 Hz recovery observer
        val events = settledEvents()
        assertFalse(events.toString(), events.any { it.endsWith("/wireguard_waiting_network") })
        assertEquals(events.toString(), WIREGUARD_CONNECTED, events.last())
        assertEquals("connected", (call("getState").await().value as Map<*, *>)["status"])
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileSnapshot().state.status)
        assertNull(call("disconnect").await().error)
        assertEquals(VpnStatus.IDLE, bridge.quickTileState().status)
    }

    @Test fun processRestartIntoASystemPackageManagerRestoresThePermanentVpn() {
        android.os.Build.VERSION.SDK_INT = 30
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        poisonedProcessDeath()
        // Android 11 still lets the app read which app is the permanent VPN.
        android.provider.Settings.Secure.readable = true
        android.provider.Settings.Secure.alwaysOnVpnApp = context.packageName
        SharedVpnHost.flags = true to false
        processRestart()
        eventually("restored", seconds = 10) { sink.events.contains(WIREGUARD_CONNECTED) }
        settleSystemJob()
        assertEquals(1, HarnessControl.hostStarts)
        assertEquals(2, HarnessControl.wireGuardConnects)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        Thread.sleep(1_500) // past the 1 Hz recovery observer
        assertFalse(settledEvents().toString(), settledEvents().any { it.endsWith("/wireguard_waiting_network") })
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
    }

    @Test fun systemPackageManagerStillRefusesAnotherAppsVpnAtRestart() {
        android.os.Build.VERSION.SDK_INT = 30
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        poisonedProcessDeath()
        // Capabilities throw here; the legacy type of the default network still names the VPN.
        // Settings stay unreadable, so only that network check can refuse.
        ConnectivityManager.vpn = Network()
        VpnService.reset()
        processRestart()
        settleSystemJob()
        assertEquals(0, VpnService.prepareCalls.get())
        assertEquals(0, HarnessControl.hostStarts)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        assertTrue(settledEvents().toString(), settledEvents().isEmpty())
        // A VPN of another profile does not carry this app: its default network is physical again.
        ConnectivityManager.vpnCoversApp = false
        SharedVpnHost.flags = true to false
        processRestart()
        eventually("restored", seconds = 10) { sink.events.contains(WIREGUARD_CONNECTED) }
        assertEquals(1, HarnessControl.hostStarts)
    }

    // Campaign vm31j (Android 11 VM: OpenVPN downloads timed out on Wi-Fi loss and return, Core
    // noticing only at its keepalive). Without the callback, the default physical network read with
    // no package check shows the loss: when its network vanishes, it is followed within a look as
    // onLost would be, by a reconnect that leaves the failure retry unused, each time.
    @Test fun systemPackageManagerFollowsEachVanishedPhysicalNetwork() {
        poisonedProcessDeath()
        ConnectivityManager.physicalNetworks += ConnectivityManager.cellular
        connectOpenVpn()
        awaitNetworkLook()
        val departures = listOf<() -> Unit>(
            // Wi-Fi lost: the cellular network remains, as the default.
            { ConnectivityManager.change { physicalNetworks -= physical; defaultNetwork = cellular } },
            // The cellular network is lost in turn, a new Wi-Fi network taking its place in one change.
            { val wifi = Network(); ConnectivityManager.change { physicalNetworks.replaceAll { wifi }; defaultNetwork = wifi } },
        )
        for ((index, departure) in departures.withIndex()) {
            val cycle = index + 1
            departure()
            eventually("loss $cycle signalled", seconds = 3) { HarnessControl.openVpnNetworkLosses == cycle }
            eventually("reconnect $cycle") { sink.events.count { it == OPENVPN_CONNECTED } == cycle + 1 }
            assertFalse("loss $cycle consumed the failure retry", registry().snapshot()!!.recoveryConsumed)
        }
        val events = settledEvents()
        assertFalse(events.toString(), events.any { it.endsWith("/openvpn_recovery_exhausted") })
        assertEquals(events.toString(), listOf(OPENVPN_CONNECTED, RECONNECTING, OPENVPN_CONNECTED, RECONNECTING, OPENVPN_CONNECTED),
            events.filter { it == OPENVPN_CONNECTED || it == RECONNECTING })
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
        assertEquals(2, HarnessControl.openVpnReconnects)
        assertEquals(listOf("start(reconnecting=false)", "start(reconnecting=true)", "start(reconnecting=true)"),
            HarnessControl.openVpnService.toList())
    }

    // Campaign vm31k (Android 11 VM: downloads timed out once the Wi-Fi returned). The returning
    // Wi-Fi becomes the default while the cellular network stays listed: it lingers, then runs in the
    // background where Core's traffic stops (the callback's onLost, about 30 s later). That change of
    // the default is the loss, followed within a look by a reconnect that keeps the failure retry;
    // the lingering network's later teardown is no second loss.
    @Test fun systemPackageManagerFollowsTheWiFiReturnOverALingeringCellularNetwork() {
        poisonedProcessDeath()
        listNetworks(ConnectivityManager.cellular)
        connectOpenVpn()
        awaitNetworkLook()
        val wifi = Network()
        ConnectivityManager.change { physicalNetworks += wifi; defaultNetwork = wifi }
        eventually("loss signalled", seconds = 3) { HarnessControl.openVpnNetworkLosses == 1 }
        eventually("reconnect") { sink.events.count { it == OPENVPN_CONNECTED } == 2 }
        assertFalse("the loss consumed the failure retry", registry().snapshot()!!.recoveryConsumed)
        ConnectivityManager.physicalNetworks -= ConnectivityManager.cellular
        awaitNetworkLook(3) // one began without it; the next began after that one's signal, if any
        val events = settledEvents()
        assertEquals(events.toString(), listOf(OPENVPN_CONNECTED, RECONNECTING, OPENVPN_CONNECTED),
            events.filter { it == OPENVPN_CONNECTED || it == RECONNECTING })
        assertEquals(1, HarnessControl.openVpnNetworkLosses)
        assertEquals(1, HarnessControl.openVpnReconnects)
        assertEquals(listOf("start(reconnecting=false)", "start(reconnecting=true)"), HarnessControl.openVpnService.toList())
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
    }

    // VoLTE (Android 11): an IMS network of the cellular type, with its own APN, stays listed beside
    // the cellular data network. That data network replaced by a new one of the same APN (mobile data
    // off and on, data stall recovery: a gap shorter than the poll's second goes unseen) is a loss,
    // which the IMS network never hides, followed within a look by a reconnect that keeps the failure
    // retry.
    @Test fun systemPackageManagerFollowsTheCellularDataNetworkReplacedBesideAnImsNetwork() {
        poisonedProcessDeath()
        listNetworks(ConnectivityManager.cellular, CellularNetwork("ims"))
        connectOpenVpn()
        awaitNetworkLook()
        val replacement = CellularNetwork()
        ConnectivityManager.change { physicalNetworks -= cellular; physicalNetworks += replacement; defaultNetwork = replacement }
        eventually("loss signalled", seconds = 3) { HarnessControl.openVpnNetworkLosses == 1 }
        eventually("reconnect") { sink.events.count { it == OPENVPN_CONNECTED } == 2 }
        assertFalse("the loss consumed the failure retry", registry().snapshot()!!.recoveryConsumed)
        awaitNetworkLook(3) // the replacement stays the default, the IMS network listed beside it
        assertFollowedNetworkLosses(1)
    }

    // Dual SIM (Android 11): mobile data moves to the other SIM, whose cellular network has another
    // APN. It comes up behind the default, then becomes the default while the first SIM's network
    // stays listed, lingering: that change of the default is the loss; the lingering network's later
    // teardown is no second loss.
    @Test fun systemPackageManagerFollowsMobileDataMovingToTheOtherSim() {
        poisonedProcessDeath()
        val first = CellularNetwork("a")
        val second = CellularNetwork("b")
        listNetworks(first)
        connectOpenVpn()
        ConnectivityManager.physicalNetworks += second
        awaitNetworkLook(2) // one began with it listed behind the default
        assertEquals("a network listed behind the default was a loss", 0, HarnessControl.openVpnNetworkLosses)
        ConnectivityManager.defaultNetwork = second
        eventually("loss signalled", seconds = 3) { HarnessControl.openVpnNetworkLosses == 1 }
        eventually("reconnect") { sink.events.count { it == OPENVPN_CONNECTED } == 2 }
        assertFalse("the loss consumed the failure retry", registry().snapshot()!!.recoveryConsumed)
        ConnectivityManager.physicalNetworks -= first
        awaitNetworkLook(3) // one began without it; the next began after that one's signal, if any
        assertFollowedNetworkLosses(1)
    }

    // Dual SIM (Android 11): the default cellular data network is SUSPENDED (out of data service, a
    // call without concurrent voice and data), its APN kept, while the other SIM's IMS network stays
    // connected beside it. Still the default, it is no loss, and the IMS network never stands in for
    // it: its teardown, leaving no default network for a moment, is the one loss; the reconnect waits
    // for the new data network that becomes the default.
    @Test fun systemPackageManagerFollowsASuspendedDefaultNetworkUntilItsTeardown() {
        poisonedProcessDeath()
        val data = CellularNetwork()
        listNetworks(data, CellularNetwork("ims"))
        connectOpenVpn()
        awaitNetworkLook()
        ConnectivityManager.states[data] = NetworkInfo.DetailedState.SUSPENDED
        awaitNetworkLook(3) // one began with it suspended; the next began after that one's signal, if any
        assertEquals("a suspended default network was a loss", 0, HarnessControl.openVpnNetworkLosses)
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        ConnectivityManager.change { physicalNetworks -= data; states -= data; defaultNetwork = null }
        eventually("loss signalled", seconds = 3) { HarnessControl.openVpnNetworkLosses == 1 }
        val next = CellularNetwork()
        ConnectivityManager.change { physicalNetworks += next; defaultNetwork = next }
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("reconnect") { sink.events.count { it == OPENVPN_CONNECTED } == 2 }
        awaitNetworkLook(3) // the new default stays, the IMS network listed beside it
        assertFollowedNetworkLosses(1)
    }

    // Data Saver or a power restriction (Android 11): the default network reads BLOCKED for this app,
    // which clears its APN in both readings, then connected again. It never left: no loss, no reconnect.
    @Test fun systemPackageManagerKeepsTheDefaultNetworkWhileItIsBlockedForThisApp() {
        poisonedProcessDeath()
        listNetworks(ConnectivityManager.cellular)
        connectOpenVpn()
        awaitNetworkLook()
        ConnectivityManager.states[ConnectivityManager.cellular] = NetworkInfo.DetailedState.BLOCKED
        awaitNetworkLook(2) // one began with it blocked
        ConnectivityManager.states -= ConnectivityManager.cellular
        awaitNetworkLook(3) // one began with it connected again; the next began after that one's signal, if any
        assertFollowedNetworkLosses(0)
    }

    // Same APN, make before break (Android 11): a new data network of the default's APN comes up,
    // connected, behind it, then becomes the default while the old one stays listed. Core's traffic
    // stays on the network it was followed on: the move of the default is no loss, the old network's
    // departure is the one loss.
    @Test fun systemPackageManagerFollowsTheOldNetworkUntilItLeavesAfterASameApnReplacement() {
        poisonedProcessDeath()
        val old = CellularNetwork()
        val replacement = CellularNetwork()
        listNetworks(old)
        connectOpenVpn()
        awaitNetworkLook()
        ConnectivityManager.physicalNetworks += replacement
        awaitNetworkLook(2) // one began with it listed behind the default
        ConnectivityManager.defaultNetwork = replacement
        awaitNetworkLook(3) // one began with it as the default; the next began after that one's signal, if any
        assertEquals("a replacement of the same APN was a loss while the old network stayed", 0,
            HarnessControl.openVpnNetworkLosses)
        ConnectivityManager.physicalNetworks -= old
        eventually("loss signalled", seconds = 3) { HarnessControl.openVpnNetworkLosses == 1 }
        eventually("reconnect") { sink.events.count { it == OPENVPN_CONNECTED } == 2 }
        assertFalse("the loss consumed the failure retry", registry().snapshot()!!.recoveryConsumed)
        awaitNetworkLook(3) // the replacement stays the default
        assertFollowedNetworkLosses(1)
    }

    // Wi-Fi only: the Wi-Fi network is lost, leaving no default network for a moment, then a new
    // Wi-Fi network is listed while it obtains its address, then becomes the default. The departure is
    // the one loss: the reconnect waits for a network, and the new default is no second loss.
    @Test fun systemPackageManagerFollowsAWiFiNetworkLostThenReplaced() {
        poisonedProcessDeath()
        connectOpenVpn()
        awaitNetworkLook()
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        ConnectivityManager.change { physicalNetworks -= physical; defaultNetwork = null }
        eventually("loss signalled", seconds = 3) { HarnessControl.openVpnNetworkLosses == 1 }
        val wifi = Network()
        ConnectivityManager.change { states[wifi] = NetworkInfo.DetailedState.CONNECTING; physicalNetworks += wifi }
        awaitNetworkLook(2) // one began with it listed, still without an address
        ConnectivityManager.change { states -= wifi; defaultNetwork = wifi }
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("reconnect") { sink.events.count { it == OPENVPN_CONNECTED } == 2 }
        awaitNetworkLook(3) // the new default stays
        assertFollowedNetworkLosses(1)
    }

    // Only a connected (or suspended) network stands for the default: a Wi-Fi network listed behind the
    // default Wi-Fi while it still obtains its address, with its type and extra information, does not
    // hide the default's departure when it takes its place, connected, in one change.
    @Test fun systemPackageManagerFollowsTheDefaultReplacedByANetworkThatWasStillConnecting() {
        poisonedProcessDeath()
        val next = Network()
        ConnectivityManager.change { states[next] = NetworkInfo.DetailedState.CONNECTING; physicalNetworks += next }
        connectOpenVpn()
        awaitNetworkLook()
        ConnectivityManager.change { physicalNetworks -= physical; states -= next; defaultNetwork = next }
        eventually("loss signalled", seconds = 3) { HarnessControl.openVpnNetworkLosses == 1 }
        eventually("reconnect") { sink.events.count { it == OPENVPN_CONNECTED } == 2 }
        awaitNetworkLook(3) // the new default stays
        assertFollowedNetworkLosses(1)
    }

    // Only the default physical network carries Core's traffic, as only it reaches the callback's
    // request: a network listed behind it (an IMS or MMS network of its type, with its own APN, a
    // Wi-Fi still without an address) comes and goes with no loss and no reconnect.
    @Test fun systemPackageManagerIgnoresNetworksListedBehindTheDefault() {
        poisonedProcessDeath()
        listNetworks(ConnectivityManager.cellular)
        connectOpenVpn()
        val connecting = Network().also { ConnectivityManager.states[it] = NetworkInfo.DetailedState.CONNECTING }
        for (behind in listOf(CellularNetwork("ims"), CellularNetwork("mms"), connecting)) {
            ConnectivityManager.physicalNetworks += behind
            awaitNetworkLook(2) // one began with it listed
            ConnectivityManager.physicalNetworks -= behind
            awaitNetworkLook(3) // one began without it; the next began after that one's signal, if any
        }
        val events = settledEvents()
        assertEquals(events.toString(), listOf(OPENVPN_CONNECTED), events.filter { it == OPENVPN_CONNECTED || it == RECONNECTING })
        assertEquals(0, HarnessControl.openVpnNetworkLosses)
        assertEquals(0, HarnessControl.openVpnReconnects)
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
    }

    // A server failing after its handshake interrupts while the default network stays listed (one
    // listed behind it that came and went is no loss, even for the interruption's own look): as with
    // the callback, one failure retry; a later interruption keeps the TUN and waits longer for its
    // restart (no network change is reported without the callback), until the user stops it.
    @Test fun systemPackageManagerKeepsTheSingleRetryForCoreInterruptions() {
        poisonedProcessDeath()
        connectOpenVpn()
        ConnectivityManager.physicalNetworks += ConnectivityManager.cellular
        awaitNetworkLook(2) // one began with it listed; the next look is a second away
        ConnectivityManager.physicalNetworks -= ConnectivityManager.cellular
        engine().coreReconnectRequired()
        eventually("failure retry") { sink.events.count { it == OPENVPN_CONNECTED } == 2 }
        assertTrue("the interruption was followed as a network change", registry().snapshot()!!.recoveryConsumed)
        engine().coreReconnectRequired()
        eventually("repeated interruption published") { settledEvents().last() == RECONNECTING }
        Thread.sleep(2_500) // past the 2 s of the single retry, and two looks of the poll
        assertEquals(1, HarnessControl.openVpnReconnects)
        assertFalse("the TUN hold was released", "stop" in HarnessControl.openVpnService)
        assertNull(call("disconnect").await().error)
        assertEquals("stop", HarnessControl.openVpnService.lastOrNull())
        val events = settledEvents()
        assertEquals(events.toString(), "idle/null/null", events.last())
        assertFalse(events.toString(), events.any { it.endsWith("/openvpn_recovery_exhausted") })
        assertEquals(1, HarnessControl.openVpnReconnects)
        assertEquals(0, HarnessControl.openVpnNetworkLosses)
    }

    // Core can notice the loss before the poll's next look: a default network that vanished since
    // the previous look still makes that interruption the network change, counted once.
    @Test fun systemPackageManagerTakesACoreInterruptionAfterAVanishedNetworkAsANetworkChange() {
        poisonedProcessDeath()
        ConnectivityManager.physicalNetworks += ConnectivityManager.cellular
        connectOpenVpn()
        awaitNetworkLook() // the next look is a second away
        ConnectivityManager.change { physicalNetworks -= physical; defaultNetwork = cellular }
        engine().coreReconnectRequired()
        eventually("network reconnect") { sink.events.count { it == OPENVPN_CONNECTED } == 2 }
        assertFalse("the interruption consumed the failure retry", registry().snapshot()!!.recoveryConsumed)
        awaitNetworkLook(3) // past the poll's next looks, which must not follow the same loss again
        val events = settledEvents()
        assertEquals(events.toString(), listOf(OPENVPN_CONNECTED, RECONNECTING, OPENVPN_CONNECTED),
            events.filter { it == OPENVPN_CONNECTED || it == RECONNECTING })
        assertEquals(1, HarnessControl.openVpnReconnects)
        assertEquals("the poll signalled the loss before Core", 0, HarnessControl.openVpnNetworkLosses)
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
    }

    // Explicit state machines (12/11), consent request. The activity is destroyed while Android's
    // consent dialog is shown (a relaunch, "don't keep activities"): its answer reaches nobody.
    // The bridge kept AUTHORIZING: the next activity showed a request still open, and the tile
    // stayed unavailable, until another command published.
    @Test fun aConsentRequestLostWithItsActivityDoesNotStayAuthorizing() {
        signIn()
        val request = askConsent()
        assertEquals(VpnStatus.AUTHORIZING, bridge.quickTileState().status)
        HarnessMain.run { bridge.detachFromActivity(activity) }
        assertEquals("activity_destroyed", request.await().error)
        assertEquals(VpnStatus.IDLE, bridge.quickTileState().status)
        // The next activity reads that state; the late answer of the lost dialog changes nothing.
        HarnessMain.run { AndroidVpnBridge.obtain(context, object : Activity() {}, object : BinaryMessenger {}) }
        assertEquals("idle", (call("getState").await().value as Map<*, *>)["status"])
        answerConsent(Activity.RESULT_OK)
        HarnessMain.drain()
        assertEquals(VpnStatus.IDLE, bridge.quickTileState().status)
        // The replacement can also attach before the activity it replaces is destroyed (another
        // app cleared the task): that activity's detach, no longer current, then did nothing. Its
        // request stayed open and every later consent failed with permission_request_in_progress.
        HarnessMain.run { AndroidVpnBridge.obtain(context, activity, object : BinaryMessenger {}) }
        val replaced = askConsent(dialogs = 2)
        val replacement = object : Activity() {}
        HarnessMain.run { AndroidVpnBridge.obtain(context, replacement, object : BinaryMessenger {}) }
        assertEquals("activity_destroyed", replaced.await().error)
        assertEquals(VpnStatus.IDLE, bridge.quickTileState().status)
        HarnessMain.run { bridge.detachFromActivity(activity) }
        val next = call("requestVpnPermission", mapOf("disclosure_accepted" to true))
        eventually("consent asked by the replacement") {
            replacement.startedActivities.count { it.action == "android.net.vpn.CONSENT" } == 1
        }
        assertTrue("the next consent must wait for its dialog", next.pending)
        assertEquals(2, activity.startedActivities.count { it.action == "android.net.vpn.CONSENT" })
    }

    // Same request, answered, but the consent cannot be stored: the answer carries the failure
    // and no state followed AUTHORIZING.
    @Test fun aConsentThatCannotBeStoredDoesNotStayAuthorizing() {
        signIn()
        val request = askConsent()
        VpnService.consentIntent = null
        HarnessControl.writeFailure = "secure_storage_write_failed"
        answerConsent(Activity.RESULT_OK)
        assertEquals("secure_storage_write_failed", request.await().error)
        assertEquals(VpnStatus.IDLE, bridge.quickTileState().status)
        val events = settledEvents()
        assertEquals(events.toString(), listOf("authorizing/null/null", "idle/null/null"), events.takeLast(2))
    }

    // The session ends while the dialog is shown: the end publishes its own states, and the late
    // answer, refused, publishes nothing over them.
    @Test fun aConsentAnsweredAfterTheSessionEndedPublishesNothing() {
        signIn()
        val request = askConsent()
        assertNotNull(call("storageClearSession", mapOf("reason" to "voluntary")).await().value)
        val ended = settledEvents()
        assertEquals(ended.toString(), "idle/null/null", ended.last())
        VpnService.consentIntent = null
        answerConsent(Activity.RESULT_OK)
        assertEquals("session_operation_cancelled", request.await().error)
        assertEquals(ended, settledEvents())
        assertEquals(VpnStatus.IDLE, bridge.quickTileState().status)
    }

    // PONT-2: the request first reads the stored disclosure. A stop received meanwhile was answered, then the
    // dialog appeared after it (« AUTHORIZING »), and its refusal ended in an error nobody had asked for.
    @Test fun aConsentAskedBeforeAStopIsNeverShownAfterIt() {
        for (stop in listOf("disconnect", "disconnectByUser")) {
            signIn()
            VpnService.consentIntent = Intent("android.net.vpn.CONSENT")
            val prepared = VpnService.prepareCalls.get()
            val read = Gate("disclosure read")
            HarnessControl.slotReadGate = SecureStorageKeyPolicy.preference(SecureAppPreference.VPN_DISCLOSURE_VERSION) to read
            val request = call("requestVpnPermission", mapOf("disclosure_accepted" to true))
            try {
                read.awaitReached()
                assertNull(call(stop).await().error)
            } finally { read.open() }
            assertEquals(stop, "session_operation_cancelled", request.await().error)
            assertEquals(stop, emptyList<Int>(), consentCodes())
            assertEquals("another app's VPN was revoked for nothing", prepared, VpnService.prepareCalls.get())
            assertEquals(stop, "idle/null/null", settledEvents().last())
        }
    }

    // PONT-2: the same request whose activity is replaced during that read. Its dialog appeared on the
    // next activity, whose own request then found one already in progress.
    @Test fun aConsentAskedByAnActivityIsNeverShownByTheNextOne() {
        signIn()
        VpnService.consentIntent = Intent("android.net.vpn.CONSENT")
        val read = Gate("disclosure read")
        HarnessControl.slotReadGate = SecureStorageKeyPolicy.preference(SecureAppPreference.VPN_DISCLOSURE_VERSION) to read
        val replacement = object : Activity() {}
        val request = call("requestVpnPermission", mapOf("disclosure_accepted" to true))
        try {
            read.awaitReached()
            HarnessMain.run {
                bridge.detachFromActivity(activity)
                AndroidVpnBridge.obtain(context, replacement, object : BinaryMessenger {})
            }
        } finally { read.open() }
        assertEquals("activity_destroyed", request.await().error)
        assertEquals(emptyList<Int>(), consentCodes() + consentCodes(replacement))
        assertEquals(VpnStatus.IDLE, bridge.quickTileState().status)
        val own = call("requestVpnPermission", mapOf("disclosure_accepted" to true))
        eventually("its own consent") { consentCodes(replacement).size == 1 }
        VpnService.consentIntent = null
        answerConsent(Activity.RESULT_OK, consentCodes(replacement).single())
        assertEquals(true, own.await().value)
    }

    // PONT-2: an activity replaced but not yet destroyed still hands over the answer of its dialog. It
    // ended the request of the next activity, whose real answer then reached nobody.
    @Test fun aConsentAnswerOnlyEndsTheRequestItAnswers() {
        signIn()
        val first = askConsent()
        val replacement = object : Activity() {}
        HarnessMain.run { AndroidVpnBridge.obtain(context, replacement, object : BinaryMessenger {}) }
        assertEquals("activity_destroyed", first.await().error)
        val second = call("requestVpnPermission", mapOf("disclosure_accepted" to true))
        eventually("second consent") { consentCodes(replacement).size == 1 }
        answerConsent(Activity.RESULT_CANCELED)
        HarnessMain.drain()
        Thread.sleep(200)
        assertTrue("the first dialog answered the second request", second.pending)
        assertEquals(VpnStatus.AUTHORIZING, bridge.quickTileState().status)
        VpnService.consentIntent = null
        answerConsent(Activity.RESULT_OK, consentCodes(replacement).single())
        assertEquals(true, second.await().value)
        assertEquals(VpnStatus.IDLE, bridge.quickTileState().status)
    }

    // PONT-2: the stop comes while the dialog is shown, then while its acceptance is stored. The request ends
    // with the stop: what the user then answers publishes nothing, and does not hold up the next request.
    @Test fun aStopWithdrawsTheConsentAskedBeforeIt() {
        signIn()
        val shown = askConsent()
        assertNull(call("disconnect").await().error)
        assertEquals("session_operation_cancelled", shown.await().error)
        assertEquals("idle/null/null", settledEvents().last())
        val abandoned = consentCodes().single()
        val next = askConsent(dialogs = 2)
        answerConsent(Activity.RESULT_CANCELED, abandoned)
        HarnessMain.drain()
        Thread.sleep(200)
        assertTrue("the withdrawn dialog answered the next request", next.pending)

        VpnService.consentIntent = null
        ContextCompat.granted = false
        val write = Gate("disclosure write")
        HarnessControl.slotWriteGate = SecureStorageKeyPolicy.preference(SecureAppPreference.VPN_DISCLOSURE_VERSION) to write
        try {
            answerConsent(Activity.RESULT_OK)
            write.awaitReached()
            assertNull(call("disconnect").await().error)
        } finally { write.open() }
        assertEquals("session_operation_cancelled", next.await().error)
        assertEquals("idle/null/null", settledEvents().last())
        assertEquals("a withdrawn request asked for notifications", emptyList<Int>(), activity.permissionRequests.toList())
    }

    // PONT-2, over an engine kept after a stop that was not confirmed: the stop that withdraws the request
    // publishes its own states, not that engine's old error first. Refused before it began, it leaves that error.
    @Test fun aStopThatWithdrawsAConsentOverARetainedEnginePublishesOnlyItsOwnStates() {
        retainedEngineAfterStopTimeout()
        val asked = askConsent()
        HarnessControl.writeFailure = "secure_storage_write_failed"
        assertNotNull(call("disconnect").await().error)
        assertEquals("session_operation_cancelled", asked.await().error)
        assertEquals("error/wireguard/wireguard_stop_timeout", published())
        HarnessControl.writeFailure = null
        val again = askConsent(dialogs = 2)
        val before = settledEvents().size
        assertEquals("wireguard_stop_timeout", call("disconnect").await().error)
        assertEquals("session_operation_cancelled", again.await().error)
        assertEquals("disconnecting/wireguard/null", settledEvents()[before])
        assertEquals("error/wireguard/wireguard_stop_timeout", published())
    }

    // An engine kept after a stop that was not confirmed, and Android's consent lost meanwhile.
    // Granted, the request publishes nothing (IDLE would deny the engine): AUTHORIZING is left to
    // the command Dart sends next, here a stop that times out again. That engine's old error
    // published first would reach Dart in the middle of that command as a new failure.
    // Abandoned, the request leaves that engine's error published again.
    @Test fun aConsentRequestOverARetainedEngineLeavesItsStopErrorPublished() {
        retainedEngineAfterStopTimeout()
        val granted = askConsent()
        assertEquals(VpnStatus.AUTHORIZING, bridge.quickTileState().status)
        VpnService.consentIntent = null
        answerConsent(Activity.RESULT_OK)
        assertEquals(true, granted.await().value)
        assertEquals("authorizing/null/null", published())
        assertEquals("wireguard_stop_timeout", call("disconnect").await().error)
        assertEquals("error/wireguard/wireguard_stop_timeout", published())
        val abandoned = askConsent(dialogs = 2)
        assertEquals(VpnStatus.AUTHORIZING, bridge.quickTileState().status)
        HarnessMain.run { bridge.detachFromActivity(activity) }
        assertEquals("activity_destroyed", abandoned.await().error)
        assertEquals("error/wireguard/wireguard_stop_timeout", published())
    }

    // OpenVPN freeze (13/11 campaign, V3). The user's stop timed out on an engine that could not
    // end; the command reported openvpn_stop_timeout. That stopped session's failure arrived next
    // and started a recovery: two more stops, and a cause that replaced the reported one ("none
    // left after openvpn_operation_timeout", then "failed with openvpn_stop_timeout").
    @Test fun aFailureOfTheSessionTheUserStoppedStartsNoRecovery() {
        connectOpenVpn()
        HarnessControl.openVpnStopResult = false
        assertEquals("openvpn_stop_timeout", call("disconnect").await().error)
        Thread.sleep(1_000) // the late failure (100 ms) and whatever it would start
        val events = settledEvents()
        assertEquals(1, HarnessControl.openVpnStops)
        assertEquals("error/openvpn/openvpn_stop_timeout", published())
        assertFalse(events.toString(), events.contains(RECONNECTING))
    }

    // Explicit state machines (12/11), notification permission. The system dialog goes with its
    // activity (the task removed while it is shown): no answer ever comes, and the request stayed
    // pending for the life of the process, so the permission was never asked again.
    @Test fun aNotificationRequestLostWithItsActivityIsAskedAgain() {
        signIn()
        ContextCompat.granted = false
        assertEquals(true, call("requestVpnPermission").await().value)
        eventually("notification permission requested") { activity.permissionRequests.size == 1 }
        // While its dialog is shown, a second consent opens no second dialog.
        assertEquals(true, call("requestVpnPermission").await().value)
        HarnessMain.drain()
        assertEquals(1, activity.permissionRequests.size)
        HarnessMain.run { bridge.detachFromActivity(activity) }
        val next = object : Activity() {}
        HarnessMain.run { AndroidVpnBridge.obtain(context, next, object : BinaryMessenger {}) }
        assertEquals(true, call("requestVpnPermission").await().value)
        eventually("asked again by the next activity") { next.permissionRequests.size == 1 }
        assertEquals(1, activity.permissionRequests.size)
    }

    // PONT-3: the state said that the stop was not confirmed, and the notification « Déconnexion… » for good.
    @Test fun theNotificationSaysAWireGuardStopWasNotConfirmed() = unconfirmedStopNotification("WireGuard")
    @Test fun theNotificationSaysAnAmneziaStopWasNotConfirmed() = unconfirmedStopNotification("AmneziaWG")
    @Test fun theNotificationSaysAnOpenVpnStopWasNotConfirmed() = unconfirmedStopNotification("OpenVPN")

    private fun unconfirmedStopNotification(label: String) {
        deviceWithoutAPermanentVpn()
        when (label) {
            "WireGuard" -> { signIn(); assertNull(call("connectWireGuard", wireGuardArguments()).await().error) }
            "AmneziaWG" -> connectAmnezia()
            else -> connectOpenVpn()
        }
        assertConnectedWithoutAPermanentVpn()
        val code = if (label == "OpenVPN") "openvpn_stop_timeout" else "wireguard_stop_timeout"
        HarnessControl.openVpnStopResult = false
        HarnessControl.wireGuardStopResult = false
        repeat(2) { // The next stop tries again, and says as much.
            assertEquals(code, call("disconnectByUser").await().error)
            HarnessMain.drain()
            assertEquals(code, bridge.quickTileState().messageCode)
            assertEquals(listOf("string#1 / string#14[$label]", "string#1 / string#15[$label]"),
                HarnessControl.shownNotifications.takeLast(2))
        }
        HarnessControl.openVpnStopResult = true
        HarnessControl.wireGuardStopResult = true
        assertNull(call("disconnectByUser").await().error)
        assertEquals(VpnStatus.IDLE, bridge.quickTileState().status)
        assertFalse(HarnessControl.shownNotifications.last(), HarnessControl.shownNotifications.last().contains("[$label]"))
    }

    // The same for a tunnel whose engine went down by itself: the notification went on saying « Connecté ».
    @Test fun aTunnelDownWhoseStopIsNotConfirmedNoLongerShowsAConnection() {
        signIn()
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        assertEquals("string#1 / string#12[WireGuard]", HarnessControl.shownNotifications.last())
        HarnessControl.wireGuardStopResult = false
        WireGuardController.current!!.tunnelWentDown()
        eventually("the unconfirmed stop") { published() == "error/wireguard/wireguard_stop_timeout" }
        eventually("the interruption shown") {
            HarnessControl.shownNotifications.last() == "string#1 / string#15[WireGuard]"
        }
        HarnessControl.wireGuardStopResult = true
        assertNull(call("disconnect").await().error)
    }

    // Explicit state machines (12/11), resume record. A resume write fails while the tunnel stays
    // up (the bridge then shows that failure instead of the record); the tunnel later ends on its
    // own and the record is blocked with that cause. The bridge kept showing the storage failure.
    @Test fun anUnexpectedTunnelEndAfterAFailedResumeWriteShowsItsCause() {
        signIn()
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        HarnessControl.writeFailure = "secure_storage_write_failed"
        // Another device is about to be stored: its preparation invalidates the record, and fails.
        assertEquals("secure_storage_write_failed",
            call("storageWriteCurrentDevice", mapOf("account_id" to ACCOUNT, "device_id" to "device-2")).await().error)
        HarnessControl.writeFailure = null
        assertEquals("blocked" to "secure_storage_write_failed", shownResume())
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
        WireGuardController.current!!.tunnelWentDown()
        eventually("interruption published") { published() == "error/wireguard/tunnel_disconnected" }
        val record = registry().snapshot()!!
        assertEquals(SystemVpnResumeStatus.BLOCKED, record.status)
        assertEquals("tunnel_disconnected", record.errorCode)
        assertEquals("blocked" to "tunnel_disconnected", shownResume())
    }

    // Process-restart arming. The purge of a session end deletes the resume record, but only the
    // record's own writes updated the arming: when the tombstone before the purge could not be
    // written (a Keystore that cannot encrypt still deletes), the restart was armed again as
    // soon as the command had answered, with no record left to restore.
    @Test fun aSessionEndDisarmsTheRestartEvenWhenItsTombstoneWasNotWritten() {
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        HarnessControl.writeFailure = "secure_storage_write_failed"
        val end = call("storageClearSession", mapOf("reason" to "voluntary")).await().value as Map<*, *>
        HarnessControl.writeFailure = null
        assertEquals(true, end["tunnel_stopped"])
        assertEquals(true, end["session_cleared"])
        assertNull(SecureKeystoreStore.raw(SecureStorageKeyPolicy.systemVpnResume()))
        HarnessMain.drain()
        assertEquals(HarnessControl.sentinel.toString(), false, HarnessControl.sentinel.lastOrNull())
    }

    // Renewable sessions (session-renewal contract, 14/11/2026): the native side alone converts,
    // renews and logs out, and the refresh token never reaches Flutter.
    @Test fun sessionUpgradeConvertsTheSessionAndMovesItsResumeRecord() {
        signIn()
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        val before = registry().snapshot()!!
        assertEquals(fingerprint(SESSION), before.sessionFingerprint)
        val upgraded = call("sessionUpgrade", mapOf("account_id" to ACCOUNT)).await()
        assertNull(upgraded.error)
        val result = upgraded.value as Map<*, *>
        assertEquals(setOf("state", "payload"), result.keys)
        assertEquals("renewable", result["state"])
        val payload = result["payload"] as String
        // The access slot keeps its two-key format, written as Dart writes it.
        assertEquals(payload, SecureKeystoreStore.raw(SecureStorageKeyPolicy.accountSession(ACCOUNT)))
        assertTrue(payload, Regex("""\{"access_token":"${HarnessControl.RENEWED_ACCESS}","expires_at":""" +
            """"\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.000Z"\}""").matches(payload))
        assertEquals(payload, call("storageReadSession").await().value)
        val request = HarnessControl.sessionRequests.single().split(" ")
        assertEquals(listOf("v1/auth/session/upgrade", "Bearer", "host-test-token"), request.take(3))
        assertTrue(request[3], Regex("[A-Za-z0-9_-]{43}").matches(request[3]))
        assertEquals(HarnessControl.RENEWED_REFRESH, RefreshGrant.decode(SecureKeystoreStore.raw(refreshSlot())!!)!!.token)
        assertNull(SecureKeystoreStore.raw(renewalPendingSlot()))
        // The same tunnel stays restorable, now for the new access.
        assertEquals(before.copy(sessionFingerprint = fingerprint(payload)), registry().snapshot())
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
        assertEquals(1, HarnessControl.wireGuardConnects)
        // Dart rewriting that payload changes nothing; a converted session is not converted again.
        assertNull(call("storageWriteAccountSession", mapOf("account_id" to ACCOUNT, "payload" to payload)).await().error)
        assertNotNull(SecureKeystoreStore.raw(refreshSlot()))
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        assertEquals(mapOf("state" to "renewable", "payload" to payload),
            call("sessionUpgrade", mapOf("account_id" to ACCOUNT)).await().value)
        assertEquals(1, HarnessControl.sessionRequests.size)
    }

    @Test fun sessionUpgradeUnknownToTheServerKeepsTheClassicSession() {
        signIn()
        HarnessControl.sessionResponse = { HarnessControl.sessionAnswer(404, "not_found") }
        assertEquals(mapOf("state" to "classic", "payload" to SESSION),
            call("sessionUpgrade", mapOf("account_id" to ACCOUNT)).await().value)
        assertEquals(SESSION, SecureKeystoreStore.raw(SecureStorageKeyPolicy.accountSession(ACCOUNT)))
        assertNull(SecureKeystoreStore.raw(refreshSlot()))
        assertNull(SecureKeystoreStore.raw(renewalPendingSlot()))
        // A classic session is returned as it is, without a request.
        assertEquals(mapOf("state" to "classic", "payload" to SESSION),
            call("sessionEnsureFresh", mapOf("account_id" to ACCOUNT)).await().value)
        assertEquals(1, HarnessControl.sessionRequests.size)
    }

    @Test fun sessionEnsureFreshRenewsOnlyAnAccessThatExpiresWithinFiveMinutes() {
        renewableSignIn(Duration.ofHours(1))
        val stored = SecureKeystoreStore.raw(SecureStorageKeyPolicy.accountSession(ACCOUNT))
        assertEquals(mapOf("state" to "renewable", "payload" to stored),
            call("sessionEnsureFresh", mapOf("account_id" to ACCOUNT)).await().value)
        assertTrue(HarnessControl.sessionRequests.isEmpty())
        SecureKeystoreStore.put(SecureStorageKeyPolicy.accountSession(ACCOUNT), access(Duration.ofMinutes(4)))
        val renewed = call("sessionEnsureFresh", mapOf("account_id" to ACCOUNT)).await().value as Map<*, *>
        assertEquals("renewable", renewed["state"])
        assertEquals(SecureKeystoreStore.raw(SecureStorageKeyPolicy.accountSession(ACCOUNT)), renewed["payload"])
        assertEquals(HarnessControl.RENEWED_ACCESS, AccessGrant.decode(renewed["payload"] as String)!!.token)
        assertEquals("v1/auth/session/refresh Bearer $REFRESH", HarnessControl.sessionRequests.single().substringBeforeLast(' '))
        // No TUN is held: the request follows the default route, as the Dart client's.
        assertEquals(listOf(false), HarnessControl.sessionPhysical.toList())
        assertEquals(HarnessControl.RENEWED_REFRESH, RefreshGrant.decode(SecureKeystoreStore.raw(refreshSlot())!!)!!.token)
        assertNull(SecureKeystoreStore.raw(renewalPendingSlot()))
    }

    @Test fun sessionChannelErrorsFollowTheContract() {
        renewableSignIn(Duration.ofMinutes(2))
        fun ensure() = call("sessionEnsureFresh", mapOf("account_id" to ACCOUNT)).await()
        HarnessControl.sessionResponse = { HarnessControl.sessionAnswer(400, "invalid_session_request_id") }
        assertEquals("session_renewal_invalid", ensure().error)
        assertNull(SecureKeystoreStore.raw(renewalPendingSlot()))
        HarnessControl.sessionResponse = { HarnessControl.sessionAnswer(401, "unauthorized") }
        assertEquals("session_unauthorized", ensure().error)
        assertNull(SecureKeystoreStore.raw(renewalPendingSlot()))
        SecureKeystoreStore.put(refreshSlot(), grant(Instant.now().minusSeconds(1)))
        val sent = HarnessControl.sessionRequests.size
        assertEquals("session_refresh_expired", ensure().error)
        assertEquals(sent, HarnessControl.sessionRequests.size)
        SecureKeystoreStore.put(refreshSlot(), grant())
        HarnessControl.sessionResponse = { HarnessControl.sessionAnswer(503, "server_error", retryAfter = "30") }
        val unavailable = ensure()
        assertEquals("session_renewal_unavailable", unavailable.error)
        assertEquals(mapOf("retry_after_seconds" to 30L), unavailable.details)
        val pending = SecureKeystoreStore.raw(renewalPendingSlot())
        assertNotNull("the request is kept for an identical retry", pending)
        // Within Retry-After nothing is sent; the local session is unchanged.
        val waiting = ensure()
        assertEquals("session_renewal_unavailable", waiting.error)
        assertTrue(waiting.details.toString(), ((waiting.details as Map<*, *>)["retry_after_seconds"] as Long) in 1L..30L)
        assertEquals(sent + 1, HarnessControl.sessionRequests.size)
        assertEquals(pending, SecureKeystoreStore.raw(renewalPendingSlot()))
        // An account other than the active one is refused.
        assertEquals("invalid_arguments", call("sessionEnsureFresh", mapOf("account_id" to "account-2")).await().error)
        assertEquals(sent + 1, HarnessControl.sessionRequests.size)
    }

    // Contract amendment (14/11): at startup Dart reads the stored session before /v1/me and may
    // omit account_id. The active account is then used; without one, the answer is classic.
    @Test fun renewalCallsWithoutAnAccountUseTheActiveOneOrAnswerClassic() {
        renewableSignIn(Duration.ofMinutes(4))
        val renewed = call("sessionEnsureFresh", emptyMap<String, Any?>()).await().value as Map<*, *>
        assertEquals("renewable", renewed["state"])
        assertEquals("v1/auth/session/refresh Bearer $REFRESH", HarnessControl.sessionRequests.single().substringBeforeLast(' '))
        assertEquals(renewed, call("sessionEnsureFresh").await().value)
        assertEquals(renewed, call("sessionUpgrade", mapOf("diagnostic_trace_id" to "0123456789abcdef0123456789abcdef")).await().value)
        assertEquals(1, HarnessControl.sessionRequests.size)
        assertEquals("invalid_arguments", call("sessionEnsureFresh", mapOf("account_id" to "account-2")).await().error)
        // No active account, only a pending registration: classic, its payload, no request.
        SecureKeystoreStore.remove(SecureStorageKeyPolicy.activeUser())
        SecureKeystoreStore.put(SecureStorageKeyPolicy.pendingSession(), PENDING_REGISTRATION)
        for (method in listOf("sessionEnsureFresh", "sessionUpgrade")) {
            assertEquals(method, mapOf("state" to "classic", "payload" to PENDING_REGISTRATION),
                call(method, emptyMap<String, Any?>()).await().value)
        }
        // Without an account and without the access Dart holds, nothing to present: Dart keeps its own logout.
        assertEquals(mapOf("logout" to "unsent"), call("sessionLogout", emptyMap<String, Any?>()).await().value)
        assertNull(SecureKeystoreStore.raw(SecureStorageKeyPolicy.sessionLogoutPending()))
        SecureKeystoreStore.remove(SecureStorageKeyPolicy.pendingSession())
        assertEquals(mapOf("state" to "classic", "payload" to null), call("sessionEnsureFresh").await().value)
        // A named account must be the active one.
        assertEquals("invalid_arguments", call("sessionEnsureFresh", mapOf("account_id" to ACCOUNT)).await().error)
        Thread.sleep(100)
        assertEquals(1, HarnessControl.sessionRequests.size)
    }

    @Test fun aPendingRenewalIsResumedIdenticallyAfterAProcessDeath() {
        renewableSignIn(Duration.ofHours(-2))
        SecureKeystoreStore.put(renewalPendingSlot(), PendingRenewal(SessionRenewalContract.REFRESH, REFRESH, REQUEST_ID).encode())
        processDeath()
        val renewed = call("sessionEnsureFresh", mapOf("account_id" to ACCOUNT)).await().value as Map<*, *>
        assertEquals("renewable", renewed["state"])
        assertEquals(listOf("v1/auth/session/refresh Bearer $REFRESH $REQUEST_ID"), HarnessControl.sessionRequests.toList())
        assertNull(SecureKeystoreStore.raw(renewalPendingSlot()))
        assertEquals(renewed["payload"], SecureKeystoreStore.raw(SecureStorageKeyPolicy.accountSession(ACCOUNT)))
    }

    @Test fun sessionLogoutQueuesTheRenewalGrantOrTheAccessBeforeTheSessionIsErased() {
        signIn()
        // A classic session: the access Dart holds, and the stored one when it differs.
        assertEquals(mapOf("logout" to "queued"),
            call("sessionLogout", mapOf("account_id" to ACCOUNT, "access_token" to "dart-held-token")).await().value)
        eventually("logouts answered") { SecureKeystoreStore.raw(SecureStorageKeyPolicy.sessionLogoutPending()) == null }
        assertEquals(listOf("v1/auth/logout Bearer dart-held-token", "v1/auth/logout Bearer host-test-token"),
            HarnessControl.sessionRequests.toList())
        // No tunnel of this app: the default route, as the Dart client's.
        assertEquals(listOf(false, false), HarnessControl.sessionPhysical.toList())
        HarnessControl.sessionRequests.clear()
        // A converted session: its renewal grant alone, written before the call answers.
        SecureKeystoreStore.put(refreshSlot(), grant())
        HarnessControl.sessionResponse = { HarnessControl.sessionAnswer(503, "service_unavailable") }
        assertEquals(mapOf("logout" to "queued"),
            call("sessionLogout", mapOf("account_id" to ACCOUNT, "access_token" to "host-test-token")).await().value)
        val written = PendingLogout.decode(SecureKeystoreStore.raw(SecureStorageKeyPolicy.sessionLogoutPending())!!)
        assertEquals(listOf(PendingLogout(REFRESH, PendingLogout.REFRESH)), written)
        eventually("logout sent") { HarnessControl.sessionRequests.isNotEmpty() }
        assertEquals("v1/auth/logout Bearer $REFRESH", HarnessControl.sessionRequests.first())
        // Dart then ends the session as today: the record outlives the purge, still owed.
        assertEquals(true, (call("storageClearSession", mapOf("reason" to "voluntary")).await().value as Map<*, *>)["session_cleared"])
        assertNull(SecureKeystoreStore.raw(refreshSlot()))
        assertEquals(written, PendingLogout.decode(SecureKeystoreStore.raw(SecureStorageKeyPolicy.sessionLogoutPending())!!))
        assertEquals("invalid_arguments", call("sessionLogout", mapOf("access_token" to 42)).await().error)
    }

    // A logout the server never answered (the process died, the API was down) is sent by the next
    // process at its start, without Flutter, until answered.
    @Test fun anUnansweredLogoutIsSentAgainByTheNextProcess() {
        renewableSignIn(Duration.ofHours(1))
        HarnessControl.sessionResponse = { throw SessionTransportFailure() }
        assertEquals(mapOf("logout" to "queued"), call("sessionLogout", mapOf("account_id" to ACCOUNT)).await().value)
        eventually("logout attempted") { HarnessControl.sessionRequests.isNotEmpty() }
        assertEquals(true, (call("storageClearSession", mapOf("reason" to "voluntary")).await().value as Map<*, *>)["session_cleared"])
        HarnessControl.sessionResponse = { HarnessControl.sessionAnswer(204) }
        HarnessControl.sessionRequests.clear()
        processDeath()
        eventually("logout sent at start") { SecureKeystoreStore.raw(SecureStorageKeyPolicy.sessionLogoutPending()) == null }
        assertEquals(listOf("v1/auth/logout Bearer $REFRESH"), HarnessControl.sessionRequests.toList())
    }

    // Review of 15/11: a rotation can hold R for tens of seconds while Dart, ending the session,
    // waits about 10 s for the logout before it erases the session. The logout never waits for R.
    @Test fun sessionLogoutNeverWaitsForARotationInProgress() {
        renewableSignIn(Duration.ofMinutes(4))
        HarnessControl.sessionHold = true
        val fresh: ResultProbe
        try {
            fresh = call("sessionEnsureFresh", mapOf("account_id" to ACCOUNT))
            eventually("rotation sent") { HarnessControl.sessionRequests.size == 1 }
            assertEquals(mapOf("logout" to "queued"), call("sessionLogout", mapOf("account_id" to ACCOUNT)).await().value)
            // The stored (pre-rotation) refresh token: the server revokes an older generation too.
            eventually("logout sent") { HarnessControl.sessionRequests.size == 2 }
            assertEquals("v1/auth/logout Bearer $REFRESH", HarnessControl.sessionRequests[1])
            assertTrue("the rotation was still in progress", fresh.pending)
        } finally {
            HarnessControl.sessionHold = false
        }
        assertEquals("renewable", (fresh.await().value as Map<*, *>)["state"])
    }

    // Signing out while a connection holds the tunnel mutex (its handshake may run to its timeout):
    // the logout is written and answered at once, and leaves through a physical network, since the
    // tunnel stops under it.
    @Test fun sessionLogoutDuringAConnectionNeverWaitsForTheTunnelMutex() {
        renewableSignIn(Duration.ofHours(1))
        val handshake = Gate("handshake").also { HarnessControl.wireGuardConnectGate = it }
        val connecting = call("connectWireGuard", wireGuardArguments())
        try {
            handshake.awaitReached()
            val logout = call("sessionLogout", mapOf("account_id" to ACCOUNT))
            eventually("logout answered", seconds = 3) { !logout.pending }
            assertEquals(mapOf("logout" to "queued"), logout.value)
            eventually("logout sent") { HarnessControl.sessionRequests.isNotEmpty() }
            assertEquals(listOf("v1/auth/logout Bearer $REFRESH"), HarnessControl.sessionRequests.toList())
            assertEquals(listOf(true), HarnessControl.sessionPhysical.toList())
            assertTrue("the connection still holds the tunnel mutex", connecting.pending)
        } finally {
            handshake.open()
        }
        connecting.await()
        eventually("logout answered") { SecureKeystoreStore.raw(SecureStorageKeyPolicy.sessionLogoutPending()) == null }
    }

    // Review of 15/11: Dart forces the refresh on a 401, whatever the device clock says.
    @Test fun aForcedEnsureFreshRenewsAnAccessThatLooksValid() {
        renewableSignIn(Duration.ofHours(1))
        val stored = SecureKeystoreStore.raw(SecureStorageKeyPolicy.accountSession(ACCOUNT))
        assertEquals(mapOf("state" to "renewable", "payload" to stored),
            call("sessionEnsureFresh", mapOf("account_id" to ACCOUNT, "force" to false)).await().value)
        assertTrue(HarnessControl.sessionRequests.isEmpty())
        val forced = call("sessionEnsureFresh", mapOf("force" to true)).await().value as Map<*, *>
        assertEquals(HarnessControl.RENEWED_ACCESS, AccessGrant.decode(forced["payload"] as String)!!.token)
        assertEquals("v1/auth/session/refresh Bearer $REFRESH", HarnessControl.sessionRequests.single().substringBeforeLast(' '))
        assertEquals("invalid_arguments", call("sessionEnsureFresh", mapOf("force" to "yes")).await().error)
        assertEquals(1, HarnessControl.sessionRequests.size)
    }

    // Backend contract: a rotation retires the previous access at once. A second 401 to the access
    // that rotation replaced is answered by it: no second rotation refuses the first request's retry.
    @Test fun aForcedEnsureFreshForAnAccessAlreadyReplacedRotatesNothing() {
        renewableSignIn(Duration.ofHours(1))
        fun forced(refused: Any?) = call("sessionEnsureFresh",
            mapOf("account_id" to ACCOUNT, "force" to true, "refused_access_token" to refused)).await()
        val first = forced(RENEWABLE_ACCESS).value as Map<*, *>
        assertEquals(HarnessControl.RENEWED_ACCESS, AccessGrant.decode(first["payload"] as String)!!.token)
        assertEquals(first, forced(RENEWABLE_ACCESS).value)
        assertEquals(1, HarnessControl.sessionRequests.size)
        // A 401 to the access held now still rotates.
        HarnessControl.sessionResponse = { HarnessControl.sessionPair(access = "access-3", refresh = "fr1.refresh-3") }
        val second = forced(HarnessControl.RENEWED_ACCESS).value as Map<*, *>
        assertEquals("access-3", AccessGrant.decode(second["payload"] as String)!!.token)
        assertEquals(listOf("v1/auth/session/refresh Bearer $REFRESH", "v1/auth/session/refresh Bearer ${HarnessControl.RENEWED_REFRESH}"),
            HarnessControl.sessionRequests.map { it.substringBeforeLast(' ') })
        // Only with force, and only a token.
        assertEquals("invalid_arguments", forced(42).error)
        assertEquals("invalid_arguments", forced("").error)
        assertEquals("invalid_arguments", call("sessionEnsureFresh",
            mapOf("account_id" to ACCOUNT, "refused_access_token" to RENEWABLE_ACCESS)).await().error)
        assertEquals(2, HarnessControl.sessionRequests.size)
    }

    // One renewal owner per process: a second activity or entry point gets the same bridge, so every
    // rotation of a grant is serialized on one lock and no concurrent request id ever leaves.
    @Test fun oneBridgeAndOneSessionRenewalPerProcess() {
        val renewal = { bridge: AndroidVpnBridge ->
            (AndroidVpnBridge::class.java.getDeclaredField("sessionRenewal\$delegate").apply { isAccessible = true }
                .get(bridge) as Lazy<*>).value
        }
        val before = renewal(bridge)
        HarnessMain.run { AndroidVpnBridge.obtain(context, object : Activity() {}, object : BinaryMessenger {}) }
        assertTrue(AndroidVpnBridge.obtain(context) === bridge)
        assertTrue(renewal(AndroidVpnBridge.obtain(context)) === before)
        // Only obtain() builds one (the companion's synthetic accessor aside).
        assertTrue(AndroidVpnBridge::class.java.declaredConstructors.filter { !it.isSynthetic }
            .all { java.lang.reflect.Modifier.isPrivate(it.modifiers) })
    }

    // A phone in deep sleep: System.nanoTime stops, the server's clocks do not. The access a rotation
    // of this process received is judged expired after an hour asleep, and the API's rate-limit hour
    // for OpenVPN profiles ends on time.
    @Test fun deadlinesCountTheTimeSpentInDeepSleep() {
        renewableSignIn(Duration.ofMinutes(4))
        try {
            fun ensure() = call("sessionEnsureFresh", mapOf("account_id" to ACCOUNT)).await().value as Map<*, *>
            assertEquals(HarnessControl.RENEWED_ACCESS, AccessGrant.decode(ensure()["payload"] as String)!!.token)
            ensure()
            assertEquals("a fresh access is kept", 1, HarnessControl.sessionRequests.size)
            assertNull(call("deferOpenVpnProfileRequests",
                mapOf("account_id" to ACCOUNT, "device_id" to DEVICE, "retry_after_seconds" to 3_600)).await().error)
            fun retryAfter() = (call("getOpenVpnCertificateStatus", mapOf("account_id" to ACCOUNT, "device_id" to DEVICE))
                .await().value as Map<*, *>)["retry_after_seconds"]
            assertTrue("${retryAfter()}", retryAfter() as Int in 3_590..3_600)
            android.os.SystemClock.deepSleepNanos = Duration.ofMinutes(61).toNanos()
            HarnessControl.sessionResponse = { HarnessControl.sessionPair(access = "access-3", refresh = "fr1.refresh-3") }
            assertEquals("access-3", AccessGrant.decode(ensure()["payload"] as String)!!.token)
            assertEquals(2, HarnessControl.sessionRequests.size)
            assertNull(retryAfter())
        } finally {
            android.os.SystemClock.deepSleepNanos = 0L
        }
    }

    @Test fun aSessionPurgeErasesTheRenewalGrantAndThePendingRequest() {
        renewableSignIn(Duration.ofHours(1))
        SecureKeystoreStore.put(renewalPendingSlot(), PendingRenewal(SessionRenewalContract.REFRESH, REFRESH, REQUEST_ID).encode())
        val end = call("storageClearSession", mapOf("reason" to "expired")).await().value as Map<*, *>
        assertEquals(true, end["session_cleared"])
        assertNull(SecureKeystoreStore.raw(SecureStorageKeyPolicy.accountSession(ACCOUNT)))
        assertNull(SecureKeystoreStore.raw(refreshSlot()))
        assertNull(SecureKeystoreStore.raw(renewalPendingSlot()))
    }

    // Contract amendment (14/11): a Dart write of the access never undoes a native rotation. The
    // stored pair is kept for the same payload or a copy read before the rotation; only another
    // session (a new login) replaces it, with its renewal grant and pending request.
    @Test fun dartAccessWritesKeepARenewedPairUnlessTheyBringANewSession() {
        signIn()
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        val stored = (call("sessionUpgrade", mapOf("account_id" to ACCOUNT)).await().value as Map<*, *>)["payload"] as String
        val renewedGrant = SecureKeystoreStore.raw(refreshSlot())!!
        val resume = registry().snapshot()!!
        assertEquals(fingerprint(stored), resume.sessionFingerprint)
        fun write(payload: String) =
            assertNull(call("storageWriteAccountSession", mapOf("account_id" to ACCOUNT, "payload" to payload)).await().error)
        fun assertKept(case: String) {
            assertEquals(case, stored, SecureKeystoreStore.raw(SecureStorageKeyPolicy.accountSession(ACCOUNT)))
            assertEquals(case, renewedGrant, SecureKeystoreStore.raw(refreshSlot()))
            assertEquals(case, resume, registry().snapshot())
        }
        write(stored)
        assertKept("identical payload")
        write(access(Duration.ofMinutes(10)))
        assertKept("earlier expires_at")
        // The legacy access the upgrade replaced expires later than the new one: still stale.
        write(SESSION)
        assertKept("access replaced by a rotation of this process")
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
        val pending = PendingRenewal(SessionRenewalContract.REFRESH, HarnessControl.RENEWED_REFRESH, REQUEST_ID).encode()
        SecureKeystoreStore.put(renewalPendingSlot(), pending)
        val newLogin = """{"access_token":"new-login","expires_at":"2099-02-01T00:00:00Z"}"""
        write(newLogin)
        assertEquals(newLogin, SecureKeystoreStore.raw(SecureStorageKeyPolicy.accountSession(ACCOUNT)))
        assertNull(SecureKeystoreStore.raw(refreshSlot()))
        assertNull(SecureKeystoreStore.raw(renewalPendingSlot()))
        assertNull("a new session cancels the resume, as today", registry().snapshot())
        // A guest replacement follows the same rule.
        SecureKeystoreStore.put(refreshSlot(), grant())
        SecureKeystoreStore.put(renewalPendingSlot(), pending)
        val earlier = """{"access_token":"guest-token","expires_at":"2099-01-15T00:00:00Z"}"""
        assertNull(call("storageReplaceGuestSession", mapOf("account_id" to ACCOUNT, "payload" to earlier)).await().error)
        assertEquals(newLogin, SecureKeystoreStore.raw(SecureStorageKeyPolicy.accountSession(ACCOUNT)))
        assertEquals(grant(), SecureKeystoreStore.raw(refreshSlot()))
        val guest = """{"access_token":"guest-token","expires_at":"2099-03-01T00:00:00Z"}"""
        assertNull(call("storageReplaceGuestSession", mapOf("account_id" to ACCOUNT, "payload" to guest)).await().error)
        assertEquals(guest, SecureKeystoreStore.raw(SecureStorageKeyPolicy.accountSession(ACCOUNT)))
        assertNull(SecureKeystoreStore.raw(refreshSlot()))
        assertNull(SecureKeystoreStore.raw(renewalPendingSlot()))
    }

    @Test fun aGuestAccessVerifiedOnlineSurvivesAFastClockWithoutAuthorizingOfflineResume() {
        signIn()
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        val replacement = access(Duration.ofSeconds(-1))
        assertNull(call("storageReplaceGuestSession", mapOf("account_id" to ACCOUNT, "payload" to replacement)).await().error)
        assertEquals(replacement, SecureKeystoreStore.raw(SecureStorageKeyPolicy.accountSession(ACCOUNT)))
        assertNull(registry().snapshot())
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
        assertNull(call("disconnect").await().error)
        storeTileProfile()
        await(clickTile(), "guest tile callback")
        assertEquals(listOf("system_vpn_resume_session_invalid"), tileCallbacks.toList())
        assertEquals(1, HarnessControl.wireGuardConnects)
    }

    // A converted session's access lasts one hour. The tile, a system restore and an OpenVPN
    // recovery run hours later without Flutter: the session stays usable while it can be renewed.
    @Test fun aTileClickHoursAfterTheAccessExpiredConnectsWhileTheSessionCanBeRenewed() {
        renewableSignIn(Duration.ofHours(-3))
        storeTileProfile()
        await(clickTile(), "tile callback")
        assertEquals(listOf<String?>(null), tileCallbacks.toList())
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
        assertEquals(1, HarnessControl.wireGuardConnects)
        assertTrue("WireGuard needs no API call", HarnessControl.sessionRequests.isEmpty())
        val record = registry().snapshot()!!
        assertEquals(SystemVpnResumeStatus.READY, record.status)
        assertEquals(fingerprint(SecureKeystoreStore.raw(SecureStorageKeyPolicy.accountSession(ACCOUNT))!!), record.sessionFingerprint)
        // Once the renewal grant is over too, the click opens the application as before.
        assertNull(call("disconnect").await().error)
        SecureKeystoreStore.put(refreshSlot(), grant(Instant.now().minusSeconds(1)))
        val second = clickTile()
        await(second, "second tile callback")
        assertEquals(listOf(null, "system_vpn_resume_session_invalid"), tileCallbacks.toList())
        assertEquals(1, HarnessControl.wireGuardConnects)
    }

    @Test fun aSystemRestoreHoursAfterTheAccessExpiredRestoresWhileTheSessionCanBeRenewed() {
        renewableSignIn(Duration.ofHours(-3))
        // Armed when the tunnel was proven, before the access expired.
        registryAt(Instant.now().minus(Duration.ofHours(4)))
            .arm(profile, SecureKeystoreStore.raw(SecureStorageKeyPolicy.accountSession(ACCOUNT))!!, WireGuardController.IDENTITY)
        systemStart()
        eventually("restored", seconds = 10) { sink.events.contains(WIREGUARD_CONNECTED) }
        settleSystemJob()
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        assertEquals(1, HarnessControl.wireGuardConnects)
        assertTrue(HarnessControl.sessionRequests.isEmpty())
    }

    @Test fun anOpenVpnRecoveryHoursAfterTheAccessExpiredReconnectsWhileTheSessionCanBeRenewed() {
        connectOpenVpn()
        val armed = registry().snapshot()!!
        val expired = access(Duration.ofHours(-3))
        SecureKeystoreStore.put(SecureStorageKeyPolicy.accountSession(ACCOUNT), expired)
        SecureKeystoreStore.put(refreshSlot(), grant())
        registryAt(Instant.now().minus(Duration.ofHours(4))).arm(armed.profile, expired, armed.identityFingerprint)
        loseNetwork()
        eventually("reconnected") { sink.events.count { it == OPENVPN_CONNECTED } == 2 }
        assertEquals(1, HarnessControl.openVpnReconnects)
        val record = registry().snapshot()!!
        assertEquals(SystemVpnResumeStatus.READY, record.status)
        assertEquals(fingerprint(expired), record.sessionFingerprint)
        assertFalse(record.recoveryConsumed)
        // A Core failure spends the single retry with the same expired access.
        engine().coreReconnectRequired()
        eventually("retried") { sink.events.count { it == OPENVPN_CONNECTED } == 3 }
        assertTrue(registry().snapshot()!!.recoveryConsumed)
        assertTrue(HarnessControl.sessionRequests.isEmpty())
    }

    // The certificate renewal is the only API call made without Flutter: it presents an access
    // renewed first when that access expires within five minutes.
    @Test fun anOpenVpnCertificateRenewalRenewsAnExpiringSessionFirst() {
        connectOpenVpn()
        assertNull(call("disconnect").await().error)
        SecureKeystoreStore.put(SecureStorageKeyPolicy.accountSession(ACCOUNT), access(Duration.ofMinutes(2)))
        SecureKeystoreStore.put(refreshSlot(), grant())
        HarnessControl.openVpnCertificate = "expired"
        await(clickTile(), "tile callback")
        assertEquals(listOf<String?>(null), tileCallbacks.toList())
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
        assertEquals("v1/auth/session/refresh Bearer $REFRESH", HarnessControl.sessionRequests.single().substringBeforeLast(' '))
        // A TUN may be held: the request is bound to a physical network, as the certificate renewal.
        assertEquals(listOf(true), HarnessControl.sessionPhysical.toList())
        assertEquals(listOf("https://api.fuzevpn.com/v1/devices/$DEVICE/profiles/openvpn/renew Bearer ${HarnessControl.RENEWED_ACCESS}"),
            HarnessControl.renewalRequests.toList())
        val stored = SecureKeystoreStore.raw(SecureStorageKeyPolicy.accountSession(ACCOUNT))!!
        assertEquals(HarnessControl.RENEWED_ACCESS, AccessGrant.decode(stored)!!.token)
        assertNull(SecureKeystoreStore.raw(renewalPendingSlot()))
        val record = registry().snapshot()!!
        assertEquals(SystemVpnResumeStatus.READY, record.status)
        assertEquals("the resume names the access the request used", fingerprint(stored), record.sessionFingerprint)
        assertEquals(HarnessControl.RENEWED_OPENVPN_IDENTITY, record.identityFingerprint)
    }

    @Test fun anOpenVpnCertificateRenewalNeverWaitsForABusySessionRenewal() {
        connectOpenVpn()
        assertNull(call("disconnect").await().error)
        val valid = access(Duration.ofMinutes(2))
        SecureKeystoreStore.put(SecureStorageKeyPolicy.accountSession(ACCOUNT), valid)
        SecureKeystoreStore.put(refreshSlot(), grant())
        HarnessControl.openVpnCertificate = "expired"
        HarnessControl.sessionHold = true
        val fresh: ResultProbe
        try {
            // Flutter's renewal holds R while its request waits for the server.
            fresh = call("sessionEnsureFresh", mapOf("account_id" to ACCOUNT))
            eventually("session request sent") { HarnessControl.sessionRequests.size == 1 }
            await(clickTile(), "tile callback")
            assertEquals(listOf<String?>(null), tileCallbacks.toList())
            assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
            // The tile kept the stored access, still valid, without waiting.
            assertEquals(listOf("https://api.fuzevpn.com/v1/devices/$DEVICE/profiles/openvpn/renew Bearer $RENEWABLE_ACCESS"),
                HarnessControl.renewalRequests.toList())
            assertEquals(1, HarnessControl.sessionRequests.size)
            // An expired access cannot be kept: the click fails as without a network, and waits for nothing.
            assertNull(call("disconnect").await().error)
            SecureKeystoreStore.put(SecureStorageKeyPolicy.accountSession(ACCOUNT), access(Duration.ofMinutes(-1)))
            HarnessControl.openVpnCertificate = "expired"
            await(clickTile(), "second tile callback")
            assertEquals(listOf(null, "network_unavailable"), tileCallbacks.toList())
            assertTrue(fresh.pending)
        } finally {
            HarnessControl.sessionHold = false
        }
        val renewed = fresh.await().value as Map<*, *>
        assertEquals("renewable", renewed["state"])
        assertEquals(HarnessControl.RENEWED_ACCESS, AccessGrant.decode(renewed["payload"] as String)!!.token)
        assertEquals(1, HarnessControl.renewalRequests.size)
    }

    // Backend contract: a rotation retires the previous access at once. The rotation of an access
    // expiring within five minutes reached the server, but its answer was lost: the access kept
    // (still valid on the clock) was refused with 401, and the click ended in
    // openvpn_renewal_required. The pending request is resumed (its own request id, never a new
    // one) and the certificate renewal sent once more with the pair it returns.
    @Test fun aCertificateRenewalRefusedAfterAnUnansweredRotationResumesItAndConnects() {
        connectOpenVpn()
        assertNull(call("disconnect").await().error)
        SecureKeystoreStore.put(SecureStorageKeyPolicy.accountSession(ACCOUNT), access(Duration.ofMinutes(2)))
        SecureKeystoreStore.put(refreshSlot(), grant())
        HarnessControl.openVpnCertificate = "expired"
        var refreshes = 0
        HarnessControl.sessionResponse = { path ->
            if (path == "v1/auth/session/refresh" && ++refreshes == 1) throw SessionTransportFailure()
            HarnessControl.sessionPair()
        }
        HarnessControl.renewalResponse = retiredAccessRefused()
        await(clickTile(), "tile callback")
        assertEquals(listOf<String?>(null), tileCallbacks.toList())
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
        val rotations = HarnessControl.sessionRequests.toList()
        assertEquals(rotations.toString(), 2, rotations.size)
        assertEquals("one request id", 1, rotations.map { it.substringAfterLast(' ') }.toSet().size)
        assertEquals(listOf("Bearer $RENEWABLE_ACCESS", "Bearer ${HarnessControl.RENEWED_ACCESS}"),
            HarnessControl.renewalRequests.map { it.substringAfter(' ') })
        assertNull(SecureKeystoreStore.raw(renewalPendingSlot()))
        val stored = SecureKeystoreStore.raw(SecureStorageKeyPolicy.accountSession(ACCOUNT))!!
        assertEquals(HarnessControl.RENEWED_ACCESS, AccessGrant.decode(stored)!!.token)
        val record = registry().snapshot()!!
        assertEquals(fingerprint(stored), record.sessionFingerprint)
        assertEquals(HarnessControl.RENEWED_OPENVPN_IDENTITY, record.identityFingerprint)
    }

    // The same refusal while Flutter's renewal holds R in its exchange (the rotation that retired
    // the access): never awaited, never a second rotation. The recovery keeps the TUN and tries
    // again; its next restart presents the access that rotation committed. It formerly ended the
    // session (openvpn_renewal_required) and released the TUN.
    @Test fun aCertificateRenewalRefusedDuringARotationInFlightKeepsTheTunAndTriesAgain() {
        connectOpenVpn()
        val armed = registry().snapshot()!!
        val expiring = access(Duration.ofMinutes(2))
        SecureKeystoreStore.put(SecureStorageKeyPolicy.accountSession(ACCOUNT), expiring)
        SecureKeystoreStore.put(refreshSlot(), grant())
        registry().arm(armed.profile, expiring, armed.identityFingerprint)
        HarnessControl.openVpnCertificate = "expiring"
        HarnessControl.renewalResponse = retiredAccessRefused()
        HarnessControl.sessionHold = true
        val fresh: ResultProbe
        try {
            fresh = call("sessionEnsureFresh", mapOf("account_id" to ACCOUNT))
            eventually("rotation sent") { HarnessControl.sessionRequests.size == 1 }
            loseNetwork()
            eventually("renewal refused") { HarnessControl.renewalRequests.size == 1 }
            Thread.sleep(500)
            assertFalse("the TUN hold was released", "stop" in HarnessControl.openVpnService)
            assertEquals(RECONNECTING, settledEvents().last())
        } finally {
            HarnessControl.sessionHold = false
        }
        val renewed = fresh.await().value as Map<*, *>
        assertEquals(HarnessControl.RENEWED_ACCESS, AccessGrant.decode(renewed["payload"] as String)!!.token)
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("renewed and reconnected", seconds = 3) { sink.events.count { it == OPENVPN_CONNECTED } == 2 }
        assertEquals(listOf("Bearer $RENEWABLE_ACCESS", "Bearer ${HarnessControl.RENEWED_ACCESS}"),
            HarnessControl.renewalRequests.map { it.substringAfter(' ') })
        assertEquals("one rotation", 1, HarnessControl.sessionRequests.size)
        assertFalse("stop" in HarnessControl.openVpnService)
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
        assertEquals(HarnessControl.RENEWED_OPENVPN_IDENTITY, registry().snapshot()!!.identityFingerprint)
    }

    /** The API's answer once a rotation retired [RENEWABLE_ACCESS]: 401 to it, a certificate to any other. */
    private fun retiredAccessRefused(): (String) -> Pair<Int, String> = { deviceId ->
        if (HarnessControl.renewalRequests.last().endsWith(" Bearer $RENEWABLE_ACCESS")) 401 to """{"error":"unauthorized"}"""
        else HarnessControl.renewedActivation(deviceId)
    }

    /** The request codes of the consent dialogs [from] was asked to show, oldest first. */
    private fun consentCodes(from: Activity = activity): List<Int> =
        synchronized(from.resultRequests) { from.resultRequests.filter { it.first.action == "android.net.vpn.CONSENT" }.map { it.second } }

    /** Android's answer to a consent dialog, by default the last one the activity showed. */
    private fun answerConsent(resultCode: Int, requestCode: Int = consentCodes().last()) =
        HarnessMain.run { bridge.onActivityResult(requestCode, resultCode) }

    /** A consent request whose dialog (the [dialogs]-th of this test) Android now shows. */
    private fun askConsent(dialogs: Int = 1): ResultProbe {
        VpnService.consentIntent = Intent("android.net.vpn.CONSENT")
        val request = call("requestVpnPermission", mapOf("disclosure_accepted" to true))
        eventually("consent dialog") { activity.startedActivities.count { it.action == "android.net.vpn.CONSENT" } == dialogs }
        assertTrue("the request must wait for the dialog", request.pending)
        return request
    }

    // VM campaign of 28/11 (D1 and D2 fixes), E1: while the restart after a death waited for a network (N4, Android
    // 14, 11 and 17, with and without lockdown), its notification said Â« Connexion OpenVPN en cours Â» (lockdown) or
    // Â« OpenVPN non connectÃ© Â· trafic non protÃ©gÃ© Â», never Â« En attente de rÃ©seau Â· OpenVPN Â», and the tile
    // Â« Reconnexionâ€¦ Â· OpenVPN Â», greyed. Both now say the wait: with lockdown, the notification's text, never
    // Â« non protÃ©gÃ© Â»; without, the wait as its title and Â« trafic non protÃ©gÃ© Â» still as its text. The network
    // back, the notification says the restore, then Â« connectÃ© Â». Renders: string ids of fakes/BuildConfig.kt.
    @Test fun aProcessRestartWaitingForANetworkSaysSoUnderLockdownOnAndroid14() =
        processRestartWaitShown(sdk = 34, lockdown = true)

    @Test fun aProcessRestartWaitingForANetworkSaysSoAndThatTheTrafficIsUnprotectedOnAndroid14() =
        processRestartWaitShown(sdk = 34, lockdown = false)

    @Test fun aProcessRestartWaitingForANetworkSaysSoUnderLockdownOnAndroid11() =
        processRestartWaitShown(sdk = 30, lockdown = true)

    @Test fun aProcessRestartWaitingForANetworkSaysSoAndThatTheTrafficIsUnprotectedOnAndroid11() =
        processRestartWaitShown(sdk = 30, lockdown = false)

    @Test fun aProcessRestartWaitingForANetworkSaysSoUnderLockdownOnAndroid17() =
        processRestartWaitShown(sdk = 37, lockdown = true)

    @Test fun aProcessRestartWaitingForANetworkSaysSoAndThatTheTrafficIsUnprotectedOnAndroid17() =
        processRestartWaitShown(sdk = 37, lockdown = false)

    /**
     * Android [sdk], FuzeVPN the permanent VPN, with [lockdown] or without: an OpenVPN tunnel's process dies and
     * restarts with no network. Its wait, then its restore and connection, as the notification and the tile say them.
     */
    private fun processRestartWaitShown(sdk: Int, lockdown: Boolean) {
        android.os.Build.VERSION.SDK_INT = sdk
        armed { connectOpenVpn(); OPENVPN_CONNECTED }
        processDeath()
        android.provider.Settings.Secure.readable = true
        android.provider.Settings.Secure.alwaysOnVpnApp = context.packageName
        android.provider.Settings.Secure.alwaysOnVpnLockdown = if (lockdown) "1" else "0"
        SharedVpnHost.flags = false to false
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        processRestart()
        eventually("the wait shown") { published() == "connecting/openvpn/system_vpn_restoring" }
        val waiting = if (lockdown) NOTIFICATION_WAITING_OPENVPN else NOTIFICATION_WAITING_UNPROTECTED_OPENVPN
        eventually("the wait's notification") { HarnessControl.shownNotifications.lastOrNull() == waiting }
        assertEquals("waiting_network", bridge.quickTileState().systemProtection["resume_state"])
        listeningTile(TILE_WAITING_OPENVPN)
        Thread.sleep(300)
        assertEquals("still, later", waiting, HarnessControl.shownNotifications.last())
        val since = HarnessControl.shownNotifications.size
        SharedVpnHost.flags = true to lockdown // Core establishes the TUN just before its CONNECTED
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("restored once the network is back", seconds = 10) { sink.events.contains(OPENVPN_CONNECTED) }
        settleSystemJob()
        eventually("Â« connectÃ© Â» shown") { HarnessControl.shownNotifications.lastOrNull() == NOTIFICATION_CONNECTED_OPENVPN }
        val after = HarnessControl.shownNotifications.drop(since)
        val restore = if (lockdown) NOTIFICATION_CONNECTING_OPENVPN else NOTIFICATION_UNPROTECTED_OPENVPN
        assertTrue("the restore said: $after", after.indexOf(restore) in 0 until after.lastIndexOf(NOTIFICATION_CONNECTED_OPENVPN))
        assertFalse("the wait said after its end: $after", after.any { it.contains("string#19") })
        if (lockdown) {
            assertFalse("Â« non protÃ©gÃ© Â» under a lockdown: ${HarnessControl.shownNotifications}",
                HarnessControl.shownNotifications.any { it.contains("string#18") })
        }
        eventually("the tile connected") { TileService.updates.lastOrNull() == "2:string#4[OpenVPN, Paris]" }
        assertEquals(1, HarnessControl.openVpnReconnects)
    }

    // Same finding, the same defect in Android's own start of the permanent VPN without a network (a boot without
    // one; on Android 8 and 9, where no restart after a death is armed, the wait of case 6 b): its restore said
    // Â« Connexion WireGuard en cours Â» or Â« non protÃ©gÃ© Â» while it waited. It now says the wait while there is no
    // network (resume_state waiting_network), and its restore once the network is back, before its attempt.
    @Test fun androidsStartWaitingForANetworkSaysSoAndThatTheTrafficIsUnprotectedOnAndroid14() =
        androidsStartWaitShown(sdk = 34, lockdown = false)

    @Test fun androidsStartWaitingForANetworkSaysSoUnderLockdownOnAndroid9() =
        androidsStartWaitShown(sdk = 28, lockdown = true)

    private fun androidsStartWaitShown(sdk: Int, lockdown: Boolean) {
        android.os.Build.VERSION.SDK_INT = sdk
        if (sdk < 29) SharedVpnHost.flags = null to null
        signIn()
        storeTileProfile()
        armResume()
        android.provider.Settings.Secure.readable = true
        android.provider.Settings.Secure.alwaysOnVpnApp = context.packageName
        android.provider.Settings.Secure.alwaysOnVpnLockdown = if (lockdown) "1" else "0"
        HarnessControl.hostRunning = true // the host Android started for its permanent VPN
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        systemStart()
        eventually("the wait shown") { published() == "connecting/wireguard/system_vpn_restoring" }
        val waiting = if (lockdown) "string#1 / string#19[WireGuard]" else "string#19[WireGuard] / string#18[WireGuard]"
        eventually("the wait's notification") { HarnessControl.shownNotifications.lastOrNull() == waiting }
        assertEquals("waiting_network", bridge.quickTileState().systemProtection["resume_state"])
        // Below Android 10 a tile has no subtitle: its state alone.
        listeningTile(if (sdk >= 29) "2:string#5[WireGuard]" else "2:null")
        val steps = sink.steps.size
        val shown = HarnessControl.shownNotifications.size
        if (sdk >= 29) SharedVpnHost.flags = true to lockdown
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("restored", seconds = 10) { sink.events.contains(WIREGUARD_CONNECTED) }
        settleSystemJob()
        // The restore said, before its attempt, that it no longer waits; the notification said the restore.
        val after = sink.steps.drop(steps)
        assertEquals(after.toString(), "connecting/wireguard/system_vpn_restoring:restoring", after.first())
        assertTrue(after.toString(), after.indexOf(WIREGUARD_CONNECTED + ":ready") > 0)
        val notified = HarnessControl.shownNotifications.drop(shown)
        val restore = if (lockdown) "string#1 / string#13[WireGuard]" else "string#1 / string#18[WireGuard]"
        assertEquals(notified.toString(), restore, notified.first())
        assertEquals("string#1 / string#12[WireGuard]", HarnessControl.shownNotifications.last())
        assertFalse(notified.toString(), notified.any { it.contains("string#19") })
        if (lockdown) assertFalse(HarnessControl.shownNotifications.toString(), HarnessControl.shownNotifications.any { it.contains("string#18") })
    }

    // Same finding: a pause between two attempts, with a network (the server silent), is no wait for a network: the
    // restore says its restore there (resume_state restoring, Â« Reconnexionâ€¦ Â»), never Â« En attente de rÃ©seau Â». A
    // network gone during that pause is a wait again, said as it begins; back, the restore says so and connects.
    @Test fun aRestorePausingWithANetworkSaysItsRestoreThenItsWaitOnceTheNetworkIsGone() {
        signIn()
        storeTileProfile()
        armResume()
        android.provider.Settings.Secure.alwaysOnVpnLockdown = "1"
        HarnessControl.hostRunning = true // the host Android started for its permanent VPN
        var attempts = 0
        HarnessControl.wireGuardConnect = { attempts++ != 0 } // a handshake timeout, then a connection
        systemStart()
        eventually("the first attempt failed") { attempts == 1 && published() == "connecting/wireguard/system_vpn_restoring" }
        awaitRecoveryPause()
        assertEquals("restoring", bridge.quickTileState().systemProtection["resume_state"])
        assertEquals("string#1 / string#13[WireGuard]", HarnessControl.shownNotifications.last())
        listeningTile("2:string#6[WireGuard]")
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        eventually("the wait said as it begins") { bridge.quickTileState().systemProtection["resume_state"] == "waiting_network" }
        eventually("its notification") { HarnessControl.shownNotifications.lastOrNull() == "string#1 / string#19[WireGuard]" }
        eventually("its tile") { TileService.updates.lastOrNull() == "2:string#5[WireGuard]" }
        assertEquals(1, attempts)
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("restored", seconds = 10) { sink.events.contains(WIREGUARD_CONNECTED) }
        settleSystemJob()
        assertEquals(2, attempts)
        assertEquals("string#1 / string#12[WireGuard]", HarnessControl.shownNotifications.last())
        assertFalse(HarnessControl.shownNotifications.toString(), HarnessControl.shownNotifications.any { it.contains("string#18") })
    }

    // ----- Audit 9/12, A3: Android's own start waits for a network before it reserves anything -----
    //
    // Android's start of the permanent VPN (a boot, the sticky restart of its service) reserved its record at once,
    // then waited for a network. A shutdown or a death during that wait left RESERVED, which the next start refuses
    // for good (an interrupted restore is never retried): the permanent VPN was not restored until an explicit
    // connection. That start now waits with its record READY, on the host Android started, the restart armed; it
    // reserves once a network is there and everything before the reservation has been checked again.

    /**
     * Android's own start with a READY record and no network, on the host Android started: its wait is shown and
     * nothing is reserved. Returns that start.
     */
    private fun androidsStartWaitingBeforeItsReservation(): kotlinx.coroutines.Job {
        signIn()
        storeTileProfile()
        armResume()
        HarnessControl.hostRunning = true // the host Android started for its permanent VPN
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        systemStart()
        return awaitAndroidsWaitBeforeItsReservation()
    }

    /** The system start that runs waits for a network, nothing reserved; returns it. */
    private fun awaitAndroidsWaitBeforeItsReservation(): kotlinx.coroutines.Job {
        eventually("the wait shown") { published() == "connecting/wireguard/system_vpn_restoring" }
        val start = systemJob()!!
        eventually("waiting before its reservation") { bridgeField("systemStartReadyWait") === start }
        assertEquals("nothing reserved before a network", SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        return start
    }

    /**
     * Android's own start that found a network at its look before the reservation, gone right after: it reserves,
     * is admitted, then waits for a network with its record RESERVED, as a restore whose network went after its
     * reservation or between two attempts.
     */
    private fun systemStartWaitingOnceReserved() {
        HarnessControl.afterNetworkCheck = { com.fuzevpn.android.openvpn.OpenVpnController.network = false }
        systemStart()
        eventually("restoring published") { bridge.quickTileState().messageCode == "system_vpn_restoring" }
        assertEquals("reserved before this wait", SystemVpnResumeStatus.RESERVED, registry().snapshot()?.status)
        assertNull("the wait of a start that has reserved", bridgeField("systemStartReadyWait"))
    }

    private fun restoredOnceTheNetworkIsBack(connects: Int = 1) {
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("restored once the network is back", seconds = 10) { sink.events.contains(WIREGUARD_CONNECTED) }
        settleSystemJob()
        assertEquals(connects, HarnessControl.wireGuardConnects)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        assertNull(bridgeField("systemStartReadyWait"))
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
    }

    @Test fun androidsStartWithoutANetworkWaitsWithItsRecordReady() {
        val start = androidsStartWaitingBeforeItsReservation()
        assertEquals("waiting_network", shownResume().first)
        assertEquals("startProtocol(WIREGUARD,CONNECTING,reconnecting=false,action=true)", HarnessControl.notifications.last())
        assertEquals("Â« En attente de rÃ©seau Â», the traffic not protected",
            "string#19[WireGuard] / string#18[WireGuard]", HarnessControl.shownNotifications.last())
        eventually("armed for a death while it waits") { HarnessControl.sentinel.lastOrNull() == true }
        Thread.sleep(500)
        assertTrue("the start gave up", start.isActive)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        assertEquals(true, HarnessControl.sentinel.lastOrNull())
        assertEquals(0, HarnessControl.wireGuardConnects)
        assertEquals("the host Android started, none of the app's own", 0, HarnessControl.hostStarts)
        val events = settledEvents()
        assertEquals(events.toString(), 1, events.count { it == "connecting/wireguard/system_vpn_restoring" })
        assertFalse(events.toString(), events.any { it.startsWith("connected/") || it.startsWith("error/") })
        restoredOnceTheNetworkIsBack()
    }

    // The shutdown or the death the audit found: the record was left READY, so Android's next start (the boot, its
    // service restarted) waits and restores the same way.
    @Test fun aDeathWhileAndroidsStartWaitsIsRestoredByAndroidsNextStart() {
        androidsStartWaitingBeforeItsReservation()
        processDeath()
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        HarnessControl.hostRunning = true // Android starts its permanent VPN again
        systemStart()
        awaitAndroidsWaitBeforeItsReservation()
        assertEquals(0, HarnessControl.wireGuardConnects)
        restoredOnceTheNetworkIsBack()
    }

    // The same death on Android 10+, where the restart was armed for the wait: it restores too.
    @Test fun aDeathWhileAndroidsStartWaitsIsRestoredByTheRestart() {
        androidsStartWaitingBeforeItsReservation()
        eventually("armed while it waits") { HarnessControl.sentinel.lastOrNull() == true }
        processDeath()
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        processRestart()
        eventually("restored", seconds = 10) { sink.events.contains(WIREGUARD_CONNECTED) }
        settleSystemJob()
        assertEquals(1, HarnessControl.wireGuardConnects)
        assertEquals("the restart's own host", 1, HarnessControl.hostStarts)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
    }

    // An interrupted restore is still never retried: Android's start on a RESERVED record fails at once, with a
    // network or without (no wait is shown for it), and blocks the record.
    @Test fun androidsStartOnAnInterruptedRestoreIsRefusedAtOnceWithANetwork() = androidsStartOnAnInterruptedRestore(network = true)

    @Test fun androidsStartOnAnInterruptedRestoreIsRefusedAtOnceWithoutANetwork() = androidsStartOnAnInterruptedRestore(network = false)

    private fun androidsStartOnAnInterruptedRestore(network: Boolean) {
        signIn()
        storeTileProfile()
        armResume()
        assertNotNull(registry().reserve(SESSION, WireGuardController.IDENTITY))
        HarnessControl.hostRunning = true // the host Android started for its permanent VPN
        com.fuzevpn.android.openvpn.OpenVpnController.network = network
        systemStart()
        eventually("error shown", seconds = 15) { bridge.quickTileState().status == VpnStatus.ERROR }
        settleSystemJob()
        // No profile was read before the refusal: the error names no protocol.
        assertEquals("error/null/system_vpn_resume_blocked", published())
        assertEquals(SystemVpnResumeStatus.BLOCKED, registry().snapshot()!!.status)
        assertEquals("blocked" to "system_vpn_resume_blocked", shownResume())
        assertNull(bridgeField("systemStartReadyWait"))
        assertFalse(HarnessControl.sentinel.toString(), HarnessControl.sentinel.contains(true))
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("connecting/") })
        assertFalse("a wait shown for a record never retried: ${HarnessControl.shownNotifications}",
            HarnessControl.shownNotifications.any { it.contains("string#19") })
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        Thread.sleep(500)
        assertEquals(0, HarnessControl.wireGuardConnects)
    }

    // The network back: the record is reserved for the attempt, which disarms the restart (RESERVED is never
    // retried), and READY again once the tunnel is proven.
    @Test fun androidsStartReservesOnlyOnceTheNetworkIsBack() {
        androidsStartWaitingBeforeItsReservation()
        eventually("armed while it waits") { HarnessControl.sentinel.lastOrNull() == true }
        val atAttempt = java.util.concurrent.atomic.AtomicReference<Pair<SystemVpnResumeStatus?, Boolean?>>()
        HarnessControl.wireGuardConnect = {
            atAttempt.set(registry().snapshot()?.status to HarnessControl.sentinel.lastOrNull())
            true
        }
        SharedVpnHost.flags = true to false // Android reports the permanent VPN once the tunnel is established
        restoredOnceTheNetworkIsBack()
        assertEquals("reserved for its attempt, the restart disarmed", SystemVpnResumeStatus.RESERVED to false, atAttempt.get())
        val after = sink.steps.toList()
        assertTrue(after.toString(), after.indexOf("connecting/wireguard/system_vpn_restoring:waiting_network") in
            0 until after.indexOf("connecting/wireguard/system_vpn_restoring:restoring"))
        eventually("armed again once Android reports the permanent VPN", seconds = 6) { HarnessControl.sentinel.lastOrNull() == true }
    }

    // The guard against a crash loop holds from the reservation on. The attempt found no answer and the restore
    // pauses, reserved; a death there (or inside the attempt) leaves RESERVED, and the next start is refused.
    @Test fun aDeathOnceAndroidsStartHasReservedIsStillNeverRetried() {
        androidsStartWaitingBeforeItsReservation()
        val attempt = Gate("restore attempt").also { HarnessControl.wireGuardConnectGate = it }
        HarnessControl.wireGuardConnect = { false }
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        attempt.awaitReached()
        try {
            assertEquals("reserved while its engine runs", SystemVpnResumeStatus.RESERVED, registry().snapshot()!!.status)
            assertEquals(false, HarnessControl.sentinel.lastOrNull())
        } finally {
            attempt.open()
        }
        eventually("the attempt failed, the restore shown again") {
            !HarnessControl.wireGuardUp && settledEvents().last() == "connecting/wireguard/system_vpn_restoring"
        }
        assertEquals(SystemVpnResumeStatus.RESERVED, registry().snapshot()!!.status)
        processDeath()
        assertEquals(SystemVpnResumeStatus.RESERVED, registry().snapshot()!!.status)
        HarnessControl.hostRunning = true // Android starts its permanent VPN again
        systemStart()
        eventually("error shown", seconds = 15) { bridge.quickTileState().status == VpnStatus.ERROR }
        settleSystemJob()
        assertEquals("error/null/system_vpn_resume_blocked", published())
        assertEquals(SystemVpnResumeStatus.BLOCKED, registry().snapshot()!!.status)
        assertEquals("only the attempt before the death", 1, HarnessControl.wireGuardConnects)
        assertFalse(HarnessControl.sentinel.toString(), HarnessControl.sentinel.contains(true))
    }

    // A command ends that wait as it ends any restore (A08-vpn-bridge-02): nothing is left shown, the restart is
    // disarmed, and nothing is restored when the network comes back.
    @Test fun aPreparationDuringAndroidsWaitBeforeItsReservationLeavesNothingShown() {
        val start = androidsStartWaitingBeforeItsReservation()
        eventually("armed while it waits") { HarnessControl.sentinel.lastOrNull() == true }
        assertNull(call("prepareTunnelRequest", mapOf("account_id" to ACCOUNT)).await().error)
        joinJob(start)
        settleSystemJob()
        assertEquals(false, HarnessControl.sentinel.lastOrNull())
        assertNull(bridgeField("systemStartReadyWait"))
        assertNull("the preparation ended the record", registry().snapshot())
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        Thread.sleep(400)
        assertEquals("idle/null/null", published())
        assertEquals(0, HarnessControl.wireGuardConnects)
        assertEquals(false, HarnessControl.sentinel.lastOrNull())
    }

    // The wait may last hours: at the network's return, everything before the reservation is checked again.
    @Test fun aVpnPermissionWithdrawnDuringAndroidsWaitIsToldAtTheNetworksReturn() {
        val start = androidsStartWaitingBeforeItsReservation()
        eventually("armed while it waits") { HarnessControl.sentinel.lastOrNull() == true }
        VpnService.consentIntent = Intent()
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("error shown", seconds = 15) { bridge.quickTileState().status == VpnStatus.ERROR }
        joinJob(start)
        settleSystemJob()
        assertEquals("error/wireguard/vpn_permission_required", published())
        assertEquals(SystemVpnResumeStatus.BLOCKED, registry().snapshot()!!.status)
        assertEquals(0, HarnessControl.wireGuardConnects)
        assertNull(bridgeField("systemStartReadyWait"))
        assertEquals(false, HarnessControl.sentinel.lastOrNull())
    }

    // Android started the host, but no wait was published and nothing was prepared before unlock.
    @Test fun androidsFirstPrepareYieldsToAnotherVpnChosenBeforeUnlock() {
        android.os.Build.VERSION.SDK_INT = 30
        android.provider.Settings.Secure.readable = true
        android.provider.Settings.Secure.alwaysOnVpnApp = context.packageName
        signIn()
        storeTileProfile()
        armResume()
        HarnessControl.hostRunning = true
        val unlock = holdNextSystemStart()
        systemStart()
        val start = try {
            unlock.awaitReached()
            android.provider.Settings.Secure.alwaysOnVpnApp = "com.example.othervpn"
            ConnectivityManager.vpn = Network()
            systemJob()!!
        } finally {
            unlock.open()
        }
        joinJob(start)
        settleSystemJob()
        assertEquals(0, VpnService.prepareCalls.get())
        assertEquals(0, HarnessControl.wireGuardConnects)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()?.status)
        assertFalse(HarnessControl.hostRunning)
        assertEquals("idle/null/null", published())
    }

    // An unbound waiting service need not receive a revocation when the user changes VPNs.
    @Test fun androidsWaitingStartRespectsAnotherVpnOnAndroid11() =
        abandonAndroidsWait(sdk = 30, otherVpn = true)

    @Test fun androidsWaitingStartRespectsAlwaysOnSwitchedOffOnAndroid10() =
        abandonAndroidsWait(sdk = 29, otherVpn = false)

    @Test fun androidsWaitingStartRespectsAnotherVpnWithUnreadableSettingsOnAndroid14() =
        abandonAndroidsWait(sdk = 34, otherVpn = true)

    private fun abandonAndroidsWait(sdk: Int, otherVpn: Boolean) {
        android.os.Build.VERSION.SDK_INT = sdk
        android.provider.Settings.Secure.readable = true
        android.provider.Settings.Secure.alwaysOnVpnApp = context.packageName
        android.provider.Settings.Secure.alwaysOnVpnLockdown = "0"
        val start = androidsStartWaitingBeforeItsReservation()
        eventually("armed before the change of settings") { HarnessControl.sentinel.lastOrNull() == true }
        val before = VpnService.prepareCalls.get()
        android.provider.Settings.Secure.alwaysOnVpnApp = null
        if (otherVpn) ConnectivityManager.vpn = Network()
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        joinJob(start)
        settleSystemJob()
        assertEquals("no further preparation", before, VpnService.prepareCalls.get())
        assertEquals(0, HarnessControl.wireGuardConnects)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()?.status)
        assertEquals("ready" to null, shownResume())
        assertEquals(false, HarnessControl.sentinel.lastOrNull())
        assertFalse(HarnessControl.hostRunning)
        assertEquals("idle/null/null", published())
    }

    @Test fun androidsStartAlsoYieldsToAnotherVpnAfterReserving() {
        signIn()
        storeTileProfile()
        armResume()
        HarnessControl.hostRunning = true
        systemStartWaitingOnceReserved()
        val start = systemJob()!!
        val before = VpnService.prepareCalls.get()
        ConnectivityManager.vpn = Network()
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        joinJob(start)
        settleSystemJob()
        assertEquals(before, VpnService.prepareCalls.get())
        assertEquals(0, HarnessControl.wireGuardConnects)
        assertFalse(HarnessControl.hostRunning)
        assertEquals("idle/null/null", published())
        // An interrupted reservation stays non-resumable, as after process death.
        assertEquals(SystemVpnResumeStatus.RESERVED, registry().snapshot()?.status)
        assertEquals("blocked" to "system_vpn_resume_blocked", shownResume())
    }

    @Test fun anOpenVpnRestoreYieldsToAnotherVpnDuringItsRetryPause() {
        armed { connectOpenVpn(); OPENVPN_CONNECTED }
        processDeath()
        HarnessControl.hostRunning = true
        HarnessControl.openVpnFailedStartEvent = "openvpn_connection_timeout"
        HarnessControl.openVpnReconnect = { false }
        systemStart()
        eventually("the first attempt failed") { HarnessControl.openVpnReconnects == 1 &&
            published() == "connecting/openvpn/system_vpn_restoring" }
        awaitRecoveryPause()
        val start = systemJob()!!
        val before = VpnService.prepareCalls.get()
        ConnectivityManager.vpn = Network()
        HarnessControl.openVpnReconnect = { true }
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        joinJob(start)
        settleSystemJob()
        assertEquals(before, VpnService.prepareCalls.get())
        assertEquals(1, HarnessControl.openVpnReconnects)
        assertFalse(HarnessControl.hostRunning)
        assertEquals("idle/null/null", published())
        assertEquals("blocked" to "system_vpn_resume_blocked", shownResume())
    }

    @Test fun anIdentityChangedDuringAndroidsWaitIsRefusedAtTheNetworksReturn() {
        val start = androidsStartWaitingBeforeItsReservation()
        registry().arm(profile, SESSION, OTHER_IDENTITY) // the record now names another key than the device's
        assertRefusedAsAChangedIdentityAtTheNetworksReturn(start)
    }

    // Known limit: the fingerprints of the session and of the identity are compared by the reservation alone. A
    // record that no longer matches them shows the wait first, and is refused once the network is back.
    @Test fun aRecordOfAnotherIdentityIsRefusedOnlyOnceTheNetworkIsBack() {
        signIn()
        storeTileProfile()
        registry().arm(profile, SESSION, OTHER_IDENTITY)
        HarnessControl.hostRunning = true // the host Android started for its permanent VPN
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        systemStart()
        val start = awaitAndroidsWaitBeforeItsReservation()
        assertEquals("waiting_network", shownResume().first)
        assertRefusedAsAChangedIdentityAtTheNetworksReturn(start)
    }

    private fun assertRefusedAsAChangedIdentityAtTheNetworksReturn(start: kotlinx.coroutines.Job) {
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("error shown", seconds = 15) { bridge.quickTileState().status == VpnStatus.ERROR }
        joinJob(start)
        settleSystemJob()
        assertEquals("error/wireguard/system_vpn_resume_identity_changed", published())
        assertEquals(SystemVpnResumeStatus.BLOCKED, registry().snapshot()!!.status)
        assertEquals(0, HarnessControl.wireGuardConnects)
        assertNull(bridgeField("systemStartReadyWait"))
        assertEquals(false, HarnessControl.sentinel.lastOrNull())
    }

    // Android's own start supersedes a restart that waits for a network (D1). It takes that wait over without
    // reserving, and the restart stays armed whichever ends first, the superseded restart's cleanup or the
    // arming of Android's start: a death then is restored.
    @Test fun androidsStartSupersedingAWaitingRestartKeepsItsRecordReadyAndTheRestartArmed() {
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        processDeath()
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        processRestart()
        eventually("the wait shown") { published() == "connecting/wireguard/system_vpn_restoring" }
        eventually("armed while it waits") { HarnessControl.sentinel.lastOrNull() == true }
        val restart = systemJob()!!
        systemStart()
        val start = awaitAndroidsWaitBeforeItsReservation()
        assertNotSame(restart, start)
        joinJob(restart)
        eventually("armed for Android's start") { HarnessControl.sentinel.lastOrNull() == true }
        Thread.sleep(300)
        assertEquals("disarmed by the superseded restart's cleanup", true, HarnessControl.sentinel.lastOrNull())
        assertTrue(start.isActive)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        assertEquals("connecting/wireguard/system_vpn_restoring", published())
        assertEquals("the host Android's start received", 0, HarnessControl.hostStops)
        processDeath()
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        processRestart()
        eventually("restored", seconds = 10) { sink.events.contains(WIREGUARD_CONNECTED) }
        settleSystemJob()
        assertEquals("the connection before the deaths, then one restore", 2, HarnessControl.wireGuardConnects)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
    }

    // That wait ended by a command that leaves the record alone (the cleanup of a revoked OpenVPN identity, the
    // record a WireGuard one): nothing was reserved, so the record is still READY and reads so. Nothing waits
    // any more: the restart is disarmed, and nothing is restored when the network comes back.
    @Test fun androidsWaitEndedByACleanupThatKeepsTheRecordLeavesItReady() {
        val start = androidsStartWaitingBeforeItsReservation()
        eventually("armed while it waits") { HarnessControl.sentinel.lastOrNull() == true }
        assertNull(call("cleanRevokedOpenVpnIdentity",
            mapOf("account_id" to ACCOUNT, "device_id" to DEVICE, "csr_sha256" to "c".repeat(64))).await().error)
        joinJob(start)
        settleSystemJob()
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        assertEquals("ready" to null, shownResume())
        assertNull(bridgeField("systemStartReadyWait"))
        assertEquals(false, HarnessControl.sentinel.lastOrNull())
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        Thread.sleep(500)
        assertEquals(0, HarnessControl.wireGuardConnects)
        assertFalse("left shown as a restore: ${published()}", published().startsWith("connecting/"))
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
    }

    // A tile click ends that wait at its receipt, before it has read anything (held here in its identity read):
    // the IDLE that ends the wait says the record as it is, READY, never a wait that no longer runs. The click
    // then connects.
    @Test fun aTileClickDuringAndroidsWaitEndsItWithItsRecordReady() {
        val start = androidsStartWaitingBeforeItsReservation()
        val tileReads = Gate("tile identity").also { HarnessControl.identityGate = it }
        val tile = clickTile()
        try {
            tileReads.awaitReached()
            joinJob(start)
            HarnessMain.drain()
            assertEquals("idle/null/null", published())
            assertEquals("ready", bridge.quickTileState().systemProtection["resume_state"])
            assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
            assertNull(bridgeField("systemStartReadyWait"))
            assertEquals("held by the click", false, HarnessControl.sentinel.lastOrNull())
        } finally {
            tileReads.open()
        }
        await(tile, "tile callback")
        assertEquals(listOf<String?>(null), tileCallbacks.toList())
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
        assertEquals(1, HarnessControl.wireGuardConnects)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
    }

    // The host Android started is lost during that wait (the permanent VPN switched off, another app's VPN): the
    // record is blocked and the loss shown, as for a start that has reserved.
    @Test fun aHostLostDuringAndroidsWaitBlocksItsRecord() {
        val start = androidsStartWaitingBeforeItsReservation()
        eventually("armed while it waits") { HarnessControl.sentinel.lastOrNull() == true }
        hostDestroyed()
        eventually("the loss shown, the record blocked") {
            published() == "error/null/vpn_host_destroyed" && registry().snapshot()?.status == SystemVpnResumeStatus.BLOCKED
        }
        joinJob(start)
        settleSystemJob()
        assertEquals("error/null/vpn_host_destroyed", published())
        assertEquals(SystemVpnResumeStatus.BLOCKED, registry().snapshot()!!.status)
        assertNull(bridgeField("systemStartReadyWait"))
        assertEquals(false, HarnessControl.sentinel.lastOrNull())
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        Thread.sleep(500)
        assertEquals(0, HarnessControl.wireGuardConnects)
    }

    // A second start of Android during that wait is refused, as during any start of its own: nothing is shown
    // again, and the one wait restores once.
    @Test fun aSecondStartOfAndroidDuringItsWaitChangesNothing() {
        val start = androidsStartWaitingBeforeItsReservation()
        eventually("armed while it waits") { HarnessControl.sentinel.lastOrNull() == true }
        val events = settledEvents().size
        val shown = HarnessControl.shownNotifications.size
        systemStart()
        Thread.sleep(300)
        assertSame(start, systemJob())
        assertTrue(start.isActive)
        assertSame(start, bridgeField("systemStartReadyWait"))
        assertEquals(events, settledEvents().size)
        assertEquals(shown, HarnessControl.shownNotifications.size)
        assertEquals(true, HarnessControl.sentinel.lastOrNull())
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        restoredOnceTheNetworkIsBack()
        assertEquals(settledEvents().toString(), 1, settledEvents().count { it == WIREGUARD_CONNECTED })
    }

    // The network is back for the wait's look, and gone at the look under the tunnel mutex, just before the
    // reservation: nothing is reserved, the wait goes on as it was shown, armed, and restores at the next return.
    @Test fun aNetworkGoneAgainBeforeAndroidsReservationIsWaitedForWithoutReserving() {
        val start = androidsStartWaitingBeforeItsReservation()
        eventually("armed while it waits") { HarnessControl.sentinel.lastOrNull() == true }
        val events = settledEvents().size
        val shown = HarnessControl.shownNotifications.size
        HarnessControl.afterNetworkCheck = { com.fuzevpn.android.openvpn.OpenVpnController.network = false }
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("the wait saw the network") { HarnessControl.afterNetworkCheck == null }
        Thread.sleep(500)
        assertTrue(start.isActive)
        assertSame(start, bridgeField("systemStartReadyWait"))
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        assertEquals(0, HarnessControl.wireGuardConnects)
        assertEquals("the wait shown again", events, settledEvents().size)
        assertEquals(shown, HarnessControl.shownNotifications.size)
        assertEquals("waiting_network", shownResume().first)
        assertEquals(true, HarnessControl.sentinel.lastOrNull())
        restoredOnceTheNetworkIsBack()
    }

    // Android 8 and 9 arm no restart: the wait arms nothing there, and Android's next start alone restores, which
    // the record left READY allows.
    @Test fun onAndroid9AndroidsWaitKeepsItsRecordReadyAndArmsNothing() {
        android.os.Build.VERSION.SDK_INT = 28
        SharedVpnHost.flags = null to null
        androidsStartWaitingBeforeItsReservation()
        Thread.sleep(300)
        assertFalse(HarnessControl.sentinel.toString(), HarnessControl.sentinel.contains(true))
        processDeath()
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        HarnessControl.hostRunning = true // Android starts its permanent VPN again at the boot
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        systemStart()
        eventually("restored", seconds = 10) { sink.events.contains(WIREGUARD_CONNECTED) }
        settleSystemJob()
        assertEquals(1, HarnessControl.wireGuardConnects)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        assertFalse(HarnessControl.sentinel.toString(), HarnessControl.sentinel.contains(true))
    }

    // VM campaign of 28/11, E2 (Android 14, 17, 11, 9 and 8): Android's start of the permanent VPN without a READY
    // record (a connection, an explicit stop, the permanent VPN with lockdown, a reboot) fails at once and keeps
    // Android's host for its permanent VPN, without a tunnel (Â« Connexion VPN interrompue Â»). The app showed
    // Â« Connexion indisponible Â» with Â« Se connecter Â» alone: nothing it read said a host was kept. That ERROR now
    // says so (host_without_tunnel), in its event and in getState, and the stop Flutter then offers
    // (disconnectByUser) ends it in the app on Android 10+, in Android's VPN settings on Android 8 and 9.
    @Test fun androidsStartWithoutAReadyRecordSaysItKeepsItsHostOnAndroid14() = keptHostSaid(sdk = 34)

    @Test fun androidsStartWithoutAReadyRecordSaysItKeepsItsHostOnAndroid17() = keptHostSaid(sdk = 37)

    @Test fun androidsStartWithoutAReadyRecordSaysItKeepsItsHostOnAndroid11() = keptHostSaid(sdk = 30)

    @Test fun androidsStartWithoutAReadyRecordSaysItKeepsItsHostOnAndroid9() = keptHostSaid(sdk = 28)

    @Test fun androidsStartWithoutAReadyRecordSaysItKeepsItsHostOnAndroid8() = keptHostSaid(sdk = 26)

    private fun keptHostSaid(sdk: Int) {
        signIn()
        storeTileProfile()
        deviceLikeLockdown(sdk)
        HarnessControl.hostRunning = true // the host Android started for its permanent VPN
        systemStart()
        eventually("error shown", seconds = 15) { bridge.quickTileState().status == VpnStatus.ERROR }
        settleSystemJob()
        assertEquals("error/null/system_vpn_resume_unavailable", published())
        assertEquals("error:true", sink.hosts.last())
        assertEquals(true, stateRead()["host_without_tunnel"])
        assertNull(call("disconnectByUser").await().error)
        if (sdk >= 29) {
            eventually("stopped in the app") { bridge.quickTileState().status == VpnStatus.IDLE && !HarnessControl.hostRunning }
            settleSystemJob()
            assertTrue(context.startedActivities.none { it.action == "android.settings.VPN_SETTINGS" })
            assertEquals(1, HarnessControl.hostStops)
            assertEquals("idle:null", sink.hosts.last())
            assertNull(stateRead()["host_without_tunnel"])
        } else {
            HarnessMain.drain()
            Thread.sleep(200)
            HarnessMain.drain()
            assertEquals(1, context.startedActivities.count { it.action == "android.settings.VPN_SETTINGS" })
            assertTrue("Android 8 and 9: the app cannot stop the permanent VPN's host", HarnessControl.hostRunning)
            assertEquals("error/null/system_vpn_resume_unavailable", published())
            assertEquals(true, stateRead()["host_without_tunnel"])
        }
    }

    // Same finding, its control: an error that keeps no host of this app (an explicit connection refused before its
    // engine started one) says nothing of a host, and Flutter keeps Â« Se connecter Â» alone.
    @Test fun anErrorWithoutAHostOfThisAppSaysNoKeptHost() {
        signIn()
        deviceLikeLockdown(34)
        assertEquals("error/wireguard/wireguard_identity_invalid", explicitConnectionRefused())
        HarnessMain.drain()
        assertFalse(HarnessControl.hostRunning)
        assertEquals("error:null", sink.hosts.last())
        assertNull(stateRead()["host_without_tunnel"])
    }

    // Same finding, the general case: an explicit connection whose engine started the common host, then found no
    // handshake, keeps that host with its ERROR, which says so.
    @Test fun anExplicitConnectionsErrorKeepingTheHostItsEngineStartedSaysSo() {
        signIn()
        deviceLikeLockdown(34)
        HarnessControl.wireGuardConnect = { HarnessControl.hostRunning = true; false }
        assertEquals("wireguard_handshake_timeout", call("connectWireGuard", wireGuardArguments()).await().error)
        eventually("error shown") { published() == "error/wireguard/wireguard_handshake_timeout" }
        HarnessMain.drain()
        assertEquals("error:true", sink.hosts.last())
        assertEquals(true, stateRead()["host_without_tunnel"])
    }

    // Same finding: an engine an unconfirmed stop kept may still hold its tunnel: its ERROR is no host without one.
    @Test fun anErrorThatMayStillHoldItsTunnelSaysNoKeptHost() {
        HarnessControl.hostRunning = true
        retainedEngineAfterStopTimeout()
        HarnessMain.drain()
        assertEquals("error/wireguard/wireguard_stop_timeout", published())
        assertEquals("error:null", sink.hosts.last())
        assertNull(stateRead()["host_without_tunnel"])
    }

    // Same finding: that host gone afterwards (stopped by Android, say: turning off the permanent VPN, or giving it to
    // another app, stops no host whose VPN was never established, review of E1-E3), with no tunnel and no restore,
    // the ERROR is published again without it, and with the view of the system start it was: Flutter no longer
    // offers to stop a host that is gone, and a stop sent all the same still ends it in the app, never in the
    // settings.
    @Test fun theErrorThatKeptItsHostIsPublishedAgainOnceThatHostIsGone() {
        signIn()
        storeTileProfile()
        deviceLikeLockdown(34)
        HarnessControl.hostRunning = true // the host Android started for its permanent VPN
        systemStart()
        eventually("error shown", seconds = 15) { bridge.quickTileState().status == VpnStatus.ERROR }
        settleSystemJob()
        assertEquals("error:true", sink.hosts.last())
        val events = sink.events.size
        HarnessControl.hostRunning = false
        hostDestroyed()
        eventually("published again without its host") { sink.hosts.lastOrNull() == "error:null" }
        HarnessMain.drain()
        assertEquals(events + 1, sink.events.size)
        assertEquals("error/null/system_vpn_resume_unavailable", published())
        assertEquals("what the settings say, as before", null to true, publishedFlags())
        assertNull(stateRead()["host_without_tunnel"])
        assertNull(call("disconnectByUser").await().error)
        eventually("stopped in the app") { bridge.quickTileState().status == VpnStatus.IDLE }
        settleSystemJob()
        Thread.sleep(200)
        HarnessMain.drain()
        assertTrue("the stop opened Android's VPN settings", context.startedActivities.none { it.action == "android.settings.VPN_SETTINGS" })
        assertEquals("idle/null/null", published())
    }

    // Same finding: getState reads the host when asked (Flutter's read on its return to the foreground), whatever
    // the last event said.
    @Test fun aReadOfTheErrorThatKeptItsHostSaysWhatIsLeftNow() {
        signIn()
        storeTileProfile()
        deviceLikeLockdown(34)
        HarnessControl.hostRunning = true // the host Android started for its permanent VPN
        systemStart()
        eventually("error shown", seconds = 15) { bridge.quickTileState().status == VpnStatus.ERROR }
        settleSystemJob()
        assertEquals(true, stateRead()["host_without_tunnel"])
        HarnessControl.hostRunning = false // gone, its callback not handled yet
        assertNull(stateRead()["host_without_tunnel"])
        HarnessControl.hostRunning = true
        assertEquals(true, stateRead()["host_without_tunnel"])
    }

    // VM campaign of 28/11, E3 (Android 14): during Â« Reconnexionâ€¦ Â» of OpenVPN the tile was STATE_UNAVAILABLE,
    // greyed: SystemUI sent no click, so with FuzeVPN the permanent VPN it could not open Android's VPN settings. It
    // is active now, as during a WireGuard recovery, and its click decides as Â« Annuler Â» does in the app: the
    // permanent VPN on (or unknown), Android's VPN settings, the recovery going on; off, the recovery stopped in the
    // app (the tile used to leave it alone: an active tile that does nothing would mislead).
    @Test fun theTileOfAnOpenVpnRecoveryOfThePermanentVpnOpensTheSettingsOnAndroid14() =
        recoveryTileClick(sdk = 34, permanent = true)

    @Test fun theTileOfAnOpenVpnRecoveryOfThePermanentVpnOpensTheSettingsOnAndroid11() =
        recoveryTileClick(sdk = 30, permanent = true)

    @Test fun theTileOfAnOpenVpnRecoveryOfThePermanentVpnOpensTheSettingsOnAndroid17() =
        recoveryTileClick(sdk = 37, permanent = true)

    @Test fun theTileOfAnOpenVpnRecoveryWithoutAPermanentVpnStopsItInTheAppOnAndroid14() =
        recoveryTileClick(sdk = 34, permanent = false)

    @Test fun theTileOfAnOpenVpnRecoveryWithoutAPermanentVpnStopsItInTheAppOnAndroid11() =
        recoveryTileClick(sdk = 30, permanent = false)

    private fun recoveryTileClick(sdk: Int, permanent: Boolean) {
        if (permanent) connectOpenVpnAsThePermanentVpn(sdk)
        else connectOpenVpnOnAndroid(sdk, answered = false to false) { alwaysOnVpnApp = null; alwaysOnVpnLockdown = "0" }
        val service = listeningTile("2:string#4[OpenVPN, Paris]")
        openVpnRecoveryWaitingForANetwork()
        eventually("the recovery's tile") { TileService.updates.lastOrNull() == TILE_RECONNECTING_OPENVPN }
        settleTile()
        HarnessMain.run { service.dispatchClick() }
        assertEquals("SystemUI dropped the click", 0, TileService.droppedClicks.get())
        if (permanent) {
            eventually("the settings opened") { TileService.launches.any { it.endsWith(":android.settings.VPN_SETTINGS") } }
            Thread.sleep(200)
            HarnessMain.drain()
            assertEquals(1, TileService.launches.count { it.endsWith(":android.settings.VPN_SETTINGS") })
            assertEquals("the recovery goes on", RECONNECTING, published())
            assertEquals(VpnProtocol.OPENVPN, bridgeField("activeProtocol"))
            assertTrue("the permanent VPN's host stays", HarnessControl.hostRunning)
            assertEquals(0, HarnessControl.hostStops)
            assertEquals("only the recovery stopped the engine", 1, HarnessControl.openVpnStops)
            com.fuzevpn.android.openvpn.OpenVpnController.network = true
            eventually("the recovery reconnected", seconds = 15) { published() == OPENVPN_CONNECTED }
        } else {
            eventually("stopped in the app") { published() == "idle/null/null" && bridgeField("activeProtocol") == null }
            Thread.sleep(200)
            HarnessMain.drain()
            assertTrue(TileService.launches.toString(), TileService.launches.none { it.contains("VPN_SETTINGS") })
            assertTrue(context.startedActivities.none { it.action == "android.settings.VPN_SETTINGS" })
            assertEquals("stop", HarnessControl.openVpnService.lastOrNull())
            com.fuzevpn.android.openvpn.OpenVpnController.network = true
            Thread.sleep(300)
            assertEquals("nothing reconnected afterwards", 0, HarnessControl.openVpnReconnects)
            assertEquals("idle/null/null", published())
        }
    }

    // Same finding: what a system start shows without a tunnel (here a restart's wait for a network) was greyed too,
    // and its click, which ends that start in the app as Â« Annuler Â» does (userStopEndsSystemRestore), never came.
    @Test fun theTileOfASystemStartsWaitIsClickableAndEndsItInTheApp() {
        skippedWaitAtTheNetworksReturn()
        val service = listeningTile("2:string#5[WireGuard]")
        HarnessMain.run { service.dispatchClick() }
        assertEquals("SystemUI dropped the click", 0, TileService.droppedClicks.get())
        assertStoppedInTheAppWithoutTheSettings()
    }

    // Same finding, what does not change: an explicit connection's handshake keeps its unavailable tile, whose clicks
    // SystemUI drops.
    @Test fun theTileOfAnExplicitConnectionsHandshakeStaysUnavailable() {
        signIn()
        val core = Gate("Core start").also { HarnessControl.openVpnStartGate = it }
        val connect = call("connectOpenVpn", openVpnArguments())
        core.awaitReached()
        try {
            HarnessMain.drain()
            assertEquals("connecting/openvpn/null", published())
            val service = listeningTile("0:string#7[OpenVPN]")
            HarnessMain.run { service.dispatchClick() }
            assertEquals(1, TileService.droppedClicks.get())
        } finally {
            core.open()
        }
        assertNull(connect.await().error)
        eventually("connected delivered") { sink.events.contains(OPENVPN_CONNECTED) }
        assertEquals(0, HarnessControl.openVpnStops)
    }

    // Review of E1-E3 (28/11), the tile below Android 10: a tile has no subtitle there, and the tile of what a system
    // start shows without a tunnel (its wait, its pause), active since E3, rendered Â« FuzeVPN Â» alone, exactly as a
    // connected tunnel's, while no tunnel held the traffic (Android 9, the permanent VPN without lockdown). Its label
    // now says what it does, the connected tunnel's staying Â« FuzeVPN Â». From Android 10 on, its subtitle says it and
    // its label does not change. Renders: Â« state:subtitle label Â» (string ids of fakes/BuildConfig.kt).
    @Test fun onAndroid9TheTileOfASystemStartsWaitSaysItInItsLabelUnlikeAConnectedTunnels() = systemWaitTileLabel(sdk = 28)

    @Test fun onAndroid14TheTileOfASystemStartsWaitSaysItInItsSubtitleItsLabelUnchanged() = systemWaitTileLabel(sdk = 34)

    private fun systemWaitTileLabel(sdk: Int) {
        android.os.Build.VERSION.SDK_INT = sdk
        if (sdk < 29) SharedVpnHost.flags = null to null
        signIn()
        storeTileProfile()
        armResume()
        android.provider.Settings.Secure.readable = true
        android.provider.Settings.Secure.alwaysOnVpnApp = context.packageName
        android.provider.Settings.Secure.alwaysOnVpnLockdown = "0"
        HarnessControl.hostRunning = true // the host Android started for its permanent VPN
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        systemStart()
        eventually("the wait shown") { published() == "connecting/wireguard/system_vpn_restoring" }
        eventually("the wait's notification") {
            HarnessControl.shownNotifications.lastOrNull() == "string#19[WireGuard] / string#18[WireGuard]"
        }
        listeningTile(if (sdk >= 29) "2:string#5[WireGuard]" else "2:null")
        val waiting = renderedTile()
        assertEquals(if (sdk >= 29) "2:string#5[WireGuard] string#2" else "2:null string#5[WireGuard]", waiting)
        if (sdk >= 29) SharedVpnHost.flags = true to false
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("restored", seconds = 10) { sink.events.contains(WIREGUARD_CONNECTED) }
        settleSystemJob()
        val connected = if (sdk >= 29) "2:string#4[WireGuard, Paris] string#2" else "2:null string#2"
        eventually("the tile connected") { renderedTile() == connected }
        assertNotEquals("the wait rendered as a connected tunnel", waiting, connected)
    }

    // Same review: the pause of a restore between two attempts, with a network (the server silent), lets the traffic
    // out without lockdown: on Android 9 its tile says Â« Reconnexionâ€¦ Â» in its label, never Â« FuzeVPN Â» alone.
    @Test fun onAndroid9TheTileOfARestoresPauseSaysItInItsLabel() {
        restorePausedOnAndroid9()
    }

    /** The active tile of a restore between two attempts on Android 9, rendered once. */
    private fun restorePausedOnAndroid9(): VpnQuickTileService {
        android.os.Build.VERSION.SDK_INT = 28
        SharedVpnHost.flags = null to null
        signIn()
        storeTileProfile()
        armResume()
        android.provider.Settings.Secure.readable = true
        android.provider.Settings.Secure.alwaysOnVpnApp = context.packageName
        android.provider.Settings.Secure.alwaysOnVpnLockdown = "0"
        HarnessControl.hostRunning = true // the host Android started for its permanent VPN
        var attempts = 0
        HarnessControl.wireGuardConnect = { attempts++ != 0 } // a handshake timeout, then a connection
        systemStart()
        eventually("the first attempt failed") { attempts == 1 && published() == "connecting/wireguard/system_vpn_restoring" }
        awaitRecoveryPause()
        assertEquals("restoring", bridge.quickTileState().systemProtection["resume_state"])
        assertEquals("string#1 / string#18[WireGuard]", HarnessControl.shownNotifications.last())
        val service = listeningTile("2:null")
        assertEquals("2:null string#6[WireGuard]", renderedTile())
        return service
    }

    // Same review: an OpenVPN recovery's tile on Android 9, active since E3, says Â« Reconnexionâ€¦ Â· OpenVPN Â» in its
    // label; the connected tunnel's says Â« FuzeVPN Â».
    @Test fun onAndroid9TheTileOfAnOpenVpnRecoverySaysItInItsLabel() {
        connectOpenVpnOnAndroid(28, answered = null to null) { alwaysOnVpnApp = null; alwaysOnVpnLockdown = "0" }
        listeningTile("2:null")
        assertEquals("2:null string#2", renderedTile())
        openVpnRecoveryWaitingForANetwork()
        eventually("the recovery's tile") { renderedTile() == "2:null string#6[OpenVPN]" }
    }

    // Review of E1-E3 (28/11): the tile of an OpenVPN recovery, active since E3, is clicked to stop it (no permanent
    // VPN, Android 14), and the recovery ends for good while that click reads the permanent VPN on the main thread
    // (held on that read here). The bridge decided its action again from the tunnel left, none, and connected from
    // the tile's profile: a stop click ended Â« ConnectÃ© Â». A stop stays a stop: nothing connects, the error stays.
    @Test fun aStopClickOnAnOpenVpnRecoveryThatEndsForGoodMeanwhileConnectsNothing() {
        connectOpenVpnOnAndroid(34, answered = false to false) { alwaysOnVpnApp = null; alwaysOnVpnLockdown = "0" }
        val service = listeningTile("2:string#4[OpenVPN, Paris]")
        openVpnRecoveryWaitingForANetwork()
        eventually("the recovery's tile") { TileService.updates.lastOrNull() == TILE_RECONNECTING_OPENVPN }
        settleTile()
        val flags = Gate("main-thread read of the permanent VPN").also { HarnessControl.mainSystemFlagsGate = it }
        HarnessMain.post(Runnable { service.dispatchClick() })
        flags.awaitReached()
        HarnessControl.openVpnCertificate = "missing" // a definitive failure of the recovery's restart
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("the recovery ended for good", seconds = 10) {
            bridge.quickTileState().status == VpnStatus.ERROR && bridgeField("activeProtocol") == null
        }
        assertStopClickConnectsNothing(flags)
    }

    // Same review, the older form of that race: a stop click on a connected tunnel's tile, the tunnel ending for good
    // meanwhile (here OpenVPN's interface revoked, as when another app's VPN takes over): nothing connects either.
    @Test fun aStopClickOnAConnectedTunnelThatEndsForGoodMeanwhileConnectsNothing() {
        connectOpenVpnOnAndroid(34, answered = false to false) { alwaysOnVpnApp = null; alwaysOnVpnLockdown = "0" }
        val service = listeningTile("2:string#4[OpenVPN, Paris]")
        val flags = Gate("main-thread read of the permanent VPN").also { HarnessControl.mainSystemFlagsGate = it }
        HarnessMain.post(Runnable { service.dispatchClick() })
        flags.awaitReached()
        engine().permissionRevoked()
        eventually("the tunnel ended for good", seconds = 10) {
            bridge.quickTileState().status == VpnStatus.ERROR && bridgeField("activeProtocol") == null
        }
        assertStopClickConnectsNothing(flags)
    }

    /** The held stop click released once its tunnel ended for good: no connection from the tile, the error stays. */
    private fun assertStopClickConnectsNothing(flags: Gate) {
        val ended = published()
        HarnessControl.openVpnCertificate = "valid" // a connection from the tile's profile would succeed
        val reconnects = HarnessControl.openVpnReconnects
        val services = HarnessControl.openVpnService.toList()
        flags.open()
        Thread.sleep(1500)
        HarnessMain.drain()
        assertEquals("the stop click connected", ended, published())
        assertNull(bridgeField("activeProtocol"))
        assertEquals(reconnects, HarnessControl.openVpnReconnects)
        assertEquals(services, HarnessControl.openVpnService.toList())
        assertFalse(settledEvents().toString(), settledEvents().last().startsWith("connected/"))
        assertTrue(TileService.launches.toString(), TileService.launches.isEmpty())
    }

    // Review of E1-E3 (28/11), E2 below Android 10: the app stops no host there and a user stop opens Android's VPN
    // settings, which end an established VPN only. The ERROR of an explicit connection whose engine started the common
    // host (no handshake) said that host, and Â« Se dÃ©connecter Â» opened settings that could stop nothing, for that
    // error and, the host staying up to the process's end there, for every later one, also a refusal before any
    // engine. Below Android 10 only the ERROR of a system start's own restore says its host (keptHostSaid).
    @Test fun onAndroid9AnExplicitConnectionsErrorSaysNoHostItsSettingsCouldNotStop() = explicitErrorBelowQ(sdk = 28)

    @Test fun onAndroid8AnExplicitConnectionsErrorSaysNoHostItsSettingsCouldNotStop() = explicitErrorBelowQ(sdk = 26)

    private fun explicitErrorBelowQ(sdk: Int) {
        signIn()
        android.os.Build.VERSION.SDK_INT = sdk
        SharedVpnHost.flags = null to null
        HarnessControl.wireGuardConnect = { HarnessControl.hostRunning = true; false }
        assertEquals("wireguard_handshake_timeout", call("connectWireGuard", wireGuardArguments()).await().error)
        eventually("error shown") { published() == "error/wireguard/wireguard_handshake_timeout" }
        HarnessMain.drain()
        assertTrue("the host its engine started stays", HarnessControl.hostRunning)
        assertEquals("error:null", sink.hosts.last())
        assertNull(stateRead()["host_without_tunnel"])
        // That host stays up to the process's end below Android 10: a later refusal says no host either.
        assertEquals("error/wireguard/wireguard_identity_invalid", explicitConnectionRefused())
        HarnessMain.drain()
        assertEquals("error/wireguard/wireguard_identity_invalid", published())
        assertTrue(HarnessControl.hostRunning)
        assertEquals("error:null", sink.hosts.last())
        assertNull(stateRead()["host_without_tunnel"])
    }

    // Review of E1-E3 (28/11): signed out, then a reboot, Android's start of the permanent VPN keeps its host with
    // the same ERROR (the app shows its welcome page, which now offers Â« Se dÃ©connecter Â» too). Native code ends it
    // in the app without an account session: the host stopped, IDLE, no settings (Android 14).
    @Test fun aSignedOutDevicesKeptHostIsStoppedInTheAppAfterAReboot() {
        signIn()
        storeTileProfile()
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        eventually("connected") { published() == WIREGUARD_CONNECTED }
        assertNotNull(call("storageClearSession", mapOf("reason" to "voluntary")).await().value)
        settleSystemJob()
        processDeath()
        assertNull(SecureKeystoreStore.raw(SecureStorageKeyPolicy.activeUser()))
        deviceLikeLockdown(34)
        HarnessControl.hostRunning = true // Android's start after the reboot
        systemStart()
        eventually("error shown", seconds = 15) { bridge.quickTileState().status == VpnStatus.ERROR }
        settleSystemJob()
        assertEquals("error/null/system_vpn_resume_unavailable", published())
        assertEquals(true, stateRead()["host_without_tunnel"])
        assertNull(call("disconnectByUser").await().error)
        eventually("stopped in the app") { bridge.quickTileState().status == VpnStatus.IDLE && !HarnessControl.hostRunning }
        settleSystemJob()
        assertTrue(context.startedActivities.none { it.action == "android.settings.VPN_SETTINGS" })
        assertEquals(1, HarnessControl.hostStops)
        assertNull(stateRead()["host_without_tunnel"])
    }

    /** getState as Flutter reads it. */
    private fun stateRead(): Map<*, *> = call("getState").await().value as Map<*, *>

    /** The bridge's state, as the events name it. */
    private fun published(): String = bridge.quickTileState().let {
        "${it.status.wireValue}/${it.protocol?.wireValue}/${it.messageCode}"
    }

    /** always_on and lockdown of the state last published (what the app shows). */
    private fun publishedFlags(): Pair<Any?, Any?> = bridge.quickTileState().systemProtection.let { it["always_on"] to it["lockdown"] }

    /** always_on and lockdown as getSystemVpnProtection answers them (Flutter's read before a user stop). */
    private fun readFlags(): Pair<Any?, Any?> = (call("getSystemVpnProtection").await().value as Map<*, *>).let {
        it["always_on"] to it["lockdown"]
    }

    private fun bridgeField(name: String): Any? =
        AndroidVpnBridge::class.java.getDeclaredField(name).apply { isAccessible = true }.get(bridge)

    private fun joinJob(job: kotlinx.coroutines.Job?) {
        if (job != null) kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeout(15_000) { job.join() } }
    }

    /** A WireGuard restart after a death, with no network: it shows its wait, its host in the foreground. */
    private fun waitingWireGuardRestart() {
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        processDeath()
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        processRestart()
        eventually("the wait shown") { published() == "connecting/wireguard/system_vpn_restoring" }
    }

    /**
     * The same wait on Android 14 (the default SDK here), always_on_vpn_lockdown set to [lockdown].
     * The waiting host established no VPN: Android answers it false, knowing nothing.
     */
    private fun waitOnAndroid14(lockdown: String?) {
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        processDeath()
        android.provider.Settings.Secure.alwaysOnVpnLockdown = lockdown
        SharedVpnHost.flags = false to false
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        processRestart()
        eventually("the wait shown") { published() == "connecting/wireguard/system_vpn_restoring" }
    }

    /**
     * Android's own start of the permanent VPN reaching a host, as SharedVpnHost wires onSystemStart:
     * counted in onStartCommand, then posted, and dropped if that host is gone by then ([hostGone]).
     */
    private fun androidStartOnHost(hostGone: Boolean) {
        HarnessControl.systemStarts.incrementAndGet()
        if (!hostGone) HarnessMain.run { bridge.onSystemVpnStart() }
    }

    /**
     * GoBackend.VpnService.onDestroy -> onHostDestroyed, as SharedVpnHost.initialize wires it. Reflective: the
     * entry point of a host gone without a tunnel is new (campaign 28/11, E2).
     */
    private fun hostDestroyed() {
        val release = bridge.holdProcessRestart()
        val event = bridge.captureHostLoss()
        val gone = AndroidVpnBridge::class.java.declaredMethods.firstOrNull {
            it.name == "onVpnHostGoneWithoutTunnel" || it.name.startsWith("onVpnHostGoneWithoutTunnel$")
        }
        HarnessMain.post(Runnable {
            if (event.second) bridge.onVpnHostLost("vpn_host_destroyed", event.first, release)
            else { release(); gone?.invoke(bridge) }
        })
    }

    /** resume_state and resume_error as getSystemVpnProtection answers them. */
    private fun shownResume(): Pair<Any?, Any?> = (call("getSystemVpnProtection").await().value as Map<*, *>).let {
        it["resume_state"] to it["resume_error"]
    }

    /** Connected through [connect] with the permanent VPN off, then on: the restart is armed. */
    private fun armed(connect: () -> String) {
        signIn()
        val connected = connect()
        eventually("connected delivered") { sink.events.contains(connected) }
        SharedVpnHost.flags = true to false
        eventually("restart armed", seconds = 6) { HarnessControl.sentinel.lastOrNull() == true }
    }

    /**
     * The process dies: its scopes, engines and host go, the stored records stay. [leftHost]: the
     * last notification of its host, whose record ActivityManager keeps (HarnessControl model).
     */
    private fun processDeath(leftHost: String? = null) {
        val scopes = listOf("operationScope", "observerScope").map { bridgeField(it) as CoroutineScope }
        scopes.forEach { it.cancel() }
        // Nothing of the dead process acts later: what its cancelled work still runs ends first, its last event included.
        awaitEnded("the dead process's work", scopes.map { it.coroutineContext[kotlinx.coroutines.Job]!! })
        HarnessMain.drain()
        HarnessControl.wireGuardUp = false
        HarnessControl.interfaceOwner = null
        HarnessControl.hostRunning = false
        HarnessControl.orphanedHostNotification = leftHost
        SharedVpnHost.flags = null to null
        retained(null)
        bridge = AndroidVpnBridge.obtain(context)
        HarnessMain.run { AndroidVpnBridge.obtain(context, activity, object : BinaryMessenger {}) }
        HarnessMain.run { bridge.onListen(null, sink) }
        HarnessMain.drain()
        sink.events.clear()
        HarnessControl.notifications.clear()
        HarnessControl.sentinel.clear()
    }

    /** Android 11: the next process starts with its ConnectivityManager on package android. */
    private fun poisonedProcessDeath() {
        android.os.Build.VERSION.SDK_INT = 30
        context.services[ConnectivityManager::class.java] = SystemPackageConnectivityManager()
        try { processDeath() }
        catch (error: SecurityException) { throw AssertionError("building the bridge threw in Application.onCreate", error) }
    }

    /** ActivityManager's sticky restart of the anchor. Reflective: the entry point is new. */
    private fun processRestart() {
        val entry = AndroidVpnBridge::class.java.declaredMethods.firstOrNull {
            it.name == "onProcessRestart" || it.name.startsWith("onProcessRestart$")
        } ?: throw AssertionError("no process-restart entry point")
        HarnessMain.run { entry.invoke(bridge) }
    }

    /** MainActivity.onResume: the app is on screen again. Reflective: the entry point is new. */
    private fun appResumed() {
        val entry = AndroidVpnBridge::class.java.declaredMethods.firstOrNull {
            it.name == "onActivityResumed" || it.name.startsWith("onActivityResumed$")
        } ?: throw AssertionError("no activity-resume entry point")
        HarnessMain.run { entry.invoke(bridge) }
    }

    private fun queueTileBehindARestoreHeldByAKeyRequest(): Pair<CountDownLatch, ResultProbe> {
        signIn()
        storeTileProfile()
        armResume()
        val tileReads = Gate("tile identity").also { HarnessControl.identityGate = it }
        val tile = clickTile()
        tileReads.awaitReached()
        // Admitted, then waiting for a network with its record reserved: the older tile click is held back.
        systemStartWaitingOnceReserved()
        keyHold = Gate("public key").also { HarnessControl.publicKeyGate = it }
        val key = call("getOrCreateWireGuardPublicKey", mapOf("account_id" to ACCOUNT))
        keyHold!!.awaitReached()
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        Thread.sleep(700) // the restore leaves its network wait and queues on the mutex
        tileReads.open()
        Thread.sleep(300) // the tile worker queues behind the restore
        return tile to key
    }

    private var keyHold: Gate? = null

    private fun releaseKeyRequest() { keyHold?.open() }

    private fun retainedEngineAfterStopTimeout() {
        signIn()
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        HarnessControl.wireGuardStopResult = false
        assertEquals("wireguard_stop_timeout", call("disconnect").await().error)
        assertEquals(VpnStatus.ERROR, bridge.quickTileState().status)
    }

    private fun settledEvents(): List<String> { HarnessMain.drain(); return sink.events.toList() }

    /** The events once [last], which [published] may show just before a worker posts it, is the last one delivered. */
    private fun eventsUpTo(last: String): List<String> {
        eventually("$last delivered") { settledEvents().lastOrNull() == last }
        return settledEvents()
    }

    /** An active tile bound in the SystemUI model, rendered once and quiet. */
    private fun listeningTile(expected: String): VpnQuickTileService {
        val service = VpnQuickTileService()
        TileService.systemUi = true
        TileService.bound = service
        HarnessMain.run { service.dispatchStartListening() }
        eventually("tile rendered $expected") { TileService.updates.lastOrNull() == expected }
        settleTile()
        return service
    }

    /** The tile's latest render: Â« state:subtitle label Â». */
    private fun renderedTile(): String = "${TileService.updates.lastOrNull()} ${TileService.labels.lastOrNull()}"

    /** Waits until no render and no listening request happened for 200 ms. */
    private fun settleTile() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        var previous: Pair<Int, Int>? = null
        while (true) {
            HarnessMain.drain()
            val current = TileService.updates.size to TileService.listeningRequests.get()
            if (current == previous) return
            check(System.nanoTime() < deadline) { "tile never settled: ${TileService.updates}" }
            previous = current
            Thread.sleep(200)
        }
    }

    /** The tile's latest snapshot read (main thread only): its completion includes its delivery. */
    private fun pendingTileRead(service: VpnQuickTileService): kotlinx.coroutines.Job {
        val loader = (VpnQuickTileService::class.java.getDeclaredField("snapshotLoader\$delegate")
            .apply { isAccessible = true }.get(service) as Lazy<*>).value
        return QuickTileSnapshotLoader::class.java.getDeclaredField("pending").apply { isAccessible = true }
            .get(loader) as kotlinx.coroutines.Job
    }

    /** Holds the next system start at its first step (its unlock check), before it shows or takes anything. */
    private fun holdNextSystemStart(): Gate {
        val gate = Gate("Android's own start")
        context.services[UserManager::class.java] = object : UserManager() {
            override val isUserUnlocked: Boolean get() { gate.hold(); return true }
        }
        return gate
    }

    private fun systemJob(): kotlinx.coroutines.Job? = AndroidVpnBridge::class.java.getDeclaredField("systemStartJob")
        .apply { isAccessible = true }.get(bridge) as kotlinx.coroutines.Job?

    private fun settleSystemJob(timeoutMillis: Long = 20_000) {
        val job = AndroidVpnBridge::class.java.getDeclaredField("systemStartJob").apply { isAccessible = true }
            .get(bridge) as kotlinx.coroutines.Job?
        if (job != null) kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeout(timeoutMillis) { job.join() } }
        Thread.sleep(100)
        HarnessMain.drain()
    }

    // ----- Stealth mode (furtif contract Â§2.1 to Â§2.3) -----

    // Each engine is a build constant: the answer loads nothing, and without the patched AAR it offers none.
    @Test fun stealthEngineAnswersTheEngineOfTheBuild() {
        assertEquals(mapOf("available" to true, "version" to "26.11.9"), call("stealthEngine").await().value)
        BuildConfig.STEALTH_ENGINE_VERSION = ""
        assertEquals(mapOf("available" to false, "version" to null), call("stealthEngine").await().value)
        assertEquals(true, call("amneziaEngine").await().value)
        BuildConfig.USE_PATCHED_WIREGUARD_AAR = false
        assertEquals(false, call("amneziaEngine").await().value)
    }

    // Flutter hands over the API's raw answer and reads back metadata only: what opens an entry stays
    // in the encrypted store, for the device it was given to.
    @Test fun importedStealthEntriesAreStoredAndReadBackAsMetadataOnly() {
        signIn()
        val imported = stealthImport().await()
        assertNull(imported.error)
        val summary = imported.value as Map<*, *>
        assertEquals(mapOf("refresh_after" to Instant.parse("2099-01-01T00:00:00Z").toEpochMilli(),
            "valid_until" to Instant.parse("2099-01-10T00:00:00Z").toEpochMilli(), "fingerprint" to summary["fingerprint"]), summary)
        val stored = StealthEntries.decode(storedStealth()!!)!!
        assertEquals(listOf(DEVICE, "location-1", "203.0.113.10:51820"), listOf(stored.deviceId, stored.locationId, stored.destination))
        assertEquals(STEALTH_UUID, stored.entries.single().transports.single().uuid)
        val status = call("stealthStatus", mapOf("account_id" to ACCOUNT, "device_id" to DEVICE)).await()
        assertNull(status.error)
        // Exactly these five members: the destination (IPv4:51820) is the node's, not a secret.
        assertEquals(mapOf("location_id" to "location-1", "destination" to "203.0.113.10:51820") + summary, status.value)
        assertEquals(5, (status.value as Map<*, *>).size)
        assertFalse(status.value.toString().contains(STEALTH_UUID) || status.value.toString().contains(STEALTH_KEY))
        // Another device of the account has none.
        val other = call("stealthStatus", mapOf("account_id" to ACCOUNT, "device_id" to "device-2")).await()
        assertNull(other.error)
        assertNull(other.value)
        assertNull(call("storageClearStealthEntries", mapOf("account_id" to ACCOUNT)).await().error)
        assertNull(storedStealth())
        assertNull(call("stealthStatus", mapOf("account_id" to ACCOUNT, "device_id" to DEVICE)).await().value)
        // A record this version cannot read is deleted, and reads as none.
        SecureKeystoreStore.put(SecureStorageKeyPolicy.stealthEntries(ACCOUNT), "{\"version\":2}")
        assertNull(call("stealthStatus", mapOf("account_id" to ACCOUNT, "device_id" to DEVICE)).await().value)
        assertNull(storedStealth())
    }

    @Test fun anImportIsRefusedUnlessValidAndForTheAccountsCurrentDevice() {
        signIn()
        assertEquals("stealth_entries_invalid", stealthImport(stealthPayload().replace("\"chrome\"", "\"firefox\"")).await().error)
        assertEquals("stealth_entries_invalid", stealthImport(stealthPayload(device = "device-2")).await().error)
        // The answer names the device it was asked for, but the account's current device is another one.
        assertEquals("session_operation_cancelled",
            stealthImport(stealthPayload(device = "device-2"), device = "device-2").await().error)
        assertEquals("invalid_arguments", stealthImport(destination = "203.0.113.10:443").await().error)
        assertEquals("invalid_arguments",
            call("storageImportStealthEntries", mapOf("account_id" to ACCOUNT, "device_id" to DEVICE)).await().error)
        assertNull(storedStealth())
        // Not the signed-in account: nothing is written in its scope.
        SecureKeystoreStore.put(SecureStorageKeyPolicy.activeUser(), "account-2")
        assertEquals("session_operation_cancelled", stealthImport().await().error)
        assertNull(storedStealth())
    }

    // A record of an earlier build kept the candidate that won (last_success): this version does not
    // read it. Deleted at its first read, it leaves no entries, for the status as for a connection,
    // until Flutter imports the answer again.
    @Test fun aRecordWithTheCandidateThatWonIsDeletedAndAskedAgain() {
        signIn()
        assertNull(stealthImport().await().error)
        val current = storedStealth()!!
        val earlier = current.dropLast(1) +
            ""","last_success":{"entry_id":"ent_a","transport":"vless-reality-raw","family":"ipv4"}}"""
        assertNull(StealthEntries.decode(earlier))
        SecureKeystoreStore.put(SecureStorageKeyPolicy.stealthEntries(ACCOUNT), earlier)
        assertNull(call("stealthStatus", mapOf("account_id" to ACCOUNT, "device_id" to DEVICE)).await().value)
        assertNull(storedStealth())
        SecureKeystoreStore.put(SecureStorageKeyPolicy.stealthEntries(ACCOUNT), earlier)
        val stealth = wireGuardArguments() + ("transport" to "stealth")
        assertEquals("stealth_entries_unavailable", call("connectWireGuard", stealth).await().error)
        assertNull(storedStealth())
        assertEquals(0, HarnessControl.wireGuardConnects)
        // Asked again: the new answer is stored as this version writes it, and used.
        assertNull(stealthImport().await().error)
        assertEquals(StealthEntries.decode(current)!!.fingerprint, StealthEntries.decode(storedStealth()!!)!!.fingerprint)
        assertFalse(storedStealth()!!.contains("last_success"))
        assertNull(call("connectWireGuard", stealth).await().error)
        assertEquals("connected:stealth", sink.transports.last())
        assertNull(call("disconnect").await().error)
    }

    // The entries name the device they were given to, and hold bearer secrets: they leave with that
    // device and with the session, as its WireGuard key and profile do.
    @Test fun stealthEntriesLeaveWithTheirDeviceAndWithTheSession() {
        signIn()
        val device = SecureStorageKeyPolicy.currentDevice(ACCOUNT)
        assertNull(stealthImport().await().error)
        assertNull(call("storageWriteCurrentDevice", mapOf("account_id" to ACCOUNT, "device_id" to DEVICE)).await().error)
        assertNotNull("the same device keeps its entries", storedStealth())
        assertNull(call("storageWriteCurrentDevice", mapOf("account_id" to ACCOUNT, "device_id" to "device-2")).await().error)
        assertNull(storedStealth())
        assertEquals("device-2", SecureKeystoreStore.raw(device))

        assertNull(stealthImport(stealthPayload(device = "device-2"), device = "device-2").await().error)
        assertNull(call("storageClearCurrentDevice", mapOf("account_id" to ACCOUNT)).await().error)
        assertNull(storedStealth())
        assertNull(SecureKeystoreStore.raw(device))

        SecureKeystoreStore.put(device, DEVICE)
        assertNull(stealthImport().await().error)
        assertNull(call("clearAccountIdentity", mapOf("account_id" to ACCOUNT, "expected_device_id" to DEVICE)).await().error)
        assertNull(storedStealth())

        assertNull(stealthImport().await().error)
        assertEquals(true, (call("storageClearSession", mapOf("reason" to "voluntary")).await().value as Map<*, *>)["session_cleared"])
        assertNull(storedStealth())
    }

    // An import queued behind a connection when the session ends recreates nothing the purge erased.
    @Test fun anImportStillQueuedWhenTheSessionEndsStoresNothing() {
        signIn()
        val gate = Gate("connect").also { HarnessControl.wireGuardConnectGate = it }
        val connecting = call("connectWireGuard", wireGuardArguments())
        gate.awaitReached()
        val importing = stealthImport()
        val ending = call("storageClearSession", mapOf("reason" to "voluntary"))
        val queued = importing.pending
        gate.open()
        assertTrue("the import did not wait for the connection", queued)
        connecting.await()
        assertEquals("session_operation_cancelled", importing.await().error)
        assertEquals(true, (ending.await().value as Map<*, *>)["session_cleared"])
        assertNull(storedStealth())
    }

    // Physical networks only: neither this app's tunnel nor another app's VPN makes a network present,
    // and a network Android's probe could not validate is present all the same.
    @Test fun networkReachabilityReadsThePhysicalNetworksOnly() {
        assertEquals("online", call("networkReachability").await().value)
        ConnectivityManager.capabilities[ConnectivityManager.physical] = NetworkCapabilities.unvalidated
        assertEquals("unvalidated", call("networkReachability").await().value)
        ConnectivityManager.capabilities[ConnectivityManager.physical] = NetworkCapabilities.captivePortal
        assertEquals("captive", call("networkReachability").await().value)
        // A validated cellular network behind that portal: online.
        listNetworks(ConnectivityManager.physical, ConnectivityManager.cellular)
        assertEquals("online", call("networkReachability").await().value)
        // A restricted network (IMS) is no network for the user.
        val ims = CellularNetwork("ims")
        ConnectivityManager.capabilities[ims] = object : NetworkCapabilities() {
            override fun hasCapability(capability: Int) = capability != NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED
        }
        ConnectivityManager.change { physicalNetworks.clear(); physicalNetworks.add(ims); defaultNetwork = null; vpn = Network() }
        assertEquals("offline", call("networkReachability").await().value)
    }

    // Android 11's manager of package android refuses the capabilities: Flutter keeps its own message.
    @Test fun networkReachabilityIsUnknownWhenAndroidRefusesTheCapabilities() {
        poisonedProcessDeath()
        assertEquals("unknown", call("networkReachability").await().value)
    }

    // ----- Stealth tunnel (furtif contract Â§2.3 to Â§2.5) -----

    // A stealth connection goes through the cached entries; the tile and the resume record keep the
    // transport asked for, the entries keep nothing of the candidate that won, and the state says the
    // tunnel's transport.
    @Test fun aStealthConnectionUsesTheCachedEntriesAndKeepsThePreferenceNotTheWinner() {
        signIn()
        assertNull(stealthImport().await().error)
        val imported = storedStealth()
        assertNull(call("connectWireGuard", wireGuardArguments() + ("transport" to "stealth")).await().error)
        eventually("connected delivered") { sink.events.contains(WIREGUARD_CONNECTED) }
        val request = HarnessControl.wireGuardRequests.single()
        assertEquals(WireGuardTransport.STEALTH, request.transport)
        assertEquals("the node's own endpoint", "203.0.113.10:51820", request.endpoint)
        val plan = HarnessControl.wireGuardStealthPlans.single()!!
        assertEquals(StealthEntries.decode(storedStealth()!!)!!.fingerprint, plan.entries.fingerprint)
        assertFalse("no IPv6 default route", plan.ipv6Route)
        assertEquals(1, plan.candidates.size)
        assertEquals("connected:stealth", sink.transports.last())
        assertEquals("stealth", (call("getState").await().value as Map<*, *>)["transport"])
        assertEquals("wireguard", (call("getState").await().value as Map<*, *>)["protocol"])
        val tile = QuickTileProfile.decode(SecureKeystoreStore.raw(SecureStorageKeyPolicy.quickTileProfile())!!)!!
        assertEquals(WireGuardTransport.STEALTH, tile.wireGuardRequest!!.transport)
        assertEquals(tile, registry().snapshot()!!.profile)
        assertEquals("the record is the import's, untouched", imported, storedStealth())
        assertNull(call("disconnect").await().error)
        assertEquals("idle:null", sink.transports.last())
        assertNull((call("getState").await().value as Map<*, *>)["transport"])
    }

    // The notification and the tile name the tunnel's transport as the application does: Â« Stealth Â»
    // through the engine, Â« WireGuard Â» again for the next direct tunnel.
    // Once idle, the tile names the transport its profile asks for: Stealth after a stealth tunnel, WireGuard
    // after a direct one (campaign 15/12).
    @Test fun aStealthTunnelIsNamedStealthByTheNotificationAndTheTile() {
        signIn()
        assertNull(stealthImport().await().error)
        assertNull(call("connectWireGuard", wireGuardArguments() + ("transport" to "stealth")).await().error)
        eventually("connected delivered") { sink.events.contains(WIREGUARD_CONNECTED) }
        assertEquals("string#1 / string#12[Stealth]", HarnessControl.shownNotifications.last())
        listeningTile("2:string#4[Stealth, Paris]")
        assertNull(call("disconnect").await().error)
        eventually("tile shows ready for stealth") { TileService.updates.lastOrNull() == TILE_READY_STEALTH }
        assertNull(call("connectWireGuard", wireGuardArguments() + ("transport" to "direct")).await().error)
        eventually("tile shows connected") { TileService.updates.lastOrNull() == TILE_CONNECTED }
        assertEquals("string#1 / string#12[WireGuard]", HarnessControl.shownNotifications.last())
        assertNull(call("disconnect").await().error)
        eventually("tile shows ready for WireGuard") { TileService.updates.lastOrNull() == TILE_READY }
    }

    // An IPv6 default route on the physical network adds each transport's IPv6 address after its IPv4 one.
    @Test fun anIpv6DefaultRouteAddsTheIpv6CandidatesAfterTheIpv4Ones() {
        signIn()
        assertNull(stealthImport().await().error)
        routeIpv6()
        HarnessControl.wireGuardStealthWinner = 1
        assertNull(call("connectWireGuard", wireGuardArguments() + ("transport" to "stealth")).await().error)
        val plan = HarnessControl.wireGuardStealthPlans.single()!!
        assertTrue(plan.ipv6Route)
        assertEquals(listOf(StealthAddressFamily.IPV4, StealthAddressFamily.IPV6), plan.candidates.map { it.family })
        assertNull(call("disconnect").await().error)
    }

    // stealth-api.md, Â« Ordre d'essai Â»: the node's entry, then the relay's; in each, raw then XHTTP;
    // for each transport, IPv4 then IPv6. The same at the next connection after the relay won: it is
    // the last resort, never the first try.
    @Test fun theConnectionAfterARelayWinStartsWithTheNodeAgain() {
        signIn()
        assertNull(stealthImport(nodeAndRelayPayload()).await().error)
        val imported = storedStealth()
        routeIpv6()
        val order = listOf("node/raw/ipv4", "node/raw/ipv6", "node/xhttp/ipv4", "node/xhttp/ipv6",
            "relay/raw/ipv4", "relay/raw/ipv6", "relay/xhttp/ipv4", "relay/xhttp/ipv6")
        HarnessControl.wireGuardStealthWinner = order.lastIndex
        val stealth = wireGuardArguments() + ("transport" to "stealth")
        assertNull(call("connectWireGuard", stealth).await().error)
        assertEquals(order, candidateNames(HarnessControl.wireGuardStealthPlans.last()!!))
        assertEquals("connected:stealth", sink.transports.last())
        assertNull(call("disconnect").await().error)
        assertEquals("nothing of the win is kept", imported, storedStealth())
        HarnessControl.wireGuardStealthWinner = 0
        assertNull(call("connectWireGuard", stealth).await().error)
        assertEquals(order, candidateNames(HarnessControl.wireGuardStealthPlans.last()!!))
        assertNull(call("disconnect").await().error)
    }

    // The same on an IPv4-only network: the relay's last candidate won, the next connection starts
    // with the node's first.
    @Test fun anIpv4ConnectionAfterARelayWinStartsWithTheNodeAgain() {
        signIn()
        assertNull(stealthImport(nodeAndRelayPayload()).await().error)
        val order = listOf("node/raw/ipv4", "node/xhttp/ipv4", "relay/raw/ipv4", "relay/xhttp/ipv4")
        HarnessControl.wireGuardStealthWinner = order.lastIndex
        val stealth = wireGuardArguments() + ("transport" to "stealth")
        assertNull(call("connectWireGuard", stealth).await().error)
        assertEquals(order, candidateNames(HarnessControl.wireGuardStealthPlans.last()!!))
        assertNull(call("disconnect").await().error)
        HarnessControl.wireGuardStealthWinner = 0
        assertNull(call("connectWireGuard", stealth).await().error)
        assertEquals(order, candidateNames(HarnessControl.wireGuardStealthPlans.last()!!))
        assertEquals("connected:stealth", sink.transports.last())
        assertNull(call("disconnect").await().error)
    }

    // Stealth needs usable entries for this device, location and endpoint, and an engine in the build:
    // refused before anything starts or is shown.
    @Test fun aStealthConnectionWithoutUsableEntriesIsRefusedBeforeAnythingStarts() {
        signIn()
        val stealth = wireGuardArguments() + ("transport" to "stealth")
        assertEquals("stealth_entries_unavailable", call("connectWireGuard", stealth).await().error)
        assertNull(stealthImport(location = "location-2").await().error)
        assertEquals("stealth_entries_unavailable", call("connectWireGuard", stealth).await().error)
        assertNull(stealthImport(destination = "203.0.113.11:51820").await().error)
        assertEquals("stealth_entries_unavailable", call("connectWireGuard", stealth).await().error)
        assertNull(stealthImport().await().error)
        BuildConfig.STEALTH_ENGINE_VERSION = ""
        assertEquals("stealth_engine_unavailable", call("connectWireGuard", stealth).await().error)
        assertEquals(0, HarnessControl.wireGuardConnects)
        assertEquals("invalid_arguments", call("connectWireGuard", wireGuardArguments() + ("transport" to "furtif")).await().error)
        assertEquals("invalid_arguments", call("connectWireGuard", wireGuardArguments() + ("transport" to 1)).await().error)
        assertEquals(0, HarnessControl.wireGuardConnects)
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("connecting/") || it.startsWith("preparing/") })
    }

    // Automatic without usable entries is a direct connection: no plan, the same codes. Its tile keeps "auto".
    @Test fun automaticWithoutEntriesConnectsExactlyAsDirect() {
        signIn()
        HarnessControl.wireGuardConnect = { false }
        assertEquals("wireguard_handshake_timeout",
            call("connectWireGuard", wireGuardArguments() + ("transport" to "auto")).await().error)
        assertEquals(listOf<StealthPlan?>(null), HarnessControl.wireGuardStealthPlans.toList())
        // Without any network present it still answers as a direct connection does.
        ConnectivityManager.change { physicalNetworks.clear(); defaultNetwork = null }
        assertEquals("wireguard_handshake_timeout",
            call("connectWireGuard", wireGuardArguments() + ("transport" to "auto")).await().error)
        ConnectivityManager.reset()
        HarnessControl.wireGuardConnect = { true }
        assertNull(call("connectWireGuard", wireGuardArguments() + ("transport" to "auto")).await().error)
        assertNull(HarnessControl.wireGuardStealthPlans.last())
        assertEquals("connected:null", sink.transports.last())
        val tile = QuickTileProfile.decode(SecureKeystoreStore.raw(SecureStorageKeyPolicy.quickTileProfile())!!)!!
        assertEquals(WireGuardTransport.AUTO, tile.wireGuardRequest!!.transport)
        // Arguments without a transport are the direct connection of every earlier version.
        assertNull(call("disconnect").await().error)
        assertNull(call("connectWireGuard", wireGuardArguments()).await().error)
        assertEquals(WireGuardTransport.DIRECT, HarnessControl.wireGuardRequests.last().transport)
        assertFalse(SecureKeystoreStore.raw(SecureStorageKeyPolicy.quickTileProfile())!!.contains("transport"))
    }

    // Automatic with entries: its code says what was tried; no physical network present says so instead,
    // and a network Android could not validate is present.
    @Test fun automaticFailuresSayWhetherTheStealthEngineWasTriedOrNoNetworkWasThere() {
        signIn()
        assertNull(stealthImport().await().error)
        val auto = wireGuardArguments() + ("transport" to "auto")
        HarnessControl.wireGuardConnect = { false }
        assertEquals("stealth_handshake_timeout", call("connectWireGuard", auto).await().error)
        assertNotNull(HarnessControl.wireGuardStealthPlans.last())
        assertEquals("error/wireguard/stealth_handshake_timeout", settledEvents().last())
        HarnessControl.wireGuardAutoDirectWins = true
        // Nothing got through: no stage counts as blocked, and the direct one starts again.
        assertEquals("wireguard_handshake_timeout", call("connectWireGuard", auto).await().error)
        assertEquals(WireGuardTransport.AUTO, HarnessControl.wireGuardRequests.last().transport)
        HarnessControl.wireGuardAutoDirectWins = false
        ConnectivityManager.capabilities[ConnectivityManager.physical] = NetworkCapabilities.unvalidated
        assertEquals("stealth_handshake_timeout", call("connectWireGuard", auto).await().error)
        ConnectivityManager.change { physicalNetworks.clear(); defaultNetwork = null }
        assertEquals("network_unavailable", call("connectWireGuard", auto).await().error)
        assertEquals("error/wireguard/network_unavailable", settledEvents().last())
        assertEquals("network_unavailable",
            call("connectWireGuard", wireGuardArguments() + ("transport" to "stealth")).await().error)
        // A direct connection keeps its own code, network or not.
        assertEquals("wireguard_handshake_timeout", call("connectWireGuard", wireGuardArguments()).await().error)
        // Every failed start was stopped: nothing of it is left.
        assertEquals(6, HarnessControl.wireGuardConnects)
        assertEquals(6, HarnessControl.wireGuardStops)
        // A win of the node itself (the engine named no candidate) is direct; a win through the
        // engine is published as such. Neither changes the stored entries.
        val imported = storedStealth()
        ConnectivityManager.reset()
        HarnessControl.wireGuardConnect = { true }
        HarnessControl.wireGuardAutoDirectWins = true
        assertNull(call("connectWireGuard", auto).await().error)
        assertEquals("connected:null", sink.transports.last())
        assertNull(call("disconnect").await().error)
        HarnessControl.wireGuardAutoDirectWins = false
        assertNull(call("connectWireGuard", auto).await().error)
        assertEquals("connected:stealth", sink.transports.last())
        assertEquals(imported, storedStealth())
    }

    // The API out of reach: the last validated profile, if it names this account, device and location,
    // with the transport asked for; the tile keeps that preference from then on.
    @Test fun aCachedConnectionUsesTheLastValidatedProfileWithTheTransportAskedFor() {
        signIn()
        fun cached(location: String = "location-1", transport: Any? = "auto", device: String = DEVICE) =
            call("connectCachedWireGuard", buildMap {
                put("account_id", ACCOUNT); put("device_id", device); put("location_id", location)
                if (transport != null) put("transport", transport)
            }).await().error
        assertEquals("cached_profile_unavailable", cached())
        storeTileProfile()
        assertEquals("cached_profile_unavailable", cached(location = "location-2"))
        assertEquals("cached_profile_unavailable", cached(device = "device-2"))
        assertEquals("invalid_arguments", cached(transport = null))
        assertEquals("invalid_arguments", cached(transport = "tor"))
        assertEquals("stealth_entries_unavailable", cached(transport = "stealth"))
        assertEquals(0, HarnessControl.wireGuardConnects)
        assertNull(cached())
        assertEquals(profile.wireGuardRequest!!.copy(transport = WireGuardTransport.AUTO), HarnessControl.wireGuardRequests.single())
        val tile = QuickTileProfile.decode(SecureKeystoreStore.raw(SecureStorageKeyPolicy.quickTileProfile())!!)!!
        assertEquals(WireGuardTransport.AUTO, tile.wireGuardRequest!!.transport)
        assertNull(call("disconnect").await().error)
        assertNull(stealthImport().await().error)
        assertNull(cached(transport = "stealth"))
        assertEquals("connected:stealth", sink.transports.last())
        assertNull(call("disconnect").await().error)
        // An OpenVPN profile is not a WireGuard one.
        SecureKeystoreStore.put(SecureStorageKeyPolicy.quickTileProfile(),
            QuickTileProfile(VpnProtocol.OPENVPN, ACCOUNT, DEVICE, "location-1", "Paris").encode())
        assertEquals("cached_profile_unavailable", cached())
    }

    // The tile reconnects with the transport the profile keeps: stealth without entries asks to open the
    // app, which its click does; automatic without entries connects directly. Idle, it names that transport:
    // Stealth for a stealth profile, WireGuard for an automatic one (campaign 15/12).
    @Test fun theTileFollowsTheProfilesTransport() {
        signIn()
        storeTileProfile(WireGuardTransport.STEALTH)
        listeningTile(TILE_SETUP)
        await(clickTile(), "tile callback")
        assertEquals(listOf<String?>("stealth_entries_unavailable"), tileCallbacks.toList())
        assertTrue(quickTileFailureOpensApplication("stealth_entries_unavailable"))
        assertEquals("an unusable Stealth profile must not prepare the VPN", 0, VpnService.prepareCalls.get())
        assertEquals(0, HarnessControl.wireGuardConnects)
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
        assertNull(stealthImport().await().error)
        eventually("stealth profile offered") { TileService.updates.lastOrNull() == TILE_READY_STEALTH }
        await(clickTile(), "second tile callback")
        assertEquals(listOf("stealth_entries_unavailable", null), tileCallbacks.toList())
        assertEquals(1, VpnService.prepareCalls.get())
        assertNotNull(HarnessControl.wireGuardStealthPlans.single())
        assertEquals("connected:stealth", sink.transports.last())
        assertNull(call("disconnect").await().error)
        eventually("stealth profile ready") { TileService.updates.lastOrNull() == TILE_READY_STEALTH }
        assertNull(call("storageClearStealthEntries", mapOf("account_id" to ACCOUNT)).await().error)
        storeTileProfile(WireGuardTransport.AUTO)
        await(clickTile(), "third tile callback")
        assertEquals(listOf("stealth_entries_unavailable", null, null), tileCallbacks.toList())
        assertEquals(WireGuardTransport.AUTO, HarnessControl.wireGuardRequests.last().transport)
        assertNull(HarnessControl.wireGuardStealthPlans.last())
        assertEquals("connected:null", sink.transports.last())
        assertNull(call("disconnect").await().error)
        eventually("automatic profile ready") { TileService.updates.lastOrNull() == TILE_READY }
    }

    // A restore of a stealth profile whose entries are gone cannot import them: it fails for good and its
    // notification asks for an action, also where the lockdown holds the traffic back.
    @Test fun aStealthRestoreWithoutEntriesAsksForAnActionEvenUnderLockdown() =
        stealthRestoreWithoutEntries(lockdown = true)

    @Test fun aStealthRestoreWithoutEntriesAlsoWarnsAboutTrafficWithoutLockdown() =
        stealthRestoreWithoutEntries(lockdown = false)

    private fun stealthRestoreWithoutEntries(lockdown: Boolean) {
        armed {
            assertNull(stealthImport().await().error)
            assertNull(call("connectWireGuard", wireGuardArguments() + ("transport" to "stealth")).await().error)
            WIREGUARD_CONNECTED
        }
        assertNull(call("storageClearStealthEntries", mapOf("account_id" to ACCOUNT)).await().error)
        processDeath()
        android.provider.Settings.Secure.alwaysOnVpnLockdown = if (lockdown) "1" else "0"
        SharedVpnHost.flags = false to false // no established VPN to ask yet
        systemStart()
        eventually("the restore failed") { published() == "error/wireguard/stealth_entries_unavailable" }
        settleSystemJob()
        assertEquals(1, HarnessControl.wireGuardConnects)
        assertEquals("startProtocol(WIREGUARD,ERROR,reconnecting=false,action=${!lockdown})", HarnessControl.notifications.last())
        val text = if (lockdown) "string#15[WireGuard]" else "string#18[WireGuard]"
        assertEquals("string#9 / $text", HarnessControl.shownNotifications.last())
    }

    // A restore that may go through the stealth engine waits for a network present, not a validated one
    // (the probe may never get through where it is needed), and a stealth timeout is tried again.
    @Test fun aStealthRestoreNeedsANetworkPresentAndTriesAgainAfterAStealthTimeout() {
        armed {
            assertNull(stealthImport().await().error)
            assertNull(call("connectWireGuard", wireGuardArguments() + ("transport" to "stealth")).await().error)
            WIREGUARD_CONNECTED
        }
        processDeath()
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        HarnessControl.wireGuardConnect = { false }
        processRestart()
        eventually("first handshake failed") { HarnessControl.wireGuardConnects == 2 }
        eventually("restoring again") { settledEvents().last() == "connecting/wireguard/system_vpn_restoring" }
        assertNotNull(HarnessControl.wireGuardStealthPlans.last())
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
        HarnessControl.wireGuardConnect = { true }
        eventually("restored after the pause", seconds = 12) { sink.events.contains(WIREGUARD_CONNECTED) }
        settleSystemJob()
        assertEquals(3, HarnessControl.wireGuardConnects)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
        assertEquals("connected:stealth", sink.transports.last())
        assertNull(call("disconnect").await().error)
    }

    // A direct profile still waits for a validated network, as before.
    @Test fun aDirectRestoreStillWaitsForAValidatedNetwork() {
        armed { assertNull(call("connectWireGuard", wireGuardArguments()).await().error); WIREGUARD_CONNECTED }
        processDeath()
        com.fuzevpn.android.openvpn.OpenVpnController.network = false
        processRestart()
        eventually("the wait shown") { published() == "connecting/wireguard/system_vpn_restoring" }
        Thread.sleep(500)
        assertEquals(1, HarnessControl.wireGuardConnects)
        com.fuzevpn.android.openvpn.OpenVpnController.network = true
        eventually("restored", seconds = 10) { sink.events.contains(WIREGUARD_CONNECTED) }
        settleSystemJob()
        assertEquals(2, HarnessControl.wireGuardConnects)
    }

    // A connected stealth tunnel restarts its outbound when its network comes back, then moves to the next
    // candidate while no proof comes; the tunnel and its transport stay.
    @Test fun aStealthTunnelRestartsItsOutboundOnRecoveryAndMovesOnWithoutProof() {
        signIn()
        assertNull(stealthImport().await().error)
        assertNull(call("connectWireGuard", wireGuardArguments() + ("transport" to "stealth")).await().error)
        eventually("connected delivered") { sink.events.contains(WIREGUARD_CONNECTED) }
        Thread.sleep(1_200) // the 1 Hz observer, connected: nothing to restart
        assertTrue(HarnessControl.stealthRestarts.isEmpty())
        val callbacks = (context.services[ConnectivityManager::class.java] as ConnectivityManager).callbacks.toList()
        ConnectivityManager.change { physicalNetworks.clear(); defaultNetwork = null }
        callbacks.forEach { it.onLost(ConnectivityManager.physical) }
        eventually("waiting for a network") { published() == "connecting/wireguard/wireguard_waiting_network" }
        assertTrue(HarnessControl.stealthRestarts.isEmpty())
        ConnectivityManager.change { physicalNetworks.add(ConnectivityManager.physical); defaultNetwork = ConnectivityManager.physical }
        callbacks.forEach { it.onCapabilitiesChanged(ConnectivityManager.physical, NetworkCapabilities()) }
        eventually("recovering") { published() == "connecting/wireguard/wireguard_recovering" }
        eventually("outbound restarted") { HarnessControl.stealthRestarts.toList() == listOf("restart") }
        assertEquals("connecting:stealth", sink.transports.last())
        android.os.SystemClock.advancedMillis += 21_000L
        eventually("next candidate", seconds = 4) { HarnessControl.stealthRestarts.toList() == listOf("restart", "next") }
        assertEquals(1, HarnessControl.wireGuardConnects)
        assertNull(call("disconnect").await().error)
        val restarts = HarnessControl.stealthRestarts.size
        android.os.SystemClock.advancedMillis += 60_000L
        Thread.sleep(1_200)
        assertEquals("nothing after the stop", restarts, HarnessControl.stealthRestarts.size)
    }

    // A second outage ends before the 5 s debounce expires. XHTTP is proven again, so the pending
    // RESTART must not put RAW back under a CONNECTED state supported only by XHTTP's RX.
    @Test fun aStealthProofDuringTheDebounceKeepsTheWorkingCandidate() {
        signIn()
        assertNull(stealthImport(nodeAndRelayPayload()).await().error)
        HarnessControl.wireGuardStealthWinner = 1
        assertNull(call("connectWireGuard", wireGuardArguments() + ("transport" to "stealth")).await().error)
        eventually("connected") { published() == WIREGUARD_CONNECTED }
        val plan = HarnessControl.wireGuardStealthPlans.single()!!
        assertEquals(listOf("node/raw/ipv4", "node/xhttp/ipv4"), candidateNames(plan).take(2))
        fun current() = WireGuardController.current!!.stealthCandidate()
        fun sample() { assertNull(call("getState").await().error) }
        val rx = java.util.concurrent.atomic.AtomicLong(100L)
        HarnessControl.wireGuardStatistics = { TunnelStatistics(receivedBytes = rx.get()) }
        loseAndRecoverThePhysicalNetwork()
        assertEquals(plan.candidates[0], current())
        android.os.SystemClock.advancedMillis += 21_000L
        sample()
        assertEquals(plan.candidates[1], current())
        loseAndRecoverThePhysicalNetwork()
        sample()
        assertEquals(plan.candidates[1], current())
        rx.addAndGet(100L)
        sample()
        assertEquals(WIREGUARD_CONNECTED, published())
        for (elapsed in listOf(6_000L, 30_000L, 120_000L)) {
            android.os.SystemClock.advancedMillis += elapsed
            sample()
            assertEquals(WIREGUARD_CONNECTED, published())
            assertEquals(listOf("restart", "next"), HarnessControl.stealthRestarts.toList())
            assertEquals(plan.candidates[1], current())
        }
        assertTrue(HarnessControl.stealthReturnsToNode.isEmpty())
        assertEquals(0, HarnessControl.wireGuardStops)
        assertNull(call("disconnect").await().error)
    }

    @Test fun lateRxBeforeAStealthSwitchCannotProveTheNextCandidate() {
        signIn()
        assertNull(stealthImport(nodeAndRelayPayload()).await().error)
        assertNull(call("connectWireGuard", wireGuardArguments() + ("transport" to "stealth")).await().error)
        eventually("connected") { published() == WIREGUARD_CONNECTED }
        val controller = WireGuardController.current!!
        val plan = HarnessControl.wireGuardStealthPlans.single()!!
        val rx = java.util.concurrent.atomic.AtomicLong(100L)
        HarnessControl.wireGuardStatistics = { TunnelStatistics(receivedBytes = rx.get()) }
        fun sample() { assertNull(call("getState").await().error) }
        loseAndRecoverThePhysicalNetwork()
        sample()
        assertEquals(plan.candidates[0], controller.stealthCandidate())

        // The last RAW packet reaches WireGuard after the bridge read 100 but before XHTTP takes over.
        controller.beforeStealthSwitch = { rx.set(200L) }
        android.os.SystemClock.advancedMillis += 21_000L
        sample()
        assertEquals(plan.candidates[1], controller.stealthCandidate())
        assertEquals(200L, rx.get())
        repeat(2) {
            sample()
            assertEquals("connecting/wireguard/wireguard_recovering", published())
        }
        rx.incrementAndGet()
        sample()
        assertEquals(WIREGUARD_CONNECTED, published())
        assertNull(call("disconnect").await().error)
    }

    @Test fun anEntryExpiringOnTheWorkerKeepsTheSameStalledRecoveryPolicy() {
        signIn()
        assertNull(stealthImport().await().error)
        assertNull(call("connectWireGuard", wireGuardArguments() + ("transport" to "stealth")).await().error)
        val end = HarnessControl.wireGuardStealthPlans.single()!!.entries.validUntil
        // The bridge reads usable entries. Only the worker sees their deadline pass.
        WireGuardController.current!!.workerNow = { end }
        loseAndRecoverThePhysicalNetwork()
        android.os.SystemClock.advancedMillis += 21_000L
        assertNull(call("getState").await().error)
        assertEquals(STEALTH_STALLED, published())
        android.os.SystemClock.advancedMillis += 6_000L
        loseAndRecoverThePhysicalNetwork(awaitRecovering = false)
        eventually("the expiry still applies on the worker") { published() == STEALTH_STALLED }
        assertTrue(HarnessControl.stealthRestarts.isEmpty())
        assertEquals(0, HarnessControl.wireGuardStops)
        assertTrue(HarnessControl.wireGuardUp)
        assertNull(call("disconnect").await().error)
    }

    // Each restart of a connected stealth tunnel reads the stored entries again: a renewal imported through
    // the tunnel since it connected (a new generation of credentials) is what the recovery tries, with its
    // own persistent keepalive, and the physical network's IPv6 route is the current one, not the connection's.
    @Test fun aStealthRecoveryTriesTheEntriesRenewedSinceTheConnection() {
        signIn()
        assertNull(stealthImport().await().error)
        assertNull(call("connectWireGuard", wireGuardArguments() + ("transport" to "stealth")).await().error)
        eventually("connected delivered") { sink.events.contains(WIREGUARD_CONNECTED) }
        assertFalse("an IPv4-only network at the connection", HarnessControl.wireGuardStealthPlans.single()!!.ipv6Route)
        assertEquals(25, HarnessControl.wireGuardStealthPlans.single()!!.entries.persistentKeepalive)
        val renewed = "7c1d2e3f-4a5b-4c6d-8e9f-0a1b2c3d4e5f"
        assertNull(stealthImport(stealthPayload(uuid = renewed, keepalive = 15)).await().error)
        routeIpv6()
        loseAndRecoverThePhysicalNetwork()
        eventually("outbound restarted") { HarnessControl.stealthRestarts.toList() == listOf("restart") }
        val tried = HarnessControl.stealthRestartCandidates.single()
        assertEquals(listOf(renewed, renewed), tried.map { it.settings.uuid })
        assertEquals(listOf(StealthAddressFamily.IPV4, StealthAddressFamily.IPV6), tried.map { it.family })
        assertEquals(listOf(15), HarnessControl.stealthRestartKeepalives.toList())
        assertEquals(1, HarnessControl.wireGuardConnects)
        assertEquals("connecting:stealth", sink.transports.last())
        assertNull(call("disconnect").await().error)
    }

    // Past valid_until an entry is never tried again (stealth-api.md). A stealth tunnel still proven keeps
    // its outbound, and so does the RESTART entering RECOVERING: that outbound may well reconnect on the new
    // network. Once a whole window passed without proof (the NEXT) and nothing stored is usable, the bridge
    // took the tunnel down itself (stealth_entries_unavailable): without Android's lockdown the traffic then
    // left outside the VPN, and nobody asked for that. The tunnel now stays, with its interface and the
    // outbound in place, and its recovery says that it is stalled: Â« Reconnexionâ€¦ Â» with Â« trafic bloquÃ© Â»,
    // a title that sends to the app, an active tile, the resume record still READY. The engine is never
    // called, and nothing is taken down until the user stops it.
    @Test fun aStealthRecoveryWithoutUsableEntriesKeepsItsTunnelAndSaysSo() {
        armed {
            assertNull(stealthImport().await().error)
            assertNull(call("connectWireGuard", wireGuardArguments() + ("transport" to "stealth")).await().error)
            WIREGUARD_CONNECTED
        }
        assertNull(stealthImport(expiredStealthPayload()).await().error)
        Thread.sleep(1_500) // the 1 Hz observer, connected: the tunnel stays as it is
        assertEquals(WIREGUARD_CONNECTED, published())
        // RECOVERING once the network is back: its RESTART keeps the outbound in place, the tunnel up.
        loseAndRecoverThePhysicalNetwork()
        Thread.sleep(1_500)
        assertEquals("connecting/wireguard/wireguard_recovering", published())
        assertEquals("connecting:stealth", sink.transports.last())
        assertEquals(0, HarnessControl.wireGuardStops)
        assertTrue(HarnessControl.wireGuardUp)
        assertEquals("string#1 / string#16[Stealth]", HarnessControl.shownNotifications.last())
        // A window without proof: the NEXT says that the recovery is stalled, and takes nothing down.
        android.os.SystemClock.advancedMillis += 21_000L
        eventually("the stalled recovery", seconds = 4) { published() == STEALTH_STALLED }
        eventually("the stalled notification") { HarnessControl.shownNotifications.lastOrNull() == "string#9 / string#16[Stealth]" }
        fun stillUp() {
            assertEquals(STEALTH_STALLED, published())
            assertEquals("connecting:stealth", sink.transports.last())
            assertTrue(HarnessControl.stealthRestarts.toList().toString(), HarnessControl.stealthRestarts.isEmpty())
            assertTrue(HarnessControl.stealthReturnsToNode.isEmpty())
            assertEquals(0, HarnessControl.wireGuardStops)
            assertTrue(HarnessControl.wireGuardUp)
            assertEquals(1, HarnessControl.wireGuardConnects)
            assertTrue("a recovery of the tunnel that stays", bridge.quickTileState().isWireGuardRecovery)
            assertEquals("string#9 / string#16[Stealth]", HarnessControl.shownNotifications.last())
            assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()!!.status)
            assertEquals(true, HarnessControl.sentinel.last())
        }
        stillUp()
        assertNotNull("the expired record stays for Flutter to renew", storedStealth())
        // Never an error, never Â« non protÃ©gÃ© Â», no stop asked of the notifier.
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
        assertFalse(HarnessControl.shownNotifications.toString(), HarnessControl.shownNotifications.any { it.contains("string#18") })
        assertFalse(HarnessControl.notifications.toString(), HarnessControl.notifications.any { it == "stop" || it.contains("ERROR") })
        listeningTile("2:string#6[Stealth]")
        // Whatever time passes: the same state, published once, the observer still following the tunnel.
        android.os.SystemClock.advancedMillis += 60_000L
        Thread.sleep(1_500)
        stillUp()
        android.os.SystemClock.advancedMillis += 600_000L
        Thread.sleep(1_500)
        stillUp()
        assertEquals(1, settledEvents().count { it == STEALTH_STALLED })
        // Only the user ends it.
        assertNull(call("disconnect").await().error)
        assertEquals("idle/null/null", published())
        assertEquals(1, HarnessControl.wireGuardStops)
        assertFalse(HarnessControl.wireGuardUp)
        assertFalse(settledEvents().toString(), settledEvents().any { it.startsWith("error/") })
    }

    // Each restart reads the stored entries again, also a stalled one: with entries usable again (a clock
    // set right, an import that got through), the next window tries them, and the recovery is an ordinary
    // one again, then proven.
    @Test fun aStalledStealthRecoveryResumesWithEntriesUsableAgain() {
        signIn()
        assertNull(stealthImport().await().error)
        assertNull(call("connectWireGuard", wireGuardArguments() + ("transport" to "stealth")).await().error)
        eventually("connected delivered") { sink.events.contains(WIREGUARD_CONNECTED) }
        assertNull(stealthImport(expiredStealthPayload()).await().error)
        loseAndRecoverThePhysicalNetwork()
        android.os.SystemClock.advancedMillis += 21_000L
        eventually("the stalled recovery", seconds = 4) { published() == STEALTH_STALLED }
        eventually("the stalled notification") { HarnessControl.shownNotifications.lastOrNull() == "string#9 / string#16[Stealth]" }
        val renewed = "7c1d2e3f-4a5b-4c6d-8e9f-0a1b2c3d4e5f"
        assertNull(stealthImport(stealthPayload(uuid = renewed)).await().error)
        Thread.sleep(1_500) // no window ended yet: nothing is read again
        assertEquals(STEALTH_STALLED, published())
        assertTrue(HarnessControl.stealthRestarts.isEmpty())
        android.os.SystemClock.advancedMillis += 30_000L
        eventually("the renewed entries tried", seconds = 4) { HarnessControl.stealthRestarts.toList() == listOf("next") }
        assertEquals(listOf(renewed), HarnessControl.stealthRestartCandidates.single().map { it.settings.uuid })
        eventually("an ordinary recovery again") { published() == "connecting/wireguard/wireguard_recovering" }
        eventually("connecting:stealth delivered") { sink.transports.lastOrNull() == "connecting:stealth" }
        eventually("the ordinary recovery's notification") { HarnessControl.shownNotifications.lastOrNull() == "string#1 / string#16[Stealth]" }
        assertEquals(0, HarnessControl.wireGuardStops)
        val received = java.util.concurrent.atomic.AtomicLong()
        HarnessControl.wireGuardStatistics = { TunnelStatistics(receivedBytes = received.incrementAndGet()) }
        eventually("proven again", seconds = 5) { published() == WIREGUARD_CONNECTED }
        eventually("connected delivered again") { sink.transports.lastOrNull() == "connected:stealth" }
        eventually("the connected notification") { HarnessControl.shownNotifications.lastOrNull() == "string#1 / string#12[Stealth]" }
        assertEquals(1, HarnessControl.wireGuardConnects)
        assertNull(call("disconnect").await().error)
    }

    // The stall outlives a wait for a network: back in RECOVERING the tunnel says at once that it still has
    // no usable entry, since nothing proved it meanwhile. A proof through the outbound in place ends it: the
    // tunnel is connected again, and its next outage starts as an ordinary recovery.
    @Test fun aStalledStealthRecoverySaysSoAgainAfterANetworkWaitUntilItIsProven() {
        signIn()
        assertNull(stealthImport().await().error)
        assertNull(call("connectWireGuard", wireGuardArguments() + ("transport" to "stealth")).await().error)
        eventually("connected delivered") { sink.events.contains(WIREGUARD_CONNECTED) }
        assertNull(stealthImport(expiredStealthPayload()).await().error)
        loseAndRecoverThePhysicalNetwork()
        android.os.SystemClock.advancedMillis += 21_000L
        eventually("the stalled recovery", seconds = 4) { published() == STEALTH_STALLED }
        val before = eventsUpTo(STEALTH_STALLED).size
        loseAndRecoverThePhysicalNetwork(awaitRecovering = false)
        eventually("stalled again, no window awaited") { published() == STEALTH_STALLED }
        assertEquals(listOf("connecting/wireguard/wireguard_waiting_network", STEALTH_STALLED),
            eventsUpTo(STEALTH_STALLED).drop(before))
        eventually("the wait then the stall shown") { HarnessControl.shownNotifications.toList().takeLast(2) ==
            listOf("string#1 / string#19[Stealth]", "string#9 / string#16[Stealth]") }
        assertEquals(0, HarnessControl.wireGuardStops)
        // The outbound in place carries the tunnel's traffic again: each read sees more received.
        val received = java.util.concurrent.atomic.AtomicLong()
        HarnessControl.wireGuardStatistics = { TunnelStatistics(receivedBytes = received.incrementAndGet()) }
        eventually("proven again", seconds = 5) { published() == WIREGUARD_CONNECTED }
        eventually("connected delivered again") { sink.transports.lastOrNull() == "connected:stealth" }
        eventually("the connected notification") { HarnessControl.shownNotifications.lastOrNull() == "string#1 / string#12[Stealth]" }
        // Its next outage, the entries still expired: an ordinary recovery until a whole window passes.
        HarnessControl.wireGuardStatistics = { TunnelStatistics(receivedBytes = received.get()) }
        loseAndRecoverThePhysicalNetwork()
        Thread.sleep(1_500)
        assertEquals("connecting/wireguard/wireguard_recovering", published())
        assertEquals("string#1 / string#16[Stealth]", HarnessControl.shownNotifications.last())
        assertTrue(HarnessControl.stealthRestarts.isEmpty())
        assertEquals(0, HarnessControl.wireGuardStops)
        assertEquals(1, HarnessControl.wireGuardConnects)
        assertNull(call("disconnect").await().error)
    }

    // A new tunnel may start waiting for a network: it never says the stall of the tunnel before it, also
    // when its own entries expire before its first recovery.
    @Test fun aNewStealthTunnelNeverInheritsTheStallOfTheOneBefore() {
        signIn()
        assertNull(stealthImport().await().error)
        val stealth = wireGuardArguments() + ("transport" to "stealth")
        assertNull(call("connectWireGuard", stealth).await().error)
        eventually("connected delivered") { sink.events.contains(WIREGUARD_CONNECTED) }
        assertNull(stealthImport(expiredStealthPayload()).await().error)
        loseAndRecoverThePhysicalNetwork()
        android.os.SystemClock.advancedMillis += 21_000L
        eventually("the stalled recovery", seconds = 4) { published() == STEALTH_STALLED }
        assertNull(call("disconnect").await().error)
        assertEquals("idle/null/null", published())
        // The next tunnel connects with entries usable again while the network is away: no proof clears
        // anything before its first recovery, which finds its entries expired at its RESTART.
        assertNull(stealthImport().await().error)
        val callbacks = (context.services[ConnectivityManager::class.java] as ConnectivityManager).callbacks.toList()
        ConnectivityManager.change { physicalNetworks.clear(); defaultNetwork = null }
        callbacks.forEach { it.onLost(ConnectivityManager.physical) }
        val before = settledEvents().size
        assertNull(call("connectWireGuard", stealth).await().error)
        eventually("waiting for a network from its start") { published() == "connecting/wireguard/wireguard_waiting_network" }
        eventually("connecting:stealth delivered") { sink.transports.lastOrNull() == "connecting:stealth" }
        assertNull(stealthImport(expiredStealthPayload()).await().error)
        ConnectivityManager.change { physicalNetworks.add(ConnectivityManager.physical); defaultNetwork = ConnectivityManager.physical }
        callbacks.forEach { it.onCapabilitiesChanged(ConnectivityManager.physical, NetworkCapabilities()) }
        eventually("recovering") { published() == "connecting/wireguard/wireguard_recovering" }
        Thread.sleep(1_500)
        assertEquals("connecting/wireguard/wireguard_recovering", published())
        assertFalse(settledEvents().drop(before).toString(), settledEvents().drop(before).contains(STEALTH_STALLED))
        assertEquals("string#1 / string#16[Stealth]", HarnessControl.shownNotifications.last())
        assertTrue(HarnessControl.stealthRestarts.toList().toString(), HarnessControl.stealthRestarts.isEmpty())
        assertEquals(2, HarnessControl.wireGuardConnects)
        // Its own window without proof: stalled in its turn.
        android.os.SystemClock.advancedMillis += 21_000L
        eventually("stalled in its turn", seconds = 4) { published() == STEALTH_STALLED }
        assertEquals(1, HarnessControl.wireGuardStops)
        assertNull(call("disconnect").await().error)
    }

    // Automatique whose stored entries are no longer usable during a recovery: the same tunnel goes back to
    // its node, as an automatic connection without entries is direct, and the recovery follows it as a direct
    // tunnel: published again without Â« Stealth Â», never stopped, the engine never called again.
    @Test fun anAutomaticRecoveryWithoutUsableEntriesGoesBackToTheNode() {
        signIn()
        assertNull(stealthImport().await().error)
        assertNull(call("connectWireGuard", wireGuardArguments() + ("transport" to "auto")).await().error)
        eventually("connected delivered") { sink.events.contains(WIREGUARD_CONNECTED) }
        assertEquals("connected:stealth", sink.transports.last())
        val node = HarnessControl.wireGuardRequests.single().endpoint
        assertNull(stealthImport(expiredStealthPayload()).await().error)
        loseAndRecoverThePhysicalNetwork()
        // The RESTART entering RECOVERING keeps the outbound in place.
        Thread.sleep(1_500)
        assertTrue(HarnessControl.stealthReturnsToNode.isEmpty())
        assertEquals("connecting:stealth", sink.transports.last())
        android.os.SystemClock.advancedMillis += 21_000L
        eventually("back to the node", seconds = 4) { HarnessControl.stealthReturnsToNode.toList() == listOf(node) }
        eventually("published without Stealth") { sink.transports.last() == "connecting:null" }
        assertEquals("connecting/wireguard/wireguard_recovering", published())
        assertTrue(HarnessControl.stealthRestarts.toList().toString(), HarnessControl.stealthRestarts.isEmpty())
        android.os.SystemClock.advancedMillis += 60_000L
        Thread.sleep(1_500)
        assertEquals(listOf(node), HarnessControl.stealthReturnsToNode.toList())
        assertTrue(HarnessControl.stealthRestarts.isEmpty())
        assertEquals(0, HarnessControl.wireGuardStops)
        assertEquals(1, HarnessControl.wireGuardConnects)
        assertNull(call("disconnect").await().error)
    }

    // A stealth tunnel whose entries expired keeps its outbound through the RESTART entering RECOVERING; if
    // that outbound reconnects on the new network before a window without proof ends, the tunnel is proven
    // again and stays up, with its transport, whatever time passes afterwards, and it never said that its
    // recovery was stalled (a proof after that window is
    // aStalledStealthRecoverySaysSoAgainAfterANetworkWaitUntilItIsProven's).
    @Test fun aStealthTunnelWithoutUsableEntriesProvenAgainDuringItsRecoveryStaysUp() {
        signIn()
        assertNull(stealthImport().await().error)
        assertNull(call("connectWireGuard", wireGuardArguments() + ("transport" to "stealth")).await().error)
        eventually("connected delivered") { sink.events.contains(WIREGUARD_CONNECTED) }
        assertNull(stealthImport(expiredStealthPayload()).await().error)
        loseAndRecoverThePhysicalNetwork()
        // The outbound in place carries the tunnel's traffic again: each read sees more received.
        val received = java.util.concurrent.atomic.AtomicLong()
        HarnessControl.wireGuardStatistics = { TunnelStatistics(receivedBytes = received.incrementAndGet()) }
        eventually("proven again", seconds = 5) { published() == WIREGUARD_CONNECTED }
        eventually("connected:stealth delivered") { sink.transports.lastOrNull() == "connected:stealth" }
        android.os.SystemClock.advancedMillis += 60_000L
        Thread.sleep(1_500)
        assertEquals(WIREGUARD_CONNECTED, published())
        assertEquals("connected:stealth", sink.transports.last())
        assertEquals(0, HarnessControl.wireGuardStops)
        assertTrue(HarnessControl.wireGuardUp)
        assertTrue(HarnessControl.stealthRestarts.isEmpty())
        assertFalse(settledEvents().toString(), settledEvents().contains(STEALTH_STALLED))
        assertNull(call("disconnect").await().error)
    }

    // Automatique: a return to the node whose call expired for the bridge while the engine worker completed it.
    // The next refresh sees the tunnel without any stealth candidate: published without Â« Stealth Â», the
    // outbound recovery stopped, nothing more asked of the engine; the tunnel then recovers as a direct one.
    @Test fun anAutomaticReturnToTheNodeThatExpiredYetCompletedIsPublishedWithoutStealth() {
        signIn()
        assertNull(stealthImport().await().error)
        assertNull(call("connectWireGuard", wireGuardArguments() + ("transport" to "auto")).await().error)
        eventually("connected delivered") { sink.events.contains(WIREGUARD_CONNECTED) }
        assertEquals("connected:stealth", sink.transports.last())
        val node = HarnessControl.wireGuardRequests.single().endpoint
        assertNull(stealthImport(expiredStealthPayload()).await().error)
        HarnessControl.stealthReturnExpires = true
        loseAndRecoverThePhysicalNetwork()
        android.os.SystemClock.advancedMillis += 21_000L
        eventually("back to the node", seconds = 4) { HarnessControl.stealthReturnsToNode.toList() == listOf(node) }
        assertFalse("the call expired", HarnessControl.stealthReturnExpires)
        eventually("published without Stealth", seconds = 4) { sink.transports.last() == "connecting:null" }
        assertEquals("connecting/wireguard/wireguard_recovering", published())
        android.os.SystemClock.advancedMillis += 60_000L
        Thread.sleep(1_500)
        assertEquals(listOf(node), HarnessControl.stealthReturnsToNode.toList())
        assertTrue(HarnessControl.stealthRestarts.isEmpty())
        // The direct tunnel proven again: connected, still without Â« Stealth Â».
        val received = java.util.concurrent.atomic.AtomicLong()
        HarnessControl.wireGuardStatistics = { TunnelStatistics(receivedBytes = received.incrementAndGet()) }
        eventually("proven again", seconds = 5) { published() == WIREGUARD_CONNECTED }
        eventually("connected:null delivered") { sink.transports.lastOrNull() == "connected:null" }
        assertEquals(0, HarnessControl.wireGuardStops)
        assertEquals(1, HarnessControl.wireGuardConnects)
        assertNull(call("disconnect").await().error)
    }

    // The main thread stays free while the session's storage is slow.

    /** Runs [entry] on Android's main thread while a storage access is held there: it never waits for it. */
    private fun assertMainThreadFree(what: String, entry: () -> Unit) {
        val done = CountDownLatch(1)
        HarnessMain.post { try { entry() } finally { done.countDown() } }
        assertTrue("$what waits for the held storage access", done.await(3, TimeUnit.SECONDS))
    }

    @Test fun aSlowSessionWriteHoldsNoCommandOnTheMainThread() {
        signIn()
        val write = Gate("session write")
        HarnessControl.slotWriteGate = SecureStorageKeyPolicy.pendingSession() to write
        val stored = call("storageWritePendingSession", mapOf("payload" to PENDING_REGISTRATION))
        val state = ResultProbe()
        val stop = ResultProbe()
        val signOut = ResultProbe()
        try {
            write.awaitReached()
            assertMainThreadFree("getState") { bridge.onMethodCall(MethodCall("getState", null), state) }
            assertEquals("idle", (state.await().value as Map<*, *>)["status"])
            assertMainThreadFree("disconnect") { bridge.onMethodCall(MethodCall("disconnect", null), stop) }
            assertNull(stop.await().error)
            assertMainThreadFree("storageClearSession") { bridge.onMethodCall(MethodCall("storageClearSession", null), signOut) }
            assertTrue("the purge must wait for the write already admitted", signOut.pending)
        } finally { write.open() }
        assertEquals(true, (signOut.await().value as Map<*, *>)["session_cleared"])
        assertNull(stored.await().error)
        assertNull("a write admitted before the end outlived its purge", SecureKeystoreStore.raw(SecureStorageKeyPolicy.pendingSession()))
    }

    @Test fun aSessionStoredWhileItEndsIsErasedAndStaysClosed() {
        signIn()
        val write = Gate("account session write")
        HarnessControl.slotWriteGate = SecureStorageKeyPolicy.accountSession(ACCOUNT) to write
        val other = SESSION.replace("host-test-token", "other-token")
        val stored = call("storageWriteAccountSession", mapOf("account_id" to ACCOUNT, "payload" to other))
        val signOut = ResultProbe()
        try {
            write.awaitReached()
            assertMainThreadFree("storageClearSession") { bridge.onMethodCall(MethodCall("storageClearSession", null), signOut) }
        } finally { write.open() }
        assertEquals("session_operation_cancelled", stored.await().error)
        assertEquals(true, (signOut.await().value as Map<*, *>)["session_cleared"])
        assertNull(SecureKeystoreStore.raw(SecureStorageKeyPolicy.accountSession(ACCOUNT)))
        assertEquals("a session ended during its write was opened again", "quick_tile_session_required", run {
            await(clickTile(), "signed out"); tileCallbacks.single()
        })
    }

    @Test fun aSlowProofRecordHoldsNeitherAStopNorASignOutOfWireGuard() {
        signIn()
        val write = Gate("tile profile write")
        HarnessControl.slotWriteGate = SecureStorageKeyPolicy.quickTileProfile() to write
        val connection = call("connectWireGuard", wireGuardArguments())
        val signOut = ResultProbe()
        try {
            write.awaitReached()
            assertMainThreadFree("getState") { bridge.onMethodCall(MethodCall("getState", null), ResultProbe()) }
            assertMainThreadFree("storageClearSession") { bridge.onMethodCall(MethodCall("storageClearSession", null), signOut) }
        } finally { write.open() }
        assertEquals("session_operation_cancelled", connection.await().error)
        assertEquals(true, (signOut.await().value as Map<*, *>)["session_cleared"])
        assertFalse(settledEvents().toString(), sink.events.contains(WIREGUARD_CONNECTED))
        assertFalse("the engine outlived the session", HarnessControl.wireGuardUp)
        assertNull(SecureKeystoreStore.raw(SecureStorageKeyPolicy.quickTileProfile()))
        assertNull(registry().snapshot())
    }

    @Test fun aSlowProofRecordHoldsNoHostLossOfOpenVpn() {
        signIn()
        val write = Gate("tile profile write")
        HarnessControl.slotWriteGate = SecureStorageKeyPolicy.quickTileProfile() to write
        val connection = call("connectOpenVpn", openVpnArguments())
        try {
            write.awaitReached()
            assertMainThreadFree("the loss of the VPN host") {
                bridge.onVpnHostLost("tun_permission_revoked", bridge.captureHostLoss().first)
            }
        } finally { write.open() }
        assertNotNull(connection.await().error)
        eventually("the revoked tunnel released") { !engine().isConnected() }
        assertFalse(settledEvents().toString(), sink.events.contains(OPENVPN_CONNECTED))
        assertNotEquals("a revoked start armed a restart", SystemVpnResumeStatus.READY, registry().snapshot()?.status)
    }

    // The tunnel is lost between its proof and its publication, while the record is written.
    @Test fun anOpenVpnSessionLostDuringItsRecordArmsNoRestart() {
        signIn()
        val write = Gate("tile profile write")
        HarnessControl.slotWriteGate = SecureStorageKeyPolicy.quickTileProfile() to write
        val connection = call("connectOpenVpn", openVpnArguments())
        try {
            write.awaitReached()
            val lost = Thread { engine().coreReconnectRequired() }.apply { start() }
            lost.join(3_000)
            assertFalse("Core's report waits for the held storage write", lost.isAlive)
        } finally { write.open() }
        assertEquals("openvpn_reconnect_required", connection.await().error)
        assertFalse(settledEvents().toString(), sink.events.contains(OPENVPN_CONNECTED))
        assertNull("a connection never shown as connected armed a restart", registry().snapshot())
    }

    @Test fun anOpenVpnRestoreLostDuringItsRecordStillTriesAgain() {
        armed { connectOpenVpn(); OPENVPN_CONNECTED }
        processDeath()
        val write = Gate("resume record completion")
        val start = Gate("restore start").also { HarnessControl.openVpnStartGate = it }
        systemStart()
        start.awaitReached()
        // Reserved before the engine started: the next write of the record is this proof's.
        HarnessControl.slotWriteGate = SecureStorageKeyPolicy.systemVpnResume() to write
        start.open()
        try {
            write.awaitReached()
            engine().coreReconnectRequired()
        } finally { write.open() }
        eventually("restored by its next attempt", 20) { published() == OPENVPN_CONNECTED }
        settleSystemJob()
        assertEquals(2, HarnessControl.openVpnReconnects)
        assertEquals(SystemVpnResumeStatus.READY, registry().snapshot()?.status)
    }

    // The same loss after that restore renewed the certificate: the reserved record names the replaced
    // identity, and the next attempt must still know the one this restore activated.
    @Test fun aRenewedOpenVpnRestoreLostDuringItsRecordStillTriesAgain() {
        armed { connectOpenVpn(); OPENVPN_CONNECTED }
        processDeath()
        HarnessControl.openVpnCertificate = "expiring"
        val write = Gate("tile profile write")
        val start = Gate("restore start").also { HarnessControl.openVpnStartGate = it }
        systemStart()
        start.awaitReached()
        // The tile already follows the renewed identity: its next write is this proof's.
        HarnessControl.slotWriteGate = SecureStorageKeyPolicy.quickTileProfile() to write
        start.open()
        try {
            write.awaitReached()
            engine().coreReconnectRequired()
        } finally { write.open() }
        eventually("the next attempt ended", 20) { published() == OPENVPN_CONNECTED || published().startsWith("error/") }
        assertEquals("restored by its next attempt", OPENVPN_CONNECTED, published())
        settleSystemJob()
        assertEquals("renewed once", 1, HarnessControl.renewalRequests.size)
        assertEquals(1, HarnessControl.openVpnReconnects)
        val record = registry().snapshot()!!
        assertEquals(SystemVpnResumeStatus.READY, record.status)
        assertEquals(HarnessControl.RENEWED_OPENVPN_IDENTITY, record.identityFingerprint)
    }

    /** The default payload, its refresh_after and valid_until in the past. */
    private fun expiredStealthPayload() = stealthPayload().replace("2099-01-01T00:00:00Z", "2020-01-01T00:00:00Z")
        .replace("2099-01-10T00:00:00Z", "2020-01-10T00:00:00Z").also { assertNotEquals(stealthPayload(), it) }

    /** The physical network goes away, then comes back: a connected WireGuard tunnel enters RECOVERING. */
    private fun loseAndRecoverThePhysicalNetwork(awaitRecovering: Boolean = true) {
        val callbacks = (context.services[ConnectivityManager::class.java] as ConnectivityManager).callbacks.toList()
        ConnectivityManager.change { physicalNetworks.clear(); defaultNetwork = null }
        callbacks.forEach { it.onLost(ConnectivityManager.physical) }
        eventually("waiting for a network") { published() == "connecting/wireguard/wireguard_waiting_network" }
        ConnectivityManager.change { physicalNetworks.add(ConnectivityManager.physical); defaultNetwork = ConnectivityManager.physical }
        callbacks.forEach { it.onCapabilitiesChanged(ConnectivityManager.physical, NetworkCapabilities()) }
        if (awaitRecovering) eventually("recovering") { published() == "connecting/wireguard/wireguard_recovering" }
    }

    private fun storeTileProfile(transport: WireGuardTransport) = SecureKeystoreStore.put(SecureStorageKeyPolicy.quickTileProfile(),
        profile.copy(wireGuardRequest = profile.wireGuardRequest!!.copy(transport = transport)).encode())

    private fun stealthPayload(device: String = DEVICE, uuid: String = STEALTH_UUID, keepalive: Int = 25) = """{"device_id":"$device",
        "wireguard":{"persistent_keepalive":$keepalive},
        "entries":[{"entry_id":"ent_a","address":"198.51.100.24","address_ipv6":"2001:db8::24","port":443,
          "transports":[{"type":"vless-reality-raw","uuid":"$uuid","server_name":"www.exemple-voisin.test",
            "public_key":"$STEALTH_KEY","short_id":"0123456789abcdef","fingerprint":"chrome"}]}],
        "policy":{"max_parallel_connections":3,"order":"as_listed"},
        "refresh_after":"2099-01-01T00:00:00Z","valid_until":"2099-01-10T00:00:00Z"}"""

    /** The group of contract Â§Â« Ordre d'essai Â»: the node's entry, then the relay's, each with both transports. */
    private fun nodeAndRelayPayload(): String {
        fun transports() = """[{"type":"vless-reality-raw","uuid":"$STEALTH_UUID","server_name":"www.exemple-voisin.test",
            "public_key":"$STEALTH_KEY","short_id":"0123456789abcdef","fingerprint":"chrome"},
          {"type":"vless-reality-xhttp","uuid":"$STEALTH_UUID","server_name":"www.exemple-voisin.test",
            "public_key":"$STEALTH_KEY","short_id":"0123456789abcdef","fingerprint":"chrome","path":"/a1_b-2/c","mode":"auto"}]"""
        return """{"device_id":"$DEVICE","wireguard":{"persistent_keepalive":25},
        "entries":[{"entry_id":"node","address":"198.51.100.24","address_ipv6":"2001:db8::24","port":443,"transports":${transports()}},
          {"entry_id":"relay","address":"198.51.100.99","address_ipv6":"2001:db8::99","port":443,"transports":${transports()}}],
        "policy":{"max_parallel_connections":3,"order":"as_listed"},
        "refresh_after":"2099-01-01T00:00:00Z","valid_until":"2099-01-10T00:00:00Z"}"""
    }

    /** "entry/raw|xhttp/ipv4|ipv6" for each candidate of [plan], in the order they are tried. */
    private fun candidateNames(plan: StealthPlan) = plan.candidates.map {
        "${it.entryId}/${it.transport.wireValue.removePrefix("vless-reality-")}/${it.family.wireValue}"
    }

    /** The physical network gets an IPv6 default route. */
    private fun routeIpv6() {
        ConnectivityManager.linkProperties[ConnectivityManager.physical] =
            android.net.LinkProperties(listOf(android.net.RouteInfo(android.net.IpPrefix(java.net.InetAddress.getByName("::")))))
    }

    private fun stealthImport(payload: String = stealthPayload(), device: String = DEVICE, location: String = "location-1",
                              destination: String = "203.0.113.10:51820") = call("storageImportStealthEntries", mapOf(
        "account_id" to ACCOUNT, "device_id" to device, "location_id" to location, "destination" to destination,
        "payload" to payload))

    private fun storedStealth() = SecureKeystoreStore.raw(SecureStorageKeyPolicy.stealthEntries(ACCOUNT))

    private fun retained(value: AndroidVpnBridge?) {
        AndroidVpnBridge::class.java.getDeclaredField("retainedRuntime").apply { isAccessible = true }.set(null, value)
    }

    private fun call(method: String, arguments: Any? = null): ResultProbe {
        val probe = ResultProbe()
        HarnessMain.run { bridge.onMethodCall(MethodCall(method, arguments), probe) }
        return probe
    }

    private fun clickTile(): CountDownLatch {
        val done = CountDownLatch(1)
        HarnessMain.run { bridge.toggleFromQuickTile { code -> tileCallbacks += code; done.countDown() } }
        return done
    }

    private fun systemStart() = HarnessMain.run { bridge.onSystemVpnStart() }

    private fun await(latch: CountDownLatch, what: String) =
        check(latch.await(20, TimeUnit.SECONDS)) { "$what never happened" }

    private fun eventually(what: String, seconds: Long = 8, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "timeout: $what" }
            Thread.sleep(10)
        }
    }

    private fun signIn() {
        SecureKeystoreStore.put(SecureStorageKeyPolicy.activeUser(), ACCOUNT)
        SecureKeystoreStore.put(SecureStorageKeyPolicy.accountSession(ACCOUNT), SESSION)
        SecureKeystoreStore.put(SecureStorageKeyPolicy.currentDevice(ACCOUNT), DEVICE)
        SecureKeystoreStore.put(SecureStorageKeyPolicy.preference(SecureAppPreference.VPN_DISCLOSURE_VERSION),
            VpnDisclosurePolicy.CURRENT_VERSION)
    }

    private fun storeTileProfile() = SecureKeystoreStore.put(SecureStorageKeyPolicy.quickTileProfile(), profile.encode())

    // Split tunneling: the preference by its stored name, and the list the state names.
    private fun excludedAppsSlot() = SecureStorageSlot(SecureKeystoreStore.GLOBAL_SCOPE, "fuzevpn.preference.vpn.excluded_apps")
    private fun publishedExclusions(): Any? = (call("getState").await().value as Map<*, *>)["excluded_apps"]
    private fun publishedSkippedExclusions(): Any? = (call("getState").await().value as Map<*, *>)["skipped_exclusions"]

    private fun registry() = SystemVpnResumeRegistry(
        readRaw = { SecureKeystoreStore.raw(SecureStorageKeyPolicy.systemVpnResume()) },
        writeRaw = { SecureKeystoreStore.put(SecureStorageKeyPolicy.systemVpnResume(), it) },
    )

    /** The registry as it was at [at], to arm a record for an access that has expired since. */
    private fun registryAt(at: Instant) = SystemVpnResumeRegistry(
        readRaw = { SecureKeystoreStore.raw(SecureStorageKeyPolicy.systemVpnResume()) },
        writeRaw = { SecureKeystoreStore.put(SecureStorageKeyPolicy.systemVpnResume(), it) },
        now = { at },
    )

    // The renewal slots by their stored names: the persisted keys are part of the contract.
    private fun refreshSlot() = SecureStorageSlot(SecureKeystoreStore.accountScope(ACCOUNT), "fuzevpn.session.refresh")
    private fun renewalPendingSlot() = SecureStorageSlot(SecureKeystoreStore.accountScope(ACCOUNT), "fuzevpn.session.renewal_pending")

    /** A converted session's access expiring [expiresIn] from now, as the bridge stores it. */
    private fun access(expiresIn: Duration) =
        AccessGrant(RENEWABLE_ACCESS, Instant.now().plus(expiresIn).truncatedTo(ChronoUnit.SECONDS)).encode()

    private fun grant(expiresAt: Instant = FAR_FUTURE) = RefreshGrant(REFRESH, expiresAt.truncatedTo(ChronoUnit.SECONDS)).encode()

    /** Signed in with a converted session whose access expires [accessIn] from now. */
    private fun renewableSignIn(accessIn: Duration) {
        signIn()
        SecureKeystoreStore.put(SecureStorageKeyPolicy.accountSession(ACCOUNT), access(accessIn))
        SecureKeystoreStore.put(refreshSlot(), grant())
    }

    private fun fingerprint(payload: String) = validateSystemVpnSessionPayload(payload, Instant.MIN)!!.fingerprint

    private fun armResume() { registry().arm(profile, SESSION, WireGuardController.IDENTITY) }

    private fun wireGuardArguments(locationName: String = "Paris") = mapOf(
        "account_id" to ACCOUNT, "device_id" to DEVICE, "location_id" to "location-1", "location_name" to locationName,
        "address" to "10.8.0.2/32", "dns" to listOf("10.8.0.1"), "server_public_key" to "server-public-key",
        "endpoint" to "203.0.113.10:51820", "allowed_ips" to listOf("0.0.0.0/0"),
    )

    private fun openVpnArguments() = mapOf(
        "account_id" to ACCOUNT, "device_id" to DEVICE, "location_id" to "location-1", "location_name" to "Paris",
        "address" to "10.9.0.2/32",
    )

    /** An explicit OpenVPN connection whose CONNECTED reached Flutter. */
    private fun connectOpenVpn() {
        signIn()
        assertNull(call("connectOpenVpn", openVpnArguments()).await().error)
        eventually("connected delivered") { sink.events.contains(OPENVPN_CONNECTED) }
    }

    /** Every registered physical-network callback sees one network leave. */
    private fun loseNetwork() {
        (context.services[ConnectivityManager::class.java] as ConnectivityManager).callbacks.forEach { it.onLost(Network()) }
    }

    /** Lists [default] as the system default physical network and [behind] behind it, in one change. */
    private fun listNetworks(default: Network, vararg behind: Network) = ConnectivityManager.change {
        physicalNetworks.apply { clear(); add(default); addAll(behind) }
        defaultNetwork = default
    }

    /** Settled after [losses] signalled losses, each followed by a reconnect that kept the failure retry. */
    private fun assertFollowedNetworkLosses(losses: Int) {
        val events = settledEvents()
        assertEquals(events.toString(), listOf(OPENVPN_CONNECTED) + List(losses) { listOf(RECONNECTING, OPENVPN_CONNECTED) }.flatten(),
            events.filter { it == OPENVPN_CONNECTED || it == RECONNECTING })
        assertEquals(losses, HarnessControl.openVpnNetworkLosses)
        assertEquals(losses, HarnessControl.openVpnReconnects)
        assertFalse("a loss consumed the failure retry", registry().snapshot()!!.recoveryConsumed)
        assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
    }

    /**
     * Without the callback: up to 3 s for each of [completed] looks of the bridge (its poll while
     * OpenVPN is active, an interruption's own) to end. A look reads activeNetworkInfo last and holds
     * recoveryLock throughout: a change made after one wait is compared with that look, never read
     * inside it, and the look awaited by a second wait began after a change made before the first.
     * Not asserted here: a bridge that never looks fails on the loss it never follows.
     */
    private fun awaitNetworkLook(completed: Int = 1) = repeat(completed) {
        val answered = ConnectivityManager.defaultReads.get()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (ConnectivityManager.defaultReads.get() == answered && System.nanoTime() < deadline) Thread.sleep(10)
    }

    private fun engine() = com.fuzevpn.android.openvpn.OpenVpnController.current!!

    private companion object {
        const val ACCOUNT = "account-1"
        const val DEVICE = "device-1"
        const val SESSION = """{"access_token":"host-test-token","expires_at":"2099-01-01T00:00:00Z"}"""
        const val RENEWABLE_ACCESS = "renewable-access"
        const val STEALTH_UUID = "3f9a1c2e-5b7d-4e8f-9a0b-1c2d3e4f5a6b"
        val STEALTH_KEY: String = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { (it * 7 + 3).toByte() })
        /** A WireGuard identity of another key than WireGuardController.IDENTITY. */
        val OTHER_IDENTITY = "c".repeat(64)
        const val REFRESH = "fr1.host-refresh-token"
        val REQUEST_ID = "A".repeat(42) + "Q"
        val FAR_FUTURE: Instant = Instant.parse("2099-01-01T00:00:00Z")
        const val PENDING_REGISTRATION =
            """{"access_token":"pending-token","expires_at":"2099-01-01T00:00:00Z","admission":"registered"}"""
        const val EMOJI = "\uD83C\uDF0D"
        const val PUBLICATIONS = 20
        const val BANK = "org.example.bank"
        const val GAME = "com.example.game"
        const val REMOVED = "org.example.removed"
        const val OPENVPN_CONNECTED = "connected/openvpn/null"
        const val WIREGUARD_CONNECTED = "connected/wireguard/null"
        const val STEALTH_STALLED = "connecting/wireguard/stealth_recovery_stalled"
        const val RECONNECTING = "connecting/openvpn/openvpn_reconnecting"
        /** The notification an OpenVPN recovery shows on its retained TUN (Â« Reconnexionâ€¦ Â· trafic bloquÃ© Â»). */
        const val DEAD_PROCESS_RECONNECTING = "startProtocol(OPENVPN,CONNECTING,reconnecting=true,action=false)"
        const val BERLIN_ENDPOINT = "203.0.113.20:51820"
        // Tile renders are "state:subtitle" (string ids of fakes/BuildConfig.kt).
        const val TILE_BUSY = "0:string#3"
        const val TILE_CONNECTED = "2:string#4[WireGuard, Paris]"
        const val TILE_DISCONNECTING = "0:string#8"
        const val TILE_SETUP = "1:string#9"
        const val TILE_INTERRUPTED = "1:string#10[WireGuard]"
        const val TILE_READY = "1:string#11[WireGuard, Paris]"
        const val TILE_READY_STEALTH = "1:string#11[Stealth, Paris]"
        const val TILE_READY_OPENVPN = "1:string#11[OpenVPN, Paris]"
        /** Â« En attente de rÃ©seau Â· OpenVPN Â» and Â« Reconnexionâ€¦ Â· OpenVPN Â», clickable (campaign 28/11, E1 and E3). */
        const val TILE_WAITING_OPENVPN = "2:string#5[OpenVPN]"
        const val TILE_RECONNECTING_OPENVPN = "2:string#6[OpenVPN]"
        // What the notification shows, Â« title / text Â» (HarnessControl.shownNotifications).
        const val NOTIFICATION_WAITING_OPENVPN = "string#1 / string#19[OpenVPN]"
        const val NOTIFICATION_WAITING_UNPROTECTED_OPENVPN = "string#19[OpenVPN] / string#18[OpenVPN]"
        const val NOTIFICATION_CONNECTING_OPENVPN = "string#1 / string#13[OpenVPN]"
        const val NOTIFICATION_UNPROTECTED_OPENVPN = "string#1 / string#18[OpenVPN]"
        const val NOTIFICATION_CONNECTED_OPENVPN = "string#1 / string#12[OpenVPN]"
        val ACCEPTED_LABELS = mapOf(
            "96 characters" to "P".repeat(96), "48 emoji" to EMOJI.repeat(48), "no-break space" to "Paris\u00A01",
            "accents" to "S\u00E3o Paulo \u2014 Z\u00FCrich", "zero-width space" to "Paris\u00A0\u200B\u00AD",
        )
        val REFUSED_LABELS = mapOf(
            "97 characters" to "P".repeat(97), "16 384 characters" to "P".repeat(16_384), "tab" to "Paris\t02",
            "line feed" to "Paris\n03", "NEL" to "Paris\u008504", "DEL" to "Paris\u007F05", "C1" to "Paris\u009F06",
            "NUL" to "Paris\u000007", "49 emoji" to EMOJI.repeat(49), "empty" to "", "spaces" to "   ",
            "tab only" to "\t", "line feed only" to "\n", "NEL only" to "\u0085", "ideographic space" to "\u3000",
            "no-break space only" to "\u00A0", "spaces around NEL" to " \u0085 ",
        )
    }
}
