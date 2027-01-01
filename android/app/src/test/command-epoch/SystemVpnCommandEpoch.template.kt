@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
package com.fuzevpn.android

import java.util.Collections
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

// The runner extracts actual bridge methods and both connection admission
// prefixes. Only Android, durable registry, session and engine are fixtures.
internal class VpnNativeException(val code: String, cause: Throwable? = null) : Exception(code, cause)
internal class SecureStorageException(val code: String, cause: Throwable? = null, val keyMissing: Boolean = false) : Exception(code, cause)
/** The fixtures wait for no storage: how long the tries of a restore may wait for it is proven on the bridge bench. */
internal object StoragePatience {
    suspend fun <T> afterRefusal(refused: Boolean, attempt: suspend () -> T): T = attempt()
    fun <T> atOnce(action: () -> T): T = action()
}
internal class SystemVpnResumeException(val code: String) : IllegalStateException(code)
// The fixture stores no raw records. Only a failed block disarms its restart.
internal fun systemVpnResumeKeepsProcessRestart(raw: String?): Boolean { check(raw == null); return false }
internal class UserManager {
    @Volatile var unlocked = true
    val queried = CountDownLatch(1)
    val isUserUnlocked: Boolean get() { queried.countDown(); return unlocked }
}
internal class ContextFixture {
    val userManager = UserManager()
    val contentResolver = Any()
    val packageName = "com.fuzevpn"
    fun <T> getSystemService(type: Class<T>): UserManager = userManager
    fun startActivity(intent: Any) {}
}
internal object SharedVpnHost {
    fun systemFlags(): Pair<Boolean?, Boolean?> = false to false
    fun settingsIntent(): Any = Any()
    fun start(context: Any) {}
    fun running(): Boolean = false
    // The process-restart branch (waiting for a network, releasing a dead process's host) only.
    fun awaitRunning(timeoutMillis: Long): Boolean = true
    fun stopIfNotPermanent() {}
    fun releaseOrphanedHost(context: Any): Boolean = false
    // Android's own starts a host received: none here, so a stop of the app's never starts one again.
    fun systemStartCount(): Long = 0
}
// The process-restart branch of the extracted restore reads these; the boot path never does.
internal object Log {
    fun i(tag: String, message: String): Int = 0
    fun w(tag: String, message: String): Int = 0
}
// No update has kept its network from the app here.
internal object UpdateNotes {
    fun networkKept(context: Any) {}
    fun networkMaybeCut(@Suppress("UNUSED_PARAMETER") context: Any?) = false
    fun cutNetwork(@Suppress("UNUSED_PARAMETER") context: Any?): Any? = null
}
internal object NetworkCapabilities { const val TRANSPORT_VPN = 4 }
internal typealias Context = ContextFixture
internal typealias ConnectivityManager = ConnectivityFixture
internal class CapabilitiesFixture {
    val ownerUid = -1
    fun hasTransport(transport: Int): Boolean = false
}
// The wait for the VPN of a dead process: none is ever listed here, the bridge bench proves that wait.
internal object Build {
    object VERSION { const val SDK_INT = 34 }
    object VERSION_CODES {
        const val P = 28
        const val R = 30
        const val S = 31
    }
}
internal object Process { fun myUid(): Int = 10_190 }
internal object SystemClock { fun uptimeMillis(): Long = System.nanoTime() / 1_000_000 }
internal class NetworkInfoFixture(val type: Int)
internal class LinkPropertiesFixture(val privateDnsServerName: String?)
internal class ConnectivityFixture {
    companion object { const val TYPE_VPN = 17 }
    fun getLinkProperties(network: Any?): LinkPropertiesFixture? = null
    val activeNetwork: Any? = null
    fun getNetworkCapabilities(network: Any?): CapabilitiesFixture? = null
    // Legacy-type fallback of activeVpn when capabilities throw SecurityException.
    fun getNetworkInfo(network: Any?): NetworkInfoFixture? = null
}
internal object Settings {
    object Secure { fun getString(resolver: Any?, name: String): String? = throw SecurityException(name) }
}
internal object WireGuardForegroundNotifier {
    fun startProtocol(context: Any, protocol: VpnProtocol?, status: VpnStatus,
        requiresAction: Boolean = false, isReconnecting: Boolean = false, isWaitingForNetwork: Boolean = false,
        openApp: Boolean = false, amnezia: Boolean = false, stealth: Boolean = false) {}
}
internal object NativeConnectionTiming {
    fun <T> span(timing: Any?, stage: String, block: () -> T): T = block()
}
internal data class VpnState(val status: VpnStatus = VpnStatus.IDLE, val protocol: VpnProtocol? = null,
    val messageCode: String? = null, val amnezia: Boolean = false, val stealth: Boolean = false)
internal class AmneziaParameters {
    companion object {
        fun parseRequest(values: Map<String, Any?>): WireGuardRequest = WireGuardRequest(amnezia = AmneziaParameters())
    }
}
internal data class WireGuardRequest(val accountId: String = "synthetic-account", val deviceId: String = "synthetic-device",
    val amnezia: AmneziaParameters? = null)
