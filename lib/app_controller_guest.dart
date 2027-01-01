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

  /// Billing that joined this attempt propagates its actual refusal.
  ApiFailure? failure;

  /// False once it stayed silent for as long as a connection that does not
  /// need the API waits for it, whenever that connection was asked for.
  final Future<bool> answered;

  /// The connection that started without it, or still reads what it starts
  /// from: its new session, which would retire that connection, waits for its
  /// end.
  Object? overtakenBy;
}

/// A caller joins a pending resume or renewal. Termination detaches it
/// immediately, so its completion can never release a later operation.
final class _GuestRecoveryWork {
  _GuestRecoveryWork(this._changed) : retry = GuestRetry(_changed);

  final VoidCallback _changed;
  final GuestRetry retry;
  bool get retryPending => retry.actionsHeld || retry.renewalHeld;

  // A registered intent whose opt-out could not be committed blocks any
  // automatic admission until a durable opt-out or an explicit admission.
  bool _blocked = false;
  bool get blocked => _blocked;
  void blockResume() => _blocked = true;
  void allowResume() => _blocked = false;

  // A temporary failure is retryable for the exact session that saw it.
  // A failure without a session also needs a retry, distinct from no failure.
  ({AuthSession? session})? _deferred;
  bool deferredFor(AuthSession? session) =>
      _deferred != null && identical(_deferred!.session, session);
  _GuestRecovery defer(AuthSession? session) {
    _deferred = (session: session);
    return _GuestRecovery.deferred;
  }

  void clearDeferral() => _deferred = null;
  DateTime? retryAfter(AuthSession? session) =>
      retry.retryAfter(recoveryDeferred: deferredFor(session));

  void forget() {
    clearDeferral();
    retry.clear();
  }

  Future<_GuestRecovery>? _resume;
  _GuestRenewal? _renewal;
  bool get resuming => _resume != null;
  _GuestRenewal? get renewal => _renewal;

  void invalidateResume() => _resume = null;
  void invalidateRenewal() => _renewal = null;

  Future<_GuestRecovery> resume({
    required bool personalAccount,
    required bool actionPending,
    required Future<_GuestRecovery> Function() run,
  }) {
    final existing = _resume;
    if (existing != null) return existing;
    if (personalAccount) return Future.value(_GuestRecovery.refused);
    if (actionPending) return Future.value(_GuestRecovery.busy);
    final done = Completer<_GuestRecovery>();
    _resume = done.future;
    unawaited(
      _complete(done, run, () {
        if (!identical(_resume, done.future)) return;
        _resume = null;
        _changed();
      }),
    );
    return done.future;
  }

  Future<_GuestRecovery> renew({
    required Future<_GuestRecovery> Function(_GuestRenewal attempt) join,
    required Future<_GuestRecovery> Function(_GuestRenewal attempt) run,
  }) {
    final existing = _renewal;
    if (existing != null) return join(existing);
    final done = Completer<_GuestRecovery>();
    final attempt = _renewal = _GuestRenewal(done.future);
    unawaited(
      _complete(done, () => run(attempt), () {
        if (identical(_renewal, attempt)) _renewal = null;
      }),
    );
    return done.future;
  }

  Future<void> _complete(
    Completer<_GuestRecovery> done,
    Future<_GuestRecovery> Function() run,
    void Function() release,
  ) async {
    try {
      done.complete(await run());
    } catch (_) {
      done.complete(_GuestRecovery.refused);
    } finally {
      release();
    }
  }
}

/// The welcome page can relay messages from recovery, Play or a claim.
/// A recovery only removes its own message and its own notice. A later
/// action may have replaced either one without replacing the other.
final class _GuestMessages {
  String? message;
  String? _recoveryMessage;
  AppNotice? _recoveryNotice;
  bool _networkPresent = false;

  void showRecovery(String? key) => _recoveryMessage = message = key;

  AppNotice? track(AppNotice? notice) => _recoveryNotice = notice;
  bool owns(AppNotice? notice) =>
      notice != null && identical(notice, _recoveryNotice);

  void resolved() {
    if (message == _recoveryMessage) message = null;
    _recoveryNotice = null;
    _recoveryMessage = null;
  }

