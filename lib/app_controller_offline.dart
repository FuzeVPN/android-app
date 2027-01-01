part of 'app_controller.dart';

/// Local access to one prepared tunnel while /me is unreachable. This never
/// admits an account or supplies a user profile to the rest of the app.
class _OfflineStart {
  _OfflineStart(this.identity, this.preference);

  final SessionIdentity identity;

  /// Changes with choices that storage refused at first, once they are read.
  ProtocolPreference preference;

  /// Offered as long as it is known: found once a request about the account
  /// met no service, or has met silence for long enough.
  PreparedTarget? target;

  /// The account of the last [target], the only one this start may open.
  String? account;

  /// Ends the silence allowed to the request in progress.
  Timer? silence;

  /// The last search of a target: an answer of the service meanwhile, or a
  /// newer search, drops what an older one finds.
  Object? search;

  /// The start of [target] in progress. An account accepted meanwhile waits
  /// for its end.
  Future<void>? attempt;

  /// The choices read again before that start, which it waits for as well.
  Future<void>? reread;

  /// The service accepted or refused the account: it is not out of reach.
  bool answered = false;

  /// Only a successful start can displace an outstanding device request.
  int handshakes = 0;

  /// The tunnel came up while a request sent outside it was still unanswered.
  bool retryOwed = false;

  /// A list already requested beside /me when the tunnel took over.
  _RestoringDevices? devices;
}

extension OfflineTunnel on VpnAppController {
  /// Only a session read back at startup, already bound to its account, may
  /// use a prepared tunnel before /me.
  void _beginOfflineStart(AuthSession session) {
    final SessionIdentity identity = _identityOf(session)!;
    // Its renewal, asked first, may have offered it already.
    if (identical(_restoration.offline?.identity, identity)) return;
    final eligible =
        !identical(session, _registeredSession) &&
        _tunnel is OfflinePreparedGateway &&
        _preparedGateway != null &&
        protocolPreference != ProtocolPreference.openVpn;
    _restoration.offer(
      eligible ? _OfflineStart(identity, protocolPreference) : null,
    );
  }

  /// The offer in place was made without the choices just read: it follows
  /// them, or goes with a protocol nothing prepared can replace. A request
  /// about the account may be waiting with this same start.
  Future<void> _renewOfflineStart() async {
    final start = _restoration.offline;
    if (start == null || _session == null || profile != null) return;
    if (protocolPreference == ProtocolPreference.openVpn) {
      _endOfflineStart();
      return;
    }
    start.preference = protocolPreference;
    start.target = null;
    if (start.search != null) await _findOfflineTarget(start);
  }

  void _endOfflineStart() => _restoration.offer(null);

  /// The service is asked for the account. Its silence holds the prepared
  /// tunnel back as long as any connection that does not need its answer
  /// ([VpnDeviceDoubt._doubtWait]), once for a restoration. The request goes
  /// on, and its answer, even late, decides as before.
  void _offerAfterSilence() {
    final start = _restoration.offline;
    if (start == null || start.target != null) return;
    start.silence?.cancel();
    late final Timer silence;
    silence = start.silence = Timer(VpnDeviceDoubt._doubtWait, () async {
      // Nothing is searched during a start: one that fails, or was given up,
      // leaves the search to its end.
      while (start.attempt != null) {
        await start.attempt;
      }
      if (identical(start.silence, silence)) await _findOfflineTarget(start);
    });
  }

  /// The service answered: nothing is offered without it.
  void _withdrawOfflineTarget(_OfflineStart start) {
    start.silence?.cancel();
    start.silence = null;
    start.search = null;
    start.target = null;
  }

  bool _ownsOfflineStart(_OfflineStart start) {
    final session = _session;
    return !_disposed &&
        identical(start, _restoration.offline) &&
        _sessionOperation.isCurrent &&
        sessionTermination == null &&
        session != null &&
        identical(_identityOf(session), start.identity) &&
        (session.expiresAt.isAfter(DateTime.now()) ||
            _mayOutliveItsAccess(start.identity)) &&
        protocolPreference == start.preference &&
        profile == null;
  }

  /// A renewable session outlives its one-hour access. Before the first
  /// answer to a renewal, only native code knows whether this one is
  /// renewable: it refuses the prepared target of a session that ended.
  bool _mayOutliveItsAccess(SessionIdentity identity) =>
      _renewalStore != null && identity.renewal != AccessRenewal.classic;

