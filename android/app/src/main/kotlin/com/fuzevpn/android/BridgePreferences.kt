package com.fuzevpn.android

import android.content.Context
import android.util.Log
import io.flutter.plugin.common.MethodCall
import java.util.UUID
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

// Keep both parts of the same start together. The launcher can change while this tunnel runs.
internal data class TunnelExclusions(val applied: List<String>, val skipped: List<String>) {
    // An app removed after that check is unknown to Android when it creates the interface.
    fun asEstablished(accepted: List<String>): TunnelExclusions {
        val (kept, gone) = applied.partition { it in accepted }
        return TunnelExclusions(kept, skipped + gone)
    }
}

/**
 * Local preferences and the exclusion list seen by each tunnel. Choosing an
 * operation on the channel thread never parses input or touches the store.
 * The bridge runs the operation on its worker and delivers the sole reply.
 */
internal class BridgePreferences(
    private val appContext: Context,
    private val store: SecureKeystoreStore,
    private val sessionLifecycle: SessionLifecycle,
) {
    private val installedApps = InstalledApps(appContext)
    val reviews = ReviewPromptStorage(store)
    // The saved list is read and rewritten by a tunnel start, and written by Flutter.
    private val excludedAppsLock = Any()

    private fun readString(key: SecureAppPreference) = storageReadOperation { readPreference(key) }
    private fun MethodCall.writeString(key: SecureAppPreference) = writeArgs { args ->
        writePreference(key, args.requiredString(VALUE))
    }

    fun operation(call: MethodCall, sessionTicket: Long): BridgeOperation? = when (call.method) {
        "storageReadThemeMode" -> readString(SecureAppPreference.THEME_MODE)
        "storageWriteThemeMode" -> call.writeString(SecureAppPreference.THEME_MODE)
        "storageReadReviewPrompt" -> BridgeOperation { reviews.read() }
        "storageWriteReviewPrompt" -> call.writeArgs { reviews.write(it.requiredString(VALUE)) }
        "storageReadLocale" -> storageReadOperation {
            NativeLocalePolicy.canonicalTag(readPreference(SecureAppPreference.LOCALE))
        }
        "storageWriteLocale" -> call.writeArgs { writeStoredLocale(it[VALUE]) }
        "storageReadProtocol" -> readString(SecureAppPreference.SELECTED_PROTOCOL)
        "storageWriteProtocol" -> call.writeString(SecureAppPreference.SELECTED_PROTOCOL)
        "storageReadLocation" -> readString(SecureAppPreference.SELECTED_LOCATION)
        "storageWriteLocation" -> call.writeString(SecureAppPreference.SELECTED_LOCATION)
        "storageReadFavoriteLocations" -> storageReadOperation {
            FavoriteLocations.decode(readPreference(SecureAppPreference.FAVORITE_LOCATIONS))
        }
        "storageWriteFavoriteLocations" -> call.writeArgs { args ->
            writePreference(SecureAppPreference.FAVORITE_LOCATIONS,
                FavoriteLocations.encode(args[VALUE]))
        }
        // Split tunneling: the saved list applies from the next connection; the apps offered are those
        // with an icon in the launcher.
        "storageReadExcludedApps" -> storageReadOperation {
            SplitTunnelPolicy.decode(readPreference(SecureAppPreference.EXCLUDED_APPS), appContext.packageName)
        }
        "storageWriteExcludedApps" -> call.writeArgs { args ->
            val list = SplitTunnelPolicy.encode(args[VALUE], appContext.packageName)
            // Asked again with that lock released: a change of tunnel takes it between two tunnels.
            store.patiently(StoragePatience.Access.WRITE) {
                synchronized(excludedAppsLock) { writePreference(SecureAppPreference.EXCLUDED_APPS, list) }
            }
        }
        "listLaunchableApps" -> BridgeOperation { installedApps.launchable() }
        "getAppIcon" -> call.readArgs { args ->
            val size = args["size"] as? Int ?: throw VpnNativeException("invalid_arguments")
            installedApps.icon(args.requiredString("package"), size)
        }
        "storageReadAutomaticDiagnostics" -> storageReadOperation {
            val accountId = call.requireAccountId()
            store.readStrict(SecureStorageKeyPolicy.activeUser()) == accountId &&
                store.readAutomaticDiagnosticsConsent(accountId)
        }
        "storageWriteAutomaticDiagnostics" -> call.writeArgs { args ->
            val enabled = args[VALUE] as? Boolean ?: throw VpnNativeException("invalid_arguments")
            // An opt-in may not outlive the session's purge. Refusals
            // still work when its identity or Keystore is unavailable.
            if (!enabled) store.writeAutomaticDiagnosticsConsent(null)
            else sessionLifecycle.mutate(sessionTicket) {
                val accountId = args.requiredString(ACCOUNT_ID)
                sessionLifecycle.check(sessionTicket)
                if (store.readStrict(SecureStorageKeyPolicy.activeUser()) != accountId ||
                    store.readStrict(SecureStorageKeyPolicy.accountSession(accountId)) == null) {
                    throw VpnNativeException("session_operation_cancelled")
                }
                store.writeAutomaticDiagnosticsConsent(accountId)
            }
        }
        else -> null
    }

    fun acceptDisclosure() =
        writePreference(SecureAppPreference.VPN_DISCLOSURE_VERSION, VpnDisclosurePolicy.CURRENT_VERSION)

    private fun readPreference(preference: SecureAppPreference): String? =
        store.readSlot(SecureStorageKeyPolicy.preference(preference))

    private fun writePreference(preference: SecureAppPreference, value: String) =
        store.writeSlot(SecureStorageKeyPolicy.preference(preference), value)

    private fun writeStoredLocale(rawValue: Any?) {
        val slot = SecureStorageKeyPolicy.preference(SecureAppPreference.LOCALE)
        when (rawValue) {
            null -> store.deleteSlot(slot)
            is String -> store.writeSlot(slot, NativeLocalePolicy.canonicalTag(rawValue)
                ?: throw VpnNativeException("invalid_arguments"))
            else -> throw VpnNativeException("invalid_arguments")
        }
    }

    /**
     * Split tunneling for the tunnel starting now (from the app, the tile or the permanent VPN): keeps the
     * exact list sent to the engine for the state. Name skipped packages separately so they do not
     * prompt repeated reconnections while absent. An unreadable preference excludes nothing, and never stops
     * the connection: the state then names an empty list, which the app shows against the saved one.
     *
     * The saved list forgets the apps Android says are gone: installed again, they would leave the VPN on a
     * choice made for the removed one. Not on a start by Android, which can come before a removable storage
     * and its apps: [startedByAndroid] says so for this tunnel, also once a stop has cancelled that start.
     */
    fun beginTunnelExclusions(
        startedByAndroid: Boolean, before: List<String>?, publish: (TunnelExclusions) -> Unit,
    ): List<String> = synchronized(excludedAppsLock) {
        StoragePatience.atOnce { applyExclusions(startedByAndroid, before, publish) }
    }

    private fun applyExclusions(
        startedByAndroid: Boolean, before: List<String>?, publish: (TunnelExclusions) -> Unit,
    ): List<String> {
        val own = appContext.packageName
        // Once more, now that no tunnel is left to wait with: a choice may have been saved since [before], which
        // stands in for a read refused here, but is then never written back.
        val current = readExclusions()
        val saved = current ?: before ?: emptyList()
        if (current == null && before == null) Log.w(LOG_TAG, "Split tunneling: saved list unreadable, this tunnel excludes no app")
        val installed = saved.associateWith(::installedOrUnknown)
        val applied = SplitTunnelPolicy.forTunnel(saved, own) { installed[it] == true }
        publish(TunnelExclusions(applied, saved - applied.toSet()))
        val kept = saved.filter { installed[it] != false }
        if (current != null && kept != saved && !startedByAndroid) try {
            writePreference(SecureAppPreference.EXCLUDED_APPS, SplitTunnelPolicy.encode(kept, own))
        } catch (_: Exception) {
            // The next start finds them gone again: a list that cannot be saved stops no connection.
        }
        return applied
    }

    /**
     * The saved list for the tunnel about to start, null while it stays unreadable. A Keystore busy for a moment is
     * waited for here, before the tunnel in place stops, or another app's VPN with VpnService.prepare: never between
     * two tunnels.
     */
    fun exclusionsBeforeStop(): List<String>? = readExclusions()

    /** Null when the storage refuses the list for a moment; one that is lost for good excludes nothing, and says so. */
    private fun readExclusions(): List<String>? = try {
        SplitTunnelPolicy.decode(readPreference(SecureAppPreference.EXCLUDED_APPS), appContext.packageName)
    } catch (error: Exception) {
        if (error.isTransientStorageFailure()) null
        else emptyList<String>().also { Log.w(LOG_TAG, "Split tunneling: saved list lost, no app is excluded") }
    }

    /** Null when Android could not answer. */
    private fun installedOrUnknown(name: String): Boolean? =
        try { installedApps.isInstalled(name) } catch (_: Exception) { null }

    private companion object {
        const val LOG_TAG = "FuzeVpnBridge"
    }
}

