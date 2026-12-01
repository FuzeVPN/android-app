package com.fuzevpn.android.openvpn

import android.content.Context
import com.fuzevpn.android.HarnessControl
import com.fuzevpn.android.NativeConnectionTiming
import com.fuzevpn.android.TunnelNetworkSpec
import com.fuzevpn.android.TunnelStatistics
import com.fuzevpn.android.WireGuardController
import kotlinx.coroutines.flow.Flow

/**
 * OpenVPN engine double with the API used by AndroidVpnBridge. Its sessions
 * are the real OpenVpnSessionEvents: a start reaches Core's CONNECTED, a loss
 * or a Core failure interrupts it. run.ps1 appends the real result/state data
 * classes extracted from OpenVpnController.kt.
 */
internal class OpenVpnController(@Suppress("UNUSED_PARAMETER") context: Context) {
    private val events = OpenVpnSessionEvents()
    init { current = this }

    val sessionGeneration: Long get() = events.generation
    val sessionFailure: String? get() = events.failureCode
    var provenNetworkFamilies: List<String> = emptyList()
    suspend fun disconnect(timing: NativeConnectionTiming.TraceContext? = null): Boolean {
        HarnessControl.openVpnStopGate?.let { gate -> HarnessControl.openVpnStopGate = null; gate.hold() }
        HarnessControl.openVpnStops++
        if (!HarnessControl.openVpnStopResult) {
            // As the real engine whose bounded stop times out: the stop is requested, the
            // session is kept, and its failure reaches the events after the command gave up.
            if (events.generation > 0) {
                events.requestStop()
                val generation = events.generation
                Thread {
                    Thread.sleep(100)
                    events.publish(generation, OpenVpnNativeState.error("openvpn_operation_timeout"))
                }.start()
            }
            return false
        }
        if (events.generation > 0) { events.requestStop(); events.finish() }
        return true
    }
    fun cancelPendingConnection() {}
    fun isRevocationBlocked(accountId: String, deviceId: String): Boolean = false
    fun isConnected(): Boolean = events.snapshot.isConnected()
    fun hasUsableNetwork(): Boolean {
        HarnessControl.networkCheckGate?.let { gate -> HarnessControl.networkCheckGate = null; gate.hold() }
        val usable = synchronized(NETWORK_CHANGE) { network }
        return usable.also { HarnessControl.afterNetworkCheck?.let { HarnessControl.afterNetworkCheck = null; it() } }
    }
    suspend fun certificateStatus(accountId: String, deviceId: String): OpenVpnCertificateStatus =
        OpenVpnCertificateStatus(HarnessControl.openVpnCertificate, null, HarnessControl.openVpnRenewalPending)
    suspend fun reconnectLocal(accountId: String, deviceId: String, expectedNetwork: TunnelNetworkSpec? = null,
        isCurrent: () -> Boolean = { true }): OpenVpnStartResult {
        HarnessControl.openVpnReconnects++
        return start(HarnessControl.openVpnReconnect())
    }
    // The real registry over the marker HarnessControl.openVpnRevocationMarker (none by default).
    private val revocations = OpenVpnRevocation({ _, _ -> HarnessControl.openVpnRevocationMarker }, {}, {})
    suspend fun pendingRevocation(accountId: String, deviceId: String): OpenVpnRevocationState? =
        revocations.pending(accountId, deviceId)
    fun peekRevocation(accountId: String, deviceId: String): OpenVpnRevocationState? = revocations.peek(accountId, deviceId)
    fun currentConnectionIdentityFingerprint(accountId: String, deviceId: String): String = HarnessControl.openVpnIdentity
    suspend fun statistics(): TunnelStatistics = TunnelStatistics()
    /** As the controller: Android revoked the VPN, the session is interrupted without proof. */
    fun permissionRevoked() = events.interrupt("tun_permission_revoked", requireProof = false)
    fun observeStates(): Flow<OpenVpnSessionEvent> = events.flow
    fun networkLost() {
        HarnessControl.openVpnNetworkLosses++
        events.interrupt("openvpn_reconnect_required")
    }
    /** Core's own transport failure (keepalive expiry, server restart). */
    fun coreReconnectRequired() = events.publish(events.generation, OpenVpnNativeState.error("openvpn_reconnect_required"))
    /**
     * As the real engine: one pending renewal CSR, kept and returned again until an activation uses
     * it; replacePending discards it for a new key, whose CSR differs.
     */
    suspend fun getOrCreateCsr(accountId: String, deviceId: String, renewal: Boolean = false,
        replacePending: Boolean = false): String {
        if (!renewal) error("openvpn not used")
        if (events.snapshot.isConnected()) throw com.fuzevpn.android.VpnNativeException("openvpn_identity_in_use")
        HarnessControl.openVpnCsrRequests++
        if (replacePending || !HarnessControl.openVpnRenewalPending || pendingCsr == null) {
            pendingCsr = if (keys == 0) RENEWAL_CSR else RENEWAL_CSR.replace("host", "host-key-$keys")
            keys++
        }
        HarnessControl.openVpnRenewalPending = true
        return pendingCsr!!
    }
    /** The pending renewal CSR; the first key of this engine presents RENEWAL_CSR. */
    private var pendingCsr: String? = null
    private var keys = 0
    fun existingIdentityFingerprint(accountId: String, deviceId: String): String = HarnessControl.openVpnIdentity
    suspend fun connect(accountId: String, deviceId: String, activation: Map<String, Any?>,
        timing: NativeConnectionTiming.TraceContext? = null, isCurrent: () -> Boolean = { true }): OpenVpnStartResult {
        HarnessControl.openVpnConnects++
        if (activation["renewal"] == true) {
            if (!HarnessControl.openVpnRenewalPending) return OpenVpnStartResult(false, "openvpn_renewal_not_prepared")
            // The real engine publishes the new generation with the validated activation, before Core starts.
            HarnessControl.openVpnRenewalPending = false
            HarnessControl.openVpnCertificate = "valid"
            HarnessControl.openVpnIdentity = HarnessControl.RENEWED_OPENVPN_IDENTITY
        }
        return start(HarnessControl.openVpnConnect())
    }
    fun confirmConnected(publish: () -> Unit): Boolean = isConnected() && events.confirmConnected(events.generation, publish)
    suspend fun clearIdentity(accountId: String, deviceId: String) {}
    suspend fun clearAccountIdentity(accountId: String) {}
    /**
     * As the controller: the real registry runs the cleanup (OpenVpnRevocation.clean) over this double's
     * engine stop. The revoked CSR is taken as the stored one; no key material is kept here to clear.
     */
    suspend fun cleanRevokedIdentity(
        target: RevokedOpenVpnIdentity,
        checkCurrent: () -> Unit,
        admitted: () -> Unit,
        clearTile: () -> Unit,
        publish: (OpenVpnRevocationState) -> Unit,
    ): OpenVpnRevocationState = revocations.clean(target, checkCurrent, matchesCsr = { true }, admitted = admitted,
        stop = { disconnect() }, clearIdentity = {}, clearTile = clearTile, publish = publish)

