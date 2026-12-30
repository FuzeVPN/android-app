part of 'app_controller.dart';

bool _isUnauthorized(ApiFailure error) =>
    error.code == 'unauthorized' || error.statusCode == 401;

/// Access renewal, including retries shared by concurrent requests.
extension _SessionRenewal on VpnAppController {
  /// Only a guest may hand the failing operation to a new session. Success
  /// retires the caller. A temporary refusal or a second 401 keeps the tunnel
  /// and stops the caller without looping.
  Future<bool> _handleSessionFailure(
    ApiFailure error,
    SessionOperation operation, {
    Object? owner,
    bool allowGuestRenewal = true,
  }) async {
    operation.check();
    if (!_isUnauthorized(error)) return false;
    if (profile?.isGuest == true) {
      final recovery = allowGuestRenewal
          ? await _renewGuestSession(owner: owner)
          : _GuestRecovery.busy;
      if (recovery == _GuestRecovery.admitted) return true;
      operation.check();
      if (_retryGuestLater(recovery)) {
        _noticeGuestUnavailable();
        notifyListeners();
        throw const SessionOperationCancelled();
      }
    }
    await _terminateSession(cause: SessionEndCause.expired);
    return false;
  }

  // Both billing and normal requests retain the session on a temporary
  // failure. A pending admission has already retired the operation.
  bool _retryGuestLater(_GuestRecovery recovery) => switch (recovery) {
    _GuestRecovery.deferred || _GuestRecovery.busy => true,
    _GuestRecovery.admitted ||
    _GuestRecovery.pending ||
    _GuestRecovery.refused ||
    _GuestRecovery.denied => false,
  };

  bool _canAdoptRenewal(SessionIdentity identity) =>
      !_disposed &&
      sessionTermination == null &&
      identical(_identityOf(_session), identity);

  /// Use the same ownership check before sending and before adoption.
  Future<AccessFreshness> _refreshAccess(
    SessionIdentity identity, {
    bool upgrade = false,
    String? refusedAccess,
  }) => _sessionRenewals.refresh(
    identity,
    upgrade: upgrade,
    refusedAccess: refusedAccess,
    userId: profile?.userId,
    current: () => _canAdoptRenewal(identity),
    adopt: _adoptRenewal,
  );

  /// Keep the identity so work in flight can use the new token.
  void _adoptRenewal(SessionIdentity identity, SessionRenewal renewal) {
    final current = _session;
    if (current == null || !_canAdoptRenewal(identity)) return;
    final AuthSession next = renewal.session;
    if (next.accessToken == current.accessToken &&
        next.expiresAt == current.expiresAt) {
      return;
    }
    _sessionRenewals.carryIdentity(identity, next);
    if (identical(_registeredSession, current)) _registeredSession = next;
    _session = next;
    // Billing (syncAccount) and diagnostics (setSession) take it from here.
    notifyListeners();
  }

  /// Converts a personal session once it is established (sign-in,
  /// registration, Google admission, restoration). No rotation interrupts an
  /// interactive security flow: behind a pending Google intent (and its
  /// Turnstile challenge) it waits for the intent to end (_googleChanged).
  void _scheduleSessionUpgrade() {
    final SessionIdentity? identity = _identityOf(_session);
    if (_disposed ||
        identity == null ||
        !_personalSession ||
        sessionTermination != null ||
        _renewalStore == null ||
        _googleAuth.hasPendingIntent ||
        !identity.beginUpgrade()) {
      return;
    }
    unawaited(() async {
      try {
        // A refused conversion means its access is refused: an expiry.
        if (await _refreshAccess(identity, upgrade: true) ==
                AccessFreshness.refused &&
            identical(_identityOf(_session), identity)) {
          await _terminateSession(cause: SessionEndCause.expired);
        }
      } finally {
        identity.finishUpgrade();
      }
    }());
  }

