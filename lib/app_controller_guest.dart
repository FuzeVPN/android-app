part of 'app_controller.dart';

/// Outcome of an automatic guest admission (resume or token renewal).
enum _GuestRecovery {
  /// The guest session is adopted and its account restored.
  admitted,

  /// A new session is committed; only its account restoration is pending.
  pending,

  /// A temporary failure (network, 429/5xx, Keystore): nothing was adopted or
  /// revoked, and a later attempt may succeed.
  deferred,

  /// Another reset, purchase, connection or renewal owns this moment.
  busy,

  /// Not applicable, or abandoned.
  refused,

  /// The server refuses this device's credential for good, or none is kept
  /// here: no later attempt can renew this session.
  denied,
}

/// A guest token renewal in flight; requests arriving meanwhile join [task].
/// [renewing] from the moment its preconditions passed until it settles: the
/// session is then being replaced, and other guest work waits.
class _GuestRenewal {
  _GuestRenewal(this.task)
    : answered = task
          .then((_) => true)
          .timeout(VpnDeviceDoubt._doubtWait, onTimeout: () => false);
  final Future<_GuestRecovery> task;
  bool renewing = false;

  /// False once it stayed silent for as long as a connection that does not
  /// need the API waits for it, whenever that connection was asked for.
  final Future<bool> answered;

  /// The connection that started without it, or still reads what it starts
  /// from: its new session, which would retire that connection, waits for its
  /// end.
  Object? overtakenBy;
}

/// A session the server opens for this device's guest, from its request on.
/// The server opens one for each request: works that need one at the same
/// moment, with the same durable [credential], share it.
class _OpenedGuestSession {
  _OpenedGuestSession(
    String this.credential,
    Future<GuestSessionResult> this.answer,
  );
  _OpenedGuestSession.received(AuthSession this.session)
    : credential = null,
      answer = null;
  final String? credential;
  final Future<GuestSessionResult>? answer;
  AuthSession? session;
}

/// Automatic guest recovery deferred by a temporary failure, for [session]
/// only (null: it was attempted without any session).
class _GuestRecoveryDeferral {
  const _GuestRecoveryDeferral(this.session);
  final AuthSession? session;
}

/// A guest Retry-After delay in force: [timer] ends it at [deadline].
class _GuestRetryDelay {
  const _GuestRetryDelay(this.deadline, this.timer);
  final DateTime deadline;
  final Timer timer;
}

/// An explicit guest purchase or restoration. [operation] changes when a
/// technical guest gives way to the guest that paid.
class _GuestPurchaseAction {
  _GuestPurchaseAction(this.operation);
  SessionOperation operation;
}

/// The profile read that follows an [access] seen in the subscription.
class _GuestAccessRead {
  _GuestAccessRead(this.access);
  final bool? access;

  /// Null while the read runs.
  bool? succeeded;
}

/// The notices only an account answers.
const Set<String> _accountNotices = <String>{
  'guest.deviceBlocked',
  'guest.deviceRemovedVpnOn',
  'guest.deviceLimit',
  'guest.deviceHeld',
};

/// Guest credentials never enter preferences, diagnostics or presentation.
extension GuestAccountsController on VpnAppController {
  bool _syncGuestHomeAdmission() {
    final value = profile;
    if (!isSignedIn ||
        value == null ||
        !value.isGuest ||
        _guestHomeUserId == value.userId) {
      return false;
    }
    final subscription = _billing.subscription;
    final verifiedAccess = value.canUseVpn && subscription?.hasAccess == true;
    // Older installs have no UI marker. An existing VPN identity or an expired
    // server-confirmed Play subscription also proves a previous activation.
    final previousSubscription =
        subscription?.provider == 'google_play' &&
        subscription?.expiresAt != null &&
        const {
          'expired',
          'canceled',
          'past_due',
          'withdrawn',
        }.contains(subscription?.status);
    if (!verifiedAccess && currentDeviceId == null && !previousSubscription) {
      return false;
    }
    _guestHomeUserId = value.userId;
    final store = _sessionStore;
    if (store is GuestOnboardingStore) {
      final operation = _sessionOperation;
      unawaited(() async {
        try {
          operation.check();
          await _stored(
            () => (store as GuestOnboardingStore).writeGuestOnboardingCompleted(
              userId: value.userId,
            ),
            check: operation.check,
          );
        } catch (_) {
          // This UI marker grants no VPN rights. A valid subscription can
          // reconstruct it on the next launch even if local persistence fails.
        }
      }());
    }
    return true;
  }

  /// Whether [userId] was given the home before, false too while the storage
  /// refuses to tell: [_rereadGuestHome] asks again.
  Future<bool> _readGuestHome(String userId) async {
    final store = _sessionStore;
    if (store is! GuestOnboardingStore) return false;
    String? unread;
    try {
      return await (store as GuestOnboardingStore).readGuestOnboardingCompleted(
        userId: userId,
      );
    } on NativeVpnException catch (error) {
      if (_isTransientNativeFailure(error)) unread = userId;
    } catch (_) {
      // Unusable for good: a later access gives the home again.
    } finally {
      _guestHomeUnread = unread;
    }
    return false;
  }

  Future<void> _rereadGuestHome() async {
    final userId = _guestHomeUnread;
    if (userId == null) return;
    final known = await _readGuestHome(userId);
    if (!known || _disposed || profile?.userId != userId) return;
    _guestHomeUserId = userId;
    notifyListeners();
  }

  GuestApiRepository? get _guestApi =>
      _api is GuestApiRepository ? _api as GuestApiRepository : null;
  GuestCredentialStore? get _guestStore => _sessionStore is GuestCredentialStore
      ? _sessionStore as GuestCredentialStore
      : null;

  String _newGuestCredential() {
    final random = Random.secure();
    return base64Url
        .encode(List<int>.generate(32, (_) => random.nextInt(256)))
        .replaceAll('=', '');
  }

  void _ensureAnonymousGuestScope() {
    if (_session == null &&
        sessionTermination == null &&
        _terminationTask == null &&
        !_sessionOperation.isCurrent) {
      _openSessionScope();
    }
  }

  /// The guest message for a failure that may come from the phone's
  /// network, once native code has said what it sees: no Internet, a
  /// captive portal whose page asks to sign in, or an API that does not
  /// answer from a present network. A network that Android could not
  /// validate is present (censored networks often block its check): the
  /// API does not answer from it. Null without a probe: the caller then
  /// keeps its message, at once as before. The answer is kept for
  /// [_guestConnectsFromCache].
  Future<String?>? _guestReachabilityMessage(Object error) {
    if (error is! ApiFailure) return null;
    final Future<NetworkReachability?>? probe = _reachabilityProbe(error);
    if (probe == null) return null;
    return probe.then((NetworkReachability? reachability) {
      _guestReachability = reachability;
      return switch (reachability) {
        NetworkReachability.online ||
        NetworkReachability.unvalidated => 'guest.apiUnreachable',
        NetworkReachability.offline => 'guest.networkOffline',
        NetworkReachability.captive => 'guest.captivePortal',
        _ => null,
      };
    });
  }

  /// The same, or the advice of [_restartAdviceOr] in its place.
  Future<String?>? _guestNetworkMessage(Object error) => error is ApiFailure
      ? _restartAdviceOr(error, _guestReachabilityMessage(error))
      : null;

  /// The guest network message last shown, for the notices that repeat it.
  String? get _guestNetworkMessageKey => switch (_guestMessage) {
    'guest.networkOffline' ||
    'guest.captivePortal' ||
    'guest.apiUnreachable' ||
    'network.cutByUpdate' => _guestMessage,
    _ => null,
  };

  /// A guest token that could not be renewed near its expiry may still
  /// connect: it is valid, a network is present but the API does not answer,
  /// and the mode is offered with entries this device keeps. The connection
  /// then reaches its cached profile once the API fails again. A [silent]
  /// API has not failed: the networks are read now.
  Future<bool> _guestConnectsFromCache({bool silent = false}) async {
    if (silent) {
      final Future<String?>? probe = _guestReachabilityMessage(
        const ApiNetworkException(),
      );
      if (probe == null) return false;
      await probe;
    }
    final AuthSession? session = _session;
    final NetworkReachability? reachability = _guestReachability;
    final ProtocolPreference preference = effectiveProtocolPreference;
    if (session == null ||
        !session.expiresAt.isAfter(DateTime.now()) ||
        (reachability != NetworkReachability.online &&
            reachability != NetworkReachability.unvalidated) ||
        preference == ProtocolPreference.openVpn) {
      return false;
    }
    final location = selectedLocation;
    if (_preparedGateway != null && location != null && profile != null) {
      return _preparedProfileAvailable(profile!.userId, location, preference);
    }
    return (preference == ProtocolPreference.automatic ||
            preference == ProtocolPreference.stealth) &&
        await _stealthCacheProposable();
  }

  /// Says that the guest session could not be recovered or renewed now.
  void _noticeGuestUnavailable() {
    notice = _guestRecoveryNotice = AppNotice(
      titleKey: 'billing.title',
      messageKey: _guestNetworkMessageKey ?? 'guest.serviceUnavailable',
    );
  }