internal data class QuickTileProfile(val protocol: VpnProtocol, val wireGuardRequest: WireGuardRequest? = WireGuardRequest()) {
    val accountId = "synthetic-account"
    val deviceId = "synthetic-device"
    val amnezia: Boolean get() = wireGuardRequest?.amnezia != null
    val automaticAmnezia: Boolean get() = false
}
internal enum class SystemVpnResumeStatus { READY, RESERVED, BLOCKED }
internal typealias SystemVpnResumeRegistry = RegistryFixture
internal data class ResumeFixture(val profile: QuickTileProfile,
    val status: SystemVpnResumeStatus = SystemVpnResumeStatus.READY,
    val errorCode: String? = null, val recoveryConsumed: Boolean = false) {
    val isResumable get() = status == SystemVpnResumeStatus.READY
    fun renewed(@Suppress("UNUSED_PARAMETER") identity: String, @Suppress("UNUSED_PARAMETER") network: Any): ResumeFixture = this
}
// The record the extracted process-restart checks return.
internal typealias SystemVpnResumeRecord = ResumeFixture
/** Durable record: READY, RESERVED by a system start, BLOCKED, or a tombstone. */
internal class RegistryFixture(var profile: QuickTileProfile) {
    @Volatile var missing = false
    @Volatile var blocked = false
    @Volatile var rejectReservation = false
    @Volatile var reserved = false
    var reserveHook: () -> Unit = {}
    val snapshotHook = AtomicReference<(() -> Unit)?>(null)
    val reservations = AtomicInteger()
    val blocks: MutableList<String> = Collections.synchronizedList(mutableListOf())
    fun snapshot(): ResumeFixture? {
        snapshotHook.getAndSet(null)?.invoke()
        if (missing) return null
        val status = when {
            blocked -> SystemVpnResumeStatus.BLOCKED
            reserved -> SystemVpnResumeStatus.RESERVED
            else -> SystemVpnResumeStatus.READY
        }
        return ResumeFixture(profile, status)
    }
    fun reserve(session: String, identity: String): ResumeFixture? {
        reserveHook()
        if (rejectReservation || missing || blocked || reserved) return null
        reservations.incrementAndGet()
        reserved = true
        return ResumeFixture(profile, SystemVpnResumeStatus.RESERVED)
    }
    fun block(code: String) {
        if (!missing) { blocked = true; reserved = false }
        blocks += code
    }
    fun complete(session: String, identity: String): ResumeFixture? {
        if (!reserved) return null
        reserved = false
        return ResumeFixture(profile)
    }
    fun release(@Suppress("UNUSED_PARAMETER") reservation: ResumeFixture) { if (!missing && !blocked) reserved = false }
    fun reserveAgain(@Suppress("UNUSED_PARAMETER") reservation: ResumeFixture) { if (!missing && !blocked) reserved = true }
    fun invalidate() { missing = true; blocked = false; reserved = false }
    fun arm() { missing = false; blocked = false; reserved = false }
}
internal class SessionFixture {
    fun ticket(): Long = 0
    fun check(ticket: Long) { check(ticket == 0L) }
    fun isCurrent(ticket: Long) = ticket == 0L
}
internal class ProfileFixture(var profile: QuickTileProfile) { fun read(): QuickTileProfile? = profile }
internal class OpenVpnFixture {
    @Volatile var network = true
    val probed = CountDownLatch(1)
    fun cancelPendingConnection() {}
    fun hasUsableNetwork(): Boolean { probed.countDown(); return network }
}
internal class ManualDispatcher : CoroutineDispatcher() {
    private val tasks = ConcurrentLinkedDeque<Runnable>()
    val queued = CountDownLatch(1)
    override fun dispatch(context: CoroutineContext, block: Runnable) { tasks.add(block); queued.countDown() }
    fun runFirst() { checkNotNull(tasks.pollFirst()) { "No queued task" }.run() }
    fun runLast() { checkNotNull(tasks.pollLast()) { "No queued task" }.run() }
    fun drain() { while (true) (tasks.pollFirst() ?: break).run() }
}
internal class ObservedEpoch {
    private val value = AtomicLong()
    var observeRead: () -> Unit = {}
    fun get(): Long { observeRead(); return value.get() }
    fun incrementAndGet(): Long = value.incrementAndGet()
}

