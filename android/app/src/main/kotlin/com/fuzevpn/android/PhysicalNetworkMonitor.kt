package com.fuzevpn.android

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.util.Log
import com.fuzevpn.android.openvpn.defaultPhysicalNetwork
import java.net.Inet6Address
import java.util.concurrent.atomic.AtomicLong

/**
 * One physical network inventory for this process. A network may carry a WireGuard
 * handshake even before Android validates it. Only validated networks wake a retry
 * early. Core's protected socket follows the default physical network alone.
 */
internal class PhysicalNetworkMonitor(private val connectivity: ConnectivityManager) {
    val signal = PhysicalNetworkSignal<Network>()
    private val tracker = PhysicalNetworkTracker<Network>()
    private val legacyDefaultNetwork = LegacyDefaultNetworkTracker<Network>()
    private val losses = AtomicLong()
    @Volatile private var lossesAtStart = 0L
    @Volatile private var carrier: Network? = null

    /** Called once, after the process is ready to receive callbacks. */
    fun register(onChange: () -> Unit, onCarrierLost: () -> Unit): Boolean {
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .apply {
                // A VPN owner needs the physical networks even when its UID is routed through the VPN.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setIncludeOtherUidNetworks(true)
            }.build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            private fun report(network: Network, capabilities: NetworkCapabilities? = null) {
                val physical = capabilities?.takeIf(::usable)
                tracker.update(network, physical != null)
                signal.report(network, physical?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true)
                onChange()
            }

            // Always follows onAvailable, which knows nothing of the network (Android 8 and later).
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) =
                report(network, capabilities)

            override fun onLost(network: Network) {
                report(network)
                // Never re-read the inventory here: Android can still list this network (run C).
                // Mobile data beside the Wi-Fi is not Core's carrier. If unknown, count any loss.
                if (carrier.let { it != null && it != network }) return
                losses.incrementAndGet()
                onCarrierLost()
            }
        }
        return try {
            connectivity.registerNetworkCallback(request, callback)
            true
        } catch (_: SecurityException) {
            // Android 11 bind race (vm31i): the manager can be bound to package android for
            // this process's lifetime. Retrying cannot fix it. Legacy readings still work.
            Log.w("FuzeVpnBridge", "Physical network callback refused by Android: network changes are not observed in this process")
            false
        }
    }

    /** At engine start, then when Core opens the socket. A loss during the lookup must count. */
    fun trackSocket(identifyCarrier: Boolean) {
        carrier = null
        lossesAtStart = losses.get()
        if (identifyCarrier) carrier = defaultNetwork()
    }

    /** After CONNECTED is published, either this read or onLost acts. */
    fun lostWhileConnecting(): Boolean {
        // A different default may have arrived just before the socket connected.
        carrier?.let { if (defaultNetwork() != it) carrier = null }
        return losses.get() != lossesAtStart
    }

    fun resetLegacy() = legacyDefaultNetwork.reset()

    // The watcher and Core's failure handler share this look under recoveryLock.
    // A Wi-Fi return may leave cellular listed long after Core's traffic stopped (vm31k).
    // Only the default identifies this handover. Neither read requires a package check.
    @Suppress("DEPRECATION")
    fun legacyLoss(): Boolean {
        val listed: Map<Network, LegacyDefaultNetworkTracker.Reading>
        val default: LegacyDefaultNetworkTracker.Reading?
        try {
            listed = connectivity.allNetworks.mapNotNull { network ->
                connectivity.getNetworkInfo(network)?.let(::legacyReading)?.let { network to it }
            }.toMap()
            // Our VPN's underlying networks are null: this describes the physical default network.
            default = connectivity.activeNetworkInfo?.let(::legacyReading)
        } catch (_: Exception) {
            return false
        }
        val lost = legacyDefaultNetwork.look(listed, default)
        if (lost) losses.incrementAndGet()
        return lost
    }

    @Suppress("DEPRECATION")
    private fun legacyReading(info: android.net.NetworkInfo): LegacyDefaultNetworkTracker.Reading? =
        if (info.type == ConnectivityManager.TYPE_VPN) null else LegacyDefaultNetworkTracker.Reading(
            info.type, info.extraInfo, when (info.detailedState) {
                android.net.NetworkInfo.DetailedState.CONNECTED, android.net.NetworkInfo.DetailedState.SUSPENDED -> LegacyDefaultNetworkTracker.State.FOLLOWED
                android.net.NetworkInfo.DetailedState.BLOCKED -> LegacyDefaultNetworkTracker.State.BLOCKED
                else -> LegacyDefaultNetworkTracker.State.OTHER
            },
        )

    private fun usable(capabilities: NetworkCapabilities) =
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)

    private fun physical(network: Network) = connectivity.getNetworkCapabilities(network)?.takeIf(::usable)

    // Each consumer decides how to handle a refused capability read (Android 11).
    private inline fun <T> read(block: () -> T): T? = try { block() } catch (_: Exception) { null }

    fun defaultNetwork() = connectivity.defaultPhysicalNetwork()
    fun activeNetwork() = read { connectivity.activeNetwork?.takeIf { physical(it) != null } }
    fun snapshot() = tracker.snapshot()

    /** IO worker only. A failed read or one overtaken by a callback cannot confirm the cached inventory. */
    @Suppress("DEPRECATION")
    fun refreshInventory(): Boolean {
        val generation = tracker.snapshot().generation
        val networks = read { connectivity.allNetworks.filterTo(mutableSetOf()) { physical(it) != null } } ?: return false
        return tracker.reconcile(generation, networks)
    }

    fun reconcile(): PhysicalNetworkSnapshot {
        refreshInventory()
        return tracker.snapshot()
    }

    /** Stealth contract §0: unvalidated and unknown both allow an attempt. */
    @Suppress("DEPRECATION")
    fun present() = read { connectivity.allNetworks.any { physical(it) != null } } ?: true

    @Suppress("DEPRECATION")
    fun hasIpv6Route() = read {
        connectivity.allNetworks.any { network ->
            physical(network) != null && connectivity.getLinkProperties(network)?.routes?.any {
                it.isDefaultRoute && it.destination.address is Inet6Address
            } == true
        }
    } == true

    @Suppress("DEPRECATION")
    fun reachability(): String = NetworkReachability.of(read {
        connectivity.allNetworks.mapNotNull { network ->
            physical(network)?.let {
                NetworkReachability.Reading(
                    validated = it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                    captivePortal = it.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL),
                )
            }
        }
    })
}