  void clear() {
    message = null;
    resolved();
  }

  bool get networkPresent => _networkPresent;

  String? observeNetwork(NetworkReachability? reachability) {
    final (present, key) = switch (reachability) {
      NetworkReachability.online ||
      NetworkReachability.unvalidated => (true, 'guest.apiUnreachable'),
      NetworkReachability.offline => (false, 'guest.networkOffline'),
      NetworkReachability.captive => (false, 'guest.captivePortal'),
      NetworkReachability.unknown || null => (false, null),
    };
    _networkPresent = present;
    return key;
  }

  /// The guest network message last shown, for the notices that repeat it.
  String? get networkKey => switch (message) {
    'guest.networkOffline' ||
    'guest.captivePortal' ||
    'guest.apiUnreachable' ||
    'network.cutByUpdate' => message,
    _ => null,
  };

  static const _unsettledMessages = {
    'billing.pending',
    'billing.verifying',
    'billing.verificationError',
  };

  /// The welcome page only sees the relay. Keep a purchase's next step
  /// current until it settles, without replacing an unrelated guest message.
  bool syncBillingRelay(BillingController billing) {
    if (!billing.isBusy && _unsettledMessages.contains(message)) {
      final next = billing.unsettledMessageKey;
      if (next == message) return false;
      message = next;
      return true;
    }
    final hasAccess = billing.subscription?.hasAccess == true;
    final relayOver =
        billing.hasRecoveredFrom(message) ||
        !billing.isBusy &&
            switch (message) {
              BillingController.playPaymentIssueMessageKey ||
              BillingController.playExistingReceiptMessageKey =>
                message != billing.playCheckoutBlockedMessageKey,
              // The server could not be read: over once it allows a purchase.
              'network.offline' ||
              'network.captivePortal' ||
              'network.unvalidated' ||
              'network.apiUnreachable' ||
              'network.cutByUpdate' => hasAccess || billing.purchaseAllowed,
              'billing.inactive' ||
              'billing.restoreEmpty' ||
              'billing.restoreError' ||
              'guest.restoreError' ||
              'billing.purchaseError' ||
              'billing.storeUnavailable' ||
              'billing.offerChanged' => hasAccess,
              'billing.restored' => !hasAccess,
              _ => false,
            };
    if (relayOver) message = null;
    return relayOver;
  }
}

