package com.fuzevpn.android.stealth

import com.fuzevpn.android.SharedVpnHost

/**
 * The JNI boundary of the stealth engine: Xray-core linked into libwg-go.so by the patched
 * WireGuard AAR, which GoBackend loads. Nothing here loads a library. A build without the engine,
 * or a call before GoBackend loaded it, fails with UnsatisfiedLinkError, which [JniStealthEngine]
 * reports as stealth_engine_unavailable.
 *
 * The Go glue exports Java_com_fuzevpn_android_stealth_XrayNative_* for these static methods and
 * calls [protectSocket] back by name and descriptor: proguard-rules.pro keeps both.
 */
internal object XrayNative {
    /** core.Version() of the linked engine, e.g. "26.11.9". */
    @JvmStatic external fun xrayVersion(): String

    /** The handle (>= 0) of the process's only instance, or a code < 0 (StealthEngine). */
    @JvmStatic external fun xrayStart(config: String): Int

    /** The UDP port of the instance's local entry on 127.0.0.1, or a code < 0. */
    @JvmStatic external fun xrayLocalPort(handle: Int): Int

    /** Replaces the instance's outbound with another candidate: 0, or a code < 0. */
    @JvmStatic external fun xraySwitch(handle: Int, server: String): Int

    /** Stops the instance: bounded, and nothing when it is already stopped. */
    @JvmStatic external fun xrayStop(handle: Int)

    /** Stops any instance of the process, whatever its handle: the safety net. */
    @JvmStatic external fun xrayStopAll()

    /**
     * The UDP datagrams the instance delivered to WireGuard's source since its last start or
     * switch (>= 0), or a code < 0: what proves that a handshake came through the engine.
     */
    @JvmStatic external fun xrayDownlinkPackets(handle: Int): Long

    /**
     * Called by the engine's dialer, on a Go thread, for each socket Xray opens towards an entry:
     * true once the VPN host has taken it out of the tunnel. It never throws into native code:
     * SharedVpnHost reaches GoBackend by reflection, and without a host no socket is protected.
     */
    @JvmStatic
    fun protectSocket(fd: Int): Boolean =
        fd >= 0 && runCatching { SharedVpnHost.current()?.protect(fd) }.getOrNull() == true
}
