package com.fuzevpn.android.openvpn

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import com.fuzevpn.android.RelatedRecords
import com.fuzevpn.android.SecureKeystoreStore
import com.fuzevpn.android.StoragePatience
import com.fuzevpn.android.TunnelNetworkSpec
import com.fuzevpn.android.VpnNativeException
import com.fuzevpn.android.WireGuardWorkerFixture.Preferences
import com.fuzevpn.android.isTransientStorageFailure
import com.fuzevpn.android.openvpn.OpenVpnController.IdentityGeneration
import com.fuzevpn.android.transientStartFailure
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.security.InvalidKeyException
import java.security.Key
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyPairGeneratorSpi
import java.security.KeyStoreSpi
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Provider
import java.security.ProviderException
import java.security.SecureRandom
import java.security.Security
import java.security.UnrecoverableKeyException
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.interfaces.ECPrivateKey
import java.security.spec.AlgorithmParameterSpec
import java.time.Instant
import java.util.Collections
import java.util.Date
import java.util.Enumeration
import javax.crypto.KeyGenerator
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The real controller over a synthetic Keystore: Android has lost the P-256 key of an OpenVPN identity
 * whose certificate stays valid for a long time. Nothing in the application renews that certificate by
 * hand any more, so its next connection, tile start or recovery has to.
 */
class OpenVpnLostKeyTest {
    private val context = StoredContext()
    private val store = SecureKeystoreStore(context, StoragePatience.none)
    /** Each refusal is told at once, as one that outlasts the waits of [StoragePatience]. */
    private val controller = OpenVpnController(context, StoragePatience.none)

    @Before fun installKeystore() {
        LostKeyKeystore.reset()
        LostKeyKeystore.keys[STORAGE_ALIAS] = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        LostKeyKeystore.hold(ALIAS)
        Security.insertProviderAt(LostKeyProvider(), 1)
        write("csr", CSR)
        write("certificate", CERTIFICATE)
        write("profile", "client")
        write("not_after", "2099-01-01T00:00:00Z")
    }

    @After fun removeKeystore() = Security.removeProvider("AndroidKeyStore")

    private fun write(name: String, value: String) =
        store.write(SecureKeystoreStore.accountScope("account"), "fuzevpn.openvpn.$ID.$name", value)

    private fun read(name: String) = store.read(SecureKeystoreStore.accountScope("account"), "fuzevpn.openvpn.$ID.$name")

    private fun status() = runBlocking { controller.certificateStatus("account", "device") }

    private fun reconnect() = runBlocking { controller.reconnectLocal("account", "device") }.messageCode()

    private fun codeOf(block: suspend () -> Unit) =
        assertThrows(VpnNativeException::class.java) { runBlocking { block() } }.code

    @Test fun aHeldKeyLeavesItsValidCertificateAsItIs() {
        assertEquals("valid", status().status)
        assertEquals(CSR, runBlocking { controller.getOrCreateCsr("account", "device") })
        // This bench has no native Core: the local restart got through its checks.
        assertEquals("openvpn_core_unavailable", reconnect())
    }

    @Test fun bothGenerationsKeepTheirStoredAliasesAndFingerprintBytes() {
        assertEquals("account_" + sha256("account").take(48), SecureKeystoreStore.accountScope("account"))
        fun checkIdentity(generation: String, csr: String) {
            val components = listOf(generation, csr, CERTIFICATE, "client", "legacy_ipv4_network_v1")
            val expected = sha256(components.joinToString("\u0000", postfix = "\u0000"))
            assertEquals(expected, controller.existingIdentityFingerprint("account", "device"))
            assertEquals("valid", status().status)
        }
        checkIdentity("a", CSR)
        LostKeyKeystore.hold("$ALIAS.b")
        write("active_generation", "b")
        write("b.csr", PENDING_CSR)
        write("b.certificate", CERTIFICATE)
        write("b.profile", "client")
        write("b.not_after", "2099-01-01T00:00:00Z")
        checkIdentity("b", PENDING_CSR)
    }

    @Test fun aLostKeyMakesItsValidCertificateDueForRenewal() {
        LostKeyKeystore.lose(ALIAS)
        val status = status()
        assertEquals("expiring", status.status)
        assertEquals(true, status.renewalDue)
        assertTrue("a certificate without its key proves nothing", status.renewalRequired)
        // The tile, a recovery and a system restore ask for the renewal instead of failing for good.
        assertEquals("openvpn_renewal_required", reconnect())
        assertEquals("openvpn_renewal_required",
            runBlocking { controller.reconnectLocal("account", "device", acceptDue = true) }.messageCode())
    }

