part of 'app_controller.dart';

/// No configuration or secret is retained in the controller. A job owns
/// one admission and one node. A tap can join it while the first device's
/// binding is being persisted, without issuing a second registration.
class _ProfilePreparation {
  _ProfilePreparation(
    this.session,
    this.locationId,
    this.firstWireGuard,
    this.renewal,
  );

  final SessionOperation session;
  final String locationId;
  final scope = SessionOperation();
  final binding = Completer<void>();
  late final Future<void> done;
  bool firstWireGuard;

  /// Both configurations are asked for again: no node answers those kept.
  final SilentStart? renewal;
  bool get renews => renewal != null;

  /// The API accepted the AmneziaWG profile, which its node still activates.
  bool activating = false;

  /// It ended without an answer of the API.
  bool unanswered = false;
  String? boundId;
  int? boundEpoch;

  void finishBinding(IpActivationAttempt attempt) {
    if (binding.isCompleted) return;
    boundId = attempt.deviceId;
    boundEpoch = attempt.deviceEpoch;
    binding.complete();
  }
}

bool _activeProfile(VpnDevice? device, VpnProtocol protocol) =>
    device?.profiles.any(
      (profile) => profile.protocol == protocol && profile.status == 'active',
    ) ??
    false;

bool _activeWireGuard(VpnDevice? device) =>
    _activeProfile(device, VpnProtocol.wireGuard);

bool _activeOpenVpn(VpnDevice? device) =>
    _activeProfile(device, VpnProtocol.openVpn);

extension VpnDeviceDoubt on VpnAppController {
  /// What a connection waits for the API (the access, the list) before it
  /// trusts the prepared profile all the same: an API that is out of reach
  /// must not hold it. The first wait it leaves unanswered is the last one
  /// ([IpActivationAttempt.apiSilent]).
  static const Duration _doubtWait = Duration(seconds: 5);

  /// A start whose servers all stayed silent.
  static const Set<Object?> _silentStartCodes = {
    'wireguard_handshake_timeout',
    'stealth_handshake_timeout',
  };

  /// Only the list requested after a change can settle that change.
  void _publishDevices(DeviceList received, DeviceDoubt? doubt) {
    deviceList = received;
    if (_inventory.listReceived(doubt) && hasAmneziaProfile) {
      // Still listed there, it was not removed: that request never arrived.
      _removedAmneziaAt.remove((
        _sessionOperation.lineage,
        activeDeviceLocation?.id,
      ));
    }
    _selectTiedLocation();
  }

  /// An accepted change is in [deviceList]: an older read must not erase it.
  void _deviceChangeApplied() {
    _devices.invalidate();
    _inventory.changeApplied();
  }

  /// A device the API removed leaves the list at once, with its place in the
  /// quota: the read that follows can fail.
  void _removeFromDevices(String deviceId) {
    _deviceChangeApplied();
    deviceList = DeviceList(
      limit: deviceList.limit,
      devices: List.unmodifiable([
        for (final item in deviceList.devices)
          if (item.deviceId != deviceId) item,
      ]),
    );
  }

  /// Whether the connection to the API failed before the request could leave.
  bool _neverSent(ApiNetworkException error) =>
      const {'dns', 'connect', 'tls'}.contains(error.stage);

  /// Whether [error] proves that a request to move the device moved nothing:
  /// refused, or it never reached the API. A migration is refused with
  /// target_unavailable before anything is written. A 503 of another code may
  /// come after a part of the move.
  bool _movedNothing(ApiFailure error) => switch (error) {
    ApiNetworkException() => _neverSent(error),
    ApiException(
      statusCode: 503,
      code: 'capacity_unavailable' ||
          'ipv6_unavailable' ||
          'target_unavailable',
    ) =>
      true,
    _ => DeviceInventory.refused(error),
  };

