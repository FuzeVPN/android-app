package com.fuzevpn.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit

/**
 * The physical networks a VPN start can use (validated), as Android's network callbacks report
 * them. Waits re-check the network at a report, never on a timer of their own: every report wakes
 * [awaitNetwork], while [pause] ends early only when the set of usable networks changes (a new
 * bandwidth estimate is no reason to retry sooner). Where Android refused the callback, the
 * bridge's one-second legacy look calls [nudge].
 */
internal class PhysicalNetworkSignal<N : Any> {
    private val usable = mutableSetOf<N>()
    private val reports = MutableStateFlow(0L)
    private val changes = MutableStateFlow(0L)

    /** One callback for [network]: usable for a VPN start or not. */
    fun report(network: N, isUsable: Boolean) {
        val changed = synchronized(usable) { if (isUsable) usable.add(network) else usable.remove(network) }
        if (changed) changes.update { it + 1 }
        reports.update { it + 1 }
    }

    /** A look without the callback: no set is known, waiting callers check the network again. */
    fun nudge() = reports.update { it + 1 }

    /** Changes of the usable set so far: a caller compares two readings (ReconnectBackoff). */
    val changeCount: Long get() = changes.value

    /**
     * Suspends until [hasNetwork]: checked now, then at each report. [isCurrent] fences every
     * check: a stale caller gets CancellationException and never probes the network again.
     * True when the first check found none: the network came back meanwhile.
     */
    suspend fun awaitNetwork(isCurrent: () -> Boolean, hasNetwork: () -> Boolean): Boolean {
        var waited = false
        while (true) {
            requireCurrentSystemVpnRequest(isCurrent)
            // Read before the check: a report landing between the check and the wait is kept.
            val seen = reports.value
            if (hasNetwork()) {
                requireCurrentSystemVpnRequest(isCurrent)
                return waited
            }
            requireCurrentSystemVpnRequest(isCurrent)
            waited = true
            reports.first { it != seen }
        }
    }

    /**
     * Waits [millis], or less when a usable network appears or leaves meanwhile. A coroutine's clock stops
     * while the phone sleeps: a wait for a deadline kept on a clock that counts that sleep also ends once
     * [isOver], looked at every few seconds.
     */
    suspend fun pause(millis: Long, isOver: () -> Boolean = { false }) {
        val seen = changes.value
        withTimeoutOrNull(millis) {
            while (!isOver() && withTimeoutOrNull(DEADLINE_LOOK_MS) { changes.first { it != seen } } == null) Unit
        }
    }

    companion object {
        /** How often a wait for the API's delay looks at it again: the most that a sleep of the phone adds to it. */
        const val DEADLINE_LOOK_MS = 10_000L
    }
}

/**
 * Waits only for a local, validated physical network before a system-originated VPN start,
 * checked at each [signal] report. Each check is fenced by the caller's request token, so a
 * logout or a newer explicit connection cannot continue a stale system callback. The wait has
 * no deadline: it lasts as long as the request stays current. A process restart once gave up
 * after 30 s and nothing tried again when the network came back (D1, campaign 26/11). A restore
 * that has reserved nothing yet waits here with its record READY (a process restart, Android's own
 * start of its permanent VPN): a death or a shutdown meanwhile is restored by the next start. Only
 * the wait of a restore that has reserved (a network lost since, or between two attempts) leaves
 * RESERVED behind, unless its last try gave the record back (UpdateNotes.networkMaybeCut).
 * True when it had to wait. [onWaiting] runs once, as that wait begins: right after the first check
 * that found no network, before anything waits (the caller shows the wait from there).
 */
internal suspend fun awaitSystemVpnNetwork(
    isCurrent: () -> Boolean,
    hasNetwork: () -> Boolean,
    signal: PhysicalNetworkSignal<*>,
    onWaiting: () -> Unit = {},
): Boolean {
    var waiting = false
    return signal.awaitNetwork(isCurrent) {
        hasNetwork().also { usable -> if (!usable && !waiting) { waiting = true; onWaiting() } }
    }
}

/**
 * A start that found no working path to the server (no network, no answer, transport lost during
 * the handshake, a gateway that answers for an API out of reach): the same start may succeed after
 * a network change. A renewal the API asked to hold (429) may succeed after its Retry-After. So may
 * a start the encrypted storage or the Keystore refused for a moment, under the storage's own codes:
 * a corrupt value or a lost key never comes under them (OpenVpnController.storageFailure). So may a
 * start that Android's VPN service was too late for, on a busy device.
 * Anything else (another refusal by the server, a profile, certificate or permission failure, an
 * unconfirmed stop) is definitive.
 */
