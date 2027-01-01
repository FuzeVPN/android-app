package com.fuzevpn.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.fuzevpn.android.openvpn.OpenVpnRenewalContract
import com.wireguard.android.backend.Backend
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import com.wireguard.config.Peer
import com.wireguard.crypto.Key
import com.wireguard.crypto.KeyPair
import com.fuzevpn.android.stealth.JniStealthEngine
import com.fuzevpn.android.stealth.StealthCandidate
import com.fuzevpn.android.stealth.StealthEngine
import java.io.ByteArrayInputStream
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HttpsURLConnection

/**
 * Remote configuration passed by Flutter only for the duration of a connect. [endpoint] stays the
 * node's real endpoint whatever the [transport]: only the configuration given to wireguard-go
 * points at the stealth engine's local entry.
 */
internal data class WireGuardRequest(
    val accountId: String,
    val deviceId: String,
    val locationId: String,
    val locationName: String,
    val address: String,
    val dns: List<String>,
    val serverPublicKey: String,
    val endpoint: String,
    val allowedIps: List<String>,
    val network: TunnelNetworkSpec = TunnelNetworkSpec.ipv4(address, allowedIps),
    val transport: WireGuardTransport = WireGuardTransport.DIRECT,
    val amnezia: AmneziaParameters? = null,
) {
    init {
        require(TunnelNetworkSpec.numericAddress(address.substringBefore('/')).address.size == 4)
        require(network.addresses.first() == TunnelNetworkSpec.ipv4(address, listOf("0.0.0.0/0")).addresses.first())
        require(allowedIps == network.allowedIps)
        require(dns.isNotEmpty() && dns.size <= 8 && dns.all { TunnelNetworkSpec.numericAddress(it).address.size == 4 })
        if (amnezia == null) {
            require(endpoint.endsWith(":51820") && TunnelNetworkSpec.numericAddress(endpoint.removeSuffix(":51820")).address.size == 4)
        } else {
            amnezia.validate(this)
        }
    }

    override fun toString() = "WireGuardRequest(amnezia=${amnezia != null}, redacted=true)"
}

/**
 * Thin adapter over WireGuard's official Android tunnel library. It owns no
 * credentials itself. The two protocols have distinct encrypted identities in
 * [SecureKeystoreStore], loaded only on demand for the requested account.
 */