internal class SystemEpochBridge(private val operationScope: CoroutineScope, protocol: VpnProtocol) {
    val appContext = ContextFixture()
    private val sessionLifecycle = SessionFixture()
    val quickTileProfiles = ProfileFixture(QuickTileProfile(protocol))
    val resumeRegistry = RegistryFixture(quickTileProfiles.profile)
    val openVpn = OpenVpnFixture()
    private val systemStartLock = Any()
    private var systemStartJob: Job? = null
    private var systemStartInFlight = false
    // Older extracted bridges declare a nested ResumeDisplay of their own.
    private val resume = com.fuzevpn.android.ResumeDisplay(::syncProcessRestart)
    private var resumeStorageFailure = false
    // Written only: the extracted ResumeState, or a String in a bridge older than it (negative control).
    private var resumeState: Any = "ready"
    private var resumeError: String? = null
    val tunnelRequestEpoch = ObservedEpoch()
    val systemStartPublicationEpoch = ObservedEpoch()
    val explicitAdmissionEpoch = AtomicLong()
    val releasedSystemStartEpoch = AtomicLong()
    // The application's own request, which the tile's connect yields to: none in these cases.
    private val appRequest = java.util.concurrent.atomic.AtomicBoolean(false)
    private val NO_RELEASED_SYSTEM_START = -1L
    // Older controls use two independent flags in their extracted closeTunnelHold.
    private var explicitHoldOpen = false
    private var systemRestoreHoldOpen = false
    private var systemRestoreInstance = -1L
    private val tileProfileRevision = AtomicLong()
    private val publicationSequence = AtomicLong()
    private val tunnelInstanceEpoch = AtomicLong()
    @Volatile var activeProtocol: VpnProtocol? = null
    @Volatile private var wireGuardAmnezia = false
    private val stateLock = Any()
    @Volatile private var currentState = VpnState()
    var status: VpnStatus
        get() = currentState.status
        set(value) { currentState = currentState.copy(status = value) }
    val lastCode: String? get() = currentState.messageCode
    val published: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val identityCalls = AtomicInteger()
    val oldReadEntered = CountDownLatch(1)
    val releaseOldRead = CountDownLatch(1)
    val restored = CountDownLatch(1)
    val tileCompleted = CountDownLatch(1)
    val stopped = CountDownLatch(1)
    val explicitConnected = CountDownLatch(1)
    val explicitFailed = CountDownLatch(1)
    val systemFailed = CountDownLatch(1)
    val connections = AtomicInteger()
    val stopCalls = AtomicInteger()
    val autoStops = AtomicInteger()
    @Volatile var blockFirstIdentity = true
    @Volatile var failOldRead = true
    @Volatile var oldReadFailure = "secure_storage_read_failed"
    @Volatile var identityHook: (Int) -> Unit = {}
    @Volatile var connectHook: () -> Unit = {}
    @Volatile var restoreFailure: String? = null
    @Volatile var explicitFailure: String? = null
    @Volatile var callbackFailure: String? = null
    var observeEffect: (String) -> Unit = {}
    var afterTransition: () -> Unit = {}
    val beforeLock = AtomicReference<(() -> Unit)?>(null)
    private val transition = Mutex()
    private val connectivity = ConnectivityFixture()
    private val androidVpn = AndroidVpnProtection(appContext, connectivity) { null }
    // No network callback here: a wait for a network only looks once, then waits for a report.
    private val physicalNetworkSignal = PhysicalNetworkSignal<Any>()
    // The storage refuses nothing that this fixture does not refuse itself, and no renewal is made here.
    private object OpenVpnRenewal {
        class Activation(val identity: String, val network: Any) {
            fun named(identity: String) = takeIf { it.identity == identity }
            fun inPlace(readIdentity: () -> String) = named(readIdentity())
        }
    }
    // Older control sources still use the bridge's separate renewal record.
    private class RestoreRenewal(val admission: Long, val last: OpenVpnRenewal.Activation, val stored: Boolean)
    private val restoreRenewal: RestoreRenewal? = null
    private var recoveryIssue: String? = null
    @Volatile private var unreturnedReservation: SystemVpnResumeRecord? = null
    private var reservationReturn: Job? = null
    private suspend fun pauseReconnection(@Suppress("UNUSED_PARAMETER") accountId: String, @Suppress("UNUSED_PARAMETER") deviceId: String,
        millis: Long) = physicalNetworkSignal.pause(millis)
    private suspend fun pauseCutNetwork(millis: Long, @Suppress("UNUSED_PARAMETER") tried: Any?) = physicalNetworkSignal.pause(millis)
    private suspend fun letDeviceStop() = false
    private var reservedBy: Job? = null
    private fun giveBackAsDeviceStops() = Unit
    private var processRestartUnreserved = false
    private var restoreHasItsHost = false
    // Read by the extracted check of the permanent VPN: Android's own start is always for this app's.
    @Volatile private var restoreWithoutPermanentVpn: Boolean? = null
    // Written only, by the extracted process-restart wait.
    private var processRestartWaiting = false
    // Android's own start that found no network waits for one, the record READY: read by the tests
    // that tell that wait from the one of a start that has reserved.
    private var systemStartReadyWait: Job? = null
    val waitsBeforeReserving: Boolean get() = synchronized(systemStartLock) { systemStartReadyWait != null }
    // Read when Android's own start supersedes that wait, which the boot path never does here.
    private var processRestartShown: VpnState? = null
    private var resumeArmedInStorage = false
    // The extracted host stops of the process-restart branch defer Android's own start meanwhile.
    private var hostReleaseInProgress = false
    private var deferredSystemStart = false
    // Read again by the extracted cleanup of a process restart's wait; nothing to read here.
    private fun systemProtectionSnapshot(refresh: Boolean = false): Map<String, Any?> = emptyMap()
    private fun syncProcessRestart() {}
    private fun noteDurableResume(@Suppress("UNUSED_PARAMETER") encoded: String?) {}
    // The extracted tile click holds the process-restart arming until its work ends.
    private fun holdProcessRestart(): () -> Unit = {}
    // Read by the extracted tile click only when the tile service asks it to stop a system start's
    // state without a tunnel (stopRestore), which no click of this suite does.
    private fun userStopEndsSystemRestore(): Boolean = false
    // The permanent VPN as the extracted tile click reads it: Android's answer alone, no OpenVPN recovery here.
    private fun userStopPermanentVpn(): Boolean? = SharedVpnHost.systemFlags().first
    private fun vpnDisclosureAccepted(): Boolean = true
    fun holdsSystemStartLock(): Boolean = Thread.holdsLock(systemStartLock)
    fun systemJob(): Job? = synchronized(systemStartLock) { systemStartJob }
    private fun checkRequest(epoch: Long) {
        if (tunnelRequestEpoch.get() != epoch) throw VpnNativeException("session_operation_cancelled")
    }
    private suspend fun <T> withTunnelOperation(block: suspend () -> T): T {
        // Observation point only: the caller is about to queue on the real kotlinx Mutex.
        beforeLock.getAndSet(null)?.invoke()
        // Same hold boundary as production: closeTunnelHold runs before the
        // mutex can pass to the next waiter.
        val result = transition.withLock { try { block() } finally { closeTunnelHold() } }
        // Represents preemption after the real mutex has been released, before
        // the caller resumes. This never injects an event into a critical block.
        afterTransition()
        return result
    }
    private fun cancelRecovery() {}
    // The notification's wording only: no tunnel and no lockdown in this fixture.
    private fun trafficUnprotected(): Boolean = true
    private fun trafficUnprotectedAfter(code: String?): Boolean = true
    // No OpenVPN renewal here, so no Retry-After to wait for: the usual backoff.
    private fun renewalRetryAfterMillis(profile: QuickTileProfile, code: String): Long? = null
    private fun ensureVpnAuthorized() {}
    private fun localSession(profile: QuickTileProfile): String = "synthetic-session"
    // Direct profiles only: no stealth entries, and the validated network every start waited for before.
    private fun stealthPlanFor(request: WireGuardRequest): Any? = null
    private fun restoreHasNetwork(profile: QuickTileProfile): Boolean = openVpn.hasUsableNetwork()
    /** Runs inside the admission of connectWireGuard, in the caller's mutex hold. */
    @Volatile var sessionHook: () -> Unit = {}
    private val sessionStorage = object {
        fun localSession(accountId: String, deviceId: String): String { sessionHook(); return "synthetic-session" }
    }
    // Older controls call the bridge directly, at the same point in admission.
    private fun localSession(accountId: String, deviceId: String) = sessionStorage.localSession(accountId, deviceId)
    private fun quickTileProfileSnapshot(): QuickTileProfile? = quickTileProfiles.read()
    // The checks of the extracted tile click this fixture observes; the bridge host tests run the others.
    private fun checkQuickTileProfile(profile: QuickTileProfile) { localSession(profile); localIdentity(profile) }
    private fun localIdentity(profile: QuickTileProfile): String {
        val call = identityCalls.incrementAndGet()
        if (call == 1 && blockFirstIdentity) {
            oldReadEntered.countDown()
            requireSignal(releaseOldRead)
            if (failOldRead) throw VpnNativeException(oldReadFailure)
        }
        identityHook(call)
        return "synthetic-identity"
    }
    // [restore]: the extracted restore marks its own states without a tunnel; nothing here reads it.
    private fun emitState(value: VpnStatus, protocol: VpnProtocol?, code: String?, restore: Boolean = false,
        amnezia: Boolean = protocol == VpnProtocol.WIREGUARD && wireGuardAmnezia): VpnState {
        observeEffect("state")
        val state = VpnState(value, protocol, code, amnezia)
        synchronized(stateLock) { currentState = state }
        publicationSequence.incrementAndGet()
        published += "$value/$protocol/$code"
        if (code?.startsWith("system_vpn_resume_") == true && value == VpnStatus.ERROR) systemFailed.countDown()
        return state
    }
    private fun messageCode(error: Throwable, fallback: String): String = (error as? VpnNativeException)?.code ?: fallback
    private suspend fun connectWireGuard(request: WireGuardRequest, ticket: Long,
        requestEpoch: Long = tunnelRequestEpoch.get(), restoring: Boolean = false,
        localOnly: Boolean = false, automaticAmnezia: Boolean = false, expectedSystemStartEpoch: Long? = null,
        systemAuthority: Long? = null, restore: SystemRestoreAttempt? = null,
        tileStart: TileStart? = null): Boolean = withTunnelOperation {
        val timing: Any? = null
/* PRODUCTION_WG_ADMISSION */
        connect(VpnProtocol.WIREGUARD, restoring || restore != null, amnezia = request.amnezia != null)
    }
    private suspend fun reconnectOpenVpn(profile: QuickTileProfile, ticket: Long,
        requestEpoch: Long = tunnelRequestEpoch.get(), restoring: Boolean = false,
        recoveryConsumed: Boolean = false, expectedSystemStartEpoch: Long? = null,
        systemAuthority: Long? = null, restore: SystemRestoreAttempt? = null,
        tileStart: TileStart? = null): Boolean = withTunnelOperation {
/* PRODUCTION_OVPN_ADMISSION */
        connect(VpnProtocol.OPENVPN, restoring || restore != null)
    }
    /** Engine body after admission, in production order. */
    private fun connect(protocol: VpnProtocol, restoring: Boolean, amnezia: Boolean = false): Boolean {
        if (restoring) {
            systemRestoreHoldOpen = true
            if (!resumeRegistry.reserved) throw VpnNativeException("system_vpn_resume_identity_changed")
        } else invalidateSystemResume()
        connectHook()
        if (activeProtocol != null) disconnectLocked(userInitiated = false)
        tunnelInstanceEpoch.incrementAndGet()
        if (restoring) systemRestoreInstance = tunnelInstanceEpoch.get()
        activeProtocol = protocol
        wireGuardAmnezia = amnezia
        (if (restoring) restoreFailure else explicitFailure)?.let { code ->
            // A confirmed engine stop clears the marker before ERROR (connectWireGuard); a restore
            // attempt without answer publishes none: its restore shows itself again.
            activeProtocol = null
            wireGuardAmnezia = false
            if (!restoring || !startFailureIsTransient(code)) emitState(VpnStatus.ERROR, protocol, code, amnezia = amnezia)
            throw VpnNativeException(code)
        }
        connections.incrementAndGet()
        if (restoring) resumeRegistry.reserved = false else resumeRegistry.arm()
        emitState(VpnStatus.CONNECTED, protocol, null)
        if (restoring) { confirmRestoredTunnelLocked(); restored.countDown() } else explicitConnected.countDown()
        return true
    }
    /** invalidateSystemResume: the explicit admission point of every command. */
    private fun invalidateSystemResume() {
        admitExplicitCommand()
        resumeRegistry.invalidate()
    }
    private suspend fun disconnect(userInitiated: Boolean = true, ticket: Long, stopHost: Boolean,
        requestEpoch: Long = tunnelRequestEpoch.get()): Boolean = withTunnelOperation {
        checkRequest(requestEpoch)
        sessionLifecycle.check(ticket)
        invalidateSystemResume()
        disconnectLocked(userInitiated)
    }
    // The extracted restore's cleanup shows IDLE without an engine as disconnectLocked does, in one
    // step with Android's own start; no host of the app is stopped here, so nothing is published again.
    private fun showIdleWithoutTunnelLocked() { emitState(VpnStatus.IDLE, null, null) }
    private fun republishIdleAfterHostStop() {}
    private fun disconnectLocked(userInitiated: Boolean = false): Boolean {
        if (userInitiated) stopCalls.incrementAndGet()
        val protocol = activeProtocol
        if (protocol != null) {
            if (!userInitiated) autoStops.incrementAndGet()
            emitState(VpnStatus.DISCONNECTING, protocol, null)
            activeProtocol = null
            wireGuardAmnezia = false
        }
        emitState(VpnStatus.IDLE, null, null)
        // Once the stop is published: the tests read the state right after this signal.
        if (userInitiated) stopped.countDown()
        return true
    }
    fun receiveExplicitStop() {
        cancelSystemStart()
        val requestEpoch = tunnelRequestEpoch.get()
        operationScope.launch { disconnect(true, sessionLifecycle.ticket(), true, requestEpoch) }
    }
    /** onMethodCall("connectWireGuard") with launchTunnelResult's failure publication. */
    fun receiveExplicitConnect(preLock: () -> Unit = {}) {
        cancelSystemStart()
        val requestEpoch = tunnelRequestEpoch.get()
        val ticket = sessionLifecycle.ticket()
        operationScope.launch {
            preLock()
            val before = currentState
            try { connectWireGuard(WireGuardRequest(), ticket, requestEpoch) }
            catch (error: Exception) {
                if (sessionLifecycle.isCurrent(ticket) && tunnelRequestEpoch.get() == requestEpoch) {
                    val failure = messageCode(error, "native_operation_failed")
                    val terminal = currentState.takeIf {
                        it !== before && it.protocol == VpnProtocol.WIREGUARD && it.status == VpnStatus.ERROR && it.messageCode == failure
                    }
                    if (terminal == null) emitState(VpnStatus.ERROR, activeProtocol ?: VpnProtocol.WIREGUARD, failure)
                }
                explicitFailed.countDown()
            }
        }
    }
    /** prepareTunnelRequest: cancels a system start and, without a live tunnel, invalidates; publishes nothing. */
    fun receivePrepare() {
        cancelSystemStart()
        val requestEpoch = tunnelRequestEpoch.get()
        operationScope.launch {
            withTunnelOperation { checkRequest(requestEpoch); if (activeProtocol == null) invalidateSystemResume() }
        }
    }
    fun clickTile() = toggleFromQuickTile(stillCurrent = { true }) {
        observeEffect("callback")
        callbackFailure = it
        tileCompleted.countDown()
    }
    fun startSystemAndCaptureJob(): Job? = synchronized(systemStartLock) {
        onSystemVpnStart()
        systemStartJob
    }

/* PRODUCTION_LOCAL_START */
/* PRODUCTION_CANCEL */
/* PRODUCTION_SYSTEM */
/* PRODUCTION_TILE */

