package com.fuzevpn.android.stealth

import com.fuzevpn.android.VpnNativeException
import java.time.Instant
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The answer of POST /v1/devices/{id}/stealth as native code accepts and stores it (stealth-api.md,
 * « Obtenir les entrées d'un appareil » and « Ce que l'application garde en cache »).
 */
class StealthEntriesTest {
    @Test fun acceptsTheContractsAnswer() {
        val entries = import(body())
        assertEquals(DEVICE, entries.deviceId)
        assertEquals(LOCATION, entries.locationId)
        assertEquals(DESTINATION, entries.destination)
        assertEquals(Instant.parse("2026-12-05T09:30:00Z"), entries.storedAt)
        assertEquals(25, entries.persistentKeepalive)
        assertEquals(3, entries.maxParallelConnections)
        assertEquals(Instant.parse("2026-12-08T10:00:00Z"), entries.refreshAfter)
        assertEquals(Instant.parse("2026-12-19T10:00:00Z"), entries.validUntil)
        assertEquals(listOf("ent_a", "ent_b"), entries.entries.map { it.entryId })
        val first = entries.entries.first()
        assertEquals("203.0.113.24", first.address)
        assertEquals("2001:db8::24", first.addressIpv6)
        assertEquals(443, first.port)
        assertEquals(listOf(StealthTransport.RAW, StealthTransport.XHTTP), first.transports.map { it.transport })
        val xhttp = first.transports[1]
        assertEquals("/a1_b-2/c", xhttp.path)
        assertEquals("auto", xhttp.mode)
        assertNull(first.transports[0].path)
        assertNull(entries.entries[1].addressIpv6)
        assertEquals(mapOf("refresh_after" to 1_796_724_000_000L, "valid_until" to 1_797_674_400_000L,
            "fingerprint" to entries.fingerprint), entries.importSummary())
        assertEquals(mapOf("location_id" to LOCATION, "destination" to DESTINATION, "refresh_after" to 1_796_724_000_000L,
            "valid_until" to 1_797_674_400_000L, "fingerprint" to entries.fingerprint), entries.status())
        assertEquals(listOf("location_id", "destination", "refresh_after", "valid_until", "fingerprint"),
            entries.status().keys.toList())
        assertTrue(entries.fingerprint, Regex("[0-9a-f]{16}").matches(entries.fingerprint))
        assertEquals("0e387892b9b2c8a5", entries.fingerprint)
        // An empty short identifier is REALITY's default; refresh_after may equal valid_until.
        val minimal = import(body(entries = listOf(entry(transports = listOf(raw(shortId = "")))),
            refreshAfter = "2026-12-19T10:00:00Z"))
        assertEquals("", minimal.entries.single().transports.single().shortId)
    }

    @Test fun ignoresWhatALaterApiAddsButNothingElse() {
        val later = body(entries = listOf(
            entry("ent_a", transports = listOf(
                mapOf("type" to "hysteria2", "password" to "x", "port_hopping" to listOf(1, 2)),
                raw() + ("flow" to "xtls-rprx-vision"),
            )) + ("label" to "relay"),
            entry("ent_future", transports = listOf(mapOf("type" to "vless-reality-grpc", "service" to "x"))),
        )) + mapOf("hint" to "new", "wireguard" to mapOf("persistent_keepalive" to 25, "mtu" to 1280))
        val entries = import(later)
        assertEquals(listOf("ent_a"), entries.entries.map { it.entryId })
        assertEquals(listOf(StealthTransport.RAW), entries.entries.single().transports.map { it.transport })
        // Ignored members change nothing that is tried.
        assertEquals(import(body(entries = listOf(entry("ent_a", transports = listOf(raw()))))).fingerprint, entries.fingerprint)
    }

