package com.fuzevpn.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.AssumptionViolatedException
import org.junit.Test
import org.junit.runner.RunWith

/** Real Android network changes exercise the process-retained bridge without
 * Flutter, API requests, keys, or a real VPN. Only an isolated test package may
 * inject a synthetic established tunnel; installed FuzeVPN data is untouched. */
@RunWith(AndroidJUnit4::class)
class WireGuardNetworkObservationInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private fun shell(command: String): String = instrumentation.uiAutomation
        .executeShellCommand(command).use { descriptor ->
            android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().readText().trim()
        }
    private fun field(owner: Any, name: String): Any? =
        owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner)
    private fun set(bridge: AndroidVpnBridge, name: String, value: Any?) =
        AndroidVpnBridge::class.java.getDeclaredField(name).apply { isAccessible = true }.set(bridge, value)
    private fun invoke(bridge: AndroidVpnBridge, name: String) =
        AndroidVpnBridge::class.java.getDeclaredMethod(name).apply { isAccessible = true }.invoke(bridge)
    private fun await(label: String, timeout: Long = 15_000, predicate: () -> Boolean) {
        val deadline = android.os.SystemClock.elapsedRealtime() + timeout
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            if (predicate()) return
            Thread.sleep(100)
        }
        fail(label)
    }
    @Suppress("DEPRECATION")
    @Test fun physicalOutageIsObservedWithoutFlutterOrAnActiveCommand() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assumeTrue("Requires the isolated recovery test APK", context.packageName == "com.fuzevpn.recoverytest")
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        // `am instrument` right after a VPN teardown can hit the Android 11 bind race (campaign
        // vm31i): this process's ConnectivityManager then answers for package android, refuses
        // capabilities, and the bridge has no physical callback. Nothing is observable: skip.
        fun hasPhysical() = connectivity.allNetworks.any { network ->
            val capabilities = try {
                connectivity.getNetworkCapabilities(network)
            } catch (refused: SecurityException) {
                throw AssumptionViolatedException("Network capabilities refused in this process", refused)
            }
            capabilities?.let {
                it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                    it.hasCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED) &&
                    it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
            } == true
        }
        val bridge = AndroidVpnBridge.obtain(context)
        assumeTrue("Physical network callback refused in this process",
            field(bridge, "physicalCallbackRegistered") == true)
        // Without a certain initial state, the radios could not be put back: nothing is changed. They are
        // restored outside the block that cleans the bridge, whatever the test or that cleanup threw.
        val radios = DeviceRadios.read(shell = ::shell)
            ?: throw AssumptionViolatedException("Wi-Fi or mobile data setting unreadable on this device")
        radios.use { try {
            radios.setAll(true)
            await("No initial physical network", 30_000) { hasPhysical() }
            @Suppress("UNCHECKED_CAST")
            val tracker = field(field(bridge, "physicalNetworks")!!, "tracker") as PhysicalNetworkTracker<Network>
            val parcel = android.os.Parcel.obtain()
            val phantom = try {
                parcel.writeInt(999_999)
                parcel.setDataPosition(0)
                Network.CREATOR.createFromParcel(parcel)
            } finally { parcel.recycle() }
            tracker.update(phantom, true) // entry with no possible matching callback
            val instance = field(bridge, "tunnelInstanceEpoch") as AtomicLong
            instance.set(100)
            set(bridge, "activeSessionEpoch", (field(bridge, "sessionLifecycle") as SessionLifecycle).ticket())
            set(bridge, "activeProtocol", VpnProtocol.WIREGUARD)
            set(bridge, "currentState", VpnState(status = VpnStatus.CONNECTED, protocol = VpnProtocol.WIREGUARD))
            val policy = field(bridge, "wireGuardRecovery") as WireGuardRecoveryPolicy
            policy.start(instance.get(), tracker.snapshot())
            assertTrue(policy.tracks(instance.get()))
            invoke(bridge, "startWireGuardRecoveryObserverLocked")
            // A preparation command changes this counter without ending the
            // established tunnel. Its connectivity observer must keep running.
            (field(bridge, "tunnelRequestEpoch") as AtomicLong).incrementAndGet()
            Thread.sleep(1_500)
            assertEquals(VpnStatus.CONNECTED, bridge.quickTileState().status)
            radios.setAll(false)
            await("Physical networks still present") { !hasPhysical() }
            await("Bridge stayed connected without a network") {
                bridge.quickTileState().messageCode == "wireguard_waiting_network"
            }
            Thread.sleep(31_000)
            assertEquals(VpnStatus.CONNECTING, bridge.quickTileState().status)
            assertEquals("wireguard_waiting_network", bridge.quickTileState().messageCode)
            radios.setAll(true)
            await("Physical network did not return", 30_000) { hasPhysical() }
            await("Bridge did not start verification") {
                bridge.quickTileState().messageCode == "wireguard_recovering"
            }
            Thread.sleep(2_000)
            assertEquals("Network availability alone is not peer proof", "wireguard_recovering",
                bridge.quickTileState().messageCode)
        } finally {
            invoke(bridge, "stopWireGuardRecoveryLocked")
            set(bridge, "activeProtocol", null)
            set(bridge, "currentState", VpnState())
        } }
    }
}