  PreparedTarget? get offlinePreparedTarget {
    final start = _restoration.offline;
    if (start == null ||
        !_ownsOfflineStart(start) ||
        !_connectionSettled ||
        isGuestActionBusy ||
        // A VPN host kept without a tunnel (canStopHostWithoutTunnel) does not
        // withdraw it: this is the only way to connect here.
        !VpnAppController._leavesNoTunnel(tunnelState) ||
        openVpnRevocation != null) {
      return null;
    }
    return start.target;
  }

  /// Distinguish a transport failure of /me itself from an explicit refusal
  /// followed by a failed session renewal, or from a defect of the client.
  /// Only the first offers this path.
  Future<UserProfile> _restoreProfileOrFindTunnel(void Function() check) async {
    final start = _restoration.offline;
    if (start == null) {
      return _authorized(
        (token) => _readProfile(token, check: check),
        check: check,
      );
    }
    final result = await _authorized((token) async {
      try {
        return await _resendPassingRefusal(
          () async {
            _offerAfterSilence();
            try {
              return await _api.me(token);
            } on ApiException {
              // It answered, if only to be asked again later.
              final bool offered = start.target != null;
              _withdrawOfflineTarget(start);
              if (offered) notifyListeners();
              rethrow;
            }
          },
          check: check,
          harmless: true,
        );
      } on ApiNetworkException catch (error) {
        check();
        if (error.clientDefect) {
          _withdrawOfflineTarget(start);
        } else {
          await _findOfflineTarget(start);
        }
        rethrow;
      } on ApiFailure catch (error) {
        check();
        // Only a refusal of the account takes this path away for good: a
        // service that is busy or down may be unreachable at the next try.
        final status = error.statusCode ?? 0;
        if (status >= 400 && status < 500 && status != 429) {
          start.answered = true;
          _endOfflineStart();
        } else {
          _withdrawOfflineTarget(start);
        }
        rethrow;
      }
    }, check: check);
    check();
    start.answered = true;
    // What the account brings writes to the session a tunnel starts from. A
    // refusal does not wait: nothing starts after it. Given up, a start may be
    // asked again before it ends.
    while (start.attempt != null || start.reread != null) {
      await (start.attempt ?? start.reread);
    }
    check();
    final bool offered = start.target != null;
    _endOfflineStart();
    if (offered) notifyListeners();
    if (start.account != null && result.userId != start.account) {
      throw const NativeVpnException('invalid_arguments');
    }
    return result;
  }

  /// The same when /me could not even be asked: the access expired and its
  /// renewal, which ended as [outcome], failed.
  Future<void> _findTunnelWithoutRenewal(AccessFreshness outcome) async {
    final start = _restoration.offline;
    if (start == null) return;
    if (outcome == AccessFreshness.unreachable) {
      await _findOfflineTarget(start);
    } else {
      final bool offered = start.target != null;
      _withdrawOfflineTarget(start);
      if (offered) notifyListeners();
    }
  }

  /// A system restore can hold the native tunnel lock for a whole round: the
  /// wait is bounded to keep the retry and disconnect actions reachable.
  Future<void> _findOfflineTarget(_OfflineStart start) async {
    start.silence?.cancel();
    if (!_ownsOfflineStart(start) || start.attempt != null) return;
    final Object search = start.search = Object();
    final target = await _readOfflineTarget(
      start,
    ).timeout(const Duration(seconds: 3), onTimeout: () => null);
    if (!identical(start.search, search) ||
        start.attempt != null ||
        !_ownsOfflineStart(start)) {
      return;
    }
    start.target = target;
    if (target != null) {
      start.account = target.accountId;
      _startupHeld = false;
    }
    notifyListeners();
  }

  Future<PreparedTarget?> _readOfflineTarget(_OfflineStart start) async {
    final session = _session;
    if (!_ownsOfflineStart(start) || session == null) return null;
    try {
      final target = await (_tunnel as OfflinePreparedGateway)
          .readPreparedTarget(
            preference: start.preference,
            locationId: _catalogue.preferredId,
          );
      if (target == null ||
          (_catalogue.preferredId != null &&
              target.locationId != _catalogue.preferredId) ||
          !_ownsOfflineStart(start)) {
        return null;
      }
      final account = target.accountId;
      final device = target.deviceId;
      final stored = await _sessionStore.readSession();
      if (stored == null ||
          stored.accessToken != session.accessToken ||
          !stored.expiresAt.isAtSameMomentAs(session.expiresAt) ||
          await _sessionStore.readCurrentDeviceId(userId: account) != device ||
          await _sessionStore.readLocationMigration(
                userId: account,
                deviceId: device,
              ) !=
              null ||
          await _tunnel.getOpenVpnRevocation(
                accountId: account,
                deviceId: device,
              ) !=
              null ||
          !_ownsOfflineStart(start)) {
        return null;
      }
      return target;
    } catch (_) {
      // Unreadable identity, migration or profile: keep the ordinary retry.
      return null;
    }
  }

