part of 'app_controller.dart';

/// Admission, preparation and recovery for one user connection attempt.
extension _ConnectionAttempt on VpnAppController {
  bool get _guestSessionNearExpiry =>
      profile?.isGuest == true &&
      _session != null &&
      !identical(_session, _clockAheadSession) &&
      !_session!.expiresAt.isAfter(
        DateTime.now().add(const Duration(minutes: 2)),
      );

  /// The profile refuses the VPN and its address awaits a confirmation, which
  /// happens outside this app: in a browser, on another device.
  bool get _confirmationMayAllowVpn =>
      mayNeedEmailVerification &&
      _personalSession &&
      profile?.canUseVpn == false;

  bool _canReadForConnection(_LocationChangeOperation? change) =>
      !isConnecting &&
      !isIdentityBusy &&
      !isDisconnecting &&
      !isStartingLocationMigration &&
      identical(change, _locationChangeOperation);

  /// Reread the profile before repeating the refusal. A read failure says
  /// nothing about a missing subscription, so show the failure itself.
  Future<bool> _rereadProfileForConnection(
    _LocationChangeOperation? locationChange,
  ) => _readForConnection(
    locationChange,
    (_) => refreshGuestAccount(),
    accept: (read) {
      final failure = _profileReadFailure;
      if (read || failure == null) return true;
      _setApiFailureNotice(failure);
      notifyListeners();
      return false;
    },
  );

  /// Unread choices keep the displayed defaults and their existing notice.
  Future<bool> _rereadChoicesForConnection([_LocationChangeOperation? change]) =>
      _readForConnection(change, (owner) => _rereadUiPreferences(owner: owner));

  /// Cancelled or superseded reads never advance this connection. Only a
  /// still-current answer may be inspected by [accept].
  Future<bool> _readForConnection<T>(
    _LocationChangeOperation? change,
    Future<T> Function(ConnectionOwner owner) read, {
    bool Function(T answer)? accept,
  }) async {
    if (!_canReadForConnection(change)) return false;
    final SessionOperation operation = _sessionOperation;
    final int epoch = _work.nextNetworkAttempt();
    final owner = _beginConnectionWork();
    // The guest session being renewed would retire this work and what it
    // reads: it waits for the end of [read], as for that of a start.
    final _GuestRenewal? renewal = _guestRenewal;
    renewal?.overtakenBy = owner;
    notifyListeners();
    final T answer;
    try {
      answer = await read(owner);
      // Received meanwhile, it is adopted now: Cancel stays while it is stored.
      if (renewal != null &&
          _work.renewalWaiting &&
          identical(owner, _work.owner)) {
        await _joinGuestRenewal(renewal, owner);
      }
    } finally {
      if (identical(owner, _work.owner)) {
        _releaseConnectionWork();
        notifyListeners();
      }
    }
    // A guest session renewed meanwhile carries this connection on.
    final bool carriesOn =
        operation.isCurrent ||
        identical(operation.lineage, _sessionOperation.lineage) &&
            await _afterGuestRenewal();
    if (_disposed || !carriesOn || epoch != _work.networkEpoch) return false;
    return accept?.call(answer) ?? true;
  }

  /// The row kept of [location] does not offer [protocol]. The API may offer
  /// it again: nothing else would ever read that list again.
  bool _offerMayBeOutdated(Location? location, VpnProtocol protocol) =>
      location != null &&
      !location.supports(protocol) &&
      isSignedIn &&
      profile?.canUseVpn == true;

  /// An unreadable offer leaves the original refusal and its alternatives.
  Future<bool> _rereadOfferForConnection(
    _LocationChangeOperation? locationChange,
  ) => _readForConnection(locationChange, (_) => refreshLocations(quiet: true));

  /// What this controller already knows lets a connection to [location] start;
  /// a refusal is shown, and nothing is asked, stopped or changed.
  bool _connectionAdmitted(Location? location, VpnProtocol protocol) {
    final UserProfile? account = profile;
    if (!isSignedIn || account == null || _session == null) {
      notice = _controllerNotice('vpn_sign_in_required');
    } else if (!account.canUseVpn) {
      if (_profileAwaited) {
        unawaited(_readAwaitedProfile());
        return false;
      }
      // Not const: the same refusal, asked again, is another one to read.
      notice = AppNotice(
        titleKey: 'billing.title',
        messageKey: 'guest.premiumRequired',
      );
    } else if (location == null) {
      // No server is known yet: the list is asked again, to be chosen from.
      // Even over a request under way, whose failure may be a silent one.
      unawaited(refreshLocations(forConnection: true));
      return false;
    } else if (!location.supports(protocol) ||
        (protocol == VpnProtocol.amneziaWg &&
            !_amneziaProposableAt(location))) {
      notice = _controllerNotice('protocol_unavailable_at_location');
    } else {
      return true;
    }
    notifyListeners();
    return false;
  }