  /// [DeviceInventory.sendChange], for a request that may move this device to
  /// [location]. The node of its former place then no longer knows it: the
  /// quick tile stops offering that place before the request leaves, and
  /// offers it again only once the device is known not to have moved.
  Future<T> _sendDeviceMove<T>(
    Location location,
    Future<T> Function() send, {
    required void Function() check,
  }) async {
    final gateway = _tunnel is QuickTilePlaceGateway
        ? _tunnel as QuickTilePlaceGateway
        : null;
    final account = profile?.userId, device = currentDeviceId;
    // The tile only offers the profile of the device known here.
    if (gateway == null || account == null || device == null) {
      return _inventory.sendChange(send);
    }
    await _safe<void>(
      _stored(
        () => gateway.leaveQuickTilePlace(
          accountId: account,
          deviceId: device,
          locationId: location.id,
        ),
        check: check,
      ),
    );
    var mayHaveMoved = false;
    try {
      check();
      mayHaveMoved = true;
      return await _inventory.sendChange(send);
    } on ApiFailure catch (error) {
      mayHaveMoved = !_movedNothing(error);
      rethrow;
    } finally {
      if (!mayHaveMoved) {
        await _safe<void>(
          _stored(
            () => gateway.keepQuickTilePlace(
              accountId: account,
              deviceId: device,
            ),
            // Cancelled or not: native code keeps what is newer.
            check: () {
              if (_disposed) throw const SessionOperationCancelled();
            },
          ),
        );
      }
    }
  }

  /// A device the API created for an action cancelled meanwhile. It exists and
  /// holds a place: its identifier is kept, as any accepted one is, and
  /// nothing starts. [from] is the identity that asked for it. Whatever is
  /// newer owns the identity, except a connection that waits for this answer
  /// ([_settleDevicesForConnection]): it goes on with that device.
  Future<void> _keepCreatedDevice({
    required _IdentityOperation from,
    required void Function() check,
    required String deviceId,
    required Location location,
    required VpnProtocol protocol,
    required Future<void> Function() store,
  }) async {
    try {
      check();
      return;
    } on SessionOperationCancelled {
      if (_disposed ||
          !from.isCurrent ||
          _work.mutation != null ||
          (_work.owner != null && !_inventory.awaitingAnswer)) {
        return;
      }
      currentDeviceId = deviceId;
      _inventory.adoptCreatedDevice(deviceId, _deviceEpoch);
      _updateProfiles(deviceId, location, [
        VpnProfile(protocol: protocol, status: 'active'),
      ]);
      notifyListeners();
      // Unwritten, it still serves this process.
      await _safe<void>(
        _sessionWrite(
          _sessionOperation,
          store,
          identityContext: _identityScope(deviceId),
        ),
      );
    }
  }

  /// No node answered a start of [location]'s profiles: this device may have
  /// been removed or moved from elsewhere, which only the list tells. A list
  /// just read again told it already; the node may then have changed, and a
  /// second silence in a row asks for the configurations again. Whether
  /// [_prepareProfilesInBackground] has something to do for it.
  bool _noteSilentStart(String? code, String? location) {
    final device = currentDeviceId;
    if (_preparedGateway == null ||
        device == null ||
        location == null ||
        !_silentStartCodes.contains(code)) {
      return false;
    }
    _inventory.noteSilentStart(device, location);
    return true;
  }

  /// Something suggests that this device may be gone from the account.
  void _doubtDevices() {
    if (_preparedGateway != null && currentDeviceId != null) {
      _inventory.suspectRemoval();
    }
  }

  /// The list the API gave, not in doubt, no longer holds this device.
  bool get _deviceGone =>
      _inventory.confirmed && currentDeviceId != null && currentDevice == null;

  /// The account no longer lists this device: it was removed elsewhere, and
  /// only the next connection of the user registers it again, or its account
  /// once this session cannot ([_claimedElsewhere]). Told once, also
  /// in place of the failed start it explains. Any other notice keeps the
  /// slot: a later read tells it. A list still in doubt may be older than the
  /// device itself.
  void _tellDeviceRemoved() {
    if (!_deviceGone ||
        isIdentityBusy ||
        _inventory.removalTold(_deviceEpoch)) {
      return;
    }
    final shown = _heldNotice;
    if (shown != null &&
        !(_isNativeNotice(shown) &&
            _silentStartCodes.contains(shown.arguments['code']))) {
      return;
    }
    final account = _claimedElsewhere;
    _inventory.announceRemoval(_deviceEpoch, blocked: account);
    notice = AppNotice(
      titleKey: 'notice.controller.title',
      messageKey: switch ((account, isTunnelActive)) {
        (false, false) => 'devices.removed',
        (false, true) => 'devices.removedVpnOn',
        (true, false) => 'guest.deviceBlocked',
        (true, true) => 'guest.deviceRemovedVpnOn',
      },
      arguments: const {'code': 'device_revoked'},
    );
    // It explains the failed start whose notice it replaces.
    if (shown != null) _connectionNotice = notice;
  }