    /** Core began; it reaches CONNECTED unless the harness makes this start time out. */
    private fun start(reachesConnected: Boolean): OpenVpnStartResult {
        val generation = events.begin()
        HarnessControl.openVpnStartGate?.let { gate -> HarnessControl.openVpnStartGate = null; gate.hold() }
        if (!reachesConnected) {
            // As Core: its transport error is published while the start still waits (the bridge
            // handles it meanwhile), and may be reported again after the start gave up.
            HarnessControl.openVpnFailedStartEvent?.let { code ->
                events.publish(generation, OpenVpnNativeState.error(code))
                Thread.sleep(100)
                Thread {
                    Thread.sleep(50)
                    events.publish(generation, OpenVpnNativeState.error(code))
                }.start()
            }
            return OpenVpnStartResult(false, "openvpn_connection_timeout")
        }
        events.publish(generation, OpenVpnNativeState.fromNative("connected", ""))
        return OpenVpnStartResult.connected()
    }

    companion object {
        /**
         * Physical network seen by the system-start and recovery waits (hasUsableNetwork). A change
         * reaches the bridge's network callback (HarnessControl.networkReport), as Android reports
         * a validation gained or lost. One step for both: a look never sees a change before its
         * report is counted, so a test's network change is one change for the bridge. On a device
         * the callback can come after a look that already used the network: a pause that report
         * then ends early costs one more immediate attempt, which no test counts on.
         */
        @Volatile var network = true
            set(value) {
                synchronized(NETWORK_CHANGE) {
                    field = value
                    HarnessControl.networkReport?.invoke(value)
                }
            }
        private val NETWORK_CHANGE = Any()
        /** The bridge's engine, for tests that raise Core's own failures. */
        @Volatile var current: OpenVpnController? = null
        const val RENEWAL_CSR = "-----BEGIN CERTIFICATE REQUEST-----\nhost\n-----END CERTIFICATE REQUEST-----\n"
    }
}
