package com.fuzevpn.android

/**
 * What the physical networks offer, for Flutter to tell « no network » from « FuzeVPN does not
 * answer from this network » (networkReachability). Only physical networks are read (NOT_VPN, as
 * physicalNetworkUsable): this app's tunnel, or another app's VPN, never makes a network present.
 */
internal object NetworkReachability {
    const val OFFLINE = "offline"
    const val CAPTIVE = "captive"
    const val UNVALIDATED = "unvalidated"
    const val ONLINE = "online"
    /** The capabilities could not be read (the Android 11 manager of package android): Flutter keeps its message. */
    const val UNKNOWN = "unknown"

    /** One usable physical network, as its capabilities describe it. */
    data class Reading(val validated: Boolean, val captivePortal: Boolean)

    /**
     * The best that one network offers: a validated network makes the device online whatever the
     * others are; failing one, a captive portal is what the user can act on. A network that is
     * neither (Android's probe failed or is blocked, as in the countries the stealth mode is for)
     * is unvalidated: present all the same.
     */
    fun of(readings: List<Reading>?): String = when {
        readings == null -> UNKNOWN
        readings.isEmpty() -> OFFLINE
        readings.any { it.validated } -> ONLINE
        readings.any { it.captivePortal } -> CAPTIVE
        else -> UNVALIDATED
    }
}
