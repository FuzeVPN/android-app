package com.fuzevpn.android

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class QuickTileSnapshot(
    val state: VpnState,
    val profile: QuickTileProfile?,
    val canConnect: Boolean,
    /** Tile revision requested before this snapshot read any state. */
    val revision: Long = 0L,
    /** The app is carrying a connection request of its own (AndroidVpnBridge.appRequestPending). */
    val appRequest: Boolean = false,
    /** Without a tunnel, the storage refused a read for a moment: [profile] and [canConnect] are not known. */
    val unreadable: Boolean = false,
) {
    /**
     * No tunnel, and the app is on its way to one: the tile says an operation is under way and
     * takes no click, in place of offering the saved profile that request is replacing (A7).
     */
    val appBusy: Boolean get() = appRequest && state.status in setOf(VpnStatus.IDLE, VpnStatus.ERROR)
}

/**
 * The protocol the tile names: the state's, else the profile's; the localized stealth mode name while the state's
 * WireGuard tunnel goes through the stealth engine, as the notification and the application say, and, while the
 * state has no protocol, for a profile that asks for the stealth engine ([profileStealth]), which the tile's click
 * starts (campaign 15/12: after a stealth session, the idle tile said « WireGuard »). The ready tile uses
 * the automatic mode's own name when the next transport is not known until it connects.
 * The state's AmneziaWG flag takes precedence over any older saved profile, and AmneziaWG over stealth.
 * Null without a protocol.
 */
internal fun quickTileProtocolLabel(
    state: VpnState,
    profileProtocol: VpnProtocol?,
    profileAmnezia: Boolean = false,
    profileStealth: Boolean = false,
    stealthLabel: String = VpnNotificationText.DEFAULT_STEALTH_LABEL,
): String? {
    val protocol = state.protocol ?: profileProtocol ?: return null
    return VpnNotificationText.protocolLabel(
        protocol,
        stealth = if (state.protocol == null) profileStealth else state.stealth && state.protocol == VpnProtocol.WIREGUARD,
        amnezia = if (state.protocol == null) profileAmnezia else state.amnezia,
        stealthLabel = stealthLabel,
    )
}

/**
 * When SystemUI is taken as settled after the device started (elapsed realtime, milliseconds): 90 s, or 60 s after
 * [processStart] for a process Android started meanwhile, on a device whose start lasts longer.
 */
internal fun systemUiSettledAt(processStart: Long): Long =
    if (processStart < 180_000L) maxOf(90_000L, processStart + 60_000L) else 90_000L

/** Debug builds only: tile states and revisions, never account or location data. */
private inline fun tileDebug(message: () -> String) {
    if (BuildConfig.DEBUG) Log.d("FuzeVpnTile", message())
}

/** User-controlled reconnect/disconnect entry point; its only API access is the bridge's OpenVPN certificate renewal. */
class VpnQuickTileService : TileService() {
    private val tileScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var destroyed = false
    init { if (SystemClock.elapsedRealtime() < settledAt) startingInstance = WeakReference(this) }
    // Main thread only. SystemUI drops a START while this active tile listens
    // and stops it after each updateTile, so a publication can miss every read
    // (QT-REVOKE-OVPN-01): each STOP compares the rendered and requested revisions.
    private var renderedRevision = -1L
    // A busy render stands for the requests made before its click; a snapshot
    // read before it would bring back the clickable pre-click state (double tap).
    private var busyRevision = -1L
    private val snapshotLoader by lazy {
        QuickTileSnapshotLoader(
            scope = tileScope,
            load = {
                // Captured before any read: a later publication is newer than this snapshot.
                val requested = requestedRevision.get()
                val runtime = AndroidVpnBridge.obtain(applicationContext)
                val snapshot = try {
                    runtime.loadQuickTileSnapshot(deviceStopping) { withContext(Dispatchers.Main) { leaveTunnel(it) } }
                } catch (cancelled: CancellationException) {
                    throw cancelled // A later request reads again.
                } catch (_: Exception) {
                    QuickTileSnapshot(if (deviceStopping) VpnState() else runtime.quickTileState(), null, false)
                }
                snapshot.copy(revision = requested)
            },
            deliver = ::renderTile,
        )
    }