  /// Before a connection relies on what this controller knows of the device:
  /// first the answer to a request a cancelled action left under way, then the
  /// list, for a protocol that would start from a prepared profile. The API may
  /// be out of reach and the profile still good: nothing here refuses it.
  Future<void> _settleDevicesForConnection(IpActivationAttempt attempt) =>
      _inventory.settleForConnection(
        attempt,
        usesCache:
            _preparedGateway != null &&
            _connectionPreference != ProtocolPreference.openVpn,
        // A pending key revocation needs the very read that decides whether
        // to discard the key. A server delay also forbids racing that read.
        // Otherwise a silent background request must not hold the next tap.
        joinBackground: _amneziaRevocation != null || _deviceDeferral != null,
        wait: _doubtWait,
        refresh: () => _refreshDevicesForConnection(networkAttempt: attempt),
        unauthorized: _isUnauthorized,
      );
}

extension _PreparedProfiles on VpnAppController {
  PreparedVpnGateway? get _preparedGateway =>
      _tunnel is PreparedVpnGateway ? _tunnel as PreparedVpnGateway : null;

  void _cancelProfilePreparation() {
    _profilePreparation?.scope.invalidate();
    _profilePreparation = null;
    _preparationRetry?.timer.cancel();
    _preparationRetry = null;
  }

  /// Triggered by successful account, catalogue and device reads, and on
  /// foreground return. It never requests VPN permission or moves a device.
  void _prepareProfilesInBackground({bool afterRegistration = false}) {
    final gateway = _preparedGateway;
    final operation = _sessionOperation;
    if (gateway == null ||
        _disposed ||
        !operation.isCurrent ||
        _preparationRetry?.mandatory == true ||
        !isSignedIn) {
      return;
    }
    // Read a doubtful list before preparing or discarding anything. An
    // imminent connection reads it itself. This also honours Retry-After.
    if (_inventory.inDoubt) {
      if (!isIdentityBusy && _locationChangeOperation?.connecting != false) {
        _inventory.rereadInBackground(() => _refreshDevices(quiet: true));
      }
      return;
    }
    final account = profile;
    final location = _amneziaLocation;
    if (_api is! AmneziaApiRepository ||
        account == null ||
        !account.canUseVpn ||
        _unconfirmedAddress(account) ||
        !_sessionLive(_session!) ||
        !_inventory.known ||
        location == null ||
        !location.supports(VpnProtocol.wireGuard) ||
        _inventory.removedIn(operation.lineage) ||
        (!afterRegistration && (isIdentityBusy || isChangingLocation)) ||
        isDisconnecting ||
        isLocationMigrationLocked ||
        openVpnRevocation != null ||
        (isTunnelActive && tunnelState.locationId != location.id)) {
      return;
    }
    final running = _profilePreparation;
    if (running?.session == operation && running?.locationId == location.id) {
      return;
    }
    _cancelProfilePreparation();
    final device = currentDevice;
    if (currentDeviceId == null &&
        deviceList.devices.length >= deviceList.limit) {
      return;
    }
    final job = _ProfilePreparation(
      operation,
      location.id,
      afterRegistration,
      _inventory.configurationsDoubted(currentDeviceId, location.id),
    );
    _profilePreparation = job;
    final identity = _identityOf(_session);
    final attempt = IpActivationAttempt(
      deviceId: currentDeviceId,
      deviceEpoch: _deviceEpoch,
      matches: (attempt) =>
          !_disposed &&
          operation.isCurrent &&
          job.scope.isCurrent &&
          identical(job, _profilePreparation) &&
          _work.mutation == null &&
          !isDisconnecting &&
          !isLocationMigrationLocked &&
          selectedLocation?.id == location.id &&
          profile?.canUseVpn == true &&
          _identityIs(
            account.userId,
            identity,
            attempt.deviceId,
            attempt.deviceEpoch,
          ),
    )..requestIpv6 = location.supportsIpv6;

    job.done = ConnectionTiming.unobserved(() async {
      try {
        await _prepareDeviceProfiles(
          job,
          attempt,
          gateway,
          account,
          location,
          device,
        );
      } on SessionOperationCancelled {
        // A superseded response must not bind or activate a new identity.
      } on ApiFailure catch (error) {
        job.unanswered = ApiErrorMessages.networkFailure(error);
        try {
          attempt.check();
          await _handleSessionFailure(error, operation);
          attempt.check();
          _schedulePreparationRetry(error);
        } on SessionOperationCancelled {
          // A replacement session owns its own preparation.
        }
      } catch (_) {
        // A locked Keystore or a partial response leaves the existing cache
        // intact. The next foreground event can safely retry.
      } finally {
        // Registration can succeed before a failed write. A waiting tap
        // adopts that binding, retries the write and reports a lasting failure.
        job.finishBinding(attempt);
        if (identical(_profilePreparation, job)) {
          _profilePreparation = null;
          if (!_disposed && operation.isCurrent) notifyListeners();
        }
      }
    });
  }