  /// Back in the foreground: a conversion still owed is asked again, and a
  /// renewable session takes its current access, renewed first when it
  /// expires soon (or by a background renewal meanwhile).
  Future<void> _refreshPersonalSessionOnResume() async {
    final SessionIdentity? identity = _identityOf(_session);
    if (identity == null) return;
    if (identity.renewal != AccessRenewal.renewable) {
      _scheduleSessionUpgrade();
      return;
    }
    if (await _refreshAccess(identity) == AccessFreshness.refused &&
        identical(_identityOf(_session), identity)) {
      await _terminateSession(cause: SessionEndCause.expired);
    }
  }

  /// A session that native code renews, or has not described yet, and whose
  /// access expires within five minutes: an authenticated operation renews it
  /// first ([_renewAccessForOperation]).
  /// A rotation not needed yet waits for an interactive security flow.
  bool get _accessDueForRenewal {
    final AuthSession? session = _session;
    if (session == null ||
        !_personalSession ||
        !_mayOutliveItsAccess(_identityOf(session)!) ||
        !VpnAppController._accessExpiring(session)) {
      return false;
    }
    return !session.expiresAt.isAfter(DateTime.now()) ||
        !_googleAuth.hasPendingIntent;
  }

  /// False when the session changed or native code refused it (expiry).
  /// After a temporary failure the operation starts
  /// anyway: the server's dates, not the device clock, judge its access.
  Future<bool> _renewAccessForOperation() async {
    final SessionIdentity identity = _identityOf(_session)!;
    final outcome = await _refreshAccess(identity);
    if (_disposed || !identical(_identityOf(_session), identity)) return false;
    if (outcome != AccessFreshness.refused) return true;
    await _terminateSession(cause: SessionEndCause.expired);
    return false;
  }

  /// Before restoring [expired], native code may renew its access: a
  /// renewable session outlives it. A temporary failure keeps the session
  /// pending, with a notice; any other outcome settles it as at startup.
  Future<bool> _renewExpiredAccess(
    AuthSession expired,
    SessionOperation operation,
    Object owner,
  ) async {
    final SessionIdentity identity = _identityOf(expired)!;
    final outcome = _mayOutliveItsAccess(identity)
        ? await _refreshAccess(identity)
        : AccessFreshness.unsupported;
    operation.check();
    final AuthSession? current = _session;
    if (current == null || !identical(_identityOf(current), identity)) {
      throw const SessionOperationCancelled();
    }
    if (outcome == AccessFreshness.fresh && _sessionLive(current)) return true;
    if (outcome.isTemporary) {
      _noticeRenewalUnavailable(outcome);
      await _findTunnelWithoutRenewal(outcome);
      operation.check();
      return false;
    }
    if (identical(current, _registeredSession)) {
      await _terminateSession(cause: SessionEndCause.expired);
      return false;
    }
    // Its guest, if any, reenters the restoration this renewal belongs to.
    _restoration.release(owner);
    _endOfflineStart();
    await _settleExpiredSession(current, operation);
    return false;
  }

  /// Retry a 401 only with a different token. A temporary renewal failure
  /// leaves the session in place and surfaces as a network or storage error.
  /// Check cancellation before both sends because renewal can take time.
  Future<T> _authorized<T>(
    Future<T> Function(String token) request, {
    required void Function() check,
  }) async {
    final AuthSession? session = _session;
    if (session == null) throw const SessionOperationCancelled();
    try {
      check();
      return await request(session.accessToken);
    } on ApiFailure catch (error) {
      if (!_isUnauthorized(error)) rethrow;
      final String? renewed = await _accessAfterUnauthorized(session);
      if (renewed == null) rethrow;
      check();
      return request(renewed);
    }
  }