    // Its renewal impossible for now, a certificate that is due but held and not expired still starts Core;
    // the renewal stays pending.
    @Test fun aDueCertificateStartsOnlyWhenItIsAccepted() {
        prepareRenewal()
        val status = status()
        assertTrue(status.renewalDue)
        assertFalse(status.renewalRequired)
        assertFalse(controller.peekRenewalRequired("account", "device"))
        assertEquals("openvpn_renewal_required", reconnect())
        assertEquals("openvpn_core_unavailable",
            runBlocking { controller.reconnectLocal("account", "device", acceptDue = true) }.messageCode())
        assertEquals("b", read("renewal_pending"))
        assertEquals(PENDING_CSR, read("b.csr"))
    }

    // Refused by the server, a certificate no longer starts Core once it is due: only its renewal is left.
    // Accepted since (a subscription interrupted for a while), it is as good as any other again; it stayed
    // refused until the process ended, and an API out of reach then left the phone without traffic.
    @Test fun aCertificateTheServerAcceptedAgainIsRefusedNoLonger() {
        coreReports("error", "openvpn_auth_failed")
        prepareRenewal()
        assertTrue(status().renewalRequired)
        coreReports("connected")
        assertTrue(status().renewalDue)
        assertFalse(status().renewalRequired)
        assertEquals("openvpn_core_unavailable",
            runBlocking { controller.reconnectLocal("account", "device", acceptDue = true) }.messageCode())
        coreReports("error", "tls_certificate_revoked")
        assertTrue(status().renewalRequired)
        // Another certificate accepted says nothing of this one.
        coreReports("connected", notAfter = "2098-01-01T00:00:00Z")
        assertTrue(status().renewalRequired)
    }

    /** What Core reports of a session started with this identity, which this bench has no Core to start. */
    private fun coreReports(state: String, reason: String = "", notAfter: String = "2099-01-01T00:00:00Z") {
        val network = TunnelNetworkSpec.ipv4("10.20.0.3/32", listOf("0.0.0.0/0"))
        val callback = call("nativeCallback", controller.sessionGeneration, identity(), network, Instant.parse(notAfter), OpenVpnPkiAnswers())
        (callback as OpenVpnNative.Callback).onNativeState(state, reason)
    }

    private fun call(name: String, vararg arguments: Any) = OpenVpnController::class.java.declaredMethods
        .single { it.name == name }.apply { isAccessible = true }.invoke(controller, *arguments)

    private fun identity() = call("identityForGeneration", "account", "device", IdentityGeneration.LEGACY)!!

    private fun field(name: String) = OpenVpnController::class.java.getDeclaredField(name).apply { isAccessible = true }

    // Refused because a tunnel is up, a cleanup leaves that tunnel as it is: its connection is still proven.
    @Test fun aCleanupRefusedByATunnelKeepsTheProofOfItsConnection() {
        fun proof() = runCatching { controller.currentConnectionIdentityFingerprint("account", "device") }
            .getOrElse { (it as VpnNativeException).code }
        for ((case, cleanup) in mapOf<String, suspend () -> Unit>(
            "another device" to { controller.clearIdentity("account", "other") },
            "the account" to { controller.clearAccountIdentity("account") },
        )) {
            // As a start leaves them once Core has proven the connection.
            field("activeSession").set(controller, identity())
            field("nativeHandle").set(controller, 1L)
            field("connectionIdentity").set(controller, CurrentOpenVpnConnectionIdentity("account", "device", ALIAS, "a",
                controller.sessionGeneration, "proven", confirmed = true))
            assertEquals(case, "proven", proof())
            assertEquals(case, "openvpn_identity_in_use", codeOf(cleanup))
            assertEquals(case, "proven", proof())
            assertEquals(case, CSR, read("csr"))
        }
        // Accepted, it withdraws that proof with the identity.
        field("nativeHandle").set(controller, 0L)
        runBlocking { controller.clearIdentity("account", "device") }
        assertNull(field("connectionIdentity").get(controller))
        assertNull(read("csr"))
    }

    // Both are in the profile already: an activation stores them there alone, and erases the copies an earlier
    // version made.
    @Test fun anActivationKeepsNoSecondCopyOfItsAuthorityNorOfItsClientSecret() {
        fun copies() = listOf(read("ca"), read("tls_crypt_v2"))
        fun copiedByAnEarlierVersion() {
            write("ca", "former-ca")
            write("tls_crypt_v2", "former-secret")
        }
        val profile = activation("account", "device").toCanonicalProfile()
        copiedByAnEarlierVersion()
        call("persistActivation", identity(), profile, false, RelatedRecords())
        assertEquals(listOf(null, null), copies())
        assertEquals(profile.canonical, read("profile"))
        assertTrue(profile.canonical.contains(CERTIFICATE) && profile.canonical.contains("client-secret"))
        copiedByAnEarlierVersion()
        runBlocking { controller.clearIdentity("account", "device") }
        assertEquals(listOf(null, null), copies())
    }

