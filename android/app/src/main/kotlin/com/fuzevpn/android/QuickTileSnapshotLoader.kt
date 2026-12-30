package com.fuzevpn.android

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Main-thread lifecycle owner; storage is always evaluated on the IO dispatcher. */
internal class QuickTileSnapshotLoader<T>(
    private val scope: CoroutineScope,
    private val load: suspend () -> T,
    private val deliver: (T) -> Unit,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private var listening = false
    private var revision = 0L
    private var pending: Job? = null

    fun startListening() {
        listening = true
        refresh()
    }

    fun stopListening() {
        listening = false
        revision++
        pending?.cancel()
        pending = null
    }

    fun refresh() {
        if (!listening) return
        val requestedRevision = ++revision
        pending?.cancel()
        pending = scope.launch {
            val snapshot = withContext(ioDispatcher) { load() }
            if (listening && revision == requestedRevision) deliver(snapshot)
        }
    }
}

/**
 * An active tile is read only on request. The process owns the next refresh even when SystemUI
 * stops listening. A new reason to retry replaces the previous wakeup.
 */
internal class QuickTileRefresh(
    private val scope: CoroutineScope,
    private val remainingSeconds: (String, String) -> Int?,
    private val update: () -> Unit,
) {
    private val pending = AtomicReference<Job?>()
    private val storageDelay = AtomicLong(FIRST_RECHECK_MS)

    private fun recheckAfter(wait: suspend () -> Unit) {
        pending.getAndSet(scope.launch {
            wait()
            update()
        })?.cancel()
    }

    /** Recheck the deadline regularly. A delay pauses while the phone sleeps, the API's clock does not. */
    fun recheckTileAfterRateLimit(accountId: String, deviceId: String) = recheckAfter {
        while (true) {
            val seconds = remainingSeconds(accountId, deviceId) ?: break
            delay(minOf(seconds * 1_000L, PhysicalNetworkSignal.DEADLINE_LOOK_MS))
        }
    }

    /** A persistent outage must not keep the tile awake. Double from 5 s up to about twenty minutes. */
    private fun recheckTileAfterStorageFailure() {
        val pause = storageDelay.getAndUpdate { minOf(it * 2, MAX_RECHECK_MS) }
        recheckAfter { delay(pause) }
    }

    /**
     * A busy Keystore says nothing about the profile. Keep the current drawing during short retries,
     * unless [refused] needs to show that a tunnel ended. A stopping device waits for one pause only.
     * After the last refusal, draw without the profile and arrange a new read later.
     */
    suspend fun load(
        deviceStopping: Boolean,
        refused: suspend (QuickTileSnapshot) -> Unit,
        read: () -> QuickTileSnapshot,
    ): QuickTileSnapshot {
        var snapshot = read()
        for (pause in StoragePatience.PAUSES_MS) {
            if (!snapshot.unreadable) break
            if (!deviceStopping) refused(snapshot)
            delay(pause)
            snapshot = read()
            if (deviceStopping) break
        }
        if (snapshot.unreadable) recheckTileAfterStorageFailure() else storageDelay.set(FIRST_RECHECK_MS)
        return snapshot
    }

    private companion object {
        const val FIRST_RECHECK_MS = 5_000L
        const val MAX_RECHECK_MS = FIRST_RECHECK_MS shl 8
    }
}
