package com.fuzevpn.android

import com.fuzevpn.android.stealth.StealthCandidate
import com.fuzevpn.android.stealth.StealthEngine
import com.fuzevpn.android.stealth.StealthEntries
import com.fuzevpn.android.stealth.StealthJson
import com.wireguard.android.backend.Backend
import com.wireguard.android.backend.Statistics
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import com.wireguard.config.Peer
import com.wireguard.crypto.Key
import java.io.File
import java.time.Instant
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The tunnel through the stealth engine (furtif contract §2.4), with a fake engine and a fake
 * GoBackend: the engine starts before the tunnel, the candidates take their turn in the same
 * tunnel and the same instance, Automatique moves its peer to the engine without a new tunnel,
 * every stop ends the engine after the tunnel, and no instance survives a connection.
 */
class WireGuardStealthControllerTest {
    private val fixture = WireGuardWorkerFixture()
    private val journal = CopyOnWriteArrayList<String>()
    private val engine = FakeStealthEngine(journal)
    private val backend = StealthBackend(fixture.peer, journal)

    init {
        // A datagram delivered to WireGuard once the peer, pointing at the engine, has its handshake.
        engine.delivered = { if (backend.up && backend.endpoint == LOCAL_ENTRY && backend.handshakes()) 1L else 0L }
    }

    @After fun releaseEngine() = fixture.close()

    private fun controller(
        timeouts: WireGuardController.Timeouts = FAST,
        endpoints: ((Backend) -> PeerEndpoints)? = { FakeEndpoints { endpoint, keepalive -> backend.moveTo(endpoint, keepalive) } },
        onDown: () -> Unit = {},
        ports: ListenPorts = ListenPorts({ LISTEN_PORT }, { true }),
        now: () -> Instant = Instant::now,
    ) = fixture.track(WireGuardController(fixture.context(), fixture.store(), onDown, { backend }, timeouts,
        { engine }, endpoints, ports, now))

    private fun request(transport: WireGuardTransport) = fixture.request().copy(transport = transport)

    private fun plan(present: () -> Boolean = { true }, ipv6: Boolean = false, body: String = BODY) =
        StealthPlan(StealthEntries.fromApi(body, DEVICE, LOCATION, DESTINATION, Instant.now()), ipv6, present)

    /** The handshake comes through the engine's local entry, with [winner] as the engine's outbound. */
    private fun winsThrough(winner: String) {
        backend.handshakes = { backend.endpoint == LOCAL_ENTRY && engine.alive != null && engine.server == winner }
    }

    private fun code(block: () -> Any?): String = try {
        block().toString()
    } catch (error: VpnNativeException) {
        error.code
    }

    @Test fun stealthStartsTheEngineFirstAndTriesTheCandidatesInTurnInOneTunnel() {
        val controller = controller()
        winsThrough(B_RAW)
        val plan = plan(body = body(keepalive = 15))
        assertTrue(controller.connect(request(WireGuardTransport.STEALTH), stealth = plan))

        // The safety net before the start, then the engine before the tunnel.
        // A tunnel without a session initiates at once through each candidate: its peer is replaced.
        assertEquals(listOf("xray:stopAll", "xray:start $A_RAW", "wg:up", "xray:switch $A_XHTTP", "wg:replace",
            "wg:endpoint $LOCAL_ENTRY", "xray:switch $B_RAW", "wg:replace", "wg:endpoint $LOCAL_ENTRY"), journal.toList())
        assertEquals(mapOf("wireguard_port" to LISTEN_PORT, "destination" to DESTINATION, "server" to server(A_RAW)),
            plain(engine.configs.single()))
        val configuration = backend.configurations.single()
        assertEquals(LISTEN_PORT, configuration.`interface`.listenPort.get())
        assertEquals(LOCAL_ENTRY, configuration.peers.single().endpoint.get().toString())
        assertEquals(15, configuration.peers.single().persistentKeepalive.get())
        assertTrue(controller.stealthAttempted())
        assertEquals(B_RAW, controller.stealthCandidate()?.let(::name))
        // The request keeps the node's own endpoint: the resume record and the tile compare it.
        assertEquals(DESTINATION, request(WireGuardTransport.STEALTH).endpoint)

        journal.clear()
        assertTrue(controller.disconnect())
        assertEquals(listOf("wg:down", "xray:stop"), journal.filter { it != "xray:stopAll" }.take(2))
        assertNull(engine.alive)
        assertNull(controller.stealthCandidate())
    }

    @Test fun stealthWithoutAHandshakeTriesEachCandidateOnceThenStopsTheTunnelBeforeTheEngine() {
        val controller = controller()
        backend.handshakes = { false }
        val started = System.nanoTime()
        assertFalse(controller.connect(request(WireGuardTransport.STEALTH), stealth = plan()))
        val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        val bound = WireGuardController.stealthBoundMillis(FAST, 3, directFirst = false)
        assertTrue("$elapsed ms", elapsed in (3 * FAST.stealthWindowMillis - 150)..bound)
        assertEquals(listOf(A_RAW, A_XHTTP, B_RAW), engine.servers)
        assertEquals(1, backend.ups.get())
        val down = journal.indexOf("wg:down")
        assertTrue(journal.toString(), down >= 0 && journal.indexOf("xray:stop") > down)
        assertNull(engine.alive)
        assertTrue(controller.stealthAttempted())
        // The next connection starts clean: nothing is left of this one.
        winsThrough(A_RAW)
        assertTrue(controller.connect(request(WireGuardTransport.STEALTH), stealth = plan()))
        assertEquals(1, engine.liveInstances())
    }

    @Test fun automaticTriesTheNodeFirstThenMovesTheSameTunnelToTheEngine() {
        val controller = controller()
        winsThrough(A_XHTTP)
        assertTrue(controller.connect(request(WireGuardTransport.AUTO), stealth = plan(body = body(keepalive = 15))))
        assertEquals(listOf("wg:up", "xray:stopAll", "xray:start $A_RAW", "wg:endpoint $LOCAL_ENTRY",
            "xray:switch $A_XHTTP", "wg:replace", "wg:endpoint $LOCAL_ENTRY"), journal.toList())
        // One tunnel, never torn down: its direct configuration already fixed the source Xray accepts.
        assertEquals(1, backend.ups.get())
        val configuration = backend.configurations.single()
        assertEquals(LISTEN_PORT, configuration.`interface`.listenPort.get())
        assertEquals(DESTINATION, configuration.peers.single().endpoint.get().toString())
        assertEquals(25, configuration.peers.single().persistentKeepalive.get())
        // The entries' keepalive from the move to the engine on (stealth-api.md: applied to the stealth profile).
        assertEquals(listOf(15, 15), backend.keepalives.toList())
        assertTrue(controller.stealthAttempted())
        assertEquals(A_XHTTP, controller.stealthCandidate()?.let(::name))
        assertTrue(controller.disconnect())
        assertNull(engine.alive)
    }

    // The bridge admitted usable entries. Advance wall time to the deadline at the end of the
    // direct window, independently of the real monotonic clock that bounds this worker call.
    @Test fun automaticDoesNotStartAnOutboundWhenTheEntriesExpiredDuringItsDirectWindow() {
        var clock = VALID_UNTIL.minusSeconds(1)
        val controller = controller(now = { clock })
        val admitted = plan(present = { clock = VALID_UNTIL; true })
        assertTrue(admitted.entries.usableFor(DEVICE, LOCATION, DESTINATION, clock))
        winsThrough(A_RAW)
        assertFalse(controller.connect(request(WireGuardTransport.AUTO), stealth = admitted))
        assertEquals(VALID_UNTIL, clock)
        assertEquals(0, engine.starts.get())
        assertFalse(controller.stealthAttempted())
        assertFalse(backend.up)
    }

