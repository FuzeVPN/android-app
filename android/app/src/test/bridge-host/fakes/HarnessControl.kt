package com.fuzevpn.android

import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** One deterministic stop point inside a fake engine or store. */
internal class Gate(val name: String) {
    private val reached = CountDownLatch(1)
    private val release = CountDownLatch(1)
    fun hold() {
        reached.countDown()
        check(release.await(20, TimeUnit.SECONDS)) { "gate $name never released" }
    }
    fun awaitReached() = check(reached.await(20, TimeUnit.SECONDS)) { "gate $name never reached" }
    fun open() = release.countDown()
}

/** Shared journal of the fakes; reset before every test. */
internal object HarnessControl {
    val notifications: MutableList<String> = Collections.synchronizedList(mutableListOf())
    /**
     * What the notification shows after each refresh, whoever made it (the bridge or OpenVpnService),
     * rendered by the real VpnNotificationText as « title / text » with the stub context's strings
     * (string#id[label]).
     */
    val shownNotifications: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val locales: MutableList<String?> = Collections.synchronizedList(mutableListOf())
    /** Asks VpnForegroundService, the notification of an unpatched engine, to draw its words again. */
    @Volatile var serviceRelocalizations = 0
    @Volatile var relocalizeFailure: String? = null
    val purges: MutableList<Boolean> = Collections.synchronizedList(mutableListOf())
    @Volatile var identityGate: Gate? = null
    @Volatile var identityFailure: String? = null
    @Volatile var resumeReadGate: Gate? = null
    /**
     * What each access of the store and of the controllers goes through, as in the app. Without a wait here: the
     * refusals of a test are then those that outlasted the waits, and what the bridge does about them is what it
     * proves. A test of a refusal that passes takes StoragePatience() for them.
     */
    @Volatile var patience = StoragePatience.none
    /** Every store read throws this code, as an unavailable Keystore would. */
    @Volatile var readFailure: String? = null
    /** Every store read fails as SecureKeystoreStore does once its Keystore key is gone. */
    @Volatile var readKeyMissing = false
    /** Only the next store read throws this code, as a transient Keystore failure. */
    @Volatile var readFailureOnce: String? = null
    /** Every read of these slots fails so, until they are taken out. */
    val unreadableSlots: MutableSet<SecureStorageSlot> = Collections.synchronizedSet(mutableSetOf())
    /** Runs at each of these refused reads, on the thread that reads. */
    @Volatile var onUnreadable: () -> Unit = {}
    /**
     * Rank of the one read that fails as a Keystore busy for a moment, among those of the store and of a
     * controller's identity made from now on by the bridge's methods that [failingCaller] names; 0: none (it stays
     * above 0 while never reached).
     */
    val failingRead = AtomicInteger()
    /** The same for the store's writes and deletions. */
    val failingWrite = AtomicInteger()
    @Volatile var failingCaller = ""
    /** The OpenVpnController call, by its name, whose storage fails once; null: none. */
    @Volatile var openVpnStorageFailure: String? = null
    /**
     * Asked at every access of the bridge or of a controller to the store, an identity read included: the code that
     * access (a write or a read, of a slot of the store or, null, of a controller's identity) fails with, or null.
     * Never asked for the tile's render, which reads on its own thread.
     */
    @Volatile var storageFault: ((slot: SecureStorageSlot?, write: Boolean) -> String?)? = null
    /**
     * A write [storageFault] refuses changes this process's copy all the same, as SharedPreferences keeps what the disk
     * refused; the next process reads the disk, until a later write of this one was accepted (SecureKeystoreStore.reload).
     */
    @Volatile var refusedWritesStay = false
    /** The accesses [storageFault] is asked for, refused or not: each try of a restore makes one at least. */
    val storageAccesses = java.util.concurrent.atomic.AtomicInteger()
    fun storageRefusal(slot: SecureStorageSlot?, write: Boolean): String? {
        if (Thread.currentThread().stackTrace.any { frame -> frame.methodName.startsWith("quickTileSnapshot") }) return null
        storageAccesses.incrementAndGet()
        return storageFault?.invoke(slot, write)
    }
    /** Slots whose stored ciphertext can never be decrypted again, until they are written or deleted. */
    val corruptSlots: MutableSet<SecureStorageSlot> = Collections.synchronizedSet(mutableSetOf())
    /** Holds the next SharedVpnHost.systemFlags read made on the main thread (a main-thread publication). */
    @Volatile var mainSystemFlagsGate: Gate? = null
    /**
     * Holds the next SharedVpnHost.systemFlags read made off the main thread (a worker's publication, as
     * a slow answer of Android would hold it). The bridge's sampler of the permanent VPN reads there too,
     * every two seconds while connected: a test ends it first.
     */
    @Volatile var workerSystemFlagsGate: Gate? = null
    @Volatile var workerSystemFlagsReply: Gate? = null
    /** Holds the next read of this slot once its value is read, as a slow Keystore decrypt would. */
    @Volatile var slotReadGate: Pair<SecureStorageSlot, Gate>? = null
    /** Holds the next write or deletion of this slot before it lands, as a slow Keystore or disk would. */
    @Volatile var slotWriteGate: Pair<SecureStorageSlot, Gate>? = null
    /** The stored OpenVPN revocation marker (CSR digest) of every account and device; null: none. */
    @Volatile var openVpnRevocationMarker: String? = null
    /** Every store write throws this code, as a Keystore that cannot encrypt would; a purge still succeeds. */
    @Volatile var writeFailure: String? = null
    /** Deletions fail too, as on a full device; a Keystore that cannot encrypt ([writeFailure] alone) still deletes. */
    @Volatile var deleteFailure: String? = null
    /** getOrCreatePublicKey throws this code, as the real engine does while a stop is uncertain. */
    @Volatile var publicKeyFailure: String? = null
    /** Holds getOrCreateWireGuardPublicKey inside the tunnel mutex. */
    @Volatile var publicKeyGate: Gate? = null
    /** Holds a session purge once it has erased the session slots. */
    @Volatile var purgeGate: Gate? = null
    @Volatile var wireGuardConnect: (isCurrent: () -> Boolean) -> Boolean = { true }
    @Volatile var wireGuardConnectGate: Gate? = null
    /** Android may have kept its network from the app since its update (UpdateNotes), until something answers it. */
    @Volatile var networkMaybeCut = false
    @Volatile var wireGuardConnects = 0
    @Volatile var wireGuardStops = 0
    @Volatile var wireGuardUp = false
    @Volatile var wireGuardStopResult = true
    /**
     * What keeps the traffic in the VPN: the TUN of the "engine", or none (null). Journaled at each change,
     * once a test started a WireGuard tunnel.
     */
    @Volatile var interfaceOwner: String? = null
        set(value) { if (field != value) { field = value; interfaceOwners += value } }
    val interfaceOwners: MutableList<String?> = Collections.synchronizedList(mutableListOf())
    /** Every WireGuard request the engine received, and the stealth plan it came with (null: none). */
    val wireGuardRequests: MutableList<WireGuardRequest> = Collections.synchronizedList(mutableListOf())
    val wireGuardStealthPlans: MutableList<StealthPlan?> = Collections.synchronizedList(mutableListOf())
    @Volatile var tunnelProbes = 0
    @Volatile var wireGuardBaseline: TunnelStatistics? = null
    /** AUTO with entries: true when its direct window gets the handshake (the engine is never tried). */
    @Volatile var wireGuardAutoDirectWins = false
    /** The index of the candidate that gets the handshake through the stealth engine. */
    @Volatile var wireGuardStealthWinner = 0
    /** Outbound changes asked of the engine by the recovery: "restart" (from the first candidate) or "next". */
    val stealthRestarts: MutableList<String> = Collections.synchronizedList(mutableListOf())
    /** The candidates the bridge handed with each of those changes, as it read them again from the stored entries. */
    val stealthRestartCandidates: MutableList<List<com.fuzevpn.android.stealth.StealthCandidate>> =
        Collections.synchronizedList(mutableListOf())
    /** The persistent keepalive of the entries the bridge handed with each of those changes. */
    val stealthRestartKeepalives: MutableList<Int> = Collections.synchronizedList(mutableListOf())
    /** Each of those changes completes, but its call expires for the bridge, as a late engine worker. */
    @Volatile var stealthRestartsExpire = false
    /** The node endpoints a tunnel of Automatique went back to, its entries no longer usable. */
    val stealthReturnsToNode: MutableList<String> = Collections.synchronizedList(mutableListOf())
    /** The next return to the node completes, but its call expires for the bridge, as a late engine worker. */
    @Volatile var stealthReturnExpires = false
    /** The node endpoints a direct tunnel of Automatique left for the stealth engine, its interface in place. */
    val stealthMoves: MutableList<String> = Collections.synchronizedList(mutableListOf())
    /** The next such move completes, but its call expires for the bridge; or it fails with this code. */
    @Volatile var stealthMoveExpires = false
    @Volatile var stealthMoveFailure: String? = null
    /** How many moves it refused. */
    @Volatile var stealthMoveRefusals = 0
    /** What each read of the engine's statistics returns: a recovery sees its tunnel proven again once they grow. */
    @Volatile var wireGuardStatistics: () -> TunnelStatistics = { TunnelStatistics() }
    /** Holds the next engine stop, after the bridge published DISCONNECTING. */
    @Volatile var wireGuardStopGate: Gate? = null
    /** Holds the next read of the tile profile, as a slow Keystore decrypt would. */
    @Volatile var tileProfileReadGate: Gate? = null
    /** Makes an ERROR notification refresh throw, as a missing patched AAR would. */
    @Volatile var errorNotificationFailure: String? = null
    /**
     * Makes the notification of a CONNECTED tunnel throw, as Android refuses a foreground service start
     * from the background (ForegroundServiceStartNotAllowedException, an IllegalStateException): the step
     * that follows the tunnel's CONNECTED publication fails.
     */
    @Volatile var connectedNotificationRefused = false
    @Volatile var openVpnConnects = 0
    @Volatile var openVpnReconnects = 0
    /** The network the last local restart had to find in the stored profile; null: any. */
    @Volatile var openVpnExpectedNetwork: TunnelNetworkSpec? = null
    @Volatile var openVpnStops = 0
    /** False makes an OpenVPN stop time out, as a Core worker that cannot end would. */
    @Volatile var openVpnStopResult = true
    /** Holds the next OpenVPN engine stop before it answers. */
    @Volatile var openVpnStopGate: Gate? = null
    /** Runs once while the next stop waits for Core: what Core still reports is a failure of that session. */
    @Volatile var duringOpenVpnStop: (() -> Unit)? = null
    @Volatile var openVpnNetworkLosses = 0
    /** False makes a local OpenVPN restart end without CONNECTED, as a handshake timeout would. */
    @Volatile var openVpnReconnect: () -> Boolean = { true }
    /** Also reported by Core, shortly after a start that ended without CONNECTED (null: nothing). */
    @Volatile var openVpnFailedStartEvent: String? = null
    /** With it: the cause Core gives only while that start is being stopped, which its answer does not name. */
    @Volatile var openVpnFailedStartRefusal: String? = null
    /** Holds the next OpenVPN start once Core opened its socket, before its CONNECTED. */
    @Volatile var openVpnStartGate: Gate? = null
    /** Runs once in the next OpenVPN start, before Core opens its socket. */
    @Volatile var beforeOpenVpnSocket: (() -> Unit)? = null
    /** Runs once as the bridge confirms a CONNECTED, before the engine answers: the session can be lost by then. */
    @Volatile var beforeOpenVpnProof: (() -> Unit)? = null
    /** False: Core no longer answers for its session, whose failure has not been reported yet. */
    @Volatile var openVpnCoreConnected = true
    /** OpenVpnService calls: "start(reconnecting=…)" and "stop" (the TUN hold release). */
    val openVpnService: MutableList<String> = Collections.synchronizedList(mutableListOf())
    /** Runs once at the next OpenVpnService.update, on its thread: a recovery announces itself there, before its job starts. */
    @Volatile var onOpenVpnServiceUpdate: (() -> Unit)? = null
    /** False: OpenVpnService holds no copy of the interface for a recovery, as after a duplicate that failed at establish(). */
    @Volatile var openVpnHoldsInterface = true
    /** The identity the next renewal's activation stores. */
    @Volatile var openVpnRenewedIdentity = RENEWED_OPENVPN_IDENTITY
    /** The stored certificate as certificateStatus reports it: "valid", "expiring", "expired" or "missing". */
    @Volatile var openVpnCertificate = "valid"
    /** The server refused it: as the controller, it is no longer usable until a renewal replaces it. */
    @Volatile var openVpnCertificateRefused = false
    /** A renewal CSR is stored and not yet activated, as after getOrCreateCsr(renewal = true). */
    @Volatile var openVpnRenewalPending = false
    /** Fingerprint of the active OpenVPN identity; a renewed activation replaces it. */
    @Volatile var openVpnIdentity = WireGuardController.IDENTITY
    @Volatile var openVpnCsrRequests = 0
    /** Times the OpenVPN keys were removed (clearIdentity). */
    @Volatile var openVpnIdentityClears = 0
    /** False makes Core end a start from an activation without CONNECTED. */
    @Volatile var openVpnConnect: () -> Boolean = { true }
    /** The identity the next activation stores before Core starts, once. Null: it stores the same one again. */
    @Volatile var openVpnActivated: String? = null
    /** Renewal requests the bridge sent: "url authorization". */
    val renewalRequests: MutableList<String> = Collections.synchronizedList(mutableListOf())
    /** The CSR each of those requests presented. */
    val renewalCsrs: MutableList<String> = Collections.synchronizedList(mutableListOf())
    /** The server's answer to a renewal (status, body); may throw what the transport would. */
    @Volatile var renewalResponse: (deviceId: String) -> Pair<Int, String> = { renewedActivation(it) }
    /** The Retry-After header of that answer, as the API sends it with a 429. */
    @Volatile var renewalRetryAfter: String? = null
    /** Keeps a renewal request unanswered, as a slow server would, while it stays current. */
    @Volatile var renewalHold = false
    /** Session-renewal requests the bridge sent: "path authorization [request_id]", "path guest_credential" for a guest. */
    val sessionRequests: MutableList<String> = Collections.synchronizedList(mutableListOf())
    /** Whether each of them was bound to a physical network. */
    val sessionPhysical: MutableList<Boolean> = Collections.synchronizedList(mutableListOf())
    /** The API's answer to a session request (its path); may throw what the transport would. */
    @Volatile var sessionResponse: (path: String) -> SessionRenewalContract.Response = ::defaultSessionResponse
    /** Keeps a session request unanswered, as a slow server would, while it stays current. */
    @Volatile var sessionHold = false