  /// A guest session was delivered: what an earlier automatic attempt met no
  /// longer holds. Any other notice or message stays.
  void _forgetGuestRecoveryFailure() {
    if (notice != null && identical(notice, _guestRecoveryNotice)) {
      notice = null;
    }
    if (_guestMessage == _guestRecoveryMessage) _guestMessage = null;
    _guestRecoveryNotice = null;
    _guestRecoveryMessage = null;
    _guestRenewalDelay?.timer.cancel();
    _guestRenewalDelay = null;
  }

  /// A redirection, a 511 or a page outside the contract: a captive portal or
  /// a proxy answered instead of the API, which has refused nothing.
  bool _answeredByNetwork(Object error) =>
      error is ApiFailure &&
      error.statusCode != null &&
      ApiErrorMessages.networkFailure(error);

  /// The API itself said no: neither a failure for now, nor an answer that
  /// could not be read.
  bool _refusedByServer(Object error) =>
      error is ApiFailure &&
      error.statusCode != null &&
      !_isTransientFailure(error) &&
      !_answeredByNetwork(error);

  _GuestRetryDelay _guestDelay(int seconds, VoidCallback ended) {
    final delay = Duration(seconds: seconds);
    return _GuestRetryDelay(
      DateTime.now().add(delay),
      Timer(delay, () {
        ended();
        if (!_disposed) notifyListeners();
      }),
    );
  }

  /// [renewal]: an automatic resume or token renewal failed. The next one
  /// waits for the server's whole delay, other guest actions for a minute at
  /// most. Refused for good, it asks for no other try: the end of the session,
  /// if there was one, is what is said. [longLimit]: see
  /// [ApiErrorMessages.fromFailure].
  void _guestFailure(
    Object error, {
    required String fallback,
    bool renewal = false,
    bool longLimit = false,
  }) {
    _guestMessage = switch (error) {
      ApiFailure(code: 'account_login_required') => 'guest.loginRequired',
      ApiFailure(code: 'email_exists') => 'guest.emailExists',
      ApiFailure(:final code)
          when ApiErrorMessages.webPurchaseNotices.containsKey(code) =>
        ApiErrorMessages.webPurchaseNotices[code]!,
      // Never readable again: only signing in or restoring brings it back.
      NativeVpnException(code: 'secure_storage_corrupt') => 'guest.storageLost',
      NativeVpnException(code: 'secure_storage_write_failed') =>
        'guest.storageFull',
      NativeVpnException() => 'guest.secureStorageError',
      ApiFailure(code: 'rate_limited', :final retryAfterSeconds)
          when longLimit && (retryAfterSeconds ?? 3600) > 60 =>
        'notice.tooManyAttempts',
      // The server is overloaded or failing: it has refused nothing, and no
      // other account or address would do better.
      ApiFailure(statusCode: int())
          when _isTransientFailure(error) && !_answeredByNetwork(error) =>
        'guest.serviceUnavailable',
      _ => renewal && _refusedByServer(error) ? null : fallback,
    };
    if (error is ApiFailure &&
        error.statusCode != null &&
        _isTransientFailure(error)) {
      final seconds = error.retryAfterSeconds ?? 5;
      _guestRetryDelay?.timer.cancel();
      _guestRetryDelay = _guestDelay(
        seconds.clamp(1, 60),
        () => _guestRetryDelay = null,
      );
      if (renewal) {
        _guestRenewalDelay?.timer.cancel();
        _guestRenewalDelay = seconds <= 60
            ? null
            : _guestDelay(
                min(seconds, ApiRetryAfter.maximumSeconds),
                () => _guestRenewalDelay = null,
              );
      }
    }
    if (renewal) {
      _guestRecoveryMessage = _guestMessage;
      _guestRecoveryFailure = error is ApiFailure ? error : null;
    }
  }

  /// The credential [read] returns, or null once its Keystore key is gone for
  /// good: it can never be read again, and an explicit action replaces it (the
  /// server still checks any receipt). A temporary failure is never taken for
  /// that loss.
  Future<String?> _usableGuestCredential(
    Future<String?> Function() read,
  ) async {
    try {
      return await read();
    } on NativeVpnException catch (error) {
      if (error.code != 'secure_storage_corrupt') rethrow;
      return null;
    }
  }

  /// The server lets this session register one device at most, and shows it no
  /// other: a guest, or a phone whose guest became an account elsewhere.
  bool get _limitedSession => profile?.canManageAccount == false;
  bool get _claimedElsewhere => _limitedSession && profile?.isGuest == false;

  /// The server knows no device of this session, and refused the key it was
  /// given for one.
  bool _refusesLimitedEnrolment(ApiFailure error) =>
      _limitedSession &&
      currentDevice == null &&
      ((error.statusCode == 404 && error.code == 'not_found') ||
          (error.statusCode == 409 && error.code == 'account_login_required'));

  /// Says that [error] needs an account: the other devices, which may hold
  /// every place, are not shown to this session either.
  void _noticeAccountNeeded(ApiFailure error) {
    _setNotice(ApiErrorMessages.fromFailure(error));
    final refused = notice!;
    final full = error.code == 'device_limit';
    final gone = currentDevice == null;
    // Its server lets it go again once it answers, or has room.
    final held =
        error is _DeviceHeld && error.code != 'wireguard_profile_exists';
    if (!full && gone) _deviceBlockedAt = _deviceEpoch;
    notice = AppNotice(
      titleKey: full
          ? 'notice.deviceLimit.title'
          : gone || held
          ? 'notice.controller.title'
          : 'devices.title',
      messageKey: full
          ? 'guest.deviceLimit'
          : held
          ? 'guest.deviceHeld'
          : 'guest.deviceBlocked',
      arguments: {
        'code': held ? 'location_migration_blocked' : 'device_revoked',
      },
      diagnosticCode: refused.diagnosticCode,
      requestId: refused.requestId,
    );
  }

  bool _guestCurrent(Object owner, SessionOperation operation) =>
      !_disposed &&
      operation.isCurrent &&
      identical(operation, _sessionOperation) &&
      identical(owner, _guestActionOwner);

  /// [_guestCurrent], for what is written or sent again after a pause.
  void _checkGuestAction(Object owner, SessionOperation operation) {
    if (!_guestCurrent(owner, operation)) {
      throw const SessionOperationCancelled();
    }
  }

  /// The session [credential] opens, for [holder] until it is done with it
  /// ([_leaveGuestSession]).
  Future<GuestSessionResult> _openGuestSession(
    Object holder,
    String credential, {
    required void Function() check,
  }) async {
    for (;;) {
      final shared = _guestSessions.values
          .where((opened) => opened.credential == credential)
          .firstOrNull;
      final opened = _guestSessions[holder] =
          shared ??
          _OpenedGuestSession(
            credential,
            _resendPassingRefusal(
              () => _guestApi!.createGuestSession(guestCredential: credential),
              // Whoever joined meanwhile still waits for it.
              check: () {
                final waiting = _guestSessions.values.where(
                  (opened) => opened.credential == credential,
                );
                if (waiting.length < 2) check();
              },
            ),
          );
      try {
        final result = await opened.answer!;
        opened.session = result.session;
        return result;
      } catch (error) {
        // Nobody joins a request that failed.
        _guestSessions.remove(holder);
        // It may have been sent through a tunnel stopped since, or refused for
        // a moment only. A refusal that stands, or a delay the server asks
        // for, holds this one too.
        if (shared == null ||
            error is! ApiFailure ||
            error.retryAfterSeconds != null ||
            _refusedByServer(error)) {
          rethrow;
        }
        check();
        await _migrationDelay(VpnAppController._resendPauses.first);
        check();
      }
    }
  }

  /// [holder] is done with the session it received. The last one to leave a
  /// session nobody adopted ends it at the server, unless the storage may
  /// still hold it ([stored]): the next launch would open with it.
  void _leaveGuestSession(Object holder, {bool stored = false}) {
    final opened = _guestSessions.remove(holder);
    if (opened == null || stored || _disposed) return;
    if (_guestSessions.containsValue(opened)) return;
    _logoutUnlessAdopted(opened.session);
  }

