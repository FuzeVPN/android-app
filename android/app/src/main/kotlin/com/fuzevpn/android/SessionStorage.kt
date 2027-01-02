package com.fuzevpn.android

import io.flutter.plugin.common.MethodCall
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred

// Strict reads leave corrupt slots in place for their caller. Ordinary reads may remove them.
internal fun SecureKeystoreStore.readStrict(slot: SecureStorageSlot) = read(slot.scope, slot.key, removeCorrupt = false)
internal fun SecureKeystoreStore.readSlot(slot: SecureStorageSlot) = read(slot.scope, slot.key)
internal fun SecureKeystoreStore.writeSlot(slot: SecureStorageSlot, value: String) = write(slot.scope, slot.key, value)
internal fun SecureKeystoreStore.deleteSlot(slot: SecureStorageSlot) = delete(slot.scope, slot.key)

// The channel carries an error code only. A missing key makes an encrypted value
// permanently unreadable, while a temporarily unavailable Keystore can be retried.
internal inline fun <T> sessionRead(read: () -> T): T = try {
    read()
} catch (error: SecureStorageException) {
    throw if (error.keyMissing) SecureStorageException("secure_storage_corrupt", error) else error
}

internal fun storageReadOperation(read: () -> Any?) = BridgeOperation { sessionRead(read) }

/**
 * One per process. Session access, the renewal pair and the resume record must
 * agree even when Flutter rewrites an access it read before a native rotation.
 * The bridge owns the tunnel mutex. This class uses the same session fence as
 * the bridge and publishes resume changes inside that fence.
 */
