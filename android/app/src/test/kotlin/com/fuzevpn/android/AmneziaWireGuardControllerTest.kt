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
        probe: (TunnelNetworkSpec) -> Unit = {},
    ) = fixture.track(
        WireGuardController(
            fixture.context(), store, {}, { backend },
            timeouts = WireGuardController.Timeouts(handshakeMillis = budget),
            tunnelProbe = { spec, deadline ->
                probes.incrementAndGet()
                if (System.nanoTime() < deadline) probe(spec)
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
        assertEquals(0, probes.get())
        assertFalse(controller.stealthAttempted())
        assertEquals(request.amnezia!!.toUapi(), engine.settings)
        val config = engine.configuration!!
        assertEquals(awg, config.`interface`.keyPair.publicKey.toBase64())
        assertEquals(1280, config.`interface`.mtu.get())
        assertEquals(setOf("com.example.excluded"), config.`interface`.excludedApplications)
        assertEquals(request.endpoint, config.peers.single().endpoint.get().toString())
        assertEquals(fixture.peer, config.peers.single().publicKey)
        assertEquals(25, config.peers.single().persistentKeepalive.get())
        assertEquals(100L, controller.recoveryBaseline()!!.receivedBytes)
        assertEquals(200L, controller.recoveryBaseline()!!.sentBytes)
        assertEquals(fixture.fingerprint(awg), controller.currentConnectionIdentityFingerprint(fixture.account, true))
        assertThrows(VpnNativeException::class.java) { controller.currentConnectionIdentityFingerprint(fixture.account) }
        assertTrue(controller.disconnect())
        assertNull(controller.recoveryBaseline())

        // A subsequent ordinary connection still has its original identity.
        assertTrue(controller.connect(fixture.request()))
        assertEquals(0, probes.get())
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

    // The server enrols what it is given: a key that is not on the disk would leave a device nobody holds any more.
    @Test fun aKeyTheDiskRefusedIsNeverEnrolled() {
        for (amnezia in listOf(false, true)) {
            val disk = WireGuardWorkerFixture.Preferences().apply { full = true }
            val controller = fixture.track(WireGuardController(fixture.context(),
                SecureKeystoreStore(disk, WireGuardWorkerFixture.Preferences(), fixture.keys::get), {}, { engine }))
            // The preparation in the background, then two taps on Connect.
            repeat(3) {
                val error = assertThrows(SecureStorageException::class.java) {
                    controller.getOrCreatePublicKey(fixture.account, amnezia)
                }
                assertEquals("secure_storage_write_failed", error.code)
            }
            assertThrows(VpnNativeException::class.java) { controller.existingIdentityFingerprint(fixture.account, amnezia) }
            disk.full = false
            val enrolled = controller.getOrCreatePublicKey(fixture.account, amnezia)
            assertEquals(enrolled, controller.getOrCreatePublicKey(fixture.account, amnezia))
            assertEquals(fixture.fingerprint(enrolled), controller.existingIdentityFingerprint(fixture.account, amnezia))
        }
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

    @Test fun handshakeAloneActivatesBothProtocolsEvenWithoutApplicationTraffic() {
        val controller = controller()
        controller.getOrCreatePublicKey(fixture.account, true)
        engine.received = 0L
        engine.sent = 0L
        for (profile in listOf(request, fixture.request())) {
            assertTrue(controller.connect(profile))
            assertTrue(controller.isConnected())
            assertEquals(TunnelStatistics(0, 0, engine.handshake), controller.recoveryBaseline())
            assertEquals(0, probes.get())
            assertTrue(controller.disconnect())
        }
    }

    @Test fun failedProbeNeverWithdrawsTheHandshakeOrStopsTheTunnel() {
        for (profile in listOf(request, fixture.request())) {
            val checked = fixture.gate()
            val controller = controller { spec ->
                if (spec === profile.network) checked.countDown()
                throw java.io.IOException()
            }
            controller.getOrCreatePublicKey(fixture.account, true)
            assertTrue(controller.connect(profile))
            controller.probeTunnel()
            assertTrue(checked.await(2, TimeUnit.SECONDS))
            assertTrue(controller.isConnected())
            assertEquals(TunnelStatistics(100, 200, engine.handshake), controller.recoveryBaseline())
            assertTrue(controller.disconnect())
            controller.probeTunnel()
        }
        assertEquals(2, probes.get())
    }

    @Test fun aBlockedProbeNeverQueuesOtherProbesOrBlocksTheWorkerAndStopsOnDisconnect() {
        val started = fixture.gate()
        val release = fixture.gate()
        val interrupted = fixture.gate()
        val controller = controller {
            started.countDown()
            try {
                release.await(10, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                interrupted.countDown()
            }
        }
        controller.getOrCreatePublicKey(fixture.account, true)
        assertTrue(controller.connect(request))
        val call = fixture.call { controller.probeTunnel(); true }
        assertTrue(started.await(2, TimeUnit.SECONDS))
        assertEquals("true", call.await(2_000))
        repeat(5) { controller.probeTunnel() }
        assertEquals(engine.handshake, controller.statistics().latestHandshakeMillis)
        assertEquals("true", fixture.call { controller.disconnect() }.await(2_000))
        assertTrue(interrupted.await(2, TimeUnit.SECONDS))
        assertEquals(1, probes.get())
        assertNull(controller.recoveryBaseline())
    }

    @Test fun cancellationDuringTheHandshakeReadWithdrawsTheTunnel() {
        val controller = controller()
        controller.getOrCreatePublicKey(fixture.account, true)
        val current = AtomicBoolean(true)
        engine.onRead = { current.set(false) }
        assertFalse(controller.connect(request, isCurrent = current::get))
        assertFalse(controller.isConnected())
        controller.probeTunnel()
        assertEquals(0, probes.get())
        assertNull(controller.recoveryBaseline())
        assertEquals(1, fixture.engine.stopCalls.get())
    }

    @Test fun aFailedDirectTryRequiresConfirmedDownBeforeTheOtherProtocolStarts() {
        val controller = controller(budget = 200)
        controller.getOrCreatePublicKey(fixture.account, true)
        fixture.engine.confirmsDown = false
        engine.handshake = 0
        assertFalse(controller.connect(fixture.request()))
        assertEquals(1, fixture.engine.stopCalls.get())
        engine.handshake = 5_000L
        val error = assertThrows(VpnNativeException::class.java) { controller.connect(request) }
        assertEquals("wireguard_operation_pending", error.code)
        assertEquals(1, fixture.engine.startCalls.get())
        fixture.engine.confirmsDown = true
        assertTrue(controller.disconnect())
        assertTrue(controller.connect(request))
        assertEquals(2, fixture.engine.startCalls.get())
        assertTrue(controller.disconnect())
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
        var onRead: () -> Unit = {}

        @Suppress("unused")
        fun setAmneziaState(tunnel: Tunnel, config: Config, settings: String): Tunnel.State {
            if (reject) throw IllegalArgumentException(settings)
            this.configuration = config
            this.settings = settings
            return fixture.engine.setState(tunnel, Tunnel.State.UP, config)
        }

        override fun getStatistics(tunnel: Tunnel): Statistics {
            onRead()
            return WireGuardWorkerFixture.peerStatistics(peer, received, sent, handshake)
        }
    }
}
