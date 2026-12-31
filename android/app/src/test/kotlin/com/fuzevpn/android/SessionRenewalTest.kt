package com.fuzevpn.android

import java.io.File
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The native owner of renewable sessions (docs/session-renewal-api.md of the API) against a
 * scripted server: every row of the contract's response table, the request written before it
 * leaves and repeated identically, the resume after a restart, the absence of any replay, the
 * single atomic commit, the logout written before the session is erased and sent until the
 * server answers, and logs without values.
 */
class SessionRenewalTest {
    /** True time: the server's clock (its Date header) and the monotonic clock follow it. */
    private var clock = START
    /** How far the device's wall clock is from true time. */
    private var skew: Duration = Duration.ZERO
    /** When set, a request waits for it before its answer, holding R. */
    private var hold: CompletableDeferred<Unit>? = null
    private val memory = LinkedHashMap<SecureStorageSlot, String>()
    private val logs = mutableListOf<String>()
    private val sent = mutableListOf<Sent>()
    private val answers = ArrayDeque<(SessionRenewalContract.Request) -> SessionRenewalContract.Response>()
    private val pauses = mutableListOf<Long>()
    /** Runs inside a pause, as something done while a sender waits. */
    private var onPause: (() -> Unit)? = null
    private val commits = mutableListOf<SessionRotation>()
    private val background = mutableListOf<suspend () -> Unit>()
    /** Writes to these slots fail, as with a Keystore that cannot encrypt. */
    private val failingWrites = mutableSetOf<SecureStorageSlot>()
    /** Deletes of these slots fail too. */
    private val failingDeletes = mutableSetOf<SecureStorageSlot>()
    private var current = true
    private val slots = SessionRenewalSlots(
        SecureStorageKeyPolicy.accountSession(ACCOUNT),
        SecureStorageKeyPolicy.accountSessionRefresh(ACCOUNT),
        SecureStorageKeyPolicy.accountSessionRenewalPending(ACCOUNT),
    )
    private val logouts = SecureStorageKeyPolicy.sessionLogoutPending()

    private class Sent(val request: SessionRenewalContract.Request, val physical: Boolean, val pendingAtSend: String?) {
        val authorization get() = request.headers["authorization"]
        val requestId get() = JSONObject(String(request.body, StandardCharsets.UTF_8)).getString("request_id")
        val path get() = request.url.removePrefix(BASE)
    }

    private val transport = object : SessionRenewalTransport {
        override suspend fun send(request: SessionRenewalContract.Request, physical: Boolean,
            isCurrent: () -> Boolean): SessionRenewalContract.Response {
            sent += Sent(request, physical, memory[slots.pending])
            if (request.route != "logout") hold?.await()
            val answer = answers.removeFirstOrNull() ?: throw AssertionError("unexpected request to ${request.url}")
            return answer(request)
        }
    }

    private val host = object : SessionRenewalHost {
        override suspend fun <T> locked(block: () -> T): T = block()
        override fun checkCurrent() { if (!current) throw VpnNativeException("session_operation_cancelled") }
        override fun commit(rotation: SessionRotation) {
            commits += rotation
            memory[rotation.slots.access] = rotation.access
            rotation.refresh?.let { memory[rotation.slots.refresh] = it }
            memory.remove(rotation.slots.pending)
        }
        override val physical: Boolean get() = false
        override fun isCurrent(): Boolean = true
    }

    private fun renewal(random: SecureRandom = SecureRandom()) = SessionRenewal(
        transport = transport,
        baseUrl = BASE,
        slots = { assertEquals(ACCOUNT, it); slots },
        read = { slot ->
            memory[slot]?.also {
                // As SecureKeystoreStore: a lost key or a failed authentication, an unavailable Keystore.
                if (it == UNDECRYPTABLE) throw SecureStorageException("secure_storage_corrupt")
                if (it == UNAVAILABLE) throw SecureStorageException("secure_storage_read_failed")
            }
        },
        write = { slot, value ->
            if (slot in failingWrites) throw SecureStorageException("secure_storage_write_failed")
            memory[slot] = value
        },
        delete = {
            if (it in failingDeletes) throw SecureStorageException("secure_storage_write_failed")
            memory.remove(it)
        },
        background = { background += it },
        log = { logs += it },
        now = { clock.plus(skew) },
        random = random,
        pause = { pauses += it; clock = clock.plusMillis(it); onPause?.invoke() },
        monotonicNanos = { Duration.between(START, clock).toNanos() },
    )

    @After fun noValueReachesTheLog() {
        val secrets = sent.flatMap { listOfNotNull(it.authorization?.removePrefix("Bearer "), it.request.url) } +
            sent.mapNotNull { runCatching { it.requestId }.getOrNull() } +
            listOf(LEGACY, ACCESS_2, REFRESH_1, REFRESH_2, REFRESH_3, GUEST)
        for (line in logs) for (secret in secrets) assertFalse("$line names a value", line.contains(secret))
    }

