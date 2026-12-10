package com.fuzevpn.android.openvpn

import com.fuzevpn.android.VpnNativeException
import java.io.File
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 9/12, B7: the certificate the server issued for this device's key. Its notBefore is the
 * server's to judge, with its own clock: a device clock behind the signer's refused a fresh
 * certificate as another identity's (« Identité OpenVPN incohérente »), a renewal included, until
 * that clock passed it. The key and the expiry are still judged on the device.
 */
class OpenVpnDeviceCertificateTest {
    private val device = certificate(DEVICE_PEM)
    private val notBefore: Instant = device.notBefore.toInstant()
    private val notAfter: Instant = device.notAfter.toInstant()

    private fun judged(pem: String, now: Instant) = OpenVpnController.unexpiredCertificateNotAfter(pem, device, now)

    @Test fun aCertificateNotYetValidOnTheDevicesClockStillProvesItsKey() {
        assertEquals(Instant.parse("2030-01-01T00:00:00Z"), notBefore)
        for (now in listOf(notBefore.minusSeconds(3_600), notBefore.minusMillis(1), notBefore, notBefore.plusSeconds(60))) {
            assertEquals("$now", notAfter, judged(DEVICE_PEM, now))
        }
    }

    // Valid up to its notAfter's own instant, as X509Certificate.checkValidity.
    @Test fun anExpiredCertificateIsStillRefused() {
        assertEquals(Instant.parse("2030-04-01T00:00:00Z"), notAfter)
        assertEquals(notAfter, judged(DEVICE_PEM, notAfter))
        assertNull(judged(DEVICE_PEM, notAfter.plusMillis(1)))
        assertNull(judged(DEVICE_PEM, notAfter.plusSeconds(86_400)))
    }

    @Test fun aCertificateOfAnotherKeyOrAnUnreadableOneIsRefusedWhateverTheClock() {
        for (now in listOf(notBefore.minusSeconds(60), notBefore.plusSeconds(60))) {
            assertNull("$now", judged(OTHER_PEM, now))
            assertNull("$now", judged("-----BEGIN CERTIFICATE-----\ntest\n-----END CERTIFICATE-----", now))
            assertNull("$now", judged("", now))
        }
        // The other certificate is well formed: only its key differs.
        assertEquals(notAfter, OpenVpnController.unexpiredCertificateNotAfter(OTHER_PEM, certificate(OTHER_PEM), notBefore))
    }

    // An activation whose not_after has passed is refused as expired before its certificate is read.
    @Test fun anActivationWhoseNotAfterHasPassedIsRefusedAsExpired() {
        val error = assertThrows(VpnNativeException::class.java) {
            OpenVpnController.OpenVpnActivation.from(activation("2000-01-01T00:00:00Z"), "account", "device")
        }
        assertEquals("openvpn_certificate_expired", error.code)
        assertEquals(Instant.parse("2099-01-01T00:00:00Z"),
            OpenVpnController.OpenVpnActivation.from(activation("2099-01-01T00:00:00Z"), "account", "device")
                .toCanonicalProfile().notAfter)
    }

    // The controller needs Keystore and JNI: both its starts judge the certificate through that rule
    // alone, never through X509Certificate.checkValidity, which also refuses a notBefore to come.
    @Test fun bothStartsJudgeTheCertificateThroughThatRuleAlone() {
        val source = listOf("src/main/kotlin", "android/app/src/main/kotlin")
            .map { File(it, "com/fuzevpn/android/openvpn/OpenVpnController.kt") }
            .first { it.isFile }
            .readText().replace("\r\n", "\n")
        assertTrue(source.contains("    private fun validatedCertificateNotAfter(\n        certificatePem: String,\n" +
            "        keyMaterial: KeyMaterial,\n    ): Instant? = unexpiredCertificateNotAfter(certificatePem, " +
            "keyMaterial.certificate, Instant.now())\n"))
        assertFalse(source.contains(".checkValidity("))
        val connect = source.substring(source.indexOf("suspend fun connect("), source.indexOf("suspend fun reconnectLocal("))
        val restart = source.substring(source.indexOf("suspend fun reconnectLocal("), source.indexOf("suspend fun disconnect("))
        assertTrue(connect.contains("validatedCertificateNotAfter(profile.certificatePem, existing.keyMaterial)"))
        assertTrue(restart.contains("validatedCertificateNotAfter(certificate, existing.keyMaterial)"))
    }

