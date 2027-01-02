package com.fuzevpn.android

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.fuzevpn.android.VpnActivityRequests.VpnPermissionRequest
import com.fuzevpn.android.openvpn.OpenVpnController
import com.fuzevpn.android.openvpn.OpenVpnRecoveryPolicy
import com.fuzevpn.android.openvpn.RecoveryAction
import com.fuzevpn.android.openvpn.OpenVpnRecoveryAttempt
import com.fuzevpn.android.openvpn.OpenVpnRenewalContract
import com.fuzevpn.android.openvpn.OpenVpnRevocationState
import com.fuzevpn.android.openvpn.RevokedOpenVpnIdentity
import com.fuzevpn.android.openvpn.certificateRefusedByServer
import com.fuzevpn.android.stealth.StealthCandidate
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.time.Instant

/**
 * The sole native API exposed to Flutter. It serializes all tunnel transitions
 * on one coroutine so a failed stop can never race a second protocol startup.
 * One instance per process ([obtain]): it owns the process's session renewal.
 */
internal class AndroidVpnBridge private constructor(
    context: Context,
) : MethodChannel.MethodCallHandler {
    private val appContext = context.applicationContext
    @Volatile private var channels: VpnChannels? = null

    // Last resort (C2-02): an escaped failure is logged by type only and never
    // reaches the process handler, which would also take a running tunnel down.
    private val lastResortHandler = CoroutineExceptionHandler { _, error ->
        Log.w(LOG_TAG, "Unhandled bridge operation failure: ${error.javaClass.simpleName}")
    }
    private val operationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + lastResortHandler)
    private val observerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + lastResortHandler)
    private val tunnelOperationMutex = Mutex()
    private val store = SecureKeystoreStore(appContext)
    private val tileProfileRevision = AtomicLong()
    private val quickTileProfiles = QuickTileProfileStore(store) {
        tileProfileRevision.incrementAndGet()
        VpnQuickTileService.requestUpdate(appContext)
    }
    private val sessionLifecycle = SessionLifecycle()
    private val resume: ResumeDisplay = ResumeDisplay(::syncProcessRestart)
    private val sessionStorage = SessionStorage(store, sessionLifecycle, resume)
    private val resumeRegistry = sessionStorage.resumeRegistry
    // Sole owner of the session's upgrade, refresh and logout (lock R, taken before the tunnel mutex).
    // One per process, as this bridge (obtain): every rotation of a grant is serialized on its R.
    // Explicit type: see openVpn below.
    private val sessionRenewal: SessionRenewal by lazy {
        SessionRenewal(
            transport = SessionRenewalApi(appContext),
            baseUrl = OpenVpnRenewalContract.baseUrl(BuildConfig.DEBUG, BuildConfig.DEBUG_API_BASE_URL),
            slots = sessionStorage::sessionRenewalSlots,
            read = store::readStrict,
            write = store::writeSlot,
            delete = store::deleteSlot,
            // The process-level scope, which no session end cancels: logouts are sent until answered.
            background = { block -> operationScope.launch { block() } },
            log = { Log.i(LOG_TAG, it) },
            // A tunnel of this app (even one still connecting) stops under the logout that ends its
            // session. Without one, the default route, as the Dart client's.
            logoutPhysical = { activeProtocol != null },
        )
    }
    private val sessionCalls = object : SessionStorage.Renewals(sessionStorage) {
        override val owner get() = sessionRenewal
        override val channelNeedsPhysicalNetwork: Boolean get() = activeProtocol != null && currentState.status != VpnStatus.CONNECTED
        override suspend fun <T> lockTunnel(block: () -> T): T = withTunnelOperation { block() }
    }

    private val tunnelRequestEpoch = AtomicLong()
    // The app is carrying a connection request of its own: it has stopped or not yet started a tunnel
    // and is still exchanging with the API before the command that connects (a change of location, of
    // protocol). The tile then says so, in place of offering the profile that request is replacing
    // (VM campaigns of 13/12 and 14/12, A7). In memory only, and it never outlives the activity whose
    // Flutter engine set it.
    private val appRequest = AtomicBoolean(false)
    // Automatic restoration owns publications without cancelling explicit commands.
    private val systemStartPublicationEpoch = AtomicLong()
    // Advanced under systemStartLock when an explicit command takes the tunnel
    // (admitExplicitCommand) and again when that mutex hold ends. A system
    // start that saw another value owns neither the engine, the durable record
    // nor the published state, even with the same request epoch (H-E22-N01-01).
    private val explicitAdmissionEpoch = AtomicLong()
    // Publication epoch of the last admitted system start that no longer owns
    // or attempts an engine: an older tile click may then run (H-E22-N01-02).
    private val releasedSystemStartEpoch = AtomicLong()
    private var systemRestoreInstance = -1L
    private val publicationSequence = AtomicLong()
    private val tunnelInstanceEpoch = AtomicLong()
    // Counts, under the tunnel mutex, each preparation or start of a connection with the stored OpenVPN
    // keys. A cleanup asked before it moved is for the keys as they were then (clearOpenVpnIdentity).
    private val openVpnIdentityUse = AtomicLong()
    // Two visits can refer to the same tunnel. Clear only the visit that actually ended.
    private class SettingsVisit(val instance: Long, val deadline: Long)
    private val settingsVisit = AtomicReference<SettingsVisit?>()
    // The tunnel instance whose host loss is being handled (NO_HOST_LOSS: none), see onVpnHostLost.
    private val hostLossInFlight = AtomicLong(NO_HOST_LOSS)
    // Written under the tunnel mutex: a reservation its start does not keep and the storage has not taken back yet
    // (returnReservation), until it does or a command ends the record. Every later start would refuse it.
    @Volatile private var unreturnedReservation: SystemVpnResumeRecord? = null
    // Guarded by systemStartLock: gives it back once that start has ended (giveReservationBackLater).
    private var reservationReturn: Job? = null
    private val connectivity = appContext.getSystemService(ConnectivityManager::class.java)
    private val physicalNetworks = PhysicalNetworkMonitor(connectivity)
    private val physicalNetworkSignal = physicalNetworks.signal
    private val wireGuardRecovery = WireGuardRecoveryPolicy(awakeMillis = android.os.SystemClock::uptimeMillis)
    private val automaticRoutes = AutomaticRouteMemory<Network>(android.os.SystemClock::elapsedRealtime)
    private var wireGuardRecoveryJob: Job? = null
    // The active tunnel owns its route attempts and retry deadlines under the tunnel mutex.
    private var tunnelRound: WireGuardRound? = null
    // One interface at a time. Only a proven WireGuard tunnel can join or leave Stealth in place.
    @Volatile private var wireGuardStage = AutomaticStage.WIREGUARD
    private val wireGuardAmnezia get() = wireGuardStage == AutomaticStage.AMNEZIAWG
    private val wireGuardStealth get() = wireGuardStage == AutomaticStage.STEALTH
    private val stealthOutbound = StealthOutboundRecovery(android.os.SystemClock::uptimeMillis)
    private var lateStealthSwitch: AtomicReference<Boolean?>? = null
    // Under the tunnel mutex: a tunnel of the Stealth preference recovered a whole window without
    // proof and without any usable entry (refreshStealthOutboundLocked). It keeps its interface and
    // says so (stealth_recovery_stalled) until it is proven again or its entries are usable again.
    private var stealthStalled = false
    private val systemStartLock = Any()
    @Volatile private var systemStart: SystemStart? = null
    private val systemStartInFlight get() = systemStart?.host?.inFlight == true
    // A READY wait on either host keeps the restart armed. Only its job may
    // clear the wait: a replacement can start before the old cleanup runs.
    @Volatile private var systemStartReadyWait: Job? = null
    // Android said that the device stops (letDeviceStop).
    @Volatile private var deviceStopping = false
    // The restore that reserved the record, for as long as it runs (giveBackAsDeviceStops).
    @Volatile private var reservedBy: Job? = null
    // What that waiting restart shows (guarded by systemStartLock): Android's own start, superseding
    // it, ends or replaces it as its own, so it is never left shown when that start ends early.
    private var processRestartShown: VpnState? = null
    // Explicit commands and host losses in progress: none of them may leave the restart armed.
    private val processRestartHolds = AtomicInteger()
    // The arming decision is computed and handed to the sentinel in one step, so a decision
    // computed before a stop's hold can never land after it.
    private val processRestartSyncLock = Any()
    // Only writers share this lock. Never call Android under it.
    private val stateLock = Any()
    @Volatile private var activeSessionEpoch = 0L
    // The callbacks below refer back to this bridge.  State the type explicitly
    // so Kotlin does not try to infer the property's type through that cycle.
    private val wireGuard: WireGuardController = WireGuardController(
        appContext,
        store,
        onUnexpectedTunnelDown = {
            val ticket = activeSessionEpoch
            val instance = tunnelInstanceEpoch.get()
            operationScope.launch { tunnelEndedUnexpectedly(ticket, instance) }
        },
    )
    private val deviceProfiles = DeviceProfiles(store, wireGuard, quickTileProfiles, sessionStorage, sessionLifecycle) {
        VpnQuickTileService.requestUpdate(appContext)
    }
    // This callback also reaches the bridge.  Avoid recursive inference from
    // the lazy delegate when compiling with Kotlin 2.3.
    private val openVpn: OpenVpnController by lazy {
        OpenVpnController(appContext) { openVpnSocketOpening() }
    }
    private val openVpnRenewal = OpenVpnRenewal(appContext, sessionStorage, quickTileProfiles, sessionCalls::sessionForApi)
    @Volatile private var recoveryIssue: String? = null
    private val tileRefresh = QuickTileRefresh(operationScope, openVpnRenewal.requests::remainingSeconds) {
        VpnQuickTileService.requestUpdate(appContext)
    }

    @Volatile
    private var currentState = VpnState()

    @Volatile
    private var activeProtocol: VpnProtocol? = null
    private val androidVpn = AndroidVpnProtection(appContext, connectivity) {
        if (activeProtocol == null) null else tunnelInstanceEpoch.get()
    }

    @Volatile private var activeTarget: TunnelTarget? = null
    private var wireGuardIpFamilies: List<String> = emptyList()

    @Volatile
    private var tunnelExclusions: TunnelExclusions? = null
    private val preferences = BridgePreferences(appContext, store, sessionLifecycle)

    // Publish and clear both readings together. A clock correction changes neither the age
    // of the proven session nor the original timestamp Flutter displays.
    private class ConnectionStart {
        val wallMillis = System.currentTimeMillis()
        private val elapsedMillis = SystemClock.elapsedRealtime()
        fun ageMillis() = SystemClock.elapsedRealtime() - elapsedMillis
    }

    @Volatile private var connectionStart: ConnectionStart? = null
    @Volatile private var provenConnectionProfile: QuickTileProfile? = null

    private val activityRequests = VpnActivityRequests(appContext, operationScope, sessionLifecycle, ::currentActivity, ::messageCode)

    // Main thread: Android's languages the notification and the tile were last drawn with.
    private var systemLanguages: String? = null
    // Last answer of VpnService.prepare during an explicit user action. The
    // tile never probes it, and a tile click calls it only after its local
    // checks: prepare revokes another app's VPN (C2-01, QT-REVOKE-OVPN-01).
    @Volatile private var vpnPermissionMissing = false

    private val recoveryPolicy = OpenVpnRecoveryPolicy()
    private val recoveryLock = Any()
    // Published under recoveryLock. A last command reply can read the job and target together
    // without taking that lock. Only a withdrawn run can remain with no job.
    @Volatile private var recovery: RecoveryRun? = null
    @Volatile private var openVpnTransition = false
    private var handledFailureGeneration = 0L
    @Volatile private var revocationState: OpenVpnRevocationState? = null
    private val physicalCallbackRegistered: Boolean

    private data class RecoveryRun(
        val target: RecoveryTarget,
        val job: Job?,
        val resumeOnRefusal: Boolean = target.action != RecoveryAction.STOP,
    )

    private data class RecoveryTarget(
        val request: Long,
        val generation: Long,
        // Core restarts keep this object. Even a new connection to the same node gets its own.
        val tunnel: TunnelTarget,
        val action: RecoveryAction,
        // The identity one of its restarts renewed, while none has proven it: the resume record still
        // names the former one. Kept by the recovery that goes on after a refused connection.
        @Volatile var renewed: OpenVpnRenewal.Activation? = null,
        // How the engine's last session ended, when this recovery went on after it. Kept the same way.
        @Volatile var survived: String? = null,
    )

    // Android 11 may refuse the callback for the process's lifetime. Watch the default
    // under the same lock as Core's failure handler until the next process (vm31j).
    private fun watchPhysicalNetworksWithoutCallback() = observerScope.launch {
        while (true) {
            synchronized(recoveryLock) {
                if (activeProtocol != VpnProtocol.OPENVPN) physicalNetworks.resetLegacy()
                else if (physicalNetworks.legacyLoss()) signalOpenVpnNetworkLoss()
            }
            physicalNetworkSignal.nudge()
            delay(1_000L)
        }
    }

    private fun physicalNetworkChanged() {
        operationScope.launch { withTunnelOperation {
            refreshWireGuardRecoveryLocked(sample = false)
            startWireGuardRecoveryObserverLocked()
        } }
    }

    private fun wireGuardRecoveryIsCurrent(): Boolean = activeProtocol == VpnProtocol.WIREGUARD &&
        wireGuardRecovery.tracks(tunnelInstanceEpoch.get()) &&
        // Request epochs cancel command preparation, not a still-live tunnel.
        // Session and tunnel-instance fences remain authoritative until stop.
        sessionLifecycle.isCurrent(activeSessionEpoch) &&
        currentState.run { status == VpnStatus.CONNECTED || isWireGuardRecovery }

    /** Called under the tunnel mutex; network generations reject a sample
     * that raced loss/return even while the backend worker was blocked. */
    private fun refreshWireGuardRecoveryLocked(sample: Boolean, moved: Boolean = false): TunnelStatistics? {
        if (!wireGuardRecoveryIsCurrent()) return null
        val physical = recoveryNetworksLocked()
        wireGuardRecovery.updateNetwork(physical)
        val sampled = sample && physical.available
        val statistics = if (sampled) try {
            wireGuard.statistics()
        } catch (_: Exception) { null } else null
        val after = if (sampled) recoveryNetworksLocked() else physical
        wireGuardRecovery.updateNetwork(after)
        if (!wireGuardRecoveryIsCurrent()) return null
        val sameNetwork = physical.generation == after.generation
        if (sameNetwork) wireGuardRecovery.observe(tunnelInstanceEpoch.get(), after.generation, statistics)
        val state = wireGuardRecovery.state
        val connected = state == WireGuardRecoveryPolicy.State.CONNECTED
        if (connected) tunnelRound?.pathProven(wireGuardStage, after)

        // A path change restarts the proof timer without changing the recovery state.
        val changedPath = moved || (wireGuardStealth && refreshStealthOutboundLocked(after)) ||
            reconcileStealthPathLocked()
        val status = if (connected) VpnStatus.CONNECTED else VpnStatus.CONNECTING
        // Preserve a stall while offline. Only proof or leaving stealth clears it.
        if (!wireGuardStealth || connected) stealthStalled = false
        val stalled = stealthStalled && state == WireGuardRecoveryPolicy.State.RECOVERING
        val code = if (stalled) STEALTH_RECOVERY_STALLED else state.messageCode
        val shown = currentState
        val accepted = statistics.takeIf { sameNetwork }
        if (!changedPath && shown.status == status && shown.messageCode == code) return accepted

        sessionLifecycle.publishIfCurrent(activeSessionEpoch) {
            if (!wireGuardRecoveryIsCurrent()) return@publishIfCurrent
            emitState(status, VpnProtocol.WIREGUARD, code)
            try {
                WireGuardForegroundNotifier.update(appContext, status,
                    isReconnecting = !connected,
                    isWaitingForNetwork = state == WireGuardRecoveryPolicy.State.WAITING_NETWORK,
                    isStealth = wireGuardStealth, isStealthStalled = stalled)
            } catch (_: Exception) { /* Notification refresh cannot invalidate peer proof. */ }
        }
        return accepted
    }

    // Independent of the next statistics read: frequent getState calls must not indefinitely postpone
    // the repair of a missed callback. The first watch, a change and a pending proof still check eagerly.
    private var nextInventoryAt = 0L

    private fun recoveryNetworksLocked(): PhysicalNetworkSnapshot {
        // Without the callback, followed only once a tunnel stops answering: assume a network unless none is known.
        if (!physicalCallbackRegistered) return physicalNetworks.reconcile().copy(available = physicalNetworks.present())
        val now = SystemClock.elapsedRealtime()
        if (initialConnection == null && now < nextInventoryAt) {
            val latest = physicalNetworks.snapshot()
            if (wireGuardRecovery.stableOn(latest)) return latest
        }
        // A missed loss can hide behind a transient Android failure. Share the short retry
        // deadline as well, so repeated getState calls cannot turn a refusal into a busy loop.
        val interval = if (physicalNetworks.refreshInventory()) STABLE_INVENTORY_MS else INVENTORY_RETRY_MS
        nextInventoryAt = SystemClock.elapsedRealtime() + interval
        return physicalNetworks.snapshot()
    }

    // Only observed for the first seconds of an established tunnel, never a permanent idle timer.
    // The usual recovery policy owns a later interruption or a physical handover.
    private var initialConnection: InitialTunnelWatch? = null

    /**
     * One observer per tunnel instance. With no network callback, sample just the initial peer,
     * independently of the OpenVPN poll. If it freezes, the same observer continues in recovery.
     */
    private fun startWireGuardRecoveryObserverLocked() {
        if (wireGuardRecoveryJob?.isActive == true) return
        val instance = tunnelInstanceEpoch.get()
        fun watching() = instance == tunnelInstanceEpoch.get() && when {
            wireGuardRecovery.tracks(instance) -> wireGuardRecoveryIsCurrent()
            else -> initialConnection != null && activeProtocol == VpnProtocol.WIREGUARD
        }
        if (!watching()) return
        wireGuardRecoveryJob = observerScope.launch {
            while (true) {
                delay(1_000L)
                val pending = withTunnelOperation {
                    if (!watching()) return@withTunnelOperation false
                    if (wireGuardRecovery.tracks(instance)) {
                        val stats = refreshWireGuardRecoveryLocked(sample = currentState.isWireGuardRecovery ||
                            initialConnection != null || wireGuardRecovery.readDue)
                        checkInitialConnectionLocked(stats)
                        followRecoveryLocked()
                    } else {
                        checkInitialConnectionLocked(runCatching { wireGuard.statistics() }.getOrNull())
                    }
                    watching()
                }
                if (!pending) break
            }
        }
    }

    // A refused callback can hide the inventory. Unknown presence permits a probe,
    // never a remembered blockage on an unidentified network.
    private fun PhysicalNetworkSnapshot.canProbe() = available || !physicalCallbackRegistered && physicalNetworks.present()

    private fun checkInitialConnectionLocked(statistics: TunnelStatistics?) {
        val observation = initialConnection ?: return
        val round = tunnelRound
        val physical = physicalNetworks.reconcile()
        // A newer command that still prepares itself leaves this tunnel, and what it shows, in place.
        if (round == null || !physical.canProbe() || !sessionLifecycle.isCurrent(round.ticket) ||
            currentState.status != VpnStatus.CONNECTED) {
            initialConnection = null
            return
        }
        // The path taken now has a window of its own, even if the recovery only started after the change.
        if (physical.generation != round.physical.generation) {
            initialConnection = null
            wireGuardRecovery.awaitProof()
            return
        }
        when (observation.sample(statistics)) {
            InitialTunnelWatch.Action.WAIT -> return
            InitialTunnelWatch.Action.HEALTHY -> initialConnection = null
            InitialTunnelWatch.Action.PROBE -> runCatching { wireGuard.probeTunnel() }
            InitialTunnelWatch.Action.FROZEN -> {
                initialConnection = null
                continueFrozenConnectionLocked(round, statistics)
            }
        }
    }

    /**
     * A proven handshake followed by unanswered traffic. The tunnel stays and recovers: its interface
     * keeps the traffic, its resume record stays READY, and the path may come back. Automatique goes on
     * with the paths of that interface that this command has not tried yet.
     */
    private fun continueFrozenConnectionLocked(round: WireGuardRound, statistics: TunnelStatistics?) {
        round.frozen()
        val direct = !wireGuardStealth
        val networks = recoveryNetworksLocked()
        val instance = tunnelInstanceEpoch.get()
        if (!wireGuardRecovery.tracks(instance)) wireGuardRecovery.start(instance, networks, statistics)
        wireGuardRecovery.suspect(statistics)
        // The stealth candidate in place just had its window: the next one follows it.
        if (!direct) stealthOutbound.follow(networks.outageGeneration, InitialTunnelWatch.FREEZE_MS)
        refreshWireGuardRecoveryLocked(sample = false)
        tryOtherPathLocked(frozen = direct)
    }

    /** Once a recovery looked for a proof: the probes that bring one, then Automatique's other paths. */
    private fun followRecoveryLocked() {
        if (!wireGuardRecoveryIsCurrent() || initialConnection != null) return
        if (wireGuardRecovery.probeDue()) runCatching { wireGuard.probeTunnel() }
        tryOtherPathLocked()
    }

    /**
     * Automatique, once the path in place had its whole window without an answer on a network that is
     * there (each stealth candidate has its own, and [frozen] says that the initial observation was
     * it). WireGuard and Stealth share one engine: the tunnel goes from one to the other, and back,
     * without touching its interface. AmneziaWG is another engine, with an interface of its own, and
     * Android lets packets out of the VPN each time an interface replaces another (measured on Android
     * 10, 14 and 16): no connected tunnel ever goes there, or leaves it. When that is all that is left to a
     * connection that froze at once, the next one starts with it (AutomaticRouteMemory.failedInPlace).
     * A manual protocol never changes.
     */
    private fun tryOtherPathLocked(frozen: Boolean = false) {
        val round = tunnelRound?.takeIf { wireGuardRecoveryIsCurrent() } ?: return
        val request = round.request
        if (request.transport != WireGuardTransport.AUTO ||
            wireGuardRecovery.state != WireGuardRecoveryPolicy.State.RECOVERING) return
        val stage = wireGuardStage
        val unanswered = if (stage == AutomaticStage.STEALTH) stealthOutbound.triedEveryCandidate else frozen || wireGuardRecovery.unanswered
        if (!unanswered) return
        val now = android.os.SystemClock.uptimeMillis()
        val networks = physicalNetworks.snapshot()
        if (!round.pathDue(networks, now)) return
        val plan = if (round.needsStealthPlan(stage)) stealthPlanFor(request)?.takeIf { it.candidates.isNotEmpty() } else null
        round.pathUnanswered(stage, plan != null, tunnelRequestEpoch.get(), networks)
        if (stage == AutomaticStage.WIREGUARD) {
            if (plan != null && moveToStealthLocked(request, plan)) return refreshAfterMoveLocked()
            round.stealthUnavailable() // A move that does not start had its turn.
        }
        val returned = stage == AutomaticStage.STEALTH && returnToNodeLocked(request)
        // Each round without an answer leaves the tunnel longer on the path that it has now.
        round.deferNextPath(now)
        if (returned) refreshAfterMoveLocked()
    }

    private fun refreshAfterMoveLocked() { refreshWireGuardRecoveryLocked(sample = false, moved = true) }

    /** A call that expired may still complete on the engine worker: see reconcileStealthPathLocked. */
    private fun moveToStealthLocked(request: WireGuardRequest, plan: StealthPlan): Boolean {
        val moved = try { wireGuard.moveToStealth(plan, request.endpoint) } catch (_: Exception) { false }
        if (moved) followStealthTunnelLocked()
        return moved
    }

    private fun stopWireGuardRecoveryLocked() {
        initialConnection = null
        tunnelRound?.resetBackoff()
        wireGuardRecoveryJob?.cancel()
        wireGuardRecoveryJob = null
        wireGuardRecovery.stop()
        lateStealthSwitch = null
        stealthOutbound.stop()
    }

    /**
     * Under the tunnel mutex. Read fresh entries only when the policy calls for a switch
     * (furtif §2.4). RESTART goes back to the first candidate after a physical outage.
     * NEXT follows a full window without proof. Only then may missing or expired entries
     * send Automatique back to its node. Manual Stealth keeps the interface and reports
     * a stall. A refused read leaves the current outbound alone in either mode.
     */
    private fun refreshStealthOutboundLocked(physical: PhysicalNetworkSnapshot): Boolean {
        // A timed-out switch may still be running. Do not queue another behind it: the new
        // candidate gets its whole window from the first observation of the completed switch.
        lateStealthSwitch?.let { late ->
            val opened = late.get() ?: return false
            lateStealthSwitch = null
            if (opened && wireGuardRecovery.state == WireGuardRecoveryPolicy.State.RECOVERING) {
                wireGuardRecovery.awaitProof()
                stealthOutbound.opened()
            }
        }
        val next = when (stealthOutbound.next(wireGuardRecovery.state, physical.outageGeneration, physical.generation)) {
            StealthOutboundRecovery.Action.NONE -> return false
            StealthOutboundRecovery.Action.RESTART -> false
            StealthOutboundRecovery.Action.NEXT -> true
        }
        val request = tunnelRound?.request ?: return false
        val usable = usableStealthEntries(request) ?: return false
        if (usable.candidates.isNotEmpty()) {
            val wasStalled = stealthStalled
            stealthStalled = false
            val continued = next && wireGuard.stealthCandidates() == usable.candidates
            stealthOutbound.entriesReady(continued, usable.candidates.size)
            // tryOtherPathLocked owns the return to the node. Never reopen the first candidate
            // just to leave it, or a refused switch could strand Automatique on this path.
            if (request.transport == WireGuardTransport.AUTO && stealthOutbound.triedEveryCandidate) return false
            val attempt = AtomicReference<Boolean?>()
            // Its window is short: probed from its start, or a device at rest would receive no data in it. Even
            // when the call below fails: the engine worker may still open the candidate.
            wireGuardRecovery.awaitProof()
            try {
                wireGuard.restartStealthOutbound(next, usable.candidates, usable.keepalive, usable.validUntil, attempt::set)
                return false
            } catch (error: Exception) {
                if (error is java.util.concurrent.TimeoutException) lateStealthSwitch = attempt
                if (error !is VpnNativeException || error.code != STEALTH_ENTRIES_UNAVAILABLE) return false
                // Expired on the worker since the read: follow the same policy as an empty list.
                stealthStalled = wasStalled
            } finally {
                if (attempt.get() == true) {
                    lateStealthSwitch = null
                    stealthOutbound.opened()
                }
            }
        }
        stealthOutbound.unavailable()
        if (!next || wireGuardRecovery.state != WireGuardRecoveryPolicy.State.RECOVERING) return false
        if (request.transport == WireGuardTransport.AUTO) return returnToNodeLocked(request)
        stealthStalled = true
        return false
    }

    /**
     * A move or return in Automatique can finish on the worker after its caller timed out.
     * Follow the live tunnel either way. A lost interface belongs to its down report.
     */
    private fun reconcileStealthPathLocked(): Boolean {
        if (tunnelRound?.request?.transport != WireGuardTransport.AUTO) return false
        val joined = wireGuard.stealthCandidate() != null
        if (joined == wireGuardStealth) return false
        if (joined) followStealthTunnelLocked()
        else if (wireGuard.isConnected()) followDirectTunnelLocked()
        else return false
        return true
    }

    private fun returnToNodeLocked(request: WireGuardRequest): Boolean {
        val returned = try {
            wireGuard.returnStealthTunnelToNode(request.endpoint)
        } catch (_: Exception) {
            // The engine still carries the tunnel: the next restart decides again.
            false
        }
        if (returned) followDirectTunnelLocked()
        return returned
    }

    /** From here the tunnel reaches its node directly, and has a whole window to prove it. */
    private fun followDirectTunnelLocked() {
        wireGuardStage = AutomaticStage.WIREGUARD
        lateStealthSwitch = null
        stealthOutbound.stop()
        wireGuardRecovery.awaitProof()
    }

    /** From here the tunnel goes through the stealth engine, whose first candidate has just been opened. */
    private fun followStealthTunnelLocked() {
        wireGuardStage = AutomaticStage.STEALTH
        stealthStalled = false
        stealthOutbound.follow(physicalNetworks.snapshot().outageGeneration)
        wireGuardRecovery.awaitProof()
    }

    /** What a restart of the stealth outbound can try, and the deadline for opening it on the worker. */
    private class UsableStealthEntries(val candidates: List<StealthCandidate>, val keepalive: Int, val validUntil: Instant)

    /**
     * The candidates of the account's stored entries usable now for [request]'s device, location
     * and endpoint, in the contract's order (entries, transports, then families with the physical
     * network's current IPv6 route), and those entries' persistent keepalive. No candidate when there
     * are none usable; null when they cannot be read now. Never throws.
     */
    private fun usableStealthEntries(request: WireGuardRequest): UsableStealthEntries? = try {
        deviceProfiles.matchingStealthEntries(request)
            ?.let { UsableStealthEntries(it.candidates(physicalNetworks.hasIpv6Route()), it.persistentKeepalive, it.validUntil) }
            ?: UsableStealthEntries(emptyList(), 0, Instant.MIN)
    } catch (_: Exception) {
        null
    }

    internal fun appRequestPending(): Boolean = appRequest.get()

    private fun setAppRequest(pending: Boolean) {
        if (appRequest.getAndSet(pending) == pending) return
        VpnQuickTileService.requestUpdate(appContext)
        if (!pending) operationScope.launch { withTunnelOperation { endIdleHost() } }
    }

    /**
     * Under the tunnel mutex: an internal stop keeps the host for the tunnel that follows it. None does once the
     * app's request is over (« Annuler », a change the server refused): that host would show a notification without a VPN.
     */
    private fun endIdleHost() {
        if (releaseIdleHost(eligible = { !appRequest.get() && currentState.status == VpnStatus.IDLE }) { SharedVpnHost.stopIfNotPermanent() }) {
            synchronized(systemStartLock) { republishIdleAfterHostStop() }
        }
    }

    private fun checkRequest(epoch: Long) {
        if (tunnelRequestEpoch.get() != epoch) throw VpnNativeException("session_operation_cancelled")
    }

    private fun cancelSystemStart() = synchronized(systemStartLock) {
        val epoch = tunnelRequestEpoch.incrementAndGet()
        systemStart?.job?.cancel()
        systemStart = null
        // A command or a host loss ends a deferred start of Android as it ends a running one.
        hostRelease?.deferred = false
        epoch
    }

    // Owned by the current tunnel mutex holder. Reads and observations make no admission.
    private enum class Admission { COMMAND, RESTORE }
    private var admission: Admission? = null

    /** Every caller is an explicit command holding the tunnel mutex. */
    private fun admitExplicitCommand() = synchronized(systemStartLock) {
        admission = Admission.COMMAND
        explicitAdmissionEpoch.incrementAndGet()
        // Superseded: a restore pausing between attempts ends now, not at its next step.
        systemStart?.job?.cancel()
    }

    /** Ends one tunnel-mutex hold, before another waiter can take the mutex. */
    private fun closeTunnelHold() {
        val owner = admission ?: return
        admission = null
        synchronized(systemStartLock) {
            when (owner) {
                Admission.COMMAND -> explicitAdmissionEpoch.incrementAndGet()
                // A failed attempt lets an older tile click queued behind it run.
                Admission.RESTORE -> releasedSystemStartEpoch.set(systemStartPublicationEpoch.get())
            }
        }
    }

    /** A successful retry takes back the admission that its earlier failure gave to an older tile click. */
    private fun confirmRestoredTunnelLocked() {
        admission = null
        releasedSystemStartEpoch.compareAndSet(systemStartPublicationEpoch.get(), NO_RELEASED_SYSTEM_START)
    }

    /** No newer admitted system start still owns or attempts the engine. */
    private fun systemStartAllows(publicationEpoch: Long): Boolean {
        val current = systemStartPublicationEpoch.get()
        return current == publicationEpoch || current == releasedSystemStartEpoch.get()
    }

    /** A failed block may leave the record READY on disk. Disarm this process before reporting it. */
    private fun blockResume(code: String): String = try {
        resumeRegistry.block(code)
        resume.blocked(code)
    } catch (error: Exception) {
        resume.noteDurable(null)
        resume.writeFailed(error)
    }

    private fun invalidateSystemResume() {
        admitExplicitCommand()
        invalidateResumeRecord()
    }

    // Already admitted. An explicit connection ends the record only after its last check, just before
    // stopping the existing tunnel (B5). Never give a stopped reservation back, even on storage failure.
    private fun invalidateResumeRecord() {
        unreturnedReservation = null
        resume.write(ready = false) { resumeRegistry.invalidate() }
    }

    private fun localSession(profile: QuickTileProfile): String =
        sessionStorage.localSession(profile.accountId, profile.deviceId)

    /** At process start, off the main thread: logouts an earlier process wrote are sent until answered. */
    private fun resumeSessionLogouts() {
        operationScope.launch { sessionRenewal.resumeLogouts() }
    }

    private fun localIdentity(profile: QuickTileProfile): String = when (profile.protocol) {
        VpnProtocol.WIREGUARD -> wireGuard.existingIdentityFingerprint(profile.accountId, amnezia = profile.amnezia)
        VpnProtocol.OPENVPN -> openVpn.existingIdentityFingerprint(profile.accountId, profile.deviceId)
    }

    // An automatic tile always retains the WG request and starts a fresh plan. When AWG won,
    // verify its actual proof separately before binding the restart record to the WG identity.
    private fun provenWireGuardIdentity(profile: QuickTileProfile): String {
        if (profile.wireGuardRequest?.transport == WireGuardTransport.AUTO && wireGuardAmnezia) {
            val current = wireGuard.currentConnectionIdentityFingerprint(profile.accountId, amnezia = true)
            if (wireGuard.existingIdentityFingerprint(profile.accountId, amnezia = true) != current) {
                throw VpnNativeException("system_vpn_resume_identity_changed")
            }
            return localIdentity(profile)
        }
        return wireGuard.currentConnectionIdentityFingerprint(profile.accountId, amnezia = profile.amnezia)
    }

    private fun recordProvenConnection(profile: QuickTileProfile, restoring: Boolean, sessionPayload: String? = null,
        renewedRecoveryConsumed: Boolean? = null, replacePrimary: Boolean = false) {
        // Explicit starts retain their validated session only while holding the
        // operation mutex. Publication still checks the live session ticket,
        // request epoch and expiry. System restoration keeps its strict reads.
        val session = sessionPayload ?: localSession(profile)
        if (sessionStorage.usableSession(profile.accountId, session) == null) throw VpnNativeException("system_vpn_resume_session_invalid")
        // An automatic renewal replaced the identity the record names: only this proven
        // connection can name the new one, and the failure-recovery budget stays as it was.
        val completes = restoring && renewedRecoveryConsumed == null && !replacePrimary
        val identity = if (completes && !(wireGuardAmnezia && profile.wireGuardRequest?.transport == WireGuardTransport.AUTO)) {
            localIdentity(profile)
        } else when (profile.protocol) {
            VpnProtocol.WIREGUARD -> provenWireGuardIdentity(profile)
            VpnProtocol.OPENVPN -> openVpn.currentConnectionIdentityFingerprint(profile.accountId, profile.deviceId)
        }
        resume.write(ready = true) {
            if (completes) {
                if (resumeRegistry.complete(session, identity, givenBack = deviceStopping) == null) throw VpnNativeException("system_vpn_resume_identity_changed")
            } else {
                // A restart with a newly prepared primary still needs its original reservation.
                val consumed = if (replacePrimary) {
                    val saved = resumeRegistry.snapshot()?.takeIf(::heldByRestore)?.takeIf {
                        val candidate = it.profile
                        candidate.automaticAmnezia && candidate.deviceId == profile.deviceId &&
                            candidate.accountId == profile.accountId && candidate.locationId == profile.locationId &&
                            localIdentity(candidate) == it.identityFingerprint &&
                            sessionStorage.usableSession(profile.accountId, session)?.fingerprint == it.sessionFingerprint
                    } ?: throw VpnNativeException("system_vpn_resume_identity_changed")
                    saved.recoveryConsumed
                } else renewedRecoveryConsumed ?: false
                // Write the tile first: a failed durable resume write never arms a restart.
                quickTileProfiles.write(profile, identity.takeIf { profile.protocol == VpnProtocol.OPENVPN })
                resumeRegistry.arm(profile, session, identity, consumed)
            }
        }
        provenConnectionProfile = profile
    }

    // A restore without a tunnel is stopped here. Android 8–9 cannot stop the host
    // left after a failed restore. An engine whose stop failed still follows its host.
    internal fun userStopEndsSystemRestore(): Boolean = currentState.run {
        status != VpnStatus.CONNECTED && (systemStartInFlight ||
            restoreView != RestoreView.NONE && activeProtocol == null &&
            (status != VpnStatus.ERROR || Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q))
    }

    internal fun userStopOpensSettings(): Boolean = userStopRequiresSettings(userStopPermanentVpn())

    internal fun userStopPermanentVpn(): Boolean? = androidVpn.permanentForStop(
        recoveringOpenVpn = activeProtocol == VpnProtocol.OPENVPN && currentState.isOpenVpnRecovery,
    )

    /**
     * [restoreShown]: whether the state being published is a system start's own without a tunnel
     * (publishState); null for a read of what is shown now (RestoreView.SHOWN).
     */
    private fun systemProtectionSnapshot(refresh: Boolean = false, restoreShown: Boolean? = null): Map<String, Any?> {
        if (refresh && !systemStartInFlight) resume.refresh(resumeRegistry, tunnelUp = activeProtocol != null)
        val shown = restoreShown ?: currentState.showsRestore
        val flags = androidVpn.flags { systemStartInFlight || shown }
        val shownResume = resume.current
        return mapOf("always_on" to flags.first, "lockdown" to flags.second,
            "resume_state" to shownResume.state.wireValue, "resume_error" to shownResume.error)
    }

    /** Android callbacks only enqueue work. No worker join or storage access here. */
    internal fun onSystemVpnStart() { startSystemRestore(selfStarted = false) }

    /**
     * Sticky restart of SystemVpnResumeSentinel after a process death with a tunnel, whether or not
     * it is Android's permanent VPN. Enqueues only: the restore shows nothing, writes nothing and starts no host before
     * every read-only check has passed. Without a network it then waits for one, for as long as
     * it takes, with its host in the foreground and the record READY (D1, campaign 26/11).
     */
    internal fun onProcessRestart() { if (!startSystemRestore(selfStarted = true)) syncProcessRestart() }

    // Publish the job and its own service together. The callback never pairs
    // an old job with a new service, even during admission or cleanup.
    private class SystemStart(val job: Job, val host: SystemRestoreHost)

    /** A restore is under way and no host of this app keeps the process yet. Never waits: read from the main thread. */
    internal fun restartAwaitsHost(): Boolean = systemStart?.job?.isActive == true && !SharedVpnHost.running()

    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
    private fun startSystemRestore(selfStarted: Boolean): Boolean = synchronized(systemStartLock) {
        if (activeProtocol != null) return@synchronized false
        // endHostRelease replays Android's start on a fresh host.
        if (!selfStarted) hostRelease?.let {
            it.deferred = true
            return@synchronized true
        }
        val running = systemStart
        if (running?.job?.isActive == true) {
            if (selfStarted || !running.host.replaceable) return@synchronized false
            running.job.cancel()
        }
        // Android inherits the visible wait, even while a cancelled restart is cleaning up.
        val inherited: VpnState? = if (selfStarted) null else processRestartShown
        val epoch = tunnelRequestEpoch.get()
        val ticket = sessionLifecycle.ticket()
        // Admission or release of an explicit command may leave the request epoch unchanged.
        val authority = explicitAdmissionEpoch.get()
        recoveryIssue = null
        // ATOMIC guarantees cleanup of the inherited wait even if cancelled before launch.
        // The first owner check takes the same lock, after publication.
        val host = SystemRestoreHost(appContext, androidVpn, selfStarted)
        val started = operationScope.launch(start = CoroutineStart.ATOMIC) {
            RestoreJob(host, epoch, ticket, authority, inherited, coroutineContext.job).run()
        }
        systemStart = SystemStart(started, host)
        true
    }

    /** One job owns these fields. The tunnel mutex protects the record, the start lock the publications. */
    private inner class RestoreJob(
        private val host: SystemRestoreHost,
        private val epoch: Long,
        private val ticket: Long,
        authority: Long,
        inherited: VpnState?,
        private val job: Job,
    ) {
        private val selfStarted get() = host.selfStarted
        private var waitingSince = publicationSequence.get()
        private val access = RestoreAccess(authority, androidVpn, selfStarted)
        private var lookedAt: QuickTileProfile? = null
        private var admitted: Long? = null
        private var restoring: VpnState? = inherited

        // What this job last published. Another start may already have changed the display.
        private var shownStep: ResumeState? = null
        private val refusalShown get() = shownStep == ResumeState.BLOCKED
        private val attempt = SystemRestoreAttempt(physicalNetworkSignal, ::stillCurrent, ::restoreHasNetwork)
        private var storage = LastingStorageFailure()

        suspend fun run() {
            var restored = false
            var relinquished = false
            var outcome = "superseded"
            try {
                // Credential-encrypted storage is never read before first unlock.
                host.awaitPlatform { checkRequest(epoch) }
                val reserved = attempt.reserve(::claim, ::waitForStorage) { host.rearm(operationScope, ::syncProcessRestart) }
                resetStorageFailures()
                restoreReserved(reserved)
                restored = true
                outcome = "restored"
            } catch (skip: ProcessRestartSkip) {
                // Android's host may need releasing even before the first wait was shown.
                relinquished = !selfStarted || admitted != null
                outcome = "skipped " + skip.code
            } catch (_: CancellationException) {
                // A replacing operation owns shutdown and durable invalidation.
            } catch (error: Exception) {
                outcome = handleFailure(error)
            } finally {
                finish(restored, relinquished, outcome)
            }
        }

        private fun stillCurrent(): Boolean = synchronized(systemStartLock) {
            systemStart?.job === job && tunnelRequestEpoch.get() == epoch &&
                sessionLifecycle.isCurrent(ticket) && explicitAdmissionEpoch.get() == access.authority
        }

        private fun checkAuthority(requireIdle: Boolean = false) {
            checkRequest(epoch)
            sessionLifecycle.check(ticket)
            if ((requireIdle && activeProtocol != null) || explicitAdmissionEpoch.get() != access.authority) {
                throw CancellationException("system_vpn_start_superseded")
            }
        }

        // A queued start must never clean up a successful explicit connection.
        private fun checkStillOurs() = checkAuthority(requireIdle = true)

        // Under systemStartLock. A storage read, a write or an Android call may span a cancellation.
        private fun checkOwner() {
            if (systemStart?.job !== job) throw CancellationException("system_vpn_start_superseded")
            checkAuthority()
        }

        private fun resetStorageFailures() {
            storage = LastingStorageFailure()
            recoveryIssue = null
        }

        private fun showRestoreError(code: String): VpnState? {
            val profile = lookedAt
            val amnezia = if (activeProtocol == null) profile?.amnezia == true else wireGuardAmnezia
            val shown = emitState(VpnStatus.ERROR, activeProtocol ?: profile?.protocol, code,
                restore = activeProtocol == null, amnezia = amnezia)
            // Stealth entries are imported by the app only: the user has to open it.
            WireGuardForegroundNotifier.startProtocol(appContext, activeProtocol ?: profile?.protocol,
                VpnStatus.ERROR, requiresAction = trafficUnprotectedAfter(code),
                openApp = code == STEALTH_ENTRIES_UNAVAILABLE, amnezia = shown?.amnezia ?: amnezia,
                stealth = shown?.stealth == true)
            return shown
        }

        // Before reservation the wait and its owner are published together. A repeated storage
        // refusal may renew this hold without sending an identical notification.
        private fun showRestoreStep(waiting: Boolean, startingHost: Boolean = false, publish: Boolean = true) {
            val ready = admitted == null
            val unprotected = publish && !startingHost && trafficUnprotected() // before taking the lock
            synchronized(systemStartLock) {
                checkOwner()
                if (publish) {
                    val step = if (waiting) ResumeState.WAITING_NETWORK else ResumeState.RESTORING
                    resume.step(step, keepError = startingHost)
                    val shown = lookedAt // May be null if the record itself was unreadable.
                    restoring = emitState(VpnStatus.CONNECTING, shown?.protocol, "system_vpn_restoring", restore = true, amnezia = shown?.amnezia == true)
                    if (host.replaceable) processRestartShown = restoring
                    shownStep = step
                    // A waiting host already posted its notification before entering foreground.
                    if (!startingHost) host.notify(shown, waiting, unprotected)
                }
                if (ready) {
                    systemStartReadyWait = job
                    host.waiting()
                    resume.waitingOnReady()
                }
            }
            if (ready) syncProcessRestart()
        }

        // Announce before starting the foreground service. Before reservation, tell the user
        // when traffic is unprotected. A refused start must not strand a reservation or its text.
        private fun startForegroundHost(waiting: Boolean, reserved: Boolean = false) {
            try {
                host.notify(lookedAt, waiting, unprotected = !reserved && trafficUnprotected())
                synchronized(systemStartLock) { checkOwner() }
                host.start()
            } catch (error: Exception) {
                runCatching { WireGuardForegroundNotifier.startProtocol(appContext, null, VpnStatus.IDLE) }
                if (error is CancellationException) throw error
                throw ProcessRestartSkip(messageCode(error, "vpn_host_unavailable"))
            }
        }

        // A process restart needs a foreground host even before reservation.
        private suspend fun holdWaitingHost(forNetwork: Boolean): Boolean {
            startForegroundHost(waiting = forNetwork)
            host.waiting()
            waitingSince = publicationSequence.get()
            // In the foreground before arming: an idle uid may not start the sentinel.
            val lateHost = !host.awaitForeground()
            showRestoreStep(forNetwork, startingHost = true)
            Log.i(LOG_TAG, "Permanent VPN process restart: waiting for " + if (forNetwork) "a network" else "the storage")
            // Fixed text: the device proof that the sentinel's start may have been refused.
            if (lateHost) Log.w(LOG_TAG, "Permanent VPN process restart: host late, armed again once it runs")
            return lateHost
        }

        private suspend fun waitForStorage(code: String): Boolean = withTunnelOperation {
            checkStillOurs()
            val told = recoveryIssue
            recoveryIssue = storage.after(code)
            if (host.needsHost) return@withTunnelOperation holdWaitingHost(forNetwork = false)
            showRestoreStep(waiting = false, publish = shownStep != ResumeState.RESTORING || recoveryIssue != told)
            false
        }.also { logStorageRetry() }

        private fun logStorageRetry() = Log.i(LOG_TAG, "System VPN restore: the storage refused an access, trying again")

        private suspend fun claim(): ResumeClaim = preflightRestart() ?: withTunnelOperation { reserveLocked() }

        // Check a process restart before any write. Only a missing network needs a host
        // this early. After a wait that host is already ours, so only reserveLocked runs.
        private suspend fun preflightRestart(): ResumeClaim.AwaitNetwork? {
            if (!host.needsHost) return null
            return withTunnelOperation {
                checkStillOurs()
                val candidate = checkProcessRestartEligible()
                lookedAt = candidate
                if (restoreHasNetwork(candidate)) null
                else ResumeClaim.AwaitNetwork(candidate, holdWaitingHost(forNetwork = true))
            }
        }

        // Under the tunnel mutex. Repeat admission after every wait, immediately before
        // reservation. No command, storage failure or network change may bypass these checks.
        private fun reserveLocked(): ResumeClaim {
            checkStillOurs()
            // If the network disappeared between looks, preflight must start the waiting host.
            if (host.needsHost && !(lookedAt?.let(::restoreHasNetwork) ?: openVpn.hasUsableNetwork())) {
                return ResumeClaim.Recheck
            }
            systemRestoreInstance = -1L
            if (!returnReservation()) throw SecureStorageException("secure_storage_write_failed")
            val saved = resumeRegistry.snapshot() ?: throw VpnNativeException("system_vpn_resume_unavailable")
            if (!saved.isResumable) throw VpnNativeException(saved.errorCode ?: "system_vpn_resume_blocked")
            // The profile getter decodes the payload. Keep one decoding per snapshot.
            val candidate = saved.profile
            lookedAt = candidate
            val session = localSession(candidate)
            val identity = localIdentity(candidate)
            // prepare() can revoke a different VPN. Recheck both ownership and consent.
            if (selfStarted && !vpnDisclosureAccepted()) throw VpnNativeException("vpn_disclosure_required")
            access.checkPermanentVpnStillOurs()
            ensureVpnAuthorized()

            // A death while waiting must leave READY. An interrupted RESERVED record is never retried.
            if (!host.needsHost && !restoreHasNetwork(candidate)) {
                resetStorageFailures()
                if (shownStep != ResumeState.WAITING_NETWORK) {
                    showRestoreStep(waiting = true)
                    Log.i(LOG_TAG, "Permanent VPN system start: waiting for a network")
                }
                return ResumeClaim.AwaitNetwork(candidate)
            }

            // Android can supersede an unreserved restart up to this point. The RESERVED write
            // disarms the restart, so stop advertising the READY wait before that write.
            synchronized(systemStartLock) {
                checkOwner()
                host.replaceable = false
                if (systemStartReadyWait === job) systemStartReadyWait = null
            }
            // No IPC or storage under the start lock. Until admission, every exit
            // gives back the reservation and leaves a new host available for cleanup.
            var reserved: SystemVpnResumeRecord? = null
            try {
                reserved = resumeRegistry.reserve(session, identity)
                    ?: throw VpnNativeException("system_vpn_resume_identity_changed")
                if (selfStarted) {
                    synchronized(systemStartLock) { checkOwner() }
                    startForegroundHost(waiting = false, reserved = true)
                    Log.i(LOG_TAG, "Permanent VPN process restart: restoring")
                }
                synchronized(systemStartLock) {
                    checkOwner()
                    if (selfStarted) processRestartShown = null
                    host.admit()
                    admitted = systemStartPublicationEpoch.incrementAndGet()
                }
                return ResumeClaim.Reserved(reserved)
            } catch (error: Exception) {
                // A failed disk write can still publish RESERVED in memory.
                if (reserved != null || storageRefused(error)) dropReservation(reserved ?: saved)
                if (selfStarted) synchronized(systemStartLock) { host.replaceable = true }
                throw error
            }
        }

        private suspend fun restoreReserved(reserved: SystemVpnResumeRecord) {
            val target = reserved.profile
            // WireGuard holds other apps back during the handshake. Space attempts
            // farther apart when Android may have cut the network.
            val sparing = target.protocol == VpnProtocol.WIREGUARD
            val backoff = ReconnectBackoff({ if (sparing) UpdateNotes.cutNetwork(appContext) else null }) {
                physicalNetworkSignal.changeCount
            }
            reservedBy = job
            giveBackAsDeviceStops()
            var pause: Long? = null
            while (true) {
                val waiting = !restoreHasNetwork(target)
                if (!refusalShown) showRestoreStep(waiting)
                if (pause != null) {
                    if (sparing && pause == ReconnectBackoff.CUT_NETWORK_PAUSE_MS) pauseCutNetwork(pause, backoff.tried)
                    else pauseReconnection(target.accountId, target.deviceId, pause)
                }
                val waited = attempt.awaitNetwork(target) { if (!waiting) showRestoreStep(waiting = true) }
                val heldBack = letDeviceStop()
                if (waiting || waited) showRestoreStep(waiting = false) else synchronized(systemStartLock) {
                    checkOwner()
                    if (!refusalShown) resume.step(ResumeState.RESTORING, keepError = true)
                }

                val reserveAgain = pause != null || heldBack
                try {
                    attempt.access { connectReserved(reserved, reserveAgain) }
                    return
                } catch (error: Exception) {
                    val refusal = attempt.refusal(error)
                    if (refusal != null) {
                        recoveryIssue = storage.after(refusal.code)
                        pause = refusal.pause { returnAfterRefusal(reserved, refusal.code) }
                        logStorageRetry()
                        continue
                    }
                    if (error !is VpnNativeException || !startFailureIsTransient(error.code)) throw error
                    Log.i(LOG_TAG, "System VPN restore: ${error.code}, trying again")
                    recoveryIssue = storage.after(error.code)
                    pause = renewalRetryAfterMillis(target, error.code) ?: backoff.next(waited)
                    // A restart of the device in this pause needs a READY record at boot.
                    if (UpdateNotes.networkMaybeCut(appContext)) withTunnelOperation {
                        checkStillOurs()
                        reservationGivenBack(reserved, access.renewal)
                    }
                }
            }
        }

        private suspend fun connectReserved(reserved: SystemVpnResumeRecord, reserveAgain: Boolean) {
            val target = reserved.profile
            // A previous try may have returned the record. Never raise a tunnel while the
            // reservation cannot be written.
            if (reserveAgain) withTunnelOperation {
                checkStillOurs()
                resumeRegistry.reserveAgain(reserved)
                giveBackAsDeviceStops()
            }
            if (refusalShown) showRestoreStep(waiting = false)
            when (target.protocol) {
                VpnProtocol.WIREGUARD -> connectWireGuard(target.wireGuardRequest
                    ?: throw VpnNativeException("system_vpn_resume_corrupt"), ticket, epoch, restore = access)
                VpnProtocol.OPENVPN -> reconnectOpenVpn(target, ticket, epoch,
                    restore = access, recoveryConsumed = reserved.recoveryConsumed)
            }
        }

        private suspend fun returnAfterRefusal(reserved: SystemVpnResumeRecord, code: String): Boolean = withTunnelOperation {
            checkStillOurs()
            val released = StoragePatience.atOnce { reservationGivenBack(reserved, access.renewal) }
            if (!released && !refusalShown) {
                restoring = showRestoreError(resume.blocked(code))
                shownStep = ResumeState.BLOCKED
            }
            released
        }

        private suspend fun handleFailure(error: Exception): String {
            // Before its own host, a restart shows nothing and keeps the record READY.
            // A storage that never answered is reported on the host that waited for it.
            val original = messageCode(error, "system_vpn_resume_failed")
            if (!host.keepForFailure(error)) return "skipped $original"
            withContext(NonCancellable) {
                withTunnelOperation {
                    if (!stillCurrent()) return@withTunnelOperation
                    // Stop only an engine this restoration started. A failed stop takes
                    // precedence over the original failure, even for an unconfirmed stop.
                    val failure = try {
                        if (activeProtocol != null && tunnelInstanceEpoch.get() == systemRestoreInstance) disconnectLocked()
                        error
                    } catch (stop: Exception) { stop }
                    val code = if (storageRefused(failure)) resume.blocked(storageRefusalCode(failure))
                        else blockResume(messageCode(failure, original))
                    // A failed stop may still hold a TUN. Publish using the actual active protocol.
                    showRestoreError(code)
                }
            }
            return "failed"
        }

        private suspend fun finish(restored: Boolean, relinquished: Boolean, outcome: String) {
            val borrowed = synchronized(systemStartLock) {
                // Keep an unreserved restart replaceable throughout cleanup. Its replacement
                // inherits the host and the visible wait without an intermediate IDLE.
                if (systemStartReadyWait === job) systemStartReadyWait = null
                admitted?.let { if (!restored && systemStartPublicationEpoch.get() == it) releasedSystemStartEpoch.set(it) }
                host.finish()
            }
            // A replacement owns the inherited wait. Never leave a cancelled CONNECTING behind.
            if (!restored) withContext(NonCancellable) {
                if (restoring != null || relinquished || borrowed || selfStarted && host.waited) {
                    withTunnelOperation { finishWaitLocked(relinquished, borrowed) }
                }
                if (selfStarted) releaseOrphanedHost()
            }
            synchronized(systemStartLock) {
                // Admit another Android start even while an unsuccessful job is returning.
                if (!restored && systemStart?.job === job) systemStart = null
                if (selfStarted && processRestartShown === restoring) processRestartShown = null
                // Another start that runs takes the reservation back itself, or comes here in turn.
                if (unreturnedReservation != null && systemStart?.job?.isActive != true) giveReservationBackLater()
            }
            // Fixed text and native codes only: the device proof of this path.
            if (selfStarted) Log.i(LOG_TAG, "Permanent VPN process restart: $outcome")
            // Recompute arming for a failed restart or if Android waited on a READY record.
            if (!restored && (selfStarted || host.waited)) syncProcessRestart()
        }

        /** Read-only preflight under the tunnel mutex. Decode the READY profile once per snapshot. */
        private fun checkProcessRestartEligible(): QuickTileProfile {
            // Before the first storage read, which may end this look: the later checks follow what it found.
            access.readInitialOwner()
            val profile = resumeRegistry.snapshot()?.takeIf { it.isResumable }?.profile
                ?: throw VpnNativeException("system_vpn_resume_unavailable")
            localSession(profile)
            localIdentity(profile)
            if (!vpnDisclosureAccepted()) throw VpnNativeException("vpn_disclosure_required")
            access.checkPermanentVpnStillOurs()
            return profile
        }

        private fun replacedLocked() = systemStart?.job !== job && systemStart?.job?.isActive == true

        private fun finishWaitLocked(relinquished: Boolean, borrowed: Boolean) {
            val shown = currentState
            val endsShown = restoring != null && activeProtocol == null && (shown === restoring ||
                shown.status == VpnStatus.PREPARING || shown.status == VpnStatus.CONNECTING)
            // Stop the unused host before publishing IDLE, even if a plain disconnect already
            // showed it. A new start during this stop is deferred until endHostRelease.
            val released = (borrowed || relinquished) && releaseIdleHost(eligible = {
                val stop = !replacedLocked() && (endsShown || publicationSequence.get() == waitingSince ||
                    currentState.status == VpnStatus.IDLE)
                // A new Android start during this stop may take over at endHostRelease.
                if (stop && relinquished && systemStart?.job === job) systemStart = null
                stop
            }) { SharedVpnHost.stopIfNotPermanent() }
            // Re-read the record after a READY wait, never over a replacement's publication.
            // A cancelled wait after reservation can leave RESERVED.
            val refreshWait = host.waited && (selfStarted || admitted == null)
            val resumeState = resume.current.state
            if ((relinquished || refreshWait &&
                    (resumeState == ResumeState.WAITING_NETWORK || resumeState == ResumeState.RESTORING)) &&
                synchronized(systemStartLock) { !replacedLocked() }) {
                systemProtectionSnapshot(refresh = true)
            }
            // Decide and publish under the same lock, including when endHostRelease replayed a start.
            synchronized(systemStartLock) {
                if (replacedLocked() || activeProtocol != null) return@synchronized
                if (endsShown && currentState === shown) showIdleWithoutTunnelLocked()
                else if (released) republishIdleAfterHostStop()
            }
        }
    }

    /**
     * Under the tunnel mutex: the record [reservation] holds is READY again, on the disk too, naming the identity its
     * restore put in place ([renewal]). Left RESERVED, or naming another identity, every later start would refuse it: one
     * refused access is tried again at once. False: the storage refuses that too, and the caller tries again later.
     */
    private fun reservationGivenBack(reservation: SystemVpnResumeRecord, renewal: OpenVpnRenewal.Activation? = null): Boolean {
        repeat(2) {
            try {
                val inPlace = renewal?.inPlace { localIdentity(reservation.profile) }
                resumeRegistry.release(inPlace?.let { reservation.renewed(it.identity, it.network) } ?: reservation)
                return true
            } catch (error: Exception) {
                if (!storageRefused(error)) throw error
            }
        }
        return false
    }

    // Before reading the next record, surface a permanent error. Only a temporary refusal is retried.
    private fun returnReservation(): Boolean {
        val reservation = unreturnedReservation ?: return true
        return reservationGivenBack(reservation).also { if (it) unreturnedReservation = null }
    }

    // Cleanup cannot fail a later command. Stop retrying an unreadable record, which the next start will check.
    private fun dropReservation(reservation: SystemVpnResumeRecord? = null): Boolean {
        if (reservation != null) unreturnedReservation = reservation
        return try { returnReservation() } catch (error: Exception) {
            unreturnedReservation = null
            Log.w(LOG_TAG, "System VPN restore: record not given back, " + messageCode(error, "system_vpn_resume_failed"))
            true
        }
    }

    // Called under systemStartLock. A later start can take the record back first under the tunnel mutex.
    private fun giveReservationBackLater() {
        reservationReturn?.cancel()
        reservationReturn = operationScope.launch {
            var refusals = 0
            do {
                physicalNetworkSignal.pause(reconnectBackoffMillis(refusals++))
            } while (!withTunnelOperation { dropReservation() })
        }
    }

    /**
     * Under the tunnel mutex, without a tunnel or a restore in flight: a VPN host record a dead
     * process left keeps that process's last notification (« Reconnexion… · trafic bloqué » with
     * no tunnel, campaign 26/11, D2) and its foreground service until it is stopped or reused.
     * SharedVpnHost stops only a record without a process, never a host of this one.
     */
    private suspend fun releaseOrphanedHost() = withTunnelOperation {
        releaseIdleHost {
            try { SharedVpnHost.releaseOrphanedHost(appContext) }
            catch (_: Exception) { /* Unreadable: the next process start tries again. */ }
        }
    }

    // Guarded by systemStartLock. A start deferred during a stop belongs to that stop alone.
    private class HostRelease(val systemStarts: Long, val epoch: Long) {
        var deferred = false
    }
    private var hostRelease: HostRelease? = null

    /** Under the tunnel mutex. Admit the stop and defer Android's starts in one step.
     * Never hold the start lock while waiting for the host's onDestroy. */
    private inline fun releaseIdleHost(eligible: () -> Boolean = { true }, stop: () -> Unit): Boolean {
        val release = synchronized(systemStartLock) {
            if (activeProtocol != null || systemStartInFlight || hostRelease != null || !eligible()) return false
            HostRelease(SharedVpnHost.systemStartCount(), tunnelRequestEpoch.get()).also { hostRelease = it }
        }
        try { stop() } finally { endHostRelease(release) }
        return true
    }

    /**
     * Under the tunnel mutex, once the stop begun by [release] has ended (the host's onDestroy()
     * over, see SharedVpnHost): Android may have started its permanent VPN on that host meanwhile
     * (the waiting restart's host, or a record Android created between the release's listing and
     * its stop), a start the stop ended and that Android never sends again. That start, deferred
     * or seen reaching a host (SharedVpnHost.systemStartCount), is started again on a host of the
     * app's own, as if it had come just after the stop. Not after a command or a host loss since
     * the stop began (the request epoch), nor over another app's VPN, which prepare() would take.
     */
    private fun endHostRelease(release: HostRelease) {
        val again = synchronized(systemStartLock) {
            hostRelease = null
            (release.deferred || SharedVpnHost.systemStartCount() != release.systemStarts) &&
                tunnelRequestEpoch.get() == release.epoch &&
                // Admitted as startSystemRestore admits it, before a host is started for it: a start
                // that would be refused (a restore that reserved the record runs) starts no host.
                activeProtocol == null && (systemStart?.job?.isActive != true || systemStart?.host?.replaceable == true)
        }
        if (!again || androidVpn.foreignVpnPresent()) return
        // Fixed text only: the device proof of this path.
        Log.i(LOG_TAG, "Permanent VPN start received during a host stop: started again")
        try { SharedVpnHost.start(appContext) } catch (_: Exception) { return }
        // Refused all the same, with no start running: the host started for it serves nothing.
        if (!startSystemRestore(selfStarted = false) && activeProtocol == null && !systemStartInFlight) {
            SharedVpnHost.stopIfNotPermanent()
        }
    }

    /**
     * At process start, once the main thread has run what was queued with it (Android creates a
     * host it starts there first): a host record a dead process left is released, unless a
     * restore has started meanwhile, which reuses that record or releases it when it ends.
     */
    private fun releaseOrphanedHostAtStart() {
        operationScope.launch {
            withContext(Dispatchers.Main) { }
            releaseOrphanedHost()
        }
    }

    // Engines only receive the authority, ownership check and certificate of this start.
    private class RestoreAccess(val authority: Long, private val androidVpn: AndroidVpnProtection, selfStarted: Boolean) {
        private var withoutPermanentVpn: Boolean? = if (selfStarted) null else false
        var renewal: OpenVpnRenewal.Activation? = null

        fun readInitialOwner() {
            if (withoutPermanentVpn == null) withoutPermanentVpn = androidVpn.permanentVpnApp()?.isEmpty() == true
        }

        fun checkPermanentVpnStillOurs() {
            if (androidVpn.foreignVpnPresent()) throw ProcessRestartSkip(ANOTHER_VPN_ACTIVE)
            if (androidVpn.permanentVpnChanged(withoutPermanentVpn == true)) throw ProcessRestartSkip(NOT_PERMANENT_VPN)
        }
    }

    private class ProcessRestartSkip(val code: String) : Exception(code)

    // A restore keeps its host across retries, even though each engine has a new instance.
    internal class HostLoss(val instance: Long, val restore: Job?)

    /** Android callback thread. No loss when the old process's host ends before our own starts. */
    internal fun captureHostLoss(revoked: Boolean = true): HostLoss? {
        val epoch = tunnelInstanceEpoch.get()
        androidVpn.hostLost(epoch)
        // Another app taking the VPN's place ends even a restore without its own host.
        val restore = systemStart?.takeIf { it.host.acceptsLoss(revoked) }?.job
        return if (activeProtocol == null && restore == null) null else HostLoss(epoch, restore)
    }

    internal fun onVpnHostLost(cause: String, loss: HostLoss?, release: () -> Unit = {}) {
        if (loss == null) { release(); return }
        val eventEpoch: Long
        val protocol: VpnProtocol?
        val sameRestore: Boolean
        val stoppedInSettings: Boolean
        // Claim the loss before a retry can start another instance (setActiveMetadata).
        val epoch = synchronized(systemStartLock) {
            eventEpoch = tunnelInstanceEpoch.get()
            protocol = activeProtocol
            sameRestore = loss.restore != null && loss.restore === systemStart?.job && !loss.restore.isCancelled &&
                (eventEpoch == loss.instance || eventEpoch == systemRestoreInstance)
            stoppedInSettings = stopMadeInSettings(eventEpoch)
            // Android 17 (20/11/2026): onDestroy after onRevoke must not replace the revocation.
            if (hostLossInFlight.get() == eventEpoch ||
                !sameRestore && (eventEpoch != loss.instance || protocol == null)) return@synchronized null
            hostLossInFlight.set(eventEpoch)
            cancelSystemStart()
        } ?: run { release(); return }
        val handled = {
            hostLossInFlight.compareAndSet(eventEpoch, NO_HOST_LOSS)
            release()
        }
        cancelRecovery()
        connectionStart = null
        if (protocol == VpnProtocol.OPENVPN) openVpn.permissionRevoked()
        if (!stoppedInSettings) emitState(VpnStatus.ERROR, protocol, cause)
        operationScope.launch { withTunnelOperation {
            // A newer request replaces the restore this loss ended. A tunnel is replaced by another one only.
            if (sameRestore && tunnelRequestEpoch.get() != epoch || tunnelInstanceEpoch.get() != eventEpoch) return@withTunnelOperation
            // A cancelled handshake may already have stopped. Its reservation still needs blocking.
            val replaced = if (sameRestore) systemStart?.job != null else activeProtocol != protocol
            if (replaced) return@withTunnelOperation
            if (stoppedInSettings) return@withTunnelOperation endStopMadeInSettings(protocol, cause)
            val amnezia = wireGuardAmnezia
            val stealth = wireGuardStealth
            var failure = cause
            try { disconnectLocked() }
            catch (error: Exception) { failure = messageCode(error, cause) }
            failure = blockResume(failure)
            emitState(VpnStatus.ERROR, protocol, failure, amnezia = amnezia, stealth = stealth)
        } }.invokeOnCompletion { handled() }
    }

    // Android's answer counts only with a tunnel: after a stop whose record could not be written, the record
    // left on the disk would bring back a VPN the user no longer wants.
    private fun syncProcessRestart() = synchronized(processRestartSyncLock) {
        SystemVpnResumeSentinel.sync(appContext, processRestartArmed(
            Build.VERSION.SDK_INT, BuildConfig.USE_PATCHED_WIREGUARD_AAR, processRestartHolds.get(),
            resume.current.armed, androidVpn.alwaysOnWhileEstablished.takeIf { activeProtocol != null },
            systemStartReadyWait != null))
    }

    // A pause invalidates a prepared Play flow even if the same activity
    // resumes before a pending storage attempt finishes.
    @Volatile private var reviewVisit: Any? = null

    internal fun onActivityPaused(host: Activity) {
        if (currentActivity() === host) reviewVisit = null
    }

    internal fun onActivityResumed() {
        reviewVisit = Any()
        VpnQuickTileService.onSystemUiInUse(appContext)
        val visit = settingsVisit.get() ?: return
        if (hostLossInFlight.get() != visit.instance) settingsVisit.compareAndSet(visit, null)
    }

    /** Sends the user to Android's VPN settings (main thread). A visit that cannot start notes nothing. */
    private fun openVpnSettings(result: MethodChannel.Result) {
        if (sendToVpnSettings()) result.success(null)
        else result.error("vpn_settings_unavailable", "vpn_settings_unavailable", null)
    }

    /** Main thread. The app and tile launch differently but must account for the same visit. */
    internal fun sendToVpnSettings(
        unsure: Boolean = false,
        launch: (Intent) -> Unit = { appContext.startActivity(it) },
    ): Boolean {
        val duration = if (unsure) UNSURE_SETTINGS_VISIT_MS else SETTINGS_VISIT_MS
        val visit = SettingsVisit(tunnelInstanceEpoch.get(), SystemClock.elapsedRealtime() + duration)
        settingsVisit.set(visit)
        return try {
            launch(SharedVpnHost.settingsIntent())
            true
        } catch (_: Exception) {
            // Some devices have no VPN settings. A newer visit may already own the same tunnel.
            settingsVisit.compareAndSet(visit, null)
            false
        }
    }

    /**
     * The tunnel [instance] is one the user was sent to stop in Android's VPN settings: its loss
     * there (revocation, host destruction, the engine's own report of it) is that stop. Past the
     * visit's deadline the note ends, unless a loss of that tunnel is already handled as that stop.
     */
    private fun stopMadeInSettings(instance: Long = tunnelInstanceEpoch.get()): Boolean {
        val visit = settingsVisit.get() ?: return false
        if (visit.instance != instance) return false
        if (hostLossInFlight.get() == instance || SystemClock.elapsedRealtime() < visit.deadline) return true
        settingsVisit.compareAndSet(visit, null)
        return false
    }

    /**
     * Under the tunnel mutex: ends a stop made in Android's VPN settings IDLE, as a stop from the app, and
     * like it whatever the storage answers (stopThenEndResume): the engine stayed active behind the
     * interface Android had closed.
     */
    private suspend fun endStopMadeInSettings(protocol: VpnProtocol?, cause: String) {
        val amnezia = wireGuardAmnezia
        val stealth = wireGuardStealth
        try {
            stopThenEndResume { disconnectLocked() }?.let { throw it }
            synchronized(systemStartLock) { republishIdleAfterHostStop() }
        } catch (error: Exception) {
            emitState(VpnStatus.ERROR, protocol, blockResume(messageCode(error, cause)), amnezia = amnezia, stealth = stealth)
        }
    }

    /**
     * Until the returned release runs, nothing can re-arm the restart, and the command holding it owns
     * the tunnel whose recovery it withdrew. The release is idempotent.
     */
    internal fun holdProcessRestart(): () -> Unit {
        processRestartHolds.incrementAndGet()
        SystemVpnResumeSentinel.forgetUpdate(appContext)
        syncProcessRestart()
        val released = AtomicBoolean()
        return {
            if (released.compareAndSet(false, true)) {
                val last = processRestartHolds.decrementAndGet() == 0
                syncProcessRestart()
                if (last) settleWithdrawnRecovery()
            }
        }
    }

    private class ReleasingResult(private val target: MethodChannel.Result, private val release: () -> Unit) :
        MethodChannel.Result {
        override fun success(result: Any?) { release(); target.success(result) }
        override fun error(errorCode: String, errorMessage: String?, errorDetails: Any?) {
            release(); target.error(errorCode, errorMessage, errorDetails)
        }
        override fun notImplemented() { release(); target.notImplemented() }
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        val timing = NativeConnectionTiming.fromRpc(call.arguments)
        NativeConnectionTiming.mark(timing, "rpc_arrival")
        val sessionTicket = sessionLifecycle.ticket()
        // A command holds the restart at receipt. Capture its epoch only after cancellation.
        fun holdRestart() = ReleasingResult(result, holdProcessRestart())

        fun claimStop(): MethodChannel.Result {
            val reply = withdrawVpnPermission(holdRestart())
            cancelRecovery()
            cancelSystemStart()
            return reply
        }

        fun launchStop(reply: MethodChannel.Result, stopHost: Boolean) {
            if (activeProtocol == VpnProtocol.OPENVPN) openVpn.cancelPendingConnection()
            val epoch = tunnelRequestEpoch.get()
            launchVoidResult(reply) { disconnect(sessionTicket, stopHost, epoch, timing) }
        }

        fun connect(protocol: VpnProtocol, amnezia: Boolean = false, start: suspend (Long, Map<String, Any?>) -> Unit) {
            val reply = holdRestart()
            cancelRecovery(connecting = true)
            cancelSystemStart()
            val epoch = tunnelRequestEpoch.get()
            launchTunnelResult(reply, sessionTicket, epoch, protocol, timing, amnezia) { start(epoch, call.requireMap()) }
        }

        val fields = call.arguments as? Map<*, *>
        when (call.method) {
            "getState" -> launchResult(result) { stateSnapshotWithMetrics() }
            "getSystemVpnProtection" -> launchResult(result) { systemProtectionSnapshot(refresh = true) }
            "getDiagnosticMetadata" -> launchResult(result) { DiagnosticsMetadata.collect(appContext) }
            "getDiagnosticSnapshot" -> launchResult(result) { DiagnosticSnapshot.fromState(currentState) }
            "exportDiagnosticReport" -> activityRequests.exportDiagnosticReport(call, result)
            // Where the app cannot stop its tunnel (Android 8-9, permanent VPN), Flutter's stop
            // opens these settings directly: what the user does to the tunnel there, until the
            // app is back on screen (a few minutes at most), is theirs. Settings that cannot open
            // answer an error, and Flutter then makes that stop in the app (disconnectByUser).
            "openVpnSettings" -> openVpnSettings(result)
            "prepareTunnelRequest" -> {
                val reply = holdRestart()
                cancelSystemStart() // A preparation does not withdraw the active tunnel's recovery.
                val epoch = tunnelRequestEpoch.get()
                launchVoidResult(reply) {
                    val accountId = call.requireAccountId()
                    fun check() {
                        sessionStorage.requireAccountSession(sessionTicket, accountId)
                        checkRequest(epoch)
                    }
                    // Without a live tunnel, end the pending restore. Otherwise preserve the resume
                    // record until a replacement commits, even if this preparation is abandoned.
                    if (activeProtocol != null) check() else withTunnelOperation {
                        check()
                        if (activeProtocol == null) invalidateSystemResume()
                    }
                }
            }
            "getVpnDisclosureStatus" -> launchResult(result) {
                // Flutter shows the disclosure only once this has answered, and prepare() revokes another
                // app's VPN: Android is asked only once the disclosure is accepted (audit 9/12, B6).
                // Without it, android_permission is false whatever Android would answer: it no longer
                // means that Android has not consented. Flutter shows the disclosure either way, and its
                // acceptance asks Android (requestVpnPermission).
                val accepted = vpnDisclosureAccepted()
                mapOf("accepted" to accepted,
                    "android_permission" to (accepted && prepareVpnService() == null))
            }
            "requestVpnPermission" -> requestVpnPermission(result, sessionTicket,
                fields?.get("disclosure_accepted") == true)
            "connectWireGuard" -> connect(VpnProtocol.WIREGUARD) { epoch, args ->
                connectWireGuard(args.toWireGuardRequest(), sessionTicket, epoch, timing = timing)
            }
            "connectAmneziaWg" -> connect(VpnProtocol.WIREGUARD, amnezia = true) { epoch, args ->
                val request = try { AmneziaParameters.parseRequest(args) }
                catch (_: IllegalArgumentException) { throw VpnNativeException("invalid_arguments") }
                connectWireGuard(request, sessionTicket, epoch, timing = timing)
            }
            // Stealth mode. The engine is a build constant: answering never loads wg-go.
            "stealthEngine" -> result.success(mapOf(
                "available" to BuildConfig.STEALTH_ENGINE_VERSION.isNotEmpty(),
                "version" to BuildConfig.STEALTH_ENGINE_VERSION.ifEmpty { null },
            ))
            // Flutter asks before it creates a key or enrols a profile the Maven debug runtime cannot start.
            "amneziaEngine" -> result.success(BuildConfig.USE_PATCHED_WIREGUARD_AAR)
            "connectPreparedProfile" -> connect(VpnProtocol.WIREGUARD,
                amnezia = fields?.get("preference") == "amneziawg") { epoch, args ->
                val place = ProfileLocation(args)
                val preference = args.requiredString("preference")
                val request = withTunnelOperation {
                    checkRequest(epoch)
                    deviceProfiles.preparedRequest(place, preference, sessionTicket)
                }
                connectWireGuard(request, sessionTicket, epoch, localOnly = true, prepared = true, timing = timing,
                    automaticAmnezia = request.amnezia != null && preference == "automatic")
            }
            "connectCachedWireGuard" -> connect(VpnProtocol.WIREGUARD) { epoch, args ->
                connectWireGuard(deviceProfiles.cachedWireGuardRequest(args), sessionTicket, epoch, localOnly = true, timing = timing)
            }
            "connectOpenVpn" -> connect(VpnProtocol.OPENVPN) { epoch, args ->
                connectOpenVpn(args, sessionTicket, epoch, timing)
            }
            "disconnect" -> launchStop(claimStop(), stopHost = false)
            "disconnectByUser" -> {
                val reply = withdrawVpnPermission(result)
                // An unfinished restore has no established VPN to stop in Settings. A permanent
                // VPN may require Settings, but where they cannot open the app must still stop it.
                // Merely opening Settings does not cancel the restart.
                if (!userStopEndsSystemRestore() && userStopOpensSettings() && sendToVpnSettings()) {
                    reply.success(null)
                } else {
                    val release = holdProcessRestart()
                    cancelSystemStart()
                    cancelRecovery()
                    launchStop(ReleasingResult(reply, release), stopHost = true)
                }
            }
            "setAppRequest" -> {
                setAppRequest(fields?.get("pending") == true)
                result.success(null)
            }
            "setNotificationLocale" -> {
                // A null language_code is "system language": Dart always sends the
                // key, null for the system language (C3-01); an absent key reads the same.
                val rawLanguage = fields?.get("language_code")
                val languageCode = NativeLocalePolicy.canonicalTag(rawLanguage as? String)
                if ((call.arguments != null && fields == null) || (rawLanguage != null && languageCode == null)) {
                    result.error("invalid_arguments", "invalid_arguments", null)
                } else {
                    VpnForegroundService.setLocale(appContext, languageCode)
                    WireGuardForegroundNotifier.relocalize()
                    result.success(null)
                }
            }
            "storageClearSession" -> {
                // Dart names the cause of the end; an unknown cause starts nothing (lot S review, P1).
                val endCause = SessionEndCause.of(call.arguments)
                if (endCause == null) {
                    launchResult(result) { throw VpnNativeException("invalid_arguments") }
                } else {
                    val reply = claimStop()
                    val ending = endSession(endCause)
                    launchResult(reply) { ending.await().toMap() }
                }
            }
            "networkReachability" -> launchResult(result) { networkReachability() }
            "requestInAppReview" -> requestReview(call, result)
            // Flutter asks after Android refused the VPN permission: another app's VPN that
            // carries this app (its permanent VPN, for instance) explains the refusal.
            "anotherVpnActive" -> result.success(androidVpn.anotherVpnActive(systemStartInFlight))
            "privateDnsProviderOnVpn" -> result.success(androidVpn.privateDnsProviderOnThisVpn())
            // Read before the server is asked to revoke the profile; clearOpenVpnIdentity gives it back.
            "getOpenVpnIdentityUse" -> result.success(openVpnIdentityUse.get())
            else -> {
                // Capture command order on receipt. Only the worker decodes arguments or opens storage.
                val epoch = tunnelRequestEpoch.get()
                val renewal = sessionCalls.operation(call, sessionTicket)
                val operation = renewal ?: identityOperation(call, sessionTicket, epoch)
                    ?: tunnelStorageOperation(call, sessionTicket)
                    ?: preferences.operation(call, sessionTicket)
                    ?: sessionStorage.operation(call, sessionTicket)
                    ?: deviceProfiles.operation(call, sessionTicket)
                if (operation == null) result.notImplemented()
                else launchResult(result, renewal = renewal != null, block = operation)
            }
        }
    }

    private fun Map<String, Any?>.requireActiveAccount(ticket: Long): String =
        requiredString(ACCOUNT_ID).also { sessionStorage.requireAccountSession(ticket, it) }

    private fun identityOperation(call: MethodCall, sessionTicket: Long, requestEpoch: Long): BridgeOperation? = when (call.method) {
        "getOrCreateWireGuardPublicKey", "getOrCreateAmneziaPublicKey" -> BridgeOperation {
            val accountId = call.requireAccountId()
            withTunnelOperation {
                sessionStorage.requireAccountSession(sessionTicket, accountId)
                wireGuard.getOrCreatePublicKey(accountId, amnezia = call.method == "getOrCreateAmneziaPublicKey")
            }
        }
        // Unlike the call above, it creates no key: Flutter asks whether one may already have a device.
        "hasAmneziaIdentity" -> call.readArgs { hasAmneziaIdentity(it.requireActiveAccount(sessionTicket)) }
        "renewRevokedWireGuardKey" -> call.readArgs { args ->
            renewRevokedWireGuardKey(args.requiredString(ACCOUNT_ID), args.requiredString(DEVICE_ID),
                args.requiredString("public_key"), sessionTicket, requestEpoch)
        }
        "getOrCreateOpenVpnCsr" -> call.readArgs { args ->
            val renewal = args["renewal"] as? Boolean ?: false
            val replacePending = args["replace_pending"] as? Boolean ?: false
            withTunnelOperation {
                val accountId = args.requireActiveAccount(sessionTicket)
                openVpnIdentityUse.incrementAndGet()
                openVpn.getOrCreateCsr(accountId, args.requiredString(DEVICE_ID), renewal, replacePending)
            }
        }
        "getOpenVpnCertificateStatus" -> call.readArgs { args ->
            val accountId = args.requiredString(ACCOUNT_ID)
            val deviceId = args.requiredString(DEVICE_ID)
            val status = openVpn.certificateStatus(accountId, deviceId).toMap()
            // Flutter sends no creation or renewal before the API accepts one again.
            openVpnRenewal.requests.remainingSeconds(accountId, deviceId)
                ?.let { status + ("retry_after_seconds" to it) } ?: status
        }
        "deferOpenVpnProfileRequests" -> call.writeArgs { args ->
            val seconds = args["retry_after_seconds"] as? Int
            if (seconds == null || seconds < 1) throw VpnNativeException("invalid_arguments")
            openVpnRenewal.requests.defer(args.requiredString(ACCOUNT_ID), args.requiredString(DEVICE_ID), seconds)
            // The tile may offer a profile that has to be renewed first.
            VpnQuickTileService.requestUpdate(appContext)
        }
        "clearAmneziaIdentity" -> call.writeArgs { args ->
            val expected = ExpectedDeviceIdentity.fromArguments(args, DEVICE_ID)
            clearAmneziaIdentity(args.requiredString(ACCOUNT_ID), expected, sessionTicket)
        }
        "clearOpenVpnIdentity" -> call.writeArgs { args ->
            clearOpenVpnIdentity(
                args.requiredString(ACCOUNT_ID), args.requiredString(DEVICE_ID),
                (args["identity_use"] as? Number)?.toLong() ?: throw VpnNativeException("invalid_arguments"),
                sessionTicket,
            )
        }
        "getOpenVpnRevocation" -> call.readArgs { args ->
            val account = args.requiredString(ACCOUNT_ID)
            val device = args.requiredString(DEVICE_ID)
            // Read by the startup restoration: behind a connection that holds the mutex until its
            // handshake, the revocation is read as it stands, recording nothing.
            withTunnelOperationOr(held = {
                sessionStorage.requireAccountSession(sessionTicket, account)
                readableRevocation { openVpn.peekRevocation(account, device) }?.toMap()
            }) {
                sessionStorage.requireAccountSession(sessionTicket, account)
                readableRevocation { openVpn.pendingRevocation(account, device) }?.toMap()
            }
        }
        "cleanRevokedOpenVpnIdentity" -> call.readArgs { args ->
            cleanRevokedOpenVpnIdentity(RevokedOpenVpnIdentity(
                args.requiredString(ACCOUNT_ID), args.requiredString(DEVICE_ID),
                args.requiredString("csr_sha256"),
            ), sessionTicket).toMap()
        }
        "clearAccountIdentity" -> call.writeArgs { args ->
            clearAccountIdentity(args.requiredString(ACCOUNT_ID), ExpectedDeviceIdentity.fromArguments(args), sessionTicket)
        }
        else -> null
    }

    // A marker lost for good must not hold the account back: isRevocationBlocked refuses OpenVPN by itself.
    private inline fun readableRevocation(read: () -> OpenVpnRevocationState?): OpenVpnRevocationState? = try {
        read()
    } catch (error: Exception) {
        if (error is CancellationException || error.isTransientStorageFailure()) throw error else null
    }

    /** Storage operations that also coordinate with the tunnel. Local writes stay with their store. */
    private fun tunnelStorageOperation(call: MethodCall, sessionTicket: Long): BridgeOperation? = when (call.method) {
        "storageWriteAccountSession" -> call.writeArgs { args ->
            val write: suspend () -> Unit = {
                val accountId = args.requiredString(ACCOUNT_ID)
                sessionStorage.activateAccount(
                    sessionTicket, accountId, args.requiredString(PAYLOAD),
                    stopOtherTunnel = {
                        val active = activeTarget?.accountId
                        if (active != null && active != accountId) stopActiveAmnezia(active, sessionTicket)
                    },
                    onReplacement = { previous -> replaceAccountTunnel(previous, accountId) },
                )
            }
            // The startup restoration rewrites the session it has just read: behind a connection that
            // holds the mutex until its handshake, a write that would change nothing answers at once.
            withTunnelOperationOr(held = {
                if (!sessionStorage.accountSessionUnchanged(args, sessionTicket)) withTunnelOperation(block = write)
            }, block = write)
            // A new session can make the tile's profile connectable again.
            VpnQuickTileService.requestUpdate(appContext)
        }
        "storageReplaceGuestSession" -> call.writeArgs { args ->
            withTunnelOperation { replaceStoredGuestSession(args, sessionTicket) }
            VpnQuickTileService.requestUpdate(appContext)
        }
        "storageWriteCurrentDevice" -> call.writeArgs { args ->
            withTunnelOperation {
                val accountId = args.requireActiveAccount(sessionTicket)
                val deviceId = args.requiredString(DEVICE_ID)
                val enrolled = args["amnezia_public_key"]?.let { args.requiredString("amnezia_public_key") }
                if (activeTarget?.deviceId != deviceId) stopActiveAmnezia(accountId, sessionTicket)
                deviceProfiles.writeCurrentDevice(accountId, deviceId, enrolled, sessionTicket, ::invalidateDeviceResume)
            }
        }
        "storageClearCurrentDevice" -> writeOperation {
            withTunnelOperation {
                val accountId = call.requireMap().requireActiveAccount(sessionTicket)
                stopActiveAmnezia(accountId, sessionTicket)
                sessionLifecycle.mutate(sessionTicket, prepare = ::invalidateDeviceResume) {
                    deviceProfiles.clearProfiles(accountId, removeDevice = true)
                }
                VpnQuickTileService.requestUpdate(appContext)
            }
        }
        // The entries of the current device: Flutter hands over the API's raw answer and reads
        // back metadata only, never what opens an entry.
        "storageImportStealthEntries" -> call.readArgs { args ->
            val place = ProfileLocation(args)
            val destination = args.requiredString(DESTINATION)
            val payload = args.requiredString(PAYLOAD)
            withTunnelOperation {
                deviceProfiles.importStealthEntries(place, destination, payload, sessionTicket)
            }.also { VpnQuickTileService.requestUpdate(appContext) }
        }
        "storageClearStealthEntries" -> writeOperation {
            val accountId = call.requireAccountId()
            withTunnelOperation { deviceProfiles.clearStealthEntries(accountId, sessionTicket) }
            VpnQuickTileService.requestUpdate(appContext)
        }
        "cacheWireGuardProfile", "cacheAmneziaProfile" -> call.writeArgs { args ->
            cachePreparedProfile(args, call.method == "cacheAmneziaProfile", sessionTicket)
        }
        "readPreparedTarget" -> call.readArgs { args ->
            withTunnelOperation { deviceProfiles.readPreparedTarget(args, sessionTicket) }
        }
        "hasCachedProfile" -> BridgeOperation {
            withPreparedProfile(call, sessionTicket, deviceProfiles::hasCachedProfile)
        }
        "discardPreparedProfile" -> writeOperation {
            withPreparedProfile(call, sessionTicket, deviceProfiles::discardPreparedProfile)
        }
        else -> null
    }

    private suspend fun cachePreparedProfile(args: Map<String, Any?>, amnezia: Boolean, ticket: Long) = try {
        val publicKey = args.requiredString("public_key")
        val request = if (amnezia) AmneziaParameters.parseRequest(args - "public_key")
        else args.toWireGuardRequest().also { require(it.transport == WireGuardTransport.DIRECT) }
        withTunnelOperation { deviceProfiles.cachePreparedProfile(request, publicKey, ticket) }
    } catch (_: IllegalArgumentException) {
        throw VpnNativeException("invalid_arguments")
    } catch (_: java.net.UnknownHostException) {
        throw VpnNativeException("invalid_arguments")
    }

    private suspend fun <T> withPreparedProfile(call: MethodCall, ticket: Long, use: (ProfileLocation, Boolean, Long) -> T): T {
        val args = call.requireMap()
        val place = ProfileLocation(args)
        val amnezia = args["amnezia"] as? Boolean ?: throw VpnNativeException("invalid_arguments")
        return withTunnelOperation {
            sessionStorage.requireAccountSession(ticket, place.accountId)
            use(place, amnezia, ticket)
        }
    }

    /** Called by [MainActivity] for VPN consent and the user-selected export. */
    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent? = null): Boolean =
        activityRequests.onActivityResult(requestCode, resultCode, data) { request, disclosed ->
            completeVpnPermission(request, disclosed)
        }

    /** Called by [MainActivity] for the optional notification permission only. */
    fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ): Boolean = activityRequests.onRequestPermissionsResult(requestCode, grantResults) {
        // This does not block a tunnel; Android still retains the required
        // system disclosure for active VPNs. Only a settled state without a
        // code is annotated, and only while no other publication replaced it:
        // a transition or an error keeps its own state and code.
        val shown = currentState
        if (shown.messageCode == null && (shown.status == VpnStatus.IDLE || shown.status == VpnStatus.CONNECTED)) {
            emitState(shown.status, shown.protocol, "notifications_denied", replacing = shown)
        }
    }

    /**
     * Releases one Flutter engine/activity without tearing down a user-owned
     * foreground tunnel. The retained runtime is attached again by the next
     * [MainActivity], preserving background VPN control after task recreation.
     */
    fun detachFromActivity(leavingActivity: Activity) {
        if (currentActivity() !== leavingActivity) return
        reviewVisit = null
        setAppRequest(false)
        channels?.close()
        channels = null
        activityRequests.abandonActivityRequests()
    }

    /**
     * A stop, or the end of the session, received after a consent command: that command ends with it,
     * before its dialog or behind it. Android's dialog stays the user's to close; its answer reaches nobody.
     * Returns what answers [stop].
     */
    private fun withdrawVpnPermission(stop: MethodChannel.Result): MethodChannel.Result {
        val restore = activityRequests.withdrawVpnPermission() ?: return stop
        // An engine kept: its old error, published now, would reach Dart as the failure of this stop, which
        // publishes its own states. It stands again after a stop refused before it published anything.
        return ReleasingResult(stop, restore)
    }

    private fun attach(newActivity: Activity, messenger: BinaryMessenger) {
        // The replacement can arrive before its predecessor detaches.
        if (currentActivity() !== newActivity) activityRequests.abandonActivityRequests()
        reviewVisit = null
        setAppRequest(false)
        channels?.close()
        channels = VpnChannels(newActivity, messenger, this, ::initialEvent)
    }

    private fun requestVpnPermission(result: MethodChannel.Result, ticket: Long, disclosed: Boolean) {
        val request = activityRequests.VpnPermissionRequest(result, ticket)
        request.requestVpnPermission(::vpnDisclosureAccepted) { accepted ->
            beginVpnPermission(request, disclosed, accepted)
        }
    }

    private fun beginVpnPermission(request: VpnPermissionRequest, disclosed: Boolean, accepted: Boolean): String? {
        // prepare() can revoke another app's VPN. Require the disclosure before even asking Android.
        if (!disclosed && !accepted) return "vpn_disclosure_required"
        val intent = prepareVpnService()
        if (!VpnDisclosurePolicy.mayRequest(accepted, intent == null, disclosed)) return "vpn_disclosure_required"
        if (intent == null) {
            completeVpnPermission(request, disclosed = true, alreadyAccepted = accepted)
            return null
        }
        val replaced = currentState
        val authorizing = emitState(VpnStatus.AUTHORIZING, null, null)
        val shown = request.showVpnPermission(intent, disclosed) { stopping ->
            if (!stopping || activeProtocol == null) leaveVpnAuthorizing(replaced, authorizing)
        }
        if (shown) return null
        emitState(VpnStatus.ERROR, null, "vpn_permission_request_failed")
        return "vpn_permission_request_failed"
    }

    /** Only undo this dialog's own publication. A retained engine still owns its last stop error. */
    private fun leaveVpnAuthorizing(replaced: VpnState, authorizing: VpnState?) {
        if (authorizing == null || currentState !== authorizing) return
        val engine = activeProtocol
        if (engine == null) {
            emitState(VpnStatus.IDLE, null, null, replacing = authorizing)
        } else if (replaced.status == VpnStatus.ERROR && replaced.protocol == engine) {
            emitState(VpnStatus.ERROR, engine, replaced.messageCode, replacing = authorizing, amnezia = wireGuardAmnezia)
        }
    }

    private fun completeVpnPermission(request: VpnPermissionRequest, disclosed: Boolean, alreadyAccepted: Boolean = false) =
        request.completeVpnPermission(decide = {
            val granted = disclosed && prepareVpnService() == null
            if (granted && !alreadyAccepted) {
                sessionLifecycle.mutate(request.ticket) { preferences.acceptDisclosure() }
            }
            granted
        }) { granted ->
            // Dart's next command will replace AUTHORIZING over a retained engine. Showing that
            // engine's old error first would turn a granted request into a new connection failure.
            if (granted) {
                if (activeProtocol == null) emitState(VpnStatus.IDLE, null, null)
            } else if (androidVpn.anotherVpnActive(systemStartInFlight) || androidVpn.anotherPermanentVpn()) {
                emitState(VpnStatus.ERROR, null, "vpn_permission_other_vpn")
            } else emitState(VpnStatus.ERROR, null, "vpn_permission_denied")
        }

    /**
     * Called by the application at its start, then at each configuration change (main thread): [tags] are the
     * languages Android gives it. Without a language chosen in the app, the notification and the active tile
     * follow them, and each is drawn again on request only. Never throws: Android calls it for any process.
     */
    internal fun onSystemLanguages(tags: String) {
        val changed = systemLanguages != null && systemLanguages != tags
        systemLanguages = tags
        if (!changed) return
        runCatching { VpnForegroundService.relocalize(appContext) }
        runCatching { WireGuardForegroundNotifier.relocalize() }
        VpnQuickTileService.requestUpdate(appContext)
    }

    // A record that can never be read again is no consent: Flutter asks again, and the acceptance overwrites it.
    private fun vpnDisclosureAccepted(): Boolean = VpnDisclosurePolicy.acceptedRecord {
        store.readStrict(SecureStorageKeyPolicy.preference(SecureAppPreference.VPN_DISCLOSURE_VERSION))
    }

    private fun wireGuardRound(
        request: WireGuardRequest, ticket: Long, epoch: Long, existingOnly: Boolean, stealth: StealthPlan?,
        profileUpdate: WireGuardRound.ProfileUpdate,
    ): WireGuardRound {
        val physical = physicalNetworks.reconcile()
        val alternate = deviceProfiles.sameNodeAmnezia(request)
        automaticRoutes.observeDefault(physicalNetworks.activeNetwork())
        return WireGuardRound(request, ticket, epoch, existingOnly, stealth, alternate, physical, automaticRoutes,
            profileUpdate, physicalNetworks::defaultNetwork)
    }

    private fun WireGuardRound.currentCommand(tileStart: TileStart?) =
        commandCurrent(ticket, epoch) && tileStart?.current() != false

    /**
     * The backend owns the entire furtive sequence, switching only the outbound between attempts.
     * With no intermediate AWG profile it can also retain the same interface from direct to stealth.
     * A change of profile requires a confirmed DOWN, even after an unsuccessful handshake.
     */
    private fun tryWireGuardStages(round: WireGuardRound, excludedApps: List<String>,
        timing: NativeConnectionTiming.TraceContext?, tileStart: TileStart?): Boolean {
        val request = round.request
        while (round.stages.isNotEmpty()) {
            val attempt = round.attempt()
            checkRequest(round.epoch)
            tileStart?.check()
            sessionLifecycle.check(round.ticket)
            wireGuardStage = if (attempt.amnezia != null) AutomaticStage.AMNEZIAWG else AutomaticStage.WIREGUARD
            wireGuardIpFamilies = attempt.network.ipFamilies
            NativeConnectionTiming.span(timing, "notification") {
                WireGuardForegroundNotifier.start(appContext, VpnStatus.CONNECTING, amnezia = wireGuardAmnezia)
            }
            round.connecting = emitState(VpnStatus.CONNECTING, VpnProtocol.WIREGUARD, null)
            var terminalRefusal: VpnNativeException? = null
            val connected = try {
                val answered = wireGuard.connect(attempt, excludedApps,
                    requireExistingIdentity = round.existingOnly || wireGuardAmnezia, timing = timing,
                    isCurrent = { round.currentCommand(tileStart) }, stealth = round.attemptStealth, stealthReady = round.stealthReady) {
                    // The engine gives a late service two seconds only, and reports it as a failure of its own.
                    val hosted = NativeConnectionTiming.span(timing, "vpn_service_await") {
                        SharedVpnHost.startAndAwait(appContext, VPN_SERVICE_START_TIMEOUT_MS)
                    }
                    // A command cancelled meanwhile is refused as such by the controller.
                    if (!hosted && round.currentCommand(tileStart)) throw VpnNativeException("vpn_host_unavailable")
                }
                if (!answered && wireGuard.stealthAttempted()) round.stealthFailure = "stealth_handshake_timeout"
                answered
            } catch (error: VpnNativeException) {
                if (error.code != "stealth_engine_unavailable" && error.code != STEALTH_ENTRIES_UNAVAILABLE) throw error
                if (round.stagesLeftAfterStealth) {
                    // Stealth alone failed. Automatique can still try its remaining stages.
                    round.stealthFailure = error.code
                } else {
                    // The last call may also have tried direct on the previous network. Only
                    // an engine refusal in Automatique can yield to a handover here.
                    if (request.transport != WireGuardTransport.AUTO || round.attemptStealth == null ||
                        error.code != "stealth_engine_unavailable") throw error
                    terminalRefusal = error
                }
                false
            }
            if (!round.currentCommand(tileStart)) return false
            val after = physicalNetworks.reconcile()
            if (connected) {
                val passed = if (round.combined && wireGuard.stealthCandidate() != null) AutomaticStage.STEALTH else round.stage
                round.connected(passed, after)
                return true
            }
            if (terminalRefusal == null) {
                round.attemptFailed(after) { stealthPlanFor(request) }
            } else if (!round.retryOnHandover(after) { stealthPlanFor(request) }) {
                throw terminalRefusal
            }
            if (round.stages.isEmpty() || !physicalNetworks.present()) return false
            if (!wireGuard.disconnect(timing)) throw VpnNativeException("wireguard_stop_timeout")
        }
        return false
    }

    // Check admission after the potentially blocking read of exclusions, while the old VPN still runs.
    private fun checkLocalStart(epoch: Long, expectedSystemStartEpoch: Long?, restore: RestoreAccess?) {
        checkRequest(epoch)
        if (expectedSystemStartEpoch != null && !systemStartAllows(expectedSystemStartEpoch)) {
            throw VpnNativeException("session_operation_cancelled")
        }
        if (restore != null) {
            if (explicitAdmissionEpoch.get() != restore.authority) throw CancellationException("system_vpn_start_superseded")
            // A failed attempt, including a failed session check, releases older tile clicks.
            admission = Admission.RESTORE
        }
    }

    private fun commandCurrent(ticket: Long, epoch: Long) =
        sessionLifecycle.isCurrent(ticket) && tunnelRequestEpoch.get() == epoch

    // Only after consent, arguments and account have been checked. An explicit replacement invalidates
    // the resume record first. A restore keeps its reservation, even while retrying a timed-out stop.
    private suspend fun stopForReplacementLocked(restoring: Boolean, timing: NativeConnectionTiming.TraceContext? = null) {
        if (!restoring) NativeConnectionTiming.span(timing, "resume_invalidation") { invalidateResumeRecord() }
        if (activeProtocol != null) NativeConnectionTiming.spanSuspend(timing, "stop_worker") {
            disconnectLocked(timing)
        }
    }

    private suspend fun connectWireGuard(request: WireGuardRequest, ticket: Long,
        requestEpoch: Long = tunnelRequestEpoch.get(), restore: RestoreAccess? = null,
        localOnly: Boolean = false, timing: NativeConnectionTiming.TraceContext? = null,
        expectedSystemStartEpoch: Long? = null, tileStart: TileStart? = null,
        prepared: Boolean = false, automaticAmnezia: Boolean = false): Boolean = withTunnelOperation(timing) {
        val exclusions = preferences.exclusionsBeforeStop()
        val connectionSession = NativeConnectionTiming.span(timing, "session_validation") {
            checkLocalStart(requestEpoch, expectedSystemStartEpoch, restore)
            tileStart?.check()
            sessionLifecycle.check(ticket)
            sessionStorage.localSession(request.accountId, request.deviceId)
        }
        // Before anything changes: a stealth request without usable entries is a local refusal
        // (the tile opens the app, a restore says an action is required).
        val stealthPlan = stealthPlanFor(request)
        activeSessionEpoch = ticket
        if (prepared && !deviceProfiles.isPreparedProfileCurrent(request)) {
            throw VpnNativeException("cached_profile_unavailable")
        }
        val restoring = restore != null
        var automaticWithOnlyAmnezia = automaticAmnezia
        if (restore != null) {
            val saved = resumeRegistry.snapshot() ?: throw VpnNativeException("system_vpn_resume_unavailable")
            val savedProfile = saved.profile
            val session = localSession(savedProfile)
            if (!heldByRestore(saved) || savedProfile.wireGuardRequest != request ||
                sessionStorage.usableSession(savedProfile.accountId, session)?.fingerprint != saved.sessionFingerprint ||
                localIdentity(savedProfile) != saved.identityFingerprint) throw VpnNativeException("system_vpn_resume_identity_changed")
            automaticWithOnlyAmnezia = savedProfile.automaticAmnezia
            // The reservation may predate a network wait or a pause between attempts.
            restore.checkPermanentVpnStillOurs()
        } else if (request.amnezia != null) {
            // The server issued this profile for the public key already registered by the app.
            // Never replace a missing identity when starting a tunnel.
            wireGuard.existingIdentityFingerprint(request.accountId, amnezia = true)
        }
        // A previous automatic start could only use AWG. If WG is now ready on this same
        // device and node, make it the primary again. A manual AWG profile stays manual.
        val primary = if (automaticWithOnlyAmnezia) deviceProfiles.sameNodePrimary(request) else null
        val profileUpdate = when {
            automaticWithOnlyAmnezia && primary == null -> WireGuardRound.ProfileUpdate.AMNEZIA_ONLY
            restoring && primary != null -> WireGuardRound.ProfileUpdate.REPLACE_PRIMARY
            else -> WireGuardRound.ProfileUpdate.NORMAL
        }
        val round = wireGuardRound(primary ?: request, ticket, requestEpoch, restoring || localOnly,
            if (primary == null) stealthPlan else stealthPlanFor(primary), profileUpdate)
        ensureNoCrossAccountTunnel(request.accountId)
        // The tile checks permission once, here under the mutex after the local checks. A refusal
        // opens the app without a global error and without admitting an explicit connection.
        tileStart?.check()
        ensureVpnAuthorized()
        tileStart?.check()
        if (!restoring) beginExplicitConnection()
        stopForReplacementLocked(restoring, timing)
        if (tileStart != null) sessionLifecycle.current(ticket) { tileStart.admit() }
        startWireGuardLocked(round, connectionSession, restoring, timing, exclusions, tileStart)
    }

    private fun startWireGuardLocked(round: WireGuardRound, connectionSession: String, restoring: Boolean,
        timing: NativeConnectionTiming.TraceContext?, exclusions: List<String>?, tileStart: TileStart?): Boolean {
        val request = round.request
        val ticket = round.ticket
        val requestEpoch = round.epoch
        setActiveMetadata(
            accountId = request.accountId,
            deviceId = request.deviceId,
            locationId = request.locationId,
            locationName = request.locationName,
            amnezia = request.amnezia != null,
            restoreEpoch = requestEpoch.takeIf { restoring },
        )
        val excludedApps = beginTunnelExclusions(startedByAndroid = restoring, before = exclusions)
        if (tileStart?.current() == false) {
            clearActiveMetadata()
            return false
        }
        val preparing = emitState(VpnStatus.PREPARING, VpnProtocol.WIREGUARD, null)
        // A timed-out backend call can still own a TUN. Retain the active marker until DOWN is certain.
        activeProtocol = VpnProtocol.WIREGUARD
        fun stopFailedStart(cause: Exception? = null, afterProof: Boolean = false) {
            if (!stopWireGuardLocked(timing)) {
                // Publication may have reached CONNECTED. An uncertain stop must not overwrite it.
                if (tileStart?.current() == false) showUnconfirmedStopLocked(VpnProtocol.WIREGUARD)
                else if (!afterProof) emitState(VpnStatus.ERROR, VpnProtocol.WIREGUARD, "wireguard_stop_timeout")
                throw VpnNativeException("wireguard_stop_timeout", cause)
            }
            if (round.currentCommand(tileStart)) return
            // A superseded handshake can either return false or throw (A08-03). Both may withdraw
            // their own state, never another operation's publication (A2/B11).
            val own = round.connecting ?: preparing
            if (own != null && emitState(VpnStatus.IDLE, null, null, replacing = own) != null) {
                WireGuardForegroundNotifier.startProtocol(appContext, null, VpnStatus.IDLE)
            } else if (cause != null) return
            throw VpnNativeException("session_operation_cancelled")
        }

        val connected = try {
            tryWireGuardStages(round, excludedApps, timing, tileStart)
        } catch (error: Exception) {
            stopFailedStart(error)
            throw if (error is VpnNativeException) error else VpnNativeException("wireguard_start_failed", error)
        }
        if (!connected) {
            val amnezia = wireGuardAmnezia
            stopFailedStart()
            // No physical network present says so, whatever the protocol (a network is present
            // without being validated: furtif contract §0). An automatic connection times out as
            // stealth once the engine was tried.
            val code = when {
                !physicalNetworks.present() -> "network_unavailable"
                // Stealth's own refusal would end a restore for good, which the other stages' silence does not.
                restoring && round.stealthFailure != null -> "stealth_handshake_timeout"
                else -> round.stealthFailure ?: "wireguard_handshake_timeout"
            }
            if (code != "network_unavailable") UpdateNotes.unanswered(appContext)
            // A restore shows itself again and tries once more (startSystemRestore).
            if (!restoring) emitState(VpnStatus.ERROR, VpnProtocol.WIREGUARD, code, amnezia = amnezia)
            throw VpnNativeException(code)
        }
        try {
            NativeConnectionTiming.span(timing, "postproof_notification") {
                checkRequest(requestEpoch)
                val candidate = wireGuard.stealthCandidate()
                // The profile keeps the transport asked for, never the one that won.
                publishProvenTunnel(QuickTileProfile(VpnProtocol.WIREGUARD, request.accountId,
                    request.deviceId, request.locationId, request.locationName, wireGuardRequest = request,
                    automaticAmnezia = round.profileUpdate == WireGuardRound.ProfileUpdate.AMNEZIA_ONLY), ticket, restoring,
                    if (restoring) null else connectionSession,
                    replacePrimary = round.profileUpdate == WireGuardRound.ProfileUpdate.REPLACE_PRIMARY, tileStart = tileStart) {
                    // A new tunnel may start waiting for a network: never with the stall of the one before.
                    stealthStalled = false
                    if (candidate != null) wireGuardStage = AutomaticStage.STEALTH
                    tunnelRound = round
                    sessionLifecycle.publish(ticket) {
                        checkRequest(requestEpoch)
                        connectionStart = ConnectionStart()
                        emitState(VpnStatus.CONNECTED, VpnProtocol.WIREGUARD, null)
                        // « Stealth » as the state's transport says it, never the preference.
                        WireGuardForegroundNotifier.update(appContext, VpnStatus.CONNECTED, isStealth = candidate != null)
                    }
                }
                // Without the physical callback the inventory is unreadable too (see
                // physicalCallbackRegistered): an empty tracker would show a network wait all along.
                if (physicalCallbackRegistered) {
                    val physical = physicalNetworks.reconcile()
                    wireGuardRecovery.start(tunnelInstanceEpoch.get(), physical, wireGuard.recoveryBaseline())
                    if (candidate != null) stealthOutbound.start(physical.outageGeneration)
                    refreshWireGuardRecoveryLocked(sample = false)
                }
                if (round.physical.canProbe()) {
                    initialConnection = InitialTunnelWatch(wireGuard.recoveryBaseline())
                }
                startWireGuardRecoveryObserverLocked()
            }
        } catch (error: Exception) {
            androidVpn.ending()
            stopFailedStart(error, afterProof = true)
            throw error
        }
        if (initialConnection != null) runCatching { wireGuard.probeTunnel() }
        if (restoring) confirmRestoredTunnelLocked()
        return true
    }

    // App and local starts use the same service. The tile and system restore handle a refusal themselves.
    private fun prepareOpenVpnServiceLocked(
        exclusions: List<String>?, restoring: Boolean, reportFailure: Boolean, timing: NativeConnectionTiming.TraceContext? = null,
    ): VpnState? {
        OpenVpnService.excludeApplications(beginTunnelExclusions(startedByAndroid = restoring, before = exclusions))
        emitState(VpnStatus.PREPARING, VpnProtocol.OPENVPN, null)
        NativeConnectionTiming.span(timing, "vpn_service_start") { OpenVpnService.start(appContext) }
        val ready = NativeConnectionTiming.span(timing, "vpn_service_await") {
            OpenVpnService.awaitReady(VPN_SERVICE_START_TIMEOUT_MS)
        }
        if (!ready) {
            OpenVpnService.stop(appContext)
            clearActiveMetadata()
            if (reportFailure) emitState(VpnStatus.ERROR, VpnProtocol.OPENVPN, "openvpn_service_start_failed")
            throw VpnNativeException("openvpn_service_start_failed")
        }
        val connecting = emitState(VpnStatus.CONNECTING, VpnProtocol.OPENVPN, null)
        // Retain the active marker until a confirmed stop, even if the native start fails.
        activeProtocol = VpnProtocol.OPENVPN
        markOpenVpnStart()
        return connecting
    }

    private fun requireOpenVpnIdentityAvailable(accountId: String, deviceId: String) {
        if (openVpn.isRevocationBlocked(accountId, deviceId)) throw VpnNativeException("openvpn_identity_cleanup_pending")
    }

    private suspend fun connectOpenVpn(args: Map<String, Any?>, ticket: Long, requestEpoch: Long,
        timing: NativeConnectionTiming.TraceContext? = null): Boolean = withTunnelOperation(timing) {
        val exclusions = preferences.exclusionsBeforeStop()
        val connectionSession = NativeConnectionTiming.span(timing, "session_validation") {
            checkRequest(requestEpoch)
            sessionLifecycle.check(ticket)
            sessionStorage.localSession(args.requiredString(ACCOUNT_ID), args.requiredString(DEVICE_ID))
        }
        val accountId = args.requiredString(ACCOUNT_ID)
        val deviceId = args.requiredString(DEVICE_ID)
        requireOpenVpnIdentityAvailable(accountId, deviceId)
        activeSessionEpoch = ticket
        // Admitted here: a system start ends at once. The resume record ends below, after the last check.
        beginExplicitConnection()
        ensureVpnAuthorized()
        val locationId = args.requiredString(LOCATION_ID)
        val locationName = args.requiredDisplayName(LOCATION_NAME)
        ensureNoCrossAccountTunnel(accountId)
        stopForReplacementLocked(restoring = false, timing = timing)
        val target = setActiveMetadata(accountId, deviceId, locationId, locationName)
        val connecting = prepareOpenVpnServiceLocked(exclusions, restoring = false, reportFailure = true, timing = timing)
        suspend fun stopFailedStart(cause: Exception? = null) {
            val trace = if (cause == null || cause is VpnNativeException) timing else null
            if (!finishEngineStopLocked(VpnProtocol.OPENVPN, openVpn.disconnect(trace))) {
                emitState(VpnStatus.ERROR, VpnProtocol.OPENVPN, "openvpn_stop_timeout")
                throw VpnNativeException("openvpn_stop_timeout", cause)
            }
        }

        // Wait for activation validation. The tile and resume record share the decoded network.
        val network by lazy { TunnelNetworkSpec.from(args, legacyOpenVpn = true) }
        val started = try {
            openVpn.connect(accountId, deviceId, args, timing = timing, replacing = { identity ->
                quickTileProfiles.followingOpenVpnIdentity(accountId, deviceId, locationId, network, identity)
            }) {
                commandCurrent(ticket, requestEpoch)
            }
        } catch (error: Exception) {
            stopFailedStart(error)
            throw if (error is VpnNativeException) error else VpnNativeException("openvpn_start_failed", error)
        }
        if (!started.isConnected()) {
            stopFailedStart()
            val code = started.messageCode()
            if (commandCurrent(ticket, requestEpoch)) emitState(VpnStatus.ERROR, VpnProtocol.OPENVPN, code)
            // Cancelled: withdraw this start's own state only, never another operation's publication.
            else if (connecting != null && emitState(VpnStatus.IDLE, null, null, replacing = connecting) != null) {
                WireGuardForegroundNotifier.startProtocol(appContext, null, VpnStatus.IDLE)
            }
            throw VpnNativeException(code)
        }
        finishOpenVpnStartLocked(requestEpoch, restoring = false, timing = timing) {
            NativeConnectionTiming.span(timing, "postproof_notification") {
                publishOpenVpnConnection(target.openVpnProfile(network), sessionPayload = connectionSession)
            }
        }
    }

    // A connected Core is only committed once the current command has published its proof.
    // If even the stop fails, the engine and its metadata still belong to this tunnel.
    private suspend inline fun finishOpenVpnStartLocked(
        epoch: Long, restoring: Boolean, timing: NativeConnectionTiming.TraceContext? = null, publish: () -> Unit,
    ): Boolean {
        try {
            checkRequest(epoch)
            publish()
        } catch (error: Exception) {
            androidVpn.ending()
            if (!finishEngineStopLocked(VpnProtocol.OPENVPN, openVpn.disconnect(timing))) {
                throw VpnNativeException("openvpn_stop_timeout", error)
            }
            throw if (restoring) interruptedBeforeProof(error) ?: error else error
        }
        if (restoring) confirmRestoredTunnelLocked()
        return true
    }

    /**
     * Under the tunnel mutex, without an engine: IDLE published and notified. Never suspends, so a
     * restore's cleanup decides and shows it in one step with Android's own start (systemStartLock).
     */
    private fun showIdleWithoutTunnelLocked() {
        clearActiveMetadata()
        emitState(VpnStatus.IDLE, null, null)
        WireGuardForegroundNotifier.stop(appContext)
        WireGuardForegroundNotifier.startProtocol(appContext, null, VpnStatus.IDLE)
    }

    /**
     * Under systemStartLock and the tunnel mutex, once a host the app stopped itself is gone: an IDLE
     * published while it still ran carried what was known with that host (the settings in place of
     * its false, publishedSystemFlags), which no longer holds without it (nothing is known then,
     * outside a system start's state). That IDLE is published again with what is known without the
     * host, as getState reads it, unless a tunnel or a system start shows its own state (third review
     * of D1 and D2, 27/11).
     */
    private fun republishIdleAfterHostStop() {
        val shown = currentState
        if (activeProtocol != null || systemStartInFlight || shown.status != VpnStatus.IDLE ||
            shown.systemProtection == systemProtectionSnapshot()) return
        emitState(shown.status, shown.protocol, shown.messageCode, replacing = shown)
    }

    /** Only final stops release the marker. Stage changes and Core restarts retain the tunnel. */
    private fun finishEngineStopLocked(protocol: VpnProtocol, stopped: Boolean): Boolean {
        if (!stopped) return false
        when (protocol) {
            VpnProtocol.WIREGUARD -> WireGuardForegroundNotifier.stop(appContext)
            VpnProtocol.OPENVPN -> OpenVpnService.stop(appContext)
        }
        activeProtocol = null
        clearActiveMetadata()
        return true
    }

    private fun stopWireGuardLocked(timing: NativeConnectionTiming.TraceContext? = null) =
        finishEngineStopLocked(VpnProtocol.WIREGUARD, wireGuard.disconnect(timing))

    private suspend fun tryStopOpenVpnLocked(): Boolean =
        finishEngineStopLocked(VpnProtocol.OPENVPN, runCatching { openVpn.disconnect() }.getOrDefault(false))

    private fun updateNotification(protocol: VpnProtocol, status: VpnStatus) {
        when (protocol) {
            VpnProtocol.WIREGUARD -> WireGuardForegroundNotifier.update(appContext, status)
            VpnProtocol.OPENVPN -> OpenVpnService.update(appContext, status)
        }
    }

    /**
     * Stop must complete before an identity is removed or another protocol is
     * started. A timeout is surfaced to Flutter rather than risking two TUNs.
     * The user's own stop ([stopHost]: the app's, the tile's; endStopMadeInSettings) never depends on the storage: a full device,
     * or a Keystore that fails, refused the end of the resume record first and left the tunnel up, stop
     * after stop. That tunnel stops, then a record that could not be ended either way (stopThenEndResume)
     * is the error shown and answered. The stop that comes before a change of tunnel still ends the record
     * first: refused there, it leaves the tunnel in place, which protects better than none.
     */
    private suspend fun disconnect(ticket: Long, stopHost: Boolean = false,
        requestEpoch: Long = tunnelRequestEpoch.get(), timing: NativeConnectionTiming.TraceContext? = null): Boolean {
        cancelRecovery()
        return withTunnelOperation(timing) {
            checkRequest(requestEpoch)
            sessionLifecycle.check(ticket)
            val stopping = activeProtocol
            val amnezia = wireGuardAmnezia
            val stealth = wireGuardStealth
            val stop: suspend () -> Boolean = {
                NativeConnectionTiming.spanSuspend(timing, "stop_worker") { disconnectLocked(timing) }
            }
            if (!stopHost) {
                invalidateSystemResume()
                return@withTunnelOperation stop().also { endIdleHost() }
            }
            val refused = stopThenEndResume { stop() }
            // Asks for Android's settings only on a host that stays: the permanent VPN's.
            SharedVpnHost.stopIfNotPermanent()
            WireGuardForegroundNotifier.startProtocol(appContext, null, VpnStatus.IDLE, requiresAction = true)
            synchronized(systemStartLock) { republishIdleAfterHostStop() }
            if (refused != null) {
                val code = messageCode(refused, "system_vpn_resume_storage_failed")
                emitState(VpnStatus.ERROR, stopping, code, amnezia = amnezia, stealth = stealth)
                WireGuardForegroundNotifier.startProtocol(appContext, stopping, VpnStatus.ERROR,
                    requiresAction = trafficUnprotectedAfter(code), amnezia = amnezia, stealth = stealth)
                throw refused
            }
            true
        }
    }

    /**
     * The user's own [stop], and the end of the resume record with it, whatever the storage answers. It is asked only
     * once with the tunnel still up, and waited for once the tunnel is down, or its stop unconfirmed. A Keystore that
     * cannot encrypt the tombstone still deletes the record, as the end of a session does: nothing is left to
     * restore either way. Returns the first failure when neither could be written (a full device): the record
     * then stays on disk, blocked for this process, which arms no restart of its own for it.
     */
    private suspend fun stopThenEndResume(stop: suspend () -> Unit): Exception? {
        val ended = endResumeAtOnce()
        var refused: Exception? = null
        try {
            stop()
        } finally {
            if (!ended) try {
                invalidateResumeRecord()
            } catch (error: Exception) {
                refused = try {
                    // The same waits would add nothing to the ones just made.
                    StoragePatience.atOnce { store.deleteSlot(SecureStorageKeyPolicy.systemVpnResume()) }
                    resume.stored(ready = false)
                    null
                } catch (_: Exception) { error }
            }
        }
        return refused
    }

    /** False when the storage refused, asked only once: a stop comes first, and nothing is restored by this process meanwhile. */
    private fun endResumeAtOnce(): Boolean = try {
        StoragePatience.atOnce { invalidateSystemResume() }
        true
    } catch (_: Exception) {
        resume.noteDurable(null)
        false
    }

    private suspend fun disconnectLocked(timing: NativeConnectionTiming.TraceContext? = null): Boolean {
        stopWireGuardRecoveryLocked()
        val protocol = activeProtocol
        if (protocol == null) {
            showIdleWithoutTunnelLocked()
            return true
        }
        // Android's answers about this tunnel stand no longer: its interface may go at any time now.
        androidVpn.ending()
        emitState(VpnStatus.DISCONNECTING, protocol, null)
        updateNotification(protocol, VpnStatus.DISCONNECTING)
        val stopped = when (protocol) {
            VpnProtocol.WIREGUARD -> wireGuard.disconnect(timing)
            VpnProtocol.OPENVPN -> try {
                inOpenVpnTransition { openVpn.disconnect(timing) }
            } catch (_: Exception) {
                false
            }
        }
        if (!finishEngineStopLocked(protocol, stopped)) throw VpnNativeException(showUnconfirmedStopLocked(protocol))
        emitState(VpnStatus.IDLE, null, null)
        WireGuardForegroundNotifier.startProtocol(appContext, null, VpnStatus.IDLE)
        return true
    }

    /**
     * The engine of [protocol] may still run: its marker stays for the next stop, and the notification says
     * what the state does, neither « Déconnexion… » nor « Connecté ». Returns the code of that failure.
     */
    private fun showUnconfirmedStopLocked(protocol: VpnProtocol): String {
        val code = when (protocol) {
            VpnProtocol.WIREGUARD -> "wireguard_stop_timeout"
            VpnProtocol.OPENVPN -> "openvpn_stop_timeout"
        }
        emitState(VpnStatus.ERROR, protocol, code)
        updateNotification(protocol, VpnStatus.ERROR)
        return code
    }

    /** A rejected WireGuard attachment must leave every other profile on the device usable. */
    private suspend fun renewRevokedWireGuardKey(accountId: String, deviceId: String, publicKey: String,
        ticket: Long, epoch: Long): String = withTunnelOperation {
        fun checkAvailable() {
            sessionLifecycle.check(ticket)
            checkRequest(epoch)
            if (activeProtocol != null || systemStartInFlight || activityRequests.permissionPending ||
                currentState.status !in setOf(VpnStatus.IDLE, VpnStatus.ERROR)) {
                throw VpnNativeException("wireguard_identity_in_use")
            }
        }
        if (publicKey.length != 44) throw VpnNativeException("invalid_arguments")
        checkAvailable()
        sessionStorage.localSession(accountId, deviceId, identityMismatch = "session_operation_cancelled")
        // A delayed 409 for a previous key cannot rotate its replacement or erase recovery data.
        val erased = try {
            wireGuard.requireIdleWireGuardIdentity(accountId, publicKey)
            null
        } catch (error: VpnNativeException) {
            error.takeIf { it.code == "wireguard_identity_unavailable" } ?: throw error
        }
        fun usesRevokedKey(profile: QuickTileProfile?) = profile != null &&
            profile.accountId == accountId && profile.protocol == VpnProtocol.WIREGUARD && !profile.amnezia
        val resume = resumeRegistry.snapshot()?.profile
        val tile = quickTileProfiles.read()
        // Asked again after a storage that refused the replacement: the revoked key is erased, and nothing uses it.
        if (erased != null && (usesRevokedKey(resume) || usesRevokedKey(tile))) throw erased
        checkAvailable()
        if (usesRevokedKey(resume)) invalidateSystemResume()
        if (usesRevokedKey(tile)) quickTileProfiles.clear()
        checkAvailable()
        wireGuard.clearAccountIdentity(accountId)
        val replacement = wireGuard.getOrCreatePublicKey(accountId)
        sessionLifecycle.check(ticket)
        checkRequest(epoch)
        if (replacement == publicKey) throw VpnNativeException("key_generation_failed")
        replacement
    }

    /** Whether an AmneziaWG key is stored here. An unreadable one is an error, never an absent one. */
    private fun hasAmneziaIdentity(accountId: String): Boolean = try {
        wireGuard.existingIdentityFingerprint(accountId, amnezia = true)
        true
    } catch (error: VpnNativeException) {
        if (error.code != "wireguard_identity_unavailable") throw error
        false
    }

    /** Under the tunnel mutex. Never remove the registered key under a running engine. */
    private suspend fun stopActiveAmnezia(accountId: String, ticket: Long): Boolean {
        if (!wireGuardAmnezia || activeTarget?.accountId != accountId || activeProtocol != VpnProtocol.WIREGUARD) return false
        sessionLifecycle.check(ticket)
        cancelRecovery()
        cancelSystemStart()
        invalidateSystemResume()
        disconnectLocked()
        return true
    }

    private suspend fun clearAmneziaIdentity(accountId: String, expectedDevice: ExpectedDeviceIdentity, ticket: Long) =
        withTunnelOperation {
            sessionStorage.requireAccountSession(ticket, accountId)
            expectedDevice.requireCurrent(store.readStrict(SecureStorageKeyPolicy.currentDevice(accountId)))
            // A late revocation of this device's Amnezia key must leave a regular tunnel intact.
            if (!stopActiveAmnezia(accountId, ticket)) {
                val saved = resumeRegistry.snapshot()?.profile
                if (saved?.amnezia == true && saved.accountId == accountId) {
                    cancelSystemStart()
                    invalidateSystemResume()
                }
            }
            sessionLifecycle.check(ticket)
            quickTileProfiles.clearIf(accountId, amnezia = true)
            store.clearAmneziaIdentity(accountId)
        }

    private suspend fun clearAccountIdentity(accountId: String, expectedDevice: ExpectedDeviceIdentity, ticket: Long): Boolean = withTunnelOperation {
        sessionStorage.requireAccountSession(ticket, accountId)
        // Device writes use this same tunnel mutex. An old server response must
        // never erase the replacement device's local keys or resume records.
        expectedDevice.requireCurrent(store.readStrict(SecureStorageKeyPolicy.currentDevice(accountId)))
        cancelRecovery()
        cancelSystemStart()
        invalidateSystemResume()
        if (activeTarget?.accountId == accountId && activeProtocol != null) disconnectLocked()
        sessionLifecycle.check(ticket)
        wireGuard.clearAccountIdentity(accountId)
        store.clearAmneziaIdentity(accountId)
        sessionLifecycle.check(ticket)
        try {
            openVpn.clearAccountIdentity(accountId)
        } catch (error: Exception) {
            throw VpnNativeException("openvpn_identity_clear_failed", error)
        }
        quickTileProfiles.clearIf(accountId)
        true
    }

    private fun runningOpenVpn(accountId: String, deviceId: String) =
        activeProtocol == VpnProtocol.OPENVPN && activeTarget?.matches(accountId, deviceId) == true

    private fun resumeUsesOpenVpn(accountId: String, deviceId: String) = resumeRegistry.snapshot()?.profile?.let {
        it.protocol == VpnProtocol.OPENVPN && it.accountId == accountId && it.deviceId == deviceId
    } == true

    /**
     * Removes the OpenVPN keys of a profile the server has revoked, with the tunnel, the resume record
     * and the tile profile that use them. [use] is openVpnIdentityUse as Flutter read it before it asked
     * for that revocation. The answer can come once the user has cancelled and connected again: keys used
     * since belong to that connection and stay (the API then refuses them itself if they were the revoked
     * ones: openvpn_profile_revoked). A WireGuard tunnel, its resume record and a connection in progress
     * are never concerned, so nothing is withdrawn at the receipt of this command.
     */
    private suspend fun clearOpenVpnIdentity(accountId: String, deviceId: String, use: Long, ticket: Long) =
        withTunnelOperation {
            sessionStorage.requireAccountSession(ticket, accountId)
            if (openVpnIdentityUse.get() != use) return@withTunnelOperation
            val running = runningOpenVpn(accountId, deviceId)
            if (running || resumeUsesOpenVpn(accountId, deviceId)) {
                cancelRecovery()
                invalidateSystemResume()
            }
            if (running) disconnectLocked()
            sessionLifecycle.check(ticket)
            openVpn.clearIdentity(accountId, deviceId)
            quickTileProfiles.clearIf(accountId, deviceId, VpnProtocol.OPENVPN)
        }

    private suspend fun cleanRevokedOpenVpnIdentity(target: RevokedOpenVpnIdentity, ticket: Long): OpenVpnRevocationState =
        withTunnelOperation {
            fun checkCurrent() {
                sessionStorage.requireAccountSession(ticket, target.accountId)
                if (store.readSlot(SecureStorageKeyPolicy.currentDevice(target.accountId)) != target.deviceId) {
                    throw VpnNativeException("session_operation_cancelled")
                }
            }
            fun shownCode(state: OpenVpnRevocationState) = if (state.complete) "openvpn_profile_revoked_cleaned"
                else state.stopError ?: state.storageError ?: "openvpn_identity_cleanup_pending"
            checkCurrent()
            val result = try { openVpn.cleanRevokedIdentity(target,
                checkCurrent = ::checkCurrent,
                admitted = {
                    cancelRecovery()
                    cancelSystemStart()
                    // A record that cannot be read or ended never holds the cleanup: without the identity it
                    // names, it starts nothing any more (localIdentity).
                    try {
                        if (resumeUsesOpenVpn(target.accountId, target.deviceId)) invalidateSystemResume()
                    } catch (error: Exception) {
                        Log.w(LOG_TAG, "OpenVPN cleanup: resume record left, ${messageCode(error, "system_vpn_resume_storage_failed")}")
                    }
                    if (runningOpenVpn(target.accountId, target.deviceId)) {
                        openVpnTransition = true
                        // The cleanup stops this tunnel's engine.
                        androidVpn.ending()
                    }
                },
                clearTile = { quickTileProfiles.clearIf(target.accountId, target.deviceId, VpnProtocol.OPENVPN) },
                publish = { state ->
                    checkCurrent()
                    revocationState = state
                    // Preserve a WireGuard tunnel or an unrelated device's metadata.
                    val running = runningOpenVpn(target.accountId, target.deviceId)
                    if (running && !finishEngineStopLocked(VpnProtocol.OPENVPN, state.tunnelStopped)) connectionStart = null
                    if (activeProtocol == null || running) {
                        emitState(if (state.inProgress) VpnStatus.DISCONNECTING else VpnStatus.ERROR,
                            VpnProtocol.OPENVPN, shownCode(state))
                    } else {
                        val snapshot = currentState
                        emitState(snapshot.status, snapshot.protocol, snapshot.messageCode)
                    }
                },
            ) } catch (error: Exception) {
                // One of its own checks failed: nothing runs any more, and its « in progress » would stay shown.
                val left = revocationState?.copy(inProgress = false)
                revocationState = left
                val shown = currentState
                if (left != null && shown.status == VpnStatus.DISCONNECTING && shown.protocol == VpnProtocol.OPENVPN &&
                    shown.openVpnRevocation?.inProgress == true) {
                    emitState(VpnStatus.ERROR, VpnProtocol.OPENVPN, shownCode(left), replacing = shown)
                }
                if (left?.complete == true) revocationState = null
                throw error
            } finally { openVpnTransition = false }
            checkCurrent()
            if (result.complete) revocationState = null
            result
        }

    /**
     * Handles one explicit Quick Settings click. A connect is permitted only
     * for a profile that previously reached native CONNECTED and only when the
     * Android VPN permission is already granted. No permission UI can originate
     * from this background entry point, and no API call except the renewal of
     * an OpenVPN certificate that is due (OpenVpnRenewal). The permission is
     * checked after every local check, as VpnService.prepare revokes another
     * app's VPN: a click refused locally never calls it. [stopRestore]: the
     * click stops what a system start without a tunnel shows (VpnQuickTileService,
     * userStopEndsSystemRestore), in the app. [stopping]: the tile decided this
     * click as a stop of what it read (a connected tunnel, a tunnel recovery): it
     * never connects, also once that tunnel ended for good in between.
     */
    internal fun toggleFromQuickTile(stopRestore: Boolean = false, stopping: Boolean = false,
        stillCurrent: () -> Boolean, onComplete: (String?) -> Unit) {
        // Preserve the user's action before cancelling a pending connection:
        // its cleanup may clear activeProtocol before this worker can run.
        val action = if (stopRestore && userStopEndsSystemRestore()) QuickTileAction.DISCONNECT
            else quickTileAction(activeProtocol, userStopPermanentVpn())
        if (!stillCurrent()) {
            onComplete(null)
            return
        }
        if (action == QuickTileAction.OPEN_SETTINGS) {
            // Only the tile service may launch with startActivityAndCollapse:
            // a bridge start is blocked in the background on Android 14+ (C2-03).
            onComplete(QUICK_TILE_OPEN_SETTINGS)
            return
        }
        // A stop overtaken by a tunnel ending must not reconnect it. Nor may a stale
        // click start the old profile while the app is already replacing it.
        if (action == QuickTileAction.CONNECT && (stopRestore || stopping || appRequest.get())) {
            onComplete(null)
            return
        }
        if (!sessionLifecycle.isCurrent(sessionLifecycle.ticket())) {
            // Signed out, whatever the action (an engine may still be retained):
            // the tile asks to open the app first (A11-03; final reaudit A3).
            onComplete(QUICK_TILE_SESSION_REQUIRED)
            return
        }
        // Capture the revision before the last click comparison. Claiming the command below
        // changes its request epoch, so stillCurrent() cannot be used by the worker.
        val tileStart = if (action == QuickTileAction.CONNECT) TileStart() else null
        val release = holdProcessRestart()
        // A restore can start another tunnel even while Android answers the always-on check.
        // Check the click and claim the request together with setActiveMetadata.
        val requestEpoch = synchronized(systemStartLock) {
            if (stillCurrent()) cancelSystemStart() else null
        } ?: run {
            release()
            onComplete(null)
            return
        }
        cancelRecovery()
        val ticket = sessionLifecycle.ticket()
        val publicationEpoch = systemStartPublicationEpoch.get()
        val publications = publicationSequence.get()
        fun currentClick() = commandCurrent(ticket, requestEpoch) && systemStartAllows(publicationEpoch) &&
            tileStart?.current() != false
        if (activeProtocol == VpnProtocol.OPENVPN) openVpn.cancelPendingConnection()
        operationScope.launch {
            var failureCode: String? = null
            var selectedProfile: QuickTileProfile? = null
            try {
                sessionLifecycle.check(ticket)
                checkRequest(requestEpoch)
                if (action == QuickTileAction.DISCONNECT) {
                    disconnect(ticket = ticket, stopHost = true, requestEpoch = requestEpoch)
                } else {
                    val profile = quickTileProfiles.read()
                        ?: throw VpnNativeException("quick_tile_profile_unavailable")
                    selectedProfile = profile
                    tileStart?.check()
                    checkQuickTileProfile(profile)
                    tileStart?.check()
                    checkRequest(requestEpoch)
                    sessionLifecycle.check(ticket)
                    // Each engine checks permission under the tunnel mutex, only after its own
                    // local checks (in particular, the availability of the saved Stealth entries).
                    when (profile.protocol) {
                        VpnProtocol.WIREGUARD -> connectWireGuard(
                            profile.wireGuardRequest
                                ?: throw VpnNativeException("quick_tile_profile_unavailable"),
                            ticket,
                            requestEpoch = requestEpoch,
                            localOnly = true, automaticAmnezia = profile.automaticAmnezia,
                            expectedSystemStartEpoch = publicationEpoch, tileStart = tileStart,
                        )
                        VpnProtocol.OPENVPN -> reconnectOpenVpn(profile, ticket, requestEpoch = requestEpoch,
                            expectedSystemStartEpoch = publicationEpoch, tileStart = tileStart)
                    }
                }
            } catch (error: Throwable) {
                synchronized(systemStartLock) {
                    if (currentClick()) {
                        val code = messageCode(error, "quick_tile_operation_failed")
                        failureCode = code
                        // A local refusal that changed no state only opens the
                        // app; it is not a global VPN error (A11-03).
                        if (!quickTileFailureOpensApplication(code) || publicationSequence.get() != publications) {
                            val shown = currentState.takeIf {
                                publicationSequence.get() != publications &&
                                    it.status == VpnStatus.ERROR && it.messageCode == code
                            }
                            // A stop that ended its tunnel, then failed on its record, named that tunnel's protocol.
                            val protocol = activeProtocol ?: selectedProfile?.protocol ?: shown?.protocol
                            val terminal = shown?.takeIf { protocol == VpnProtocol.WIREGUARD && it.protocol == protocol }
                            val amnezia = terminal?.amnezia ?:
                                if (activeProtocol == null) selectedProfile?.amnezia == true else wireGuardAmnezia
                            val published = terminal ?: emitState(VpnStatus.ERROR, protocol, code, amnezia = amnezia)
                            WireGuardForegroundNotifier.startProtocol(appContext, protocol, VpnStatus.ERROR,
                                requiresAction = trafficUnprotectedAfter(code), amnezia = published?.amnezia ?: amnezia,
                                stealth = published?.stealth == true)
                        }
                    }
                }
            } finally {
                withContext(Dispatchers.Main) {
                    // A late callback may refresh the current tile, but must
                    // never open the app because an obsolete command failed.
                    synchronized(systemStartLock) {
                        onComplete(failureCode.takeIf { currentClick() })
                    }
                }
            }
        }.invokeOnCompletion { release() }
    }

    /** Under the tunnel mutex a certificate renewal may update this same profile.
     * A withdrawal can still overtake the service wait or handshake, until proof is committed. */
    private inner class TileStart {
        @Volatile private var revision = tileProfileRevision.get()
        @Volatile private var admitted = false
        @Volatile private var proven = false

        fun current() = proven || (tileProfileRevision.get() == revision && (admitted || !appRequest.get()))

        fun check() {
            if (!current()) throw VpnNativeException("session_operation_cancelled")
        }

        // Serialized with the device's migration and profile commits by SessionLifecycle.current.
        fun admit() {
            check()
            admitted = true
        }

        // A renewal updates the same tile before the handshake. No withdrawal can intervene
        // between this check, the identity + tile write and adoption of that exact revision.
        fun renew(write: () -> Unit) {
            check()
            write()
            revision = tileProfileRevision.get()
        }

        // Under the same commit lock, immediately before saving the proof. Once connected,
        // a future profile change must not silence the running engine's down callback.
        fun commitProof() {
            check()
            proven = true
        }
    }

    internal fun quickTileState(): VpnState = currentState

    /**
     * A click names one tunnel or one idle profile. Statistics, locale and tile redraws do not replace either.
     * [restoring]: it stops a system start, the same one through its waits, its attempts and the tunnel it
     * brings up, until a command takes over.
     */
    internal data class QuickTileClick(
        val stopping: Boolean,
        val restoring: Boolean,
        private val session: Long,
        private val request: Long,
        private val instance: Long,
        private val restore: Long,
        private val profile: Long?,
        private val engine: VpnProtocol?,
    )

    /** [asked]: the click this one is compared with, which says what is compared. */
    internal fun quickTileClick(asked: QuickTileClick? = null): QuickTileClick {
        val engine = activeProtocol
        // A stop timeout leaves the engine in place even though its status is ERROR. So can a system start
        // still going on when the storage refuses what it writes.
        val stopping = engine != null || asked?.restoring == true && systemStartInFlight || when (currentState.status) {
            VpnStatus.IDLE, VpnStatus.ERROR -> false
            else -> true
        }
        val restoring = asked?.restoring ?: (stopping && userStopEndsSystemRestore())
        return QuickTileClick(stopping, restoring, sessionLifecycle.ticket(), tunnelRequestEpoch.get(),
            if (restoring) 0 else tunnelInstanceEpoch.get(),
            if (restoring) explicitAdmissionEpoch.get() else systemStartPublicationEpoch.get(),
            if (stopping) null else tileProfileRevision.get(), if (restoring) null else engine)
    }

    /**
     * Refuses what a click on the idle tile could not start, with the code that click ends in. Asked by
     * the click before anything is stopped, prepared or started, and by the tile's render, which never
     * offers what the click then refuses here. It reads the storage and the Keystore only: never
     * VpnService.prepare, since a tile refresh is not a connection (C2-01), nor the network.
     */
    private fun checkQuickTileProfile(profile: QuickTileProfile) {
        localSession(profile)
        val identity = localIdentity(profile)
        // Automatic has its direct attempts without the entries that stealth needs.
        profile.wireGuardRequest?.takeIf { it.transport == WireGuardTransport.STEALTH }?.let(deviceProfiles::stealthEntriesFor)
        if (profile.protocol != VpnProtocol.OPENVPN) return
        requireOpenVpnIdentityAvailable(profile.accountId, profile.deviceId)
        quickTileProfiles.requireOpenVpnIdentity(profile, identity)
        openVpnRenewal.requireAllowed(profile.accountId, profile.deviceId) {
            openVpn.peekRenewalRequired(profile.accountId, profile.deviceId)
        }
    }

    /** A refusal during admission must reach the same retry policy as a refusal reading the profile. */
    private fun canQuickTileConnect(profile: QuickTileProfile?): Boolean {
        if (profile == null || !sessionLifecycle.isCurrent(sessionLifecycle.ticket())) return false
        if (!VpnDisclosurePolicy.mayStart(vpnDisclosureAccepted(), !vpnPermissionMissing)) return false
        checkQuickTileProfile(profile)
        return true
    }

    /**
     * Storage and Keystore reads belong to the tile's IO snapshot loader. They wait for nothing
     * here. The loader can draw an ended tunnel before pausing and reading again.
     * [deviceStopping] shows what the tile offers once the tunnel has ended with the device.
     */
    internal fun quickTileSnapshot(deviceStopping: Boolean = false): QuickTileSnapshot = StoragePatience.atOnce {
        val state = if (deviceStopping) VpnState() else quickTileState()
        val idle = state.status == VpnStatus.IDLE || state.status == VpnStatus.ERROR
        fun snapshot(profile: QuickTileProfile?, canConnect: Boolean, unreadable: Boolean = false) =
            QuickTileSnapshot(state, profile, canConnect, appRequest = !deviceStopping && appRequest.get(), unreadable = unreadable)

        // The label may still need the profile with a live tunnel. Only an idle tile checks admission.
        var profile: QuickTileProfile? = null
        try {
            profile = quickTileProfiles.read()
            snapshot(profile, idle && canQuickTileConnect(profile))
        } catch (error: Exception) {
            val transient = idle && error.isTransientStorageFailure()
            if (!transient && profile != null && (error as? VpnNativeException)?.code == OpenVpnRenewal.RATE_LIMITED) {
                tileRefresh.recheckTileAfterRateLimit(profile.accountId, profile.deviceId)
            }
            snapshot(profile, canConnect = false, unreadable = transient)
        }
    }

    internal suspend fun loadQuickTileSnapshot(deviceStopping: Boolean = false,
        refused: suspend (QuickTileSnapshot) -> Unit = {}): QuickTileSnapshot =
        tileRefresh.load(deviceStopping, refused) { quickTileSnapshot(deviceStopping) }

    private suspend fun reconnectOpenVpn(profile: QuickTileProfile, ticket: Long,
        requestEpoch: Long = tunnelRequestEpoch.get(), restore: RestoreAccess? = null,
        recoveryConsumed: Boolean = false, expectedSystemStartEpoch: Long? = null,
        tileStart: TileStart? = null): Boolean = withTunnelOperation {
        val exclusions = preferences.exclusionsBeforeStop()
        checkLocalStart(requestEpoch, expectedSystemStartEpoch, restore)
        tileStart?.check()
        sessionLifecycle.check(ticket)
        val connectionSession = localSession(profile)
        requireOpenVpnIdentityAvailable(profile.accountId, profile.deviceId)
        activeSessionEpoch = ticket
        // A previous attempt may already have activated a new identity before it failed.
        val restoring = restore != null
        val renewedBefore = if (restore != null) {
            val saved = resumeRegistry.snapshot() ?: throw VpnNativeException("system_vpn_resume_unavailable")
            if (!heldByRestore(saved) || saved.profile != profile ||
                sessionStorage.usableSession(profile.accountId, localSession(profile))?.fingerprint != saved.sessionFingerprint) {
                throw VpnNativeException("system_vpn_resume_identity_changed")
            }
            val identity = localIdentity(profile)
            val renewed = restore.renewal?.named(identity)
            if (identity != saved.identityFingerprint && renewed == null) {
                throw VpnNativeException("system_vpn_resume_identity_changed")
            }
            restore.checkPermanentVpnStillOurs()
            cancelRecovery()
            recoveryPolicy.newRequest(recoveryConsumed)
            renewed
        } else {
            // A connection ended since the click may have replaced its identity.
            quickTileProfiles.requireOpenVpnIdentity(profile, localIdentity(profile))
            null
        }
        ensureNoCrossAccountTunnel(profile.accountId)
        // A blocked, mandatory renewal must fail before asking Android to take another app's VPN.
        val certificate = openVpn.certificateStatus(profile.accountId, profile.deviceId)
        if (certificate.renewalRequired) openVpnRenewal.requireAllowed(profile.accountId, profile.deviceId)
        tileStart?.check()
        ensureVpnAuthorized()
        tileStart?.check()
        if (!restoring) beginExplicitConnection()
        stopForReplacementLocked(restoring)
        if (tileStart != null) sessionLifecycle.current(ticket) { tileStart.admit() }
        val target = setActiveMetadata(profile.accountId, profile.deviceId, profile.locationId, profile.locationName,
            restoreEpoch = requestEpoch.takeIf { restoring })
        try {
            prepareOpenVpnServiceLocked(exclusions, restoring, reportFailure = false)
            val isCurrent = { commandCurrent(ticket, requestEpoch) && tileStart?.current() != false }
            val start = try {
                tileStart?.check()
                openVpnRenewal.start(openVpn, target, ticket, certificate,
                    network = renewedBefore?.network ?: profile.openVpnNetwork, mayRetry = restoring, previous = renewedBefore,
                    activating = { restore?.renewal = it }, isCurrent = isCurrent,
                    commitActivation = { write ->
                        if (tileStart == null) write()
                        else sessionLifecycle.current(ticket) { tileStart.renew(write) }
                    })
            } catch (error: Throwable) {
                val stopped = tryStopOpenVpnLocked()
                throw if (stopped) error else VpnNativeException("openvpn_stop_timeout", error)
            }
            if (!start.result.isConnected()) {
                val stopped = tryStopOpenVpnLocked()
                throw if (stopped) VpnNativeException(start.result.messageCode())
                else VpnNativeException("openvpn_stop_timeout")
            }
            finishOpenVpnStartLocked(requestEpoch, restoring) {
                val network = start.renewedNetwork ?: renewedBefore?.network
                val proven = network?.let { profile.copy(openVpnNetwork = it) } ?: profile
                publishOpenVpnConnection(proven, restoring, if (restoring) null else start.session ?: connectionSession,
                    renewedRecoveryConsumed = if (restoring && network != null) recoveryConsumed else null, tileStart = tileStart)
            }
        } finally {
            // A withdrawn tile reports no error. Retire only the state of this cancelled start.
            if (tileStart?.current() == false && commandCurrent(ticket, requestEpoch)) {
                if (activeProtocol == null) showIdleWithoutTunnelLocked()
                else showUnconfirmedStopLocked(VpnProtocol.OPENVPN)
            }
        }
    }

    private fun renewalRetryAfterMillis(profile: QuickTileProfile, code: String): Long? =
        openVpnRenewal.retryAfterMillis(profile.accountId, profile.deviceId, code)

    /**
     * The pause between two tries of a recovery or a restore, ended early by a network change. One that began
     * while the API held the renewals of this device ends with that delay, counted by the API while the
     * phone sleeps too.
     */
    private suspend fun pauseReconnection(accountId: String, deviceId: String, millis: Long) {
        fun held() = openVpnRenewal.requests.remainingSeconds(accountId, deviceId) != null
        val waitingForApi = held()
        physicalNetworkSignal.pause(millis) { waitingForApi && !held() }
    }

    /** ACTION_SHUTDOWN: the device stops or restarts. */
    fun onDeviceStopping() {
        deviceStopping = true
        operationScope.launch { giveBackAsDeviceStops() }
    }

    /**
     * The device stops during a try: Android's own start of the VPN would refuse a record still RESERVED, after the
     * restart the user was advised. That try goes on, and holds the tunnel mutex. A restore that waits for a network,
     * its radio off already, gives its record back too. Any other death still leaves RESERVED.
     */
    private fun giveBackAsDeviceStops() {
        if (!deviceStopping || reservedBy?.isActive != true || !UpdateNotes.unansweredSinceUpdate(appContext)) return
        try {
            resumeRegistry.giveBack()
        } catch (_: Exception) {
            // Left RESERVED, as by any other end.
        }
    }

    /** Whether a restore still holds [record], given back or not since the device stops. */
    private fun heldByRestore(record: SystemVpnResumeRecord) =
        record.status == SystemVpnResumeStatus.RESERVED || deviceStopping && record.isResumable

    /**
     * The device stops, maybe as the user was told (UpdateNotes): the pause of a restore may end meanwhile, and its
     * record must still be READY when the device starts again. Nothing is tried until then, for a minute at most,
     * should the device go on: true then, as the record, given back meanwhile, is to be reserved again.
     */
    private suspend fun letDeviceStop(): Boolean {
        if (!deviceStopping || !UpdateNotes.networkMaybeCut(appContext)) return false
        val end = SystemClock.elapsedRealtime() + DEVICE_STOP_MS
        while (SystemClock.elapsedRealtime() < end) delay(1_000)
        deviceStopping = false
        return true
    }

    /**
     * The long pause of a network Android may have cut (ReconnectBackoff): over once a server answers, asleep or not,
     * or once the default network is no longer [tried]. Mobile data that comes or goes beside it leaves the pause as it is.
     */
    private suspend fun pauseCutNetwork(millis: Long, tried: Any?) {
        val end = SystemClock.elapsedRealtime() + millis
        val isOver = {
            SystemClock.elapsedRealtime() >= end || UpdateNotes.cutNetwork(appContext).let { it == null || it != tried }
        }
        while (!isOver()) physicalNetworkSignal.pause(millis, isOver)
    }

    private fun invalidateDeviceResume() {
        cancelSystemStart()
        cancelRecovery()
        invalidateSystemResume()
    }

    private fun replaceAccountTunnel(previous: String?, accountId: String) {
        invalidateDeviceResume()
        // The registered device survives sign-out and account switches. Each account keeps
        // its own encrypted key until the profile or device is removed.
        if (previous != null && previous != accountId) deviceProfiles.clearProfiles(previous)
    }

    private fun replaceStoredGuestSession(args: Map<String, Any?>, ticket: Long) {
        val accountId = args.requiredString(ACCOUNT_ID)
        sessionStorage.replaceStoredGuestSession(
            ticket, accountId,
            readPayload = { args.requiredString(PAYLOAD) },
            tunnel = { guestTunnelProof(accountId) },
        )
    }

    private fun guestTunnelProof(accountId: String): SessionStorage.GuestTunnel? {
        val target = activeTarget ?: return null
        val profile = provenConnectionProfile?.takeIf {
            it.accountId == accountId && currentState.status == VpnStatus.CONNECTED && activeProtocol == it.protocol &&
                target.matches(it) &&
                (wireGuardAmnezia == it.amnezia || it.wireGuardRequest?.transport == WireGuardTransport.AUTO) &&
                store.readStrict(SecureStorageKeyPolicy.currentDevice(accountId)) == it.deviceId
        } ?: return null
        val identity = profile.let {
            runCatching {
                val proven = when (it.protocol) {
                    VpnProtocol.WIREGUARD -> provenWireGuardIdentity(it)
                    VpnProtocol.OPENVPN -> {
                        if (!openVpn.isConnected()) throw VpnNativeException("openvpn_connection_proof_missing")
                        openVpn.currentConnectionIdentityFingerprint(accountId, it.deviceId)
                    }
                }
                proven.takeIf { fingerprint -> fingerprint == localIdentity(it) }
            }.getOrNull()
        }
        return SessionStorage.GuestTunnel(profile, identity)
    }

    private fun endSession(cause: SessionEndCause) = sessionStorage.endSession(cause, activityRequests::revokeDisclosure) {
        cancelRecovery()
        cancelSystemStart()
        if (activeProtocol == VpnProtocol.OPENVPN) openVpn.cancelPendingConnection()
        // The end must run even if a notification fails (C2-02).
        try {
            emitState(VpnStatus.DISCONNECTING, activeProtocol, "session_ending")
            activeProtocol?.let { updateNotification(it, VpnStatus.DISCONNECTING) }
        } catch (_: Exception) { /* The termination below still runs and reports. */ }
        operationScope.launch {
            val ended = try {
                withTunnelOperation {
                    automaticRoutes.clear()
                    // If the purge fails, the separately committed tombstone still blocks restoration.
                    endResumeAtOnce()
                    sessionStorage.stopAndErase {
                        disconnectLocked().also {
                            SharedVpnHost.stopIfNotPermanent()
                            WireGuardForegroundNotifier.startProtocol(appContext, null, VpnStatus.IDLE, requiresAction = true)
                        }
                    }
                }
            } catch (error: Throwable) {
                sessionStorage.settleEnd()
                throw error
            }
            sessionStorage.settleEnd(ended) { settled ->
                resume.ended(settled.sessionCleared, settled.storageError)
                emitState(if (settled.tunnelStopped) VpnStatus.IDLE else VpnStatus.ERROR,
                    activeProtocol, settled.stopError ?: settled.storageError)
            }
        }
    }

    /** Only an actual attempt needs to select the candidates for the current network's IPv6 route. */
    private fun stealthPlanFor(request: WireGuardRequest): StealthPlan? =
        deviceProfiles.stealthEntriesFor(request)?.let { StealthPlan(it, physicalNetworks.hasIpv6Route(), physicalNetworks::present) }

    /**
     * The network a system start waits for: validated, as always, unless the profile may go through
     * the stealth engine, where a network present is enough (furtif contract §0): Android's
     * validation probe may never get through where that engine is needed.
     */
    private fun restoreHasNetwork(profile: QuickTileProfile): Boolean =
        if (profile.wireGuardRequest?.let(::stealthPossible) == true) physicalNetworks.present() else openVpn.hasUsableNetwork()

    /** Whether a connection of [request] may go through the stealth engine; never throws. */
    private fun stealthPossible(request: WireGuardRequest): Boolean = when (request.transport) {
        WireGuardTransport.DIRECT -> false
        WireGuardTransport.STEALTH -> true
        WireGuardTransport.AUTO -> try { deviceProfiles.stealthEntriesFor(request) != null } catch (_: Exception) { false }
    }

    private fun networkReachability() = physicalNetworks.reachability()

    // Each caller shows the refusal itself, or stays silent.
    private fun ensureVpnAuthorized() {
        if (!vpnDisclosureAccepted()) throw VpnNativeException("vpn_disclosure_required")
        if (prepareVpnService() != null) throw VpnNativeException("vpn_permission_required")
    }

    /** Only for an explicit user action: prepare revokes another app's VPN. */
    private fun prepareVpnService(): Intent? = VpnService.prepare(appContext).also { intent ->
        val missing = intent != null
        if (vpnPermissionMissing != missing) {
            vpnPermissionMissing = missing
            // The active tile reads this flag (A09-services-01; final reaudit B15).
            VpnQuickTileService.requestUpdate(appContext)
        }
    }

    private fun ensureNoCrossAccountTunnel(accountId: String) {
        val existingAccount = activeTarget?.accountId
        if (activeProtocol != null && existingAccount != null && existingAccount != accountId) {
            throw VpnNativeException("tunnel_active_for_another_account")
        }
        // A same-account marker may represent a stop that completed just after
        // the caller's bounded wait. The connect paths reconcile it before
        // starting another tunnel. Only a different account is rejected here.
    }

    /** WireGuard's down callback can outlive both its session and its tunnel. */
    private suspend fun tunnelEndedUnexpectedly(ticket: Long, instance: Long) = withTunnelOperation {
        val protocol = VpnProtocol.WIREGUARD
        val cause = "tunnel_disconnected"
        if (!sessionLifecycle.isCurrent(ticket) || instance != tunnelInstanceEpoch.get() ||
            activeProtocol != protocol || wireGuard.isConnected()) return@withTunnelOperation
        androidVpn.ending()
        if (stopMadeInSettings()) {
            endStopMadeInSettings(protocol, cause)
            return@withTunnelOperation
        }
        // Said first: the storage, then the engine, may take seconds to answer.
        emitState(VpnStatus.ERROR, protocol, cause, amnezia = wireGuardAmnezia)
        WireGuardForegroundNotifier.update(appContext, VpnStatus.ERROR)
        blockResume(cause)
        // The down callback does not prove that the engine released its descriptor.
        val amnezia = wireGuardAmnezia
        val stealth = wireGuardStealth
        if (!stopWireGuardLocked()) {
            showUnconfirmedStopLocked(protocol)
            return@withTunnelOperation
        }
        emitState(VpnStatus.ERROR, protocol, cause, amnezia = amnezia, stealth = stealth)
        WireGuardForegroundNotifier.startProtocol(appContext, protocol, VpnStatus.ERROR,
            requiresAction = trafficUnprotected(), amnezia = amnezia, stealth = stealth)
    }

    // Check at receipt and again under recoveryLock. A queued failure can outlive its engine.
    private fun acceptsOpenVpnFailure(generation: Long): Boolean =
        generation == openVpn.sessionGeneration && activeProtocol == VpnProtocol.OPENVPN &&
            (!openVpnTransition || currentState.status == VpnStatus.CONNECTED)

    private fun observeOpenVpnStates() = observerScope.launch {
        openVpn.observeStates().collect { event ->
            // Startup requires native proof. The command that asked Core to stop owns its failure,
            // even after a timeout. Recover only interruptions of a session.
            if (!event.afterStopRequest && acceptsOpenVpnFailure(event.generation) &&
                event.state.toVpnStatus() == VpnStatus.ERROR) {
                handleOpenVpnFailure(event.generation, event.state.messageCode() ?: "openvpn_connection_failed")
            }
        }
    }

    /** [connecting]: withdrawn for a connection, which can still be refused (settleWithdrawnRecovery). */
    private fun cancelRecovery(connecting: Boolean = false): Unit = synchronized(recoveryLock) {
        if (!connecting) recovery = recovery?.copy(resumeOnRefusal = false)
        recoveryPolicy.cancel()
        recovery?.job?.cancel()
    }

    private fun beginExplicitConnection() {
        admitExplicitCommand()
        synchronized(recoveryLock) {
            // Invalidate the old request before cancellation can run its completion.
            recoveryPolicy.newRequest()
            recovery?.job?.cancel()
        }
    }

    // Under recoveryLock so a command's cancelRecovery() cannot slip between the mark and the
    // interruption and turn this loss into openvpn_recovery_exhausted.
    private fun signalOpenVpnNetworkLoss() = synchronized(recoveryLock) {
        if (activeProtocol != VpnProtocol.OPENVPN || currentState.status != VpnStatus.CONNECTED) return@synchronized
        // Marked before the interruption so the collector and the 1 Hz poll both see it;
        // refused after cancelRecovery() (provenGeneration = 0): the pending command owns the tunnel.
        if (!recoveryPolicy.networkLost(openVpn.sessionGeneration)) return@synchronized
        Log.i(LOG_TAG, "OpenVPN physical network lost") // Fixed text, no identifiers: the device proof of this path.
        openVpn.networkLost()
    }

    private fun markOpenVpnStart() {
        physicalNetworks.trackSocket(identifyCarrier = false)
        openVpnIdentityUse.incrementAndGet()
    }

    private fun openVpnSocketOpening() = physicalNetworks.trackSocket(identifyCarrier = physicalCallbackRegistered)

    /**
     * One stop or start of the OpenVPN engine, under the tunnel mutex: what Core reports
     * meanwhile is not a failure of a proven session (see handleOpenVpnFailure).
     */
    private inline fun <T> inOpenVpnTransition(block: () -> T): T {
        openVpnTransition = true
        try {
            return block()
        } finally {
            openVpnTransition = false
        }
    }

    /**
     * A failure the recovery can repair: a lost transport, a storage or a Keystore that could not answer Core
     * for a moment, or the refusal of a certificate that is due (it ended under a tunnel that stayed
     * connected, or Android lost its key), which the restart renews. Any other one is final.
     */
    private fun recoverableOpenVpnFailure(code: String): Boolean =
        code == "openvpn_reconnect_required" || code == "secure_storage_read_failed" ||
            (code == "openvpn_external_pki_failed" || certificateRefusedByServer(code)) && openVpn.sessionCertificateDue()

    /**
     * What [error] is to the next try of a recovery or a restore when a start connected on a certificate that is
     * due, then was refused before its proof: an interruption, as under a proven tunnel, since that try renews.
     * Null: any other error.
     */
    private fun interruptedBeforeProof(error: Throwable): VpnNativeException? = (error as? VpnNativeException)?.code
        ?.takeIf { !startFailureIsTransient(it) && recoverableOpenVpnFailure(it) }
        ?.let { VpnNativeException("openvpn_reconnect_required", error) }

    private fun handleOpenVpnFailure(generation: Long, code: String) = synchronized(recoveryLock) {
        if (!sessionLifecycle.isCurrent(activeSessionEpoch)) return@synchronized
        if (generation == handledFailureGeneration || !acceptsOpenVpnFailure(generation)) return@synchronized
        // Explicit starts, recoveries and restores own their failures until they prove a session.
        val starting = currentState.status == VpnStatus.CONNECTING || recovery?.job?.isActive == true ||
            systemStartInFlight && tunnelInstanceEpoch.get() == systemRestoreInstance
        if (starting && !recoveryPolicy.isProven(generation)) return@synchronized
        if (code == "tun_permission_revoked" && stopMadeInSettings()) return@synchronized
        handledFailureGeneration = generation
        val request = recoveryPolicy.currentRequest()
        val reconnect = recoverableOpenVpnFailure(code)
        // Without the physical callback, Core can notice a lost network before the next look:
        // a network that vanished since then makes this the network change onLost would mark.
        // Any other interruption keeps the single retry, as with the callback.
        if (reconnect && !physicalCallbackRegistered && physicalNetworks.legacyLoss()) recoveryPolicy.networkLost(generation)
        val action = recoveryPolicy.interruption(generation, reconnect)
        Log.i(LOG_TAG, action.trace ?: "OpenVPN recovery: none left after $code")
        val target = RecoveryTarget(request, generation, activeTarget ?: return@synchronized, action)
        // Sample the session length before clearing its start. A recovery resumed after a refused
        // connection uses the usual settling delay, even if the original interruption was repeated.
        val firstPause = if (action == RecoveryAction.REPEATED)
            OpenVpnRecoveryAttempt.repeatedPause(connectionStart?.ageMillis()) else null
        connectionStart = null
        recoveryIssue = null
        val failure = if (code == "openvpn_reconnect_required") "openvpn_recovery_exhausted" else code
        startOpenVpnRecovery(target, failure, firstPause)
    }

    private fun showOpenVpnRecovery(replacing: VpnState? = null) {
        emitState(VpnStatus.CONNECTING, VpnProtocol.OPENVPN, OPENVPN_RECONNECTING, replacing = replacing) ?: return
        OpenVpnService.update(appContext, VpnStatus.CONNECTING, reconnecting = true)
    }

    /** Under recoveryLock. A job withdrawn before it ran never runs: its completion settles it all the same. */
    private fun startOpenVpnRecovery(target: RecoveryTarget, failure: String, firstPause: Long? = null) {
        if (target.action == RecoveryAction.STOP) {
            emitState(VpnStatus.ERROR, VpnProtocol.OPENVPN, failure)
            OpenVpnService.update(appContext, VpnStatus.ERROR)
        } else showOpenVpnRecovery()
        val job = operationScope.launch(start = CoroutineStart.LAZY) { recoverOpenVpn(target, failure, firstPause) }
        recovery = RecoveryRun(target, job)
        job.invokeOnCompletion {
            synchronized(recoveryLock) {
                val run = recovery?.takeIf { it.job === job } ?: return@invokeOnCompletion
                recovery = if (recoveryPolicy.isCurrent(target.request)) null else run.copy(job = null)
            }
            settleWithdrawnRecovery()
        }
        job.start()
    }

    private fun isRecoveryCurrent(target: RecoveryTarget): Boolean =
        sessionLifecycle.isCurrent(activeSessionEpoch) && recoveryPolicy.isCurrent(target.request) &&
            activeProtocol == VpnProtocol.OPENVPN && activeTarget === target.tunnel

    // A restart can replace the TUN and fail to keep its duplicate, or keep failing for a reason
    // worth telling. Tell an attached app before the next network wait, even when the recovery
    // status did not change.
    private fun refreshOpenVpnRecovery() {
        val shown = currentState
        if (shown.isOpenVpnRecovery && (shown.openVpnInterfaceHeld != OpenVpnService.holdsInterface() ||
                shown.recoveryIssue != recoveryIssue)) {
            showOpenVpnRecovery(replacing = shown)
        }
    }

    /** Under the tunnel mutex: throws unless the resume record, the session and the identity are still those of [target]. */
    private fun admitOpenVpnRecovery(target: RecoveryTarget) {
        val saved = resumeRegistry.snapshot() ?: throw VpnNativeException("system_vpn_resume_unavailable")
        val savedProfile = saved.profile
        if (!target.tunnel.matches(savedProfile)) {
            throw VpnNativeException("openvpn_recovery_exhausted")
        }
        val session = localSession(savedProfile)
        // The identity this recovery renewed stands for the one it replaced, which the record names.
        val identity = localIdentity(savedProfile).let {
            if (target.renewed?.named(it) != null) saved.identityFingerprint else it
        }
        // Only the failure retry spends the budget; a network change or a repeated
        // interruption needs the same admission without it.
        val admitted = if (target.action != RecoveryAction.SINGLE_RETRY) {
            resumeRegistry.admitNetworkRecovery(session, identity)
        } else try {
            resumeRegistry.consumeRecovery(session, identity)
        } catch (error: Exception) {
            // A full device refuses the write alone. It only tells a later process that the retry is
            // spent, which this one has noted already (OpenVpnRecoveryPolicy.claim).
            if (error.transientStorageCode() != "secure_storage_write_failed") throw error
            resumeRegistry.admitNetworkRecovery(session, identity)
        }
        if (admitted == null) throw VpnNativeException("openvpn_recovery_exhausted")
    }

    private suspend fun recoverOpenVpn(target: RecoveryTarget, failureCode: String, firstPause: Long?) {
        val tunnel = target.tunnel
        val current = { isRecoveryCurrent(target) }
        val retry = target.action != RecoveryAction.STOP
        val storage = LastingStorageFailure()
        // Retry a refused write before starting Core. A successful admission spends the budget only once.
        var needsAdmission = retry
        fun admitIfNeeded() {
            if (!needsAdmission) return
            admitOpenVpnRecovery(target)
            needsAdmission = false
        }

        // A stop or a failed restart may release the last copy of the interface. Check before
        // yielding the mutex so the next operation cannot mistake Android's false for an answer.
        fun refreshInterface() {
            if (!OpenVpnService.holdsInterface()) androidVpn.ending()
            if (retry && current()) refreshOpenVpnRecovery()
        }

        suspend fun stopOld() = withTunnelOperation {
            if (!current() || openVpn.sessionGeneration != target.generation) return@withTunnelOperation false
            inOpenVpnTransition {
                // Core closes its descriptor during the stop. Without a retained copy,
                // invalidate the VPN before the call. A copy can also be lost during it.
                if (!OpenVpnService.holdsInterface()) androidVpn.ending()
                stopRecoveryCoreLocked()
                refreshInterface()
                // A new TLS/profile failure delivered during shutdown takes precedence.
                // A recovery resumed after a refused replacement may have seen this failure already.
                val nativeFailure = openVpn.sessionFailure
                if (nativeFailure != null && nativeFailure != target.survived &&
                    !recoverableOpenVpnFailure(nativeFailure) && !startFailureIsTransient(nativeFailure)) {
                    throw VpnNativeException(nativeFailure)
                }
                true
            }
        }

        suspend fun restartLocal(): Unit = withTunnelOperation {
            if (!current()) return@withTunnelOperation
            inOpenVpnTransition {
                try {
                    admitIfNeeded()
                    ensureVpnAuthorized()
                    val certificate = openVpn.certificateStatus(tunnel.accountId, tunnel.deviceId)
                    if (!certificate.renewalDue) {
                        OpenVpnRecoveryAttempt.profileFailure(certificate.status, certificate.renewalPending)
                            ?.let { throw VpnNativeException(it) }
                    }
                    OpenVpnService.start(appContext, reconnecting = true)
                    if (!OpenVpnService.awaitReady(VPN_SERVICE_START_TIMEOUT_MS)) {
                        throw VpnNativeException("openvpn_service_start_failed")
                    }
                    markOpenVpnStart()
                    val start = openVpnRenewal.start(openVpn, tunnel, activeSessionEpoch, certificate, mayRetry = true,
                        previous = target.renewed, activating = { target.renewed = it }, isCurrent = current)
                    if (!start.result.isConnected() || !openVpn.isConnected()) {
                        throw VpnNativeException(openVpn.sessionFailure ?: start.result.messageCode())
                    }
                    if (!current()) {
                        androidVpn.ending()
                        if (!finishEngineStopLocked(VpnProtocol.OPENVPN, openVpn.disconnect())) {
                            throw VpnNativeException("openvpn_stop_timeout")
                        }
                        return@withTunnelOperation
                    }
                    // An earlier attempt may have renewed the identity, unless storage kept the former one.
                    val network = start.renewedNetwork ?: target.renewed?.named(
                        openVpn.existingIdentityFingerprint(tunnel.accountId, tunnel.deviceId))?.network
                    if (network == null) publishOpenVpnConnection()
                    else publishOpenVpnConnection(tunnel.openVpnProfile(network),
                        renewedRecoveryConsumed = resumeRegistry.snapshot()?.recoveryConsumed ?: true)
                    Log.i(LOG_TAG, "OpenVPN recovery: connected")
                } catch (failure: Throwable) {
                    // A late duplicate from Core must not start another recovery.
                    synchronized(recoveryLock) { handledFailureGeneration = openVpn.sessionGeneration }
                    refreshInterface()
                    // A connected but unproven engine must not outlive this failed try.
                    val interrupted = interruptedBeforeProof(failure)
                    if (interrupted != null || failure.isTransientStorageFailure() && openVpn.isConnected()) {
                        stopRecoveryCoreLocked()
                    }
                    throw interrupted ?: failure
                }
            }
        }

        try {
            withTunnelOperation {
                if (!current()) throw CancellationException()
                if (!retry) blockResume(failureCode)
                else try {
                    admitIfNeeded()
                } catch (error: Exception) {
                    if (!error.isTransientStorageFailure()) throw error
                    Log.i(LOG_TAG, "OpenVPN recovery: admission failed with ${messageCode(error, "openvpn_recovery_failed")}, trying again")
                }
            }
            // After a storage refusal the next try waits no longer than its pause.
            var refused = needsAdmission
            OpenVpnRecoveryAttempt().run(
                retry = retry,
                failure = failureCode,
                isCurrent = current,
                stopOld = ::stopOld,
                // No timeout: the retained TUN stays until a network returns or a command ends it.
                awaitNetwork = { physicalNetworkSignal.awaitNetwork(current) { openVpn.hasUsableNetwork() } },
                pause = { pauseReconnection(tunnel.accountId, tunnel.deviceId, it) },
                firstPause = firstPause,
                onTransientFailure = { code ->
                    Log.i(LOG_TAG, "OpenVPN recovery: restart failed with $code, trying again")
                    target.survived = openVpn.sessionFailure
                    refused = code in STORAGE_REFUSAL_CODES
                    if (current()) {
                        recoveryIssue = storage.after(code)
                        refreshOpenVpnRecovery()
                    }
                },
                networkChanges = { physicalNetworkSignal.changeCount },
                retryAfterMillis = { openVpnRenewal.retryAfterMillis(tunnel.accountId, tunnel.deviceId, it) },
                restartLocal = { StoragePatience.afterRefusal(refused, ::restartLocal) },
            )
        } catch (_: CancellationException) {
            // The replacing command owns cleanup. A restart in progress checks before releasing the mutex.
            Log.i(LOG_TAG, "OpenVPN recovery: superseded")
        } catch (error: Exception) {
            val finalFailure = messageCode(error, "openvpn_recovery_failed")
            Log.i(LOG_TAG, "OpenVPN recovery: failed with $finalFailure")
            withContext(NonCancellable) {
                withTunnelOperation { if (current()) endOpenVpnRecoveryLocked(finalFailure) }
            }
        }
    }

    /** Stop only Core. Keep the service, its TUN copy and the active marker for another try. */
    private suspend fun stopRecoveryCoreLocked() {
        if (openVpn.disconnect()) return
        androidVpn.ending()
        throw VpnNativeException("openvpn_stop_timeout")
    }

    /** Under the tunnel mutex: a recovery that cannot go on stops the engine, releases the TUN and says so. */
    private suspend fun endOpenVpnRecoveryLocked(failure: String, block: Boolean = true) = inOpenVpnTransition {
        androidVpn.ending()
        val code = if (tryStopOpenVpnLocked()) failure else {
            OpenVpnService.update(appContext, VpnStatus.ERROR)
            "openvpn_stop_timeout"
        }
        // A record the storage refuses to block says so itself (resume_error): the state keeps the cause.
        if (block) blockResume(code)
        emitState(VpnStatus.ERROR, VpnProtocol.OPENVPN, code)
        WireGuardForegroundNotifier.startProtocol(appContext, VpnProtocol.OPENVPN, VpnStatus.ERROR,
            requiresAction = trafficUnprotectedAfter(code))
    }

    /**
     * After a recovery was withdrawn, even before it ran. The retained TUN must never hold
     * the traffic with nothing left to reconnect it. The command that withdrew the recovery answers
     * first; if it neither stopped nor replaced the tunnel (its stop failed before it began, another
     * device or session was stored), that tunnel ends and says so. When only connections withdrew it,
     * refused before they stopped it, the tunnel keeps its recovery as it keeps its resume record.
     */
    private fun settleWithdrawnRecovery() {
        // Both completion and last release check after publishing their side. Either can win.
        val pending = recovery ?: return
        if (pending.job != null || processRestartHolds.get() != 0) return
        operationScope.launch { withTunnelOperation { settleWithdrawnRecoveryLocked(pending.target) } }
    }

    private suspend fun settleWithdrawnRecoveryLocked(target: RecoveryTarget) {
        val shown = currentState
        // Another tunnel connected since reports its own failures, even one not handled yet.
        val interrupted = activeProtocol == VpnProtocol.OPENVPN && activeTarget === target.tunnel &&
            !openVpn.isConnected() && shown.messageCode != "openvpn_stop_timeout"
        // A restart withdrawn as it connected stopped its engine itself: the state shown is all that is left.
        val onlyShown = activeProtocol == null && shown.isOpenVpnRecovery
        // Under recoveryLock: a command counts itself, then withdraws the recovery there. One received
        // from here on withdraws the recovery started below.
        synchronized(recoveryLock) {
            // Claim once. A late completion can neither replace nor withdraw a newer recovery.
            val withdrawn = recovery ?: return
            if (withdrawn.target !== target || processRestartHolds.get() != 0) return
            recovery = null
            if (hostLossInFlight.get() != NO_HOST_LOSS || !sessionLifecycle.isCurrent(activeSessionEpoch) ||
                !(interrupted || onlyShown)) return
            if (interrupted && withdrawn.resumeOnRefusal) {
                Log.i(LOG_TAG, "OpenVPN recovery: connection refused, going on")
                // The failure retry counts as spent: a later interruption is still recovered, as a repeated one.
                startOpenVpnRecovery(target.copy(request = recoveryPolicy.newRequest(recoveryConsumed = true),
                    generation = openVpn.sessionGeneration, action = RecoveryAction.REPEATED),
                    failure = "openvpn_recovery_exhausted")
                return
            }
        }
        Log.i(LOG_TAG, "OpenVPN recovery: abandoned")
        // An error the withdrawing command has shown (the tile) stays the one shown. That command
        // invalidated the resume record, unless it failed there: the record is then blocked.
        endOpenVpnRecoveryLocked(shown.messageCode.takeIf { shown.status == VpnStatus.ERROR } ?: "openvpn_recovery_exhausted",
            block = resume.current.state != ResumeState.UNAVAILABLE)
    }

    private fun trafficUnprotected(): Boolean = activeProtocol == null && !androidVpn.lockdownBlocksTraffic()

    /** After an error [code]: as [trafficUnprotected], unless an unconfirmed stop may still hold the TUN. */
    private fun trafficUnprotectedAfter(code: String?): Boolean =
        code != "wireguard_stop_timeout" && code != "openvpn_stop_timeout" && trafficUnprotected()

    /**
     * Under the tunnel mutex: writes the durable record of a tunnel just proven, then [publish]es it.
     * No lock the main thread takes is held while it writes, so a stop, a sign-out, the loss of the VPN
     * host or of the engine's session may come meanwhile. [publish] then refuses, and the record goes
     * back to what it was: a tunnel never shown as connected arms no restart.
     */
    private inline fun publishProvenTunnel(profile: QuickTileProfile, ticket: Long, restoring: Boolean,
        sessionPayload: String?, renewedRecoveryConsumed: Boolean? = null, replacePrimary: Boolean = false,
        tileStart: TileStart? = null, publish: () -> Unit) {
        // Any other connection ended the record before its engine started: nothing to go back to.
        val before = if (restoring || renewedRecoveryConsumed != null) resumeRegistry.snapshot() else null
        val shown = resume.current
        sessionLifecycle.current(ticket) {
            tileStart?.commitProof()
            recordProvenConnection(profile, restoring, sessionPayload, renewedRecoveryConsumed, replacePrimary)
        }
        try {
            publish()
        } catch (error: Throwable) {
            // Not written back: what ends this connection blocks or ends the record, and says so. The next
            // try of a restore reserves it again first (reserveAgain).
            runCatching {
                if (before == null) invalidateResumeRecord()
                else {
                    resumeRegistry.putBack(before)
                    resume.restore(shown)
                }
            }
            throw error
        }
    }

    private fun requireOpenVpnProof(publish: () -> Unit) {
        if (openVpn.confirmConnected(publish)) return
        val failure = openVpn.sessionFailure ?: "openvpn_connection_proof_missing"
        handleOpenVpnFailure(openVpn.sessionGeneration, failure)
        throw VpnNativeException(failure)
    }

    private fun showOpenVpnConnected() = requireOpenVpnProof {
        sessionLifecycle.publish(activeSessionEpoch) {
            recoveryPolicy.connected(openVpn.sessionGeneration)
            connectionStart = ConnectionStart()
            emitState(VpnStatus.CONNECTED, VpnProtocol.OPENVPN, null)
            OpenVpnService.update(appContext, VpnStatus.CONNECTED)
        }
    }

    private fun publishOpenVpnConnection(profile: QuickTileProfile? = null, restoring: Boolean = false, sessionPayload: String? = null,
        renewedRecoveryConsumed: Boolean? = null, tileStart: TileStart? = null) {
        sessionLifecycle.check(activeSessionEpoch)
        // Written outside the engine's callback lock. The main thread takes that lock when Android destroys
        // the VPN host, and a lost network is reported under the lock every stop takes, waiting for it too.
        if (profile == null) showOpenVpnConnected()
        else {
            // Proven before anything is written, then again to be shown.
            requireOpenVpnProof { }
            try {
                publishProvenTunnel(profile, activeSessionEpoch, restoring, sessionPayload, renewedRecoveryConsumed, tileStart = tileStart) {
                    showOpenVpnConnected()
                }
            } catch (error: VpnNativeException) {
                // Lost while the record was prepared: what ended the session says whether to try again.
                throw if (error.code == "openvpn_connection_proof_missing") VpnNativeException(openVpn.sessionFailure ?: error.code, error)
                else error
            }
        }
        if (physicalNetworks.lostWhileConnecting()) signalOpenVpnNetworkLoss()
    }

    /**
     * [replacing]: publish only while that state is still the current one. [restore]: a system start
     * publishes its own state without a tunnel of this app (RestoreView.SHOWN).
     */
    private fun emitState(status: VpnStatus, protocol: VpnProtocol?, messageCode: String?, replacing: VpnState? = null,
        restore: Boolean = false, amnezia: Boolean = replacing?.amnezia ?: wireGuardAmnezia,
        stealth: Boolean = replacing?.stealth ?: (activeProtocol == protocol && wireGuardStealth)): VpnState? {
        // Return this exact publication. A callback can have replaced it before we return.
        fun publish() = publishState(status, protocol, messageCode, replacing, restore, amnezia, stealth)
        return if (status == VpnStatus.CONNECTED) sessionLifecycle.publishIfCurrent(activeSessionEpoch, ::publish)
            else publish()
    }

    private fun publishState(status: VpnStatus, protocol: VpnProtocol?, messageCode: String?, replacing: VpnState?,
        restore: Boolean, amnezia: Boolean, stealth: Boolean): VpnState? {
        val previous = replacing ?: currentState
        // Android has established this tunnel's VPN once it is CONNECTED: its answers stand from here.
        // Never by a republication ([replacing]): the CONNECTED it annotates marked it already, and
        // a stop begun since that state was read (off the tunnel mutex, the main thread's refusal of
        // notifications) would find its VPN established again, whatever becomes of that publication.
        if (replacing == null && status == VpnStatus.CONNECTED && protocol != null && activeProtocol == protocol) {
            androidVpn.established(tunnelInstanceEpoch.get())
        }
        // Its flags are read as this state's own: a system start's state without a tunnel, or not.
        val view = previous.nextRestoreView(status, restore, systemStartInFlight)
        val restoreShown = view == RestoreView.SHOWN
        val active = activeProtocol == protocol
        val connected = status == VpnStatus.CONNECTED
        val counters = previous.takeIf { connected && active && protocol != null &&
            it.status == VpnStatus.CONNECTED && it.protocol == protocol && it.amnezia == amnezia }
        val exclusions = tunnelExclusions.takeIf { connected && active }
            ?.let { if (protocol == VpnProtocol.OPENVPN) it.asEstablished(OpenVpnService.establishedExclusions()) else it }
        val target = activeTarget.takeIf { active }
        // A foreground notification can fail just after CONNECTED. Its cleanup has already
        // cleared the engine by the time the command publishes ERROR. Keep the proven path.
        val interrupted = previous.takeIf {
            status == VpnStatus.ERROR && activeProtocol == null && protocol == VpnProtocol.WIREGUARD &&
                it.status == VpnStatus.CONNECTED && it.protocol == protocol
        }
        val state = VpnState(
            restoreView = view,
            systemProtection = systemProtectionSnapshot(restoreShown = restoreShown),
            sessionTermination = sessionLifecycle.termination,
            openVpnRevocation = revocationState,
            status = status,
            protocol = protocol,
            messageCode = messageCode,
            connectedAtMillis = connectionStart?.wallMillis.takeIf { active },
            locationId = target?.locationId,
            locationName = target?.locationName,
            receivedBytes = counters?.receivedBytes,
            sentBytes = counters?.sentBytes,
            latestHandshakeMillis = counters?.latestHandshakeMillis,
            retryAtMillis = openVpnRenewal.retryAtMillis(messageCode),
            openVpnInterfaceHeld = if (messageCode == OPENVPN_RECONNECTING) OpenVpnService.holdsInterface() else null,
            recoveryIssue = recoveryIssue.takeIf { messageCode == OPENVPN_RECONNECTING || messageCode == "system_vpn_restoring" },
            excludedApps = exclusions?.applied,
            skippedExclusions = exclusions?.skipped.orEmpty(),
            hostWithoutTunnel = status == VpnStatus.ERROR && hostStopOffered(restoreShown),
            amnezia = interrupted?.amnezia ?: (protocol == VpnProtocol.WIREGUARD && amnezia),
            stealth = interrupted?.stealth ?: (protocol == VpnProtocol.WIREGUARD && !amnezia && stealth),
            ipFamilies = when (protocol.takeIf { connected }) {
                VpnProtocol.WIREGUARD -> wireGuardIpFamilies
                VpnProtocol.OPENVPN -> openVpn.provenNetworkFamilies
                null -> emptyList()
            },
        )
        val publication = synchronized(stateLock) {
            // A republication never lands over a state published since it read [replacing].
            if (replacing != null && currentState !== replacing) return null
            currentState = state
            publicationSequence.incrementAndGet()
        }
        if (connected) {
            androidVpn.observeAlwaysOn(state.systemProtection["always_on"] as? Boolean, observerScope,
                connected = { currentState.status == VpnStatus.CONNECTED }, changed = ::syncProcessRestart)
        }
        val epoch = sessionLifecycle.ticket()
        channels?.deliver(publication) {
            if (epoch != sessionLifecycle.ticket() || state.sessionTermination !== sessionLifecycle.termination ||
                replacing != null && currentState !== state) null
            else state.withCurrentOpenVpnHold().toChannelMap()
        }
        VpnQuickTileService.requestUpdate(appContext)
        return state
    }

    private fun VpnState.withCurrentOpenVpnHold(): VpnState =
        if (isOpenVpnRecovery) copy(openVpnInterfaceHeld = OpenVpnService.holdsInterface()) else this

    private fun VpnState.asSnapshot(protection: Map<String, Any?>) = copy(
        sessionTermination = sessionLifecycle.termination,
        openVpnRevocation = revocationState,
        systemProtection = protection,
        hostWithoutTunnel = hostWithoutTunnelNow(this),
    ).withCurrentOpenVpnHold().toChannelMap()

    // Bind the first event to the exact publication read after Android answered. Queued
    // transitions at or below it must not replay over this listener's initial state.
    private fun initialEvent(): Pair<Long, Map<String, Any?>> {
        var sequence = 0L
        val snapshot = stateSnapshot {
            synchronized(stateLock) {
                sequence = publicationSequence.get()
                currentState
            }
        }
        return sequence to snapshot
    }

    private inline fun stateSnapshot(refresh: Boolean = false, read: () -> VpnState = { currentState }): Map<String, Any?> {
        val before = currentState
        val protection = systemProtectionSnapshot(refresh, restoreShown = before.showsRestore)
        // Android may answer after another engine has already published its own flags.
        val latest = read()
        return latest.asSnapshot(if (latest === before) protection else latest.systemProtection)
    }

    /**
     * Any thread, no lock: a VPN host of this app runs (SharedVpnHost.running: the one Android started
     * for its permanent VPN, which a restore that failed for good keeps, or one an explicit connection's
     * engine started), and no tunnel of this app. Unreadable: none, so that no stop is offered for nothing.
     */
    private fun hostRunsWithoutTunnel(): Boolean =
        activeProtocol == null && runCatching { SharedVpnHost.running() }.getOrDefault(false)

    /**
     * Any thread, no lock: an ERROR says its host (VpnState.hostWithoutTunnel), one a user stop has to end.
     * On Android 10+, any host without a tunnel (hostRunsWithoutTunnel), stopped in the app. Below Android
     * 10 the app stops no host (SharedVpnHost.stopIfNotPermanent) and that stop opens Android's VPN
     * settings, which end an established VPN only: there only the ERROR of a system start's own restore
     * ([restoreShown]: the host it keeps for Android's permanent VPN, which the user manages there, E2)
     * says so, never an explicit connection's, whose host nothing there could end (review of E1-E3).
     */
    private fun hostStopOffered(restoreShown: Boolean): Boolean =
        (restoreShown || Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) && hostRunsWithoutTunnel()

    /** What a read of [shown] says now of an ERROR's host (VpnState.hostWithoutTunnel). */
    private fun hostWithoutTunnelNow(shown: VpnState): Boolean = shown.status == VpnStatus.ERROR &&
        hostStopOffered(shown.showsRestore)

    /**
     * Main thread, from SharedVpnHost's onHostDestroyed: a VPN host of this app is gone while no tunnel
     * or system start of this app ran (captureHostLoss). An ERROR published while it ran said that a user
     * stop had that host to end (host_without_tunnel): no longer true, it is published again as getState
     * now reads it, with the view of the system start it was (RestoreView), unless anything else is shown
     * by then (campaign 28/11, E2).
     */
    internal fun onVpnHostGoneWithoutTunnel() {
        operationScope.launch {
            withTunnelOperation {
                val shown = currentState
                if (!shown.hostWithoutTunnel || hostWithoutTunnelNow(shown)) return@withTunnelOperation
                emitState(shown.status, shown.protocol, shown.messageCode, replacing = shown, restore = shown.showsRestore)
            }
        }
    }

    private fun VpnState.withCurrentMetrics(statistics: TunnelStatistics?, protection: Map<String, Any?>): VpnState =
        withTunnelStatistics(statistics, timestamp = System.currentTimeMillis(), protection = protection,
            termination = sessionLifecycle.termination, revocation = revocationState)

    // Never hold stateLock while reading Android, sampling an engine or encoding the answer.
    private fun publishMetrics(snapshot: VpnState, statistics: TunnelStatistics?, protection: Map<String, Any?>) =
        synchronized(stateLock) {
            if (currentState === snapshot && (snapshot.status == VpnStatus.CONNECTED || snapshot.isWireGuardRecovery)) {
                currentState = snapshot.withCurrentMetrics(statistics, protection)
            }
            currentState
        }.toChannelMap()

    // While live, the target already names the account and device. A marker that cannot be read, for now or for
    // good, keeps the last one known and never hides the state: isRevocationBlocked refuses OpenVPN by itself.
    private suspend fun refreshRevocation(live: Boolean) {
        try {
            val target = activeTarget
            val account = if (live) target?.accountId else store.readSlot(SecureStorageKeyPolicy.activeUser())
            val device = if (live) target?.deviceId else account?.let { store.readSlot(SecureStorageKeyPolicy.currentDevice(it)) }
            revocationState = if (account != null && device != null) openVpn.pendingRevocation(account, device) else null
        } catch (error: Exception) {
            if (error is CancellationException) throw error
        }
    }

    // During a long handshake return the last publication. Only idle reads refresh the durable resume record.
    private suspend fun stateSnapshotWithMetrics(): Map<String, Any?> = withTunnelOperationOr(held = { stateSnapshot() }) {
        val protocol = activeProtocol
        val status = currentState.status
        refreshRevocation(protocol != null && (status == VpnStatus.CONNECTED || status == VpnStatus.CONNECTING))
        val before = currentState
        val tracking = wireGuardRecoveryIsCurrent()
        val statistics = when {
            tracking -> refreshWireGuardRecoveryLocked(sample = true).also { startWireGuardRecoveryObserverLocked() }
            protocol == null || before.status != VpnStatus.CONNECTED ->
                return@withTunnelOperationOr stateSnapshot(refresh = protocol == null)
            protocol == VpnProtocol.OPENVPN && !openVpn.isConnected() -> {
                handleOpenVpnFailure(openVpn.sessionGeneration, openVpn.sessionFailure ?: "tunnel_disconnected")
                return@withTunnelOperationOr stateSnapshot()
            }
            else -> try {
                if (protocol == VpnProtocol.WIREGUARD) wireGuard.statistics() else openVpn.statistics()
            } catch (_: Exception) { null }
        }
        // Only a recovery sample can publish its own transition. Its publication already read the flags.
        // Otherwise pin the state before asking Android so a later publication wins over a slow answer.
        val sampled = if (tracking) currentState else before
        val protection = if (sampled === before) systemProtectionSnapshot() else sampled.systemProtection
        publishMetrics(sampled, statistics, protection)
    }

    private fun setActiveMetadata(
        accountId: String,
        deviceId: String,
        locationId: String,
        locationName: String,
        amnezia: Boolean = false,
        restoreEpoch: Long? = null,
    ): TunnelTarget {
        synchronized(systemStartLock) {
            if (restoreEpoch != null) checkRequest(restoreEpoch)
            val instance = tunnelInstanceEpoch.incrementAndGet()
            if (restoreEpoch != null) systemRestoreInstance = instance
        }
        val target = TunnelTarget(accountId, deviceId, locationId, locationName)
        activeTarget = target
        connectionStart = null
        wireGuardStage = if (amnezia) AutomaticStage.AMNEZIAWG else AutomaticStage.WIREGUARD
        initialConnection = null
        tunnelRound = null
        return target
    }

    private fun beginTunnelExclusions(startedByAndroid: Boolean, before: List<String>?): List<String> =
        preferences.beginTunnelExclusions(startedByAndroid, before) { tunnelExclusions = it }

    private fun clearActiveMetadata() {
        stopWireGuardRecoveryLocked()
        tunnelRound = null
        wireGuardStage = AutomaticStage.WIREGUARD
        tunnelExclusions = null
        provenConnectionProfile = null
        activeTarget = null
        connectionStart = null
    }

    private fun currentActivity(): Activity? = channels?.activity

    private fun requestReview(call: MethodCall, result: MethodChannel.Result) {
        val host = currentActivity()
        val visit = reviewVisit
        if (host == null || visit == null) {
            result.success(false)
            return
        }
        fun active() = reviewVisit === visit
        fun onScreen() = active() && currentActivity() === host && !host.isFinishing && !host.isDestroyed
        launchResult(result) {
            val args = call.arguments?.let { call.requireMap() }
            val reservation = args?.takeIf { "reservation" in it }?.requiredString("reservation")
            // Preparation alone cannot display a card. Do not write anything if
            // Play declines it or if the original activity has already left.
            val start = withContext(Dispatchers.Main) {
                if (!onScreen()) return@withContext null
                InAppReviewLauncher.prepare(host)?.takeIf { onScreen() }
            } ?: return@launchResult false
            preferences.reviews.launch(reservation, ::active) {
                withContext(Dispatchers.Main) { if (onScreen()) start() else null }
            }
        }
    }

    private fun launchResult(
        result: MethodChannel.Result,
        renewal: Boolean = false,
        block: BridgeOperation,
    ): Job = operationScope.launch {
        val value = try {
            block.run()
        } catch (error: Throwable) {
            val refused = if (renewal) error as? SessionRenewalException else null
            val code = refused?.code ?: messageCode(error, "native_operation_failed")
            val details = refused?.retryAfterSeconds?.let { mapOf("retry_after_seconds" to it) }
            withContext(Dispatchers.Main) { result.error(code, code, details) }
            return@launch
        }
        // A channel that rejects delivery must never receive a second reply for the same call.
        withContext(Dispatchers.Main) { result.success(value) }
    }

    private inline fun launchVoidResult(result: MethodChannel.Result, crossinline block: suspend () -> Unit): Job =
        launchResult(result, block = writeOperation { block() })

    private fun launchTunnelResult(result: MethodChannel.Result, ticket: Long, epoch: Long,
        protocol: VpnProtocol, timing: NativeConnectionTiming.TraceContext?, amnezia: Boolean = false,
        block: suspend () -> Any?) {
        val queued = NativeConnectionTiming.begin(timing, "rpc_execution_queue")
        launchVoidResult(result) {
            queued?.end()
            val before = currentState
            try {
                NativeConnectionTiming.spanSuspend(timing, "rpc_execution") { block() }
            }
            catch (error: Throwable) {
                if (commandCurrent(ticket, epoch)) {
                    // An explicit connection, not a system restore: an unclassified failure is
                    // published with the code its own result carries.
                    val failure = messageCode(error, "native_operation_failed")
                    // The last failed attempt already identified the actual engine (possibly AWG
                    // for an automatic request). Do not publish a second, conflicting terminal event.
                    val terminal = currentState.takeIf {
                        it !== before && it.protocol == protocol && it.status == VpnStatus.ERROR && it.messageCode == failure
                    }
                    val showAmnezia = terminal?.amnezia ?: if (activeProtocol == null) amnezia else wireGuardAmnezia
                    val published = terminal ?: emitState(VpnStatus.ERROR, activeProtocol ?: protocol, failure, amnezia = showAmnezia)
                    WireGuardForegroundNotifier.startProtocol(appContext, activeProtocol ?: protocol,
                        VpnStatus.ERROR, requiresAction = trafficUnprotectedAfter(failure), amnezia = published?.amnezia ?: showAmnezia,
                        stealth = published?.stealth == true)
                }
                throw error
            }
        }.invokeOnCompletion { queued?.end() }
    }

    private suspend fun <T> withTunnelOperation(timing: NativeConnectionTiming.TraceContext? = null, block: suspend () -> T): T {
        val waiting = NativeConnectionTiming.begin(timing, "tunnel_mutex_wait")
        return try {
            tunnelOperationMutex.withLock {
                waiting?.end()
                try { NativeConnectionTiming.spanSuspend(timing, "tunnel_mutex_execution") { block() } }
                finally { closeTunnelHold() }
            }
        } catch (error: Throwable) {
            waiting?.error()
            throw error
        }
    }

    /** Startup reads can fall back to a snapshot while a handshake holds the tunnel mutex. */
    private suspend fun <T> withTunnelOperationOr(held: suspend () -> T, block: suspend () -> T): T {
        val owner = Any()
        try {
            if (!tunnelOperationMutex.tryLock(owner)) {
                withTimeoutOrNull(TUNNEL_HOLD_WAIT_MS) { tunnelOperationMutex.lock(owner) }
                if (!tunnelOperationMutex.holdsLock(owner)) return held()
            }
            return try { block() } finally { closeTunnelHold() }
        } finally {
            // Cancellation can arrive just as the lock is granted. Only its owner releases it.
            if (tunnelOperationMutex.holdsLock(owner)) tunnelOperationMutex.unlock(owner)
        }
    }

    // Install callbacks only once all process state, including the resume display, is initialized.
    init {
        observeOpenVpnStates()
        physicalCallbackRegistered = physicalNetworks.register(::physicalNetworkChanged, ::signalOpenVpnNetworkLoss)
        if (!physicalCallbackRegistered) watchPhysicalNetworksWithoutCallback()
    }

    companion object {
        private const val STABLE_INVENTORY_MS = 60_000L
        private const val INVENTORY_RETRY_MS = 5_000L
        private const val VPN_SERVICE_START_TIMEOUT_MS = 5_000L
        private const val TUNNEL_HOLD_WAIT_MS = 1_000L
        private const val SETTINGS_VISIT_MS = 5 * 60_000L
        private const val UNSURE_SETTINGS_VISIT_MS = 60_000L
        private const val ANOTHER_VPN_ACTIVE = "another VPN is active"
        private const val NO_HOST_LOSS = Long.MIN_VALUE
        // releasedSystemStartEpoch once the restore it released connected: no publication epoch.
        private const val NO_RELEASED_SYSTEM_START = -1L
        private const val NOT_PERMANENT_VPN = "the permanent VPN is no longer this app"
        private const val OPENVPN_RECONNECTING = "openvpn_reconnecting"
        private const val LOG_TAG = "FuzeVpnBridge"
        // A progress state of a tunnel that stays, never a failure (VpnState.isWireGuardRecovery).
        private const val STEALTH_RECOVERY_STALLED = "stealth_recovery_stalled"
        // Android has long stopped a device it was stopping.
        private const val DEVICE_STOP_MS = 60_000L
        @Volatile
        private var retainedRuntime: AndroidVpnBridge? = null

        /** One process-level runtime survives activity recreation and backgrounding. */
        @Synchronized
        fun obtain(context: Context, activity: Activity, messenger: BinaryMessenger): AndroidVpnBridge {
            return obtain(context).also { it.attach(activity, messenger) }
        }

        /** Runtime entry point for the Quick Settings tile without Flutter. */
        @Synchronized
        fun obtain(context: Context): AndroidVpnBridge {
            return retainedRuntime ?: AndroidVpnBridge(context.applicationContext).also {
                retainedRuntime = it
                it.resumeSessionLogouts()
                it.releaseOrphanedHostAtStart()
            }
        }
    }
}