    const val RENEWED_ACCESS = "renewed-access-token"
    const val RENEWED_REFRESH = "fr1.renewed-refresh-token"

    /** A 200 of upgrade or refresh as the API returns it: a one-hour access, a one-year grant. */
    fun sessionPair(access: String = RENEWED_ACCESS, refresh: String = RENEWED_REFRESH,
        accessExpiry: Instant = Instant.now().plusSeconds(3_600)): SessionRenewalContract.Response {
        fun utc(at: Instant) = at.truncatedTo(ChronoUnit.SECONDS).toString()
        return SessionRenewalContract.Response(200, "no-store", null, ("""{"access_token":"$access",""" +
            """"expires_at":"${utc(accessExpiry)}","refresh_token":"$refresh",""" +
            """"refresh_expires_at":"${utc(Instant.now().plus(365, ChronoUnit.DAYS))}"}""").toByteArray())
    }

    /** The 201 of a guest session opened again: a 30-day access, without a renewal grant. */
    fun guestSession(user: String = "account-1", access: String = RENEWED_ACCESS,
        accessExpiry: Instant = Instant.now().plus(30, ChronoUnit.DAYS)) = SessionRenewalContract.Response(201, "no-store", null,
            ("""{"access_token":"$access","expires_at":"${accessExpiry.truncatedTo(ChronoUnit.SECONDS)}",""" +
                """"user_id":"$user","identity_kind":"guest"}""").toByteArray())

