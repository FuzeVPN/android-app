part of 'app_controller.dart';

/// No configuration or secret is retained in the controller. A job owns
/// one admission and one node. A tap can join it while the first device's
/// binding is being persisted, without issuing a second registration.
class _ProfilePreparation {
  _ProfilePreparation(this.session, this.locationId, this.firstWireGuard);

  final SessionOperation session;
  final String locationId;
  final scope = SessionOperation();
  final binding = Completer<void>();
  late final Future<void> done;
  bool firstWireGuard;

  /// Both configurations are asked for again: no node answers those kept.
  bool renews = false;

  /// The API accepted the AmneziaWG profile, which its node still activates.
  bool activating = false;

  /// It ended without an answer of the API.
  bool unanswered = false;
  String? boundId;
  int? boundEpoch;
}

/// Why the device list in memory may no longer be the server's. Only a list
/// asked for after that settles it ([VpnDeviceDoubt._publishDevices]), or the
/// answer that says where the device is now. An unknown list is another case:
/// offline, nothing contradicts the prepared profiles.
class _DeviceDoubt {
  _DeviceDoubt([this.answer, this.earlier]);

  /// A request that changes the device and whose outcome is unknown, completed
  /// once it ends; null after a start no node answered, which proves less.
  final Completer<void>? answer;

  /// Another one still under way: the API may apply it after this one.
  final _DeviceDoubt? earlier;

  bool get pending => answer?.isCompleted == false || earlier?.pending == true;

  Future<void> get answered async {
    await answer?.future;
    await earlier?.answered;
  }
}

bool _activeWireGuard(VpnDevice? device) =>
    device?.profiles.any(
      (profile) =>
          profile.protocol == VpnProtocol.wireGuard &&
          profile.status == 'active',
    ) ??
    false;

bool _activeOpenVpn(VpnDevice? device) =>
    device?.profiles.any(
      (profile) =>
          profile.protocol == VpnProtocol.openVpn && profile.status == 'active',
    ) ??
    false;

extension VpnDeviceDoubt on VpnAppController {
  /// Between two reads of the list that only a silent start asked for.
  static const Duration _rereadPause = Duration(seconds: 30);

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

  bool get _recentlyReread =>
      _deviceReread != null && _deviceReread!.elapsed < _rereadPause;

  /// The doubt a list request sent now can settle: none while a change of the
  /// device is still under way, which the server may apply after that read.
  _DeviceDoubt? get _settleableDoubt =>
      _deviceDoubt?.pending == true ? null : _deviceDoubt;

  /// The list of a request sent when [doubt] was the [_settleableDoubt].
  void _publishDevices(DeviceList received, _DeviceDoubt? doubt) {
    deviceList = received;
    _deviceListKnown = true;
    deviceListMayBeOutdated = false;
    if (identical(doubt, _deviceDoubt)) {
      _deviceDoubt = null;
      // Still listed there, it was not removed: that request never arrived.
      if (hasAmneziaProfile) {
        _removedAmneziaAt.remove((
          _sessionOperation.lineage,
          activeDeviceLocation?.id,
        ));
      }
    }
    _selectTiedLocation();
  }

  /// An accepted change is in [deviceList]: an older read must not erase it.
  void _deviceChangeApplied() {
    _devicesRefreshGeneration++;
    isLoadingDevices = false;
    if (_deviceDoubt?.pending != true) _deviceDoubt = null;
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

  /// Whether the API itself refused a change. No answer or a server error does
  /// not tell; a 404 says that the list was already wrong.
  bool _refusedChange(ApiFailure error) {
    final status = error.statusCode ?? 0;
    return status >= 400 && status < 500 && status != 404;
  }

  /// Sends a request that creates, moves or removes this device or one of its
  /// profiles. Cancelled or lost, it may have been applied all the same: the
  /// list then stays in doubt until it is read again. A refusal changes
  /// nothing.
  Future<T> _sendDeviceChange<T>(Future<T> Function() send) async {
    final previous = _deviceDoubt;
    final doubt = _deviceDoubt = _DeviceDoubt(
      Completer<void>(),
      previous?.pending == true ? previous : null,
    );
    try {
      return await send();
    } on ApiFailure catch (error) {
      if (identical(doubt, _deviceDoubt) && _refusedChange(error)) {
        _deviceDoubt = previous;
      }
      rethrow;
    } finally {
      doubt.answer!.complete();
    }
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
    _ => _refusedChange(error),
  };

  /// [_sendDeviceChange], for a request that may move this device to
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
      return _sendDeviceChange(send);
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
      return await _sendDeviceChange(send);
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
      final waiting = _deviceAnswerAwaitedBy;
      if (_disposed ||
          !from.isCurrent ||
          _identityMutation != null ||
          (_connectionOwner != null && waiting == null)) {
        return;
      }
      currentDeviceId = deviceId;
      waiting?.deviceId = deviceId;
      waiting?.deviceEpoch = _deviceEpoch;
      _deviceRemovedIn = null;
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
    final last = _silentStarts;
    _silentStarts = (
      device: device,
      location: location,
      count: last?.device == device && last?.location == location
          ? last!.count + 1
          : 1,
    );
    _doubtDevices();
    return true;
  }