    private companion object {
        // Throwaway self-signed P-256 certificates, valid from 2030-01-01 to 2030-04-01 (UTC).
        val DEVICE_PEM = """
            -----BEGIN CERTIFICATE-----
            MIIBUjCB+qADAgECAgkAv8rzm+Y7CG8wCgYIKoZIzj0EAwIwHjEcMBoGA1UEAxMT
            ZnV6ZXZwbi10ZXN0LWRldmljZTAeFw0zMDAxMDEwMDAwMDBaFw0zMDA0MDEwMDAw
            MDBaMB4xHDAaBgNVBAMTE2Z1emV2cG4tdGVzdC1kZXZpY2UwWTATBgcqhkjOPQIB
            BggqhkjOPQMBBwNCAASZ8CM8yl28hrtBXPSnL7wUBbH5x+gvRD7/plV3fC1ImrJZ
            07341F11Y6bnMedU7I6Ujr50MWhnXs90QL9szR6toyEwHzAdBgNVHQ4EFgQUR9uu
            zcmzfkhWGDGuub0IaBOBNLowCgYIKoZIzj0EAwIDRwAwRAIgEMnUsQIkSi5x4csH
            gMZOMKp+2XdfXmxko6YPxnOHQTsCIDDpfxnbAtYdIbcCBV9j1NI7DHShjQYtnHab
            h+poYRR6
            -----END CERTIFICATE-----
        """.trimIndent()

        val OTHER_PEM = """
            -----BEGIN CERTIFICATE-----
            MIIBUDCB+KADAgECAgkAhfLuwZz+ggowCgYIKoZIzj0EAwIwHTEbMBkGA1UEAxMS
            ZnV6ZXZwbi10ZXN0LW90aGVyMB4XDTMwMDEwMTAwMDAwMFoXDTMwMDQwMTAwMDAw
            MFowHTEbMBkGA1UEAxMSZnV6ZXZwbi10ZXN0LW90aGVyMFkwEwYHKoZIzj0CAQYI
            KoZIzj0DAQcDQgAEJtdZmdJPp4biq82VVZ9VKXhfncXW3w8nKzNiyP6OhGUx1STm
            5nBoFHT3rGWx1ObdU1hmJuCGoGAYe2rk1JGBf6MhMB8wHQYDVR0OBBYEFI+FT/vU
            S4xt+a9R4CEwODx1Tez2MAoGCCqGSM49BAMCA0cAMEQCIAJ8tDFuKSogklRVNtum
            clRyJvqGlmFSNZAEIE+x7SaPAiAAjy/AmMgc6P49uqhqIlsuSLXgC7es9cFYjnX9
            CYzSHg==
            -----END CERTIFICATE-----
        """.trimIndent()

        fun certificate(pem: String) = CertificateFactory.getInstance("X.509")
            .generateCertificate(pem.byteInputStream(Charsets.US_ASCII)) as X509Certificate

        fun activation(notAfter: String) = mapOf<String, Any?>(
            "device_id" to "device", "certificate_pem" to "-----BEGIN CERTIFICATE-----\ntest\n-----END CERTIFICATE-----",
            "ca_certificate_pem" to "-----BEGIN CERTIFICATE-----\ntest\n-----END CERTIFICATE-----",
            "tls_crypt_v2_client_key" to "test", "endpoint" to "198.51.100.1", "address" to "10.20.0.3/32",
            "dns" to listOf("1.1.1.1"), "server_name" to "frankfurt-01.openvpn.fuzevpn.internal",
            "remote_cert_tls_server" to true, "ciphers" to listOf("AES-256-GCM"), "not_after" to notAfter,
        )
    }
}
