package com.fuzevpn.android

/** The one public state contract delivered through the EventChannel. */
internal enum class VpnStatus(val wireValue: String) {
    IDLE("idle"),
    AUTHORIZING("authorizing"),
    PREPARING("preparing"),
    CONNECTING("connecting"),
    CONNECTED("connected"),
    DISCONNECTING("disconnecting"),
    ERROR("error"),
}

internal enum class VpnProtocol(val wireValue: String) {
    WIREGUARD("wireguard"),
    OPENVPN("openvpn"),
    ;

    companion object {
        fun fromWireValue(value: String?): VpnProtocol? = entries.firstOrNull { it.wireValue == value }
    }
}

internal data class VpnState(
    val status: VpnStatus = VpnStatus.IDLE,
    val ipFamilies: List<String> = emptyList(),
    val protocol: VpnProtocol? = null,
    val messageCode: String? = null,
    val connectedAtMillis: Long? = null,
    val locationId: String? = null,
    val locationName: String? = null,
    val receivedBytes: Long? = null,
    val sentBytes: Long? = null,
    val latestHandshakeMillis: Long? = null,
    val timestampMillis: Long = System.currentTimeMillis(),
    val sessionTermination: SessionTermination? = null,
    val openVpnRevocation: com.fuzevpn.android.openvpn.OpenVpnRevocationState? = null,
    val systemProtection: Map<String, Any?> = emptyMap(),
    /**
     * With openvpn_renewal_rate_limited: when the API accepts the renewal again (wall clock,
     * milliseconds), so that Flutter can say how long to wait.
     */
    val retryAtMillis: Long? = null,
    /** While CONNECTED: the list of exclusions sent to this tunnel's engine, null if unknown. */
    val excludedApps: List<String>? = null,
    /** Saved exclusions left out at startup because Android could not find the package. */
    val skippedExclusions: List<String> = emptyList(),
    /**
     * With ERROR: a VPN host of this app runs, and no tunnel of this app (the host a restore that failed for
     * good keeps for Android's permanent VPN, or, on Android 10+, the one an explicit connection's engine
     * started). A user stop has that host to end: in the app on Android 10+, in Android's VPN settings on
     * Android 8 and 9, as AndroidVpnBridge's disconnectByUser decides (campaign 28/11, E2), where only the
     * restore's ERROR says so (hostStopOffered). Sent as host_without_tunnel.
     */
    val hostWithoutTunnel: Boolean = false,
    /**
     * A WireGuard tunnel that goes through the stealth engine (its peer points at the engine's local
     * entry): sent as transport "stealth". VpnProtocol stays WIREGUARD.
     */
    val stealth: Boolean = false,
    /** A copy of the TUN actually retained across an OpenVPN restart, when known. */
    val openVpnInterfaceHeld: Boolean? = null,
    /** While an OpenVPN recovery or a system start goes on: the failure that keeps it from ending, once it lasts. Sent as recovery_issue. */
    val recoveryIssue: String? = null,
    /** AmneziaWG shares WireGuard's lifecycle but has its own public protocol and identity. */
    val amnezia: Boolean = false,
) {
    /**
     * The recovery of the WireGuard tunnel the bridge holds (« Reconnexion… »), which its observer
     * follows. stealth_recovery_stalled is that of a tunnel of the Stealth preference that recovered a
     * whole window without proof and without any usable entry: the tunnel and its interface stay, and
     * the state says why it does not come back (AndroidVpnBridge.restartStealthOutboundLocked).
     */
    val isWireGuardRecovery: Boolean get() = protocol == VpnProtocol.WIREGUARD &&
        status == VpnStatus.CONNECTING &&
        messageCode in setOf("wireguard_waiting_network", "wireguard_recovering", "stealth_recovery_stalled")

    /** The OpenVPN recovery of the tunnel the bridge holds (« Reconnexion… »). */
    val isOpenVpnRecovery: Boolean get() = protocol == VpnProtocol.OPENVPN &&
        status == VpnStatus.CONNECTING && messageCode == "openvpn_reconnecting"

    /** What a system start without a tunnel of this app shows between its attempts: its wait for a network, its pause. */
    val isSystemRestore: Boolean get() = status == VpnStatus.CONNECTING && messageCode == "system_vpn_restoring"

    /**
     * A WireGuard recovery, or a system start without a tunnel (its record waiting_network: no usable
     * network at its last look), waiting for a network before its next attempt.
     */
    val isWaitingForNetwork: Boolean get() = isWireGuardRecovery && messageCode == "wireguard_waiting_network" ||
        isSystemRestore && systemProtection["resume_state"] == "waiting_network"

    /** Stable protocol name used by Flutter and the diagnostic snapshot. */
    val channelProtocol: String? get() = protocol?.let {
        if (it == VpnProtocol.WIREGUARD && amnezia) "amneziawg" else it.wireValue
    }

    /** A failed read preserves an unknown first sample or the last successful one. */
    fun withTunnelStatistics(statistics: TunnelStatistics?): VpnState = statistics?.let {
        copy(
            receivedBytes = it.receivedBytes,
            sentBytes = it.sentBytes,
            latestHandshakeMillis = it.latestHandshakeMillis,
        )
    } ?: this

    fun toChannelMap(): Map<String, Any?> = buildMap {
        put("status", status.wireValue)
        if (status == VpnStatus.CONNECTED && ipFamilies.isNotEmpty()) put("ip_families", ipFamilies)
        channelProtocol?.let { put("protocol", it) }
        messageCode?.let { put("message_code", it) }
        connectedAtMillis?.takeIf { it > 0 }?.let { put("connected_at", it) }
        locationId?.let { put("location_id", it) }
        locationName?.let { put("location_name", it) }
        receivedBytes?.takeIf { it >= 0 }?.let { put("received_bytes", it) }
        sentBytes?.takeIf { it >= 0 }?.let { put("sent_bytes", it) }
        latestHandshakeMillis?.takeIf { it > 0 }?.let { put("latest_handshake", it) }
        put("timestamp", timestampMillis)
        put("system_protection", systemProtection)
        sessionTermination?.let { put("session_termination", it.toMap()) }
        openVpnRevocation?.let { put("openvpn_revocation", it.toMap()) }
        retryAtMillis?.takeIf { status == VpnStatus.ERROR && it > 0 }?.let { put("retry_at", it) }
        excludedApps?.takeIf { status == VpnStatus.CONNECTED }?.let {
            put("excluded_apps", it)
            if (skippedExclusions.isNotEmpty()) put("skipped_exclusions", skippedExclusions)
        }
        if (status == VpnStatus.ERROR && hostWithoutTunnel) put("host_without_tunnel", true)
        if (isOpenVpnRecovery) openVpnInterfaceHeld?.let { put("openvpn_interface_held", it) }
        if (isOpenVpnRecovery || isSystemRestore) recoveryIssue?.let { put("recovery_issue", it) }
        if (stealth && !amnezia && protocol == VpnProtocol.WIREGUARD) put("transport", "stealth")
    }
}

internal data class TunnelStatistics(
    val receivedBytes: Long = 0L,
    val sentBytes: Long = 0L,
    val latestHandshakeMillis: Long? = null,
    // Internal to WireGuard recovery. The peer keeps its counters across outbound changes.
    val outboundGeneration: Long = 0L,
)
