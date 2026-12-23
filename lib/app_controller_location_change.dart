part of 'app_controller.dart';

extension VpnLocationChange on VpnAppController {
  /// Opaque account-session identity for a confirmation dialog's ABA guard.
  Object get locationChangeSessionIdentity => _sessionOperation;

  bool get isChangingLocation => _locationChangeOperation != null;

  /// The confirmed location change still running, for its progress card.
  LocationChangeProgress? get locationChangeProgress {
    final change = _locationChangeOperation;
    if (change == null || change.finished || !change.isCurrent) return null;
    return LocationChangeProgress(
      sourceLocationId: change.sourceLocationId,
      targetLocationId: change.targetLocationId,
      protocol: change.protocol,
      activating: change.activating,
      tunnelInPlace: change.tunnelInPlace,
    );
  }

  /// The protocol choice a connection follows: the saved one, except while a
  /// tunnel is reconnected with its own ([_reconnectionPreference]).
  ProtocolPreference get _connectionPreference =>
      _locationChangeOperation?.preference ?? protocolPreference;

  /// Applying a list of apps keeps the tunnel's protocol, whatever older
  /// profile the tile started it from. The saved choice stays when it covers
  /// that protocol: Automatic also falls back to AmneziaWG and to Stealth,
  /// and Stealth never lets a direct tunnel replace its own. An AmneziaWG
  /// key the API refused starts nothing: the saved choice does.
  ProtocolPreference _reconnectionPreference(Location location) {
    final saved = protocolPreference;
    final running = tunnelState.protocol;
    if (tunnelState.transport == VpnTransport.stealth) {
      return saved == ProtocolPreference.automatic
          ? saved
          : ProtocolPreference.stealth;
    }
    final covered =
        running == null ||
        running == saved.engine ||
        (running == VpnProtocol.amneziaWg && _amneziaKeyRevoked) ||
        (saved == ProtocolPreference.automatic &&
            running == VpnProtocol.amneziaWg &&
            location.supports(saved.engine));
    return covered ? saved : ProtocolPreference.ofEngine(running);
  }

  /// Whether the connection page shows the location-change card: a server
  /// migration, or any OpenVPN change, with or without one. A WireGuard change
  /// takes under a second and the connection card already states it.
  bool get showsLocationChangeProgress =>
      locationMigration != null ||
      locationChangeProgress?.protocol == VpnProtocol.openVpn;

  // The server reported its new node activating, or ready, during this change:
  // the card never goes back to its preparation step afterwards.
  void _noteLocationChangeActivation() {
    final change = _locationChangeOperation;
    if (change != null && !change.finished) change.activating = true;
  }

  // An AmneziaWG profile no longer holds the device at its location: the
  // move releases it ([_releaseAmneziaForMove]).
  bool get canChangeLocation =>
      _canConnectAtLocation && !amneziaRenewalRequired;

  bool get _canConnectAtLocation =>
      !_disposed &&
      _sessionOperation.isCurrent &&
      isSignedIn &&
      _session != null &&
      _sessionLive(_session!) &&
      sessionTermination == null &&
      !isInitializing &&
      !isAuthenticating &&
      !isChangingLocation &&
      !isConnecting &&
      !isIdentityBusy &&
      !isRevoking &&
      _disconnectsInFlight == 0 &&
      openVpnRevocation == null &&
      !isLocationMigrationLocked &&
      (tunnelState.phase == VpnRuntimePhase.idle ||
          tunnelState.phase == VpnRuntimePhase.error ||
          tunnelState.phase == VpnRuntimePhase.connected ||
          tunnelState.isReconnecting);

  void _cancelLocationChange() {
    final change = _locationChangeOperation;
    final migration = _migrationContext;
    final saved = migration?.value;
    final held = _heldMigrationFollow;
    change?.invalidate();
    // The abandoned continuation keeps its own object and stops at its next
    // check; controls are released now, not when its request returns.
    if (change != null) {
      change.finished = true;
      _locationChangeOperation = null;
    }
    _networkAttemptEpoch++;
    // A cancelled migration may finish server-side, but its stale completion
    // must never continue this connection or replace a newer screen's state.
    _resetMigration();
    _releaseConnectionWork();
    // Keep a known server-side migration visible and locked after cancelling
    // this continuation. Rebind only its record; the old asynchronous owner
    // stays invalid and cannot restart a tunnel.
    if (saved != null && migration != null && migration.isAccountCurrent) {
      final rebound = _migrationScope()..value = saved;
      // A follow a running tunnel held stays held: this stop or cancellation
      // is what may let it start ([_followMigrationHeldByTunnel]).
      if (held != null && identical(held.context, migration)) {
        _heldMigrationFollow = (
          context: rebound,
          migrationId: held.migrationId,
        );
      }
    }
  }