    @Test fun automaticRetainsTheDirectHandshakeWaitIfTheEntriesExpire() {
        val checked = AtomicBoolean(false)
        val controller = controller(now = { checked.set(true); VALID_UNTIL })
        backend.handshakes = { checked.get() && backend.endpoint == DESTINATION }
        assertTrue(controller.connect(request(WireGuardTransport.AUTO), stealth = plan()))
        assertEquals(0, engine.starts.get())
        assertEquals(1, backend.ups.get())
        assertNull(controller.stealthCandidate())
        assertTrue(controller.disconnect())
    }

    @Test fun stealthRechecksTheDeadlineBeforeTheFirstAndEachFollowingCandidate() {
        var clock = VALID_UNTIL
        val controller = controller(now = { clock })
        fun connect() = code { controller.connect(request(WireGuardTransport.STEALTH), stealth = plan()) }
        assertEquals(WireGuardController.STEALTH_ENTRIES_UNAVAILABLE, connect())
        assertEquals(0, engine.starts.get())
        assertEquals(0, backend.ups.get())

        clock = VALID_UNTIL.minusSeconds(1)
        engine.onStart = { clock = VALID_UNTIL.plusSeconds(1) }
        winsThrough(A_XHTTP)
        assertEquals(WireGuardController.STEALTH_ENTRIES_UNAVAILABLE, connect())
        assertEquals(listOf(A_RAW), engine.servers.toList())
        assertNull(engine.alive)
        assertFalse(backend.up)
        assertEquals(LOCAL_ENTRY, backend.configurations.single().peers.single().endpoint.get().toString())
    }

    @Test fun recoveryRefusesAnExpiredSwitchWithoutEndingTheEstablishedTunnel() {
        var clock = VALID_UNTIL.minusSeconds(1)
        val controller = controller(now = { clock })
        val admitted = plan()
        winsThrough(A_RAW)
        assertTrue(controller.connect(request(WireGuardTransport.STEALTH), stealth = admitted))
        clock = VALID_UNTIL
        assertEquals(WireGuardController.STEALTH_ENTRIES_UNAVAILABLE, code {
            controller.restartStealthOutbound(true, admitted.candidates, 25, admitted.entries.validUntil)
        })
        assertEquals(listOf(A_RAW), engine.servers.toList())
        assertTrue(controller.isConnected())
        val renewed = controller.restartStealthOutbound(true, admitted.candidates, 25, VALID_UNTIL.plusSeconds(60))
        assertEquals(A_XHTTP, renewed?.let(::name))
        assertTrue(controller.disconnect())
    }

    @Test fun automaticWhoseNodeAnswersNeverStartsTheEngine() {
        val controller = controller()
        backend.handshakes = { backend.endpoint == DESTINATION }
        assertTrue(controller.connect(request(WireGuardTransport.AUTO), stealth = plan()))
        assertEquals(listOf("wg:up"), journal.toList())
        assertFalse(controller.stealthAttempted())
        assertNull(controller.stealthCandidate())
        assertEquals(LISTEN_PORT, backend.configurations.single().`interface`.listenPort.get())
    }

    // The node's reply to the last direct initiation lands after the direct window's last poll:
    // the connection is direct, whether the engine has not started yet or has just started.
    @Test fun automaticCreditsALateReplyOfTheNodeToTheDirectPath() {
        val controller = controller()
        val replied = AtomicBoolean(false)
        backend.handshakes = { replied.get() }
        assertTrue(controller.connect(request(WireGuardTransport.AUTO), stealth = plan(present = { replied.set(true); true })))
        assertEquals(listOf("wg:up"), journal.toList())
        assertFalse(controller.stealthAttempted())
        assertNull(controller.stealthCandidate())
        assertEquals(DESTINATION, backend.endpoint)
        assertTrue(controller.disconnect())

        journal.clear()
        replied.set(false)
        engine.onStart = { replied.set(true) }
        assertTrue(controller.connect(request(WireGuardTransport.AUTO), stealth = plan()))
        // The engine stops at once, and the peer never moves to it.
        assertEquals(listOf("wg:up", "xray:start $A_RAW", "xray:stop"), journal.filter { it != "xray:stopAll" })
        assertNull(engine.alive)
        assertFalse(controller.stealthAttempted())
        assertNull(controller.stealthCandidate())
        assertEquals(DESTINATION, backend.endpoint)
        assertTrue(controller.isConnected())
    }

    // The node's reply to the last direct initiation lands once the peer points at the engine:
    // wireguard-go accepts it there, but the engine delivered nothing to WireGuard. The connection
    // is direct: the peer goes back to the node and the engine stops, no candidate is retained
    // (the bridge then names no stealth transport).
    @Test fun automaticCreditsTheNodesReplyLandingAfterTheMoveToTheDirectPath() {
        val replied = AtomicBoolean(false)
        val controller = controller(endpoints = { FakeEndpoints { endpoint, keepalive ->
            backend.moveTo(endpoint, keepalive)
            if (endpoint == LOCAL_ENTRY) replied.set(true)
        } })
        backend.handshakes = { replied.get() }
        engine.delivered = { 0L }
        assertTrue(controller.connect(request(WireGuardTransport.AUTO), stealth = plan(body = body(keepalive = 15))))
        assertEquals(listOf("wg:up", "xray:stopAll", "xray:start $A_RAW", "wg:endpoint $LOCAL_ENTRY",
            "wg:endpoint $DESTINATION", "xray:stop"), journal.toList())
        // The entries' keepalive through the engine, the direct one back at the node.
        assertEquals(listOf(15, 25), backend.keepalives.toList())
        assertEquals(DESTINATION, backend.endpoint)
        assertNull(engine.alive)
        assertFalse(controller.stealthAttempted())
        assertNull(controller.stealthCandidate())
        assertTrue(controller.isConnected())
        assertEquals(1, backend.ups.get())
        assertTrue(controller.disconnect())
    }

    // The same handshake, with datagrams the engine delivered since its start: the candidate.
    @Test fun automaticCreditsAHandshakeTheEngineDeliveredToTheCurrentCandidate() {
        val replied = AtomicBoolean(false)
        val controller = controller(endpoints = { FakeEndpoints { endpoint, keepalive ->
            backend.moveTo(endpoint, keepalive)
            if (endpoint == LOCAL_ENTRY) replied.set(true)
        } })
        backend.handshakes = { replied.get() }
        engine.delivered = { 1L }
        assertTrue(controller.connect(request(WireGuardTransport.AUTO), stealth = plan()))
        assertEquals(listOf("wg:up", "xray:stopAll", "xray:start $A_RAW", "wg:endpoint $LOCAL_ENTRY"),
            journal.toList())
        assertEquals(LOCAL_ENTRY, backend.endpoint)
        assertTrue(engine.alive != null)
        assertTrue(controller.stealthAttempted())
        assertEquals(A_RAW, controller.stealthCandidate()?.let(::name))
    }

    // After the engine's first switch, the last direct initiation is long superseded: a handshake
    // the current candidate did not deliver (a late reply of the previous one, counted on its own
    // outbound) proves nothing and moves nothing back to the node; the round goes on.
    @Test fun automaticNeverMovesBackToTheNodeOnceTheEngineSwitched() {
        val controller = controller()
        backend.handshakes = { backend.endpoint == LOCAL_ENTRY && engine.server != A_RAW }
        engine.delivered = { server -> if (server == B_RAW) 1L else 0L }
        assertTrue(controller.connect(request(WireGuardTransport.AUTO), stealth = plan()))
        assertEquals(listOf("wg:up", "xray:stopAll", "xray:start $A_RAW", "wg:endpoint $LOCAL_ENTRY",
            "xray:switch $A_XHTTP", "wg:replace", "wg:endpoint $LOCAL_ENTRY",
            "xray:switch $B_RAW", "wg:replace", "wg:endpoint $LOCAL_ENTRY"), journal.toList())
        assertEquals(LOCAL_ENTRY, backend.endpoint)
        assertEquals(B_RAW, controller.stealthCandidate()?.let(::name))
    }

