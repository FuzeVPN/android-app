package com.fuzevpn.android.openvpn

import android.content.Context
import com.fuzevpn.android.HarnessControl
import com.fuzevpn.android.NativeConnectionTiming
import com.fuzevpn.android.SecureStorageException
import com.fuzevpn.android.TunnelNetworkSpec
import com.fuzevpn.android.RelatedRecords
import com.fuzevpn.android.SecureKeystoreStore
import com.fuzevpn.android.StoragePatience.Access
import com.fuzevpn.android.TunnelStatistics
import com.fuzevpn.android.VpnNativeException
import com.fuzevpn.android.WireGuardController
import com.fuzevpn.android.isTransientStorageFailure
import kotlinx.coroutines.flow.Flow

/**
 * OpenVPN engine double with the API used by AndroidVpnBridge. Its sessions
 * are the real OpenVpnSessionEvents: a start reaches Core's CONNECTED, a loss
 * or a Core failure interrupts it. run.ps1 appends the real result/state data
 * classes extracted from OpenVpnController.kt.
 */
internal class OpenVpnController(context: Context, private val onSocketOpening: () -> Unit = {}) {
    private val store = SecureKeystoreStore(context)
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
        if (events.generation > 0) {
            events.requestStop()
            HarnessControl.duringOpenVpnStop?.let { HarnessControl.duringOpenVpnStop = null; it() }
            events.finish()
        }
        return true
    }
    fun cancelPendingConnection() {}
    fun isRevocationBlocked(accountId: String, deviceId: String): Boolean = try {
        HarnessControl.patience.ask(Access.READ) {
            if (HarnessControl.failsNow(HarnessControl.failingRead)) throw SecureStorageException(STORAGE_FAILURE)
            HarnessControl.storageRefusal(null, write = false)?.let { throw SecureStorageException(it) }
        }
        // As OpenVpnRevocation.isBlocked: any marker refuses, readable or not.
        HarnessControl.openVpnRevocationMarker != null
    } catch (refused: SecureStorageException) {
        if (refused.isTransientStorageFailure()) throw refused
        true
    }
    /** The key of the stored identity, as the controller reads it: a passing refusal goes through under its own code, with its cause. */
    private fun readIdentity() = HarnessControl.patience.ask(Access.READ, "openvpn identity") {
        if (HarnessControl.failsNow(HarnessControl.failingRead)) throw storageFailure(STORAGE_FAILURE)
        HarnessControl.storageRefusal(null, write = false)?.let { throw storageFailure(it) }
    }
    private fun storageFailure(code: String): VpnNativeException = SecureStorageException(code).let {
        VpnNativeException(if (it.isTransientStorageFailure()) code else "openvpn_identity_store_failed", it)
    }
    fun isConnected(): Boolean = events.snapshot.isConnected() && HarnessControl.openVpnCoreConnected
    fun hasUsableNetwork(): Boolean {
        HarnessControl.networkCheckGate?.let { gate -> HarnessControl.networkCheckGate = null; gate.hold() }
        val usable = synchronized(NETWORK_CHANGE) { network }
        return usable.also { HarnessControl.afterNetworkCheck?.let { HarnessControl.afterNetworkCheck = null; it() } }
    }
    private fun certificate() = OpenVpnCertificateStatus(HarnessControl.openVpnCertificate, null,
        HarnessControl.openVpnRenewalPending, presentable = !HarnessControl.openVpnCertificateRefused)
    suspend fun certificateStatus(accountId: String, deviceId: String): OpenVpnCertificateStatus {
        failStorageOnce("certificateStatus")
        readIdentity()
        return certificate()
    }
    fun peekRenewalRequired(accountId: String, deviceId: String): Boolean = certificate().renewalRequired
    suspend fun reconnectLocal(accountId: String, deviceId: String, expectedNetwork: TunnelNetworkSpec? = null,
        acceptDue: Boolean = false, isCurrent: () -> Boolean = { true }): OpenVpnStartResult {
        HarnessControl.openVpnReconnects++
        HarnessControl.openVpnExpectedNetwork = expectedNetwork
        if (storageFailsOnce("reconnectLocal")) return refused(STORAGE_FAILURE)
        // As the controller: a certificate that is due starts only when the caller accepts it, while usable.
        certificate().let { if (it.renewalDue && !(acceptDue && it.usable)) return refused("openvpn_renewal_required") }
        // The stored profile, the end of its certificate, that certificate and the tunnel's network.
        repeat(4) { refusal(write = false)?.let { return refused(it) } }
        return start(HarnessControl.openVpnReconnect())
    }
    // The real registry over the marker HarnessControl.openVpnRevocationMarker (none by default).
    private val revocations = OpenVpnRevocation({ _, _ -> asked(write = false); HarnessControl.openVpnRevocationMarker },
        { asked(write = true) }, { asked(write = true) })
    private fun asked(write: Boolean) = HarnessControl.patience.ask(if (write) Access.WRITE else Access.READ) {
        HarnessControl.storageRefusal(null, write)?.let { throw SecureStorageException(it) } ?: Unit
    }
    private fun refusal(write: Boolean): String? = try { asked(write); null } catch (refused: SecureStorageException) { refused.code }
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
    fun coreReconnectRequired() = coreFailure("openvpn_reconnect_required")
    /** Any failure Core reports for the current session. */
    fun coreFailure(code: String) = reportFailure(events.generation, code)
    /** As the controller: a certificate the server refused is remembered before its session ends. */
    private fun reportFailure(generation: Long, code: String) {
        if (certificateRefusedByServer(code)) HarnessControl.openVpnCertificateRefused = true
        events.publish(generation, OpenVpnNativeState.error(code))
    }
    /** As the controller: the certificate this session started with is due for renewal by now. */
    fun sessionCertificateDue(): Boolean = HarnessControl.openVpnCertificate in setOf("expiring", "expired")
    /**
     * As the real engine: one pending renewal CSR, kept and returned again until an activation uses
     * it; replacePending discards it for a new key, whose CSR differs.
     */
    suspend fun getOrCreateCsr(accountId: String, deviceId: String, renewal: Boolean = false,
        replacePending: Boolean = false): String {
        if (!renewal) error("openvpn not used")
        failStorageOnce("getOrCreateCsr")
        readIdentity()
        if (events.snapshot.isConnected()) throw com.fuzevpn.android.VpnNativeException("openvpn_identity_in_use")
        HarnessControl.openVpnCsrRequests++
        if (replacePending || !HarnessControl.openVpnRenewalPending || pendingCsr == null) {
            refusal(write = true)?.let {
                throw VpnNativeException("openvpn_identity_store_failed", SecureStorageException(it))
            }
            pendingCsr = if (keys == 0) RENEWAL_CSR else RENEWAL_CSR.replace("host", "host-key-$keys")
            keys++
        }
        HarnessControl.openVpnRenewalPending = true
        return pendingCsr!!
    }
    /** The pending renewal CSR; the first key of this engine presents RENEWAL_CSR. */
    private var pendingCsr: String? = null
    private var keys = 0
    fun existingIdentityFingerprint(accountId: String, deviceId: String): String {
        readIdentity()
        failStorageOnce("existingIdentityFingerprint")
        return HarnessControl.openVpnIdentity
    }
    suspend fun connect(accountId: String, deviceId: String, activation: Map<String, Any?>,
        timing: NativeConnectionTiming.TraceContext? = null, replacing: (String) -> RelatedRecords = { RelatedRecords() },
        commitActivation: (() -> Unit) -> Unit = { it() },
        isCurrent: () -> Boolean = { true }): OpenVpnStartResult {
        HarnessControl.openVpnConnects++
        val stored = HarnessControl.openVpnActivated.also { HarnessControl.openVpnActivated = null }
        if (activation["renewal"] == true && !HarnessControl.openVpnRenewalPending) {
            return OpenVpnStartResult(false, "openvpn_renewal_not_prepared")
        }
        refusal(write = false)?.let { return refused(it) }
        // As the real engine: what the caller stores with the identity to come goes in the same commit, and the
        // storage that refuses it fails the start with the former identity in place.
        val identity = if (activation["renewal"] == true) HarnessControl.openVpnRenewedIdentity
            else stored ?: HarnessControl.openVpnIdentity
        try {
            commitActivation {
                val related = replacing(identity)
                if (storageFailsOnce("connect")) throw SecureStorageException("secure_storage_write_failed")
                refusal(write = true)?.let { code -> throw SecureStorageException(code) }
                if (related.values.isNotEmpty() || related.deleted.isNotEmpty()) store.updateSlotsAtomically(related.values, related.deleted)
                if (activation["renewal"] == true) {
                    // The real engine publishes the new generation with the validated activation, before Core starts.
                    HarnessControl.openVpnRenewalPending = false
                    HarnessControl.openVpnCertificate = "valid"
                    HarnessControl.openVpnCertificateRefused = false
                }
                HarnessControl.openVpnIdentity = identity
                related.stored()
            }
        } catch (error: SecureStorageException) {
            return refused(error.code)
        }
        return start(HarnessControl.openVpnConnect())
    }
    fun confirmConnected(publish: () -> Unit): Boolean {
        HarnessControl.beforeOpenVpnProof?.let { HarnessControl.beforeOpenVpnProof = null; it() }
        return isConnected() && events.confirmConnected(events.generation, publish)
    }
    suspend fun clearIdentity(accountId: String, deviceId: String) {
        if (events.snapshot.isConnected()) throw com.fuzevpn.android.VpnNativeException("openvpn_identity_in_use")
        clearKeys()
        HarnessControl.openVpnIdentityClears++
    }
    suspend fun clearAccountIdentity(accountId: String) = clearKeys()
    private fun clearKeys() = try { asked(write = true) }
        catch (error: SecureStorageException) { throw VpnNativeException("openvpn_identity_clear_failed", error) }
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
        stop = { disconnect() }, clearIdentity = { clearKeys() }, clearTile = clearTile, publish = publish)

    private fun storageFailsOnce(call: String): Boolean = synchronized(HarnessControl) {
        (HarnessControl.openVpnStorageFailure == call).also { if (it) HarnessControl.openVpnStorageFailure = null }
    }

    /** As the controller: the storage's own failure goes through, with its cause. */
    private fun failStorageOnce(call: String) {
        if (storageFailsOnce(call)) throw storageFailure(STORAGE_FAILURE)
    }

    /** As the controller: a start refused before its session. */
    private fun refused(code: String): OpenVpnStartResult {
        events.startRequested()
        events.publish(events.generation, OpenVpnNativeState.error(code))
        return OpenVpnStartResult(false, code)
    }

    /** Core began; it reaches CONNECTED unless the harness makes this start time out. */
    private fun start(reachesConnected: Boolean): OpenVpnStartResult {
        val generation = events.begin()
        HarnessControl.beforeOpenVpnSocket?.let { change -> HarnessControl.beforeOpenVpnSocket = null; change() }
        onSocketOpening()
        HarnessControl.openVpnStartGate?.let { gate -> HarnessControl.openVpnStartGate = null; gate.hold() }
        if (!reachesConnected) {
            // As Core: its transport error is published while the start still waits (the bridge
            // handles it meanwhile), and may be reported again after the start gave up.
            // As the controller, the start answers with the first outcome Core published (messageCode).
            HarnessControl.openVpnFailedStartEvent?.let { code ->
                // As the controller (failAndStopLocked): a start its command withdrew is stopped, then reported.
                if (code == "session_operation_cancelled") events.requestStop()
                reportFailure(generation, code)
                HarnessControl.openVpnFailedStartRefusal?.let { refusal ->
                    events.requestStop()
                    reportFailure(generation, refusal)
                    events.finish()
                    return OpenVpnStartResult(false, code)
                }
                Thread.sleep(100)
                Thread {
                    Thread.sleep(50)
                    events.publish(generation, OpenVpnNativeState.error(code))
                }.start()
                return OpenVpnStartResult(false, code)
            }
            return OpenVpnStartResult(false, "openvpn_connection_timeout")
        }
        // As the controller: the server accepted this certificate again.
        HarnessControl.openVpnCertificateRefused = false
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
        private const val STORAGE_FAILURE = "secure_storage_read_failed"
        const val RENEWAL_CSR = "-----BEGIN CERTIFICATE REQUEST-----\nhost\n-----END CERTIFICATE REQUEST-----\n"
    }
}