  Future<bool> _beginGuestPurchase(PlaySubscriptionPlan plan) async {
    if (_disposed ||
        isGuestActionBusy ||
        isAuthenticating ||
        isInitializing ||
        sessionTermination != null ||
        _billing.isBusy) {
      return false;
    }
    _ensureAnonymousGuestScope();
    final operation = _sessionOperation;
    final owner = _GuestPurchaseAction(operation);
    _guestActionOwner = owner;
    final preparation = _billing.purchasePreparation;
    // Leaving Premium gives up the purchase: no guest is created for it and
    // Play is not opened. A guest created meanwhile is still adopted.
    bool purchaseCurrent() =>
        _guestCurrent(owner, operation) &&
        preparation == _billing.purchasePreparation;
    void check() => _checkGuestAction(owner, operation);
    // The only request of a purchase the server limits for up to an hour: the
    // receipt looked up first is limited for a minute, as in a restoration.
    var creatingGuest = false;
    _guestMessage = null;
    notifyListeners();
    try {
      // Discover existing/pending purchases before creating a new principal.
      // The receipt can recover its original guest, never transfer ownership.
      final purchases = await _billing.queryRecoveryPurchases();
      if (!_guestCurrent(owner, operation)) return false;
      if (purchases.isNotEmpty) {
        return isSignedIn
            ? await _restoreSignedInPurchases(owner)
            : await _recoverGuestPurchase(purchases, owner);
      }
      if (!purchaseCurrent()) return false;
      if (!isSignedIn) {
        final store = _guestStore;
        final api = _guestApi;
        if (store == null || api == null) {
          _guestMessage = 'guest.serviceUnavailable';
          return false;
        }
        var credential = await _usableGuestCredential(
          store.readGuestCredential,
        );
        if (!_guestCurrent(owner, operation)) return false;
        if (credential == null) {
          final created = credential = _newGuestCredential();
          await _stored(
            () => store.writeGuestCredential(created),
            check: check,
          );
        }
        if (!purchaseCurrent()) return false;
        // Written before HTTP: a lost response resumes the same owner later.
        // From here on this guest is requested, even if the user leaves.
        await _stored(() => store.writeGuestAutoResume(true), check: check);
        if (!_guestCurrent(owner, operation)) return false;
        final accepted = credential;
        creatingGuest = true;
        final result = await _resendPassingRefusal(
          () => api.createGuestSession(
            guestCredential: accepted,
            termsAccepted: true,
            privacyAccepted: true,
          ),
          check: check,
        );
        creatingGuest = false;
        _guestSessions[owner] = _OpenedGuestSession.received(result.session);
        if (!_guestCurrent(owner, operation)) return false;
        if (!await _adoptGuestSession(result, operation)) return false;
      }
      if (!_guestCurrent(owner, operation)) return false;
      // Adopting an account invalidates the anonymous catalogue. Requery and
      // require exactly the price/offer the user selected before launching.
      await _billing.loadPlans();
      if (!purchaseCurrent()) return false;
      final matches = _billing.plans.where((p) => p.sameOffer(plan));
      if (matches.isEmpty) {
        // Another price, or no trial any more: the plans just read again are
        // shown. Only a catalogue that failed says that Play is missing.
        _guestMessage = _billing.plans.isEmpty
            ? _billing.messageKey ?? 'billing.storeUnavailable'
            : 'billing.offerChanged';
        return false;
      }
      await _billing.purchase(matches.first);
      return _guestCurrent(owner, operation);
    } on SessionOperationCancelled {
      return false;
    } catch (error) {
      final Future<String?>? network = _guestNetworkMessage(error);
      final String? networkMessage = network == null ? null : await network;
      if (_guestCurrent(owner, owner.operation)) {
        _guestFailure(
          error,
          fallback: networkMessage ?? 'billing.purchaseError',
          longLimit: creatingGuest,
        );
      }
      return false;
    } finally {
      _leaveGuestSession(owner);
      if (identical(_guestActionOwner, owner)) {
        _guestActionOwner = null;
        if (!_disposed) notifyListeners();
      }
    }
  }

  Future<bool> _restoreGuestPurchases() async {
    if (_disposed ||
        isGuestActionBusy ||
        isAuthenticating ||
        isInitializing ||
        sessionTermination != null ||
        _billing.isBusy) {
      return false;
    }
    _ensureAnonymousGuestScope();
    final operation = _sessionOperation;
    final owner = _GuestPurchaseAction(operation);
    _guestActionOwner = owner;
    _guestMessage = 'billing.verifying';
    notifyListeners();
    try {
      if (isSignedIn) return await _restoreSignedInPurchases(owner);
      final purchases = await _billing.queryRecoveryPurchases();
      if (!_guestCurrent(owner, operation)) return false;
      return await _recoverGuestPurchase(purchases, owner);
    } on SessionOperationCancelled {
      return false;
    } catch (error) {
      final Future<String?>? network = _guestNetworkMessage(error);
      final String? networkMessage = network == null ? null : await network;
      if (_guestCurrent(owner, owner.operation)) {
        _guestFailure(error, fallback: networkMessage ?? 'guest.restoreError');
      }
      return false;
    } finally {
      _leaveGuestSession(owner);
      if (identical(_guestActionOwner, owner)) {
        _guestActionOwner = null;
        if (!_disposed) notifyListeners();
      }
    }
  }

  /// The signed-in guest of a checkout left before paying, never activated
  /// (the app still shows its welcome page): nothing of it would be lost.
  bool get _isTechnicalGuest =>
      isSignedIn &&
      !canShowHome &&
      _noTunnelRunning &&
      !isConnecting &&
      _billing.subscription?.hasAccess == false &&
      _billing.holdsOnlyForeignReceipts;

  /// The receipts of an activated guest or an account are only restored to
  /// itself. A technical guest must not hide the subscription another guest
  /// paid: the server then checks that receipt, as without any session.
  Future<bool> _restoreSignedInPurchases(_GuestPurchaseAction owner) async {
    final operation = owner.operation;
    await _billing.restorePurchases();
    if (!_guestCurrent(owner, operation)) return false;
    if (_isTechnicalGuest) {
      final purchases = await _billing.queryRecoveryPurchases();
      if (!_guestCurrent(owner, operation)) return false;
      return _recoverGuestPurchase(purchases, owner);
    }
    await refreshGuestAccount();
    if (!_guestCurrent(owner, operation)) return false;
    _guestMessage = _billing.messageKey;
    return profile?.canUseVpn == true &&
        _billing.subscription?.hasAccess == true;
  }

  /// Ends the technical guest [owner] acts for, now that the server has
  /// handed over the guest that paid. As an abandoned admission: neither an
  /// expiry nor a logout, and automatic recovery stays. Null when something
  /// else owns the session since: a logout, a sign-in, an unconfirmed end. The
  /// credential still pending then lets the next restoration finish.
  Future<SessionOperation?> _leaveTechnicalGuest(
    _GuestPurchaseAction owner,
  ) async {
    final left = token;
    await _terminateSession(abandoned: true);
    // Nothing resumes it: its credential gives way to the one that paid.
    if (left != null) unawaited(_logoutRemotely(left));
    if (_disposed) return null;
    if (sessionTermination != null ||
        _terminationVoluntary ||
        _session != null ||
        isAuthenticating ||
        isGuestActionBusy) {
      if (!_terminationVoluntary &&
          _session == null &&
          !isAuthenticating &&
          !isGuestActionBusy) {
        _guestMessage = 'guest.restoreError';
        notifyListeners();
      }
      return null;
    }
    _ensureAnonymousGuestScope();
    // Owned again before anything is published: billing restores nothing by
    // itself behind this action.
    _guestActionOwner = owner;
    return owner.operation = _sessionOperation;
  }

  Future<bool> _recoverGuestPurchase(
    List<PlayPurchase> purchases,
    _GuestPurchaseAction owner,
  ) async {
    var operation = owner.operation;
    void check() => _checkGuestAction(owner, operation);
    if (purchases.isEmpty) {
      _guestMessage = 'billing.restoreEmpty';
      return false;
    }
    final store = _guestStore;
    final api = _guestApi;
    if (store == null || api == null) {
      _guestMessage = 'guest.serviceUnavailable';
      return false;
    }
    // Refuse an ambiguous set of unrelated active owners. Never pick a
    // different owner's receipt silently or bind an existing credential to it.
    final owners = purchases.map((p) => p.obfuscatedAccountId).toSet();
    if (owners.length != 1 || purchases.length != 1) {
      _guestMessage = 'guest.restoreError';
      return false;
    }
    final purchase = purchases.single;
    var pending = await _usableGuestCredential(
      store.readPendingGuestCredential,
    );
    if (!_guestCurrent(owner, operation)) return false;
    if (pending == null) {
      // An explicit restore may resume this device's retained credential.
      // Only the server, after checking the receipt, may confirm its owner.
      // Keep a separate pending slot so a lost reply retries the same pair.
      pending = await _usableGuestCredential(store.readGuestCredential);
      if (!_guestCurrent(owner, operation)) return false;
      final kept = pending ??= _newGuestCredential();
      await _stored(
        () => store.writePendingGuestCredential(kept),
        check: check,
      );
    }
    if (!_guestCurrent(owner, operation)) return false;
    final (
      GuestRestoreResult result,
      String accepted,
    ) = await _restoreWithCredential(
      purchase,
      pending,
      api: api,
      store: store,
      holder: owner,
      check: check,
    );
    if (isSignedIn) {
      // Its own payment or a tunnel may have arrived while the server
      // answered: it is kept, and so is the credential still pending.
      if (!_isTechnicalGuest) {
        _guestMessage = _billing.messageKey;
        return false;
      }
      final next = await _leaveTechnicalGuest(owner);
      if (next == null) return false;
      operation = next;
    }
    // Native storage promotes active and removes pending atomically.
    await _stored(() => store.writeGuestCredential(accepted), check: check);
    if (!_guestCurrent(owner, operation)) return false;
    await _stored(() => store.writeGuestAutoResume(true), check: check);
    if (!_guestCurrent(owner, operation)) return false;
    if (!await _adoptGuestSession(result, operation)) return false;
    if (!_guestCurrent(owner, operation)) return false;
    _billing.acceptRecoveredSubscription(
      recovered: result.subscription,
      purchaseStatus: result.purchaseStatus,
      purchase: purchase,
    );
    _guestMessage = result.purchaseStatus == 'pending'
        ? 'billing.pending'
        : _billing.messageKey;
    if (!result.subscription.hasAccess) {
      await _billing.loadPlans();
      if (!_guestCurrent(owner, operation)) return false;
    }
    return result.purchaseStatus == 'verified' &&
        result.subscription.hasAccess &&
        profile?.canUseVpn == true;
  }