    // SystemUI keeps a click made on a lost binding and hands it over with the next one, just after its START. When
    // this app's own request, made once the wait is over, brings that binding, the click was made on what the tile
    // said long before: it decides nothing any more. A click of now binds the tile without any request.
    private var expectsKeptClick = false
    private var keptClickUntil = 0L

    override fun onCreate() {
        super.onCreate()
        // Bound after an update: the request held back until then is made.
        if (bindingLostUntil != 0L) {
            expectsKeptClick = askedAt != 0L && SystemClock.uptimeMillis() - askedAt < BOUND_BY_REQUEST_MS
            bindingLostUntil = 0L
            SystemVpnResumeSentinel.tileBound(applicationContext)
            requestListening(applicationContext)
        }
    }

    override fun onStartListening() {
        super.onStartListening()
        listeningInstance = WeakReference(this)
        tileDebug { "start listening" }
        snapshotLoader.startListening()
        if (expectsKeptClick) { expectsKeptClick = false; keptClickUntil = SystemClock.uptimeMillis() + KEPT_CLICK_MS }
    }

    override fun onTileRemoved() {
        super.onTileRemoved()
        tileDrawn = false
    }

    override fun onStopListening() {
        keptClickUntil = 0L
        // It still draws until SystemUI lets it go: a read under way must reach the tile.
        if (!isStartingInstance(this)) snapshotLoader.stopListening()
        if (listeningInstance?.get() === this) listeningInstance = null
        tileDebug { "stop listening rendered=$renderedRevision requested=${requestedRevision.get()}" }
        if (!destroyed) reconcile()
        super.onStopListening()
    }

    override fun onDestroy() {
        destroyed = true
        snapshotLoader.stopListening()
        if (listeningInstance?.get() === this) listeningInstance = null
        if (startingInstance?.get() === this) {
            startingInstance = null
            // What it drew may have gone to a tile left behind: a new instance draws on the visible one.
            requestListening(applicationContext)
        } else reconcile()
        tileScope.cancel()
        super.onDestroy()
    }

    /**
     * Never throws. A request this instance missed opens a new listening
     * window; it cannot loop, since each START reads the latest revision.
     */
    private fun reconcile() {
        if (renderedRevision < requestedRevision.get()) requestListening(applicationContext)
    }