  /// Stealth cannot have entries for [target]: the mode was read for this
  /// session, and the account, this engine or this device is refused. While
  /// it was not read, or for a location alone, the entries request of the
  /// connection decides; entries still valid for [target] need none.
  bool _stealthRefusalKnown(Location target) {
    final state = _stealth;
    final engine = _stealthEngineStatus?.version;
    if (state == null || engine == null) return false;
    final device = currentDeviceId;
    if (stealthProposable &&
        _stealthCacheValid(state, device) &&
        state.cache?.locationId == target.id) {
      return false;
    }
    return state.loginRequired ||
        (state.availabilityAnswered &&
            !(state.availability?.acceptsEngine(engine) ?? false)) ||
        (device != null &&
            (state.refusedDevices.contains(device) ||
                state.outdatedEngines[device] == engine));
  }

  /// Whether anything this device already knows refuses a connection at
  /// [target], which is then shown. Asked before the tunnel in place is
  /// stopped for it: the user would lose that tunnel for nothing. What only
  /// the API can refuse comes after the stop: a location is often changed
  /// because its tunnel no longer answers, and the API is reached through it.
  Future<bool> _locationChangeAdmitted(
    _LocationChangeOperation change,
    Location target,
  ) async {
    if (_confirmationMayAllowVpn &&
        !await _rereadProfileForConnection(change)) {
      return false;
    }
    change.check();
    final protocol = change.protocol;
    if (!_connectionAdmitted(target, protocol)) return false;
    if (change.preference == ProtocolPreference.stealth &&
        _stealthRefusalKnown(target)) {
      notice = _startFailureNotice('stealth_entries_unavailable', protocol);
      return false;
    }
    final account = profile?.userId;
    final device = currentDeviceId;
    try {
      if (protocol == VpnProtocol.openVpn &&
          account != null &&
          device != null &&
          (currentDevice != null || !_deviceListKnown)) {
        await _checkOpenVpnRequestDelay(account, device);
      } else if (protocol == VpnProtocol.amneziaWg &&
          currentDevice?.location?.id != target.id) {
        _checkAmneziaRetry();
      }
    } on ApiFailure catch (error) {
      change.check();
      _setApiFailureNotice(error);
      if (protocol == VpnProtocol.amneziaWg) {
        _explainAmneziaFailure(error, amnezia: true);
      }
      return false;
    } on NativeVpnException catch (error) {
      change.check();
      notice = _nativeNotice(error.code, protocol: protocol);
      return false;
    }
    change.check();
    return true;
  }

