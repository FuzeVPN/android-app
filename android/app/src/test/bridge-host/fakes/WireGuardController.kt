package com.fuzevpn.android

import android.content.Context
import com.fuzevpn.android.stealth.StealthCandidate
import java.time.Instant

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
    val amnezia: AmneziaParameters? = null,
) {
    init {
        require(TunnelNetworkSpec.numericAddress(address.substringBefore('/')).address.size == 4)
        require(network.addresses.first() == TunnelNetworkSpec.ipv4(address, listOf("0.0.0.0/0")).addresses.first())
        require(allowedIps == network.allowedIps)
        require(dns.isNotEmpty() && dns.size <= 8 && dns.all { TunnelNetworkSpec.numericAddress(it).address.size == 4 })
        if (amnezia == null) {
            require(endpoint.endsWith(":51820") && TunnelNetworkSpec.numericAddress(endpoint.removeSuffix(":51820")).address.size == 4)
        } else {
            amnezia.validate(this)
        }
    }

    override fun toString() = "WireGuardRequest(amnezia=${amnezia != null}, redacted=true)"
}

internal class VpnNativeException(val code: String, cause: Throwable? = null) : Exception(code, cause)

/** Engine double with the API used by AndroidVpnBridge; behaviour comes from HarnessControl. */
internal class WireGuardController(
    @Suppress("UNUSED_PARAMETER") context: Context,
    private val secureStore: SecureKeystoreStore,
    private val onUnexpectedTunnelDown: () -> Unit,
) {
    init { current = this }
    private val wireGuardPublicKeys = mutableMapOf<String, String>()
    private var nextKey = 1

    /** The backend reports the tunnel down on its own, as after a revocation or a crash of wireguard-go. */
    fun tunnelWentDown() {
        HarnessControl.wireGuardUp = false
        onUnexpectedTunnelDown()
    }

    fun getOrCreatePublicKey(accountId: String, amnezia: Boolean = false): String {
        HarnessControl.publicKeyGate?.let { gate -> HarnessControl.publicKeyGate = null; gate.hold() }
        HarnessControl.publicKeyFailure?.let { throw VpnNativeException(it) }
        if (amnezia) {
            val slot = SecureStorageKeyPolicy.amneziaPrivateKey(accountId)
            if (secureStore.read(slot.scope, slot.key, removeCorrupt = false) == null) {
                secureStore.write(slot.scope, slot.key, "fake-amnezia-private-key")
            }
            return "fake-amnezia-public-key"
        }
        return wireGuardPublicKeys.getOrPut(accountId) {
            val seed = nextKey++
            java.util.Base64.getEncoder().encodeToString(ByteArray(32) { (it + seed).toByte() })
        }
    }
    fun existingIdentityFingerprint(accountId: String, amnezia: Boolean = false): String {
        HarnessControl.identityGate?.let { gate -> HarnessControl.identityGate = null; gate.hold() }
        HarnessControl.identityFailure?.let { throw VpnNativeException(it) }
        if (amnezia) {
            val slot = SecureStorageKeyPolicy.amneziaPrivateKey(accountId)
            if (secureStore.read(slot.scope, slot.key, removeCorrupt = false) == null) {
                throw VpnNativeException("wireguard_identity_unavailable")
            }
            return AMNEZIA_IDENTITY
        }
        return IDENTITY
    }
    fun currentConnectionIdentityFingerprint(accountId: String, amnezia: Boolean = false): String =
        if (amnezia) AMNEZIA_IDENTITY else IDENTITY
    fun connect(
        request: WireGuardRequest,
        excludedApplications: List<String> = emptyList(),
        isCurrent: () -> Boolean = { true },
        requireExistingIdentity: Boolean = false,
        timing: NativeConnectionTiming.TraceContext? = null,
        stealth: StealthPlan? = null,
    ): Boolean {
        if (request.amnezia != null) {
            if (request.transport != WireGuardTransport.DIRECT || stealth != null) {
                throw VpnNativeException("wireguard_configuration_invalid")
            }
            existingIdentityFingerprint(request.accountId, amnezia = true)
        }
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
        outboundGeneration = 0L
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
    @Volatile var workerNow: () -> Instant = Instant::now
    @Volatile var beforeStealthSwitch: () -> Unit = {}
    private var outboundGeneration = 0L
    /**
     * As the engine: RESTART goes back to the first candidate, NEXT to the one after, in a loop; a
     * list other than the tunnel's replaces it from its first candidate, an empty one does nothing.
     */
    fun restartStealthOutbound(next: Boolean, candidates: List<StealthCandidate>, keepalive: Int,
                               validUntil: Instant): StealthCandidate? {
        if (candidates.isEmpty()) return null
        if (!workerNow().isBefore(validUntil)) throw VpnNativeException("stealth_entries_unavailable")
        HarnessControl.stealthRestarts += if (next) "next" else "restart"
        HarnessControl.stealthRestartCandidates += candidates
        HarnessControl.stealthRestartKeepalives += keepalive
        val current = stealthCandidate ?: return null
        val renewed = candidates != stealthCandidates
        val index = if (next && !renewed) (stealthCandidates.indexOf(current) + 1) % candidates.size else 0
        beforeStealthSwitch()
        outboundGeneration++
        stealthCandidates = candidates
        return candidates[index].also { stealthCandidate = it }
    }
    /**
     * As the controller: the peer back on [endpoint], the engine stopped; false without an engine carrying
     * the tunnel. With [HarnessControl.stealthReturnExpires], the return completes but the call expires.
     */
    fun returnStealthTunnelToNode(endpoint: String): Boolean {
        if (stealthCandidate == null || !HarnessControl.wireGuardUp) return false
        HarnessControl.stealthReturnsToNode += endpoint
        outboundGeneration++
        stealthCandidate = null
        stealthCandidates = emptyList()
        if (HarnessControl.stealthReturnExpires) {
            HarnessControl.stealthReturnExpires = false
            throw java.util.concurrent.TimeoutException("stealth return expired")
        }
        return true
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
    fun statistics(): TunnelStatistics = HarnessControl.wireGuardStatistics().copy(outboundGeneration = outboundGeneration)
    fun requireIdleWireGuardIdentity(accountId: String, publicKey: String) {
        if (isConnected()) throw VpnNativeException("wireguard_identity_in_use")
        existingIdentityFingerprint(accountId)
        val current = wireGuardPublicKeys[accountId] ?: throw VpnNativeException("wireguard_identity_unavailable")
        if (current != publicKey) throw VpnNativeException("session_operation_cancelled")
    }
    fun clearAccountIdentity(accountId: String) { wireGuardPublicKeys.remove(accountId) }
    fun close() {}

    companion object {
        const val IDENTITY = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        const val AMNEZIA_IDENTITY = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        /** The bridge's engine, for tests that end the tunnel behind the bridge's back. */
        @Volatile var current: WireGuardController? = null
    }
}