  /// Freeze the account, protocol and destination before claiming the button.
  /// A pending migration may only be continued at its own destination.
  _TunnelStart? _beginTunnelStart({required bool afterGuestRenewal}) {
    final operation = _sessionOperation;
    if (!operation.isCurrent || openVpnRevocation != null) return null;
    final VpnProtocol protocol = _connectionPreference.engine;
    if (protocol == VpnProtocol.amneziaWg && _amneziaKeyRevoked) {
      _noticeAmneziaRenewal();
      return null;
    }
    final UserProfile? activeProfile = profile;
    final SessionIdentity? activeSession = _identityOf(_session);
    final Location? location = selectedLocation;
    if (!_connectionAdmitted(location, protocol) ||
        activeProfile == null ||
        activeSession == null ||
        location == null) {
      return null;
    }
    if (isConnecting ||
        isIdentityBusy ||
        tunnelState.phase == VpnRuntimePhase.disconnecting) {
      return null;
    }
    final DeviceLocationMigration? pendingMigration = locationMigration;
    if (pendingMigration != null &&
        pendingMigration.status.isPending &&
        pendingMigration.targetLocationId != location.id) {
      notice = _controllerNotice(
        'location_migration_pending',
        arguments: <String, Object?>{'target': _migrationTargetLabel()},
      );
      notifyListeners();
      return null;
    }

    final owner = _beginConnectionWork();
    final network = _networkAttempt();
    if (_guestRenewal case final renewal? when renewal.overtakenBy != null) {
      renewal.overtakenBy = owner;
      network.apiSilent = true;
    }
    return _TunnelStart(
      operation: operation,
      owner: owner,
      network: network,
      afterGuestRenewal: afterGuestRenewal,
      profile: activeProfile,
      session: activeSession,
      location: location,
      protocol: protocol,
    );
  }

  /// Only a guest renewal that interrupts the device read carries that
  /// read's spent sends into the next attempt.
  Future<void> _connectWithGuestRetry({
    _LocationChangeOperation? change,
  }) async {
    final devices = _RequestBudget();
    if (await _explained(
      () => _connect(locationChange: change, deviceBudget: devices),
    )) {
      await _explained(
        () => _connect(
          locationChange: change,
          deviceBudget: devices,
          afterGuestRenewal: true,
        ),
      );
    }
  }

  /// Returns true when a guest token rejected during this attempt was renewed
  /// by the attempt itself: the caller may then retry once with the new token.
  Future<bool> _connect({
    required _RequestBudget deviceBudget,
    _LocationChangeOperation? locationChange,
    bool afterGuestRenewal = false,
  }) => ConnectionTiming.run('connection', () async {
    if ((_guestSessionNearExpiry || _guestRenewal != null) &&
        !await _renewGuestForConnection(allowCache: true)) {
      return false;
    }
    if (_confirmationMayAllowVpn &&
        !await _rereadProfileForConnection(locationChange)) {
      return false;
    }
    // A change of location read them before it chose its protocol.
    if (locationChange == null &&
        _choicesUnread &&
        isSignedIn &&
        !await _rereadChoicesForConnection()) {
      return false;
    }
    if (_offerMayBeOutdated(selectedLocation, _connectionPreference.engine) &&
        !await _rereadOfferForConnection(locationChange)) {
      return false;
    }
    if (isDisconnecting ||
        isStartingLocationMigration ||
        (isChangingLocation &&
            !identical(locationChange, _locationChangeOperation))) {
      return false;
    }
    if (locationChange != null && !locationChange.isCurrent) return false;
    var guestRenewed = false;
    var attemptEpoch = -1;
    try {
      final start = _beginTunnelStart(afterGuestRenewal: afterGuestRenewal);
      if (start == null) return false;
      attemptEpoch = _work.networkEpoch;
      var silent = false;
      _clearNoticeForAttempt();
      _noticeUnreadChoices(again: true);
      notifyListeners();
      try {
        await _startTunnel(start, locationChange, deviceBudget);
      } on _OpenVpnRevocationHandled {
        // Cleanup owns its message; the next connection requires a new user action.
      } on SessionOperationCancelled {
        rethrow;
      } on _CatalogueDeferred catch (held) {
        start.check();
        notice = held.notice;
      } on ApiFailure catch (error) {
        start.check();
        guestRenewed = await _handleSessionFailure(
          error,
          start.operation,
          owner: start.owner,
          allowGuestRenewal: !afterGuestRenewal,
        );
        start.check();
        final probe = _reachabilityProbe(error);
        final reachability = probe == null ? null : await probe;
        start.check();
        if (start.enrolmentRefused) {
          guestRenewed = await _rebindGuestSession(
            error,
            owner: start.owner,
            allowed: !afterGuestRenewal,
            check: start.check,
          );
          start.check();
          return false;
        }
        await _reportConnectionFailure(start, error, reachability);
      } catch (error) {
        silent = _handleStartFailure(start, error);
      } finally {
        if (start.operation.isCurrent && identical(start.owner, _work.owner)) {
          start.releaseMigration();
          _releaseConnectionWork();
          _syncTunnelMetricsTimer();
          // A list read during this start may have shown why it failed.
          if (silent) _tellDeviceRemoved();
          notifyListeners();
        }
        // Also after a cancellation, whose request may have been applied.
        if (start.operation.isCurrent && (silent || _inventory.inDoubt)) {
          _prepareProfilesInBackground();
        }
      }
      return false;
    } on SessionOperationCancelled {
      // The renewal retired this attempt's operation; retry once with the new
      // token unless the user cancelled or another attempt started meanwhile.
      return guestRenewed &&
          !afterGuestRenewal &&
          !_disposed &&
          attemptEpoch == _work.networkEpoch &&
          (locationChange?.isCurrent ?? true);
    }
  });