    /** An error as the API writes it. */
    fun sessionAnswer(status: Int, error: String = "", retryAfter: String? = null) =
        SessionRenewalContract.Response(status, "no-store", retryAfter, """{"error":"$error","message":"m"}""".toByteArray())

    private fun defaultSessionResponse(path: String) = if (path == "v1/auth/logout") sessionAnswer(204) else sessionPair()

    const val RENEWED_OPENVPN_IDENTITY = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
    private const val PEM = "-----BEGIN CERTIFICATE-----\\ntest\\n-----END CERTIFICATE-----"

    /** A 201 as the API returns it for an IPv4 device. */
    fun renewedActivation(deviceId: String, address: String = "10.9.0.2/32"): Pair<Int, String> = 201 to """{"device_id":"$deviceId",
        "protocol":"openvpn","address":"$address","dns":["10.9.0.1"],"endpoint":"203.0.113.10",
        "server_name":"paris-01.openvpn.test","remote_cert_tls_server":true,"ca_certificate_pem":"$PEM",
        "certificate_pem":"$PEM","certificate_serial":"0b","not_after":"2099-01-01T00:00:00Z",
        "ciphers":["AES-256-GCM"],"tls_crypt_v2_client_key":"client-key"}"""
    /** Waits for a tile lost by an update that SystemUI ended by binding it (SystemVpnResumeSentinel.tileBound). */
    @Volatile var tileBound = 0
    /** SystemVpnResumeSentinel.sync decisions, in order (true = armed). */
    val sentinel: MutableList<Boolean> = Collections.synchronizedList(mutableListOf())
    /** VPN host starts the bridge itself requested (a process-restart restore). */
    @Volatile var hostStarts = 0
    /** SharedVpnHost.start throws this code, as a refused foreground start would. */
    @Volatile var hostStartFailure: String? = null
    /** The service runs, but the worker that requested its start has not resumed yet. */
    @Volatile var hostStartGate: Gate? = null
    /** A tunnel worker is awaiting service readiness, before it can order the native engine to start. */
    @Volatile var serviceReadyGate: Gate? = null
    fun awaitServiceReady() { serviceReadyGate?.let { serviceReadyGate = null; it.hold() } }
    /** The host the bridge itself started runs (until stopIfNotPermanent or the process death). */
    @Volatile var hostRunning = false
    /** Stops of that host (SharedVpnHost.stopIfNotPermanent while it ran). */
    @Volatile var hostStops = 0
    /**
     * Model of ActivityManager (campaign 26/11, D2): the host record a dead process left, foreground,
     * without a process, keeps that process's last notification (this text) until it is stopped by
     * its component (releaseOrphanedHost) or a new host reuses it (start). Null: none.
     */
    @Volatile var orphanedHostNotification: String? = null
    /** SharedVpnHost.releaseOrphanedHost calls. */
    @Volatile var orphanReleases = 0
    /** How long the next host takes to come up, as on a busy main thread, and when the one asked for does (0: none asked). */
    @Volatile var hostDelayMillis = 0L
    @Volatile var hostReadyAt = 0L
    /** What the controller refuses before it asks for the VPN service: an identity, no local port, a Stealth engine. */
    @Volatile var wireGuardRefusal: String? = null
    /** SharedVpnHost.awaitRunning answers false this many more times for a running host (not in the foreground yet). */
    @Volatile var hostLateChecks = 0
    /** The host the bridge started has answered awaitRunning: in the foreground (late ones are not, at first). */
    @Volatile var hostInForeground = true
    /** Arming starts of the sentinel refused meanwhile, as Android refuses them to an idle uid. */
    @Volatile var sentinelRefusals = 0
    /** Holds the next OpenVpnController.hasUsableNetwork check, as a slow look at the networks would. */
    @Volatile var networkCheckGate: Gate? = null
    /** Runs once, after the next hasUsableNetwork check has read its answer (the network changing right after a look). */
    @Volatile var afterNetworkCheck: (() -> Unit)? = null
    /** Android's own starts a host received (onStartCommand), as SharedVpnHost.systemStartCount counts them. */
    val systemStarts = java.util.concurrent.atomic.AtomicLong()
    /** Runs once inside the next stop of the bridge's host, before the host goes (Android's start reaching it meanwhile). */
    @Volatile var duringHostStop: (() -> Unit)? = null
    /** Runs once after the next stop of the bridge's host has ended it (its onDestroy, onHostDestroyed). */
    @Volatile var afterHostStop: (() -> Unit)? = null
    /** Runs once inside the next orphan release, between ActivityManager's listing and the stop. */
    @Volatile var duringOrphanRelease: (() -> Unit)? = null
    /**
     * SharedVpnHost.systemFlags as on a device: with no host of the bridge's running, Android has no
     * service to answer (null, null); a running one answers [SharedVpnHost.flags] (false, false for a
     * host with no established VPN, whatever the settings).
     */
    @Volatile var flagsNeedAHost = false
    /** Runs inside the next SystemVpnResumeSentinel.sync made off the main thread; true: consumed. */
    @Volatile var onSentinelSync: (() -> Boolean)? = null
    /** Preparing a review token does not launch a card. */
    @Volatile var reviewPreparations = 0
    @Volatile var reviewTokenAvailable = true
    @Volatile var reviewLaunches = 0
    @Volatile var onReviewFlow: () -> Unit = {}
    @Volatile var reviewMarkerUnavailable = false
    /** Packages InstalledApps reports installed and launchable (split tunneling). */
    val installedApps: MutableSet<String> = Collections.synchronizedSet(linkedSetOf())
    /** Runs before each InstalledApps.isInstalled answers; it may throw, as PackageManager can. */
    @Volatile var onInstalledCheck: (() -> Unit)? = null
    /** The apps each WireGuard start was asked to exclude, in order. */
    val wireGuardExclusions: MutableList<List<String>> = Collections.synchronizedList(mutableListOf())
    /** The apps the bridge set OpenVpnService to exclude before each new OpenVPN connection, in order. */
    val openVpnExclusions: MutableList<List<String>> = Collections.synchronizedList(mutableListOf())
    /** Packages Android no longer knows when an OpenVPN interface is created: removed since InstalledApps listed them. */
    val appsGoneAtEstablish: MutableSet<String> = Collections.synchronizedSet(linkedSetOf())
    /** Reports a change of OpenVpnController.network to the bridge's network callback (set by the test). */
    @Volatile var networkReport: ((validated: Boolean) -> Unit)? = null