  Future<String?> _accessAfterUnauthorized(AuthSession used) async {
    final SessionIdentity identity = _identityOf(used)!;
    final AuthSession? current = _session;
    if (_disposed ||
        current == null ||
        !identical(_identityOf(current), identity)) {
      return null;
    }
    // A guest may already have renewed ahead of expiry. Never force it here.
    final refused = used.accessToken;
    if (profile?.isGuest == true) {
      return current.accessToken == refused ? null : current.accessToken;
    }
    if (_renewalStore == null ||
        (profile != null && !_personalSession) ||
        (identity.upgradeSettled &&
            identity.renewal != AccessRenewal.renewable)) {
      return null;
    }
    if (current.accessToken != refused) return current.accessToken;
    final outcome = await _sessionRenewals.afterUnauthorized(
      identity,
      refused,
      () => _replaceRefusedAccess(identity, refused),
    );
    if (outcome.isTemporary) throw _renewalFailure(outcome);
    if (outcome != AccessFreshness.fresh || !_renewalOwner(identity)) {
      return null;
    }
    final renewed = _session?.accessToken;
    return renewed == refused ? null : renewed;
  }

  /// Asks native code for another access than the [refused] one.
  Future<AccessFreshness> _replaceRefusedAccess(
    SessionIdentity identity,
    String refused,
  ) async {
    if (profile != null && identity.renewal != AccessRenewal.renewable) {
      // A conversion still owed (perhaps lost on its way back) is resumed:
      // the access it replaces is refused once the server has converted it.
      final AccessFreshness converted = await _refreshAccess(
        identity,
        upgrade: true,
      );
      // A session converted before this process has nothing to convert: native
      // code gives back the access it stores, here the refused one.
      if (converted != AccessFreshness.fresh ||
          identity.renewal != AccessRenewal.renewable ||
          _session?.accessToken != refused) {
        return converted;
      }
    }
    return _refreshAccess(identity, refusedAccess: refused);
  }

  bool _renewalOwner(SessionIdentity identity) =>
      _renewalStore != null && identical(_identityOf(_session), identity);

  /// Diagnostics send with the session's access: one that expires soon is
  /// renewed first. Nothing else changes (no notice, no end of session).
  Future<void> _freshAccessForDiagnostics() async {
    if (_accessDueForRenewal) await _refreshAccess(_identityOf(_session)!);
  }

  /// Billing may repeat a read or a verification within the same lineage.
  Future<T> _billingRequest<T>(
    String token,
    Future<T> Function(String token) request,
  ) {
    final SessionOperation operation = _sessionOperation;
    return _sendBillingRequest(
      token,
      (access) => _resendPassingRefusal(
        () => request(access),
        check: () {
          if (!_sameSession(operation)) throw const SessionOperationCancelled();
        },
        harmless: true,
      ),
    );
  }

  Future<T> _sendBillingRequest<T>(
    String token,
    Future<T> Function(String token) request,
  ) async {
    final AuthSession? session = _session;
    if (session == null || session.accessToken != token) return request(token);
    if (profile?.isGuest == true) return _guestBillingRequest(request, token);
    if (!_personalSession) return request(token);
    final SessionIdentity identity = _identityOf(session)!;
    final SessionOperation operation = _sessionOperation;
    if (_accessDueForRenewal) await _refreshAccess(identity);
    if (!identical(_identityOf(_session), identity)) return request(token);
    return _authorized(request, check: operation.check);
  }

