package com.fuzevpn.android

import android.content.Context
import android.os.SystemClock
import android.os.UserManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Lifecycle of the foreground service for one restore. Only the restore's worker changes
 * the phase. Android callbacks can see it before start() returns, including onDestroy. */
internal class SystemRestoreHost(
    private val context: Context,
    private val protection: AndroidVpnProtection,
    val selfStarted: Boolean,
) {
    private enum class Phase { ABSENT, STARTING, WAITING, RESTORING, FINISHED }
    @Volatile private var phase = if (selfStarted) Phase.ABSENT else Phase.RESTORING
    var replaceable = selfStarted // Under the start lock until reservation begins.
    var waited = false
        private set
    val inFlight get() = phase != Phase.FINISHED
    val needsHost get() = phase == Phase.ABSENT

    // A destruction before we have a host belongs to the previous process.
    fun acceptsLoss(revoked: Boolean) = when (phase) {
        Phase.ABSENT -> revoked
        Phase.FINISHED -> false
        else -> true
    }

    // Credentials require the first unlock. Android may list the dead tunnel for
    // several seconds. The ownership check after this wait still refuses another VPN.
    suspend fun awaitPlatform(check: () -> Unit) {
        while (!context.getSystemService(UserManager::class.java).isUserUnlocked) {
            check()
            delay(250)
        }
        val end = SystemClock.uptimeMillis() + DEAD_TUNNEL_WAIT_MS
        while (SystemClock.uptimeMillis() < end && (selfStarted && SharedVpnHost.running() ||
                protection.previousVpnPresent())) {
            check()
            delay(100)
        }
    }

    fun notify(profile: QuickTileProfile?, waiting: Boolean, unprotected: Boolean) {
        WireGuardForegroundNotifier.startProtocol(context, profile?.protocol, VpnStatus.CONNECTING,
            requiresAction = unprotected, isWaitingForNetwork = waiting, amnezia = profile?.amnezia == true)
    }

    /** The caller announces the service first, then rechecks ownership right before this call. */
    fun start() {
        val before = phase
        phase = Phase.STARTING
        try {
            SharedVpnHost.start(context)
        } catch (error: Exception) {
            phase = before
            throw error
        }
        // Android may have cancelled the request during start(). The service
        // is borrowed until the owner rechecks its request under the start lock.
        phase = Phase.WAITING
    }

    fun admit() { phase = Phase.RESTORING }

    fun waiting() { waited = true }

    suspend fun awaitForeground() = SharedVpnHost.awaitRunning(HOST_RUNNING_WAIT_MS)

    // The sentinel can be refused while the uid is still idle. This watcher
    // belongs to the wait, so cancelling a wait never holds the restore open.
    fun rearm(scope: CoroutineScope, sync: () -> Unit) = scope.launch {
        while (isActive && !awaitForeground()) Unit
        if (isActive) sync()
    }

    fun keepForFailure(error: Exception): Boolean {
        if (phase == Phase.WAITING && storageRefused(error)) phase = Phase.RESTORING
        return phase == Phase.RESTORING
    }

    /** A service borrowed solely to wait must be released unless it now reports a failure. */
    fun finish(): Boolean {
        val borrowed = phase == Phase.WAITING
        phase = Phase.FINISHED
        return borrowed
    }

    private companion object {
        const val HOST_RUNNING_WAIT_MS = 5_000L
        const val DEAD_TUNNEL_WAIT_MS = 10_000L
    }
}