    private fun activation(accountId: String, deviceId: String) = OpenVpnController.OpenVpnActivation.from(mapOf(
        "device_id" to deviceId, "certificate_pem" to CERTIFICATE, "ca_certificate_pem" to CERTIFICATE,
        "tls_crypt_v2_client_key" to "client-secret", "endpoint" to "198.51.100.1", "address" to "10.20.0.3/32",
        "dns" to listOf("1.1.1.1"), "server_name" to "frankfurt-01.openvpn.fuzevpn.internal", "remote_cert_tls_server" to true,
        "ciphers" to listOf("AES-256-GCM"), "not_after" to "2099-01-01T00:00:00Z"), accountId, deviceId)

    // One rule for the identity that is stored and for the activation that fills it.
    @Test fun anUnsafeIdentifierNamesNoIdentityAndActivatesNothing() {
        for (unsafe in listOf("a\nb", "a\rb", "a\u0000b", " ", "", "a".repeat(129))) {
            assertEquals("invalid_device_id", codeOf { controller.certificateStatus("account", unsafe) })
            assertEquals("invalid_account_id", codeOf { activation(unsafe, "device") })
        }
        for (unsafe in listOf("a\nb", "a\rb", "a\u0000b")) {
            assertEquals("invalid_device_id", codeOf { activation("account", unsafe) })
        }
        val longest = "a".repeat(128)
        assertEquals("missing", runBlocking { controller.certificateStatus("account", longest) }.status)
        assertEquals(CERTIFICATE, activation(longest, longest).certificatePem)
    }

    private fun prepareRenewal() {
        LostKeyKeystore.hold("$ALIAS.b")
        write("b.csr", PENDING_CSR)
        write("renewal_pending", "b")
    }

    // Each access to the encrypted storage or to the Keystore fails once, alone, as for a moment: whatever the
    // step, a recovery is told to try again, never that the identity, its profile or its network is lost.
    @Test fun oneBusyAccessNeverLooksLikeALostIdentity() {
        write("network", TunnelNetworkSpec.ipv4("10.20.0.3/32", listOf("0.0.0.0/0")).encode())
        val steps = mapOf<String, suspend () -> String?>(
            "identity" to { controller.existingIdentityFingerprint("account", "device"); null },
            "certificate" to { controller.certificateStatus("account", "device"); null },
            "tile" to { controller.peekRenewalRequired("account", "device"); null },
            "restart" to { controller.reconnectLocal("account", "device").messageCode().takeIf { it != "openvpn_core_unavailable" } },
        )
        for ((step, run) in steps) {
            val reached = eachBusyAccess(run) { rank, outcome ->
                val code = outcome.getOrElse { transientStartFailure(it) ?: "final: $it" }
                assertTrue("$step, access $rank: $code", code == null || code == "secure_storage_read_failed")
            }
            assertTrue("$step: only $reached accesses", reached >= 3)
            assertNull(step, runBlocking { run() })
        }
    }

    // Asked again after a short wait, that one failure is not even seen, by any step.
    @Test fun oneBusyAccessIsAskedAgain() {
        write("network", TunnelNetworkSpec.ipv4("10.20.0.3/32", listOf("0.0.0.0/0")).encode())
        val waits = mutableListOf<Long>()
        val patient = OpenVpnController(context, StoragePatience(mayWait = { true }, wait = { waits += it }))
        prepareRenewal()
        val steps = mapOf<String, suspend () -> Any?>(
            "identity" to { patient.existingIdentityFingerprint("account", "device") },
            "certificate" to { patient.certificateStatus("account", "device").run { listOf(status, renewalDue, renewalRequired) } },
            "tile" to { patient.peekRenewalRequired("account", "device") },
            "restart" to { patient.reconnectLocal("account", "device", acceptDue = true).messageCode() },
            "request" to { patient.getOrCreateCsr("account", "device") },
            "renewal request" to { patient.getOrCreateCsr("account", "device", renewal = true) },
        )
        for ((step, run) in steps) {
            val expected = runBlocking { run() }
            waits.clear()
            val reached = eachBusyAccess(run) { rank, outcome -> assertEquals("$step, access $rank", expected, outcome.getOrThrow()) }
            assertTrue("$step reaches no Keystore", reached > 0)
            // A certificate that Android could not read is null: it is refused as the key would be.
            assertEquals("$step: one short wait each time", List(waits.size) { StoragePatience.PAUSES_MS.first() }, waits)
            assertEquals(step, reached, waits.size)
        }
        write("revocation_pending", "a".repeat(64))
        waits.clear()
        LostKeyKeystore.busyAt = 1
        assertTrue(patient.isRevocationBlocked("account", "device"))
        assertEquals("the marker is read again", StoragePatience.PAUSES_MS.take(1), waits)
    }