    @Test fun refusesWhatTheContractExcludes() {
        val key = KEY.dropLast(1) + (KEY.last() + 1)
        val refused = mapOf(
            "another device" to body() + ("device_id" to "dev_other"),
            "no device" to body() - "device_id",
            "no entry" to body(entries = emptyList()),
            "four entries" to body(entries = List(4) { entry("ent_$it") }),
            "no known transport" to body(entries = listOf(entry(transports = listOf(mapOf("type" to "hysteria2"))))),
            "no transport" to body(entries = listOf(entry(transports = emptyList()))),
            "malformed transport type" to body(entries = listOf(entry(transports = listOf(raw(), mapOf("type" to "VLESS"))))),
            "duplicate transport" to body(entries = listOf(entry(transports = listOf(raw(), raw())))),
            "duplicate entry" to body(entries = listOf(entry("ent_a"), entry("ent_a"))),
            "entry identifier" to body(entries = listOf(entry("ent a"))),
            "address name" to body(entries = listOf(entry(address = "relay.example.test"))),
            "address IPv6" to body(entries = listOf(entry(address = "2001:db8::24"))),
            "address loopback" to body(entries = listOf(entry(address = "127.0.0.1"))),
            "address unspecified" to body(entries = listOf(entry(address = "0.0.0.0"))),
            "address this network" to body(entries = listOf(entry(address = "0.1.2.3"))),
            "address link-local" to body(entries = listOf(entry(address = "169.254.1.1"))),
            "address multicast" to body(entries = listOf(entry(address = "224.0.0.1"))),
            "address broadcast" to body(entries = listOf(entry(address = "255.255.255.255"))),
            "address leading zero" to body(entries = listOf(entry(address = "203.0.113.024"))),
            "address with port" to body(entries = listOf(entry(address = "203.0.113.24:443"))),
            "IPv6 loopback" to body(entries = listOf(entry(ipv6 = "::1"))),
            "IPv6 unspecified" to body(entries = listOf(entry(ipv6 = "::"))),
            "IPv6 link-local" to body(entries = listOf(entry(ipv6 = "fe80::1"))),
            "IPv6 multicast" to body(entries = listOf(entry(ipv6 = "ff02::1"))),
            "IPv6 mapped IPv4" to body(entries = listOf(entry(ipv6 = "::ffff:203.0.113.24"))),
            "IPv6 zone" to body(entries = listOf(entry(ipv6 = "fe80::1%wlan0"))),
            "IPv6 two elisions" to body(entries = listOf(entry(ipv6 = "2001::db8::24"))),
            "IPv6 triple colon" to body(entries = listOf(entry(ipv6 = "2001:db8:::24"))),
            "IPv6 nine groups" to body(entries = listOf(entry(ipv6 = "1:2:3:4:5:6:7:8:9"))),
            "IPv6 seven groups" to body(entries = listOf(entry(ipv6 = "1:2:3:4:5:6:7"))),
            "IPv6 long group" to body(entries = listOf(entry(ipv6 = "2001:db8::12345"))),
            "IPv6 name" to body(entries = listOf(entry(ipv6 = "beef"))),
            "IPv6 IPv4" to body(entries = listOf(entry(ipv6 = "203.0.113.24"))),
            "IPv6 bracketed" to body(entries = listOf(entry(ipv6 = "[2001:db8::24]"))),
            "IPv6 null" to body(entries = listOf(entry() + ("address_ipv6" to null))),
            "port 0" to body(entries = listOf(entry(port = 0))),
            "port 65536" to body(entries = listOf(entry(port = 65_536))),
            "port text" to body(entries = listOf(entry() + ("port" to "443"))),
            "port fraction" to body(entries = listOf(entry() + ("port" to StealthJson.JsonNumber("443.0")))),
            "fingerprint" to body(entries = listOf(entry(transports = listOf(raw() + ("fingerprint" to "firefox"))))),
            "no fingerprint" to body(entries = listOf(entry(transports = listOf(raw() - "fingerprint")))),
            "key 42 characters" to body(entries = listOf(entry(transports = listOf(raw(publicKey = KEY.drop(1)))))),
            "key 44 characters" to body(entries = listOf(entry(transports = listOf(raw(publicKey = "${KEY}A"))))),
            "key padded" to body(entries = listOf(entry(transports = listOf(raw(publicKey = KEY.drop(1) + "="))))),
            "key base64" to body(entries = listOf(entry(transports = listOf(raw(publicKey = KEY.drop(1) + "+"))))),
            "key trailing bits" to body(entries = listOf(entry(transports = listOf(raw(publicKey = key))))),
            "uuid uppercase" to body(entries = listOf(entry(transports = listOf(raw(uuid = UUID.uppercase()))))),
            "uuid nil" to body(entries = listOf(entry(transports = listOf(raw(uuid = "00000000-0000-0000-0000-000000000000"))))),
            "uuid compact" to body(entries = listOf(entry(transports = listOf(raw(uuid = UUID.replace("-", "")))))),
            "uuid braces" to body(entries = listOf(entry(transports = listOf(raw(uuid = "{$UUID}"))))),
            "short id odd" to body(entries = listOf(entry(transports = listOf(raw(shortId = "abc"))))),
            "short id 18 digits" to body(entries = listOf(entry(transports = listOf(raw(shortId = "0123456789abcdef01"))))),
            "short id uppercase" to body(entries = listOf(entry(transports = listOf(raw(shortId = "ABCD"))))),
            "server name uppercase" to body(entries = listOf(entry(transports = listOf(raw(serverName = "www.Exemple.test"))))),
            "server name one label" to body(entries = listOf(entry(transports = listOf(raw(serverName = "localhost"))))),
            "server name address" to body(entries = listOf(entry(transports = listOf(raw(serverName = "203.0.113.24"))))),
            "server name label" to body(entries = listOf(entry(transports = listOf(raw(serverName = "-www.exemple.test"))))),
            "server name 64-character label" to body(entries = listOf(entry(transports = listOf(raw(serverName = "a".repeat(64) + ".test"))))),
            "path on raw" to body(entries = listOf(entry(transports = listOf(raw() + ("path" to "/x"))))),
            "mode on raw" to body(entries = listOf(entry(transports = listOf(raw() + ("mode" to "auto"))))),
            "XHTTP without path" to body(entries = listOf(entry(transports = listOf(xhttp() - "path")))),
            "XHTTP without mode" to body(entries = listOf(entry(transports = listOf(xhttp() - "mode")))),
            "XHTTP mode" to body(entries = listOf(entry(transports = listOf(xhttp() + ("mode" to "packet-up"))))),
            "XHTTP relative path" to body(entries = listOf(entry(transports = listOf(xhttp() + ("path" to "a/b"))))),
            "XHTTP path query" to body(entries = listOf(entry(transports = listOf(xhttp() + ("path" to "/a?b=1"))))),
            "XHTTP root path" to body(entries = listOf(entry(transports = listOf(xhttp() + ("path" to "/"))))),
            "keepalive 0" to body() + ("wireguard" to mapOf("persistent_keepalive" to 0)),
            "no keepalive" to body() + ("wireguard" to emptyMap<String, Any>()),
            "no policy" to body() - "policy",
            "unknown order" to body() + ("policy" to mapOf("max_parallel_connections" to 3, "order" to "random")),
            "no parallel connection" to body() + ("policy" to mapOf("max_parallel_connections" to 0, "order" to "as_listed")),
            // stealth-api.md: "at most 3", as Flutter checks it.
            "four parallel connections" to body() + ("policy" to mapOf("max_parallel_connections" to 4, "order" to "as_listed")),
            "sixteen parallel connections" to body() + ("policy" to mapOf("max_parallel_connections" to 16, "order" to "as_listed")),
            "refresh after validity" to body(refreshAfter = "2026-12-19T10:00:01Z"),
            "offset" to body(validUntil = "2026-12-19T10:00:00+00:00"),
            "fraction of second" to body(validUntil = "2026-12-19T10:00:00.5Z"),
            "lowercase z" to body(validUntil = "2026-12-19T10:00:00z"),
            "impossible date" to body(validUntil = "2026-02-30T10:00:00Z"),
            "leap second" to body(validUntil = "2026-12-31T23:59:60Z"),
            "no validity" to body() - "valid_until",
        )
        for ((name, value) in refused) {
            val error = assertThrows(name, VpnNativeException::class.java) { import(value) }
            assertEquals(name, StealthEntries.INVALID, error.code)
        }
    }

