package com.fuzevpn.android

import com.wireguard.android.backend.Backend
import com.wireguard.android.backend.Statistics
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import com.wireguard.crypto.Key
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Real worker, key store, config parser and proof. No TUN, JNI or external traffic. */
class AmneziaWireGuardControllerTest {
    private val fixture = WireGuardWorkerFixture()
    private val store = fixture.store()
    private val engine = TestBackend(fixture)
    private val probes = AtomicInteger()
    private val request = fixture.request().copy(
        endpoint = "198.51.100.1:51821",
        amnezia = AmneziaParameters(Key.fromBytes(ByteArray(32) { (it + 1).toByte() }).toBase64()),
    )

    @After fun close() = fixture.close()

    private fun controller(
        backend: Backend = engine,
        budget: Long = 2_000,
        probe: () -> Boolean = { engine.received++; engine.sent++; true },
    ) = fixture.track(
        WireGuardController(
            fixture.context(), store, {}, { backend },
            timeouts = WireGuardController.Timeouts(handshakeMillis = budget),
            amneziaProbe = { spec, deadline ->
                probes.incrementAndGet()
                spec === request.network && System.nanoTime() < deadline && probe()
            },
        ),
    )

    @Test fun activeProofUsesTheEnrolledAccountKeyAndOnlyTheRequestedProtocol() {
        val controller = controller()
        val wg = controller.getOrCreatePublicKey(fixture.account)
        val awg = controller.getOrCreatePublicKey(fixture.account, amnezia = true)
        assertNotEquals(wg, awg)
        assertEquals(awg, controller.getOrCreatePublicKey(fixture.account, amnezia = true))
        assertEquals(fixture.fingerprint(awg), controller.existingIdentityFingerprint(fixture.account, true))
        assertThrows(VpnNativeException::class.java) {
            controller.existingIdentityFingerprint("another-account", amnezia = true)
        }

        assertTrue(controller.connect(request, listOf("com.example.excluded"), requireExistingIdentity = true))
        assertEquals(1, probes.get())
        assertFalse(controller.stealthAttempted())
        assertEquals(request.amnezia!!.toUapi(), engine.settings)
        val config = engine.configuration!!
        assertEquals(awg, config.`interface`.keyPair.publicKey.toBase64())
        assertEquals(1280, config.`interface`.mtu.get())
        assertEquals(setOf("com.example.excluded"), config.`interface`.excludedApplications)
        assertEquals(request.endpoint, config.peers.single().endpoint.get().toString())
        assertEquals(fixture.peer, config.peers.single().publicKey)
        assertEquals(25, config.peers.single().persistentKeepalive.get())
        assertEquals(101L, controller.recoveryBaseline()!!.receivedBytes)
        assertEquals(201L, controller.recoveryBaseline()!!.sentBytes)
        assertEquals(fixture.fingerprint(awg), controller.currentConnectionIdentityFingerprint(fixture.account, true))
        assertThrows(VpnNativeException::class.java) { controller.currentConnectionIdentityFingerprint(fixture.account) }
        assertTrue(controller.disconnect())
        assertNull(controller.recoveryBaseline())

        // A subsequent ordinary connection still has its original identity and no AWG check.
        assertTrue(controller.connect(fixture.request()))
        assertEquals(1, probes.get())
        assertEquals(fixture.fingerprint(wg), controller.currentConnectionIdentityFingerprint(fixture.account))
        assertThrows(VpnNativeException::class.java) { controller.currentConnectionIdentityFingerprint(fixture.account, true) }
        assertTrue(controller.disconnect())
    }

    @Test fun anOrdinaryIdentityCannotProvisionAnAmneziaConnectionOrResume() {
        val controller = controller()
        controller.getOrCreatePublicKey(fixture.account)
        for (resume in listOf(false, true)) {
            val error = assertThrows(VpnNativeException::class.java) {
                controller.connect(request, requireExistingIdentity = resume)
            }
            assertEquals("wireguard_identity_unavailable", error.code)
        }
        assertEquals(0, fixture.engine.startCalls.get())
        assertThrows(VpnNativeException::class.java) { controller.existingIdentityFingerprint(fixture.account, true) }
    }

    @Test fun anInvalidEnrolledKeyIsNeverSilentlyClearedOrReplaced() {
        val controller = controller()
        val slot = SecureStorageKeyPolicy.amneziaPrivateKey(fixture.account)
        store.write(slot.scope, slot.key, "invalid")
        val enrolment = assertThrows(VpnNativeException::class.java) {
            controller.getOrCreatePublicKey(fixture.account, amnezia = true)
        }
        assertEquals("wireguard_identity_invalid", enrolment.code)
        val start = assertThrows(VpnNativeException::class.java) { controller.connect(request) }
        assertEquals("wireguard_identity_invalid", start.code)
        assertEquals("invalid", store.read(slot.scope, slot.key))
        assertEquals(0, fixture.engine.startCalls.get())
    }

