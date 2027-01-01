part of 'app_controller.dart';

/// The device GET can outlive both the first /me request and admission.
final class _RestoringDevices {
  _RestoringDevices(this.deviceEpoch, this.doubt, _RequestBudget? previous)
    : budget = previous ?? _RequestBudget();

  final int deviceEpoch;
  final DeviceDoubt? doubt;
  final _RequestBudget budget;
  late ListRead read;
  late void Function() check;
  late Future<DeviceList> result;
  int generation = 0;
  // A non-null value marks a request still waiting for a reply or lost
  // in transport. Even a refusal from the service counts as a reply.
  int? unansweredOn;
}

/// Reading storage can lead to restoring an account. Publication releases
/// both owners together. A failed restoration releases only its own claim,
/// so a retry still reading storage remains visible to the user.
final class _AccountLoad {
  Object? _reader;
  Object? _owner;
  bool get busy => _reader != null || _owner != null;

  // Only while a refused account is being replaced by its guest.
  _RequestBudget? guestDevices;

  // A transient read failure preserves any known access for native logout.
  ({AuthSession? session, bool retry})? _saved;
  bool get pending => _saved != null;
  bool get unreadable => _saved?.retry ?? false;
  AuthSession? get held => _saved?.session;

  void readFailed() => _saved = (session: held, retry: true);
  void read(AuthSession? session) =>
      _saved = session == null ? null : (session: session, retry: false);
  void settled({AuthSession? original}) {
    // A replacement session may already own a different pending read.
    if (original == null || (!unreadable && identical(original, held))) {
      _saved = null;
    }
  }

  _OfflineStart? _offline;
  _OfflineStart? get offline => _offline;
  void offer(_OfflineStart? next) {
    _offline?.silence?.cancel();
    _offline = next;
  }

  Object beginRead() => _reader = Object();
  void endRead(Object reader) {
    if (identical(_reader, reader)) _reader = null;
  }

  Object? beginAccount() {
    if (_owner != null) return null;
    return _owner = Object();
  }

  bool owns(Object owner) => identical(_owner, owner);

  bool release(Object owner, {bool published = false}) {
    if (!owns(owner)) return false;
    _owner = null;
    if (published) _reader = null;
    return true;
  }

  void cancel() {
    _reader = null;
    _owner = null;
  }
}

