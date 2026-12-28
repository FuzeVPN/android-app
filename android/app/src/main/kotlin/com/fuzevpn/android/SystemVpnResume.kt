package com.fuzevpn.android

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant
import org.json.JSONObject

/**
 * Durable, encrypted-at-rest resume intent for Android's system VPN lifecycle.
 *
 * The owner supplies storage functions so this class has no storage slot or
 * service dependency.  A reader returning null means the record is absent;
 * malformed data is never silently deleted because treating corruption as an
 * empty record could re-admit an unsafe restart.
 */
internal class SystemVpnResumeRegistry(
    private val readRaw: () -> String?,
    private val writeRaw: (String) -> Unit,
    private val now: () -> Instant = { Instant.now() },
    /**
     * Until when the account's session may still be renewed (the refresh slot's expiry, or without
     * end for a guest whose credential is on this device), or null for a classic session. Read only
     * once a session's access has expired: a renewable session stays usable after its one-hour
     * access, as the session-renewal contract allows.
     */
    private val renewableUntil: (accountId: String) -> Instant? = { null },
) {
    /**
     * This is deliberately an instance-local write acknowledgement, not a
     * representation of the durable record.  It only avoids writing the same
     * tombstone twice while no operation in this instance has observed or
     * attempted to change that state.
     */
    private var confirmedInvalidation = false

    /** Any operation that may observe or replace the record ends that acknowledgement. */
    private fun revokeAcknowledgement() {
        confirmedInvalidation = false
    }

    @Synchronized
    fun snapshot(): SystemVpnResumeRecord? {
        val raw = try {
            readRaw()
        } catch (error: Throwable) {
            revokeAcknowledgement()
            throw error
        }
        if (raw == invalidatedTombstone()) return null

        // A missing, replaced, or malformed value is not evidence that this
        // instance's previous tombstone still exists. Missing is fail-closed,
        // but must not authorize a later skipped tombstone write.
        revokeAcknowledgement()
        if (raw == null) return null
        return SystemVpnResumeRecord.decode(raw)
            ?: throw SystemVpnResumeException("system_vpn_resume_corrupt")
    }

    /** Publish a new restart intent only after a native CONNECTED proof. */
    @Synchronized
    fun arm(
        profile: QuickTileProfile,
        sessionPayload: String,
        identityFingerprint: String,
        recoveryConsumed: Boolean = false,
    ): SystemVpnResumeRecord {
        revokeAcknowledgement()
        val session = usableSession(sessionPayload, profile.accountId)
            ?: throw SystemVpnResumeException("system_vpn_resume_session_invalid")
        requireFingerprint(identityFingerprint, "system_vpn_resume_identity_invalid")
        val payload = profile.encode()
        val record = SystemVpnResumeRecord(
            profilePayload = payload,
            sessionFingerprint = session.fingerprint,
            profileFingerprint = sha256Hex(payload),
            identityFingerprint = identityFingerprint,
            recoveryConsumed = recoveryConsumed,
            status = SystemVpnResumeStatus.READY,
            errorCode = null,
        )
        writeRaw(record.encode())
        return record
    }

    /** Atomically claim READY before starting a system-originated tunnel. */
    @Synchronized
    fun reserve(sessionPayload: String, identityFingerprint: String): SystemVpnResumeRecord? {
        revokeAcknowledgement()
        val current = readRecord() ?: return null
        if (current.status != SystemVpnResumeStatus.READY ||
            !matchesCurrentSession(current, sessionPayload, identityFingerprint)
        ) return null
        val reserved = current.copy(status = SystemVpnResumeStatus.RESERVED, errorCode = null)
        writeRaw(reserved.encode())
        return reserved
    }

    /** Re-arm a successfully completed system start for a later process loss. [givenBack]: its record may be READY ([giveBack]). */
    @Synchronized
    fun complete(sessionPayload: String, identityFingerprint: String, givenBack: Boolean = false): SystemVpnResumeRecord? {
        revokeAcknowledgement()
        val current = readRecord() ?: return null
        if (!(current.status == SystemVpnResumeStatus.RESERVED || givenBack && current.isResumable) ||
            !matchesCurrentSession(current, sessionPayload, identityFingerprint)
        ) return null
        val ready = current.copy(status = SystemVpnResumeStatus.READY, errorCode = null)
        writeRaw(ready.encode())
        return ready
    }

    /** Adopt the guest session just verified online. If the device clock already
     * considers it expired and nothing on this device opens it again, the owner
     * persists the access and a tombstone together. Only a usable access can
     * carry a previously proven tunnel forward. */
    @Synchronized
    fun renewSession(
        oldSessionPayload: String,
        newSessionPayload: String,
        provenProfile: QuickTileProfile?,
        provenIdentityFingerprint: String?,
        commit: (String) -> Unit,
    ): Boolean {
        revokeAcknowledgement()
        val renewedSession = validateSystemVpnSessionPayload(newSessionPayload, Instant.MIN)
            ?: throw SystemVpnResumeException("system_vpn_resume_session_invalid")
        // An API renewal may arrive just after expiry. The previous payload
        // still has to be structurally valid and match the exact durable digest.
        val previousSession = validateSystemVpnSessionPayload(oldSessionPayload, Instant.MIN)
            ?: throw SystemVpnResumeException("system_vpn_resume_session_invalid")
        val current = readRecord()
        val renewed = current?.takeIf {
            it.status == SystemVpnResumeStatus.READY &&
                provenProfile != null && it.profile == provenProfile &&
                usableSession(newSessionPayload, provenProfile.accountId) != null &&
                provenIdentityFingerprint == it.identityFingerprint &&
                previousSession.fingerprint == it.sessionFingerprint
        }?.copy(sessionFingerprint = renewedSession.fingerprint)
        commit(renewed?.encode() ?: invalidatedTombstone())
        confirmedInvalidation = renewed == null
        return renewed != null
    }

    /**
     * A renewable session's rotation keeps the account's server session, and a guest's new session its
     * account and its device (the bridge moves it without a proven tunnel only): the record that names
     * [oldSessionPayload], whatever its status, follows the new access unchanged otherwise.
     * [commit] receives that record, or null when there is none (absent, invalidated, unreadable
     * as a record, or naming another session): the record is then left as it is, and stays
     * fail-closed for the new access. The owner writes the session pair and the record together.
     */
    @Synchronized
    fun moveSession(oldSessionPayload: String, newSessionPayload: String, commit: (String?) -> Unit): Boolean {
        revokeAcknowledgement()
        // Structure only: a returned access may already have expired, and a follow-up renews it.
        val previous = validateSystemVpnSessionPayload(oldSessionPayload, Instant.MIN)
            ?: throw SystemVpnResumeException("system_vpn_resume_session_invalid")
        val renewed = validateSystemVpnSessionPayload(newSessionPayload, Instant.MIN)
            ?: throw SystemVpnResumeException("system_vpn_resume_session_invalid")
        val raw = readRaw()
        val current = if (raw == null || raw == invalidatedTombstone()) null else SystemVpnResumeRecord.decode(raw)
        val moved = current?.takeIf { it.sessionFingerprint == previous.fingerprint }
            ?.copy(sessionFingerprint = renewed.fingerprint)
        commit(moved?.encode())
        return moved != null
    }

    /**
     * Gives [reservation] back unused: the storage refused what its start still had to read or write, that start has
     * no host, or the user is told to restart the device meanwhile (UpdateNotes.networkMaybeCut), and the next start is
     * not to find an interrupted restore.
     */
    @Synchronized
    fun release(reservation: SystemVpnResumeRecord) = writeAgain(reservation, SystemVpnResumeStatus.READY)

    /**
     * The device stops while a start still tries: whatever record is reserved then is READY for the next one. Written
     * too when it reads READY already, which the disk may have refused ([writeAgain]).
     */
    @Synchronized
    fun giveBack() {
        val current = readRecord()?.takeIf { it.isResumable || it.status == SystemVpnResumeStatus.RESERVED } ?: return
        revokeAcknowledgement()
        writeRaw(current.copy(status = SystemVpnResumeStatus.READY).encode())
    }

    /**
     * The start that holds [reservation], and had given it back ([release]), goes on: its record is reserved again.
     * Written each time, so that a disk that still refuses is known before a tunnel is raised only to be cut.
     */
    @Synchronized
    fun reserveAgain(reservation: SystemVpnResumeRecord) = writeAgain(reservation, SystemVpnResumeStatus.RESERVED)

    /**
     * For the session the record names now. Whatever its status reads: a write the disk refused stays in this
     * process's copy of the storage, so a record read back READY may still be RESERVED there, and the reverse. A
     * record that is gone, or blocked, stays so.
     */
    private fun writeAgain(reservation: SystemVpnResumeRecord, status: SystemVpnResumeStatus) {
        revokeAcknowledgement()
        val current = readRecord()?.takeIf { it.isResumable || it.status == SystemVpnResumeStatus.RESERVED } ?: return
        writeRaw(reservation.copy(status = status, sessionFingerprint = current.sessionFingerprint).encode())
    }

    /** Gives back the [record] a proof had replaced, once the tunnel it proved could not be shown as connected. */
    @Synchronized
    fun putBack(record: SystemVpnResumeRecord) {
        revokeAcknowledgement()
        writeRaw(record.encode())
    }

    /** A failed local start remains fail-closed until a new explicit connection arms it. */
    @Synchronized
    fun block(errorCode: String): SystemVpnResumeRecord? {
        revokeAcknowledgement()
        requireErrorCode(errorCode)
        val current = readRecord() ?: return null
        if (current.status == SystemVpnResumeStatus.INVALIDATED) return current
        val blocked = current.copy(status = SystemVpnResumeStatus.BLOCKED, errorCode = errorCode)
        writeRaw(blocked.encode())
        return blocked
    }

    /**
     * Persist the OpenVPN failure-recovery budget before such a restart begins.
     * It is deliberately never reset here: only [arm] after a new explicit,
     * proven connection may reset it. Network-change restarts use
     * [admitNetworkRecovery] and neither need nor spend it.
     */
    @Synchronized
    fun consumeRecovery(sessionPayload: String, identityFingerprint: String): SystemVpnResumeRecord? {
        revokeAcknowledgement()
        val current = readRecord() ?: return null
        if (current.status !in setOf(SystemVpnResumeStatus.READY, SystemVpnResumeStatus.RESERVED) ||
            current.recoveryConsumed || !matchesCurrentSession(current, sessionPayload, identityFingerprint) ||
            current.profile.protocol != VpnProtocol.OPENVPN
        ) return null
        val consumed = current.copy(recoveryConsumed = true)
        writeRaw(consumed.encode())
        return consumed
    }

    /**
     * Same admission as [consumeRecovery], without requiring or spending the
     * failure budget: a physical network change is not a failure retry. Never writes.
     */
    @Synchronized
    fun admitNetworkRecovery(sessionPayload: String, identityFingerprint: String): SystemVpnResumeRecord? {
        revokeAcknowledgement()
        val current = readRecord() ?: return null
        if (current.status !in setOf(SystemVpnResumeStatus.READY, SystemVpnResumeStatus.RESERVED) ||
            !matchesCurrentSession(current, sessionPayload, identityFingerprint) ||
            current.profile.protocol != VpnProtocol.OPENVPN
        ) return null
        return current
    }

    /**
     * Write an unusable tombstone rather than deleting the record.  This makes
     * an interrupted logout/manual stop unable to look like an unconfigured
     * record to a later system service process.
     */
    @Synchronized
    fun invalidate() {
        if (confirmedInvalidation) return
        // Do not read first: a corrupt encrypted record must remain fail-closed
        // during restoration, but an explicit stop/logout still needs a way to
        // durably make it unusable and let a later explicit connection replace it.
        try {
            writeRaw(invalidatedTombstone())
            confirmedInvalidation = true
        } catch (error: Throwable) {
            revokeAcknowledgement()
            throw error
        }
    }

    private fun matchesCurrentSession(
        record: SystemVpnResumeRecord,
        sessionPayload: String,
        identityFingerprint: String,
    ): Boolean {
        val session = usableSession(sessionPayload, record.profile.accountId) ?: return false
        return session.fingerprint == record.sessionFingerprint &&
            identityFingerprint == record.identityFingerprint
    }

    /** A valid access, or an expired one whose session can still be renewed. */
    private fun usableSession(sessionPayload: String, accountId: String): SystemVpnResumeSession? {
        val at = now()
        return validateSystemVpnSessionPayload(sessionPayload, at)
            ?: validateSystemVpnSessionPayload(sessionPayload, at, renewableUntil(accountId) ?: return null)
    }

    private fun readRecord(): SystemVpnResumeRecord? {
        val raw = readRaw() ?: return null
        if (raw == invalidatedTombstone()) return null
        return SystemVpnResumeRecord.decode(raw)
            ?: throw SystemVpnResumeException("system_vpn_resume_corrupt")
    }

    private fun invalidatedTombstone(): String = JSONObject().apply {
        put("version", SystemVpnResumeRecord.FORMAT_VERSION)
        put("status", SystemVpnResumeStatus.INVALIDATED.wireValue)
    }.toString()

}

