package com.fuzevpn.android

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.fuzevpn.android.openvpn.OpenVpnCertificateStatus
import com.fuzevpn.android.openvpn.OpenVpnController
import com.fuzevpn.android.openvpn.OpenVpnRenewalApi
import com.fuzevpn.android.openvpn.OpenVpnRenewalContract
import com.fuzevpn.android.openvpn.OpenVpnRenewalRefused
import com.fuzevpn.android.openvpn.OpenVpnRequestGate
import com.fuzevpn.android.openvpn.OpenVpnStartResult
import kotlinx.coroutines.delay

/** Certificate policy shared by tile starts, system restores and recoveries. Flutter shares the request quota. */
internal class OpenVpnRenewal(
    context: Context,
    private val sessions: SessionStorage,
    private val profiles: QuickTileProfileStore,
    private val sessionForApi: suspend (String, String, Long, () -> Boolean, String?) -> String?,
) {
    private val api by lazy {
        OpenVpnRenewalApi(context, OpenVpnRenewalContract.baseUrl(BuildConfig.DEBUG, BuildConfig.DEBUG_API_BASE_URL))
    }
    val requests = OpenVpnRequestGate()
    @Volatile private var retryAt: Long? = null

    /** The wall clock is for display only. All waits use the monotonic deadline for the actual device. */
    fun retryAtMillis(code: String?): Long? = retryAt.takeIf { code == RATE_LIMITED }

    fun retryAfterMillis(accountId: String, deviceId: String, code: String): Long? =
        if (code == RATE_LIMITED) requests.remainingSeconds(accountId, deviceId)?.let { it * 1_000L } else null

    fun requireAllowed(accountId: String, deviceId: String, needsRequest: () -> Boolean = { true }) {
        val remaining = requests.remainingSeconds(accountId, deviceId) ?: return
        if (needsRequest()) throw limited(remaining)
    }

    private fun limited(seconds: Int?, cause: Throwable? = null): VpnNativeException {
        retryAt = seconds?.let { System.currentTimeMillis() + it * 1_000L }
        return VpnNativeException(RATE_LIMITED, cause)
    }

    /** The activation is known before the store accepts it. A refused write leaves the previous identity in place. */
    class Activation(val identity: String, val network: TunnelNetworkSpec, previous: Activation?) {
        private val replaced: Activation? = if (previous?.identity == identity) previous.replaced else previous
        private var stored = false

        // The replacement callback runs before the write. Only a non-storage answer confirms it.
        fun completed(result: OpenVpnStartResult) { stored = result.messageCode() !in STORAGE_REFUSAL_CODES }
        fun inPlace(readIdentity: () -> String): Activation? = if (stored) this else named(readIdentity())
        fun named(identity: String): Activation? = generateSequence(this) { it.replaced }.firstOrNull { it.identity == identity }
    }

    class Start(val result: OpenVpnStartResult, val renewedNetwork: TunnelNetworkSpec? = null, val session: String? = null)

    /** Called with Core stopped, under the tunnel mutex. Only a temporary refusal before activation permits fallback. */
    suspend fun start(
        engine: OpenVpnController, target: TunnelTarget, ticket: Long, certificate: OpenVpnCertificateStatus,
        network: TunnelNetworkSpec? = null, mayRetry: Boolean, previous: Activation?,
        activating: (Activation) -> Unit, isCurrent: () -> Boolean,
        commitActivation: (() -> Unit) -> Unit = { it() },
    ): Start {
        val accountId = target.accountId
        val deviceId = target.deviceId
        if (!certificate.renewalDue) return Start(engine.reconnectLocal(accountId, deviceId, network, isCurrent = isCurrent))
        var activated: Activation? = null
        val renewalFailure = try {
            requireAllowed(accountId, deviceId)
            val initial = sessionForApi(accountId, deviceId, ticket, isCurrent, null)
                ?: throw VpnNativeException("openvpn_renewal_required")
            val (session, activation) = try {
                target.request(engine, ticket, initial, isCurrent)
            } catch (refused: OpenVpnRenewalRefused) {
                throw target.refusal(refused, mayRetry)
            }
            val renewed = try {
                TunnelNetworkSpec.from(activation, legacyOpenVpn = true)
            } catch (error: Exception) {
                throw VpnNativeException("openvpn_renewal_required", error)
            }
            if (!isCurrent()) throw VpnNativeException("session_operation_cancelled")
            Log.i(LOG_TAG, "OpenVPN renewal: certificate received")
            val result = engine.connect(accountId, deviceId, activation, replacing = { identity ->
                val records = profiles.followingOpenVpnIdentity(accountId, deviceId, target.locationId, renewed, identity)
                val candidate = Activation(identity, renewed, previous)
                activated = candidate
                activating(candidate)
                RelatedRecords(records.values + sessions.resumeFollowing(target, identity, renewed), records.deleted, records.stored)
            }, commitActivation = commitActivation, isCurrent = isCurrent)
            activated?.completed(result)
            return Start(result, renewed, session)
        } catch (error: Exception) {
            val temporary = transientStartFailure(error) != null || (error.cause as? OpenVpnRenewalRefused)?.isTransient == true
            if (!temporary || activated != null || !certificate.usable || !engine.hasUsableNetwork()) throw error
            error
        }

        Log.i(LOG_TAG, "OpenVPN renewal: impossible for now, starting with the current certificate")
        val session = sessions.localSession(accountId, deviceId)
        val result = engine.reconnectLocal(accountId, deviceId, network, acceptDue = true, isCurrent = isCurrent)
        if (!result.isConnected()) {
            // Core can still refuse the certificate as it stops. An uncertain stop always takes precedence.
            val refusals = listOfNotNull(result.messageCode(), engine.sessionFailure)
            if (!refusals.all(::startFailureIsTransient) && refusals.none { it in ENGINE_START_FAILURES }) {
                Log.i(LOG_TAG, "OpenVPN renewal: the current certificate could not start either, ${refusals.last()}")
                if (!engine.disconnect()) throw VpnNativeException("openvpn_stop_timeout")
                throw renewalFailure
            }
        }
        return Start(result, session = session)
    }

    private fun TunnelTarget.refusal(error: OpenVpnRenewalRefused, retry: Boolean): VpnNativeException {
        Log.i(LOG_TAG, "OpenVPN renewal: refused, ${error.reason}")
        // A 429 or a long pending operation holds both Flutter and native requests for this device.
        if (error.hasStatus(429) || (error.retryAfterSeconds ?: 0) > MAX_PENDING_WAIT_SECONDS) {
            error.retryAfterSeconds?.let { requests.defer(accountId, deviceId, it) }
            return limited(requests.remainingSeconds(accountId, deviceId), error)
        }
        val unreachable = error.reason == OpenVpnRenewalRefused.NETWORK || retry && error.isTransient
        return VpnNativeException(if (unreachable) "network_unavailable" else "openvpn_renewal_required", error)
    }

    /** Each retry budget is independent. A pending operation keeps its CSR. Only an expired renewal needs a new key. */
    private suspend fun TunnelTarget.request(engine: OpenVpnController, ticket: Long,
        initial: String, isCurrent: () -> Boolean): Pair<String, Map<String, Any?>> {
        var session = initial
        var csr = engine.getOrCreateCsr(accountId, deviceId, renewal = true)
        var newKey = false
        var sessionRenewed = false
        var pendingAnswers = 0
        while (true) {
            try {
                return session to api.renew(session, deviceId, csr, isCurrent)
            } catch (refused: OpenVpnRenewalRefused) {
                when {
                    refused.reason == OpenVpnRenewalRefused.RENEWAL_EXPIRED && !newKey -> {
                        Log.i(LOG_TAG, "OpenVPN renewal: refused, ${refused.reason}; new key")
                        newKey = true
                        csr = engine.getOrCreateCsr(accountId, deviceId, renewal = true, replacePending = true)
                    }
                    refused.hasStatus(401) && !sessionRenewed -> {
                        sessionRenewed = true
                        session = sessionForApi(accountId, deviceId, ticket, isCurrent, session) ?: throw refused
                        Log.i(LOG_TAG, "OpenVPN renewal: refused, ${refused.reason}; sent again with the renewed session")
                    }
                    refused.reason == OpenVpnRenewalRefused.OPERATION_PENDING && pendingAnswers++ < PENDING_RETRIES -> {
                        val seconds = refused.retryAfterSeconds ?: throw refused
                        if (seconds > MAX_PENDING_WAIT_SECONDS) throw refused
                        Log.i(LOG_TAG, "OpenVPN renewal: ${refused.reason}; asked again in $seconds s")
                        waitWhileCurrent(seconds * 1_000L, isCurrent)
                    }
                    else -> throw refused
                }
            }
        }
    }

    private suspend fun waitWhileCurrent(millis: Long, isCurrent: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + millis
        while (isCurrent()) {
            val left = end - SystemClock.elapsedRealtime()
            if (left <= 0) return
            delay(minOf(left, CURRENT_CHECK_MS))
        }
        throw VpnNativeException("session_operation_cancelled")
    }

    companion object {
        const val RATE_LIMITED = "openvpn_renewal_rate_limited"
        private const val LOG_TAG = "FuzeVpnBridge"
        private const val PENDING_RETRIES = 2
        private const val MAX_PENDING_WAIT_SECONDS = 5
        private const val CURRENT_CHECK_MS = 100L
        private val ENGINE_START_FAILURES = setOf("session_operation_cancelled", "openvpn_operation_pending",
            "openvpn_operation_timeout", "openvpn_stop_timeout", "tun_permission_revoked")
    }
}