/// Read or admit a session, then restore its account, device and profiles.
extension _AccountRestoration on VpnAppController {
  /// Reads and restores the stored session, at startup or when a retry follows
  /// a transient Keystore read. Returns false while it stays unreadable.
  Future<bool> _restoreStoredSession(SessionOperation operation) async {
    AuthSession? savedSession;
    try {
      savedSession = await _sessionStore.readSession();
    } catch (error) {
      operation.check();
      if (error is NativeVpnException && _isTransientNativeFailure(error)) {
        // Temporary unavailability: erase and revoke nothing; retry later.
        _restoration.readFailed();
        notice = _nativeNotice(error.code);
        return false;
      }
      // A proven corruption is erased, without revoking guest recovery. The
      // user is told why this account or subscription is gone: the message
      // outlives this abandoned end, until a session is opened.
      _restoration.settled();
      _guestMessages.showRecovery('guest.storageLost');
      await _terminateSession(cause: SessionEndCause.abandoned);
      return true;
    }
    operation.check();
    final original = savedSession;
    _restoration.read(original);
    if (savedSession == null) {
      await _resumeGuestSession(operation);
      operation.check();
      // A live orphan tunnel needs a confirmed stop without revoking recovery.
      if (_session == null && isTunnelActive) {
        await _terminateSession(cause: SessionEndCause.abandoned);
      }
      return true;
    }

    final registered = await _storedSessionIsRegistered();
    operation.check();
    if (registered == null) {
      // A transient read cannot rule out a registered admission. Read both
      // the session and its binding again before considering a guest.
      _restoration.readFailed();
      notice = _nativeNotice('secure_storage_read_failed');
      return false;
    }
    if (registered) _registeredSession = savedSession;
    // An account session read back is renewed by native code before its
    // expiry is judged: a renewable session outlives its one-hour access.
    var renewalRefused = false;
    if (!identical(savedSession, _registeredSession) &&
        _renewalStore != null &&
        VpnAppController._accessExpiring(savedSession) &&
        (!savedSession.expiresAt.isAfter(DateTime.now()) ||
            !_googleAuth.hasPendingIntent)) {
      final SessionIdentity identity = _identityOf(savedSession)!;
      // Held while its renewal is asked: a prepared tunnel may start from it.
      _session = savedSession;
      _beginOfflineStart(savedSession);
      _offerAfterSilence();
      final (outcome, renewal) = await _sessionRenewals.restore(
        identity,
        wanted: () => !_disposed && operation.isCurrent,
      );
      operation.check();
      if (renewal != null) {
        _sessionRenewals.carryIdentity(identity, renewal.session);
        savedSession = renewal.session;
      }
      if (outcome.isTemporary &&
          !savedSession.expiresAt.isAfter(DateTime.now())) {
        // A temporary failure keeps the session pending, with a retry.
        _restoration.settled();
        _session = savedSession;
        _noticeRenewalUnavailable(outcome);
        _beginOfflineStart(savedSession);
        await _findTunnelWithoutRenewal(outcome);
        operation.check();
        return true;
      }
      renewalRefused = outcome == AccessFreshness.refused;
    }
    // Once native code reported it renewable, the device clock never ends it:
    // the server's dates prevail (_sessionLive).
    if (!renewalRefused && _sessionLive(savedSession)) {
      _session = savedSession;
      _beginOfflineStart(savedSession);
      await _restoreAccount(notify: false);
    } else if (identical(savedSession, _registeredSession)) {
      // An expired registered admission never resumes the guest behind it.
      // If recovery cannot be revoked now, the session stays stored and the
      // next launch retries; nothing is purged meanwhile.
      if (await _confirmGuestOptOut(operation)) {
        await _terminateSession(cause: SessionEndCause.expired);
      }
    } else {
      _endOfflineStart();
      await _settleExpiredSession(savedSession, operation);
    }
    _restoration.settled(original: original);
    return true;
  }

  /// A guest may replace an expired or refused session with the durable
  /// credential. The caller has already released what it owned (the offline
  /// offer on expiry, the restoration itself on a refusal).
  Future<bool> _settleExpiredSession(
    AuthSession previous,
    SessionOperation operation,
  ) async {
    final recovery = await _resumeGuestSession(operation, previous: previous);
    if (_guestRecoveryRefused(recovery, operation, previous)) {
      await _terminateSession(cause: SessionEndCause.expired);
    }
    return recovery == _GuestRecovery.admitted;
  }

  /// Settles a guest recovery attempted behind [previous], the stored or
  /// refused session it would replace. An admitted or committed recovery owns
  /// its own session, pending restoration and retry. A temporary failure
  /// keeps [previous] pending, with a notice. Returns true when the recovery
  /// was refused or could not run: the caller ends [previous] as an expiry.
  bool _guestRecoveryRefused(
    _GuestRecovery recovery,
    SessionOperation operation,
    AuthSession previous,
  ) {
    switch (recovery) {
      case _GuestRecovery.admitted || _GuestRecovery.pending:
        return false;
      case _GuestRecovery.deferred:
        operation.check();
        _session = previous;
        _noticeGuestUnavailable();
        return false;
      case _GuestRecovery.busy ||
          _GuestRecovery.refused ||
          _GuestRecovery.denied:
        operation.check();
        return true;
    }
  }

  /// Null while a transient read leaves it unknown. A binding that can never
  /// be read again (secure_storage_corrupt) counts as registered: it never
  /// lets the guest resume behind a possible explicit sign-in.
  Future<bool?> _storedSessionIsRegistered() async {
    final store = _sessionStore;
    if (store is! PendingAdmissionStore) return false;
    try {
      return await (store as PendingAdmissionStore)
          .readStoredSessionIsPendingAdmission();
    } on NativeVpnException catch (error) {
      return _isTransientNativeFailure(error) ? null : true;
    } catch (_) {
      return null;
    }
  }