/** No raw token is returned: callers receive only an expiry and payload digest. */
internal data class SystemVpnResumeSession(
    val fingerprint: String,
    val expiresAt: Instant,
)

/**
 * The access payload `{access_token, expires_at}` (exactly these two keys), usable at [now]:
 * its access has not expired, or [renewableUntil] (the end of what renews the session) has not.
 */
internal fun validateSystemVpnSessionPayload(
    payload: String,
    now: Instant = Instant.now(),
    renewableUntil: Instant? = null,
): SystemVpnResumeSession? = runCatching {
    require(payload.length in 2..MAX_SESSION_PAYLOAD_CHARS)
    val root = JSONObject(payload)
    require(root.length() == 2)
    require(root.has("access_token") && root.has("expires_at"))
    val token = root.get("access_token") as? String ?: error("invalid_token")
    require(token.isNotBlank() && token.length <= MAX_TOKEN_CHARS)
    require(token.none(Char::isISOControl))
    val expiryText = root.get("expires_at") as? String ?: error("invalid_expiry")
    require(expiryText.length in 1..MAX_EXPIRY_CHARS)
    val expiresAt = Instant.parse(expiryText)
    require(expiresAt.isAfter(now) || renewableUntil?.isAfter(now) == true)
    SystemVpnResumeSession(sha256Hex(payload), expiresAt)
}.getOrNull()