internal class WireGuardController(
    context: Context,
    private val secureStore: SecureKeystoreStore,
    private val onUnexpectedTunnelDown: () -> Unit,
    backendFactory: (() -> Backend)? = null,
    private val timeouts: Timeouts = Timeouts(),
    stealthEngineFactory: (() -> StealthEngine)? = null,
    peerEndpointsFactory: ((Backend) -> PeerEndpoints)? = null,
    private val listenPorts: ListenPorts = ListenPorts(),
    private val now: () -> Instant = Instant::now,
    private val tunnelProbe: ((TunnelNetworkSpec, Long) -> Unit)? = null,
) {
    /** Upper bound of each call on the engine worker; tests may shorten them. */
    internal data class Timeouts(
        val connectMillis: Long = CONNECT_TIMEOUT_MS,
        val stopMillis: Long = STOP_TIMEOUT_MS,
        val statisticsMillis: Long = STATISTICS_TIMEOUT_MS,
        val identityMillis: Long = IDENTITY_TIMEOUT_MS,
        /** The handshake wait of a direct connection, and of Automatique without stealth entries. */
        val handshakeMillis: Long = HANDSHAKE_TIMEOUT_MS,
        /**
         * Each window of a connection that may use the stealth engine: Automatique's direct try, then
         * each candidate. wireguard-go sends an initiation as it opens ([PeerEndpoints.replace]), then
         * one every 5 to 5.3 s. Only the first candidate after a direct try waits for the next one.
         */
        val stealthWindowMillis: Long = STEALTH_WINDOW_MS,
        /** What such a connection allows beside its windows: the start, the engine's included, and the final stop. */
        val stealthStartMillis: Long = STEALTH_START_MS,
        /** A change of outbound of the connected tunnel's engine (its recovery). */
        val stealthSwitchMillis: Long = STEALTH_SWITCH_TIMEOUT_MS,
    )

    private val appContext = context.applicationContext
    // GoBackend loads libwg-go, whose Go runtime probes the CPU immediately.
    // Keep idle/startup/OpenVPN paths independent of that native engine. The
    // first UP operation evaluates this thread-safe lazy value on our worker.
    private val backend: Backend by lazy { backendFactory?.invoke() ?: GoBackend(appContext) }
    // The stealth engine's symbols live in libwg-go: it is used only once [backend] has loaded it.
    private val stealthEngine: StealthEngine by lazy {
        stealthEngineFactory?.invoke() ?: JniStealthEngine(BuildConfig.STEALTH_ENGINE_VERSION)
    }
    private val peerEndpoints: PeerEndpoints by lazy {
        peerEndpointsFactory?.invoke(backend) ?: GoBackendPeerEndpoints(backend)
    }
    private val backendExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "fuzevpn-wireguard").apply { isDaemon = true }.also { worker = it }
    }
    @Volatile private var worker: Thread? = null

    // DNS and socket I/O may ignore interrupts. They never run on the tunnel worker.
    private val probeExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "fuzevpn-tunnel-check").apply { isDaemon = true }
    }
    private var probeTask: Future<*>? = null
    @Volatile
    private var activeTunnel: ManagedTunnel? = null

    /**
     * The stealth engine's instance and the tunnel it serves. Engine worker only: set as soon as a
     * start returns its handle, so that no instance is ever left without a stop; cleared by that stop.
     */
    @Volatile
    private var stealthSession: StealthSession? = null

    // Read and advanced on the same worker as the peer statistics, even if a switch caller timed out.
    private var outboundGeneration = 0L

    /** Whether the last connect tried the stealth engine (its handshake timeout is then stealth's). */
    @Volatile
    private var stealthAttempted = false

    /**
     * What the first handshake of [activeTunnel] proved. Written on the engine worker only:
     * published once that handshake is seen, dropped when DOWN is confirmed.
     */
    @Volatile
    private var provenConnection: ProvenConnection? = null

    @Volatile
    private var stopping = false

    /** A start or stop that did not confirm DOWN may still own the Go backend/TUN. */
    @Volatile
    private var operationUncertain = false

    /** The call now executing on the engine worker, if any. */
    @Volatile
    private var runningCall: WorkerCall? = null

    private fun identitySlot(accountId: String, amnezia: Boolean): SecureStorageSlot =
        if (amnezia) SecureStorageKeyPolicy.amneziaPrivateKey(accountId)
        else SecureStorageKeyPolicy.wireGuardPrivateKey(accountId)

    /** Bounded, and refused at once behind an abandoned start or stop. */
    fun getOrCreatePublicKey(accountId: String, amnezia: Boolean = false): String =
        runBackend(timeouts.identityMillis, expiredCode = "wireguard_operation_pending") {
            val slot = identitySlot(accountId, amnezia)
            // An enrolled AWG key may be retired only by an explicit profile removal.
            val saved = secureStore.read(slot.scope, slot.key, removeCorrupt = !amnezia)
            val pair = if (saved == null) {
                KeyPair().also { secureStore.write(slot.scope, slot.key, it.privateKey.toBase64()) }
            } else {
                try {
                    KeyPair(Key.fromBase64(saved))
                } catch (error: Exception) {
                    if (!amnezia) secureStore.delete(slot.scope, slot.key)
                    throw VpnNativeException("wireguard_identity_invalid", error)
                }
            }
            pair.publicKey.toBase64()
        }

    /**
     * Fingerprint an already enrolled WireGuard identity without creating,
     * deleting, or repairing any local material.  System resume uses this to
     * reject a snapshot when its account key changed after it was armed.
     * A storage read on the caller thread: it never waits for the engine.
     */
    fun existingIdentityFingerprint(accountId: String, amnezia: Boolean = false): String {
        val slot = try {
            identitySlot(accountId, amnezia)
        } catch (error: Exception) {
            throw VpnNativeException("invalid_account_id", error)
        }
        val saved = try {
            secureStore.read(slot.scope, slot.key, removeCorrupt = false)
        } catch (error: Exception) {
            throw VpnNativeException("wireguard_identity_store_failed", error)
        } ?: throw VpnNativeException("wireguard_identity_unavailable")
        val publicKey = try {
            KeyPair(Key.fromBase64(saved)).publicKey.toBase64()
        } catch (error: Exception) {
            throw VpnNativeException("wireguard_identity_invalid", error)
        }
        return wireGuardIdentityFingerprint(publicKey)
    }

    /** Evidence from the key actually loaded into this proven tunnel; never waits for the engine. */
    fun currentConnectionIdentityFingerprint(accountId: String, amnezia: Boolean = false): String {
        val identity = provenConnection?.takeIf { it.amnezia == amnezia }?.identity
        if (isOperationUncertain() || !isConnected() || identity?.first != accountId) {
            throw VpnNativeException("wireguard_identity_unavailable")
        }
        return identity.second
    }

    /**
     * Brings WireGuard up and returns only after a fresh handshake is observed.
     * A merely established Android TUN interface is never reported as connected.
     * [excludedApplications] are installed packages kept out of the tunnel (split tunneling).
     *
     * [stealth]: the entries the request's transport may use. STEALTH requires them; AUTO without
     * them, and DIRECT, connect exactly as a direct connection. Through the stealth engine, the
     * tunnel is never torn down between two tries: only its peer's endpoint and the engine's
     * outbound change (furtif contract §2.4).
     * [stealthReady]: a direct tunnel that [moveToStealth] may later move to the stealth engine.
     * [awaitHost]: brings Android's VPN service up, on the worker, just before the backend that needs it.
     */
    fun connect(
        request: WireGuardRequest,
        excludedApplications: List<String> = emptyList(),
        isCurrent: () -> Boolean = { true },
        requireExistingIdentity: Boolean = false,
        timing: NativeConnectionTiming.TraceContext? = null,
        stealth: StealthPlan? = null,
        stealthReady: Boolean = false,
        awaitHost: () -> Unit = {},
    ): Boolean {
        if (request.amnezia != null && (stealth != null || request.transport != WireGuardTransport.DIRECT)) {
            throw VpnNativeException("wireguard_configuration_invalid")
        }
        val plan = stealth?.takeIf { request.transport != WireGuardTransport.DIRECT && it.candidates.isNotEmpty() }
        if (request.transport == WireGuardTransport.STEALTH && plan == null) {
            throw VpnNativeException(STEALTH_ENTRIES_UNAVAILABLE)
        }
        val attempt = plan?.let { StealthAttempt(it, request.transport == WireGuardTransport.AUTO, timeouts) }
        return runBackend(attempt?.boundMillis ?: timeouts.connectMillis, ownsTunnel = true) {
            connectOnWorker(request, excludedApplications, isCurrent, requireExistingIdentity, timing, attempt, stealthReady,
                awaitHost)
        }
    }

    private fun connectOnWorker(
        request: WireGuardRequest,
        excludedApplications: List<String>,
        isCurrent: () -> Boolean,
        requireExistingIdentity: Boolean,
        timing: NativeConnectionTiming.TraceContext?,
        attempt: StealthAttempt?,
        stealthReady: Boolean,
        awaitHost: () -> Unit,
    ): Boolean {
        val entered = System.nanoTime()
        if (!isCurrent()) throw VpnNativeException("session_operation_cancelled")
        if (operationUncertain) throw VpnNativeException("wireguard_operation_pending")
        // Refuse before touching the active tunnel's proof.
        activeTunnel?.let {
            throw VpnNativeException("tunnel_already_active")
        }
        provenConnection = null
        stealthAttempted = false
        outboundGeneration = 0L
        val privateKey = NativeConnectionTiming.span(timing, "wireguard_identity_config") {
            // AWG enrolment has already supplied the corresponding public key to the API.
            // A missing identity must never be replaced silently when starting or resuming.
            val amnezia = request.amnezia != null
            privateKeyFor(request.accountId, requireExistingIdentity || amnezia, amnezia)
        }
        // Xray accepts on its local entry the datagrams of 127.0.0.1:<ListenPort> only: fixed as
        // soon as a stealth try is possible, the direct one of Automatique included. Without a free
        // one (another app may hold the whole range), Stealth cannot start, and Automatique connects
        // directly, as without entries: its direct try needs no fixed port (audit 9/12, B13).
        val listenPort = if (attempt != null || stealthReady) listenPorts.pick() else null
        if (attempt != null && listenPort == null && !attempt.directFirst) {
            throw VpnNativeException(StealthEngine.UNAVAILABLE)
        }
        val directConfiguration = NativeConnectionTiming.span(timing, "wireguard_identity_config") {
            buildConfiguration(request, privateKey, excludedApplications, listenPort = listenPort)
        }
        val peerKey = try {
            Key.fromBase64(request.serverPublicKey)
        } catch (error: Exception) {
            throw VpnNativeException("wireguard_configuration_invalid", error)
        }
        val identityFingerprint = wireGuardIdentityFingerprint(KeyPair(Key.fromBase64(privateKey)).publicKey.toBase64())
        val tunnel = ManagedTunnel(TUNNEL_NAME, onDown = ::tunnelDown) {
            if (!stopping && isCurrent()) onUnexpectedTunnelDown()
        }
        tunnel.listenPort = listenPort
        fun throughEngine(session: StealthSession) = buildConfiguration(request, privateKey, excludedApplications,
            listenPort = listenPort, endpoint = session.localEndpoint, keepalive = session.keepalive)
        // STEALTH starts the engine before the tunnel; AUTO only when its direct window ends.
        val configuration = if (attempt != null && !attempt.directFirst) {
            stealthAttempted = true
            val session = startStealth(tunnel, attempt, listenPort!!, request.endpoint, isCurrent)
            try {
                throughEngine(session)
            } catch (error: Exception) {
                stopStealth(tunnel)
                throw error
            }.also { session.carriesTunnel = true }
        } else directConfiguration
        try {
            // Not before: the service stays after a failure, and every refusal above must leave none.
            if (isCurrent()) awaitHost()
            NativeConnectionTiming.span(timing, "wireguard_native_start") {
                val amnezia = request.amnezia
                if (amnezia == null) activateBackend(tunnel, configuration, isCurrent)
                else activateAmnezia(tunnel, configuration, amnezia, isCurrent)
            }
            activeTunnel = tunnel
        } catch (error: Exception) {
            // GoBackend may have allocated its VpnService before surfacing a
            // failure. Confirm a DOWN transition before reporting the start
            // failure; otherwise retain the marker for a later explicit stop.
            val stopped = try {
                backend.setState(tunnel, Tunnel.State.DOWN, null)
                backend.getState(tunnel) == Tunnel.State.DOWN
            } catch (_: Exception) {
                false
            } finally {
                // Whether DOWN was confirmed or not: the engine carries nothing from here.
                stopStealth(tunnel)
            }
            activeTunnel = if (stopped) null else tunnel
            operationUncertain = !stopped
            throw error
        }

        val activation = try {
            NativeConnectionTiming.span(timing, "wireguard_handshake_wait") {
                if (attempt == null || listenPort == null) {
                    // Both direct protocols need a handshake from the configured peer. If AUTO
                    // could not reserve a port, keep the direct wait within the worker's bound.
                    val left = attempt?.let {
                        it.handshakeBudgetMillis - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - entered)
                    }
                    waitForHandshake(tunnel, peerKey, isCurrent, minOf(timeouts.handshakeMillis, left ?: Long.MAX_VALUE))
                } else {
                    awaitStealthHandshake(tunnel, peerKey, request, attempt, listenPort, isCurrent,
                        entered + TimeUnit.MILLISECONDS.toNanos(attempt.handshakeBudgetMillis)) { session ->
                        throughEngine(session).peers.single()
                    }
                }
            }
        } catch (error: Exception) {
            safeStop(tunnel)
            throw error
        }
        return if (activation == null || !isCurrent()) {
            safeStop(tunnel)
            false
        } else {
            provenConnection = ProvenConnection(peerKey, activation, request.accountId to identityFingerprint,
                amnezia = request.amnezia != null, network = request.network)
            operationUncertain = false
            true
        }
    }

    /**
     * AUTO: the direct window, then, without a handshake and with a physical network present, the
     * stealth engine in the same tunnel. STEALTH: the candidates in turn. Each candidate has its
     * window; the next one replaces the engine's outbound, and the peer, whose handshake starts over
     * at once ([peerThroughEngine]).
     *
     * That forgets a handshake already there, and a window ends up to one poll after its last
     * reading: the statistics are read once more before each change of path, so that it is credited
     * to the path that obtained it. From the node to the engine the peer only moves: wireguard-go
     * still accepts the reply to its last direct initiation, until the next one (REKEY_TIMEOUT).
     *
     * Once the peer points at the engine, a handshake proves the current candidate only if the
     * engine delivered datagrams to WireGuard since its last start or switch (it counts each one
     * before WireGuard can read it). Without any, in Automatique and before the first switch, the
     * node answered directly: the peer goes back to the node, the engine stops and the connection
     * is direct. Anywhere else, the handshake proves nothing: the window goes on.
     */
    private fun awaitStealthHandshake(
        tunnel: ManagedTunnel,
        peerKey: Key,
        request: WireGuardRequest,
        attempt: StealthAttempt,
        listenPort: Int,
        isCurrent: () -> Boolean,
        deadline: Long,
        peerThroughEngine: (StealthSession) -> Peer,
    ): TunnelStatistics? {
        fun window(): Long = minOf(timeouts.stealthWindowMillis,
            TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())).coerceAtLeast(0L)

        if (attempt.directFirst) {
            val directStart = System.nanoTime()
            waitForHandshake(tunnel, peerKey, isCurrent, window())?.let { return it }
            if (!isCurrent() || !attempt.plan.networkPresent()) return null
            // The node's late reply: a direct connection, the engine never started.
            latestHandshake(tunnel, peerKey)?.let { return it }
            stealthAttempted = true
            val session = try {
                startStealth(tunnel, attempt, listenPort, request.endpoint, isCurrent)
            } catch (error: VpnNativeException) {
                if (error.code != STEALTH_ENTRIES_UNAVAILABLE) throw error
                // The entries expired during the direct try. Keep that same direct tunnel for the
                // remainder of its normal handshake wait, within this attempt's overall deadline.
                stealthAttempted = false
                val checkedAt = System.nanoTime()
                val remaining = minOf(timeouts.handshakeMillis - TimeUnit.NANOSECONDS.toMillis(checkedAt - directStart),
                    TimeUnit.NANOSECONDS.toMillis(deadline - checkedAt))
                return waitForHandshake(tunnel, peerKey, isCurrent, remaining.coerceAtLeast(0L))
            }
            // Still direct while the peer points at the node: the engine carried nothing, no
            // candidate is retained. A failure here stops the engine with the tunnel (safeStop).
            latestHandshake(tunnel, peerKey)?.let { direct ->
                stopStealth(tunnel)
                stealthAttempted = false
                return direct
            }
            // The entries' keepalive from here on, as a stealth tunnel starts with it.
            peerEndpoints.update(tunnel, session.localEndpoint, attempt.plan.entries.persistentKeepalive)
            session.carriesTunnel = true
        }
        val session = stealthSession?.takeIf { it.tunnel === tunnel } ?: return null
        // The node may still answer directly until the engine's first switch.
        var directInFlight = attempt.directFirst

        /** One reading: the statistics of a handshake whose path is proven, or null. */
        fun proven(): TunnelStatistics? {
            val handshake = latestHandshake(tunnel, peerKey) ?: return null
            if (stealthEngine.downlinkPackets(session.handle) > 0L) return handshake
            if (!directInFlight) return null
            peerEndpoints.update(tunnel, request.endpoint, DIRECT_KEEPALIVE_SECONDS)
            stopStealth(tunnel)
            stealthAttempted = false
            return handshake
        }

        while (true) {
            poll(isCurrent, window(), ::proven)?.let { return it }
            // Checked between two candidates: a newer command or a session end stops the round.
            if (!isCurrent() || window() <= 0L) return null
            // A candidate the engine refuses as configured is passed over without a window; the
            // engine then keeps the outbound it had, so [StealthSession.index] still names it.
            var next = session.index + 1
            while (true) {
                // The last one has no next window: whatever it obtained is read here.
                if (next >= attempt.candidates.size) return proven()
                // A late reply proves the candidate that carries the tunnel now.
                proven()?.let { return it }
                val code = switchStealth(session.handle, attempt.candidates[next], attempt.plan.entries.validUntil)
                if (code == 0) {
                    session.moveTo(next)
                    directInFlight = false
                    peerEndpoints.replace(tunnel, peerThroughEngine(session))
                    break
                }
                if (code != StealthEngine.CONFIG_INVALID) throw VpnNativeException(StealthEngine.UNAVAILABLE)
                next++
            }
        }
    }

    /**
     * Starts the engine's only instance for [tunnel], its first usable candidate as outbound.
     * Engine worker only. The instance is recorded as soon as its handle is known, and stopped
     * here if anything after fails.
     */
    private fun startStealth(
        tunnel: ManagedTunnel,
        attempt: StealthAttempt,
        listenPort: Int,
        destination: String,
        isCurrent: () -> Boolean,
    ): StealthSession {
        // Loads libwg-go, where the engine's symbols live.
        backend
        if (!isCurrent()) throw VpnNativeException("session_operation_cancelled")
        stopStealth()
        stealthEngine.stopAll()
        val candidates = attempt.candidates
        var index = 0
        while (true) {
            val config = StealthEngine.startConfig(listenPort, destination, candidates[index])
            requireUnexpiredEntries(attempt.plan.entries.validUntil)
            val handle = stealthEngine.start(config)
            when {
                handle >= 0 -> {
                    val session = StealthSession(tunnel, handle, candidates, index,
                        attempt.plan.entries.persistentKeepalive)
                    stealthSession = session
                    try {
                        val port = stealthEngine.localPort(handle)
                        if (port !in 1..MAX_PORT) throw VpnNativeException(StealthEngine.UNAVAILABLE)
                        session.localPort = port
                    } catch (error: Exception) {
                        stopStealth(tunnel)
                        throw error
                    }
                    return session
                }
                handle == StealthEngine.CONFIG_INVALID && index + 1 < candidates.size -> index++
                else -> throw VpnNativeException(StealthEngine.UNAVAILABLE)
            }
        }
    }

    // Admission on the bridge precedes the worker queue and possibly several handshake windows.
    // Recheck on the worker at each opening, including retries, without ending a proven tunnel.
    private fun requireUnexpiredEntries(validUntil: Instant) {
        if (!now().isBefore(validUntil)) throw VpnNativeException(STEALTH_ENTRIES_UNAVAILABLE)
    }

    private fun switchStealth(handle: Int, candidate: StealthCandidate, validUntil: Instant): Int {
        val config = candidate.serverConfig()
        requireUnexpiredEntries(validUntil)
        return stealthEngine.switch(handle, config)
    }

    /**
     * Stops the engine's instance: [tunnel]'s only, or any when null. Engine worker only, never
     * under this controller's monitor (a bounded JNI call), and it never throws.
     */
    private fun stopStealth(tunnel: ManagedTunnel? = null) {
        val session = stealthSession ?: return
        if (tunnel != null && session.tunnel !== tunnel) return
        stealthSession = null
        try {
            stealthEngine.stop(session.handle)
        } catch (_: Exception) {
            // The engine's stop is bounded and idempotent; the next start's stopAll is the net.
        }
    }

    /** DOWN reported by the backend, on whatever thread: the engine stops on the worker. */
    private fun tunnelDown(tunnel: ManagedTunnel) = postToWorker { stopStealth(tunnel) }

    private fun postToWorker(block: () -> Unit) {
        try {
            backendExecutor.execute {
                try {
                    block()
                } catch (_: Exception) {
                    // A stop never fails a later call.
                } catch (_: LinkageError) {
                    // Nor does an engine this process cannot link: no instance of it runs.
                }
            }
        } catch (_: RejectedExecutionException) {
            // Closed: close() stopped the engine already.
        }
    }

    /** Whether the last connect tried the stealth engine (the code of its timeout depends on it). */
    fun stealthAttempted(): Boolean = stealthAttempted

    /** The candidate the active tunnel goes through, or null when it reaches its node directly. */
    fun stealthCandidate(): StealthCandidate? =
        stealthSession?.takeIf { it.carriesTunnel && it.tunnel === activeTunnel }?.candidate

    /** The list currently carrying the tunnel, used to distinguish a new round from its next candidate. */
    fun stealthCandidates(): List<StealthCandidate>? =
        stealthSession?.takeIf { it.carriesTunnel && it.tunnel === activeTunnel }?.candidates

    /**
     * Replaces the connected tunnel's stealth outbound: the first candidate again (the node's
     * entry, whatever carried the tunnel: the relay stays the last resort; the same outbound
     * restarted when it is the first already), or the [next] one in the order, back to the first
     * after the last. Never touches the tunnel; null when it does not go through the engine, or
     * the engine refused. Bounded; it never owns the TUN.
     *
     * [candidates]: those the stored entries offer now, in the contract's order, as the bridge
     * read them again for this action (a renewal imported since the connection, their end, the
     * physical network's IPv6 route). A list other than the session's replaces it from its first
     * candidate, once the engine took one of them; an empty one calls nothing. At [validUntil] the
     * worker refuses any further opening with stealth_entries_unavailable, keeping the tunnel.
     *
     * [keepalive]: the persistent keepalive of those entries (stealth-api.md: applied to the stealth
     * profile). Once the engine took a candidate, the peer gets it when it differs from the one in
     * effect, whether the candidates changed or not; a failed update throws, the keepalive in effect
     * unchanged, so the next restart tries again.
     */
    fun restartStealthOutbound(next: Boolean, candidates: List<StealthCandidate>, keepalive: Int,
                               validUntil: Instant, completed: (Boolean) -> Unit = {}): StealthCandidate? {
        if (candidates.isEmpty()) return null
        return runBackend(timeouts.stealthSwitchMillis) {
            // JNI may finish after the caller times out. Report the actual outcome on the worker,
            // including a successful switch followed by a failed keepalive update.
            val before = outboundGeneration
            try {
                val tunnel = activeTunnel
                val session = stealthSession
                if (tunnel == null || session == null || session.tunnel !== tunnel || !session.carriesTunnel ||
                    operationUncertain || provenConnection?.identity == null) return@runBackend null
                // The session's index names a candidate of its own list only.
                val renewed = candidates != session.candidates
                val count = candidates.size
                var index = if (next && !renewed) (session.index + 1) % count else 0
                repeat(count) {
                    when (switchStealth(session.handle, candidates[index], validUntil)) {
                        0 -> {
                            session.moveTo(index, candidates)
                            // The switch has already taken effect even if updating the keepalive fails.
                            outboundGeneration++
                            if (keepalive != session.keepalive) {
                                peerEndpoints.update(tunnel, session.localEndpoint, keepalive)
                                session.keepalive = keepalive
                            }
                            return@runBackend session.candidate
                        }
                        StealthEngine.CONFIG_INVALID -> index = (index + 1) % count
                        // The engine kept the outbound it had: the session still names it.
                        else -> return@runBackend null
                    }
                }
                null
            } finally {
                completed(outboundGeneration != before)
            }
        }
    }

    /**
     * Automatique, once its connected tunnel gets no answer from its node: the stealth engine starts on
     * the first candidate of [plan], then the tunnel's peer points at it. The tunnel, its interface and
     * its kill switch stay. True when the tunnel goes through the engine, also from an earlier call that
     * expired; false when it cannot: no port fixed at its start ([connect]'s stealthReady), or
     * AmneziaWG. A failure throws, the peer still at its node and no engine left. Bounded; it never
     * owns the TUN. [endpoint]: the node's own.
     */
    fun moveToStealth(plan: StealthPlan, endpoint: String): Boolean = runBackend(timeouts.stealthSwitchMillis) {
        val tunnel = activeTunnel
        val proof = provenConnection
        if (tunnel == null || operationUncertain || proof?.identity == null || proof.amnezia) return@runBackend false
        if (stealthSession?.let { it.tunnel === tunnel && it.carriesTunnel } == true) return@runBackend true
        val listenPort = tunnel.listenPort
        if (listenPort == null || plan.candidates.isEmpty()) return@runBackend false
        val session = startStealth(tunnel, StealthAttempt(plan, directFirst = false, timeouts), listenPort, endpoint) {
            activeTunnel === tunnel
        }
        try {
            peerEndpoints.update(tunnel, session.localEndpoint, plan.entries.persistentKeepalive)
        } catch (error: Exception) {
            stopStealth(tunnel)
            throw error
        }
        session.carriesTunnel = true
        outboundGeneration++
        true
    }

    /**
     * Automatique, once no stored entry is usable any more, or none answered: the connected tunnel's
     * peer goes back to [endpoint] (its node, with the direct keepalive), then the engine stops, as a
     * connection of Automatique without entries is direct. The tunnel and its kill switch stay. True when the peer
     * points at the node and the engine is stopped; false when the tunnel does not go through the
     * engine. Bounded; it never owns the TUN. A failed update throws, the engine still in place. An
     * expiry throws as well, though the worker may still complete the return: false afterwards, as
     * for any tunnel already back at its node, and [stealthCandidate] null.
     */
    fun returnStealthTunnelToNode(endpoint: String): Boolean = runBackend(timeouts.stealthSwitchMillis) {
        val tunnel = activeTunnel
        val session = stealthSession
        if (tunnel == null || session == null || session.tunnel !== tunnel || !session.carriesTunnel ||
            operationUncertain || provenConnection?.identity == null) return@runBackend false
        peerEndpoints.update(tunnel, endpoint, DIRECT_KEEPALIVE_SECONDS)
        outboundGeneration++
        stopStealth(tunnel)
        true
    }

    /** Does not start a second tunnel when the existing backend cannot stop. */
    fun disconnect(timing: NativeConnectionTiming.TraceContext? = null): Boolean {
        val tunnel = activeTunnel ?: return !isOperationUncertain()
        return try {
            NativeConnectionTiming.span(timing, "wireguard_stop_worker") { runBackend(timeouts.stopMillis, ownsTunnel = true) {
                withdrawIdentityProof()
                stopping = true
                try {
                    backend.setState(tunnel, Tunnel.State.DOWN, null)
                    val stopped = backend.getState(tunnel) == Tunnel.State.DOWN
                    if (stopped) {
                        releaseTunnel()
                    } else {
                        // Never permit a different VPN to start unless the
                        // GoBackend has positively confirmed TUN teardown.
                        operationUncertain = true
                    }
                    stopped
                } finally {
                    stopping = false
                    // DOWN confirmed or not, outside releaseTunnel's monitor.
                    stopStealth()
                }
            } }
        } catch (_: Exception) {
            // Refused, expired or failed: unconfirmed unless released since.
            markStopUnconfirmed(tunnel)
            false
        }
    }

    fun isConnected(): Boolean = activeTunnel?.let { backend.getState(it) == Tunnel.State.UP } == true

    /** The successful activation read, scoped to the active instance/peer. */
    fun recoveryBaseline(): TunnelStatistics? = provenConnection?.activationStatistics.takeIf {
        activeTunnel != null && !isOperationUncertain()
    }

    /** A read never owns the TUN: its expiry leaves the tunnel's proof intact. */
    fun statistics(): TunnelStatistics {
        val tunnel = activeTunnel ?: return TunnelStatistics()
        val peerKey = provenConnection?.peerKey ?: return TunnelStatistics()
        return runBackend(timeouts.statisticsMillis) {
            val peer = backend.getStatistics(tunnel).peer(peerKey)
                ?: return@runBackend TunnelStatistics()
            TunnelStatistics(
                receivedBytes = peer.rxBytes().coerceAtLeast(0L),
                sentBytes = peer.txBytes().coerceAtLeast(0L),
                latestHandshakeMillis = peer.latestHandshakeEpochMillis().takeIf { it > 0L },
                outboundGeneration = outboundGeneration,
            )
        }
    }

    private fun requireIdleIdentity() {
        if (activeTunnel != null || isOperationUncertain()) {
            throw VpnNativeException("wireguard_identity_in_use")
        }
    }

    /** Read-only preflight for a server refusal, under the bridge's tunnel mutex. */
    fun requireIdleWireGuardIdentity(accountId: String, publicKey: String) {
        requireIdleIdentity()
        if (existingIdentityFingerprint(accountId) != wireGuardIdentityFingerprint(publicKey)) {
            throw VpnNativeException("session_operation_cancelled")
        }
    }

    fun clearAccountIdentity(accountId: String) {
        requireIdleIdentity()
        val scope = SecureKeystoreStore.accountScope(accountId)
        secureStore.deleteAtomically(scope, setOf(
            SecureStorageKeyPolicy.wireGuardPrivateKey(accountId).key,
            SecureStorageKeyPolicy.preparedProfile(accountId, amnezia = false).key,
            SecureStorageKeyPolicy.stealthEntries(accountId).key,
        ))
    }

    /** The engine stops on the worker, after the call it runs (interrupted) and before the worker ends. */
    fun close() {
        probeExecutor.shutdownNow()
        postToWorker { stopStealth() }
        backendExecutor.shutdown()
        worker?.interrupt()
    }

    private fun privateKeyFor(accountId: String, requireExistingIdentity: Boolean, amnezia: Boolean): String {
        val slot = identitySlot(accountId, amnezia)
        val saved = try {
            secureStore.read(slot.scope, slot.key, removeCorrupt = !requireExistingIdentity)
        } catch (error: Exception) {
            if (requireExistingIdentity) {
                throw VpnNativeException("wireguard_identity_store_failed", error)
            }
            throw error
        }
        if (saved != null) {
            if (requireExistingIdentity) {
                try {
                    KeyPair(Key.fromBase64(saved))
                } catch (error: Exception) {
                    throw VpnNativeException("wireguard_identity_invalid", error)
                }
            }
            return saved
        }
        if (requireExistingIdentity) throw VpnNativeException("wireguard_identity_unavailable")
        val pair = KeyPair()
        val privateKey = pair.privateKey.toBase64()
        secureStore.write(slot.scope, slot.key, privateKey)
        return privateKey
    }

    /**
     * [endpoint]: the node's own, or the stealth engine's local entry; [listenPort]: fixed when the
     * engine may carry the tunnel, which accepts that source only; [keepalive]: the entries' own
     * through the engine.
     */
    private fun buildConfiguration(
        request: WireGuardRequest,
        privateKey: String,
        excludedApplications: List<String>,
        listenPort: Int? = null,
        endpoint: String = request.endpoint,
        keepalive: Int = request.amnezia?.persistentKeepalive ?: DIRECT_KEEPALIVE_SECONDS,
    ): Config {
        fun clean(value: String, field: String): String {
            if (value.isBlank() || value.length > MAX_CONFIGURATION_FIELD || value.any { it == '\n' || it == '\r' || it == '\u0000' }) {
                throw VpnNativeException("wireguard_configuration_invalid", IllegalArgumentException(field))
            }
            return value.trim()
        }

        if (request.dns.isEmpty() || request.allowedIps.isEmpty() ||
            excludedApplications.size > SplitTunnelPolicy.MAX_APPS ||
            excludedApplications.any { !SplitTunnelPolicy.isPackageName(it) } ||
            listenPort?.let { it !in 1..MAX_PORT } == true || keepalive !in 1..MAX_PORT ||
            // Only the node's endpoint, or the engine's entry on the loopback.
            (endpoint != request.endpoint && !LOCAL_ENTRY.matches(endpoint))) {
            throw VpnNativeException("wireguard_configuration_invalid")
        }

        // Parse with the official WireGuard config implementation rather than
        // hand-assembling socket/routing configuration. Inputs are sanitized
        // first so no remote field can inject another wg-quick directive.
        val text = buildString {
            appendLine("[Interface]")
            append("PrivateKey = ").append(clean(privateKey, "private_key")).appendLine()
            append("Address = ").append(request.network.addresses.joinToString(", ")).appendLine()
            append("DNS = ").append(request.dns.joinToString(", ") { clean(it, "dns") }).appendLine()
            request.amnezia?.let { append("MTU = ").append(it.mtu).appendLine() }
            listenPort?.let { append("ListenPort = ").append(it).appendLine() }
            // GoBackend passes each one to VpnService.Builder.addDisallowedApplication.
            if (excludedApplications.isNotEmpty()) {
                append("ExcludedApplications = ").append(excludedApplications.joinToString(", ")).appendLine()
            }
            appendLine()
            appendLine("[Peer]")
            append("PublicKey = ").append(clean(request.serverPublicKey, "server_public_key")).appendLine()
            append("Endpoint = ").append(clean(endpoint, "endpoint")).appendLine()
            append("AllowedIPs = ").append(request.allowedIps.joinToString(", ") { clean(it, "allowed_ips") }).appendLine()
            append("PersistentKeepalive = ").append(keepalive).appendLine()
        }
        return try {
            ByteArrayInputStream(text.toByteArray(StandardCharsets.UTF_8)).use(Config::parse)
        } catch (error: Exception) {
            throw VpnNativeException("wireguard_configuration_invalid", error)
        }
    }

    private fun activateBackend(tunnel: ManagedTunnel, configuration: Config, isCurrent: () -> Boolean) {
        val initializedBackend = backend
        // The first library load can take time. A request cancelled during
        // initialization must never start its prepared tunnel.
        if (!isCurrent()) throw VpnNativeException("session_operation_cancelled")
        initializedBackend.setState(tunnel, Tunnel.State.UP, configuration)
    }

    /**
     * The Maven debug backend has no AmneziaWG entry point. Never send this
     * request through its ordinary WireGuard UP method on lookup or start failure.
     * API parameters belong to the engine only, outside the wg-quick configuration.
     */
    private fun activateAmnezia(
        tunnel: ManagedTunnel,
        configuration: Config,
        parameters: AmneziaParameters,
        isCurrent: () -> Boolean,
    ) {
        val initializedBackend = backend
        val state = try {
            val start = initializedBackend.javaClass.getMethod(
                "setAmneziaState", Tunnel::class.java, Config::class.java, String::class.java,
            )
            if (!isCurrent()) throw VpnNativeException("session_operation_cancelled")
            start.invoke(initializedBackend, tunnel, configuration, parameters.toUapi())
        } catch (_: ReflectiveOperationException) {
            // A backend exception may contain a private configuration. Never propagate it.
            throw VpnNativeException("wireguard_start_failed")
        }
        if (state != Tunnel.State.UP) throw VpnNativeException("wireguard_start_failed")
    }

    /**
     * Generate traffic through the proven path, once per call and never concurrently. The bridge
     * observes peer counters to detect an initial stall. An HTTP result is not connection proof.
     */
    @Synchronized
    fun probeTunnel() {
        val proof = provenConnection ?: return
        if (proof.identity == null || activeTunnel == null || isOperationUncertain() || probeTask?.isDone == false) return
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PROBE_TIMEOUT_MS)
        try {
            probeTask = probeExecutor.submit {
                if (proof !== provenConnection || isOperationUncertain() || System.nanoTime() >= deadline) return@submit
                // Optional health traffic cannot fail an established tunnel or expose endpoint details.
                try {
                    (tunnelProbe ?: ::checkTunnelNetwork)(proof.network, deadline)
                } catch (_: Exception) {
                    // The peer counters are authoritative even if the API is unreachable.
                }
            }
        } catch (_: RejectedExecutionException) {
            // The controller is closing.
        }
    }

    /** Bind DNS and HTTPS to the current VPN carrying this profile's addresses. */
    private fun checkTunnelNetwork(spec: TunnelNetworkSpec, deadline: Long) {
        val connectivity = appContext.getSystemService(ConnectivityManager::class.java) ?: return
        val expected = spec.addresses.map { TunnelNetworkSpec.numericAddress(it.substringBefore('/')) }
        fun currentVpn() = connectivity.activeNetwork?.takeIf { active ->
            connectivity.getNetworkCapabilities(active)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true &&
                connectivity.getLinkProperties(active)?.linkAddresses?.map { it.address }?.containsAll(expected) == true
        }
        // Android may publish the network and its link properties after native UP.
        while (!Thread.currentThread().isInterrupted && System.nanoTime() < deadline) {
            val vpn = currentVpn()
            if (vpn == null) {
                Thread.sleep(HANDSHAKE_POLL_MS)
                continue
            }
            val origin = OpenVpnRenewalContract.baseUrl(BuildConfig.DEBUG, BuildConfig.DEBUG_API_BASE_URL)
            val url = URL(URL(origin), "/healthz")
            val connection = vpn.openConnection(url, Proxy.NO_PROXY) as? HttpsURLConnection ?: return
            try {
                val left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                if (left <= 0L || Thread.currentThread().isInterrupted || vpn != currentVpn()) return
                val timeout = maxOf(1L, left / 2).toInt()
                connection.requestMethod = "GET"
                connection.allowUserInteraction = false
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.connectTimeout = timeout
                connection.readTimeout = timeout
                connection.setRequestProperty("Cache-Control", "no-store")
                connection.setRequestProperty("Connection", "close")
                connection.responseCode
                return
            } finally {
                connection.disconnect()
            }
        }
    }

    /** The statistics that show the peer's first handshake, or null when none was seen. */
    private fun waitForHandshake(tunnel: ManagedTunnel, peerKey: Key, isCurrent: () -> Boolean, millis: Long): TunnelStatistics? =
        poll(isCurrent, millis) { latestHandshake(tunnel, peerKey) }

    /**
     * The first non-null [reading] within [millis], polled, then read once more: an answer may come
     * during the last pause. Null once not current.
     */
    private fun poll(isCurrent: () -> Boolean, millis: Long, reading: () -> TunnelStatistics?): TunnelStatistics? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis)
        while (System.nanoTime() < deadline) {
            if (!isCurrent()) return null
            reading()?.let { return it }
            try {
                Thread.sleep(HANDSHAKE_POLL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        }
        return if (isCurrent()) reading() else null
    }

    /** One reading of the peer's statistics: those of its first handshake, or null before it. */
    private fun latestHandshake(tunnel: ManagedTunnel, peerKey: Key): TunnelStatistics? {
        val stats = backend.getStatistics(tunnel).peer(peerKey)
        val latestHandshake = stats?.latestHandshakeEpochMillis() ?: 0L
        // connect rejects an active/uncertain tunnel before activation, so
        // this new native instance cannot contain an earlier handshake.
        // Its statistics are scoped to this tunnel and the requested peer.
        // Any positive handshake proves this instance even if the local
        // wall clock moved or activation returned long after negotiation.
        if (latestHandshake <= 0L) return null
        return TunnelStatistics(
            receivedBytes = stats!!.rxBytes().coerceAtLeast(0L),
            sentBytes = stats.txBytes().coerceAtLeast(0L),
            latestHandshakeMillis = latestHandshake,
        )
    }

    /**
     * Cleans up a failed WireGuard start without losing the active marker.
     * `setState(DOWN)` alone is not evidence that the backend released the
     * Android TUN: preserve the marker and block later connects on failure.
     */
    private fun safeStop(tunnel: ManagedTunnel) {
        withdrawIdentityProof()
        stopping = true
        val stopped = try {
            backend.setState(tunnel, Tunnel.State.DOWN, null)
            backend.getState(tunnel) == Tunnel.State.DOWN
        } catch (_: Exception) {
            // The state machine will surface the original connect failure. Do
            // not log a configuration or key while attempting cleanup.
            false
        } finally {
            stopping = false
            stopStealth(tunnel)
        }
        if (stopped) {
            releaseTunnel()
        } else {
            activeTunnel = tunnel
            operationUncertain = true
        }
    }

    /** A stop begins: the tunnel proves no identity from here on, even if DOWN is never confirmed. */
    @Synchronized
    private fun withdrawIdentityProof() {
        probeTask?.cancel(true)
        probeTask = null
        provenConnection = provenConnection?.let {
            ProvenConnection(it.peerKey, it.activationStatistics, null, it.amnezia, it.network)
        }
    }

    /** Positive DOWN confirmation; atomic with [markStopUnconfirmed]. */
    private fun releaseTunnel() = synchronized(this) {
        activeTunnel = null
        provenConnection = null
        operationUncertain = false
    }

    private fun markStopUnconfirmed(tunnel: ManagedTunnel) = synchronized(this) {
        if (activeTunnel === tunnel) operationUncertain = true
    }

    /** An unconfirmed start or stop, or an abandoned one still on the worker. */
    private fun isOperationUncertain(): Boolean =
        operationUncertain || runningCall?.blocksWorker() == true

    /**
     * Runs [block] on the single engine worker for at most [timeoutMillis].
     * GoBackend's JNI calls ignore interruption, so an abandoned call may keep
     * the worker busy. Only a start or stop can own the TUN: while an expired
     * one runs, the instance is uncertain and new calls are refused at once
     * instead of queueing behind it. An expired read or key operation is only
     * slow: later calls wait for it within their own bound. A call that never
     * started is withdrawn and never runs.
     */
    private fun <T> runBackend(
        timeoutMillis: Long,
        ownsTunnel: Boolean = false,
        expiredCode: String? = null,
        block: () -> T,
    ): T {
        if (runningCall?.blocksWorker() == true) throw VpnNativeException("wireguard_operation_pending")
        val call = WorkerCall(ownsTunnel)
        val future = backendExecutor.submit<T> {
            if (!call.start()) throw CancellationException("wireguard_call_withdrawn")
            runningCall = call
            try {
                block()
            } finally {
                runningCall = null
                call.finish()
            }
        }
        return try {
            try {
                future.get(timeoutMillis, TimeUnit.MILLISECONDS)
            } catch (error: TimeoutException) {
                if (call.withdraw()) {
                    future.cancel(false)
                    throw VpnNativeException("wireguard_operation_pending", error)
                }
                // It finished exactly at the deadline: report its own outcome.
                if (!call.expire()) return future.get()
                future.cancel(true)
                throw if (expiredCode == null) error else VpnNativeException(expiredCode, error)
            }
        } catch (error: ExecutionException) {
            val cause = error.cause
            if (cause is Exception) throw cause
            throw VpnNativeException("wireguard_start_failed", cause)
        }
    }

    /** One worker call, shared by its caller and the worker thread. */
    private class WorkerCall(private val ownsTunnel: Boolean) {
        private val state = AtomicInteger(QUEUED)

        fun start() = state.compareAndSet(QUEUED, RUNNING)
        fun finish() = state.set(FINISHED)
        fun withdraw() = state.compareAndSet(QUEUED, WITHDRAWN)
        fun expire() = state.compareAndSet(RUNNING, EXPIRED)

        /** An abandoned start or stop may still own the TUN. */
        fun blocksWorker() = ownsTunnel && state.get() == EXPIRED

        private companion object {
            const val QUEUED = 0
            const val RUNNING = 1
            const val EXPIRED = 2
            const val FINISHED = 3
            const val WITHDRAWN = 4
        }
    }

    private class ProvenConnection(
        val peerKey: Key,
        val activationStatistics: TunnelStatistics,
        /** Account and key fingerprint; withdrawn as soon as a stop begins. */
        val identity: Pair<String, String>?,
        val amnezia: Boolean,
        val network: TunnelNetworkSpec,
    )

    private class ManagedTunnel(
        private val name: String,
        private val onDown: (ManagedTunnel) -> Unit,
        private val onUnexpectedDown: () -> Unit,
    ) : Tunnel {
        @Volatile
        private var state = Tunnel.State.DOWN

        /** WireGuard's own port, when the stealth engine may carry this tunnel. Engine worker only. */
        var listenPort: Int? = null

        override fun getName(): String = name

        override fun onStateChange(newState: Tunnel.State) {
            val wasUp = state == Tunnel.State.UP
            state = newState
            if (newState == Tunnel.State.DOWN) onDown(this)
            if (wasUp && newState == Tunnel.State.DOWN) onUnexpectedDown()
        }
    }

    /** The time a round of every candidate may take, the direct try included. */
    private class StealthAttempt(val plan: StealthPlan, val directFirst: Boolean, timeouts: Timeouts) {
        val candidates = plan.candidates
        val boundMillis = stealthBoundMillis(timeouts, candidates.size, directFirst)
        // The windows end by then, measured from the worker's start. Reserve time for a final stop.
        val handshakeBudgetMillis = boundMillis - timeouts.stealthStartMillis / 3
    }

    /**
     * The engine's instance for [tunnel]; worker only, except the volatile reads of [stealthCandidate].
     * Its candidates and the index of the one in place change together ([moveTo]): a reader on
     * another thread never sees the index of one list with the other list.
     */
    private class StealthSession(
        val tunnel: ManagedTunnel,
        val handle: Int,
        candidates: List<StealthCandidate>,
        index: Int,
        keepalive: Int,
    ) {
        private class Route(val candidates: List<StealthCandidate>, val index: Int)

        @Volatile private var route = Route(candidates, index)
        @Volatile var localPort = 0
        /**
         * The persistent keepalive of the entries the engine's outbound comes from: the one the peer
         * has once it points at the engine's local entry. Worker only.
         */
        @Volatile var keepalive = keepalive
        /** The tunnel's peer points at the engine's local entry. */
        @Volatile var carriesTunnel = false
        val candidates: List<StealthCandidate> get() = route.candidates
        val index: Int get() = route.index
        val candidate: StealthCandidate get() = route.let { it.candidates[it.index] }
        val localEndpoint: String get() = "127.0.0.1:$localPort"

        /** The engine's outbound is now [candidates]' [index]-th one. Worker only. */
        fun moveTo(index: Int, candidates: List<StealthCandidate> = route.candidates) {
            require(index in candidates.indices)
            route = Route(candidates, index)
        }
    }

    companion object {
        private const val TUNNEL_NAME = "fuzevpn"
        private const val MAX_CONFIGURATION_FIELD = 512
        private const val MAX_PORT = 65_535
        private const val DIRECT_KEEPALIVE_SECONDS = 25
        private const val STOP_TIMEOUT_MS = 10_000L
        private const val STATISTICS_TIMEOUT_MS = 2_000L
        private const val HANDSHAKE_TIMEOUT_MS = 8_000L
        private const val HANDSHAKE_POLL_MS = 100L
        private const val PROBE_TIMEOUT_MS = 5_000L
        private const val IDENTITY_TIMEOUT_MS = 10_000L
        private const val STEALTH_WINDOW_MS = HANDSHAKE_TIMEOUT_MS
        private const val STEALTH_START_MS = 15_000L
        private const val CONNECT_TIMEOUT_MS = STEALTH_START_MS + HANDSHAKE_TIMEOUT_MS
        private const val STEALTH_SWITCH_TIMEOUT_MS = 5_000L
        const val STEALTH_ENTRIES_UNAVAILABLE = "stealth_entries_unavailable"
        private val LOCAL_ENTRY = Regex("127\\.0\\.0\\.1:[1-9][0-9]{0,4}")

        // The API admits up to three entries with two transports and two address families.
        // All 12 windows fit in 119 s including the optional direct window and start/stop.
        internal fun stealthBoundMillis(timeouts: Timeouts, candidates: Int, directFirst: Boolean): Long {
            require(candidates >= 1) { "no_stealth_candidate" }
            val windows = candidates + if (directFirst) 1 else 0
            return timeouts.stealthStartMillis + windows * timeouts.stealthWindowMillis
        }
    }
}

