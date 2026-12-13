package com.fuzevpn.android

import org.json.JSONArray
import org.json.JSONObject
import java.net.UnknownHostException
import java.util.Base64
import java.util.Collections

/**
 * The direct 3.1 profile understood by this engine. The node's header key is distinct
 * from both X25519 identities. Only encrypted profiles and the userspace
 * backend need it. Never interpolate a profile or the generated UAPI into a log.
 */
internal class AmneziaParameters(private val headerProtectionKey: String) {
    val mtu: Int get() = MTU
    val persistentKeepalive: Int get() = KEEPALIVE

    init {
        keyBytes(headerProtectionKey).fill(0)
    }

    override fun toString() = "AmneziaParameters(redacted=true)"
    override fun equals(other: Any?) = other is AmneziaParameters && headerProtectionKey == other.headerProtectionKey
    override fun hashCode() = headerProtectionKey.hashCode()

    /** Called even on copy(), so this request cannot be rerouted through Stealth or a WG endpoint. */
    fun validate(request: WireGuardRequest) {
        require(request.transport == WireGuardTransport.DIRECT)
        require(request.endpoint.endsWith(PORT) && unicastIpv4(request.endpoint.removeSuffix(PORT)))
        require(request.network.expectedIpv4.let { TunnelNetworkSpec.numericAddress(it).isSiteLocalAddress })
        require(request.dns.all(::unicastIpv4))
        requireServerPublicKey(request.serverPublicKey)
    }

    /**
     * Interface fields of org.amnezia.awg.config.Interface.toAwgUserspaceString().
     * The engine's UAPI consumes 1/0, while the text profile uses on/off.
     */
    fun toUapi(): String = buildString {
        for (i in 1..4) append("s$i=16\n")
        for (i in 1..4) append("h$i=$i\n")
        append("header_protection_key=")
        val bytes = keyBytes(headerProtectionKey)
        try {
            for (byte in bytes) {
                val n = byte.toInt() and 0xff
                append(HEX[n shr 4]).append(HEX[n and 0xf])
            }
        } finally {
            bytes.fill(0)
        }
        append("\nrandom_trailers=1\ndisable_cookies=0\n")
    }

    /** Complete the common tile fields with the ready profile for encrypted storage only. */
    fun writeTile(root: JSONObject, request: WireGuardRequest) {
        require(request.amnezia == this)
        root.put("schema_version", SCHEMA)
        root.put("protocol_version", VERSION)
        root.put("state", "ready")
        root.put("endpoint", request.endpoint)
        root.put("server_public_key", request.serverPublicKey)
        root.put("ip_families", JSONArray(request.network.ipFamilies))
        root.put("addresses", JSONArray(request.network.addresses))
        root.put("allowed_ips", JSONArray(request.allowedIps))
        root.put("dns", JSONArray(request.dns))
        root.put("mtu", mtu)
        root.put("persistent_keepalive_seconds", persistentKeepalive)
        root.put("parameters", JSONObject().apply {
            for ((key, value) in fixedParameters) put(key, value)
            put(HEADER_KEY, headerProtectionKey)
        })
    }