    @Test fun refusesWhatIsNotStrictJson() {
        val text = StealthJson.write(body())
        for ((name, payload) in mapOf(
            "duplicate member" to text.replaceFirst("{", """{"valid_until":"2099-01-01T00:00:00Z","""),
            "data after the body" to "$text {}",
            "single quotes" to text.replace("\"policy\"", "'policy'"),
            "array" to "[$text]",
            "empty" to "",
            "longer than 32 KiB" to text.dropLast(1) + ",\"pad\":\"${"x".repeat(32_768)}\"}",
        )) {
            val error = assertThrows(name, VpnNativeException::class.java) { StealthEntries.fromApi(payload, DEVICE, LOCATION, DESTINATION, NOW) }
            assertEquals(name, StealthEntries.INVALID, error.code)
        }
    }

    @Test fun refusesArgumentsThatNameNoWireGuardEndpoint() {
        for (destination in listOf("203.0.113.10:443", "node.example.test:51820", "[2001:db8::1]:51820", "203.0.113.10", "")) {
            val error = assertThrows(destination, VpnNativeException::class.java) {
                StealthEntries.fromApi(StealthJson.write(body()), DEVICE, LOCATION, destination, NOW)
            }
            assertEquals(destination, "invalid_arguments", error.code)
        }
        for ((device, location) in listOf("dev/1" to LOCATION, DEVICE to "", DEVICE to "paris 01")) {
            assertThrows(VpnNativeException::class.java) {
                StealthEntries.fromApi(StealthJson.write(body()), device, location, DESTINATION, NOW)
            }
        }
    }