/**
 * Points the running tunnel's only peer at [endpoint] without tearing the tunnel down, with
 * [keepalive] (1..65535 s) as its persistent keepalive from then on.
 */
internal interface PeerEndpoints {
    fun update(tunnel: Tunnel, endpoint: String, keepalive: Int)

    /**
     * Replaces that peer by [peer], which forgets any session: only while there is none. wireguard-go then
     * sends an initiation at once; to an updated peer, not before 5 s after the last one.
     */
    fun replace(tunnel: Tunnel, peer: Peer)
}

/**
 * GoBackend.updatePeerEndpoint of the patched AAR (furtif contract §1.3), by reflection: the
 * official Maven AAR of debug builds has no such method, nor a stealth engine. Missing, or
 * failing, the stealth engine is unavailable for this tunnel. The variant that also sets the
 * keepalive is preferred; an AAR with the endpoint's only leaves the keepalive as it was.
 */
internal class GoBackendPeerEndpoints(private val backend: Backend) : PeerEndpoints {
    private val withKeepalive: Method? by lazy {
        try {
            backend.javaClass.getMethod("updatePeerEndpoint", Tunnel::class.java, String::class.java,
                Int::class.javaPrimitiveType)
        } catch (_: NoSuchMethodException) {
            null
        }
    }
    private val endpointOnly: Method? by lazy {
        try {
            backend.javaClass.getMethod("updatePeerEndpoint", Tunnel::class.java, String::class.java)
        } catch (_: NoSuchMethodException) {
            null
        }
    }