  /// Restores the guest who paid [purchase] with [credential], already stored
  /// as pending, for [holder] ([_leaveGuestSession]). The credential returned
  /// is the one the server accepted.
  Future<(GuestRestoreResult, String)> _restoreWithCredential(
    PlayPurchase purchase,
    String credential, {
    required GuestApiRepository api,
    required GuestCredentialStore store,
    required Object holder,
    required void Function() check,
  }) async {
    Future<GuestRestoreResult> restore(String credential) async {
      final result = await _resendPassingRefusal(
        () => api.restoreGuestSession(
          purchaseToken: purchase.purchaseToken,
          guestCredential: credential,
        ),
        check: check,
      );
      _guestSessions[holder] = _OpenedGuestSession.received(result.session);
      return result;
    }

    GuestRestoreResult result;
    try {
      result = await restore(credential);
    } on ApiFailure catch (error) {
      if (error.statusCode != 409 ||
          error.code != 'guest_credential_conflict') {
        rethrow;
      }
      check();
      // A certain owner conflict never reassigns the retained credential.
      // Persist a fresh recovery credential before the single retry. A 503,
      // lost reply or registered owner leaves the original pending pair intact.
      final fresh = credential = _newGuestCredential();
      await _stored(
        () => store.writePendingGuestCredential(fresh),
        check: check,
      );
      check();
      result = await restore(fresh);
    }
    check();
    return (result, credential);
  }

  /// The server binds a guest credential to the first device it registers, for
  /// good: once that device is removed, its sessions register no other. The
  /// purchase this phone holds then opens the same guest again behind a fresh
  /// credential, and the attempt that met [refusal] goes on with it. False once
  /// the notice says what else can be done.
  Future<bool> _rebindGuestSession(
    ApiFailure refusal, {
    required Object owner,
    required bool allowed,
    required void Function() check,
  }) async {
    var result = _GuestRecovery.denied;
    if (allowed && profile?.isGuest == true) {
      if (_guestRenewal case final renewal?) {
        // This attempt may have gone on without it. Its session retires the
        // attempt, which starts again with it.
        if (await _joinGuestRenewal(renewal, owner) ==
            _GuestRecovery.admitted) {
          return true;
        }
      }
      check();
      final userId = profile!.userId;
      result = await _renewGuestSession(
        owner: owner,
        request: (holder) =>
            _requestReboundSession(holder, userId: userId, check: check),
      );
      if (result == _GuestRecovery.admitted) return true;
      check();
    }
    if (result == _GuestRecovery.denied) {
      _noticeAccountNeeded(refusal);
    } else {
      _noticeGuestUnavailable();
    }
    return false;
  }

  /// The session of [userId] that its own purchase opens with a credential
  /// bound to no device yet. Null when this phone does not hold that purchase,
  /// or has no Google Play to give it: only a failure for now is worth another
  /// try.
  Future<(AuthSession, UserProfile)?> _requestReboundSession(
    Object holder, {
    required String userId,
    required void Function() check,
  }) async {
    final api = _guestApi;
    final store = _guestStore;
    if (api == null || store == null) return null;
    final List<PlayPurchase> purchases;
    try {
      purchases = await _billing.queryRecoveryPurchases();
    } on PlayBillingException catch (error) {
      check();
      if (const {'network', 'busy'}.contains(error.code)) rethrow;
      return null;
    }
    check();
    // As for a restoration asked by the user: never choose between owners.
    if (purchases.length != 1) return null;
    final bound = await _usableGuestCredential(store.readGuestCredential);
    check();
    var pending = await _usableGuestCredential(
      store.readPendingGuestCredential,
    );
    check();
    // One left by a lost answer is sent again: the server knows it already.
    if (pending == null || pending == bound) {
      final fresh = pending = _newGuestCredential();
      await _stored(
        () => store.writePendingGuestCredential(fresh),
        check: check,
      );
      check();
    }
    final (
      GuestRestoreResult result,
      String accepted,
    ) = await _restoreWithCredential(
      purchases.single,
      pending,
      api: api,
      store: store,
      holder: holder,
      check: check,
    );
    if (result.userId != userId || result.purchaseStatus != 'verified') {
      return null;
    }
    final next = await _readProfile(result.session.accessToken, check: check);
    check();
    if (!next.isGuest || next.userId != userId) {
      throw const ApiProtocolException();
    }
    // Kept before the session it opened: whichever write is the last one
    // done, the credential left here can open a session that registers.
    await _stored(() => store.writeGuestCredential(accepted), check: check);
    check();
    return (result.session, next);
  }

  Future<bool> _adoptGuestSession(
    GuestSessionResult result,
    SessionOperation operation, {
    bool Function()? authorizationCurrent,
    void Function()? onSessionWriteSubmitted,
  }) async {
    void check() {
      operation.check();
      if (authorizationCurrent?.call() == false) {
        throw const SessionOperationCancelled();
      }
    }

    check();
    // The server owns the expiry of the session it just delivered: a device
    // clock running ahead must not reject it (its later 401s still count).
    if (!result.isGuest) throw const ApiProtocolException();
    _issuedSession = result.session;
    final verified = await _readProfile(
      result.session.accessToken,
      check: check,
    );
    check();
    if (verified.userId != result.userId || !verified.isGuest) {
      throw const ApiProtocolException();
    }
    _withdrawAutomaticDiagnostics();
    await _sessionWrite(operation, () {
      check();
      onSessionWriteSubmitted?.call();
      return _sessionStore.writeSession(result.session, userId: result.userId);
    });
    check();
    // Automatic recovery is blocked, so only an explicit guest action admits
    // a guest now: that choice supersedes the earlier registered intent.
    _guestRecoveryBlocked = false;
    _session = result.session;
    _forgetGuestRecoveryFailure();
    final restored = await _restoreAccount(
      verificationNeeded: false,
      notify: false,
      expectedUserId: result.userId,
      authorizationCurrent: authorizationCurrent,
    );
    check();
    notifyListeners();
    return restored;
  }

  Future<bool> _refreshGuestAccount() {
    final existing = _guestRefreshTask;
    if (existing != null) {
      _guestRefreshQueued = true;
      return existing;
    }
    final done = Completer<bool>();
    _guestRefreshTask = done.future;
    unawaited(() async {
      var refreshed = false;
      try {
        do {
          _guestRefreshQueued = false;
          refreshed = await _performGuestProfileRefresh();
        } while (_guestRefreshQueued && !_disposed && profile != null);
        // Whoever asked, this read also answers the access whose own failed.
        final read = _guestAccessRead;
        if (refreshed && read?.succeeded == false) read!.succeeded = true;
        done.complete(refreshed);
      } catch (_) {
        done.complete(false);
      } finally {
        if (identical(_guestRefreshTask, done.future)) {
          _guestRefreshTask = null;
          _guestRefreshQueued = false;
        }
      }
    }());
    return done.future;
  }

  Future<bool> _performGuestProfileRefresh() async {
    final before = profile;
    final session = _identityOf(_session);
    if (_disposed || before == null || session == null || _guestRenewing) {
      return false;
    }
    final operation = _sessionOperation;
    // Both kinds of claim replace the profile but keep its user ID and
    // session. A read of the previous profile can no longer publish or end it.
    bool current() =>
        operation.isCurrent &&
        identical(_identityOf(_session), session) &&
        identical(profile, before);
    _profileReadFailure = null;
    try {
      void check() {
        if (!current()) throw const SessionOperationCancelled();
      }

      final next = await _authorized(
        (access) => _readProfile(access, check: check),
        check: check,
      );
      if (!current() || next.userId != before.userId) return false;
      if ((before.isGuest || _claimAwaitsProfile) && _isPersonal(next)) {
        // The first proof of a conversion, whose own answers were lost.
        _publishClaimedProfile(next);
        _prepareProfilesInBackground();
        notifyListeners();
        await _forgetClaimedGuest(operation);
        return operation.isCurrent && identical(profile, next);
      }
      profile = next;
      // Play also refreshes personal profiles when access changes.
      final confirmed = mayNeedEmailVerification && next.hasVerifiedEmail;
      if (next.profileRedacted || confirmed) mayNeedEmailVerification = false;
      // The profile says it: an address changed or refused elsewhere.
      if (_unconfirmedAddress(next)) mayNeedEmailVerification = true;
      _prepareProfilesInBackground();
      notifyListeners();
      if (confirmed) {
        await _safe<void>(
          _sessionWrite(operation, () async {
            if (!identical(profile, next) || mayNeedEmailVerification) return;
            await _preferences.writeVerificationNeeded(
              userId: next.userId,
              value: false,
            );
          }),
        );
        return operation.isCurrent && identical(profile, next);
      }
      return true;
    } on SessionOperationCancelled {
      return false;
    } on ApiFailure catch (error) {
      if (!current()) return false;
      _profileReadFailure = error;
      await _handleSessionFailure(error, operation);
      return false;
    }
  }

  /// A profile that proves an account's personal permissions. A redacted one
  /// proves nothing.
  bool _isPersonal(UserProfile value) =>
      !value.isGuest && value.canManageAccount && !value.profileRedacted;

  /// The server accepted this session's claim, but no personal profile has
  /// proven it yet.
  bool get _claimAwaitsProfile =>
      _claimedIdentity != null &&
      isSignedIn &&
      identical(_claimedIdentity, sessionIdentity);