    // STEALTH never initiates directly: a handshake without a datagram the engine delivered proves
    // no candidate. The window goes on until one is delivered, and without any the round ends.
    @Test fun stealthKeepsTheWindowGoingWhileTheEngineDeliveredNothing() {
        val controller = controller()
        backend.handshakes = { true }
        engine.delivered = { 0L }
        assertFalse(controller.connect(request(WireGuardTransport.STEALTH), stealth = plan()))
        assertEquals(listOf(A_RAW, A_XHTTP, B_RAW), engine.servers)
        assertFalse(journal.toString(), journal.contains("wg:endpoint $DESTINATION"))
        assertNull(engine.alive)

        // Delivered halfway through the first window: that candidate, without a switch.
        journal.clear()
        engine.servers.clear()
        val half = TimeUnit.MILLISECONDS.toNanos(FAST.stealthWindowMillis) / 2
        engine.delivered = { if (backend.upAt != 0L && System.nanoTime() - backend.upAt >= half) 1L else 0L }
        val started = System.nanoTime()
        assertTrue(controller.connect(request(WireGuardTransport.STEALTH), stealth = plan()))
        assertTrue(System.nanoTime() - started >= half)
        assertEquals(listOf(A_RAW), engine.servers)
        assertFalse(journal.toString(), journal.any { it.startsWith("xray:switch") })
        assertEquals(A_RAW, controller.stealthCandidate()?.let(::name))
    }

    @Test fun automaticWithoutEntriesIsExactlyADirectConnection() {
        val controller = controller()
        backend.handshakes = { false }
        val started = System.nanoTime()
        assertFalse(controller.connect(request(WireGuardTransport.AUTO)))
        val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        // The direct handshake wait, not a stealth window.
        assertTrue("$elapsed ms", elapsed >= FAST.handshakeMillis - 50)
        val configuration = backend.configurations.single()
        assertFalse(configuration.`interface`.listenPort.isPresent)
        assertEquals(DESTINATION, configuration.peers.single().endpoint.get().toString())
        assertEquals(25, configuration.peers.single().persistentKeepalive.get())
        assertFalse(controller.stealthAttempted())
        assertEquals(emptyList<String>(), journal.filter { it.startsWith("xray") })
        // A direct request ignores entries altogether.
        assertFalse(controller.connect(request(WireGuardTransport.DIRECT), stealth = plan()))
        assertFalse(backend.configurations.last().`interface`.listenPort.isPresent)
        assertEquals(emptyList<String>(), journal.filter { it.startsWith("xray") })
    }

    @Test fun automaticWithoutANetworkPresentLeavesTheEngineAlone() {
        val controller = controller()
        backend.handshakes = { false }
        assertFalse(controller.connect(request(WireGuardTransport.AUTO), stealth = plan(present = { false })))
        assertFalse(controller.stealthAttempted())
        assertEquals(emptyList<String>(), journal.filter { it.startsWith("xray") })
    }

    @Test fun stealthWithoutEntriesIsRefusedBeforeAnythingStarts() {
        val controller = controller()
        assertEquals("stealth_entries_unavailable", code { controller.connect(request(WireGuardTransport.STEALTH)) })
        assertEquals(0, backend.ups.get())
        assertNull(engine.alive)
    }

    @Test fun oneFullEightSecondWindowPerCandidateIncludingTheLastRelayTransport() {
        val production = WireGuardController.Timeouts()
        assertEquals(8_000L, production.handshakeMillis)
        assertEquals(8_000L, production.stealthWindowMillis)
        assertEquals(23_000L, production.connectMillis)
        for (candidates in 1..12) {
            val bound = 15_000L + candidates * 8_000L
            assertEquals(bound, WireGuardController.stealthBoundMillis(production, candidates, directFirst = false))
            assertEquals(bound + 8_000L, WireGuardController.stealthBoundMillis(production, candidates, directFirst = true))
        }
    }

    // The API lists the entries in priority order, but the client always tries REALITY before XHTTP.
    @Test fun aFullRoundKeepsAllTwelveCandidatesInOrderEvenWhenTheDirectTryFailed() {
        val controller = controller(FAST.copy(stealthWindowMillis = 100, stealthStartMillis = 3_000))
        val full = plan(ipv6 = true, body = body(entries = listOf(
            entry("ent_c", ipv6 = "2001:db8::24", transports = listOf(XHTTP, RAW)),
            entry("ent_b", address = "203.0.113.25", ipv6 = "2001:db8::25", transports = listOf(RAW, XHTTP)),
            entry("ent_a", address = "203.0.113.26", ipv6 = "2001:db8::26", transports = listOf(XHTTP, RAW)))))
        val expected = listOf("24", "25", "26").flatMap { host ->
            listOf("raw", "xhttp").flatMap { transport ->
                listOf("203.0.113.$host/vless-reality-$transport", "2001:db8::$host/vless-reality-$transport")
            }
        }
        backend.handshakes = { false }
        for (transport in listOf(WireGuardTransport.STEALTH, WireGuardTransport.AUTO)) {
            engine.servers.clear()
            assertFalse(controller.connect(request(transport), stealth = full))
            assertEquals(expected, engine.servers)
            assertFalse(backend.up)
            assertNull(engine.alive)
        }
    }

    @Test fun aNewConnectionStartsAtTheNodeEvenIfTheRelayJustWorked() {
        val controller = controller()
        winsThrough(B_RAW)
        assertTrue(controller.connect(request(WireGuardTransport.STEALTH), stealth = plan()))
        assertEquals(B_RAW, controller.stealthCandidate()?.let(::name))
        assertTrue(controller.disconnect())
        winsThrough(A_RAW)
        assertTrue(controller.connect(request(WireGuardTransport.STEALTH), stealth = plan()))
        assertEquals(listOf(A_RAW, A_XHTTP, B_RAW, A_RAW), engine.servers)
        assertTrue(controller.disconnect())
    }

    // The first candidate's reply lands after its window's last poll, before the switch: it proves
    // that candidate, not the next one.
    @Test fun aLateReplyIsCreditedToTheCandidateThatObtainedIt() {
        val controller = controller()
        val window = TimeUnit.MILLISECONDS.toNanos(FAST.stealthWindowMillis)
        backend.handshakes = { backend.upAt != 0L && System.nanoTime() - backend.upAt >= window }
        assertTrue(controller.connect(request(WireGuardTransport.STEALTH), stealth = plan()))
        assertEquals(listOf(A_RAW), engine.servers)
        assertFalse(journal.toString(), journal.any { it.startsWith("xray:switch") })
        assertTrue(controller.stealthAttempted())
        assertEquals(A_RAW, controller.stealthCandidate()?.let(::name))
    }

    // The last candidate has no next one to read before: its reply may come during the last pause.
    @Test fun aReplyAtTheEndOfTheWindowIsCreditedToTheOnlyCandidate() {
        val controller = controller()
        val end = TimeUnit.MILLISECONDS.toNanos(FAST.stealthWindowMillis - 20)
        backend.handshakes = { backend.upAt != 0L && System.nanoTime() - backend.upAt >= end }
        assertTrue(controller.connect(request(WireGuardTransport.STEALTH),
            stealth = plan(body = body(entries = listOf(entry("ent_a", transports = listOf(RAW)))))))
        assertEquals(listOf(A_RAW), engine.servers)
        assertEquals(A_RAW, controller.stealthCandidate()?.let(::name))
        assertFalse(journal.toString(), journal.contains("wg:down"))
    }

    @Test fun aReplyAtTheEndOfADirectWaitIsNotLostEither() {
        val controller = controller()
        val end = TimeUnit.MILLISECONDS.toNanos(FAST.handshakeMillis - 20)
        backend.handshakes = { backend.upAt != 0L && System.nanoTime() - backend.upAt >= end }
        assertTrue(controller.connect(request(WireGuardTransport.DIRECT)))
    }