    override fun update(tunnel: Tunnel, endpoint: String, keepalive: Int) {
        if (keepalive !in 1..65_535) throw VpnNativeException("wireguard_configuration_invalid")
        val both = withKeepalive
        val update = both ?: endpointOnly ?: throw VpnNativeException(StealthEngine.UNAVAILABLE)
        try {
            if (both != null) update.invoke(backend, tunnel, endpoint, keepalive) else update.invoke(backend, tunnel, endpoint)
        } catch (error: InvocationTargetException) {
            throw VpnNativeException(StealthEngine.UNAVAILABLE, error.targetException)
        }
    }

    override fun replace(tunnel: Tunnel, peer: Peer) {
        val code = try {
            val type = backend.javaClass
            val handle = type.getDeclaredField("currentTunnelHandle").apply { isAccessible = true }
            val setConfig = type.getDeclaredMethod("wgSetConfig", Int::class.javaPrimitiveType, String::class.java)
                .apply { isAccessible = true }
            // GoBackend's own monitor: the loss of its service frees the handle on another thread.
            synchronized(backend) {
                if (backend.getState(tunnel) != Tunnel.State.UP) -1
                else setConfig.invoke(backend, handle.getInt(backend), "replace_peers=true\n" + peer.toWgUserspaceString()) as Int
            }
        } catch (error: ReflectiveOperationException) {
            throw VpnNativeException(StealthEngine.UNAVAILABLE, error)
        }
        if (code < 0) throw VpnNativeException(StealthEngine.UNAVAILABLE)
    }
}

/**
 * WireGuard's ListenPort when the stealth engine may carry the tunnel: random in the dynamic range
 * (49152-65535), another one while the drawn one is taken. wireguard-go binds it on every address.
 * Null when none of the draws is free: the connection decides what it does without one.
 */
internal class ListenPorts(
    private val draw: () -> Int = { ThreadLocalRandom.current().nextInt(FIRST, LAST + 1) },
    private val free: (Int) -> Boolean = ::udpPortFree,
) {
    fun pick(): Int? {
        repeat(ATTEMPTS) {
            val port = draw()
            if (port in FIRST..LAST && free(port)) return port
        }
        return null
    }

    companion object {
        const val FIRST = 49_152
        const val LAST = 65_535
        private const val ATTEMPTS = 16

        private fun udpPortFree(port: Int): Boolean = try {
            DatagramSocket(InetSocketAddress(port)).close()
            true
        } catch (_: Exception) {
            false
        }
    }
}

internal class VpnNativeException(
    val code: String,
    cause: Throwable? = null,
) : Exception(code, cause)