    // Built without a word about its patience, as the app does: neither its store nor its key ends anything for one refusal.
    @Test fun theControllerOfTheAppAsksAgainABusyKeystore() {
        suspend fun status() = OpenVpnController(context).certificateStatus("account", "device").status
        assertEquals("valid", runBlocking { status() })
        val reached = eachBusyAccess({ status() }) { rank, outcome -> assertEquals("access $rank", "valid", outcome.getOrThrow()) }
        assertTrue("only $reached accesses", reached >= 3)
    }

    // A damaged key that nothing proves lost yet: the store, whose key is another one, answers in between, and each look at
    // that key waited again for as long as an outage.
    @Test fun aDamagedKeyNotProvenLostCostsItsWaitsOnlyOnce() {
        LostKeyKeystore.generates = true
        LostKeyKeystore.damaged[ALIAS] = null
        val waits = mutableListOf<Long>()
        val patient = OpenVpnController(context, StoragePatience({ true }) { waits += it })
        repeat(5) { assertEquals("secure_storage_read_failed", codeOf { patient.certificateStatus("account", "device") }) }
        assertEquals(StoragePatience.PAUSES_MS, waits)
    }

    // The request of a renewal that begins: its key is made, read back, then signs. Android answers null for a
    // certificate that it could not read: taken for a key that it could not make, that ended the renewal.
    @Test fun oneBusyAccessNeverEndsANewRequest() {
        LostKeyKeystore.generates = true
        suspend fun request(): String {
            LostKeyKeystore.lose("$ALIAS.b")
            store.updateAtomically(SecureKeystoreStore.accountScope("account"), emptyMap(),
                setOf("fuzevpn.openvpn.$ID.b.csr", "fuzevpn.openvpn.$ID.renewal_pending"))
            return OpenVpnController(context, StoragePatience({ true }) { }).getOrCreateCsr("account", "device", renewal = true)
        }
        fun assertRequested(step: String, outcome: Result<Any?>) {
            assertEquals(step, outcome.getOrThrow(), read("b.csr"))
            assertEquals(step, "b", read("renewal_pending"))
            assertNotNull(step, LostKeyKeystore.keys["$ALIAS.b"])
        }
        val reached = eachBusyAccess({ request() }) { rank, outcome -> assertRequested("access $rank", outcome) }
        assertTrue("only $reached accesses", reached > 5)
        LostKeyKeystore.refusedSignatures = 1
        assertRequested("signature", runCatching { runBlocking { request() } })
        assertEquals("the signature was not refused", 0, LostKeyKeystore.refusedSignatures)
    }

    // The same once the key is really lost, which a renewal alone repairs: one access refused at that moment
    // answered « held », and the next step then ended the recovery for good.
    @Test fun oneBusyAccessNeverEndsTheRepairOfALostKey() {
        write("network", TunnelNetworkSpec.ipv4("10.20.0.3/32", listOf("0.0.0.0/0")).encode())
        LostKeyKeystore.lose(ALIAS)
        eachBusyAccess({ controller.existingIdentityFingerprint("account", "device") }) { rank, outcome ->
            outcome.exceptionOrNull()?.let {
                assertEquals("identity, access $rank: $it", "secure_storage_read_failed", transientStartFailure(it))
            }
        }
        eachBusyAccess({ controller.certificateStatus("account", "device") }) { rank, outcome ->
            outcome.onFailure { assertEquals("certificate, access $rank: $it", "secure_storage_read_failed", transientStartFailure(it)) }
                .onSuccess { assertTrue("certificate, access $rank: ${it.status} for a lost key", it.renewalRequired) }
        }
    }

    /** Runs [step] once per access to the Keystore it makes, that access failing, then [check]; returns their number. */
    private fun <T> eachBusyAccess(step: suspend () -> T, check: (Int, Result<T>) -> Unit): Int {
        var rank = 0
        while (true) {
            LostKeyKeystore.busyAt = ++rank
            val outcome = runCatching { runBlocking { step() } }
            val reached = LostKeyKeystore.busyAt == 0
            LostKeyKeystore.busyAt = 0
            check(rank, outcome)
            if (!reached) return rank - 1
        }
    }