  /// Nothing prepared for the previous location serves the next one. A list
  /// missed since the account opened is still asked for.
  void _leavePreparedLocation() {
    _cancelProfilePreparation();
    if (!_inventory.known && deviceListMayBeOutdated && !isLoadingDevices) {
      _schedulePreparationRetry(const ApiNetworkException());
    }
  }

  /// A list missed again ([listMissedAgain]) is asked for every thirty seconds
  /// at most. What this adds to the delay of the API holds nothing else, nor
  /// does a read held here: its delay keeps counting while the phone sleeps.
  void _schedulePreparationRetry(
    ApiFailure failure, {
    bool listMissedAgain = false,
  }) {
    if (_preparedGateway == null ||
        _disposed ||
        !_sessionOperation.isCurrent ||
        (failure is! ApiNetworkException &&
            failure is! _DeviceReadDeferred &&
            failure.code != 'account_changed_concurrently' &&
            failure.statusCode != 429 &&
            (failure.statusCode ?? 0) < 500)) {
      return;
    }
    final least = listMissedAgain ? 30 : 1;
    final seconds =
        failure.retryAfterSeconds ?? (failure.statusCode == 429 ? 60 : 30);
    final mandatory =
        failure is! _DeviceReadDeferred &&
        (failure.retryAfterSeconds != null || failure.statusCode == 429) &&
        !(listMissedAgain && seconds < least);
    if (_preparationRetry?.mandatory == true && !mandatory) return;
    _preparationRetry?.timer.cancel();
    final timer = Timer(Duration(seconds: max(least, seconds)), () {
      _preparationRetry = null;
      if (_monitor.hidden) return;
      // A list never read since the account opened prepares nothing.
      if (!_inventory.known && !isLoadingDevices && !isIdentityBusy) {
        unawaited(_refreshDevices(quiet: true, again: true));
      } else {
        _prepareProfilesInBackground();
      }
    });
    _preparationRetry = (timer: timer, mandatory: mandatory);
  }