  /// Access opened by the server (a verified purchase, an accepted claim)
  /// that the profile read so far does not show.
  bool get _profileAwaited =>
      isSignedIn &&
      (_claimAwaitsProfile ||
          (_billing.subscription?.hasAccess == true &&
              profile?.canUseVpn == false));

  /// Reads the awaited profile for a connection it would refuse, and says so:
  /// this account is not asked to subscribe again.
  Future<void> _readAwaitedProfile() async {
    final shown = notice = const AppNotice(
      titleKey: 'billing.title',
      messageKey: 'billing.checkingAccess',
      kind: AppNoticeKind.information,
    );
    _connectionNotice = notice;
    notifyListeners();
    await refreshGuestAccount();
    if (_disposed || !identical(notice, shown)) return;
    if (_profileAwaited && _unconfirmedAddress(profile!)) {
      // The server keeps the VPN closed until this address is confirmed.
      _setNotice(
        ApiErrorMessages.fromFailure(
          const ApiException(
            statusCode: 403,
            errorCode: 'email_verification_required',
          ),
        ),
      );
      _connectionNotice = notice;
      notifyListeners();
      return;
    }
    _connectionNotice = notice = _profileAwaited
        ? const AppNotice(
            titleKey: 'billing.title',
            messageKey: 'guest.serviceUnavailable',
          )
        : null;
    notifyListeners();
  }

  /// Ends the conversion of a guest on its first personal profile, whichever
  /// read brings it. The session, the device and the tunnel are unchanged.
  /// [byEmail]: a claim made here, whose address stays to be confirmed unless
  /// the profile says otherwise.
  void _publishClaimedProfile(UserProfile next, {bool byEmail = false}) {
    final unconfirmed = byEmail || _claimAwaitsProfile;
    _claimedIdentity = null;
    profile = next;
    mayNeedEmailVerification = unconfirmed
        ? next.emailVerified != true
        : next.emailVerified == false;
    // The account itself now says so, or answers what asked for it.
    if (notice?.messageKey == 'guest.claimSuccess' ||
        _accountNotices.contains(notice?.messageKey)) {
      notice = null;
    }
    _guestMessage = 'guest.claimSuccess';
  }

  /// A cleanup failure cannot undo an already committed conversion.
  Future<void> _forgetClaimedGuest(SessionOperation operation) async {
    final store = _guestStore;
    if (store == null) return;
    await _safe<void>(_sessionWrite(operation, store.clearGuestCredentials));
  }

  Future<bool> _claimGuestAccount({
    required String email,
    required String password,
    VoidCallback? onCredentialsAccepted,
    bool afterRenewal = false,
  }) async {
    final before = profile;
    final activeToken = token;
    final api = _guestApi;
    if (_disposed ||
        api == null ||
        before == null ||
        activeToken == null ||
        !before.canClaimAccount ||
        isGuestActionBusy ||
        isAuthenticating) {
      return false;
    }
    final owner = Object();
    final operation = _sessionOperation;
    _guestActionOwner = owner;
    _guestMessage = null;
    notifyListeners();
    void check() => _checkGuestAction(owner, operation);
    GuestClaimResult? result;
    Object? failure;
    try {
      // An account already created for this session is only read again.
      if (!_claimAwaitsProfile) {
        try {
          result = await _resendPassingRefusal(
            () => api.claimGuestAccount(
              token: activeToken,
              email: email.trim(),
              password: password,
            ),
            check: check,
          );
          if (!_guestCurrent(owner, operation)) return false;
          _claimedIdentity = sessionIdentity;
          // The account holds these credentials: the form offers them now,
          // before the profile that removes the form is shown.
          onCredentialsAccepted?.call();
        } catch (error) {
          failure = error;
        }
      }
      if (!_guestCurrent(owner, operation)) return false;
      // A lost response may follow an already committed conversion. The
      // initiator's unchanged token is the sole source of personal permissions.
      UserProfile? next;
      Object? unread;
      try {
        next = await _readProfile(activeToken, check: check);
      } catch (error) {
        unread = error;
      }
      if (!_guestCurrent(owner, operation)) return false;
      if (next != null && next.userId != before.userId) {
        throw const ApiProtocolException();
      }
      // Another read may have shown the claimed account meanwhile: this
      // older answer, or its failure, never undoes it.
      if (next == null || !_isPersonal(next)) {
        final shown = profile;
        if (shown != null && _isPersonal(shown)) next = shown;
      }
      final accepted = _claimAwaitsProfile;
      // Said whatever becomes of the profile: the account exists.
      final emailUnsent =
          result != null &&
          !result.verificationEmailSent &&
          !result.emailVerified;
      if (next != null &&
          _isPersonal(next) &&
          (accepted ||
              next.email.trim().toLowerCase() == email.trim().toLowerCase())) {
        if (!accepted) onCredentialsAccepted?.call();
        _publishClaimedProfile(next, byEmail: true);
        if (emailUnsent && mayNeedEmailVerification) {
          notice = _controllerNotice('account_created_email_unavailable');
        }
        // Claim never rewrites the session or touches keys/device/tunnel.
        await _forgetClaimedGuest(operation);
        return _guestCurrent(owner, operation);
      }
      if (accepted) {
        // The account exists. Its permissions come with its first personal
        // profile: read again now, then as for any awaited profile.
        if (next != null) profile = next;
        _guestMessage = 'guest.claimSuccess';
        notice = emailUnsent
            ? _controllerNotice('account_created_email_unavailable')
            : const AppNotice(
                titleKey: 'settings.account',
                messageKey: 'guest.claimSuccess',
                kind: AppNoticeKind.success,
              );
        scheduleMicrotask(() {
          if (!_disposed) unawaited(refreshGuestAccount());
        });
        return true;
      }
      if (unread is ApiFailure &&
          next == null &&
          (unread.statusCode == 401 || unread.code == 'unauthorized')) {
        if (afterRenewal) {
          _guestMessage = 'guest.serviceUnavailable';
          return false;
        }
        // Released first: the renewal waits for any other guest action.
        _guestActionOwner = null;
        try {
          if (!await _handleSessionFailure(unread, operation)) return false;
        } on SessionOperationCancelled {
          if (!_disposed && operation.isCurrent) {
            _guestMessage ??= 'guest.serviceUnavailable';
            notifyListeners();
          }
          return false;
        }
        return await _claimGuestAccount(
          email: email,
          password: password,
          onCredentialsAccepted: onCredentialsAccepted,
          afterRenewal: true,
        );
      }
      if (next == null) throw unread!;
      profile = next;
      if (!next.isGuest || !next.canClaimAccount) {
        _guestMessage = 'guest.loginRequired';
      } else {
        // The API has just answered: its message stays, without a probe.
        _guestFailure(
          failure ?? const ApiProtocolException(),
          fallback: 'guest.claimError',
          longLimit: true,
        );
      }
      return false;
    } on SessionOperationCancelled {
      return false;
    } catch (error) {
      // When the phone's network is the cause, it is said rather than a
      // failed creation.
      final Object cause = failure ?? error;
      final Future<String?>? network = _guestNetworkMessage(cause);
      final String? networkMessage = network == null ? null : await network;
      if (_guestCurrent(owner, operation)) {
        // Another read has shown the account while the network was checked.
        final shown = profile;
        if (shown != null && _isPersonal(shown)) return true;
        _guestFailure(
          cause,
          fallback: networkMessage ?? 'guest.claimError',
          longLimit: true,
        );
      }
      return false;
    } finally {
      if (identical(_guestActionOwner, owner)) {
        _guestActionOwner = null;
        if (!_disposed) notifyListeners();
      }
    }
  }

  void _guestBillingChanged() {
    if (_disposed) return;
    // A restore may have relayed an outstanding payment to the welcome
    // page. Further Play callbacks and signed-in restores go through Billing
    // alone. Retire that relay once the state it describes is over, and one
    // that told of a failed reading once billing has read what it could not.
    final hasAccess = _billing.subscription?.hasAccess == true;
    final relayOver =
        _billing.hasRecoveredFrom(_guestMessage) ||
        !_billing.isBusy &&
            switch (_guestMessage) {
              'billing.pending' ||
              'billing.verifying' ||
              'billing.verificationError' => !_billing.hasUnsettledPurchase,
              BillingController.playPaymentIssueMessageKey ||
              BillingController.playExistingReceiptMessageKey =>
                _guestMessage != _billing.playCheckoutBlockedMessageKey,
              // The server could not be read: over once it allows a purchase.
              'network.offline' ||
              'network.captivePortal' ||
              'network.unvalidated' ||
              'network.apiUnreachable' ||
              'network.cutByUpdate' => hasAccess || _billing.purchaseAllowed,
              'billing.inactive' ||
              'billing.restoreEmpty' ||
              'billing.restoreError' ||
              'billing.storeUnavailable' ||
              'billing.offerChanged' => hasAccess,
              'billing.restored' => !hasAccess,
              _ => false,
            };
    if (relayOver) _guestMessage = null;
    // Paid for since: a connection now waits for the profile that says so
    // ([_readAwaitedProfile]), and no longer asks to subscribe.
    final refusalOver =
        hasAccess && connectionFailure?.messageKey == 'guest.premiumRequired';
    if (refusalOver) notice = null;
    if (_syncGuestHomeAdmission() || relayOver || refusalOver) {
      scheduleMicrotask(() {
        if (!_disposed) notifyListeners();
      });
    }
    final value = profile;
    if (value == null ||
        (!value.isGuest &&
            !value.profileRedacted &&
            value.canUseVpn &&
            _billing.subscription?.provider != 'google_play')) {
      _guestAccessRead = null;
      return;
    }
    final access = _billing.subscription?.hasAccess;
    if (access == null && !_claimAwaitsProfile) return;
    final last = _guestAccessRead;
    // The same access is read again only once billing is idle, and while the
    // last read failed or its profile does not show that access yet.
    if (last != null &&
        last.access == access &&
        (last.succeeded == null ||
            _billing.isBusy ||
            (last.succeeded! && !_profileAwaited))) {
      return;
    }
    final read = _guestAccessRead = _GuestAccessRead(access);
    scheduleMicrotask(() => _readBoughtAccess(read));
  }