    private companion object {
        const val LOG_TAG = "FuzeVpnBridge"
        const val ANOTHER_VPN_ACTIVE = "another VPN is active"
        const val NOT_PERMANENT_VPN = "the permanent VPN is no longer this app"
        const val ALWAYS_ON_VPN_APP_SETTING = "always_on_vpn_app"
        const val HOST_RUNNING_WAIT_MS = 5_000L
        const val DEAD_TUNNEL_WAIT_MS = 10_000L
        const val STEALTH_ENTRIES_UNAVAILABLE = "stealth_entries_unavailable"
        val STORAGE_REFUSAL_CODES = setOf("secure_storage_read_failed", "secure_storage_write_failed", "openvpn_identity_store_failed")
    }
}

internal fun requireSignal(signal: CountDownLatch) {
    check(signal.await(5, TimeUnit.SECONDS)) { "test-barrier-timeout" }
}

internal fun SystemEpochBridge.noErrorOrRestoreAfterConnected(): Boolean {
    val list = synchronized(published) { published.toList() }
    val connected = list.indexOfLast { it.startsWith("CONNECTED/") }
    return connected >= 0 && list.drop(connected + 1).none { it.startsWith("ERROR/") || it.startsWith("CONNECTING/") || it.startsWith("IDLE/") }
}

private const val RESTORING = "CONNECTING/WIREGUARD/system_vpn_restoring"

/**
 * Waits until the system start shows its wait for a network. The look at the network (openVpn.probed)
 * comes before that publication, so a test acts from the publication, never from the look.
 * [reserved]: the wait of a start that reserved and was admitted; otherwise the wait of Android's
 * own start before it reserves anything, the record READY.
 */
internal fun SystemEpochBridge.awaitNetworkWaitShown(reserved: Boolean) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (synchronized(published) { RESTORING !in published } || (!reserved && !waitsBeforeReserving)) {
        check(System.nanoTime() < deadline) { "wait for a network not shown: $published" }
        Thread.sleep(10)
    }
    assertEquals(reserved, resumeRegistry.reserved)
    assertEquals(!reserved, waitsBeforeReserving)
    assertEquals(if (reserved) 1 else 0, resumeRegistry.reservations.get())
    assertEquals(if (reserved) 1L else 0L, systemStartPublicationEpoch.get())
}

class SystemVpnCommandEpochTest {
    private fun fixture(protocol: VpnProtocol = VpnProtocol.WIREGUARD,
        operationDispatcher: CoroutineDispatcher = Dispatchers.Default,
        main: CoroutineDispatcher = UnconfinedTestDispatcher(), body: (SystemEpochBridge) -> Unit) = runBlocking {
        Dispatchers.setMain(main)
        val scope = CoroutineScope(SupervisorJob() + operationDispatcher)
        val bridge = SystemEpochBridge(scope, protocol)
        try { body(bridge) }
        finally {
            bridge.releaseOldRead.countDown()
            val job = scope.coroutineContext[Job]!!
            job.cancel()
            (operationDispatcher as? ManualDispatcher)?.drain()
            (main as? ManualDispatcher)?.drain()
            job.join()
            Dispatchers.resetMain()
        }
    }