    // The same tunnel to and from the engine, as often as its recovery asks: one interface, one start.
    @Test fun aDirectTunnelMovesToTheEngineAndBackWithoutAnotherStart() {
        val controller = controller()
        backend.handshakes = { backend.endpoint == DESTINATION }
        assertTrue(controller.connect(request(WireGuardTransport.AUTO), stealthReady = true))
        assertEquals(LISTEN_PORT, backend.configurations.single().`interface`.listenPort.get())
        journal.clear()
        val admitted = plan(body = body(keepalive = 15))
        assertTrue(controller.moveToStealth(admitted, DESTINATION))
        // The engine first, then the peer: nothing is ever sent to a port nobody listens on.
        assertEquals(listOf("xray:stopAll", "xray:start $A_RAW", "wg:endpoint $LOCAL_ENTRY"), journal.toList())
        assertEquals(mapOf("wireguard_port" to LISTEN_PORT, "destination" to DESTINATION, "server" to server(A_RAW)),
            plain(engine.configs.single()))
        assertEquals(A_RAW, controller.stealthCandidate()?.let(::name))
        assertEquals(1L, controller.statistics().outboundGeneration)
        // Already there, as after a call that expired: nothing more is done.
        assertTrue(controller.moveToStealth(admitted, DESTINATION))
        assertEquals(1, engine.starts.get())
        assertEquals(A_XHTTP, controller.restartStealthOutbound(true, admitted.candidates, 15, VALID_UNTIL)?.let(::name))
        assertTrue(controller.returnStealthTunnelToNode(DESTINATION))
        assertNull(controller.stealthCandidate())
        assertEquals(3L, controller.statistics().outboundGeneration)
        assertTrue(controller.moveToStealth(admitted, DESTINATION))
        assertEquals(listOf(15, 25, 15), backend.keepalives.toList())
        assertEquals(1, engine.liveInstances())
        assertEquals(1, backend.ups.get())
        assertFalse(journal.toString(), journal.contains("wg:down"))
        assertTrue(controller.disconnect())
        assertNull(engine.alive)
        assertFalse(controller.moveToStealth(admitted, DESTINATION))
    }

    @Test fun aTunnelWithoutAPortForTheEngineStaysOnItsNode() {
        val controller = controller()
        backend.handshakes = { true }
        assertTrue(controller.connect(request(WireGuardTransport.AUTO)))
        assertFalse(controller.moveToStealth(plan(), DESTINATION))
        assertTrue(controller.disconnect())
        // Another app holds the whole range: the direct connection needs none.
        val portless = controller(ports = TAKEN)
        assertTrue(portless.connect(request(WireGuardTransport.AUTO), stealthReady = true))
        assertFalse(portless.moveToStealth(plan(), DESTINATION))
        assertEquals(0, engine.starts.get())
        assertEquals(DESTINATION, backend.endpoint)
        assertTrue(portless.isConnected())
    }

    @Test fun aMoveToTheEngineThatFailsLeavesTheTunnelOnItsNode() {
        var refused = true
        var clock = VALID_UNTIL
        val controller = controller(now = { clock }, endpoints = { FakeEndpoints { endpoint, keepalive ->
            if (refused) throw VpnNativeException(StealthEngine.UNAVAILABLE)
            backend.moveTo(endpoint, keepalive)
        } })
        backend.handshakes = { true }
        assertTrue(controller.connect(request(WireGuardTransport.AUTO), stealthReady = true))
        fun move() = code { controller.moveToStealth(plan(), DESTINATION) }
        assertEquals("expired entries", WireGuardController.STEALTH_ENTRIES_UNAVAILABLE, move())
        assertEquals(0, engine.starts.get())
        clock = VALID_UNTIL.minusSeconds(1)
        engine.missing = true
        assertEquals("no engine in this build", StealthEngine.UNAVAILABLE, move())
        engine.missing = false
        assertEquals("the peer cannot be moved", StealthEngine.UNAVAILABLE, move())
        assertEquals(1, engine.starts.get())
        assertNull(engine.alive)
        assertNull(controller.stealthCandidate())
        assertEquals(DESTINATION, backend.endpoint)
        assertEquals(0L, controller.statistics().outboundGeneration)
        assertTrue(controller.isConnected())
        assertFalse(journal.toString(), journal.contains("wg:down"))
        refused = false
        assertEquals("true", move())
        assertEquals(LOCAL_ENTRY, backend.endpoint)
    }

    @Test fun aRequestNoLongerCurrentEndsTheRoundBetweenTwoCandidates() {
        val controller = controller()
        val current = AtomicBoolean(true)
        // Supersede the request during the first candidate's handshake poll, before the worker can switch.
        backend.handshakes = {
            current.set(false)
            false
        }
        assertFalse(controller.connect(request(WireGuardTransport.STEALTH), isCurrent = current::get, stealth = plan()))
        assertFalse("the first candidate was polled", current.get())
        assertEquals(listOf(A_RAW), engine.servers)
        assertNull(engine.alive)
    }

    @Test fun anEngineThisBuildLacksFailsBeforeTheTunnel() {
        val controller = controller()
        engine.missing = true
        assertEquals(StealthEngine.UNAVAILABLE, code { controller.connect(request(WireGuardTransport.STEALTH), stealth = plan()) })
        assertEquals(0, backend.ups.get())
        assertNull(engine.alive)
        // And Automatique learns it only at its switch: the tunnel stops, then nothing is left.
        backend.handshakes = { false }
        assertEquals(StealthEngine.UNAVAILABLE, code { controller.connect(request(WireGuardTransport.AUTO), stealth = plan()) })
        assertFalse(backend.up)
        assertNull(engine.alive)
    }

    /** Android's VPN service stays after a failure: asked for just before the tunnel, it follows no refusal. */
    @Test fun theVpnServiceIsAskedForOnceTheTunnelAloneIsLeftToStart() {
        val controller = controller()
        fun connect(transport: WireGuardTransport, stealth: StealthPlan?, on: WireGuardController = controller) = code {
            journal.clear()
            on.connect(request(transport), stealth = stealth) { journal += "host" }
        }
        fun steps() = journal.filter { it != "xray:stopAll" }

        backend.handshakes = { true }
        assertEquals("true", connect(WireGuardTransport.DIRECT, null))
        assertEquals(listOf("host", "wg:up"), steps())
        assertTrue(controller.disconnect())
        winsThrough(A_RAW)
        assertEquals("true", connect(WireGuardTransport.STEALTH, plan()))
        assertEquals(listOf("xray:start $A_RAW", "host", "wg:up"), steps())
        assertTrue(controller.disconnect())

        val portless = controller(ports = ListenPorts({ LISTEN_PORT }, { false }))
        assertEquals(StealthEngine.UNAVAILABLE, connect(WireGuardTransport.STEALTH, plan(), portless))
        assertEquals(emptyList<String>(), steps())
        engine.missing = true
        assertEquals(StealthEngine.UNAVAILABLE, connect(WireGuardTransport.STEALTH, plan()))
        assertEquals(emptyList<String>(), steps())
    }

    /** The configuration's parser trims a key, the peer's own does not: refused before a tunnel that could only stop. */
    @Test fun aServerKeyWithATrailingSpaceIsRefusedBeforeAnythingStarts() {
        val controller = controller()
        for (transport in listOf(WireGuardTransport.DIRECT, WireGuardTransport.STEALTH)) {
            val spaced = request(transport).let { it.copy(serverPublicKey = it.serverPublicKey + " ") }
            assertEquals("wireguard_configuration_invalid", code {
                controller.connect(spaced, stealth = plan()) { journal += "host" }
            })
            assertEquals(emptyList<String>(), journal.toList())
        }
    }

    /** Without its service the tunnel never starts, and nothing is left of the attempt. */
    @Test fun aVpnServiceThatDoesNotComeStopsTheEngineBeforeAnyTunnel() {
        val controller = controller()
        assertEquals("vpn_host_unavailable", code {
            controller.connect(request(WireGuardTransport.STEALTH), stealth = plan()) { throw VpnNativeException("vpn_host_unavailable") }
        })
        assertEquals(0, backend.ups.get())
        assertNull(engine.alive)
        // A command cancelled during that wait starts no tunnel either.
        val current = AtomicBoolean(true)
        assertEquals("session_operation_cancelled", code {
            controller.connect(request(WireGuardTransport.DIRECT), isCurrent = current::get) { current.set(false) }
        })
        assertEquals(0, backend.ups.get())
        backend.handshakes = { true }
        assertTrue(controller.connect(request(WireGuardTransport.DIRECT)))
    }

