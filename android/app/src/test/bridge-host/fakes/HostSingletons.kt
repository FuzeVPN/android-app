package com.fuzevpn.android

import android.content.Context
import android.content.Intent
import com.fuzevpn.android.openvpn.physicalApiNetwork

/**
 * Notification and VPN host singletons: they record what the bridge asks. The notifier also keeps what
 * the real one shows, replaced as a whole by each start and updated by each update as the real one does,
 * and journals its words (HarnessControl.shownNotifications) through the real VpnNotificationText.
 */
internal object WireGuardForegroundNotifier {
    private data class Content(val status: VpnStatus = VpnStatus.PREPARING, val protocol: VpnProtocol? = null,
        val reconnecting: Boolean = false, val actionRequired: Boolean = false, val waitingForNetwork: Boolean = false,
        val stealth: Boolean = false, val stealthStalled: Boolean = false, val openApp: Boolean = false,
        val amnezia: Boolean = false)
    @Volatile private var content = Content()

    fun initialize() {}
    fun startProtocol(context: Context, selected: VpnProtocol?, newStatus: VpnStatus,
                      isReconnecting: Boolean = false, requiresAction: Boolean = false,
                      isWaitingForNetwork: Boolean = false, openApp: Boolean = false,
                      amnezia: Boolean = false, stealth: Boolean = false) {
        HarnessControl.notifications += "startProtocol($selected,$newStatus,reconnecting=$isReconnecting,action=$requiresAction)"
        if (newStatus == VpnStatus.ERROR) HarnessControl.errorNotificationFailure?.let { throw VpnNativeException(it) }
        show(context, Content(newStatus, selected, isReconnecting, requiresAction, isWaitingForNetwork,
            stealth = stealth, openApp = openApp, amnezia = amnezia))
    }
    fun start(context: Context, initialStatus: VpnStatus, amnezia: Boolean = false) {
        HarnessControl.notifications += "start($initialStatus)"
        show(context, Content(initialStatus, VpnProtocol.WIREGUARD, amnezia = amnezia))
    }
    fun update(context: Context, newStatus: VpnStatus, isReconnecting: Boolean = false, isWaitingForNetwork: Boolean = false,
               isStealth: Boolean? = null, isStealthStalled: Boolean = false) {
        HarnessControl.notifications += "update($newStatus)"
        refuseConnected(newStatus)
        synchronized(this) {
            show(context, content.copy(status = newStatus, reconnecting = isReconnecting, waitingForNetwork = isWaitingForNetwork,
                stealthStalled = isStealthStalled, stealth = isStealth ?: content.stealth))
        }
    }
    /** OpenVpnService's refresh, as the real one posts it through startProtocol: shown, not journaled as a bridge call. */
    internal fun showOpenVpn(context: Context, status: VpnStatus, reconnecting: Boolean) =
        show(context, Content(status, VpnProtocol.OPENVPN, reconnecting))
    private fun show(context: Context, shown: Content) = synchronized(this) {
        content = shown
        val words = VpnNotificationText.of(shown.protocol, shown.status, shown.reconnecting, shown.actionRequired,
            shown.waitingForNetwork, shown.stealth, shown.stealthStalled, shown.openApp, shown.amnezia)
        HarnessControl.shownNotifications += "${words.title(context)} / ${words.text(context)}"
    }
    internal fun resetShown() = synchronized(this) { content = Content() }
    /** HarnessControl.connectedNotificationRefused: Android refuses the foreground service start of a CONNECTED tunnel. */
    internal fun refuseConnected(status: VpnStatus) {
        if (status == VpnStatus.CONNECTED && HarnessControl.connectedNotificationRefused) {
            throw IllegalStateException("startForegroundService() not allowed")
        }
    }
    fun stop(context: Context) { HarnessControl.notifications += "stop" }
    fun relocalize() {
        HarnessControl.notifications += "relocalize"
        HarnessControl.relocalizeFailure?.let { throw VpnNativeException(it) }
    }
}