/**
 * Flutter owns the opaque review schedule. The bridge owns the interval between a
 * confirmed reservation and launching Play. No other review write may intervene.
 */
internal class ReviewPromptStorage(private val store: SecureKeystoreStore) {
    private val lock = Mutex()
    private val prompt = SecureStorageKeyPolicy.preference(SecureAppPreference.REVIEW_PROMPT)
    private val previous = SecureStorageKeyPolicy.preference(SecureAppPreference.REVIEW_PREVIOUS)

    suspend fun read(): String? = lock.withLock { sessionRead { current() } }

    private fun current(): String? {
        val saved = store.readStrict(prompt) ?: return null
        val abandoned = store.abandonedReviewId() ?: return saved
        val undo = store.readStrict(previous)?.let { JSONObject(it) } ?: return saved
        if (undo.getString("id") != abandoned || undo.getString("reservation") != saved) return saved
        return if (undo.has("before")) undo.getString("before") else null
    }

    suspend fun write(value: String) = lock.withLock { replace(value) }

    private fun replace(value: String?) {
        if (value == null) store.updateSlotsAtomically(emptyMap(), setOf(prompt, previous))
        else store.updateSlotsAtomically(mapOf(prompt to value), setOf(previous))
        runCatching { store.forgetAbandonedReview() }
    }