  /// Join pending preparations before contacting the API. A usable prepared
  /// profile can start without waiting for the renewal to finish.
  Future<void> _startTunnel(
    _TunnelStart start,
    _LocationChangeOperation? locationChange,
    _RequestBudget budget,
  ) async {
    final location = start.location;
    final networkAttempt = start.network;
    final amnezia = start.protocol == VpnProtocol.amneziaWg;
    // The attempt already owns the button, session and command epoch.
    // Cancel or sign-out during a slow renewal must retire this tap too.
    networkAttempt.check();
    if (_profilePreparation != null) {
      await _joinProfilePreparation(networkAttempt, location);
      networkAttempt.check();
    }
    Future<bool>? renewal;
    if (_accessDueForRenewal) {
      renewal = _renewAccessForOperation();
      if (!await _renewalBeforeStart(renewal, networkAttempt, location)) {
        return;
      }
      networkAttempt.check();
    }
    if (amnezia && _preparedGateway == null) _checkAmneziaRetry(location.id);
    await _prepareTunnelRequest(start.profile.userId, check: start.check);
    await _settleDevicesForConnection(networkAttempt);
    if (_preparedGateway != null &&
        await _connectPrepared(start.profile, location, networkAttempt)) {
      return;
    }
    networkAttempt.check();
    // What follows asks the API, with the access still being renewed.
    if (renewal != null) {
      if (!await renewal) return;
      networkAttempt.check();
    }
    if (amnezia && _preparedGateway != null) _checkAmneziaRetry(location.id);
    // Neither read needs the other's answer: after a change of location, the
    // traffic waits for both. The servers' is still examined first.
    final capability = _refreshIpCapability(
      networkAttempt,
      location.id,
      amnezia: amnezia,
    );
    Future<DeviceList> readDevices() async {
      // Another read may be waiting for a short delay, as this one would.
      final until = _deviceDelay?.until;
      final left = _deviceDeferral?.left;
      if (left != null && left <= const Duration(seconds: 5)) {
        await _migrationDelay(left);
        networkAttempt.check();
        // Waited for: a timer can end a moment before the clock says so.
        if (identical(until, _deviceDelay?.until)) _deviceDelay = null;
      }
      return _refreshDevicesForConnection(
        networkAttempt: networkAttempt,
        budget: budget,
      );
    }

    var devices = readDevices()..ignore();
    if (!await capability) {
      // Lost together, as the tunnel stopped or the API restarted: the list,
      // which the connection needs, is asked for again once the wait is over.
      // Refused, or lost long after the servers, it had its chance.
      final Duration since = _monotonicNow();
      devices = devices.onError<ApiNetworkException>(
        (_, _) {
          networkAttempt.check();
          return readDevices();
        },
        test: (lost) =>
            !budget.exhausted &&
            !lost.clientDefect &&
            _monotonicNow() - since <= const Duration(seconds: 5),
      )..ignore();
    }
    networkAttempt.check();
    _checkProtocolOffered(location.id, start.protocol);
    final locationPreparation = await _prepareLocationForConnection(
      devices: devices,
      activeProfile: start.profile,
      session: start.session,
      location: location,
      protocol: start.protocol,
      networkAttempt: networkAttempt,
    );
    start.check();
    if (!locationPreparation.ready) return;
    start.joinMigration(locationPreparation.context);

    // A reconnection where the device already is moves nothing: its
    // tunnel protects the traffic until the next one can start
    // ([_stopTunnelInPlace]). Anything else changes what the running
    // tunnel relies on, or was already stopped.
    final bool keepsTunnel =
        (locationChange?.reconnect ?? false) &&
        !locationPreparation.missingDevice;
    if (!keepsTunnel) await _stopActiveTunnelBeforeChange();
    start.check();
    await _requireVpnPermission(start.check);
    return _activateWithRecovery(start, locationPreparation);
  }