    private fun oldFailureIsDiscarded(protocol: VpnProtocol) = fixture(protocol) { bridge ->
        bridge.clickTile()
        requireSignal(bridge.oldReadEntered)
        val explicitEpoch = bridge.tunnelRequestEpoch.get()
        bridge.onSystemVpnStart()
        requireSignal(bridge.restored)
        assertEquals(VpnStatus.CONNECTED, bridge.status)
        assertEquals(explicitEpoch, bridge.tunnelRequestEpoch.get())
        bridge.releaseOldRead.countDown()
        requireSignal(bridge.tileCompleted)
        assertEquals(VpnStatus.CONNECTED, bridge.status)
        assertEquals(protocol, bridge.activeProtocol)
        assertNull(bridge.callbackFailure)
        assertFalse(quickTileFailureOpensApplication(bridge.callbackFailure))
        assertEquals(1, bridge.connections.get())
        assertEquals(1L, bridge.systemStartPublicationEpoch.get())
    }
    @Test fun wireGuardSystemConnectedSurvivesOlderTileFailure() = oldFailureIsDiscarded(VpnProtocol.WIREGUARD)
    @Test fun openVpnSystemConnectedSurvivesOlderTileFailure() = oldFailureIsDiscarded(VpnProtocol.OPENVPN)

    @Test fun queuedMainFailureCannotOpenAppAfterSystemAdmission() {
        val main = ManualDispatcher()
        fixture(main = main) { bridge ->
            bridge.clickTile()
            requireSignal(bridge.oldReadEntered)
            bridge.releaseOldRead.countDown()
            requireSignal(main.queued)
            // A11-03: a local refusal opens the app; it publishes no global ERROR.
            assertEquals(VpnStatus.IDLE, bridge.status)
            bridge.onSystemVpnStart()
            requireSignal(bridge.restored)
            main.drain()
            requireSignal(bridge.tileCompleted)
            assertEquals(VpnStatus.CONNECTED, bridge.status)
            assertNull(bridge.callbackFailure)
        }
    }

    private fun successfulOldReadCannotRestartSystem(protocol: VpnProtocol) = fixture(protocol) { bridge ->
        bridge.failOldRead = false
        bridge.clickTile()
        requireSignal(bridge.oldReadEntered)
        bridge.onSystemVpnStart()
        requireSignal(bridge.restored)
        bridge.releaseOldRead.countDown()
        requireSignal(bridge.tileCompleted)
        assertEquals(1, bridge.connections.get())
        assertEquals(VpnStatus.CONNECTED, bridge.status)
        assertNull(bridge.callbackFailure)
    }
    @Test fun wireGuardOlderSuccessfulTileCannotRestartNewerSystemTunnel() = successfulOldReadCannotRestartSystem(VpnProtocol.WIREGUARD)
    @Test fun openVpnOlderSuccessfulTileCannotRestartNewerSystemTunnel() = successfulOldReadCannotRestartSystem(VpnProtocol.OPENVPN)

    @Test fun missingBlockedAndRefusedReservationDoNotCancelAnExplicitTile() {
        for (refusal in listOf("missing", "blocked", "reserve")) fixture { bridge ->
            bridge.failOldRead = false
            bridge.clickTile()
            requireSignal(bridge.oldReadEntered)
            bridge.resumeRegistry.missing = refusal == "missing"
            bridge.resumeRegistry.blocked = refusal == "blocked"
            bridge.resumeRegistry.rejectReservation = refusal == "reserve"
            val epoch = bridge.tunnelRequestEpoch.get()
            bridge.onSystemVpnStart()
            requireSignal(bridge.systemFailed)
            assertEquals(0L, bridge.systemStartPublicationEpoch.get())
            assertEquals(epoch, bridge.tunnelRequestEpoch.get())
            bridge.releaseOldRead.countDown()
            requireSignal(bridge.tileCompleted)
            assertEquals(1, bridge.connections.get())
            assertEquals(VpnStatus.CONNECTED, bridge.status)
            assertNull(bridge.callbackFailure)
        }
    }

    @Test fun duplicateBeforeUnlockDoesNotTouchEitherEpochOrStorage() = fixture { bridge ->
        bridge.blockFirstIdentity = false
        bridge.appContext.userManager.unlocked = false
        bridge.onSystemVpnStart()
        requireSignal(bridge.appContext.userManager.queried)
        bridge.onSystemVpnStart()
        assertEquals(0L, bridge.tunnelRequestEpoch.get())
        assertEquals(0L, bridge.systemStartPublicationEpoch.get())
        assertEquals(0, bridge.identityCalls.get())
        bridge.receiveExplicitStop()
        requireSignal(bridge.stopped)
        bridge.appContext.userManager.unlocked = true
        assertEquals(0, bridge.connections.get())
    }

    // The network goes as the record is reserved: the admitted start waits for it, reserved.
    @Test fun duplicateAdmittedSystemWaitDoesNotCancelExplicitStopOrAutoReconnect() = fixture { bridge ->
        bridge.blockFirstIdentity = false
        bridge.resumeRegistry.reserveHook = { bridge.openVpn.network = false }
        bridge.onSystemVpnStart()
        bridge.awaitNetworkWaitShown(reserved = true)
        bridge.onSystemVpnStart()
        assertEquals(1L, bridge.systemStartPublicationEpoch.get())
        assertEquals(0L, bridge.tunnelRequestEpoch.get())
        assertEquals(1, bridge.resumeRegistry.reservations.get())
        bridge.receiveExplicitStop()
        requireSignal(bridge.stopped)
        bridge.openVpn.network = true
        assertEquals(VpnStatus.IDLE, bridge.status)
        assertEquals(0, bridge.connections.get())
    }

    // Audit 9/12, A3: without a network, Android's own start reserves nothing and is not admitted;
    // it waits with the record READY. A duplicate changes nothing, and an explicit stop ends the wait.
    @Test fun duplicateSystemStartWaitingBeforeReservingDoesNotCancelExplicitStopOrAutoReconnect() = fixture { bridge ->
        bridge.blockFirstIdentity = false
        bridge.openVpn.network = false
        bridge.onSystemVpnStart()
        val system = bridge.systemJob()
        bridge.awaitNetworkWaitShown(reserved = false)
        bridge.onSystemVpnStart()
        assertSame(system, bridge.systemJob())
        assertEquals(0L, bridge.systemStartPublicationEpoch.get())
        assertEquals(0L, bridge.tunnelRequestEpoch.get())
        assertEquals(0, bridge.resumeRegistry.reservations.get())
        assertFalse(bridge.resumeRegistry.reserved)
        assertTrue(bridge.waitsBeforeReserving)
        assertEquals(1, synchronized(bridge.published) { bridge.published.count { it == RESTORING } })
        bridge.receiveExplicitStop()
        requireSignal(bridge.stopped)
        runBlocking { withTimeout(5_000) { system?.join() } }
        bridge.openVpn.network = true
        assertEquals(VpnStatus.IDLE, bridge.status)
        assertEquals(0, bridge.connections.get())
        assertEquals(0, bridge.resumeRegistry.reservations.get())
        assertFalse(bridge.waitsBeforeReserving)
    }

