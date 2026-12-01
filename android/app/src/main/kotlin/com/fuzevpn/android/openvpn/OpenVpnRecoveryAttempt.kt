package com.fuzevpn.android.openvpn

import com.fuzevpn.android.ReconnectBackoff
import com.fuzevpn.android.VpnNativeException
import com.fuzevpn.android.startFailureIsTransient
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Timing and ordering of one recovery. Callers lock only stop/start operations. */
internal class OpenVpnRecoveryAttempt {
    /**
     * Stops the interrupted engine, then restarts it once [awaitNetwork] finds a usable network
     * (true: it had to wait for one). The retained TUN keeps dropping traffic meanwhile: a
     * transient failure is tried again after [pause] (bounded, ended early by a network change)
     * for as long as the request stays current. That pause grows with the failures in a row,
     * counted again from the first after a wait for a network or a change of [networkChanges]; a
     * failure the API asked to hold ([retryAfterMillis] of its code) waits that long instead.
     * A definitive failure, an unconfirmed stop or a fatal interruption ends it.
     * [firstPause]: a repeated interruption waits that long, or for a network change, before its
     * first restart; any other lets the network settle for two seconds.
     */
    suspend fun run(
        retry: Boolean,
        failure: String,
        isCurrent: () -> Boolean,
        stopOld: suspend () -> Boolean,
        awaitNetwork: suspend () -> Boolean,
        restartLocal: suspend () -> Unit,
        pause: suspend (Long) -> Unit,
        firstPause: Long? = null,
        onTransientFailure: (String) -> Unit = {},
        networkChanges: () -> Long = { 0L },
        retryAfterMillis: (String) -> Long? = { null },
    ) {
        if (!isCurrent()) return
        val stopped = withContext(NonCancellable) { stopOld() }
        if (!isCurrent()) return
        if (!stopped) throw VpnNativeException("openvpn_stop_timeout")
        if (!retry) throw VpnNativeException(failure)
        if (firstPause == null) delay(SETTLE_MS) else pause(firstPause)
        val backoff = ReconnectBackoff(networkChanges)
        while (true) {
            if (!isCurrent()) return
            val waited = awaitNetwork()
            if (!isCurrent()) return
            val code = try {
                restartLocal()
                return
            } catch (error: VpnNativeException) {
                if (!startFailureIsTransient(error.code)) throw error
                onTransientFailure(error.code)
                error.code
            }
            pause(retryAfterMillis(code) ?: backoff.next(waited))
        }
    }

    companion object {
        private const val SETTLE_MS = 2_000L
        /** A repeated interruption's first wait: a server that accepts and drops each session is retried twice a minute. */
        const val REPEATED_PAUSE_MS = 30_000L
        /** A session proven this long ago was no such loop: its interruption settles as any other. */
        const val STABLE_SESSION_MS = 300_000L

        /** [firstPause] of a repeated interruption, from how long the interrupted session lasted (null: unknown). */
        fun repeatedPause(sessionMillis: Long?): Long? =
            if (sessionMillis != null && sessionMillis >= STABLE_SESSION_MS) null else REPEATED_PAUSE_MS

        fun profileFailure(status: String, renewalPending: Boolean): String? = when {
            OpenVpnCertificateLifetime.renewalDue(status, renewalPending) -> "openvpn_renewal_required"
            status != OpenVpnCertificateLifetime.VALID.status -> "openvpn_profile_unavailable"
            else -> null
        }
    }
}