  /// Null while a transient read leaves the guest recovery marker unknown.
  Future<bool?> _readGuestAutoResume() async {
    final GuestCredentialStore? store = _guestStore;
    if (store == null) return false;
    try {
      return await store.readGuestAutoResume();
    } on NativeVpnException catch (error) {
      return _isTransientNativeFailure(error) ? null : false;
    } catch (_) {
      return false;
    }
  }

  /// Ending a registered session never resumes the guest behind it: a recovery
  /// still enabled is revoked again first. While that write fails, automatic
  /// guest admission stays blocked, with a notice, and nothing is purged.
  Future<bool> _confirmGuestOptOut(SessionOperation operation) async {
    final guestStore = _guestStore;
    if (guestStore == null) return true;
    try {
      if (await guestStore.readGuestAutoResume()) {
        operation.check();
        await _sessionWrite(
          operation,
          () => guestStore.writeGuestAutoResume(false),
        );
      }
      operation.check();
      _guestRecovery.allowResume();
      return true;
    } on NativeVpnException catch (error) {
      operation.check();
      _guestRecovery.blockResume();
      notice = _nativeNotice(error.code);
      return false;
    }
  }

  Future<void> _handleInitialSessionWriteFailure(
    NativeVpnException error,
  ) async {
    // A failed commit may have left native session material behind. Reuse the
    // confirmed stop/erase transition before admitting another login.
    await _terminateSession();
    if (!_disposed && sessionTermination == null && _session == null) {
      notice = _nativeNotice(error.code);
      notifyListeners();
    }
  }

  Future<bool> _setSession(
    AuthSession session, {
    required bool verificationNeeded,
    bool Function()? authorizationCurrent,
  }) async {
    final SessionOperation operation = _sessionOperation;
    void checkAuthorization() {
      operation.check();
      if (authorizationCurrent?.call() == false) {
        throw const SessionOperationCancelled();
      }
    }

    checkAuthorization();
    _withdrawAutomaticDiagnostics();
    // An explicit sign-in revokes automatic guest recovery before its session
    // is written: an older guest can never replace this account later, even
    // if its first restoration fails and it expires before succeeding.
    _guestRecovery.clearDeferral();
    final guestStore = _guestStore;
    if (guestStore != null) {
      try {
        await _sessionWrite(operation, () {
          checkAuthorization();
          return guestStore.writeGuestAutoResume(false);
        });
      } on NativeVpnException {
        // Restoration repeats this durable opt-out before publishing the
        // account, and stays pending (with a retry) until it succeeds.
      }
      checkAuthorization();
    }
    await _sessionWrite(operation, () {
      checkAuthorization();
      return _sessionStore.writeSession(session);
    });
    checkAuthorization();
    // No automatic recovery is left to explain.
    _forgetGuestRecoveryFailure();
    _issuedSession = session;
    _registeredSession = session;
    _restoration.settled();
    _session = session;
    _pendingVerificationNeeded = verificationNeeded;
    return _restoreAccount(
      verificationNeeded: verificationNeeded,
      notify: false,
      authorizationCurrent: authorizationCurrent,
    );
  }