  /// [reconnect]: the target may be where the tunnel already is; it then
  /// reconnects there, as split tunneling does to apply a new list. That
  /// tunnel protects the traffic until the next one can start: [_connect]
  /// stops it once nothing but native code is left to ask.
  Future<void> changeLocationAndConnect(
    Location location, {
    bool reconnect = false,
  }) async {
    bool canProceed() =>
        canChangeLocation ||
        (reconnect &&
            _canConnectAtLocation &&
            !amneziaRenewalRequired &&
            tunnelState.locationId == location.id);
    if (!canProceed()) return;
    final candidates = locations.where((item) => item.id == location.id);
    final Location? target = candidates.isEmpty ? null : candidates.first;
    // A tile can have started an older profile. Each new user request
    // follows the saved choice, including Automatic after a fallback; a
    // reconnection keeps the protocol of its tunnel.
    final active = tunnelState.protocol;
    final preference = reconnect && target != null
        ? _reconnectionPreference(target)
        : protocolPreference;
    final protocol = preference.engine;
    if (target == null || !target.supports(protocol)) {
      notice = _controllerNotice('protocol_unavailable_at_location');
      notifyListeners();
      return;
    }
    final activeLocation =
        tunnelState.locationId ??
        activeDeviceLocation?.id ??
        selectedLocation?.id;
    if (!reconnect && isConnected && activeLocation == target.id) return;
    // Renew a guest token about to expire while the current tunnel still
    // runs: a refused renewal leaves that tunnel untouched, with a notice
    // that names the phone's network when it is the cause.
    if (_guestSessionNearExpiry) {
      if (!await _renewGuestForConnection(allowCache: false)) return;
      if (!canProceed()) return;
      // Renewal may have refreshed the catalogue or replaced the tunnel.
      // A reconnect may only stop the tunnel for the original destination.
      if (reconnect &&
          (!isConnected ||
              tunnelState.locationId != target.id ||
              tunnelState.protocol != active ||
              !locations.any(
                (item) => item.id == target.id && item.supports(protocol),
              ))) {
        return;
      }
    }

    final lineage = _sessionOperation.lineage;
    final account = profile?.userId;
    final device = currentDeviceId;
    final deviceEpoch = _deviceEpoch;
    late final _LocationChangeOperation change;
    // A guest token renewal keeps the account lineage: the confirmed change
    // continues with the new token. Any other session change cancels it.
    change = _LocationChangeOperation(
      sourceLocationId: activeLocation,
      targetLocationId: target.id,
      preference: preference,
      reconnect: reconnect,
      tunnelInPlace: isTunnelActive,
      matches: () =>
          !_disposed &&
          _sessionOperation.isCurrent &&
          identical(lineage, _sessionOperation.lineage) &&
          (change.finished || identical(change, _locationChangeOperation)) &&
          profile?.userId == account &&
          _session != null &&
          _sessionLive(_session!) &&
          (change.connecting ||
              (currentDeviceId == device && _deviceEpoch == deviceEpoch)),
    );
    _locationChangeOperation = change;
    _clearNoticeForAttempt();
    notifyListeners();
    try {
      change.check();
      // Error also needs a confirmed native stop: its runtime may still exist.
      if (tunnelState.phase != VpnRuntimePhase.idle && !reconnect) {
        // With no tunnel to lose, [_connect] refuses once the location is
        // chosen, as it does from a VPN at rest.
        if (!VpnAppController._leavesNoTunnel(tunnelState) &&
            !await _locationChangeAdmitted(change, target)) {
          return;
        }
        // Told before the stop: once the tunnel is gone, the tile never
        // offers the profile this change replaces (A7).
        _announceAppRequest(true);
        await disconnect(cancelPendingConnection: false);
        change.check();
        if (tunnelState.phase != VpnRuntimePhase.idle) return;
      }
      change.check();
      _resetMigration();
      await _selectLocation(target);
      change.check();
      if (isIdentityBusy ||
          isConnecting ||
          _disconnectsInFlight > 0 ||
          selectedLocation?.id != target.id ||
          (tunnelState.phase != VpnRuntimePhase.idle && !reconnect)) {
        return;
      }
      final preferenceNotice =
          notice?.messageKey == 'notice.preferenceSave.message' ? notice : null;
      // Existing connect owns device creation/migration from this point onward;
      // its identity and network-attempt guards validate those expected changes.
      change.connecting = true;
      if (await _connect(locationChange: change)) {
        await _connect(locationChange: change, afterGuestRenewal: true);
      }
      change.check();
      if (notice == null && preferenceNotice != null) notice = preferenceNotice;
    } on SessionOperationCancelled {
      // Cancellation, a different account or a user stop never schedules a retry.
      // A registered token that expired during the change ends like any expiry
      // the device clock finds, never as a silent stop (A13-dart-vpn-01).
      final AuthSession? current = _session;
      if (!_disposed &&
          sessionTermination == null &&
          _sessionOperation.isCurrent &&
          identical(lineage, _sessionOperation.lineage) &&
          profile?.userId == account &&
          profile?.isGuest == false &&
          profile?.profileRedacted == false &&
          current != null &&
          !_sessionLive(current)) {
        await _terminateSession(expired: true);
      }
    } finally {
      // A change that ended between its stop and its connection.
      if (!isConnecting) _announceAppRequest(false);
      if (identical(_locationChangeOperation, change)) {
        change.finished = true;
        _locationChangeOperation = null;
        notifyListeners();
        // Refused while this change ran: no node answered it, and a second
        // silence asks for the configurations again.
        if (_silentStarts != null) _prepareProfilesInBackground();
      }
    }
  }
}

/// Where a confirmed location change goes, with which protocol, and whether
/// the server already reported the new node activating.
class LocationChangeProgress {
  const LocationChangeProgress({
    required this.sourceLocationId,
    required this.targetLocationId,
    required this.protocol,
    this.activating = false,
    this.tunnelInPlace = false,
  });

  final String? sourceLocationId;
  final String targetLocationId;
  final VpnProtocol protocol;
  final bool activating;

  /// The tunnel shown is still the one being replaced.
  final bool tunnelInPlace;
}

class _LocationChangeOperation extends SessionOperation {
  _LocationChangeOperation({
    required this.sourceLocationId,
    required this.targetLocationId,
    required this.preference,
    required this.reconnect,
    required this.tunnelInPlace,
    required this.matches,
  });
  final String? sourceLocationId;
  final String targetLocationId;
  final ProtocolPreference preference;
  final bool reconnect;
  final bool Function() matches;

  /// The tunnel to replace still runs: this controller has not asked for its
  /// stop yet.
  bool tunnelInPlace;
  VpnProtocol get protocol => preference.engine;
  bool activating = false;
  bool connecting = false;
  bool finished = false;

  @override
  bool get isCurrent => super.isCurrent && matches();

  @override
  void check() {
    if (!isCurrent) throw const SessionOperationCancelled();
  }
}