    @Test fun theStoredRecordReadsBackAndRefusesAnythingElse() {
        val entries = import(body())
        val stored = entries.encode()
        assertEquals(entries, StealthEntries.decode(stored))
        assertFalse("secrets of a stored record are never printed", entries.toString().contains(UUID) ||
            entries.entries.toString().contains(UUID) || entries.candidates(true).toString().contains(KEY))
        @Suppress("UNCHECKED_CAST")
        val members = StealthJson.parse(stored) as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val firstEntry = (members["entries"] as List<*>).first() as Map<String, Any?>
        for ((name, value) in mapOf(
            "version 2" to members + ("version" to 2),
            "no version" to members - "version",
            "unknown member" to members + ("hint" to "x"),
            "unknown entry member" to members + ("entries" to listOf(firstEntry + ("label" to "x"))),
            "unknown transport" to members + ("entries" to listOf(firstEntry + ("transports" to listOf(mapOf("type" to "hysteria2"))))),
            "other destination" to members + ("destination" to "203.0.113.10:443"),
            "stored_at" to members + ("stored_at" to "2026-12-05T09:30:00.123Z"),
            // An earlier build kept the candidate that won: no longer read, the record is asked again.
            "candidate that won" to members + ("last_success" to mapOf("entry_id" to "ent_a", "transport" to "vless-reality-raw", "family" to "ipv4")),
        )) {
            assertNull(name, StealthEntries.decode(StealthJson.write(value)))
        }
        assertNull(StealthEntries.decode(stored.dropLast(1)))
        assertNull(StealthEntries.decode(""))
    }

    @Test fun theFingerprintNamesWhatCanBeTried() {
        val base = import(body())
        assertEquals(base.fingerprint, import(body()).fingerprint)
        // Same entries read at another time, with another validity: nothing new to try.
        assertEquals(base.fingerprint, import(body(refreshAfter = "2026-12-09T10:00:00Z", validUntil = "2026-12-20T10:00:00Z"),
            now = Instant.parse("2026-12-06T00:00:00Z")).fingerprint)
        val changed = mapOf(
            "uuid" to body(entries = listOf(entry("ent_a", transports = listOf(raw(uuid = OTHER_UUID), xhttp())), entry("ent_b", ipv6 = null))),
            "short id" to body(entries = listOf(entry("ent_a", transports = listOf(raw(shortId = "ab"), xhttp())), entry("ent_b", ipv6 = null))),
            "entry" to body(entries = listOf(entry("ent_c", transports = listOf(raw(), xhttp())), entry("ent_b", ipv6 = null))),
            "order" to body(entries = listOf(entry("ent_b", ipv6 = null), entry("ent_a", transports = listOf(raw(), xhttp())))),
            "address" to body(entries = listOf(entry("ent_a", address = "203.0.113.25", transports = listOf(raw(), xhttp())), entry("ent_b", ipv6 = null))),
            "port" to body(entries = listOf(entry("ent_a", port = 8443, transports = listOf(raw(), xhttp())), entry("ent_b", ipv6 = null))),
            "one entry less" to body(entries = listOf(entry("ent_a", transports = listOf(raw(), xhttp())))),
        )
        for ((name, value) in changed) assertNotEquals(name, base.fingerprint, import(value).fingerprint)
    }