  /// Billing tells nothing more once it read an access: lost on the network,
  /// the read of the profile that shows it is made again by itself.
  Future<void> _readBoughtAccess(_GuestAccessRead read) async {
    for (var sent = 0; !_disposed; sent++) {
      read.succeeded = null;
      final succeeded = await refreshGuestAccount();
      read.succeeded = succeeded;
      if (succeeded ||
          sent == VpnAppController._resendPauses.length ||
          _profileReadFailure is! ApiNetworkException ||
          !_profileAwaited) {
        return;
      }
      await _migrationDelay(VpnAppController._resendPauses[sent]);
      // Billing, refreshed meanwhile, had it read at once.
      if (!identical(read, _guestAccessRead)) return;
    }
  }

  void _invalidateGuestResume() {
    // Termination invalidates the session scope first. A new login must not
    // wait for the abandoned lookup; its old callback still owns that scope.
    _guestResumeTask = null;
  }

  Future<_GuestRecovery> _resumeGuestSession(
    SessionOperation operation, {
    AuthSession? previous,
  }) {
    // A registered intent whose opt-out could not be committed yet.
    if (_guestRecoveryBlocked) return Future.value(_GuestRecovery.refused);
    if (isAuthenticating) return Future.value(_GuestRecovery.busy);
    final existing = _guestResumeTask;
    if (existing != null) return existing;
    if (profile?.isGuest == false) return Future.value(_GuestRecovery.refused);
    if (_guestActionOwner != null) return Future.value(_GuestRecovery.busy);
    final done = Completer<_GuestRecovery>();
    _guestResumeTask = done.future;
    _ensureAnonymousGuestScope();
    final activeOperation = operation.isCurrent ? operation : _sessionOperation;
    unawaited(() async {
      try {
        done.complete(
          await _performGuestResume(activeOperation, previous: previous),
        );
      } on SessionOperationCancelled {
        done.complete(_GuestRecovery.refused);
      } catch (_) {
        done.complete(_GuestRecovery.refused);
      } finally {
        if (identical(_guestResumeTask, done.future)) {
          _guestResumeTask = null;
          if (!_disposed) notifyListeners();
        }
      }
    }());
    return done.future;
  }

  Future<_GuestRecovery> _performGuestResume(
    SessionOperation operation, {
    AuthSession? previous,
  }) async {
    final api = _guestApi;
    final store = _guestStore;
    if (api == null ||
        store == null ||
        _disposed ||
        sessionTermination != null) {
      return _GuestRecovery.refused;
    }
    if (isAuthenticating || _guestRenewing) return _GuestRecovery.busy;
    final originalSession = _session;
    final originalUserId = profile?.userId;
    final authenticationGeneration = _authenticationGeneration;
    final holder = Object();
    AuthSession? candidateSession;
    String? candidateUserId;
    var sessionWriteSubmitted = false;
    bool authorizationCurrent() {
      final currentUserId = profile?.userId;
      // Admission may replace its own session and profile, never another one.
      return !_disposed &&
          !isAuthenticating &&
          authenticationGeneration == _authenticationGeneration &&
          sessionTermination == null &&
          identical(operation, _sessionOperation) &&
          operation.isCurrent &&
          (identical(_session, originalSession) ||
              (candidateSession != null &&
                  identical(_session, candidateSession))) &&
          (currentUserId == null ||
              currentUserId == originalUserId ||
              currentUserId == candidateUserId);
    }

    void check() {
      operation.check();
      if (!authorizationCurrent()) throw const SessionOperationCancelled();
    }

    Future<void> reconcileSubmittedWrite() async {
      // A submitted write can commit before cancellation or a late exception.
      // A logout or a newer account owns its own cleanup; never purge it.
      // This abandoned automatic admission only erases what it may have
      // committed: it is neither an expiry nor a logout, so automatic
      // recovery, its message and any Retry-After delay are kept.
      final currentUserId = profile?.userId;
      if (sessionWriteSubmitted &&
          !_disposed &&
          operation.isCurrent &&
          identical(operation, _sessionOperation) &&
          sessionTermination == null &&
          (identical(_session, originalSession) ||
              identical(_session, candidateSession)) &&
          (currentUserId == null ||
              currentUserId == originalUserId ||
              currentUserId == candidateUserId)) {
        final adopted = identical(_session, candidateSession);
        await _terminateSession(abandoned: true);
        if (adopted) {
          unawaited(_logoutRemotely(candidateSession!.accessToken));
        }
      }
    }

    // A committed candidate whose restoration failed stays pending; anything
    // else (a 401 already ended it) is refused.
    _GuestRecovery restorationOutcome(bool restored) => restored
        ? _GuestRecovery.admitted
        : candidateSession != null &&
              identical(_session, candidateSession) &&
              sessionTermination == null
        ? _GuestRecovery.pending
        : _GuestRecovery.refused;

    check();
    if (_guestRenewalHeld) {
      _guestRecoveryDeferral = _GuestRecoveryDeferral(previous);
      return _GuestRecovery.deferred;
    }
    _guestRecoveryDeferral = null;
    try {
      if (!await store.readGuestAutoResume()) return _GuestRecovery.refused;
      check();
      final credential = await store.readGuestCredential();
      check();
      if (credential == null) return _GuestRecovery.refused;
      final result = await _openGuestSession(holder, credential, check: check);
      check();
      candidateSession = result.session;
      candidateUserId = result.userId;
      _issuedSession = result.session;
      if (previous != null && _sessionStore is GuestSessionRenewalStore) {
        final next = await _readProfile(
          result.session.accessToken,
          check: check,
        );
        check();
        if (!next.isGuest || next.userId != result.userId) {
          throw const ApiProtocolException();
        }
        await _sessionWrite(operation, () {
          check();
          sessionWriteSubmitted = true;
          return (_sessionStore as GuestSessionRenewalStore)
              .replaceGuestSession(result.session, userId: result.userId);
        });
        check();
        _session = result.session;
        _forgetGuestRecoveryFailure();
        return restorationOutcome(
          await _restoreAccount(
            notify: false,
            expectedUserId: result.userId,
            authorizationCurrent: authorizationCurrent,
          ),
        );
      }
      return restorationOutcome(
        await _adoptGuestSession(
          result,
          operation,
          authorizationCurrent: authorizationCurrent,
          onSessionWriteSubmitted: () => sessionWriteSubmitted = true,
        ),
      );
    } on SessionOperationCancelled {
      await reconcileSubmittedWrite();
      rethrow;
    } catch (error) {
      final Future<String?>? network = _guestNetworkMessage(error);
      final String? networkMessage = network == null ? null : await network;
      if (!authorizationCurrent()) {
        await reconcileSubmittedWrite();
        return _GuestRecovery.refused;
      }
      // Published first: an abandoned admission's purge keeps this message.
      _guestFailure(
        error,
        fallback: networkMessage ?? 'guest.serviceUnavailable',
        renewal: true,
      );
      if (!sessionWriteSubmitted &&
          (_isTransientFailure(error) || _answeredByNetwork(error))) {
        _guestRecoveryDeferral = _GuestRecoveryDeferral(previous);
        return _GuestRecovery.deferred;
      }
      await reconcileSubmittedWrite();
      return _GuestRecovery.refused;
    } finally {
      _leaveGuestSession(holder);
    }
  }

  /// Attempts again the recovery a temporary failure deferred for the current
  /// session, and says what this attempt met. Only the user's own retry
  /// ([asked]) ends a session whose recovery is refused, and never the tunnel
  /// still running behind it: the page keeps Disconnect and that retry.
  Future<void> _retryGuestRecovery({required bool asked}) async {
    // The server's own delay is not over: what it caused is still shown.
    if (_guestRenewalHeld) return;
    final operation = _sessionOperation;
    final previous = _session;
    final recovery = await _resumeGuestSession(operation, previous: previous);
    if (_disposed ||
        previous == null ||
        isAuthenticating ||
        !identical(_session, previous) ||
        !operation.isCurrent) {
      return;
    }
    if (recovery == _GuestRecovery.refused) {
      if (!asked || !_noTunnelRunning) {
        _guestRecoveryDeferral = _GuestRecoveryDeferral(previous);
      }
      return _settleDeniedGuest(asked: asked);
    }
    _noticeGuestUnavailable();
  }

  /// Nothing can renew the guest session any more. A command of the user
  /// ([asked]) ends it as an expiry; otherwise, or while a tunnel still runs
  /// behind it, its end is only said.
  Future<void> _settleDeniedGuest({required bool asked}) async {
    if (asked && _noTunnelRunning) return _terminateSession(expired: true);
    _showSessionExpiredNotice();
    _guestRecoveryNotice = notice;
    notifyListeners();
  }

