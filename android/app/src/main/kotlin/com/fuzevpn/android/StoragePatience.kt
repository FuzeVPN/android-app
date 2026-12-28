package com.fuzevpn.android

import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.withContext

/**
 * The encrypted storage and the Keystore can refuse one access and serve the next. Each access to them goes
 * through here, so that such a refusal is asked again after a short wait, instead of ending what needed it: a
 * tunnel that works, a connection, a restore. A corrupt value, a key that is gone and any other error are final:
 * they pass at once.
 *
 * What outlasts these waits is told to the caller, whose own pauses, if it has any, go on from there ([afterRefusal]).
 * The next accesses of that kind are then tried once only, so that the waits of an operation that makes many never
 * add up: until one succeeds, or for [OUTAGE_MS] after the last refusal, since nothing may have been asked in between.
 */
internal class StoragePatience(
    /** The main thread is never held: what it asks for fails at once. */
    private val mayWait: () -> Boolean = { Looper.getMainLooper()?.thread !== Thread.currentThread() },
    /** Never goes back, and counts the time the phone sleeps. */
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val wait: (millis: Long) -> Unit = Thread::sleep,
) {
    /** Each needs what the others may do without: the key to read, the key and the disk to write, the disk to erase. */
    enum class Access { READ, WRITE, ERASE }

    /** When each was last refused, all its waits over: its outage lasts. */
    private val outages = ConcurrentHashMap<Pair<Access, String?>, Long>()

    /** Never called with a lock that the main thread takes. An [action] that found nothing (null) proves nothing. */
    fun <T> ask(access: Access, action: () -> T): T = ask(access, null, action)

    /**
     * The same for another key of the Keystore than the one of the encrypted storage (null): each can be damaged alone,
     * and what one answers says nothing of the others.
     */
    fun <T> ask(access: Access, key: String?, action: () -> T): T {
        val asked = access to key
        val haste = hurried.get()
        val pauses = PAUSES_MS.iterator()
        while (true) {
            try {
                return action().also { if (it != null) { outages.remove(asked); haste?.served?.add(asked) } }
            } catch (error: Exception) {
                if (!error.isTransientStorageFailure()) throw error
                if (!pauses.hasNext() || outages[asked]?.let { clock() - it < OUTAGE_MS } == true) {
                    outages[asked] = clock()
                    throw error
                }
                if (haste != null && haste.served?.contains(asked) != true || !mayWait()) throw error
                try {
                    wait(pauses.next())
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw error
                }
            }
        }
    }

    /** Nothing waits, except what has answered since ([served]). Null: nothing at all. */
    private class Haste(val served: MutableSet<Pair<Access, String?>>?)

    companion object {
        /** A Keystore busy with another application answers within these. */
        val PAUSES_MS = listOf(150L, 350L, 1_000L)

        /** How long a refusal that outlasted them speaks for the next ones; lib/core/storage_retry.dart has the same. */
        const val OUTAGE_MS = 10_000L

        /** The one of this process: its stores and its controllers ask the same Keystore and the same disk. */
        val shared = StoragePatience()

        private val hurried = ThreadLocal<Haste>()

        /** [action] waits for no storage: its caller has something else to do first, or pauses of its own. */
        fun <T> atOnce(action: () -> T): T {
            val outer = hurried.get()
            hurried.set(Haste(served = null))
            try {
                return action()
            } finally {
                hurried.set(outer)
            }
        }

        /**
         * One try of a recovery or of a restore: once the storage [refused] the one before, its pause has waited for the
         * storage already, and this try holds the tunnel mutex for nothing more, unless the storage answers again.
         */
        suspend fun <T> afterRefusal(refused: Boolean, attempt: suspend () -> T): T =
            if (refused) withContext(hurried.asContextElement(Haste(ConcurrentHashMap.newKeySet()))) { attempt() } else attempt()

        /** Tells each refusal at once. */
        val none = StoragePatience(mayWait = { false })
    }
}
