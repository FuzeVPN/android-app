package com.fuzevpn.android

internal data class SessionTermination(
    val tunnelStopped: Boolean = false,
    val sessionCleared: Boolean = false,
    val stopError: String? = null,
    val storageError: String? = null,
    val inProgress: Boolean = false,
    val sessionExpired: Boolean = false,
    /** Native only, never published: the end revokes automatic guest recovery. */
    val revokeGuestRecovery: Boolean = false,
) {
    val complete get() = tunnelStopped && sessionCleared && !inProgress
    fun toMap(): Map<String, Any?> = mapOf(
        "tunnel_stopped" to tunnelStopped, "session_cleared" to sessionCleared,
        "stop_error" to stopError, "storage_error" to storageError, "in_progress" to inProgress,
        "session_expired" to sessionExpired,
    )
}

/** Why Dart ends the session: the "reason" of storageClearSession (lot S review, P1). */
internal enum class SessionEndCause(val wireValue: String) {
    VOLUNTARY("voluntary"),
    EXPIRED("expired"),
    ABANDONED("abandoned"),
    ;

    companion object {
        /** Without a reason, the legacy session_expired flag decides; an unknown reason is null. */
        fun of(arguments: Any?): SessionEndCause? {
            val values = arguments as? Map<*, *>
            val reason = values?.get("reason") ?: return if (values?.get("session_expired") == true) EXPIRED else VOLUNTARY
            return entries.firstOrNull { it.wireValue == reason }
        }
    }
}

/**
 * Process-retained admission fence; no token or identity is retained here.
 *
 * Android's main thread reads it at the receipt of every command and closes it at the receipt of a
 * sign-out: reading takes no lock, and closing only [publicationLock]. A slow storage access therefore
 * never holds that thread: [commitLock] alone is held across one, and the main thread never takes it.
 */
internal class SessionLifecycle {
    // Null means open. The epoch and the termination are always read together.
    private class Fence(val epoch: Long, val termination: SessionTermination? = null)

    /** Orders the storage commits of a session with its purge. Taken before [publicationLock], never after. */
    private val commitLock = Any()
    /** Orders an end with the publications of the session it closes. Never held across a storage access. */
    private val publicationLock = Any()
    /** Replaced under [publicationLock]. */
    @Volatile private var fence = Fence(0L)
    val termination: SessionTermination? get() = fence.termination

    fun ticket() = fence.epoch
    fun isCurrent(ticket: Long) = fence.let { it.epoch == ticket && it.termination == null }
    fun check(ticket: Long) {
        if (!isCurrent(ticket)) throw VpnNativeException("session_operation_cancelled")
    }

    /**
     * A storage commit of the live session. An end received meanwhile does not wait for it: its [purge]
     * does, and erases what this wrote. Check the ticket again before publishing anything of it.
     */
    fun <T> current(ticket: Long, action: () -> T): T = synchronized(commitLock) {
        check(ticket)
        action()
    }

    /** A publication of the live session, never storage: CONNECTED never lands once a sign-out has begun. */
    fun <T> publish(ticket: Long, action: () -> T): T = synchronized(publicationLock) {
        check(ticket)
        action()
    }

    /** As [publish], for a state an ended session simply no longer shows. */
    fun <T> publishIfCurrent(ticket: Long, action: () -> T): T? = synchronized(publicationLock) {
        if (isCurrent(ticket)) action() else null
    }

    /** The erasure an end owes, once every write admitted before that end has landed. */
    fun <T> purge(action: () -> T): T = synchronized(commitLock) { action() }

    private fun checkMutation(ticket: Long) {
        val now = fence
        if (now.epoch != ticket || now.termination?.let { !it.complete } == true) {
            throw VpnNativeException("session_operation_cancelled")
        }
    }

    /**
     * Preparation may cancel bridge work and acquire its locks. It must run
     * outside this lock: callbacks take those locks before reading a ticket.
     * Recheck after preparation so a concurrent logout cannot admit the write.
     */
    fun <T> mutate(ticket: Long, prepare: () -> Unit = {}, action: () -> T): T {
        checkMutation(ticket)
        prepare()
        return synchronized(commitLock) {
            checkMutation(ticket)
            action()
        }
    }

    fun activate(ticket: Long, prepare: () -> Unit = {}, action: () -> Unit) = mutate(ticket, prepare) {
        action()
        synchronized(publicationLock) {
            // A sign-out received during this write owns the session: its purge erases what was just stored.
            checkMutation(ticket)
            fence = Fence(ticket)
        }
    }
    fun beginEnd(expired: Boolean): Long = beginEnd(if (expired) SessionEndCause.EXPIRED else SessionEndCause.VOLUNTARY)

    fun beginEnd(cause: SessionEndCause = SessionEndCause.VOLUNTARY): Long = synchronized(publicationLock) {
        // Joined requests share an epoch. A retry keeps unfinished causes but starts its own epoch.
        // Never inherit a completed expiry into a later voluntary sign-out (A01-auth-02).
        val previous = fence
        val unfinished = previous.termination?.takeUnless { it.complete }
        val epoch = if (unfinished?.inProgress == true) previous.epoch else previous.epoch + 1
        fence = Fence(epoch, SessionTermination(
            inProgress = true,
            sessionExpired = cause == SessionEndCause.EXPIRED || unfinished?.sessionExpired == true,
            revokeGuestRecovery = cause == SessionEndCause.VOLUNTARY || unfinished?.revokeGuestRecovery == true,
        ))
        epoch
    }

    fun finish(result: SessionTermination): SessionTermination = synchronized(publicationLock) {
        val completed = result.copy(sessionExpired = result.sessionExpired || termination?.sessionExpired == true,
            revokeGuestRecovery = result.revokeGuestRecovery || termination?.revokeGuestRecovery == true)
        fence = Fence(fence.epoch, completed)
        return completed
    }
}