    @Test fun aBackendWithoutUpdatePeerEndpointMakesTheEngineUnavailableAndStopsBoth() {
        val controller = controller(endpoints = null)
        backend.handshakes = { false }
        assertEquals(StealthEngine.UNAVAILABLE, code { controller.connect(request(WireGuardTransport.AUTO), stealth = plan()) })
        assertFalse(backend.up)
        assertNull(engine.alive)
        assertTrue(journal.indexOf("xray:stop") > journal.indexOf("wg:down"))
    }

    // The AAR's variant with the keepalive is preferred; an AAR with the endpoint's only still moves the
    // peer (its keepalive stays); without either the engine is unavailable.
    @Test fun thePatchedBackendsUpdatePeerEndpointIsCalledByReflection() {
        val tunnel = object : Tunnel {
            override fun getName() = "fuzevpn"
            override fun onStateChange(newState: Tunnel.State) = Unit
        }
        val moved = CopyOnWriteArrayList<String>()
        val both = object : StealthBackend(fixture.peer, journal) {
            @Suppress("unused")
            fun updatePeerEndpoint(tunnel: Tunnel, endpoint: String) { moved += "${tunnel.name} $endpoint" }
            @Suppress("unused")
            fun updatePeerEndpoint(tunnel: Tunnel, endpoint: String, persistentKeepalive: Int) {
                moved += "${tunnel.name} $endpoint keepalive=$persistentKeepalive"
            }
        }
        GoBackendPeerEndpoints(both).update(tunnel, LOCAL_ENTRY, 15)
        GoBackendPeerEndpoints(both).update(tunnel, DESTINATION, 25)
        assertEquals(listOf("fuzevpn $LOCAL_ENTRY keepalive=15", "fuzevpn $DESTINATION keepalive=25"), moved)
        assertEquals("wireguard_configuration_invalid", code { GoBackendPeerEndpoints(both).update(tunnel, LOCAL_ENTRY, 0) })
        assertEquals("wireguard_configuration_invalid", code { GoBackendPeerEndpoints(both).update(tunnel, LOCAL_ENTRY, 65_536) })
        assertEquals(2, moved.size)

        moved.clear()
        val endpointOnly = object : StealthBackend(fixture.peer, journal) {
            @Suppress("unused")
            fun updatePeerEndpoint(tunnel: Tunnel, endpoint: String) { moved += "${tunnel.name} $endpoint" }
        }
        GoBackendPeerEndpoints(endpointOnly).update(tunnel, LOCAL_ENTRY, 15)
        assertEquals(listOf("fuzevpn $LOCAL_ENTRY"), moved)

        val failing = object : StealthBackend(fixture.peer, journal) {
            @Suppress("unused")
            fun updatePeerEndpoint(tunnel: Tunnel, endpoint: String, persistentKeepalive: Int) {
                throw IllegalStateException("not current")
            }
        }
        assertEquals(StealthEngine.UNAVAILABLE, code { GoBackendPeerEndpoints(failing).update(tunnel, LOCAL_ENTRY, 15) })
        assertEquals(StealthEngine.UNAVAILABLE, code { GoBackendPeerEndpoints(backend).update(tunnel, LOCAL_ENTRY, 15) })
    }

    // The whole peer in one operation of GoBackend's own native entry, on the running tunnel only.
    @Test fun thePeerIsReplacedThroughTheRunningBackend() {
        val tunnel = object : Tunnel {
            override fun getName() = "fuzevpn"
            override fun onStateChange(newState: Tunnel.State) = Unit
        }
        val sent = CopyOnWriteArrayList<String>()
        var code = 0
        val running = object : StealthBackend(fixture.peer, journal) {
            @Suppress("unused") private val currentTunnelHandle = 7
            @Suppress("unused") private fun wgSetConfig(handle: Int, settings: String): Int {
                sent += "$handle\n$settings"
                return code
            }
        }
        val peer = Peer.Builder().setPublicKey(fixture.peer).parseAllowedIPs("0.0.0.0/0").parseEndpoint(LOCAL_ENTRY)
            .setPersistentKeepalive(15).build()
        fun replace(backend: Backend) = code { GoBackendPeerEndpoints(backend).replace(tunnel, peer) }
        assertEquals("a tunnel that stopped", StealthEngine.UNAVAILABLE, replace(running))
        assertTrue(sent.isEmpty())
        running.up = true
        assertEquals("kotlin.Unit", replace(running))
        assertEquals(listOf("7\nreplace_peers=true\npublic_key=${fixture.peer.toHex()}\nallowed_ip=0.0.0.0/0\n" +
            "endpoint=$LOCAL_ENTRY\npersistent_keepalive_interval=15\n"), sent.toList())
        code = -1
        assertEquals("refused by wireguard-go", StealthEngine.UNAVAILABLE, replace(running))
        backend.up = true
        assertEquals("another AAR", StealthEngine.UNAVAILABLE, replace(backend))
    }

    // R8 keeps what reflection finds by name and descriptor in the patched AAR.
    @Test fun proguardKeepsWhatMovesThePeer() {
        val rules = listOf("proguard-rules.pro", "android/app/proguard-rules.pro").map(::File).first { it.isFile }
            .readLines().map { it.trim() }
        assertTrue(rules.contains("public void updatePeerEndpoint(com.wireguard.android.backend.Tunnel, java.lang.String);"))
        assertTrue(rules.contains("public void updatePeerEndpoint(com.wireguard.android.backend.Tunnel, java.lang.String, int);"))
        assertTrue(rules.contains("private static native int wgSetConfig(int, java.lang.String);"))
        assertTrue(rules.contains("private int currentTunnelHandle;"))
    }

    @Test fun aTunnelThatFailsToStartStopsTheEngine() {
        val controller = controller()
        backend.startFailure = IllegalStateException("establish")
        assertEquals("IllegalStateException", fixture.call {
            controller.connect(request(WireGuardTransport.STEALTH), stealth = plan())
        }.await(5_000))
        assertNull(engine.alive)
        assertTrue(journal.indexOf("xray:stop") > journal.indexOf("xray:start $A_RAW"))
    }

    @Test fun anInstanceNoStopReachedIsStoppedBeforeTheStart() {
        val controller = controller()
        engine.alive = 99
        winsThrough(A_RAW)
        assertTrue(controller.connect(request(WireGuardTransport.STEALTH), stealth = plan()))
        assertEquals(listOf("xray:stopAll", "xray:start $A_RAW", "wg:up"), journal.toList())
        assertTrue(engine.alive != null && engine.alive != 99)
    }

    @Test fun theBackendReportingDownOnItsOwnStopsTheEngine() {
        val downs = AtomicInteger()
        val controller = controller(onDown = { downs.incrementAndGet() })
        winsThrough(A_RAW)
        assertTrue(controller.connect(request(WireGuardTransport.STEALTH), stealth = plan()))
        backend.dropTunnel()
        assertTrue(fixture.eventually { engine.alive == null })
        // The engine stop is posted before the callback counts: wait for it.
        assertTrue(fixture.eventually { downs.get() == 1 })
    }

    @Test fun aStopThatCannotConfirmDownStillStopsTheEngine() {
        val controller = controller()
        winsThrough(A_RAW)
        assertTrue(controller.connect(request(WireGuardTransport.STEALTH), stealth = plan()))
        backend.confirmsDown = false
        assertFalse(controller.disconnect())
        assertNull(engine.alive)
        assertTrue(controller.isConnected())
    }

    @Test fun closingTheControllerStopsTheEngine() {
        val controller = controller()
        winsThrough(A_RAW)
        assertTrue(controller.connect(request(WireGuardTransport.STEALTH), stealth = plan()))
        controller.close()
        assertTrue(fixture.eventually { engine.alive == null })
    }