    // stealth-api.md, « Ordre d'essai »: the entries as received (the node's, then the relay's), in
    // each the transports (raw, then XHTTP), for each transport the families the network can use.
    @Test fun candidatesFollowTheEntriesThenTheTransportsThenTheFamilies() {
        val group = import(body(entries = listOf(
            entry("node", transports = listOf(raw(), xhttp())),
            entry("relay", address = "198.51.100.99", ipv6 = "2001:db8::99", transports = listOf(raw(), xhttp())),
        )))
        assertEquals(listOf("node/raw/ipv4", "node/raw/ipv6", "node/xhttp/ipv4", "node/xhttp/ipv6",
            "relay/raw/ipv4", "relay/raw/ipv6", "relay/xhttp/ipv4", "relay/xhttp/ipv6"), names(group.candidates(ipv6Route = true)))
        // IPv4 only: the same order without the IPv6 addresses.
        assertEquals(listOf("node/raw/ipv4", "node/xhttp/ipv4", "relay/raw/ipv4", "relay/xhttp/ipv4"),
            names(group.candidates(ipv6Route = false)))
        assertEquals(listOf("203.0.113.24", "2001:db8::24", "203.0.113.24", "2001:db8::24", "198.51.100.99", "2001:db8::99",
            "198.51.100.99", "2001:db8::99"), group.candidates(ipv6Route = true).map { it.address })
        // The API lists XHTTP after raw; tried in that order whatever the order received.
        val reversed = import(body(entries = listOf(entry("ent_a", transports = listOf(xhttp(), raw())))))
        assertEquals(listOf("ent_a/raw/ipv4", "ent_a/raw/ipv6", "ent_a/xhttp/ipv4", "ent_a/xhttp/ipv6"),
            names(reversed.candidates(ipv6Route = true)))
        // The stored record gives the same order back: nothing of an earlier connection changes it.
        assertEquals(names(group.candidates(ipv6Route = true)), names(StealthEntries.decode(group.encode())!!.candidates(ipv6Route = true)))
    }

    // An entry without address_ipv6, an entry with one transport: nothing of theirs is skipped or added,
    // and the next entry still waits for every family of the one before. IPv4 stays tried with an
    // IPv6 route (CLAT on an IPv6-only network).
    @Test fun anEntryWithoutIpv6OrWithOneTransportKeepsItsRank() {
        val entries = import(body())
        assertEquals(listOf("ent_a/raw/ipv4", "ent_a/xhttp/ipv4", "ent_b/raw/ipv4"), names(entries.candidates(ipv6Route = false)))
        assertEquals(listOf("ent_a/raw/ipv4", "ent_a/raw/ipv6", "ent_a/xhttp/ipv4", "ent_a/xhttp/ipv6", "ent_b/raw/ipv4"),
            names(entries.candidates(ipv6Route = true)))
        val oneTransportFirst = import(body(entries = listOf(entry("ent_a", transports = listOf(xhttp())),
            entry("ent_b", ipv6 = null, transports = listOf(raw(), xhttp())))))
        assertEquals(listOf("ent_a/xhttp/ipv4", "ent_a/xhttp/ipv6", "ent_b/raw/ipv4", "ent_b/xhttp/ipv4"),
            names(oneTransportFirst.candidates(ipv6Route = true)))
    }