internal fun startFailureIsTransient(code: String?): Boolean = code in TRANSIENT_START_FAILURES

/** The code of a failure the same start may not meet again ([startFailureIsTransient]); null: definitive. */
internal fun transientStartFailure(error: Throwable): String? =
    error.transientStorageCode() ?: (error as? VpnNativeException)?.code?.takeIf(::startFailureIsTransient)

/** The storage's own code when [isTransientStorageFailure] tells that it failed for a moment only. */
internal fun Throwable.transientStorageCode(): String? = if (!isTransientStorageFailure()) null
    else generateSequence(this) { it.cause }.filterIsInstance<SecureStorageException>().first().code

/** The pause after the [failures]th transient failure in a row: 5 s, doubled up to one minute. */
internal fun reconnectBackoffMillis(failures: Int): Long =
    RECONNECT_BACKOFF_MS[failures.coerceIn(0, RECONNECT_BACKOFF_MS.lastIndex)]

/**
 * The pause after the [refusals]th access in a row the encrypted storage refused to a restore (counted from
 * one): the same steps, taken once each. Null: it still refuses after more than two minutes, and the
 * restore ends with an error that says so.
 */
internal fun storageRefusalPauseMillis(refusals: Int): Long? = RECONNECT_BACKOFF_MS.getOrNull(refusals - 1)

/**
 * The pauses between the tries of one recovery or restore: [reconnectBackoffMillis] of the
 * transient failures in a row. A try that first waited for a network, or that follows a change of
 * the usable networks ([changes]: PhysicalNetworkSignal.changeCount) since the previous failure,
 * counts from the first again: a network that came back never inherits an earlier one's long pause.
 * [cutNetwork] (UpdateNotes): the network that Android may keep from the app until the device restarts. Each try then
 * raises a tunnel that nothing answers, and holds back every other app meanwhile: after a few in vain, they grow rare
 * ([CUT_NETWORK_PAUSE_MS]). Only another default network then counts as a change: other apps turn mobile data on and
 * off beside the Wi-Fi every minute (Android 15 VM, 27/12/2026).
 */
internal class ReconnectBackoff(private val cutNetwork: () -> Any? = { null }, private val changes: () -> Long) {
    private var failures = 0
    private var seen = changes()
    /** The network the last try found, while it may be cut. */
    var tried = cutNetwork()
        private set

    /** The pause after a transient failure of a try; [waited]: that try first waited for a network. */
    fun next(waited: Boolean): Long {
        val current = changes()
        val network = cutNetwork()
        if (waited || (if (network == null) current != seen else network != tried)) failures = 0
        // One that Android no longer found good, then did again, is another one too.
        if (network != null || current != seen) tried = network
        seen = current
        val pause = reconnectBackoffMillis(failures++)
        return if (failures > TRIES_BEFORE_CUT && network != null) CUT_NETWORK_PAUSE_MS else pause
    }

    companion object {
        private const val TRIES_BEFORE_CUT = 3
        /** Its caller ends it early, once a server answers. */
        val CUT_NETWORK_PAUSE_MS = TimeUnit.MINUTES.toMillis(10)
    }
}

/**
 * What the app is told while a recovery or a restore goes on (VpnState.recoveryIssue): the storage's own code once
 * it refused [SHOWN_AFTER] tries in a row. It never ends them, but it may last. The state shows any other failure already.
 */
internal class LastingStorageFailure {
    private var failures = 0

    /** After a try that failed with [code]; null: nothing worth telling. */
    fun after(code: String): String? {
        failures = if (code.startsWith("secure_storage_")) failures + 1 else 0
        return code.takeIf { failures >= SHOWN_AFTER }
    }

    private companion object { const val SHOWN_AFTER = 3 }
}

private val TRANSIENT_START_FAILURES = setOf(
    "network_unavailable", "openvpn_connection_timeout", "openvpn_reconnect_required", "wireguard_handshake_timeout",
    "openvpn_renewal_rate_limited", "stealth_handshake_timeout",
    "secure_storage_read_failed", "secure_storage_write_failed", "vpn_host_unavailable",
)
private val RECONNECT_BACKOFF_MS = longArrayOf(5_000L, 10_000L, 20_000L, 40_000L, 60_000L)