    @Test fun requestIdsAreThirtyTwoRandomBytesInCanonicalBase64UrlWithoutPadding() {
        val ids = List(200) { SessionRenewalContract.newRequestId(SecureRandom()) }
        assertEquals(200, ids.toSet().size)
        for (id in ids) {
            assertEquals(43, id.length)
            assertTrue(id, Regex("[A-Za-z0-9_-]{43}").matches(id))
            assertEquals(32, Base64.getUrlDecoder().decode(id).size)
            assertTrue(SessionRenewalContract.isRequestId(id))
        }
        val canonical = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32))
        assertTrue(SessionRenewalContract.isRequestId(canonical))
        // The last character carries 2 bits: any other low bit set is a non-canonical spelling.
        assertFalse(SessionRenewalContract.isRequestId(canonical.dropLast(1) + "B"))
        assertFalse(SessionRenewalContract.isRequestId("$canonical="))
        assertFalse(SessionRenewalContract.isRequestId(canonical.dropLast(1)))
        assertFalse(SessionRenewalContract.isRequestId(canonical.dropLast(1) + "+"))
    }

    @Test fun theRequestsAreTheContractRoutes() {
        val pending = PendingRenewal(SessionRenewalContract.UPGRADE, LEGACY, ID)
        val upgrade = SessionRenewalContract.rotation(BASE, pending)
        assertEquals("${BASE}v1/auth/session/upgrade", upgrade.url)
        // Closed with its answer: Android would keep the connection open, and the next request would send
        // on it even once a tunnel has come up or gone, by a path that no longer answers.
        assertEquals(mapOf("accept" to "application/json", "cache-control" to "no-store", "connection" to "close",
            "authorization" to "Bearer $LEGACY", "content-type" to "application/json; charset=utf-8"), upgrade.headers)
        assertEquals("""{"request_id":"$ID"}""", String(upgrade.body, StandardCharsets.UTF_8))
        val refresh = SessionRenewalContract.rotation(BASE, PendingRenewal(SessionRenewalContract.REFRESH, REFRESH_1, ID))
        assertEquals("${BASE}v1/auth/session/refresh", refresh.url)
        assertEquals("Bearer $REFRESH_1", refresh.headers["authorization"])
        assertEquals("close", refresh.headers["connection"])
        // Logout: the refresh token, no body, no content type and no browser-context header.
        val logout = SessionRenewalContract.logout(BASE, REFRESH_1)
        assertEquals("${BASE}v1/auth/logout", logout.url)
        assertEquals(mapOf("accept" to "application/json", "cache-control" to "no-store", "connection" to "close",
            "authorization" to "Bearer $REFRESH_1"), logout.headers)
        assertEquals(0, logout.body.size)
        // A guest: its credential in the body, no token, and no consent (it was given with the guest).
        val guest = SessionRenewalContract.guest(BASE, GUEST)
        assertEquals("${BASE}v1/auth/guest", guest.url)
        assertEquals(mapOf("accept" to "application/json", "cache-control" to "no-store", "connection" to "close",
            "content-type" to "application/json; charset=utf-8"), guest.headers)
        assertEquals("""{"guest_credential":"$GUEST"}""", String(guest.body, StandardCharsets.UTF_8))
    }

    @Test fun storedValuesHaveTheFormatDartWritesAndReads() {
        val access = AccessGrant(ACCESS_2, Instant.parse("2026-11-08T14:00:00Z"))
        assertEquals("""{"access_token":"$ACCESS_2","expires_at":"2026-11-08T14:00:00.000Z"}""", access.encode())
        assertEquals("2026-11-08T14:00:00.123456Z", dartTimestamp(Instant.parse("2026-11-08T14:00:00.123456Z")))
        assertEquals("2026-11-08T14:00:00.120Z", dartTimestamp(Instant.parse("2026-11-08T14:00:00.12Z")))
        assertEquals(access, AccessGrant.decode(access.encode()))
        // The two-key access format of the system resume and of storageReadSession.
        assertEquals(Instant.parse("2026-11-08T14:00:00Z"),
            validateSystemVpnSessionPayload(access.encode(), Instant.MIN)!!.expiresAt)
        val refresh = RefreshGrant(REFRESH_1, Instant.parse("2027-11-08T13:00:00Z"))
        assertEquals("""{"refresh_token":"$REFRESH_1","refresh_expires_at":"2027-11-08T13:00:00.000Z"}""", refresh.encode())
        assertEquals(refresh, RefreshGrant.decode(refresh.encode()))
        val pending = PendingRenewal(SessionRenewalContract.REFRESH, REFRESH_1, ID)
        assertEquals("""{"route":"refresh","presented_token":"$REFRESH_1","request_id":"$ID"}""", pending.encode())
        assertEquals(pending, PendingRenewal.decode(pending.encode()))
        assertNull(PendingRenewal.decode("""{"route":"logout","presented_token":"$REFRESH_1","request_id":"$ID"}"""))
        assertNull(PendingRenewal.decode("""{"route":"refresh","presented_token":"$REFRESH_1","request_id":"short"}"""))
        assertNull(RefreshGrant.decode("""{"refresh_token":"$REFRESH_1","refresh_expires_at":"2027-11-08T13:00:00Z","x":"y"}"""))
    }

    @Test fun renewalAndSystemResumeReadTheSameGrantButOnlyResumeRequiresUsability() {
        // A different field order and spacing must survive in the digest of the original UTF-8 bytes.
        val payload = """{"expires_at":"2026-11-14T12:00:00Z", "access_token":"é"}"""
        assertEquals(AccessGrant("é", START), AccessGrant.decode(payload))
        assertNull(validateSystemVpnSessionPayload(payload, START, START))
        val session = validateSystemVpnSessionPayload(payload, START, START.plusSeconds(1))!!
        assertEquals(START, session.expiresAt)
        assertEquals("32f0db4f7cdbb04cb93e82df7223b6c6e2ea57e6a00723b18cb13cd619c6da0c", session.fingerprint)
        assertNull(AccessGrant.decode(payload.replace(START.toString(), Instant.MIN.toString())))
    }

    @Test fun evenRenewableSessionsMustHaveAnIntactTwoFieldAccessPayload() {
        val grant = AccessGrant("a".repeat(4096), START)
        val largest = grant.encode().padEnd(8192)
        assertEquals(grant, AccessGrant.decode(largest))
        assertNotNull(validateSystemVpnSessionPayload(largest, START.minusSeconds(1)))
        for (invalid in listOf(
            largest + " ",
            grant.copy(token = grant.token + "a").encode(),
            grant.copy(token = "a\nb").encode(),
            grant.copy(token = "   ").encode(),
            """{"access_token":42,"expires_at":"$START"}""",
            """{"access_token":"a","expires_at":42}""",
            """{"access_token":"a","expires_at":"$START","extra":true}""",
            """{"access_token":"a","expires_at":"tomorrow"}""",
        )) {
            assertNull(AccessGrant.decode(invalid))
            assertNull(validateSystemVpnSessionPayload(invalid, START, START.plusSeconds(60)))
        }
    }

    @Test fun sessionObjectsKeepTokensAndRequestIdentifiersOutOfTheirText() {
        val grant = newAccess()
        val values = listOf(
            grant,
            SessionAccess(SessionKind.RENEWABLE, grant.encode()),
            RefreshGrant(REFRESH_1, START.plus(YEAR)),
            PendingRenewal(SessionRenewalContract.REFRESH, REFRESH_1, ID),
        )
        for (value in values) {
            assertTrue(value.toString().contains("redacted=true"))
            for (secret in listOf(grant.token, REFRESH_1, ID)) assertFalse(value.toString().contains(secret))
        }
    }

    @Test fun anUpgradeIsWrittenBeforeItLeavesAndItsPairIsCommittedOnce() = runBlocking {
        classic()
        answers += { request ->
            // Durable before the request leaves: route, presented token and request id together.
            val pending = PendingRenewal.decode(memory.getValue(slots.pending))!!
            assertEquals(PendingRenewal(SessionRenewalContract.UPGRADE, LEGACY, sent.last().requestId), pending)
            assertTrue(commits.isEmpty())
            pair(request)
        }
        val result = renewal().upgrade(ACCOUNT, host)
        assertEquals(SessionKind.RENEWABLE, result.kind)
        assertEquals(newAccess().encode(), result.payload)
        assertEquals("v1/auth/session/upgrade", sent.single().path)
        assertEquals("Bearer $LEGACY", sent.single().authorization)
        assertTrue(SessionRenewalContract.isRequestId(sent.single().requestId))
        val rotation = commits.single()
        assertEquals(classicPayload(), rotation.previousAccess)
        assertEquals(newAccess().encode(), memory[slots.access])
        assertEquals(RefreshGrant(REFRESH_2, clock.plus(YEAR)).encode(), memory[slots.refresh])
        assertNull(memory[slots.pending])
        // Converted: a second upgrade returns it without a request.
        assertEquals(SessionAccess(SessionKind.RENEWABLE, newAccess().encode()), renewal().upgrade(ACCOUNT, host))
        assertEquals(1, sent.size)
    }

    @Test fun eachRowOfTheResponseTableHasItsOutcome() = runBlocking {
        data class Row(val name: String, val route: String, val status: Int?, val error: String? = null,
            val retryAfter: String? = null)
        val rows = listOf(
            Row("400 invalid id", SessionRenewalContract.REFRESH, 400, "invalid_session_request_id"),
            Row("400 invalid json", SessionRenewalContract.UPGRADE, 400, "invalid_json"),
            Row("401", SessionRenewalContract.REFRESH, 401, "unauthorized"),
            Row("401 upgrade", SessionRenewalContract.UPGRADE, 401, "unauthorized"),
            Row("404 upgrade", SessionRenewalContract.UPGRADE, 404),
            Row("404 refresh", SessionRenewalContract.REFRESH, 404),
            Row("409 conflict", SessionRenewalContract.UPGRADE, 409, "session_upgrade_conflict"),
            Row("409 transition", SessionRenewalContract.REFRESH, 409, "session_transition"),
            Row("409 conflict on refresh", SessionRenewalContract.REFRESH, 409, "session_upgrade_conflict"),
            Row("429", SessionRenewalContract.REFRESH, 429, "rate_limited", "30"),
            Row("500", SessionRenewalContract.REFRESH, 500, "server_error"),
            Row("503", SessionRenewalContract.UPGRADE, 503, "session_renewal_unavailable"),
            Row("network", SessionRenewalContract.REFRESH, null),
        )
        for (row in rows) {
            reset()
            if (row.route == SessionRenewalContract.UPGRADE) classic() else renewable(accessIn = Duration.ofMinutes(2))
            val stored = memory.toMap()
            repeat(2) {
                answers += { _ ->
                    row.status?.let { status -> response(status, """{"error":"${row.error}","message":"m"}""", row.retryAfter) }
                        ?: throw SessionTransportFailure()
                }
            }
            val outcome = runCatching {
                if (row.route == SessionRenewalContract.UPGRADE) renewal().upgrade(ACCOUNT, host)
                else renewal().ensureFresh(ACCOUNT, host)
            }
            val error = outcome.exceptionOrNull() as? SessionRenewalException
            val pendingKept = memory[slots.pending] != null
            when (row.name) {
                "400 invalid id", "400 invalid json" -> {
                    assertEquals(row.name, SessionRenewalException.INVALID, error?.code)
                    assertFalse(row.name, pendingKept)
                    assertEquals(row.name, 1, sent.size)
                }
                "401", "401 upgrade" -> {
                    assertEquals(row.name, SessionRenewalException.UNAUTHORIZED, error?.code)
                    assertFalse(row.name, pendingKept)
                    assertEquals(row.name, 1, sent.size)
                }
                "404 upgrade" -> {
                    // The server does not know the contract yet: the classic session goes on, nothing written.
                    assertEquals(row.name, SessionAccess(SessionKind.CLASSIC, classicPayload()), outcome.getOrNull())
                    assertEquals(row.name, stored, memory.toMap())
                    assertEquals(row.name, 1, sent.size)
                }
                "409 conflict" -> {
                    assertEquals(row.name, SessionAccess(SessionKind.CLASSIC, classicPayload()), outcome.getOrNull())
                    assertFalse(row.name, pendingKept)
                    assertEquals(row.name, 1, sent.size)
                }
                "429" -> {
                    assertEquals(row.name, SessionRenewalException.UNAVAILABLE, error?.code)
                    assertEquals(row.name, 30L, error?.retryAfterSeconds)
                    assertTrue(row.name, pendingKept)
                    assertEquals(row.name, 1, sent.size)
                }
                else -> {
                    // Kept and sent again identically, once, after a pause.
                    assertEquals(row.name, SessionRenewalException.UNAVAILABLE, error?.code)
                    assertTrue(row.name, pendingKept)
                    assertEquals(row.name, 2, sent.size)
                    assertEquals(row.name, sent[0].requestId, sent[1].requestId)
                    assertEquals(row.name, sent[0].authorization, sent[1].authorization)
                    assertEquals(row.name, listOf(1_000L), pauses)
                    assertEquals(row.name, if (row.status == null) null else 2L, error?.retryAfterSeconds)
                }
            }
            assertTrue(row.name, commits.isEmpty())
            if (!pendingKept && row.name != "404 upgrade") {
                assertEquals(row.name, stored, memory.toMap())
            }
        }
    }

    @Test fun anUnusableSuccessIsKeptPendingLikeALostAnswer() = runBlocking {
        for (bad in listOf(response(200, pairBody(), cacheControl = null), response(200, "{not json"),
                response(200, pairBody().replace(REFRESH_2, "")), response(200, pairBody().replace("Z\"", "\"")))) {
            reset()
            renewable(accessIn = Duration.ofMinutes(1))
            answers += { bad }
            answers += { bad }
            val error = assertThrows(SessionRenewalException::class.java) { runBlocking { renewal().ensureFresh(ACCOUNT, host) } }
            assertEquals(SessionRenewalException.UNAVAILABLE, error.code)
            assertTrue(commits.isEmpty())
            assertEquals(sent[0].requestId, sent[1].requestId)
            assertTrue(memory[slots.pending] != null)
        }
    }

    @Test fun aLostAnswerIsSentAgainIdenticallyAndItsPairCommitted() = runBlocking {
        renewable(accessIn = Duration.ofMinutes(4))
        answers += { throw SessionTransportFailure() }
        answers += { pair(it) }
        val result = renewal().ensureFresh(ACCOUNT, host)
        assertEquals(newAccess().encode(), result.payload)
        assertEquals(2, sent.size)
        assertEquals(sent[0].requestId, sent[1].requestId)
        assertEquals(listOf("Bearer $REFRESH_1", "Bearer $REFRESH_1"), sent.map { it.authorization })
        assertEquals(sent[0].pendingAtSend, sent[1].pendingAtSend)
        assertEquals(1, commits.size)
    }

    @Test fun aPendingRequestIsResumedIdenticallyAfterARestart() = runBlocking {
        renewable(accessIn = Duration.ofMinutes(3))
        repeat(2) { answers += { response(503, """{"error":"server_error"}""") } }
        assertThrows(SessionRenewalException::class.java) { runBlocking { renewal().ensureFresh(ACCOUNT, host) } }
        val stored = memory.getValue(slots.pending)
        // A new process: nothing kept in memory, the request is read back and sent as it was.
        clock = clock.plus(Duration.ofHours(3))
        answers += { pair(it) }
        val restarted = renewal(random = FixedRandom()).ensureFresh(ACCOUNT, host)
        assertEquals(newAccess().encode(), restarted.payload)
        assertEquals(3, sent.size)
        assertEquals(1, sent.map { it.requestId }.toSet().size)
        assertEquals(stored, sent.last().pendingAtSend)
        assertNull(memory[slots.pending])
    }

    @Test fun anUpgradeLeftPendingIsResumedBeforeAnythingElse() = runBlocking {
        classic()
        repeat(2) { answers += { throw SessionTransportFailure() } }
        assertThrows(SessionRenewalException::class.java) { runBlocking { renewal().upgrade(ACCOUNT, host) } }
        // The legacy access may already be retired by the server: ensureFresh resumes the upgrade.
        answers += { pair(it) }
        assertEquals(SessionKind.RENEWABLE, renewal().ensureFresh(ACCOUNT, host).kind)
        assertEquals(1, sent.map { it.requestId }.toSet().size)
        assertEquals(listOf("v1/auth/session/upgrade"), sent.map { it.path }.distinct())
    }

    @Test fun noRetiredRefreshTokenIsEverPresentedAgain() = runBlocking {
        renewable(accessIn = Duration.ofMinutes(1))
        answers += { pair(it) }
        renewal().ensureFresh(ACCOUNT, host)
        clock = clock.plus(Duration.ofMinutes(58))
        answers += { pair(it, access = "access-3", refresh = REFRESH_3) }
        renewal().ensureFresh(ACCOUNT, host)
        assertEquals(listOf("Bearer $REFRESH_1", "Bearer $REFRESH_2"), sent.map { it.authorization })
        assertNotEquals(sent[0].requestId, sent[1].requestId)
        // A request naming a credential the session no longer holds is dropped, never sent.
        memory[slots.pending] = PendingRenewal(SessionRenewalContract.REFRESH, REFRESH_1, ID).encode()
        clock = clock.plus(Duration.ofMinutes(58))
        answers += { pair(it, access = "access-4", refresh = "fr1.refresh-4") }
        renewal().ensureFresh(ACCOUNT, host)
        assertEquals("Bearer $REFRESH_3", sent.last().authorization)
        assertNotEquals(ID, sent.last().requestId)
        assertTrue(sent.none { it.authorization == "Bearer $REFRESH_1" && it.requestId == ID })
    }

    @Test fun anUnreadablePendingRequestIsNeitherReplacedNorSent() = runBlocking {
        renewable(accessIn = Duration.ofMinutes(1))
        memory[slots.pending] = """{"route":"refresh"}"""
        val error = assertThrows(SessionRenewalException::class.java) { runBlocking { renewal().ensureFresh(ACCOUNT, host) } }
        assertEquals(SessionRenewalException.INVALID, error.code)
        assertTrue(sent.isEmpty())
        assertEquals("""{"route":"refresh"}""", memory[slots.pending])
    }

    @Test fun aResentRequestRestoringAnAccessAlreadyOverIsRenewedOnceMoreAtOnce() = runBlocking {
        renewable(accessIn = Duration.ofMinutes(-90))
        // The answer to the first send is lost; the identical resend restores the pair with its
        // original expiry, which the server's own Date says is over.
        answers += { throw SessionTransportFailure() }
        answers += { pair(it, accessExpiry = clock.minusSeconds(1)) }
        answers += { pair(it, access = "access-3", refresh = REFRESH_3, accessExpiry = clock.minusSeconds(1)) }
        val result = renewal().ensureFresh(ACCOUNT, host)
        assertEquals(listOf("Bearer $REFRESH_1", "Bearer $REFRESH_1", "Bearer $REFRESH_2"), sent.map { it.authorization })
        assertEquals(sent[0].requestId, sent[1].requestId)
        assertNotEquals(sent[1].requestId, sent[2].requestId)
        assertEquals(2, commits.size)
        // At most one follow-up: the second expired access is returned as it is.
        assertEquals(AccessGrant("access-3", clock.minusSeconds(1)).encode(), result.payload)
        assertEquals(RefreshGrant(REFRESH_3, clock.plus(YEAR)).encode(), memory[slots.refresh])
        // A request read back after a restart is a resend too.
        reset()
        renewable(accessIn = Duration.ofMinutes(-90))
        memory[slots.pending] = PendingRenewal(SessionRenewalContract.REFRESH, REFRESH_1, ID).encode()
        answers += { pair(it, accessExpiry = clock.minusSeconds(1)) }
        answers += { pair(it, access = "access-3", refresh = REFRESH_3) }
        assertEquals(AccessGrant("access-3", clock.plus(Duration.ofHours(1))).encode(), renewal().ensureFresh(ACCOUNT, host).payload)
        assertEquals(listOf(ID), sent.take(1).map { it.requestId })
        assertEquals(2, sent.size)
    }

    // Review of 15/11: with the device clock one hour ahead, every pair looked expired on receipt:
    // two rotations per call, and the access returned still looked expired.
    @Test fun aDeviceClockAheadNeverChurnsRotations() = runBlocking {
        skew = Duration.ofHours(1)
        renewable(accessIn = Duration.ofMinutes(50))
        val renewal = renewal()
        answers += { pair(it) }
        assertEquals(newAccess().encode(), renewal.ensureFresh(ACCOUNT, host).payload)
        assertEquals("a first send is never followed up", 1, sent.size)
        // Judged on the lifetime the server stated (one hour from its Date), not on the device clock.
        assertEquals(newAccess().encode(), renewal.ensureFresh(ACCOUNT, host).payload)
        assertEquals(newAccess().encode(), renewal.accessHoldingTunnel(ACCOUNT, host))
        clock = clock.plus(Duration.ofMinutes(54))
        renewal.ensureFresh(ACCOUNT, host)
        assertEquals(1, sent.size)
        clock = clock.plus(Duration.ofMinutes(2))
        answers += { pair(it, access = "access-3", refresh = REFRESH_3) }
        assertEquals(AccessGrant("access-3", clock.plus(Duration.ofHours(1))).encode(), renewal.ensureFresh(ACCOUNT, host).payload)
        assertEquals(listOf("Bearer $REFRESH_1", "Bearer $REFRESH_2"), sent.map { it.authorization })
    }

    @Test fun aDeviceClockBehindStillRenewsInTime() = runBlocking {
        skew = Duration.ofHours(-1)
        renewable(accessIn = Duration.ofMinutes(-10))
        val renewal = renewal()
        // On the device clock the stored access still has 50 minutes: no request yet.
        assertEquals(SessionKind.RENEWABLE, renewal.ensureFresh(ACCOUNT, host).kind)
        assertTrue(sent.isEmpty())
        // Dart then received a 401 and forces the refresh: the server's dates prevail.
        answers += { pair(it) }
        assertEquals(newAccess().encode(), renewal.ensureFresh(ACCOUNT, host, force = true).payload)
        // The new pair is judged on the server's lifetime: renewed 4 minutes before its end, although
        // the device clock still gives it more than an hour.
        clock = clock.plus(Duration.ofMinutes(54))
        renewal.ensureFresh(ACCOUNT, host)
        assertEquals(1, sent.size)
        clock = clock.plus(Duration.ofMinutes(2))
        answers += { pair(it, access = "access-3", refresh = REFRESH_3) }
        renewal.ensureFresh(ACCOUNT, host)
        assertEquals(listOf("Bearer $REFRESH_1", "Bearer $REFRESH_2"), sent.map { it.authorization })
    }

    @Test fun aForcedRefreshRenewsWhateverTheDeviceClockSays() = runBlocking {
        classic()
        assertEquals(SessionAccess(SessionKind.CLASSIC, classicPayload()), renewal().ensureFresh(ACCOUNT, host, force = true))
        assertTrue(sent.isEmpty())
        reset()
        renewable(accessIn = Duration.ofHours(1))
        answers += { pair(it) }
        assertEquals(newAccess().encode(), renewal().ensureFresh(ACCOUNT, host, force = true).payload)
        assertEquals("Bearer $REFRESH_1", sent.single().authorization)
        // A grant that looks over on the device clock is still presented: the server answers.
        reset()
        renewable(accessIn = Duration.ofHours(1), refreshIn = Duration.ofSeconds(-1))
        answers += { response(401, """{"error":"unauthorized"}""") }
        assertEquals(SessionRenewalException.UNAUTHORIZED, assertThrows(SessionRenewalException::class.java) {
            runBlocking { renewal().ensureFresh(ACCOUNT, host, force = true) } }.code)
        assertEquals(1, sent.size)
    }

    // Review of 15/11: only the first send of an upgrade just created may learn that the server does
    // not know the contract. A resent one may already have converted the session.
    @Test fun a404ToAResentUpgradeKeepsItPending() = runBlocking {
        classic()
        val legacy = memory.getValue(slots.access)
        answers += { throw SessionTransportFailure() }
        answers += { response(404, """{"error":"not_found"}""") }
        val resent = assertThrows(SessionRenewalException::class.java) { runBlocking { renewal().upgrade(ACCOUNT, host) } }
        assertEquals(SessionRenewalException.UNAVAILABLE, resent.code)
        val pending = memory.getValue(slots.pending)
        assertEquals(sent[0].requestId, sent[1].requestId)
        // Read back by a new process: still a resend.
        clock = clock.plus(Duration.ofMinutes(5))
        repeat(2) { answers += { response(404, """{"error":"not_found"}""") } }
        assertEquals(SessionRenewalException.UNAVAILABLE, assertThrows(SessionRenewalException::class.java) {
            runBlocking { renewal().ensureFresh(ACCOUNT, host) } }.code)
        assertEquals(pending, memory[slots.pending])
        assertEquals(legacy, memory[slots.access])
        assertEquals(4, sent.size)
        assertEquals(1, sent.map { it.requestId }.toSet().size)
    }

    @Test fun aRefusalAsInvalidAfterTheSessionEndedLeavesItsCleanupToThePurge() = runBlocking {
        renewable(accessIn = Duration.ofMinutes(1))
        answers += { current = false; response(400, """{"error":"invalid_session_request_id"}""") }
        assertEquals("session_operation_cancelled", assertThrows(VpnNativeException::class.java) {
            runBlocking { renewal().ensureFresh(ACCOUNT, host) } }.code)
        assertTrue(memory[slots.pending] != null)
    }

    @Test fun retryAfterIsHonouredAcrossCalls() = runBlocking {
        renewable(accessIn = Duration.ofMinutes(1))
        answers += { response(429, """{"error":"rate_limited"}""", "120") }
        val renewal = renewal()
        assertEquals(120L, assertThrows(SessionRenewalException::class.java) {
            runBlocking { renewal.ensureFresh(ACCOUNT, host) } }.retryAfterSeconds)
        clock = clock.plusSeconds(30)
        val waiting = assertThrows(SessionRenewalException::class.java) { runBlocking { renewal.ensureFresh(ACCOUNT, host) } }
        assertEquals(SessionRenewalException.UNAVAILABLE, waiting.code)
        assertEquals(90L, waiting.retryAfterSeconds)
        assertEquals(1, sent.size)
        clock = clock.plusSeconds(91)
        answers += { pair(it) }
        assertEquals(newAccess().encode(), renewal.ensureFresh(ACCOUNT, host).payload)
        assertEquals(sent[0].requestId, sent[1].requestId)
        assertEquals(120L, SessionRenewalContract.retryAfterSeconds("Sat, 14 Nov 2026 12:02:00 GMT",
            Instant.parse("2026-11-14T12:00:00Z")))
        assertNull(SessionRenewalContract.retryAfterSeconds("soon", clock))
    }

    @Test fun absoluteRetryAfterUsesServerTimeAndThenTheMonotonicDeadline() {
        val date = "Sat, 14 Nov 2026 12:00:00 GMT"
        val retry = "Sat, 14 Nov 2026 12:02:00 GMT"
        val noon = Instant.parse("2026-11-14T12:00:00Z")
        for (deviceTime in listOf(noon.minusSeconds(3600), noon.plusSeconds(3600))) {
            assertEquals(120L, SessionRenewalContract.retryAfterSeconds(retry, deviceTime, date))
            assertEquals(120L, SessionRenewalContract.retryAfterSeconds("120", deviceTime, date))
            assertEquals(0L, SessionRenewalContract.retryAfterSeconds(date, deviceTime, retry))
            assertEquals(86_400L, SessionRenewalContract.retryAfterSeconds(
                "Mon, 16 Nov 2026 12:00:00 GMT", deviceTime, date))
        }
        assertEquals(120L, SessionRenewalContract.retryAfterSeconds(retry, noon, "unreadable"))
        renewable(accessIn = Duration.ofMinutes(1))
        skew = Duration.ofHours(-1)
        val renewal = renewal()
        answers += { response(429, """{"error":"rate_limited"}""",
            DateTimeFormatter.RFC_1123_DATE_TIME.format(clock.plusSeconds(120).atOffset(ZoneOffset.UTC))) }
        fun remaining() = assertThrows(SessionRenewalException::class.java) {
            runBlocking { renewal.ensureFresh(ACCOUNT, host, force = true) }
        }.retryAfterSeconds
        assertEquals(120L, remaining())
        clock = clock.plusSeconds(30)
        skew = Duration.ofHours(1)
        assertEquals(90L, remaining())
        assertEquals(1, sent.size)
    }

    // Only a service that did not answer leaves the delay out: Flutter reads that as a service out of reach,
    // and offers the tunnel ready on the device. « Retry-After: 0 », or a date already past, still answers.
    @Test fun anAnsweredRefusalAlwaysNamesADelay() {
        renewable(accessIn = Duration.ofMinutes(1))
        val past = DateTimeFormatter.RFC_1123_DATE_TIME.format(clock.minusSeconds(60).atOffset(ZoneOffset.UTC))
        fun delay(answer: () -> SessionRenewalContract.Response): Long? {
            repeat(2) { answers += { answer() } } // A channel call sends twice at most.
            val failure = assertThrows(SessionRenewalException::class.java) {
                runBlocking { renewal().ensureFresh(ACCOUNT, host) }
            }
            assertEquals(SessionRenewalException.UNAVAILABLE, failure.code)
            answers.clear()
            return failure.retryAfterSeconds
        }
        for (status in listOf(429, 500, 503)) for (retryAfter in listOf("0", "-5", past)) {
            assertEquals("$status, Retry-After: $retryAfter", 1L, delay {
                response(status, """{"error":"busy"}""", retryAfter) })
        }
        assertNull(delay { throw SessionTransportFailure() })
    }

    @Test fun onlyAnExpiringRenewableSessionIsRenewed() = runBlocking {
        classic()
        assertEquals(SessionAccess(SessionKind.CLASSIC, classicPayload()), renewal().ensureFresh(ACCOUNT, host))
        reset()
        renewable(accessIn = Duration.ofMinutes(5).plusSeconds(1))
        assertEquals(SessionKind.RENEWABLE, renewal().ensureFresh(ACCOUNT, host).kind)
        assertTrue(sent.isEmpty())
        clock = clock.plusSeconds(2)
        answers += { pair(it) }
        assertEquals(newAccess().encode(), renewal().ensureFresh(ACCOUNT, host).payload)
        assertEquals(1, sent.size)
        // An upgrade of a converted session sends nothing, even with its access over.
        reset()
        renewable(accessIn = Duration.ofMinutes(-30))
        assertEquals(SessionKind.RENEWABLE, renewal().upgrade(ACCOUNT, host).kind)
        assertTrue(sent.isEmpty())
    }

    @Test fun aRenewalGrantOverNeedsANewAuthentication() = runBlocking {
        renewable(accessIn = Duration.ofMinutes(-30), refreshIn = Duration.ofSeconds(-1))
        val error = assertThrows(SessionRenewalException::class.java) { runBlocking { renewal().ensureFresh(ACCOUNT, host) } }
        assertEquals(SessionRenewalException.REFRESH_EXPIRED, error.code)
        assertTrue(sent.isEmpty())
        assertNull(memory[slots.pending])
    }

    @Test fun anEndWhileReacquiringTheTunnelPreventsTheRotationCommit() {
        renewable(accessIn = Duration.ofMinutes(1))
        val before = memory.toMap()
        answers += { pair(it) }
        val ending = object : SessionRenewalHost by host {
            var locks = 0
            override suspend fun <T> locked(block: () -> T): T {
                if (++locks == 2) current = false
                return block()
            }
        }
        val error = assertThrows(VpnNativeException::class.java) {
            runBlocking { renewal().ensureFresh(ACCOUNT, ending) }
        }
        assertEquals("session_operation_cancelled", error.code)
        assertEquals(2, ending.locks)
        assertTrue(commits.isEmpty())
        assertNotNull(memory[slots.pending])
        assertEquals(before, memory - slots.pending)
    }

    @Test fun anAnswerForASessionThatChangedMeanwhileIsNeverCommitted() = runBlocking {
        renewable(accessIn = Duration.ofMinutes(1))
        val replacement = AccessGrant("new-login", clock.plus(Duration.ofDays(30))).encode()
        answers += { request ->
            // Dart stored another session meanwhile, which removed the renewal state.
            memory[slots.access] = replacement
            memory.remove(slots.refresh)
            memory.remove(slots.pending)
            pair(request)
        }
        assertEquals(SessionAccess(SessionKind.CLASSIC, replacement), renewal().ensureFresh(ACCOUNT, host))
        assertTrue(commits.isEmpty())
        assertEquals(replacement, memory[slots.access])
        assertNull(memory[slots.refresh])
    }

    @Test fun aRefusalAfterAnotherRotationReadsTheStorageAgain() = runBlocking {
        renewable(accessIn = Duration.ofMinutes(1))
        answers += { _ ->
            // Another renewal committed first: this request's credential is retired.
            memory[slots.access] = newAccess().encode()
            memory[slots.refresh] = RefreshGrant(REFRESH_2, clock.plus(YEAR)).encode()
            memory.remove(slots.pending)
            response(401, """{"error":"unauthorized"}""")
        }
        assertEquals(SessionAccess(SessionKind.RENEWABLE, newAccess().encode()), renewal().ensureFresh(ACCOUNT, host))
        assertEquals(1, sent.size)
    }

    @Test fun aSessionThatEndedStopsTheRenewalAndKeepsItsRequest() = runBlocking {
        renewable(accessIn = Duration.ofMinutes(1))
        answers += { throw VpnNativeException("session_operation_cancelled") }
        val error = assertThrows(VpnNativeException::class.java) { runBlocking { renewal().ensureFresh(ACCOUNT, host) } }
        assertEquals("session_operation_cancelled", error.code)
        assertTrue(memory[slots.pending] != null)
        current = false
        assertThrows(VpnNativeException::class.java) { runBlocking { renewal().ensureFresh(ACCOUNT, host) } }
        assertEquals(1, sent.size)
    }

    @Test fun theLogoutRecordIsGlobalAndOutlivesTheSessionPurge() {
        assertEquals(SecureStorageSlot(SecureKeystoreStore.GLOBAL_SCOPE, "fuzevpn.session.logout_pending"), logouts)
        assertFalse(SecureStorageKeyPolicy.isSessionSlot(logouts.scope, logouts.key))
        val entries = listOf(PendingLogout(REFRESH_1, PendingLogout.REFRESH), PendingLogout(LEGACY, PendingLogout.ACCESS))
        assertEquals(entries, PendingLogout.decode(PendingLogout.encode(entries)))
        for (bad in listOf("{}", "[{\"token\":\"\",\"grant\":\"access\"}]", "[{\"token\":\"t\",\"grant\":\"other\"}]",
                "[{\"token\":\"t\",\"grant\":\"access\",\"x\":\"y\"}]", "not json")) {
            assertNull(bad, PendingLogout.decode(bad))
        }
        assertFalse(PendingLogout(REFRESH_1, PendingLogout.REFRESH).toString().contains(REFRESH_1))
    }

    @Test fun aRenewableLogoutIsWrittenBeforeTheCallAnswersThenSent() = runBlocking {
        renewable(accessIn = Duration.ofMinutes(1))
        val renewal = renewal()
        assertTrue(renewal.logout(ACCOUNT, "access-1"))
        assertTrue("sent once the call answered", sent.isEmpty())
        // Written before Dart erases the session: the renewal grant alone ends all of it.
        assertEquals(listOf(PendingLogout(REFRESH_1, PendingLogout.REFRESH)), PendingLogout.decode(memory.getValue(logouts)))
        // Dart erases the session (a purge): the record stays.
        memory.remove(slots.access)
        memory.remove(slots.refresh)
        answers += { response(204, "") }
        background.single().invoke()
        assertEquals("v1/auth/logout", sent.single().path)
        assertEquals("Bearer $REFRESH_1", sent.single().authorization)
        assertEquals(0, sent.single().request.body.size)
        assertNull(sent.single().request.headers["content-type"])
        assertTrue("survives the tunnel's stop", sent.single().physical)
        assertNull("answered: removed", memory[logouts])
        assertTrue(pauses.isEmpty())
    }

    @Test fun logoutTakesNeitherTheRenewalLockNorTheTunnelMutex() = runBlocking {
        renewable(accessIn = Duration.ofMinutes(1))
        val renewal = renewal()
        hold = CompletableDeferred()
        val rotation = async { renewal.ensureFresh(ACCOUNT, host) }
        while (sent.isEmpty()) yield()
        assertEquals("v1/auth/session/refresh", sent.single().path)
        // R is held, and logout() is not even suspending: no tunnel mutex either (a connection may
        // hold it until its handshake times out). The stored grant is the pre-rotation one, which
        // the server revokes as well.
        assertTrue(renewal.logout(ACCOUNT, null))
        answers += { response(204, "") }
        background.single().invoke()
        assertEquals(listOf("v1/auth/session/refresh", "v1/auth/logout"), sent.map { it.path })
        assertEquals("Bearer $REFRESH_1", sent.last().authorization)
        assertTrue("the rotation was still in progress", rotation.isActive)
        answers.addFirst { pair(it) }
        hold!!.complete(Unit)
        assertEquals(newAccess().encode(), rotation.await().payload)
        // After the logout, R is free: the next renewal runs at once.
        clock = clock.plus(Duration.ofMinutes(58))
        answers += { pair(it, access = "access-3", refresh = REFRESH_3) }
        assertEquals(AccessGrant("access-3", clock.plus(Duration.ofHours(1))).encode(), renewal.accessHoldingTunnel(ACCOUNT, host))
    }

    @Test fun aSessionWithoutAReadableGrantQueuesTheAccessDartHoldsAndTheStoredOne() = runBlocking {
        classic()
        assertTrue(renewal().logout(ACCOUNT, "dart-access"))
        assertEquals(listOf(PendingLogout("dart-access", PendingLogout.ACCESS), PendingLogout(LEGACY, PendingLogout.ACCESS)),
            PendingLogout.decode(memory.getValue(logouts)))
        reset()
        classic()
        assertTrue(renewal().logout(ACCOUNT, LEGACY))
        assertEquals(listOf(PendingLogout(LEGACY, PendingLogout.ACCESS)), PendingLogout.decode(memory.getValue(logouts)))
        // An unreadable grant: an access logout ends the whole session too.
        reset()
        classic()
        memory[slots.refresh] = "{not a grant"
        assertTrue(renewal().logout(ACCOUNT, "not a token\n"))
        assertEquals(listOf(PendingLogout(LEGACY, PendingLogout.ACCESS)), PendingLogout.decode(memory.getValue(logouts)))
        // No active account (a pending registration): what Dart holds; nothing at all: nothing queued.
        reset()
        assertTrue(renewal().logout(null, "pending-access"))
        assertEquals(listOf(PendingLogout("pending-access", PendingLogout.ACCESS)), PendingLogout.decode(memory.getValue(logouts)))
        reset()
        assertFalse(renewal().logout(null, null))
        assertNull(memory[logouts])
        assertTrue(background.isEmpty())
    }

    // Its token is nowhere else: the end erases it, and the server kept that session open until it expired.
    @Test fun aStoredSessionThatAwaitsItsAdmissionIsLoggedOutToo() = runBlocking {
        val pending = SecureStorageKeyPolicy.pendingSession()
        val payload = """{"access_token":"pending-access","expires_at":"2099-01-01T00:00:00Z","admission":"registered"}"""
        val waiting = PendingLogout("pending-access", PendingLogout.ACCESS)
        fun queued() = PendingLogout.decode(memory.getValue(logouts))
        // Dart could not read it, holds it already, or opened it over the session of an account.
        memory[pending] = payload
        assertTrue(renewal().logout(null, null))
        assertEquals(listOf(waiting), queued())
        reset()
        memory[pending] = payload
        assertTrue(renewal().logout(null, "pending-access"))
        assertEquals(listOf(waiting), queued())
        reset()
        renewable(accessIn = Duration.ofMinutes(1))
        memory[pending] = payload
        assertTrue(renewal().logout(ACCOUNT, null))
        assertEquals(listOf(PendingLogout(REFRESH_1, PendingLogout.REFRESH), waiting), queued())
        // Unreadable, it holds back nothing of the rest.
        for (unreadable in listOf("{not a session", UNAVAILABLE)) {
            reset()
            classic()
            memory[pending] = unreadable
            assertTrue(renewal().logout(ACCOUNT, null))
            assertEquals(listOf(PendingLogout(LEGACY, PendingLogout.ACCESS)), queued())
        }
    }

    @Test fun anAnsweredLogoutIsRemovedAndA401IsDroppedAsAClientDefect() = runBlocking {
        for (status in listOf(200, 204, 401)) {
            reset()
            renewable(accessIn = Duration.ofMinutes(1))
            assertTrue(renewal().logout(ACCOUNT, null))
            answers += { response(status, if (status == 401) """{"error":"unauthorized"}""" else "") }
            background.single().invoke()
            assertEquals("$status", 1, sent.size)
            assertNull("$status", memory[logouts])
            assertTrue("$status", pauses.isEmpty())
        }
        assertTrue(logs.any { it == "Session renewal: logout (refresh) refused with 401, dropped" })
    }

    @Test fun anyOtherOutcomeKeepsTheLogoutAndItIsSentAgainAfterABackoff() = runBlocking {
        renewable(accessIn = Duration.ofMinutes(1))
        assertTrue(renewal().logout(ACCOUNT, null))
        answers += { throw SessionTransportFailure() }
        answers += { response(500, """{"error":"server_error"}""") }
        answers += { response(502, "") }
        answers += { response(503, "") }
        answers += { response(404, "") }
        answers += { response(204, "") }
        background.single().invoke()
        assertEquals(6, sent.size)
        assertEquals(setOf("Bearer $REFRESH_1"), sent.map { it.authorization }.toSet())
        assertEquals(listOf(5_000L, 10_000L, 20_000L, 40_000L, 80_000L), pauses)
        assertNull(memory[logouts])
    }

    @Test fun aLogoutLeftUnansweredIsSentByTheNextProcess() = runBlocking {
        renewable(accessIn = Duration.ofMinutes(1))
        assertTrue(renewal().logout(ACCOUNT, "access-1"))
        // The process dies while the server is unavailable.
        answers += { response(503, "") }
        answers += { throw CancellationException("process ended") }
        assertThrows(CancellationException::class.java) { runBlocking { background.single().invoke() } }
        assertNotNull(memory[logouts])
        // Dart had erased the session meanwhile.
        memory.remove(slots.access)
        memory.remove(slots.refresh)
        // A new process sends it at start, as written.
        background.clear()
        renewal().resumeLogouts()
        answers += { response(204, "") }
        background.single().invoke()
        assertEquals(List(3) { "Bearer $REFRESH_1" }, sent.map { it.authorization })
        assertNull(memory[logouts])
        // Nothing owed: a start sends nothing.
        background.clear()
        renewal().resumeLogouts()
        background.single().invoke()
        assertEquals(3, sent.size)
    }

    @Test fun aLogoutStorageCannotTakeIsStillSentWhileTheProcessLives() = runBlocking {
        renewable(accessIn = Duration.ofMinutes(1))
        failingWrites += logouts
        assertFalse("not durable: Dart keeps its own access logout", renewal().logout(ACCOUNT, "access-1"))
        assertNull(memory[logouts])
        answers += { throw SessionTransportFailure() }
        answers += { response(204, "") }
        background.single().invoke()
        assertEquals(List(2) { "Bearer $REFRESH_1" }, sent.map { it.authorization })
        assertEquals(listOf(5_000L), pauses)
        // A record that can never be read again (its key is gone) is replaced, never kept forever.
        reset()
        classic()
        memory[logouts] = UNDECRYPTABLE
        assertTrue(renewal().logout(ACCOUNT, null))
        assertEquals(listOf(PendingLogout(LEGACY, PendingLogout.ACCESS)), PendingLogout.decode(memory.getValue(logouts)))
        // An unavailable Keystore never overwrites what it could not read.
        reset()
        classic()
        memory[logouts] = UNAVAILABLE
        assertFalse(renewal().logout(ACCOUNT, null))
        assertEquals(UNAVAILABLE, memory[logouts])
    }

    @Test fun oneSenderAtATimeAndAtMostEightLogoutsOwed() = runBlocking {
        val renewal = renewal()
        for (index in 1..9) assertTrue(renewal.logout(null, "access-$index"))
        assertEquals("a sender already running takes the later ones", 1, background.size)
        assertEquals((2..9).map { PendingLogout("access-$it", PendingLogout.ACCESS) },
            PendingLogout.decode(memory.getValue(logouts)))
        repeat(8) { answers += { response(204, "") } }
        background.single().invoke()
        assertEquals((2..9).map { "Bearer access-$it" }, sent.map { it.authorization })
        assertNull(memory[logouts])
        assertTrue(logs.contains("Session renewal: logout queue full, oldest dropped"))
    }

    @Test fun aSignOutDuringTheBackoffIsSentAtOnce() = runBlocking {
        val renewal = renewal()
        assertTrue(renewal.logout(null, "access-1"))
        answers += { response(503, "") }
        // While the first sender waits, another session is signed out: a new sender starts now.
        onPause = { onPause = null; assertTrue(renewal.logout(null, "access-2")) }
        background.removeAt(0).invoke()
        assertEquals(listOf(5_000L), pauses)
        assertEquals(1, sent.size)
        answers += { response(204, "") }
        answers += { response(204, "") }
        background.single().invoke()
        assertEquals(listOf("Bearer access-1", "Bearer access-1", "Bearer access-2"), sent.map { it.authorization })
        assertNull(memory[logouts])
    }

    @Test fun anAnsweredLogoutStorageCannotRemoveIsNeverSentAgainByThisProcess() = runBlocking {
        val owed = PendingLogout.encode(listOf(PendingLogout("access-1", PendingLogout.ACCESS),
            PendingLogout("access-2", PendingLogout.ACCESS)))
        // A Keystore that still decrypts but no longer encrypts: the first removal fails, the last
        // one deletes the record.
        memory[logouts] = owed
        failingWrites += logouts
        renewal().resumeLogouts()
        repeat(2) { answers += { response(204, "") } }
        background.single().invoke()
        assertEquals(listOf("Bearer access-1", "Bearer access-2"), sent.map { it.authorization })
        assertTrue(pauses.isEmpty())
        assertNull(memory[logouts])
        // Nothing can be removed: the round ends all the same, the record is left to the next process.
        reset()
        memory[logouts] = owed
        failingWrites += logouts
        failingDeletes += logouts
        val renewal = renewal()
        renewal.resumeLogouts()
        repeat(2) { answers += { response(204, "") } }
        background.removeAt(0).invoke()
        assertEquals(2, sent.size)
        assertTrue(pauses.isEmpty())
        assertEquals(owed, memory[logouts])
        assertTrue(logs.contains("Session renewal: answered logout not removed"))
        // The next sign-out of this process rewrites the record without them.
        failingWrites.clear()
        failingDeletes.clear()
        assertTrue(renewal.logout(null, "access-3"))
        assertEquals(listOf(PendingLogout("access-3", PendingLogout.ACCESS)), PendingLogout.decode(memory.getValue(logouts)))
        answers += { response(204, "") }
        background.single().invoke()
        assertEquals(listOf("Bearer access-1", "Bearer access-2", "Bearer access-3"), sent.map { it.authorization })
        assertNull(memory[logouts])
    }

    @Test fun anUnreadableLogoutRecordIsRemovedByTheSender() = runBlocking {
        for (bad in listOf(UNDECRYPTABLE, "not json")) {
            reset()
            memory[logouts] = bad
            renewal().resumeLogouts()
            background.single().invoke()
            assertTrue(bad, sent.isEmpty())
            assertNull(bad, memory[logouts])
        }
        assertTrue(logs.contains("Session renewal: unreadable logout record removed"))
        // A transient failure removes nothing.
        reset()
        memory[logouts] = UNAVAILABLE
        renewal().resumeLogouts()
        onPause = { memory[logouts] = PendingLogout.encode(listOf(PendingLogout("access-1", PendingLogout.ACCESS))) }
        answers += { response(204, "") }
        background.single().invoke()
        assertEquals(listOf(5_000L), pauses)
        assertEquals(listOf("Bearer access-1"), sent.map { it.authorization })
        assertNull(memory[logouts])
    }

    // An access is accepted for logout only while it is the current one or the one before. A grant
    // that cannot be read at sign-out may still be live while Dart holds an older access (native
    // rotations it never adopted): the last grant this process received is presented with it.
    @Test fun anUnreadableGrantPresentsTheLastGrantThisProcessReceived() = runBlocking {
        renewable(accessIn = Duration.ofMinutes(1))
        val renewal = renewal()
        answers += { pair(it) }
        renewal.accessHoldingTunnel(ACCOUNT, host)
        memory[slots.refresh] = UNAVAILABLE
        memory[slots.access] = UNAVAILABLE
        assertTrue(renewal.logout(ACCOUNT, "access-1"))
        assertEquals(listOf(PendingLogout(REFRESH_2, PendingLogout.REFRESH), PendingLogout("access-1", PendingLogout.ACCESS)),
            PendingLogout.decode(memory.getValue(logouts)))
        repeat(2) { answers += { response(204, "") } }
        background.single().invoke()
        assertEquals(listOf("Bearer $REFRESH_2", "Bearer access-1"), sent.drop(1).map { it.authorization })
        assertNull(memory[logouts])
        // A malformed grant: the same, with the stored access when it can be read.
        reset()
        renewable(accessIn = Duration.ofMinutes(1))
        val malformed = renewal()
        answers += { pair(it) }
        malformed.ensureFresh(ACCOUNT, host)
        memory[slots.refresh] = "{not a grant"
        assertTrue(malformed.logout(ACCOUNT, "access-1"))
        assertEquals(listOf(PendingLogout(REFRESH_2, PendingLogout.REFRESH), PendingLogout("access-1", PendingLogout.ACCESS),
            PendingLogout(ACCESS_2, PendingLogout.ACCESS)), PendingLogout.decode(memory.getValue(logouts)))
        // No grant stored (a classic session): nothing from memory.
        reset()
        classic()
        assertTrue(malformed.logout(ACCOUNT, LEGACY))
        assertEquals(listOf(PendingLogout(LEGACY, PendingLogout.ACCESS)), PendingLogout.decode(memory.getValue(logouts)))
    }

    // Backend contract: a rotation retires the previous access at once. Requests A and B both sent
    // with access-1 get 401: a second rotation would refuse A's retry with access-2 and end a
    // healthy session. The forced renewal names the refused access; one rotation answers both.
    @Test fun aForcedRenewalForAnAccessAlreadyReplacedRotatesNothing() = runBlocking {
        renewable(accessIn = Duration.ofMinutes(50))
        val renewal = renewal()
        answers += { pair(it) }
        assertEquals(newAccess().encode(), renewal.ensureFresh(ACCOUNT, host, force = true, refusedAccess = "access-1").payload)
        assertEquals(newAccess().encode(), renewal.ensureFresh(ACCOUNT, host, force = true, refusedAccess = "access-1").payload)
        assertEquals(1, sent.size)
        // A 401 to the access now held still forces a rotation.
        answers += { pair(it, access = "access-3", refresh = REFRESH_3) }
        assertEquals(AccessGrant("access-3", clock.plus(Duration.ofHours(1))).encode(),
            renewal.ensureFresh(ACCOUNT, host, force = true, refusedAccess = ACCESS_2).payload)
        assertEquals(listOf("Bearer $REFRESH_1", "Bearer $REFRESH_2"), sent.map { it.authorization })
        // Replaced, but the access held expires within the margin itself: renewed as without force.
        clock = clock.plus(Duration.ofMinutes(56))
        answers += { pair(it, access = "access-4", refresh = "fr1.refresh-4") }
        renewal.ensureFresh(ACCOUNT, host, force = true, refusedAccess = "access-1")
        assertEquals(3, sent.size)
        // A pending request is always resumed first, with its own request id.
        reset()
        renewable(accessIn = Duration.ofMinutes(50))
        memory[slots.pending] = PendingRenewal(SessionRenewalContract.REFRESH, REFRESH_1, ID).encode()
        answers += { pair(it) }
        renewal().ensureFresh(ACCOUNT, host, force = true, refusedAccess = "older-access")
        assertEquals(ID, sent.single().requestId)
    }

    @Test fun concurrentForcedRenewalsForOneRefusedAccessRotateOnce() = runBlocking {
        renewable(accessIn = Duration.ofMinutes(50))
        val renewal = renewal()
        hold = CompletableDeferred()
        answers += { pair(it) }
        val first = async { renewal.ensureFresh(ACCOUNT, host, force = true, refusedAccess = "access-1") }
        val second = async { renewal.ensureFresh(ACCOUNT, host, force = true, refusedAccess = "access-1") }
        while (sent.isEmpty()) yield()
        hold!!.complete(Unit)
        assertEquals(first.await(), second.await())
        assertEquals(newAccess().encode(), second.await().payload)
        assertEquals(1, sent.size)
    }

    // A phone asleep counts that time on the server's clock: every deadline here uses the clock
    // that counts deep sleep. Bridge-host tests run these defaults across a simulated sleep.
    @Test fun deadlinesUseTheClockThatCountsDeepSleep() {
        fun source(path: String) = listOf("src/main/kotlin", "android/app/src/main/kotlin")
            .map { File(it, "com/fuzevpn/android/$path") }.first { it.isFile }.readText()
        val renewal = source("SessionRenewal.kt")
        assertTrue(renewal.contains("private val monotonicNanos: () -> Long = SystemClock::elapsedRealtimeNanos,"))
        assertTrue(source("SessionRenewalApi.kt").contains("val deadline = SystemClock.elapsedRealtimeNanos() + "))
        assertTrue(source("openvpn/OpenVpnRenewalContract.kt")
            .contains("class OpenVpnRequestGate(private val nanoTime: () -> Long = SystemClock::elapsedRealtimeNanos)"))
        for (path in listOf("SessionRenewal.kt", "SessionRenewalApi.kt", "openvpn/OpenVpnRenewalApi.kt",
            "openvpn/OpenVpnRenewalContract.kt")) {
            assertFalse(path, source(path).contains("System.nanoTime") || source(path).contains("System::nanoTime"))
        }
        // Retry-After waits too: a wall clock set back never extends them.
        assertTrue(renewal.contains("RetryGate(monotonicNanos() + seconds * NANOS_PER_SECOND, failures)"))
    }

    @Test fun thePathHoldingTheTunnelNeverWaitsAndKeepsAValidAccess() = runBlocking {
        renewable(accessIn = Duration.ofMinutes(2))
        val renewal = renewal()
        answers += { response(503, """{"error":"server_error"}""") }
        // One attempt, no pause: the valid access is kept.
        assertEquals(renewablePayload(Duration.ofMinutes(2)), renewal.accessHoldingTunnel(ACCOUNT, host))
        assertEquals(1, sent.size)
        assertTrue(pauses.isEmpty())
        // Expired: unavailable, which the bridge treats as the absence of network.
        clock = clock.plus(Duration.ofMinutes(3))
        answers += { throw SessionTransportFailure() }
        assertEquals(SessionRenewalException.UNAVAILABLE, assertThrows(SessionRenewalException::class.java) {
            runBlocking { renewal.accessHoldingTunnel(ACCOUNT, host) } }.code)
        assertEquals(sent[0].requestId, sent[1].requestId)
        // Busy elsewhere (a rotation in progress holds R): never awaited.
        reset()
        renewable(accessIn = Duration.ofMinutes(-1))
        val busy = renewal()
        hold = CompletableDeferred()
        val rotation = async { busy.ensureFresh(ACCOUNT, host) }
        while (sent.isEmpty()) yield()
        assertEquals(SessionRenewalException.UNAVAILABLE, assertThrows(SessionRenewalException::class.java) {
            runBlocking { busy.accessHoldingTunnel(ACCOUNT, host) } }.code)
        assertEquals(1, sent.size)
        answers += { pair(it) }
        hold!!.complete(Unit)
        rotation.await()
        hold = null
        // A refused session is not hidden.
        reset()
        renewable(accessIn = Duration.ofMinutes(1))
        answers += { response(401, """{"error":"unauthorized"}""") }
        assertEquals(SessionRenewalException.UNAUTHORIZED, assertThrows(SessionRenewalException::class.java) {
            runBlocking { renewal().accessHoldingTunnel(ACCOUNT, host) } }.code)
    }

    // Backend contract: a rotation retires the previous access at once. The server rotated, its
    // answer was lost, and the access kept (still valid on the clock) was then refused with 401:
    // the pending request is resumed with its own request id, and its pair is presented instead.
    @Test fun aRefusalAfterARotationLeftUnansweredResumesItsRequest() = runBlocking {
        renewable(accessIn = Duration.ofMinutes(4))
        val renewal = renewal()
        answers += { throw SessionTransportFailure() }
        val kept = renewal.accessHoldingTunnel(ACCOUNT, host)
        assertEquals(renewablePayload(Duration.ofMinutes(4)), kept)
        // Resumed again without an answer: unavailable, still pending, still one request id.
        answers += { throw SessionTransportFailure() }
        assertEquals(SessionRenewalException.UNAVAILABLE, assertThrows(SessionRenewalException::class.java) {
            runBlocking { renewal.accessAfterRefusal(ACCOUNT, host, kept) } }.code)
        assertNotNull(memory[slots.pending])
        answers += { pair(it) }
        assertEquals(newAccess().encode(), renewal.accessAfterRefusal(ACCOUNT, host, kept))
        assertEquals(3, sent.size)
        assertEquals(1, sent.map { it.requestId }.toSet().size)
        assertEquals(List(3) { "Bearer $REFRESH_1" }, sent.map { it.authorization })
        assertEquals(1, commits.size)
        assertNull(memory[slots.pending])
        // Refused again although replaced since: the stored access is presented, nothing is sent.
        assertEquals(newAccess().encode(), renewal.accessAfterRefusal(ACCOUNT, host, kept))
        assertEquals(3, sent.size)
        // A resumed request the server refuses ends as any refused renewal.
        reset()
        renewable(accessIn = Duration.ofMinutes(30))
        memory[slots.pending] = PendingRenewal(SessionRenewalContract.REFRESH, REFRESH_1, ID).encode()
        answers += { response(401, """{"error":"unauthorized"}""") }
        assertEquals(SessionRenewalException.UNAUTHORIZED, assertThrows(SessionRenewalException::class.java) {
            runBlocking { renewal().accessAfterRefusal(ACCOUNT, host, renewablePayload(Duration.ofMinutes(30))) } }.code)
        assertEquals(ID, sent.single().requestId)
    }

    // Nothing explains a 401 to the access the session still holds with no request pending: no
    // request is created for it (a second request id for one grant would end the session).
    @Test fun aRefusalNoRotationExplainsSendsNothing() = runBlocking {
        renewable(accessIn = Duration.ofMinutes(2))
        assertNull(renewal().accessAfterRefusal(ACCOUNT, host, renewablePayload(Duration.ofMinutes(2))))
        assertTrue(sent.isEmpty())
        assertNull(memory[slots.pending])
        // A request naming a credential the session no longer holds explains nothing either.
        memory[slots.pending] = PendingRenewal(SessionRenewalContract.REFRESH, REFRESH_2, ID).encode()
        assertNull(renewal().accessAfterRefusal(ACCOUNT, host, renewablePayload(Duration.ofMinutes(2))))
        assertTrue(sent.isEmpty())
    }

    // Another renewal holds R: it may be the rotation that retired the access. Never awaited, and
    // never a second request: unavailable, which a recovery or a restore tries again later.
    @Test fun aRefusalWhileAnotherRenewalHoldsTheLockIsUnavailable() = runBlocking {
        renewable(accessIn = Duration.ofMinutes(2))
        val renewal = renewal()
        hold = CompletableDeferred()
        val rotation = async { renewal.ensureFresh(ACCOUNT, host) }
        while (sent.isEmpty()) yield()
        assertEquals(SessionRenewalException.UNAVAILABLE, assertThrows(SessionRenewalException::class.java) {
            runBlocking { renewal.accessAfterRefusal(ACCOUNT, host, renewablePayload(Duration.ofMinutes(2))) } }.code)
        assertEquals(1, sent.size)
        answers += { pair(it) }
        hold!!.complete(Unit)
        rotation.await()
        hold = null
        // Once that rotation is committed, the refused access is replaced.
        assertEquals(newAccess().encode(), renewal.accessAfterRefusal(ACCOUNT, host, renewablePayload(Duration.ofMinutes(2))))
        assertEquals(1, sent.size)
    }

    // A guest holds no renewal grant: its credential opens its session again, when its access ends or
    // when the API refuses it, and never for an access that is still good.
    @Test fun aGuestSessionIsOpenedAgainOnlyWhenItsAccessEndsOrIsRefused() = runBlocking {
        guest(accessIn = Duration.ofMinutes(6))
        val renewal = renewal()
        val first = guestPayload(Duration.ofMinutes(6))
        assertEquals(first, renewal.guestAccessHoldingTunnel(ACCOUNT, GUEST, host))
        assertTrue(sent.isEmpty())
        clock = clock.plusSeconds(120)
        answers += { guestAnswer() }
        val second = renewal.guestAccessHoldingTunnel(ACCOUNT, GUEST, host)
        assertEquals(AccessGrant(ACCESS_2, clock.plus(Duration.ofDays(30))).encode(), second)
        assertEquals(second, memory[slots.access])
        assertEquals("v1/auth/guest", sent.single().path)
        assertEquals(first, commits.single().previousAccess)
        assertNull("a guest holds no renewal grant", commits.single().refresh)
        assertNull(memory[slots.refresh])
        // Refused: opened again. Refused once Flutter had replaced it: the stored access answers.
        answers += { guestAnswer("access-3") }
        val third = renewal.guestAccessHoldingTunnel(ACCOUNT, GUEST, host, refusedAccess = second)
        assertEquals("access-3", AccessGrant.decode(third)!!.token)
        assertEquals(third, renewal.guestAccessHoldingTunnel(ACCOUNT, GUEST, host, refusedAccess = second))
        assertEquals(2, sent.size)
    }

    @Test fun aDeviceClockAheadNeverChurnsGuestSessions() = runBlocking {
        skew = Duration.ofDays(60)
        guest(accessIn = Duration.ofMinutes(1))
        val renewal = renewal()
        answers += { guestAnswer() }
        val access = renewal.guestAccessHoldingTunnel(ACCOUNT, GUEST, host)
        // Over for that clock, for thirty days more by the lifetime the server stated.
        clock = clock.plus(Duration.ofDays(20))
        assertEquals(access, renewal.guestAccessHoldingTunnel(ACCOUNT, GUEST, host))
        assertEquals(1, sent.size)
        clock = clock.plus(Duration.ofDays(10))
        answers += { guestAnswer("access-3") }
        assertEquals("access-3", AccessGrant.decode(renewal.guestAccessHoldingTunnel(ACCOUNT, GUEST, host))!!.token)
    }

    @Test fun eachAnswerToAGuestCredentialHasItsOutcome() = runBlocking {
        val refused = SessionRenewalException.UNAUTHORIZED
        val passing = SessionRenewalException.UNAVAILABLE
        fun body(user: String = ACCOUNT, kind: String = "guest") =
            """{"access_token":"$ACCESS_2","expires_at":"${clock.plus(Duration.ofDays(30))}","user_id":"$user","identity_kind":"$kind"}"""
        for ((case, code, answer) in listOf<Triple<String, String, () -> SessionRenewalContract.Response>>(
            Triple("malformed or unknown", refused) { response(400, """{"error":"invalid_guest_request"}""") },
            Triple("revoked", refused) { response(401, """{"error":"unauthorized"}""") },
            Triple("an account now", refused) { response(409, """{"error":"account_login_required"}""") },
            Triple("another account", refused) { response(201, body(user = "account-2")) },
            Triple("no answer", passing) { throw SessionTransportFailure() },
            Triple("busy", passing) { response(429, """{"error":"rate_limited"}""", retryAfter = "40") },
            Triple("down", passing) { response(503, """{"error":"server_error"}""") },
            Triple("captive portal", passing) { response(302, "<html>") },
            Triple("unreadable", passing) { response(201, "{}") },
            Triple("not a guest", passing) { response(201, body(kind = "registered")) },
            Triple("may be cached", passing) { response(201, body(), cacheControl = "max-age=60") },
        )) {
            // Over: nothing to present. Still valid: kept whatever the answer.
            for ((accessIn, kept) in listOf(Duration.ofMinutes(-1) to false, Duration.ofMinutes(2) to true)) {
                reset()
                guest(accessIn)
                val renewal = renewal()
                answers += { answer() }
                val outcome = runCatching { renewal.guestAccessHoldingTunnel(ACCOUNT, GUEST, host) }
                if (kept) assertEquals(case, guestPayload(accessIn), outcome.getOrThrow())
                else assertEquals(case, code, (outcome.exceptionOrNull() as SessionRenewalException).code)
                assertEquals(case, guestPayload(accessIn), memory[slots.access])
                assertTrue(case, commits.isEmpty())
                assertEquals(case, 1, sent.size)
                // Refused by the API, that access is presented no more.
                answers += { answer() }
                clock = clock.plusSeconds(60)
                assertEquals(case, code, assertThrows(SessionRenewalException::class.java) {
                    runBlocking { renewal.guestAccessHoldingTunnel(ACCOUNT, GUEST, host, refusedAccess = memory[slots.access]) } }.code)
            }
        }
    }

    @Test fun aGuestSessionWaitsForTheDelayTheServerAskedFor() = runBlocking {
        guest(accessIn = Duration.ofMinutes(-1))
        val renewal = renewal()
        answers += { response(429, """{"error":"rate_limited"}""", retryAfter = "40") }
        fun asked() = assertThrows(SessionRenewalException::class.java) {
            runBlocking { renewal.guestAccessHoldingTunnel(ACCOUNT, GUEST, host) } }
        assertEquals(40L, asked().retryAfterSeconds)
        clock = clock.plusSeconds(30)
        assertEquals(10L, asked().retryAfterSeconds)
        assertEquals(1, sent.size)
        clock = clock.plusSeconds(10)
        answers += { guestAnswer() }
        assertEquals(ACCESS_2, AccessGrant.decode(renewal.guestAccessHoldingTunnel(ACCOUNT, GUEST, host))!!.token)
    }

    @Test fun aGuestAnswerForASessionThatEndedIsNeverCommitted() = runBlocking {
        guest(accessIn = Duration.ofMinutes(-1))
        answers += { current = false; guestAnswer() }
        assertThrows(VpnNativeException::class.java) {
            runBlocking { renewal().guestAccessHoldingTunnel(ACCOUNT, GUEST, host) } }
        assertTrue(commits.isEmpty())
    }

    @Test fun logsNameOnlyRoutesAndStatuses() = runBlocking {
        renewable(accessIn = Duration.ofMinutes(1))
        answers += { response(503, """{"error":"server_error"}""") }
        answers += { throw SessionTransportFailure() }
        runCatching { renewal().ensureFresh(ACCOUNT, host) }
        clock = clock.plusSeconds(10)
        answers += { pair(it) }
        renewal().ensureFresh(ACCOUNT, host)
        assertTrue(logs.isNotEmpty())
        for (line in logs) assertTrue(line, line.startsWith("Session renewal: "))
        for (line in logs) assertFalse(line, line.contains("{") || line.contains("Bearer") || line.contains("http"))
    }

    private fun reset() {
        memory.clear(); sent.clear(); answers.clear(); pauses.clear(); commits.clear(); background.clear()
        failingWrites.clear(); failingDeletes.clear()
        onPause = null
        current = true
        hold = null
    }

    private fun classic() {
        memory[slots.access] = classicPayload()
    }

    private fun classicPayload() = AccessGrant(LEGACY, clock.plus(Duration.ofDays(20))).encode()

    private fun renewablePayload(accessIn: Duration) = AccessGrant("access-1", clock.plus(accessIn)).encode()

    private fun renewable(accessIn: Duration, refreshIn: Duration = YEAR) {
        memory[slots.access] = renewablePayload(accessIn)
        memory[slots.refresh] = RefreshGrant(REFRESH_1, clock.plus(refreshIn)).encode()
    }

    private fun guestPayload(accessIn: Duration) = AccessGrant("access-1", START.plus(accessIn)).encode()

    /** A guest whose access ends [accessIn] from START. */
    private fun guest(accessIn: Duration) {
        clock = START
        memory[slots.access] = guestPayload(accessIn)
    }

    private fun guestAnswer(access: String = ACCESS_2) = response(201, """{"access_token":"$access",""" +
        """"expires_at":"${clock.plus(Duration.ofDays(30))}","user_id":"$ACCOUNT","identity_kind":"guest"}""")

    private fun newAccess() = AccessGrant(ACCESS_2, clock.plus(Duration.ofHours(1)))

    private fun pairBody(access: String = ACCESS_2, refresh: String = REFRESH_2, accessExpiry: Instant = clock.plus(Duration.ofHours(1))) =
        """{"access_token":"$access","expires_at":"$accessExpiry","refresh_token":"$refresh",""" +
            """"refresh_expires_at":"${clock.plus(YEAR)}"}"""

    @Suppress("UNUSED_PARAMETER")
    private fun pair(request: SessionRenewalContract.Request, access: String = ACCESS_2, refresh: String = REFRESH_2,
        accessExpiry: Instant = clock.plus(Duration.ofHours(1))) = response(200, pairBody(access, refresh, accessExpiry))

    /** Dated by the server's clock, which is true time. */
    private fun response(status: Int, body: String, retryAfter: String? = null, cacheControl: String? = "no-store") =
        SessionRenewalContract.Response(status, cacheControl, retryAfter, body.toByteArray(StandardCharsets.UTF_8),
            DateTimeFormatter.RFC_1123_DATE_TIME.format(clock.atOffset(ZoneOffset.UTC)))

    /** The generator of a fresh process; any reuse of its output would show as a second id. */
    private class FixedRandom : SecureRandom() {
        override fun nextBytes(bytes: ByteArray) = bytes.fill(7)
    }

    private companion object {
        const val ACCOUNT = "account-1"
        const val BASE = "https://api.fuzevpn.test/"
        const val LEGACY = "legacy-access-token-43-characters-long-abcd"
        const val ACCESS_2 = "access-2"
        const val REFRESH_1 = "fr1.refresh-1"
        const val REFRESH_2 = "fr1.refresh-2"
        const val REFRESH_3 = "fr1.refresh-3"
        const val GUEST = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
        const val ID = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
        /** Stored values whose read throws, as SecureKeystoreStore's would. */
        const val UNDECRYPTABLE = "<undecryptable>"
        const val UNAVAILABLE = "<keystore unavailable>"
        val START: Instant = Instant.parse("2026-11-14T12:00:00Z")
        val YEAR: Duration = Duration.ofDays(365)
    }
}