  Future<void> connectOfflinePrepared() => ConnectionTiming.run(
    'connection',
    () async {
      if (_choicesUnread && offlinePreparedTarget != null) {
        final _OfflineStart asked = _restoration.offline!;
        final reread = Completer<void>();
        asked.reread = reread.future;
        try {
          if (!await _rereadChoicesForConnection()) return;
          // A busy service withdrew the offer meanwhile: this start, asked
          // for before that, goes on.
          if (asked.search == null) await _findOfflineTarget(asked);
        } finally {
          if (identical(asked.reread, reread.future)) asked.reread = null;
          reread.complete();
        }
        // The choices just read have no prepared tunnel.
        if (!asked.answered &&
            (protocolPreference == ProtocolPreference.openVpn ||
                _ownsOfflineStart(asked) && asked.target == null)) {
          _connectionNotice = notice = _nativeNotice(
            'cached_profile_unavailable',
          );
          notifyListeners();
        }
      }
      final start = _restoration.offline;
      final target = offlinePreparedTarget;
      final gateway = _preparedGateway;
      if (start == null || target == null || gateway == null) return;

      final ended = Completer<void>();
      // A cancelled attempt can still be waiting for Android's reply.
      // Its pending list belongs only to that attempt.
      start.devices = null;
      start.retryOwed = false;
      start.attempt = ended.future;
      final before = start.handshakes;
      final owner = _beginConnectionWork();
      _clearNoticeForAttempt();
      notifyListeners();
      bool current() =>
          identical(owner, _work.owner) && _ownsOfflineStart(start);
      void check() {
        if (!current()) throw const SessionOperationCancelled();
      }

      try {
        if (!current()) return;
        await _prepareTunnelRequest(target.accountId, check: check);
        await _requireVpnPermission(check);
        // The settings dialog can outlive a session change or a user stop.
        final now = await _readOfflineTarget(start);
        if (!current()) return;
        if (isConnected || tunnelState.isReconnecting) return;
        if (now == null ||
            now.accountId != target.accountId ||
            now.deviceId != target.deviceId ||
            now.locationId != target.locationId) {
          start.target = null;
          throw const NativeVpnException('cached_profile_unavailable');
        }
        await gateway.connectPreparedProfile(
          accountId: target.accountId,
          deviceId: target.deviceId,
          locationId: target.locationId,
          preference: start.preference,
        );
        if (!current()) return;
        start.handshakes++;
      } on VpnDisclosureCancelled {
        return;
      } on SessionOperationCancelled {
        return;
      } on _ControllerFailure catch (failure) {
        if (current()) {
          _publishStartFailure(failure.code, _controllerFailureNotice(failure));
        }
        return;
      } on NativeVpnException catch (error) {
        if (current()) {
          _publishStartFailure(
            error.code,
            _startFailureNotice(error.code, start.preference.engine),
          );
        }
        return;
      } catch (_) {
        if (current()) _publishUnexpectedStartFailure();
        return;
      } finally {
        if (identical(owner, _work.owner)) {
          _releaseConnectionWork();
          _syncTunnelMetricsTimer();
          notifyListeners();
        }
        // Given up, it may end after the start asked next has begun.
        if (identical(start.attempt, ended.future)) {
          start.attempt = null;
          if (start.handshakes == before) start.devices = null;
        }
        ended.complete();
      }
      // A successful RPC means the expected peer completed a handshake.
      if (!_ownsOfflineStart(start)) return;
      if (isInitializing || isRestoringAccount) {
        start.retryOwed = true;
      } else {
        await _retryAccountRestoration(throughTunnel: true);
      }
    },
  );

  /// A restoration ended without the account while the prepared tunnel came
  /// up: the service is asked again, through it.
  void _retryThroughOfflineTunnel() {
    final start = _restoration.offline;
    if (start == null || !start.retryOwed || !_ownsOfflineStart(start)) return;
    start.retryOwed = false;
    if (isConnected) {
      unawaited(_retryAccountRestoration(throughTunnel: true));
    } else {
      start.devices = null;
    }
  }
}
