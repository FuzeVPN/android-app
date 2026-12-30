package com.fuzevpn.android

import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/** Kind of an account session, as the channel names it. */
internal enum class SessionKind(val wireValue: String) {
    RENEWABLE("renewable"),
    CLASSIC("classic"),
}

/** A channel answer: the kind of session and its stored access payload (storageReadSession's format). */
internal data class SessionAccess(val kind: SessionKind, val payload: String) {
    override fun toString() = "SessionAccess(kind=$kind, redacted=true)"

    fun toMap(): Map<String, Any?> = mapOf("state" to kind.wireValue, "payload" to payload)
}

/**
 * A renewal that produced no usable access, with its channel error code. Only an unavailable
 * renewal carries [retryAfterSeconds], the wait that a server answer imposes (its Retry-After or the backoff):
 * without it, the last request had no answer.
 */
internal class SessionRenewalException(val code: String, val retryAfterSeconds: Long? = null) : Exception(code) {
    companion object {
        const val UNAUTHORIZED = "session_unauthorized"
        const val UNAVAILABLE = "session_renewal_unavailable"
        const val INVALID = "session_renewal_invalid"
        const val REFRESH_EXPIRED = "session_refresh_expired"
    }
}

/** No HTTP status was received: no network, a timeout, a lost or unreadable answer. */
internal class SessionTransportFailure : Exception("session_transport_failed")

/** One HTTP exchange. The Android transport binds it to a physical network when asked. */
internal interface SessionRenewalTransport {
    /**
     * Sends [request] once. Throws [SessionTransportFailure] when no status was received, and
     * VpnNativeException("session_operation_cancelled") as soon as [isCurrent] turns false.
     */
    suspend fun send(
        request: SessionRenewalContract.Request,
        physical: Boolean,
        isCurrent: () -> Boolean,
    ): SessionRenewalContract.Response
}

/** The account slots of one session: its access, its renewal grant and its pending request. */
internal data class SessionRenewalSlots(
    val access: SecureStorageSlot,
    val refresh: SecureStorageSlot,
    val pending: SecureStorageSlot,
)

/**
 * A rotation for the owner to commit in one write, with the system-resume record that follows the access.
 * [refresh] is null for a guest, which holds no renewal grant.
 */
internal class SessionRotation(
    val accountId: String,
    val slots: SessionRenewalSlots,
    val previousAccess: String,
    val access: String,
    val refresh: String?,
)

/** What one renewal call may do, provided by its caller. */
internal interface SessionRenewalHost {
    /** Runs [block] under the tunnel mutex: taken for a channel call, already held otherwise. */
    suspend fun <T> locked(block: () -> T): T
    /** Throws when the account session this call belongs to is no longer current. */
    fun checkCurrent()
    /** Inside [locked]: replaces the pair, removes the pending request and moves the resume record, in one commit. */
    fun commit(rotation: SessionRotation)
    /** The request leaves through a physical network (a TUN may be held). */
    val physical: Boolean
    fun isCurrent(): Boolean
}

// Check again inside the tunnel mutex: a sign-out or an account change can win while waiting.
private suspend inline fun <T> SessionRenewalHost.withCurrent(crossinline block: () -> T): T =
    locked { checkCurrent(); block() }

/** The stored access payload `{access_token, expires_at}`. */
internal data class AccessGrant(val token: String, val expiresAt: Instant) {
    override fun toString() = "AccessGrant(redacted=true)"

    /** Exactly as Dart writes it (jsonEncode, DateTime.toIso8601String in UTC): a rewrite by Dart is no change. */
    fun encode(): String = dartJson("access_token" to token, "expires_at" to dartTimestamp(expiresAt))

    companion object {
        private const val MAX_SESSION_PAYLOAD_CHARS = 8_192
        private const val MAX_EXPIRY_CHARS = 64

        /** Renewal needs the stored grant even after expiry. Only system resume asks whether it is usable now. */
        fun decode(payload: String): AccessGrant? = parse(payload, Instant.MIN, null)

        internal fun parse(payload: String, now: Instant, renewableUntil: Instant?): AccessGrant? = runCatching {
            require(payload.length in 2..MAX_SESSION_PAYLOAD_CHARS)
            val root = JSONObject(payload)
            require(root.length() == 2)
            require(root.has("access_token") && root.has("expires_at"))
            val token = root.get("access_token") as? String ?: error("invalid_token")
            require(SessionRenewalContract.isStoredToken(token))
            val expiryText = root.get("expires_at") as? String ?: error("invalid_expiry")
            require(expiryText.length in 1..MAX_EXPIRY_CHARS)
            val expiresAt = Instant.parse(expiryText)
            require(expiresAt.isAfter(now) || renewableUntil?.isAfter(now) == true)
            AccessGrant(token, expiresAt)
        }.getOrNull()
    }
}

/** The native-only renewal grant `{refresh_token, refresh_expires_at}` of a converted session. */
internal data class RefreshGrant(val token: String, val expiresAt: Instant) {
    override fun toString() = "RefreshGrant(redacted=true)"

    fun encode(): String = dartJson("refresh_token" to token, "refresh_expires_at" to dartTimestamp(expiresAt))

    companion object {
        fun decode(raw: String): RefreshGrant? = runCatching {
            val json = JSONObject(raw)
            require(json.fieldNames() == setOf("refresh_token", "refresh_expires_at"))
            val token = json.get("refresh_token") as String
            require(SessionRenewalContract.isStoredToken(token))
            RefreshGrant(token, Instant.parse(json.get("refresh_expires_at") as String))
        }.getOrNull()
    }
}

/** A request written before it is sent, and sent again identically until it is answered. */
internal data class PendingRenewal(val route: String, val presentedToken: String, val requestId: String) {
    override fun toString() = "PendingRenewal(redacted=true)"

    fun encode(): String = dartJson("route" to route, "presented_token" to presentedToken, "request_id" to requestId)

    /** It names the credential this session still holds: otherwise it belongs to a session that is gone. */
    fun matches(access: AccessGrant, refresh: RefreshGrant?): Boolean = when (route) {
        SessionRenewalContract.UPGRADE -> refresh == null && presentedToken == access.token
        else -> refresh != null && presentedToken == refresh.token
    }

    companion object {
        fun decode(raw: String): PendingRenewal? = runCatching {
            val json = JSONObject(raw)
            require(json.fieldNames() == setOf("route", "presented_token", "request_id"))
            val route = json.get("route") as String
            require(route == SessionRenewalContract.UPGRADE || route == SessionRenewalContract.REFRESH)
            val token = json.get("presented_token") as String
            val requestId = json.get("request_id") as String
            require(SessionRenewalContract.isStoredToken(token) && SessionRenewalContract.isRequestId(requestId))
            PendingRenewal(route, token, requestId)
        }.getOrNull()
    }
}