    // stealth-api.md, « Ordre d'essai »: the relay (ent_b) is the last resort, in a recovery as well.
    // Even when it carries the tunnel, a restart goes back to the node's first candidate; the next
    // candidates follow the plan's order, back to the first after the last. One instance throughout.
    @Test fun theRecoveryRestartsFromTheNodeEvenWhenTheRelayCarriesTheTunnel() {
        val controller = controller()
        winsThrough(B_RAW)
        assertTrue(controller.connect(request(WireGuardTransport.STEALTH), stealth = plan()))
        assertEquals(B_RAW, controller.stealthCandidate()?.let(::name))
        val handle = engine.alive
        val candidates = plan().candidates
        assertEquals(A_RAW, controller.restartStealthOutbound(next = false, candidates, keepalive = 25, validUntil = VALID_UNTIL)?.let(::name))
        assertEquals(A_RAW, controller.stealthCandidate()?.let(::name))
        // The first candidate already: the same outbound restarted.
        assertEquals(A_RAW, controller.restartStealthOutbound(next = false, candidates, keepalive = 25, validUntil = VALID_UNTIL)?.let(::name))
        assertEquals(A_XHTTP, controller.restartStealthOutbound(next = true, candidates, keepalive = 25, validUntil = VALID_UNTIL)?.let(::name))
        assertEquals(B_RAW, controller.restartStealthOutbound(next = true, candidates, keepalive = 25, validUntil = VALID_UNTIL)?.let(::name))
        assertEquals(A_RAW, controller.restartStealthOutbound(next = true, candidates, keepalive = 25, validUntil = VALID_UNTIL)?.let(::name))
        assertEquals(A_RAW, controller.stealthCandidate()?.let(::name))
        assertEquals(listOf(A_RAW, A_XHTTP, B_RAW, A_RAW, A_RAW, A_XHTTP, B_RAW, A_RAW), engine.servers)
        assertEquals(handle, engine.alive)
        assertEquals(1, engine.starts.get())
        // A direct tunnel has no outbound to replace.
        assertTrue(controller.disconnect())
        backend.handshakes = { true }
        assertTrue(controller.connect(request(WireGuardTransport.DIRECT)))
        assertNull(controller.restartStealthOutbound(next = true, candidates, keepalive = 25, validUntil = VALID_UNTIL))
    }

    // The bridge reads the stored entries again for each restart: a list other than the session's (a
    // renewal, another IPv6 route) replaces it from its first candidate, even for a NEXT; the same list
    // keeps its turn. An empty one (nothing usable now) calls nothing and keeps the outbound in place.
    // The entries' persistent keepalive goes with them (stealth-api.md: applied to the stealth profile):
    // the peer, still on the engine's local entry, takes it once it differs from the one in effect,
    // whether the candidates changed or not, and only once.
    @Test fun theRecoveryTriesTheCandidatesTheBridgeReadAgain() {
        val controller = controller()
        winsThrough(A_XHTTP)
        assertTrue(controller.connect(request(WireGuardTransport.STEALTH), stealth = plan()))
        assertEquals(A_XHTTP, controller.stealthCandidate()?.let(::name))
        val handle = engine.alive
        journal.clear()
        backend.keepalives.clear()

        assertNull(controller.restartStealthOutbound(next = true, emptyList(), keepalive = 15, validUntil = VALID_UNTIL))
        assertNull(controller.restartStealthOutbound(next = false, emptyList(), keepalive = 15, validUntil = VALID_UNTIL))
        assertTrue(journal.toString(), journal.isEmpty())
        assertEquals(A_XHTTP, controller.stealthCandidate()?.let(::name))

        val renewed = plan(body = BODY.replace(UUID, RENEWED_UUID)).candidates
        val next = controller.restartStealthOutbound(next = true, renewed, keepalive = 25, validUntil = VALID_UNTIL)
        assertEquals(A_RAW, next?.let(::name))
        assertEquals(RENEWED_UUID, next?.settings?.uuid)
        assertEquals(RENEWED_UUID, plain(engine.lastSwitch!!)["uuid"])
        assertEquals(renewed.first(), controller.stealthCandidate())
        // The connection's keepalive already: the peer is left as it is.
        assertTrue(backend.keepalives.isEmpty())
        // The renewed list is the session's now: NEXT moves on within it. A renewal that only changed
        // the keepalive (the same candidates) still gives it to the peer, on the engine's local entry.
        assertEquals(renewed[1], controller.restartStealthOutbound(next = true, renewed, keepalive = 15, validUntil = VALID_UNTIL))
        assertEquals(listOf(15), backend.keepalives.toList())
        assertEquals(LOCAL_ENTRY, backend.endpoint)
        // An IPv6 route since the connection: the IPv6 candidates join, from the first again.
        val withIpv6 = plan(ipv6 = true, body = body(entries = listOf(
            entry("ent_a", ipv6 = "2001:db8::24", transports = listOf(RAW, XHTTP))))).candidates
        assertEquals(withIpv6.first(), controller.restartStealthOutbound(next = true, withIpv6, keepalive = 15, validUntil = VALID_UNTIL))
        assertEquals(withIpv6[1], controller.restartStealthOutbound(next = true, withIpv6, keepalive = 15, validUntil = VALID_UNTIL))
        assertEquals("2001:db8::24/vless-reality-raw", controller.stealthCandidate()?.let(::name))
        // The keepalive in effect is 15 now: nothing more to apply.
        assertEquals(listOf(15), backend.keepalives.toList())
        assertEquals(handle, engine.alive)
        assertEquals(1, engine.starts.get())
    }

    // A keepalive the peer refused: the restart throws (the bridge's next refresh decides again), the
    // keepalive in effect unchanged, so the next restart applies it again. Automatique through the engine
    // starts from the entries' own keepalive, as its move to the engine set it.
    @Test fun aKeepaliveThePeerRefusedIsAppliedAgainByTheNextRestart() {
        val refusals = java.util.concurrent.atomic.AtomicInteger(0)
        val controller = controller(endpoints = { FakeEndpoints { endpoint, keepalive ->
            if (keepalive == 10 && refusals.getAndIncrement() == 0) throw VpnNativeException("wireguard_configuration_invalid")
            backend.moveTo(endpoint, keepalive)
        } })
        winsThrough(A_RAW)
        assertTrue(controller.connect(request(WireGuardTransport.AUTO), stealth = plan(body = body(keepalive = 15))))
        assertEquals(listOf(15), backend.keepalives.toList())
        val candidates = plan().candidates
        assertEquals(A_RAW, controller.restartStealthOutbound(next = false, candidates, keepalive = 15, validUntil = VALID_UNTIL)?.let(::name))
        assertEquals(listOf(15), backend.keepalives.toList())
        assertEquals(1L, controller.statistics().outboundGeneration)

        assertEquals("wireguard_configuration_invalid",
            code { controller.restartStealthOutbound(next = false, candidates, keepalive = 10, validUntil = VALID_UNTIL) })
        assertEquals(2L, controller.statistics().outboundGeneration)
        assertEquals(listOf(15), backend.keepalives.toList())
        assertEquals(A_RAW, controller.restartStealthOutbound(next = false, candidates, keepalive = 10, validUntil = VALID_UNTIL)?.let(::name))
        assertEquals(listOf(15, 10), backend.keepalives.toList())
        assertEquals(LOCAL_ENTRY, backend.endpoint)
        assertEquals(A_RAW, controller.restartStealthOutbound(next = false, candidates, keepalive = 10, validUntil = VALID_UNTIL)?.let(::name))
        assertEquals(listOf(15, 10), backend.keepalives.toList())
        assertTrue(controller.isConnected())
        assertTrue(controller.disconnect())
    }

