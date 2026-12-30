package com.fuzevpn.android

import java.util.concurrent.atomic.AtomicReference

internal enum class ResumeState(val wireValue: String) {
    UNAVAILABLE("unavailable"), READY("ready"), BLOCKED("blocked"),
    WAITING_NETWORK("waiting_network"), RESTORING("restoring"),
}

/**
 * A disk refresh may finish after another command. The displayed state, its error and the reason
 * to ignore reads must all belong to the same publication. Only a successful write clears a failed one.
 */
internal class ResumeDisplay(private val syncProcessRestart: () -> Unit) {
    data class Snapshot(val state: ResumeState, val error: String? = null,
        val writeFailed: Boolean = false, val armed: Boolean = false)
    private val shown = AtomicReference(Snapshot(ResumeState.UNAVAILABLE))
    val current: Snapshot get() = shown.get()

    // A restart waiting on an unreserved record can stay armed even while showing a temporary refusal.
    fun waitingOnReady() { shown.updateAndGet { it.copy(armed = true) } }

    fun noteDurable(raw: String?) {
        val armed = systemVpnResumeKeepsProcessRestart(raw)
        shown.updateAndGet { it.copy(armed = armed, writeFailed = raw == null && it.writeFailed) }
        syncProcessRestart()
    }

    fun step(state: ResumeState, keepError: Boolean) {
        shown.updateAndGet { it.copy(state = state, error = if (keepError) it.error else null) }
    }

    fun ended(cleared: Boolean, error: String?) {
        val state = if (cleared) ResumeState.UNAVAILABLE else ResumeState.BLOCKED
        shown.updateAndGet { it.copy(state = state, error = error) }
    }

    fun stored(ready: Boolean) {
        val state = if (ready) ResumeState.READY else ResumeState.UNAVAILABLE
        shown.updateAndGet { Snapshot(state, armed = it.armed) }
    }

    fun restore(previous: Snapshot) {
        shown.updateAndGet { Snapshot(previous.state, previous.error, armed = it.armed) }
    }

    fun blocked(code: String, writeFailed: Boolean = false): String {
        shown.updateAndGet { it.copy(state = ResumeState.BLOCKED, error = code, writeFailed = writeFailed || it.writeFailed) }
        return code
    }

    fun writeFailed(error: Exception) = blocked(messageCode(error, "system_vpn_resume_storage_failed"), writeFailed = true)

    inline fun write(ready: Boolean, commit: () -> Unit) {
        try { commit() } catch (error: Exception) {
            writeFailed(error)
            throw error
        }
        stored(ready)
    }

    /** The app asks just before stopping. With a tunnel up, never wait on storage. */
    fun refresh(registry: SystemVpnResumeRegistry, tunnelUp: Boolean) {
        val before = current
        if (before.writeFailed) return
        val updated = try {
            val record = if (tunnelUp) StoragePatience.atOnce(registry::snapshot) else registry.snapshot()
            val state = when (record?.status) {
                SystemVpnResumeStatus.READY -> ResumeState.READY
                SystemVpnResumeStatus.RESERVED, SystemVpnResumeStatus.BLOCKED -> ResumeState.BLOCKED
                else -> ResumeState.UNAVAILABLE
            }
            val code = record?.errorCode ?: "system_vpn_resume_blocked".takeIf { record?.status == SystemVpnResumeStatus.RESERVED }
            before.copy(state = state, error = code)
        } catch (error: Exception) {
            if (tunnelUp && error.isTransientStorageFailure()) return
            before.copy(state = ResumeState.BLOCKED, error = messageCode(error, "system_vpn_resume_corrupt"))
        }
        shown.compareAndSet(before, updated)
    }
}