    // Same wait: an older tile click, read before Android's start, is no longer held back by an
    // admission that has not happened. It takes the tunnel and ends the wait; nothing was reserved.
    @Test fun olderTileTakesOverASystemStartWaitingBeforeReserving() = fixture { bridge ->
        bridge.failOldRead = false
        bridge.clickTile()
        requireSignal(bridge.oldReadEntered)
        bridge.openVpn.network = false
        bridge.onSystemVpnStart()
        val system = bridge.systemJob()
        bridge.awaitNetworkWaitShown(reserved = false)
        bridge.releaseOldRead.countDown()
        requireSignal(bridge.tileCompleted)
        runBlocking { withTimeout(5_000) { system?.join() } }
        assertEquals(VpnStatus.CONNECTED, bridge.status)
        assertEquals(1, bridge.connections.get())
        assertEquals(0, bridge.resumeRegistry.reservations.get())
        assertEquals(0L, bridge.systemStartPublicationEpoch.get())
        assertEquals(0, bridge.autoStops.get())
        assertTrue(bridge.resumeRegistry.blocks.isEmpty())
        assertFalse(bridge.waitsBeforeReserving)
        assertTrue(bridge.published.toString(), bridge.noErrorOrRestoreAfterConnected())
        assertNull(bridge.callbackFailure)
    }

    @Test fun newerExplicitCommandDuringReservationPreventsSystemAdmission() = fixture { bridge ->
        bridge.blockFirstIdentity = false
        val reserveEntered = CountDownLatch(1)
        val releaseReserve = CountDownLatch(1)
        bridge.resumeRegistry.reserveHook = { reserveEntered.countDown(); requireSignal(releaseReserve) }
        try {
            bridge.onSystemVpnStart()
            requireSignal(reserveEntered)
            bridge.receiveExplicitConnect()
            val explicitEpoch = bridge.tunnelRequestEpoch.get()
            releaseReserve.countDown()
            requireSignal(bridge.explicitConnected)
            assertEquals(explicitEpoch, bridge.tunnelRequestEpoch.get())
            assertEquals(0L, bridge.systemStartPublicationEpoch.get())
            assertEquals(1, bridge.connections.get())
        } finally { releaseReserve.countDown() }
    }

    @Test fun alreadyQueuedExplicitStopSurvivesLaterAutomaticAdmission() {
        val dispatcher = ManualDispatcher()
        fixture(operationDispatcher = dispatcher) { bridge ->
            bridge.blockFirstIdentity = false
            bridge.receiveExplicitStop()
            val stopEpoch = bridge.tunnelRequestEpoch.get()
            bridge.onSystemVpnStart()
            dispatcher.runLast() // Force automatic work ahead of the queued stop.
            assertEquals(VpnStatus.CONNECTED, bridge.status)
            assertEquals(1L, bridge.systemStartPublicationEpoch.get())
            assertEquals(stopEpoch, bridge.tunnelRequestEpoch.get())
            dispatcher.drain()
            assertEquals(1, bridge.stopCalls.get())
            assertEquals(VpnStatus.IDLE, bridge.status)
            assertNull(bridge.activeProtocol)
        }
    }

    @Test fun duplicateForConnectedEngineCannotCancelQueuedExplicitConnection() {
        val dispatcher = ManualDispatcher()
        fixture(operationDispatcher = dispatcher) { bridge ->
            bridge.blockFirstIdentity = false
            bridge.activeProtocol = VpnProtocol.OPENVPN
            bridge.status = VpnStatus.CONNECTED
            bridge.receiveExplicitConnect()
            val explicitEpoch = bridge.tunnelRequestEpoch.get()
            bridge.onSystemVpnStart()
            assertEquals(0L, bridge.systemStartPublicationEpoch.get())
            assertEquals(explicitEpoch, bridge.tunnelRequestEpoch.get())
            dispatcher.drain()
            assertEquals(VpnProtocol.WIREGUARD, bridge.activeProtocol)
            assertEquals(1, bridge.connections.get())
        }
    }

    @Test fun reservationRevalidationIsAtomicWithExplicitCancellation() = fixture { bridge ->
        bridge.blockFirstIdentity = false
        var admissionCheckHeldLock: Boolean? = null
        bridge.resumeRegistry.reserveHook = {
            bridge.tunnelRequestEpoch.observeRead = {
                admissionCheckHeldLock = bridge.holdsSystemStartLock()
                bridge.tunnelRequestEpoch.observeRead = {}
            }
        }
        bridge.onSystemVpnStart()
        requireSignal(bridge.restored)
        assertEquals(true, admissionCheckHeldLock)
    }

    private fun tileFailureChecksRemainLocked(failure: String) = fixture { bridge ->
        bridge.oldReadFailure = failure
        bridge.clickTile()
        requireSignal(bridge.oldReadEntered)
        val checksHeldLock = mutableListOf<Boolean>()
        val effectsHeldLock = mutableListOf<Pair<String, Boolean>>()
        bridge.systemStartPublicationEpoch.observeRead = { checksHeldLock += bridge.holdsSystemStartLock() }
        bridge.observeEffect = { effectsHeldLock += it to bridge.holdsSystemStartLock() }
        bridge.releaseOldRead.countDown()
        requireSignal(bridge.tileCompleted)
        assertEquals(listOf(true, true), checksHeldLock)
        assertEquals(failure, bridge.callbackFailure)
        if (quickTileFailureOpensApplication(failure)) {
            // A11-03: a local refusal only opens the app.
            assertEquals(listOf("callback" to true), effectsHeldLock)
            assertEquals(VpnStatus.IDLE, bridge.status)
        } else {
            assertEquals(listOf("state" to true, "callback" to true), effectsHeldLock)
            assertEquals(VpnStatus.ERROR, bridge.status)
        }
    }
    @Test fun tileErrorAndCallbackChecksRemainLockedThroughTheirEffects() = tileFailureChecksRemainLocked("wireguard_start_failed")
    @Test fun tileLocalRefusalCheckRemainsLockedAndPublishesNothing() = tileFailureChecksRemainLocked("secure_storage_read_failed")

    @Test fun explicitConnectionAfterReservationCannotBeOverwrittenByOldSystemConnecting() = fixture { bridge ->
        bridge.blockFirstIdentity = false
        val transitions = AtomicInteger()
        val oldSystemFinishedBoundary = CountDownLatch(1)
        bridge.afterTransition = {
            if (transitions.incrementAndGet() == 1) {
                bridge.receiveExplicitConnect()
                requireSignal(bridge.explicitConnected)
                oldSystemFinishedBoundary.countDown()
            }
        }
        val system = bridge.startSystemAndCaptureJob()
        requireSignal(oldSystemFinishedBoundary)
        // The old system must actually finish; checking only the explicit
        // connection latch would miss a later obsolete CONNECTING publication.
        runBlocking { system?.join() }
        assertEquals(VpnStatus.CONNECTED, bridge.status)
        assertEquals(VpnProtocol.WIREGUARD, bridge.activeProtocol)
        assertEquals(1, bridge.connections.get())
    }