internal class SessionStorage(
    private val store: SecureKeystoreStore,
    private val sessionLifecycle: SessionLifecycle,
    private val resume: ResumeDisplay,
) {
    private val guestCredentials = GuestCredentialStorage(store::readStrict, store::updateSlotsAtomically)
    private val guestOnboarding = GuestOnboardingStorage(store::readStrict, store::writeSlot)
    private val verification = VerificationNeededStorage(store::readSlot, store::updateSlotsAtomically) {
        store.deleteByKeyPrefix(SecureKeystoreStore.GLOBAL_SCOPE, SecureStorageKeyPolicy.legacyVerificationNeededPrefix())
    }

    val resumeRegistry = SystemVpnResumeRegistry(
        readRaw = { store.readStrict(SecureStorageKeyPolicy.systemVpnResume()) },
        writeRaw = { store.writeSlot(SecureStorageKeyPolicy.systemVpnResume(), it); resume.noteDurable(it) },
        renewableUntil = ::renewableUntil,
    )

    /**
     * Under the tunnel mutex: the record of the tunnel a recovery renews, for the commit that stores its new [identity].
     * Written with the proof alone, it named the former one, and a process dead in between restored nothing.
     */
    fun resumeFollowing(target: TunnelTarget, identity: String, network: TunnelNetworkSpec): Map<SecureStorageSlot, String> = try {
        resumeRegistry.snapshot()
            ?.takeIf { it.isResumable && it.profile.protocol == VpnProtocol.OPENVPN && target.matches(it.profile) }
            ?.let { mapOf(SecureStorageKeyPolicy.systemVpnResume() to it.renewed(identity, network).encode()) }.orEmpty()
    } catch (_: Exception) {
        emptyMap() // As before this renewal: the proof writes it.
    }

    // Per account, the last accesses a rotation of this process replaced: a Dart write of one is stale.
    private val retiredAccess = HashMap<String, ArrayDeque<String>>()

    // Account replacement and sign-out also own the tunnel. Only local operations belong here.
    fun operation(call: MethodCall, ticket: Long): BridgeOperation? {
        fun write(action: () -> Unit) = writeOperation { sessionLifecycle.mutate(ticket, action = action) }

        return when (call.method) {
            "storageReadSession" -> storageReadOperation(::readStoredSession)
            "storageReadSessionBinding" -> storageReadOperation(::readStoredSessionBinding)
            "storageReadCurrentDevice" -> storageReadOperation { store.readSlot(SecureStorageKeyPolicy.currentDevice(call.requireAccountId())) }
            "storageWritePendingSession" -> write {
                store.writeSlot(SecureStorageKeyPolicy.pendingSession(), call.requireMap().requiredString(PAYLOAD))
            }
            "storageReadGuestCredential", "storageReadPendingGuestCredential" -> storageReadOperation {
                guestCredentials.readCredential(pending = call.method == "storageReadPendingGuestCredential")
            }
            "storageWriteGuestCredential", "storageWritePendingGuestCredential" -> write {
                guestCredentials.writeCredential(call.requireMap().requiredString("credential"),
                    pending = call.method == "storageWritePendingGuestCredential")
            }
            "storageClearGuestCredentials" -> write { guestCredentials.clear() }
            "storageReadGuestAutoResume" -> storageReadOperation { guestCredentials.readAutoResume() }
            "storageWriteGuestAutoResume" -> writeOperation {
                val enabled = call.requireMap()["enabled"] as? Boolean ?: throw VpnNativeException("invalid_arguments")
                sessionLifecycle.mutate(ticket) { guestCredentials.writeAutoResume(enabled) }
            }
            "storageReadGuestOnboardingCompleted" -> storageReadOperation { guestOnboarding.readCompleted(call.requireAccountId()) }
            "storageWriteGuestOnboardingCompleted" -> write { guestOnboarding.complete(call.requireAccountId()) }
            // Only the possible migration of a former flag needs the session fence.
            "storageReadVerificationNeeded" -> storageReadOperation {
                verification.read(call.requireAccountId()) { move -> sessionLifecycle.mutate(ticket) { move() } }
            }
            "storageWriteVerificationNeeded" -> write {
                val args = call.requireMap()
                val accountId = args.requiredString(ACCOUNT_ID)
                val value = args[VALUE] as? Boolean ?: throw VpnNativeException("invalid_arguments")
                verification.write(accountId, value)
            }
            else -> null
        }
    }

    /** One renewal owner for both callers. Its lazy creation and the tunnel mutex stay with the bridge. */
    abstract class Renewals(private val storage: SessionStorage) {
        protected abstract val owner: SessionRenewal
        protected abstract val channelNeedsPhysicalNetwork: Boolean
        protected abstract suspend fun <T> lockTunnel(block: () -> T): T

        // Flutter acquires the tunnel mutex for each storage access. Native calls hold it already
        // and must use the physical network even when there is a connected tunnel.
        private fun renewalHost(account: String, ticket: Long, underTunnel: (() -> Boolean)? = null) =
            object : SessionRenewalHost {
                override suspend fun <T> locked(block: () -> T): T = if (underTunnel == null) lockTunnel(block) else block()
                override fun checkCurrent() = storage.checkRenewalAccount(ticket, account)
                override fun commit(rotation: SessionRotation) = storage.commitSessionRotation(rotation, ticket)
                override val physical get() = underTunnel != null || channelNeedsPhysicalNetwork
                override fun isCurrent() = underTunnel?.invoke() ?: storage.sessionLifecycle.isCurrent(ticket)
            }

        // At startup Flutter may not know the account yet. A named account must be the active one.
        private fun renewalAccount(call: MethodCall): String? {
            val args = call.arguments as? Map<*, *>
            if (call.arguments != null && args == null) throw VpnNativeException("invalid_arguments")
            val named = args?.get(ACCOUNT_ID)
            val active = sessionRead { storage.store.readStrict(SecureStorageKeyPolicy.activeUser()) }
            if (named != null && (named !is String || named != active)) throw VpnNativeException("invalid_arguments")
            return active
        }

        fun operation(call: MethodCall, ticket: Long): BridgeOperation? = when (call.method) {
            "sessionUpgrade", "sessionEnsureFresh" -> BridgeOperation {
                val fresh = call.method == "sessionEnsureFresh"
                val force = fresh && call.optionalArgument<Boolean>("force") == true
                val refused = if (fresh) call.optionalArgument<String>("refused_access_token") else null
                if (refused != null && (!force || !SessionRenewalContract.isStoredToken(refused))) {
                    throw VpnNativeException("invalid_arguments")
                }
                val account = renewalAccount(call) ?: return@BridgeOperation mapOf(
                    "state" to SessionKind.CLASSIC.wireValue, "payload" to sessionRead { storage.readStoredSession() })
                val host = renewalHost(account, ticket)
                if (fresh) owner.ensureFresh(account, host, force, refused).toMap() else owner.upgrade(account, host).toMap()
            }
            "sessionLogout" -> BridgeOperation {
                // Written before Dart erases the session, without waiting for either mutex.
                val access = call.optionalArgument<String>("access_token")
                val queued = owner.logout(renewalAccount(call), access)
                mapOf("logout" to if (queued) "queued" else "unsent")
            }
            else -> null
        }

        // Under the tunnel mutex, only try the renewal mutex. Recheck the device even after a 401.
        suspend fun sessionForApi(
            account: String, device: String, ticket: Long, current: () -> Boolean, refused: String?,
        ): String? {
            storage.localSession(account, device)
            val host = renewalHost(account, ticket, current)
            val guest = storage.guestCredential(account)
            return try {
                when {
                    guest != null -> owner.guestAccessHoldingTunnel(account, guest, host, refused)
                    refused != null -> owner.accessAfterRefusal(account, host, refused)
                    else -> owner.accessHoldingTunnel(account, host)
                }
            } catch (failure: SessionRenewalException) {
                val unavailable = failure.code == SessionRenewalException.UNAVAILABLE
                throw VpnNativeException(if (unavailable) "network_unavailable" else "openvpn_renewal_required", failure)
            }
        }
    }

    fun localSession(
        accountId: String, deviceId: String, identityMismatch: String = "system_vpn_resume_identity_changed",
    ): String {
        if (store.readStrict(SecureStorageKeyPolicy.activeUser()) != accountId ||
            store.readStrict(SecureStorageKeyPolicy.currentDevice(accountId)) != deviceId) {
            throw VpnNativeException(identityMismatch)
        }
        val payload = store.readStrict(SecureStorageKeyPolicy.accountSession(accountId))
            ?: throw VpnNativeException("system_vpn_resume_session_invalid")
        if (usableSession(accountId, payload) == null) throw VpnNativeException("system_vpn_resume_session_invalid")
        if (sessionLifecycle.termination?.let { !it.complete } == true) throw VpnNativeException("session_ending")
        return payload
    }

    /**
     * A session is usable while its access is valid, or while a converted session or a guest's can
     * still be renewed: the tile, a system restore and a recovery then run on its expired access,
     * and an API call made without Flutter renews it first (sessionForApi).
     */
    fun usableSession(accountId: String, payload: String): SystemVpnResumeSession? =
        validateSystemVpnSessionPayload(payload)
            ?: validateSystemVpnSessionPayload(payload, Instant.now(), renewableUntil(accountId) ?: return null)

    /**
     * The refresh slot's expiry, or without end for a guest: only the server ends its credential.
     * Read only once an access has expired. Null for a classic session.
     */
    private fun renewableUntil(accountId: String): Instant? {
        val refresh = store.readStrict(SecureStorageKeyPolicy.accountSessionRefresh(accountId))
            ?: return Instant.MAX.takeIf { guestCredential(accountId) != null }
        return RefreshGrant.decode(refresh)?.expiresAt
    }

    /**
     * What opens this account's session again without Flutter: a guest's credential, until it signs
     * out, signs in or creates its account, each of which ends the automatic resume first. Null for
     * an account, whose own grant renews it.
     */
    private fun guestCredential(accountId: String): String? =
        if (store.readStrict(SecureStorageKeyPolicy.accountSessionRefresh(accountId)) != null || !guestCredentials.readAutoResume()) null
        else guestCredentials.readCredential()

    fun sessionRenewalSlots(accountId: String) = SessionRenewalSlots(
        SecureStorageKeyPolicy.accountSession(accountId),
        SecureStorageKeyPolicy.accountSessionRefresh(accountId),
        SecureStorageKeyPolicy.accountSessionRenewalPending(accountId),
    )

    fun requireAccountSession(ticket: Long, accountId: String) {
        sessionLifecycle.check(ticket)
        if (store.readSlot(SecureStorageKeyPolicy.activeUser()) != accountId ||
            store.readSlot(SecureStorageKeyPolicy.accountSession(accountId)) == null) {
            throw VpnNativeException("session_operation_cancelled")
        }
    }

    /** The account this renewal belongs to is still the active one, in the same session. */
    private fun checkRenewalAccount(ticket: Long, accountId: String) {
        sessionLifecycle.check(ticket)
        if (store.readStrict(SecureStorageKeyPolicy.activeUser()) != accountId) throw VpnNativeException("session_operation_cancelled")
    }

    /**
     * Under the tunnel mutex: the rotated pair (the access alone for a guest), the removal of its
     * pending request and the system resume record moved to the new access, in one durable commit (as
     * storageReplaceGuestSession).
     * A rotation keeps the server session: a record naming the previous access follows it whatever
     * its status, and no other record is touched.
     */
    private fun commitSessionRotation(rotation: SessionRotation, ticket: Long) = sessionLifecycle.mutate(ticket) {
        var resumeIncluded = false
        try {
            resumeRegistry.moveSession(rotation.previousAccess, rotation.access) { encodedResume ->
                val values = mutableMapOf(rotation.slots.access to rotation.access)
                rotation.refresh?.let { values[rotation.slots.refresh] = it }
                if (encodedResume != null) {
                    resumeIncluded = true
                    values[SecureStorageKeyPolicy.systemVpnResume()] = encodedResume
                }
                store.updateSlotsAtomically(values, setOf(rotation.slots.pending))
                if (encodedResume != null) resume.noteDurable(encodedResume)
            }
        } catch (error: Exception) {
            if (resumeIncluded) resume.writeFailed(error)
            throw error
        }
        synchronized(retiredAccess) {
            val retired = retiredAccess.getOrPut(rotation.accountId) { ArrayDeque() }
            retired.addLast(rotation.previousAccess)
            while (retired.size > RETIRED_ACCESS_KEPT) retired.removeFirst()
        }
        Unit
    }

    fun readStoredSession(): String? {
        val activeUserId = store.readSlot(SecureStorageKeyPolicy.activeUser())
        return if (activeUserId == null) {
            // No account session, no "address to confirm" flag to keep: its former slots name accounts.
            verification.deleteFormerSlots()
            store.readSlot(SecureStorageKeyPolicy.pendingSession())
        } else {
            store.readSlot(SecureStorageKeyPolicy.accountSession(activeUserId))
        }
    }

    /**
     * Which slot holds the stored session: "account" (active user), "pending"
     * (a registered admission never restored) or null. Strict: a failed read
     * is reported and nothing is erased (C4-03).
     */
    fun readStoredSessionBinding(): String? = when {
        store.readStrict(SecureStorageKeyPolicy.activeUser()) != null -> "account"
        store.readStrict(SecureStorageKeyPolicy.pendingSession()) != null -> "pending"
        else -> null
    }

    /**
     * Under the tunnel mutex, compare before stopping another account's tunnel.
     * Even when the stored pair is kept, activation still checks the ticket and
     * reopens the session. Preparation may take other locks, so [SessionLifecycle]
     * runs it before taking its commit lock and checks the ticket again afterwards.
     */
    suspend fun activateAccount(
        ticket: Long,
        accountId: String,
        payload: String,
        stopOtherTunnel: suspend () -> Unit,
        onReplacement: (previousAccount: String?) -> Unit,
    ) {
        val keep = keepStoredAccess(accountId, payload)
        stopOtherTunnel()
        sessionLifecycle.activate(ticket, prepare = {
            if (!keep) prepareStoredAccountSession(accountId, payload, onReplacement)
        }) {
            if (!keep) writeStoredAccountSession(accountId, payload)
        }
    }

    private fun prepareStoredAccountSession(accountId: String, payload: String, onReplacement: (String?) -> Unit) {
        val previous = store.readStrict(SecureStorageKeyPolicy.activeUser())
        if (previous != accountId || store.readStrict(SecureStorageKeyPolicy.accountSession(accountId)) != payload) {
            onReplacement(previous)
        }
    }

    // Keep these commits separate and ordered. A failed disk write can still publish
    // values in memory. An unconfirmed session must not also select its account.
    private fun writeStoredAccountSession(accountId: String, payload: String) {
        val sessionSlot = SecureStorageKeyPolicy.accountSession(accountId)
        val renewalState = setOf(SecureStorageKeyPolicy.accountSessionRefresh(accountId),
            SecureStorageKeyPolicy.accountSessionRenewalPending(accountId))
        if (store.readStrict(sessionSlot) != payload && renewalState.any { store.readStrict(it) != null }) {
            // Another session (a new login): the renewal grant and a pending request belong to the
            // one it replaces, and leave in the commit that stores the new access.
            store.updateSlotsAtomically(mapOf(sessionSlot to payload), renewalState)
        } else {
            store.writeSlot(sessionSlot, payload)
        }
        store.writeSlot(SecureStorageKeyPolicy.activeUser(), accountId)
        store.deleteSlot(SecureStorageKeyPolicy.pendingSession())
    }

    /**
     * A native rotation wins over a stale Dart write. Reject retired tokens even when the new access
     * expires earlier (an upgrade) or there is no renewal grant (a guest). Only a handshake's fast
     * path may skip an identical classic session, and only if no pending admission needs erasing.
     */
    private fun keepStoredAccess(accountId: String, payload: String, duringHandshake: Boolean = false): Boolean {
        if (store.readStrict(SecureStorageKeyPolicy.activeUser()) != accountId) return false
        val stored = store.readStrict(SecureStorageKeyPolicy.accountSession(accountId)) ?: return false
        val retired = stored != payload && synchronized(retiredAccess) { retiredAccess[accountId]?.contains(payload) == true }
        if (store.readStrict(SecureStorageKeyPolicy.accountSessionRefresh(accountId)) == null) {
            return retired || (duringHandshake && stored == payload &&
                store.readStrict(SecureStorageKeyPolicy.pendingSession()) == null)
        }
        if (stored == payload || retired) return true
        val incoming = validateSystemVpnSessionPayload(payload, Instant.MIN)?.expiresAt ?: return false
        val current = validateSystemVpnSessionPayload(stored, Instant.MIN)?.expiresAt ?: return false
        return incoming.isBefore(current)
    }

    /** Retry under the tunnel mutex on any doubt. A concurrent logout closes the fast path. */
    fun accountSessionUnchanged(args: Map<String, Any?>, ticket: Long): Boolean = try {
        sessionLifecycle.isCurrent(ticket) &&
            keepStoredAccess(args.requiredString(ACCOUNT_ID), args.requiredString(PAYLOAD), duringHandshake = true) &&
            sessionLifecycle.isCurrent(ticket)
    } catch (_: Exception) {
        false
    }

    /** A matching profile with a missing identity is distinct from no proven tunnel. */
    class GuestTunnel(val profile: QuickTileProfile, val identity: String?)

    /**
     * Under the tunnel mutex, check the active account before inspecting the new payload.
     * Read the tunnel proof only for a replacement. A stale access changes nothing.
     */
    fun replaceStoredGuestSession(
        ticket: Long,
        accountId: String,
        readPayload: () -> String,
        tunnel: () -> GuestTunnel?,
    ) {
        requireAccountSession(ticket, accountId)
        val sessionSlot = SecureStorageKeyPolicy.accountSession(accountId)
        val previousPayload = store.readStrict(sessionSlot)
            ?: throw VpnNativeException("system_vpn_resume_session_invalid")
        val payload = readPayload()
        // Flutter just verified the guest and its account with /me. The wall clock
        // only decides whether the new access can also carry a system resume.
        if (validateSystemVpnSessionPayload(payload, Instant.MIN) == null) {
            throw VpnNativeException("system_vpn_resume_session_invalid")
        }
        // A guest never holds a renewal grant; were one stored, its pair is kept as for any Dart write.
        if (keepStoredAccess(accountId, payload)) return
        val proof = tunnel()
        try {
            sessionLifecycle.mutate(ticket) {
                fun commit(encodedResume: String) {
                    // A guest never holds a renewal grant; none may outlive the session it belonged to.
                    store.updateSlotsAtomically(
                        mapOf(sessionSlot to payload, SecureStorageKeyPolicy.systemVpnResume() to encodedResume),
                        setOf(SecureStorageKeyPolicy.pendingSession(), SecureStorageKeyPolicy.accountSessionRefresh(accountId),
                            SecureStorageKeyPolicy.accountSessionRenewalPending(accountId)),
                    )
                    resume.noteDurable(encodedResume)
                }
                // No tunnel proves another profile than the record's: a restore between two attempts, a
                // recovery or the next system start may still bring that one back. Its record only
                // follows the access, as in commitSessionRotation, and what is shown of it stays.
                if (proof == null &&
                    resumeRegistry.moveSession(previousPayload, payload) { moved -> moved?.let(::commit) }) return@mutate
                val ready = resumeRegistry.renewSession(previousPayload, payload, proof?.profile, proof?.identity, ::commit)
                resume.stored(ready)
            }
        } catch (error: Exception) {
            resume.writeFailed(error)
            throw error
        }
    }

    // Joining and answering must be ordered together. Never take this lock across the purge:
    // a slow Keystore cannot hold up the main thread receiving another sign-out.
    private val endLock = Any()
    private var ending: CompletableDeferred<SessionTermination>? = null

    fun endSession(cause: SessionEndCause, onReceipt: () -> Unit, start: () -> Unit): Deferred<SessionTermination> =
        synchronized(endLock) {
            sessionLifecycle.beginEnd(cause)
            onReceipt()
            ending ?: CompletableDeferred<SessionTermination>().also {
                ending = it
                // If scheduling failed, the caller still gets an incomplete end it can retry.
                try { start() } catch (_: Exception) { settleEnd() }
            }
        }

    private fun erase(revoke: Boolean) = sessionLifecycle.purge {
        store.clearSessionMaterial(disableGuestAutoResume = revoke)
    }

    /** The caller holds the tunnel mutex. Erase even if the stop fails. */
    suspend fun stopAndErase(stop: suspend () -> Boolean): SessionTermination {
        var revoked = false
        val result = endSessionAttempt(stop) {
            revoked = sessionLifecycle.termination?.revokeGuestRecovery == true
            erase(revoked)
            resume.noteDurable(null) // The record is gone even if its tombstone failed.
        }
        return result.copy(revokeGuestRecovery = revoked)
    }

    fun settleEnd(
        result: SessionTermination = SessionTermination(stopError = "native_operation_failed"),
        publish: (SessionTermination) -> Unit = {},
    ) {
        fun answer(end: SessionTermination) {
            val settled = sessionLifecycle.finish(end)
            runCatching { publish(settled) } // C2-02: a failed notice must never strand a caller.
            val done = checkNotNull(ending)
            ending = null
            done.complete(settled)
        }
        synchronized(endLock) {
            // A voluntary request may have joined after the first erase (P1).
            if (!result.sessionCleared || result.revokeGuestRecovery || sessionLifecycle.termination?.revokeGuestRecovery != true) {
                return answer(result)
            }
        }
        val revoked = try {
            erase(true)
            result
        } catch (error: Exception) {
            result.copy(sessionCleared = false,
                storageError = (error as? SecureStorageException)?.code ?: "secure_storage_write_failed")
        }
        synchronized(endLock) { answer(revoked) }
    }

    private companion object {
        const val RETIRED_ACCESS_KEPT = 4
    }
}
