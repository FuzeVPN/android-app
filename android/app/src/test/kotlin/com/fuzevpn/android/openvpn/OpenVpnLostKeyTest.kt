package com.fuzevpn.android.openvpn

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.fuzevpn.android.SecureKeystoreStore
import com.fuzevpn.android.VpnNativeException
import com.fuzevpn.android.WireGuardWorkerFixture.Preferences
import java.io.InputStream
import java.io.OutputStream
import java.security.Key
import java.security.KeyPairGenerator
import java.security.KeyStoreSpi
import java.security.MessageDigest
import java.security.Provider
import java.security.Security
import java.security.UnrecoverableKeyException
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.util.Collections
import java.util.Date
import java.util.Enumeration
import javax.crypto.KeyGenerator
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test

/**
 * The real controller over a synthetic Keystore: Android has lost the P-256 key of an OpenVPN identity
 * whose certificate stays valid for a long time. Nothing in the application renews that certificate by
 * hand any more, so its next connection, tile start or recovery has to.
 */
class OpenVpnLostKeyTest {
    private val context = StoredContext()
    private val store = SecureKeystoreStore(context)
    private val controller = OpenVpnController(context)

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

    @Test fun aLostKeyMakesItsValidCertificateDueForRenewal() {
        LostKeyKeystore.lose(ALIAS)
        val status = status()
        assertEquals("expiring", status.status)
        assertEquals(true, status.renewalDue)
        // The tile, a recovery and a system restore ask for the renewal instead of failing for good.
        assertEquals("openvpn_renewal_required", reconnect())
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

    // Only Android's answer that it holds no such key proves the loss: a Keystore that fails for a moment
    // must not replace a key it still holds.
    @Test fun anUnreadableKeystoreDoesNotReplaceTheKeyItHolds() {
        LostKeyKeystore.unreadable = ALIAS
        assertEquals("valid", status().status)
        assertEquals("openvpn_identity_unavailable",
            codeOf { controller.existingIdentityFingerprint("account", "device") })
        LostKeyKeystore.unreadable = null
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
        const val CSR = "-----BEGIN CERTIFICATE REQUEST-----\ntest\n-----END CERTIFICATE REQUEST-----"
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
        init { put("KeyStore.AndroidKeyStore", LostKeyKeystore::class.java.name) }
    }

    /** As AndroidKeyStore: no key gives null, a failing Keystore throws. */
    class LostKeyKeystore : KeyStoreSpi() {
        override fun engineGetKey(alias: String, password: CharArray?): Key? =
            if (alias == unreadable) throw UnrecoverableKeyException("busy") else keys[alias]
        override fun engineGetCertificate(alias: String): Certificate? = certificates[alias]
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

            fun reset() { keys.clear(); certificates.clear(); unreadable = null }

            // The certificate alone is compared: any P-256 key stands for its private half.
            fun hold(alias: String) {
                keys[alias] = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair().private
                certificates[alias] = DEVICE
            }

            fun lose(alias: String) { keys.remove(alias); certificates.remove(alias) }
        }
    }
}