    companion object {
        const val PROTOCOL = "amneziawg"
        private const val VERSION = "3.1"
        private const val SCHEMA = 1
        private const val MTU = 1280
        private const val KEEPALIVE = 25
        private const val PORT = ":51821"
        private const val HEADER_KEY = "HeaderProtectionKey"
        private const val HEX = "0123456789abcdef"
        private val profileIdentifier = Regex("[A-Za-z0-9_-]{3,128}")
        private val fixedParameters = mapOf<String, Any>(
            "S1" to 16, "S2" to 16, "S3" to 16, "S4" to 16,
            "H1" to "1", "H2" to "2", "H3" to "3", "H4" to "4",
            "RandomTrailers" to true, "DisableCookies" to false,
        )
        private val fields = setOf(
            "account_id", "location_name", "schema_version", "protocol", "protocol_version",
            "device_id", "location_id", "state", "endpoint", "server_public_key", "ip_families",
            "addresses", "allowed_ips", "dns", "mtu", "persistent_keepalive_seconds", "parameters",
        )
        private val timingFields = setOf("diagnostic_trace_id", "diagnostic_span_id")

        /** Accept only complete profiles from the method channel, never an activating response. */
        fun parseRequest(values: Map<String, Any?>): WireGuardRequest {
            require(values.keys - timingFields == fields)
            require(values["schema_version"] == SCHEMA && values["protocol_version"] == VERSION)
            require(values["protocol"] == PROTOCOL && values["state"] == "ready")
            require(values["mtu"] == MTU && values["persistent_keepalive_seconds"] == KEEPALIVE)
            val parameters = values["parameters"] as? Map<*, *>
            require(parameters != null && parameters.size == fixedParameters.size + 1)
            require(fixedParameters.all { (key, value) -> parameters[key] == value })
            val amnezia = AmneziaParameters(requireNotNull(parameters[HEADER_KEY] as? String))
            val addresses = values["addresses"] as? List<*>
            require(addresses != null && addresses.size in 1..2)
            val network = try {
                TunnelNetworkSpec.from(values + ("address" to addresses.first()))
            } catch (_: UnknownHostException) {
                // A malformed IPv6 literal may reach InetAddress's parser. Never echo its input.
                throw IllegalArgumentException()
            }
            val dns = values["dns"] as? List<*>
            require(dns != null && dns.size in 1..8 && dns.all { it is String && ':' !in it })
            fun text(name: String) = requireNotNull(values[name] as? String)
            return WireGuardRequest(
                accountId = text("account_id").also { QuickTileProfile.requireIdentifier(it) },
                deviceId = text("device_id").also { require(profileIdentifier.matches(it)) },
                locationId = text("location_id").also { require(profileIdentifier.matches(it)) },
                locationName = text("location_name").also { QuickTileProfile.requireDisplayName(it) },
                address = network.addresses.first(),
                dns = Collections.unmodifiableList(dns.map { requireNotNull(it as? String) }),
                serverPublicKey = text("server_public_key"),
                endpoint = text("endpoint"),
                allowedIps = network.allowedIps,
                network = network,
                amnezia = amnezia,
            )
        }

        /** Revalidate the encrypted copy with the exact same type checks as a fresh profile. */
        fun readTile(root: JSONObject): WireGuardRequest {
            require(root.length() == fields.size + 1)
            val values = fields.associateWith { key ->
                when (val item = root.get(key)) {
                    is JSONArray -> {
                        require(item.length() in 1..8)
                        List(item.length()) { item.get(it) }
                    }
                    is JSONObject -> {
                        require(key == "parameters" && item.length() == fixedParameters.size + 1)
                        (fixedParameters.keys + HEADER_KEY).associateWith { item.get(it) }
                    }
                    else -> item
                }
            }
            return parseRequest(values)
        }

        /** The peer key has the same encoding for both WireGuard and AmneziaWG. */
        fun requireServerPublicKey(value: String) = keyBytes(value).fill(0)

        private fun keyBytes(value: String): ByteArray {
            require(value.length == 44)
            val decoded = try {
                Base64.getDecoder().decode(value)
            } catch (_: IllegalArgumentException) {
                throw IllegalArgumentException()
            }
            if (decoded.size != 32 || decoded.all { it == 0.toByte() } ||
                Base64.getEncoder().encodeToString(decoded) != value
            ) {
                decoded.fill(0)
                throw IllegalArgumentException()
            }
            return decoded
        }

        private fun unicastIpv4(value: String): Boolean {
            if (':' in value) return false
            val address = TunnelNetworkSpec.numericAddress(value)
            return address.address.size == 4 && !address.isLoopbackAddress &&
                (address.address[0].toInt() and 0xff) in 1..223
        }
    }
}