  /// Something suggests that this device may be gone from the account.
  void _doubtDevices() {
    if (_preparedGateway != null &&
        currentDeviceId != null &&
        !_recentlyReread) {
      _deviceDoubt ??= _DeviceDoubt();
    }
  }

  /// The list the API gave, not in doubt, no longer holds this device.
  bool get _deviceGone =>
      _deviceListKnown &&
      _deviceDoubt == null &&
      currentDeviceId != null &&
      currentDevice == null;

  /// The account no longer lists this device: it was removed elsewhere, and
  /// only the next connection of the user registers it again, or its account
  /// once this session cannot ([_claimedElsewhere]). Told once, also
  /// in place of the failed start it explains. Any other notice keeps the
  /// slot: a later read tells it. A list still in doubt may be older than the
  /// device itself.
  void _tellDeviceRemoved() {
    if (!_deviceGone || isIdentityBusy || _removedDeviceTold == _deviceEpoch) {
      return;
    }
    final shown = _heldNotice;
    if (shown != null &&
        !(_isNativeNotice(shown) &&
            _silentStartCodes.contains(shown.arguments['code']))) {
      return;
    }
    _removedDeviceTold = _deviceEpoch;
    final account = _claimedElsewhere;
    if (account) _deviceBlockedAt = _deviceEpoch;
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

  bool _configurationsDoubted(String? device, String location) {
    final silent = _silentStarts;
    return silent != null &&
        silent.count >= 2 &&
        silent.device == device &&
        silent.location == location;
  }

  /// In the background: at once after the doubt, then at each occasion to
  /// prepare the profiles, at most one read per [_rereadPause] and none before
  /// the delay the API asked for.
  void _rereadDevicesInBackground() {
    if (_deviceRereading ||
        _recentlyReread ||
        _preparationRetryRequired ||
        _deviceDoubt?.pending != false ||
        _disposed ||
        !_sessionOperation.isCurrent ||
        !isSignedIn ||
        isIdentityBusy ||
        // A connection about to start reads it itself.
        _locationChangeOperation?.connecting == false) {
      return;
    }
    _deviceRereading = true;
    _deviceReread = Stopwatch()..start();
    unawaited(
      _refreshDevices(quiet: true).whenComplete(() => _deviceRereading = false),
    );
  }

  /// Before a connection relies on what this controller knows of the device:
  /// first the answer to a request a cancelled action left under way, then the
  /// list, for a protocol that would start from a prepared profile. The API may
  /// be out of reach and the profile still good: nothing here refuses it.
  Future<void> _settleDevicesForConnection(IpActivationAttempt attempt) async {
    final doubt = _deviceDoubt;
    if (doubt == null || attempt.apiSilent) return;
    final rereads =
        _preparedGateway != null &&
        _connectionPreference != ProtocolPreference.openVpn &&
        (doubt.answer != null || !_recentlyReread);
    if (!rereads && !doubt.pending) return;
    var waiting = true;
    _deviceAnswerAwaitedBy = attempt;
    try {
      await () async {
        await doubt.answered;
        if (!waiting || !rereads || _deviceDoubt == null) return;
        attempt.check();
        _deviceReread = Stopwatch()..start();
        await _refreshDevicesForConnection(networkAttempt: attempt);
      }().timeout(_doubtWait);
    } on TimeoutException {
      // Its answer, even late, still settles the doubt.
      attempt.apiSilent = true;
    } on ApiFailure catch (error) {
      if (error.statusCode == 401 || error.code == 'unauthorized') rethrow;
      attempt.apiSilent = ApiErrorMessages.networkFailure(error);
    } finally {
      waiting = false;
      if (identical(_deviceAnswerAwaitedBy, attempt)) {
        _deviceAnswerAwaitedBy = null;
      }
    }
    attempt.check();
  }
}

extension _PreparedProfiles on VpnAppController {
  PreparedVpnGateway? get _preparedGateway =>
      _tunnel is PreparedVpnGateway ? _tunnel as PreparedVpnGateway : null;

  void _cancelProfilePreparation() {
    _profilePreparation?.scope.invalidate();
    _profilePreparation = null;
    _preparationRetry?.cancel();
    _preparationRetry = null;
    _preparationRetryRequired = false;
  }