internal object SharedVpnHost {
    @Volatile var flags: Pair<Boolean?, Boolean?> = false to false
    /** A host of this app runs: the one the bridge started, or the one a test says Android started. */
    fun running(): Boolean = HarnessControl.hostRunning
    fun systemFlags(): Pair<Boolean?, Boolean?> {
        if (Thread.currentThread().name == "harness-main") {
            HarnessControl.mainSystemFlagsGate?.let { gate -> HarnessControl.mainSystemFlagsGate = null; gate.hold() }
        } else {
            HarnessControl.workerSystemFlagsGate?.let { gate ->
                HarnessControl.workerSystemFlagsGate = null
                val reply = HarnessControl.workerSystemFlagsReply
                HarnessControl.workerSystemFlagsReply = null
                gate.hold()
                return currentFlags().also { reply?.hold() }
            }
        }
        return currentFlags()
    }
    private fun currentFlags(): Pair<Boolean?, Boolean?> {
        // As the real one: below Android 10 (SDK < Q) the host's answers are never read.
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) return null to null
        if (HarnessControl.flagsNeedAHost && !HarnessControl.hostRunning) return null to null
        return flags
    }
    fun settingsIntent() = Intent(android.provider.Settings.ACTION_VPN_SETTINGS)
    /** Android's own starts a host received (onStartCommand), as the real one counts them. */
    fun systemStartCount(): Long = HarnessControl.systemStarts.get()
    /**
     * Only the host the bridge itself started is modelled: a stop of that one is counted. As the real
     * one, nothing is stopped below Android 10 (SDK < Q), where a permanent VPN cannot be read.
     */
    fun stopIfNotPermanent() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) return
        HarnessControl.duringHostStop?.let { HarnessControl.duringHostStop = null; it() }
        if (!HarnessControl.hostRunning) return
        HarnessControl.hostRunning = false
        HarnessControl.hostStops++
        HarnessControl.afterHostStop?.let { HarnessControl.afterHostStop = null; it() }
    }
    /**
     * The host of a tunnel, asked for here unless something else did: up HarnessControl.hostDelayMillis after
     * that. False when it is not after [timeoutMillis]. Its start is not counted: see above.
     */
    internal fun tunnelHost(timeoutMillis: Long): Boolean {
        val now = System.nanoTime()
        if (HarnessControl.hostReadyAt == 0L) HarnessControl.hostReadyAt = now + HarnessControl.hostDelayMillis * 1_000_000L
        val left = (HarnessControl.hostReadyAt - now) / 1_000_000L
        if (left > 0L) Thread.sleep(minOf(left, timeoutMillis))
        return left <= timeoutMillis
    }
    fun startAndAwait(context: Context, timeoutMillis: Long): Boolean {
        HarnessControl.awaitServiceReady()
        return tunnelHost(timeoutMillis).also { if (it) HarnessControl.hostRunning = true }
    }
    fun start(context: Context) {
        // As GoBackend.startHost: a running host needs no start.
        if (HarnessControl.hostRunning) return
        HarnessControl.hostStartFailure?.let { throw VpnNativeException(it) }
        HarnessControl.hostStarts++
        tunnelHost(0)
        HarnessControl.hostInForeground = HarnessControl.hostLateChecks == 0
        HarnessControl.hostRunning = true
        // ActivityManager reuses the record a dead process left: the new host's notification replaces its own.
        HarnessControl.orphanedHostNotification = null
        HarnessControl.hostStartGate?.let { HarnessControl.hostStartGate = null; it.hold() }
    }
    /** False while the host is not in the foreground yet (HarnessControl.hostLateChecks), as a busy main thread delays it. */
    fun awaitRunning(timeoutMillis: Long): Boolean {
        if (!HarnessControl.hostRunning) return false
        synchronized(HarnessControl) {
            if (HarnessControl.hostLateChecks > 0) { HarnessControl.hostLateChecks--; return false }
        }
        HarnessControl.hostInForeground = true
        return true
    }
    /**
     * As the real one: nothing while a host runs here (its record has this process); otherwise the
     * host is stopped by its component, which finds the record a dead process left (ActivityManager
     * never lists it to the app) and removes it with its notification. True when there was one.
     */
    fun releaseOrphanedHost(context: Context): Boolean {
        HarnessControl.orphanReleases++
        if (HarnessControl.hostRunning) return false
        HarnessControl.duringOrphanRelease?.let { HarnessControl.duringOrphanRelease = null; it() }
        return (HarnessControl.orphanedHostNotification != null).also { HarnessControl.orphanedHostNotification = null }
    }
}