/**
 * A logout the server has not answered yet: the token it presents, and whether that token is a
 * renewal grant or an access ([grant], only ever logged). Written before the session is erased.
 */
internal class PendingLogout(val token: String, val grant: String) {
    override fun equals(other: Any?): Boolean = other is PendingLogout && other.token == token && other.grant == grant
    override fun hashCode(): Int = token.hashCode()
    /** Never the token. */
    override fun toString(): String = "PendingLogout($grant)"

    companion object {
        const val REFRESH = "refresh"
        const val ACCESS = "access"

        fun encode(entries: List<PendingLogout>): String = JSONArray().apply {
            for (entry in entries) put(JSONObject().put("token", entry.token).put("grant", entry.grant))
        }.toString()

        fun decode(raw: String): List<PendingLogout>? = runCatching {
            val array = JSONArray(raw)
            List(array.length()) { index ->
                val json = array.get(index) as JSONObject
                require(json.fieldNames() == setOf("token", "grant"))
                val token = json.get("token") as String
                val grant = json.get("grant") as String
                require(SessionRenewalContract.isStoredToken(token) && (grant == REFRESH || grant == ACCESS))
                PendingLogout(token, grant)
            }
        }.getOrNull()
    }
}

/** A returned pair, with the lifetimes the server stated for it (see [SessionRenewalContract.pair]). */
internal class RenewedPair(
    val access: AccessGrant,
    val refresh: RefreshGrant,
    val accessLifetime: Duration,
    val refreshLifetime: Duration,
)

/** A guest's session opened again: the account it belongs to, and the lifetime the server stated. */
internal class GuestGrant(val userId: String, val access: AccessGrant, val accessLifetime: Duration)

/**
 * The session-renewal routes of the API (docs/session-renewal-api.md of the control plane).
 * Pure: it builds requests and reads answers; values are never logged.
 */
internal object SessionRenewalContract {
    const val UPGRADE = "upgrade"
    const val REFRESH = "refresh"
    const val GUEST = "guest"
    const val MAX_RESPONSE_BYTES = 16 * 1024
    /** Renew when the access expires within this margin. */
    val FRESHNESS_MARGIN: Duration = Duration.ofMinutes(5)
    private const val REQUEST_ID_BYTES = 32
    private const val MAX_TOKEN_CHARS = 4_096
    private const val ROTATION_TIMEOUT_MS = 20_000L
    private const val LOGOUT_TIMEOUT_MS = 10_000L
    private const val MAX_RETRY_AFTER_SECONDS = 24 * 60 * 60L
    private val MAX_LIFETIME: Duration = Duration.ofDays(3_650)
    // Tokens the API issues are printable ASCII, which Dart's jsonEncode writes as they are.
    private val ISSUED_TOKEN = Regex("[!-~]{1,$MAX_TOKEN_CHARS}")
    private val REQUEST_ID = Regex("[A-Za-z0-9_-]{43}")

    /**
     * [headers] carries a token: a request is never kept or logged. They also close the connection with the
     * answer: Android would keep it open, and once a tunnel has come up or gone, the next request sent on it
     * would leave by another path and never be answered.
     */
    class Request(val route: String, val url: String, val headers: Map<String, String>, val body: ByteArray,
        val timeoutMillis: Long)

    /** [date] is the response's Date header: the server's own clock. */
    class Response(val status: Int, val cacheControl: String?, val retryAfter: String?, val body: ByteArray,
        val date: String? = null)

    /** 32 bytes of a cryptographic generator, canonical base64url without padding (43 characters). */
    fun newRequestId(random: SecureRandom): String {
        val bytes = ByteArray(REQUEST_ID_BYTES)
        random.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    fun isRequestId(value: String): Boolean = REQUEST_ID.matches(value) && runCatching {
        val bytes = Base64.getUrlDecoder().decode(value)
        bytes.size == REQUEST_ID_BYTES && Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) == value
    }.getOrDefault(false)

    /** The same constraints apply to stored access and renewal tokens. */
    fun isStoredToken(value: String): Boolean =
        value.isNotBlank() && value.length <= MAX_TOKEN_CHARS && value.none(Char::isISOControl)

    fun rotation(baseUrl: String, pending: PendingRenewal): Request = Request(
        route = pending.route,
        url = "${baseUrl}v1/auth/session/${pending.route}",
        headers = mapOf(
            "accept" to "application/json",
            "cache-control" to "no-store",
            "connection" to "close",
            "authorization" to "Bearer ${pending.presentedToken}",
            "content-type" to "application/json; charset=utf-8",
        ),
        body = dartJson("request_id" to pending.requestId).toByteArray(StandardCharsets.UTF_8),
        timeoutMillis = ROTATION_TIMEOUT_MS,
    )

    /**
     * Opens the session of the guest [credential] belongs to. Without the consents, which were
     * recorded with the guest: a credential the server does not know is refused, never a new guest.
     */
    fun guest(baseUrl: String, credential: String): Request = Request(
        route = GUEST,
        url = "${baseUrl}v1/auth/guest",
        headers = mapOf(
            "accept" to "application/json",
            "cache-control" to "no-store",
            "connection" to "close",
            "content-type" to "application/json; charset=utf-8",
        ),
        body = dartJson("guest_credential" to credential).toByteArray(StandardCharsets.UTF_8),
        timeoutMillis = ROTATION_TIMEOUT_MS,
    )

    /**
     * Without a body and without a browser-context header, as the contract asks. [token] is a
     * renewal grant of any generation, or an access (even expired): each ends the whole session.
     */
    fun logout(baseUrl: String, token: String): Request = Request(
        route = "logout",
        url = "${baseUrl}v1/auth/logout",
        headers = mapOf(
            "accept" to "application/json",
            "cache-control" to "no-store",
            "connection" to "close",
            "authorization" to "Bearer $token",
        ),
        body = ByteArray(0),
        timeoutMillis = LOGOUT_TIMEOUT_MS,
    )

