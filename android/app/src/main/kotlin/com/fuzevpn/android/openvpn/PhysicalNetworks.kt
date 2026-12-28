package com.fuzevpn.android.openvpn

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build

/**
 * A validated physical network this app may bind to. A network Android
 * only keeps up in the background (mobile data beside Wi-Fi) refuses the
 * socket of an ordinary app, so the system default physical network is
 * preferred: under our VPN, the legacy active network info describes it.
 * On Android 11 the process's ConnectivityManager can refuse every
 * capability read (see AndroidVpnBridge.physicalCallbackRegistered): that
 * default is then found through the legacy readings alone, which have no
 * package check. Shared with the session renewal (SessionRenewalApi).
 */
@Suppress("DEPRECATION")
internal fun ConnectivityManager.physicalApiNetwork(): Network? = try {
    val connectivity = this
    val default = connectivity.activeNetworkInfo?.takeIf { it.type != ConnectivityManager.TYPE_VPN && it.isConnected }
    try {
        val usable = connectivity.allNetworks.filter { network ->
            connectivity.getNetworkCapabilities(network)?.let { capabilities ->
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                    capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED) &&
                    capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                    (Build.VERSION.SDK_INT < Build.VERSION_CODES.P ||
                        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_FOREGROUND))
            } == true
        }
        usable.firstOrNull { default != null && connectivity.getNetworkInfo(it)?.type == default.type }
            ?: usable.firstOrNull()
    } catch (_: SecurityException) {
        if (default == null) null
        else connectivity.allNetworks.firstOrNull { network ->
            connectivity.getNetworkInfo(network)?.let { it.type == default.type && it.isConnected } == true
        }
    }
} catch (_: Exception) {
    null
}

/**
 * The physical network Android gives an ordinary socket, OpenVPN's own included, whether it is validated or not. The
 * legacy active network info tells its type only (see [physicalApiNetwork]): null when several networks have that type,
 * as when nothing can be read. Mobile data listed beside the Wi-Fi is never it.
 */
@Suppress("DEPRECATION")
internal fun ConnectivityManager.defaultPhysicalNetwork(): Network? = try {
    val type = activeNetworkInfo?.type?.takeIf { it != ConnectivityManager.TYPE_VPN }
    if (type == null) null else allNetworks.filter { network ->
        getNetworkInfo(network)?.type == type && getNetworkCapabilities(network)?.let {
            it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
        } == true
    }.singleOrNull()
} catch (_: Exception) {
    null
}