    // H-E22-N01-01: a refused system start holds the mutex while an explicit
    // command of the same request epoch queues behind it. Its catch must not
    // stop, block or overwrite the explicit result.
    private fun refusedSystemStartKeepsQueuedTile(protocol: VpnProtocol, refusal: String) = fixture(protocol) { bridge ->
        bridge.failOldRead = false
        val systemInside = CountDownLatch(1)
        val tileQueued = CountDownLatch(1)
        val holdThenRefuse: () -> Unit = { systemInside.countDown(); requireSignal(tileQueued); Thread.sleep(200) }
        when (refusal) {
            "blocked" -> { bridge.resumeRegistry.blocked = true; bridge.resumeRegistry.snapshotHook.set(holdThenRefuse) }
            "reserve" -> { bridge.resumeRegistry.rejectReservation = true; bridge.resumeRegistry.reserveHook = holdThenRefuse }
            "identity" -> bridge.identityHook = { call ->
                if (call == 2) { holdThenRefuse(); throw VpnNativeException("secure_storage_read_failed") }
            }
        }
        bridge.clickTile()
        requireSignal(bridge.oldReadEntered)
        val epoch = bridge.tunnelRequestEpoch.get()
        bridge.onSystemVpnStart()
        val system = bridge.systemJob()
        requireSignal(systemInside)
        bridge.beforeLock.set { tileQueued.countDown() }
        bridge.releaseOldRead.countDown()
        requireSignal(bridge.tileCompleted)
        runBlocking { withTimeout(5_000) { system?.join() } }
        assertEquals(epoch, bridge.tunnelRequestEpoch.get())
        assertEquals(0L, bridge.systemStartPublicationEpoch.get())
        assertEquals(VpnStatus.CONNECTED, bridge.status)
        assertEquals(protocol, bridge.activeProtocol)
        assertEquals(0, bridge.autoStops.get())
        assertTrue(bridge.resumeRegistry.blocks.toString(), bridge.resumeRegistry.blocks.isEmpty())
        assertTrue(bridge.published.toString(), bridge.noErrorOrRestoreAfterConnected())
        assertNull(bridge.callbackFailure)
    }
    @Test fun blockedSystemResumeKeepsQueuedWireGuardTile() = refusedSystemStartKeepsQueuedTile(VpnProtocol.WIREGUARD, "blocked")
    @Test fun refusedReservationKeepsQueuedWireGuardTile() = refusedSystemStartKeepsQueuedTile(VpnProtocol.WIREGUARD, "reserve")
    @Test fun systemIdentityFailureKeepsQueuedWireGuardTile() = refusedSystemStartKeepsQueuedTile(VpnProtocol.WIREGUARD, "identity")
    @Test fun blockedSystemResumeKeepsQueuedOpenVpnTile() = refusedSystemStartKeepsQueuedTile(VpnProtocol.OPENVPN, "blocked")

    @Test fun refusedSystemStartKeepsQueuedFlutterConnection() = fixture { bridge ->
        bridge.blockFirstIdentity = false
        bridge.resumeRegistry.blocked = true
        val systemInside = CountDownLatch(1)
        val explicitQueued = CountDownLatch(1)
        bridge.resumeRegistry.snapshotHook.set { systemInside.countDown(); requireSignal(explicitQueued); Thread.sleep(200) }
        bridge.receiveExplicitConnect(preLock = {
            requireSignal(systemInside)
            bridge.beforeLock.set { explicitQueued.countDown() }
        })
        bridge.onSystemVpnStart()
        val system = bridge.systemJob()
        requireSignal(bridge.explicitConnected)
        runBlocking { withTimeout(5_000) { system?.join() } }
        assertEquals(VpnStatus.CONNECTED, bridge.status)
        assertEquals(0, bridge.autoStops.get())
        assertTrue(bridge.resumeRegistry.blocks.isEmpty())
        assertTrue(bridge.published.toString(), bridge.noErrorOrRestoreAfterConnected())
    }

    // A08-vpn-bridge-01, variant A: the system start is admitted first, then an
    // earlier Flutter connection of the same epoch takes the tunnel.
    @Test fun admittedSystemStartYieldsToAnEarlierFlutterConnection() = fixture { bridge ->
        bridge.blockFirstIdentity = false
        val reserving = CountDownLatch(1)
        val explicitQueued = CountDownLatch(1)
        bridge.resumeRegistry.reserveHook = { reserving.countDown(); requireSignal(explicitQueued); Thread.sleep(200) }
        bridge.receiveExplicitConnect(preLock = {
            requireSignal(reserving)
            bridge.beforeLock.set { explicitQueued.countDown() }
        })
        bridge.onSystemVpnStart()
        val system = bridge.systemJob()
        requireSignal(bridge.explicitConnected)
        runBlocking { withTimeout(5_000) { system?.join() } }
        assertEquals(VpnStatus.CONNECTED, bridge.status)
        assertEquals(1, bridge.connections.get())
        assertEquals(0, bridge.autoStops.get())
        assertTrue(bridge.resumeRegistry.blocks.isEmpty())
        assertFalse("explicit READY record replaced", bridge.resumeRegistry.missing || bridge.resumeRegistry.blocked)
        assertTrue(bridge.published.toString(), bridge.noErrorOrRestoreAfterConnected())
    }

    // A08-vpn-bridge-01, variant B: the callback arrives while an admitted
    // explicit connection holds the mutex; that connection then fails.
    @Test fun systemStartDuringAFailingFlutterConnectionKeepsItsError() = fixture { bridge ->
        bridge.blockFirstIdentity = false
        bridge.explicitFailure = "wireguard_handshake_timeout"
        val systemQueued = CountDownLatch(1)
        bridge.connectHook = {
            bridge.connectHook = {}
            bridge.beforeLock.set { systemQueued.countDown() }
            bridge.onSystemVpnStart()
            requireSignal(systemQueued)
            Thread.sleep(100)
        }
        bridge.receiveExplicitConnect()
        requireSignal(bridge.explicitFailed)
        runBlocking { withTimeout(5_000) { bridge.systemJob()?.join() } }
        Thread.sleep(100)
        assertEquals(VpnStatus.ERROR, bridge.status)
        assertEquals("wireguard_handshake_timeout", bridge.lastCode)
        assertEquals(bridge.published.toString(), 1, bridge.published.count { it.startsWith("ERROR/") })
        assertTrue(bridge.resumeRegistry.blocks.isEmpty())
        assertFalse(bridge.published.toString(), bridge.published.any { it.contains("system_vpn_resume_") || it.startsWith("IDLE/") })
    }

    // H-E22-N01-02: an older tile click runs once the newer admitted system
    // start no longer owns or attempts the engine. A definitive failure ends the
    // restore; a transient one (no answer) is tried again, until a command such as
    // the tile's connection supersedes it (olderTileQueuedBehindTheFailingRestoreStillConnects).
    @Test fun olderTileConnectsAfterTheNewerSystemResumeFailed() = fixture { bridge ->
        bridge.failOldRead = false
        bridge.restoreFailure = "wireguard_start_failed"
        bridge.clickTile()
        requireSignal(bridge.oldReadEntered)
        bridge.onSystemVpnStart()
        runBlocking { withTimeout(5_000) { bridge.systemJob()?.join() } }
        assertEquals(VpnStatus.ERROR, bridge.status)
        assertEquals(1L, bridge.systemStartPublicationEpoch.get())
        bridge.releaseOldRead.countDown()
        requireSignal(bridge.tileCompleted)
        assertEquals(VpnStatus.CONNECTED, bridge.status)
        assertEquals(1, bridge.connections.get())
        assertNull(bridge.callbackFailure)
    }