  /// A refused local key and a blocking OpenVPN profile have independent,
  /// single-use retries. A sibling AmneziaWG profile prevents either repair
  /// after a lock or revocation.
  Future<void> _activateWithRecovery(
    _TunnelStart start,
    _LocationPreparation locationPreparation,
  ) async {
    final networkAttempt = start.network;
    final amnezia = start.protocol == VpnProtocol.amneziaWg;
    var replacedRevokedIdentity = false;
    var releasedBlockingOpenVpnProfile = false;
    while (true) {
      try {
        await _activateProtocol(start, locationPreparation);
        start.check();
        // Only native proof may publish a connected tunnel.
        return;
      } on ApiFailure catch (error) {
        start.check();
        final refused = _refusesLimitedEnrolment(error);
        final revoked = error.code == 'device_identity_revoked';
        if (refused) {
          // A limited session may try another local key just once. A second
          // refusal requires renewing the session before registering a device.
          if (replacedRevokedIdentity ||
              (currentDeviceId == null && !start.afterGuestRenewal)) {
            start.enrolmentRefused = true;
            rethrow;
          }
        } else if (amnezia ||
            locationPreparation.amneziaDevice != null ||
            hasAmneziaProfile) {
          // A profile lock is not permission to delete a sibling profile.
          if (amnezia && revoked) {
            _amneziaRenewalLineage = start.operation.lineage;
          }
          rethrow;
        }
        if (refused || (revoked && !replacedRevokedIdentity)) {
          // The server refused the key. Never send a DELETE for this repair.
          await _stopTunnelInPlace();
          if (revoked && _amneziaKeyRevoked) {
            // AmneziaWG still waits for the user. Renew only WireGuard.
            if (!await _renewRefusedWireGuard(
              start.profile.userId,
              networkAttempt,
            )) {
              rethrow;
            }
          } else {
            await _replaceRevokedLocalIdentity(
              start.profile.userId,
              networkAttempt: networkAttempt,
              migrationContext: locationPreparation.context,
            );
            // The move just made ended with the identity it moved.
            start.joinMigration(null);
            locationPreparation = const _LocationPreparation.ready();
          }
          start.check();
          replacedRevokedIdentity = true;
          continue;
        }
        if (replacedRevokedIdentity &&
            error.code == 'device_limit' &&
            !_limitedSession) {
          throw const _ControllerFailure('revoked_identity_device_limit');
        }
        if (releasedBlockingOpenVpnProfile ||
            error.code != 'device_location_locked' ||
            start.protocol != VpnProtocol.wireGuard ||
            currentDeviceId == null) {
          rethrow;
        }
        if (_api is AmneziaApiRepository) {
          // A concurrent AmneziaWG attachment can itself explain the
          // lock. Never infer permission to remove OpenVPN from a 409.
          final latest = await _refreshDevicesForConnection(
            migrationContext: locationPreparation.context,
            networkAttempt: networkAttempt,
          );
          start.check();
          final device = _deviceFromSnapshot(latest, currentDeviceId);
          if (device == null ||
              _hasAmnezia(device) ||
              hasAmneziaProfile ||
              !_activeOpenVpn(device)) {
            rethrow;
          }
        }
        releasedBlockingOpenVpnProfile = true;
        await _stopTunnelInPlace();
        await _releaseOpenVpnForWireGuard(
          activeProfile: start.profile,
          networkAttempt: networkAttempt,
          migrationContext: locationPreparation.context,
        );
        start.check();
      }
    }
  }