    /** Any thread: reloads on the main thread, never on a destroyed instance, nor on a stopped one but the starting one. */
    private fun refreshWhileListening() {
        tileScope.launch(Dispatchers.Main) {
            if (!destroyed && (listeningInstance?.get() === this@VpnQuickTileService || isStartingInstance(this@VpnQuickTileService)) &&
                renderedRevision < requestedRevision.get()) updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        if (SystemClock.uptimeMillis() < keptClickUntil) {
            keptClickUntil = 0L
            updateTile()
            return
        }
        onSystemUiInUse(applicationContext)
        val runtime = AndroidVpnBridge.obtain(applicationContext)
        val click = runtime.quickTileClick()
        // unlockAndRun goes through the tile this instance was first bound to: one left behind while the
        // device started answers nothing, and the click would be lost. Unlocked, nothing is to be asked.
        if (isLocked) unlockAndRun { runClick(runtime, click) } else runClick(runtime, click)
    }

    private fun runClick(runtime: AndroidVpnBridge, click: AndroidVpnBridge.QuickTileClick) {
        if (destroyed) return
        // Never reinterpret a delayed click against the tunnel or profile now in its place.
        fun stillCurrent() = click == runtime.quickTileClick(click)
        if (!stillCurrent()) {
            requestUpdate(applicationContext)
            return
        }
        val state = runtime.quickTileState()
        val stopping = click.stopping
        // What a system start without a tunnel shows (its wait, its attempts, until the state
        // that replaces it, also once its waiting host is gone) has nothing the settings could
        // stop: the click ends that start in the app, as the app's own stop does.
        // The app's own request is under way with no tunnel yet: nothing to stop, and connecting
        // the saved profile would start what that request is replacing (A7).
        if (!stopping && runtime.appRequestPending()) {
            updateTile()
            return
        }
        val stopsRestore = stopping && runtime.userStopEndsSystemRestore()
        // An active (or Android 8–9 unverifiable) permanent VPN cannot be stopped by
        // the app. Check before the transition guard so the user can cancel an in-flight
        // connection through Android's own VPN settings. An OpenVPN recovery with no VPN
        // established reads the permanent VPN as the app knows it (userStopPermanentVpn).
        if (stopping && !stopsRestore && runtime.userStopOpensSettings()) {
            if (stillCurrent()) openVpnSettings(runtime) else requestUpdate(applicationContext)
            return
        }
        val transitional = state.status in setOf(
            VpnStatus.AUTHORIZING,
            VpnStatus.PREPARING,
            VpnStatus.CONNECTING,
            VpnStatus.DISCONNECTING,
        )
        // A tunnel recovery (WireGuard's or OpenVPN's) is stopped as the app's « Annuler » stops it
        // (campaign 28/11, E3): an active tile that did nothing would mislead.
        if (transitional && !state.isWireGuardRecovery && !state.isOpenVpnRecovery && !stopsRestore) {
            updateTile()
            return
        }
        markBusy()
        // The bridge captures this click's request epoch before dispatching
        // its storage checks; those checks must never block the UI thread.
        // A stop stays a stop: what it was to stop (a connected tunnel, a
        // tunnel recovery) may end for good while this click reads the
        // permanent VPN, and the bridge then connects nothing (review of E1-E3).
        runtime.toggleFromQuickTile(stopRestore = stopsRestore, stopping = stopping, stillCurrent = ::stillCurrent) { failureCode ->
            if (!destroyed) when {
                failureCode == QUICK_TILE_OPEN_SETTINGS -> openVpnSettings(runtime)
                // Published as an error too: the app says until when the API holds that renewal.
                quickTileFailureOpensApplication(failureCode) ||
                    failureCode == OpenVpnRenewal.RATE_LIMITED -> openApplication()
            }
            // SystemUI stopped the tile after the busy render, so updateTile()
            // would do nothing: every outcome, also a refusal that published
            // nothing, requests the bridge state in place of the busy render.
            requestUpdate(applicationContext)
        }
    }

    private fun markBusy() {
        // Takes the current revision instead of resetting it: the STOP after
        // this render re-requests only for a later publication, never the
        // clickable pre-click state while the click is being processed.
        busyRevision = requestedRevision.get()
        renderedRevision = busyRevision
        val localized = VpnForegroundService.localizedContext(this)
        qsTile?.apply {
            // As renderTile draws an unavailable tile: nothing of the previous render stays, not even
            // what a screen reader says.
            val working = localized.getString(R.string.vpn_tile_working)
            label = localized.getString(R.string.vpn_tile_label)
            state = Tile.STATE_UNAVAILABLE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) subtitle = working
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) stateDescription = working
            updateTile()
        }
    }

    private fun updateTile() = snapshotLoader.refresh()

    private fun renderTile(snapshot: QuickTileSnapshot) {
        // Read before the click: the busy render stays until a later request,
        // and the rendered revision never moves back to it, even without a tile.
        if (snapshot.revision <= busyRevision) return
        // Without a tile nothing can be drawn, and another START would not change that.
        val tile = qsTile ?: run {
            renderedRevision = snapshot.revision
            answerDeviceStopping(snapshot.revision)
            return
        }
        draw(tile, snapshot)
        renderedRevision = snapshot.revision
        answerDeviceStopping(snapshot.revision)
        tileDebug { "render status=${snapshot.state.status} revision=${snapshot.revision}" }
    }

    /**
     * The tunnel is over, but the storage does not say yet what the idle tile offers: an active tile would go on
     * showing that tunnel meanwhile. An interruption is told at once; otherwise the tile is busy until the read ends.
     * No revision is rendered: the STOP that follows this update asks for the read again.
     */
    private fun leaveTunnel(snapshot: QuickTileSnapshot) {
        val tile = qsTile?.takeIf { it.state == Tile.STATE_ACTIVE } ?: return
        draw(tile, snapshot.copy(appRequest = snapshot.appRequest || snapshot.state.status == VpnStatus.IDLE))
    }

    private fun draw(tile: Tile, snapshot: QuickTileSnapshot) {
        val state = snapshot.state
        val profile = snapshot.profile
        val localized = VpnForegroundService.localizedContext(this)
        val location = state.locationName ?: profile?.locationName
        val automatic = profile?.automaticAmnezia == true || profile?.wireGuardRequest?.transport == WireGuardTransport.AUTO
        // An unconfirmed stop still names its live target. The click retries that stop.
        val nextMode = if (automatic && snapshot.canConnect && state.locationId == null)
            localized.getString(R.string.vpn_protocol_automatic) else null
        val protocolLabel = quickTileProtocolLabel(
            state, profile?.protocol, profile?.amnezia == true,
            profileStealth = profile?.wireGuardRequest?.transport == WireGuardTransport.STEALTH,
            stealthLabel = localized.getString(R.string.vpn_protocol_stealth),
        ) ?: localized.getString(R.string.vpn_notification_title)
        val detail = if (snapshot.appBusy) localized.getString(R.string.vpn_tile_working) else when (state.status) {
            VpnStatus.CONNECTED -> localized.getString(
                R.string.vpn_tile_connected,
                protocolLabel,
                location.orEmpty(),
            )
            VpnStatus.AUTHORIZING, VpnStatus.PREPARING, VpnStatus.CONNECTING ->
                localized.getString(
                    // A WireGuard recovery, or a system start without a tunnel, waiting for a network (E1).
                    if (state.isWaitingForNetwork) R.string.vpn_tile_waiting_network
                    else if (state.isWireGuardRecovery || state.isOpenVpnRecovery || state.isSystemRestore) R.string.vpn_tile_reconnecting
                    else R.string.vpn_tile_connecting,
                    protocolLabel,
                )
            VpnStatus.DISCONNECTING -> localized.getString(R.string.vpn_tile_disconnecting)
            VpnStatus.ERROR -> if (profile == null && !snapshot.unreadable) {
                localized.getString(R.string.vpn_tile_setup_required)
            } else {
                val interrupted = localized.getString(R.string.vpn_tile_interrupted, protocolLabel)
                if (nextMode == null) interrupted else "$interrupted · $nextMode"
            }
            VpnStatus.IDLE -> if (profile == null || !snapshot.canConnect) {
                localized.getString(R.string.vpn_tile_setup_required)
            } else {
                localized.getString(
                    R.string.vpn_tile_ready,
                    nextMode ?: protocolLabel,
                    location.orEmpty(),
                )
            }
        }
        val tileState = if (snapshot.appBusy) Tile.STATE_UNAVAILABLE else when (state.status) {
            VpnStatus.CONNECTED -> Tile.STATE_ACTIVE
            // A recovery of a tunnel, or what a system start shows without one (its wait, its pause), stays
            // clickable: its click decides as the app's « Annuler » (onClick). A handshake does not (E3).
            VpnStatus.AUTHORIZING, VpnStatus.PREPARING,
            VpnStatus.CONNECTING, VpnStatus.DISCONNECTING ->
                if (state.isWireGuardRecovery || state.isOpenVpnRecovery || state.isSystemRestore) Tile.STATE_ACTIVE
                else Tile.STATE_UNAVAILABLE
            VpnStatus.IDLE, VpnStatus.ERROR -> Tile.STATE_INACTIVE
        }
        // Below Android 10 a tile has no subtitle: an active tile other than a connected tunnel's (a tunnel
        // recovery, what a system start shows between its attempts, with no tunnel at all) says what it does
        // in its label, which « FuzeVPN » alone would make read as a connected tunnel (review of E1-E3).
        tile.label = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && tileState == Tile.STATE_ACTIVE &&
            state.status != VpnStatus.CONNECTED) detail else localized.getString(R.string.vpn_tile_label)
        tile.state = tileState
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) tile.subtitle = detail
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) tile.stateDescription = detail
        tile.updateTile()
        tileDrawn = true
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openApplication() {
        val launch = packageManager.getLaunchIntentForPackage(packageName)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pending = PendingIntent.getActivity(
                    this,
                    41,
                    launch,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                startActivityAndCollapse(pending)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(launch)
            }
        } catch (_: RuntimeException) {
            updateTile()
        }
    }

    /** Sends the user to Android's VPN settings to stop the tunnel; settings that cannot open note no stop. */
    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openVpnSettings(runtime: AndroidVpnBridge) {
        // For a tile left behind while the device started, Android 14+ opens nothing and reports nothing, and
        // nothing tells that tile from the visible one. The visit is noted briefly then: long enough to stop
        // the VPN in settings that did open, too short to pass a later loss of the tunnel off as that stop.
        val unsure = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && isStartingInstance(this)
        val opened = runtime.sendToVpnSettings(unsure) { settings ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pending = PendingIntent.getActivity(
                    this,
                    42,
                    settings,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                startActivityAndCollapse(pending)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(settings)
            }
        }
        if (!opened) updateTile()
    }

    companion object {
        private val requestedRevision = AtomicLong()
        // Set and cleared on the main thread; weak, a service must not leak.
        @Volatile private var listeningInstance: WeakReference<VpnQuickTileService>? = null

        // While the device starts, SystemUI can build this tile several times and leave the earlier ones
        // behind. It binds the first by itself, and a service keeps the token of its first binding: as long as
        // that instance lives, it draws on the tile left behind. SystemUI lets it go 30 s after its last use,
        // unless a request binds the visible tile to it as well: that tile then keeps an old state until this
        // process ends or the panel closes again (Android 15 VM, 23/12/2026: 3 starts out of 5, with Android's
        // permanent VPN). So no request is made until SystemUI has settled, nor while an instance born before
        // then lives: that one draws by itself, right if its tile is the visible one, and asks once destroyed.
        private val settledAt = systemUiSettledAt(Process.getStartElapsedRealtime())
        // A SystemUI that keeps it bound this long afterwards is asked again as usual.
        private const val STARTING_INSTANCE_MS = 60_000L
        @Volatile private var startingInstance: WeakReference<VpnQuickTileService>? = null
        private fun isStartingInstance(instance: VpnQuickTileService) =
            startingInstance?.get() === instance && SystemClock.elapsedRealtime() < settledAt + STARTING_INSTANCE_MS

        // After an update, SystemUI may hold a binding that leads nowhere: no request until it has let it go
        // (tileBindingLostMillis) or bound the tile again, even for a user who opens the app meanwhile. It counts
        // the time awake (uptime) before it does, while its own start is told by the time since the device's.
        @Volatile private var bindingLostUntil = 0L
        // When the last request after that wait was made, 0 for none yet. SystemUI answers it at once, if at all: the first
        // may have come too soon, and a later one then brings the binding, with the click kept all along.
        @Volatile private var askedAt = 0L
        private const val BOUND_BY_REQUEST_MS = 5_000L
        // The kept click follows START at once; a click of now binds the tile at once, too, as it wakes this process.
        internal const val KEPT_CLICK_MS = 1_000L
        // The end of the wait comes this late, at least, in a process Android had frozen.
        private const val THAWED_MS = 200L

        /** What is left of the wait for a lost binding, 0 or less for none. */
        internal fun bindingWaitMillis(): Long = bindingLostUntil - SystemClock.uptimeMillis()

        /** The job of that wait woke this process: no click of now did, and the moment left to one is not needed. */
        internal fun endBindingWait() {
            if (bindingLostUntil != 0L) bindingLostUntil = SystemClock.uptimeMillis()
        }

        private fun quietMillis(): Long =
            if (systemUiSettled) bindingWaitMillis() else maxOf(settledAt - SystemClock.elapsedRealtime(), bindingWaitMillis())

        private val afterDeviceStart = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        private val waitingForSystemUi = AtomicBoolean()
        @Volatile private var systemUiSettled = false
        @Volatile private var deviceStopping = false
        // Main thread only.
        private var stoppingRevision = Long.MAX_VALUE
        private var onStoppingTileDrawn: (() -> Unit)? = null

        /** This process has drawn the tile, which the user has not removed since: SystemUI may have saved it. */
        internal var tileDrawn = false
            private set

        private fun answerDeviceStopping(revision: Long) {
            if (revision >= stoppingRevision) onStoppingTileDrawn?.let { onStoppingTileDrawn = null; it() }
        }

        /** The user has the app on screen or touches the tile, so SystemUI has settled: the tile follows at once. */
        internal fun onSystemUiInUse(context: Context) {
            // The stop of a secondary user can be called off, its process kept: its tunnel shows again.
            val calledOff = deviceStopping
            deviceStopping = false
            if (systemUiSettled && !calledOff) return
            systemUiSettled = true
            if (calledOff) requestUpdate(context) else if (waitingForSystemUi.get()) requestListening(context)
        }

        /**
         * The device is stopping, and the tunnel with it. SystemUI saves the tile and shows it again after the
         * next start, before any process of this app: it must not say then that a tunnel is connected.
         * Main thread; [drawn] runs there once the tile says so, or never when SystemUI does not bind it.
         */
        internal fun onDeviceStopping(context: Context, drawn: () -> Unit) {
            deviceStopping = true
            stoppingRevision = requestedRevision.get() + 1
            onStoppingTileDrawn = drawn
            requestUpdate(context)
        }

        /** Never throws: a tile refresh must not break a VPN state publication. */
        internal fun requestUpdate(context: Context) {
            // Every caller changed its state first, so a load that captures
            // this revision reads that state.
            val revision = requestedRevision.incrementAndGet()
            tileDebug { "request update revision=$revision" }
            requestListening(context)
            // SystemUI drops this START while the tile listens, and some
            // SystemUIs (Android 17 Compose QS, OEMs) never send the STOP that
            // reconciles it: the listening instance reads the update itself.
            (startingInstance ?: listeningInstance)?.get()?.refreshWhileListening()
        }

        /** As the process starts, before any request: none for [millis] (0: no wait). */
        internal fun holdRequests(millis: Long) {
            if (millis <= 0) return
            askedAt = 0L
            bindingLostUntil = SystemClock.uptimeMillis() + millis
        }

        private fun requestListening(context: Context) {
            if (!deviceStopping && startingInstance?.get()?.let(::isStartingInstance) == true) return
            val wait = quietMillis()
            if (wait > 0 && !deviceStopping) {
                // One later request stands for them all: the tile then reads the latest state.
                if (waitingForSystemUi.compareAndSet(false, true)) afterDeviceStart.launch {
                    delay(wait)
                    // Late: Android had frozen this process, and a click of now may be what woke it. It binds the tile first.
                    if (bindingLostUntil != 0L && askedAt == 0L && bindingWaitMillis() < -THAWED_MS) {
                        bindingLostUntil = SystemClock.uptimeMillis() + KEPT_CLICK_MS
                    }
                    waitingForSystemUi.set(false)
                    requestListening(context)
                }
                // Read again: the user may have come meanwhile, before there was a wait to end.
                if (quietMillis() > 0) return
            }
            askedAt = SystemClock.uptimeMillis()
            try {
                requestListeningState(
                    context.applicationContext,
                    ComponentName(context, VpnQuickTileService::class.java),
                )
            } catch (_: RuntimeException) {
                // Android 13 before QPR3 throws IllegalArgumentException for a
                // process outside the current user (C2-02); the tile then
                // refreshes on its next onStartListening.
            }
        }
    }
}