    @Test fun olderTileFailureIsReportedAfterTheNewerSystemResumeFailed() = fixture { bridge ->
        bridge.restoreFailure = "wireguard_start_failed"
        bridge.clickTile()
        requireSignal(bridge.oldReadEntered)
        bridge.onSystemVpnStart()
        runBlocking { withTimeout(5_000) { bridge.systemJob()?.join() } }
        bridge.releaseOldRead.countDown()
        requireSignal(bridge.tileCompleted)
        assertEquals("secure_storage_read_failed", bridge.callbackFailure)
        assertTrue(quickTileFailureOpensApplication(bridge.callbackFailure))
    }

    // Retained TUN (26/11/2026): a restore that found no answer blocked its record. It keeps the
    // reservation, shows the restore again (no error for that attempt) and waits to try once more;
    // an explicit stop still ends it.
    @Test fun transientRestoreFailureKeepsTheReservationUntilAnExplicitStop() = fixture { bridge ->
        bridge.blockFirstIdentity = false
        bridge.restoreFailure = "wireguard_handshake_timeout"
        bridge.onSystemVpnStart()
        val system = bridge.systemJob()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (synchronized(bridge.published) { bridge.published.toList() }.let {
                it.lastOrNull() != "CONNECTING/WIREGUARD/system_vpn_restoring" ||
                    it.count { state -> state == "CONNECTING/WIREGUARD/system_vpn_restoring" } < 2
            }) {
            check(System.nanoTime() < deadline) { "restore not shown again: ${bridge.published}" }
            Thread.sleep(10)
        }
        assertFalse(bridge.published.toString(), synchronized(bridge.published) { bridge.published.any { it.startsWith("ERROR/") } })
        assertTrue(system?.isActive == true)
        assertTrue(bridge.resumeRegistry.reserved)
        assertTrue(bridge.resumeRegistry.blocks.isEmpty())
        bridge.receiveExplicitStop()
        requireSignal(bridge.stopped)
        runBlocking { withTimeout(5_000) { system?.join() } }
        Thread.sleep(100)
        assertEquals(VpnStatus.IDLE, bridge.status)
        assertTrue(bridge.resumeRegistry.blocks.isEmpty())
        assertEquals(0, bridge.connections.get())
    }

    @Test fun olderTileQueuedBehindTheFailingRestoreStillConnects() = fixture { bridge ->
        bridge.failOldRead = false
        bridge.restoreFailure = "wireguard_handshake_timeout"
        val restoreInside = CountDownLatch(1)
        val tileQueued = CountDownLatch(1)
        bridge.connectHook = {
            bridge.connectHook = {}
            restoreInside.countDown()
            requireSignal(tileQueued)
            Thread.sleep(200)
        }
        bridge.clickTile()
        requireSignal(bridge.oldReadEntered)
        bridge.onSystemVpnStart()
        val system = bridge.systemJob()
        requireSignal(restoreInside)
        bridge.beforeLock.set { tileQueued.countDown() }
        bridge.releaseOldRead.countDown()
        requireSignal(bridge.tileCompleted)
        // The tile's admission ends the restore, which a transient failure left pausing 5 s.
        runBlocking { withTimeout(3_000) { system?.join() } }
        assertEquals(VpnStatus.CONNECTED, bridge.status)
        assertEquals(0, bridge.autoStops.get())
        assertTrue(bridge.resumeRegistry.blocks.isEmpty())
        assertTrue(bridge.published.toString(), bridge.noErrorOrRestoreAfterConnected())
        assertNull(bridge.callbackFailure)
    }

    // Final reaudit A4/B20: the restore fails in its own session check, inside its
    // mutex hold but before its engine body; the older tile queued behind it connects.
    @Test fun olderTileQueuedBehindARestoreFailingItsSessionCheckStillConnects() = fixture { bridge ->
        bridge.failOldRead = false
        val restoreInside = CountDownLatch(1)
        val tileQueued = CountDownLatch(1)
        bridge.sessionHook = {
            bridge.sessionHook = {}
            restoreInside.countDown()
            requireSignal(tileQueued)
            Thread.sleep(200)
            throw VpnNativeException("secure_storage_read_failed")
        }
        bridge.clickTile()
        requireSignal(bridge.oldReadEntered)
        bridge.onSystemVpnStart()
        val system = bridge.systemJob()
        requireSignal(restoreInside)
        bridge.beforeLock.set { tileQueued.countDown() }
        bridge.releaseOldRead.countDown()
        requireSignal(bridge.tileCompleted)
        runBlocking { withTimeout(5_000) { system?.join() } }
        assertEquals(VpnStatus.CONNECTED, bridge.status)
        assertEquals(1, bridge.connections.get())
        assertNull(bridge.callbackFailure)
    }

    // A08-vpn-bridge-02: a command that cancels an admitted restoration without
    // publishing must not leave CONNECTING/system_vpn_restoring behind.
    // The restoration is admitted, then waits: the network goes as its record is reserved.
    @Test fun restoreCancelledWithoutPublicationDoesNotStayConnecting() = fixture { bridge ->
        bridge.blockFirstIdentity = false
        bridge.resumeRegistry.reserveHook = { bridge.openVpn.network = false }
        bridge.onSystemVpnStart()
        val system = bridge.systemJob()
        bridge.awaitNetworkWaitShown(reserved = true)
        assertEquals("system_vpn_restoring", bridge.lastCode)
        bridge.receivePrepare()
        runBlocking { withTimeout(5_000) { system?.join() } }
        bridge.openVpn.network = true
        Thread.sleep(300)
        assertNotEquals(bridge.published.toString(), VpnStatus.CONNECTING, bridge.status)
        assertNull(bridge.lastCode)
        assertEquals(0, bridge.connections.get())
    }

    // The same command while Android's own start still waits for a network before reserving
    // (audit 9/12, A3): its CONNECTING/system_vpn_restoring is not left behind either.
    @Test fun systemStartCancelledBeforeReservingWithoutPublicationDoesNotStayConnecting() = fixture { bridge ->
        bridge.blockFirstIdentity = false
        bridge.openVpn.network = false
        bridge.onSystemVpnStart()
        val system = bridge.systemJob()
        bridge.awaitNetworkWaitShown(reserved = false)
        assertEquals("system_vpn_restoring", bridge.lastCode)
        bridge.receivePrepare()
        runBlocking { withTimeout(5_000) { system?.join() } }
        bridge.openVpn.network = true
        Thread.sleep(300)
        assertNotEquals(bridge.published.toString(), VpnStatus.CONNECTING, bridge.status)
        assertNull(bridge.lastCode)
        assertEquals(0, bridge.connections.get())
        assertEquals(0, bridge.resumeRegistry.reservations.get())
        assertFalse(bridge.waitsBeforeReserving)
    }
}
