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
    @Volatile private var proven: Triple<String, Boolean, String>? = null

    /** The backend reports the tunnel down on its own, as after a revocation or a crash of wireguard-go. */
    fun tunnelWentDown() {
        engineInterfaceDown()
        HarnessControl.wireGuardUp = false
        proven = null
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
            return AMNEZIA_PUBLIC_KEY
        }
        asked(write = false)
        return wireGuardPublicKeys.getOrPut(accountId) { asked(write = true); publicKey(nextKey++) }
    }
    private fun asked(write: Boolean) = HarnessControl.patience.ask(if (write) StoragePatience.Access.WRITE else StoragePatience.Access.READ) {
        HarnessControl.storageRefusal(null, write)?.let { throw SecureStorageException(it) } ?: Unit
    }
    private fun renderedByTile() = Thread.currentThread().stackTrace.any { it.methodName.startsWith("quickTileSnapshot") }
    fun existingIdentityFingerprint(accountId: String, amnezia: Boolean = false): String {
        // The gate holds a command. The tile's render makes the same check on its own thread: never held here.
        HarnessControl.identityGate?.takeUnless { renderedByTile() }?.let { gate -> HarnessControl.identityGate = null; gate.hold() }
        HarnessControl.identityFailure?.let { throw VpnNativeException(it) }
        readIdentity()
        if (amnezia) {
            val slot = SecureStorageKeyPolicy.amneziaPrivateKey(accountId)
            if (secureStore.read(slot.scope, slot.key, removeCorrupt = false) == null) {
                throw VpnNativeException("wireguard_identity_unavailable")
            }
        }
        return fingerprint(accountId, amnezia)
    }
    /** The stored key, as the controller reads it: a refused read keeps its cause. */
    private fun readIdentity() = try { asked(write = false) }
        catch (error: SecureStorageException) { throw VpnNativeException("wireguard_identity_store_failed", error) }
    private fun fingerprint(accountId: String, amnezia: Boolean): String =
        if (amnezia) AMNEZIA_IDENTITY else wireGuardPublicKeys[accountId]?.let(::wireGuardIdentityFingerprint) ?: IDENTITY
    fun currentConnectionIdentityFingerprint(accountId: String, amnezia: Boolean = false): String =
        proven?.takeIf { isConnected() && it.first == accountId && it.second == amnezia }?.third
            ?: throw VpnNativeException("wireguard_identity_unavailable")
    fun connect(
        request: WireGuardRequest,
        excludedApplications: List<String> = emptyList(),
        isCurrent: () -> Boolean = { true },
        requireExistingIdentity: Boolean = false,
        timing: NativeConnectionTiming.TraceContext? = null,
        stealth: StealthPlan? = null,
        stealthReady: Boolean = false,
        awaitHost: () -> Unit = {},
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
        // As the controller: only a start that needs the enrolled key names what refused it.
        if (requireExistingIdentity) readIdentity() else if (request.amnezia == null) asked(write = false)
        HarnessControl.wireGuardRefusal?.let { throw VpnNativeException(it) }
        if (isCurrent()) awaitHost()
        if (!isCurrent()) throw VpnNativeException("session_operation_cancelled")
        // As GoBackend, which asks for the host that no one started, and gives it two seconds.
        if (!SharedVpnHost.tunnelHost(2_000)) throw java.util.concurrent.TimeoutException()
        HarnessControl.wireGuardExclusions += excludedApplications
        HarnessControl.wireGuardRequests += request
        HarnessControl.wireGuardStealthPlans += plan
        HarnessControl.wireGuardConnects++
        HarnessControl.wireGuardUp = true
        HarnessControl.interfaceOwner = "engine"
        proven = null
        val identity = fingerprint(request.accountId, request.amnezia != null)
        stealthCandidates = plan?.candidates.orEmpty()
        stealthCandidate = null
        outboundGeneration = 0L
        amnezia = request.amnezia != null
        listenPortFixed = plan != null || stealthReady
        HarnessControl.wireGuardConnectGate?.let { gate -> HarnessControl.wireGuardConnectGate = null; gate.hold() }
        val connected = HarnessControl.wireGuardConnect(isCurrent)
        // STEALTH starts through the engine; AUTO reaches it only once its direct window failed.
        val throughEngine = plan != null &&
            (request.transport == WireGuardTransport.STEALTH || !HarnessControl.wireGuardAutoDirectWins)
        stealthAttempted = throughEngine
        if (!connected) {
            // As the controller: a failed attempt takes its own interface down.
            engineInterfaceDown()
            HarnessControl.wireGuardUp = false
        }
        else if (throughEngine) stealthCandidate = plan!!.candidates[HarnessControl.wireGuardStealthWinner]
        if (connected) proven = Triple(request.accountId, request.amnezia != null, identity)
        return connected
    }
    /** GoBackend closes its TUN with its tunnel: nothing holds the traffic. */
    private fun engineInterfaceDown() { HarnessControl.interfaceOwner = null }
    @Volatile private var amnezia = false
    @Volatile private var listenPortFixed = false
    /** The path of the tunnel in place, as the tests name Automatique's stages. */
    fun path(): String = if (amnezia) "amneziawg" else if (stealthCandidate != null) "stealth" else "wireguard"
    @Volatile private var stealthAttempted = false
    @Volatile private var stealthCandidate: StealthCandidate? = null
    @Volatile private var stealthCandidates: List<StealthCandidate> = emptyList()
    fun stealthAttempted(): Boolean = stealthAttempted
    fun stealthCandidate(): StealthCandidate? = stealthCandidate.takeIf { HarnessControl.wireGuardUp }
    fun stealthCandidates(): List<StealthCandidate>? = stealthCandidates.takeIf { stealthCandidate() != null }
    @Volatile var workerNow: () -> Instant = Instant::now
    @Volatile var beforeStealthSwitch: () -> Unit = {}
    @Volatile var refuseStealthSwitch = false
    @Volatile var beforeStealthReturn: () -> Unit = {}
    @Volatile var deferStealthSwitch: ((() -> Unit) -> Unit)? = null
    private var outboundGeneration = 0L
    /**
     * As the engine: RESTART goes back to the first candidate, NEXT to the one after, in a loop; a
     * list other than the tunnel's replaces it from its first candidate, an empty one does nothing.
     * With [HarnessControl.stealthRestartsExpire], the change completes but the call expires.
     */
    fun restartStealthOutbound(next: Boolean, candidates: List<StealthCandidate>, keepalive: Int,
                               validUntil: Instant, completed: (Boolean) -> Unit): StealthCandidate? {
        if (candidates.isEmpty()) return null
        if (!workerNow().isBefore(validUntil)) throw VpnNativeException("stealth_entries_unavailable")
        HarnessControl.stealthRestarts += if (next) "next" else "restart"
        HarnessControl.stealthRestartCandidates += candidates
        HarnessControl.stealthRestartKeepalives += keepalive
        val current = stealthCandidate ?: return null
        val renewed = candidates != stealthCandidates
        val index = if (next && !renewed) (stealthCandidates.indexOf(current) + 1) % candidates.size else 0
        beforeStealthSwitch()
        if (refuseStealthSwitch) {
            completed(false)
            return null
        }
        fun install() {
            outboundGeneration++
            stealthCandidates = candidates
            stealthCandidate = candidates[index]
            completed(true)
        }
        deferStealthSwitch?.let {
            it(::install)
            throw java.util.concurrent.TimeoutException("stealth switch still running")
        }
        install()
        if (HarnessControl.stealthRestartsExpire) throw java.util.concurrent.TimeoutException("stealth switch expired")
        return candidates[index]
    }
    /**
     * As the controller: the same tunnel, its interface untouched, through the first candidate; false
     * without a port fixed at its start. With [HarnessControl.stealthMoveExpires], the move completes
     * but the call expires.
     */
    fun moveToStealth(plan: StealthPlan, endpoint: String): Boolean {
        if (!HarnessControl.wireGuardUp || amnezia || !listenPortFixed) return false
        if (stealthCandidate != null) return true
        if (!workerNow().isBefore(plan.entries.validUntil)) throw VpnNativeException("stealth_entries_unavailable")
        HarnessControl.stealthMoveFailure?.let { HarnessControl.stealthMoveRefusals++; throw VpnNativeException(it) }
        HarnessControl.stealthMoves += endpoint
        outboundGeneration++
        stealthCandidates = plan.candidates
        stealthCandidate = plan.candidates.first()
        if (HarnessControl.stealthMoveExpires) {
            HarnessControl.stealthMoveExpires = false
            throw java.util.concurrent.TimeoutException("stealth move expired")
        }
        return true
    }
    /**
     * As the controller: the peer back on [endpoint], the engine stopped; false without an engine carrying
     * the tunnel. With [HarnessControl.stealthReturnExpires], the return completes but the call expires.
     */
    fun returnStealthTunnelToNode(endpoint: String): Boolean {
        if (stealthCandidate == null || !HarnessControl.wireGuardUp) return false
        beforeStealthReturn()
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
        engineInterfaceDown()
        HarnessControl.wireGuardUp = false
        proven = null
        stealthCandidate = null
        return true
    }
    fun isConnected(): Boolean = HarnessControl.wireGuardUp
    fun probeTunnel() { HarnessControl.tunnelProbes++ }
    fun recoveryBaseline(): TunnelStatistics? = HarnessControl.wireGuardBaseline
    fun statistics(): TunnelStatistics = if (!HarnessControl.wireGuardUp) TunnelStatistics()
        else HarnessControl.wireGuardStatistics().copy(outboundGeneration = outboundGeneration)
    fun requireIdleWireGuardIdentity(accountId: String, publicKey: String) {
        if (isConnected()) throw VpnNativeException("wireguard_identity_in_use")
        existingIdentityFingerprint(accountId)
        val current = wireGuardPublicKeys[accountId] ?: throw VpnNativeException("wireguard_identity_unavailable")
        if (current != publicKey) throw VpnNativeException("session_operation_cancelled")
    }
    fun clearAccountIdentity(accountId: String) {
        wireGuardPublicKeys.remove(accountId)
        secureStore.updateSlotsAtomically(emptyMap(), setOf(
            SecureStorageKeyPolicy.preparedProfile(accountId, amnezia = false),
            SecureStorageKeyPolicy.stealthEntries(accountId),
        ))
    }
    fun close() {}

    companion object {
        private fun publicKey(seed: Int) =
            java.util.Base64.getEncoder().encodeToString(ByteArray(32) { (it + seed).toByte() })
        val AMNEZIA_PUBLIC_KEY = publicKey(64)
        val IDENTITY = wireGuardIdentityFingerprint(publicKey(1))
        val AMNEZIA_IDENTITY = wireGuardIdentityFingerprint(AMNEZIA_PUBLIC_KEY)
        /** The bridge's engine, for tests that end the tunnel behind the bridge's back. */
        @Volatile var current: WireGuardController? = null
    }
}