    // The server may have issued the certificate of a pending key already, and answers its CSR again: a
    // Keystore that fails for a moment never replaces that key, which cost one more key and certificate.
    @Test fun oneBusyAccessNeverReplacesThePendingRenewalKey() {
        prepareRenewal()
        val key = LostKeyKeystore.keys["$ALIAS.b"]
        val reached = eachBusyAccess({ controller.getOrCreateCsr("account", "device", renewal = true) }) { rank, outcome ->
            outcome.exceptionOrNull()?.let { assertTrue("access $rank: $it", it.isTransientStorageFailure()) }
            outcome.getOrNull()?.let { assertEquals("access $rank", PENDING_CSR, it) }
            assertEquals("access $rank dropped the pending CSR", PENDING_CSR, read("b.csr"))
            assertTrue("access $rank dropped the pending key", key === LostKeyKeystore.keys["$ALIAS.b"])
        }
        assertTrue("only $reached accesses", reached >= 5)
        // The pending key really lost: a new one takes its place, which this bench cannot generate.
        LostKeyKeystore.lose("$ALIAS.b")
        assertEquals("openvpn_key_generation_failed",
            codeOf { controller.getOrCreateCsr("account", "device", renewal = true) })
        assertNull(read("b.csr"))
        assertEquals("the active identity is never touched", CSR, read("csr"))
    }

    // An unreadable marker blocks as a revocation, unless its storage only failed for a moment.
    @Test fun aBusyStorageIsNotARevocation() {
        assertFalse(controller.isRevocationBlocked("account", "device"))
        write("revocation_pending", "a".repeat(64))
        LostKeyKeystore.busyAt = 1
        val failure = assertThrows(Exception::class.java) { controller.isRevocationBlocked("account", "device") }
        assertEquals("secure_storage_read_failed", transientStartFailure(failure))
        assertTrue(controller.isRevocationBlocked("account", "device"))
        LostKeyKeystore.lose(STORAGE_ALIAS)
        assertTrue("its key lost, the marker is never read again", controller.isRevocationBlocked("account", "device"))
    }

    // The tile, a recovery and a system restore name the identity before they renew it.
    @Test fun anIdentityKeepsItsNameWithoutItsKey() {
        val named = controller.existingIdentityFingerprint("account", "device")
        LostKeyKeystore.lose(ALIAS)
        assertEquals(named, controller.existingIdentityFingerprint("account", "device"))
    }

    // Another key in its place is no loss: that certificate still does not name this device.
    @Test fun aCertificateOfAnotherKeyIsStillRefused() {
        val other = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        LostKeyKeystore.certificates[ALIAS] = object : Certificate("X.509") {
            override fun getEncoded() = ByteArray(0)
            override fun verify(key: java.security.PublicKey?) = Unit
            override fun verify(key: java.security.PublicKey?, provider: String?) = Unit
            override fun toString() = "other"
            override fun getPublicKey() = other.public
        }
        assertEquals("openvpn_certificate_identity_mismatch",
            codeOf { controller.existingIdentityFingerprint("account", "device") })
    }

    // Present but damaged, a key refuses each use with the error of a busy Keystore: « try again » had no end, and
    // the certificate was never renewed. It is lost once Android names it so, or once a later process finds the same.
    @Test fun aDamagedKeyIsRenewedLikeALostOne() {
        val named = controller.existingIdentityFingerprint("account", "device")
        for ((case, damage) in mapOf<String, () -> Unit>(
            "named by Android" to { LostKeyKeystore.damaged[ALIAS] = KeyPermanentlyInvalidatedException() },
            "found by two processes" to { LostKeyKeystore.damaged[ALIAS] = null; foundByAnEarlierProcess(ALIAS) },
        )) {
            LostKeyKeystore.hold(ALIAS)
            LostKeyKeystore.generates = true
            damage()
            assertEquals(case, named, controller.existingIdentityFingerprint("account", "device"))
            assertEquals(case, "expiring", status().status)
            assertTrue(case, status().renewalRequired)
            assertEquals(case, "openvpn_renewal_required", reconnect())
            // The proof is kept: the next steps ask nothing more of that key.
            val asked = LostKeyKeystore.damagedAsked
            assertTrue(case, status().renewalRequired)
            assertEquals(case, asked, LostKeyKeystore.damagedAsked)
            assertNull("$case: the trial key is left behind", LostKeyKeystore.keys[TRIAL_ALIAS])
            assertEquals("$case: only a renewal replaces the identity", CSR, read("csr"))
            evidence().edit().clear().commit()
        }
    }