    // The upper-case literal is refused by the Go decoder (stealth/config_test.go). Kotlin accepts
    // valid IPv6 literals and must pass their canonical spelling to the engine, also from old storage.
    @Test fun ipv6CandidatesUseTheCanonicalFormExpectedByGo() {
        val vectors = listOf(
            "2001:DB8::24" to "2001:db8::24",
            "2001:0db8:0000:0000:0000:0000:0000:0024" to "2001:db8::24",
            "2001:db8:0:0:1:0:0:24" to "2001:db8::1:0:0:24",
            "2001:db8:0:0:1:0:0:0" to "2001:db8:0:0:1::",
            "2001:db8::1:2:3:4:5" to "2001:db8:0:1:2:3:4:5",
            "0:0:0:1:2:3:4:5" to "::1:2:3:4:5",
            "2001:db8::192.0.2.1" to "2001:db8::c000:201",
        )
        for ((input, expected) in vectors) {
            val entries = import(body(entries = listOf(entry(ipv6 = input))))
            val oldRecord = entries.encode().replace(expected, input)
            for (record in listOf(entries, StealthEntries.decode(oldRecord)!!)) {
                val candidate = record.candidates(ipv6Route = true).last()
                assertEquals(input, expected, candidate.address)
                assertEquals(input, expected, (plain(candidate.serverConfig()) as Map<*, *>)["address"])
            }
        }
    }

    @Test fun usableOnlyForItsDeviceLocationAndEndpointBeforeItsValidity() {
        val entries = import(body())
        val end = entries.validUntil
        assertTrue(entries.usableFor(DEVICE, LOCATION, DESTINATION, end.minusSeconds(1)))
        assertFalse(entries.usableFor(DEVICE, LOCATION, DESTINATION, end))
        assertFalse(entries.usableFor("dev_2", LOCATION, DESTINATION, NOW))
        assertFalse(entries.usableFor(DEVICE, "warsaw-01", DESTINATION, NOW))
        assertFalse(entries.usableFor(DEVICE, LOCATION, "203.0.113.11:51820", NOW))
    }

    @Test fun xrayReceivesTheCandidateAsTheContractWritesIt() {
        val candidates = import(body()).candidates(ipv6Route = true)
        assertEquals(mapOf("address" to "203.0.113.24", "port" to 443, "transport" to "vless-reality-raw", "uuid" to UUID,
            "server_name" to "www.exemple-voisin.test", "public_key" to KEY, "short_id" to "0123456789abcdef",
            "fingerprint" to "chrome"), plain(candidates[0].serverConfig()))
        assertEquals(mapOf("address" to "2001:db8::24", "port" to 443, "transport" to "vless-reality-xhttp", "uuid" to UUID,
            "server_name" to "www.exemple-voisin.test", "public_key" to KEY, "short_id" to "0123456789abcdef",
            "fingerprint" to "chrome", "path" to "/a1_b-2/c", "mode" to "auto"),
            plain(candidates[3].serverConfig()))
        assertEquals(mapOf("wireguard_port" to 51_001, "destination" to DESTINATION, "server" to plain(candidates[0].serverConfig())),
            plain(StealthEngine.startConfig(51_001, DESTINATION, candidates[0])))
        for ((port, destination) in listOf(0 to DESTINATION, 65_536 to DESTINATION, 51_001 to "203.0.113.10:443")) {
            assertThrows(IllegalArgumentException::class.java) { StealthEngine.startConfig(port, destination, candidates[0]) }
        }
    }