  /// Waits for a guest token renewal in flight before a command captures the
  /// session operation: that renewal retires it, and the command would be
  /// given up without a word. False once the session ended or was replaced.
  Future<bool> _afterGuestRenewal() async {
    final lineage = _sessionOperation.lineage;
    await _guestRenewal?.task;
    return !_disposed &&
        _sessionOperation.isCurrent &&
        identical(_sessionOperation.lineage, lineage);
  }

  /// Renews the session [work] on this device's identity needs, or waits for
  /// the renewal in flight. The work shows meanwhile, but does not own the
  /// identity yet: that renewal would be refused. False once it cannot go on.
  Future<bool> _renewedForIdentityWork(_IdentityMutation work) async {
    if (_identityAwaiting != null) return false;
    _identityAwaiting = work;
    notifyListeners();
    try {
      if (_guestRenewal != null && !await _afterGuestRenewal()) return false;
      return !_accessDueForRenewal || await _renewAccessForOperation();
    } finally {
      _identityAwaiting = null;
      if (!_disposed) notifyListeners();
    }
  }

  /// A guest renewal replaces the session operation before activation starts.
  /// Keep the tap bound to its lineage and cancellable through the store write.
  /// One already in flight for another request is joined.
  Future<bool> _renewGuestForConnection({required bool allowCache}) async {
    if (isConnecting || isIdentityBusy || isDisconnecting) return false;
    final lineage = _sessionOperation.lineage;
    final epoch = ++_networkAttemptEpoch;
    final owner = _beginConnectionWork();
    _tunnelAttemptOwner = owner;
    bool current() =>
        !_disposed &&
        _sessionOperation.isCurrent &&
        identical(_sessionOperation.lineage, lineage) &&
        _networkAttemptEpoch == epoch;
    var denied = false;
    notifyListeners();
    try {
      if (!current()) return false;
      final joined = _guestRenewal != null;
      final request = _renewGuestSession(owner: owner);
      final renewal = _guestRenewal;
      if (allowCache && renewal != null && !await renewal.answered) {
        if (!current()) return false;
        if (await _guestConnectsFromCache(silent: true) &&
            current() &&
            identical(renewal, _guestRenewal)) {
          renewal.overtakenBy = owner;
          unawaited(request.then(_settleOvertakenRenewal(lineage)));
          return true;
        }
      }
      var result = await request;
      if (!current()) return false;
      if (joined &&
          result == _GuestRecovery.deferred &&
          _guestSessionNearExpiry) {
        // It may have been sent through the tunnel stopped since.
        result = await _renewGuestSession(owner: owner);
        if (!current()) return false;
      }
      denied = result == _GuestRecovery.denied && _guestSessionNearExpiry;
      if (result != _GuestRecovery.admitted &&
          _guestSessionNearExpiry &&
          !denied) {
        final cached = allowCache && await _guestConnectsFromCache();
        if (!current()) return false;
        if (!cached) {
          _noticeGuestUnavailable();
          return false;
        }
      }
    } finally {
      if (identical(owner, _connectionOwner)) {
        _releaseConnectionWork();
        notifyListeners();
      }
    }
    if (!denied) return current();
    await _settleDeniedGuest(asked: true);
    return false;
  }

  /// What becomes of a refusal that comes once the connection went on without
  /// waiting for it. That connection ends with the session as long as it has
  /// established nothing: it would end up connected with a refused access. A
  /// tunnel already up is only told about.
  void Function(_GuestRecovery) _settleOvertakenRenewal(Object lineage) =>
      (result) {
        if (_disposed ||
            result != _GuestRecovery.denied ||
            !_sessionOperation.isCurrent ||
            !identical(_sessionOperation.lineage, lineage) ||
            !_guestSessionNearExpiry) {
          return;
        }
        unawaited(
          isConnecting && !isConnected && !tunnelState.isReconnecting
              ? _terminateSession(expired: true)
              : _settleDeniedGuest(asked: false),
        );
      };

  /// Waits for the [renewal] in flight. The connection of [owner] that went on
  /// without it needs it after all: it is no longer waited for in return.
  Future<_GuestRecovery> _joinGuestRenewal(
    _GuestRenewal renewal,
    Object? owner,
  ) {
    if (renewal.overtakenBy != null && identical(renewal.overtakenBy, owner)) {
      renewal.overtakenBy = null;
      _connectionReleased?.complete();
      _connectionReleased = null;
    }
    return renewal.task;
  }

  /// [owner] is the connection or identity work whose request was refused: it
  /// hands its session over to the renewal and is released if it succeeds. A
  /// Google conversion does the same, but keeps the guest it converts.
  /// [request] obtains the new session otherwise than with the credential in
  /// use, for the holder it is given ([_leaveGuestSession]).
  Future<_GuestRecovery> _renewGuestSession({
    Object? owner,
    Future<(AuthSession, UserProfile)?> Function(Object holder)? request,
  }) {
    final existing = _guestRenewal;
    if (existing != null) return _joinGuestRenewal(existing, owner);
    final done = Completer<_GuestRecovery>();
    final attempt = _GuestRenewal(done.future);
    _guestRenewal = attempt;
    unawaited(() async {
      try {
        done.complete(
          await _performGuestSessionRenewal(attempt, owner, request),
        );
      } catch (_) {
        done.complete(_GuestRecovery.refused);
      } finally {
        if (identical(_guestRenewal, attempt)) {
          _guestRenewal = null;
        }
      }
    }());
    return done.future;
  }

  /// A guest session lasts 30 days. It is renewed this long before its end,
  /// in the background, at startup and on return to the app: the VPN comes
  /// back by itself (a restart, another network) only behind a session.
  static const Duration _guestRenewalLead = Duration(days: 10);

  /// Not while a tunnel starts, stops or recovers: its request would be lost
  /// in it, or its write would wait for it.
  bool get _guestRenewsAhead =>
      !isConnecting &&
      !isDisconnecting &&
      !isAuthenticating &&
      _connectionOwner == null &&
      _identityMutation == null &&
      _guestActionOwner == null &&
      !_googleAuth.hasPendingIntent &&
      (isConnected || tunnelState.phase == VpnRuntimePhase.idle);

  /// Renews the guest session well before its end. The new token is adopted
  /// in place: the server keeps the former one until its own end, so nothing
  /// in flight is cancelled and no button waits. A failure shows and changes
  /// nothing: another return to the app tries again, and the renewal needed
  /// at the end of the session keeps its own rules.
  void _renewGuestAhead() {
    final AuthSession? session = _session;
    if (_disposed || session == null || profile?.isGuest != true) return;
    final DateTime now = DateTime.now();
    // Delivered to this process: only a device clock far ahead, or days spent
    // in it, make it look short.
    if (identical(session, _issuedSession)) {
      _guestAheadAfter ??= now.add(const Duration(days: 1));
    }
    if (_guestAheadPending ||
        !session.expiresAt.isAfter(now) ||
        session.expiresAt.isAfter(now.add(_guestRenewalLead)) ||
        (_guestAheadAfter?.isAfter(now) ?? false) ||
        _guestRenewalHeld ||
        _guestRetryDelay != null ||
        _guestRenewal != null ||
        !_guestRenewsAhead) {
      return;
    }
    _guestAheadPending = true;
    unawaited(() async {
      try {
        await _performGuestRenewalAhead(session);
        _guestAheadAfter = DateTime.now().add(const Duration(days: 1));
      } on SessionOperationCancelled {
        // Something else owns the session, or this moment: a later return.
      } catch (error) {
        final seconds = error is ApiFailure ? error.retryAfterSeconds : null;
        _guestAheadAfter = DateTime.now().add(
          _isTransientFailure(error) || _answeredByNetwork(error)
              ? Duration(
                  seconds: min(
                    max(seconds ?? 0, 600),
                    ApiRetryAfter.maximumSeconds,
                  ),
                )
              : const Duration(days: 1),
        );
      } finally {
        _guestAheadPending = false;
      }
    }());
  }

  Future<void> _performGuestRenewalAhead(AuthSession session) async {
    final operation = _sessionOperation;
    final identity = _identityOf(session)!;
    final userId = profile!.userId;
    void check() {
      operation.check();
      // A claim made meanwhile binds the account to the former token.
      if (_disposed ||
          !identical(_session, session) ||
          profile?.isGuest != true ||
          !_guestRenewsAhead) {
        throw const SessionOperationCancelled();
      }
    }

    final renewal = _sessionStore;
    if (renewal is! GuestSessionRenewalStore) return;
    final holder = Object();
    var submitted = false;
    try {
      final delivered = await _requestGuestSession(
        holder,
        userId: userId,
        check: check,
      );
      if (delivered == null) return;
      _guestAheadStoring = true;
      await _sessionWrite(operation, () {
        check();
        submitted = true;
        return (renewal as GuestSessionRenewalStore).replaceGuestSession(
          delivered.$1,
          userId: userId,
        );
      });
      operation.check();
      _issuedSession = delivered.$1;
      _adoptRenewal(
        identity,
        SessionRenewal(renewable: false, session: delivered.$1),
      );
    } finally {
      // A refused write applies all the same until this process ends, and the
      // next one the storage accepts saves it. Another operation replaces or
      // erases it.
      _leaveGuestSession(holder, stored: submitted && operation.isCurrent);
      if (_guestAheadStoring) {
        _guestAheadStoring = false;
        if (!_disposed) {
          // An access bought meanwhile could not read its profile.
          _guestBillingChanged();
          notifyListeners();
        }
      }
    }
  }

