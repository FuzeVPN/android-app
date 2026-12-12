package com.fuzevpn.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.util.Base64

class AmneziaParametersTest {
    private val header = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })
    private val publicKey = Base64.getEncoder().encodeToString(ByteArray(32) { (it + 1).toByte() })
    private val headerHex = "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"
    private val settings = mapOf<String, Any>(
        "S1" to 16, "S2" to 16, "S3" to 16, "S4" to 16,
        "H1" to "1", "H2" to "2", "H3" to "3", "H4" to "4",
        "HeaderProtectionKey" to header, "RandomTrailers" to true, "DisableCookies" to false,
    )

    private fun ready(dualStack: Boolean = false): Map<String, Any?> = mapOf(
        "account_id" to "account-a", "device_id" to "dev-test-01",
        "location_id" to "test-01", "location_name" to "Test",
        "schema_version" to 1, "protocol" to "amneziawg", "protocol_version" to "3.1",
        "state" to "ready", "endpoint" to "192.0.2.10:51821", "server_public_key" to publicKey,
        "ip_families" to if (dualStack) listOf("ipv4", "ipv6") else listOf("ipv4"),
        "addresses" to if (dualStack) listOf("10.240.0.2/32", "fd0d:295d:995b:1234::2/128") else listOf("10.240.0.2/32"),
        "allowed_ips" to if (dualStack) listOf("0.0.0.0/0", "::/0") else listOf("0.0.0.0/0"),
        "dns" to listOf("10.240.0.1"), "mtu" to 1280, "persistent_keepalive_seconds" to 25,
        "parameters" to settings,
    )

    private fun parse(values: Map<String, Any?>) = AmneziaParameters.parseRequest(values)

    private fun reject(values: Map<String, Any?>) {
        val error = assertThrows(IllegalArgumentException::class.java) { parse(values) }
        assertFalse(error.toString().contains(header))
    }

    private fun tile(request: WireGuardRequest) = QuickTileProfile(
        VpnProtocol.WIREGUARD, request.accountId, request.deviceId, request.locationId,
        request.locationName, wireGuardRequest = request,
    )

    @Test fun exactUapiAndDirectOnlyTransport() {
        val request = parse(ready())
        val parameters = requireNotNull(request.amnezia)
        assertEquals(1280, parameters.mtu)
        assertEquals(25, parameters.persistentKeepalive)
        assertEquals(
            "s1=16\ns2=16\ns3=16\ns4=16\nh1=1\nh2=2\nh3=3\nh4=4\n" +
                "header_protection_key=$headerHex\nrandom_trailers=1\ndisable_cookies=0\n",
            parameters.toUapi(),
        )
        assertEquals(WireGuardTransport.DIRECT, request.transport)
        for (transport in listOf(WireGuardTransport.AUTO, WireGuardTransport.STEALTH)) {
            assertThrows(IllegalArgumentException::class.java) { request.copy(transport = transport) }
        }
        assertThrows(IllegalArgumentException::class.java) { request.copy(amnezia = null) }
        assertThrows(IllegalArgumentException::class.java) { request.copy(endpoint = "192.0.2.10:51820") }
    }

    @Test fun schemaVersionProfileAndParameterTypesAreExact() {
        for (key in ready().keys) reject(ready() - key)
        for (key in settings.keys) reject(ready() + ("parameters" to settings - key))
        for (bad in listOf(
            "protocol" to "wireguard", "state" to "activating", "protocol_version" to 3.1,
            "protocol_version" to "3.0", "schema_version" to 1.0, "schema_version" to 2,
            "location_id" to "x", "device_id" to "dev.01", "account_id" to "../../file",
            "location_name" to "Test\n", "mtu" to 1420, "persistent_keepalive_seconds" to "25",
            "persistent_keepalive_seconds" to 0, "transport" to "direct", "private_key" to "unused",
        )) reject(ready() + bad)
        for (bad in listOf(
            "S1" to "16", "S2" to 16.0, "S3" to 1, "S4" to 17, "H1" to 1, "H2" to "1",
            "H3" to "3\n", "H4" to "04", "RandomTrailers" to "on", "DisableCookies" to true,
            "Jc" to 0, "ContentPaddingAddition" to 0,
        )) reject(ready() + ("parameters" to settings + bad))
    }

    @Test fun bothKeysRequireCanonicalStandardBase64And32NonzeroBytes() {
        for (bad in listOf(
            Base64.getEncoder().encodeToString(ByteArray(32)),
            Base64.getEncoder().encodeToString(ByteArray(31) { 1 }),
            header.dropLast(1), header.dropLast(2) + "9=", "-" + header.drop(1), header + "\n",
        )) {
            reject(ready() + ("server_public_key" to bad))
            reject(ready() + ("parameters" to settings + ("HeaderProtectionKey" to bad)))
        }
    }

    @Test fun endpointAndDnsRequireUnicastCanonicalIpv4AndTheNodePortIsFixed() {
        for (bad in listOf(
            "localhost", "127.0.0.1", "224.1.1.1", "255.255.255.255", "0.0.0.0",
            "192.0.02.1", "1.1.1.1\n", "fd00::2", "::::", "[::1]", "1.1.1.1:51821",
        )) {
            reject(ready() + ("endpoint" to "$bad:51821"))
            reject(ready() + ("dns" to listOf("10.240.0.1", bad)))
        }
        for (bad in listOf("192.0.2.10", "192.0.2.10:51820", "192.0.2.10:051821")) {
            reject(ready() + ("endpoint" to bad))
        }
        reject(ready() + ("dns" to emptyList<String>()))
        reject(ready() + ("dns" to List(9) { "10.240.0.1" }))
    }

    @Test fun assignedFamiliesPrivateAddressesAndFullRoutesMustMatch() {
        val dual = ready(true)
        reject(ready() + ("ip_families" to listOf("ipv6")))
        reject(ready() + ("allowed_ips" to listOf("10.0.0.0/8")))
        reject(ready() + ("addresses" to listOf("198.51.100.2/32")))
        reject(ready() + ("addresses" to listOf("10.240.0.2/24")))
        reject(dual + ("ip_families" to listOf("ipv4")))
        reject(dual + ("allowed_ips" to listOf("0.0.0.0/0")))
        for (bad in listOf("2001:db8::1/128", "fd00::2/64", "fd00::::2/128")) {
            reject(dual + ("addresses" to listOf("10.240.0.2/32", bad)))
        }
    }

    @Test fun tileRevalidatesReadyProfileAndCannotDowngradeToWireGuard() {
        for (dualStack in listOf(true, false)) {
            val request = parse(ready(dualStack) + mapOf("diagnostic_trace_id" to "trace", "diagnostic_span_id" to 2))
            assertEquals(dualStack, request.network.dualStack)
            val profile = tile(request)
            assertTrue(profile.amnezia)
            val encoded = profile.encode()
            val root = JSONObject(encoded)
            assertEquals("amneziawg", root.get("protocol"))
            assertFalse(root.has("wireguard") || root.has("diagnostic_trace_id") || root.has("diagnostic_span_id"))
            assertEquals(profile, QuickTileProfile.decode(encoded))
            assertNull(QuickTileProfile.decode(JSONObject(encoded).put("protocol", "wireguard").toString()))
            assertNull(QuickTileProfile.decode(JSONObject(encoded).put("state", "activating").toString()))
            assertNull(QuickTileProfile.decode(JSONObject(encoded).put("version", "1").toString()))
            assertNull(QuickTileProfile.decode(JSONObject(encoded).put("extra", "ignored").toString()))
            root.getJSONObject("parameters").put("S1", "16")
            assertNull(QuickTileProfile.decode(root.toString()))
        }
    }

    @Test fun resumeSurvivesProcessRestartOnlyWithMatchingIdentityAndRedactsSecrets() {
        val request = parse(ready(true))
        val profile = tile(request)
        var raw: String? = null
        fun registry() = SystemVpnResumeRegistry(
            readRaw = { raw }, writeRaw = { raw = it }, now = { Instant.parse("2026-09-09T12:00:00Z") },
        )
        val session = """{"access_token":"token-a","expires_at":"2027-01-02T03:04:05Z"}"""
        val identity = "a".repeat(64)
        val record = registry().arm(profile, session, identity)
        assertNull(registry().reserve(session, "b".repeat(64)))
        assertNull(registry().reserve(session.replace("token-a", "token-b"), identity))
        assertEquals(profile, registry().reserve(session, identity)?.profile)
        assertNull(registry().reserve(session, identity))
        assertEquals(profile, registry().complete(session, identity)?.profile)
        for (item in listOf(request.amnezia, request, profile, record)) {
            val text = item.toString()
            for (sensitive in listOf(header, headerHex, publicKey, request.endpoint, request.accountId)) {
                assertFalse(text.contains(sensitive))
            }
        }
    }
}