    // policy.max_parallel_connections (1 to 3) reaches the engine with every candidate, and survives storage.
    // The engine's default, 3, is not written: an engine older than the key decodes SERVER strictly and
    // refuses any member it does not know, which would refuse every candidate of the API's usual policy.
    @Test fun theParallelConnectionsOfThePolicyReachTheEngine() {
        for (parallel in 1..3) {
            val entries = import(body() + ("policy" to mapOf("max_parallel_connections" to parallel, "order" to "as_listed")))
            assertEquals(parallel, entries.maxParallelConnections)
            for (candidate in entries.candidates(ipv6Route = true)) {
                val server = plain(candidate.serverConfig()) as Map<*, *>
                if (parallel == 3) {
                    assertTrue(server.keys.toString(), ENGINE_SERVER_MEMBERS_BEFORE_THE_KEY.containsAll(server.keys))
                } else {
                    assertEquals(parallel, server["max_parallel_connections"])
                }
            }
            assertEquals(parallel, StealthEntries.decode(entries.encode())!!.maxParallelConnections)
        }
        val stored = import(body()).encode()
        val beyond = stored.replace("\"max_parallel_connections\":3", "\"max_parallel_connections\":4")
        assertNotEquals(stored, beyond)
        assertNull("a record beyond the contract is not this version's", StealthEntries.decode(beyond))
    }

    // ----- helpers -----

    private fun import(value: Map<String, Any?>, now: Instant = NOW) =
        StealthEntries.fromApi(StealthJson.write(value), DEVICE, LOCATION, DESTINATION, now)

    private fun names(candidates: List<StealthCandidate>) = candidates.map {
        "${it.entryId}/${if (it.transport == StealthTransport.RAW) "raw" else "xhttp"}/${it.family.wireValue}"
    }

    /** A JSON text as plain Kotlin values, numbers as Int. */
    private fun plain(text: String): Any? = convert(StealthJson.parse(text))

    private fun convert(value: Any?): Any? = when (value) {
        is Map<*, *> -> value.entries.associate { (name, member) -> name to convert(member) }
        is List<*> -> value.map(::convert)
        is StealthJson.JsonNumber -> value.intOrNull()
        else -> value
    }

    private fun raw(uuid: String = UUID, serverName: String = "www.exemple-voisin.test", publicKey: String = KEY,
                    shortId: String = "0123456789abcdef"): Map<String, Any?> = linkedMapOf(
        "type" to "vless-reality-raw", "uuid" to uuid, "server_name" to serverName, "public_key" to publicKey,
        "short_id" to shortId, "fingerprint" to "chrome",
    )

    private fun xhttp(): Map<String, Any?> = raw() + mapOf("type" to "vless-reality-xhttp", "path" to "/a1_b-2/c", "mode" to "auto")

    private fun entry(id: String = "ent_a", address: String = "203.0.113.24", ipv6: String? = "2001:db8::24", port: Int = 443,
                      transports: List<Map<String, Any?>> = listOf(raw())): Map<String, Any?> = buildMap {
        put("entry_id", id)
        put("address", address)
        ipv6?.let { put("address_ipv6", it) }
        put("port", port)
        put("transports", transports)
    }

    private fun body(
        entries: List<Map<String, Any?>> = listOf(entry("ent_a", transports = listOf(raw(), xhttp())), entry("ent_b", ipv6 = null)),
        refreshAfter: String = "2026-12-08T10:00:00Z",
        validUntil: String = "2026-12-19T10:00:00Z",
    ): Map<String, Any?> = linkedMapOf(
        "device_id" to DEVICE,
        "wireguard" to mapOf("persistent_keepalive" to 25),
        "entries" to entries,
        "policy" to mapOf("max_parallel_connections" to 3, "order" to "as_listed"),
        "refresh_after" to refreshAfter,
        "valid_until" to validUntil,
    )

    private companion object {
        const val DEVICE = "dev_0123456789abcdef"
        const val LOCATION = "frankfurt-01"
        const val DESTINATION = "203.0.113.10:51820"
        const val UUID = "3f9a1c2e-5b7d-4e8f-9a0b-1c2d3e4f5a6b"
        const val OTHER_UUID = "3f9a1c2e-5b7d-4e8f-9a0b-1c2d3e4f5a6c"
        /** The members of SERVER the engine of 6a5be19 decodes (stealth/config.go, serverJSON); it refuses any other. */
        val ENGINE_SERVER_MEMBERS_BEFORE_THE_KEY = setOf("address", "port", "transport", "uuid", "server_name",
            "public_key", "short_id", "fingerprint", "path", "mode")
        val NOW: Instant = Instant.parse("2026-12-05T09:30:00.750Z")
        val KEY: String = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { (it * 7 + 3).toByte() })
    }
}