  Future<void> _prepareDeviceProfiles(
    _ProfilePreparation job,
    IpActivationAttempt attempt,
    PreparedVpnGateway gateway,
    UserProfile account,
    Location location,
    VpnDevice? device,
  ) async {
    attempt.check();
    final bound = currentDeviceId;
    // Among the listed devices may be the one of an AmneziaWG creation whose
    // answer was lost, even before the process ended: the key it presented is
    // still here. A WireGuard registration would take a second place; the
    // next connection finds that device again with the same key.
    if (_tunnel case final AmneziaNativeGateway tunnel
        when bound == null && deviceList.devices.isNotEmpty) {
      if (await tunnel.hasAmneziaIdentity(accountId: account.userId)) return;
      attempt.check();
    }

    Future<void> discard(String id, bool amnezia) => _stored(
      () => gateway.discardPreparedProfile(
        accountId: account.userId,
        deviceId: id,
        locationId: location.id,
        amnezia: amnezia,
      ),
      check: attempt.check,
    );

    if (bound != null && device?.location?.id != location.id) {
      // A confirmed removal invalidates both slots. A different selected
      // location has to go through the explicit migration path.
      if (device == null) {
        for (final amnezia in [false, true]) {
          attempt.check();
          await discard(bound, amnezia);
        }
        attempt.check();
        _stealth?.target = null;
        _stealth?.cache = null;
      }
      return;
    }

    Future<bool> cached(bool amnezia) async {
      final id = currentDeviceId;
      if (id == null) return false;
      final found = await gateway.hasCachedProfile(
        accountId: account.userId,
        deviceId: id,
        locationId: location.id,
        amnezia: amnezia,
      );
      attempt.check();
      if (!found) return false;
      final active = amnezia
          ? hasAmneziaProfile && amneziaProposable && !_amneziaKeyRevoked
          : _activeWireGuard(currentDevice);
      if (active) return true;
      await discard(id, amnezia);
      attempt.check();
      if (!amnezia) {
        _stealth?.target = null;
        _stealth?.cache = null;
      }
      return false;
    }

    final hasWireGuard = await cached(false);
    attempt.check();
    final hasAmnezia = await cached(true);
    attempt.check();
    job.firstWireGuard |= !hasWireGuard;
    if (hasWireGuard && bound != null && _stealthGateway != null) {
      final state = _stealthStateForSession();
      if (state != null && state.target == null) {
        await _readStealthCache(state, account.userId, bound);
        attempt.check();
        state.target ??= _cachedStealthTarget(
          account.userId,
          bound,
          location.id,
        );
      }
    }
    final previous = _stealth?.target;
    final previousMatches =
        previous != null &&
        previous.deviceId == bound &&
        previous.locationId == location.id;
    if (!hasWireGuard || !previousMatches || job.renews) {
      final key = await _tunnel.getOrCreateWireGuardPublicKey(
        accountId: account.userId,
      );
      attempt.check();
      final registration = await _wireGuardConfiguration(
        attempt,
        device,
        key,
        location,
        renewRevokedKey: false,
      );
      attempt.check();
      if (bound != null && registration.configuration.deviceId != bound) {
        throw const SessionOperationCancelled();
      }
      await _rememberDevice(
        account.userId,
        registration.configuration,
        location,
        publicKey: registration.publicKey,
        networkAttempt: attempt,
      );
      attempt.check();
    }
    job.finishBinding(attempt);
    notifyListeners();
    attempt.check();

    // The two attachments are independent once WireGuard is active. The
    // stealth POST does not wait behind an AmneziaWG 202 and its polls.
    final entries = _prepareStealthEntries(attempt);
    try {
      if ((!hasAmnezia || job.renews) &&
          amneziaProposable &&
          !_amneziaKeyRevoked &&
          !_removedAmneziaAt.contains((job.session.lineage, location.id))) {
        _checkAmneziaRetry(location.id);
        attempt.requestIpv6 = location.supportsAmneziaIpv6;
        try {
          await _activateAmnezia(
            account,
            attempt,
            null,
            missingDevice: false,
            preparation: job.scope,
          );
        } on ApiFailure catch (error) {
          attempt.check();
          if (error.code == 'device_identity_revoked') {
            _amneziaRenewalLineage = job.session.lineage;
          }
          if (error.retryAfterSeconds != null) {
            _keepAmneziaRetry(error, job.session.lineage, location.id);
          }
          rethrow;
        }
      }
    } finally {
      await entries;
    }
    if (job.renewal case final renewal?) _inventory.profilesRenewed(renewal);
  }