    /**
     * The pair of a 200 that forbids caching; null for anything else. Its lifetimes are the server's:
     * each expiry minus the response's Date, or minus [receivedAt] (the device clock) without one.
     */
    fun pair(response: Response, receivedAt: Instant): RenewedPair? = runCatching {
        require(response.status == 200)
        require(forbidsCaching(response))
        val json = JSONObject(utf8(response.body))
        val issuedAt = serverDate(response.date) ?: receivedAt
        val access = AccessGrant(json.issuedToken("access_token"), json.issuedInstant("expires_at"))
        val refresh = RefreshGrant(json.issuedToken("refresh_token"), json.issuedInstant("refresh_expires_at"))
        RenewedPair(access, refresh, lifetime(issuedAt, access.expiresAt), lifetime(issuedAt, refresh.expiresAt)).also {
            // Both values must have the stored form Dart and this class read back.
            dartTimestamp(it.access.expiresAt)
            dartTimestamp(it.refresh.expiresAt)
        }
    }.getOrNull()

    /** The guest session of a 201 that forbids caching; null for anything else. Its lifetime is the server's, as [pair]'s. */
    fun guestGrant(response: Response, receivedAt: Instant): GuestGrant? = runCatching {
        require(response.status == 201)
        require(forbidsCaching(response))
        val json = JSONObject(utf8(response.body))
        require(json.get("identity_kind") == "guest")
        val access = AccessGrant(json.issuedToken("access_token"), json.issuedInstant("expires_at"))
        dartTimestamp(access.expiresAt)
        GuestGrant(json.get("user_id") as String, access, lifetime(serverDate(response.date) ?: receivedAt, access.expiresAt))
    }.getOrNull()

    private fun forbidsCaching(response: Response): Boolean =
        response.cacheControl?.lowercase(Locale.ROOT)?.split(',')?.any { it.trim() == "no-store" } == true

    /** The API's error code ("error"), only when the contract names it. */
    fun errorCode(response: Response): String? = runCatching {
        JSONObject(utf8(response.body)).get("error") as String
    }.getOrNull()?.takeIf { it in setOf("session_upgrade_conflict", "session_transition",
        "invalid_session_request_id", "invalid_json", "unauthorized") }

    /** An HTTP date (RFC 1123), as the Date header carries it. */
    fun serverDate(value: String?): Instant? = value?.trim()?.takeIf { it.isNotEmpty() }?.let {
        runCatching { ZonedDateTime.parse(it, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant() }.getOrNull()
    }

    // Bounded, so that a monotonic deadline computed from it cannot overflow.
    private fun lifetime(from: Instant, to: Instant): Duration =
        Duration.between(from, to).coerceIn(MAX_LIFETIME.negated(), MAX_LIFETIME)

    /** An absolute Retry-After uses the same clock as the server's Date. Only fall
     * back to device time when that header is absent or unreadable. */
    fun retryAfterSeconds(value: String?, now: Instant, date: String? = null): Long? {
        val text = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val seconds = text.toLongOrNull()
            ?: Duration.between(serverDate(date) ?: now, serverDate(text) ?: return null).seconds
        return seconds.coerceIn(0L, MAX_RETRY_AFTER_SECONDS)
    }

    private fun JSONObject.issuedToken(name: String): String =
        (get(name) as String).also { require(ISSUED_TOKEN.matches(it)) }

    private fun JSONObject.issuedInstant(name: String): Instant =
        OffsetDateTime.parse(get(name) as String).toInstant().truncatedTo(ChronoUnit.MICROS)

    private fun utf8(body: ByteArray): String = StandardCharsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(body)).toString()
}

/**
 * Sole owner of the upgrade, refresh and logout of renewable account sessions, in this process.
 *
 * Lock order: R (this class's [mutex]) before T (the bridge's tunnel mutex). An upgrade or a
 * refresh requested by Flutter waits for R, then takes T only around storage reads and writes
 * ([SessionRenewalHost.locked]), never across the HTTP exchange. A path that already holds T only
 * tries R ([accessHoldingTunnel], [accessAfterRefusal]), and a logout never takes it: no wait can
 * close a cycle.
 *
 * A request is written to the pending slot before it leaves, and sent again identically (same
 * credential, same request id) after a timeout, a lost answer, a server-side refusal to retry or
 * a process restart, until it is answered. The new pair and the removal of that request are
 * committed together. Only fixed texts, routes and HTTP statuses reach [log].
 *
 * A logout is written to [logoutSlot] before Dart erases the session, then sent in [background]
 * until the server answers: again after a backoff while this process lives, and by the next
 * process ([resumeLogouts]). It takes neither R nor T.
 *
 * A guest holds no renewal grant: the credential its device keeps opens its session again
 * ([guestAccessHoldingTunnel]). Flutter does it while it runs; only an API route called without it
 * comes here. That exchange has no pending request: nothing is retired by it, and it may be repeated.
 *
 * Expiry decisions do not trust the device clock more than needed: after a rotation, this process
 * keeps the lifetimes the server stated and the monotonic instant they were received, and judges
 * that pair by them. Only a pair this process did not receive is judged on the wall clock. The
 * monotonic clock counts deep sleep (elapsedRealtime), as the server's clock does.
 */