    private class Reservation(val id: String, val before: String?)

    private fun reserve(value: String, active: () -> Boolean): Reservation? =
        store.together(StoragePatience.Access.WRITE) {
            if (!active()) return@together null
            val attempt = Reservation(UUID.randomUUID().toString(), current())
            val undo = JSONObject().put("id", attempt.id).put("reservation", value)
            attempt.before?.let { undo.put("before", it) }
            if (!active()) return@together null
            store.updateSlotsAtomically(mapOf(prompt to value, previous to undo.toString()))
            attempt
        }

    // Both commits are independent. If the main file refuses the rollback, the
    // ID lets the next process recover the exact prior state until its next write.
    private fun abandon(attempt: Reservation) {
        val marked = try {
            store.markAbandonedReview(attempt.id)
            true
        } catch (_: Exception) {
            false
        }
        try {
            replace(attempt.before)
        } catch (error: Exception) {
            if (!marked) throw error
        }
    }

    /** A null return from [start] means the activity was lost before Play was invoked.
     * An exception once launch is possible leaves the reservation intact. */
    suspend fun launch(
        reservation: String?,
        active: () -> Boolean,
        start: suspend () -> Deferred<Unit>?,
    ): Boolean {
        val done = lock.withLock {
            val attempt = if (reservation == null) null else try {
                reserve(reservation, active) ?: return false
            } catch (_: SecureStorageException) {
                return false
            }
            start() ?: run {
                if (attempt != null) abandon(attempt)
                return false
            }
        }
        // Never hold the write lock while the Play card is on screen.
        done.await()
        return true
    }
}