  Future<void> _prepareStealthEntries(IpActivationAttempt attempt) async {
    try {
      final state = _stealth;
      final target = state?.target;
      if (state == null || target == null || !_activeWireGuard(currentDevice)) {
        return;
      }
      final engine = await _stealthEngineVersion();
      attempt.check();
      if (engine == null) return;
      if (!state.availabilityAnswered) {
        await _readStealthAvailabilityOnce(state);
      }
      attempt.check();
      await state.serial(() async {
        attempt.check();
        if (!_stealthTargetCurrent(state, target)) return;
        await _readStealthCache(state, target.accountId, target.deviceId);
        attempt.check();
        if (_stealthTargetCurrent(state, target) &&
            _stealthEntriesWanted(state, target, engine, occasion: false)) {
          await _requestStealthEntries(
            state,
            target,
            engine,
            check: attempt.check,
          );
        }
      });
    } catch (_) {
      // Stealth is optional and its refusals follow the cache contract.
    }
  }

  /// When the tap races the first registration, adopt only that job's
  /// binding. Once WireGuard is available, bound the wait for secondary
  /// profiles so a silent API or a slow node cannot hold the direct connection
  /// indefinitely.
  Future<void> _joinProfilePreparation(
    IpActivationAttempt attempt,
    Location location,
  ) async {
    final job = _profilePreparation;
    if (job == null ||
        job.session != _sessionOperation ||
        job.locationId != location.id) {
      return;
    }
    Future<void> rest(Duration limit, {void Function()? onTimeout}) async {
      await job.session.wait(
        job.scope.wait(job.done.timeout(limit, onTimeout: onTimeout ?? () {})),
      );
      attempt.check();
      if (job.unanswered) attempt.apiSilent = true;
    }

    if (job.renews) {
      // No node answered these caches twice: what replaces them is awaited,
      // within what a blocked API may cost.
      return rest(
        VpnDeviceDoubt._doubtWait,
        onTimeout: () => attempt.apiSilent = true,
      );
    }
    // Existing caches have priority over a blocked API. The initial
    // registration owns the only slot and must be shared, including by
    // an OpenVPN tap.
    final preference = _connectionPreference;
    if (attempt.deviceId != null &&
        await _preparedProfileAvailable(
          profile!.userId,
          location,
          preference,
        )) {
      attempt.check();
      if (!job.firstWireGuard ||
          preference == ProtocolPreference.wireGuard ||
          preference == ProtocolPreference.amneziaWg ||
          (preference == ProtocolPreference.stealth &&
              await _stealthCacheProposable()) ||
          (preference == ProtocolPreference.automatic &&
              (!amneziaProposable ||
                  await _preparedProfileAvailable(
                    profile!.userId,
                    location,
                    ProtocolPreference.amneziaWg,
                  )))) {
        attempt.check();
        return;
      }
    }
    if (attempt.deviceId == null || !job.binding.isCompleted) {
      await job.session.wait(job.scope.wait(job.binding.future));
      if (attempt.deviceId == null &&
          job.boundId != null &&
          job.boundId == currentDeviceId &&
          job.boundEpoch == _deviceEpoch) {
        attempt.deviceId = job.boundId;
        attempt.deviceEpoch = _deviceEpoch;
      }
      attempt.check();
    }
    if (preference == ProtocolPreference.openVpn ||
        preference == ProtocolPreference.wireGuard) {
      return;
    }
    if (preference == ProtocolPreference.amneziaWg) {
      return rest(
        const Duration(seconds: 30),
        onTimeout: () => throw const _ControllerFailure('amneziawg_activating'),
      );
    }
    if (preference == ProtocolPreference.automatic) {
      // WireGuard is ready: a silent API holds it no longer than any other
      // prepared profile. A node that activates AmneziaWG has as long again.
      await rest(
        VpnDeviceDoubt._doubtWait,
        onTimeout: () => attempt.apiSilent = !job.activating,
      );
      if (attempt.apiSilent) return;
      return rest(VpnDeviceDoubt._doubtWait);
    }
    // Stealth cannot start without its entries.
    return rest(const Duration(seconds: 10));
  }