    // Automatique whose entries are no longer usable during a recovery: the same tunnel goes back to its
    // node with the direct keepalive, then the engine stops; nothing is left to return afterwards.
    @Test fun automaticGoesBackToItsNodeInTheSameTunnelWithoutUsableEntries() {
        val controller = controller()
        winsThrough(A_XHTTP)
        assertTrue(controller.connect(request(WireGuardTransport.AUTO), stealth = plan(body = body(keepalive = 15))))
        assertEquals(A_XHTTP, controller.stealthCandidate()?.let(::name))
        journal.clear()

        assertTrue(controller.returnStealthTunnelToNode(DESTINATION))
        assertEquals(listOf("wg:endpoint $DESTINATION", "xray:stop"), journal.toList())
        assertEquals(listOf(15, 15, 25), backend.keepalives.toList())
        assertNull(engine.alive)
        assertNull(controller.stealthCandidate())
        assertTrue(controller.isConnected())
        assertEquals(1, backend.ups.get())
        // Direct from here: no engine to leave, no outbound to replace.
        assertFalse(controller.returnStealthTunnelToNode(DESTINATION))
        assertNull(controller.restartStealthOutbound(next = false, plan().candidates, keepalive = 25, validUntil = VALID_UNTIL))
        assertEquals(listOf("wg:endpoint $DESTINATION", "xray:stop"), journal.toList())
        assertTrue(controller.disconnect())
        assertFalse(controller.returnStealthTunnelToNode(DESTINATION))
    }

    // A return whose call expires while the worker still completes it (an update stuck in JNI, which ignores
    // the interrupt): the caller gets the expiry, yet the live tunnel ends up at its node without any stealth
    // candidate, which the bridge checks at its next refresh; a later return finds nothing to do.
    @Test fun anExpiredReturnToTheNodeStillCompletesAndLeavesNoStealthCandidate() {
        val slow = AtomicBoolean(false)
        val controller = controller(endpoints = { FakeEndpoints { endpoint, keepalive ->
            if (slow.get()) {
                val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(FAST.stealthSwitchMillis + 500)
                while (System.nanoTime() < end) java.util.concurrent.locks.LockSupport.parkNanos(10_000_000L)
            }
            backend.moveTo(endpoint, keepalive)
        } })
        winsThrough(A_RAW)
        assertTrue(controller.connect(request(WireGuardTransport.AUTO), stealth = plan()))
        assertEquals(A_RAW, controller.stealthCandidate()?.let(::name))
        slow.set(true)
        val outcome = runCatching { controller.returnStealthTunnelToNode(DESTINATION) }
        assertTrue(outcome.toString(), outcome.exceptionOrNull() is java.util.concurrent.TimeoutException)
        assertTrue(fixture.eventually { controller.stealthCandidate() == null && engine.alive == null })
        assertEquals(DESTINATION, backend.endpoint)
        assertEquals(1L, controller.statistics().outboundGeneration)
        assertTrue(controller.isConnected())
        assertFalse(controller.returnStealthTunnelToNode(DESTINATION))
        assertTrue(controller.disconnect())
    }

    @Test fun listenPortsAreDrawnInTheDynamicRangeUntilOneIsFree() {
        val draws = ArrayDeque(listOf(80, 49_151, 50_000, 50_001))
        assertEquals(50_001, ListenPorts({ draws.removeFirst() }, { it != 50_000 }).pick())
        // None free after its draws: no port, and the connection decides (audit 9/12, B13).
        assertNull(ListenPorts({ 60_000 }, { false }).pick())
        repeat(64) { assertTrue(ListenPorts().pick() in ListenPorts.FIRST..ListenPorts.LAST) }
    }

    // Audit 9/12, B13: another app holds every port of the range. Automatique's direct try needs none:
    // it connects directly, as without entries, and never tries the engine; its timeout is a direct one.
    @Test fun automaticWithoutAFreeListenPortConnectsDirectly() {
        val controller = controller(ports = TAKEN)
        backend.handshakes = { backend.endpoint == DESTINATION }
        assertTrue(controller.connect(request(WireGuardTransport.AUTO), stealth = plan()))
        assertEquals(listOf("wg:up"), journal.toList())
        val configuration = backend.configurations.single()
        assertFalse(configuration.`interface`.listenPort.isPresent)
        assertEquals(DESTINATION, configuration.peers.single().endpoint.get().toString())
        assertEquals(25, configuration.peers.single().persistentKeepalive.get())
        assertFalse(controller.stealthAttempted())
        assertNull(controller.stealthCandidate())
        assertTrue(controller.disconnect())

        journal.clear()
        backend.handshakes = { false }
        val started = System.nanoTime()
        assertFalse(controller.connect(request(WireGuardTransport.AUTO), stealth = plan()))
        val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        // The direct handshake wait, not a stealth window.
        assertTrue("$elapsed ms", elapsed >= FAST.handshakeMillis - 50)
        assertFalse(controller.stealthAttempted())
        assertEquals(listOf("wg:up", "wg:down"), journal.filter { it != "xray:stopAll" })
        assertNull(engine.alive)
    }

    // Even when the test handshake timeout exceeds the call budget, a slow start leaves time to stop.
    @Test fun automaticsDirectFallbackEndsWithinTheBoundOfItsCall() {
        val timeouts = FAST.copy(handshakeMillis = 5_000, stealthStartMillis = 3_000)
        val controller = controller(timeouts, ports = TAKEN)
        val single = plan(body = body(entries = listOf(entry("ent_a", transports = listOf(RAW)))))
        assertEquals(1, single.candidates.size)
        assertTrue(WireGuardController.stealthBoundMillis(timeouts, 1, directFirst = true) < timeouts.handshakeMillis)
        backend.handshakes = { false }
        // A slow start: the direct wait is counted from the worker's start of the call, not after the start.
        backend.upDelayMillis = 1_500
        assertFalse(controller.connect(request(WireGuardTransport.AUTO), stealth = single))
        assertFalse(controller.stealthAttempted())
        assertFalse(backend.up)
        // Nothing is left on the worker: the next connection goes ahead.
        backend.handshakes = { true }
        assertTrue(controller.connect(request(WireGuardTransport.AUTO), stealth = single))
        assertTrue(controller.disconnect())
    }

    // Stealth cannot start without that port: refused before the engine and the tunnel, as an engine that
    // cannot start on this device (its notice points to Automatic or WireGuard).
    @Test fun stealthWithoutAFreeListenPortIsRefusedBeforeTheEngineAndTheTunnel() {
        val controller = controller(ports = TAKEN)
        assertEquals(StealthEngine.UNAVAILABLE, code { controller.connect(request(WireGuardTransport.STEALTH), stealth = plan()) })
        assertEquals(emptyList<String>(), journal.toList())
        assertEquals(0, backend.ups.get())
        assertNull(engine.alive)
        assertFalse(controller.stealthAttempted())
    }

    private fun name(candidate: StealthCandidate) = "${candidate.address}/${candidate.transport.wireValue}"

    private fun server(name: String): Map<*, *> = plain(when (name) {
        A_RAW, A_XHTTP, B_RAW -> plan().candidates.first { name(it) == name }.serverConfig()
        else -> error(name)
    })

    /** A fake engine: one instance at most, its outbound named "address/transport". */
    private class FakeStealthEngine(private val journal: MutableList<String>) : StealthEngine {
        @Volatile var alive: Int? = null
        @Volatile var server: String? = null
        @Volatile var missing = false
        @Volatile var onStart: () -> Unit = {}
        /** The datagrams delivered to WireGuard since the last start or switch, by the outbound in place. */
        @Volatile var delivered: (server: String?) -> Long = { 0L }
        val configs = CopyOnWriteArrayList<String>()
        val servers = CopyOnWriteArrayList<String>()
        /** The SERVER object of the last switch. */
        @Volatile var lastSwitch: String? = null
        val starts = AtomicInteger()
        private val handles = AtomicInteger(1)
        private val started = AtomicInteger()
        private val stopped = AtomicInteger()

        fun liveInstances() = started.get() - stopped.get()

        override fun start(config: String): Int {
            if (missing) throw VpnNativeException(StealthEngine.UNAVAILABLE)
            val name = name(plain(config)["server"] as Map<*, *>)
            journal += "xray:start $name"
            starts.incrementAndGet()
            if (alive != null) return StealthEngine.INSTANCE_EXISTS
            configs += config
            servers += name
            server = name
            started.incrementAndGet()
            return handles.getAndIncrement().also { alive = it; onStart() }
        }