internal enum class SystemVpnResumeStatus(internal val wireValue: String) {
    READY("ready"),
    RESERVED("reserved"),
    BLOCKED("blocked"),
    INVALIDATED("invalidated"),
    ;

    companion object {
        fun fromWireValue(value: String?): SystemVpnResumeStatus? =
            entries.firstOrNull { it.wireValue == value }
    }
}

/** Encrypted record. The profile may carry a node's AmneziaWG header key. */
internal data class SystemVpnResumeRecord(
    val profilePayload: String,
    val sessionFingerprint: String,
    val profileFingerprint: String,
    val identityFingerprint: String,
    val recoveryConsumed: Boolean,
    val status: SystemVpnResumeStatus,
    val errorCode: String?,
    val version: Int = FORMAT_VERSION,
) {
    val profile: QuickTileProfile
        get() = QuickTileProfile.decode(profilePayload)
            ?: throw SystemVpnResumeException("system_vpn_resume_corrupt")

    val isResumable: Boolean get() = status == SystemVpnResumeStatus.READY

    /** The same record once its restore has renewed the certificate: [identity] is the one in place, on [network]. */
    fun renewed(identity: String, network: TunnelNetworkSpec): SystemVpnResumeRecord {
        val payload = profile.copy(openVpnNetwork = network).encode()
        return copy(profilePayload = payload, profileFingerprint = sha256Hex(payload), identityFingerprint = identity)
    }

    override fun toString() = "SystemVpnResumeRecord(status=$status, redacted=true)"

    fun encode(): String = JSONObject().apply {
        put("version", version)
        put("status", status.wireValue)
        put("profile_payload", profilePayload)
        put("session_fingerprint", sessionFingerprint)
        put("profile_fingerprint", profileFingerprint)
        put("identity_fingerprint", identityFingerprint)
        put("recovery_consumed", recoveryConsumed)
        put("error_code", errorCode ?: JSONObject.NULL)
    }.toString()

    companion object {
        const val FORMAT_VERSION = 1
        private val expectedFields = setOf(
            "version", "status", "profile_payload", "session_fingerprint",
            "profile_fingerprint", "identity_fingerprint", "recovery_consumed", "error_code",
        )

        fun decode(raw: String): SystemVpnResumeRecord? = runCatching {
            require(raw.length in 2..MAX_RECORD_CHARS)
            val root = JSONObject(raw)
            val fieldNames = buildSet {
                val iterator = root.keys()
                while (iterator.hasNext()) add(iterator.next())
            }
            require(root.length() == expectedFields.size && fieldNames == expectedFields)
            require(root.get("version") is Int && root.getInt("version") == FORMAT_VERSION)
            val status = SystemVpnResumeStatus.fromWireValue(root.get("status") as? String)
                ?: error("invalid_status")
            val profilePayload = root.get("profile_payload") as? String ?: error("invalid_profile")
            require(profilePayload.length in 2..MAX_PROFILE_PAYLOAD_CHARS)
            require(QuickTileProfile.decode(profilePayload) != null)
            val sessionFingerprint = root.get("session_fingerprint") as? String ?: error("invalid_session")
            val profileFingerprint = root.get("profile_fingerprint") as? String ?: error("invalid_profile")
            val identityFingerprint = root.get("identity_fingerprint") as? String ?: error("invalid_identity")
            requireFingerprint(sessionFingerprint, "system_vpn_resume_corrupt")
            requireFingerprint(profileFingerprint, "system_vpn_resume_corrupt")
            requireFingerprint(identityFingerprint, "system_vpn_resume_corrupt")
            require(sha256Hex(profilePayload) == profileFingerprint)
            val recoveryConsumed = root.get("recovery_consumed") as? Boolean
                ?: error("invalid_recovery")
            val rawError = root.get("error_code")
            val errorCode = when (rawError) {
                JSONObject.NULL -> null
                is String -> rawError.also(::requireErrorCode)
                else -> error("invalid_error")
            }
            when (status) {
                SystemVpnResumeStatus.READY, SystemVpnResumeStatus.RESERVED -> require(errorCode == null)
                SystemVpnResumeStatus.BLOCKED, SystemVpnResumeStatus.INVALIDATED -> require(errorCode != null)
            }
            SystemVpnResumeRecord(
                profilePayload = profilePayload,
                sessionFingerprint = sessionFingerprint,
                profileFingerprint = profileFingerprint,
                identityFingerprint = identityFingerprint,
                recoveryConsumed = recoveryConsumed,
                status = status,
                errorCode = errorCode,
            )
        }.getOrNull()
    }
}