/**
 * Android 11 fallback when the process's ConnectivityManager answers for package android: the
 * system default network, read without a package check. BLOCKED only means this uid is held back
 * (Doze, Battery Saver, Data Saver) until its VPN host runs in the foreground, not that it is gone.
 */
internal fun legacyDefaultNetworkUsable(present: Boolean, vpn: Boolean, connected: Boolean, blocked: Boolean): Boolean =
    present && !vpn && (connected || blocked)

/**
 * Android 11 without the physical network callback (same cause as above): follows the default
 * physical network through the legacy readings, which have no package check, and reports its
 * loss as the callback's onLost would. Not thread-safe; the bridge calls it under one lock.
 */
internal class LegacyDefaultNetworkTracker<N : Any> {
    /** A non-VPN network as its legacy NetworkInfo describes it to this app. */
    data class Reading(val type: Int, val extraInfo: String?, val state: State)

    /** FOLLOWED: connected or suspended. BLOCKED: held back for this app, which also clears extraInfo. */
    enum class State { FOLLOWED, BLOCKED, OTHER }

    /** The default followed so far: its type and extra information, and the networks standing for it. */
    private class Followed<N>(val key: Pair<Int, String?>, val networks: Set<N>)

    private var followed: Followed<N>? = null

    fun reset() {
        followed = null
    }

    /**
     * True when the default network followed so far is lost: the default moved to another type
     * or extra information (a cellular network's APN), or none of the followed networks still
     * matches it (gone, or no longer connected). The network left behind may stay listed: it
     * lingers, then runs in the background where traffic stops; this reports the move at once,
     * where the callback waits for the end of the linger (a default that comes back within it
     * costs a reconnect the callback would not make). Only networks matching the default are
     * followed, never an IMS or MMS network of the same type, and among several the ones already
     * followed are kept. A first look only records.
     */
    fun look(listed: Map<N, Reading>, default: Reading?): Boolean {
        val previous = followed
        // A BLOCKED default has no extra information: that look sees only departures and types.
        val current = default?.takeIf { it.state != State.BLOCKED }?.let { it.type to it.extraInfo }
        val matches = if (current == null) emptySet() else listed.filterValues {
            it.state == State.FOLLOWED && (it.type to it.extraInfo) == current
        }.keys
        // Each reading is a separate call: a block can end between a network's reading and the
        // default's, so a BLOCKED network of the default's type may still be the one followed.
        val present = if (current == null) listed.keys else matches + listed.filterValues {
            it.state == State.BLOCKED && it.type == current.first
        }.keys
        val lost = previous != null && (
            (default != null && default.type != previous.key.first) ||
                (current != null && current != previous.key) ||
                previous.networks.none { it in present })
        when {
            current == null -> if (lost) reset()
            lost || previous == null -> followed = if (matches.isEmpty()) null else Followed(current, matches)
            else -> followed = Followed(previous.key, previous.networks.intersect(present))
        }
        return lost
    }
}

/** Pure policy shared by the UI and the Android host implementation. */
internal fun userStopRequiresSettings(alwaysOn: Boolean?): Boolean = alwaysOn != false

/**
 * Android's settings, as Android 8 to 11 let the app read both (always_on_vpn_app and
 * always_on_vpn_lockdown, stored as "1" when on): the permanent VPN is [ownPackage] and blocks
 * traffic without it. Only a VPN established by the running host can ask Android itself.
 */
internal fun systemLockdownBlocks(permanentApp: String?, lockdown: String?, ownPackage: String): Boolean =
    permanentApp == ownPackage && lockdown?.trim() == "1"

/**
 * Whether Android blocks traffic outside the VPN, read from its settings ([read]: Settings.Secure
 * by key); null when Android refuses the read. Vpn.saveAlwaysOnPackage stores
 * always_on_vpn_lockdown as `mAlwaysOn && mLockdown ? 1 : 0`, with the permanent VPN app. Android 12+
 * ([sdk] >= 31) let every app read that key (@Readable) but not always_on_vpn_app: "1" alone tells
 * that traffic outside the VPN is blocked, whichever app the permanent VPN is (another app's
 * established VPN already stops a restore, foreignVpnPresent). Android 8 to 11 let the app read
 * both: there, only the lockdown of this app ([ownPackage]) counts.
 */
