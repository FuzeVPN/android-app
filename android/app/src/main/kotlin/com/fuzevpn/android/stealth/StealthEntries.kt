package com.fuzevpn.android.stealth

import com.fuzevpn.android.TunnelNetworkSpec
import com.fuzevpn.android.VpnNativeException
import com.fuzevpn.android.stealth.StealthJson.JsonNumber
import java.net.Inet6Address
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64

/** The stealth transports this application knows: what it declares to POST /v1/devices/{id}/stealth. */
internal enum class StealthTransport(val wireValue: String) {
    RAW("vless-reality-raw"),
    XHTTP("vless-reality-xhttp");

    companion object {
        fun fromWireValue(value: String): StealthTransport? = entries.firstOrNull { it.wireValue == value }
    }
}

/** The address of an entry a candidate dials: within each transport, IPv4 before IPv6. */
internal enum class StealthAddressFamily(val wireValue: String) {
    IPV4("ipv4"),
    IPV6("ipv6")
}

/**
 * One transport of an entry. `uuid`, `public_key` and `short_id` are bearer secrets shared by the
 * accounts of a group: they are never printed, and never leave native code except towards Xray.
 */
internal data class StealthTransportSettings(
    val transport: StealthTransport,
    val uuid: String,
    val serverName: String,
    val publicKey: String,
    val shortId: String,
    val path: String? = null,
    val mode: String? = null,
) {
    override fun toString() = "StealthTransportSettings(${transport.wireValue}, redacted)"
}

/** An entry as the API listed it, with the transports this application knows only. */
internal data class StealthEntry(
    val entryId: String,
    val address: String,
    val addressIpv6: String?,
    val port: Int,
    val transports: List<StealthTransportSettings>,
) {
    override fun toString() = "StealthEntry(redacted)"
}

/**
 * One attempt: an entry, one of its transports, one of its addresses, and the entries' policy
 * [maxParallelConnections] (1..3), which the engine applies to the connections it opens to it.
 */
internal data class StealthCandidate(
    val entryId: String,
    val family: StealthAddressFamily,
    val address: String,
    val port: Int,
    val settings: StealthTransportSettings,
    val maxParallelConnections: Int,
) {
    init {
        require(maxParallelConnections in 1..StealthEntries.MAX_PARALLEL_CONNECTIONS)
    }

    val transport: StealthTransport get() = settings.transport

    /** The SERVER object of xrayStart and xraySwitch (contract §1.2). */
    fun serverConfig(): String = StealthJson.write(buildMap<String, Any> {
        put("address", address)
        put("port", port)
        put("transport", settings.transport.wireValue)
        put("uuid", settings.uuid)
        put("server_name", settings.serverName)
        put("public_key", settings.publicKey)
        put("short_id", settings.shortId)
        put("fingerprint", StealthEntries.FINGERPRINT)
        settings.path?.let { put("path", it) }
        settings.mode?.let { put("mode", it) }
        // The engine opens at most this many connections to the entry, 3 without the key. Only a
        // smaller value is written: an engine older than the key refuses a SERVER that carries it
        // (strict decoding), and still accepts the API's 3 this way.
        if (maxParallelConnections != StealthEntries.MAX_PARALLEL_CONNECTIONS) {
            put("max_parallel_connections", maxParallelConnections)
        }
    })

    override fun toString() = "StealthCandidate(${transport.wireValue}, ${family.wireValue}, redacted)"
}

/**
 * The stealth entries of one device, as POST /v1/devices/{id}/stealth returned them and native
 * code validated them (stealth-api.md, « Ce que l'application garde en cache »). Stored encrypted
 * in SecureStorageKeyPolicy.stealthEntries, never handed to Flutter: Flutter reads [status] only.
 *
 * They are usable for the device, location and WireGuard endpoint they were imported for, until
 * [validUntil] ([usableFor]).
 */