    @Test fun releaseBuildKeepsTheReflectedAmneziaEntryPoint() {
        val rules = listOf("proguard-rules.pro", "android/app/proguard-rules.pro").map(::File).first { it.isFile }
            .readLines().map { it.trim() }
        assertTrue(rules.contains(
            "public com.wireguard.android.backend.Tunnel\$State setAmneziaState(" +
                "com.wireguard.android.backend.Tunnel, com.wireguard.config.Config, java.lang.String);",
        ))
    }

    @Test fun anUnavailableOrFailingAmneziaEngineCannotFallBackOrExposeSettings() {
        for (backend in listOf(fixture.engine, engine)) {
            val controller = controller(backend)
            controller.getOrCreatePublicKey(fixture.account, true)
            engine.reject = true
            val error = assertThrows(VpnNativeException::class.java) { controller.connect(request) }
            assertEquals("wireguard_start_failed", error.code)
            assertNull(error.cause)
            assertFalse(controller.isConnected())
            assertNull(controller.recoveryBaseline())
        }
        assertEquals(0, probes.get())
        assertEquals(0, fixture.engine.startCalls.get())
        assertEquals(2, fixture.engine.stopCalls.get())
    }

    @Test fun noProbeBeforeHandshakeOnTheExpectedPeer() {
        val controller = controller(budget = 250)
        controller.getOrCreatePublicKey(fixture.account, true)
        engine.handshake = 0L
        assertFalse(controller.connect(request))
        engine.handshake = 5_000L
        engine.peer = Key.fromBytes(ByteArray(32) { 17 })
        assertFalse(controller.connect(request))
        assertEquals(0, probes.get())
        assertEquals(2, fixture.engine.stopCalls.get())
        assertNull(controller.recoveryBaseline())
    }

    @Test fun successfulHttpsStillRequiresBothCountersToAdvanceAfterHandshake() {
        for (receive in listOf(false, true)) {
            val controller = controller(budget = 300) {
                if (receive) engine.received++ else engine.sent++
                true
            }
            controller.getOrCreatePublicKey(fixture.account, true)
            assertFalse(controller.connect(request))
            assertFalse(controller.isConnected())
            assertNull(controller.recoveryBaseline())
        }
        assertEquals(2, probes.get())
        assertEquals(2, fixture.engine.stopCalls.get())
    }

    @Test fun failedOrCancelledProbeWithdrawsTheTunnelDespiteBidirectionalTraffic() {
        for (cancel in listOf(false, true)) {
            val current = AtomicBoolean(true)
            val controller = controller {
                engine.received++
                engine.sent++
                if (cancel) current.set(false)
                cancel
            }
            controller.getOrCreatePublicKey(fixture.account, true)
            assertFalse(controller.connect(request, isCurrent = current::get))
            assertFalse(controller.isConnected())
            assertNull(controller.recoveryBaseline())
        }
        assertEquals(2, fixture.engine.stopCalls.get())
    }

    @Test fun aBlockedProbeCannotOutliveTheHandshakeBudgetOnTheEngineWorker() {
        val release = fixture.gate()
        val controller = controller(budget = 350) {
            release.await(10, TimeUnit.SECONDS)
            true
        }
        controller.getOrCreatePublicKey(fixture.account, true)
        val call = fixture.call { controller.connect(request) }
        assertEquals("false", call.await(2_000))
        assertEquals(1, probes.get())
        assertEquals(1, fixture.engine.stopCalls.get())
        assertNull(controller.recoveryBaseline())
    }

    /** Same public entry point and ordinary DOWN path as the two-mode AAR. */
    internal class TestBackend(private val fixture: WireGuardWorkerFixture) : Backend by fixture.engine {
        var configuration: Config? = null
        var settings: String? = null
        var reject = false
        var peer: Key = fixture.peer
        var received = 100L
        var sent = 200L
        var handshake = 5_000L

        @Suppress("unused")
        fun setAmneziaState(tunnel: Tunnel, config: Config, settings: String): Tunnel.State {
            if (reject) throw IllegalArgumentException(settings)
            this.configuration = config
            this.settings = settings
            return fixture.engine.setState(tunnel, Tunnel.State.UP, config)
        }

        override fun getStatistics(tunnel: Tunnel): Statistics =
            WireGuardWorkerFixture.peerStatistics(peer, received, sent, handshake)
    }
}