  /// The session this device's durable credential obtains for [holder]
  /// ([_leaveGuestSession]), and its profile read with it. Null without a
  /// credential whose recovery is enabled.
  Future<(AuthSession, UserProfile)?> _requestGuestSession(
    Object holder, {
    required String userId,
    required void Function() check,
  }) async {
    final api = _guestApi;
    final store = _guestStore;
    if (api == null || store == null) return null;
    if (!await store.readGuestAutoResume()) return null;
    check();
    final credential = await store.readGuestCredential();
    check();
    if (credential == null) return null;
    final result = await _openGuestSession(holder, credential, check: check);
    check();
    final next = await _readProfile(result.session.accessToken, check: check);
    check();
    if (!next.isGuest || next.userId != userId || result.userId != userId) {
      throw const ApiProtocolException();
    }
    return (result.session, next);
  }

  Future<_GuestRecovery> _performGuestSessionRenewal(
    _GuestRenewal attempt,
    Object? owner,
    Future<(AuthSession, UserProfile)?> Function(Object holder)? request,
  ) async {
    final before = profile;
    final renewal = _sessionStore;
    if (_disposed ||
        before?.isGuest != true ||
        renewal is! GuestSessionRenewalStore) {
      return _GuestRecovery.refused;
    }
    bool ownedByOther(Object? current) =>
        current != null && !identical(current, owner);
    if (_isAuthenticating ||
        (_googleAuth.hasPendingIntent &&
            (owner == null || !identical(owner, _googleGuestOwner))) ||
        ownedByOther(_guestActionOwner) ||
        ownedByOther(_connectionOwner) ||
        ownedByOther(_identityMutation) ||
        (isConnecting && _connectionOwner == null)) {
      return _GuestRecovery.busy;
    }
    // The server's Retry-After delay owns the next attempt (A13-dart-vpn-02).
    if (_guestRetryDelay != null || _guestRenewalHeld) {
      return _GuestRecovery.deferred;
    }
    final oldOperation = _sessionOperation;
    attempt.renewing = true;
    try {
      final delivered = request == null
          ? await _requestGuestSession(
              attempt,
              userId: before!.userId,
              check: oldOperation.check,
            )
          : await request(attempt);
      if (delivered == null) return _GuestRecovery.denied;
      while (attempt.overtakenBy != null &&
          identical(attempt.overtakenBy, _connectionOwner)) {
        await (_connectionReleased ??= Completer<void>()).future;
      }
      oldOperation.check();
      final (AuthSession session, UserProfile next) = delivered;
      // The server owns the expiry of the session it just delivered.
      _issuedSession = session;
      final migration = locationMigration;
      // Retire old authorizations before committing the new token. Late 401
      // responses and old writes can no longer end this renewed session. The
      // connection or identity work of the retired operation is released with
      // them: the owner that handed its session over, and any work started
      // meanwhile, which can no longer release itself.
      oldOperation.invalidate();
      _invalidateListRefreshes();
      _resetMigration();
      // Keep Cancel available while the replacement is being stored. A new
      // command admitted after cancellation owns its own progress.
      final retiringOwner = _connectionOwner;
      _identityMutation = null;
      _sessionOperation = SessionOperation(lineage: oldOperation.lineage);
      final operation = _sessionOperation;
      await _sessionWrite(
        operation,
        () => (renewal as GuestSessionRenewalStore).replaceGuestSession(
          session,
          userId: before!.userId,
        ),
      );
      operation.check();
      _session = session;
      profile = next;
      _forgetGuestRecoveryFailure();
      // Not once given up while the session was being stored.
      final handedOver =
          retiringOwner != null && identical(retiringOwner, _connectionOwner);
      if (handedOver) _releaseConnectionWork();
      _noticeClockAhead(session);
      _revocationOperation = _identityScope(currentDeviceId);
      _revocationTask = null;
      final context = _migrationScope();
      context.value = migration;
      // As at the account's restoration: followed only while no tunnel runs
      // (a VPN host kept without one runs none), else by itself once that
      // tunnel no longer runs ([_followMigrationHeldByTunnel]);
      // [resumeLocationMigration] stops one when asked.
      // The connection that gave its session up is retried, and follows the
      // migration itself: followed from here too, neither would go on.
      if (migration?.status.isPending == true) {
        final retried =
            handedOver &&
            identical(retiringOwner, owner) &&
            !identical(retiringOwner, _migrationFollowOwner);
        if (!retried && VpnAppController._leavesNoTunnel(tunnelState)) {
          unawaited(_followLocationMigration(context, refreshFirst: true));
        } else {
          _holdMigrationFollow(context);
        }
      }
      notifyListeners();
      return _GuestRecovery.admitted;
    } on SessionOperationCancelled {
      return _GuestRecovery.refused;
    } catch (error) {
      final Future<String?>? network = _guestNetworkMessage(error);
      final String? networkMessage = network == null ? null : await network;
      if (_disposed ||
          !_sessionOperation.isCurrent ||
          !identical(oldOperation.lineage, _sessionOperation.lineage)) {
        return _GuestRecovery.refused;
      }
      _guestFailure(
        error,
        fallback: networkMessage ?? 'guest.serviceUnavailable',
        renewal: true,
      );
      if (!oldOperation.isCurrent &&
          _session != null &&
          profile?.userId == before?.userId) {
        // The server has just delivered a session: storing it failed, nothing
        // expired. The write may have committed; it is erased as for any
        // abandoned admission, with its recovery and this message kept.
        await _terminateSession(abandoned: true);
        return _GuestRecovery.refused;
      }
      // Before the commit point nothing changed: a temporary failure keeps
      // the session, which a later request renews.
      if (_refusedByServer(error)) return _GuestRecovery.denied;
      return oldOperation.isCurrent &&
              (_isTransientFailure(error) || _answeredByNetwork(error))
          ? _GuestRecovery.deferred
          : _GuestRecovery.refused;
    } finally {
      attempt.renewing = false;
      _leaveGuestSession(attempt);
      if (!_disposed) {
        // An access bought meanwhile could not read its profile.
        _guestBillingChanged();
        notifyListeners();
      }
    }
  }

  Future<bool> _signInSeparately({
    required String email,
    required String password,
    VoidCallback? onCredentialsAccepted,
  }) async {
    if (_disposed ||
        isAuthenticating ||
        isGuestActionBusy ||
        sessionTermination != null ||
        isIdentityBusy ||
        isConnecting) {
      return false;
    }
    final operation = _sessionOperation;
    final owner = _beginAuthentication();
    AuthSession? received;
    notice = null;
    notifyListeners();
    try {
      void check() {
        operation.check();
        if (!_ownsAuthentication(owner)) {
          throw const SessionOperationCancelled();
        }
      }

      final candidate = await _resendPassingRefusal(
        () => _api.login(email: email, password: password),
        check: check,
      );
      received = candidate;
      check();
      final candidateProfile = await _readProfile(
        candidate.accessToken,
        check: check,
      );
      operation.check();
      if (!_ownsAuthentication(owner)) return false;
      if (candidateProfile.isGuest ||
          candidateProfile.profileRedacted ||
          !candidateProfile.canManageAccount) {
        throw const ApiProtocolException();
      }
      // Accepted: the form offers these credentials while it is still shown.
      // Ending the guest session below replaces the whole screen, the form
      // with it, long before this returns.
      onCredentialsAccepted?.call();
      // Explicit separate login. Validate first so an invalid password never
      // discards the usable guest's purchase or live VPN session.
      await _signOut(authenticationOwner: owner);
      if (!_ownsAuthentication(owner) || sessionTermination != null) {
        return false;
      }
      _sessionOperation.invalidate();
      _openSessionScope();
      final admissionOperation = _sessionOperation;
      try {
        final restored = await _setSession(
          candidate,
          verificationNeeded: false,
          authorizationCurrent: () => _ownsAuthentication(owner),
        );
        if (!_ownsAuthentication(owner) ||
            !admissionOperation.isCurrent ||
            !identical(admissionOperation, _sessionOperation)) {
          return false;
        }
        notifyListeners();
        return restored;
      } on NativeVpnException catch (error) {
        // An interrupted first write can leave candidate material in native
        // storage. Clean it only while this admission still owns the session.
        if (_ownsAuthentication(owner) &&
            admissionOperation.isCurrent &&
            identical(admissionOperation, _sessionOperation)) {
          await _handleInitialSessionWriteFailure(error);
        }
        return false;
      }
    } on SessionOperationCancelled {
      return false;
    } on ApiFailure catch (error) {
      if (_ownsAuthentication(owner)) {
        _setApiFailureNotice(error, longLimit: true);
      }
      return false;
    } catch (error) {
      if (_ownsAuthentication(owner)) {
        _guestFailure(error, fallback: 'guest.serviceUnavailable');
      }
      return false;
    } finally {
      if (_ownsAuthentication(owner)) {
        _finishAuthentication(owner);
        notifyListeners();
      }
      _logoutUnlessAdopted(received);
    }
  }
}