    /** True for the one access [rank] designates. */
    fun failsNow(rank: AtomicInteger): Boolean = rank.get() > 0 &&
        Throwable().stackTrace.any { failingCaller in it.className || failingCaller in it.methodName } &&
        rank.getAndUpdate { if (it > 0) it - 1 else 0 } == 1

    fun reset() {
        notifications.clear(); shownNotifications.clear(); locales.clear(); purges.clear()
        serviceRelocalizations = 0; relocalizeFailure = null
        WireGuardForegroundNotifier.resetShown()
        identityGate = null; identityFailure = null; resumeReadGate = null; publicKeyGate = null; readFailure = null
        patience = StoragePatience.none; openVpnRenewedIdentity = RENEWED_OPENVPN_IDENTITY
        purgeGate = null; readKeyMissing = false; readFailureOnce = null; storageFault = null; refusedWritesStay = false; writeFailure = null; deleteFailure = null; publicKeyFailure = null
        unreadableSlots.clear(); onUnreadable = {}
        failingRead.set(0); failingWrite.set(0); failingCaller = ""; openVpnStorageFailure = null
        corruptSlots.clear(); mainSystemFlagsGate = null; slotReadGate = null; slotWriteGate = null; openVpnRevocationMarker = null
        workerSystemFlagsGate = null; workerSystemFlagsReply = null; openVpnHoldsInterface = true
        android.os.SystemClock.advancedMillis = 0L; android.util.Log.infos.clear()
        wireGuardConnect = { true }; wireGuardConnectGate = null; networkMaybeCut = false; UpdateNotes.triedInVain = false
        wireGuardConnects = 0; wireGuardStops = 0; wireGuardUp = false
        wireGuardStopResult = true; errorNotificationFailure = null; connectedNotificationRefused = false
        interfaceOwner = null; interfaceOwners.clear()
        wireGuardRequests.clear(); wireGuardStealthPlans.clear(); wireGuardAutoDirectWins = false
        tunnelProbes = 0; wireGuardBaseline = null
        wireGuardStealthWinner = 0; stealthRestarts.clear(); stealthRestartCandidates.clear(); stealthRestartsExpire = false
        stealthReturnsToNode.clear(); stealthMoves.clear()
        stealthMoveExpires = false; stealthMoveFailure = null; stealthMoveRefusals = 0; stealthRestartKeepalives.clear(); stealthReturnExpires = false
        wireGuardStatistics = { TunnelStatistics() }
        wireGuardStopGate = null; tileProfileReadGate = null
        openVpnExpectedNetwork = null
        openVpnConnects = 0; openVpnReconnects = 0; openVpnStops = 0; openVpnNetworkLosses = 0
        openVpnStopResult = true; openVpnStopGate = null; duringOpenVpnStop = null
        onOpenVpnServiceUpdate = null
        openVpnReconnect = { true }; openVpnFailedStartEvent = null; openVpnFailedStartRefusal = null; openVpnStartGate = null; beforeOpenVpnSocket = null; openVpnService.clear()
        beforeOpenVpnProof = null; openVpnCoreConnected = true
        openVpnCertificate = "valid"; openVpnCertificateRefused = false; openVpnRenewalPending = false; openVpnIdentity = WireGuardController.IDENTITY
        openVpnCsrRequests = 0; openVpnConnect = { true }; openVpnActivated = null; openVpnIdentityClears = 0
        renewalRequests.clear(); renewalCsrs.clear(); renewalResponse = { renewedActivation(it) }; renewalHold = false
        renewalRetryAfter = null
        sessionRequests.clear(); sessionPhysical.clear(); sessionResponse = ::defaultSessionResponse; sessionHold = false
        sentinel.clear(); hostStarts = 0; hostStartFailure = null; hostStartGate = null; serviceReadyGate = null
        hostRunning = false; hostStops = 0; orphanedHostNotification = null; orphanReleases = 0
        hostDelayMillis = 0L; hostReadyAt = 0L; wireGuardRefusal = null
        hostLateChecks = 0; hostInForeground = true; sentinelRefusals = 0; tileBound = 0; networkCheckGate = null
        afterNetworkCheck = null; systemStarts.set(0); duringHostStop = null; afterHostStop = null; duringOrphanRelease = null
        flagsNeedAHost = false; onSentinelSync = null
        reviewPreparations = 0; reviewTokenAvailable = true
        reviewLaunches = 0; onReviewFlow = {}; reviewMarkerUnavailable = false
        installedApps.clear(); onInstalledCheck = null; wireGuardExclusions.clear(); openVpnExclusions.clear(); appsGoneAtEstablish.clear()
        networkReport = null
        BuildConfig.STEALTH_ENGINE_VERSION = "26.11.9"
        BuildConfig.USE_PATCHED_WIREGUARD_AAR = true
    }
}