  /// Triggered by successful account, catalogue and device reads, and on
  /// foreground return. It never requests VPN permission or moves a device.
  void _prepareProfilesInBackground({bool afterRegistration = false}) {
    // A list in doubt neither discards nor completes anything: read again, it
    // comes back here.
    final gateway = _preparedGateway;
    if (gateway != null && _deviceDoubt != null) {
      _rereadDevicesInBackground();
      return;
    }
    final operation = _sessionOperation;
    final account = profile;
    final location = _amneziaLocation;
    if (gateway == null ||
        _api is! AmneziaApiRepository ||
        _disposed ||
        !operation.isCurrent ||
        _preparationRetryRequired ||
        !isSignedIn ||
        account == null ||
        !account.canUseVpn ||
        _unconfirmedAddress(account) ||
        !_sessionLive(_session!) ||
        !_deviceListKnown ||
        location == null ||
        !location.supports(VpnProtocol.wireGuard) ||
        identical(_deviceRemovedIn, operation.lineage) ||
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
    final job = _ProfilePreparation(operation, location.id, afterRegistration)
      ..renews = _configurationsDoubted(currentDeviceId, location.id);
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
          _identityMutation == null &&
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
        if (!job.binding.isCompleted) {
          // The API may have registered the device before a write that follows
          // was refused: the tap waiting here goes on with it, writes it again
          // and shows that refusal if it lasts.
          job.boundId = attempt.deviceId;
          job.boundEpoch = attempt.deviceEpoch;
          job.binding.complete();
        }
        if (identical(_profilePreparation, job)) {
          _profilePreparation = null;
          if (!_disposed && operation.isCurrent) notifyListeners();
        }
      }
    });
  }

  void _schedulePreparationRetry(ApiFailure failure) {
    if (_preparedGateway == null ||
        _disposed ||
        !_sessionOperation.isCurrent ||
        (failure is! ApiNetworkException &&
            failure.code != 'account_changed_concurrently' &&
            failure.statusCode != 429 &&
            (failure.statusCode ?? 0) < 500)) {
      return;
    }
    final mandatory =
        failure.retryAfterSeconds != null || failure.statusCode == 429;
    if (_preparationRetryRequired && !mandatory) return;
    final seconds =
        failure.retryAfterSeconds ?? (failure.statusCode == 429 ? 60 : 30);
    _preparationRetry?.cancel();
    _preparationRetryRequired = mandatory;
    _preparationRetry = Timer(Duration(seconds: max(1, seconds)), () {
      _preparationRetry = null;
      _preparationRetryRequired = false;
      if (!_appInBackground) _prepareProfilesInBackground();
    });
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
    if (bound == null && deviceList.devices.isNotEmpty) {
      final tunnel = _tunnel;
      if (tunnel is AmneziaNativeGateway &&
          await (tunnel as AmneziaNativeGateway).hasAmneziaIdentity(
            accountId: account.userId,
          )) {
        return;
      }
      attempt.check();
    }
    if (bound != null && device?.location?.id != location.id) {
      // A confirmed removal invalidates both slots. A different selected
      // location has to go through the explicit migration path.
      if (device == null) {
        for (final amnezia in [false, true]) {
          attempt.check();
          await _stored(
            () => gateway.discardPreparedProfile(
              accountId: account.userId,
              deviceId: bound,
              locationId: location.id,
              amnezia: amnezia,
            ),
            check: attempt.check,
          );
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
          ? _hasAmnezia(currentDevice) &&
                amneziaProposable &&
                !_amneziaKeyRevoked
          : _activeWireGuard(currentDevice);
      if (active) return true;
      await _stored(
        () => gateway.discardPreparedProfile(
          accountId: account.userId,
          deviceId: id,
          locationId: location.id,
          amnezia: amnezia,
        ),
        check: attempt.check,
      );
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
    job.boundId = attempt.deviceId;
    job.boundEpoch = attempt.deviceEpoch;
    job.binding.complete();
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
    if (job.renews) _silentStarts = null;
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
    final request = _accessRequest;
    final preference = _connectionPreference;
    if (request == null ||
        !await _preparedProfileAvailable(
          profile!.userId,
          location,
          preference,
        ) ||
        (preference == ProtocolPreference.stealth &&
            !await _stealthCacheProposable())) {
      return renewal;
    }
    if (!attempt.apiSilent && await request.answered) return renewal;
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
        (_deviceListKnown && currentDevice?.location?.id != location.id)) {
      return false;
    }
    Future<bool> has(bool amnezia) async {
      if (amnezia && (!amneziaProposable || _amneziaKeyRevoked)) return false;
      if (_deviceListKnown &&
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
        final cachedTarget = _cachedStealthTarget(
          account.userId,
          device,
          location.id,
        );
        if (state.target?.locationId != location.id ||
            state.target?.deviceId != device) {
          state.target = cachedTarget;
        }
        final target = state.target;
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
    final granted = await ConnectionTiming.measure(
      'permission.android',
      _tunnel.requestVpnPermission,
    );
    attempt.check();
    if (!granted) throw _ControllerFailure(await _vpnPermissionRefusal());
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