internal class SystemVpnResumeException(val code: String) : IllegalStateException(code)

private fun sha256Hex(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray(StandardCharsets.UTF_8))
    .joinToString("") { byte -> "%02x".format(byte) }

private fun requireFingerprint(value: String, errorCode: String) {
    if (!FINGERPRINT.matches(value)) throw SystemVpnResumeException(errorCode)
}

private fun requireErrorCode(value: String) {
    if (!ERROR_CODE.matches(value)) throw SystemVpnResumeException("system_vpn_resume_error_invalid")
}

private const val MAX_SESSION_PAYLOAD_CHARS = 8_192
private const val MAX_TOKEN_CHARS = 4_096
private const val MAX_EXPIRY_CHARS = 64
private const val MAX_PROFILE_PAYLOAD_CHARS = 16_384
private const val MAX_RECORD_CHARS = 32_768
private val FINGERPRINT = Regex("[a-f0-9]{64}")
private val ERROR_CODE = Regex("[a-z0-9_]{1,96}")

/** A process death is followed by a restore only from READY: RESERVED is an interrupted restore, never retried. */
internal fun systemVpnResumeKeepsProcessRestart(raw: String?): Boolean =
    raw != null && SystemVpnResumeRecord.decode(raw)?.isResumable == true

/**
 * Whether SystemVpnResumeSentinel stays started, so a process death is followed by a restore:
 * Android 10+ (isAlwaysOn), the patched VPN host, no stop or host loss in progress, a READY
 * record, and either a tunnel established by this process ([alwaysOn]: what Android answered for it
 * about the permanent VPN, null without a tunnel) or a restore that passed its checks and waits for a network
 * before reserving anything ([restoreWaiting]: a process restart, or Android's own start of its
 * permanent VPN): a death while it waits is restored as the first one was. The permanent VPN being on
 * or off changes nothing: a user who connected and never stopped has to find the VPN again, not a
 * notification still saying that it is active over a traffic that leaves outside it (VM, 23/12/2026).
 * A READY record alone arms nothing: after a boot, nobody asked this process for a tunnel.
 */
internal fun processRestartArmed(sdk: Int, patchedHost: Boolean, holds: Int, resumable: Boolean, alwaysOn: Boolean?,
    restoreWaiting: Boolean = false): Boolean =
    sdk >= 29 && patchedHost && holds == 0 && resumable && (alwaysOn != null || restoreWaiting)