internal fun systemLockdownSetting(sdk: Int, ownPackage: String, read: (String) -> String?): Boolean? = try {
    if (sdk >= ANDROID_12) read(ALWAYS_ON_VPN_LOCKDOWN_KEY)?.trim() == "1"
    else systemLockdownBlocks(read(ALWAYS_ON_VPN_APP_KEY), read(ALWAYS_ON_VPN_LOCKDOWN_KEY), ownPackage)
} catch (_: Throwable) {
    null
}

/**
 * Whether this app ([ownPackage]) is Android's permanent VPN, read from its settings; null where
 * Android refuses the read (always_on_vpn_app, Android 12+ ([sdk] >= 31), never asked there).
 */
internal fun systemAlwaysOnSetting(sdk: Int, ownPackage: String, read: (String) -> String?): Boolean? =
    if (sdk >= ANDROID_12) null
    else try { read(ALWAYS_ON_VPN_APP_KEY) == ownPackage } catch (_: Throwable) { null }

/**
 * What the bridge publishes as Android's permanent VPN and lockdown (always_on, lockdown), from the
 * running host's answers ([host]: isAlwaysOn, isLockdownEnabled; null, null without a host or before
 * Android 10) and the settings the app may read ([alwaysOnSetting], [lockdownSetting]: see above).
 * Android answers the host for an established VPN only (VpnManagerService.getVpnIfOwner, which finds
 * no VPN of this app until it runs with its interface): before one, it says false whatever the
 * settings. True is therefore always known; a running host's false is known only once this app has a
 * VPN Android established ([tunnel]: AndroidVpnBridge.vpnEstablished, from that tunnel's CONNECTED
 * until its engine is being stopped, its retained interface is gone or its host is lost, both before
 * Android was asked and once it answered: AndroidVpnBridge.hostAnswers). Not before,
 * whatever is shown and whoever holds or left that host: a connection still in its handshake (an
 * explicit one, a tile's, a restore's attempt: Core establishes OpenVPN's TUN only once connected,
 * up to 30 s per try), a stop in progress or unconfirmed, a restore that failed for good and keeps it
 * for Android's permanent VPN, an explicit connection whose engine started it and keeps it with its
 * error, a plain disconnect that keeps either, a system start waiting on it. The settings then answer
 * (Android 8 to 11), or nothing (null, unknown: the permanent VPN app on Android 12+), never a false
 * Android did not know. So they do while what is shown is a system start's own without an established
 * VPN ([restoreWithoutTunnel]), even with no host left: that start still runs, or what it showed is
 * still shown once it no longer runs, up to the state that replaces it (AndroidVpnBridge.RestoreView:
 * its cleanup stops the waiting host before its IDLE). Otherwise nothing is known without a host
 * (null). Without an established VPN, a lockdown the settings tell is published, as the notification
 * reads it (AndroidVpnBridge.lockdownBlocksTraffic): the app and the notification then say the same
 * about the traffic. With one, Android's answers stand. Once a host the bridge stopped is gone, an
 * IDLE shown while it still ran is published again with what is known without it
 * (AndroidVpnBridge.republishIdleAfterHostStop).
 */
internal fun publishedSystemFlags(host: Pair<Boolean?, Boolean?>, tunnel: Boolean, restoreWithoutTunnel: Boolean,
    alwaysOnSetting: () -> Boolean?, lockdownSetting: () -> Boolean?): Pair<Boolean?, Boolean?> {
    val alwaysOn = when {
        host.first == true -> true
        restoreWithoutTunnel || !tunnel && host.first == false -> alwaysOnSetting()
        else -> host.first
    }
    val lockdown = when {
        host.second == true -> true
        tunnel -> host.second
        else -> {
            val setting = lockdownSetting()
            if (setting == true || restoreWithoutTunnel || host.second == false) setting else host.second
        }
    }
    return alwaysOn to lockdown
}

internal const val ALWAYS_ON_VPN_APP_KEY = "always_on_vpn_app"
internal const val ALWAYS_ON_VPN_LOCKDOWN_KEY = "always_on_vpn_lockdown"
private const val ANDROID_12 = 31

private fun requireCurrentSystemVpnRequest(isCurrent: () -> Boolean) {
    if (!isCurrent()) throw CancellationException("system_vpn_request_replaced")
}
