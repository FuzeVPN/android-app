part of 'app_controller.dart';

extension VpnLocationChange on VpnAppController {
  /// Opaque account-session identity for a confirmation dialog's ABA guard.
  Object get locationChangeSessionIdentity => _sessionOperation;

  bool get isChangingLocation => _locationChangeOperation != null;

  /// The confirmed location change still running, for its progress card.
  LocationChangeProgress? get locationChangeProgress {
    final change = _locationChangeOperation;
    if (change == null || !change.isCurrent) return null;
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
  /// key the API refused starts nothing: the saved choice does. A choice that
  /// could not be read covers nothing: the one shown is nobody's.
  ProtocolPreference _reconnectionPreference(Location location) {
    final saved = protocolPreference;
    final running = tunnelState.protocol;
    final read = !_unreadUiPreferences.contains('protocol');
    if (tunnelState.transport == VpnTransport.stealth) {
      return read && saved == ProtocolPreference.automatic
          ? saved
          : ProtocolPreference.stealth;
    }
    final covered =
        running == null ||
        (running == VpnProtocol.amneziaWg && _amneziaKeyRevoked) ||
        (read &&
            (running == saved.engine ||
                (saved == ProtocolPreference.automatic &&
                    running == VpnProtocol.amneziaWg &&
                    location.supports(saved.engine))));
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
    _locationChangeOperation?.activating = true;
  }

  /// The current session is live, or a guest's: past its end, that one is
  /// renewed by the connection it is needed for.
  bool get _sessionCarriesOn =>
      _session != null && (profile?.isGuest == true || _sessionLive(_session!));

  // An AmneziaWG profile no longer holds the device at its location: the
  // move releases it ([_releaseAmneziaForMove]).
  bool get canChangeLocation => _changeAllowed(null);

  bool _changeAllowed(_LocationChangeOperation? change) =>
      _tunnelWorkIdle(except: change) &&
      _sessionOperation.isCurrent &&
      isSignedIn &&
      _sessionCarriesOn &&
      sessionTermination == null &&
      !isInitializing &&
      openVpnRevocation == null &&
      (!isTunnelActive || isConnected || tunnelState.isReconnecting) &&
      !amneziaRenewalRequired;

  void _cancelLocationChange() {
    final change = _locationChangeOperation;
    final migration = _migrationContext;
    final saved = migration?.value;
    final held = _heldMigrationFollow;
    change?.invalidate();
    // The abandoned continuation keeps its own object and stops at its next
    // check; controls are released now, not when its request returns.
    _locationChangeOperation = null;
    _work.cancelNetworkAttempt();
    _requestsGivenUp++;
    // A cancelled migration may finish server-side, but its stale completion
    // must never continue this connection or replace a newer screen's state.
    _resetMigration();
    _releaseConnectionWork();
    // Keep a known server-side migration visible and locked after cancelling
    // this continuation. Rebind only its record; the old asynchronous owner
    // stays invalid and cannot restart a tunnel.
    if (saved != null && migration != null && migration.isAccountCurrent) {
      final rebound = _migrationScope()
        ..value = saved
        ..pollInFlight = migration.pollInFlight;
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
  /// session, and the account, this engine or this device is refused, or the
  /// API asked to wait before the next request (Retry-After). While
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
        (state.notBefore?.isAfter(DateTime.now()) ?? false) ||
        (state.availabilityAnswered &&
            !(state.availability?.acceptsEngine(engine) ?? false)) ||
        (device != null &&
            (state.refusedDevices.contains(device) ||
                state.rejectedRequests.contains('$device/$engine') ||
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
          (currentDevice != null || !_inventory.known)) {
        await _checkOpenVpnRequestDelay(account, device);
      } else if (protocol == VpnProtocol.amneziaWg &&
          currentDevice?.location?.id != target.id) {
        _checkAmneziaRetry(target.id);
      }
    } on ApiFailure catch (error) {
      change.check();
      _setApiFailureNotice(error);
      if (protocol == VpnProtocol.amneziaWg) {
        _explainAmneziaFailure(error, amnezia: true, at: target.id);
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
    if (!canChangeLocation) return;
    // Register the intent before any read. The tile can stop the tunnel
    // while preferences, the offer or a guest renewal are still pending.
    final active = tunnelState.protocol;
    final activeLocation =
        tunnelState.locationId ??
        activeDeviceLocation?.id ??
        selectedLocation?.id;
    final lineage = _sessionOperation.lineage;
    final account = profile?.userId;
    final device = currentDeviceId;
    final deviceEpoch = _deviceEpoch;
    late final _LocationChangeOperation change;
    // A guest token renewal keeps the account lineage: the confirmed change
    // continues with the new token. Any other session change cancels it.
    change = _LocationChangeOperation(
      sourceLocationId: activeLocation,
      targetLocationId: location.id,
      preference: protocolPreference,
      reconnect: reconnect,
      tunnelInPlace: isTunnelActive || errorMayHaveTunnel,
      matches: () =>
          !_disposed &&
          _sessionOperation.isCurrent &&
          identical(lineage, _sessionOperation.lineage) &&
          profile?.userId == account &&
          _sessionCarriesOn &&
          (change.connecting ||
              (currentDeviceId == device && _deviceEpoch == deviceEpoch)),
    );
    _locationChangeOperation = change;

    // An AmneziaWG key to renew, found during a wait below, was on no screen
    // when the user asked for this change.
    bool mayContinue() {
      change.check();
      if (_changeAllowed(change)) return true;
      if (amneziaRenewalRequired) _noticeAmneziaRenewal();
      return false;
    }

    Location? listed() =>
        locations.where((item) => item.id == location.id).firstOrNull;

    // After admission, omission alone is not a withdrawal (as in
    // _checkProtocolOffered). An explicit loss of P2P needs fresh consent.
    Location? checkedTarget([Location? fallback]) {
      change.check();
      final offered = listed() ?? fallback;
      if (offered == null || !offered.supports(change.protocol)) {
        _connectionNotice = notice = _controllerNotice(
          'protocol_unavailable_at_location',
        );
      } else if (!reconnect && location.p2pAllowed && !offered.p2pAllowed) {
        _connectionNotice = notice = AppNotice(
          titleKey: 'notice.controller.title',
          messageKey: 'locations.p2pWithdrawn',
          arguments: {'name': offered.displayName},
        );
      } else {
        return offered;
      }
      return null;
    }

    try {
      if (_unreadUiPreferences.contains('protocol')) {
        if (!await _rereadChoicesForConnection(change) || !mayContinue()) {
          return;
        }
        if (reconnect &&
            (!isConnected || tunnelState.locationId != location.id)) {
          return;
        }
      }
      // A tile can have started an older profile. A reconnection keeps
      // its protocol. Every new destination uses the saved choice.
      final kept = listed();
      change.preference = reconnect && kept != null
          ? _reconnectionPreference(kept)
          : protocolPreference;
      final protocol = change.protocol;
      if (_offerMayBeOutdated(kept, protocol) &&
          (!await _rereadOfferForConnection(change) || !mayContinue())) {
        return;
      }
      var target = checkedTarget();
      if (target == null) return;
      if (!reconnect && isConnected && activeLocation == target.id) return;
      // Renew through the current tunnel while it can carry a request.
      // A recovering tunnel is stopped first, then [_connect] renews.
      if ((_guestSessionNearExpiry || _guestRenewal != null) &&
          (reconnect || !tunnelState.isReconnecting)) {
        if (!await _explained(
          () => _renewGuestForConnection(allowCache: false),
        )) {
          return;
        }
        if (!mayContinue()) return;
        if (reconnect &&
            (!isConnected ||
                tunnelState.locationId != target.id ||
                tunnelState.protocol != active)) {
          return;
        }
        target = checkedTarget(reconnect ? null : target);
        if (target == null) return;
      }
      _clearNoticeForAttempt();
      notifyListeners();
      change.check();
      // Error also needs a confirmed native stop: its runtime may still exist.
      if (tunnelState.phase != VpnRuntimePhase.idle && !reconnect) {
        // With no tunnel to lose, [_connect] refuses once the location is
        // chosen, as it does from a VPN at rest.
        final candidate = target;
        if (!VpnAppController._leavesNoTunnel(tunnelState) &&
            !await _explained(
              () => _locationChangeAdmitted(change, candidate),
            )) {
          return;
        }
        // A move without a prepared profile needs the devices and, for
        // AmneziaWG, the catalogue. Keep the current tunnel when either
        // is known to be unavailable, even after a slow admission.
        AppNotice? heldNotice() =>
            _deviceDeferral?.notice ??
            (protocol == VpnProtocol.amneziaWg
                ? _catalogueDeferral?.notice
                : null);
        if (!VpnAppController._leavesNoTunnel(tunnelState) &&
            heldNotice() != null) {
          final prepared =
              account != null &&
              await _preparedProfileAvailable(
                account,
                candidate,
                change.preference,
              ) &&
              (change.preference != ProtocolPreference.stealth ||
                  await _stealthCacheProposable(locationId: candidate.id));
          change.check();
          final held = heldNotice();
          if (!prepared && held != null) {
            _connectionNotice = notice = held;
            return;
          }
        }
        // The profile or certificate read may have outlived the offer.
        target = checkedTarget(candidate);
        if (target == null) return;
        // Told before the stop: once the tunnel is gone, the tile never
        // offers the profile this change replaces (A7).
        _announceAppRequest(true);
        await disconnect(cancelPendingConnection: false);
        change.check();
        if (tunnelState.phase != VpnRuntimePhase.idle) return;
        if (protocol == VpnProtocol.openVpn) {
          change.openVpnMoveStop = _monitor.lastStop;
        }
      }
      change.check();
      _resetMigration();
      await _selectLocation(target);
      change.check();
      if (isIdentityBusy ||
          isConnecting ||
          isDisconnecting ||
          selectedLocation?.id != target.id ||
          (tunnelState.phase != VpnRuntimePhase.idle && !reconnect)) {
        return;
      }
      final preferenceNotice =
          notice?.messageKey == 'notice.preferenceSave.message' ? notice : null;
      // Existing connect owns device creation/migration from this point onward;
      // its identity and network-attempt guards validate those expected changes.
      change.connecting = true;
      await _connectWithGuestRetry(change: change);
      change.check();
      if (_heldNotice == null && preferenceNotice != null) {
        notice = preferenceNotice;
      }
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
        await _terminateSession(cause: SessionEndCause.expired);
      }
    } finally {
      if (identical(_locationChangeOperation, change)) {
        // A cancelled change already released its hold. A later one may
        // have told the quick tile to wait between its own stop and start.
        if (!isConnecting) _announceAppRequest(false);
        _locationChangeOperation = null;
        notifyListeners();
        // Refused while this change ran: no node answered it, and a second
        // silence asks for the configurations again.
        if (_inventory.hadSilentStart) _prepareProfilesInBackground();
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
  // Frozen after the initial read of any previously unreadable choice.
  ProtocolPreference preference;
  final bool reconnect;
  final bool Function() matches;

  /// The tunnel to replace still runs: this controller has not asked for its
  /// stop yet.
  bool tunnelInPlace;

  /// Only the stop made for this OpenVPN move can justify a late HTTP retry.
  Duration? openVpnMoveStop;

  VpnProtocol get protocol => preference.engine;
  bool activating = false;
  bool connecting = false;

  @override
  bool get isCurrent => super.isCurrent && matches();
}