  Future<void> _reportConnectionFailure(
    _TunnelStart start,
    ApiFailure error,
    NetworkReachability? reachability,
  ) async {
    final location = start.location;
    final amnezia = start.protocol == VpnProtocol.amneziaWg;
    if (error is _DeviceHeld ||
        _limitedSession &&
            const {
              'device_limit',
              'account_login_required',
            }.contains(error.code)) {
      _noticeAccountNeeded(error);
      return;
    }
    final bool suggestStealth =
        !amnezia &&
        reachability == NetworkReachability.online &&
        await _suggestsStealth(error, location.id);
    start.check();
    if (!_noticeRenewalStorage(error)) {
      _setNotice(
        ApiErrorMessages.fromFailure(
          error,
          reachability: reachability,
          suggestStealth: suggestStealth,
        ),
      );
      if (ApiErrorMessages.networkFailure(error)) _adviseRestart(notice);
    }
    if (amnezia || hasAmneziaProfile) {
      _explainAmneziaFailure(error, amnezia: amnezia, at: location.id);
      if (error.code == 'amneziawg_version_unsupported' ||
          error.code == 'ipv6_unavailable') {
        await refreshLocations(quiet: true);
        start.check();
      }
    }
    return _refreshAfterCapacityFailure(error, location.id, check: start.check);
  }

  /// Returns true for a silent native start.
  bool _handleStartFailure(_TunnelStart start, Object error) {
    start.check();
    switch (error) {
      case VpnDisclosureCancelled():
        // "Not now" leaves the app usable and carries no error notice.
        _requestsGivenUp++;
      case _ControllerFailure():
        _publishStartFailure(error.code, _controllerFailureNotice(error));
      case NativeVpnException(:final code):
        _publishStartFailure(code, _startFailureNotice(code, start.protocol));
        final silent = _noteSilentStart(code, start.location.id);
        if (code == 'stealth_handshake_timeout') _requestStealthAfterFailure();
        return silent;
      default:
        _publishUnexpectedStartFailure();
    }
    return false;
  }

  void _publishUnexpectedStartFailure() => _publishStartFailure(
    'tunnel_start_failed',
    _controllerNotice(
      'tunnel_start_unexpected',
      diagnosticCode: 'APP-CONNECT · tunnel_start_unexpected',
    ),
  );

  /// A start that failed before native code reported its own state: [shown]
  /// tells it, and the error state says what it left. The last known
  /// protection (lockdown) decides what the error says, and so does the
  /// tunnel it replaces: one not yet stopped still runs.
  void _publishStartFailure(String messageCode, AppNotice shown) {
    final _LocationChangeOperation? change = _locationChangeOperation;
    if (change != null) {
      // Refused before its tunnel was stopped: native code still reports that
      // tunnel, and it still protects the traffic.
      if (change.tunnelInPlace && isTunnelActive) {
        _connectionNotice = notice = shown;
        return;
      }
      // The stop itself already said, with its own code, that it failed.
      if (messageCode == 'tunnel_stop_failed') return;
    }
    _connectionNotice = notice = shown;
    final bool gone = VpnAppController._leavesNoTunnel(tunnelState);
    tunnelState = VpnRuntimeState(
      phase: VpnRuntimePhase.error,
      // An OpenVPN engine that may remain is stopped before the next start.
      protocol: gone ? null : tunnelState.protocol,
      messageCode: messageCode,
      systemProtection: tunnelState.systemProtection,
      noTunnelLeft: gone,
      hostWithoutTunnel: VpnAppController._keepsHostWithoutTunnel(tunnelState),
    );
    if (VpnAppController._unansweredStarts.contains(messageCode)) {
      _adviseRestart(shown);
    }
  }

  /// [check] throws once this connection is no longer wanted, here too.
  Future<void> _prepareTunnelRequest(
    String accountId, {
    required void Function() check,
  }) => ConnectionTiming.measure('prepare.native', () async {
    if (_tunnel case final VpnSystemProtectionGateway gateway) {
      await _stored(
        () => gateway.prepareTunnelRequest(accountId: accountId),
        check: check,
      );
    }
    check();
  });
}

/// Local to one explicit attempt. Only the successful preparation can bind
/// a migration, so failures before that point still check the original work.
final class _TunnelStart {
  _TunnelStart({
    required this.profile,
    required this.session,
    required this.location,
    required this.protocol,
    required this.operation,
    required this.owner,
    required this.network,
    required this.afterGuestRenewal,
  });

  final UserProfile profile;
  final SessionIdentity session;
  final Location location;
  final VpnProtocol protocol;
  final SessionOperation operation;
  final ConnectionOwner owner;
  final IpActivationAttempt network;
  final bool afterGuestRenewal;
  bool enrolmentRefused = false;
  _MigrationContext? _migration;

  void check() {
    operation.check();
    network.check();
    _migration?.check();
  }

  void joinMigration(_MigrationContext? migration) {
    _migration = migration;
    migration?.check();
    migration?.connectionOwner = owner;
  }

  void releaseMigration() {
    _migration?.connectionOwner = null;
  }
}