  Future<bool> _restoreAccount({
    bool? verificationNeeded,
    bool notify = true,
    String? expectedUserId,
    bool Function()? authorizationCurrent,
  }) async {
    final SessionOperation operation = _sessionOperation;
    operation.check();
    final AuthSession? expiring = _session;
    if (expiring == null) return false;
    final owner = _restoration.beginAccount();
    if (owner == null) return false;
    if (!_sessionLive(expiring)) {
      // The renewal is part of the restoration: up to its whole wait on a
      // silent network, the retry shows it and is not sent twice.
      if (notify) notifyListeners();
      _offerAfterSilence();
      bool renewed = false;
      try {
        renewed = await _renewExpiredAccess(expiring, operation, owner);
      } finally {
        if (!renewed &&
            _restoration.release(owner) &&
            operation.isCurrent &&
            notify) {
          notifyListeners();
        }
      }
      // Its guest may have been resumed, and restored, in its place.
      if (!renewed) return isSignedIn;
    }
    // The same session, with the access native code may have renewed.
    final AuthSession? session = _session;
    if (session == null || !_restoration.owns(owner)) {
      _restoration.release(owner);
      return false;
    }
    final SessionIdentity identity = _identityOf(session)!;
    final int deviceEpoch = _deviceEpoch;
    _cancelProfilePreparation();
    profile = null;
    _resetMigration();
    if (notify) notifyListeners();
    void check() {
      operation.check();
      if (!_restoration.owns(owner) ||
          authorizationCurrent?.call() == false ||
          !identical(_identityOf(_session), identity) ||
          _deviceEpoch != deviceEpoch) {
        throw const SessionOperationCancelled();
      }
    }

    // Check admission again in the storage queue and on each write retry.
    Future<void> write(Future<void> Function() save) =>
        _sessionWrite(operation, () {
          check();
          return save();
        });

    final offline = _restoration.offline;
    final held = offline?.devices;
    offline?.devices = null;
    // A refused /me can replace a guest while its device GET waits. The
    // old authorization ends, but the replacement owes the same short wait
    // and has only the remaining sends of that list.
    final previous = _deviceDelay;
    final deferred =
        expectedUserId != null &&
            _guestResuming &&
            previous != null &&
            _currentLineage(previous.lineage) &&
            identical(previous.budget, _restoration.guestDevices)
        ? previous
        : null;
    final work =
        held != null && held.deviceEpoch == deviceEpoch && held.read.current
        ? held
        : _RestoringDevices(
            deviceEpoch,
            _inventory.settleableDoubt,
            deferred?.budget,
          );
    final devicesRead = work.read = _devices.begin(operation);
    work.check = check;

    Future<DeviceList> readDevices() {
      final request = ++work.generation;
      void current() {
        if (request != work.generation) throw const SessionOperationCancelled();
        work.check();
      }

      Future<DeviceList> send(String token) async {
        work.unansweredOn = offline?.handshakes ?? 0;
        try {
          final list = await _api.listDevices(token);
          if (request == work.generation) work.unansweredOn = null;
          return list;
        } catch (error) {
          if (request == work.generation &&
              (error is! ApiNetworkException || error.clientDefect)) {
            work.unansweredOn = null;
          }
          rethrow;
        }
      }

      Future<DeviceList> start() => _readDeviceList(
        check: current,
        send: send,
        budget: work.budget,
      );

      Future<DeviceList> resumeGuestRead() async {
        if (deferred != null &&
            !work.budget.exhausted &&
            identical(deferred.reader, _deviceDelay?.reader)) {
          final left = deferred.until.left(_monotonicNow());
          if (left > Duration.zero && left <= const Duration(seconds: 5)) {
            await _migrationDelay(left);
            current();
            if (identical(deferred.reader, _deviceDelay?.reader)) {
              _deviceDelay = null;
            }
          }
        }
        return start();
      }

      return work.result = deferred == null ? start() : resumeGuestRead();
    }

    bool published = false;
    try {
      // The devices are asked right behind the profile: the account opens after
      // the longer of the two requests, not their sum.
      final askedProfile = _restoreProfileOrFindTunnel(check);
      if (!identical(work, held)) readDevices().ignore();
      final restoredProfile = await askedProfile;
      check();
      final userId = restoredProfile.userId;
      if (expectedUserId != null && userId != expectedUserId) {
        throw const NativeVpnException('invalid_arguments');
      }
      final guestStore = _guestStore;
      if (guestStore != null && restoredProfile.isPersonal) {
        await write(() => guestStore.writeGuestAutoResume(false));
        check();
      }
      // A renewable session is already bound to its account and native code
      // owns its stored access: writing an older one would end its renewal.
      if (identity.renewal != AccessRenewal.renewable) {
        await write(() => _sessionStore.writeSession(session, userId: userId));
        check();
      }
      Future<String?> readRestoredDevice() async {
        try {
          return await _sessionStore.readCurrentDeviceId(userId: userId);
        } on NativeVpnException catch (error) {
          if (error.code != 'secure_storage_corrupt') rethrow;
          check();
          // Its Keystore key is gone for good: the device binding is forgotten
          // and a new device is registered at the next connection (P6).
          await write(() => _sessionStore.clearCurrentDeviceId(userId: userId));
          return null;
        }
      }

      final String? restoredDevice = await readRestoredDevice();
      check();
      final OpenVpnRevocationResult? revocation = restoredDevice == null
          ? null
          : await _tunnel.getOpenVpnRevocation(
              accountId: userId,
              deviceId: restoredDevice,
            );
      check();
      if (revocation != null &&
          (revocation.accountId != userId ||
              revocation.deviceId != restoredDevice)) {
        throw const NativeVpnException('invalid_arguments');
      }
      // The account's own profile says whether its address is confirmed
      // (absent: unknown). An e-mail sign-in has no answer of its own: an
      // unconfirmed address was never shown after it (23/11/2026).
      final bool profileUnconfirmed = _unconfirmedAddress(restoredProfile);
      final reminderRequested =
          profileUnconfirmed ||
          (verificationNeeded ??
              await _safe<bool?>(
                _preferences.readVerificationNeeded(userId: userId),
              ) ??
              false);
      check();
      // The address may have been confirmed outside this app since the last
      // launch. Only an unknown status can still need the old reminder.
      final bool restoredVerification =
          reminderRequested && !restoredProfile.hasVerifiedEmail;
      if (verificationNeeded != null ||
          profileUnconfirmed ||
          reminderRequested != restoredVerification) {
        // A local hint must prevent neither a sign-in nor a user's return.
        // A later restoration writes it again if this write failed.
        await _safe<void>(
          write(
            () => _preferences.writeVerificationNeeded(
              userId: userId,
              value: restoredVerification,
            ),
          ),
        );
        check();
      }
      DeviceList restoredDevices = const DeviceList(limit: 2, devices: []);
      var listed = false;
      var silent = false;
      final displaced =
          work.unansweredOn != null &&
          work.unansweredOn != (offline?.handshakes ?? 0) &&
          !work.budget.exhausted;
      final reading = displaced ? readDevices() : work.result;
      try {
        restoredDevices = await reading.timeout(VpnDeviceDoubt._doubtWait);
        check();
        listed = true;
      } on TimeoutException {
        // Continued below, once the account is shown.
        check();
        silent = true;
      } on ApiFailure catch (error) {
        check();
        // As a profile refused below: its guest resumes, or the session ends.
        if (_isUnauthorized(error)) rethrow;
        // Device metadata can be refreshed later; secure admission below is
        // still required before publishing a usable account.
        if (devicesRead.current) {
          _setApiFailureNotice(error);
        }
      }
      DeviceLocationMigration? migration;
      if (restoredDevice != null) {
        Future<void> clearMigration() => write(
          () => _sessionStore.clearLocationMigration(
            userId: userId,
            deviceId: restoredDevice,
          ),
        );

        try {
          migration = await _loadStoredMigration(
            userId: userId,
            deviceId: restoredDevice,
            session: operation,
            check: check,
          );
          check();
          // A ready POST may have been stored just before process death.
          // The device list just read can complete its final check even if
          // the selected protocol is no longer offered at the destination.
          if (migration != null &&
              migration.status == LocationMigrationStatus.ready &&
              devicesRead.current &&
              _confirmsMigration(restoredDevices, migration)) {
            try {
              await clearMigration();
              check();
              migration = null;
            } on NativeVpnException catch (error) {
              // Keep the record and its retry action without denying sign-in.
              check();
              notice = _nativeNotice(error.code);
            }
          }
        } on CorruptLocationMigration {
          check();
          await clearMigration();
          check();
          migration = null;
        }
      }
      check();
      final previouslyActivated =
          restoredProfile.isGuest && await _readGuestHome(userId);
      check();
      // Publish one coherent account only after secure binding and all local
      // admission records have been read. The pending page keeps VPN controls.
      profile = restoredProfile;
      if (previouslyActivated) {
        _guestAccount.rememberHome(userId);
      }
      currentDeviceId = restoredDevice;
      if (devicesRead.current) {
        if (listed) {
          _publishDevices(restoredDevices, work.doubt);
        } else {
          deviceList = restoredDevices;
          _inventory.restoreFailed();
        }
      }
      mayNeedEmailVerification = restoredVerification;
      _pendingVerificationNeeded = null;
      if (restoredDevice != null) {
        _bindRevocation(restoredDevice, revocation);
      }
      final _MigrationContext context = _migrationScope();
      context.value = migration;
      // Followed on its own only while no tunnel runs. A tunnel
      // running meanwhile (the quick tile, for one, replays its last proven
      // profile without reading the migration) is never stopped unasked:
      // the card and its resume button stay, and that explicit follow
      // ([resumeLocationMigration]) stops it. Once that tunnel no longer
      // runs, the follow starts by itself ([_followMigrationHeldByTunnel]).
      if (migration?.status.isPending == true &&
          !isConnecting &&
          !isIdentityBusy) {
        if (VpnAppController._leavesNoTunnel(tunnelState)) {
          unawaited(_followLocationMigration(context, refreshFirst: false));
        } else {
          _holdMigrationFollow(context);
        }
      }
      _noticeClockAhead(session);
      _tellDeviceRemoved();
      if (silent && devicesRead.current) {
        // The five-second limit releases the UI, not the retry budget. Keep
        // a scheduled retry or the last send. A transport loss during the
        // storage reads above needs the same retry as one just afterwards.
        unawaited(
          _refreshDevices(
            quiet: true,
            resume: (read) {
              work.check = read.check;
              return work.unansweredOn != null && !work.budget.exhausted
                  ? readDevices()
                  : reading;
            },
          ),
        );
      }
      // Every account publication ends here: a catalogue missed before it
      // (offline start, failed reload) is loaded now, in the background.
      _reloadCatalogueIfMissing();
      _scheduleSessionUpgrade();
      _renewGuestAhead();
      published = true;
      return true;
    } on ApiFailure catch (error) {
      check();
      // A prepared start can outlast the first /me. Only its automatic
      // retry may take over this same read, with its answer or pending wait.
      if (offline != null &&
          _ownsOfflineStart(offline) &&
          (offline.retryOwed || (offline.attempt != null && isConnecting)) &&
          devicesRead.current &&
          error is ApiNetworkException &&
          !error.clientDefect) {
        offline.devices = work;
        work.check = () {
          devicesRead.check();
          if (!_ownsOfflineStart(offline) ||
              !identical(offline.devices, work) ||
              _deviceEpoch != deviceEpoch) {
            throw const SessionOperationCancelled();
          }
        };
      }
      if (_isUnauthorized(error) && expectedUserId == null) {
        final refused = _session!;
        if (identical(refused, _registeredSession)) {
          // A refused registered account must revoke recovery first.
          if (!await _confirmGuestOptOut(operation)) return false;
          check();
        } else if (!_guestResuming && _guestStore != null) {
          final resume = await _readGuestAutoResume();
          if (resume == null) {
            // An unreadable marker keeps the session and tunnel pending (P5).
            check();
            notice = _nativeNotice('secure_storage_read_failed');
            return false;
          }
          if (resume) {
            operation.check();
            // The guest may reenter restoration with the same device binding.
            _restoration.release(owner);
            _restoration.guestDevices = work.budget;
            try {
              return await _settleExpiredSession(refused, operation);
            } finally {
              if (identical(_restoration.guestDevices, work.budget)) {
                _restoration.guestDevices = null;
              }
            }
          }
        }
      }
      await _handleSessionFailure(error, operation);
      check();
      // A start tried meanwhile has just said why it failed.
      if (connectionFailure == null ||
          !ApiErrorMessages.networkFailure(error)) {
        _setApiFailureNotice(error);
      }
      return false;
    } on NativeVpnException catch (error) {
      check();
      notice = _nativeNotice(error.code);
      return false;
    } finally {
      devicesRead.finish();
      if (_restoration.release(owner, published: published)) {
        // Every admitted session (startup, sign-in, registration, Google,
        // guest) reads whether Stealth is offered, once it is signed in.
        if (published) {
          _refreshStealthInBackground();
          _prepareProfilesInBackground();
        }
        // Startup tells its own end, unless its page gave way already.
        if (operation.isCurrent &&
            (notify || (isInitializing && !_startupHeld))) {
          notifyListeners();
        }
      }
    }
  }
}