  /// Guest renewal restarts billing in a new scope. The refused request
  /// must not be sent twice. Propagate the actual renewal failure if known.
  Future<T> _guestBillingRequest<T>(
    Future<T> Function(String token) request,
    String token,
  ) async {
    const ApiFailure unavailable = ApiException(
      statusCode: 503,
      errorCode: 'server_error',
    );
    final SessionOperation operation = _sessionOperation;
    try {
      final T answer = await request(token);
      if (operation.isCurrent) {
        _sessionRenewals.finishGuestBillingRequest<T>(operation.lineage);
      }
      return answer;
    } on ApiFailure catch (error) {
      if (!_isUnauthorized(error)) rethrow;
      operation.check();
      final AuthSession? current = _session;
      if (current != null && current.accessToken != token) {
        // Sent while the token that replaces this one was being stored: that
        // new token has been refused nothing yet.
        return _sendBillingRequest(current.accessToken, request);
      }
      final bool joined = _guestRenewal != null;
      if (!_sessionRenewals.beginGuestBillingRenewal<T>(
        operation.lineage,
        joining: joined,
      )) {
        throw unavailable;
      }
      final Object? action = _guestActionOwner;
      final Object? owner = action is _GuestPurchaseAction ? action : null;
      final bool restoring = _billing.isRestoring;
      // Each request remembers the attempt it joined. A separate resume or
      // later renewal cannot replace its error while billing is waiting.
      _GuestRenewal? attempt;
      Future<_GuestRecovery> renew() {
        final task = _renewGuestSession(owner: owner);
        attempt = _guestRenewal;
        return task;
      }

      _GuestRecovery recovery = await renew();
      if (joined && recovery == _GuestRecovery.busy) {
        // Asked by another request, which could not act for this purchase or
        // restoration.
        operation.check();
        recovery = await renew();
      }
      if (recovery == _GuestRecovery.admitted) {
        // Restoration continues in the new session. A purchase must be
        // requested again by the user.
        if (owner != null &&
            !restoring &&
            identical(owner, _guestActionOwner)) {
          _guestMessages.message = 'guest.serviceUnavailable';
        }
        throw const SessionOperationCancelled();
      }
      _sessionRenewals.finishGuestBillingRequest<T>(operation.lineage);
      operation.check();
      if (_retryGuestLater(recovery)) {
        throw attempt?.failure ?? unavailable;
      }
      await _terminateSession(cause: SessionEndCause.expired);
      rethrow;
    }
  }

  /// The access could not be renewed for now ([outcome]): the session stays,
  /// and the user is asked to try again.
  void _noticeRenewalUnavailable(AccessFreshness outcome) {
    // A start tried meanwhile has just said why it failed.
    if (connectionFailure == null) {
      _setApiFailureNotice(_renewalFailure(outcome));
    }
  }

  static ApiNetworkException _renewalFailure(AccessFreshness outcome) =>
      outcome.storageCode == null
      ? const ApiNetworkException()
      : _RenewalStorageFailure(outcome.storageCode!);

  /// Names the storage of this phone when it, and not the network, kept an
  /// access from being renewed. False for any other [failure].
  bool _noticeRenewalStorage(ApiFailure failure) {
    if (failure is! _RenewalStorageFailure) return false;
    notice = _nativeNotice(failure.storageCode);
    return true;
  }
}

/// Billing requests of a store that renews sessions: each one goes through
/// [_send], which renews the current session's access when needed.
class _RenewingBillingApi implements BillingApiRepository {
  const _RenewingBillingApi(this._inner, this._send);

  final BillingApiRepository _inner;
  final Future<T> Function<T>(
    String token,
    Future<T> Function(String token) request,
  )
  _send;

  @override
  Future<BillingSubscription> getSubscription(String token) =>
      _send(token, _inner.getSubscription);

  @override
  Future<BillingPurchaseContext> getPurchaseContext(String token) =>
      _send(token, _inner.getPurchaseContext);

  @override
  Future<BillingVerification> verifyPurchase({
    required String token,
    required String purchaseToken,
  }) => _send(
    token,
    (access) =>
        _inner.verifyPurchase(token: access, purchaseToken: purchaseToken),
  );
}

/// A request without an access to send it with: the storage of this phone kept
/// native code from renewing it. Handled like a request the network left
/// unanswered (the session stays, a saved profile may still start), except
/// for its message.
class _RenewalStorageFailure extends ApiNetworkException {
  const _RenewalStorageFailure(this.storageCode);

  final String storageCode;
}
