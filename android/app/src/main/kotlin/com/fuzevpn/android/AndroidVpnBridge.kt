package com.fuzevpn.android

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import android.net.NetworkRequest
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import com.fuzevpn.android.openvpn.OpenVpnCertificateStatus
import com.fuzevpn.android.openvpn.OpenVpnController
import com.fuzevpn.android.openvpn.OpenVpnRecoveryPolicy
import com.fuzevpn.android.openvpn.OpenVpnRecoveryAttempt
import com.fuzevpn.android.openvpn.OpenVpnRenewalApi
import com.fuzevpn.android.openvpn.OpenVpnRenewalContract
import com.fuzevpn.android.openvpn.OpenVpnRenewalRefused
import com.fuzevpn.android.openvpn.OpenVpnRequestGate
import com.fuzevpn.android.openvpn.OpenVpnRevocationState
import com.fuzevpn.android.openvpn.OpenVpnStartResult
import com.fuzevpn.android.openvpn.RevokedOpenVpnIdentity
import com.fuzevpn.android.openvpn.certificateRefusedByServer
import com.fuzevpn.android.openvpn.defaultPhysicalNetwork
import com.fuzevpn.android.stealth.StealthCandidate
import com.fuzevpn.android.stealth.StealthEntries
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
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
import java.lang.ref.WeakReference
import java.net.Inet6Address
import java.time.Instant
import org.json.JSONObject

/**
 * The sole native API exposed to Flutter. It serializes all tunnel transitions
 * on one coroutine so a failed stop can never race a second protocol startup.
 * One instance per process ([obtain]): it owns the process's session renewal.
 */