    // The key of a renewal under way, damaged before its certificate came: another one takes its place.
    @Test fun aDamagedPendingKeyIsReplaced() {
        prepareRenewal()
        LostKeyKeystore.generates = true
        LostKeyKeystore.damaged["$ALIAS.b"] = null
        val doubtful = codeOf { controller.getOrCreateCsr("account", "device", renewal = true) }
        assertEquals("nothing proves the loss yet", "secure_storage_read_failed", doubtful)
        assertEquals(PENDING_CSR, read("b.csr"))
        foundByAnEarlierProcess("$ALIAS.b")
        val request = runBlocking { controller.getOrCreateCsr("account", "device", renewal = true) }
        assertNotEquals(PENDING_CSR, request)
        assertEquals(request, read("b.csr"))
        assertFalse("$ALIAS.b" in LostKeyKeystore.damaged)
        assertFalse("the new key inherits the finding", evidence().contains(finding("$ALIAS.b")))
        assertEquals("the active identity is never touched", CSR, read("csr"))
    }

    // Found unusable once, by an earlier process, then it signed: another failure, long after, proves nothing.
    @Test fun aKeyThatSignedSinceItWasFoundUnusableIsNotLost() {
        LostKeyKeystore.generates = true
        foundByAnEarlierProcess(ALIAS)
        store.delete(SecureKeystoreStore.accountScope("account"), "fuzevpn.openvpn.$ID.csr")
        runBlocking { controller.getOrCreateCsr("account", "device") } // signed by that very key
        assertFalse(evidence().contains(finding(ALIAS)))
        LostKeyKeystore.damaged[ALIAS] = null
        assertEquals("secure_storage_read_failed", codeOf { controller.certificateStatus("account", "device") })
        LostKeyKeystore.damaged.clear()
        assertEquals("valid", status().status)
        assertEquals("openvpn_core_unavailable", reconnect())
    }

    // Read, but never signing: Android can hand out a damaged key and refuse only what is asked of it. That read proves
    // nothing, or each process would forget what the earlier one found and the key would never be replaced.
    @Test fun aKeyThatIsReadButNeverSignsIsStillProvenLost() {
        LostKeyKeystore.generates = true
        LostKeyKeystore.unusable += ALIAS
        foundByAnEarlierProcess(ALIAS)
        assertEquals("the key is read", "valid", status().status)
        store.delete(SecureKeystoreStore.accountScope("account"), "fuzevpn.openvpn.$ID.csr")
        assertEquals("openvpn_csr_generation_failed", codeOf { controller.getOrCreateCsr("account", "device") })
        assertTrue("found by two processes", ALIAS in LostKeyKeystore.unusable)
        val request = runBlocking { controller.getOrCreateCsr("account", "device") }
        assertEquals(request, read("csr"))
        assertFalse("the key was not replaced", ALIAS in LostKeyKeystore.unusable)
    }

    // Any doubt keeps the key: nothing but a failure so far, or a Keystore that refuses the trial key as well.
    @Test fun aKeyThatMayServeAgainIsNeverTakenForALostOne() {
        for ((case, doubt) in mapOf<String, () -> Unit>(
            "one process" to { LostKeyKeystore.damaged[ALIAS] = null },
            "the whole Keystore refuses" to { LostKeyKeystore.damaged[ALIAS] = KeyPermanentlyInvalidatedException(); LostKeyKeystore.generates = false },
        )) {
            LostKeyKeystore.generates = true
            doubt()
            repeat(2) { assertEquals(case, "secure_storage_read_failed", codeOf { controller.certificateStatus("account", "device") }) }
            assertEquals(case, "secure_storage_read_failed", codeOf { controller.reconnectLocal("account", "device") })
            LostKeyKeystore.damaged.clear()
            assertEquals(case, "valid", status().status)
            evidence().edit().clear().commit()
        }
    }

    private fun evidence() = context.getSharedPreferences("fuzevpn.privacy.v1", Context.MODE_PRIVATE)

    private fun finding(alias: String) = "openvpn_key_unusable.${sha256(alias).take(16)}"

    private fun foundByAnEarlierProcess(alias: String) = evidence().edit().putString(finding(alias), "earlier process").commit()