internal data class StealthEntries(
    val deviceId: String,
    val locationId: String,
    val destination: String,
    val storedAt: Instant,
    val persistentKeepalive: Int,
    val entries: List<StealthEntry>,
    val maxParallelConnections: Int,
    val refreshAfter: Instant,
    val validUntil: Instant,
) {
    /**
     * Identifies what the entries open (entries, addresses, ports and credentials): two answers
     * with the same fingerprint offer nothing new to try. 16 hex digits of a SHA-256, which
     * reveal nothing of the credentials.
     */
    val fingerprint: String by lazy {
        val canonical = buildList {
            add(FINGERPRINT_DOMAIN)
            add(entries.size.toString())
            for (entry in entries) {
                add(entry.entryId)
                add(entry.address)
                add(entry.addressIpv6.orEmpty())
                add(entry.port.toString())
                add(entry.transports.size.toString())
                for (settings in entry.transports) {
                    add(settings.transport.wireValue)
                    add(settings.uuid)
                    add(settings.serverName)
                    add(settings.publicKey)
                    add(settings.shortId)
                    add(settings.path.orEmpty())
                    add(settings.mode.orEmpty())
                }
            }
        }.joinToString("\n")
        MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(StandardCharsets.UTF_8))
            .take(8).joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
    }

    fun usableFor(deviceId: String, locationId: String, destination: String, now: Instant): Boolean =
        this.deviceId == deviceId && this.locationId == locationId && this.destination == destination &&
            now.isBefore(validUntil)

    /**
     * The candidates in the order they are tried (stealth-api.md, « Ordre d'essai »): the entries
     * as listed (policy.order "as_listed": the group puts the node's before the relay's), each with
     * its raw transport before its XHTTP one, each transport over IPv4, then over IPv6 when the
     * physical network has an IPv6 default route. IPv4 is always tried: on an IPv6-only network it
     * still goes through CLAT (464XLAT). The same order at every connection and every recovery,
     * whatever won before: the relay stays the last resort.
     */
    fun candidates(ipv6Route: Boolean): List<StealthCandidate> = buildList {
        for (entry in entries) {
            for (transport in StealthTransport.entries) {
                val settings = entry.transports.firstOrNull { it.transport == transport } ?: continue
                add(StealthCandidate(entry.entryId, StealthAddressFamily.IPV4, entry.address, entry.port, settings,
                    maxParallelConnections))
                val ipv6 = entry.addressIpv6?.takeIf { ipv6Route } ?: continue
                add(StealthCandidate(entry.entryId, StealthAddressFamily.IPV6, ipv6, entry.port, settings,
                    maxParallelConnections))
            }
        }
    }

    /**
     * What Flutter may read (stealthStatus): nothing that opens an entry. [destination] is the
     * node's endpoint (IPv4:51820), not a secret: Flutter needs it to renew these entries after a
     * start without the API.
     */
    fun status(): Map<String, Any> = mapOf(
        "location_id" to locationId,
        "destination" to destination,
        "refresh_after" to refreshAfter.toEpochMilli(),
        "valid_until" to validUntil.toEpochMilli(),
        "fingerprint" to fingerprint,
    )

    /** The answer of storageImportStealthEntries. */
    fun importSummary(): Map<String, Any> = mapOf(
        "refresh_after" to refreshAfter.toEpochMilli(),
        "valid_until" to validUntil.toEpochMilli(),
        "fingerprint" to fingerprint,
    )

    /** The stored record ([decode]'s format, version 1). */
    fun encode(): String = StealthJson.write(buildMap<String, Any> {
        put("version", FORMAT_VERSION)
        put("device_id", deviceId)
        put("location_id", locationId)
        put("destination", destination)
        put("stored_at", storedAt.toString())
        put("wireguard", mapOf("persistent_keepalive" to persistentKeepalive))
        put("entries", this@StealthEntries.entries.map { entry ->
            buildMap<String, Any> {
                put("entry_id", entry.entryId)
                put("address", entry.address)
                entry.addressIpv6?.let { put("address_ipv6", it) }
                put("port", entry.port)
                put("transports", entry.transports.map { settings ->
                    buildMap<String, Any> {
                        put("type", settings.transport.wireValue)
                        put("uuid", settings.uuid)
                        put("server_name", settings.serverName)
                        put("public_key", settings.publicKey)
                        put("short_id", settings.shortId)
                        put("fingerprint", FINGERPRINT)
                        settings.path?.let { put("path", it) }
                        settings.mode?.let { put("mode", it) }
                    }
                })
            }
        })
        put("policy", mapOf("max_parallel_connections" to maxParallelConnections, "order" to ORDER_AS_LISTED))
        put("refresh_after", refreshAfter.toString())
        put("valid_until", validUntil.toString())
    })

    override fun toString() = "StealthEntries(redacted)"

    companion object {
        const val INVALID = "stealth_entries_invalid"
        const val FINGERPRINT = "chrome"
        /** policy.max_parallel_connections: "at most 3" (stealth-api.md), as Flutter checks it. */
        const val MAX_PARALLEL_CONNECTIONS = 3
        private const val ORDER_AS_LISTED = "as_listed"
        private const val FORMAT_VERSION = 1
        private const val FINGERPRINT_DOMAIN = "fuzevpn.stealth.entries.v1"
        // The API answers about 1 KiB per entry: far below these bounds.
        private const val MAX_PAYLOAD_LENGTH = 32_768
        private const val MAX_RECORD_LENGTH = 32_768
        private const val WIREGUARD_PORT = ":51820"
        private val identifier = Regex("[A-Za-z0-9._-]{1,160}")
        private val transportType = Regex("[a-z0-9][a-z0-9-]{0,39}")
        private val uuidPattern = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private const val NIL_UUID = "00000000-0000-0000-0000-000000000000"
        private val shortIdPattern = Regex("([0-9a-f]{2}){0,8}")
        private val xhttpPath = Regex("/[A-Za-z0-9/_-]{1,64}")
        private val xhttpModes = setOf("auto")
        private val dnsLabel = Regex("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?")
        private val timestamp = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z")

        /**
         * Validates the raw body of POST /v1/devices/{id}/stealth for [deviceId] at [locationId],
         * whose WireGuard endpoint is [destination] (IPv4:51820). Members this application does not
         * know are ignored, and so are transports it does not know; an entry left without any is
         * skipped. Anything else that does not follow the API contract is refused with
         * stealth_entries_invalid.
         */
        fun fromApi(payload: String, deviceId: String, locationId: String, destination: String, now: Instant): StealthEntries {
            checkIdentity(deviceId, locationId, destination)
            return try {
                require(payload.length in 2..MAX_PAYLOAD_LENGTH)
                val root = Fields(StealthJson.parse(payload), strict = false)
                require(root.text("device_id", identifier) == deviceId)
                body(root, deviceId, locationId, destination, now.truncatedTo(ChronoUnit.SECONDS), strict = false)
            } catch (_: Exception) {
                throw VpnNativeException(INVALID)
            }
        }

        /** Reads a stored record; null when it is not one this version wrote. */
        fun decode(value: String): StealthEntries? = runCatching {
            require(value.length in 2..MAX_RECORD_LENGTH)
            val root = Fields(StealthJson.parse(value), strict = true)
            require(root.int("version", FORMAT_VERSION..FORMAT_VERSION) == FORMAT_VERSION)
            val deviceId = root.text("device_id", identifier)
            val locationId = root.text("location_id", identifier)
            val destination = root.text("destination", maxLength = 21)
            checkIdentity(deviceId, locationId, destination)
            val storedAt = instant(root.text("stored_at", timestamp))
            body(root, deviceId, locationId, destination, storedAt, strict = true).also { root.finish() }
        }.getOrNull()

        /** The WireGuard endpoint of a node, as WireGuardRequest accepts it: IPv4:51820. */
        fun isDestination(value: String): Boolean = runCatching {
            val host = value.removeSuffix(WIREGUARD_PORT)
            value.endsWith(WIREGUARD_PORT) && ':' !in host && TunnelNetworkSpec.numericAddress(host).address.size == 4
        }.getOrDefault(false)

        private fun checkIdentity(deviceId: String, locationId: String, destination: String) {
            if (!identifier.matches(deviceId) || !identifier.matches(locationId) || !isDestination(destination)) {
                throw VpnNativeException("invalid_arguments")
            }
        }

        private fun body(root: Fields, deviceId: String, locationId: String, destination: String,
                         storedAt: Instant, strict: Boolean): StealthEntries {
            val wireGuard = root.fields("wireguard")
            val keepalive = wireGuard.int("persistent_keepalive", 1..65_535)
            wireGuard.finish()
            val entries = root.list("entries", 1..3).mapNotNull { entry(it, strict) }
            require(entries.isNotEmpty() && entries.map { it.entryId }.toSet().size == entries.size)
            val policy = root.fields("policy")
            val parallel = policy.int("max_parallel_connections", 1..MAX_PARALLEL_CONNECTIONS)
            require(policy.text("order", maxLength = 32) == ORDER_AS_LISTED)
            policy.finish()
            val refreshAfter = instant(root.text("refresh_after", timestamp))
            val validUntil = instant(root.text("valid_until", timestamp))
            require(!refreshAfter.isAfter(validUntil))
            return StealthEntries(deviceId, locationId, destination, storedAt, keepalive, entries, parallel,
                refreshAfter, validUntil)
        }

        private fun entry(value: Any?, strict: Boolean): StealthEntry? {
            val fields = Fields(value, strict)
            val entryId = fields.text("entry_id", identifier)
            val address = ipv4(fields.text("address", maxLength = 15))
            val addressIpv6 = if (fields.has("address_ipv6")) ipv6(fields.text("address_ipv6", maxLength = 45)) else null
            val port = fields.int("port", 1..65_535)
            val known = fields.list("transports", 1..8).mapNotNull { transport(it, strict) }
            fields.finish()
            require(known.map { it.transport }.toSet().size == known.size)
            return if (known.isEmpty()) null else StealthEntry(entryId, address, addressIpv6, port, known)
        }

        private fun transport(value: Any?, strict: Boolean): StealthTransportSettings? {
            val fields = Fields(value, strict)
            val transport = StealthTransport.fromWireValue(fields.text("type", transportType))
            if (transport == null) {
                // A transport of a later application: what it holds is not this version's to judge.
                require(!strict)
                return null
            }
            val uuid = fields.text("uuid", uuidPattern).also { require(it != NIL_UUID) }
            val serverName = fields.text("server_name", maxLength = 253).also { require(isServerName(it)) }
            val publicKey = fields.text("public_key", maxLength = 43).also(::requirePublicKey)
            val shortId = fields.text("short_id", shortIdPattern, minLength = 0)
            require(fields.text("fingerprint", maxLength = 16) == FINGERPRINT)
            val xhttp = transport == StealthTransport.XHTTP
            val path = if (xhttp) fields.text("path", xhttpPath) else null
            val mode = if (xhttp) fields.text("mode", maxLength = 16).also { require(it in xhttpModes) } else null
            // Path and mode exist for XHTTP only: on another transport they are an error, never ignored.
            require(xhttp || (!fields.has("path") && !fields.has("mode")))
            fields.finish()
            return StealthTransportSettings(transport, uuid, serverName, publicKey, shortId, path, mode)
        }

        private fun ipv4(value: String): String {
            // A colon would send the check to InetAddress.getByName, which may resolve a name.
            require(':' !in value)
            val address = TunnelNetworkSpec.numericAddress(value)
            require(address.address.size == 4 && routable(address) && (address.address[0].toInt() and 0xff) != 0 &&
                address.address.any { it != 0xff.toByte() })
            return value
        }

        /** An IPv6 literal, parsed here: InetAddress.getByName may resolve what is not one. */
        private fun ipv6(value: String): String {
            require(value.length in 2..45 && value.all { it in "0123456789abcdefABCDEF:." })
            val halves = value.split("::")
            require(halves.size <= 2)
            val head = groups(halves[0], dottedAllowed = halves.size == 1)
            val tail = if (halves.size == 2) groups(halves[1], dottedAllowed = true) else emptyList()
            val count = head.size + tail.size
            require(if (halves.size == 2) count <= 7 else count == 8)
            val words = head + List(8 - count) { 0 } + tail
            val bytes = words.flatMap { listOf((it shr 8).toByte(), it.toByte()) }.toByteArray()
            // A mapped IPv4 address (::ffff:a.b.c.d) comes back as an Inet4Address: refused.
            val address = InetAddress.getByAddress(bytes)
            require(address is Inet6Address && routable(address))
            return canonicalIpv6(words)
        }

        // Go's netip.Addr.String() is the required spelling at the engine boundary. Android and
        // desktop Java differ on zero compression. Compress the first longest run of at least two
        // zero words, including at the ends, on both an API import and a read of an older record.
        private fun canonicalIpv6(words: List<Int>): String {
            var start = -1
            var longest = 1
            var length = 0
            for ((index, word) in words.withIndex()) {
                length = if (word == 0) length + 1 else 0
                if (length > longest) {
                    longest = length
                    start = index + 1 - length
                }
            }
            val hex = words.map { it.toString(16) }
            if (start < 0) return hex.joinToString(":")
            return hex.take(start).joinToString(":") + "::" + hex.drop(start + longest).joinToString(":")
        }

        private fun groups(part: String, dottedAllowed: Boolean): List<Int> {
            if (part.isEmpty()) return emptyList()
            val pieces = part.split(':')
            return pieces.flatMapIndexed { index, piece ->
                if ('.' in piece) {
                    require(dottedAllowed && index == pieces.lastIndex)
                    val octets = TunnelNetworkSpec.numericAddress(piece).address
                    require(octets.size == 4)
                    listOf(((octets[0].toInt() and 0xff) shl 8) or (octets[1].toInt() and 0xff),
                        ((octets[2].toInt() and 0xff) shl 8) or (octets[3].toInt() and 0xff))
                } else {
                    require(piece.length in 1..4)
                    listOf(piece.toInt(16))
                }
            }
        }

        private fun routable(address: InetAddress) = !address.isAnyLocalAddress && !address.isLoopbackAddress &&
            !address.isLinkLocalAddress && !address.isMulticastAddress

        /** A lowercase domain name of two labels at least, never an address. */
        private fun isServerName(value: String): Boolean {
            if (value.length !in 4..253) return false
            val labels = value.split('.')
            return labels.size >= 2 && labels.all(dnsLabel::matches) && labels.last().any { it in 'a'..'z' }
        }

        /** The 43 base64url characters Xray prints, which decode strictly into 32 bytes. */
        private fun requirePublicKey(value: String) {
            require(value.length == 43 &&
                value.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' })
            val key = Base64.getUrlDecoder().decode(value)
            require(key.size == 32 && Base64.getUrlEncoder().withoutPadding().encodeToString(key) == value)
        }

        /** RFC 3339 in UTC, to the second, as the API writes it. */
        private fun instant(value: String): Instant {
            require(timestamp.matches(value))
            return Instant.parse(value).also { require(it.toString() == value) }
        }
    }

    /** The members of one object. A strict reading refuses every member it did not ask for. */
    private class Fields(value: Any?, private val strict: Boolean) {
        private val members: Map<*, *> = value as? Map<*, *> ?: throw IllegalArgumentException("object")
        private val read = HashSet<Any?>()

        fun has(name: String) = members.containsKey(name)

        fun text(name: String, pattern: Regex? = null, minLength: Int = 1, maxLength: Int = 160): String {
            val value = take(name) as? String ?: throw IllegalArgumentException(name)
            require(value.length in minLength..maxLength && (pattern == null || pattern.matches(value)))
            return value
        }

        fun int(name: String, range: IntRange): Int =
            ((take(name) as? JsonNumber)?.intOrNull() ?: throw IllegalArgumentException(name)).also {
                require(it in range)
            }

        fun fields(name: String) = Fields(take(name), strict)

        fun list(name: String, sizes: IntRange): List<Any?> =
            (take(name) as? List<*> ?: throw IllegalArgumentException(name)).also { require(it.size in sizes) }

        fun finish() {
            if (strict) require(read.containsAll(members.keys))
        }

        private fun take(name: String): Any? {
            require(members.containsKey(name))
            read += name
            return members[name]
        }
    }
}
