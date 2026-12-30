package com.fuzevpn.android

import kotlinx.coroutines.Job

/** A READY wait must not consume the reservation. Losing the network between the
 * two locked checks requires a new preflight, not a wait without a host. */
internal sealed interface ResumeClaim {
    object Recheck : ResumeClaim
    class AwaitNetwork(val profile: QuickTileProfile, val lateHost: Boolean = false) : ResumeClaim
    class Reserved(val record: SystemVpnResumeRecord) : ResumeClaim
}

/** One job. The host decides what is safe under the tunnel mutex. This class
 * controls when to take it again and never holds it during a network wait. */
internal class SystemRestoreAttempt(
    private val signal: PhysicalNetworkSignal<*>,
    private val current: () -> Boolean,
    private val hasNetwork: (QuickTileProfile) -> Boolean,
) {
    private var refusals = 0

    suspend fun <T> access(operation: suspend () -> T) = StoragePatience.afterRefusal(refusals > 0, operation)

    suspend fun awaitNetwork(profile: QuickTileProfile, onWaiting: () -> Unit = {}) =
        awaitSystemVpnNetwork(current, { hasNetwork(profile) }, signal, onWaiting)

    // Retry a transient refusal from the beginning. An Android host which
    // started late can rearm its sentinel only for the duration of this wait.
    suspend fun reserve(
        claim: suspend () -> ResumeClaim,
        holdStorage: suspend (String) -> Boolean,
        rearm: () -> Job,
    ): SystemVpnResumeRecord {
        while (true) {
            val result = try {
                access(claim)
            } catch (error: Exception) {
                val refusal = refusal(error) ?: throw error
                val pause = refusal.pause()
                whileWaiting(holdStorage(refusal.code), rearm) { signal.pause(pause) }
                continue
            }
            if (result !== ResumeClaim.Recheck) refusals = 0
            when (result) {
                ResumeClaim.Recheck -> continue
                is ResumeClaim.AwaitNetwork -> whileWaiting(result.lateHost, rearm) { awaitNetwork(result.profile) }
                is ResumeClaim.Reserved -> return result.record
            }
        }
    }

    private inline fun whileWaiting(late: Boolean, rearm: () -> Job, wait: () -> Unit) {
        val watcher = if (late) rearm() else null
        try { wait() } finally { watcher?.cancel() }
    }

    /** Count only consecutive storage failures. Exhaustion is terminal before
     * reservation. After it we must first prove the record was returned. */
    fun refusal(error: Exception): Refusal? {
        if (storageRefused(error)) return Refusal(error, ++refusals)
        refusals = 0
        return null
    }

    class Refusal(private val error: Exception, private val count: Int) {
        val code = storageRefusalCode(error)

        suspend fun pause(release: suspend () -> Boolean = { true }): Long {
            storageRefusalPauseMillis(count)?.let { return it }
            if (release()) throw error
            return reconnectBackoffMillis(count)
        }
    }
}
