package com.fuzevpn.android

import android.content.Context
import com.fuzevpn.android.stealth.StealthCandidate

// Data types copied from WireGuardController.kt: the engine itself needs GoBackend.
internal data class WireGuardRequest(
    val accountId: String,
    val deviceId: String,
    val locationId: String,
    val locationName: String,
    val address: String,
    val dns: List<String>,
    val serverPublicKey: String,
    val endpoint: String,
    val allowedIps: List<String>,
    val network: TunnelNetworkSpec = TunnelNetworkSpec.ipv4(address, allowedIps),
    val transport: WireGuardTransport = WireGuardTransport.DIRECT,
) {
    init {
        require(TunnelNetworkSpec.numericAddress(address.substringBefore('/')).address.size == 4)
        require(network.addresses.first() == TunnelNetworkSpec.ipv4(address, listOf("0.0.0.0/0")).addresses.first())
        require(allowedIps == network.allowedIps)
        require(dns.isNotEmpty() && dns.size <= 8 && dns.all { TunnelNetworkSpec.numericAddress(it).address.size == 4 })
        require(endpoint.endsWith(":51820") && TunnelNetworkSpec.numericAddress(endpoint.removeSuffix(":51820")).address.size == 4)
    }
}

internal class VpnNativeException(val code: String, cause: Throwable? = null) : Exception(code, cause)

/** Engine double with the API used by AndroidVpnBridge; behaviour comes from HarnessControl. */
internal class WireGuardController(
    @Suppress("UNUSED_PARAMETER") context: Context,
    @Suppress("UNUSED_PARAMETER") secureStore: SecureKeystoreStore,
    private val onUnexpectedTunnelDown: () -> Unit,
) {
    init { current = this }

    /** The backend reports the tunnel down on its own, as after a revocation or a crash of wireguard-go. */
    fun tunnelWentDown() {
        HarnessControl.wireGuardUp = false
        onUnexpectedTunnelDown()
    }

    fun getOrCreatePublicKey(accountId: String): String {
        HarnessControl.publicKeyGate?.let { gate -> HarnessControl.publicKeyGate = null; gate.hold() }
        HarnessControl.publicKeyFailure?.let { throw VpnNativeException(it) }
        return "fake-public-key"
    }
    fun existingIdentityFingerprint(accountId: String): String {
        HarnessControl.identityGate?.let { gate -> HarnessControl.identityGate = null; gate.hold() }
        HarnessControl.identityFailure?.let { throw VpnNativeException(it) }
        return IDENTITY
    }
    fun currentConnectionIdentityFingerprint(accountId: String): String = IDENTITY
    fun connect(
        request: WireGuardRequest,
        excludedApplications: List<String> = emptyList(),
        isCurrent: () -> Boolean = { true },
        requireExistingIdentity: Boolean = false,
        timing: NativeConnectionTiming.TraceContext? = null,
        stealth: StealthPlan? = null,
    ): Boolean {
        // As the engine: STEALTH without usable entries is refused before anything starts.
        val plan = stealth?.takeIf { request.transport != WireGuardTransport.DIRECT }
        if (request.transport == WireGuardTransport.STEALTH && plan == null) throw VpnNativeException("stealth_entries_unavailable")
        if (!isCurrent()) throw VpnNativeException("session_operation_cancelled")
        HarnessControl.wireGuardExclusions += excludedApplications
        HarnessControl.wireGuardRequests += request
        HarnessControl.wireGuardStealthPlans += plan
        HarnessControl.wireGuardConnects++
        HarnessControl.wireGuardUp = true
        stealthCandidates = plan?.candidates.orEmpty()
        stealthCandidate = null
        HarnessControl.wireGuardConnectGate?.let { gate -> HarnessControl.wireGuardConnectGate = null; gate.hold() }
        val connected = HarnessControl.wireGuardConnect(isCurrent)
        // STEALTH starts through the engine; AUTO reaches it only once its direct window failed.
        val throughEngine = plan != null &&
            (request.transport == WireGuardTransport.STEALTH || !HarnessControl.wireGuardAutoDirectWins)
        stealthAttempted = throughEngine
        if (!connected) HarnessControl.wireGuardUp = false
        else if (throughEngine) stealthCandidate = plan!!.candidates[HarnessControl.wireGuardStealthWinner]
        return connected
    }
    @Volatile private var stealthAttempted = false
    @Volatile private var stealthCandidate: StealthCandidate? = null
    @Volatile private var stealthCandidates: List<StealthCandidate> = emptyList()
    fun stealthAttempted(): Boolean = stealthAttempted
    fun stealthCandidate(): StealthCandidate? = stealthCandidate.takeIf { HarnessControl.wireGuardUp }
    /** As the engine: RESTART goes back to the first candidate, NEXT to the one after, in a loop. */
    fun restartStealthOutbound(next: Boolean): StealthCandidate? {
        HarnessControl.stealthRestarts += if (next) "next" else "restart"
        val current = stealthCandidate ?: return null
        val index = if (next) (stealthCandidates.indexOf(current) + 1) % stealthCandidates.size else 0
        return stealthCandidates[index].also { stealthCandidate = it }
    }
    fun disconnect(timing: NativeConnectionTiming.TraceContext? = null): Boolean {
        HarnessControl.wireGuardStopGate?.let { gate -> HarnessControl.wireGuardStopGate = null; gate.hold() }
        HarnessControl.wireGuardStops++
        if (!HarnessControl.wireGuardStopResult) return false
        HarnessControl.wireGuardUp = false
        stealthCandidate = null
        return true
    }
    fun isConnected(): Boolean = HarnessControl.wireGuardUp
    fun recoveryBaseline(): TunnelStatistics? = null
    fun statistics(): TunnelStatistics = TunnelStatistics()
    fun clearAccountIdentity(accountId: String) {}
    fun close() {}

    companion object {
        const val IDENTITY = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        /** The bridge's engine, for tests that end the tunnel behind the bridge's back. */
        @Volatile var current: WireGuardController? = null
    }
}
