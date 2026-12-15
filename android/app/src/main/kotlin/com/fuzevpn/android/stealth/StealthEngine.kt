package com.fuzevpn.android.stealth

import com.fuzevpn.android.VpnNativeException

/**
 * The stealth engine as the WireGuard controller drives it, on its engine thread. Injectable: the
 * controller's tests use a fake. One instance per process at most; its local entry on 127.0.0.1
 * stays bound for the whole tunnel, and a change of candidate replaces its outbound only.
 */
internal interface StealthEngine {
    /** Starts the process's only instance from [config] ([startConfig]): its handle (>= 0), or a code < 0. */
    fun start(config: String): Int

    /** The UDP port of the instance's local entry on 127.0.0.1, or a code < 0. */
    fun localPort(handle: Int): Int

    /** Replaces the instance's outbound with [server] (StealthCandidate.serverConfig): 0, or a code < 0. */
    fun switch(handle: Int, server: String): Int

    /** Stops the instance. Bounded, never throws, and does nothing when it is already stopped. */
    fun stop(handle: Int)

    /** Stops any instance of the process: the safety net before a start and at the controller's start. */
    fun stopAll()

    /**
     * The datagrams the instance delivered to WireGuard's source since its last [start] or
     * successful [switch] (>= 0), counted before WireGuard reads them, or a code < 0. A handshake
     * seen while it is 0 did not come through the current outbound.
     */
    fun downlinkPackets(handle: Int): Long

    companion object {
        /** The channel code of an engine this build lacks, or cannot load. */
        const val UNAVAILABLE = "stealth_engine_unavailable"

        // Codes below zero of start, localPort and switch (furtif contract §1.2).
        const val CONFIG_INVALID = -1
        const val LOCAL_PORT_UNAVAILABLE = -2
        const val START_FAILED = -3
        const val PROTECT_UNAVAILABLE = -4
        const val INSTANCE_EXISTS = -5
        const val UNKNOWN_HANDLE = -6

        /**
         * The configuration of [start]: Xray accepts on its local entry the datagrams of
         * 127.0.0.1:[wireGuardPort] only, and carries them to [destination], the node's WireGuard
         * endpoint, through [server].
         */
        fun startConfig(wireGuardPort: Int, destination: String, server: StealthCandidate): String {
            require(wireGuardPort in 1..65_535 && StealthEntries.isDestination(destination))
            return StealthJson.write(mapOf(
                "wireguard_port" to wireGuardPort,
                "destination" to destination,
                "server" to StealthJson.parse(server.serverConfig()),
            ))
        }
    }
}

/**
 * [StealthEngine] over [XrayNative], for the engine [buildVersion] names: the application's
 * BuildConfig.STEALTH_ENGINE_VERSION. A build without the engine (an empty version: the Maven AAR)
 * never calls JNI. A library without the symbols, or whose engine is not the one this build
 * declares (the version the API was told), answers stealth_engine_unavailable. Stops never fail:
 * without the engine, no instance runs.
 */
internal class JniStealthEngine(private val buildVersion: String) : StealthEngine {
    @Volatile private var verified = false

    private companion object {
        /** Process-wide, as the engine's only instance is: a start was asked of the library. */
        val started = java.util.concurrent.atomic.AtomicBoolean()
    }

    override fun start(config: String): Int {
        if (!verified) {
            if (buildVersion.isEmpty() || linked { XrayNative.xrayVersion() } != buildVersion) {
                throw VpnNativeException(StealthEngine.UNAVAILABLE)
            }
            verified = true
        }
        started.set(true)
        return linked { XrayNative.xrayStart(config) }
    }

    override fun localPort(handle: Int): Int = linked { XrayNative.xrayLocalPort(handle) }

    override fun switch(handle: Int, server: String): Int = linked { XrayNative.xraySwitch(handle, server) }

    override fun stop(handle: Int) = stopping { XrayNative.xrayStop(handle) }

    override fun stopAll() = stopping { XrayNative.xrayStopAll() }

    // Without the engine, nothing came through it: no JNI call.
    override fun downlinkPackets(handle: Int): Long =
        if (buildVersion.isEmpty()) 0L else linked { XrayNative.xrayDownlinkPackets(handle) }

    private inline fun <T> linked(call: () -> T): T = try {
        call()
    } catch (missing: UnsatisfiedLinkError) {
        throw VpnNativeException(StealthEngine.UNAVAILABLE, missing)
    }

    private inline fun stopping(call: () -> Unit) {
        // No instance runs in a process that never started one: no JNI call. At the controller's
        // start, before GoBackend has loaded the library, that call only made Android write an
        // UnsatisfiedLinkError to the log at every start of the process (VM campaigns of 13/12
        // and 14/12, A6).
        if (buildVersion.isEmpty() || !started.get()) return
        try {
            call()
        } catch (_: UnsatisfiedLinkError) {
            // Not loaded, or not linked: no instance can be running.
        }
    }
}