internal class AndroidVpnBridge private constructor(
    context: Context,
) : MethodChannel.MethodCallHandler, EventChannel.StreamHandler {
    private val appContext = context.applicationContext
    @Volatile
    // The process-retained bridge must never keep a destroyed FlutterActivity
    // alive while a user-owned VPN continues in the background.
    private var activityReference: WeakReference<Activity>? = null

    private var methodChannel: MethodChannel? = null
    private var eventChannel: EventChannel? = null
    // Last resort (C2-02): an escaped failure is logged by type only and never
    // reaches the process handler, which would also take a running tunnel down.
    private val lastResortHandler = CoroutineExceptionHandler { _, error ->
        Log.w(LOG_TAG, "Unhandled bridge operation failure: ${error.javaClass.simpleName}")
    }
    private val operationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + lastResortHandler)
    private val observerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + lastResortHandler)
    private val tunnelOperationMutex = Mutex()
    private val store = SecureKeystoreStore(appContext)
    private val guestCredentials = GuestCredentialStorage(
        read = { readStrict(it) },
        update = { values, deleted -> store.updateSlotsAtomically(values, deleted) },
    )
    private val guestOnboarding = GuestOnboardingStorage(
        read = { readStrict(it) },
        write = { slot, value -> writeSlot(slot, value) },
    )
    private val verification = VerificationNeededStorage(
        readSlot = { readSlot(it) },
        update = { values, deleted -> store.updateSlotsAtomically(values, deleted) },
        deleteFormer = {
            store.deleteByKeyPrefix(SecureKeystoreStore.GLOBAL_SCOPE, SecureStorageKeyPolicy.legacyVerificationNeededPrefix())
        },
    )
    private val quickTileProfiles = QuickTileProfileStore(store) { VpnQuickTileService.requestUpdate(appContext) }
    private val resumeRegistry = SystemVpnResumeRegistry(
        readRaw = { SecureStorageKeyPolicy.systemVpnResume().let { store.read(it.scope, it.key, removeCorrupt = false) } },
        writeRaw = { writeSlot(SecureStorageKeyPolicy.systemVpnResume(), it); noteDurableResume(it) },
        renewableUntil = ::renewableUntil,
    )
    // Sole owner of the session's upgrade, refresh and logout (lock R, taken before the tunnel mutex).
    // One per process, as this bridge (obtain): every rotation of a grant is serialized on its R.
    // Explicit type: see openVpn below.
    private val sessionRenewal: SessionRenewal by lazy {
        SessionRenewal(
            transport = SessionRenewalApi(appContext),
            baseUrl = OpenVpnRenewalContract.baseUrl(BuildConfig.DEBUG, BuildConfig.DEBUG_API_BASE_URL),
            slots = ::sessionRenewalSlots,
            read = { readStrict(it) },
            write = { slot, value -> writeSlot(slot, value) },
            delete = { deleteSlot(it) },
            // The process-level scope, which no session end cancels: logouts are sent until answered.
            background = { block -> operationScope.launch { block() } },
            log = { Log.i(LOG_TAG, it) },
            // A tunnel of this app (even one still connecting) stops under the logout that ends its
            // session. Without one, the default route, as the Dart client's.
            logoutPhysical = { activeProtocol != null },
        )
    }
    // Per account, the last accesses a rotation of this process replaced: a Dart write of one is stale.
    private val retiredAccess = HashMap<String, ArrayDeque<String>>()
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
    // Tunnel-mutex hold state, read by closeTunnelHold at the end of each hold.
    private var explicitHoldOpen = false
    private var systemRestoreHoldOpen = false
    private var systemRestoreInstance = -1L
    private val publicationSequence = AtomicLong()
    // Main thread: the last publication delivered to Flutter.
    private var deliveredPublication = 0L
    private val tunnelInstanceEpoch = AtomicLong()
    // Counts, under the tunnel mutex, each preparation or start of a connection with the stored OpenVPN
    // keys. A cleanup asked before it moved is for the keys as they were then (clearOpenVpnIdentity).
    private val openVpnIdentityUse = AtomicLong()
    // The tunnel instance the user was sent to stop in Android's VPN settings (-1: none), for that
    // visit only: until the app is on screen again (onActivityResumed), at most until the deadline.
    private val settingsStopInstance = AtomicLong(-1L)
    @Volatile private var settingsStopDeadline = 0L
    // The tunnel instance whose host loss is being handled (NO_HOST_LOSS: none), see onVpnHostLost.
    private val hostLossInFlight = AtomicLong(NO_HOST_LOSS)
    private val physicalNetworks = PhysicalNetworkTracker<Network>()
    // Validated physical networks: what wakes a recovery or a restore waiting for one.
    private val physicalNetworkSignal = PhysicalNetworkSignal<Network>()
    // Under the tunnel mutex: what a failed attempt of an OpenVPN restore renewed (reconnectOpenVpn).
    private var restoreRenewal: RestoreRenewal? = null
    // Written under the tunnel mutex: a reservation its start does not keep and the storage has not taken back yet
    // (returnReservation), until it does or a command ends the record. Every later start would refuse it.
    @Volatile private var unreturnedReservation: SystemVpnResumeRecord? = null
    // Guarded by systemStartLock: gives it back once that start has ended (giveReservationBackLater).
    private var reservationReturn: Job? = null
    private val connectivity = appContext.getSystemService(ConnectivityManager::class.java)
    private val physicalNetworkRequest = NetworkRequest.Builder()
        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        .apply {
            // A VPN owner must observe physical networks even when its UID is
            // routed through the VPN. getAllNetworks and UID-filtered callbacks
            // otherwise describe different sets, leaving stale startup entries.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setIncludeOtherUidNetworks(true)
        }.build()
    private val wireGuardRecovery = WireGuardRecoveryPolicy(awakeMillis = android.os.SystemClock::uptimeMillis)
    private val automaticRoutes = AutomaticRouteMemory<Network>(android.os.SystemClock::elapsedRealtime)
    private var wireGuardRecoveryJob: Job? = null
    private var wireGuardRecoveryInstance = -1L
    // Under the tunnel mutex: the round that connected the WireGuard tunnel in place, and when its
    // recovery may try another path again on the network of [pathGeneration] (tryOtherPathLocked).
    private var tunnelRound: WireGuardRound? = null
    private var nextPathAt = 0L
    private var pathFailures = 0
    private var pathGeneration = 0L
    // The WireGuard tunnel goes through the stealth engine (published as transport "stealth"). Its
    // outbound follows the recovery (refreshStealthOutboundLocked), under the tunnel mutex like it.
    @Volatile private var wireGuardStealth = false
    @Volatile private var wireGuardAmnezia = false
    private val stealthOutbound = StealthOutboundRecovery(android.os.SystemClock::elapsedRealtime)
    // Under the tunnel mutex: how many candidates the stored entries offered at the last reading, and
    // the request of the tunnel through the stealth engine, whose entries each restart reads again.
    private var stealthCandidateCount = 0
    @Volatile private var stealthRequest: WireGuardRequest? = null
    // Under the tunnel mutex: a tunnel of the Stealth preference recovered a whole window without
    // proof and without any usable entry (restartStealthOutboundLocked). It keeps its interface and
    // says so (stealth_recovery_stalled) until it is proven again or its entries are usable again.
    private var stealthStalled = false
    private val systemStartLock = Any()
    @Volatile private var systemStartJob: Job? = null
    @Volatile private var resumeState = ResumeState.UNAVAILABLE
    @Volatile private var resumeError: String? = null
    @Volatile private var resumeStorageFailure = false
    @Volatile private var systemStartInFlight = false
    // Restore after a process death (SystemVpnResumeSentinel). A restart that has not reserved
    // the record yet gives way to Android's own start (guarded by systemStartLock), up to the end of
    // its cleanup: a start Android sends while that cleanup runs is never refused.
    private var processRestartUnreserved = false

    // The restore running now has a host of its own: a process restart, once it has started one. The end of the host
    // Android ran again for the dead process's VPN, before that, is no loss of this restore's (review of 26/12).
    @Volatile private var restoreHasItsHost = false
    // Guarded by systemStartLock. The app is stopping a host on its own (the waiting restart's host,
    // a record a dead process left): Android may start its permanent VPN on that host meanwhile, and
    // the stop would end that start. Android's start is then deferred to the end of the stop, and
    // started again with a host of the app's own (endHostRelease).
    private var hostReleaseInProgress = false
    private var deferredSystemStart = false
    @Volatile private var resumeArmedInStorage = false
    // A process restart whose checks passed waits for a network with its own host, the record READY:
    // the restart stays armed meanwhile, so a death while it waits is restored too.
    @Volatile private var processRestartWaiting = false
    // Android's own start whose checks passed waits for a network the same way, on the host Android
    // started, the record READY and the restart armed (guarded by systemStartLock). The job, not a
    // flag: the cleanup of a start a command ended may run after the next start began its own wait.
    @Volatile private var systemStartReadyWait: Job? = null
    // Android said that the device stops (letDeviceStop).
    @Volatile private var deviceStopping = false
    // The restore that reserved the record, for as long as it runs (giveBackAsDeviceStops).
    @Volatile private var reservedBy: Job? = null
    // What that waiting restart shows (guarded by systemStartLock): Android's own start, superseding
    // it, ends or replaces it as its own, so it is never left shown when that start ends early.
    private var processRestartShown: VpnState? = null
    // Sampled only while our tunnel is CONNECTED: isAlwaysOn() answers for an established VPN
    // (hostAnswers). Also read by the user stop of an OpenVPN recovery that lost it (recoveryPermanentVpn).
    @Volatile private var alwaysOnWhileEstablished: Boolean? = null
    // Of the system start in progress: a process restart whose first look found, where Android tells it,
    // no permanent VPN at all. Its tunnel was the user's own, and is restored without one. Null before.
    @Volatile private var restoreWithoutPermanentVpn: Boolean? = null
    // The tunnel instance (tunnelInstanceEpoch) whose VPN Android has established for this app, as far
    // as the bridge knows it (NO_ESTABLISHED_TUNNEL: none). Set by that tunnel's CONNECTED, under the
    // tunnel mutex only, never by a republication of it (Core establishes OpenVPN's TUN just before
    // it, WireGuard's handshake is proven on its interface); kept by a recovery that keeps the
    // interface (WireGuard's stays up, OpenVpnService retains OpenVPN's); ended as its engine is
    // being stopped, its retained interface goes or its host is lost (hostAnswers: when each end is
    // marked, and the known limits).
    // A handshake (an explicit connection's, a restore's attempt) has none yet: Android answers its
    // host false until then, knowing nothing (vpnEstablished, publishedSystemFlags).
    private val establishedTunnel = AtomicLong(NO_ESTABLISHED_TUNNEL)
    // Explicit commands and host losses in progress: none of them may leave the restart armed.
    private val processRestartHolds = AtomicInteger()
    // The arming decision is computed and handed to the sentinel in one step, so a decision
    // computed before a stop's hold can never land after it.
    private val processRestartSyncLock = Any()
    @Volatile private var alwaysOnSampler: Job? = null
    private val stateLock = Any()
    // Guarded by stateLock, with currentState: whether what is shown is a system start's own state
    // without a tunnel of this app, or the IDLE that ended it (RestoreView, userStopEndsSystemRestore).
    private var restoreView = RestoreView.NONE
    private val sessionLifecycle = SessionLifecycle()
    private val sessionEndLock = Any()
    private var sessionEndTask: CompletableDeferred<SessionTermination>? = null
    @Volatile private var activeSessionEpoch = 0L
    // The callbacks below refer back to this bridge.  State the type explicitly
    // so Kotlin does not try to infer the property's type through that cycle.
    private val wireGuard: WireGuardController = WireGuardController(
        appContext,
        store,
        onUnexpectedTunnelDown = { dispatchAsync { ticket ->
            tunnelEndedUnexpectedly(VpnProtocol.WIREGUARD, ticket = ticket)
        } },
    )
    private val preparedProfiles = PreparedProfiles(store, wireGuard)
    // This callback also reaches the bridge.  Avoid recursive inference from
    // the lazy delegate when compiling with Kotlin 2.3.
    private val openVpn: OpenVpnController by lazy {
        OpenVpnController(appContext) { openVpnSocketOpening() }
    }
    private val openVpnRenewal: OpenVpnRenewalApi by lazy {
        OpenVpnRenewalApi(appContext, OpenVpnRenewalContract.baseUrl(BuildConfig.DEBUG, BuildConfig.DEBUG_API_BASE_URL))
    }
    /** After the API's 429, no OpenVPN profile creation or renewal of that device before its Retry-After. */
    private val openVpnRequestGate = OpenVpnRequestGate()
    /** When a renewal refused for its rate may be sent again (wall clock), for the error it publishes. */
    @Volatile private var openVpnRetryAtMillis: Long? = null
    /** Why the OpenVPN recovery or the restore that goes on does not end (VpnState.recoveryIssue); null: nothing worth telling. */
    @Volatile private var recoveryIssue: String? = null
    private val tileRecheck = AtomicReference<Job?>()
    /** How many times in a row the tile was drawn without what the storage refused to read. */
    private val tileStorageFailures = AtomicInteger()

    @Volatile
    private var eventSink: EventChannel.EventSink? = null

    @Volatile
    private var currentState = VpnState()

    @Volatile
    private var activeProtocol: VpnProtocol? = null

    @Volatile
    private var activeAccountId: String? = null

    @Volatile
    private var activeDeviceId: String? = null

    @Volatile
    private var activeLocationId: String? = null

    @Volatile
    private var activeLocationName: String? = null
    private var wireGuardIpFamilies: List<String> = emptyList()

    // Keep both parts of the same start together. The launcher can change while this tunnel runs.
    private data class TunnelExclusions(val applied: List<String>, val skipped: List<String>) {
        // An app removed after that check is unknown to Android when it creates the interface.
        fun asEstablished(accepted: List<String>): TunnelExclusions {
            val (kept, gone) = applied.partition { it in accepted }
            return TunnelExclusions(kept, skipped + gone)
        }
    }

    @Volatile
    private var tunnelExclusions: TunnelExclusions? = null
    private val installedApps = InstalledApps(appContext)
    // The saved list is read and rewritten by a tunnel start, and written by Flutter.
    private val excludedAppsLock = Any()

    @Volatile
    private var connectedAtMillis: Long? = null
    @Volatile private var provenConnectionProfile: QuickTileProfile? = null

    // Main thread: the consent dialog awaiting its activity result, if any.
    @Volatile
    private var vpnPermissionRequest: VpnPermissionRequest? = null
    // Main thread: a consent command belongs to the activity that received it, and to no stop received since.
    private var attachedActivities = 0
    private var withdrawnConsents = 0
    private var nextVpnPermissionRequestCode = VPN_PERMISSION_REQUEST_CODE_START
    // Main thread: Android's languages the notification and the tile were last drawn with.
    private var systemLanguages: String? = null
    // Last answer of VpnService.prepare during an explicit user action. The
    // tile never probes it, and a tile click calls it only after its local
    // checks: prepare revokes another app's VPN (C2-01, QT-REVOKE-OVPN-01).
    @Volatile private var vpnPermissionMissing = false

    // Main-thread lifecycle state; never retains the Activity or a file path.
    private var pendingDiagnosticExport: PendingDiagnosticExport? = null
    private var nextDiagnosticExportRequestCode = DIAGNOSTIC_EXPORT_REQUEST_CODE_START

    @Volatile
    private var notificationPermissionPending = false

    private val recoveryPolicy = OpenVpnRecoveryPolicy()
    private val recoveryLock = Any()
    @Volatile private var recoveryJob: Job? = null
    // Under recoveryLock: that recovery was withdrawn by nothing but connections. One refused before
    // it stopped the tunnel leaves it going on (settleWithdrawnRecovery).
    private var recoveryMayGoOn = false
    // A withdrawn recovery left to the commands in flight (processRestartHolds): settled with the last answer.
    private val withdrawnRecovery = AtomicReference<RecoveryTarget?>()
    @Volatile private var openVpnTransition = false
    private var handledFailureGeneration = 0L
    // Physical losses that can be the engine's own (callback thread), and their count when the current OpenVPN
    // engine opened its socket. A loss in between saw status != CONNECTED; it is acted on at the proof.
    private val physicalLosses = AtomicLong()
    @Volatile private var openVpnStartLosses = 0L
    // The network of that socket: the default one as it opened. Null, unknown: any loss may be its own.
    @Volatile private var openVpnCarrier: Network? = null
    @Volatile private var revocationState: OpenVpnRevocationState? = null
    // False when Android refused the physical network callback. On Android 11 a proxy broadcast
    // (sent on every VPN network teardown) that reaches this process while it binds leaves the
    // process-wide ConnectivityManager on package android until the process dies: callbacks and
    // capabilities then throw SecurityException, calls without a package check still answer.
    private val physicalCallbackRegistered: Boolean
    // Without that callback: the default physical network followed through legacy readings (see
    // physicalNetworkVanished). Under recoveryLock; reset while OpenVPN is inactive.
    private val legacyDefaultNetwork = LegacyDefaultNetworkTracker<Network>()

    private data class RecoveryTarget(
        val request: Long,
        val generation: Long,
        // The tunnel it recovers (tunnelInstanceEpoch), which its restarts keep.
        val instance: Long,
        val accountId: String,
        val deviceId: String,
        val locationId: String,
        val locationName: String,
        val networkChange: Boolean = false,
        val repeated: Boolean = false,
        // The wait before the first restart, when not the usual settling (OpenVpnRecoveryAttempt.run).
        val firstPause: Long? = null,
        // The identity one of its restarts renewed, while none has proven it: the resume record still
        // names the former one. Kept by the recovery that goes on after a refused connection.
        @Volatile var renewed: RecoveryRenewal? = null,
        // How the engine's last session ended, when this recovery went on after it. Kept the same way.
        @Volatile var survived: String? = null,
    )

    /**
     * An identity activated by a recovery's or a restore's renewal, and the network of that activation. [replaced]: the
     * renewal it follows in the same recovery, still the one in place if the storage refuses this one.
     */
    private class RecoveryRenewal(val identity: String, val network: TunnelNetworkSpec, val replaced: RecoveryRenewal? = null) {
        /** The one of them that stored [identity]; null: none did. */
        fun named(identity: String): RecoveryRenewal? = generateSequence(this) { it.replaced }.firstOrNull { it.identity == identity }

        /** After [former]; asked again with the same CSR, the server answers with the same certificate. */
        fun after(former: RecoveryRenewal?) =
            RecoveryRenewal(identity, network, if (former?.identity == identity) former.replaced else former)
    }

    /**
     * One consent dialog awaiting its activity result. [replaced] is the state its AUTHORIZING
     * took the place of, [authorizing] that publication (see leaveVpnAuthorizing).
     */
    private data class VpnPermissionRequest(
        val requestCode: Int,
        val result: MethodChannel.Result,
        val sessionEpoch: Long,
        val disclosureAccepted: Boolean,
        val replaced: VpnState,
        val authorizing: VpnState?,
    )

    /** One export awaiting its document picker, with the request code that picker answers. */
    private class PendingDiagnosticExport(val export: DiagnosticExport<MethodChannel.Result>, val requestCode: Int)

    init {
        observeOpenVpnStates()
        // Observe physical network loss even before Core's keepalive expires.
        // A VPN's own disappearance must not trigger another recovery.
        physicalCallbackRegistered = try {
            connectivity.registerNetworkCallback(
                physicalNetworkRequest,
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        physicalNetworkChanged(network, false)
                    }

                    override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                        physicalNetworkChanged(network, physicalNetworkUsable(capabilities),
                            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
                    }

                    override fun onLost(network: Network) {
                        physicalNetworkChanged(network, false)
                        // Mobile data that another app had asked for beside the Wi-Fi: Core never used it.
                        if (openVpnCarrier.let { it != null && it != network }) return
                        physicalLosses.incrementAndGet()
                        // Decide from the callback alone: getAllNetworks() can still list the departing
                        // network as VALIDATED (run C), and a remaining network does not carry Core's
                        // already-connected socket (handover).
                        signalOpenVpnNetworkLoss()
                    }
                },
            )
            true
        } catch (_: SecurityException) {
            // This runs in Application.onCreate: throwing would kill every start of the process
            // (campaign vm31i, 10 of 40 cold starts). Never retried: no public API rebuilds that
            // manager, only a new process does.
            Log.w(LOG_TAG, "Physical network callback refused by Android: network changes are not observed in this process")
            false
        }
        if (!physicalCallbackRegistered) watchPhysicalNetworksWithoutCallback()
    }

    // Without the physical callback, Core alone notices a lost network only at its keepalive,
    // after a transfer has timed out (campaign vm31j). While OpenVPN is the active protocol, the
    // default physical network is read once a second without a package check, and its loss is
    // reported as onLost would have. Under recoveryLock, like handleOpenVpnFailure's own look.
    // Each look also wakes a recovery or a restore waiting for a network, as a callback would.
    private fun watchPhysicalNetworksWithoutCallback() = observerScope.launch {
        while (true) {
            synchronized(recoveryLock) {
                if (activeProtocol == VpnProtocol.OPENVPN) {
                    if (physicalNetworkVanished()) {
                        physicalLosses.incrementAndGet()
                        signalOpenVpnNetworkLoss()
                    }
                } else {
                    legacyDefaultNetwork.reset()
                }
            }
            physicalNetworkSignal.nudge()
            delay(1_000L)
        }
    }

    /**
     * Called under recoveryLock. True when the default physical network followed so far is lost
     * (see LegacyDefaultNetworkTracker.look): on a Wi-Fi return the cellular network stays listed,
     * lingers, then runs in the background where Core's traffic stops, which the callback reports
     * as onLost about 30 s later (campaign vm31k). Both readings go through the same per-app filter
     * in Android 11, but as separate calls: the tracker allows for a block changing in between.
     */
    @Suppress("DEPRECATION")
    private fun physicalNetworkVanished(): Boolean {
        val listed: Map<Network, LegacyDefaultNetworkTracker.Reading>
        val default: LegacyDefaultNetworkTracker.Reading?
        try {
            listed = connectivity.allNetworks.mapNotNull { network ->
                connectivity.getNetworkInfo(network)?.let(::legacyReading)?.let { network to it }
            }.toMap()
            // Our VPN's underlying networks are null: this describes the physical default network.
            default = connectivity.activeNetworkInfo?.let(::legacyReading)
        } catch (_: Exception) {
            return false
        }
        return legacyDefaultNetwork.look(listed, default)
    }

    @Suppress("DEPRECATION")
    private fun legacyReading(info: NetworkInfo): LegacyDefaultNetworkTracker.Reading? =
        if (info.type == ConnectivityManager.TYPE_VPN) null else LegacyDefaultNetworkTracker.Reading(
            info.type, info.extraInfo, when (info.detailedState) {
                NetworkInfo.DetailedState.CONNECTED, NetworkInfo.DetailedState.SUSPENDED -> LegacyDefaultNetworkTracker.State.FOLLOWED
                NetworkInfo.DetailedState.BLOCKED -> LegacyDefaultNetworkTracker.State.BLOCKED
                else -> LegacyDefaultNetworkTracker.State.OTHER
            },
        )

    private fun physicalNetworkUsable(capabilities: NetworkCapabilities?): Boolean = capabilities?.let {
        it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            it.hasCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED) &&
            it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
    } == true

    private fun physicalNetworkChanged(network: Network, usable: Boolean, validated: Boolean = false) {
        physicalNetworks.update(network, usable)
        physicalNetworkSignal.report(network, usable && validated)
        operationScope.launch {
            withTunnelOperation {
                refreshWireGuardRecoveryLocked(sample = false)
                startWireGuardRecoveryObserverLocked()
            }
        }
    }

    private fun wireGuardRecoveryIsCurrent(): Boolean = activeProtocol == VpnProtocol.WIREGUARD &&
        wireGuardRecoveryInstance == tunnelInstanceEpoch.get() &&
        // Request epochs cancel command preparation, not a still-live tunnel.
        // Session and tunnel-instance fences remain authoritative until stop.
        sessionLifecycle.isCurrent(activeSessionEpoch) &&
        (currentState.status == VpnStatus.CONNECTED || currentState.isWireGuardRecovery)

    /** Called under the tunnel mutex; network generations reject a sample
     * that raced loss/return even while the backend worker was blocked. */
    private fun refreshWireGuardRecoveryLocked(sample: Boolean, moved: Boolean = false): TunnelStatistics? {
        if (!wireGuardRecoveryIsCurrent()) return null
        val physical = recoveryNetworksLocked()
        wireGuardRecovery.updateNetwork(physical)
        val statistics = if (sample && physical.available) try {
            wireGuard.statistics()
        } catch (_: Exception) { null } else null
        val after = recoveryNetworksLocked()
        wireGuardRecovery.updateNetwork(after)
        if (!wireGuardRecoveryIsCurrent()) return null
        if (physical.generation == after.generation) {
            wireGuardRecovery.observe(wireGuardRecoveryInstance, after.generation, statistics)
        }
        if (wireGuardRecovery.state == WireGuardRecoveryPolicy.State.CONNECTED) pathProvenLocked(after)
        // A tunnel of Automatique that left its node, or went back to it, is published again: its
        // state says whether it goes through Stealth.
        val changedPath = moved || (if (wireGuardStealth) refreshStealthOutboundLocked(after) || stealthAlreadyLeftLocked()
            else stealthAlreadyJoinedLocked())
        val status = if (wireGuardRecovery.state == WireGuardRecoveryPolicy.State.CONNECTED)
            VpnStatus.CONNECTED else VpnStatus.CONNECTING
        // A tunnel proven again, or no longer through the engine, is no longer stalled. The flag
        // outlives a wait for a network: back in RECOVERING, the tunnel says at once that it still
        // has no usable entry, since no proof came meanwhile.
        if (!wireGuardStealth || wireGuardRecovery.state == WireGuardRecoveryPolicy.State.CONNECTED) stealthStalled = false
        val stalled = stealthStalled && wireGuardRecovery.state == WireGuardRecoveryPolicy.State.RECOVERING
        val code = if (stalled) STEALTH_RECOVERY_STALLED else wireGuardRecovery.state.messageCode
        if (changedPath || currentState.status != status || currentState.messageCode != code) {
            sessionLifecycle.publishIfCurrent(activeSessionEpoch) {
                if (wireGuardRecoveryIsCurrent()) {
                    emitState(status, VpnProtocol.WIREGUARD, code)
                    try {
                        WireGuardForegroundNotifier.update(appContext, status,
                            isReconnecting = status == VpnStatus.CONNECTING,
                            isWaitingForNetwork = wireGuardRecovery.state == WireGuardRecoveryPolicy.State.WAITING_NETWORK,
                            isStealth = wireGuardStealth, isStealthStalled = stalled)
                    } catch (_: Exception) { /* Keep peer proof independent of notification refresh. */ }
                }
            }
        }
        return statistics.takeIf { physical.generation == after.generation }
    }

    @Suppress("DEPRECATION")
    private fun reconcilePhysicalNetworksLocked(): PhysicalNetworkSnapshot {
        val before = physicalNetworks.snapshot()
        // Runs on the IO worker, never in NetworkCallback. This bounded local
        // fallback also covers Android 8–11, where include-other-UID is absent.
        val inventory = try {
            connectivity.allNetworks.filterTo(mutableSetOf()) {
                physicalNetworkUsable(connectivity.getNetworkCapabilities(it))
            }
        } catch (_: Exception) { null }
        if (inventory != null) physicalNetworks.reconcile(before.generation, inventory)
        return physicalNetworks.snapshot()
    }

    /** Without the callback, followed only once a tunnel stops answering: a network, unless none is known. */
    private fun recoveryNetworksLocked(): PhysicalNetworkSnapshot = reconcilePhysicalNetworksLocked().let {
        if (physicalCallbackRegistered) it else it.copy(available = physicalNetworkPresent())
    }

    // Only observed for the first seconds of an established tunnel, never a permanent idle timer.
    // The usual recovery policy owns a later interruption or a physical handover.
    private class InitialConnection(val round: WireGuardRound, val watch: InitialTunnelWatch)
    private var initialConnection: InitialConnection? = null

    /** With no callback, keep the short peer observation independent of the OpenVPN network poll. */
    private fun watchInitialConnectionWithoutCallback(observation: InitialConnection) {
        wireGuardRecoveryJob = observerScope.launch {
            while (true) {
                delay(1_000L)
                val pending = withTunnelOperation {
                    if (initialConnection !== observation || activeProtocol != VpnProtocol.WIREGUARD) false
                    else {
                        checkInitialConnectionLocked(runCatching { wireGuard.statistics() }.getOrNull())
                        initialConnection === observation
                    }
                }
                if (!pending) break
            }
        }
    }

    private fun checkInitialConnectionLocked(statistics: TunnelStatistics?) {
        val observation = initialConnection ?: return
        val round = observation.round
        val physical = reconcilePhysicalNetworksLocked()
        if ((!physical.available && (physicalCallbackRegistered || !physicalNetworkPresent())) ||
            physical.generation != round.physical.generation || !sessionLifecycle.isCurrent(round.ticket) || tunnelRequestEpoch.get() != round.epoch ||
            currentState.status != VpnStatus.CONNECTED) {
            initialConnection = null
            return
        }
        when (observation.watch.sample(statistics)) {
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
        round.onTrial = true
        val direct = !wireGuardStealth
        val networks = recoveryNetworksLocked()
        val instance = tunnelInstanceEpoch.get()
        if (wireGuardRecoveryInstance != instance) {
            // Without the network callback nothing followed this tunnel yet: the observer polls from here.
            wireGuardRecoveryJob?.cancel()
            wireGuardRecoveryJob = null
            wireGuardRecoveryInstance = instance
            wireGuardRecovery.start(instance, networks, statistics)
        }
        wireGuardRecovery.suspect(statistics)
        // The stealth candidate in place just had its window: the next one follows it.
        if (!direct) stealthOutbound.follow(networks.outageGeneration, InitialTunnelWatch.FREEZE_MS)
        refreshWireGuardRecoveryLocked(sample = false)
        startWireGuardRecoveryObserverLocked()
        tryOtherPathLocked(frozen = direct)
    }

    /** Once a recovery looked for a proof: the probes that bring one, then Automatique's other paths. */
    private fun followRecoveryLocked() {
        if (!wireGuardRecoveryIsCurrent() || initialConnection != null) return
        if (wireGuardRecovery.probeDue()) runCatching { wireGuard.probeTunnel() }
        tryOtherPathLocked()
    }

    private fun stageInPlace() = when {
        wireGuardStealth -> AutomaticStage.STEALTH
        wireGuardAmnezia -> AutomaticStage.AMNEZIAWG
        else -> AutomaticStage.WIREGUARD
    }

    /** The tunnel in place can try [stage] without another Android interface. */
    private fun sharesInterfaceInPlace(stage: AutomaticStage) = (stage == AutomaticStage.AMNEZIAWG) == wireGuardAmnezia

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
            wireGuardRecovery.state != WireGuardRecoveryPolicy.State.RECOVERING ||
            !(if (wireGuardStealth) stealthOutbound.triedEveryCandidate else frozen || wireGuardRecovery.unanswered)) return
        val now = android.os.SystemClock.uptimeMillis()
        val networks = physicalNetworks.snapshot()
        if (networks.generation != pathGeneration) {
            pathGeneration = networks.generation
            pathFailures = 0
        } else if (now < nextPathAt) return
        val plan = stealthPlanFor(request)?.takeIf { it.candidates.isNotEmpty() }
        if (round.onTrial) {
            round.failed += stageInPlace()
            val stages = automaticStages(round.alternate != null, plan != null)
            if (tunnelRequestEpoch.get() != round.epoch || networks.generation != round.physical.generation) {
                round.onTrial = false
            } else if ((stages - round.failed).none(::sharesInterfaceInPlace)) {
                round.onTrial = false
                round.exhausted = true
                automaticRoutes.failedInPlace(request, round.failed, stages, round.physical, networks)
            }
        }
        val returned = when {
            wireGuardAmnezia -> false
            wireGuardStealth -> returnToNodeLocked(request)
            plan != null && moveToStealthLocked(request, plan) -> return refreshAfterMoveLocked()
            // A move that does not start had its turn.
            else -> { round.failed += AutomaticStage.STEALTH; false }
        }
        // Each round without an answer leaves the tunnel longer on the path that it has now.
        nextPathAt = now + reconnectBackoffMillis(pathFailures++)
        if (returned) refreshAfterMoveLocked()
    }

    private fun refreshAfterMoveLocked() { refreshWireGuardRecoveryLocked(sample = false, moved = true) }

    /** A call that expired may still complete on the engine worker: see stealthAlreadyJoinedLocked. */
    private fun moveToStealthLocked(request: WireGuardRequest, plan: StealthPlan): Boolean {
        val moved = try { wireGuard.moveToStealth(plan, request.endpoint) } catch (_: Exception) { false }
        if (moved) followStealthTunnelLocked(request, plan.candidates.size)
        return moved
    }

    private fun pathProvenLocked(networks: PhysicalNetworkSnapshot) {
        nextPathAt = 0L
        pathFailures = 0
        val round = tunnelRound ?: return
        if (round.onTrial) {
            // This path gets through where those that the command tried did not.
            round.onTrial = false
            learnRouteLocked(round, stageInPlace(), networks)
        } else if (round.exhausted) {
            // Each path of this interface had failed, and one answers: the node was out, not the path blocked.
            round.exhausted = false
            round.failed.filter(::sharesInterfaceInPlace)
                .forEach { automaticRoutes.succeeded(round.request, it, round.physical, networks) }
        }
    }

    /** The next connection on this network starts with [passed]. A failure alone would not show a blocked stage. */
    private fun learnRouteLocked(round: WireGuardRound, passed: AutomaticStage, networks: PhysicalNetworkSnapshot) {
        (round.failed - passed).forEach { automaticRoutes.blocked(round.request, it, round.physical, networks) }
        automaticRoutes.succeeded(round.request, passed, round.physical, networks)
    }

    private fun startWireGuardRecoveryObserverLocked() {
        if (!wireGuardRecoveryIsCurrent() ||
            wireGuardRecoveryJob?.isActive == true) return
        val instance = wireGuardRecoveryInstance
        wireGuardRecoveryJob = observerScope.launch {
            while (true) {
                delay(1_000L)
                val pending = withTunnelOperation {
                    if (wireGuardRecoveryInstance != instance || !wireGuardRecoveryIsCurrent()) false
                    else {
                        val stats = refreshWireGuardRecoveryLocked(sample = currentState.isWireGuardRecovery ||
                            initialConnection != null || wireGuardRecovery.readDue)
                        checkInitialConnectionLocked(stats)
                        followRecoveryLocked()
                        wireGuardRecoveryInstance == instance && wireGuardRecoveryIsCurrent()
                    }
                }
                if (!pending) break
            }
        }
    }

    private fun stopWireGuardRecoveryLocked() {
        initialConnection = null
        nextPathAt = 0L
        pathFailures = 0
        wireGuardRecoveryJob?.cancel()
        wireGuardRecoveryJob = null
        wireGuardRecovery.stop()
        stealthOutbound.stop()
        wireGuardRecoveryInstance = -1L
    }

    /**
     * Called under the tunnel mutex, from the recovery refresh, for a tunnel through the stealth
     * engine (furtif contract §2.4): its outbound restarts from the first candidate (the node's
     * entry, even when the relay carried the tunnel) on entering RECOVERING or at a new physical
     * outage, never twice within a few seconds; in RECOVERING without proof, the next candidate in
     * the contract's order, back to the first after the last (a NEXT comes every window without proof
     * even when no candidate is usable). The tunnel and its kill switch stay, also without any usable
     * entry. True when the tunnel left the engine for its node (restartStealthOutboundLocked).
     */
    private fun refreshStealthOutboundLocked(physical: PhysicalNetworkSnapshot): Boolean =
        when (stealthOutbound.next(wireGuardRecovery.state, physical.outageGeneration, stealthCandidateCount, physical.generation)) {
            StealthOutboundRecovery.Action.NONE -> false
            StealthOutboundRecovery.Action.RESTART -> restartStealthOutboundLocked(next = false)
            StealthOutboundRecovery.Action.NEXT -> restartStealthOutboundLocked(next = true)
        }

    /**
     * Each restart reads the stored entries again (stealth-api.md, « Ce que l'application garde en
     * cache »): a renewal imported through the tunnel since it connected is tried from its first
     * candidate, and an entry past its valid_until is never tried. Entries that cannot be read now
     * change nothing: the next restart reads them again. The entries' persistent keepalive goes with
     * their candidates: the peer takes it once the engine took one of them. Without any entry usable
     * now (none stored, past valid_until, or for another device, location or node), the engine is not
     * called and the outbound in place stays: a RESTART (entering RECOVERING, a new outage) changes
     * nothing else, since that outbound may well reconnect on the new network. Only a NEXT, a window
     * in RECOVERING without proof, acts on it: Automatique goes back to its node, which the recovery
     * then follows as a direct tunnel (true); Stealth keeps its tunnel, its interface and the outbound
     * in place, and its recovery says that it is stalled (stealthStalled, published as
     * stealth_recovery_stalled). The bridge never takes that tunnel down on its own: without Android's
     * lockdown its traffic would leave outside the VPN, and nobody asked for that. Only the app can
     * import new entries and its imports go through this tunnel, which carries nothing while it
     * recovers: the stalled recovery ends by a user stop, by a proof through the outbound in place, or
     * by entries usable again at a later restart.
     */
    private fun restartStealthOutboundLocked(next: Boolean): Boolean {
        val request = stealthRequest ?: return false
        val usable = usableStealthEntries(request) ?: return false
        stealthCandidateCount = usable.candidates.size
        if (usable.candidates.isNotEmpty()) {
            val wasStalled = stealthStalled
            stealthStalled = false
            // Its window is short: probed from its start, or a device at rest would receive no data in it. Even
            // when the call below fails: the engine worker may still open the candidate.
            wireGuardRecovery.awaitProof()
            try {
                wireGuard.restartStealthOutbound(next, usable.candidates, usable.keepalive, usable.validUntil)
                return false
            } catch (error: Exception) {
                // A busy or uncertain engine worker, or a keepalive not applied: the next refresh decides again.
                if (error !is VpnNativeException || error.code != STEALTH_ENTRIES_UNAVAILABLE) return false
                // Expired on the worker since the read: follow the same policy as an empty list.
                stealthCandidateCount = 0
                stealthStalled = wasStalled
            }
        }
        // A RESTART, or a tunnel proven again, keeps the outbound it has: it says that it is stalled, or
        // goes back to its node, only at a NEXT, once it recovered a whole window without proof.
        if (!next || wireGuardRecovery.state != WireGuardRecoveryPolicy.State.RECOVERING) return false
        if (request.transport == WireGuardTransport.AUTO) {
            return returnToNodeLocked(request)
        }
        // Stealth: nothing is taken down. The refresh that called this publishes the stalled recovery.
        stealthStalled = true
        return false
    }

    /**
     * Automatique, called under the tunnel mutex at each recovery refresh of a tunnel the bridge
     * still names Stealth: a return to its node whose call expired while the engine worker still
     * completed it (returnStealthTunnelToNode) leaves the live tunnel without any stealth candidate.
     * The bridge then follows it as a direct tunnel, as after a return it saw (true). Stealth never
     * leaves the engine: it is left to its recovery, and a tunnel no longer up to its own down report.
     */
    private fun stealthAlreadyLeftLocked(): Boolean {
        val request = stealthRequest ?: return false
        if (request.transport != WireGuardTransport.AUTO || wireGuard.stealthCandidate() != null ||
            !wireGuard.isConnected()) return false
        followDirectTunnelLocked()
        return true
    }

    /** The opposite: a move to the engine (moveToStealth) that its worker completed after the call expired. */
    private fun stealthAlreadyJoinedLocked(): Boolean {
        val request = tunnelRound?.request ?: return false
        if (request.transport != WireGuardTransport.AUTO || wireGuard.stealthCandidate() == null) return false
        followStealthTunnelLocked(request, usableStealthEntries(request)?.candidates?.size ?: 0)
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
        wireGuardStealth = false
        stealthRequest = null
        stealthCandidateCount = 0
        stealthOutbound.stop()
        wireGuardRecovery.awaitProof()
    }

    /** From here the tunnel goes through the stealth engine, whose first candidate has just been opened. */
    private fun followStealthTunnelLocked(request: WireGuardRequest, candidates: Int) {
        wireGuardStealth = true
        stealthRequest = request
        stealthCandidateCount = candidates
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
        storedStealthEntries(request.accountId)
            ?.takeIf { it.usableFor(request.deviceId, request.locationId, request.endpoint, Instant.now()) }
            ?.let { UsableStealthEntries(it.candidates(physicalIpv6Route()), it.persistentKeepalive, it.validUntil) }
            ?: UsableStealthEntries(emptyList(), 0, Instant.MIN)
    } catch (_: Exception) {
        null
    }

    internal fun appRequestPending(): Boolean = appRequest.get()

    private fun setAppRequest(pending: Boolean) {
        if (appRequest.getAndSet(pending) != pending) VpnQuickTileService.requestUpdate(appContext)
    }

    private fun checkRequest(epoch: Long) {
        if (tunnelRequestEpoch.get() != epoch) throw VpnNativeException("session_operation_cancelled")
    }

    private fun cancelSystemStart() = synchronized(systemStartLock) {
        tunnelRequestEpoch.incrementAndGet()
        systemStartJob?.cancel()
        systemStartJob = null
        systemStartInFlight = false
        processRestartUnreserved = false
        // A command or a host loss ends a deferred start of Android as it ends a running one.
        deferredSystemStart = false
    }

    /** Every caller is an explicit command holding the tunnel mutex. */
    private fun admitExplicitCommand() = synchronized(systemStartLock) {
        explicitHoldOpen = true
        explicitAdmissionEpoch.incrementAndGet()
        // Superseded: a restore pausing between attempts ends now, not at its next step.
        systemStartJob?.cancel()
    }

    /** Ends one tunnel-mutex hold, before another waiter can take the mutex. */
    private fun closeTunnelHold() = synchronized(systemStartLock) {
        if (explicitHoldOpen) {
            explicitHoldOpen = false
            explicitAdmissionEpoch.incrementAndGet()
        }
        if (systemRestoreHoldOpen) {
            // The admitted system start failed inside this hold: an older
            // tile click queued behind it may now connect.
            systemRestoreHoldOpen = false
            releasedSystemStartEpoch.set(systemStartPublicationEpoch.get())
        }
    }

    /** No newer admitted system start still owns or attempts the engine. */
    private fun systemStartAllows(publicationEpoch: Long): Boolean {
        val current = systemStartPublicationEpoch.get()
        return current == publicationEpoch || current == releasedSystemStartEpoch.get()
    }

    /** What the bridge shows of the durable resume record, published as "resume_state". */
    private enum class ResumeState(val wireValue: String) {
        UNAVAILABLE("unavailable"),
        READY("ready"),
        BLOCKED("blocked"),
        WAITING_NETWORK("waiting_network"),
        RESTORING("restoring"),
    }

    /**
     * The record could not be written: until a write succeeds, the bridge shows this failure
     * instead of the record (see systemProtectionSnapshot). Returns the code it shows.
     */
    private fun resumeStorageFailed(error: Exception): String {
        val code = messageCode(error, "system_vpn_resume_storage_failed")
        resumeStorageFailure = true
        resumeState = ResumeState.BLOCKED
        resumeError = code
        return code
    }

    /** Blocks the durable record with [code], or shows why it could not; returns the code shown. */
    private fun blockResume(code: String): String = try {
        resumeRegistry.block(code)
        resumeState = ResumeState.BLOCKED
        resumeError = code
        code
    } catch (error: Exception) {
        // Left READY on the disk: this process arms nothing for it any more.
        noteDurableResume(null)
        resumeStorageFailed(error)
    }

    /**
     * [error] ended a step of a restore because the encrypted storage refused one access: nothing is lost,
     * the same step may succeed a moment later. The OpenVPN controller tells it by a code alone; an identity it could
     * not read for another reason is told with its cause at the next try. An unconfirmed stop stays what it is,
     * whatever failed before it: an engine may still run.
     */
    private fun storageRefused(error: Exception): Boolean {
        val code = (error as? VpnNativeException)?.code
        if (code == "wireguard_stop_timeout" || code == "openvpn_stop_timeout") return false
        return error.isTransientStorageFailure() || error.cause == null && code in STORAGE_REFUSAL_CODES
    }

    /**
     * Under the tunnel mutex: a storage that still refuses its accesses blocks no record. Says why nothing is restored,
     * until the record is read again or the restore, which may go on, shows its next try; returns that code.
     */
    private fun showStorageRefusal(error: Exception): String {
        val code = storageRefusalCode(error)
        resumeState = ResumeState.BLOCKED
        resumeError = code
        return code
    }

    /** The storage's own code, and not the one of what it failed. */
    private fun storageRefusalCode(error: Exception): String {
        val refusal = generateSequence<Throwable>(error) { it.cause }.firstNotNullOfOrNull { it as? SecureStorageException }
        return messageCode(refusal ?: error, "system_vpn_resume_storage_failed")
    }

    private fun invalidateSystemResume() {
        admitExplicitCommand()
        invalidateResumeRecord()
    }

    /**
     * Ends the durable record and the resume state the bridge shows, for a command already admitted
     * (admitExplicitCommand). An explicit connection ends them only after its last check, right before
     * it stops the tunnel in place: refused before that, it leaves that tunnel its record and state
     * (audit 9/12, B5). Its OpenVPN recovery is withdrawn at receipt all the same (onMethodCall), and one
     * that was under way goes on after that refusal (settleWithdrawnRecovery).
     */
    private fun invalidateResumeRecord() {
        // Even where the storage refuses that end: what the user stopped is never written READY again.
        unreturnedReservation = null
        try { resumeRegistry.invalidate() }
        catch (error: Exception) {
            resumeStorageFailed(error)
            throw error
        }
        showResumeEnded()
    }

    private fun showResumeEnded() {
        resumeStorageFailure = false
        resumeState = ResumeState.UNAVAILABLE
        resumeError = null
    }

    private fun readStrict(slot: SecureStorageSlot): String? = store.read(slot.scope, slot.key, removeCorrupt = false)

    private fun localSession(profile: QuickTileProfile): String = localSession(profile.accountId, profile.deviceId)

    private fun localSession(accountId: String, deviceId: String,
        identityMismatch: String = "system_vpn_resume_identity_changed"): String {
        if (readStrict(SecureStorageKeyPolicy.activeUser()) != accountId ||
            readStrict(SecureStorageKeyPolicy.currentDevice(accountId)) != deviceId) {
            throw VpnNativeException(identityMismatch)
        }
        val payload = readStrict(SecureStorageKeyPolicy.accountSession(accountId))
            ?: throw VpnNativeException("system_vpn_resume_session_invalid")
        if (usableSession(accountId, payload) == null) throw VpnNativeException("system_vpn_resume_session_invalid")
        if (sessionLifecycle.termination?.let { !it.complete } == true) throw VpnNativeException("session_ending")
        return payload
    }

    /**
     * A session is usable while its access is valid, or while a converted session or a guest's can
     * still be renewed: the tile, a system restore and a recovery then run on its expired access,
     * and an API call made without Flutter renews it first (sessionForApi).
     */
    private fun usableSession(accountId: String, payload: String): SystemVpnResumeSession? =
        validateSystemVpnSessionPayload(payload)
            ?: validateSystemVpnSessionPayload(payload, Instant.now(), renewableUntil(accountId) ?: return null)

    /**
     * The refresh slot's expiry, or without end for a guest: only the server ends its credential.
     * Read only once an access has expired. Null for a classic session.
     */
    private fun renewableUntil(accountId: String): Instant? {
        val refresh = readStrict(SecureStorageKeyPolicy.accountSessionRefresh(accountId))
            ?: return Instant.MAX.takeIf { guestCredential(accountId) != null }
        return RefreshGrant.decode(refresh)?.expiresAt
    }

    /**
     * What opens this account's session again without Flutter: a guest's credential, until it signs
     * out, signs in or creates its account, each of which ends the automatic resume first. Null for
     * an account, whose own grant renews it.
     */
    private fun guestCredential(accountId: String): String? =
        if (readStrict(SecureStorageKeyPolicy.accountSessionRefresh(accountId)) != null || !guestCredentials.readAutoResume()) null
        else guestCredentials.readCredential()

    private fun sessionRenewalSlots(accountId: String) = SessionRenewalSlots(
        SecureStorageKeyPolicy.accountSession(accountId),
        SecureStorageKeyPolicy.accountSessionRefresh(accountId),
        SecureStorageKeyPolicy.accountSessionRenewalPending(accountId),
    )

    /**
     * The account a renewal call names, or the active one when Dart omits account_id (at startup it
     * reads the stored session before /v1/me). Null: no active account. A named account other than
     * the active one is refused.
     */
    private fun renewalAccount(call: MethodCall): String? {
        val args = call.arguments as? Map<*, *>
        if (call.arguments != null && args == null) throw VpnNativeException("invalid_arguments")
        val named = args?.get(ACCOUNT_ID)
        val active = sessionRead { readStrict(SecureStorageKeyPolicy.activeUser()) }
        if (named != null && (named !is String || named != active)) throw VpnNativeException("invalid_arguments")
        return active
    }

    /** No active account (none, or only a pending registration): classic, without any request. */
    private fun classicWithoutAccount(): Map<String, Any?> =
        mapOf("state" to SessionKind.CLASSIC.wireValue, "payload" to sessionRead { readStoredSession() })

    /** The account this renewal belongs to is still the active one, in the same session. */
    private fun checkRenewalAccount(ticket: Long, accountId: String) {
        sessionLifecycle.check(ticket)
        if (readStrict(SecureStorageKeyPolicy.activeUser()) != accountId) throw VpnNativeException("session_operation_cancelled")
    }

    /**
     * Under the tunnel mutex: the rotated pair (the access alone for a guest), the removal of its
     * pending request and the system resume record moved to the new access, in one durable commit (as
     * storageReplaceGuestSession).
     * A rotation keeps the server session: a record naming the previous access follows it whatever
     * its status, and no other record is touched.
     */
    private fun commitSessionRotation(rotation: SessionRotation, ticket: Long) = sessionLifecycle.mutate(ticket) {
        var resumeIncluded = false
        try {
            resumeRegistry.moveSession(rotation.previousAccess, rotation.access) { encodedResume ->
                val values = mutableMapOf(rotation.slots.access to rotation.access)
                rotation.refresh?.let { values[rotation.slots.refresh] = it }
                if (encodedResume != null) {
                    resumeIncluded = true
                    values[SecureStorageKeyPolicy.systemVpnResume()] = encodedResume
                }
                store.updateSlotsAtomically(values, setOf(rotation.slots.pending))
                if (encodedResume != null) noteDurableResume(encodedResume)
            }
        } catch (error: Exception) {
            if (resumeIncluded) resumeStorageFailed(error)
            throw error
        }
        synchronized(retiredAccess) {
            val retired = retiredAccess.getOrPut(rotation.accountId) { ArrayDeque() }
            retired.addLast(rotation.previousAccess)
            while (retired.size > RETIRED_ACCESS_KEPT) retired.removeFirst()
        }
        Unit
    }

    /** At process start, off the main thread: logouts an earlier process wrote are sent until answered. */
    private fun resumeSessionLogouts() {
        operationScope.launch { sessionRenewal.resumeLogouts() }
    }

    /** A renewal requested by Flutter: it takes the tunnel mutex only around storage. */
    private fun channelRenewalHost(accountId: String, ticket: Long) = object : SessionRenewalHost {
        override suspend fun <T> locked(block: () -> T): T = withTunnelOperation { block() }
        override fun checkCurrent() = checkRenewalAccount(ticket, accountId)
        override fun commit(rotation: SessionRotation) = commitSessionRotation(rotation, ticket)
        // A recovery or a restore may hold a TUN that drops this app's packets.
        override val physical: Boolean get() = activeProtocol != null && currentState.status != VpnStatus.CONNECTED
        override fun isCurrent(): Boolean = sessionLifecycle.isCurrent(ticket)
    }

    /** A renewal inside a hold of the tunnel mutex: its blocks run in place. */
    private fun tunnelRenewalHost(accountId: String, ticket: Long, current: () -> Boolean) = object : SessionRenewalHost {
        override suspend fun <T> locked(block: () -> T): T = block()
        override fun checkCurrent() = checkRenewalAccount(ticket, accountId)
        override fun commit(rotation: SessionRotation) = commitSessionRotation(rotation, ticket)
        override val physical: Boolean get() = true
        override fun isCurrent(): Boolean = current()
    }

    /**
     * Under the tunnel mutex: the access an API call made without Flutter presents. It is renewed
     * first when it expires within five minutes or a renewal is pending, unless another renewal
     * holds R (never awaited here). An unavailable renewal keeps a valid access, and fails as the
     * absence of network otherwise; a refused session needs the application. A guest's is opened
     * again with its credential.
     */
    private suspend fun sessionForApi(accountId: String, deviceId: String, ticket: Long, isCurrent: () -> Boolean): String {
        localSession(accountId, deviceId)
        val host = tunnelRenewalHost(accountId, ticket, isCurrent)
        val guest = guestCredential(accountId)
        return try {
            if (guest != null) sessionRenewal.guestAccessHoldingTunnel(accountId, guest, host)
            else sessionRenewal.accessHoldingTunnel(accountId, host)
        } catch (refused: SessionRenewalException) {
            throw sessionRenewalFailure(refused)
        }
    }

    /**
     * Under the tunnel mutex, after the API refused [refused] (401), the access sessionForApi gave:
     * the access to present once more when a rotation explains that refusal, never waiting for R
     * (SessionRenewal.accessAfterRefusal). Null: the refusal stands. A rotation that may be in
     * flight elsewhere, or a resumed request left unanswered, fails as the absence of network. A
     * guest's session, which only its credential renews, is opened again once.
     */
    private suspend fun sessionAfterRefusal(accountId: String, deviceId: String, ticket: Long, refused: String,
        isCurrent: () -> Boolean): String? {
        localSession(accountId, deviceId)
        val host = tunnelRenewalHost(accountId, ticket, isCurrent)
        val guest = guestCredential(accountId)
        return try {
            if (guest != null) sessionRenewal.guestAccessHoldingTunnel(accountId, guest, host, refusedAccess = refused)
            else sessionRenewal.accessAfterRefusal(accountId, host, refused)
        } catch (failure: SessionRenewalException) {
            throw sessionRenewalFailure(failure)
        }
    }

    private fun sessionRenewalFailure(refused: SessionRenewalException) = VpnNativeException(
        if (refused.code == SessionRenewalException.UNAVAILABLE) "network_unavailable" else "openvpn_renewal_required", refused)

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
        if (usableSession(profile.accountId, session) == null) throw VpnNativeException("system_vpn_resume_session_invalid")
        // An automatic renewal replaced the identity the record names: only this proven
        // connection can name the new one, and the failure-recovery budget stays as it was.
        val completes = restoring && renewedRecoveryConsumed == null && !replacePrimary
        val identity = if (completes && !(wireGuardAmnezia && profile.wireGuardRequest?.transport == WireGuardTransport.AUTO)) {
            localIdentity(profile)
        } else when (profile.protocol) {
            VpnProtocol.WIREGUARD -> provenWireGuardIdentity(profile)
            VpnProtocol.OPENVPN -> openVpn.currentConnectionIdentityFingerprint(profile.accountId, profile.deviceId)
        }
        try {
            if (completes) {
                if (resumeRegistry.complete(session, identity, givenBack = deviceStopping) == null) throw VpnNativeException("system_vpn_resume_identity_changed")
            } else {
                // A restart with a newly prepared primary still needs its original reservation.
                val consumed = if (replacePrimary) {
                    val saved = resumeRegistry.snapshot()?.takeIf {
                        heldByRestore(it) && it.profile.automaticAmnezia &&
                            it.profile.deviceId == profile.deviceId && it.profile.accountId == profile.accountId &&
                            it.profile.locationId == profile.locationId && localIdentity(it.profile) == it.identityFingerprint &&
                            usableSession(profile.accountId, session)?.fingerprint == it.sessionFingerprint
                    } ?: throw VpnNativeException("system_vpn_resume_identity_changed")
                    saved.recoveryConsumed
                } else renewedRecoveryConsumed ?: false
                // Write the tile first: a failed durable resume write never arms a restart.
                quickTileProfiles.write(profile, identity.takeIf { profile.protocol == VpnProtocol.OPENVPN })
                resumeRegistry.arm(profile, session, identity, consumed)
            }
            resumeState = ResumeState.READY
            resumeError = null
            resumeStorageFailure = false
            provenConnectionProfile = profile
        } catch (error: Exception) {
            resumeStorageFailed(error)
            throw error
        }
    }

    /**
     * What is shown, as far as a system start without a tunnel of this app is concerned. SHOWN: that
     * start's own state (its wait, the attempts it makes, the ERROR of a restore that keeps its host),
     * from its publication until a state replaces it, which may come long after the start itself
     * (systemStartInFlight): its cleanup stops the waiting host before its IDLE, and the host of a
     * restore that failed for good stays for Android's permanent VPN. ENDED: the IDLE that replaced
     * it, until anything else is published (a stop Flutter sent while it still showed SHOWN).
     */
    private enum class RestoreView { NONE, SHOWN, ENDED }

    /**
     * Under stateLock: the RestoreView of a state published now. [restore]: the system start publishes
     * its own state without a tunnel. The attempts of a start still running keep SHOWN; an IDLE ends
     * it, and the IDLEs that follow stay ENDED; a CONNECTED replaces it, and so does any other state
     * once that start no longer runs (a command, a host loss and a session end each end it first,
     * cancelSystemStart).
     */
    private fun nextRestoreView(status: VpnStatus, restore: Boolean): RestoreView = when {
        restore -> RestoreView.SHOWN
        status == VpnStatus.IDLE -> if (restoreView == RestoreView.NONE) RestoreView.NONE else RestoreView.ENDED
        status != VpnStatus.CONNECTED && restoreView == RestoreView.SHOWN && systemStartInFlight -> RestoreView.SHOWN
        else -> RestoreView.NONE
    }

    /**
     * Any thread: what is shown has no tunnel the settings could stop, a system start's own (it still
     * runs, or what it showed without a tunnel is still shown, or the IDLE that ended it is). Android
     * answers nothing true of the permanent VPN before a VPN is established, and nothing at all once
     * the waiting host is gone: a user stop (the app's disconnectByUser, the tile's click) ends that
     * start in the app instead of sending the user to Android's VPN settings, and nothing is restored
     * afterwards. Anything else follows userStopOpensSettings. A connected tunnel, or an engine a
     * failed stop kept, follows Android's own answer for the host, not the published flags, which say
     * « unknown » once that tunnel's VPN is no longer held established (an unconfirmed stop, a
     * recovery without its interface). Flutter sends every such stop here (an error that may still
     * hold a tunnel, a tunnel recovery): off, the stop is made, or tried again, in the app; on, or
     * unknown, in Android's VPN settings. An OpenVPN recovery whose VPN is no longer established is
     * the exception: Android answers its host false knowing nothing, for the permanent VPN as for any
     * other, and what the app can know of the permanent VPN decides instead (recoveryPermanentVpn).
     * Known limit: the ERROR of an engine an unconfirmed stop kept, its interface gone, still follows
     * Android's false (the app has an engine left to stop there, which the settings would not do).
     * So does, on Android 8 and 9, the ERROR of a restore that no longer runs: the app cannot stop the
     * host it kept there (SharedVpnHost.stopIfNotPermanent stops nothing below Android 10), and
     * Android's answer is unknown, so its VPN settings, as before that ERROR was tracked. While the
     * restore runs, a stop in the app is the rule on every version: it is what keeps the restore from
     * going on.
     */
    internal fun userStopEndsSystemRestore(): Boolean = synchronized(stateLock) {
        currentState.status != VpnStatus.CONNECTED && (systemStartInFlight ||
            restoreView != RestoreView.NONE && activeProtocol == null &&
            (currentState.status != VpnStatus.ERROR || Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q))
    }

    /**
     * Main thread, once userStopEndsSystemRestore has not ended a system start's state in the app: a
     * user stop (the app's disconnectByUser, the tile's click) is sent to Android's VPN settings rather
     * than made in the app, the permanent VPN on or unknown (userStopPermanentVpn). Where those
     * settings cannot open, the app's stop is made in the app (sendToVpnSettings); the tile's click
     * only refreshes the tile there (known limit).
     */
    internal fun userStopOpensSettings(): Boolean = userStopRequiresSettings(userStopPermanentVpn())

    /**
     * Any thread: the permanent VPN as a user stop of what is shown reads it. Android's own answer for
     * the running host (unknown without one, and below Android 10, where the app stops no host). During
     * an OpenVPN recovery whose VPN is no longer established (Core stopped, or being stopped, without a
     * copy of its interface, that stop unconfirmed, or a failed restart that left no copy:
     * openVpnRecoveryShown, hostAnswers), Android answers its host
     * false knowing nothing, the permanent VPN's as any other's: that false is no answer, and what the
     * app can know decides (recoveryPermanentVpn). Where Android's VPN settings open, the host is then
     * never stopped on that false: the settings open, or the stop made in the app is one of a tunnel
     * the settings tell is not the permanent VPN's, whose host SharedVpnHost.stopIfNotPermanent may
     * stop. Where they cannot open (sendToVpnSettings), the stop is made in the app all the same, and
     * its host stops on that false, a permanent VPN's too (one a device without those settings has
     * only through a device policy or adb). Nothing else changes: an explicit connection's handshake,
     * a connected tunnel, a recovery that keeps its interface and an engine an unconfirmed stop kept
     * follow Android's answer.
     */
    internal fun userStopPermanentVpn(): Boolean? {
        val recovery = openVpnRecoveryShown()
        val (host, established) = hostAnswers()
        return if (host.first == false && recovery && !established) recoveryPermanentVpn() else host.first
    }

    /** What is shown is the OpenVPN recovery of the tunnel the bridge holds (« Reconnexion… »). */
    private fun openVpnRecoveryShown(): Boolean = activeProtocol == VpnProtocol.OPENVPN &&
        synchronized(stateLock) { currentState }.let {
            it.status == VpnStatus.CONNECTING && it.protocol == VpnProtocol.OPENVPN && it.messageCode == OPENVPN_RECONNECTING
        }

    /**
     * The permanent VPN for the user stop of an OpenVPN recovery with no VPN established, where
     * Android's answer tells nothing (userStopPermanentVpn). Android 10 and 11 let the app read the
     * permanent VPN app (alwaysOnSetting): this app, or unreadable, is « on ». Android 12+ let it read
     * the lockdown alone, set for whichever app is the permanent VPN (lockdownSetting): on, it is taken
     * for this app's, out of caution (another app's permanent VPN keeps this app from establishing
     * its own, and this tunnel's VPN was established up to its recovery). Without it, the answer
     * Android gave while this app's VPN was last established (alwaysOnWhileEstablished: the
     * recovered tunnel's CONNECTED and its samples), or unknown if none was ever read: a recovery
     * without a permanent VPN is still stopped in the app, never sent to the settings. Known limit: a
     * permanent VPN without lockdown chosen or dropped in Android's settings during the recovery is
     * read as it was before.
     */
    private fun recoveryPermanentVpn(): Boolean? = when {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S -> alwaysOnSetting() != false
        lockdownSetting() == true -> true
        else -> alwaysOnWhileEstablished
    }

    /**
     * [restoreShown]: whether the state being published is a system start's own without a tunnel
     * (publishState); null for a read of what is shown now (RestoreView.SHOWN).
     */
    private fun systemProtectionSnapshot(refresh: Boolean = false, restoreShown: Boolean? = null): Map<String, Any?> {
        if (refresh && !systemStartInFlight && !resumeStorageFailure) {
            // The app reads this just before its own stop: with a tunnel up, it waits for no storage. One that
            // refuses for a moment says nothing new either: this process alone writes that record.
            val tunnelUp = activeProtocol != null
            try {
                val record = if (tunnelUp) StoragePatience.atOnce(resumeRegistry::snapshot) else resumeRegistry.snapshot()
                resumeState = when (record?.status) {
                    SystemVpnResumeStatus.READY -> ResumeState.READY
                    SystemVpnResumeStatus.RESERVED, SystemVpnResumeStatus.BLOCKED -> ResumeState.BLOCKED
                    else -> ResumeState.UNAVAILABLE
                }
                resumeError = record?.errorCode ?: if (record?.status == SystemVpnResumeStatus.RESERVED) "system_vpn_resume_blocked" else null
            } catch (error: Exception) {
                if (!tunnelUp || !error.isTransientStorageFailure()) {
                    resumeState = ResumeState.BLOCKED
                    resumeError = messageCode(error, "system_vpn_resume_corrupt")
                }
            }
        }
        // Android answers the host for an established VPN only: without one (no tunnel of this app, or
        // one still in its handshake, being stopped, or that lost its interface), a running host's false
        // is no answer (publishedSystemFlags), whoever left that host (a restore that keeps it, an
        // explicit connection's error, a plain disconnect) or holds it (a connection Core or WireGuard
        // has not proven yet), and the settings answer instead. So they do, even with no host left,
        // while what a system start shows without an established VPN is still shown (its cleanup). The
        // notification reads the same lockdown (lockdownBlocksTraffic). A false Android gave once a stop
        // had begun is no answer either, even to a read that found the VPN established before asking
        // (hostAnswers).
        val shown = restoreShown ?: synchronized(stateLock) { restoreView == RestoreView.SHOWN }
        val (host, tunnel) = hostAnswers()
        val flags = publishedSystemFlags(host,
            tunnel = tunnel, restoreWithoutTunnel = (systemStartInFlight || shown) && !tunnel,
            alwaysOnSetting = ::alwaysOnSetting, lockdownSetting = ::lockdownSetting)
        return mapOf("always_on" to flags.first, "lockdown" to flags.second,
            "resume_state" to resumeState.wireValue, "resume_error" to resumeError)
    }

    /**
     * Any thread: the tunnel of this app has a VPN Android established (see establishedTunnel). Only
     * then does a false of the running host (isAlwaysOn, isLockdownEnabled) tell anything: Android
     * answers through VpnManagerService.getVpnIfOwner, which finds no VPN of this app until it runs
     * with its interface (Vpn.getUnderlyingNetworkInfo).
     */
    private fun vpnEstablished(): Boolean =
        activeProtocol != null && establishedTunnel.get() == tunnelInstanceEpoch.get()

    /** The established VPN of the current tunnel may go from here (a stop begins, its interface or host is gone). */
    private fun vpnNoLongerEstablished() = establishedTunnel.set(NO_ESTABLISHED_TUNNEL)

    /**
     * Any thread, no lock: Android's answers for the running host (SharedVpnHost.systemFlags: isAlwaysOn,
     * isLockdownEnabled; unknown without one or below Android 10), and whether its false tells anything:
     * the VPN of the same tunnel instance was established both before Android was asked and once it had
     * answered. The read before asking keeps a false Android gave before the VPN was established (during
     * a handshake) from counting once its CONNECTED marked it; the read after, a false Android gave once
     * its end was marked. Each end the bridge makes is marked (vpnNoLongerEstablished) before it stops the
     * engine that holds the interface, a recovery's stop of a Core that holds the only descriptor (no
     * copy of the interface) included; a host loss is marked as Android reports it (captureHostLoss).
     * Known limits, where a false Android gave in between still counts: an unconfirmed engine stop that
     * releases the retained copy itself (a recovery's stop of the interrupted engine, or the stop of its
     * restart's failed start) is marked once that stop or start has returned, as is a failed restart
     * whose establish() could not copy the interface Core then closes; Core ending its session on its own
     * without a copy of its interface, which the bridge learns of afterwards, until the recovery's stop of
     * that engine begins (second and third reviews of the seventh, 28/11).
     */
    private fun hostAnswers(): Pair<Pair<Boolean?, Boolean?>, Boolean> {
        val instance = establishedTunnel.get()
        val before = vpnEstablished()
        val host = runCatching { SharedVpnHost.systemFlags() }.getOrDefault(null to null)
        return host to (before && vpnEstablished() && establishedTunnel.get() == instance)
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

    /** A restore is under way and no host of this app keeps the process yet. Never waits: read from the main thread. */
    internal fun restartAwaitsHost(): Boolean = systemStartJob?.isActive == true && !SharedVpnHost.running()

    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
    private fun startSystemRestore(selfStarted: Boolean): Boolean = synchronized(systemStartLock) {
        if (activeProtocol != null) return@synchronized false
        // The app is stopping the host Android may just have started this on: started again once
        // that stop has ended, on a host of the app's own (endHostRelease).
        if (!selfStarted && hostReleaseInProgress) {
            deferredSystemStart = true
            return@synchronized true
        }
        val running = systemStartJob
        if (running?.isActive == true) {
            // Android's own start supersedes a process restart that has not reserved the
            // record: the host Android started is the one that restore needs.
            if (selfStarted || !processRestartUnreserved) return@synchronized false
            running.cancel()
        }
        // The wait a process restart shows is Android's start's to replace, or to end if it ends
        // first: the restart it supersedes, or one a command ended whose cleanup still runs, which
        // then leaves that wait to this start (a start replayed after its host's stop, for instance).
        val inherited: VpnState? = if (selfStarted) null else processRestartShown
        val epoch = tunnelRequestEpoch.get()
        val ticket = sessionLifecycle.ticket()
        // An explicit command may share this request epoch. Its admission, or
        // the end of a hold already admitted, ends this start's authority.
        val authority = explicitAdmissionEpoch.get()
        processRestartUnreserved = selfStarted
        restoreHasItsHost = !selfStarted
        restoreWithoutPermanentVpn = if (selfStarted) null else false
        systemStartInFlight = true
        recoveryIssue = null
        // ATOMIC: every start admitted here runs its cleanup, also one a command cancels before it
        // begins, so the wait it inherited is never left shown (third review of D1 and D2, 27/11). Its
        // body reads systemStartJob only under systemStartLock, held here until it is assigned.
        systemStartJob = operationScope.launch(start = CoroutineStart.ATOMIC) {
            val job = coroutineContext[Job]
            var profile: QuickTileProfile? = null
            var admitted: Long? = null
            var restored = false
            var restoring: VpnState? = inherited
            // Android started the boot path's host; a process restart starts its own.
            var hostStarted = !selfStarted
            // A process restart that found no network started the host to wait for one, record READY.
            var waitingHost = false
            // Android's host is already running. A process restart takes this mark when it starts
            // its waiting host. No publication since then means nothing else took over.
            var waitingSince = publicationSequence.get()
            // A start showed a wait (for a network, for the storage) on a host already there, the record READY.
            var readyWaitShown = false
            // While waiting, the user withdrew always-on or another VPN took over. This host
            // never established an interface, so Android need not revoke or destroy it.
            var relinquished = false
            var outcome = "superseded"
            // The restore's own ERROR, at its end or while its tries go on.
            fun showRestoreError(code: String) {
                val amnezia = if (activeProtocol == null) profile?.amnezia == true else wireGuardAmnezia
                emitState(VpnStatus.ERROR, activeProtocol ?: profile?.protocol, code,
                    restore = activeProtocol == null, amnezia = amnezia)
                // Stealth entries are imported by the app only: the user has to open it.
                WireGuardForegroundNotifier.startProtocol(appContext, activeProtocol ?: profile?.protocol,
                    VpnStatus.ERROR, requiresAction = trafficUnprotectedAfter(code),
                    openApp = code == STEALTH_ENTRIES_UNAVAILABLE, amnezia = amnezia)
            }
            try {
                // Credential-encrypted storage is never read before first unlock.
                awaitUserUnlock(epoch)
                awaitDeadTunnelGone(epoch, selfStarted)
                // Every start reserves only with a network, looked at under the tunnel mutex just
                // before. A process restart that lost it since its first look (review of D1, 27/11)
                // takes the wait with its host again, never a wait without a host, a state or the
                // restart armed. Android's own start waits on the host Android started, once every
                // check before the reservation has passed, and goes through them all again after.
                var reserved: SystemVpnResumeRecord? = null
                // The profile the restart's first look read: its network is the one the restart needs.
                var lookedAt: QuickTileProfile? = null
                // The profile a start waits for a network for on a host already there, the record READY.
                var readyWait: QuickTileProfile? = null
                // What this start shows now: its wait for a network, or its tries and pauses. Null: nothing yet.
                var waitShown: Boolean? = null
                // The accesses in a row the encrypted storage refused (storageRefusalPauseMillis), and what is told of them.
                var storageRefusals = 0
                var storage = LastingStorageFailure()
                // The ERROR of a storage that refuses even to take the reserved record back is what is shown.
                var refusalShown = false
                fun checkStillOurs() {
                    checkRequest(epoch)
                    sessionLifecycle.check(ticket)
                    if (activeProtocol != null || explicitAdmissionEpoch.get() != authority) {
                        throw CancellationException("system_vpn_start_superseded")
                    }
                }
                // What this start shows between its attempts (« Reconnexion… »), or while it waits for a
                // network ([waiting]: its record waiting_network, which the tile reads, and the notification
                // says « En attente de réseau », campaign 28/11, E1), before its reservation (Android's
                // own start, the record READY) as after it. Never during a pause with a network.
                fun showRestoreStep(waiting: Boolean) {
                    // Not read yet when the storage refused the record itself.
                    val shown = profile
                    // No tunnel holds traffic back yet: unless Android blocks it, it is not protected.
                    // Read before the lock: with no VPN established, the setting answers it.
                    val unprotected = trafficUnprotected()
                    synchronized(systemStartLock) {
                        // Android's own start supersedes a restart that has not reserved: it shows its own.
                        if (systemStartJob !== job) throw CancellationException("system_vpn_start_superseded")
                        checkRequest(epoch)
                        sessionLifecycle.check(ticket)
                        if (explicitAdmissionEpoch.get() != authority) throw CancellationException("system_vpn_start_superseded")
                        resumeState = if (waiting) ResumeState.WAITING_NETWORK else ResumeState.RESTORING
                        resumeError = null
                        refusalShown = false
                        emitState(VpnStatus.CONNECTING, shown?.protocol, "system_vpn_restoring", restore = true, amnezia = shown?.amnezia == true)
                        restoring = synchronized(stateLock) { currentState }
                        if (processRestartUnreserved) processRestartShown = restoring
                        waitShown = waiting
                        WireGuardForegroundNotifier.startProtocol(appContext, shown?.protocol, VpnStatus.CONNECTING,
                            requiresAction = unprotected, isWaitingForNetwork = waiting, amnezia = shown?.amnezia == true)
                    }
                }
                // Nothing is reserved while this start waits on a host already there: the record stays READY and the
                // restart armed, so a death or a shutdown meanwhile is restored by the next start.
                fun armReadyWait() {
                    synchronized(systemStartLock) {
                        if (systemStartJob !== job) throw CancellationException("system_vpn_start_superseded")
                        if (selfStarted) processRestartWaiting = true else systemStartReadyWait = job
                    }
                    readyWaitShown = true
                    resumeArmedInStorage = true
                    syncProcessRestart()
                }
                // Under the tunnel mutex. A process restart waits before it reserves anything, for a network
                // (D1, campaign 26/11) or for a storage that refused one access: for as long as it takes, its
                // host in the foreground, so Android neither idles nor freezes the process and lifts its network
                // blocks (Doze, Battery Saver). A death meanwhile leaves the record READY and the restart
                // armed, and is restored the same way. Returns whether that host was late.
                suspend fun holdWaitingHost(forNetwork: Boolean): Boolean {
                    val protocol = profile?.protocol
                    val amnezia = profile?.amnezia == true
                    try {
                        // No tunnel holds traffic back: unless Android blocks it, it is not protected.
                        // A wait for a network says so (campaign 28/11, E1).
                        WireGuardForegroundNotifier.startProtocol(appContext, protocol, VpnStatus.CONNECTING,
                            requiresAction = trafficUnprotected(), isWaitingForNetwork = forNetwork, amnezia = amnezia)
                        SharedVpnHost.start(appContext)
                        restoreHasItsHost = true
                    } catch (error: Exception) {
                        runCatching { WireGuardForegroundNotifier.startProtocol(appContext, null, VpnStatus.IDLE) }
                        throw ProcessRestartSkip(messageCode(error, "vpn_host_unavailable"))
                    }
                    waitingHost = true
                    waitingSince = publicationSequence.get()
                    // In the foreground before arming: an idle uid may not start the sentinel.
                    val lateHost = !SharedVpnHost.awaitRunning(HOST_RUNNING_WAIT_MS)
                    synchronized(systemStartLock) {
                        // Android's own start supersedes this unreserved restart: the host is its own.
                        if (systemStartJob !== job) throw CancellationException("system_vpn_start_superseded")
                        checkRequest(epoch)
                        sessionLifecycle.check(ticket)
                        if (explicitAdmissionEpoch.get() != authority) throw CancellationException("system_vpn_start_superseded")
                        resumeState = if (forNetwork) ResumeState.WAITING_NETWORK else ResumeState.RESTORING
                        emitState(VpnStatus.CONNECTING, protocol, "system_vpn_restoring", restore = true, amnezia = amnezia)
                        restoring = synchronized(stateLock) { currentState }
                        processRestartShown = restoring
                        processRestartWaiting = true
                        waitShown = forNetwork
                    }
                    resumeArmedInStorage = true
                    syncProcessRestart()
                    Log.i(LOG_TAG, "Permanent VPN process restart: waiting for " + if (forNetwork) "a network" else "the storage")
                    // Fixed text: the device proof that the sentinel's start may have been refused.
                    if (lateHost) Log.w(LOG_TAG, "Permanent VPN process restart: host late, armed again once it runs")
                    return lateHost
                }
                // Nothing reserved yet and [error] is a storage that refused one access: every check starts again after
                // a pause, on this start's host. False: another failure, or a storage that never answers.
                suspend fun waitedForStorage(error: Exception): Boolean {
                    if (!storageRefused(error)) return false
                    val pause = storageRefusalPauseMillis(++storageRefusals) ?: return false
                    val lateHost = withTunnelOperation {
                        checkStillOurs()
                        val told = recoveryIssue
                        recoveryIssue = storage.after(storageRefusalCode(error))
                        if (selfStarted && !waitingHost) return@withTunnelOperation holdWaitingHost(forNetwork = false)
                        if (waitShown != false || recoveryIssue != told) showRestoreStep(waiting = false)
                        armReadyWait()
                        false
                    }
                    Log.i(LOG_TAG, "System VPN restore: the storage refused an access, trying again")
                    val rearm = if (lateHost) armOnceHostRuns() else null
                    try { physicalNetworkSignal.pause(pause) } finally { rearm?.cancel() }
                    return true
                }
                while (reserved == null) {
                    if (selfStarted && !waitingHost) {
                        // Read-only: no write, no state, no notification, no prepare and no host
                        // until the record, the account, the consent and the permanent VPN allow a restore.
                        try {
                            // The host was not yet in the foreground when the restart armed: armed again once it is.
                            var lateHost = false
                            // The profile that wait is for: its network is the one it waits for.
                            var waitingFor: QuickTileProfile? = null
                            StoragePatience.afterRefusal(storageRefusals > 0) { withTunnelOperation {
                                val saved = checkProcessRestartEligible(epoch, ticket, authority)
                                lookedAt = saved.profile
                                profile = saved.profile
                                // The record just read is READY: the restart stays armed while this waits.
                                if (!restoreHasNetwork(saved.profile)) {
                                    waitingFor = saved.profile
                                    lateHost = holdWaitingHost(forNetwork = true)
                                }
                            } }
                            val rearm = if (lateHost) armOnceHostRuns() else null
                            // Only a restart that found no network waits, with its host: one that found a
                            // network goes on to the reservation, which looks at it again.
                            if (waitingHost) try {
                                // No deadline: a command, a session end or Android's own start ends it. The
                                // reservation below checks everything again: the wait may have lasted hours.
                                awaitSystemVpnNetwork(
                                    isCurrent = {
                                        tunnelRequestEpoch.get() == epoch && sessionLifecycle.isCurrent(ticket) &&
                                            explicitAdmissionEpoch.get() == authority
                                    },
                                    hasNetwork = { waitingFor?.let(::restoreHasNetwork) ?: openVpn.hasUsableNetwork() },
                                    signal = physicalNetworkSignal,
                                )
                            } finally {
                                rearm?.cancel()
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (skip: ProcessRestartSkip) {
                            throw skip
                        } catch (error: Exception) {
                            if (!waitedForStorage(error)) throw ProcessRestartSkip(messageCode(error, "system_vpn_resume_failed"))
                        }
                    }
                    reserved = try { StoragePatience.afterRefusal(storageRefusals > 0) { withTunnelOperation {
                        checkRequest(epoch)
                        sessionLifecycle.check(ticket)
                        // A queued system start may arrive behind a successful
                        // explicit start. It does not own that engine's cleanup.
                        if (activeProtocol != null || explicitAdmissionEpoch.get() != authority) {
                            throw CancellationException("system_vpn_start_superseded")
                        }
                        // The network its first look found, gone since: back to that look, which starts
                        // the host, shows the wait and arms the restart. Nothing is read or written yet.
                        if (selfStarted && !waitingHost && !(lookedAt?.let(::restoreHasNetwork) ?: openVpn.hasUsableNetwork())) {
                            return@withTunnelOperation null
                        }
                        systemRestoreInstance = -1L
                        // Its own at its last try, or the one of a restart it replaces or follows.
                        if (!returnReservation()) throw SecureStorageException("secure_storage_write_failed")
                        val saved = resumeRegistry.snapshot() ?: throw VpnNativeException("system_vpn_resume_unavailable")
                        if (!saved.isResumable) throw VpnNativeException(saved.errorCode ?: "system_vpn_resume_blocked")
                        profile = saved.profile
                        val session = localSession(saved.profile)
                        val identity = localIdentity(saved.profile)
                        // A process restart checks again what checkProcessRestartEligible read before its
                        // network wait, which may have lasted hours: the consent, then another app's VPN,
                        // which prepare() would revoke, and the permanent VPN where Android tells it.
                        if (selfStarted && !vpnDisclosureAccepted()) throw VpnNativeException("vpn_disclosure_required")
                        // Even the first prepare of Android's own start can follow a long wait
                        // for the user to unlock or the tunnel mutex to become available.
                        checkPermanentVpnStillOurs()
                        ensureVpnAuthorized(publishFailure = !selfStarted)
                        // Android's own start without a network (audit 9/12, A3): nothing is reserved before one.
                        // It reserved at once, then waited: a shutdown or a death during that wait left
                        // RESERVED, which the next boot refuses for good. It now waits with the record
                        // READY, on the host Android started, the restart armed as for a waiting restart:
                        // the next start, whoever sends it, restores. The fingerprints of the session and
                        // of the identity are compared by the reservation alone: one that changed is told
                        // once the network is back. So does a process restart that already waited on its own
                        // host, for the storage or for a network gone again since.
                        if ((!selfStarted || waitingHost) && !restoreHasNetwork(saved.profile)) {
                            // The storage answered every read: what it refuses after this wait is counted anew.
                            storageRefusals = 0
                            storage = LastingStorageFailure()
                            recoveryIssue = null
                            if (waitShown != true) {
                                showRestoreStep(waiting = true)
                                // The record just read is READY: the restart stays armed while this waits.
                                armReadyWait()
                                Log.i(LOG_TAG, "Permanent VPN system start: waiting for a network")
                            }
                            readyWait = saved.profile
                            return@withTunnelOperation null
                        }
                        // Reserving from here: the write of RESERVED disarms the restart (noteDurableResume).
                        if (!selfStarted) synchronized(systemStartLock) {
                            if (systemStartReadyWait === job) systemStartReadyWait = null
                        }
                        if (selfStarted) synchronized(systemStartLock) {
                            // One step: before it, Android's own start supersedes this restart with
                            // nothing written; after it, that start finds this restart reserving.
                            if (systemStartJob !== job) throw CancellationException("system_vpn_start_superseded")
                            processRestartUnreserved = false
                            // Reserved from here: a death no longer restores, RESERVED is never retried.
                            processRestartWaiting = false
                        }
                        // A reservation refused (identity changed) or not written (Keystore) leaves the
                        // record as it was: the restart gives way to Android's own start again, which
                        // reads that record itself, so RESERVED is still never retried.
                        val reservation = try {
                            resumeRegistry.reserve(session, identity)
                        } catch (error: Exception) {
                            // Not written, yet this process may read it back, where the disk alone refused it:
                            // neither Android's own start nor this one is to take it for an interrupted restore.
                            if (storageRefused(error)) dropReservation(saved)
                            if (selfStarted) giveWayToSystemStart(job)
                            throw error
                        } ?: run {
                            if (selfStarted) giveWayToSystemStart(job)
                            throw VpnNativeException("system_vpn_resume_identity_changed")
                        }
                        if (selfStarted) {
                            // Reserved before the host: a death from here on leaves RESERVED, which
                            // is never retried. A refused host start gives the record back.
                            try {
                                WireGuardForegroundNotifier.startProtocol(appContext, saved.profile.protocol, VpnStatus.CONNECTING,
                                    amnezia = saved.profile.amnezia)
                                SharedVpnHost.start(appContext)
                                restoreHasItsHost = true
                            } catch (error: Exception) {
                                dropReservation(reservation)
                                giveWayToSystemStart(job)
                                // A skipped restart shows nothing: no host ever gets this reconnecting text.
                                runCatching { WireGuardForegroundNotifier.startProtocol(appContext, null, VpnStatus.IDLE) }
                                throw ProcessRestartSkip(messageCode(error, "vpn_host_unavailable"))
                            }
                            hostStarted = true
                            Log.i(LOG_TAG, "Permanent VPN process restart: restoring")
                        }
                        // A rejected or superseded callback must not invalidate tile
                        // publications. Keep explicit command epochs untouched: a
                        // queued user stop must still stop an automatic connection.
                        synchronized(systemStartLock) {
                            checkRequest(epoch)
                            sessionLifecycle.check(ticket)
                            admitted = systemStartPublicationEpoch.incrementAndGet()
                        }
                        reservation
                    } } } catch (error: Exception) {
                        if (!waitedForStorage(error)) throw error
                        null
                    }
                    // A start that found no network waits for one outside the tunnel mutex,
                    // nothing reserved or admitted. No deadline: a command, a session end or the loss of
                    // its host ends it. The reservation above then checks everything again (the wait may
                    // have lasted hours), the network included.
                    val awaited = readyWait
                    if (reserved == null && awaited != null) {
                        readyWait = null
                        awaitSystemVpnNetwork(
                            isCurrent = {
                                tunnelRequestEpoch.get() == epoch && sessionLifecycle.isCurrent(ticket) &&
                                    explicitAdmissionEpoch.get() == authority
                            },
                            hasNetwork = { restoreHasNetwork(awaited) },
                            signal = physicalNetworkSignal,
                        )
                    }
                }
                val target = reserved.profile
                storageRefusals = 0
                storage = LastingStorageFailure()
                recoveryIssue = null
                // Counted again from the first once the network came back or changed.
                // OpenVPN raises its tunnel once connected only: its tries hold no other app back.
                val sparing = target.protocol == VpnProtocol.WIREGUARD
                val backoff = ReconnectBackoff({ if (sparing) UpdateNotes.cutNetwork(appContext) else null }) { physicalNetworkSignal.changeCount }
                reservedBy = job
                giveBackAsDeviceStops()
                var nextPause: Long? = null
                while (true) {
                    // Without a usable network it waits for one; with one, it tries now or after its pause.
                    var waiting = !restoreHasNetwork(target)
                    if (!refusalShown) showRestoreStep(waiting)
                    nextPause?.let {
                        if (sparing && it == ReconnectBackoff.CUT_NETWORK_PAUSE_MS) pauseCutNetwork(it, backoff.tried)
                        else pauseReconnection(target.accountId, target.deviceId, it)
                    }
                    // For as long as it takes: from here the record stays reserved (a network lost after
                    // the reservation, or between two attempts), unless a try gave it back below, and a
                    // command or a session end cancels this start.
                    val waited = awaitSystemVpnNetwork(
                        isCurrent = {
                            tunnelRequestEpoch.get() == epoch && sessionLifecycle.isCurrent(ticket) &&
                                explicitAdmissionEpoch.get() == authority
                        },
                        hasNetwork = { restoreHasNetwork(target) },
                        signal = physicalNetworkSignal,
                        // The network gone since that look (during the pause): the wait is shown as it begins.
                        onWaiting = { if (!waiting) { waiting = true; showRestoreStep(waiting = true) } },
                    )
                    val heldBack = letDeviceStop()
                    synchronized(systemStartLock) {
                        checkRequest(epoch)
                        sessionLifecycle.check(ticket)
                        if (explicitAdmissionEpoch.get() != authority) throw CancellationException("system_vpn_start_superseded")
                        if (!refusalShown) resumeState = ResumeState.RESTORING
                    }
                    // The network back after a wait it showed: the restore says so before it tries.
                    if (waiting) showRestoreStep(waiting = false)
                    try {
                        StoragePatience.afterRefusal(storageRefusals > 0) {
                            // Each new try reserves again first (reserveAgain): the last one may have left the record READY,
                            // and no tunnel is raised while that record cannot be written.
                            if (nextPause != null || heldBack) withTunnelOperation {
                                checkStillOurs()
                                resumeRegistry.reserveAgain(reserved)
                                giveBackAsDeviceStops()
                            }
                            if (refusalShown) showRestoreStep(waiting = false)
                            when (target.protocol) {
                                VpnProtocol.WIREGUARD -> connectWireGuard(target.wireGuardRequest
                                    ?: throw VpnNativeException("system_vpn_resume_corrupt"), ticket, epoch, restoring = true,
                                    systemAuthority = authority)
                                VpnProtocol.OPENVPN -> reconnectOpenVpn(target, ticket, epoch, restoring = true,
                                    recoveryConsumed = reserved.recoveryConsumed, systemAuthority = authority)
                            }
                        }
                        break
                    } catch (error: Exception) {
                        if (storageRefused(error)) {
                            // It lasts: the restore says so and ends, its reservation given back first. One no
                            // write can give back would be refused by every later start: it says so and goes on trying.
                            recoveryIssue = storage.after(storageRefusalCode(error))
                            nextPause = storageRefusalPauseMillis(++storageRefusals)
                            if (nextPause == null) {
                                val givenBack = withTunnelOperation {
                                    checkStillOurs()
                                    StoragePatience.atOnce {
                                        reservationGivenBack(reserved, restoreRenewal?.takeIf { it.admission == admitted })
                                    }.also {
                                        if (it || refusalShown) return@also
                                        showRestoreError(showStorageRefusal(error))
                                        restoring = synchronized(stateLock) { currentState }
                                        refusalShown = true
                                    }
                                }
                                if (givenBack) throw error
                                nextPause = reconnectBackoffMillis(storageRefusals)
                            }
                            Log.i(LOG_TAG, "System VPN restore: the storage refused an access, trying again")
                            continue
                        }
                        // No path to the server yet: the same start again after a network change
                        // or a bounded pause, instead of blocking the record. A renewal the API
                        // holds (429) waits for its Retry-After.
                        if (error !is VpnNativeException || !startFailureIsTransient(error.code)) throw error
                        storageRefusals = 0
                        Log.i(LOG_TAG, "System VPN restore: ${error.code}, trying again")
                        recoveryIssue = storage.after(error.code)
                        nextPause = renewalRetryAfterMillis(target, error.code) ?: backoff.next(waited)
                        // The user is then told to restart the device (UpdateNotes): Android's own start would find
                        // this record RESERVED and refuse it. READY meanwhile, it is reserved again by the next try.
                        if (UpdateNotes.networkMaybeCut(appContext)) withTunnelOperation {
                            checkStillOurs()
                            reservationGivenBack(reserved, restoreRenewal?.takeIf { it.admission == admitted })
                        }
                    }
                }
                restored = true
                outcome = "restored"
            } catch (skip: ProcessRestartSkip) {
                // Android's host may need releasing even before the first wait was shown.
                relinquished = !selfStarted || admitted != null
                outcome = "skipped " + skip.code
            } catch (_: CancellationException) {
                // A replacing operation owns shutdown and durable invalidation.
            } catch (error: Exception) {
                // A storage that never answered is said with the host that waited for it, and its notification.
                if (waitingHost && storageRefused(error)) hostStarted = true
                // Before its own host, a process restart blocks nothing and shows nothing: the
                // record stays READY for a reboot or an explicit connect.
                if (!hostStarted) {
                    outcome = "skipped " + messageCode(error, "system_vpn_resume_failed")
                } else withContext(NonCancellable) { withTunnelOperation {
                    outcome = "failed"
                    if (tunnelRequestEpoch.get() != epoch || !sessionLifecycle.isCurrent(ticket) ||
                        explicitAdmissionEpoch.get() != authority) return@withTunnelOperation
                    var code = messageCode(error, "system_vpn_resume_failed")
                    var failure = error
                    // Stop only an engine this restoration started.
                    if (activeProtocol != null && tunnelInstanceEpoch.get() == systemRestoreInstance) {
                        try { disconnectLocked(userInitiated = false) }
                        catch (stopError: Exception) { code = messageCode(stopError, code); failure = stopError }
                    }
                    code = if (storageRefused(failure)) showStorageRefusal(failure) else blockResume(code)
                    // Its host stays for Android's permanent VPN, which answers it nothing true: this
                    // ERROR is the restore's own until a state replaces it (RestoreView.SHOWN), and a
                    // user stop follows it as it followed the wait (below Android 10, once this restore
                    // no longer runs, Android's VPN settings: userStopEndsSystemRestore). The flags never
                    // take that host's false (publishedSystemFlags), neither for this ERROR nor for what
                    // replaces it. An engine a failed stop kept may still hold a TUN (restore false),
                    // though the view would change nothing there: a user stop follows Android's answer
                    // (userStopEndsSystemRestore), the flags what is known of an engine being stopped (no
                    // VPN established: vpnEstablished), and the wait's SHOWN stays while this restore
                    // runs (nextRestoreView).
                    showRestoreError(code)
                } }
            } finally {
                val orphan = synchronized(systemStartLock) {
                    // A restart that has not reserved still gives way to Android's own start until the
                    // end of this cleanup (processRestartUnreserved, cleared below): a start Android
                    // sends meanwhile supersedes it, and this cleanup then neither shows IDLE nor stops
                    // the host that start received (review of D1 and D2, 27/11).
                    if (tunnelRequestEpoch.get() == epoch && systemStartJob === job) systemStartInFlight = false
                    // A process restart waits so, one per process; Android's own start by its job: the
                    // cleanup of one a command ended never clears the wait of the start that followed.
                    if (selfStarted) processRestartWaiting = false
                    if (systemStartReadyWait === job) systemStartReadyWait = null
                    admitted?.let { if (!restored && systemStartPublicationEpoch.get() == it) releasedSystemStartEpoch.set(it) }
                    restoring.takeIf { !restored }
                }
                // A command may cancel this start without publishing (prepare,
                // storage or identity work): never leave its CONNECTING
                // "system_vpn_restoring" as the final state (A08-vpn-bridge-02),
                // nor the PREPARING or CONNECTING of an attempt it cut short,
                // unless a newer system start shows its own: Android's start that
                // superseded a waiting restart replaces the wait without an IDLE
                // in between, and ends it as its own if it ends first.
                if (orphan != null || relinquished || waitingHost && !restored) withContext(NonCancellable) { withTunnelOperation {
                    val shown = synchronized(stateLock) { currentState }
                    // What this cleanup ends with IDLE: what this start showed, or the PREPARING or
                    // CONNECTING of an attempt it cut short.
                    val endsShown = orphan != null && activeProtocol == null && (shown === orphan ||
                        shown.status == VpnStatus.PREPARING || shown.status == VpnStatus.CONNECTING)
                    // The host this restart started only to wait for a network serves nothing once the
                    // wait ended without a tunnel, a restore or anything else to show: it stops, its
                    // notification with it (D2, campaign 26/11). Whoever ended the wait may have shown
                    // IDLE first (a plain disconnect keeps the host): the order of the two never matters.
                    // An explicit connection that took the host keeps it, connected or showing its error.
                    // Decided in one step with Android's own start (startSystemRestore): one sent from
                    // here to the end of the stop is deferred, then started again (endHostRelease).
                    // It stops before this cleanup's IDLE, which then says what is known without it, as
                    // getState reads it (third review of D1 and D2, 27/11).
                    val release = synchronized(systemStartLock) {
                        val stop = (waitingHost && !hostStarted || relinquished) && activeProtocol == null && !systemStartInFlight &&
                            !hostReleaseInProgress && (systemStartJob === job || systemStartJob?.isActive != true) &&
                            (endsShown || publicationSequence.get() == waitingSince ||
                                synchronized(stateLock) { currentState }.status == VpnStatus.IDLE)
                        // A new Android start during this stop may take over at endHostRelease.
                        if (stop && relinquished && systemStartJob === job) systemStartJob = null
                        if (stop) beginHostRelease() else null
                    }
                    if (release != null) {
                        try { SharedVpnHost.stopIfNotPermanent() } finally { endHostRelease(release) }
                    }
                    // The wait is over: what it showed of the record (waiting_network) is read again
                    // before anything is published, unless a newer start shows its own. So is the wait
                    // of a start that reserved nothing: its record may still be READY.
                    // A change during a later wait leaves an interrupted reservation, not READY.
                    if ((relinquished || (selfStarted && waitingHost || readyWaitShown && admitted == null) &&
                            (resumeState == ResumeState.WAITING_NETWORK || resumeState == ResumeState.RESTORING)) && !restored &&
                        synchronized(systemStartLock) { systemStartJob === job || systemStartJob?.isActive != true }) {
                        systemProtectionSnapshot(refresh = true)
                    }
                    // Decided and published in one step with Android's own start: one that superseded
                    // this start up to here (also the start replayed above) shows its own state, never
                    // an IDLE first; one that comes later finds IDLE, as any start after a stop
                    // (third review of D1 and D2, 27/11).
                    synchronized(systemStartLock) {
                        if (systemStartJob !== job && systemStartJob?.isActive == true || activeProtocol != null) return@synchronized
                        if (endsShown && synchronized(stateLock) { currentState } === shown) showIdleWithoutTunnelLocked()
                        else if (release != null) republishIdleAfterHostStop()
                    }
                } }
                // The host a dead process left must not keep its last notification either.
                if (selfStarted && !restored) withContext(NonCancellable) { releaseOrphanedHost() }
                synchronized(systemStartLock) {
                    if (systemStartJob === job) {
                        processRestartUnreserved = false
                        // Nothing of this start is left to give way: a start Android sends from here
                        // (this job still runs its last lines) is a new one, never refused (third
                        // review of D1 and D2, 27/11).
                        if (!restored) systemStartJob = null
                    }
                    if (selfStarted) processRestartShown = null
                    // Another start that runs takes the reservation back itself, or comes here in turn.
                    if (unreturnedReservation != null && systemStartJob?.isActive != true) giveReservationBackLater()
                }
                if (selfStarted) {
                    // Fixed text and native codes only: the device proof of this path.
                    Log.i(LOG_TAG, "Permanent VPN process restart: $outcome")
                    if (!restored) syncProcessRestart()
                }
                // Android's own start that armed the restart for its wait and ended without a tunnel:
                // the arming follows what is left (the record, the permanent VPN last seen).
                if (!selfStarted && readyWaitShown && !restored) syncProcessRestart()
            }
        }
        true
    }

    /**
     * The process restart [job] reserved nothing after all (its reservation refused or unwritten,
     * or the record given back): it gives way to Android's own start again until its cleanup ends,
     * as before its reservation (third review of D1 and D2, 27/11).
     */
    private fun giveWayToSystemStart(job: Job?) = synchronized(systemStartLock) {
        if (systemStartJob === job) processRestartUnreserved = true
    }

    /**
     * Under the tunnel mutex: the record [reservation] holds is READY again, on the disk too, naming the identity its
     * restore put in place ([renewal]). Left RESERVED, or naming another identity, every later start would refuse it: one
     * refused access is tried again at once. False: the storage refuses that too, and the caller tries again later.
     */
    private fun reservationGivenBack(reservation: SystemVpnResumeRecord, renewal: RestoreRenewal? = null): Boolean {
        repeat(2) {
            try {
                val inPlace = renewal?.run { if (stored) last else last.named(localIdentity(reservation.profile)) }
                resumeRegistry.release(inPlace?.let { reservation.renewed(it.identity, it.network) } ?: reservation)
                return true
            } catch (error: Exception) {
                if (!storageRefused(error)) throw error
            }
        }
        return false
    }

    /** Under the tunnel mutex: the start that holds [reservation] does not keep it. Given back now, or by whoever comes next. */
    private fun dropReservation(reservation: SystemVpnResumeRecord) {
        unreturnedReservation = reservation
        try { returnReservation() }
        catch (error: Exception) { reservationLost(error) }
    }

    /** Under the tunnel mutex, before a start reads the record: false while the storage refuses to take [unreturnedReservation] back. */
    private fun returnReservation(): Boolean {
        val reservation = unreturnedReservation ?: return true
        return reservationGivenBack(reservation).also { if (it) unreturnedReservation = null }
    }

    /** Lost for good, not refused for a moment (a corrupt value, a key that is gone): the next start reads the record and says so. */
    private fun reservationLost(error: Exception) {
        unreturnedReservation = null
        Log.w(LOG_TAG, "System VPN restore: record not given back, " + messageCode(error, "system_vpn_resume_failed"))
    }

    /**
     * Under systemStartLock, once no start runs: the storage is asked again after the same pauses, for as long as this
     * process lives, to take [unreturnedReservation] back. No part of the start that held it: that one has no host, or
     * has said its error, and its cleanup never waits for this. Nothing is shown, and any start or command goes first.
     */
    private fun giveReservationBackLater() {
        reservationReturn?.cancel()
        reservationReturn = operationScope.launch {
            var refusals = 0
            var returned = false
            while (!returned) {
                physicalNetworkSignal.pause(reconnectBackoffMillis(refusals++))
                returned = withTunnelOperation {
                    try { returnReservation() } catch (error: Exception) { reservationLost(error); true }
                }
            }
        }
    }

    private suspend fun awaitUserUnlock(epoch: Long) {
        while (!appContext.getSystemService(UserManager::class.java).isUserUnlocked) {
            checkRequest(epoch)
            delay(250)
        }
    }

    /**
     * A busy Android may list the VPN of this app's dead process for seconds after its end (3.6 s, VM Android 14,
     * 26/12/2026): the restore took it for another app's and gave up for good, without a word. It leaves by itself.
     * Another app's VPN is never waited for where Android tells them apart, from Android 11. Until that end, Android
     * may run a host again for that VPN: a process restart would start none of its own beside it, and lose it with it.
     */
    private suspend fun awaitDeadTunnelGone(epoch: Long, selfStarted: Boolean) {
        val end = SystemClock.uptimeMillis() + DEAD_TUNNEL_WAIT_MS
        while (SystemClock.uptimeMillis() < end && (selfStarted && SharedVpnHost.running() ||
                activeVpn().let { it == ActiveVpn.OWN || it == ActiveVpn.UNKNOWN })) {
            checkRequest(epoch)
            delay(100)
        }
    }

    /** Read-only, under the tunnel mutex: a process restart may restore only from here. Returns the READY record. */
    private fun checkProcessRestartEligible(epoch: Long, ticket: Long, authority: Long): SystemVpnResumeRecord {
        checkRequest(epoch)
        sessionLifecycle.check(ticket)
        if (activeProtocol != null || explicitAdmissionEpoch.get() != authority) {
            throw CancellationException("system_vpn_start_superseded")
        }
        // Before the first storage read, which may end this look: the later checks follow what it found.
        if (restoreWithoutPermanentVpn == null) restoreWithoutPermanentVpn = permanentVpnApp()?.isEmpty() == true
        val saved = resumeRegistry.snapshot()?.takeIf { it.isResumable }
            ?: throw VpnNativeException("system_vpn_resume_unavailable")
        localSession(saved.profile)
        localIdentity(saved.profile)
        if (!vpnDisclosureAccepted()) throw VpnNativeException("vpn_disclosure_required")
        checkPermanentVpnStillOurs()
        return saved
    }

    /**
     * Under the tunnel mutex, without a tunnel or a restore in flight: a VPN host record a dead
     * process left keeps that process's last notification (« Reconnexion… · trafic bloqué » with
     * no tunnel, campaign 26/11, D2) and its foreground service until it is stopped or reused.
     * SharedVpnHost stops only a record without a process, never a host of this one.
     */
    private suspend fun releaseOrphanedHost() = withTunnelOperation {
        val release = synchronized(systemStartLock) {
            if (activeProtocol == null && !systemStartInFlight && !hostReleaseInProgress) beginHostRelease() else null
        }
        if (release != null) {
            try { SharedVpnHost.releaseOrphanedHost(appContext) }
            catch (_: Exception) { /* Unreadable: the next process start tries again. */ }
            finally { endHostRelease(release) }
        }
    }

    /** A stop of a host by the app itself, from its start: the starts of Android received so far, and the request epoch. */
    private class HostRelease(val systemStarts: Long, val epoch: Long)

    /** Under systemStartLock: from here, Android's own start is deferred to endHostRelease. */
    private fun beginHostRelease(): HostRelease {
        hostReleaseInProgress = true
        return HostRelease(SharedVpnHost.systemStartCount(), tunnelRequestEpoch.get())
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
            hostReleaseInProgress = false
            (deferredSystemStart || SharedVpnHost.systemStartCount() != release.systemStarts).also { deferredSystemStart = false } &&
                tunnelRequestEpoch.get() == release.epoch &&
                // Admitted as startSystemRestore admits it, before a host is started for it: a start
                // that would be refused (a restore that reserved the record runs) starts no host.
                activeProtocol == null && (systemStartJob?.isActive != true || processRestartUnreserved)
        }
        if (!again || foreignVpnPresent()) return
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

    /**
     * A waiting restart's host that was not in the foreground within HOST_RUNNING_WAIT_MS: the
     * sentinel's start may have been refused (an idle uid may not start it), so the restart is
     * armed again once that host runs. Not a child of the restore: cancelled when its wait ends,
     * it never holds that job open. A late arming reads the flags of that moment, as every one does.
     */
    private fun armOnceHostRuns(): Job = operationScope.launch {
        while (isActive) {
            if (SharedVpnHost.awaitRunning(HOST_RUNNING_WAIT_MS)) {
                if (isActive) syncProcessRestart()
                return@launch
            }
        }
    }

    /** A restore must not take over another VPN, even on Android's first attempt after unlock. */
    private fun checkPermanentVpnStillOurs() {
        if (foreignVpnPresent()) throw ProcessRestartSkip(ANOTHER_VPN_ACTIVE)
        // Best effort: Android 10 and 11 let the app read which app is the permanent VPN;
        // Android 12+ refuse the read (always_on_vpn_app is not @Readable), and the restore then
        // relies on the check above. There, a permanent VPN only switched off during a wait is not
        // seen, and prepare() prepares this app again without asking (ARCHITECTURE.md, known limit).
        val permanent = permanentVpnApp() ?: return
        if (permanent.isEmpty() && restoreWithoutPermanentVpn == true) return
        if (permanent != appContext.packageName) throw ProcessRestartSkip(NOT_PERMANENT_VPN)
    }

    /** The app of Android's permanent VPN, empty without one; null where Android does not tell it. */
    private fun permanentVpnApp(): String? = try {
        Settings.Secure.getString(appContext.contentResolver, ALWAYS_ON_VPN_APP_KEY).orEmpty()
    } catch (_: Throwable) {
        null
    }

    // No interface of our own is established here: a VPN carrying this app's traffic now belongs to
    // another app of this user, which prepare() could revoke, or to this app's dead process
    // (awaitDeadTunnelGone). A VPN of another profile or user (work profile, Private Space) is
    // listed by allNetworks but cannot be touched: ignore it.
    private fun foreignVpnPresent(): Boolean = activeVpn().let { it == ActiveVpn.FOREIGN || it == ActiveVpn.UNKNOWN }

    /** Whose VPN carries this app's traffic. UNKNOWN: Android does not tell it (Android 10), or not now. */
    private enum class ActiveVpn { NONE, OWN, FOREIGN, UNKNOWN }

    @Suppress("DEPRECATION")
    private fun activeVpn(): ActiveVpn = try {
        val active = connectivity.activeNetwork
        if (active == null) ActiveVpn.NONE else try {
            val capabilities = connectivity.getNetworkCapabilities(active)
            when {
                capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true -> ActiveVpn.NONE
                // getOwnerUid exists from Android 11, which tells an app its own VPN only.
                Build.VERSION.SDK_INT < Build.VERSION_CODES.R -> ActiveVpn.UNKNOWN
                capabilities.ownerUid == Process.myUid() -> ActiveVpn.OWN
                else -> ActiveVpn.FOREIGN
            }
        } catch (_: SecurityException) {
            // Android 11 system-package manager (see physicalCallbackRegistered): the legacy
            // type of the default network has no package check.
            if (connectivity.getNetworkInfo(active)?.type == ConnectivityManager.TYPE_VPN) ActiveVpn.UNKNOWN else ActiveVpn.NONE
        }
    } catch (_: Exception) {
        ActiveVpn.UNKNOWN
    }

    // Only logged: a skipped restart or restore stores nothing and leaves nothing shown.
    private class ProcessRestartSkip(val code: String) : Exception(code)

    /** Android callback thread: the host is revoked or destroyed, and the VPN it established with it. */
    internal fun captureHostLoss(revoked: Boolean = true): Pair<Long, Boolean> {
        val epoch = tunnelInstanceEpoch.get()
        establishedTunnel.compareAndSet(epoch, NO_ESTABLISHED_TUNNEL)
        // Another app took the VPN's place: that ends every restore, its host its own or not.
        return epoch to (activeProtocol != null || systemStartInFlight && (revoked || restoreHasItsHost))
    }

    internal fun onVpnHostLost(cause: String, eventEpoch: Long, release: () -> Unit = {}) {
        if (tunnelInstanceEpoch.get() != eventEpoch) { release(); return }
        val protocol = activeProtocol
        val interruptedRestore = systemStartInFlight
        if (protocol == null && !interruptedRestore) { release(); return }
        // One loss, two callbacks: when another app's VPN takes the place, Android calls onRevoke(),
        // then onDestroy() of the same host while the stop below is still running (VM Android 17,
        // 20/11/2026). Only the first is handled: the second would replace the revocation with
        // vpn_host_destroyed, which Flutter sends as an automatic diagnostic report.
        if (hostLossInFlight.get() == eventEpoch) { release(); return }
        // Decided before the loss is marked in flight: past the visit, it is no stop made in the settings.
        val stoppedInSettings = stopMadeInSettings(eventEpoch)
        hostLossInFlight.set(eventEpoch)
        val handled = {
            hostLossInFlight.compareAndSet(eventEpoch, NO_HOST_LOSS)
            release()
        }
        cancelRecovery()
        cancelSystemStart()
        val epoch = tunnelRequestEpoch.get()
        connectedAtMillis = null
        if (protocol == VpnProtocol.OPENVPN) openVpn.permissionRevoked()
        if (stoppedInSettings) {
            operationScope.launch { withTunnelOperation {
                if (tunnelRequestEpoch.get() != epoch || activeProtocol != protocol) return@withTunnelOperation
                endStopMadeInSettings(protocol, cause)
            } }.invokeOnCompletion { handled() }
            return
        }
        emitState(VpnStatus.ERROR, protocol, cause)
        operationScope.launch { withTunnelOperation {
            if (tunnelRequestEpoch.get() != epoch || activeProtocol != protocol) return@withTunnelOperation
            val amnezia = wireGuardAmnezia
            var failure = cause
            try { disconnectLocked(userInitiated = false) }
            catch (error: Exception) { failure = messageCode(error, cause) }
            failure = blockResume(failure)
            emitState(VpnStatus.ERROR, protocol, failure, amnezia = amnezia)
        } }.invokeOnCompletion { handled() }
    }

    private fun noteDurableResume(raw: String?) {
        // The record is on the disk again, whoever wrote it: what is shown is read from it (resumeStorageFailed).
        if (raw != null) resumeStorageFailure = false
        resumeArmedInStorage = systemVpnResumeKeepsProcessRestart(raw)
        syncProcessRestart()
    }

    /** Null is no information (no host, or Android 8-9). */
    private fun noteAlwaysOn(value: Boolean?) {
        if (value == null || value == alwaysOnWhileEstablished) return
        alwaysOnWhileEstablished = value
        syncProcessRestart()
    }

    // Android's answer counts only with a tunnel: after a stop whose record could not be written, the record
    // left on the disk would bring back a VPN the user no longer wants.
    private fun syncProcessRestart() = synchronized(processRestartSyncLock) {
        SystemVpnResumeSentinel.sync(appContext, processRestartArmed(
            Build.VERSION.SDK_INT, BuildConfig.USE_PATCHED_WIREGUARD_AAR, processRestartHolds.get(),
            resumeArmedInStorage, alwaysOnWhileEstablished.takeIf { activeProtocol != null },
            processRestartWaiting || systemStartReadyWait != null))
    }

    /**
     * Main thread: the app or the tile sends the user to Android's VPN settings to stop the current
     * tunnel, for SETTINGS_VISIT_MS at most, less when nothing tells whether they opened ([unsure]);
     * returns that tunnel.
     */
    internal fun noteStopSentToSettings(unsure: Boolean = false): Long {
        settingsStopDeadline = android.os.SystemClock.elapsedRealtime() +
            if (unsure) UNSURE_SETTINGS_VISIT_MS else SETTINGS_VISIT_MS
        return tunnelInstanceEpoch.get().also(settingsStopInstance::set)
    }

    /** Main thread: the settings noted by [noteStopSentToSettings] ([noted]) could not open, no visit. */
    internal fun settingsVisitFailed(noted: Long) {
        settingsStopInstance.compareAndSet(noted, -1L)
    }

    /**
     * Main thread, from MainActivity.onResume: the visit to Android's VPN settings is over, and a
     * later loss of the tunnel (another app's VPN, for instance) keeps its own cause. The note stays
     * while a loss of that tunnel is still being handled as the stop made there.
     */
    internal fun onActivityResumed() {
        VpnQuickTileService.onSystemUiInUse(appContext)
        val noted = settingsStopInstance.get()
        if (noted != -1L && hostLossInFlight.get() != noted) settingsStopInstance.compareAndSet(noted, -1L)
    }

    /** Sends the user to Android's VPN settings (main thread). A visit that cannot start notes nothing. */
    private fun openVpnSettings(result: MethodChannel.Result) {
        if (sendToVpnSettings()) result.success(null)
        else result.error("vpn_settings_unavailable", "vpn_settings_unavailable", null)
    }

    /**
     * Main thread: starts Android's VPN settings, noted as the visit that stops the current tunnel
     * there. False when they cannot open (a device without them, as some Android TV builds are): no
     * visit, nothing noted.
     */
    private fun sendToVpnSettings(): Boolean {
        val noted = noteStopSentToSettings()
        return try {
            appContext.startActivity(SharedVpnHost.settingsIntent())
            true
        } catch (_: Exception) {
            settingsVisitFailed(noted)
            false
        }
    }

    /**
     * The tunnel [instance] is one the user was sent to stop in Android's VPN settings: its loss
     * there (revocation, host destruction, the engine's own report of it) is that stop. Past the
     * visit's deadline the note ends, unless a loss of that tunnel is already handled as that stop.
     */
    private fun stopMadeInSettings(instance: Long = tunnelInstanceEpoch.get()): Boolean {
        if (settingsStopInstance.get() != instance) return false
        if (hostLossInFlight.get() == instance || android.os.SystemClock.elapsedRealtime() < settingsStopDeadline) return true
        settingsStopInstance.compareAndSet(instance, -1L)
        return false
    }

    /**
     * Under the tunnel mutex: ends a stop made in Android's VPN settings IDLE, as a stop from the app, and
     * like it whatever the storage answers (stopThenEndResume): the engine stayed active behind the
     * interface Android had closed.
     */
    private suspend fun endStopMadeInSettings(protocol: VpnProtocol?, cause: String) {
        val amnezia = wireGuardAmnezia
        try {
            stopThenEndResume { disconnectLocked(userInitiated = true) }?.let { throw it }
            synchronized(systemStartLock) { republishIdleAfterHostStop() }
        } catch (error: Exception) {
            emitState(VpnStatus.ERROR, protocol, blockResume(messageCode(error, cause)), amnezia = amnezia)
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
                if (last) withdrawnRecovery.getAndSet(null)?.let(::settleWithdrawnRecovery)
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

    // Android sends no event when the permanent VPN is enabled for an app that is already
    // connected: sampled while CONNECTED, for the user stop of a recovery. Only an answer
    // given for the established VPN counts (hostAnswers): a sample whose read straddles the start of
    // a stop or of an OpenVPN recovery without its interface keeps the last answer, which a user stop
    // of that recovery reads on Android 12+ (recoveryPermanentVpn).
    private fun startAlwaysOnSampler() = synchronized(stateLock) {
        if (alwaysOnSampler?.isActive == true) return@synchronized
        alwaysOnSampler = observerScope.launch {
            while (true) {
                delay(ALWAYS_ON_SAMPLE_MS)
                if (currentState.status != VpnStatus.CONNECTED) break
                val (host, established) = hostAnswers()
                if (established) noteAlwaysOn(host.first)
            }
        }
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        val timing = NativeConnectionTiming.fromRpc(call.arguments)
        NativeConnectionTiming.mark(timing, "rpc_arrival")
        val sessionTicket = sessionLifecycle.ticket()
        // A clear-session request naming no known cause is refused before it
        // cancels anything (final reaudit B31).
        val endCause = if (call.method == "storageClearSession") SessionEndCause.of(call.arguments) else null
        // Cancel waits at command receipt, before a command waits for the native
        // transition mutex. A background retry must not outlive user intent.
        val holdsRestart = call.method in setOf("prepareTunnelRequest", "connectWireGuard", "connectCachedWireGuard",
            "connectPreparedProfile", "connectAmneziaWg", "connectOpenVpn", "disconnect",
            "storageClearSession") && (call.method != "storageClearSession" || endCause != null)
        // At receipt, before anything is queued: the restart after a process death is disarmed
        // until this command has answered, so no write in flight can re-arm it.
        val held = if (holdsRestart) ReleasingResult(result, holdProcessRestart()) else result
        val stops = call.method == "disconnect" || call.method == "disconnectByUser" || endCause != null
        val reply = if (stops) withdrawVpnPermission(held) else held
        if (holdsRestart) {
            // A preparation leaves a live tunnel's recovery to the command that replaces or stops it.
            if (call.method != "prepareTunnelRequest") cancelRecovery(connecting = call.method.startsWith("connect"))
            cancelSystemStart()
            // A connection can hold the transition mutex while awaiting its
            // native handshake. Wake that wait before queuing the stop behind it.
            if (call.method == "disconnect" && activeProtocol == VpnProtocol.OPENVPN) {
                openVpn.cancelPendingConnection()
            }
        }
        val requestEpoch = tunnelRequestEpoch.get()
        when (call.method) {
            "getState" -> launchResult(result) { stateSnapshotWithMetrics() }
            "getSystemVpnProtection" -> launchResult(result) { systemProtectionSnapshot(refresh = true) }
            "getDiagnosticMetadata" -> launchResult(result) { DiagnosticsMetadata.collect(appContext) }
            "getDiagnosticSnapshot" -> launchResult(result) {
                synchronized(stateLock) { DiagnosticSnapshot.fromState(currentState) }
            }
            "exportDiagnosticReport" -> exportDiagnosticReport(call, result)
            // Where the app cannot stop its tunnel (Android 8-9, permanent VPN), Flutter's stop
            // opens these settings directly: what the user does to the tunnel there, until the
            // app is back on screen (a few minutes at most), is theirs. Settings that cannot open
            // answer an error, and Flutter then makes that stop in the app (disconnectByUser).
            "openVpnSettings" -> openVpnSettings(result)
            "prepareTunnelRequest" -> launchVoidResult(reply) {
                val accountId = call.requireAccountId()
                // Transactional: a live tunnel keeps its recovery and its resume record until the
                // command that replaces or stops it commits, so a request abandoned meanwhile (a
                // superseded renewal) leaves it protected. Without one, a pending restore is ended.
                if (activeProtocol != null) {
                    requireAccountSession(sessionTicket, accountId)
                    checkRequest(requestEpoch)
                } else withTunnelOperation {
                    requireAccountSession(sessionTicket, accountId)
                    checkRequest(requestEpoch)
                    if (activeProtocol == null) invalidateSystemResume()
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
                (call.arguments as? Map<*, *>)?.get("disclosure_accepted") == true)
            "connectWireGuard" -> launchTunnelResult(reply, sessionTicket, requestEpoch, VpnProtocol.WIREGUARD, timing) {
                connectWireGuard(call.requireMap().toWireGuardRequest(), sessionTicket, requestEpoch = requestEpoch, timing = timing)
            }
            "connectAmneziaWg" -> launchTunnelResult(reply, sessionTicket, requestEpoch, VpnProtocol.WIREGUARD, timing, amnezia = true) {
                val request = try {
                    AmneziaParameters.parseRequest(call.requireMap())
                } catch (_: IllegalArgumentException) {
                    throw VpnNativeException("invalid_arguments")
                }
                connectWireGuard(request, sessionTicket, requestEpoch = requestEpoch, timing = timing)
            }
            "cacheWireGuardProfile", "cacheAmneziaProfile" -> launchVoidResult(result) {
                cachePreparedProfile(call.requireMap(), call.method == "cacheAmneziaProfile", sessionTicket)
            }
            "readPreparedTarget" -> launchResult(result) {
                readPreparedTarget(call.requireMap(), sessionTicket)
            }
            "hasCachedProfile" -> launchResult(result) {
                hasCachedProfile(call.requireMap(), sessionTicket)
            }
            "discardPreparedProfile" -> launchVoidResult(result) {
                discardPreparedProfile(call.requireMap(), sessionTicket)
            }
            "connectPreparedProfile" -> launchTunnelResult(reply, sessionTicket, requestEpoch, VpnProtocol.WIREGUARD, timing,
                amnezia = (call.arguments as? Map<*, *>)?.get("preference") == "amneziawg") {
                val request = preparedProfileRequest(call.requireMap(), sessionTicket, requestEpoch)
                connectWireGuard(request, sessionTicket, requestEpoch = requestEpoch, localOnly = true,
                    prepared = true, timing = timing, automaticAmnezia = request.amnezia != null &&
                        call.requireMap()["preference"] == "automatic")
            }
            // The API out of reach: the last validated profile of this account, device and location,
            // with the transport Flutter asks for (stealth or automatic).
            "connectCachedWireGuard" -> launchTunnelResult(reply, sessionTicket, requestEpoch, VpnProtocol.WIREGUARD, timing) {
                connectWireGuard(cachedWireGuardRequest(call.requireMap()), sessionTicket, requestEpoch = requestEpoch,
                    localOnly = true, timing = timing)
            }
            "connectOpenVpn" -> launchTunnelResult(reply, sessionTicket, requestEpoch, VpnProtocol.OPENVPN, timing) {
                connectOpenVpn(call.requireMap(), sessionTicket, requestEpoch, timing)
            }
            "disconnect" -> launchVoidResult(reply) { disconnect(userInitiated = true, ticket = sessionTicket, requestEpoch = requestEpoch, timing = timing) }
            "disconnectByUser" -> {
                // A system restore not yet connected has no tunnel the settings could stop, and
                // Android answers nothing true of the permanent VPN before one is established: the
                // app ends that restore itself (Flutter's stop does the same), so nothing is restored
                // after the user stopped it. So it does for what that restore showed, up to the state
                // that replaces it (its cleanup, which stops the waiting host first; its ERROR, whose
                // host stays), and for the IDLE that ended it, which Flutter may not have read yet
                // (userStopEndsSystemRestore). A connected tunnel follows Android's answer, and so does,
                // below Android 10, the ERROR of a restore that no longer runs: the app cannot stop its
                // host there, so Android's VPN settings. An OpenVPN recovery with no VPN established
                // follows what the app knows of the permanent VPN instead (userStopPermanentVpn).
                // Settings that cannot open (a device without them, as some Android TV builds are:
                // VM campaign of 11/12/2026) leave the stop to the app, as without a permanent VPN:
                // the error answered there left the tunnel up, with nothing else the user could do.
                if (!userStopEndsSystemRestore() && userStopOpensSettings() && sendToVpnSettings()) {
                    reply.success(null)
                } else {
                    val release = holdProcessRestart()
                    cancelSystemStart()
                    cancelRecovery()
                    if (activeProtocol == VpnProtocol.OPENVPN) openVpn.cancelPendingConnection()
                    val stopEpoch = tunnelRequestEpoch.get()
                    launchVoidResult(ReleasingResult(reply, release)) { disconnect(userInitiated = true, ticket = sessionTicket, stopHost = true, requestEpoch = stopEpoch, timing = timing) }
                }
            }
            "getOrCreateWireGuardPublicKey", "getOrCreateAmneziaPublicKey" -> launchResult(result) {
                val accountId = call.requireAccountId()
                withTunnelOperation {
                    requireAccountSession(sessionTicket, accountId)
                    wireGuard.getOrCreatePublicKey(accountId, amnezia = call.method == "getOrCreateAmneziaPublicKey")
                }
            }
            // Unlike the call above, it creates no key: Flutter asks whether one may already have a device.
            "hasAmneziaIdentity" -> launchResult(result) {
                val accountId = call.requireAccountId()
                requireAccountSession(sessionTicket, accountId)
                hasAmneziaIdentity(accountId)
            }
            "renewRevokedWireGuardKey" -> launchResult(result) {
                val args = call.requireMap()
                renewRevokedWireGuardKey(args.requiredString(ACCOUNT_ID), args.requiredString(DEVICE_ID),
                    args.requiredString("public_key"), sessionTicket, requestEpoch)
            }
            "getOrCreateOpenVpnCsr" -> launchResult(result) {
                val args = call.requireMap()
                val renewal = args["renewal"] as? Boolean ?: false
                val replacePending = args["replace_pending"] as? Boolean ?: false
                withTunnelOperation {
                    requireAccountSession(sessionTicket, args.requiredString(ACCOUNT_ID))
                    openVpnIdentityUse.incrementAndGet()
                    openVpn.getOrCreateCsr(
                    args.requiredString(ACCOUNT_ID),
                    args.requiredString(DEVICE_ID),
                    renewal,
                    replacePending,
                )
                }
            }
            "getOpenVpnCertificateStatus" -> launchResult(result) {
                val args = call.requireMap()
                val accountId = args.requiredString(ACCOUNT_ID)
                val deviceId = args.requiredString(DEVICE_ID)
                val status = openVpn.certificateStatus(accountId, deviceId).toMap()
                // Flutter sends no creation or renewal before the API accepts one again.
                openVpnRequestGate.remainingSeconds(accountId, deviceId)
                    ?.let { status + ("retry_after_seconds" to it) } ?: status
            }
            "deferOpenVpnProfileRequests" -> launchVoidResult(reply) {
                val args = call.requireMap()
                val seconds = args["retry_after_seconds"] as? Int
                if (seconds == null || seconds < 1) throw VpnNativeException("invalid_arguments")
                openVpnRequestGate.defer(args.requiredString(ACCOUNT_ID), args.requiredString(DEVICE_ID), seconds)
                // The tile may offer a profile that has to be renewed first.
                VpnQuickTileService.requestUpdate(appContext)
            }
            "clearAmneziaIdentity" -> launchVoidResult(result) {
                val args = call.requireMap()
                if (!args.containsKey(DEVICE_ID)) throw VpnNativeException("invalid_arguments")
                val expected = ExpectedDeviceIdentity.fromArguments(mapOf("expected_device_id" to args[DEVICE_ID]))
                clearAmneziaIdentity(args.requiredString(ACCOUNT_ID), expected, sessionTicket)
            }
            // Read before the server is asked to revoke the profile; clearOpenVpnIdentity gives it back.
            "getOpenVpnIdentityUse" -> result.success(openVpnIdentityUse.get())
            "clearOpenVpnIdentity" -> launchVoidResult(result) {
                val args = call.requireMap()
                clearOpenVpnIdentity(
                    args.requiredString(ACCOUNT_ID),
                    args.requiredString(DEVICE_ID),
                    (args["identity_use"] as? Number)?.toLong() ?: throw VpnNativeException("invalid_arguments"),
                    sessionTicket,
                )
            }
            "getOpenVpnRevocation" -> launchResult(result) {
                val args = call.requireMap()
                val account = args.requiredString(ACCOUNT_ID)
                val device = args.requiredString(DEVICE_ID)
                // Read by the startup restoration: behind a connection that holds the mutex until its
                // handshake, the revocation is read as it stands, recording nothing.
                withTunnelOperationOr(TUNNEL_HOLD_WAIT_MS, held = {
                    requireAccountSession(sessionTicket, account)
                    openVpn.peekRevocation(account, device)?.toMap()
                }) {
                    requireAccountSession(sessionTicket, account)
                    openVpn.pendingRevocation(account, device)?.toMap()
                }
            }
            "cleanRevokedOpenVpnIdentity" -> launchResult(result) {
                val args = call.requireMap()
                cleanRevokedOpenVpnIdentity(RevokedOpenVpnIdentity(
                    args.requiredString(ACCOUNT_ID), args.requiredString(DEVICE_ID),
                    args.requiredString("csr_sha256"),
                ), sessionTicket).toMap()
            }
            "clearAccountIdentity" -> launchVoidResult(result) {
                val args = call.requireMap()
                clearAccountIdentity(args.requiredString(ACCOUNT_ID), ExpectedDeviceIdentity.fromArguments(args), sessionTicket)
            }
            "setAppRequest" -> {
                setAppRequest((call.arguments as? Map<*, *>)?.get("pending") == true)
                result.success(null)
            }
            "setNotificationLocale" -> {
                // A null language_code is "system language": Dart always sends the
                // key, null for the system language (C3-01); an absent key reads the same.
                val args = call.arguments as? Map<*, *>
                val rawLanguage = args?.get("language_code")
                val languageCode = NativeLocalePolicy.canonicalTag(rawLanguage as? String)
                if ((call.arguments != null && args == null) ||
                    (rawLanguage != null && (rawLanguage !is String || languageCode == null))) {
                    result.error("invalid_arguments", nativeErrorMessage("invalid_arguments"), null)
                } else {
                    VpnForegroundService.setLocale(appContext, languageCode)
                    WireGuardForegroundNotifier.relocalize()
                    result.success(null)
                }
            }
            "storageReadSession" -> launchResult(result) { sessionRead { readStoredSession() } }
            "storageReadSessionBinding" -> launchResult(result) { sessionRead { readStoredSessionBinding() } }
            "storageWritePendingSession" -> launchVoidResult(result) {
                sessionLifecycle.mutate(sessionTicket) {
                    writeSlot(SecureStorageKeyPolicy.pendingSession(), call.requireMap().requiredString(PAYLOAD))
                }
            }
            "storageWriteAccountSession" -> launchVoidResult(result) {
                val args = call.requireMap()
                val write: suspend () -> Unit = {
                    // Under the tunnel mutex, as a rotation's commit: the comparison cannot go stale.
                    val accountId = args.requiredString(ACCOUNT_ID)
                    val renewed = renewedAccessWrite(accountId, args.requiredString(PAYLOAD))
                    val active = activeAccountId
                    if (active != null && active != accountId) stopActiveAmnezia(active, sessionTicket)
                    // The renewed pair stored, or a copy read before a rotation: kept as it is, resume included.
                    val keep = renewed == AccessWrite.SAME || renewed == AccessWrite.STALE
                    sessionLifecycle.activate(sessionTicket, prepare = { if (!keep) prepareStoredAccountSession(args) }) {
                        if (!keep) writeStoredAccountSession(args)
                    }
                }
                // The startup restoration rewrites the session it has just read: behind a connection that
                // holds the mutex until its handshake, a write that would change nothing answers at once.
                withTunnelOperationOr(TUNNEL_HOLD_WAIT_MS, held = {
                    if (!accountSessionUnchanged(args, sessionTicket)) withTunnelOperation { write() }
                }) { write() }
                // A new session can make the tile's profile connectable again.
                VpnQuickTileService.requestUpdate(appContext)
            }
            "storageReadGuestCredential" -> launchResult(result) { sessionRead { guestCredentials.readCredential() } }
            "storageWriteGuestCredential" -> launchVoidResult(result) {
                sessionLifecycle.mutate(sessionTicket) { guestCredentials.writeCredential(call.requireMap().requiredString("credential")) }
            }
            "storageReadPendingGuestCredential" -> launchResult(result) {
                sessionRead { guestCredentials.readCredential(pending = true) }
            }
            "storageWritePendingGuestCredential" -> launchVoidResult(result) {
                sessionLifecycle.mutate(sessionTicket) { guestCredentials.writeCredential(call.requireMap().requiredString("credential"), pending = true) }
            }
            "storageClearGuestCredentials" -> launchVoidResult(result) {
                sessionLifecycle.mutate(sessionTicket) { guestCredentials.clear() }
            }
            "storageReadGuestAutoResume" -> launchResult(result) { sessionRead { guestCredentials.readAutoResume() } }
            "storageWriteGuestAutoResume" -> launchVoidResult(result) {
                val enabled = call.requireMap()["enabled"] as? Boolean ?: throw VpnNativeException("invalid_arguments")
                sessionLifecycle.mutate(sessionTicket) { guestCredentials.writeAutoResume(enabled) }
            }
            "storageReadGuestOnboardingCompleted" -> launchResult(result) {
                guestOnboarding.readCompleted(call.requireAccountId())
            }
            "storageWriteGuestOnboardingCompleted" -> launchVoidResult(result) {
                sessionLifecycle.mutate(sessionTicket) {
                    guestOnboarding.complete(call.requireAccountId())
                }
            }
            "storageReplaceGuestSession" -> launchVoidResult(result) {
                val args = call.requireMap()
                withTunnelOperation { replaceStoredGuestSession(args, sessionTicket) }
                VpnQuickTileService.requestUpdate(appContext)
            }
            "storageClearSession" -> {
                // Dart names the cause of the end; an unknown cause starts nothing (lot S review, P1).
                if (endCause == null) {
                    launchResult(result) { throw VpnNativeException("invalid_arguments") }
                } else {
                    val ending = endSession(endCause)
                    launchResult(reply) { ending.await().toMap() }
                }
            }
            // Renewable sessions: the refresh token never leaves native code (session-renewal contract).
            "sessionUpgrade" -> launchSessionResult(result) {
                val accountId = renewalAccount(call) ?: return@launchSessionResult classicWithoutAccount()
                sessionRenewal.upgrade(accountId, channelRenewalHost(accountId, sessionTicket)).toMap()
            }
            "sessionEnsureFresh" -> launchSessionResult(result) {
                val args = call.arguments as? Map<*, *>
                // Sent by Dart on a 401: renew even if the device clock says the access is still valid.
                val force = when (val value = args?.get("force")) {
                    null -> false
                    is Boolean -> value
                    else -> throw VpnNativeException("invalid_arguments")
                }
                // With force only: the access the server refused. One rotation answers every 401 to it.
                val refused = when (val value = args?.get("refused_access_token")) {
                    null -> null
                    is String -> value.takeIf { force && SessionRenewalContract.isStoredToken(it) }
                        ?: throw VpnNativeException("invalid_arguments")
                    else -> throw VpnNativeException("invalid_arguments")
                }
                val accountId = renewalAccount(call) ?: return@launchSessionResult classicWithoutAccount()
                sessionRenewal.ensureFresh(accountId, channelRenewalHost(accountId, sessionTicket), force, refused).toMap()
            }
            "sessionLogout" -> launchSessionResult(result) {
                // The access Dart holds: presented when the session has no readable renewal grant.
                val access = when (val value = (call.arguments as? Map<*, *>)?.get("access_token")) {
                    null -> null
                    is String -> value
                    else -> throw VpnNativeException("invalid_arguments")
                }
                // Written before Dart erases the session, without waiting for the tunnel mutex or R.
                val queued = sessionRenewal.logout(renewalAccount(call), access)
                mapOf("logout" to if (queued) "queued" else "unsent")
            }
            "storageReadCurrentDevice" -> launchResult(result) {
                sessionRead { readSlot(SecureStorageKeyPolicy.currentDevice(call.requireAccountId())) }
            }
            "storageWriteCurrentDevice" -> launchVoidResult(result) {
                val args = call.requireMap()
                withTunnelOperation {
                    val accountId = args.requiredString(ACCOUNT_ID)
                    requireAccountSession(sessionTicket, accountId)
                    val slot = SecureStorageKeyPolicy.currentDevice(accountId)
                    val deviceId = args.requiredString(DEVICE_ID)
                    val enrolledAmnezia = if (args["amnezia_public_key"] == null) null else args.requiredString("amnezia_public_key")
                    if (activeDeviceId != deviceId) stopActiveAmnezia(accountId, sessionTicket)
                    var replaced = false
                    var replacingDevice = false
                    var keepsAmneziaKey = false
                    sessionLifecycle.mutate(sessionTicket, prepare = {
                        val previous = readStrict(slot)
                        if (previous != deviceId) {
                            replaced = true
                            replacingDevice = previous != null
                            keepsAmneziaKey = enrolledAmnezia != null && holdsAmneziaKey(accountId, enrolledAmnezia)
                            cancelSystemStart(); cancelRecovery(); invalidateSystemResume()
                        }
                    }) {
                        // The two profiles and the stealth entries leave with their device in the same write.
                        if (replaced) {
                            val deleted = preparedDeviceSlots(accountId).toMutableSet()
                            // The key may already have been registered: for the first device, or for this one,
                            // which then names it. Any other is the previous device's.
                            if (replacingDevice) {
                                quickTileProfiles.clearIf(accountId, amnezia = true)
                                if (!keepsAmneziaKey) deleted += SecureStorageKeyPolicy.amneziaPrivateKey(accountId)
                            }
                            // The tile offers the profile of the current device only: even if refused (storeLocationMigration).
                            try {
                                store.updateSlotsAtomically(mapOf(slot to deviceId), deleted)
                            } finally {
                                VpnQuickTileService.requestUpdate(appContext)
                            }
                        } else writeSlot(slot, deviceId)
                    }
                }
            }
            "storageClearCurrentDevice" -> launchVoidResult(result) {
                withTunnelOperation {
                    val accountId = call.requireAccountId()
                    requireAccountSession(sessionTicket, accountId)
                    stopActiveAmnezia(accountId, sessionTicket)
                    sessionLifecycle.mutate(sessionTicket, prepare = {
                        cancelSystemStart(); cancelRecovery(); invalidateSystemResume()
                    }) {
                        quickTileProfiles.clearIf(accountId, amnezia = true)
                        store.updateSlotsAtomically(emptyMap(), preparedDeviceSlots(accountId) +
                            SecureStorageKeyPolicy.currentDevice(accountId) + SecureStorageKeyPolicy.amneziaPrivateKey(accountId))
                    }
                    VpnQuickTileService.requestUpdate(appContext)
                }
            }
            "storageReadLocationMigration" -> launchResult(result) {
                readSlot(call.requireMap().locationMigrationSlot())
            }
            "storageWriteLocationMigration" -> launchVoidResult(result) {
                val args = call.requireMap()
                sessionLifecycle.mutate(sessionTicket) { storeLocationMigration(args) }
            }
            "storageClearLocationMigration" -> launchVoidResult(result) {
                sessionLifecycle.mutate(sessionTicket) { deleteSlot(call.requireMap().locationMigrationSlot()) }
            }
            // Around a request that may move this device: before it leaves, then once it is known to have moved nothing.
            "leaveQuickTilePlace" -> launchVoidResult(result) {
                val args = call.requireMap()
                sessionLifecycle.mutate(sessionTicket) {
                    quickTileProfiles.leavePlace(args.requiredString(ACCOUNT_ID), args.requiredString(DEVICE_ID),
                        args.requiredString(LOCATION_ID))
                }
            }
            "keepQuickTilePlace" -> launchVoidResult(result) {
                val args = call.requireMap()
                sessionLifecycle.mutate(sessionTicket) {
                    quickTileProfiles.keepPlace(args.requiredString(ACCOUNT_ID), args.requiredString(DEVICE_ID))
                }
            }
            // Stealth mode. The engine is a build constant: answering never loads wg-go.
            "stealthEngine" -> result.success(mapOf(
                "available" to BuildConfig.STEALTH_ENGINE_VERSION.isNotEmpty(),
                "version" to BuildConfig.STEALTH_ENGINE_VERSION.ifEmpty { null },
            ))
            // Flutter asks before it creates a key or enrols a profile the Maven debug runtime cannot start.
            "amneziaEngine" -> result.success(BuildConfig.USE_PATCHED_WIREGUARD_AAR)
            // The entries of the current device: Flutter hands over the API's raw answer and reads
            // back metadata only, never what opens an entry.
            "storageImportStealthEntries" -> launchResult(result) {
                importStealthEntries(call.requireMap(), sessionTicket)
            }
            "stealthStatus" -> launchResult(result) {
                val args = call.requireMap()
                val deviceId = args.requiredString(DEVICE_ID)
                sessionRead { storedStealthEntries(args.requiredString(ACCOUNT_ID)) }
                    ?.takeIf { it.deviceId == deviceId }?.status()
            }
            "storageClearStealthEntries" -> launchVoidResult(result) {
                val accountId = call.requireAccountId()
                withTunnelOperation {
                    sessionLifecycle.mutate(sessionTicket) { deleteSlot(SecureStorageKeyPolicy.stealthEntries(accountId)) }
                }
                VpnQuickTileService.requestUpdate(appContext)
            }
            "networkReachability" -> launchResult(result) { networkReachability() }
            "storageReadThemeMode" -> launchResult(result) {
                readPreference(SecureAppPreference.THEME_MODE)
            }
            "storageWriteThemeMode" -> launchVoidResult(result) {
                writePreference(SecureAppPreference.THEME_MODE, call.requireMap().requiredString(VALUE))
            }
            "storageReadReviewPrompt" -> launchResult(result) {
                readPreference(SecureAppPreference.REVIEW_PROMPT)
            }
            "storageWriteReviewPrompt" -> launchVoidResult(result) {
                writePreference(SecureAppPreference.REVIEW_PROMPT, call.requireMap().requiredString(VALUE))
            }
            "requestInAppReview" -> {
                // Main thread: Google Play's review flow needs the activity on screen.
                val host = currentActivity()
                if (host == null || host.isFinishing) result.success(false)
                else InAppReviewLauncher.launch(host) { launched -> result.success(launched) }
            }
            // Flutter asks after Android refused the VPN permission: another app's VPN that
            // carries this app (its permanent VPN, for instance) explains the refusal.
            "anotherVpnActive" -> result.success(anotherAppVpnCarriesThisApp())
            "privateDnsProviderOnVpn" -> result.success(privateDnsProviderOnThisVpn())
            "storageReadLocale" -> launchResult(result) {
                NativeLocalePolicy.canonicalTag(readPreference(SecureAppPreference.LOCALE))
            }
            "storageWriteLocale" -> launchVoidResult(result) { writeStoredLocale(call) }
            "storageReadProtocol" -> launchResult(result) {
                readPreference(SecureAppPreference.SELECTED_PROTOCOL)
            }
            "storageWriteProtocol" -> launchVoidResult(result) {
                writePreference(SecureAppPreference.SELECTED_PROTOCOL, call.requireMap().requiredString(VALUE))
            }
            "storageReadLocation" -> launchResult(result) {
                readPreference(SecureAppPreference.SELECTED_LOCATION)
            }
            "storageWriteLocation" -> launchVoidResult(result) {
                writePreference(SecureAppPreference.SELECTED_LOCATION, call.requireMap().requiredString(VALUE))
            }
            "storageReadFavoriteLocations" -> launchResult(result) {
                FavoriteLocations.decode(readPreference(SecureAppPreference.FAVORITE_LOCATIONS))
            }
            "storageWriteFavoriteLocations" -> launchVoidResult(result) {
                writePreference(SecureAppPreference.FAVORITE_LOCATIONS,
                    FavoriteLocations.encode(call.requireMap()[VALUE]))
            }
            // Split tunneling: the saved list applies from the next connection; the apps offered are those
            // with an icon in the launcher.
            "storageReadExcludedApps" -> launchResult(result) {
                SplitTunnelPolicy.decode(readPreference(SecureAppPreference.EXCLUDED_APPS), appContext.packageName)
            }
            "storageWriteExcludedApps" -> launchVoidResult(result) {
                val list = SplitTunnelPolicy.encode(call.requireMap()[VALUE], appContext.packageName)
                // Asked again with that lock released: a change of tunnel takes it between two tunnels.
                store.patiently(StoragePatience.Access.WRITE) {
                    synchronized(excludedAppsLock) { writePreference(SecureAppPreference.EXCLUDED_APPS, list) }
                }
            }
            "listLaunchableApps" -> launchResult(result) { installedApps.launchable() }
            "getAppIcon" -> launchResult(result) {
                val args = call.requireMap()
                val size = args[ICON_SIZE] as? Int ?: throw VpnNativeException("invalid_arguments")
                installedApps.icon(args.requiredString(PACKAGE_NAME), size)
            }
            "storageReadAutomaticDiagnostics" -> launchResult(result) {
                val accountId = call.requireAccountId()
                readStrict(SecureStorageKeyPolicy.activeUser()) == accountId &&
                    store.readAutomaticDiagnosticsConsent(accountId)
            }
            "storageWriteAutomaticDiagnostics" -> launchVoidResult(result) {
                val enabled = call.requireMap()[VALUE] as? Boolean ?: throw VpnNativeException("invalid_arguments")
                // An opt-in may not outlive the session's purge. Refusals
                // still work when its identity or Keystore is unavailable.
                if (!enabled) store.writeAutomaticDiagnosticsConsent(null)
                else sessionLifecycle.mutate(sessionTicket) {
                    val accountId = call.requireAccountId()
                    sessionLifecycle.check(sessionTicket)
                    if (readStrict(SecureStorageKeyPolicy.activeUser()) != accountId ||
                        readStrict(SecureStorageKeyPolicy.accountSession(accountId)) == null) {
                        throw VpnNativeException("session_operation_cancelled")
                    }
                    store.writeAutomaticDiagnosticsConsent(accountId)
                }
            }
            "storageReadVerificationNeeded" -> launchResult(result) {
                readStoredVerificationNeeded(call.requireAccountId(), sessionTicket)
            }
            "storageWriteVerificationNeeded" -> launchVoidResult(result) {
                sessionLifecycle.mutate(sessionTicket) { writeStoredVerificationNeeded(call.requireMap()) }
            }
            else -> result.notImplemented()
        }
    }

    override fun onListen(arguments: Any?, events: EventChannel.EventSink) {
        eventSink = events
        events.success(stateSnapshot())
    }

    override fun onCancel(arguments: Any?) {
        eventSink = null
    }

    /** Called by [MainActivity] for VPN consent and the user-selected export. */
    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent? = null): Boolean {
        if (requestCode in DIAGNOSTIC_EXPORT_REQUEST_CODE_START..DIAGNOSTIC_EXPORT_REQUEST_CODE_END) {
            // A picker launched by a destroyed Activity must not finish a new export.
            if (requestCode == pendingDiagnosticExport?.requestCode) finishDiagnosticExport(resultCode, data)
            return true
        }
        if (requestCode !in VPN_PERMISSION_REQUEST_CODE_START..VPN_PERMISSION_REQUEST_CODE_END) return false
        // The dialog of a withdrawn request, or of an activity replaced since, answers no other request.
        val request = vpnPermissionRequest?.takeIf { it.requestCode == requestCode } ?: return true
        vpnPermissionRequest = null
        completeVpnPermission(request.result, request.sessionEpoch,
            request.disclosureAccepted && resultCode == Activity.RESULT_OK, asked = request)
        return true
    }

    /** Called by [MainActivity] for the optional notification permission only. */
    fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ): Boolean {
        if (requestCode != NOTIFICATION_PERMISSION_REQUEST_CODE) return false
        notificationPermissionPending = false
        if (grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED) {
            // This does not block a tunnel; Android still retains the required
            // system disclosure for active VPNs. Only a settled state without a
            // code is annotated, and only while no other publication replaced it:
            // a transition or an error keeps its own state and code.
            val shown = synchronized(stateLock) { currentState }
            if (shown.messageCode == null && (shown.status == VpnStatus.IDLE || shown.status == VpnStatus.CONNECTED)) {
                emitState(shown.status, shown.protocol, "notifications_denied", replacing = shown)
            }
        }
        return true
    }

    /**
     * Releases one Flutter engine/activity without tearing down a user-owned
     * foreground tunnel. The retained runtime is attached again by the next
     * [MainActivity], preserving background VPN control after task recreation.
     */
    fun detachFromActivity(leavingActivity: Activity) {
        if (currentActivity() !== leavingActivity) return
        setAppRequest(false)
        methodChannel?.setMethodCallHandler(null)
        eventChannel?.setStreamHandler(null)
        methodChannel = null
        eventChannel = null
        eventSink = null
        activityReference = null
        abandonActivityRequests()
    }

    /**
     * A stop, or the end of the session, received after a consent command: that command ends with it,
     * before its dialog or behind it. Android's dialog stays the user's to close; its answer reaches nobody.
     * Returns what answers [stop].
     */
    private fun withdrawVpnPermission(stop: MethodChannel.Result): MethodChannel.Result {
        withdrawnConsents++
        val request = vpnPermissionRequest ?: return stop
        vpnPermissionRequest = null
        if (activeProtocol == null) leaveVpnAuthorizing(request)
        request.result.error("session_operation_cancelled", "session_operation_cancelled", null)
        // An engine kept: its old error, published now, would reach Dart as the failure of this stop, which
        // publishes its own states. It stands again after a stop refused before it published anything.
        return ReleasingResult(stop) { leaveVpnAuthorizing(request) }
    }

    /** Fails what only the leaving activity could answer: its consent dialog, permission prompt and picker. */
    private fun abandonActivityRequests() {
        attachedActivities++
        vpnPermissionRequest?.let { request ->
            request.result.error("activity_destroyed", "activity_destroyed", null)
            vpnPermissionRequest = null
            leaveVpnAuthorizing(request)
        }
        // The answer of a notification request can be lost with its activity: it must not
        // keep every later request waiting for it.
        notificationPermissionPending = false
        abandonDiagnosticExport()
    }

    private fun attach(newActivity: Activity, messenger: BinaryMessenger) {
        // The activity replaced can still be alive (its task cleared by another app): its own
        // detach then comes after this one and is ignored, so its requests end here.
        if (currentActivity() !== newActivity) abandonActivityRequests()
        // A new engine has no request under way; the one that set this can no longer clear it.
        setAppRequest(false)
        methodChannel?.setMethodCallHandler(null)
        eventChannel?.setStreamHandler(null)
        activityReference = WeakReference(newActivity)
        methodChannel = MethodChannel(messenger, METHOD_CHANNEL).also { it.setMethodCallHandler(this) }
        eventChannel = EventChannel(messenger, EVENT_CHANNEL).also { it.setStreamHandler(this) }
    }

    private fun exportDiagnosticReport(call: MethodCall, result: MethodChannel.Result) {
        if (pendingDiagnosticExport != null) {
            result.error("diagnostic_export_in_progress", "diagnostic_export_in_progress", null)
            return
        }
        try {
            val host = currentActivity() ?: throw VpnNativeException("activity_destroyed")
            if (nextDiagnosticExportRequestCode > DIAGNOSTIC_EXPORT_REQUEST_CODE_END) {
                throw VpnNativeException("diagnostic_export_failed")
            }
            val json = (call.arguments as? Map<*, *>)?.get("json") as? String
                ?: throw VpnNativeException("diagnostic_export_invalid")
            val export = DiagnosticExport(DiagnosticExport.payload(json), result)
            val requestCode = nextDiagnosticExportRequestCode++
            pendingDiagnosticExport = PendingDiagnosticExport(export, requestCode)
            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/json"
                putExtra(Intent.EXTRA_TITLE, "fuzevpn-diagnostic.json")
                putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            host.startActivityForResult(intent, requestCode)
        } catch (error: Exception) {
            pendingDiagnosticExport?.export?.abandon()
            pendingDiagnosticExport = null
            val code = messageCode(error, "diagnostic_export_failed")
            result.error(code, code, null)
        }
    }

    private fun finishDiagnosticExport(resultCode: Int, data: Intent?) {
        val export = pendingDiagnosticExport?.export ?: return
        if (export.writing) return
        if (resultCode != Activity.RESULT_OK) {
            pendingDiagnosticExport = null
            export.abandon()?.success(false)
            return
        }
        val uri = data?.data
        if (uri?.scheme != "content") {
            pendingDiagnosticExport = null
            export.abandon()?.error("diagnostic_export_failed", "diagnostic_export_failed", null)
            return
        }
        if (!export.beginWrite()) return
        operationScope.launch {
            val succeeded = try {
                appContext.contentResolver.openOutputStream(uri, "wt")?.use { it.write(export.bytes) }
                    ?: throw IllegalStateException()
                true
            } catch (_: Exception) { false }
            finally { export.erase() }
            withContext(Dispatchers.Main) {
                if (pendingDiagnosticExport?.export === export) pendingDiagnosticExport = null
                export.takeRecipient()?.let { result ->
                    if (succeeded) result.success(true)
                    else result.error("diagnostic_export_failed", "diagnostic_export_failed", null)
                }
            }
        }
    }

    private fun abandonDiagnosticExport() {
        pendingDiagnosticExport?.export?.abandon()?.error("activity_destroyed", "activity_destroyed", null)
        pendingDiagnosticExport = null
    }

    private fun requestVpnPermission(result: MethodChannel.Result, ticket: Long, disclosed: Boolean) {
        val withdrawn = withdrawnConsents
        val activity = attachedActivities
        // Keystore reads remain off the main thread. No disclosure state is
        // adopted merely because an older installation has Android permission.
        operationScope.launch {
            try {
                val accepted = vpnDisclosureAccepted()
                withContext(Dispatchers.Main) {
                    when {
                        withdrawn != withdrawnConsents ->
                            result.error("session_operation_cancelled", "session_operation_cancelled", null)
                        // The activity there now asked for nothing: its Flutter engine has requests of its own.
                        activity != attachedActivities -> result.error("activity_destroyed", "activity_destroyed", null)
                        else -> beginVpnPermission(result, ticket, disclosed, accepted)
                    }
                }
            } catch (error: Throwable) {
                val code = messageCode(error, "secure_storage_read_failed")
                withContext(Dispatchers.Main) { result.error(code, code, null) }
            }
        }
    }

    private fun beginVpnPermission(result: MethodChannel.Result, ticket: Long, disclosed: Boolean, accepted: Boolean) {
        if (!sessionLifecycle.isCurrent(ticket)) {
            result.error("session_operation_cancelled", "session_operation_cancelled", null)
            return
        }
        if (vpnPermissionRequest != null) {
            result.error("permission_request_in_progress", "permission_request_in_progress", null)
            return
        }
        // prepare() revokes another app's VPN: without the disclosure accepted, stored or in this
        // request, the request is refused before it, as mayRequest refuses it whatever Android would
        // answer (audit 9/12, B6).
        val disclosure = disclosed || accepted
        val intent = if (disclosure) prepareVpnService() else null
        if (!disclosure || !VpnDisclosurePolicy.mayRequest(accepted, intent == null, disclosed)) {
            result.error("vpn_disclosure_required", "vpn_disclosure_required", null)
            return
        }
        if (intent == null) {
            completeVpnPermission(result, ticket, disclosed || accepted, alreadyAccepted = accepted)
            return
        }
        val replaced = synchronized(stateLock) { currentState }
        emitState(VpnStatus.AUTHORIZING, null, null)
        val requestCode = nextVpnPermissionRequestCode
        nextVpnPermissionRequestCode = if (requestCode == VPN_PERMISSION_REQUEST_CODE_END) VPN_PERMISSION_REQUEST_CODE_START
            else requestCode + 1
        vpnPermissionRequest = VpnPermissionRequest(requestCode, result, ticket, disclosed, replaced,
            authorizing = synchronized(stateLock) { currentState }.takeIf { it.status == VpnStatus.AUTHORIZING })
        try {
            val host = currentActivity() ?: throw IllegalStateException("activity_not_available")
            host.startActivityForResult(intent, requestCode)
        } catch (error: Exception) {
            vpnPermissionRequest = null
            emitState(VpnStatus.ERROR, null, "vpn_permission_request_failed")
            result.error("vpn_permission_request_failed", "vpn_permission_request_failed", null)
        }
    }

    /**
     * A consent request that ends with no state of its own (its activity destroyed or its completion
     * failed) must not leave its AUTHORIZING published: the application would go on asking for a
     * consent nobody is shown, and the tile would stay unavailable. Nothing is published once another
     * operation has published since. A granted request is followed by Dart's next command, which
     * replaces AUTHORIZING: an engine's old error published first would reach Dart as a new failure.
     */
    private fun leaveVpnAuthorizing(request: VpnPermissionRequest) {
        if (request.authorizing == null || synchronized(stateLock) { currentState } !== request.authorizing) return
        val engine = activeProtocol
        if (engine == null) emitState(VpnStatus.IDLE, null, null)
        // An engine kept after a stop that was not confirmed: its error stands again.
        else if (request.replaced.status == VpnStatus.ERROR && request.replaced.protocol == engine) {
            emitState(VpnStatus.ERROR, engine, request.replaced.messageCode)
        }
    }

    /** [asked] is the request whose consent dialog was shown, if one was. */
    private fun completeVpnPermission(
        result: MethodChannel.Result,
        ticket: Long,
        disclosed: Boolean,
        alreadyAccepted: Boolean = false,
        asked: VpnPermissionRequest? = null,
    ) {
        val withdrawn = withdrawnConsents
        operationScope.launch {
            try {
                sessionLifecycle.check(ticket)
                val granted = disclosed && prepareVpnService() == null
                // A consent stored for this disclosure version is not rewritten on every connect.
                if (granted && !alreadyAccepted) {
                    // Durable consent must succeed before Dart can start a tunnel.
                    sessionLifecycle.mutate(ticket) {
                        writePreference(SecureAppPreference.VPN_DISCLOSURE_VERSION, VpnDisclosurePolicy.CURRENT_VERSION)
                    }
                }
                withContext(Dispatchers.Main) {
                    if (!sessionLifecycle.isCurrent(ticket) || withdrawn != withdrawnConsents) {
                        // As withdrawVpnPermission, for a dialog already answered.
                        if (activeProtocol == null) asked?.let(::leaveVpnAuthorizing)
                        result.error("session_operation_cancelled", "session_operation_cancelled", null)
                    } else {
                        if (granted) {
                            requestNotificationPermissionIfNeeded()
                            if (activeProtocol == null) emitState(VpnStatus.IDLE, null, null)
                        } else if (refusedForAnotherVpn()) {
                            // The state names the cause: Flutter reads it there, now and on a resume.
                            emitState(VpnStatus.ERROR, null, "vpn_permission_other_vpn")
                        } else emitState(VpnStatus.ERROR, null, "vpn_permission_denied")
                        result.success(granted)
                    }
                }
            } catch (error: Throwable) {
                val code = messageCode(error, "secure_storage_write_failed")
                withContext(Dispatchers.Main) {
                    asked?.let(::leaveVpnAuthorizing)
                    result.error(code, code, null)
                }
            }
        }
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
        readStrict(SecureStorageKeyPolicy.preference(SecureAppPreference.VPN_DISCLOSURE_VERSION))
    }

    /** One command, one account/device/node. */
    private class WireGuardRound(
        val request: WireGuardRequest, val ticket: Long, val epoch: Long, val existingOnly: Boolean,
        var stealth: StealthPlan?, val alternate: WireGuardRequest?,
        var physical: PhysicalNetworkSnapshot, val stages: List<AutomaticStage>,
        /** The default network it began on; null: unknown. */
        val network: Network?,
    ) {
        var automaticAmnezia = false
        var restoredWithNewPrimary = false
        var connecting: VpnState? = null
        /**
         * The stages without an answer on [physical]. They count as blocked once another one succeeds, or
         * once a frozen tunnel has tried all those of its interface ([exhausted]).
         */
        val failed = mutableSetOf<AutomaticStage>()
        var stealthTried = false
        /** Its connection froze at once: the tunnel still looks for a path among those it has not tried. */
        var onTrial = false
        /** That search ended without an answer, and [failed] is remembered for the next connection. */
        var exhausted = false
    }

    private fun sameNodeAmnezia(request: WireGuardRequest): WireGuardRequest? {
        if (request.transport != WireGuardTransport.AUTO) return null
        // Both contracts identify the node by its literal IPv4, on distinct UDP ports.
        val profile = try {
            preparedProfiles.get(request.accountId, request.deviceId, request.locationId, amnezia = true)
        } catch (_: SecureStorageException) {
            // An unreadable optional profile does not invalidate a usable primary profile.
            null
        }
        return profile?.takeIf { it.amnezia != null && it.endpoint.substringBefore(':') == request.endpoint.substringBefore(':') }
    }

    private fun wireGuardRound(
        request: WireGuardRequest, ticket: Long, epoch: Long, existingOnly: Boolean, stealth: StealthPlan?,
    ): WireGuardRound {
        val physical = reconcilePhysicalNetworksLocked()
        val alternate = sameNodeAmnezia(request)
        automaticRoutes.observeDefault(try {
            connectivity.activeNetwork?.takeIf { physicalNetworkUsable(connectivity.getNetworkCapabilities(it)) }
        } catch (_: Exception) { null })
        return WireGuardRound(request, ticket, epoch, existingOnly, stealth, alternate, physical,
            plannedStages(request, physical, alternate != null, stealth?.candidates?.isNotEmpty() == true),
            connectivity.defaultPhysicalNetwork())
    }

    /** The stages this network is not known to block, then the others: a shortcut never hides a path that works. */
    private fun plannedStages(request: WireGuardRequest, physical: PhysicalNetworkSnapshot, hasAmnezia: Boolean,
        hasStealth: Boolean): List<AutomaticStage> {
        val planned = automaticRoutes.plan(request, physical, hasAmnezia, hasStealth)
        if (request.transport != WireGuardTransport.AUTO) return planned
        return planned + (automaticStages(hasAmnezia, hasStealth) - planned.toSet())
    }

    /**
     * The backend owns the entire furtive sequence, switching only the outbound between attempts.
     * With no intermediate AWG profile it can also retain the same interface from direct to stealth.
     * A change of profile requires a confirmed DOWN, even after an unsuccessful handshake.
     */
    private fun tryWireGuardStages(round: WireGuardRound, excludedApps: List<String>,
        timing: NativeConnectionTiming.TraceContext?): Boolean {
        val request = round.request
        var stages = round.stages
        var retriedNetwork = false
        fun current() = sessionLifecycle.isCurrent(round.ticket) && tunnelRequestEpoch.get() == round.epoch
        while (stages.isNotEmpty()) {
            val stage = stages.first()
            val combined = stage == AutomaticStage.WIREGUARD && stages.getOrNull(1) == AutomaticStage.STEALTH
            val attempt = when (stage) {
                AutomaticStage.WIREGUARD -> if (combined || round.alternate == null) request
                    else request.copy(transport = WireGuardTransport.DIRECT)
                AutomaticStage.AMNEZIAWG -> round.alternate ?: request
                AutomaticStage.STEALTH -> request.copy(transport = WireGuardTransport.STEALTH)
            }
            checkRequest(round.epoch)
            sessionLifecycle.check(round.ticket)
            wireGuardAmnezia = attempt.amnezia != null
            wireGuardIpFamilies = attempt.network.ipFamilies
            NativeConnectionTiming.span(timing, "notification") {
                WireGuardForegroundNotifier.start(appContext, VpnStatus.CONNECTING, amnezia = wireGuardAmnezia)
            }
            emitState(VpnStatus.CONNECTING, VpnProtocol.WIREGUARD, null)
            round.connecting = synchronized(stateLock) { currentState }
            val connected = wireGuard.connect(attempt, excludedApps,
                requireExistingIdentity = round.existingOnly || wireGuardAmnezia, timing = timing,
                isCurrent = ::current, stealth = if (combined || stage == AutomaticStage.STEALTH) round.stealth else null,
                // Automatique may go on through Stealth later, without touching the interface.
                stealthReady = stage == AutomaticStage.WIREGUARD && request.transport == WireGuardTransport.AUTO)
            if (!current()) return false
            round.stealthTried = round.stealthTried || wireGuard.stealthAttempted()
            val after = reconcilePhysicalNetworksLocked()
            if (connected) {
                val passed = if (combined && wireGuard.stealthCandidate() != null) AutomaticStage.STEALTH else stage
                if (passed != stage) round.failed += stage
                learnRouteLocked(round, passed, after)
                round.physical = after
                return true
            }
            val tried = stages.take(if (combined) 2 else 1)
            round.failed += tried
            stages = if (!retriedNetwork && request.transport == WireGuardTransport.AUTO &&
                after.available && after.generation != round.physical.generation &&
                (round.network == null || connectivity.defaultPhysicalNetwork() != round.network)) {
                // A failed attempt spanning a handover says nothing about either path. Mobile data that came or went
                // beside the same Wi-Fi is none.
                retriedNetwork = true
                round.failed.clear()
                round.physical = after
                round.stealth = stealthPlanFor(request)
                plannedStages(request, after, round.alternate != null, round.stealth != null)
            } else stages - tried.toSet()
            if (stages.isEmpty()) automaticRoutes.allFailed(request, round.physical, after)
            if (stages.isEmpty() || !physicalNetworkPresent()) return false
            if (!wireGuard.disconnect(timing)) throw VpnNativeException("wireguard_stop_timeout")
        }
        return false
    }

    private suspend fun connectWireGuard(request: WireGuardRequest, ticket: Long,
        requestEpoch: Long = tunnelRequestEpoch.get(), restoring: Boolean = false,
        localOnly: Boolean = false, timing: NativeConnectionTiming.TraceContext? = null,
        expectedSystemStartEpoch: Long? = null, systemAuthority: Long? = null,
        prepared: Boolean = false, automaticAmnezia: Boolean = false): Boolean = withTunnelOperation(timing) {
        // First, as it can wait: the tunnel in place is still up, and the checks below come after the wait.
        val exclusions = exclusionsBeforeStop()
        val connectionSession = NativeConnectionTiming.span(timing, "session_validation") {
            checkRequest(requestEpoch)
            if (expectedSystemStartEpoch != null && !systemStartAllows(expectedSystemStartEpoch)) {
                throw VpnNativeException("session_operation_cancelled")
            }
            if (systemAuthority != null && explicitAdmissionEpoch.get() != systemAuthority) {
                throw CancellationException("system_vpn_start_superseded")
            }
            // Until CONNECTED, a restore failing inside this hold, its session
            // checks included, releases older tile clicks (final reaudit A4).
            if (restoring) systemRestoreHoldOpen = true
            sessionLifecycle.check(ticket)
            localSession(request.accountId, request.deviceId)
        }
        // Before anything changes: a stealth request without usable entries is a local refusal
        // (the tile opens the app, a restore says an action is required).
        val stealthPlan = stealthPlanFor(request)
        activeSessionEpoch = ticket
        if (prepared && !isPreparedProfileCurrent(request)) throw VpnNativeException("cached_profile_unavailable")
        var automaticWithOnlyAmnezia = automaticAmnezia
        if (restoring) {
            val saved = resumeRegistry.snapshot() ?: throw VpnNativeException("system_vpn_resume_unavailable")
            val session = localSession(saved.profile)
            if (!heldByRestore(saved) || saved.profile.wireGuardRequest != request ||
                usableSession(saved.profile.accountId, session)?.fingerprint != saved.sessionFingerprint ||
                localIdentity(saved.profile) != saved.identityFingerprint) throw VpnNativeException("system_vpn_resume_identity_changed")
            automaticWithOnlyAmnezia = saved.profile.automaticAmnezia
            // The reservation may predate a network wait or a pause between attempts.
            checkPermanentVpnStillOurs()
        } else if (request.amnezia != null) {
            // The server issued this profile for the public key already registered by the app.
            // Never replace a missing identity when starting a tunnel.
            wireGuard.existingIdentityFingerprint(request.accountId, amnezia = true)
        }
        // A previous automatic start could only use AWG. If WG is now ready on this same
        // device and node, make it the primary again. A manual AWG profile stays manual.
        val primary = if (automaticWithOnlyAmnezia) {
            preparedProfiles.get(request.accountId, request.deviceId, request.locationId, amnezia = false)
                ?.takeIf { it.endpoint.substringBefore(':') == request.endpoint.substringBefore(':') }
                ?.copy(transport = WireGuardTransport.AUTO)
        } else null
        val round = wireGuardRound(primary ?: request, ticket, requestEpoch, restoring || localOnly,
            if (primary == null) stealthPlan else stealthPlanFor(primary))
        round.automaticAmnezia = automaticWithOnlyAmnezia && primary == null
        round.restoredWithNewPrimary = restoring && primary != null
        ensureNoCrossAccountTunnel(request.accountId)
        // The tile checks permission once, here under the mutex after the local checks. A refusal
        // opens the app without a global error and without admitting an explicit connection.
        ensureVpnAuthorized(publishFailure = expectedSystemStartEpoch == null)
        if (!restoring) { admitExplicitCommand(); beginExplicitConnection() }
        // Refused up to here, the connection leaves the tunnel in place its resume record and state
        // (audit 9/12, B5). They end before that tunnel is stopped.
        if (!restoring) NativeConnectionTiming.span(timing, "resume_invalidation") { invalidateResumeRecord() }
        // A previous stop may have timed out while Android was still finishing
        // the same service teardown.  The active marker is deliberately kept
        // in that case; retry its stop now instead of leaving the process
        // permanently locked until the application is restarted.
        if (activeProtocol != null) NativeConnectionTiming.spanSuspend(timing, "stop_worker") { disconnectLocked(userInitiated = false, timing = timing) }
        startWireGuardLocked(round, connectionSession, restoring, timing, exclusions)
    }

    private fun startWireGuardLocked(round: WireGuardRound, connectionSession: String, restoring: Boolean,
        timing: NativeConnectionTiming.TraceContext?, exclusions: List<String>?): Boolean {
        val request = round.request
        val ticket = round.ticket
        val requestEpoch = round.epoch
        setActiveMetadata(
            accountId = request.accountId,
            deviceId = request.deviceId,
            locationId = request.locationId,
            locationName = request.locationName,
            amnezia = request.amnezia != null,
        )
        val excludedApps = beginTunnelExclusions(startedByAndroid = restoring, before = exclusions)
        if (restoring) systemRestoreInstance = tunnelInstanceEpoch.get()
        emitState(VpnStatus.PREPARING, VpnProtocol.WIREGUARD, null)
        val preparing = synchronized(stateLock) { currentState }
        // A timed-out backend call can still own a TUN. Retain the active marker until DOWN is certain.
        activeProtocol = VpnProtocol.WIREGUARD
        val connected = try {
            tryWireGuardStages(round, excludedApps, timing)
        } catch (error: VpnNativeException) {
            val stopped = wireGuard.disconnect(timing)
            if (stopped) clearWireGuardActiveLocked()
            else emitState(VpnStatus.ERROR, VpnProtocol.WIREGUARD, "wireguard_stop_timeout")
            if (stopped && endCancelledConnection(ticket, requestEpoch, round.connecting ?: preparing)) throw VpnNativeException("session_operation_cancelled")
            throw if (stopped) error else VpnNativeException("wireguard_stop_timeout", error)
        } catch (error: Exception) {
            val stopped = wireGuard.disconnect(timing)
            if (stopped) clearWireGuardActiveLocked()
            else emitState(VpnStatus.ERROR, VpnProtocol.WIREGUARD, "wireguard_stop_timeout")
            if (stopped && endCancelledConnection(ticket, requestEpoch, round.connecting ?: preparing)) throw VpnNativeException("session_operation_cancelled")
            throw if (stopped) VpnNativeException("wireguard_start_failed", error)
            else VpnNativeException("wireguard_stop_timeout", error)
        }
        val stealthPlan = round.stealth
        if (!connected) {
            val stopped = wireGuard.disconnect(timing)
            if (stopped) {
                val amnezia = wireGuardAmnezia
                clearWireGuardActiveLocked()
                // The handshake wait also returns early for a newer command or
                // session end: that is a cancellation, not a timeout (A08-03).
                if (!sessionLifecycle.isCurrent(ticket) || tunnelRequestEpoch.get() != requestEpoch) {
                    emitState(VpnStatus.IDLE, null, null)
                    WireGuardForegroundNotifier.startProtocol(appContext, null, VpnStatus.IDLE)
                    throw VpnNativeException("session_operation_cancelled")
                }
                // Where the stealth engine could be used, no physical network present says so (a
                // network is present without being validated: furtif contract §0). An automatic
                // connection times out as stealth once the engine was tried.
                val code = when {
                    stealthPlan != null && !physicalNetworkPresent() -> "network_unavailable"
                    round.stealthTried -> "stealth_handshake_timeout"
                    else -> "wireguard_handshake_timeout"
                }
                if (code != "network_unavailable") UpdateNotes.unanswered(appContext)
                // A restore shows itself again and tries once more (startSystemRestore).
                if (!restoring) emitState(VpnStatus.ERROR, VpnProtocol.WIREGUARD, code, amnezia = amnezia)
                throw VpnNativeException(code)
            }
            emitState(VpnStatus.ERROR, VpnProtocol.WIREGUARD, "wireguard_stop_timeout")
            throw VpnNativeException("wireguard_stop_timeout")
        }
        try {
            NativeConnectionTiming.span(timing, "postproof_notification") {
                checkRequest(requestEpoch)
                val candidate = wireGuard.stealthCandidate()
                // The profile keeps the transport asked for, never the one that won.
                publishProvenTunnel(QuickTileProfile(VpnProtocol.WIREGUARD, request.accountId,
                    request.deviceId, request.locationId, request.locationName, wireGuardRequest = request,
                    automaticAmnezia = round.automaticAmnezia), ticket, restoring,
                    if (restoring) null else connectionSession, replacePrimary = round.restoredWithNewPrimary) {
                    wireGuardStealth = candidate != null
                    stealthCandidateCount = stealthPlan?.candidates?.size ?: 0
                    // A new tunnel may start waiting for a network: never with the stall of the one before.
                    stealthStalled = false
                    stealthRequest = request.takeIf { candidate != null }
                    tunnelRound = round
                    sessionLifecycle.publish(ticket) {
                        checkRequest(requestEpoch)
                        connectedAtMillis = System.currentTimeMillis()
                        emitState(VpnStatus.CONNECTED, VpnProtocol.WIREGUARD, null)
                        // « Stealth » as the state's transport says it, never the preference.
                        WireGuardForegroundNotifier.update(appContext, VpnStatus.CONNECTED, isStealth = candidate != null)
                    }
                }
                // Without the physical callback the inventory is unreadable too (see
                // physicalCallbackRegistered): an empty tracker would show a network wait all along.
                if (physicalCallbackRegistered) {
                    wireGuardRecoveryInstance = tunnelInstanceEpoch.get()
                    val physical = reconcilePhysicalNetworksLocked()
                    wireGuardRecovery.start(wireGuardRecoveryInstance, physical, wireGuard.recoveryBaseline())
                    if (candidate != null) stealthOutbound.start(physical.outageGeneration)
                    refreshWireGuardRecoveryLocked(sample = false)
                    startWireGuardRecoveryObserverLocked()
                }
                // A failed callback registration can hide the inventory. Unknown presence then
                // permits a probe, never a remembered blockage for an unidentified network.
                if (round.physical.available || (!physicalCallbackRegistered && physicalNetworkPresent())) {
                    val observation = InitialConnection(round, InitialTunnelWatch(wireGuard.recoveryBaseline()))
                    initialConnection = observation
                    if (!physicalCallbackRegistered) watchInitialConnectionWithoutCallback(observation)
                }
            }
        } catch (error: Exception) {
            vpnNoLongerEstablished()
            val stopped = wireGuard.disconnect(timing)
            if (stopped) clearWireGuardActiveLocked()
            if (stopped && endCancelledConnection(ticket, requestEpoch, round.connecting ?: preparing)) throw VpnNativeException("session_operation_cancelled")
            throw if (stopped) error else VpnNativeException("wireguard_stop_timeout", error)
        }
        if (initialConnection != null) runCatching { wireGuard.probeTunnel() }
        systemRestoreHoldOpen = false
        // A restore connected after a failed attempt: older tile clicks that failure released stay refused.
        if (restoring) releasedSystemStartEpoch.compareAndSet(systemStartPublicationEpoch.get(), NO_RELEASED_SYSTEM_START)
        return true
    }

    /**
     * A connection whose engine stopped after its request or session stopped
     * being current was cancelled, not failed: publish IDLE as the handshake
     * wait does (A08-03), unless another operation has published since this
     * connection's own CONNECTING (final reaudit A2/B11).
     */
    private fun endCancelledConnection(ticket: Long, requestEpoch: Long, ownConnecting: VpnState): Boolean {
        if (sessionLifecycle.isCurrent(ticket) && tunnelRequestEpoch.get() == requestEpoch) return false
        if (synchronized(stateLock) { currentState } !== ownConnecting) return false
        emitState(VpnStatus.IDLE, null, null)
        WireGuardForegroundNotifier.startProtocol(appContext, null, VpnStatus.IDLE)
        return true
    }

    private suspend fun connectOpenVpn(args: Map<String, Any?>, ticket: Long, requestEpoch: Long,
        timing: NativeConnectionTiming.TraceContext? = null): Boolean = withTunnelOperation(timing) {
        // First, as it can wait: the tunnel in place is still up, and the checks below come after the wait.
        val exclusions = exclusionsBeforeStop()
        val connectionSession = NativeConnectionTiming.span(timing, "session_validation") {
            checkRequest(requestEpoch)
            sessionLifecycle.check(ticket)
            localSession(args.requiredString(ACCOUNT_ID), args.requiredString(DEVICE_ID))
        }
        if (openVpn.isRevocationBlocked(args.requiredString(ACCOUNT_ID), args.requiredString(DEVICE_ID))) {
            throw VpnNativeException("openvpn_identity_cleanup_pending")
        }
        activeSessionEpoch = ticket
        // Admitted here: a system start ends at once. The resume record ends below, after the last check.
        admitExplicitCommand()
        beginExplicitConnection()
        ensureVpnAuthorized()
        val accountId = args.requiredString(ACCOUNT_ID)
        val deviceId = args.requiredString(DEVICE_ID)
        val locationId = args.requiredString(LOCATION_ID)
        val locationName = args.requiredDisplayName(LOCATION_NAME)
        ensureNoCrossAccountTunnel(accountId)
        // Refused up to here (consent, arguments, another account's tunnel), the connection leaves the
        // tunnel in place its resume record and state (audit 9/12, B5). They end before that tunnel is
        // stopped.
        NativeConnectionTiming.span(timing, "resume_invalidation") { invalidateResumeRecord() }
        // OpenSSL shutdown can complete just after the first bounded wait.
        // Reconcile the retained handle/service before creating a replacement
        // session, while still refusing to run two VPNs concurrently.
        if (activeProtocol != null) NativeConnectionTiming.spanSuspend(timing, "stop_worker") { disconnectLocked(userInitiated = false, timing = timing) }
        setActiveMetadata(accountId, deviceId, locationId, locationName)
        OpenVpnService.excludeApplications(beginTunnelExclusions(startedByAndroid = false, before = exclusions))
        emitState(VpnStatus.PREPARING, VpnProtocol.OPENVPN, null)
        NativeConnectionTiming.span(timing, "vpn_service_start") { OpenVpnService.start(appContext) }
        if (!NativeConnectionTiming.span(timing, "vpn_service_await") { OpenVpnService.awaitReady(OPENVPN_SERVICE_START_TIMEOUT_MS) }) {
            OpenVpnService.stop(appContext)
            clearActiveMetadata()
            emitState(VpnStatus.ERROR, VpnProtocol.OPENVPN, "openvpn_service_start_failed")
            throw VpnNativeException("openvpn_service_start_failed")
        }
        emitState(VpnStatus.CONNECTING, VpnProtocol.OPENVPN, null)
        // As with WireGuard, the active marker begins before native start so
        // an unconfirmed stop can never be followed by a competing tunnel.
        activeProtocol = VpnProtocol.OPENVPN
        markOpenVpnStart()
        val started = try {
            openVpn.connect(accountId, deviceId, args, timing = timing,
                replacing = tileFollowing(accountId, deviceId, locationId, args)) {
                sessionLifecycle.isCurrent(ticket) && tunnelRequestEpoch.get() == requestEpoch
            }
        } catch (error: VpnNativeException) {
            val stopped = openVpn.disconnect(timing)
            if (stopped) clearOpenVpnActiveLocked()
            if (!stopped) emitState(VpnStatus.ERROR, VpnProtocol.OPENVPN, "openvpn_stop_timeout")
            throw if (stopped) error else VpnNativeException("openvpn_stop_timeout", error)
        } catch (error: Exception) {
            val stopped = openVpn.disconnect()
            if (stopped) clearOpenVpnActiveLocked()
            if (!stopped) emitState(VpnStatus.ERROR, VpnProtocol.OPENVPN, "openvpn_stop_timeout")
            throw if (stopped) VpnNativeException("openvpn_start_failed", error)
            else VpnNativeException("openvpn_stop_timeout", error)
        }
        if (!started.isConnected()) {
            val stopped = openVpn.disconnect(timing)
            if (stopped) clearOpenVpnActiveLocked()
            if (stopped) {
                emitState(VpnStatus.ERROR, VpnProtocol.OPENVPN, started.messageCode())
                throw VpnNativeException(started.messageCode())
            }
            emitState(VpnStatus.ERROR, VpnProtocol.OPENVPN, "openvpn_stop_timeout")
            throw VpnNativeException("openvpn_stop_timeout")
        }
        try {
            checkRequest(requestEpoch)
            NativeConnectionTiming.span(timing, "postproof_notification") { publishOpenVpnConnection(QuickTileProfile(VpnProtocol.OPENVPN, accountId, deviceId, locationId,
                locationName, openVpnNetwork = TunnelNetworkSpec.from(args, legacyOpenVpn = true)), sessionPayload = connectionSession) }
        } catch (error: Exception) {
            vpnNoLongerEstablished()
            val stopped = openVpn.disconnect(timing)
            if (stopped) clearOpenVpnActiveLocked()
            throw if (stopped) error else VpnNativeException("openvpn_stop_timeout", error)
        }
        true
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
        val shown = synchronized(stateLock) { currentState }
        if (activeProtocol != null || systemStartInFlight || shown.status != VpnStatus.IDLE ||
            shown.systemProtection == systemProtectionSnapshot()) return
        emitState(shown.status, shown.protocol, shown.messageCode, replacing = shown)
    }

    private fun clearWireGuardActiveLocked() {
        stopWireGuardRecoveryLocked()
        WireGuardForegroundNotifier.stop(appContext)
        activeProtocol = null
        clearActiveMetadata()
    }

    private fun clearOpenVpnActiveLocked() {
        OpenVpnService.stop(appContext)
        activeProtocol = null
        clearActiveMetadata()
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
    private suspend fun disconnect(userInitiated: Boolean, ticket: Long, stopHost: Boolean = false,
        requestEpoch: Long = tunnelRequestEpoch.get(), timing: NativeConnectionTiming.TraceContext? = null): Boolean {
        if (userInitiated) cancelRecovery()
        return withTunnelOperation(timing) {
            checkRequest(requestEpoch)
            sessionLifecycle.check(ticket)
            val stopping = activeProtocol
            val amnezia = wireGuardAmnezia
            val stop: suspend () -> Boolean = {
                NativeConnectionTiming.spanSuspend(timing, "stop_worker") { disconnectLocked(userInitiated, timing) }
            }
            if (!stopHost) {
                invalidateSystemResume()
                return@withTunnelOperation stop()
            }
            val refused = stopThenEndResume { stop() }
            // Asks for Android's settings only on a host that stays: the permanent VPN's.
            SharedVpnHost.stopIfNotPermanent()
            WireGuardForegroundNotifier.startProtocol(appContext, null, VpnStatus.IDLE, requiresAction = true)
            synchronized(systemStartLock) { republishIdleAfterHostStop() }
            if (refused != null) {
                val code = messageCode(refused, "system_vpn_resume_storage_failed")
                emitState(VpnStatus.ERROR, stopping, code, amnezia = amnezia)
                WireGuardForegroundNotifier.startProtocol(appContext, stopping, VpnStatus.ERROR,
                    requiresAction = trafficUnprotectedAfter(code), amnezia = amnezia)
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
                    StoragePatience.atOnce { deleteSlot(SecureStorageKeyPolicy.systemVpnResume()) }
                    showResumeEnded()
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
        noteDurableResume(null)
        false
    }

    private suspend fun disconnectLocked(userInitiated: Boolean, timing: NativeConnectionTiming.TraceContext? = null): Boolean {
        stopWireGuardRecoveryLocked()
        val protocol = activeProtocol
        if (protocol == null) {
            showIdleWithoutTunnelLocked()
            return true
        }
        // Android's answers about this tunnel stand no longer: its interface may go at any time now.
        vpnNoLongerEstablished()
        emitState(VpnStatus.DISCONNECTING, protocol, null)
        if (protocol == VpnProtocol.OPENVPN) {
            OpenVpnService.update(appContext, VpnStatus.DISCONNECTING)
        } else {
            WireGuardForegroundNotifier.update(appContext, VpnStatus.DISCONNECTING)
        }
        var stopped = when (protocol) {
            VpnProtocol.WIREGUARD -> wireGuard.disconnect(timing)
            VpnProtocol.OPENVPN -> try {
                inOpenVpnTransition { openVpn.disconnect(timing) }
            } catch (_: Exception) {
                false
            }
        }
        if (stopped && protocol == VpnProtocol.OPENVPN) OpenVpnService.stop(appContext)
        if (!stopped) throw VpnNativeException(showUnconfirmedStopLocked(protocol))
        if (protocol == VpnProtocol.WIREGUARD) WireGuardForegroundNotifier.stop(appContext)
        activeProtocol = null
        clearActiveMetadata()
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
        when (protocol) {
            VpnProtocol.WIREGUARD -> WireGuardForegroundNotifier.update(appContext, VpnStatus.ERROR)
            VpnProtocol.OPENVPN -> OpenVpnService.update(appContext, VpnStatus.ERROR)
        }
        return code
    }

    /** A rejected WireGuard attachment must leave every other profile on the device usable. */
    private suspend fun renewRevokedWireGuardKey(accountId: String, deviceId: String, publicKey: String,
        ticket: Long, epoch: Long): String = withTunnelOperation {
        fun checkAvailable() {
            sessionLifecycle.check(ticket)
            checkRequest(epoch)
            if (activeProtocol != null || systemStartInFlight || vpnPermissionRequest != null ||
                currentState.status !in setOf(VpnStatus.IDLE, VpnStatus.ERROR)) {
                throw VpnNativeException("wireguard_identity_in_use")
            }
        }
        if (publicKey.length != 44) throw VpnNativeException("invalid_arguments")
        checkAvailable()
        localSession(accountId, deviceId, identityMismatch = "session_operation_cancelled")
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

    /** Whether [publicKey] is the AmneziaWG key stored here. An unreadable store refuses the binding. */
    private fun holdsAmneziaKey(accountId: String, publicKey: String): Boolean = try {
        wireGuard.existingIdentityFingerprint(accountId, amnezia = true) == wireGuardIdentityFingerprint(publicKey)
    } catch (error: VpnNativeException) {
        if (error.code == "wireguard_identity_store_failed") throw error
        false
    }

    /** Under the tunnel mutex. Never remove the registered key under a running engine. */
    private suspend fun stopActiveAmnezia(accountId: String, ticket: Long): Boolean {
        if (!wireGuardAmnezia || activeAccountId != accountId || activeProtocol != VpnProtocol.WIREGUARD) return false
        sessionLifecycle.check(ticket)
        cancelRecovery()
        cancelSystemStart()
        invalidateSystemResume()
        disconnectLocked(userInitiated = true)
        return true
    }

    private suspend fun clearAmneziaIdentity(accountId: String, expectedDevice: ExpectedDeviceIdentity, ticket: Long) =
        withTunnelOperation {
            requireAccountSession(ticket, accountId)
            expectedDevice.requireCurrent(readStrict(SecureStorageKeyPolicy.currentDevice(accountId)))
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
        requireAccountSession(ticket, accountId)
        // Device writes use this same tunnel mutex. An old server response must
        // never erase the replacement device's local keys or resume records.
        expectedDevice.requireCurrent(readStrict(SecureStorageKeyPolicy.currentDevice(accountId)))
        cancelRecovery()
        cancelSystemStart()
        invalidateSystemResume()
        if (activeAccountId == accountId && activeProtocol != null) disconnectLocked(userInitiated = true)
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
            requireAccountSession(ticket, accountId)
            if (openVpnIdentityUse.get() != use) return@withTunnelOperation
            val running = activeProtocol == VpnProtocol.OPENVPN && activeAccountId == accountId && activeDeviceId == deviceId
            if (running || resumeRegistry.snapshot()?.profile?.let {
                    it.protocol == VpnProtocol.OPENVPN && it.accountId == accountId && it.deviceId == deviceId } == true) {
                cancelRecovery()
                invalidateSystemResume()
            }
            if (running) disconnectLocked(userInitiated = true)
            sessionLifecycle.check(ticket)
            openVpn.clearIdentity(accountId, deviceId)
            quickTileProfiles.clearIf(accountId, deviceId, VpnProtocol.OPENVPN)
        }

    private suspend fun cleanRevokedOpenVpnIdentity(target: RevokedOpenVpnIdentity, ticket: Long): OpenVpnRevocationState =
        withTunnelOperation {
            fun checkCurrent() {
                requireAccountSession(ticket, target.accountId)
                if (readSlot(SecureStorageKeyPolicy.currentDevice(target.accountId)) != target.deviceId) {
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
                        val resume = resumeRegistry.snapshot()
                        if (resume?.profile?.let { it.accountId == target.accountId && it.deviceId == target.deviceId &&
                                it.protocol == VpnProtocol.OPENVPN } == true) invalidateSystemResume()
                    } catch (error: Exception) {
                        Log.w(LOG_TAG, "OpenVPN cleanup: resume record left, ${messageCode(error, "system_vpn_resume_storage_failed")}")
                    }
                    if (activeProtocol == VpnProtocol.OPENVPN && activeAccountId == target.accountId && activeDeviceId == target.deviceId) {
                        openVpnTransition = true
                        // The cleanup stops this tunnel's engine.
                        vpnNoLongerEstablished()
                    }
                },
                clearTile = { quickTileProfiles.clearIf(target.accountId, target.deviceId, VpnProtocol.OPENVPN) },
                publish = { state ->
                    checkCurrent()
                    revocationState = state
                    // Preserve a WireGuard tunnel or an unrelated device's metadata.
                    if (activeProtocol == VpnProtocol.OPENVPN && activeAccountId == target.accountId &&
                        activeDeviceId == target.deviceId) {
                        if (state.tunnelStopped) clearOpenVpnActiveLocked()
                        else connectedAtMillis = null
                    }
                    if (activeProtocol == null || (activeProtocol == VpnProtocol.OPENVPN &&
                            activeAccountId == target.accountId && activeDeviceId == target.deviceId)) {
                        emitState(if (state.inProgress) VpnStatus.DISCONNECTING else VpnStatus.ERROR,
                            VpnProtocol.OPENVPN, shownCode(state))
                    } else {
                        val snapshot = synchronized(stateLock) { currentState }
                        emitState(snapshot.status, snapshot.protocol, snapshot.messageCode)
                    }
                },
            ) } catch (error: Exception) {
                // One of its own checks failed: nothing runs any more, and its « in progress » would stay shown.
                val left = revocationState?.copy(inProgress = false)
                revocationState = left
                val shown = synchronized(stateLock) { currentState }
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
     * an OpenVPN certificate that is due (renewOpenVpn). The permission is
     * checked after every local check, as VpnService.prepare revokes another
     * app's VPN: a click refused locally never calls it. [stopRestore]: the
     * click stops what a system start without a tunnel shows (VpnQuickTileService,
     * userStopEndsSystemRestore), in the app. [stopping]: the tile decided this
     * click as a stop of what it read (a connected tunnel, a tunnel recovery): it
     * never connects, also once that tunnel ended for good in between.
     */
    internal fun toggleFromQuickTile(stopRestore: Boolean = false, stopping: Boolean = false, onComplete: (String?) -> Unit) {
        // Preserve the user's action before cancelling a pending connection:
        // its cleanup may clear activeProtocol before this worker can run.
        val action = if (stopRestore && userStopEndsSystemRestore()) QuickTileAction.DISCONNECT
            else quickTileAction(activeProtocol, userStopPermanentVpn())
        if (action == QuickTileAction.OPEN_SETTINGS) {
            // Only the tile service may launch with startActivityAndCollapse:
            // a bridge start is blocked in the background on Android 14+ (C2-03).
            onComplete(QUICK_TILE_OPEN_SETTINGS)
            return
        }
        // A stop that finds nothing left to stop connects nothing: a command took over meanwhile, or the
        // tunnel it was to stop (a recovery, a connected tunnel) ended for good while the tile read the
        // permanent VPN on the main thread (review of E1-E3: a stop click on « Reconnexion… » connected).
        if ((stopRestore || stopping) && action == QuickTileAction.CONNECT) {
            onComplete(null)
            return
        }
        // The app's own request is on its way to a tunnel: a click read before the tile said so
        // must not connect the profile that request is replacing (A7).
        if (action == QuickTileAction.CONNECT && appRequest.get()) {
            onComplete(null)
            return
        }
        if (!sessionLifecycle.isCurrent(sessionLifecycle.ticket())) {
            // Signed out, whatever the action (an engine may still be retained):
            // the tile asks to open the app first (A11-03; final reaudit A3).
            onComplete(QUICK_TILE_SESSION_REQUIRED)
            return
        }
        val release = holdProcessRestart()
        cancelSystemStart()
        cancelRecovery()
        val ticket = sessionLifecycle.ticket()
        val requestEpoch = tunnelRequestEpoch.get()
        val publicationEpoch = systemStartPublicationEpoch.get()
        val publications = publicationSequence.get()
        if (activeProtocol == VpnProtocol.OPENVPN) openVpn.cancelPendingConnection()
        operationScope.launch {
            var failureCode: String? = null
            var selectedProfile: QuickTileProfile? = null
            try {
                sessionLifecycle.check(ticket)
                checkRequest(requestEpoch)
                if (action == QuickTileAction.DISCONNECT) {
                    disconnect(userInitiated = true, ticket = ticket, stopHost = true, requestEpoch = requestEpoch)
                } else {
                    checkRequest(requestEpoch)
                    sessionLifecycle.check(ticket)
                    val profile = quickTileProfiles.read()
                        ?: throw VpnNativeException("quick_tile_profile_unavailable")
                    selectedProfile = profile
                    checkQuickTileProfile(profile)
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
                            expectedSystemStartEpoch = publicationEpoch,
                        )
                        VpnProtocol.OPENVPN -> reconnectOpenVpn(profile, ticket, requestEpoch = requestEpoch,
                            expectedSystemStartEpoch = publicationEpoch)
                    }
                }
            } catch (error: Throwable) {
                synchronized(systemStartLock) {
                    if (sessionLifecycle.isCurrent(ticket) && tunnelRequestEpoch.get() == requestEpoch &&
                        systemStartAllows(publicationEpoch)) {
                        val code = messageCode(error, "quick_tile_operation_failed")
                        failureCode = code
                        // A local refusal that changed no state only opens the
                        // app; it is not a global VPN error (A11-03).
                        if (!quickTileFailureOpensApplication(code) || publicationSequence.get() != publications) {
                            val shown = synchronized(stateLock) { currentState }.takeIf {
                                publicationSequence.get() != publications &&
                                    it.status == VpnStatus.ERROR && it.messageCode == code
                            }
                            // A stop that ended its tunnel, then failed on its record, named that tunnel's protocol.
                            val protocol = activeProtocol ?: selectedProfile?.protocol ?: shown?.protocol
                            val terminal = shown?.takeIf { protocol == VpnProtocol.WIREGUARD && it.protocol == protocol }
                            val amnezia = terminal?.amnezia ?:
                                if (activeProtocol == null) selectedProfile?.amnezia == true else wireGuardAmnezia
                            if (terminal == null) emitState(VpnStatus.ERROR, protocol, code, amnezia = amnezia)
                            WireGuardForegroundNotifier.startProtocol(appContext, protocol, VpnStatus.ERROR,
                                requiresAction = trafficUnprotectedAfter(code), amnezia = amnezia)
                        }
                    }
                }
            } finally {
                withContext(Dispatchers.Main) {
                    // A late callback may refresh the current tile, but must
                    // never open the app because an obsolete command failed.
                    synchronized(systemStartLock) {
                        onComplete(failureCode.takeIf {
                            sessionLifecycle.isCurrent(ticket) && tunnelRequestEpoch.get() == requestEpoch &&
                                systemStartAllows(publicationEpoch)
                        })
                    }
                }
            }
        }.invokeOnCompletion { release() }
    }

    internal fun quickTileState(): VpnState = synchronized(stateLock) { currentState }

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
        profile.wireGuardRequest?.takeIf { it.transport == WireGuardTransport.STEALTH }?.let(::stealthPlanFor)
        if (profile.protocol != VpnProtocol.OPENVPN) return
        if (openVpn.isRevocationBlocked(profile.accountId, profile.deviceId)) {
            throw VpnNativeException("openvpn_identity_cleanup_pending")
        }
        quickTileProfiles.requireOpenVpnIdentity(profile, identity)
        val held = openVpnRequestGate.remainingSeconds(profile.accountId, profile.deviceId) ?: return
        if (openVpn.peekRenewalRequired(profile.accountId, profile.deviceId)) throw openVpnRateLimited(held)
    }

    /** Throws what the storage refused for a moment: that is no answer. */
    private fun canQuickTileConnect(profile: QuickTileProfile?): Boolean {
        if (profile == null || !sessionLifecycle.isCurrent(sessionLifecycle.ticket())) return false
        return try {
            VpnDisclosurePolicy.mayStart(vpnDisclosureAccepted(), !vpnPermissionMissing).also { allowed ->
                if (allowed) checkQuickTileProfile(profile)
            }
        } catch (error: Exception) {
            if (error.isTransientStorageFailure()) throw error
            if ((error as? VpnNativeException)?.code == OPENVPN_RENEWAL_RATE_LIMITED) recheckTileAfterRateLimit(profile)
            false
        }
    }

    /** An active tile is read on request only: once the API accepts a renewal again, nothing else would say so. */
    private fun recheckTileAfterRateLimit(profile: QuickTileProfile) {
        tileRecheck.getAndSet(operationScope.launch {
            // Looked at again regularly: this wait stops while the phone sleeps, the API's delay does not.
            while (true) {
                val seconds = openVpnRequestGate.remainingSeconds(profile.accountId, profile.deviceId) ?: break
                delay(minOf(seconds * 1_000L, PhysicalNetworkSignal.DEADLINE_LOOK_MS))
            }
            VpnQuickTileService.requestUpdate(appContext)
        })?.cancel()
    }

    /**
     * Storage and Keystore reads belong to the tile's IO snapshot loader.
     * They wait for nothing here: loadQuickTileSnapshot first draws a tunnel that has ended, then has its pauses.
     * [deviceStopping]: what the tile offers once the tunnel has ended with the device.
     */
    internal fun quickTileSnapshot(deviceStopping: Boolean = false): QuickTileSnapshot = StoragePatience.atOnce {
        val state = if (deviceStopping) VpnState() else quickTileState()
        // Only an idle tile offers the profile: with a tunnel, nothing more is read.
        val idle = state.status in setOf(VpnStatus.IDLE, VpnStatus.ERROR)
        var profile: QuickTileProfile? = null
        var canConnect = false
        var unreadable = false
        try {
            profile = quickTileProfiles.read()
            canConnect = idle && canQuickTileConnect(profile)
        } catch (error: Exception) {
            unreadable = idle && error.isTransientStorageFailure()
        }
        QuickTileSnapshot(state, profile, canConnect, appRequest = !deviceStopping && appRequest.get(), unreadable = unreadable)
    }

    /**
     * The snapshot the tile draws. A Keystore busy for a moment says nothing about the profile: it is asked again
     * after short pauses, while the tile keeps what it shows, unless [refused], told before each of them, finds that
     * it shows a tunnel; only once for a device that stops, which waits for one drawing of the tile. If it still
     * fails, the tile is drawn without the profile, and asked to read it again later: nothing else would.
     */
    internal suspend fun loadQuickTileSnapshot(deviceStopping: Boolean = false,
        refused: suspend (QuickTileSnapshot) -> Unit = {}): QuickTileSnapshot {
        for (pause in if (deviceStopping) StoragePatience.PAUSES_MS.take(1) else StoragePatience.PAUSES_MS) {
            val snapshot = quickTileSnapshot(deviceStopping)
            if (!snapshot.unreadable) {
                tileStorageFailures.set(0)
                return snapshot
            }
            if (!deviceStopping) refused(snapshot)
            delay(pause)
        }
        return quickTileSnapshot(deviceStopping).also {
            if (it.unreadable) recheckTileAfterStorageFailure() else tileStorageFailures.set(0)
        }
    }

    /** Each time later, up to about twenty minutes: a storage that stays broken must not keep the tile awake. */
    private fun recheckTileAfterStorageFailure() {
        val pause = TILE_STORAGE_RECHECK_MS shl minOf(tileStorageFailures.getAndIncrement(), 8)
        tileRecheck.getAndSet(operationScope.launch {
            delay(pause)
            VpnQuickTileService.requestUpdate(appContext)
        })?.cancel()
    }

    private suspend fun reconnectOpenVpn(profile: QuickTileProfile, ticket: Long,
        requestEpoch: Long = tunnelRequestEpoch.get(), restoring: Boolean = false,
        recoveryConsumed: Boolean = false, expectedSystemStartEpoch: Long? = null,
        systemAuthority: Long? = null): Boolean = withTunnelOperation {
        // First, as it can wait: the tunnel in place is still up, and the checks below come after the wait.
        val exclusions = exclusionsBeforeStop()
        checkRequest(requestEpoch)
        if (expectedSystemStartEpoch != null && !systemStartAllows(expectedSystemStartEpoch)) {
            throw VpnNativeException("session_operation_cancelled")
        }
        if (systemAuthority != null && explicitAdmissionEpoch.get() != systemAuthority) {
            throw CancellationException("system_vpn_start_superseded")
        }
        // Until CONNECTED, a restore failing inside this hold, its session
        // checks included, releases older tile clicks (final reaudit A4).
        if (restoring) systemRestoreHoldOpen = true
        sessionLifecycle.check(ticket)
        var connectionSession = localSession(profile)
        if (openVpn.isRevocationBlocked(profile.accountId, profile.deviceId)) {
            throw VpnNativeException("openvpn_identity_cleanup_pending")
        }
        activeSessionEpoch = ticket
        // What an earlier attempt of this restore renewed: the identity it activated, which the
        // reserved record does not name yet, and that activation's network. Null if the storage refused it:
        // the identity in place is then the former one.
        var renewedBefore: RecoveryRenewal? = null
        if (restoring) {
            val saved = resumeRegistry.snapshot() ?: throw VpnNativeException("system_vpn_resume_unavailable")
            if (!heldByRestore(saved) || saved.profile != profile ||
                usableSession(profile.accountId, localSession(profile))?.fingerprint != saved.sessionFingerprint) {
                throw VpnNativeException("system_vpn_resume_identity_changed")
            }
            val identity = localIdentity(profile)
            renewedBefore = restoreRenewal?.takeIf { it.admission == systemStartPublicationEpoch.get() }?.last?.named(identity)
            if (identity != saved.identityFingerprint && renewedBefore == null) {
                throw VpnNativeException("system_vpn_resume_identity_changed")
            }
            checkPermanentVpnStillOurs()
            cancelRecovery()
            recoveryPolicy.newRequest(recoveryConsumed)
        }
        // The click read this profile before the mutex: a connection that ended since may have replaced its identity.
        if (!restoring) quickTileProfiles.requireOpenVpnIdentity(profile, localIdentity(profile))
        ensureNoCrossAccountTunnel(profile.accountId)
        // A certificate that is due is renewed below, once the host is ready, instead of
        // sending the user back to the application. While the API holds a renewal nothing can start without,
        // this start could only fail: it is refused before Android is asked for the VPN, which another app may hold.
        val certificate = openVpn.certificateStatus(profile.accountId, profile.deviceId)
        if (certificate.renewalRequired) openVpnRequestGate.remainingSeconds(profile.accountId, profile.deviceId)?.let { throw openVpnRateLimited(it) }
        ensureVpnAuthorized(publishFailure = expectedSystemStartEpoch == null)
        if (!restoring) { admitExplicitCommand(); beginExplicitConnection() }
        // Refused up to here, the click leaves the tunnel in place its resume record and state (audit
        // 9/12, B5). They end before that tunnel is stopped.
        if (!restoring) invalidateResumeRecord()
        if (activeProtocol != null) disconnectLocked(userInitiated = false)
        setActiveMetadata(
            profile.accountId,
            profile.deviceId,
            profile.locationId,
            profile.locationName,
        )
        OpenVpnService.excludeApplications(beginTunnelExclusions(startedByAndroid = restoring, before = exclusions))
        if (restoring) systemRestoreInstance = tunnelInstanceEpoch.get()
        emitState(VpnStatus.PREPARING, VpnProtocol.OPENVPN, null)
        OpenVpnService.start(appContext)
        if (!OpenVpnService.awaitReady(OPENVPN_SERVICE_START_TIMEOUT_MS)) {
            OpenVpnService.stop(appContext)
            clearActiveMetadata()
            throw VpnNativeException("openvpn_service_start_failed")
        }
        emitState(VpnStatus.CONNECTING, VpnProtocol.OPENVPN, null)
        activeProtocol = VpnProtocol.OPENVPN
        markOpenVpnStart()
        val isCurrent = { sessionLifecycle.isCurrent(ticket) && tunnelRequestEpoch.get() == requestEpoch }
        // The renewed activation may carry another tunnel network than the profile's.
        var proven = renewedBefore?.let { profile.copy(openVpnNetwork = it.network) } ?: profile
        var renewed = false
        val started = try {
            // A restore tries again when the API cannot be reached, as when no network can. The new identity is
            // active before Core starts: a later attempt of this restore proves it, also when this one
            // connects and is lost before its record names that identity.
            // Kept as the activation tells it, never read again: a storage that refused that read made it a stranger's
            // to the next attempt.
            var activated: RestoreRenewal? = null
            val start = startOpenVpn(profile.accountId, profile.deviceId, profile.locationId, ticket, certificate,
                proven.openVpnNetwork, unreachableIsTransient = restoring, activating = {
                    if (restoring) {
                        activated = RestoreRenewal(systemStartPublicationEpoch.get(), it.after(renewedBefore))
                        restoreRenewal = activated
                    }
                }, isCurrent = isCurrent)
            // Any other answer than the storage's comes from Core, which starts with a stored identity.
            if (start.renewedNetwork != null && start.started.messageCode() !in STORAGE_REFUSAL_CODES) activated?.stored = true
            // The session may have been renewed for the renewal's request: arm the resume for its access.
            start.session?.let { connectionSession = it }
            start.renewedNetwork?.let { network ->
                renewed = true
                proven = profile.copy(openVpnNetwork = network)
            }
            start.started
        } catch (error: Throwable) {
            val stopped = runCatching { openVpn.disconnect() }.getOrDefault(false)
            if (stopped) clearOpenVpnActiveLocked()
            throw if (stopped) error else VpnNativeException("openvpn_stop_timeout", error)
        }
        if (!started.isConnected()) {
            val stopped = runCatching { openVpn.disconnect() }.getOrDefault(false)
            if (stopped) clearOpenVpnActiveLocked()
            throw if (stopped) VpnNativeException(started.messageCode())
            else VpnNativeException("openvpn_stop_timeout")
        }
        try {
            checkRequest(requestEpoch)
            publishOpenVpnConnection(proven, restoring, if (restoring) null else connectionSession,
                renewedRecoveryConsumed = if ((renewed || renewedBefore != null) && restoring) recoveryConsumed else null)
        } catch (error: Exception) {
            vpnNoLongerEstablished()
            val stopped = openVpn.disconnect()
            if (stopped) clearOpenVpnActiveLocked()
            throw if (!stopped) VpnNativeException("openvpn_stop_timeout", error)
                else interruptedBeforeProof(error)?.takeIf { restoring } ?: error
        }
        systemRestoreHoldOpen = false
        // A restore connected after a failed attempt: older tile clicks that failure released stay refused.
        if (restoring) releasedSystemStartEpoch.compareAndSet(systemStartPublicationEpoch.get(), NO_RELEASED_SYSTEM_START)
        true
    }

    /**
     * What startOpenVpn started. [renewedNetwork]: the network of the activation that renewed the certificate,
     * null when the local one started. [session]: the one a renewal was asked with, null without a renewal.
     */
    private class OpenVpnStart(val started: OpenVpnStartResult, val renewedNetwork: TunnelNetworkSpec? = null, val session: String? = null)

    /** The [last] renewal by an attempt of the restore admitted as [admission] (systemStartPublicationEpoch), for the next ones. */
    private class RestoreRenewal(val admission: Long, val last: RecoveryRenewal) {
        /** [last] is known to be in place: it is told before the storage takes it, which may refuse it. */
        var stored = false
    }

    /** A renewal held until the API accepts it again; the error it ends in says when, if known. */
    private fun openVpnRateLimited(seconds: Int?, cause: Throwable? = null): VpnNativeException {
        openVpnRetryAtMillis = seconds?.let { System.currentTimeMillis() + it * 1_000L }
        return VpnNativeException(OPENVPN_RENEWAL_RATE_LIMITED, cause)
    }

    /**
     * After a transient start failure [code] of a recovery or a restore: the time left before the
     * API accepts a renewal for this device again (its 429's Retry-After), waited out with the TUN
     * held or the record reserved. Null: the usual backoff (no deadline known, or another failure).
     */
    private fun renewalRetryAfterMillis(accountId: String, deviceId: String, code: String): Long? =
        if (code != OPENVPN_RENEWAL_RATE_LIMITED) null
        else openVpnRequestGate.remainingSeconds(accountId, deviceId)?.let { it * 1_000L }

    private fun renewalRetryAfterMillis(profile: QuickTileProfile, code: String): Long? =
        renewalRetryAfterMillis(profile.accountId, profile.deviceId, code)

    /**
     * The pause between two tries of a recovery or a restore, ended early by a network change. One that began
     * while the API held the renewals of this device ends with that delay, counted by the API while the
     * phone sleeps too.
     */
    private suspend fun pauseReconnection(accountId: String, deviceId: String, millis: Long) {
        val held = openVpnRequestGate.remainingSeconds(accountId, deviceId) != null
        physicalNetworkSignal.pause(millis) { held && openVpnRequestGate.remainingSeconds(accountId, deviceId) == null }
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

    /**
     * Under the tunnel mutex, Core stopped: the start of a recovery, a tile click or a system restore. A
     * [certificate] that is due is renewed first (renewOpenVpn). When that renewal cannot be made for now
     * (the API out of reach, failing, holding it, or still applying it; a storage that failed for a moment),
     * a certificate that is still usable starts Core all the same, and the next start asks for the renewal
     * again, with the same CSR. A refusal of the API (session, subscription, device, revoked profile) is final:
     * the certificate it would have replaced never gets round it. If that certificate cannot start Core either,
     * only the renewal is left: this start fails as its renewal did, whatever refused it, even if Core only says so
     * while it stops. One the server refused, which a renewal whose answer was lost has revoked, is not presented
     * again (OpenVpnCertificateStatus.usable).
     * What no renewal repairs ([ENGINE_START_FAILURES]) is still told as it is.
     */
    private suspend fun startOpenVpn(accountId: String, deviceId: String, locationId: String, ticket: Long,
        certificate: OpenVpnCertificateStatus, network: TunnelNetworkSpec? = null, unreachableIsTransient: Boolean,
        activating: (RecoveryRenewal) -> Unit = {}, isCurrent: () -> Boolean): OpenVpnStart {
        if (!certificate.renewalDue) return OpenVpnStart(openVpn.reconnectLocal(accountId, deviceId, network, isCurrent = isCurrent))
        var activated = false
        val renewalFailure = try {
            return renewOpenVpn(accountId, deviceId, locationId, ticket, unreachableIsTransient,
                activating = { activated = true; activating(it) }, isCurrent = isCurrent)
        } catch (error: Exception) {
            val impossibleForNow = transientStartFailure(error) != null ||
                (error.cause as? OpenVpnRenewalRefused)?.isTransient == true
            if (!impossibleForNow || activated || !certificate.usable || !openVpn.hasUsableNetwork()) throw error
            error
        }
        Log.i(LOG_TAG, "OpenVPN renewal: impossible for now, starting with the current certificate")
        val session = localSession(accountId, deviceId)
        val started = openVpn.reconnectLocal(accountId, deviceId, network, acceptDue = true, isCurrent = isCurrent)
        // A start answers with its first outcome: Core can still refuse it while it stops, and only its session says so.
        val refusals = listOfNotNull(started.messageCode(), openVpn.sessionFailure)
        if (!started.isConnected() && !refusals.all(::startFailureIsTransient) && refusals.none { it in ENGINE_START_FAILURES }) {
            Log.i(LOG_TAG, "OpenVPN renewal: the current certificate could not start either, ${refusals.last()}")
            // That refusal hides a stop left unconfirmed, behind which nothing waits for the API.
            if (!openVpn.disconnect()) throw VpnNativeException("openvpn_stop_timeout")
            throw renewalFailure
        }
        return OpenVpnStart(started, session = session)
    }

    /**
     * Under the tunnel mutex, Core stopped: replaces a certificate that is due, then starts
     * Core with the new identity. This renewal is the only control-plane request made without
     * Flutter, so that a recovery, a tile click or a system restore never needs the application
     * opened for it. Whatever the server or the network refuses is published as
     * openvpn_renewal_required: a connection started in the application then renews with the
     * account's own error handling, and presents the CSR kept pending here. A renewable session's
     * access that expires within five minutes is renewed first (sessionForApi).
     *
     * Four refusals are answered here. A 429 (six creations or renewals an hour per device) holds
     * every request for this device until its Retry-After, and nothing is sent before: both end
     * in openvpn_renewal_rate_limited with that deadline, which a recovery or a restore waits out
     * (renewalRetryAfterMillis). A 409 openvpn_renewal_expired (the certificate the pending CSR
     * obtained has expired since) is renewed once more at once, with a new key: that CSR can never
     * renew again. A 409 openvpn_operation_pending that names a few seconds (the node has not applied
     * the renewal yet) is asked again twice after them, with the same CSR; one that names none (another
     * operation of this device) waits for the next try. A 401 that a session rotation explains is
     * sent once more with the access it left (sessionAfterRefusal). With [unreachableIsTransient] (a recovery or a restore, which try
     * again later), an API that did not answer the request (OpenVpnRenewalRefused.isTransient:
     * transport, timeout, a 5xx, a renewal still pending) ends as the absence of network does.
     * [activating] is told the identity just before it is stored: a start withdrawn after that ends
     * without an answer.
     */
    private suspend fun renewOpenVpn(accountId: String, deviceId: String, locationId: String, ticket: Long,
        unreachableIsTransient: Boolean, activating: (RecoveryRenewal) -> Unit, isCurrent: () -> Boolean): OpenVpnStart {
        openVpnRequestGate.remainingSeconds(accountId, deviceId)?.let { throw openVpnRateLimited(it) }
        val initial = sessionForApi(accountId, deviceId, ticket, isCurrent)
        val (session, activation) = try {
            requestOpenVpnActivation(accountId, deviceId, ticket, initial, isCurrent)
        } catch (refused: OpenVpnRenewalRefused) {
            // Fixed reasons and HTTP statuses only: the device trace of a refused renewal.
            Log.i(LOG_TAG, "OpenVPN renewal: refused, ${refused.reason}")
            // A pending renewal that names a longer delay than those waited here is held the same way.
            if (refused.reason == OpenVpnRenewalRefused.status(429).reason ||
                (refused.retryAfterSeconds ?: 0) > MAX_PENDING_RENEWAL_WAIT_SECONDS) {
                refused.retryAfterSeconds?.let { openVpnRequestGate.defer(accountId, deviceId, it) }
                throw openVpnRateLimited(openVpnRequestGate.remainingSeconds(accountId, deviceId), refused)
            }
            val unreachable = refused.reason == OpenVpnRenewalRefused.NETWORK || unreachableIsTransient && refused.isTransient
            throw VpnNativeException(if (unreachable) "network_unavailable" else "openvpn_renewal_required", refused)
        }
        val network = try {
            TunnelNetworkSpec.from(activation, legacyOpenVpn = true)
        } catch (error: Exception) {
            throw VpnNativeException("openvpn_renewal_required", error)
        }
        if (!isCurrent()) throw VpnNativeException("session_operation_cancelled")
        Log.i(LOG_TAG, "OpenVPN renewal: certificate received")
        val following = tileFollowing(accountId, deviceId, locationId, activation)
        return OpenVpnStart(openVpn.connect(accountId, deviceId, activation, replacing = { identity ->
            following(identity).also { activating(RecoveryRenewal(identity, network)) }
        }, isCurrent = isCurrent), network, session)
    }

    /** The tile's part of an activation for [locationId] that replaces the stored OpenVPN identity, whether its tunnel is proven or not. */
    private fun tileFollowing(accountId: String, deviceId: String, locationId: String,
        activation: Map<String, Any?>): (String) -> RelatedRecords = { identity ->
        quickTileProfiles.followingOpenVpnIdentity(accountId, deviceId, locationId,
            TunnelNetworkSpec.from(activation, legacyOpenVpn = true), identity)
    }

    /**
     * Under the tunnel mutex: the activation for the pending CSR, and the session that obtained it.
     * Each refusal below is answered at most once: a 409 openvpn_renewal_expired with a new key, a
     * 401 with the access a rotation left. A renewal issued already and still pending is asked again with the
     * same CSR after the delay the API then names, [PENDING_RENEWAL_RETRIES] times: it does not count those
     * requests, but counts each one it refuses for another operation of the device, without a delay. Anything
     * else is thrown as it came.
     */
    private suspend fun requestOpenVpnActivation(accountId: String, deviceId: String, ticket: Long, initial: String,
        isCurrent: () -> Boolean): Pair<String, Map<String, Any?>> {
        var session = initial
        var csr = openVpn.getOrCreateCsr(accountId, deviceId, renewal = true)
        var newKey = false
        var sessionRenewed = false
        var pendingAnswers = 0
        while (true) {
            try {
                return session to openVpnRenewal.renew(session, deviceId, csr, isCurrent)
            } catch (refused: OpenVpnRenewalRefused) {
                if (refused.reason == OpenVpnRenewalRefused.RENEWAL_EXPIRED && !newKey) {
                    Log.i(LOG_TAG, "OpenVPN renewal: refused, ${refused.reason}; new key")
                    newKey = true
                    csr = openVpn.getOrCreateCsr(accountId, deviceId, renewal = true, replacePending = true)
                } else if (refused.reason == OpenVpnRenewalRefused.status(401).reason && !sessionRenewed) {
                    // A rotation retires the previous access at once: one in flight elsewhere, or sent
                    // here and left unanswered, refuses the access sessionForApi kept.
                    sessionRenewed = true
                    session = sessionAfterRefusal(accountId, deviceId, ticket, session, isCurrent) ?: throw refused
                    Log.i(LOG_TAG, "OpenVPN renewal: refused, ${refused.reason}; sent again with the renewed session")
                } else if (refused.reason == OpenVpnRenewalRefused.OPERATION_PENDING && pendingAnswers++ < PENDING_RENEWAL_RETRIES) {
                    val seconds = refused.retryAfterSeconds ?: throw refused
                    if (seconds > MAX_PENDING_RENEWAL_WAIT_SECONDS) throw refused
                    Log.i(LOG_TAG, "OpenVPN renewal: ${refused.reason}; asked again in $seconds s")
                    waitWhileCurrent(seconds * 1_000L, isCurrent)
                } else throw refused
            }
        }
    }

    /** A short wait under the tunnel mutex: a command received meanwhile never waits for its end. */
    private suspend fun waitWhileCurrent(millis: Long, isCurrent: () -> Boolean) {
        val end = android.os.SystemClock.elapsedRealtime() + millis
        while (isCurrent()) {
            val left = end - android.os.SystemClock.elapsedRealtime()
            if (left <= 0) return
            delay(minOf(left, CURRENT_CHECK_MS))
        }
        throw VpnNativeException("session_operation_cancelled")
    }

    /**
     * Session reads (lot S review, P6): a Keystore key that is gone leaves the
     * stored session permanently undecryptable, so it is reported as corrupt,
     * as for the Google slot (C5-03). An unavailable Keystore stays transient.
     * Guest credential and auto-resume reads follow the same rule (final reaudit B33).
     */
    private inline fun <T> sessionRead(read: () -> T): T = try {
        read()
    } catch (error: SecureStorageException) {
        throw if (error.keyMissing) SecureStorageException("secure_storage_corrupt", error) else error
    }

    private fun readStoredSession(): String? {
        val activeUserId = readSlot(SecureStorageKeyPolicy.activeUser())
        return if (activeUserId == null) {
            // No account session, no "address to confirm" flag to keep: its former slots name accounts.
            verification.deleteFormerSlots()
            readSlot(SecureStorageKeyPolicy.pendingSession())
        } else {
            readSlot(SecureStorageKeyPolicy.accountSession(activeUserId))
        }
    }

    /**
     * Which slot holds the stored session: "account" (active user), "pending"
     * (a registered admission never restored) or null. Strict: a failed read
     * is reported and nothing is erased (C4-03).
     */
    private fun readStoredSessionBinding(): String? = when {
        readStrict(SecureStorageKeyPolicy.activeUser()) != null -> "account"
        readStrict(SecureStorageKeyPolicy.pendingSession()) != null -> "pending"
        else -> null
    }

    private fun prepareStoredAccountSession(args: Map<String, Any?>) {
        val accountId = args.requiredString(ACCOUNT_ID)
        val previous = readStrict(SecureStorageKeyPolicy.activeUser())
        if (previous != accountId || readStrict(SecureStorageKeyPolicy.accountSession(accountId)) != args.requiredString(PAYLOAD)) {
            cancelSystemStart()
            cancelRecovery()
            invalidateSystemResume()
            // The registered device survives sign-out and account switches. Each account keeps
            // its own encrypted key until the profile or device is removed.
            if (previous != null && previous != accountId) {
                quickTileProfiles.clearIf(previous, amnezia = true)
                store.updateSlotsAtomically(emptyMap(), preparedDeviceSlots(previous))
            }
        }
    }

    private fun writeStoredAccountSession(args: Map<String, Any?>) {
        val accountId = args.requiredString(ACCOUNT_ID)
        val payload = args.requiredString(PAYLOAD)
        val sessionSlot = SecureStorageKeyPolicy.accountSession(accountId)
        val renewalState = setOf(SecureStorageKeyPolicy.accountSessionRefresh(accountId),
            SecureStorageKeyPolicy.accountSessionRenewalPending(accountId))
        if (readStrict(sessionSlot) != payload && renewalState.any { readStrict(it) != null }) {
            // Another session (a new login): the renewal grant and a pending request belong to the
            // one it replaces, and leave in the commit that stores the new access.
            store.updateSlotsAtomically(mapOf(sessionSlot to payload), renewalState)
        } else {
            writeSlot(sessionSlot, payload)
        }
        writeSlot(SecureStorageKeyPolicy.activeUser(), accountId)
        deleteSlot(SecureStorageKeyPolicy.pendingSession())
    }

    /** How a Dart write of the active account's access relates to a renewed pair stored natively. */
    private enum class AccessWrite { SAME, STALE, NEW }

    /**
     * Null when the account is not the active one or holds no renewal grant: today's handling.
     * Otherwise SAME (the stored payload), STALE (read before a native rotation: an earlier
     * expires_at, or an access a rotation of this process replaced, since an upgrade's one-hour
     * access expires before the legacy one), or NEW (another session for the account). A guest
     * holds no grant: only the access this process replaced is STALE for it.
     */
    private fun renewedAccessWrite(accountId: String, payload: String): AccessWrite? {
        if (readStrict(SecureStorageKeyPolicy.activeUser()) != accountId) return null
        val stored = readStrict(SecureStorageKeyPolicy.accountSession(accountId)) ?: return null
        val retired = stored != payload && synchronized(retiredAccess) { retiredAccess[accountId]?.contains(payload) == true }
        if (readStrict(SecureStorageKeyPolicy.accountSessionRefresh(accountId)) == null) return AccessWrite.STALE.takeIf { retired }
        if (stored == payload) return AccessWrite.SAME
        if (retired) return AccessWrite.STALE
        val incoming = validateSystemVpnSessionPayload(payload, Instant.MIN)?.expiresAt ?: return AccessWrite.NEW
        val current = validateSystemVpnSessionPayload(stored, Instant.MIN)?.expiresAt ?: return AccessWrite.NEW
        return if (incoming.isBefore(current)) AccessWrite.STALE else AccessWrite.NEW
    }

    /**
     * Without the tunnel mutex: storageWriteAccountSession of [args] would change nothing, the session
     * being open and its account's stored access the same, or kept over it. Any doubt answers false.
     */
    private fun accountSessionUnchanged(args: Map<String, Any?>, ticket: Long): Boolean = try {
        val accountId = args.requiredString(ACCOUNT_ID)
        val payload = args.requiredString(PAYLOAD)
        sessionLifecycle.isCurrent(ticket) && readStrict(SecureStorageKeyPolicy.activeUser()) == accountId &&
            when (renewedAccessWrite(accountId, payload)) {
                AccessWrite.SAME, AccessWrite.STALE -> true
                AccessWrite.NEW -> false
                null -> readStrict(SecureStorageKeyPolicy.accountSession(accountId)) == payload &&
                    readStrict(SecureStorageKeyPolicy.pendingSession()) == null
            }
    } catch (_: Exception) {
        false
    }

    private fun replaceStoredGuestSession(args: Map<String, Any?>, ticket: Long) {
        val accountId = args.requiredString(ACCOUNT_ID)
        requireAccountSession(ticket, accountId)
        val sessionSlot = SecureStorageKeyPolicy.accountSession(accountId)
        val previousPayload = readStrict(sessionSlot)
            ?: throw VpnNativeException("system_vpn_resume_session_invalid")
        val payload = args.requiredString(PAYLOAD)
        // Flutter just verified the guest and its account with /me. The wall clock
        // only decides whether the new access can also carry a system resume.
        if (validateSystemVpnSessionPayload(payload, Instant.MIN) == null) {
            throw VpnNativeException("system_vpn_resume_session_invalid")
        }
        // A guest never holds a renewal grant; were one stored, its pair is kept as for any Dart write.
        renewedAccessWrite(accountId, payload)?.let { if (it != AccessWrite.NEW) return }
        val profile = provenConnectionProfile?.takeIf {
            it.accountId == accountId && currentState.status == VpnStatus.CONNECTED &&
                activeProtocol == it.protocol && activeAccountId == it.accountId &&
                (wireGuardAmnezia == it.amnezia || it.wireGuardRequest?.transport == WireGuardTransport.AUTO) &&
                activeDeviceId == it.deviceId && activeLocationId == it.locationId &&
                readStrict(SecureStorageKeyPolicy.currentDevice(accountId)) == it.deviceId
        }
        val identity = profile?.let {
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
        try {
            sessionLifecycle.mutate(ticket) {
                fun commit(encodedResume: String) {
                    // A guest never holds a renewal grant; none may outlive the session it belonged to.
                    store.updateSlotsAtomically(
                        mapOf(sessionSlot to payload, SecureStorageKeyPolicy.systemVpnResume() to encodedResume),
                        setOf(SecureStorageKeyPolicy.pendingSession(), SecureStorageKeyPolicy.accountSessionRefresh(accountId),
                            SecureStorageKeyPolicy.accountSessionRenewalPending(accountId)),
                    )
                    noteDurableResume(encodedResume)
                }
                // No tunnel proves another profile than the record's: a restore between two attempts, a
                // recovery or the next system start may still bring that one back. Its record only
                // follows the access, as in commitSessionRotation, and what is shown of it stays.
                if (profile == null &&
                    resumeRegistry.moveSession(previousPayload, payload) { moved -> moved?.let(::commit) }) {
                    resumeStorageFailure = false
                    return@mutate
                }
                val ready = resumeRegistry.renewSession(previousPayload, payload, profile, identity, ::commit)
                resumeState = if (ready) ResumeState.READY else ResumeState.UNAVAILABLE
                resumeError = null
                resumeStorageFailure = false
            }
        } catch (error: Exception) {
            resumeStorageFailed(error)
            throw error
        }
    }

    private fun endSession(cause: SessionEndCause): CompletableDeferred<SessionTermination> = synchronized(sessionEndLock) {
        sessionLifecycle.beginEnd(cause)
        vpnPermissionRequest = vpnPermissionRequest?.copy(disclosureAccepted = false)
        sessionEndTask?.takeIf { !it.isCompleted }?.let { return@synchronized it }
        cancelRecovery()
        cancelSystemStart()
        if (activeProtocol == VpnProtocol.OPENVPN) openVpn.cancelPendingConnection()
        val done = CompletableDeferred<SessionTermination>()
        sessionEndTask = done
        // A failed early notice must never leave this shared result pending:
        // every later logout would wait on it (C2-02).
        try {
            emitState(VpnStatus.DISCONNECTING, activeProtocol, "session_ending")
            when (activeProtocol) {
                VpnProtocol.OPENVPN -> OpenVpnService.update(appContext, VpnStatus.DISCONNECTING)
                VpnProtocol.WIREGUARD -> WireGuardForegroundNotifier.update(appContext, VpnStatus.DISCONNECTING)
                null -> Unit
            }
        } catch (_: Exception) { /* The termination below still runs and reports. */ }
        operationScope.launch {
            var confirmed: SessionTermination? = null
            try {
                var revoked = false
                val ended = withTunnelOperation {
                    automaticRoutes.clear()
                    // If erasing tokens later fails, a separately committed tombstone
                    // still prevents the previous valid session from being resumed.
                    endResumeAtOnce()
                    endSessionAttempt(stop = { disconnectLocked(userInitiated = true).also {
                        SharedVpnHost.stopIfNotPermanent()
                        WireGuardForegroundNotifier.startProtocol(appContext, null, VpnStatus.IDLE, requiresAction = true)
                    } },
                        erase = {
                            // Only a voluntary end revokes automatic guest recovery.
                            revoked = sessionLifecycle.termination?.revokeGuestRecovery == true
                            sessionLifecycle.purge { store.clearSessionMaterial(disableGuestAutoResume = revoked) }
                            // The purge deleted the resume record too, even when its tombstone
                            // above could not be written: no process restart stays armed.
                            noteDurableResume(null)
                        })
                }
                confirmed = settleEnd(done, ended, revoked) { settled ->
                    resumeState = if (settled.sessionCleared) ResumeState.UNAVAILABLE else ResumeState.BLOCKED
                    resumeError = settled.storageError
                    emitState(if (settled.tunnelStopped) VpnStatus.IDLE else VpnStatus.ERROR,
                        activeProtocol, settled.stopError ?: settled.storageError)
                }
            } finally {
                // An unexpected failure is reported as an unfinished, retryable end.
                if (confirmed == null) {
                    settleEnd(done, SessionTermination(stopError = "native_operation_failed"), revoked = false)
                }
            }
        }
        done
    }

    /**
     * Settles an end under [sessionEndLock]: a request either joins it before this
     * point or starts a new end. A voluntary request that joined after the erase
     * still revokes automatic guest recovery before any caller is answered (P1).
     * That second erase runs outside the lock, which the main thread takes to
     * receive a sign-out; the end is then settled once, whoever joined meanwhile.
     */
    private fun settleEnd(done: CompletableDeferred<SessionTermination>, ended: SessionTermination,
        revoked: Boolean, publish: (SessionTermination) -> Unit = {}): SessionTermination {
        var result = ended
        var revocationOwed = !revoked
        while (true) {
            synchronized(sessionEndLock) {
                if (!result.sessionCleared || !revocationOwed || sessionLifecycle.termination?.revokeGuestRecovery != true) {
                    return sessionLifecycle.finish(result).also { settled ->
                        // A failed publication never keeps the callers waiting (C2-02).
                        runCatching { publish(settled) }
                        done.complete(settled)
                    }
                }
            }
            revocationOwed = false
            result = try {
                sessionLifecycle.purge { store.clearSessionMaterial(disableGuestAutoResume = true) }
                result
            } catch (error: Exception) {
                result.copy(sessionCleared = false,
                    storageError = (error as? SecureStorageException)?.code ?: "secure_storage_write_failed")
            }
        }
    }

    private fun requireAccountSession(ticket: Long, accountId: String) {
        sessionLifecycle.check(ticket)
        if (readSlot(SecureStorageKeyPolicy.activeUser()) != accountId ||
            readSlot(SecureStorageKeyPolicy.accountSession(accountId)) == null) {
            throw VpnNativeException("session_operation_cancelled")
        }
    }

    /**
     * The server accepted to move this device, and ends that move even if the app gives it up: the tile's profile
     * of another place goes in the same write, as for a profile given there ([cachePreparedProfile]).
     */
    private fun storeLocationMigration(args: Map<String, Any?>) {
        val payload = args.requiredString(PAYLOAD)
        val formerPlace = quickTileProfiles.slotOfAnotherPlace(args.requiredString(ACCOUNT_ID),
            args.requiredString(DEVICE_ID), JSONObject(payload).getString("target_location_id"))
        // Drawn again even if refused: when the disk alone refuses, this process no longer reads that profile, and
        // the same write asked again finds no place to take away.
        try {
            store.updateSlotsAtomically(mapOf(args.locationMigrationSlot() to payload), setOfNotNull(formerPlace))
        } finally {
            if (formerPlace != null) VpnQuickTileService.requestUpdate(appContext)
        }
    }

    private fun Map<String, Any?>.locationMigrationSlot(): SecureStorageSlot =
        SecureStorageKeyPolicy.locationMigration(
            requiredString(ACCOUNT_ID),
            requiredString(DEVICE_ID),
        )

    private fun readPreference(preference: SecureAppPreference): String? =
        readSlot(SecureStorageKeyPolicy.preference(preference))

    private fun writePreference(preference: SecureAppPreference, value: String) {
        writeSlot(SecureStorageKeyPolicy.preference(preference), value)
    }

    private fun writeStoredLocale(call: MethodCall) {
        val args = call.requireMap()
        val rawValue = args[VALUE]
        val slot = SecureStorageKeyPolicy.preference(SecureAppPreference.LOCALE)
        when (rawValue) {
            null -> deleteSlot(slot)
            is String -> writeSlot(slot, NativeLocalePolicy.canonicalTag(rawValue)
                ?: throw VpnNativeException("invalid_arguments"))
            else -> throw VpnNativeException("invalid_arguments")
        }
    }

    // A former flag moves only while this session admits writes: never back after its purge.
    private fun readStoredVerificationNeeded(accountId: String, ticket: Long): Boolean? =
        verification.read(accountId) { move -> sessionLifecycle.mutate(ticket) { move() } }

    private fun writeStoredVerificationNeeded(args: Map<String, Any?>) {
        val accountId = args.requiredString(ACCOUNT_ID)
        val value = args[VALUE] as? Boolean ?: throw VpnNativeException("invalid_arguments")
        verification.write(accountId, value)
    }

    private fun readSlot(slot: SecureStorageSlot): String? = store.read(slot.scope, slot.key)

    /**
     * Validates and stores what POST /v1/devices/{id}/stealth returned for the account's current
     * device. Under the tunnel mutex and the session's mutation fence, as storageWriteCurrentDevice:
     * an import still in flight when the session ends or the device changes recreates nothing.
     */
    private suspend fun importStealthEntries(args: Map<String, Any?>, ticket: Long): Map<String, Any> {
        val accountId = args.requiredString(ACCOUNT_ID)
        val deviceId = args.requiredString(DEVICE_ID)
        val locationId = args.requiredString(LOCATION_ID)
        val destination = args.requiredString(DESTINATION)
        val payload = args.requiredString(PAYLOAD)
        return withTunnelOperation {
            requireAccountSession(ticket, accountId)
            sessionLifecycle.mutate(ticket) {
                if (readStrict(SecureStorageKeyPolicy.currentDevice(accountId)) != deviceId) {
                    throw VpnNativeException("session_operation_cancelled")
                }
                val entries = StealthEntries.fromApi(payload, deviceId, locationId, destination, Instant.now())
                writeSlot(SecureStorageKeyPolicy.stealthEntries(accountId), entries.encode())
                entries.importSummary()
            }
        }.also { VpnQuickTileService.requestUpdate(appContext) } // a stealth profile can start again
    }

    /** The account's stealth entries. A record that cannot be read again is deleted, and none is returned. */
    private fun storedStealthEntries(accountId: String): StealthEntries? {
        val slot = SecureStorageKeyPolicy.stealthEntries(accountId)
        val raw = try {
            readSlot(slot)
        } catch (error: SecureStorageException) {
            // The read has already removed a corrupt record; anything else is not proof of corruption.
            if (error.code == "secure_storage_corrupt") return null else throw error
        } ?: return null
        return StealthEntries.decode(raw) ?: run {
            deleteSlot(slot)
            null
        }
    }

    /**
     * The stealth entries [request]'s transport may use: the account's, usable now for its device,
     * location and endpoint, with a build that has the engine. Without them a stealth request is
     * refused, and an automatic one can still use the two direct profiles.
     */
    private fun stealthPlanFor(request: WireGuardRequest): StealthPlan? {
        if (request.transport == WireGuardTransport.DIRECT) return null
        if (request.amnezia != null) throw VpnNativeException("invalid_arguments")
        val stealth = request.transport == WireGuardTransport.STEALTH
        if (BuildConfig.STEALTH_ENGINE_VERSION.isEmpty()) {
            if (stealth) throw VpnNativeException("stealth_engine_unavailable")
            return null
        }
        val entries = try {
            storedStealthEntries(request.accountId)
        } catch (error: Exception) {
            if (stealth) throw error
            null
        }?.takeIf { it.usableFor(request.deviceId, request.locationId, request.endpoint, Instant.now()) }
        if (entries == null) {
            if (stealth) throw VpnNativeException(STEALTH_ENTRIES_UNAVAILABLE)
            return null
        }
        return StealthPlan(entries, physicalIpv6Route(), ::physicalNetworkPresent)
    }

    /**
     * The network a system start waits for: validated, as always, unless the profile may go through
     * the stealth engine, where a network present is enough (furtif contract §0): Android's
     * validation probe may never get through where that engine is needed.
     */
    private fun restoreHasNetwork(profile: QuickTileProfile): Boolean =
        if (profile.wireGuardRequest?.let(::stealthPossible) == true) physicalNetworkPresent() else openVpn.hasUsableNetwork()

    /** Whether a connection of [request] may go through the stealth engine; never throws. */
    private fun stealthPossible(request: WireGuardRequest): Boolean = when (request.transport) {
        WireGuardTransport.DIRECT -> false
        WireGuardTransport.STEALTH -> true
        WireGuardTransport.AUTO -> try { stealthPlanFor(request) != null } catch (_: Exception) { false }
    }

    /**
     * A physical network is present (furtif contract §0): INTERNET and NOT_VPN, validated or not.
     * Unknown (Android 11 refusing the capabilities to this process) counts as present.
     */
    @Suppress("DEPRECATION")
    private fun physicalNetworkPresent(): Boolean = try {
        connectivity.allNetworks.any { physicalNetworkUsable(connectivity.getNetworkCapabilities(it)) }
    } catch (_: Exception) {
        true
    }

    /** A present physical network has an IPv6 default route: the entries' IPv6 addresses are worth a try. */
    @Suppress("DEPRECATION")
    private fun physicalIpv6Route(): Boolean = try {
        connectivity.allNetworks.any { network ->
            physicalNetworkUsable(connectivity.getNetworkCapabilities(network)) &&
                connectivity.getLinkProperties(network)?.routes?.any {
                    it.isDefaultRoute && it.destination.address is Inet6Address
                } == true
        }
    } catch (_: Exception) {
        false
    }

    /**
     * What the physical networks offer (NetworkReachability). Unknown when Android refuses their
     * capabilities to this process (Android 11, see physicalCallbackRegistered).
     */
    @Suppress("DEPRECATION")
    private fun networkReachability(): String = NetworkReachability.of(try {
        connectivity.allNetworks.mapNotNull { network ->
            connectivity.getNetworkCapabilities(network)?.takeIf { physicalNetworkUsable(it) }?.let { capabilities ->
                NetworkReachability.Reading(
                    validated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                    captivePortal = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL),
                )
            }
        }
    } catch (_: Exception) {
        null
    })

    private fun writeSlot(slot: SecureStorageSlot, value: String) {
        store.write(slot.scope, slot.key, value)
    }

    private fun deleteSlot(slot: SecureStorageSlot) {
        store.delete(slot.scope, slot.key)
    }

    private fun ensureVpnAuthorized(publishFailure: Boolean = true) {
        if (!vpnDisclosureAccepted()) {
            throw VpnNativeException("vpn_disclosure_required")
        }
        if (prepareVpnService() != null) {
            if (publishFailure) emitState(VpnStatus.ERROR, null, "vpn_permission_required")
            throw VpnNativeException("vpn_permission_required")
        }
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
        val existingAccount = activeAccountId
        if (activeProtocol != null && existingAccount != null && existingAccount != accountId) {
            throw VpnNativeException("tunnel_active_for_another_account")
        }
        // A same-account marker may represent a stop that completed just after
        // the caller's bounded wait. The connect paths reconcile it before
        // starting another tunnel. Only a different account is rejected here.
    }

    /**
     * Ends [protocol]'s tunnel, which stopped without the user, with ERROR [cause]. Only for a tunnel
     * whose engine reported it down: a recovery without usable stealth entries keeps its tunnel
     * (restartStealthOutboundLocked).
     */
    private suspend fun tunnelEndedUnexpectedly(
        protocol: VpnProtocol,
        cause: String = "tunnel_disconnected",
        ticket: Long,
    ) = withTunnelOperation {
        if (!sessionLifecycle.isCurrent(ticket)) return@withTunnelOperation
        if (activeProtocol != protocol) return@withTunnelOperation
        // The late report of an earlier tunnel: the one in place runs.
        if (protocol == VpnProtocol.WIREGUARD && wireGuard.isConnected()) return@withTunnelOperation
        vpnNoLongerEstablished()
        if (stopMadeInSettings()) {
            endStopMadeInSettings(protocol, cause)
            return@withTunnelOperation
        }
        // Said first: the storage, then the engine, may take seconds to answer.
        emitState(VpnStatus.ERROR, protocol, cause, amnezia = wireGuardAmnezia)
        if (protocol == VpnProtocol.WIREGUARD) WireGuardForegroundNotifier.update(appContext, VpnStatus.ERROR)
        blockResume(cause)
        // A framework revocation/down callback is not proof that the native
        // engine has released its descriptor. Confirm its stop before another
        // protocol can be considered, otherwise retain the active marker.
        val stopped = when (protocol) {
            VpnProtocol.WIREGUARD -> wireGuard.disconnect()
            VpnProtocol.OPENVPN -> openVpn.disconnect()
        }
        if (!stopped) {
            showUnconfirmedStopLocked(protocol)
            return@withTunnelOperation
        }
        if (protocol == VpnProtocol.OPENVPN) OpenVpnService.stop(appContext)
        if (protocol == VpnProtocol.WIREGUARD) WireGuardForegroundNotifier.stop(appContext)
        val amnezia = wireGuardAmnezia
        activeProtocol = null
        clearActiveMetadata()
        emitState(VpnStatus.ERROR, protocol, cause, amnezia = amnezia)
        WireGuardForegroundNotifier.startProtocol(appContext, protocol, VpnStatus.ERROR,
            requiresAction = trafficUnprotected(), amnezia = amnezia)
    }

    private fun observeOpenVpnStates() {
        observerScope.launch {
            openVpn.observeStates().collect { event ->
                // Startup publishes CONNECTED only after both callback and JNI
                // proof have been checked. Control failures are never conflated.
                // A failure published after the app's own stop request belongs to
                // that stop, which reports it: it is not an interruption to recover,
                // even when it arrives after the stopping command gave up.
                if (event.generation != openVpn.sessionGeneration ||
                    activeProtocol != VpnProtocol.OPENVPN || event.afterStopRequest ||
                    (openVpnTransition && currentState.status != VpnStatus.CONNECTED)) return@collect
                if (event.state.toVpnStatus() == VpnStatus.ERROR) {
                    handleOpenVpnFailure(event.generation, event.state.messageCode() ?: "openvpn_connection_failed")
                }
            }
        }
    }

    /** [connecting]: withdrawn for a connection, which can still be refused (settleWithdrawnRecovery). */
    private fun cancelRecovery(connecting: Boolean = false) = synchronized(recoveryLock) {
        if (!connecting) recoveryMayGoOn = false
        recoveryPolicy.cancel()
        recoveryJob?.cancel()
        recoveryJob = null
    }

    private fun beginExplicitConnection() = synchronized(recoveryLock) {
        cancelRecovery(connecting = true)
        recoveryPolicy.newRequest()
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
        openVpnCarrier = null
        openVpnStartLosses = physicalLosses.get()
        openVpnIdentityUse.incrementAndGet()
    }

    /**
     * Core's socket, protected but bound to no network, connects right after this (Core's thread): Android then gives
     * it the default physical network, whatever that was when the start began. A network lost before is not its own.
     * Without the network callback nothing tells which network was lost: any loss counts.
     */
    private fun openVpnSocketOpening() {
        // Unknown until it is read: a loss reported meanwhile counts.
        openVpnCarrier = null
        openVpnStartLosses = physicalLosses.get()
        if (physicalCallbackRegistered) openVpnCarrier = connectivity.defaultPhysicalNetwork()
    }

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
        if (activeProtocol != VpnProtocol.OPENVPN || generation != openVpn.sessionGeneration ||
            generation == handledFailureGeneration ||
            (openVpnTransition && currentState.status != VpnStatus.CONNECTED)) return@synchronized
        // A connection that proved no session yet reports its failed start itself, up to its proof.
        if (currentState.status == VpnStatus.CONNECTING && !recoveryPolicy.isProven(generation)) return@synchronized
        // The host loss that interrupted the session ends this stop (onVpnHostLost): no recovery.
        if (code == "tun_permission_revoked" && stopMadeInSettings()) return@synchronized
        // A recovery in progress, or a system restore starting its engine, owns that engine: a
        // failed start of its own, even reported late, is its business; only an interruption of a
        // session it proved starts another recovery.
        val restoreAttempt = systemStartInFlight && tunnelInstanceEpoch.get() == systemRestoreInstance
        if ((recoveryJob?.isActive == true || restoreAttempt) && !recoveryPolicy.isProven(generation)) return@synchronized
        handledFailureGeneration = generation
        val request = recoveryPolicy.currentRequest()
        val reconnect = recoverableOpenVpnFailure(code)
        // Without the physical callback, Core can notice a lost network before the next look:
        // a network that vanished since then makes this the network change onLost would mark.
        // Any other interruption keeps the single retry, as with the callback.
        if (reconnect && !physicalCallbackRegistered && physicalNetworkVanished()) {
            physicalLosses.incrementAndGet()
            recoveryPolicy.networkLost(generation)
        }
        val networkTicket = if (reconnect) recoveryPolicy.claimNetworkChange(generation) else null
        val retryTicket = networkTicket ?: if (reconnect) recoveryPolicy.claim(generation) else null
        // The failure retry is spent: the TUN still drops traffic until a later restart.
        val repeatedTicket = if (reconnect && retryTicket == null) recoveryPolicy.claimRepeated(generation) else null
        val ticket = retryTicket ?: repeatedTicket
        // Fixed text and native codes only: the device trace of every OpenVPN recovery.
        Log.i(LOG_TAG, when {
            networkTicket != null -> "OpenVPN recovery: network change"
            retryTicket != null -> "OpenVPN recovery: interruption, single retry"
            repeatedTicket != null -> "OpenVPN recovery: repeated interruption"
            else -> "OpenVPN recovery: none left after $code"
        })
        val target = RecoveryTarget(request, generation, tunnelInstanceEpoch.get(), activeAccountId ?: return@synchronized,
            activeDeviceId ?: return@synchronized, activeLocationId ?: return@synchronized,
            activeLocationName ?: return@synchronized, networkChange = networkTicket != null,
            repeated = repeatedTicket != null,
            firstPause = if (repeatedTicket == null) null
                else OpenVpnRecoveryAttempt.repeatedPause(connectedAtMillis?.let { System.currentTimeMillis() - it }))
        connectedAtMillis = null
        recoveryIssue = null
        if (ticket != null) {
            emitState(VpnStatus.CONNECTING, VpnProtocol.OPENVPN, OPENVPN_RECONNECTING)
            OpenVpnService.update(appContext, VpnStatus.CONNECTING, reconnecting = true)
        } else {
            emitState(VpnStatus.ERROR, VpnProtocol.OPENVPN,
                if (code == "openvpn_reconnect_required") "openvpn_recovery_exhausted" else code)
            OpenVpnService.update(appContext, VpnStatus.ERROR)
        }
        startOpenVpnRecovery(target, retry = ticket != null, failure = code)
    }

    /** Under recoveryLock. A job withdrawn before it ran never runs: its completion settles it all the same. */
    private fun startOpenVpnRecovery(target: RecoveryTarget, retry: Boolean, failure: String) {
        recoveryMayGoOn = retry
        recoveryJob = operationScope.launch(start = CoroutineStart.LAZY) {
            recoverOpenVpn(target, retry, failure)
        }.also { job ->
            job.invokeOnCompletion { settleWithdrawnRecovery(target) }
            job.start()
        }
    }

    private fun isRecoveryCurrent(target: RecoveryTarget): Boolean =
        sessionLifecycle.isCurrent(activeSessionEpoch) &&
        recoveryPolicy.isCurrent(target.request) && activeProtocol == VpnProtocol.OPENVPN &&
            activeAccountId == target.accountId && activeDeviceId == target.deviceId &&
            activeLocationId == target.locationId

    // A restart can replace the TUN and fail to keep its duplicate, or keep failing for a reason
    // worth telling. Tell an attached app before the next network wait, even when the recovery
    // status did not change.
    private fun refreshOpenVpnRecovery() {
        val shown = synchronized(stateLock) { currentState }
        if (shown.isOpenVpnRecovery && (shown.openVpnInterfaceHeld != OpenVpnService.holdsInterface() ||
                shown.recoveryIssue != recoveryIssue)) {
            emitState(shown.status, shown.protocol, shown.messageCode, replacing = shown)
            OpenVpnService.update(appContext, VpnStatus.CONNECTING, reconnecting = true)
        }
    }

    /** Under the tunnel mutex: throws unless the resume record, the session and the identity are still those of [target]. */
    private fun admitOpenVpnRecovery(target: RecoveryTarget) {
        val saved = resumeRegistry.snapshot() ?: throw VpnNativeException("system_vpn_resume_unavailable")
        if (saved.profile.accountId != target.accountId || saved.profile.deviceId != target.deviceId ||
            saved.profile.locationId != target.locationId) throw VpnNativeException("openvpn_recovery_exhausted")
        val session = localSession(saved.profile)
        // The identity this recovery renewed stands for the one it replaced, which the record names.
        val identity = localIdentity(saved.profile).let {
            if (target.renewed?.named(it) != null) saved.identityFingerprint else it
        }
        // Only the failure retry spends the budget; a network change or a repeated
        // interruption needs the same admission without it.
        val admitted = if (target.networkChange || target.repeated) resumeRegistry.admitNetworkRecovery(session, identity)
            else try {
                resumeRegistry.consumeRecovery(session, identity)
            } catch (error: Exception) {
                // A full device refuses the write alone. It only tells a later process that the retry is
                // spent, which this one has noted already (OpenVpnRecoveryPolicy.claim).
                if (error.transientStorageCode() != "secure_storage_write_failed") throw error
                resumeRegistry.admitNetworkRecovery(session, identity)
            }
        if (admitted == null) throw VpnNativeException("openvpn_recovery_exhausted")
    }

    private suspend fun recoverOpenVpn(target: RecoveryTarget, retry: Boolean, failure: String) {
        var finalFailure = if (failure == "openvpn_reconnect_required") "openvpn_recovery_exhausted" else failure
        var admitted = false
        val storage = LastingStorageFailure()
        // What the storage refused last: the next try waits for it no longer than its pause (StoragePatience.afterRefusal).
        var refused = false
        try {
            withTunnelOperation {
                if (!isRecoveryCurrent(target)) throw CancellationException()
                if (!retry) blockResume(finalFailure)
                else try {
                    admitOpenVpnRecovery(target)
                    admitted = true
                } catch (error: Exception) {
                    // A storage that failed for a moment refused nothing: the engine stops with its interface
                    // held, and each restart asks again before it starts anything.
                    if (!error.isTransientStorageFailure()) throw error
                    refused = true
                    Log.i(LOG_TAG, "OpenVPN recovery: admission failed with ${messageCode(error, "openvpn_recovery_failed")}, trying again")
                }
            }
            OpenVpnRecoveryAttempt().run(
                retry = retry,
                failure = finalFailure,
                isCurrent = { isRecoveryCurrent(target) },
                stopOld = { withTunnelOperation {
                    if (!isRecoveryCurrent(target) || openVpn.sessionGeneration != target.generation) return@withTunnelOperation false
                    inOpenVpnTransition {
                        // Without a copy of its interface (failed at establish()), Core holds the only
                        // descriptor and closes it during this stop: no VPN stays established from
                        // here, marked before Android can answer its host false for that interface.
                        if (!OpenVpnService.holdsInterface()) vpnNoLongerEstablished()
                        // Unconfirmed, Core may already have closed its interface.
                        if (!openVpn.disconnect()) { vpnNoLongerEstablished(); throw VpnNativeException("openvpn_stop_timeout") }
                        // Core's worker and handle are gone. OpenVpnService holds the TUN
                        // interface until restartLocal reuses it (same plan, same host) or its
                        // establish() replaces it, or clearOpenVpnActiveLocked releases it: every
                        // wait and failed restart in between drops traffic. Without that copy
                        // (released during this stop, with a revoked host) no VPN stays
                        // established until the restart's CONNECTED.
                        if (!OpenVpnService.holdsInterface()) vpnNoLongerEstablished()
                        if (retry && isRecoveryCurrent(target)) refreshOpenVpnRecovery()
                        // A TLS/profile failure delivered during shutdown takes
                        // precedence over the initial transport interruption. A restart left without
                        // an answer is none, nor is a failure this recovery already went on after: the
                        // recovery that goes on after a refused connection finds it as the failure of
                        // the last session.
                        val nativeFailure = openVpn.sessionFailure
                        if (nativeFailure != null && nativeFailure != target.survived &&
                            !recoverableOpenVpnFailure(nativeFailure) && !startFailureIsTransient(nativeFailure)) {
                            throw VpnNativeException(nativeFailure)
                        }
                        true
                    }
                } },
                // No timeout: the retained TUN stays until a network returns or a command ends it.
                awaitNetwork = { physicalNetworkSignal.awaitNetwork({ isRecoveryCurrent(target) }) { openVpn.hasUsableNetwork() } },
                pause = { pauseReconnection(target.accountId, target.deviceId, it) },
                firstPause = target.firstPause,
                onTransientFailure = { code ->
                    Log.i(LOG_TAG, "OpenVPN recovery: restart failed with $code, trying again")
                    target.survived = openVpn.sessionFailure
                    refused = code in STORAGE_REFUSAL_CODES
                    if (isRecoveryCurrent(target)) {
                        recoveryIssue = storage.after(code)
                        refreshOpenVpnRecovery()
                    }
                },
                networkChanges = { physicalNetworkSignal.changeCount },
                retryAfterMillis = { renewalRetryAfterMillis(target.accountId, target.deviceId, it) },
                restartLocal = { StoragePatience.afterRefusal(refused) { withTunnelOperation {
                    if (!isRecoveryCurrent(target)) return@withTunnelOperation
                    inOpenVpnTransition {
                        try {
                            if (!admitted) {
                                admitOpenVpnRecovery(target)
                                admitted = true
                            }
                            ensureVpnAuthorized()
                            val certificate = openVpn.certificateStatus(target.accountId, target.deviceId)
                            // A certificate that is due is renewed below instead of ending the session.
                            if (!certificate.renewalDue) OpenVpnRecoveryAttempt.profileFailure(certificate.status, certificate.renewalPending)?.let {
                                throw VpnNativeException(it)
                            }
                            OpenVpnService.start(appContext, reconnecting = true)
                            if (!OpenVpnService.awaitReady(OPENVPN_SERVICE_START_TIMEOUT_MS)) {
                                throw VpnNativeException("openvpn_service_start_failed")
                            }
                            markOpenVpnStart()
                            // The API out of reach, or holding renewals (429), is tried again like the
                            // network, with the TUN held.
                            val start = startOpenVpn(target.accountId, target.deviceId, target.locationId, activeSessionEpoch, certificate,
                                unreachableIsTransient = true, activating = { target.renewed = it.after(target.renewed) }) { isRecoveryCurrent(target) }
                            if (!start.started.isConnected() || !openVpn.isConnected()) {
                                throw VpnNativeException(openVpn.sessionFailure ?: start.started.messageCode())
                            }
                            if (!isRecoveryCurrent(target)) {
                                vpnNoLongerEstablished()
                                if (!openVpn.disconnect()) throw VpnNativeException("openvpn_stop_timeout")
                                clearOpenVpnActiveLocked()
                                return@withTunnelOperation
                            }
                            // This restart renewed, or an earlier one of this recovery: re-arm for that identity,
                            // unless the storage refused it, which left the former one in place.
                            val network = start.renewedNetwork ?: target.renewed?.named(
                                openVpn.existingIdentityFingerprint(target.accountId, target.deviceId))?.network
                            if (network == null) publishOpenVpnConnection()
                            else publishOpenVpnConnection(QuickTileProfile(VpnProtocol.OPENVPN, target.accountId, target.deviceId,
                                target.locationId, target.locationName, openVpnNetwork = network),
                                renewedRecoveryConsumed = resumeRegistry.snapshot()?.recoveryConsumed ?: true)
                            Log.i(LOG_TAG, "OpenVPN recovery: connected")
                        } catch (failure: Throwable) {
                            // This recovery has just heard of that failure. Core may report it again, late,
                            // while a connection that is then refused holds the recovery withdrawn.
                            synchronized(recoveryLock) { handledFailureGeneration = openVpn.sessionGeneration }
                            // A failed restart (its start, renewal or engine stop) may have left no
                            // copy of the interface: the controller's unconfirmed stop of a failed
                            // start releases it, and a restart's establish() may fail to copy the
                            // interface Core then closes. No VPN stays established from here until a
                            // later restart's CONNECTED, as after stopOld: marked before the recovery
                            // pauses or ends, which an operation queued on the tunnel mutex may precede.
                            if (!OpenVpnService.holdsInterface()) vpnNoLongerEstablished()
                            if (isRecoveryCurrent(target)) refreshOpenVpnRecovery()
                            // Connected, but its record was refused by the storage, or its certificate by the
                            // server: never shown, so no engine is left behind the pause that follows.
                            val interrupted = interruptedBeforeProof(failure)
                            if ((interrupted != null || failure.isTransientStorageFailure() && openVpn.isConnected()) &&
                                !openVpn.disconnect()) {
                                vpnNoLongerEstablished()
                                throw VpnNativeException("openvpn_stop_timeout")
                            }
                            if (interrupted != null) throw interrupted
                            throw failure
                        }
                    }
                } } },
            )
        } catch (_: CancellationException) {
            // The replacing command owns cleanup; a startup already underway
            // checks its ticket and stops before releasing the native mutex.
            Log.i(LOG_TAG, "OpenVPN recovery: superseded")
        } catch (error: Exception) {
            finalFailure = messageCode(error, "openvpn_recovery_failed")
            Log.i(LOG_TAG, "OpenVPN recovery: failed with $finalFailure")
            withContext(NonCancellable) {
                withTunnelOperation {
                    if (!isRecoveryCurrent(target)) return@withTunnelOperation
                    endOpenVpnRecoveryLocked(finalFailure)
                }
            }
        }
    }

    /** Under the tunnel mutex: a recovery that cannot go on stops the engine, releases the TUN and says so. */
    private suspend fun endOpenVpnRecoveryLocked(failure: String, block: Boolean = true) = inOpenVpnTransition {
        vpnNoLongerEstablished()
        var code = failure
        val stopped = runCatching { openVpn.disconnect() }.getOrDefault(false)
        if (stopped) clearOpenVpnActiveLocked()
        else {
            code = "openvpn_stop_timeout"
            OpenVpnService.update(appContext, VpnStatus.ERROR)
        }
        // A record the storage refuses to block says so itself (resume_error): the state keeps the cause.
        if (block) blockResume(code)
        emitState(VpnStatus.ERROR, VpnProtocol.OPENVPN, code)
        WireGuardForegroundNotifier.startProtocol(appContext, VpnProtocol.OPENVPN, VpnStatus.ERROR,
            requiresAction = trafficUnprotectedAfter(code))
    }

    /**
     * After [target]'s recovery ended, or was withdrawn before it ran. The retained TUN must never hold
     * the traffic with nothing left to reconnect it. The command that withdrew the recovery answers
     * first; if it neither stopped nor replaced the tunnel (its stop failed before it began, another
     * device or session was stored), that tunnel ends and says so. When only connections withdrew it,
     * refused before they stopped it, the tunnel keeps its recovery as it keeps its resume record.
     */
    private fun settleWithdrawnRecovery(target: RecoveryTarget) {
        // Not withdrawn: the recovery ended in its own success or failure.
        if (recoveryPolicy.isCurrent(target.request)) return
        operationScope.launch { withTunnelOperation { settleWithdrawnRecoveryLocked(target) } }
    }

    private suspend fun settleWithdrawnRecoveryLocked(target: RecoveryTarget) {
        val shown = synchronized(stateLock) { currentState }
        // Another tunnel connected since reports its own failures, even one not handled yet.
        val interrupted = activeProtocol == VpnProtocol.OPENVPN && tunnelInstanceEpoch.get() == target.instance &&
            !openVpn.isConnected() && shown.messageCode != "openvpn_stop_timeout"
        // A restart withdrawn as it connected stopped its engine itself: the state shown is all that is left.
        val onlyShown = activeProtocol == null && shown.isOpenVpnRecovery
        // Under recoveryLock: a command counts itself, then withdraws the recovery there. One received
        // from here on withdraws the recovery started below.
        synchronized(recoveryLock) {
            if (processRestartHolds.get() != 0) {
                // Noted, then read again: either this or the last release sees the other.
                withdrawnRecovery.set(target)
                if (processRestartHolds.get() != 0 || !withdrawnRecovery.compareAndSet(target, null)) return
            }
            // A later recovery, or the loss of the host, owns this tunnel.
            if (recoveryJob?.isActive == true || hostLossInFlight.get() != NO_HOST_LOSS ||
                !sessionLifecycle.isCurrent(activeSessionEpoch) || !(interrupted || onlyShown)) return
            if (interrupted && recoveryMayGoOn) {
                Log.i(LOG_TAG, "OpenVPN recovery: connection refused, going on")
                emitState(VpnStatus.CONNECTING, VpnProtocol.OPENVPN, OPENVPN_RECONNECTING)
                OpenVpnService.update(appContext, VpnStatus.CONNECTING, reconnecting = true)
                // The failure retry counts as spent: a later interruption is still recovered, as a repeated one.
                startOpenVpnRecovery(target.copy(request = recoveryPolicy.newRequest(recoveryConsumed = true),
                    generation = openVpn.sessionGeneration, repeated = true, firstPause = null),
                    retry = true, failure = "openvpn_reconnect_required")
                return
            }
        }
        Log.i(LOG_TAG, "OpenVPN recovery: abandoned")
        // An error the withdrawing command has shown (the tile) stays the one shown. That command
        // invalidated the resume record, unless it failed there: the record is then blocked.
        endOpenVpnRecoveryLocked(shown.messageCode.takeIf { shown.status == VpnStatus.ERROR } ?: "openvpn_recovery_exhausted",
            block = resumeState != ResumeState.UNAVAILABLE)
    }

    /**
     * Nothing holds this app's traffic back: no tunnel or retained TUN (an explicit connection that
     * failed before stopping the previous tunnel leaves it up), and Android does not block it
     * outside the VPN (lockdown), as far as can be known (lockdownBlocksTraffic).
     */
    private fun trafficUnprotected(): Boolean = activeProtocol == null && !lockdownBlocksTraffic()

    /**
     * Android blocks this app's traffic outside the VPN (lockdown), as far as can be known: the
     * running host tells it once its VPN is established, never before (a restore waiting for a
     * network, a handshake: Android answers that host false, knowing nothing); the setting tells it
     * otherwise (lockdownSetting: Android 12+ let the app read always_on_vpn_lockdown alone, Android
     * 8 to 11 with the permanent VPN app it names). A lockdown Android does not let read counts as
     * off: the notification then says the traffic is not protected rather than claim it is held
     * back. The published state carries the same lockdown while no VPN is established
     * (systemProtectionSnapshot, vpnEstablished), and Android's own answer once one is.
     */
    private fun lockdownBlocksTraffic(): Boolean =
        runCatching { SharedVpnHost.systemFlags().second }.getOrNull() == true || lockdownSetting() == true

    /** always_on_vpn_lockdown as this app may read it (systemLockdownSetting); null: unreadable. */
    private fun lockdownSetting(): Boolean? = systemLockdownSetting(Build.VERSION.SDK_INT, appContext.packageName) {
        Settings.Secure.getString(appContext.contentResolver, it)
    }

    /** Whether this app is the permanent VPN, where Android lets it read so (systemAlwaysOnSetting). */
    private fun alwaysOnSetting(): Boolean? = systemAlwaysOnSetting(Build.VERSION.SDK_INT, appContext.packageName) {
        Settings.Secure.getString(appContext.contentResolver, it)
    }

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
        publish: () -> Unit) {
        // Any other connection ended the record before its engine started: nothing to go back to.
        val before = if (restoring || renewedRecoveryConsumed != null) resumeRegistry.snapshot() else null
        val shownState = resumeState
        val shownError = resumeError
        sessionLifecycle.current(ticket) {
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
                    resumeState = shownState
                    resumeError = shownError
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
            connectedAtMillis = System.currentTimeMillis()
            emitState(VpnStatus.CONNECTED, VpnProtocol.OPENVPN, null)
            OpenVpnService.update(appContext, VpnStatus.CONNECTED)
        }
    }

    private fun publishOpenVpnConnection(profile: QuickTileProfile? = null, restoring: Boolean = false, sessionPayload: String? = null,
        renewedRecoveryConsumed: Boolean? = null) {
        sessionLifecycle.check(activeSessionEpoch)
        // Written outside the engine's callback lock. The main thread takes that lock when Android destroys
        // the VPN host, and a lost network is reported under the lock every stop takes, waiting for it too.
        if (profile == null) showOpenVpnConnected()
        else {
            // Proven before anything is written, then again to be shown.
            requireOpenVpnProof { }
            try {
                publishProvenTunnel(profile, activeSessionEpoch, restoring, sessionPayload, renewedRecoveryConsumed) {
                    showOpenVpnConnected()
                }
            } catch (error: VpnNativeException) {
                // Lost while the record was prepared: what ended the session says whether to try again.
                throw if (error.code == "openvpn_connection_proof_missing") VpnNativeException(openVpn.sessionFailure ?: error.code, error)
                else error
            }
        }
        // Another default network since the socket opened: it may have come just before Core connected it.
        openVpnCarrier?.let { if (connectivity.defaultPhysicalNetwork() != it) openVpnCarrier = null }
        // CONNECTED is now published (volatile). Either this read or the onLost callback acts.
        if (physicalLosses.get() != openVpnStartLosses) signalOpenVpnNetworkLoss()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED ||
            notificationPermissionPending
        ) return
        notificationPermissionPending = true
        val host = currentActivity() ?: run {
            notificationPermissionPending = false
            return
        }
        host.runOnUiThread {
            host.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), NOTIFICATION_PERMISSION_REQUEST_CODE)
        }
    }

    /**
     * [replacing]: publish only while that state is still the current one. [restore]: a system start
     * publishes its own state without a tunnel of this app (RestoreView.SHOWN).
     */
    private fun emitState(status: VpnStatus, protocol: VpnProtocol?, messageCode: String?, replacing: VpnState? = null,
        restore: Boolean = false, amnezia: Boolean = replacing?.amnezia ?: wireGuardAmnezia) {
        if (status == VpnStatus.CONNECTED) {
            sessionLifecycle.publishIfCurrent(activeSessionEpoch) {
                publishState(status, protocol, messageCode, replacing, restore, amnezia)
            }
        } else {
            publishState(status, protocol, messageCode, replacing, restore, amnezia)
        }
    }

    private fun publishState(status: VpnStatus, protocol: VpnProtocol?, messageCode: String?, replacing: VpnState?,
        restore: Boolean, amnezia: Boolean) {
        val previous = replacing ?: synchronized(stateLock) { currentState }
        val sameTunnel = status == VpnStatus.CONNECTED && previous.status == VpnStatus.CONNECTED &&
            protocol != null && previous.protocol == protocol && previous.amnezia == amnezia && activeProtocol == protocol
        // Android has established this tunnel's VPN once it is CONNECTED: its answers stand from here.
        // Never by a republication ([replacing]): the CONNECTED it annotates marked it already, and
        // a stop begun since that state was read (off the tunnel mutex, the main thread's refusal of
        // notifications) would find its VPN established again, whatever becomes of that publication.
        if (replacing == null && status == VpnStatus.CONNECTED && protocol != null && activeProtocol == protocol) {
            if (!vpnEstablished()) UpdateNotes.networkKept(appContext)
            establishedTunnel.set(tunnelInstanceEpoch.get())
        }
        // Its flags are read as this state's own: a system start's state without a tunnel, or not.
        val restoreShown = synchronized(stateLock) { nextRestoreView(status, restore) } == RestoreView.SHOWN
        val exclusions = tunnelExclusions.takeIf { status == VpnStatus.CONNECTED && activeProtocol == protocol }
            ?.let { if (protocol == VpnProtocol.OPENVPN) it.asEstablished(OpenVpnService.establishedExclusions()) else it }
        val state = VpnState(
            systemProtection = systemProtectionSnapshot(restoreShown = restoreShown),
            sessionTermination = sessionLifecycle.termination,
            openVpnRevocation = revocationState,
            status = status,
            protocol = protocol,
            messageCode = messageCode,
            connectedAtMillis = connectedAtMillis.takeIf { activeProtocol == protocol },
            locationId = activeLocationId.takeIf { activeProtocol == protocol },
            locationName = activeLocationName.takeIf { activeProtocol == protocol },
            receivedBytes = previous.receivedBytes.takeIf { sameTunnel },
            sentBytes = previous.sentBytes.takeIf { sameTunnel },
            latestHandshakeMillis = previous.latestHandshakeMillis.takeIf { sameTunnel },
            retryAtMillis = openVpnRetryAtMillis.takeIf { messageCode == OPENVPN_RENEWAL_RATE_LIMITED },
            openVpnInterfaceHeld = if (messageCode == OPENVPN_RECONNECTING) OpenVpnService.holdsInterface() else null,
            recoveryIssue = recoveryIssue.takeIf { messageCode == OPENVPN_RECONNECTING || messageCode == "system_vpn_restoring" },
            excludedApps = exclusions?.applied,
            skippedExclusions = exclusions?.skipped.orEmpty(),
            hostWithoutTunnel = status == VpnStatus.ERROR && hostStopOffered(restoreShown),
            amnezia = protocol == VpnProtocol.WIREGUARD && amnezia,
            stealth = protocol == VpnProtocol.WIREGUARD && !amnezia && activeProtocol == protocol && wireGuardStealth,
            ipFamilies = if (status == VpnStatus.CONNECTED) {
                when (protocol) {
                    VpnProtocol.WIREGUARD -> wireGuardIpFamilies
                    VpnProtocol.OPENVPN -> openVpn.provenNetworkFamilies
                    else -> emptyList()
                }
            } else emptyList(),
        )
        val publication = synchronized(stateLock) {
            // A republication never lands over a state published since it read [replacing].
            if (replacing != null && currentState !== replacing) return
            currentState = state
            restoreView = nextRestoreView(status, restore)
            publicationSequence.incrementAndGet()
        }
        if (status == VpnStatus.CONNECTED) {
            noteAlwaysOn(state.systemProtection["always_on"] as? Boolean)
            startAlwaysOnSampler()
        }
        val epoch = sessionLifecycle.ticket()
        // Publication never throws into a connection, permission or logout
        // step: the state above is already the native truth (C2-02).
        try {
            currentActivity()?.runOnUiThread {
                // A queued UI delivery must not resurrect a session or an older
                // cleanup step after a new account/termination result is active,
                // nor deliver a republication after the state it annotated, nor any
                // state after a later one: the main thread delivers its own at once.
                if (epoch == sessionLifecycle.ticket() && state.sessionTermination === sessionLifecycle.termination &&
                    publication > deliveredPublication &&
                    (replacing == null || synchronized(stateLock) { currentState } === state)) {
                    deliveredPublication = publication
                    eventSink?.success(state.withCurrentOpenVpnHold().toChannelMap())
                }
            }
        } catch (_: RuntimeException) { /* Flutter reads getState on its next attach. */ }
        VpnQuickTileService.requestUpdate(appContext)
    }

    private fun VpnState.withCurrentOpenVpnHold(): VpnState =
        if (isOpenVpnRecovery) copy(openVpnInterfaceHeld = OpenVpnService.holdsInterface()) else this

    private fun stateSnapshot(): Map<String, Any?> = synchronized(stateLock) {
        currentState.copy(sessionTermination = sessionLifecycle.termination, openVpnRevocation = revocationState,
            systemProtection = systemProtectionSnapshot(), hostWithoutTunnel = hostWithoutTunnelNow(currentState)).withCurrentOpenVpnHold().toChannelMap()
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
        hostStopOffered(synchronized(stateLock) { restoreView == RestoreView.SHOWN })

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
                val (shown, restore) = synchronized(stateLock) { currentState to (restoreView == RestoreView.SHOWN) }
                if (!shown.hostWithoutTunnel || hostWithoutTunnelNow(shown)) return@withTunnelOperation
                emitState(shown.status, shown.protocol, shown.messageCode, replacing = shown, restore = restore)
            }
        }
    }

    // A connection serialized on the tunnel mutex (a tile click, a system restore) can hold it until
    // its handshake ends: past a short wait, the state last published answers, as onListen sends it.
    private suspend fun stateSnapshotWithMetrics(): Map<String, Any?> = withTunnelOperationOr(TUNNEL_HOLD_WAIT_MS, held = { stateSnapshot() }) {
        // A live tunnel has already published the durable resume result. The
        // once-per-second counters need no additional encrypted-record read.
        // Idle/activity restoration and the settings command still read it.
        val protection = systemProtectionSnapshot(refresh = activeProtocol == null)
        // Nor do the account and the device it runs for: Flutter polls it each second, for hours.
        val live = activeProtocol != null &&
            synchronized(stateLock) { currentState.status in setOf(VpnStatus.CONNECTED, VpnStatus.CONNECTING) }
        try {
            val account = if (live) activeAccountId else readSlot(SecureStorageKeyPolicy.activeUser())
            val device = if (live) activeDeviceId else account?.let { readSlot(SecureStorageKeyPolicy.currentDevice(it)) }
            revocationState = if (account != null && device != null) openVpn.pendingRevocation(account, device) else null
        } catch (error: Exception) {
            // A storage that keeps refusing says nothing of a revocation, and hides no state: the last one known stays.
            if (!error.isTransientStorageFailure()) throw error
        }
        val snapshot = synchronized(stateLock) { currentState }
        if (activeProtocol == VpnProtocol.WIREGUARD && wireGuardRecoveryIsCurrent()) {
            val statistics = refreshWireGuardRecoveryLocked(sample = true)
            startWireGuardRecoveryObserverLocked()
            return@withTunnelOperationOr synchronized(stateLock) {
                currentState = currentState.withTunnelStatistics(statistics).copy(
                    systemProtection = protection, timestampMillis = System.currentTimeMillis())
                currentState.toChannelMap()
            }
        }
        if (snapshot.status != VpnStatus.CONNECTED || activeProtocol == null) {
            return@withTunnelOperationOr snapshot.copy(sessionTermination = sessionLifecycle.termination, openVpnRevocation = revocationState,
                systemProtection = protection, hostWithoutTunnel = hostWithoutTunnelNow(snapshot)).withCurrentOpenVpnHold().toChannelMap()
        }
        if (activeProtocol == VpnProtocol.OPENVPN && !openVpn.isConnected()) {
            handleOpenVpnFailure(openVpn.sessionGeneration, openVpn.sessionFailure ?: "tunnel_disconnected")
            return@withTunnelOperationOr stateSnapshot()
        }
        val statistics = try {
            when (activeProtocol) {
                VpnProtocol.WIREGUARD -> wireGuard.statistics()
                VpnProtocol.OPENVPN -> openVpn.statistics()
                null -> null
            }
        } catch (_: Exception) {
            null
        }
        val refreshed = snapshot.withTunnelStatistics(statistics).copy(
            systemProtection = protection,
            openVpnRevocation = revocationState,
            timestampMillis = System.currentTimeMillis(),
        )
        synchronized(stateLock) {
            // An interruption can arrive while statistics are being sampled.
            // Never let that older sample restore CONNECTED.
            if (currentState === snapshot) currentState = refreshed
            currentState.toChannelMap()
        }
    }

    private fun setActiveMetadata(
        accountId: String,
        deviceId: String,
        locationId: String,
        locationName: String,
        amnezia: Boolean = false,
    ) {
        tunnelInstanceEpoch.incrementAndGet()
        activeAccountId = accountId
        activeDeviceId = deviceId
        activeLocationId = locationId
        activeLocationName = locationName
        connectedAtMillis = null
        wireGuardAmnezia = amnezia
        wireGuardStealth = false
        stealthRequest = null
        tunnelRound = null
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
    private fun beginTunnelExclusions(startedByAndroid: Boolean, before: List<String>?): List<String> =
        synchronized(excludedAppsLock) { StoragePatience.atOnce { applyExclusions(startedByAndroid, before) } }

    private fun applyExclusions(startedByAndroid: Boolean, before: List<String>?): List<String> {
        val own = appContext.packageName
        // Once more, now that no tunnel is left to wait with: a choice may have been saved since [before], which
        // stands in for a read refused here, but is then never written back.
        val current = readExclusions()
        val saved = current ?: before ?: emptyList()
        if (current == null && before == null) Log.w(LOG_TAG, "Split tunneling: saved list unreadable, this tunnel excludes no app")
        val installed = saved.associateWith(::installedOrUnknown)
        val applied = SplitTunnelPolicy.forTunnel(saved, own) { installed[it] == true }
        tunnelExclusions = TunnelExclusions(applied, saved - applied.toSet())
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
    private fun exclusionsBeforeStop(): List<String>? = readExclusions()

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

    private fun clearActiveMetadata() {
        stopWireGuardRecoveryLocked()
        tunnelRound = null
        wireGuardAmnezia = false
        wireGuardStealth = false
        stealthRequest = null
        tunnelExclusions = null
        provenConnectionProfile = null
        activeAccountId = null
        activeDeviceId = null
        activeLocationId = null
        activeLocationName = null
        connectedAtMillis = null
    }

    private fun currentActivity(): Activity? = activityReference?.get()

    // Another app's VPN carries this app while no tunnel of this app runs: Android then makes it
    // this app's default network (VM Android 17, 20/11/2026: Uids 0-99999, INTERNET). Unknown is
    // false: this only chooses the message shown, never a tunnel action.
    private fun anotherAppVpnCarriesThisApp(): Boolean =
        activeProtocol == null && !systemStartInFlight && try {
            val active = connectivity.activeNetwork
            active != null &&
                connectivity.getNetworkCapabilities(active)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        } catch (_: Exception) {
            false
        }

    // Android refuses the permission at once, without asking, while another app is the permanent VPN,
    // connected or not: no network shows one that is not. Android 12+ do not tell which app it is
    // (permanentVpnApp): the refusal then passes for the user's, whose text says what to check.
    private fun refusedForAnotherVpn(): Boolean =
        anotherAppVpnCarriesThisApp() ||
            permanentVpnApp().let { !it.isNullOrEmpty() && it != appContext.packageName }

    // Android's Private DNS set to a provider also applies to this app's VPN: names then go to that
    // provider, not to the resolver of the VPN servers. The provider itself is never reported. Unknown is
    // false: this only adds a sentence to the ad blocker.
    private fun privateDnsProviderOnThisVpn(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P || activeProtocol == null) return false
        return try {
            val active = connectivity.activeNetwork
            active != null &&
                connectivity.getNetworkCapabilities(active)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true &&
                connectivity.getLinkProperties(active)?.privateDnsServerName != null
        } catch (_: Exception) {
            false
        }
    }

    private fun dispatchAsync(block: suspend (Long) -> Unit) {
        val ticket = activeSessionEpoch
        operationScope.launch { block(ticket) }
    }

    private fun launchResult(result: MethodChannel.Result, block: suspend () -> Any?) {
        operationScope.launch {
            try {
                val value = block()
                withContext(Dispatchers.Main) { result.success(value) }
            } catch (error: Throwable) {
                val code = messageCode(error, "native_operation_failed")
                withContext(Dispatchers.Main) {
                    result.error(code, nativeErrorMessage(code), null)
                }
            }
        }
    }

    /** As launchResult; an unavailable renewal also names when it may be tried again. */
    private fun launchSessionResult(result: MethodChannel.Result, block: suspend () -> Any?) {
        operationScope.launch {
            try {
                val value = block()
                withContext(Dispatchers.Main) { result.success(value) }
            } catch (error: Throwable) {
                val refused = error as? SessionRenewalException
                val code = refused?.code ?: messageCode(error, "native_operation_failed")
                val details = refused?.retryAfterSeconds?.let { mapOf("retry_after_seconds" to it) }
                withContext(Dispatchers.Main) {
                    result.error(code, nativeErrorMessage(code), details)
                }
            }
        }
    }

    private fun launchVoidResult(result: MethodChannel.Result, block: suspend () -> Any?) =
        operationScope.launch {
            try {
                block()
                withContext(Dispatchers.Main) { result.success(null) }
            } catch (error: Throwable) {
                val code = messageCode(error, "native_operation_failed")
                withContext(Dispatchers.Main) {
                    result.error(code, nativeErrorMessage(code), null)
                }
            }
        }

    private fun launchTunnelResult(result: MethodChannel.Result, ticket: Long, epoch: Long,
        protocol: VpnProtocol, timing: NativeConnectionTiming.TraceContext?, amnezia: Boolean = false,
        block: suspend () -> Any?) {
        val queued = NativeConnectionTiming.begin(timing, "rpc_execution_queue")
        launchVoidResult(result) {
            queued?.end()
            val before = synchronized(stateLock) { currentState }
            try {
                NativeConnectionTiming.spanSuspend(timing, "rpc_execution") { block() }
            }
            catch (error: Throwable) {
                if (sessionLifecycle.isCurrent(ticket) && tunnelRequestEpoch.get() == epoch) {
                    // An explicit connection, not a system restore: an unclassified failure is
                    // published with the code its own result carries.
                    val failure = messageCode(error, "native_operation_failed")
                    // The last failed attempt already identified the actual engine (possibly AWG
                    // for an automatic request). Do not publish a second, conflicting terminal event.
                    val terminal = synchronized(stateLock) { currentState }.takeIf {
                        protocol == VpnProtocol.WIREGUARD && it !== before && it.protocol == protocol &&
                            it.status == VpnStatus.ERROR && it.messageCode == failure
                    }
                    val showAmnezia = terminal?.amnezia ?: if (activeProtocol == null) amnezia else wireGuardAmnezia
                    if (terminal == null) emitState(VpnStatus.ERROR, activeProtocol ?: protocol, failure, amnezia = showAmnezia)
                    WireGuardForegroundNotifier.startProtocol(appContext, activeProtocol ?: protocol,
                        VpnStatus.ERROR, requiresAction = trafficUnprotectedAfter(failure), amnezia = showAmnezia)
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

    /**
     * As withTunnelOperation, for what the startup restoration asks: while the mutex stays held past
     * [waitMillis] (a connection awaiting its handshake, for instance), [held] answers without it.
     */
    private suspend fun <T> withTunnelOperationOr(waitMillis: Long, held: suspend () -> T, block: suspend () -> T): T {
        val owner = Any()
        try {
            withTimeoutOrNull(waitMillis) { tunnelOperationMutex.lock(owner) }
        } catch (cancelled: CancellationException) {
            if (tunnelOperationMutex.holdsLock(owner)) tunnelOperationMutex.unlock(owner)
            throw cancelled
        }
        // A lock granted just as the wait expired is held all the same.
        if (!tunnelOperationMutex.holdsLock(owner)) return held()
        return try { block() } finally {
            closeTunnelHold()
            tunnelOperationMutex.unlock(owner)
        }
    }

    private fun messageCode(error: Throwable, fallback: String): String =
        (error as? VpnNativeException)?.code
            ?: (error as? SecureStorageException)?.code
            ?: (error as? SystemVpnResumeException)?.code
            ?: fallback

    private fun nativeErrorMessage(code: String): String = code

    private fun MethodCall.requireMap(): Map<String, Any?> =
        (arguments as? Map<*, *>)?.entries?.associate { (key, value) ->
            (key as? String ?: throw VpnNativeException("invalid_arguments")) to value
        }
            ?: throw VpnNativeException("invalid_arguments")

    private fun MethodCall.requireAccountId(): String = requireMap().requiredString(ACCOUNT_ID)

    private fun Map<String, Any?>.requiredString(key: String): String =
        (this[key] as? String)?.takeIf { it.isNotBlank() }
            ?: throw VpnNativeException("invalid_arguments")

    private fun Map<String, Any?>.requiredStringList(key: String): List<String> =
        (this[key] as? List<*>)?.map { it as? String ?: throw VpnNativeException("invalid_arguments") }
            ?.takeIf { it.isNotEmpty() }
            ?: throw VpnNativeException("invalid_arguments")

    private fun Map<String, Any?>.requiredDisplayName(key: String): String =
        requiredString(key).takeIf { value ->
            value.length <= 96 && value.none(Char::isISOControl)
        } ?: throw VpnNativeException("invalid_arguments")

    private fun Map<String, Any?>.toWireGuardRequest(): WireGuardRequest = WireGuardRequest(
        accountId = requiredString(ACCOUNT_ID),
        deviceId = requiredString(DEVICE_ID),
        locationId = requiredString(LOCATION_ID),
        locationName = requiredDisplayName(LOCATION_NAME),
        address = requiredString("address"),
        dns = requiredStringList("dns"),
        serverPublicKey = requiredString("server_public_key"),
        endpoint = requiredString("endpoint"),
        allowedIps = requiredStringList("allowed_ips"),
        network = TunnelNetworkSpec.from(this),
        transport = transportArgument(),
    )

    /** "transport": absent is direct, as before the stealth mode; anything unknown is refused. */
    private fun Map<String, Any?>.transportArgument(): WireGuardTransport =
        if (this[TRANSPORT] == null) WireGuardTransport.DIRECT
        else WireGuardTransport.fromWireValue(this[TRANSPORT] as? String) ?: throw VpnNativeException("invalid_arguments")

    private fun preparedDeviceSlots(accountId: String) = setOf(
        SecureStorageKeyPolicy.preparedProfile(accountId, amnezia = false),
        SecureStorageKeyPolicy.preparedProfile(accountId, amnezia = true),
        SecureStorageKeyPolicy.stealthEntries(accountId),
    )

    /**
     * Preparing a profile never starts anything, and changes neither the resume record nor a live tunnel. It
     * leaves the tile its proven profile, except that of another place: the server gave this one, so the device
     * is there now, and each click would try a node that no longer knows it. The tile then opens the app.
     */
    private suspend fun cachePreparedProfile(args: Map<String, Any?>, amnezia: Boolean, ticket: Long) = try {
        val publicKey = args.requiredString("public_key")
        val request = if (amnezia) AmneziaParameters.parseRequest(args - "public_key")
        else args.toWireGuardRequest().also { require(it.transport == WireGuardTransport.DIRECT) }
        withTunnelOperation {
            requireAccountSession(ticket, request.accountId)
            sessionLifecycle.current(ticket) {
                if (readStrict(SecureStorageKeyPolicy.currentDevice(request.accountId)) != request.deviceId) {
                    throw VpnNativeException("session_operation_cancelled")
                }
                val formerPlace = quickTileProfiles.slotOfAnotherPlace(request.accountId, request.deviceId, request.locationId)
                // Even if refused, as for a migration (storeLocationMigration).
                try {
                    preparedProfiles.save(request, publicKey, setOfNotNull(formerPlace))
                } finally {
                    if (formerPlace != null) VpnQuickTileService.requestUpdate(appContext)
                }
            }
        }
    } catch (_: IllegalArgumentException) {
        throw VpnNativeException("invalid_arguments")
    } catch (_: java.net.UnknownHostException) {
        throw VpnNativeException("invalid_arguments")
    }

    private suspend fun hasCachedProfile(args: Map<String, Any?>, ticket: Long): Boolean {
        val accountId = args.requiredString(ACCOUNT_ID)
        val deviceId = args.requiredString(DEVICE_ID)
        val locationId = args.requiredString(LOCATION_ID)
        val amnezia = args["amnezia"] as? Boolean ?: throw VpnNativeException("invalid_arguments")
        return withTunnelOperation {
            requireAccountSession(ticket, accountId)
            val found = readStrict(SecureStorageKeyPolicy.currentDevice(accountId)) == deviceId &&
                preparedProfiles.get(accountId, deviceId, locationId, amnezia) != null
            sessionLifecycle.check(ticket)
            found
        }
    }

    /** A definitive refusal concerns one device and location. The registered keys remain available for enrolment. */
    private suspend fun discardPreparedProfile(args: Map<String, Any?>, ticket: Long) {
        val accountId = args.requiredString(ACCOUNT_ID)
        val deviceId = args.requiredString(DEVICE_ID)
        val locationId = args.requiredString(LOCATION_ID)
        val amnezia = args["amnezia"] as? Boolean ?: throw VpnNativeException("invalid_arguments")
        withTunnelOperation {
            requireAccountSession(ticket, accountId)
            if (readStrict(SecureStorageKeyPolicy.currentDevice(accountId)) != deviceId) {
                throw VpnNativeException("session_operation_cancelled")
            }
            val deleted = mutableSetOf<SecureStorageSlot>()
            if (preparedProfiles.get(accountId, deviceId, locationId, amnezia) != null) {
                deleted += SecureStorageKeyPolicy.preparedProfile(accountId, amnezia)
            }
            val stealth = if (amnezia) null else storedStealthEntries(accountId)
            if (stealth != null && stealth.deviceId == deviceId && stealth.locationId == locationId) {
                deleted += SecureStorageKeyPolicy.stealthEntries(accountId)
            }
            if (deleted.isEmpty()) return@withTunnelOperation
            sessionLifecycle.current(ticket) { store.updateSlotsAtomically(emptyMap(), deleted) }
        }
    }

    /**
     * A cold start may be unable to contact /me. Read only the current device's target and
     * only for the existing session. No profile, token or server address leaves encrypted storage.
     * A migration in progress makes the destination ambiguous until the API confirms it.
     */
    private suspend fun readPreparedTarget(args: Map<String, Any?>, ticket: Long): Map<String, String>? =
        withTunnelOperation {
            sessionLifecycle.check(ticket)
            val accountId = readStrict(SecureStorageKeyPolicy.activeUser()) ?: return@withTunnelOperation null
            val deviceId = readStrict(SecureStorageKeyPolicy.currentDevice(accountId)) ?: return@withTunnelOperation null
            localSession(accountId, deviceId)
            if (readStrict(SecureStorageKeyPolicy.locationMigration(accountId, deviceId)) != null) {
                return@withTunnelOperation null
            }
            val locationId = if (args.containsKey(LOCATION_ID)) args.requiredString(LOCATION_ID) else null
            val target = preparedRequest(accountId, deviceId, locationId, args.requiredString("preference"))
                ?: return@withTunnelOperation null
            if (target.transport == WireGuardTransport.STEALTH &&
                runCatching { stealthPlanFor(target) }.getOrNull() == null) return@withTunnelOperation null
            sessionLifecycle.check(ticket)
            mapOf(ACCOUNT_ID to accountId, DEVICE_ID to deviceId, LOCATION_ID to target.locationId,
                LOCATION_NAME to target.locationName)
        }

    private fun preparedRequest(accountId: String, deviceId: String, locationId: String?,
        preference: String): WireGuardRequest? {
        fun profile(amnezia: Boolean) = preparedProfiles.get(accountId, deviceId, locationId, amnezia)
        return when (preference) {
            "automatic" -> profile(false)?.copy(transport = WireGuardTransport.AUTO) ?: profile(true)
            "wireguard" -> profile(false)
            "amneziawg" -> profile(true)
            "stealth" -> profile(false)?.copy(transport = WireGuardTransport.STEALTH)
            else -> throw VpnNativeException("invalid_arguments")
        }
    }

    /** Start always rechecks the exact location, even when discovered through readPreparedTarget. */
    private suspend fun preparedProfileRequest(args: Map<String, Any?>, ticket: Long, epoch: Long): WireGuardRequest {
        val accountId = args.requiredString(ACCOUNT_ID)
        val deviceId = args.requiredString(DEVICE_ID)
        val locationId = args.requiredString(LOCATION_ID)
        val preference = args.requiredString("preference")
        return withTunnelOperation {
            checkRequest(epoch)
            sessionLifecycle.check(ticket)
            localSession(accountId, deviceId, identityMismatch = "session_operation_cancelled")
            preparedRequest(accountId, deviceId, locationId, preference)
                ?: throw VpnNativeException("cached_profile_unavailable")
        }
    }

    /** Recheck under the connection mutex in case a profile was replaced or revoked after lookup. */
    private fun isPreparedProfileCurrent(request: WireGuardRequest): Boolean =
        preparedProfiles.get(request.accountId, request.deviceId, request.locationId, request.amnezia != null) ==
            request.copy(transport = WireGuardTransport.DIRECT)

    /**
     * connectCachedWireGuard: the last validated WireGuard profile (the tile's), if it names exactly
     * this account, device and location, with the transport asked for; else cached_profile_unavailable.
     */
    private fun cachedWireGuardRequest(args: Map<String, Any?>): WireGuardRequest {
        val accountId = args.requiredString(ACCOUNT_ID)
        val deviceId = args.requiredString(DEVICE_ID)
        val locationId = args.requiredString(LOCATION_ID)
        if (args[TRANSPORT] == null) throw VpnNativeException("invalid_arguments")
        val transport = args.transportArgument()
        val profile = try {
            quickTileProfiles.read()
        } catch (_: SecureStorageException) {
            null
        }
        val request = profile?.wireGuardRequest?.takeIf {
            it.amnezia == null && profile.protocol == VpnProtocol.WIREGUARD && profile.accountId == accountId &&
                profile.deviceId == deviceId && profile.locationId == locationId
        } ?: throw VpnNativeException("cached_profile_unavailable")
        return request.copy(transport = transport)
    }

    companion object {
        const val METHOD_CHANNEL = "com.fuzevpn/android_vpn"
        const val EVENT_CHANNEL = "com.fuzevpn/android_vpn/events"
        // One code per consent dialog: the answer of an abandoned one never ends the request that follows it.
        private const val VPN_PERMISSION_REQUEST_CODE_START = 10_000
        private const val VPN_PERMISSION_REQUEST_CODE_END = 19_999
        private const val NOTIFICATION_PERMISSION_REQUEST_CODE = 9812
        private const val DIAGNOSTIC_EXPORT_REQUEST_CODE_START = 20_000
        private const val DIAGNOSTIC_EXPORT_REQUEST_CODE_END = 65_535
        private const val OPENVPN_SERVICE_START_TIMEOUT_MS = 5_000L
        // A process restart's host, started to wait for a network, is in the foreground within this.
        private const val HOST_RUNNING_WAIT_MS = 5_000L
        /** The longest a start waits for the VPN of this app's dead process to leave Android's list (awaitDeadTunnelGone). */
        private const val DEAD_TUNNEL_WAIT_MS = 10_000L
        private const val ALWAYS_ON_SAMPLE_MS = 2_000L
        /** The first later read of a tile drawn without its profile (recheckTileAfterStorageFailure). */
        private const val TILE_STORAGE_RECHECK_MS = 5_000L
        private const val TUNNEL_HOLD_WAIT_MS = 1_000L
        private const val SETTINGS_VISIT_MS = 5 * 60_000L
        private const val UNSURE_SETTINGS_VISIT_MS = 60_000L
        /** What a controller answers, without a cause, for a storage that refused one access (storageRefused). */
        private val STORAGE_REFUSAL_CODES =
            setOf("secure_storage_read_failed", "secure_storage_write_failed", "openvpn_identity_store_failed")
        private const val ANOTHER_VPN_ACTIVE = "another VPN is active"
        private const val NO_HOST_LOSS = Long.MIN_VALUE
        // establishedTunnel without an established VPN: no tunnel instance (they count from 1).
        private const val NO_ESTABLISHED_TUNNEL = -1L
        // releasedSystemStartEpoch once the restore it released connected: no publication epoch.
        private const val NO_RELEASED_SYSTEM_START = -1L
        private const val NOT_PERMANENT_VPN = "the permanent VPN is no longer this app"
        private const val OPENVPN_RECONNECTING = "openvpn_reconnecting"
        /** What ends an OpenVPN start whatever its certificate: withdrawn, an engine not proven stopped, Android's permission gone. */
        private val ENGINE_START_FAILURES = setOf("session_operation_cancelled", "openvpn_operation_pending",
            "openvpn_operation_timeout", "openvpn_stop_timeout", "tun_permission_revoked")
        internal const val OPENVPN_RENEWAL_RATE_LIMITED = "openvpn_renewal_rate_limited"
        private const val LOG_TAG = "FuzeVpnBridge"
        private const val ACCOUNT_ID = "account_id"
        private const val DEVICE_ID = "device_id"
        private const val LOCATION_ID = "location_id"
        private const val LOCATION_NAME = "location_name"
        private const val TRANSPORT = "transport"
        private const val STEALTH_ENTRIES_UNAVAILABLE = "stealth_entries_unavailable"
        // A progress state of a tunnel that stays, never a failure (VpnState.isWireGuardRecovery).
        private const val STEALTH_RECOVERY_STALLED = "stealth_recovery_stalled"
        private const val PAYLOAD = "payload"
        private const val DESTINATION = "destination"
        private const val VALUE = "value"
        private const val PACKAGE_NAME = "package"
        private const val ICON_SIZE = "size"
        private const val RETIRED_ACCESS_KEPT = 4
        // A renewal the node has not applied yet: asked again that many times, after the API's Retry-After (it sends 2 s).
        private const val PENDING_RENEWAL_RETRIES = 2
        private const val MAX_PENDING_RENEWAL_WAIT_SECONDS = 5
        private const val CURRENT_CHECK_MS = 100L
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