    // Only Android's answer that it holds no such key proves the loss: a Keystore that fails for a moment
    // must not replace a key it still holds.
    @Test fun anUnreadableKeystoreDoesNotReplaceTheKeyItHolds() {
        LostKeyKeystore.unreadable = ALIAS
        // Told apart from a lost key (openvpn_identity_unavailable) and from a held one: a recovery tries again.
        assertEquals("secure_storage_read_failed", codeOf { controller.certificateStatus("account", "device") })
        assertEquals("secure_storage_read_failed",
            codeOf { controller.existingIdentityFingerprint("account", "device") })
        assertEquals("secure_storage_read_failed", codeOf { controller.reconnectLocal("account", "device") })
        LostKeyKeystore.unreadable = null
        assertEquals("valid", status().status)
        assertEquals("openvpn_core_unavailable", reconnect())
    }

    // No certificate was ever received for that key, so there is none to renew: a new key takes its place.
    @Test fun aKeyLostBeforeItsFirstCertificateIsPreparedAgain() {
        store.delete(SecureKeystoreStore.accountScope("account"), "fuzevpn.openvpn.$ID.certificate")
        LostKeyKeystore.unreadable = ALIAS
        runCatching { runBlocking { controller.getOrCreateCsr("account", "device") } }
        assertEquals("a key that cannot be read for a moment is kept", CSR, read("csr"))
        LostKeyKeystore.unreadable = null
        LostKeyKeystore.lose(ALIAS)
        assertEquals("missing", status().status)
        // Android's key generator is not on this bench: asking it for one is the proof.
        assertEquals("openvpn_key_generation_failed", codeOf { controller.getOrCreateCsr("account", "device") })
        assertNull(read("csr"))
    }

    // With a certificate, only a renewal may replace the key: the identity stays whole until then.
    @Test fun aKeyLostUnderACertificateIsNeverReplacedOutsideARenewal() {
        LostKeyKeystore.lose(ALIAS)
        assertEquals("openvpn_identity_unavailable", codeOf { controller.getOrCreateCsr("account", "device") })
        assertEquals(CSR, read("csr"))
        assertNotNull(read("certificate"))
    }

    private class StoredContext : ContextWrapper(null) {
        private val files = mutableMapOf<String, SharedPreferences>()
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = files.getOrPut(name) { Preferences() }
    }

