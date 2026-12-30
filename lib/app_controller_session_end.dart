part of 'app_controller.dart';

/// Each local end has its own identity, retained after completion. A retry
/// inherits the intent, while late replies and catalogue errors see a new end.
final class _SessionEnding {
  _SessionEnding() : expired = false;

  _SessionEnding.start(_SessionEnding previous, SessionEndCause? request)
    : _cause = request ?? previous._cause,
      expired = previous.expired || request == SessionEndCause.expired,
      _done = Completer<void>();

  // Expiry survives a joining logout. An abandoned admission keeps guest
  // recovery like an expiry, but does not show the expiry notice.
  SessionEndCause? _cause;
  bool expired;
  final _sent = <SessionEndCause>{};
  Completer<void>? _done;

  bool get voluntary => _cause == SessionEndCause.voluntary;
  bool get abandoned => _cause == SessionEndCause.abandoned;
  Future<void>? get task => _done?.future;

  void join(SessionEndCause? request) {
    if (request == null) return; // A retry adds no intent.
    expired |= request == SessionEndCause.expired;
    if (!voluntary && request != SessionEndCause.abandoned) _cause = request;
  }

  void finish() {
    final done = _done!;
    _done = null;
    done.complete();
  }

  List<SessionEndCause> get _requiredEndCauses => [
    if (expired) SessionEndCause.expired,
    if (voluntary) SessionEndCause.voluntary,
    if (!expired && !voluntary) SessionEndCause.abandoned,
  ];

  // A retry after a storage refusal resends all causes. Joining a clear
  // already sent to native code adds only causes it has not received.
  List<SessionEndCause> submit({bool joining = false}) {
    if (joining && _sent.isEmpty) return const [];
    final causes = _requiredEndCauses;
    if (joining) causes.removeWhere(_sent.contains);
    _sent.addAll(causes);
    return causes;
  }
}

/// Session termination and cleanup shared by logout, expiry and failed admission.
extension _SessionEnd on VpnAppController {
  Future<void> _signOut({Object? authenticationOwner}) async {
    // Local logout cannot depend on provider availability. Invalidate pending
    // Google admission immediately; private recovery tickets remain if offline.
    final googleCancellation = _googleAuth.hasPendingIntent
        ? _googleAuth.cancel()
        : Future<bool>.value(true);
    final access = token ?? _restoration.held?.accessToken;
    final nativeLogout = _beginNativeLogout();
    final Future<void> ending = _terminateSession(
      authenticationOwner: authenticationOwner,
    );
    googleCancellation.ignore();
    unawaited(_googleAuth.clearCredentialState());
    if (access != null || nativeLogout != null) {
      unawaited(_logoutRemotely(access, nativeLogout: nativeLogout));
    }
    await ending;
    await googleCancellation;
  }

  /// Native logout persists the refresh token (or the access for classic
  /// sessions) before clearing. If storage was unreadable here, native code
  /// looks up the active session itself. Delivery continues after a restart.
  Future<bool>? _beginNativeLogout() {
    final session = _session ?? _restoration.held;
    if (session == null && !_restoration.unreadable) return null;
    return _sessionRenewals.beginLogout(
      userId: profile?.userId,
      accessToken: session?.accessToken,
    );
  }

  /// Ends on the server a session it opened and this app never took: refused
  /// by storage, or left by the user meanwhile. Nobody else holds its token.
  void _logoutUnlessAdopted(AuthSession? received) {
    if (received != null && !_identityOf(received)!.adopted) {
      unawaited(_logoutRemotely(received.accessToken));
    }
  }

  Future<void> _logoutRemotely(
    String? oldToken, {
    Future<bool>? nativeLogout,
  }) async {
    try {
      // Written durably by native code, which sends it until answered.
      if (nativeLogout != null && await nativeLogout) return;
    } catch (_) {
      // Without that answer the access-token logout below still applies.
    }
    if (oldToken == null) return;
    for (var sent = 0; ; sent++) {
      try {
        return await _resendPassingRefusal(
          () => _api.logout(oldToken).timeout(const Duration(seconds: 20)),
          check: () {
            if (_disposed) throw const SessionOperationCancelled();
          },
          harmless: true,
        );
      } on ApiNetworkException {
        // Nobody asks for it later: the session would stay open to its end.
        if (sent == VpnAppController._resendPauses.length || _disposed) return;
        await _migrationDelay(VpnAppController._resendPauses[sent]);
      } catch (_) {
        // Remote logout must never restore or modify a locally ended session.
        return;
      }
    }
  }