/// An explicit guest purchase or restoration. [operation] changes when a
/// technical guest gives way to the guest that paid.
class _GuestPurchaseAction {
  _GuestPurchaseAction(this.operation);
  SessionOperation operation;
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
        !_guestAccount.activateHome(
          value,
          _billing.subscription,
          hasDevice: currentDeviceId != null,
        )) {
      return false;
    }
    final store = _sessionStore;
    if (store is GuestOnboardingStore && _sessionOperation.isCurrent) {
      // This UI marker grants no VPN rights. A valid subscription can
      // reconstruct it on the next launch even if local persistence fails.
      _stored(
        () => (store as GuestOnboardingStore).writeGuestOnboardingCompleted(
          userId: value.userId,
        ),
        check: _sessionOperation.check,
      ).ignore();
    }
    return true;
  }

  /// Whether [userId] was given the home before, false too while the storage
  /// refuses to tell: [_rereadGuestHome] asks again.
  Future<bool> _readGuestHome(String userId) async {
    final store = _sessionStore;
    if (store is! GuestOnboardingStore) return false;
    final account = _guestAccount;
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
      account.finishHomeRead(retryFor: unread);
    }
    return false;
  }

  Future<void> _rereadGuestHome() async {
    final account = _guestAccount;
    final userId = account.unreadHome;
    if (userId == null || !await _readGuestHome(userId)) return;
    if (_disposed ||
        !identical(account, _guestAccount) ||
        profile?.userId != userId) {
      return;
    }
    account.rememberHome(userId);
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
        _ending.task == null &&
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
  Future<String?>? _guestReachabilityMessage(ApiFailure error) =>
      _reachabilityProbe(error)?.then(_guestMessages.observeNetwork);

  /// The same, or the advice of [_restartAdviceOr] in its place.
  Future<String?>? _guestNetworkMessage(Object error) => error is ApiFailure
      ? _restartAdviceOr(error, _guestReachabilityMessage(error))
      : null;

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
    final ProtocolPreference preference = effectiveProtocolPreference;
    if (session == null ||
        !session.expiresAt.isAfter(DateTime.now()) ||
        !_guestMessages.networkPresent ||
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
    notice = _guestMessages.track(
      AppNotice(
        titleKey: 'billing.title',
        messageKey: _guestMessages.networkKey ?? 'guest.serviceUnavailable',
      ),
    );
  }

  /// A guest session was delivered: any unrelated notice or message stays.
  void _forgetGuestRecoveryFailure() {
    if (_guestMessages.owns(notice)) notice = null;
    _guestMessages.resolved();
    _guestRecovery.retry.clearRenewal();
  }

  /// A redirection, a 511 or a page outside the contract: a captive portal or
  /// a proxy answered instead of the API, which has refused nothing.
  bool _answeredByNetwork(Object error) =>
      error is ApiFailure &&
      error.statusCode != null &&
      ApiErrorMessages.networkFailure(error);

  bool _temporaryGuestFailure(Object error) =>
      _isTransientFailure(error) || _answeredByNetwork(error);

  /// The API itself said no: neither a failure for now, nor an answer that
  /// could not be read.
  bool _refusedByServer(Object error) =>
      error is ApiFailure &&
      error.statusCode != null &&
      !_temporaryGuestFailure(error);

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
    final message = switch (error) {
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
    if (renewal) {
      _guestMessages.showRecovery(message);
    } else {
      _guestMessages.message = message;
    }
    if (error is ApiFailure &&
        error.statusCode != null &&
        _isTransientFailure(error)) {
      _guestRecovery.retry.hold(error.retryAfterSeconds ?? 5, renewal: renewal);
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
    if (!full && gone) _inventory.requireAccount(_deviceEpoch);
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

  /// Resume and renewal share the device's credential only while automatic
  /// recovery is enabled. Keep the session held until [_leaveGuestSession].
  Future<GuestSessionResult?> _openGuestSession(
    Object holder,
    GuestCredentialStore store, {
    required void Function() check,
  }) async {
    if (!await store.readGuestAutoResume()) return null;
    check();
    final credential = await store.readGuestCredential();
    check();
    if (credential == null) return null;
    return _guestSessions.open(
      holder,
      credential,
      request: (current) => _resendPassingRefusal(
        () => _guestApi!.createGuestSession(guestCredential: credential),
        check: current,
      ),
      check: check,
      refused: _refusedByServer,
      pause: () => _migrationDelay(VpnAppController._resendPauses.first),
    );
  }

  /// [holder] is done with the session it received. The last one to leave a
  /// session nobody adopted ends it at the server, unless the storage may
  /// still hold it ([stored]): the next launch would open with it.
  void _leaveGuestSession(Object holder, {bool stored = false}) {
    final session = _guestSessions.leave(holder, stored: stored);
    if (!_disposed) _logoutUnlessAdopted(session);
  }

  /// Without a [plan] only restore existing purchases. Both flows keep the
  /// same owner even when a technical guest gives way to the paying one.
  Future<bool> _runGuestPurchase({PlaySubscriptionPlan? plan}) async {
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
    if (!_guestActions.begin(owner)) return false;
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
    _guestMessages.message = plan == null ? 'billing.verifying' : null;
    notifyListeners();
    try {
      if (plan == null && isSignedIn) {
        return await _restoreSignedInPurchases(owner);
      }
      // Discover existing/pending purchases before creating a new principal.
      // The receipt can recover its original guest, never transfer ownership.
      final purchases = await _billing.queryRecoveryPurchases();
      check();
      if (plan == null) return await _recoverGuestPurchase(purchases, owner);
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
          _guestMessages.message = 'guest.serviceUnavailable';
          return false;
        }
        var credential = await _usableGuestCredential(
          store.readGuestCredential,
        );
        check();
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
        check();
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
        _guestSessions.received(owner, result.session);
        check();
        if (!await _adoptGuestSession(result, operation)) return false;
      }
      check();
      // Adopting an account invalidates the anonymous catalogue. Requery and
      // require exactly the price/offer the user selected before launching.
      await _billing.loadPlans();
      if (!purchaseCurrent()) return false;
      final offer = _billing.plans.where((p) => p.sameOffer(plan)).firstOrNull;
      if (offer == null) {
        // Another price, or no trial any more: the plans just read again are
        // shown. Only a catalogue that failed says that Play is missing.
        _guestMessages.message = _billing.plans.isEmpty
            ? _billing.messageKey ?? 'billing.storeUnavailable'
            : 'billing.offerChanged';
        return false;
      }
      await _billing.purchase(offer);
      return _guestCurrent(owner, operation);
    } on SessionOperationCancelled {
      return false;
    } catch (error) {
      final Future<String?>? network = _guestNetworkMessage(error);
      final String? networkMessage = network == null ? null : await network;
      if (_guestCurrent(owner, owner.operation)) {
        final fallback = plan == null
            ? 'guest.restoreError'
            : 'billing.purchaseError';
        _guestFailure(
          error,
          fallback: networkMessage ?? fallback,
          longLimit: creatingGuest,
        );
      }
      return false;
    } finally {
      _leaveGuestSession(owner);
      if (_guestActions.release(owner) && !_disposed) notifyListeners();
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
    _guestMessages.message = _billing.messageKey ?? _billing.unsettledMessageKey;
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
    await _terminateSession(cause: SessionEndCause.abandoned);
    // Nothing resumes it: its credential gives way to the one that paid.
    if (left != null) unawaited(_logoutRemotely(left));
    if (_disposed ||
        _ending.voluntary ||
        _session != null ||
        isAuthenticating ||
        isGuestActionBusy) {
      return null;
    }
    if (sessionTermination != null) {
      _guestMessages.message = 'guest.restoreError';
      notifyListeners();
      return null;
    }
    _ensureAnonymousGuestScope();
    // Owned again before anything is published: billing restores nothing by
    // itself behind this action.
    if (!_guestActions.begin(owner)) return null;
    return owner.operation = _sessionOperation;
  }

  Future<bool> _recoverGuestPurchase(
    List<PlayPurchase> purchases,
    _GuestPurchaseAction owner,
  ) async {
    var operation = owner.operation;
    void check() => _checkGuestAction(owner, operation);
    if (purchases.isEmpty) {
      _guestMessages.message = 'billing.restoreEmpty';
      return false;
    }
    final store = _guestStore;
    final api = _guestApi;
    if (store == null || api == null) {
      _guestMessages.message = 'guest.serviceUnavailable';
      return false;
    }
    // Refuse an ambiguous set of unrelated active owners. Never pick a
    // different owner's receipt silently or bind an existing credential to it.
    if (purchases.length != 1) {
      _guestMessages.message = 'guest.restoreError';
      return false;
    }
    final purchase = purchases.single;
    final (result, accepted) = await _restoreWithCredential(
      purchase,
      api: api,
      store: store,
      holder: owner,
      check: check,
    );
    if (isSignedIn) {
      // Its own payment or a tunnel may have arrived while the server
      // answered: it is kept, and so is the credential still pending.
      if (!_isTechnicalGuest) {
        _guestMessages.message = _billing.messageKey;
        return false;
      }
      final next = await _leaveTechnicalGuest(owner);
      if (next == null) return false;
      operation = next;
    }
    // Native storage promotes active and removes pending atomically.
    await _stored(() => store.writeGuestCredential(accepted), check: check);
    check();
    await _stored(() => store.writeGuestAutoResume(true), check: check);
    check();
    if (!await _adoptGuestSession(result, operation)) return false;
    check();
    _billing.acceptRecoveredSubscription(
      recovered: result.subscription,
      purchaseStatus: result.purchaseStatus,
      purchase: purchase,
    );
    _guestMessages.message = result.purchaseStatus == 'pending'
        ? 'billing.pending'
        : _billing.messageKey;
    if (!result.subscription.hasAccess) {
      await _billing.loadPlans();
      check();
    }
    return result.purchaseStatus == 'verified' &&
        result.subscription.hasAccess &&
        profile?.canUseVpn == true;
  }

  /// Reuse a pending credential after a lost reply. Explicit recovery may
  /// reuse the stored one, but rebinding must avoid the removed device's key.
  /// Only the server can confirm which guest paid for [purchase].
  Future<(GuestRestoreResult, String)> _restoreWithCredential(
    PlayPurchase purchase, {
    required GuestApiRepository api,
    required GuestCredentialStore store,
    required Object holder,
    required void Function() check,
    bool rebind = false,
  }) async {
    Future<void> save(String credential) => _stored(
      () => store.writePendingGuestCredential(credential),
      check: check,
    );

    String? bound;
    if (rebind) {
      bound = await _usableGuestCredential(store.readGuestCredential);
      check();
    }
    final pending = await _usableGuestCredential(
      store.readPendingGuestCredential,
    );
    check();
    String credential;
    if (pending != null && pending != bound) {
      credential = pending;
    } else {
      final retained = rebind
          ? null
          : await _usableGuestCredential(store.readGuestCredential);
      check();
      credential = retained ?? _newGuestCredential();
      await save(credential);
      check();
    }

    Future<GuestRestoreResult> restore(String credential) async {
      final result = await _resendPassingRefusal(
        () => api.restoreGuestSession(
          purchaseToken: purchase.purchaseToken,
          guestCredential: credential,
        ),
        check: check,
      );
      _guestSessions.received(holder, result.session);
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
      credential = _newGuestCredential();
      await save(credential);
      check();
      result = await restore(credential);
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
    final (result, accepted) = await _restoreWithCredential(
      purchases.single,
      api: api,
      store: store,
      holder: holder,
      check: check,
      rebind: true,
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

  /// A replacement keeps the current account's consent and verification
  /// status. Only a new admission changes them and publishes its own result.
  Future<bool> _adoptGuestSession(
    GuestSessionResult result,
    SessionOperation operation, {
    GuestSessionRenewalStore? replacement,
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
    final admitting = replacement == null;
    if (admitting && !result.isGuest) throw const ApiProtocolException();
    _issuedSession = result.session;
    final verified = await _readProfile(
      result.session.accessToken,
      check: check,
    );
    check();
    if (verified.userId != result.userId || !verified.isGuest) {
      throw const ApiProtocolException();
    }
    if (admitting) _withdrawAutomaticDiagnostics();
    await _sessionWrite(operation, () {
      check();
      onSessionWriteSubmitted?.call();
      if (replacement != null) {
        return replacement.replaceGuestSession(
          result.session,
          userId: result.userId,
        );
      }
      return _sessionStore.writeSession(result.session, userId: result.userId);
    });
    check();
    // When automatic recovery was blocked, only an explicit guest admission
    // supersedes the earlier registered intent.
    if (admitting) _guestRecovery.allowResume();
    _session = result.session;
    _forgetGuestRecoveryFailure();
    final restored = await _restoreAccount(
      verificationNeeded: admitting ? false : null,
      notify: false,
      expectedUserId: result.userId,
      authorizationCurrent: authorizationCurrent,
    );
    if (admitting) {
      check();
      notifyListeners();
    }
    return restored;
  }

  Future<bool> _refreshGuestAccount() {
    final reads = _guestAccount.profiles;
    return reads.refresh(
      _performGuestProfileRefresh,
      canRepeat: () =>
          !_disposed &&
          identical(reads, _guestAccount.profiles) &&
          profile != null,
    );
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
  bool _isPersonal(UserProfile value) => value.isPersonal;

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
    } else {
      notice = _profileAwaited
          ? const AppNotice(
              titleKey: 'billing.title',
              messageKey: 'guest.serviceUnavailable',
            )
          : null;
    }
    _connectionNotice = notice;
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
    _guestMessages.message = 'guest.claimSuccess';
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
    if (!_guestActions.begin(owner)) return false;
    _guestMessages.message = null;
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
        _guestMessages.message = 'guest.claimSuccess';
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
      if (unread is ApiFailure && next == null && _isUnauthorized(unread)) {
        if (afterRenewal) {
          _guestMessages.message = 'guest.serviceUnavailable';
          return false;
        }
        // Released first: the renewal waits for any other guest action.
        _guestActions.release(owner);
        try {
          if (!await _handleSessionFailure(unread, operation)) return false;
        } on SessionOperationCancelled {
          if (!_disposed && operation.isCurrent) {
            _guestMessages.message ??= 'guest.serviceUnavailable';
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
        _guestMessages.message = 'guest.loginRequired';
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
      if (_guestActions.release(owner) && !_disposed) notifyListeners();
    }
  }

  void _guestBillingChanged() {
    if (_disposed) return;
    final relayChanged = _guestMessages.syncBillingRelay(_billing);
    // Paid for since: a connection now waits for the profile that says so
    // ([_readAwaitedProfile]), and no longer asks to subscribe.
    final refusalOver =
        _billing.subscription?.hasAccess == true &&
        connectionFailure?.messageKey == 'guest.premiumRequired';
    if (refusalOver) notice = null;
    if (_syncGuestHomeAdmission() || relayChanged || refusalOver) {
      scheduleMicrotask(notifyListeners);
    }
    final value = profile;
    if (value == null ||
        (!value.isGuest &&
            !value.profileRedacted &&
            value.canUseVpn &&
            _billing.subscription?.provider != 'google_play')) {
      _guestAccount.profiles.forgetAccess();
      return;
    }
    final access = _billing.subscription?.hasAccess;
    if (access == null && !_claimAwaitsProfile) return;
    final read = _guestAccount.profiles.requestAccess(
      access,
      billingBusy: _billing.isBusy,
      profileAwaited: _profileAwaited,
    );
    if (read != null) scheduleMicrotask(() => _readBoughtAccess(read));
  }

  /// Billing tells nothing more once it read an access: lost on the network,
  /// the read of the profile that shows it is made again by itself.
  Future<void> _readBoughtAccess(Object read) async {
    for (var sent = 0; !_disposed; sent++) {
      if (!_guestAccount.profiles.isCurrent(read)) return;
      _guestAccount.profiles.record(read, null);
      final succeeded = await refreshGuestAccount();
      _guestAccount.profiles.record(read, succeeded);
      if (succeeded ||
          sent == VpnAppController._resendPauses.length ||
          _profileReadFailure is! ApiNetworkException ||
          !_profileAwaited) {
        return;
      }
      await _migrationDelay(VpnAppController._resendPauses[sent]);
    }
  }

  void _invalidateGuestResume() {
    // Termination invalidates the session scope first. A new login must not
    // wait for the abandoned lookup; its old callback still owns that scope.
    _guestRecovery.invalidateResume();
  }

  Future<_GuestRecovery> _resumeGuestSession(
    SessionOperation operation, {
    AuthSession? previous,
  }) {
    if (_guestRecovery.blocked) return Future.value(_GuestRecovery.refused);
    if (isAuthenticating) return Future.value(_GuestRecovery.busy);
    return _guestRecovery.resume(
      personalAccount: profile?.isGuest == false,
      actionPending: _guestActionOwner != null,
      run: () {
        _ensureAnonymousGuestScope();
        final active = operation.isCurrent ? operation : _sessionOperation;
        return _performGuestResume(active, previous: previous);
      },
    );
  }

  Future<_GuestRecovery> _performGuestResume(
    SessionOperation operation, {
    AuthSession? previous,
  }) async {
    final store = _guestStore;
    if (_guestApi == null ||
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
    GuestSessionResult? candidate;
    var sessionWriteSubmitted = false;

    // This attempt can replace its own session and profile, never a later
    // account. A new login intent also blocks admission, but a write already
    // submitted for this scope may still need reconciliation.
    bool ownsSession() {
      final currentUserId = profile?.userId;
      return !_disposed &&
          operation.isCurrent &&
          identical(operation, _sessionOperation) &&
          sessionTermination == null &&
          (identical(_session, originalSession) ||
              (candidate != null && identical(_session, candidate.session))) &&
          (currentUserId == null ||
              currentUserId == originalUserId ||
              currentUserId == candidate?.userId);
    }

    bool authorizationCurrent() =>
        ownsSession() &&
        !isAuthenticating &&
        authenticationGeneration == _authenticationGeneration;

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
      if (!sessionWriteSubmitted || !ownsSession()) return;
      final session = candidate!.session;
      final adopted = identical(_session, session);
      await _terminateSession(cause: SessionEndCause.abandoned);
      if (adopted) unawaited(_logoutRemotely(session.accessToken));
    }

    check();
    if (_guestRecovery.retry.renewalHeld) {
      return _guestRecovery.defer(previous);
    }
    _guestRecovery.clearDeferral();
    try {
      final result = await _openGuestSession(holder, store, check: check);
      if (result == null) return _GuestRecovery.refused;
      check();
      candidate = result;
      _issuedSession = result.session;
      final restored = await _adoptGuestSession(
        result,
        operation,
        replacement:
            previous != null && _sessionStore is GuestSessionRenewalStore
            ? _sessionStore as GuestSessionRenewalStore
            : null,
        authorizationCurrent: authorizationCurrent,
        onSessionWriteSubmitted: () => sessionWriteSubmitted = true,
      );
      if (restored) return _GuestRecovery.admitted;
      // A committed candidate whose restoration failed stays pending unless
      // it has already been retired (for instance after a 401).
      return identical(_session, result.session) && sessionTermination == null
          ? _GuestRecovery.pending
          : _GuestRecovery.refused;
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
      if (!sessionWriteSubmitted && _temporaryGuestFailure(error)) {
        return _guestRecovery.defer(previous);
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
    if (_guestRecovery.retry.renewalHeld) return;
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
        _guestRecovery.defer(previous);
      }
      return _settleDeniedGuest(asked: asked);
    }
    _noticeGuestUnavailable();
  }

  /// Nothing can renew the guest session any more. A command of the user
  /// ([asked]) ends it as an expiry; otherwise, or while a tunnel still runs
  /// behind it, its end is only said.
  Future<void> _settleDeniedGuest({required bool asked}) async {
    if (asked && _noTunnelRunning) {
      return _terminateSession(cause: SessionEndCause.expired);
    }
    _showSessionExpiredNotice();
    _guestMessages.track(notice);
    notifyListeners();
  }

  bool _sameGuestLineage(Object lineage) =>
      !_disposed && _currentLineage(lineage);

  /// Waits for a guest token renewal in flight before a command captures the
  /// session operation: that renewal retires it, and the command would be
  /// given up without a word. False once the session ended or was replaced.
  Future<bool> _afterGuestRenewal() async {
    final lineage = _sessionOperation.lineage;
    await _guestRenewal?.task;
    return _sameGuestLineage(lineage);
  }

  /// Renews the session [work] on this device's identity needs, or waits for
  /// the renewal in flight. The work shows meanwhile, but does not own the
  /// identity yet: that renewal would be refused. False once it cannot go on.
  Future<bool> _renewedForIdentityWork(IdentityMutation work) async {
    if (!_work.awaitIdentity(work)) return false;
    notifyListeners();
    try {
      if (_guestRenewal != null && !await _afterGuestRenewal()) return false;
      return !_accessDueForRenewal || await _renewAccessForOperation();
    } finally {
      _work.finishWaiting(work);
      if (!_disposed) notifyListeners();
    }
  }

  /// A guest renewal replaces the session operation before activation starts.
  /// Keep the tap bound to its lineage and cancellable through the store write.
  /// One already in flight for another request is joined.
  Future<bool> _renewGuestForConnection({required bool allowCache}) async {
    if (isConnecting || isIdentityBusy || isDisconnecting) return false;
    final lineage = _sessionOperation.lineage;
    final epoch = _work.nextNetworkAttempt();
    final owner = _beginConnectionWork();
    bool current() => _sameGuestLineage(lineage) && _work.networkEpoch == epoch;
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
      if (identical(owner, _work.owner)) {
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
        if (result != _GuestRecovery.denied ||
            !_sameGuestLineage(lineage) ||
            !_guestSessionNearExpiry) {
          return;
        }
        unawaited(
          isConnecting && !isConnected && !tunnelState.isReconnecting
              ? _terminateSession(cause: SessionEndCause.expired)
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
      _work.wakeRenewal();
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
    return _guestRecovery.renew(
      join: (attempt) => _joinGuestRenewal(attempt, owner),
      run: (attempt) => _performGuestSessionRenewal(attempt, owner, request),
    );
  }

  /// Not while a tunnel starts, stops or recovers: its request would be lost
  /// in it, or its write would wait for it.
  bool get _guestRenewsAhead =>
      !isConnecting &&
      !isDisconnecting &&
      !isAuthenticating &&
      _work.owner == null &&
      _work.mutation == null &&
      _guestActionOwner == null &&
      (isConnected || tunnelState.phase == VpnRuntimePhase.idle);

  /// Renews the guest session well before its end. The new token is adopted
  /// in place: the server keeps the former one until its own end, so nothing
  /// in flight is cancelled and no button waits. A failure shows and changes
  /// nothing: another return to the app tries again, and the renewal needed
  /// at the end of the session keeps its own rules.
  void _renewGuestAhead() {
    final AuthSession? session = _session;
    if (_disposed || session == null || profile?.isGuest != true) return;
    _guestAccount.ahead.runIfDue(
      session,
      issuedHere: identical(session, _issuedSession),
      available: () =>
          !_guestRecovery.retryPending &&
          _guestRenewal == null &&
          _guestRenewsAhead,
      renew: () => _performGuestRenewalAhead(session),
      temporary: _temporaryGuestFailure,
    );
  }

  Future<void> _performGuestRenewalAhead(AuthSession session) async {
    final ahead = _guestAccount.ahead;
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
      ahead.beginStorage();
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
      if (ahead.finishStorage() &&
          identical(ahead, _guestAccount.ahead) &&
          !_disposed) {
        // An access bought meanwhile could not read its profile.
        _guestBillingChanged();
        notifyListeners();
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
    final store = _guestStore;
    if (_guestApi == null || store == null) return null;
    final result = await _openGuestSession(holder, store, check: check);
    if (result == null) return null;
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
            (owner == null || !identical(owner, _guestActions.googleOwner))) ||
        ownedByOther(_guestActionOwner) ||
        ownedByOther(_work.owner) ||
        ownedByOther(_work.mutation) ||
        (isConnecting && _work.owner == null)) {
      return _GuestRecovery.busy;
    }
    // The server's Retry-After delay owns the next attempt (A13-dart-vpn-02).
    if (_guestRecovery.retryPending) return _GuestRecovery.deferred;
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
          identical(attempt.overtakenBy, _work.owner)) {
        await _work.waitForRelease();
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
      final retiringOwner = _work.owner;
      _work.retireIdentity();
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
          retiringOwner != null && identical(retiringOwner, _work.owner);
      if (handedOver) _releaseConnectionWork();
      _noticeClockAhead(session);
      _bindRevocation(currentDeviceId, _revocation?.result);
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
            !retiringOwner.followsMigration;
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
      if (!_sameGuestLineage(oldOperation.lineage)) {
        return _GuestRecovery.refused;
      }
      _guestFailure(
        error,
        fallback: networkMessage ?? 'guest.serviceUnavailable',
        renewal: true,
      );
      if (error is ApiFailure) attempt.failure = error;
      if (!oldOperation.isCurrent &&
          _session != null &&
          profile?.userId == before?.userId) {
        // The server has just delivered a session: storing it failed, nothing
        // expired. The write may have committed; it is erased as for any
        // abandoned admission, with its recovery and this message kept.
        await _terminateSession(cause: SessionEndCause.abandoned);
        return _GuestRecovery.refused;
      }
      // Before the commit point nothing changed: a temporary failure keeps
      // the session, which a later request renews.
      if (_refusedByServer(error)) return _GuestRecovery.denied;
      return oldOperation.isCurrent && _temporaryGuestFailure(error)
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
      check();
      if (!_isPersonal(candidateProfile)) {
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
      bool ownsAdmission() =>
          _ownsAuthentication(owner) &&
          admissionOperation.isCurrent &&
          identical(admissionOperation, _sessionOperation);
      try {
        final restored = await _setSession(
          candidate,
          verificationNeeded: false,
          authorizationCurrent: () => _ownsAuthentication(owner),
        );
        if (!ownsAdmission()) return false;
        notifyListeners();
        return restored;
      } on NativeVpnException catch (error) {
        // An interrupted first write can leave candidate material in native
        // storage. Clean it only while this admission still owns the session.
        if (ownsAdmission()) await _handleInitialSessionWriteFailure(error);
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