        override fun localPort(handle: Int): Int = if (handle == alive) LOCAL_PORT else StealthEngine.UNKNOWN_HANDLE

        override fun switch(handle: Int, server: String): Int {
            val name = name(plain(server))
            journal += "xray:switch $name"
            if (handle != alive) return StealthEngine.UNKNOWN_HANDLE
            lastSwitch = server
            servers += name
            this.server = name
            return 0
        }

        override fun stop(handle: Int) {
            journal += "xray:stop"
            if (handle == alive) {
                alive = null
                stopped.incrementAndGet()
            }
        }

        override fun stopAll() {
            journal += "xray:stopAll"
            if (alive != null) stopped.incrementAndGet()
            alive = null
        }

        override fun downlinkPackets(handle: Int): Long =
            if (handle == alive) delivered(server) else StealthEngine.UNKNOWN_HANDLE.toLong()

        private fun name(server: Map<*, *>) = "${server["address"]}/${server["transport"]}"
    }

    /** Both ways of moving the peer end in [moved]; the journal tells a replaced one from an updated one. */
    private inner class FakeEndpoints(private val moved: (endpoint: String, keepalive: Int) -> Unit) : PeerEndpoints {
        override fun update(tunnel: Tunnel, endpoint: String, keepalive: Int) = moved(endpoint, keepalive)
        override fun replace(tunnel: Tunnel, peer: Peer) {
            journal += "wg:replace"
            assertEquals(fixture.peer, peer.publicKey)
            assertTrue(peer.allowedIps.isNotEmpty())
            moved(peer.endpoint.get().toString(), peer.persistentKeepalive.get())
        }
    }

    /** A fake GoBackend whose peer answers when [handshakes] says so; DOWN is reported to the tunnel. */
    private open class StealthBackend(private val peer: Key, private val journal: MutableList<String>) : Backend {
        @Volatile var up = false
        @Volatile var endpoint: String? = null
        @Volatile var handshakes: () -> Boolean = { false }
        @Volatile var startFailure: Exception? = null
        @Volatile var confirmsDown = true
        /** How long each UP takes, as a slow GoBackend start; 0 by default. */
        @Volatile var upDelayMillis = 0L
        /** When the last UP was set (System.nanoTime), 0 before. */
        @Volatile var upAt = 0L
        @Volatile private var tunnel: Tunnel? = null
        val configurations = CopyOnWriteArrayList<Config>()
        val ups = AtomicInteger()

        /** The keepalive each move of the peer set, in order. */
        val keepalives = CopyOnWriteArrayList<Int>()

        fun moveTo(endpoint: String, keepalive: Int) {
            journal += "wg:endpoint $endpoint"
            keepalives += keepalive
            this.endpoint = endpoint
        }

        /** wireguard-go ended on its own (a revoked VPN): reported from the backend's own thread. */
        fun dropTunnel() {
            val current = tunnel ?: return
            Thread {
                up = false
                current.onStateChange(Tunnel.State.DOWN)
            }.start()
        }

        override fun getRunningTunnelNames(): Set<String> = if (up) setOf("fuzevpn") else emptySet()
        override fun getState(tunnel: Tunnel): Tunnel.State = if (up) Tunnel.State.UP else Tunnel.State.DOWN
        override fun getStatistics(tunnel: Tunnel): Statistics = statistics(peer, if (up && handshakes()) 5_000L else 0L)
        override fun getVersion() = "stealth-test"
        override fun isAlwaysOn() = false
        override fun isLockdownEnabled() = false
        override fun setState(tunnel: Tunnel, state: Tunnel.State, config: Config?): Tunnel.State {
            if (state == Tunnel.State.UP) {
                if (upDelayMillis > 0) Thread.sleep(upDelayMillis)
                startFailure?.let { throw it }
                journal += "wg:up"
                ups.incrementAndGet()
                configurations += config!!
                endpoint = config.peers.single().endpoint.get().toString()
                this.tunnel = tunnel
                upAt = System.nanoTime()
                up = true
                tunnel.onStateChange(Tunnel.State.UP)
            } else {
                journal += "wg:down"
                if (confirmsDown && up) {
                    up = false
                    tunnel.onStateChange(Tunnel.State.DOWN)
                }
            }
            return getState(tunnel)
        }
    }

    private companion object {
        const val DEVICE = "worker-test-device"
        const val LOCATION = "frankfurt-01"
        const val DESTINATION = "198.51.100.1:51820"
        const val LISTEN_PORT = 51_001
        /** Every port of the range held by another app. */
        val TAKEN = ListenPorts({ LISTEN_PORT }, { false })
        const val LOCAL_PORT = 41_234
        const val LOCAL_ENTRY = "127.0.0.1:41234"
        const val A_RAW = "203.0.113.24/vless-reality-raw"
        const val A_XHTTP = "203.0.113.24/vless-reality-xhttp"
        const val B_RAW = "203.0.113.25/vless-reality-raw"
        val VALID_UNTIL: Instant = Instant.parse("2099-01-10T00:00:00Z")
        const val UUID = "3f9a1c2e-5b7d-4e8f-9a0b-1c2d3e4f5a6b"
        const val RENEWED_UUID = "7c1d2e3f-4a5b-4c6d-8e9f-0a1b2c3d4e5f"
        val KEY: String = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { (it * 7 + 3).toByte() })
        val RAW = mapOf("type" to "vless-reality-raw", "uuid" to UUID, "server_name" to "www.exemple-voisin.test",
            "public_key" to KEY, "short_id" to "0123456789abcdef", "fingerprint" to "chrome")
        val XHTTP = RAW + mapOf("type" to "vless-reality-xhttp", "path" to "/a1_b-2/c", "mode" to "auto")

        /** Short bounds, the production paths: 0.3 s windows, 0.9 s for the start. */
        val FAST = WireGuardController.Timeouts(connectMillis = 3_000, stopMillis = 2_000, statisticsMillis = 1_000,
            identityMillis = 2_000, handshakeMillis = 600, stealthWindowMillis = 300, stealthStartMillis = 900,
            stealthSwitchMillis = 1_000)

        fun entry(id: String, address: String = "203.0.113.24", ipv6: String? = null, transports: List<Map<String, Any?>>) =
            buildMap<String, Any?> {
                put("entry_id", id)
                put("address", address)
                ipv6?.let { put("address_ipv6", it) }
                put("port", 443)
                put("transports", transports)
            }

        fun body(
            entries: List<Map<String, Any?>> = listOf(entry("ent_a", transports = listOf(RAW, XHTTP)),
                entry("ent_b", address = "203.0.113.25", transports = listOf(RAW))),
            keepalive: Int = 25,
        ): String = StealthJson.write(mapOf(
            "device_id" to DEVICE,
            "wireguard" to mapOf("persistent_keepalive" to keepalive),
            "entries" to entries,
            "policy" to mapOf("max_parallel_connections" to 3, "order" to "as_listed"),
            "refresh_after" to "2099-01-01T00:00:00Z",
            "valid_until" to VALID_UNTIL.toString(),
        ))

        val BODY = body()

        fun plain(json: String): Map<*, *> = convert(StealthJson.parse(json)) as Map<*, *>

        private fun convert(value: Any?): Any? = when (value) {
            is Map<*, *> -> value.entries.associate { (name, member) -> name to convert(member) }
            is List<*> -> value.map(::convert)
            is StealthJson.JsonNumber -> value.intOrNull()
            else -> value
        }

        /** Statistics() is not public: allocated as WireGuardWorkerFixture does. */
        fun statistics(peer: Key, handshake: Long): Statistics {
            val unsafeClass = Class.forName("sun.misc.Unsafe")
            val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
            val statistics = unsafeClass.getMethod("allocateInstance", Class::class.java)
                .invoke(unsafe, Statistics::class.java) as Statistics
            Statistics::class.java.getDeclaredField("stats").apply { isAccessible = true }
                .set(statistics, hashMapOf(peer to Statistics.PeerStats(100, 200, handshake)))
            return statistics
        }
    }
}