/** What the app keeps about its updates: here, whether its network may be cut since the last one. */
object UpdateNotes {
    @Volatile var triedInVain = false
    fun unanswered(context: Context) { if (networkMaybeCut(context)) triedInVain = true }
    fun networkMaybeCut(context: Context): Boolean = cutNetwork(context) != null
    fun cutNetwork(context: Context): android.net.Network? = if (!unansweredSinceUpdate(context)) null
        else context.getSystemService(android.net.ConnectivityManager::class.java)?.physicalApiNetwork()
    fun unansweredSinceUpdate(context: Context): Boolean = HarnessControl.networkMaybeCut
    fun networkKept(context: Context) { HarnessControl.networkMaybeCut = false }
}

/** The restart anchor: records every arming decision (true = armed). */
class SystemVpnResumeSentinel {
    companion object {
        fun sync(context: Context, armed: Boolean) {
            if (Thread.currentThread().name != "harness-main") {
                HarnessControl.onSentinelSync?.let { hook -> if (hook()) HarnessControl.onSentinelSync = null }
            }
            // An idle uid may not start the sentinel: refused while the host is not in the foreground yet.
            if (armed && HarnessControl.hostRunning && !HarnessControl.hostInForeground) {
                HarnessControl.sentinelRefusals++
                return
            }
            HarnessControl.sentinel += armed
        }
        /** Only the announcement of an update, which this suite does not play, reads what this forgets. */
        fun forgetUpdate(context: Context) = Unit
        /** The end of the wait for the tile, before its job. */
        fun tileBound(context: Context) { HarnessControl.tileBound++ }
    }
}

internal object OpenVpnService {
    @Volatile private var accepted: List<String> = emptyList()
    internal fun excludeApplications(packages: List<String>) {
        HarnessControl.openVpnExclusions += packages.toList()
    }
    internal fun establishedExclusions(): List<String> = accepted
    /** Creates the interface at once (the real one, when Core asks), or keeps the retained one of a recovery. */
    internal fun start(context: Context, reconnecting: Boolean = false) {
        if (!reconnecting || !HarnessControl.openVpnHoldsInterface) {
            accepted = HarnessControl.openVpnExclusions.lastOrNull().orEmpty() - HarnessControl.appsGoneAtEstablish
        }
        HarnessControl.openVpnService += "start(reconnecting=$reconnecting)"
        WireGuardForegroundNotifier.showOpenVpn(context, VpnStatus.CONNECTING, reconnecting && HarnessControl.openVpnHoldsInterface)
    }
    // As the real one, which posts through the same notifier (« trafic bloqué » only on a retained interface).
    internal fun update(context: Context, status: VpnStatus, reconnecting: Boolean = false) {
        WireGuardForegroundNotifier.refuseConnected(status)
        WireGuardForegroundNotifier.showOpenVpn(context, status, reconnecting && HarnessControl.openVpnHoldsInterface)
        HarnessControl.onOpenVpnServiceUpdate?.let { HarnessControl.onOpenVpnServiceUpdate = null; it() }
    }
    internal fun stop(context: Context) { HarnessControl.openVpnService += "stop" }
    internal fun awaitReady(timeoutMillis: Long): Boolean {
        HarnessControl.awaitServiceReady()
        return true
    }
    /** A start here keeps its copy of the interface for a recovery, unless a test makes that duplicate fail. */
    internal fun holdsInterface(): Boolean = HarnessControl.openVpnHoldsInterface
}

/** Same tile contract as the real setLocale: persist, then request a tile refresh. */
class VpnForegroundService {
    companion object {
        internal fun setLocale(context: Context, languageCode: String?) {
            if (languageCode != null && NativeLocalePolicy.canonicalTag(languageCode) == null) {
                throw VpnNativeException("invalid_arguments")
            }
            HarnessControl.locales += languageCode
            VpnQuickTileService.requestUpdate(context)
        }
        internal fun relocalize(context: Context) { HarnessControl.serviceRelocalizations++ }
        internal fun localizedContext(context: Context): Context = context
    }
}

internal object DiagnosticsMetadata {
    fun collect(context: Context): Map<String, Any> = emptyMap()
}