  /// Ends the session for one of three causes. A voluntary end (the default)
  /// revokes automatic guest recovery. An expiry keeps it and shows the expiry
  /// notice. An abandoned automatic admission only erases what it may have
  /// committed: recovery, its message and any Retry-After delay are kept.
  /// Concurrent requests merge their causes. A retry supplies no new cause.
  Future<void> _terminateSession({
    SessionEndCause? cause = SessionEndCause.voluntary,
    Object? authenticationOwner,
  }) {
    if (authenticationOwner == null ||
        !_ownsAuthentication(authenticationOwner)) {
      _authenticationOwner = null;
    }
    final running = _ending.task;
    if (running != null) {
      if (cause == SessionEndCause.voluntary) _forgetGuestRecovery();
      _ending.join(cause);
      _joinNativeEnd();
      return running;
    }
    final ending = _SessionEnding.start(_ending, cause);
    // A voluntary end revokes recovery itself, with the session purge.
    if (ending.voluntary) _guestRecovery.allowResume();
    _clockAheadSession = null;
    // A renewal still waiting on a native write cannot own the next scope; the
    // native end fences its late write (C1-02).
    _guestRecovery.invalidateRenewal();
    _ending = ending;
    _sessionOperation.invalidate();
    _invalidateGuestResume();
    _guestActions.invalidate();
    // Neither a stalled profile read nor a submitted renewal write may hold
    // the next admission after this session's bounded shutdown.
    _guestAccount = GuestAccount();
    _claimedIdentity = null;
    if (!ending.abandoned) _forgetGuestRecovery();
    _restoration.settled();
    _registeredSession = null;
    _endOfflineStart();
    _cancelLocationChange();
    _locationChangeOperation = null;
    _invalidateListRefreshes();
    _work.retireIdentity(endSession: true);
    _releaseConnectionWork();
    _completedRevocations.clear();
    _forgetRevocation();
    _amneziaRenewalLineage = null;
    _amneziaRetry = null;
    _session = null;
    _restoration.cancel();
    _pendingVerificationNeeded = null;
    profile = null;
    currentDeviceId = null;
    _resetMigration();
    _cancelProfilePreparation();
    _inventory = DeviceInventory();
    _removedAmneziaAt.clear();
    deviceList = const DeviceList(limit: 2, devices: <VpnDevice>[]);
    mayNeedEmailVerification = false;
    isInitializing = false;
    isLoadingDevices = false;
    _monitor.stopSampling();
    tunnelState = VpnRuntimeState(
      phase: VpnRuntimePhase.disconnecting,
      protocol: tunnelState.protocol,
      messageCode: 'session_ending',
    );
    notice = null;
    sessionTermination = SessionTerminationResult(
      tunnelStopped: false,
      sessionCleared: false,
      inProgress: true,
      sessionExpired: ending.expired,
    );
    notifyListeners();
    final task = ending.task!;
    unawaited(_finishSessionTermination(ending));
    return task;
  }

  Future<void> _finishSessionTermination(_SessionEnding ending) async {
    try {
      // Drain submitted writes, but never wait for pending API requests. A
      // stuck write cannot hold the end: native storage fences it by itself,
      // and later writes start a new queue instead of waiting behind it.
      try {
        await _sessionWrites.timeout(VpnAppController._sessionWriteDrainLimit);
      } on TimeoutException {
        _sessionWrites = Future<void>.value();
      }
      final clearing = _clearNativeSession(ending);
      final SessionTerminationResult result;
      try {
        result = await clearing.timeout(VpnAppController._sessionClearLimit);
      } on TimeoutException {
        if (_disposed) return;
        // Unconfirmed, not in progress: the cleanup page offers a retry, and a
        // late native answer still completes this end if nothing replaced it.
        sessionTermination = const SessionTerminationResult(
          tunnelStopped: false,
          sessionCleared: false,
          stopError: 'session_termination_unconfirmed',
        );
        unawaited(
          clearing.then<void>((late) {
            if (!_disposed &&
                identical(_ending, ending) &&
                ending.task == null &&
                sessionTermination != null) {
              _applySessionTermination(late);
              notifyListeners();
            }
          }, onError: (Object _) {}),
        );
        return;
      }
      if (_disposed) return;
      _applySessionTermination(result);
    } catch (_) {
      if (!_disposed) {
        sessionTermination = const SessionTerminationResult(
          tunnelStopped: false,
          sessionCleared: false,
          stopError: 'session_termination_unconfirmed',
          storageError: 'secure_storage_write_failed',
        );
      }
    } finally {
      ending.finish();
      if (!_disposed) notifyListeners();
    }
  }

  /// Sends every cause of this end at once: native storage merges requests
  /// that join one end. A store without causes gets the legacy flag once.
  Future<SessionTerminationResult> _clearNativeSession(
    _SessionEnding ending,
  ) async {
    // Never before native code has answered a logout: it reads and writes
    // down the refresh token that this end erases. It waits for neither the
    // server nor the tunnel mutex. A late answer still completes the end.
    final logout = _sessionRenewals.waitForLogout();
    if (logout != null) await logout;
    // A retry may have taken over during the logout write. Check before
    // the first clear as well as after each temporary storage refusal.
    if (!identical(ending, _ending)) throw const SessionOperationCancelled();
    return _storedInSteps(
      _sendSessionEnd,
      refusal: (answer) => answer.sessionCleared ? null : answer.storageError,
      check: () {
        if (_disposed || !identical(ending, _ending)) {
          throw const SessionOperationCancelled();
        }
      },
    );
  }

  Future<SessionTerminationResult> _sendSessionEnd() async {
    final SecureSessionStore store = _sessionStore;
    final causes = _ending.submit();
    if (store is! SessionEndCauseStore) {
      return store.clearSession(expired: _ending.expired || _ending.abandoned);
    }
    final clear = (store as SessionEndCauseStore).clearSessionFor;
    final results = await Future.wait([
      for (final cause in causes) clear(cause),
    ]);
    return results.last;
  }

  /// A cause added once the end was sent joins the same native end.
  void _joinNativeEnd() {
    final SecureSessionStore store = _sessionStore;
    if (store is! SessionEndCauseStore) return;
    for (final cause in _ending.submit(joining: true)) {
      (store as SessionEndCauseStore).clearSessionFor(cause).ignore();
    }
  }

  void _forgetGuestRecovery() {
    _guestMessages.clear();
    _guestRecovery.forget();
  }

  void _applySessionTermination(SessionTerminationResult result) {
    sessionTermination = result.isComplete ? null : result;
    tunnelState = VpnRuntimeState(
      phase: result.tunnelStopped
          ? VpnRuntimePhase.idle
          : VpnRuntimePhase.error,
      protocol: result.tunnelStopped ? null : tunnelState.protocol,
      messageCode: result.stopError,
    );
    if (result.isComplete && _ending.expired) {
      _showSessionExpiredNotice();
    }
  }
}