    private companion object {
        const val STORAGE_ALIAS = "fuzevpn.android.aesgcm.v1"
        const val TRIAL_ALIAS = "fuzevpn.ovpn.trial"
        const val CSR = "-----BEGIN CERTIFICATE REQUEST-----\ntest\n-----END CERTIFICATE REQUEST-----"
        const val PENDING_CSR = "-----BEGIN CERTIFICATE REQUEST-----\npending\n-----END CERTIFICATE REQUEST-----"
        fun sha256(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val ID = sha256("device").take(40)
        val ALIAS = "fuzevpn.ovpn.${sha256("account").take(32)}.$ID"

        // Throwaway self-signed P-256 certificate, valid from 2026-01-01 to 2099-01-01 (UTC).
        val CERTIFICATE = """
            -----BEGIN CERTIFICATE-----
            MIIBiTCCAS+gAwIBAgIUM9ltmFr2XZpdAjiPmLHnaq1wPNkwCgYIKoZIzj0EAwIw
            GTEXMBUGA1UEAwwOZGV2aWNlLWZpeHR1cmUwIBcNMjYwMTAxMDAwMDAwWhgPMjA5
            OTAxMDEwMDAwMDBaMBkxFzAVBgNVBAMMDmRldmljZS1maXh0dXJlMFkwEwYHKoZI
            zj0CAQYIKoZIzj0DAQcDQgAEAaGJsFZgOc3Gpcq2NqK2ta8FMQmWJ1ztFZnpWe3I
            WZTyp84McCiIY4bVJMiGr0ZJF4b/Q/Poy95Xuc+kEQ75p6NTMFEwHQYDVR0OBBYE
            FFV188pOwdDSL3N2KKxdKWvksS/tMB8GA1UdIwQYMBaAFFV188pOwdDSL3N2KKxd
            KWvksS/tMA8GA1UdEwEB/wQFMAMBAf8wCgYIKoZIzj0EAwIDSAAwRQIhANQnlzxx
            E2rn5vP3O8p/+7/6YOfpx8WStaN6F5qNt9eHAiALUaNDgtcpQEpqouRmEXaWmVlV
            O0cV3cvj2MN5XnbAsA==
            -----END CERTIFICATE-----
        """.trimIndent()
        val DEVICE = CertificateFactory.getInstance("X.509").generateCertificate(CERTIFICATE.byteInputStream())
    }

    private class LostKeyProvider : Provider("AndroidKeyStore", 1.0, "synthetic") {
        init {
            put("KeyStore.AndroidKeyStore", LostKeyKeystore::class.java.name)
            put("KeyPairGenerator.EC", LostKeyGenerator::class.java.name)
        }
    }

    private class SigningKey(private val key: ECPrivateKey, private val alias: String) : ECPrivateKey by key {
        override fun getS(): BigInteger {
            if (alias in LostKeyKeystore.unusable) throw InvalidKeyException("damaged")
            if (LostKeyKeystore.refusedSignatures > 0) { LostKeyKeystore.refusedSignatures--; throw ProviderException("busy") }
            return key.s
        }
    }

    /** Android's key generator, which this bench has only once [LostKeyKeystore.generates] says so. */
    class LostKeyGenerator : KeyPairGeneratorSpi() {
        private lateinit var alias: String
        override fun initialize(size: Int, random: SecureRandom?) = Unit
        override fun initialize(parameters: AlgorithmParameterSpec, random: SecureRandom?) {
            alias = (parameters as KeyGenParameterSpec).keystoreAlias
        }
        override fun generateKeyPair(): KeyPair {
            if (!LostKeyKeystore.generates) throw ProviderException("no key generator")
            LostKeyKeystore.hold(alias)
            return KeyPair(DEVICE.publicKey, LostKeyKeystore.keys[alias] as PrivateKey)
        }
    }

    /** As AndroidKeyStore: no key gives null, a failing Keystore throws, or gives null for a certificate. */
    class LostKeyKeystore : KeyStoreSpi() {
        override fun engineGetKey(alias: String, password: CharArray?): Key? {
            if (busy() || alias == unreadable) throw UnrecoverableKeyException("busy")
            if (alias in damaged) {
                damagedAsked++
                throw UnrecoverableKeyException("damaged").apply { damaged[alias]?.let(::initCause) }
            }
            return keys[alias].let { if (it is ECPrivateKey) SigningKey(it, alias) else it }
        }
        override fun engineGetCertificate(alias: String): Certificate? = if (busy()) null else certificates[alias]
        override fun engineGetCertificateChain(alias: String): Array<Certificate>? = null
        override fun engineGetCreationDate(alias: String): Date? = null
        override fun engineSetKeyEntry(alias: String, key: Key?, password: CharArray?, chain: Array<out Certificate>?) = Unit
        override fun engineSetKeyEntry(alias: String, key: ByteArray?, chain: Array<out Certificate>?) = Unit
        override fun engineSetCertificateEntry(alias: String, certificate: Certificate?) = Unit
        override fun engineDeleteEntry(alias: String) = lose(alias)
        override fun engineAliases(): Enumeration<String> = Collections.enumeration(keys.keys)
        override fun engineContainsAlias(alias: String) = alias in keys
        override fun engineSize() = keys.size
        override fun engineIsKeyEntry(alias: String) = alias in keys
        override fun engineIsCertificateEntry(alias: String) = false
        override fun engineGetCertificateAlias(certificate: Certificate?): String? = null
        override fun engineStore(stream: OutputStream?, password: CharArray?) = Unit
        override fun engineLoad(stream: InputStream?, password: CharArray?) = Unit

        companion object {
            val keys = mutableMapOf<String, Key>()
            val certificates = mutableMapOf<String, Certificate>()
            var unreadable: String? = null
            /** The aliases still listed whose key refuses to serve, with what Android says of it; null: nothing. */
            val damaged = mutableMapOf<String, Throwable?>()
            /** The aliases whose key is still handed out, but refuses each signature. */
            val unusable = mutableSetOf<String>()
            var generates = false
            /** The next signatures that the Keystore refuses. */
            var refusedSignatures = 0
            var damagedAsked = 0
            /** Rank, from now on, of the one access that fails; 0: none (it stays above 0 while never reached). */
            var busyAt = 0

            private fun busy() = busyAt > 0 && --busyAt == 0

            fun reset() {
                keys.clear(); certificates.clear(); damaged.clear(); unusable.clear()
                unreadable = null; generates = false; refusedSignatures = 0; damagedAsked = 0; busyAt = 0
            }

            // The certificate alone is compared: any P-256 key stands for its private half.
            fun hold(alias: String) {
                damaged.remove(alias)
                unusable.remove(alias)
                keys[alias] = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair().private
                certificates[alias] = DEVICE
            }

            fun lose(alias: String) { keys.remove(alias); certificates.remove(alias); damaged.remove(alias) }
        }
    }
}