internal class SessionRenewal(
    private val transport: SessionRenewalTransport,
    private val baseUrl: String,
    private val slots: (accountId: String) -> SessionRenewalSlots,
    private val read: (SecureStorageSlot) -> String?,
    private val write: (SecureStorageSlot, String) -> Unit,
    private val delete: (SecureStorageSlot) -> Unit,
    /** Runs the logout sender outside any channel call; a session end never stops it. */
    private val background: (suspend () -> Unit) -> Unit,
    private val log: (String) -> Unit,
    private val now: () -> Instant = { Instant.now() },
    private val random: SecureRandom = SecureRandom(),
    private val pause: suspend (Long) -> Unit = { delay(it) },
    private val monotonicNanos: () -> Long = SystemClock::elapsedRealtimeNanos,
    /** Logouts not answered yet, outside the session slots that the end erases. */
    private val logoutSlot: SecureStorageSlot = SecureStorageKeyPolicy.sessionLogoutPending(),
    /** A logout leaves through a physical network: a tunnel of this app may stop under it. */
    private val logoutPhysical: () -> Boolean = { true },
) {
    private val mutex = Mutex()
    /** Per account, under [mutex]: no request leaves before [RetryGate.notBefore] after a server-side refusal. */
    private val gates = HashMap<String, RetryGate>()
    /** Per account, the last pair this process received, with its deadlines on [monotonicNanos]. */
    private val clocks = HashMap<String, RotationClock>()
    /** Guards [logoutSlot]'s read-modify-write and the sender state below; never held across a request. */
    private val logoutLock = Any()
    /** Under [logoutLock]: logouts storage could not take, sent while this process lives. */
    private val unsavedLogouts = ArrayList<PendingLogout>()
    /** Under [logoutLock]: tokens answered but still in [logoutSlot] (removal failed); never sent again here. */
    private val answeredLogouts = HashSet<String>()
    /** Under [logoutLock]: the current sender; one superseded while it waits ends at its wake. */
    private var logoutSender = 0L
    private var logoutSending = false
    private var logoutWaiting = false
    /** Under [logoutLock]: a logout was queued since the current round read the queue. */
    private var logoutDue = false

    /** [notBefore] is on [monotonicNanos]. */
    private class RetryGate(val notBefore: Long, val failures: Int)

    private class RotationClock(val accessToken: String, val refreshToken: String, val accessDeadline: Long,
        val refreshDeadline: Long)

    private enum class Intent { UPGRADE, FRESH }

    private sealed interface Plan {
        class Done(val access: SessionAccess) : Plan
        /** [created]: written by this call, never sent yet; otherwise read back (a resend). */
        class Send(val pending: PendingRenewal, val pendingRaw: String, val created: Boolean) : Plan
    }

    private sealed interface Outcome {
        /** [replayed]: the answer to a resent request, which may restore an older pair. */
        class Renewed(val pair: RenewedPair, val replayed: Boolean, val receivedAt: Long) : Outcome
        /** 404 to the first send of a new upgrade: the server does not know the contract yet. */
        object Unknown : Outcome
        /** 409 session_upgrade_conflict. */
        object Conflict : Outcome
        object Unauthorized : Outcome
        object Invalid : Outcome
        /** Kept pending: no answer, 409 session_transition, 429, 5xx or an unusable 200. */
        class Transient(val status: Int?, val retryAfterSeconds: Long?) : Outcome
        class Unavailable(val retryAfterSeconds: Long?) : Outcome
    }

    // Already holding the tunnel mutex: waiting for R would invert the lock order.
    private inline fun <T> tryRenewal(onBusy: () -> T, action: () -> T): T {
        if (!mutex.tryLock()) return onBusy()
        return try { action() } finally { mutex.unlock() }
    }

    /** Resumes a pending request first; converts a classic session; a converted one is returned as it is. */
    suspend fun upgrade(accountId: String, host: SessionRenewalHost): SessionAccess =
        mutex.withLock { renew(accountId, host, Intent.UPGRADE, CHANNEL_ATTEMPTS) }

    /**
     * Resumes a pending request first; renews a converted session whose access expires within the
     * margin, or whatever its expiry when [force] (Dart received a 401: the server's dates prevail).
     * A forced call names the access the server refused ([refusedAccess]): when the session already
     * holds another one, a rotation since that request answers it and none is sent (a rotation
     * retires the previous access at once, so a second one would refuse the first one's retry).
     */
    suspend fun ensureFresh(accountId: String, host: SessionRenewalHost, force: Boolean = false,
        refusedAccess: String? = null): SessionAccess =
        mutex.withLock { renew(accountId, host, Intent.FRESH, CHANNEL_ATTEMPTS, force, refusedAccess) }

    /**
     * Under the tunnel mutex ([host] runs its blocks in place): the access payload to present to an
     * API route without Flutter. Never waits for R: while another renewal holds it, and when a
     * renewal attempted here stays unavailable, the stored access is kept while it is valid.
     * Throws [SessionRenewalException] (UNAVAILABLE when that access has expired).
     */
    suspend fun accessHoldingTunnel(accountId: String, host: SessionRenewalHost): String = tryRenewal(onBusy = {
        log("Session renewal: busy elsewhere, stored access kept")
        storedAccessWhileValid(accountId)
    }) {
        try {
            renew(accountId, host, Intent.FRESH, attempts = 1).payload
        } catch (refused: SessionRenewalException) {
            if (refused.code != SessionRenewalException.UNAVAILABLE) throw refused
            storedAccessWhileValid(accountId)
        }
    }

    /**
     * Under the tunnel mutex, after an API route refused [refusedAccess] (401), the payload
     * [accessHoldingTunnel] gave: a rotation retires the previous access at once, so one in flight
     * elsewhere, or sent and left unanswered, may explain it. Returns the access to present once
     * more: the stored one once another replaced [refusedAccess], or the pair of the pending request
     * resumed identically (never a new one: a second request id for one grant ends the session).
     * Null: nothing explains the refusal (no request pending, the stored access is the one
     * refused). Never waits for R: while another renewal holds it (a rotation may be in flight),
     * and when the resumed request stays unanswered, throws UNAVAILABLE.
     */
    suspend fun accessAfterRefusal(
        accountId: String, host: SessionRenewalHost, refusedAccess: String,
    ): String? = tryRenewal(onBusy = {
        log("Session renewal: busy elsewhere after a refusal, tried again later")
        throw SessionRenewalException(SessionRenewalException.UNAVAILABLE)
    }) {
        val slots = slots(accountId)
        val refused = AccessGrant.decode(refusedAccess)?.token
        val (stored, pending) = host.withCurrent {
            val raw = read(slots.access) ?: throw VpnNativeException(CANCELLED)
            raw to pendingFor(slots, raw)
        }
        if (AccessGrant.decode(stored)?.token != refused) {
            log("Session renewal: refused access already replaced")
            return@tryRenewal stored
        }
        if (!pending) return@tryRenewal null
        log("Session renewal: refused access, resuming the pending request")
        renew(accountId, host, Intent.FRESH, attempts = 1).payload
            .takeIf { AccessGrant.decode(it)?.token != refused }
    }

    /**
     * Under the tunnel mutex ([host] runs its blocks in place): the access payload a guest presents
     * to an API route without Flutter. Its [credential] opens the session again when the stored
     * access expires within the margin, or when the API refused it ([refusedAccess], 401): once,
     * and never when Flutter has replaced that access meanwhile. The previous access lives on until
     * its own end, so one still valid is kept whatever the answer. Without one, throws UNAVAILABLE
     * when a later try may succeed, UNAUTHORIZED when only the application can settle the refusal.
     */
    suspend fun guestAccessHoldingTunnel(
        accountId: String, credential: String, host: SessionRenewalHost, refusedAccess: String? = null,
    ): String = tryRenewal(onBusy = {
        log("Session renewal: busy elsewhere, guest access kept")
        if (refusedAccess != null) throw SessionRenewalException(SessionRenewalException.UNAVAILABLE)
        storedAccessWhileValid(accountId)
    }) {
        val stored = host.withCurrent { read(slots(accountId).access) } ?: throw VpnNativeException(CANCELLED)
        val access = AccessGrant.decode(stored) ?: throw SessionRenewalException(SessionRenewalException.INVALID)
        val needsRenewal = if (refusedAccess != null) stored == refusedAccess
            else expiresWithin(accountId, access, SessionRenewalContract.FRESHNESS_MARGIN)
        if (!needsRenewal) return@tryRenewal stored
        try {
            openGuestSession(accountId, credential, stored, host)
        } catch (refused: SessionRenewalException) {
            if (refusedAccess != null || expiresWithin(accountId, access, Duration.ZERO)) throw refused
            stored
        }
    }

    /** Under R and T: one request, and the new access stored with the resume record that names [previous]. */
    private suspend fun openGuestSession(accountId: String, credential: String, previous: String, host: SessionRenewalHost): String {
        blockedFor(accountId)?.let { throw SessionRenewalException(SessionRenewalException.UNAVAILABLE, it) }
        val response = try {
            transport.send(SessionRenewalContract.guest(baseUrl, credential), host.physical, host::isCurrent)
        } catch (_: SessionTransportFailure) {
            null
        }
        val receivedAt = monotonicNanos()
        val granted = response?.let { SessionRenewalContract.guestGrant(it, now()) }
        if (granted == null && response?.status in GUEST_REFUSALS || granted != null && granted.userId != accountId) {
            // Revoked, or an account now; or a guest this session is not. None ends by itself.
            log("Session renewal: guest refused, ${response?.status}")
            gates.remove(accountId)
            throw SessionRenewalException(SessionRenewalException.UNAUTHORIZED)
        }
        if (granted == null) {
            log("Session renewal: guest ${response?.let { "answered ${it.status}" } ?: "not answered"}, tried again later")
            if (response != null) backOff(accountId, SessionRenewalContract.retryAfterSeconds(response.retryAfter, now(), response.date))
            throw SessionRenewalException(SessionRenewalException.UNAVAILABLE, blockedFor(accountId))
        }
        val access = granted.access.encode()
        host.withCurrent {
            host.commit(SessionRotation(accountId, slots(accountId), previous, access, refresh = null))
        }
        gates.remove(accountId)
        synchronized(clocks) {
            val deadline = receivedAt + granted.accessLifetime.toNanos()
            clocks[accountId] = RotationClock(granted.access.token, "", deadline, deadline)
        }
        log("Session renewal: guest renewed")
        return access
    }

    /** Under T: a request is pending for the credential the session of [accessRaw] still holds. */
    private fun pendingFor(slots: SessionRenewalSlots, accessRaw: String): Boolean {
        val pending = read(slots.pending)?.let(PendingRenewal::decode) ?: return false
        val access = AccessGrant.decode(accessRaw) ?: return false
        return pending.matches(access, read(slots.refresh)?.let { RefreshGrant.decode(it) ?: return false })
    }

    /**
     * Writes the logout of [accountId]'s session (null: no active account) before Dart erases it, then
     * starts sending it. It presents the stored renewal grant of a converted session, of whichever
     * generation is stored now; otherwise the access Dart holds ([accessToken]) and the stored one if
     * it differs, plus the last grant this process received when a stored one cannot be read. A stored
     * session that still waits for its admission is another one, which the same end erases: it leaves too.
     * Takes neither R nor T: a rotation or a connection in progress may hold them longer
     * than Dart waits before it erases the session, and the server revokes any generation.
     * True: written, and sent until the server answers, also by a later process. False: nothing
     * durable (no token, storage unavailable); the caller keeps its own access-token logout.
     */
    fun logout(accountId: String?, accessToken: String?): Boolean {
        val entries = logoutEntries(accountId, accessToken) + listOfNotNull(sessionAwaitingAdmission())
        if (entries.isEmpty()) return false
        val queued = queueLogouts(entries)
        startLogouts()
        return queued
    }

    /** At process start: sends the logouts an earlier process wrote and the server never answered. */
    fun resumeLogouts() = startLogouts()

    private fun logoutEntries(accountId: String?, accessToken: String?): List<PendingLogout> {
        val accountSlots = accountId?.let(slots)
        // Stored but unreadable (failed read, lost key, malformed): the grant may still be live.
        var grantLost = false
        if (accountSlots != null) {
            val raw = try {
                read(accountSlots.refresh)
            } catch (_: Exception) {
                ""
            }
            if (raw != null) {
                RefreshGrant.decode(raw)?.let { return listOf(PendingLogout(it.token, PendingLogout.REFRESH)) }
                grantLost = true
            }
        }
        // A logout with the current or previous access ends the renewal grant too. Native rotations
        // Dart never adopted can leave its access older: the last grant this process received is
        // then presented as well.
        val received = accountId?.takeIf { grantLost }?.let { clock(it)?.refreshToken }
        if (grantLost) log("Session renewal: unreadable renewal grant, logout with every token known")
        val stored = accountSlots?.let { readForLogout(it.access) }?.let(AccessGrant::decode)?.token
        val accesses = listOfNotNull(accessToken?.takeIf(SessionRenewalContract::isStoredToken), stored).distinct()
        return listOfNotNull(received?.let { PendingLogout(it, PendingLogout.REFRESH) }) +
            accesses.map { PendingLogout(it, PendingLogout.ACCESS) }
    }

    /** Its payload names its admission too: no [AccessGrant]. */
    private fun sessionAwaitingAdmission(): PendingLogout? = readForLogout(SecureStorageKeyPolicy.pendingSession())
        ?.let { payload -> runCatching { JSONObject(payload).get("access_token") as String }.getOrNull() }
        ?.takeIf(SessionRenewalContract::isStoredToken)?.let { PendingLogout(it, PendingLogout.ACCESS) }

    private fun readForLogout(slot: SecureStorageSlot): String? = try {
        read(slot)
    } catch (_: Exception) {
        log("Session renewal: session unreadable for the logout")
        null
    }

    /** With those already owed, at most [MAX_PENDING_LOGOUTS] (the oldest go first). False: not written. */
    private fun queueLogouts(entries: List<PendingLogout>): Boolean = synchronized(logoutLock) {
        val stored = storedLogouts()
        if (stored != null) {
            val owed = boundedLogouts(stored + unsavedLogouts + entries)
            try {
                write(logoutSlot, PendingLogout.encode(owed))
                unsavedLogouts.clear()
                // Rewritten without them.
                answeredLogouts.clear()
                return@synchronized true
            } catch (_: Exception) {
                log("Session renewal: logout not written, sent while the process lives")
            }
        }
        val unsaved = boundedLogouts(unsavedLogouts + entries)
        unsavedLogouts.clear()
        unsavedLogouts += unsaved
        false
    }

    /** Under [logoutLock]. */
    private fun boundedLogouts(entries: List<PendingLogout>): List<PendingLogout> {
        val distinct = entries.distinctBy { it.token }.filter { it.token !in answeredLogouts }
        if (distinct.size > MAX_PENDING_LOGOUTS) log("Session renewal: logout queue full, oldest dropped")
        return distinct.takeLast(MAX_PENDING_LOGOUTS)
    }

    /** Under [logoutLock]: the logouts written in storage; null while storage cannot be read. */
    private fun storedLogouts(): List<PendingLogout>? {
        val raw = try {
            read(logoutSlot) ?: return emptyList()
        } catch (error: SecureStorageException) {
            // Never decryptable again (key lost, failed authentication): dropped as a malformed record.
            if (error.code != "secure_storage_corrupt" && !error.keyMissing) {
                log("Session renewal: logout record unavailable")
                return null
            }
            ""
        } catch (_: Exception) {
            log("Session renewal: logout record unavailable")
            return null
        }
        return PendingLogout.decode(raw) ?: emptyList<PendingLogout>().also {
            // No owed logout can be recovered from it.
            try {
                delete(logoutSlot)
                log("Session renewal: unreadable logout record removed")
            } catch (_: Exception) {
                log("Session renewal: unreadable logout record ignored")
            }
        }
    }

    /** Starts a sender, unless one is sending: that one runs another round once its own ends. */
    private fun startLogouts() {
        val generation = synchronized(logoutLock) {
            logoutDue = true
            if (logoutSending && !logoutWaiting) return
            logoutSending = true
            logoutWaiting = false
            ++logoutSender
        }
        background { sendLogouts(generation) }
    }

    /** Sends each owed logout, then again after a backoff while one stays unanswered. */
    private suspend fun sendLogouts(generation: Long) {
        var failures = 0
        try {
            while (true) {
                val owed = synchronized(logoutLock) {
                    if (generation != logoutSender) return
                    logoutDue = false
                    val stored = storedLogouts()
                    val all = (stored.orEmpty() + unsavedLogouts).distinctBy { it.token }
                        .filter { it.token !in answeredLogouts }
                    if (all.isEmpty() && stored != null) {
                        logoutSending = false
                        return
                    }
                    all
                }
                val kept = owed.count { !deliver(it) }
                val wait = synchronized(logoutLock) {
                    if (generation != logoutSender) return
                    when {
                        // Queued meanwhile: one more round at once.
                        logoutDue -> 0L
                        kept == 0 && owed.isNotEmpty() -> 0L.also { failures = 0 }
                        else -> {
                            logoutWaiting = true
                            failures++
                            minOf(MAX_LOGOUT_BACKOFF_SECONDS, LOGOUT_BACKOFF_SECONDS shl minOf(failures - 1, 6)) * 1_000L
                        }
                    }
                }
                if (wait > 0) {
                    pause(wait)
                    synchronized(logoutLock) {
                        if (generation != logoutSender) return
                        logoutWaiting = false
                    }
                }
            }
        } finally {
            synchronized(logoutLock) {
                if (generation == logoutSender) {
                    logoutSending = false
                    logoutWaiting = false
                }
            }
        }
    }

    /**
     * One send of [entry], bounded by the transport's timeout. True once settled: any 2xx, or a 401,
     * which only a request without a Bearer header receives (a defect of this client, never repaired
     * by sending it again). Anything else (no answer, 5xx, a proxy's 502 or 503) keeps it owed.
     */
    private suspend fun deliver(entry: PendingLogout): Boolean {
        val status = try {
            transport.send(SessionRenewalContract.logout(baseUrl, entry.token), logoutPhysical()) { true }.status
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        val settled = status != null && (status in 200..299 || status == 401)
        when {
            status == 401 -> log("Session renewal: logout (${entry.grant}) refused with 401, dropped")
            settled -> log("Session renewal: logout (${entry.grant}) answered $status")
            else -> log("Session renewal: logout (${entry.grant}) ${status?.let { "answered $it" } ?: "not answered"}, kept")
        }
        if (settled) forgetLogout(entry)
        return settled
    }

    private fun forgetLogout(entry: PendingLogout) = synchronized(logoutLock) {
        unsavedLogouts.removeAll { it.token == entry.token }
        // Never sent again by this process, even while storage still holds it.
        answeredLogouts += entry.token
        val stored = storedLogouts() ?: return@synchronized
        val rest = stored.filter { it.token !in answeredLogouts }
        try {
            if (rest.size < stored.size) {
                if (rest.isEmpty()) delete(logoutSlot) else write(logoutSlot, PendingLogout.encode(rest))
            }
            answeredLogouts.clear()
        } catch (_: Exception) {
            // Sent again by the next process: the route is idempotent.
            log("Session renewal: answered logout not removed")
        }
    }

    private suspend fun renew(accountId: String, host: SessionRenewalHost, intent: Intent, attempts: Int,
        force: Boolean = false, refusedAccess: String? = null): SessionAccess {
        val slots = slots(accountId)
        var followedUp = false
        var restarted = false
        while (true) {
            val plan = host.withCurrent { plan(accountId, slots, intent, refreshNow = force || followedUp,
                serverDecides = force && !followedUp, refusedAccess = refusedAccess) }
            val send = when (plan) {
                is Plan.Done -> return plan.access
                is Plan.Send -> plan
            }
            val route = send.pending.route
            when (val outcome = exchange(accountId, send, host, attempts)) {
                is Outcome.Renewed -> {
                    val access = host.withCurrent { commitIfCurrent(accountId, slots, send, outcome.pair, host) }
                    if (access == null) {
                        // The stored session moved on meanwhile (a new session, an end): never written over.
                        log("Session renewal: $route answer discarded, the session changed")
                        if (restarted) throw VpnNativeException(CANCELLED)
                        restarted = true
                        continue
                    }
                    log("Session renewal: $route renewed")
                    remember(accountId, outcome.pair, outcome.receivedAt)
                    if (outcome.replayed && !followedUp && outcome.pair.accessLifetime <= Duration.ZERO) {
                        // A resent request restores its pair with its original expiry, which the server
                        // says is already over: renew once more at once (never after a first send).
                        followedUp = true
                        continue
                    }
                    return SessionAccess(SessionKind.RENEWABLE, access)
                }
                Outcome.Unknown -> {
                    log("Session renewal: upgrade unknown to the server, session kept classic")
                    val access = host.withCurrent { dropPending(slots, send); read(slots.access) }
                        ?: throw VpnNativeException(CANCELLED)
                    return SessionAccess(SessionKind.CLASSIC, access)
                }
                Outcome.Conflict -> {
                    log("Session renewal: upgrade already consumed, storage read again")
                    return host.withCurrent {
                        dropPending(slots, send)
                        val access = read(slots.access) ?: throw VpnNativeException(CANCELLED)
                        SessionAccess(if (read(slots.refresh) != null) SessionKind.RENEWABLE else SessionKind.CLASSIC, access)
                    }
                }
                Outcome.Unauthorized -> {
                    val changed = host.withCurrent {
                        stateChanged(slots, send).also { if (!it) dropPending(slots, send) }
                    }
                    if (changed && !restarted) {
                        log("Session renewal: $route refused, storage changed meanwhile")
                        restarted = true
                        continue
                    }
                    log("Session renewal: $route refused with 401")
                    throw SessionRenewalException(SessionRenewalException.UNAUTHORIZED)
                }
                Outcome.Invalid -> {
                    // A defect of this client: the same request would be refused again.
                    log("Session renewal: $route refused as invalid (400)")
                    host.withCurrent { dropPending(slots, send) }
                    throw SessionRenewalException(SessionRenewalException.INVALID)
                }
                is Outcome.Unavailable -> throw SessionRenewalException(SessionRenewalException.UNAVAILABLE,
                    outcome.retryAfterSeconds)
                is Outcome.Transient -> error("transient outcome escaped exchange")
            }
        }
    }

    /**
     * Under T: what to do with the stored session; a new request is written before it is returned.
     * A pending request is always resumed first: only its own request id may rotate this grant.
     */
    private fun plan(accountId: String, slots: SessionRenewalSlots, intent: Intent, refreshNow: Boolean,
        serverDecides: Boolean, refusedAccess: String? = null): Plan {
        val accessRaw = read(slots.access) ?: throw VpnNativeException(CANCELLED)
        val access = AccessGrant.decode(accessRaw) ?: throw SessionRenewalException(SessionRenewalException.INVALID)
        val refresh = read(slots.refresh)?.let {
            RefreshGrant.decode(it) ?: throw SessionRenewalException(SessionRenewalException.INVALID)
        }
        val pendingRaw = read(slots.pending)
        if (pendingRaw != null) {
            // An unreadable request cannot be repeated identically, and a new one could be a replay.
            val pending = PendingRenewal.decode(pendingRaw) ?: throw SessionRenewalException(SessionRenewalException.INVALID)
            if (pending.matches(access, refresh)) {
                if (pending.route == SessionRenewalContract.REFRESH && !serverDecides) requireRenewable(accountId, refresh!!)
                log("Session renewal: resuming the pending ${pending.route}")
                return Plan.Send(pending, pendingRaw, created = false)
            }
            // It presents a credential this session no longer holds: never sent again.
            delete(slots.pending)
            log("Session renewal: stale pending request dropped")
        }
        if (refresh == null) {
            if (intent != Intent.UPGRADE) return Plan.Done(SessionAccess(SessionKind.CLASSIC, accessRaw))
            return send(slots, PendingRenewal(SessionRenewalContract.UPGRADE, access.token, newRequestId()))
        }
        // Forced for an access this session no longer holds: the rotation that replaced it answers the
        // 401, and the stored access is judged as without force.
        val superseded = serverDecides && refusedAccess != null && refusedAccess != access.token
        if (superseded) log("Session renewal: refused access already replaced, no rotation")
        val renewNow = refreshNow && !superseded
        if (intent == Intent.UPGRADE && !renewNow) return Plan.Done(SessionAccess(SessionKind.RENEWABLE, accessRaw))
        if (!serverDecides || superseded) requireRenewable(accountId, refresh)
        if (!renewNow && !expiresWithin(accountId, access, SessionRenewalContract.FRESHNESS_MARGIN)) {
            return Plan.Done(SessionAccess(SessionKind.RENEWABLE, accessRaw))
        }
        return send(slots, PendingRenewal(SessionRenewalContract.REFRESH, refresh.token, newRequestId()))
    }

    private fun send(slots: SessionRenewalSlots, pending: PendingRenewal): Plan.Send {
        val raw = pending.encode()
        write(slots.pending, raw)
        return Plan.Send(pending, raw, created = true)
    }

    private fun requireRenewable(accountId: String, refresh: RefreshGrant) {
        val clock = clock(accountId)?.takeIf { it.refreshToken == refresh.token }
        val over = if (clock != null) monotonicNanos() - clock.refreshDeadline >= 0 else !refresh.expiresAt.isAfter(now())
        if (over) throw SessionRenewalException(SessionRenewalException.REFRESH_EXPIRED)
    }

    /** [access] expires within [margin]: on the lifetime the server stated when this process received it. */
    private fun expiresWithin(accountId: String, access: AccessGrant, margin: Duration): Boolean {
        val clock = clock(accountId)?.takeIf { it.accessToken == access.token }
            ?: return !access.expiresAt.isAfter(now().plus(margin))
        return monotonicNanos() - clock.accessDeadline >= -margin.toNanos()
    }

    private fun clock(accountId: String): RotationClock? = synchronized(clocks) { clocks[accountId] }

    private fun remember(accountId: String, pair: RenewedPair, receivedAt: Long) = synchronized(clocks) {
        clocks[accountId] = RotationClock(pair.access.token, pair.refresh.token,
            receivedAt + pair.accessLifetime.toNanos(), receivedAt + pair.refreshLifetime.toNanos())
    }

    private fun newRequestId(): String = SessionRenewalContract.newRequestId(random)

    /** Under T: commits only while the request sent is still this session's pending one. */
    private fun commitIfCurrent(accountId: String, slots: SessionRenewalSlots, send: Plan.Send, pair: RenewedPair,
        host: SessionRenewalHost): String? {
        if (stateChanged(slots, send)) return null
        val previous = read(slots.access) ?: return null
        val access = pair.access.encode()
        host.commit(SessionRotation(accountId, slots, previous, access, pair.refresh.encode()))
        return access
    }

    private fun stateChanged(slots: SessionRenewalSlots, send: Plan.Send): Boolean {
        if (read(slots.pending) != send.pendingRaw) return true
        val access = read(slots.access)?.let(AccessGrant::decode) ?: return true
        val refresh = read(slots.refresh)?.let { RefreshGrant.decode(it) ?: return true }
        return !send.pending.matches(access, refresh)
    }

    private fun dropPending(slots: SessionRenewalSlots, send: Plan.Send) {
        if (read(slots.pending) == send.pendingRaw) delete(slots.pending)
    }

    private fun storedAccessWhileValid(accountId: String): String {
        val raw = read(slots(accountId).access) ?: throw VpnNativeException("system_vpn_resume_session_invalid")
        val access = AccessGrant.decode(raw) ?: throw VpnNativeException("system_vpn_resume_session_invalid")
        if (expiresWithin(accountId, access, Duration.ZERO)) throw SessionRenewalException(SessionRenewalException.UNAVAILABLE)
        return raw
    }

    /** Under R: one request, sent again identically within [attempts] while it stays transient. */
    private suspend fun exchange(accountId: String, send: Plan.Send, host: SessionRenewalHost, attempts: Int): Outcome {
        blockedFor(accountId)?.let { return Outcome.Unavailable(it) }
        val pending = send.pending
        val request = SessionRenewalContract.rotation(baseUrl, pending)
        var attempt = 1
        while (true) {
            val response = try {
                transport.send(request, host.physical, host::isCurrent)
            } catch (_: SessionTransportFailure) {
                null
            }
            val outcome = classify(pending.route, response, firstSend = send.created && attempt == 1, monotonicNanos())
            if (outcome !is Outcome.Transient) {
                gates.remove(accountId)
                return outcome
            }
            log("Session renewal: ${pending.route} ${outcome.status?.let { "answered $it" } ?: "not answered"}, request kept")
            if (outcome.status != null) backOff(accountId, outcome.retryAfterSeconds)
            val wait = blockedFor(accountId) ?: 0L
            if (attempt >= attempts || wait > IN_CALL_WAIT_SECONDS) return Outcome.Unavailable(blockedFor(accountId))
            attempt++
            pause(maxOf(wait, 1L) * 1_000L)
        }
    }

    /**
     * A 404 means "unknown contract" only for the very first send of an upgrade this process just
     * created: a resent request may already have converted the session, so it stays pending.
     */
    private fun classify(route: String, response: SessionRenewalContract.Response?, firstSend: Boolean,
        receivedAt: Long): Outcome {
        if (response == null) return Outcome.Transient(null, null)
        val retryAfter = SessionRenewalContract.retryAfterSeconds(response.retryAfter, now(), response.date)
        return when (response.status) {
            200 -> SessionRenewalContract.pair(response, now())?.let { Outcome.Renewed(it, !firstSend, receivedAt) }
                ?: Outcome.Transient(200, retryAfter)
            400 -> Outcome.Invalid
            401 -> Outcome.Unauthorized
            404 -> if (route == SessionRenewalContract.UPGRADE && firstSend) Outcome.Unknown else Outcome.Transient(404, retryAfter)
            409 -> if (route == SessionRenewalContract.UPGRADE &&
                SessionRenewalContract.errorCode(response) == "session_upgrade_conflict") Outcome.Conflict
                else Outcome.Transient(409, retryAfter)
            else -> Outcome.Transient(response.status, retryAfter)
        }
    }

    /**
     * Retry-After when given, otherwise 1, 2, 4 … 60 s after consecutive server-side refusals. One second at
     * least: a renewal that names no delay says that the service did not answer ([SessionRenewalException]).
     */
    private fun backOff(accountId: String, retryAfterSeconds: Long?) {
        val failures = (gates[accountId]?.failures ?: 0) + 1
        val seconds = retryAfterSeconds?.coerceAtLeast(1L) ?: minOf(MAX_BACKOFF_SECONDS, 1L shl minOf(failures - 1, 6))
        gates[accountId] = RetryGate(monotonicNanos() + seconds * NANOS_PER_SECOND, failures)
    }

    private fun blockedFor(accountId: String): Long? {
        val gate = gates[accountId] ?: return null
        val nanos = gate.notBefore - monotonicNanos()
        return if (nanos <= 0) null else (nanos + NANOS_PER_SECOND - 1) / NANOS_PER_SECOND
    }

    private companion object {
        const val CANCELLED = "session_operation_cancelled"
        /** The answers that settle a guest credential: malformed or unknown, revoked, an account now. */
        val GUEST_REFUSALS = setOf(400, 401, 409)
        /** A channel call sends at most twice; a path holding the tunnel mutex once. */
        const val CHANNEL_ATTEMPTS = 2
        /** A channel call waits in place for at most this before its second attempt. */
        const val IN_CALL_WAIT_SECONDS = 3L
        const val MAX_BACKOFF_SECONDS = 60L
        const val NANOS_PER_SECOND = 1_000_000_000L
        /** Logouts kept owed at once; each sign-out adds one to three. */
        const val MAX_PENDING_LOGOUTS = 8
        /** An unanswered logout is sent again after 5, 10, 20 … 300 s; the route is never rate-limited. */
        const val LOGOUT_BACKOFF_SECONDS = 5L
        const val MAX_LOGOUT_BACKOFF_SECONDS = 300L
    }
}

private fun JSONObject.fieldNames(): Set<String> = buildSet {
    val iterator = keys()
    while (iterator.hasNext()) add(iterator.next())
}

/** A JSON object of strings, written as Dart's jsonEncode writes it. */
internal fun dartJson(vararg fields: Pair<String, String>): String = fields.joinToString(",", "{", "}") { (name, value) ->
    "${dartString(name)}:${dartString(value)}"
}

private fun dartString(value: String): String = buildString {
    append('"')
    for (character in value) {
        when {
            character == '"' -> append("\\\"")
            character == '\\' -> append("\\\\")
            character < ' ' -> append("\\u%04x".format(Locale.ROOT, character.code))
            else -> append(character)
        }
    }
    append('"')
}

/** As Dart's DateTime.toIso8601String() for a UTC time: milliseconds always, microseconds when set. */
internal fun dartTimestamp(instant: Instant): String {
    val time = instant.atOffset(ZoneOffset.UTC)
    require(time.year in 0..9999 && instant.nano % 1_000 == 0) { "timestamp_out_of_range" }
    val micros = instant.nano / 1_000
    val extra = if (micros % 1_000 == 0) "" else "%03d".format(Locale.ROOT, micros % 1_000)
    return "%04d-%02d-%02dT%02d:%02d:%02d.%03d%sZ".format(Locale.ROOT, time.year, time.monthValue, time.dayOfMonth,
        time.hour, time.minute, time.second, micros / 1_000, extra)
}