  /// Waits for [renewal], the access asked for a connection to [location].
  /// Native code starts a prepared profile without it: a silent API then holds
  /// that start [VpnDeviceDoubt._doubtWait] at most. The renewal goes on, and
  /// its answer, even late, is adopted or ends the session as any other.
  Future<bool> _renewalBeforeStart(
    Future<bool> renewal,
    IpActivationAttempt attempt,
    Location location,
  ) async {
    final answer = _sessionRenewals.answerBeforeStart;
    final preference = _connectionPreference;
    if (answer == null ||
        !await _preparedProfileAvailable(
          profile!.userId,
          location,
          preference,
        ) ||
        (preference == ProtocolPreference.stealth &&
            !await _stealthCacheProposable())) {
      return renewal;
    }
    if (!attempt.apiSilent && await answer) return renewal;
    attempt.apiSilent = true;
    return true;
  }

  Future<bool> _preparedProfileAvailable(
    String accountId,
    Location location,
    ProtocolPreference preference,
  ) async {
    final gateway = _preparedGateway;
    final id = currentDeviceId;
    if (gateway == null ||
        id == null ||
        preference == ProtocolPreference.openVpn ||
        isLocationMigrationLocked ||
        (_inventory.known && currentDevice?.location?.id != location.id)) {
      return false;
    }
    Future<bool> has(bool amnezia) async {
      if (amnezia) {
        // During admission of a move the selection still names the source.
        final offered = locations
            .where((item) => item.id == location.id)
            .firstOrNull;
        if (!_amneziaProposableAt(offered) || _amneziaKeyRevoked) return false;
      }
      if (_inventory.known &&
          !(amnezia ? hasAmneziaProfile : _activeWireGuard(currentDevice))) {
        return false;
      }
      return await _safe<bool>(
            gateway.hasCachedProfile(
              accountId: accountId,
              deviceId: id,
              locationId: location.id,
              amnezia: amnezia,
            ),
          ) ??
          false;
    }

    if (preference == ProtocolPreference.amneziaWg) return has(true);
    if (await has(false)) return true;
    return preference == ProtocolPreference.automatic && await has(true);
  }

  /// A valid prepared start does not depend on the API. Only missing or
  /// expired entries may need a refresh. Android validates the session,
  /// binding, location, key fingerprint and stealth expiry again at use time.
  Future<bool> _connectPrepared(
    UserProfile account,
    Location location,
    IpActivationAttempt attempt,
  ) async {
    final preference = _connectionPreference;
    final available = await _preparedProfileAvailable(
      account.userId,
      location,
      preference,
    );
    attempt.check();
    if (!available) return false;
    final device = currentDeviceId!;
    if (preference == ProtocolPreference.stealth ||
        preference == ProtocolPreference.automatic) {
      final state = _stealthStateForSession();
      if (state != null && _stealthGateway != null) {
        await _readStealthCache(state, account.userId, device);
        attempt.check();
        if (state.loginRequired ||
            stealthUpdateRequired ||
            state.refusedDevices.contains(device)) {
          await _discardBlockedEntries(state);
          attempt.check();
        }
        final target = _preparedStealthTarget(state, device, location.id);
        state.target = target;
        if (preference == ProtocolPreference.automatic &&
            !attempt.apiSilent &&
            target != null &&
            !_stealthCacheServes(state, target) &&
            state.availability?.available == true) {
          // A connection is the next allowed occasion after a 409. Bound
          // the wait for new entries if the API is currently blocked.
          state.unavailableDevices.remove(device);
          await _prepareStealthEntries(
            attempt,
          ).timeout(VpnStealth._stealthConnectionWait, onTimeout: () {});
          attempt.check();
        }
      }
      if (preference == ProtocolPreference.stealth) {
        final target = state?.target;
        if (state == null ||
            target == null ||
            target.locationId != location.id ||
            !_stealthCacheServes(state, target) ||
            !stealthProposable) {
          if (target == null || target.locationId != location.id) return false;
          await _stealthTransport(target: target, check: attempt.check);
          attempt.check();
        }
      }
    }
    // Asked first: a refusal stops nothing.
    await _requireVpnPermission(attempt.check);
    await _stopActiveTunnelBeforeChange();
    attempt.check();
    try {
      await _preparedGateway!.connectPreparedProfile(
        accountId: account.userId,
        deviceId: device,
        locationId: location.id,
        preference: preference,
      );
    } on NativeVpnException catch (error) {
      attempt.check();
      if (error.code == 'cached_profile_unavailable') return false;
      rethrow;
    }
    attempt.check();
    return true;
  }
}
