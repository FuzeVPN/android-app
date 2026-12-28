part of 'app_controller.dart';

bool _hasAmnezia(VpnDevice? device) =>
    device?.profiles.any(
      (profile) =>
          profile.protocol == VpnProtocol.amneziaWg &&
          profile.status == 'active',
    ) ??
    false;

/// The API refused the device of a limited session the profile it needs to
/// leave its server. [code] is about that server, not about the location
/// chosen.
class _DeviceHeld extends ApiException {
  _DeviceHeld(ApiException refusal)
    : super(
        statusCode: refusal.statusCode,
        errorCode: refusal.errorCode,
        requestId: refusal.requestId,
        retryAfterSeconds: refusal.retryAfterSeconds,
      );
}

extension VpnAmneziaWg on VpnAppController {
  Location? get _amneziaLocation => locations
      .where((location) => location.id == selectedLocation?.id)
      .firstOrNull;

  /// The engine of this build (a build constant), read once.
  Future<bool> _amneziaEngineLinked() async => _amneziaEngine ??=
      await (_tunnel as AmneziaNativeGateway).amneziaEngineLinked();

  /// An engine that could not be read yet hides nothing: [_activateAmnezia]
  /// asks again before it creates a key or enrols a profile.
  bool get amneziaProposable => _amneziaProposableAt(_amneziaLocation);

  bool _amneziaProposableAt(Location? location) =>
      _api is AmneziaApiRepository &&
      _tunnel is AmneziaNativeGateway &&
      _amneziaEngine != false &&
      (location?.supports(VpnProtocol.amneziaWg) ?? false);

  bool get hasAmneziaProfile => _hasAmnezia(currentDevice);

  bool get amneziaOnlyProfile =>
      hasAmneziaProfile &&
      !currentDevice!.profiles.any(
        (profile) =>
            profile.protocol != VpnProtocol.amneziaWg &&
            profile.status == 'active',
      );

  // A token renewal keeps the lineage. A new sign-in, even with the same
  // account, never inherits an earlier confirmation dialog.
  bool get _amneziaKeyRevoked =>
      identical(_amneziaRenewalLineage, _sessionOperation.lineage);

  bool get amneziaRenewalRequired =>
      selectedProtocol == VpnProtocol.amneziaWg && _amneziaKeyRevoked;

  /// For a connection that needs that key when no screen showed it: the
  /// connection button then asks before it replaces the key.
  void _noticeAmneziaRenewal() {
    _connectionNotice = notice = const AppNotice(
      titleKey: 'notice.api.title',
      messageKey: 'connection.renewAmneziaBody',
      arguments: {'code': 'device_identity_revoked'},
    );
    notifyListeners();
  }

  bool get canRevokeAmneziaProfile =>
      isSignedIn &&
      _sessionOperation.isCurrent &&
      canSelectProtocol &&
      _noTunnelRunning &&
      hasAmneziaProfile &&
      _api is AmneziaApiRepository &&
      _tunnel is AmneziaNativeGateway;

  Future<bool> revokeAmneziaProfile() async {
    if (!canRevokeAmneziaProfile) return false;
    return _revokeDeviceById(currentDeviceId!, amneziaOnly: true);
  }

  /// Called only after the user has confirmed replacement of a revoked key.
  /// A 409 alone never deletes a key or any other profile on this device.
  Future<void> confirmAmneziaRenewal() =>
      _explained(_renewAmneziaKeyAndConnect);

  Future<void> _renewAmneziaKeyAndConnect() async {
    if (_guestRenewal != null &&
        !await _renewedForIdentityWork(_IdentityMutation())) {
      return;
    }
    if (!amneziaRenewalRequired ||
        !amneziaProposable ||
        !canSelectProtocol ||
        !isSignedIn ||
        !_noTunnelRunning) {
      return;
    }
    final userId = profile!.userId;
    final deviceId = currentDeviceId;
    final target = _identityScope(deviceId);
    final operation = _sessionOperation;
    final location = selectedLocation?.id;
    final owner = _IdentityMutation();
    _identityMutation = owner;
    notifyListeners();
    try {
      target.check();
      // The server might have removed the logical device along with its last
      // profile. Preserve a surviving WireGuard or OpenVPN binding.
      final devices = deviceId == null
          ? null
          : await _refreshDevicesForConnection(identityContext: target);
      target.check();
      if (location != selectedLocation?.id || !amneziaRenewalRequired) return;
      await _stored(
        () => (_tunnel as AmneziaNativeGateway).clearAmneziaIdentity(
          accountId: userId,
          deviceId: deviceId,
        ),
        check: target.check,
      );
      target.check();
      if (deviceId != null &&
          devices != null &&
          _deviceFromSnapshot(devices, deviceId) == null) {
        await _sessionWrite(
          operation,
          () => _sessionStore.clearLocationMigration(
            userId: userId,
            deviceId: deviceId,
          ),
          identityContext: target,
        );
        target.check();
        await _sessionWrite(
          operation,
          () => _sessionStore.clearCurrentDeviceId(userId: userId),
          identityContext: target,
        );
        target.check();
        currentDeviceId = null;
      }
      _amneziaRenewalLineage = null;
      if (location != selectedLocation?.id ||
          !identical(owner, _identityMutation)) {
        return;
      }
      _identityMutation = null;
      await connect();
    } on SessionOperationCancelled {
      return;
    } on ApiFailure catch (error) {
      if (target.isCurrent) {
        try {
          await _handleSessionFailure(error, operation, owner: owner);
          if (target.isCurrent) _setApiFailureNotice(error);
        } on SessionOperationCancelled {
          return;
        }
      }
    } catch (_) {
      if (target.isCurrent) {
        notice = _controllerNotice(
          'identity_renewal_unexpected',
          diagnosticCode: 'APP-IDENTITY · identity_renewal_unexpected',
        );
      }
    } finally {
      if (identical(_identityMutation, owner)) {
        _identityMutation = null;
        if (operation.isCurrent) notifyListeners();
      }
    }
  }

  /// The server has reserved the slot already, including on 202. Publish
  /// metadata only: no endpoint, keys, parameters or IP configuration.
  void _updateProfiles(
    String deviceId,
    Location? location,
    List<VpnProfile> profiles,
  ) {
    final previous = _deviceFromSnapshot(deviceList, deviceId);
    final updated = VpnDevice(
      deviceId: deviceId,
      name: previous?.name ?? 'FuzeVPN — Android',
      createdAt: previous?.createdAt,
      location: location ?? previous?.location,
      profiles: List.unmodifiable(profiles),
    );
    _deviceChangeApplied();
    deviceList = DeviceList(
      limit: deviceList.limit,
      devices: List.unmodifiable([
        for (final item in deviceList.devices)
          item.deviceId == deviceId ? updated : item,
        if (previous == null) updated,
      ]),
    );
  }

  /// The API ties an AmneziaWG profile to its node and refuses to move a
  /// device that carries one (409 device_location_locked); it has no
  /// migration for that profile. A move to another location therefore
  /// releases the profile itself, with no action asked of the user: the
  /// tunnel is stopped, the API revokes the profile and its key is erased.
  /// The preparation that follows the move attaches a new one at the new
  /// node. Whether the device remains: false when that profile was its only
  /// one, which the API removes with it; the connection then registers this
  /// device again at the new location. A limited session could not: its device
  /// gets a WireGuard profile first.
  Future<bool> _releaseAmneziaForMove(
    _MigrationContext context,
    UserProfile activeProfile,
    VpnDevice device,
    IpActivationAttempt networkAttempt,
  ) async {
    final String deviceId = device.deviceId;
    final identity = _identityScope(deviceId);
    final Object? owner = _connectionOwner;
    var lastProfile = !device.profiles.any(
      (profile) =>
          profile.protocol != VpnProtocol.amneziaWg &&
          profile.status == 'active',
    );
    _cancelProfilePreparation();
    await _stopActiveTunnelBeforeChange();
    context.check();
    networkAttempt.check();
    if (lastProfile && _limitedSession) {
      await _keepDeviceForMove(activeProfile, device, networkAttempt);
      context.check();
      lastProfile = false;
    }
    // As the tunnel stops, Android destroys the sockets of the VPN's network,
    // and for a moment a new connection still leaves by it: the first request
    // after the stop can die before it reaches the API, which left the user
    // disconnected (VM campaign of 14/12, D3). The release is idempotent: it
    // is sent again once the network has settled. A profile the API no
    // longer knows was released by an attempt whose answer was lost.
    const pauses = VpnAppController._resendPauses;
    void check() {
      context.check();
      networkAttempt.check();
    }

    for (var sent = 0; ; sent++) {
      try {
        await _resendPassingRefusal(
          () => _authorized(
            (access) => _sendAmneziaRevocation(
              activeProfile.userId,
              deviceId,
              () => (_api as AmneziaApiRepository).revokeAmneziaProfile(
                token: access,
                deviceId: deviceId,
              ),
            ),
            check: check,
          ),
          check: check,
        );
        break;
      } on ApiNetworkException catch (error) {
        check();
        if (sent == pauses.length ||
            error.code == 'network_timeout' ||
            error.clientDefect) {
          rethrow;
        }
        await _migrationDelay(pauses[sent]);
      } on ApiFailure catch (error) {
        if (sent == 0 || error.statusCode != 404) {
          check();
          rethrow;
        }
        break;
      }
    }
    // The API revoked the key, whatever became of this attempt since.
    await _eraseRevokedAmnezia(identity, owner);
    context.check();
    networkAttempt.check();
    if (lastProfile) {
      await _replaceRevokedLocalIdentity(
        activeProfile.userId,
        migrationContext: context,
        networkAttempt: networkAttempt,
      );
      return false;
    }
    return true;
  }

  /// Attaches a WireGuard profile where [device] still is. A device that
  /// cannot have one, now or any more, stays there: only an account moves it.
  Future<void> _keepDeviceForMove(
    UserProfile activeProfile,
    VpnDevice device,
    IpActivationAttempt networkAttempt,
  ) async {
    final publicKey = await _tunnel.getOrCreateWireGuardPublicKey(
      accountId: activeProfile.userId,
    );
    networkAttempt.check();
    try {
      await _wireGuardConfiguration(
        networkAttempt,
        device,
        publicKey,
        device.location ?? selectedLocation!,
      );
    } on ApiException catch (error) {
      if (!const {
        'wireguard_profile_exists',
        'server_full',
        'capacity_unavailable',
        'node_unavailable',
      }.contains(error.code)) {
        rethrow;
      }
      throw _DeviceHeld(error);
    }
  }

  /// The API refused this device's WireGuard key after its AmneziaWG key.
  /// Android checks the account, the device and the refused key before it
  /// replaces that one alone. False when no device is known here.
  Future<bool> _renewRefusedWireGuard(
    String accountId,
    IpActivationAttempt attempt,
  ) async {
    final Object tunnel = _tunnel;
    final deviceId = currentDeviceId;
    if (tunnel is! AmneziaNativeGateway || deviceId == null) return false;
    final refused = await _tunnel.getOrCreateWireGuardPublicKey(
      accountId: accountId,
    );
    attempt.check();
    final renewed = await _stored(
      () => tunnel.renewRevokedWireGuardKey(
        accountId: accountId,
        deviceId: deviceId,
        publicKey: refused,
      ),
      check: attempt.check,
    );
    if (renewed.isEmpty || renewed == refused) {
      throw const NativeVpnException('key_generation_failed');
    }
    return true;
  }

  /// Sends a request that revokes this device's AmneziaWG key too. Once it
  /// left, that key may be dead whatever becomes of the answer, unless the API
  /// refuses: [_amneziaRevocation] remembers it until the key is erased.
  Future<void> _sendAmneziaRevocation(
    String accountId,
    String deviceId,
    Future<void> Function() send,
  ) async {
    final previous = _amneziaRevocation;
    final sent = _amneziaRevocation = (account: accountId, device: deviceId);
    try {
      await _sendDeviceChange(send);
    } on ApiFailure catch (error) {
      if (_refusedChange(error) && _amneziaRevocation == sent) {
        _amneziaRevocation = previous;
      }
      rethrow;
    }
  }

  /// Erases the key the API just revoked, before any cancellation is noticed.
  /// Never for another account or device, nor under a connection or a tunnel
  /// that came since: [_activateAmnezia] then erases it before its next use.
  Future<void> _eraseRevokedAmnezia(
    _IdentityOperation identity,
    Object? owner,
  ) async {
    final revoked = _amneziaRevocation;
    bool mayErase() =>
        revoked != null &&
        identity.isCurrent &&
        revoked.device == currentDeviceId &&
        (_connectionOwner == null || identical(owner, _connectionOwner)) &&
        _noTunnelRunning;
    if (revoked == null || !mayErase()) return;
    await _stored(
      () => (_tunnel as AmneziaNativeGateway).clearAmneziaIdentity(
        accountId: revoked.account,
        deviceId: revoked.device,
      ),
      check: () {
        if (!mayErase()) throw const SessionOperationCancelled();
      },
    );
    if (_amneziaRevocation == revoked) _amneziaRevocation = null;
    if (!identity.isCurrent) return;
    _removeAmneziaMetadata(revoked.device);
    notifyListeners();
  }

  /// The user removed the AmneziaWG profile of this place: no preparation puts
  /// it back.
  void _leaveAmneziaRemoved(Object lineage) => _removedAmneziaAt.add((
    lineage,
    activeDeviceLocation?.id ?? selectedLocation?.id ?? '',
  ));

  /// The API removes the device with its last profile.
  void _removeAmneziaMetadata(String deviceId) {
    final device = currentDevice;
    if (device == null || device.deviceId != deviceId) return;
    final kept = [
      for (final profile in device.profiles)
        if (profile.protocol != VpnProtocol.amneziaWg) profile,
    ];
    if (kept.any((profile) => profile.status == 'active')) {
      _updateProfiles(deviceId, device.location, kept);
    } else {
      _removeFromDevices(deviceId);
    }
  }

  Future<({DeviceConfiguration configuration, String publicKey})>
  _wireGuardConfiguration(
    IpActivationAttempt attempt,
    VpnDevice? amneziaDevice,
    String publicKey,
    Location location, {
    bool renewRevokedKey = true,
  }) async {
    final account = profile!.userId;
    Future<DeviceConfiguration> request(String key) {
      Future<DeviceConfiguration> send(bool ipv6) => _authorized((access) {
        if (amneziaDevice != null) {
          if (_api is! AmneziaApiRepository) {
            throw const _ControllerFailure('protocol_unavailable_at_location');
          }
          return (_api as AmneziaApiRepository).attachWireGuardProfile(
            token: access,
            deviceId: amneziaDevice.deviceId,
            publicKey: key,
            requestIpv6: ipv6,
          );
        }
        Future<DeviceConfiguration> register() => _api.registerDevice(
          token: access,
          name: 'FuzeVPN — Android',
          publicKey: key,
          locationId: location.id,
          requestIpv6: ipv6,
        );
        final known = currentDevice;
        if (known?.location?.id == location.id) return register();
        // The API creates this device, or moves it to another node, as soon
        // as it accepts the request.
        final from = _identityScope(currentDeviceId);
        return _sendDeviceMove(location, () async {
          final registered = await register();
          if (known == null) {
            await _keepCreatedDevice(
              from: from,
              check: attempt.check,
              deviceId: registered.deviceId,
              location: location,
              protocol: VpnProtocol.wireGuard,
              store: () => _sessionStore.writeCurrentDeviceId(
                userId: account,
                deviceId: registered.deviceId,
              ),
            );
          }
          return registered;
        }, check: attempt.check);
      }, check: attempt.check);
      // This can be the first request after the stop of a tunnel. The API
      // knows a device by its public key, or by its identifier for a profile
      // attached to it: sent again, neither request makes a second device.
      return attempt.request(
        (ipv6) =>
            _resendAfterTunnelStop(() => send(ipv6), check: attempt.check),
      );
    }

    late final DeviceConfiguration configuration;
    try {
      configuration = await request(publicKey);
    } on ApiFailure catch (error) {
      attempt.check();
      if (!renewRevokedKey ||
          amneziaDevice == null ||
          error.statusCode != 409 ||
          error.code != 'device_identity_revoked' ||
          _tunnel is! AmneziaNativeGateway) {
        rethrow;
      }
      // Only the WireGuard attachment was rejected. Android checks the
      // account, device and previous public key before changing that slot,
      // and changes none while a tunnel runs.
      await _stopTunnelInPlace();
      attempt.check();
      final accountId = profile!.userId;
      final refused = publicKey;
      final replacement = await _stored(
        () => (_tunnel as AmneziaNativeGateway).renewRevokedWireGuardKey(
          accountId: accountId,
          deviceId: amneziaDevice.deviceId,
          publicKey: refused,
        ),
        check: attempt.check,
      );
      attempt.check();
      if (replacement.isEmpty || replacement == publicKey) {
        throw const NativeVpnException('key_generation_failed');
      }
      // A second refusal propagates without replacing the device or its
      // AmneziaWG identity, even when the account is at quota.
      publicKey = replacement;
      configuration = await request(publicKey);
    }
    attempt.check();
    if (amneziaDevice != null) {
      if (configuration.deviceId != amneziaDevice.deviceId) {
        throw const _ControllerFailure('location_migration_device_changed');
      }
      if (!amneziaDevice.profiles.any(
        (item) =>
            item.protocol == VpnProtocol.wireGuard && item.status == 'active',
      )) {
        _updateProfiles(amneziaDevice.deviceId, location, [
          for (final item in amneziaDevice.profiles)
            if (item.protocol != VpnProtocol.wireGuard) item,
          const VpnProfile(protocol: VpnProtocol.wireGuard, status: 'active'),
        ]);
      }
    }
    return (configuration: configuration, publicKey: publicKey);
  }

  /// The same enrolment, validation and 202 polling for a manual connection
  /// and for a background attachment. Only the former may create a device.
  Future<void> _activateAmnezia(
    UserProfile account,
    IpActivationAttempt attempt,
    _MigrationContext? migration, {
    required bool missingDevice,
    SessionOperation? preparation,
  }) async {
    final operation = _sessionOperation;
    final gateway = _tunnel as AmneziaNativeGateway;
    final api = _api as AmneziaApiRepository;
    // Only the successful, complete device listing of this attempt may
    // supersede a stored binding. An API error never reaches this method.
    // Re-present the same native key after a remote removal: a revoked
    // identity still needs confirmation before any replacement.
    final bound = missingDevice && currentDevice == null
        ? null
        : currentDeviceId;
    if (preparation != null && bound == null) {
      throw const SessionOperationCancelled();
    }
    final location = _amneziaLocation;
    if (location == null || !location.supports(VpnProtocol.amneziaWg)) {
      throw const _ControllerFailure('protocol_unavailable_at_location');
    }
    void check() {
      preparation?.check();
      operation.check();
      attempt.check();
      migration?.check();
      if (_amneziaKeyRevoked) {
        if (preparation != null) throw const SessionOperationCancelled();
        // Refused to the background preparation this connection waited for.
        throw const ApiException(
          statusCode: 409,
          errorCode: 'device_identity_revoked',
        );
      }
      if (!_sessionLive(_session!)) {
        throw const ApiException(statusCode: 401, errorCode: 'unauthorized');
      }
    }

    check();
    if (!await _amneziaEngineLinked()) {
      throw const _ControllerFailure('protocol_unavailable_at_location');
    }
    check();
    final revoked = _amneziaRevocation;
    if (revoked != null &&
        revoked == (account: account.userId, device: currentDeviceId ?? '') &&
        !hasAmneziaProfile) {
      // The answer to its revocation was lost, or came under a newer
      // connection: the list settled it, and the key is never presented again.
      if (preparation != null &&
          isTunnelActive &&
          tunnelState.protocol == VpnProtocol.amneziaWg) {
        throw const SessionOperationCancelled();
      }
      // Erasing the key stops its tunnel natively: a reconnection has to know
      // that this stop is its own.
      if (preparation == null) {
        await _stopTunnelInPlace();
        check();
      }
      final deviceId = currentDeviceId;
      await _stored(
        () => gateway.clearAmneziaIdentity(
          accountId: account.userId,
          deviceId: deviceId,
        ),
        check: check,
      );
      if (_amneziaRevocation == revoked) _amneziaRevocation = null;
      check();
    }
    final key = await gateway.getOrCreateAmneziaPublicKey(
      accountId: account.userId,
    );
    check();
    var requireDual = attempt.requestIpv6;
    // A 429 holds the account whatever became of this attempt: its delay is
    // kept before a cancellation is noticed.
    Future<AmneziaProfile> send(
      Future<AmneziaProfile> Function(String token) request,
    ) async {
      try {
        return await _authorized(request, check: check);
      } on ApiFailure catch (error) {
        if (error.statusCode == 429 &&
            (error.retryAfterSeconds ?? 0) > 0 &&
            identical(operation.lineage, _sessionOperation.lineage)) {
          _keepAmneziaRetry(error, operation.lineage, location.id);
        }
        rethrow;
      }
    }

    Future<AmneziaProfile> read(String id) => _resendPassingRefusal(
      () => send((token) => api.getAmneziaProfile(token: token, deviceId: id)),
      check: check,
      harmless: true,
    );

    final from = _identityScope(currentDeviceId);
    Future<AmneziaProfile> create(String token) async {
      final created = await api.createAmneziaDevice(
        token: token,
        name: 'FuzeVPN — Android',
        locationId: location.id,
        publicKey: key,
        requestIpv6: requireDual,
      );
      if (created.locationId == location.id) {
        await _keepCreatedDevice(
          from: from,
          check: check,
          deviceId: created.deviceId,
          location: location,
          protocol: VpnProtocol.amneziaWg,
          store: () =>
              _writeAmneziaDevice(account.userId, created.deviceId, key),
        );
      }
      return created;
    }

    AmneziaProfile result;
    try {
      // This can be the first request after the stop of a tunnel. Attached by
      // the identifier of its device, a profile never makes a second one. A
      // creation is only repeated when it never left: nothing proves that the
      // API gives back the device of an AmneziaWG key it already knows.
      result = await _resendAfterTunnelStop(
        () => send(
          (token) => bound == null
              ? _sendDeviceChange(() => create(token))
              : api.attachAmneziaProfile(
                  token: token,
                  deviceId: bound,
                  publicKey: key,
                  requestIpv6: requireDual,
                ),
        ),
        check: check,
        repeatable: bound != null,
      );
    } on ApiFailure catch (error) {
      check();
      if (bound == null ||
          error.statusCode != 409 ||
          error.code != 'amneziawg_ipv6_profile_locked') {
        rethrow;
      }
      requireDual = true;
      result = await read(bound);
    }
    check();
    final id = bound ?? result.deviceId;
    void validate() {
      if (result.deviceId != id ||
          result.locationId != location.id ||
          (result.isReady && requireDual && !result.dualStack)) {
        throw const _ControllerFailure('amneziawg_configuration_invalid');
      }
    }

    validate();
    if (_deviceDoubt?.pending != true) _amneziaRevocation = null;
    currentDeviceId = id;
    attempt.deviceId = id;
    attempt.deviceEpoch = _deviceEpoch;
    _updateProfiles(id, location, [
      for (final item in currentDevice?.profiles ?? const <VpnProfile>[])
        if (item.protocol != VpnProtocol.amneziaWg) item,
      const VpnProfile(protocol: VpnProtocol.amneziaWg, status: 'active'),
    ]);
    if (preparation == null) {
      await _sessionWrite(
        operation,
        () => _writeAmneziaDevice(account.userId, id, key),
        migrationContext: migration,
        networkAttempt: attempt,
      );
      check();
    }
    if (!result.isReady) {
      final wait = preparation ?? SessionOperation();
      if (preparation == null) {
        _amneziaActivation = wait;
      } else {
        _profilePreparation?.activating = true;
      }
      notifyListeners();
      for (var poll = 0; !result.isReady; poll++) {
        check();
        if (poll >= _migrationMaxPollAttempts) {
          throw const _ControllerFailure('amneziawg_activating');
        }
        final seconds = (result.retryAfterSeconds ?? 2).clamp(
          1,
          ApiRetryAfter.maximumSeconds,
        );
        await operation.wait(
          wait.wait(_migrationDelay(Duration(seconds: seconds))),
        );
        check();
        result = await read(id);
        check();
        validate();
      }
    }
    final prepared = _preparedGateway;
    if (prepared != null) {
      await _sessionWrite(
        operation,
        () => prepared.cacheAmneziaProfile(
          accountId: account.userId,
          profile: result,
          location: location,
          publicKey: key,
        ),
        migrationContext: migration,
        networkAttempt: attempt,
      );
      check();
    }
    if (preparation != null) return;
    _settleVerificationReminder(operation);
    await _stopTunnelInPlace();
    check();
    await gateway.connectAmneziaWg(
      accountId: account.userId,
      profile: result,
      location: location,
    );
  }

  Future<void> _writeAmneziaDevice(
    String userId,
    String deviceId,
    String publicKey,
  ) {
    final store = _sessionStore;
    return store is AmneziaDeviceStore
        ? (store as AmneziaDeviceStore).writeAmneziaDeviceId(
            userId: userId,
            deviceId: deviceId,
            publicKey: publicKey,
          )
        : store.writeCurrentDeviceId(userId: userId, deviceId: deviceId);
  }

  /// Keeps the delay of a 429, which holds the whole account, or of a 503,
  /// which only says that the server at [locationId] is unavailable.
  void _keepAmneziaRetry(ApiFailure error, Object lineage, String? locationId) {
    if (error.statusCode != 429 && error.statusCode != 503) return;
    _amneziaRetry = (
      lineage: lineage,
      deadline: DateTime.now().add(Duration(seconds: error.retryAfterSeconds!)),
      error: error,
      locationId: error.statusCode == 429 ? null : locationId,
    );
  }

  /// Refuses again, without a request, what the API refused with a delay that
  /// still runs. The server of another location was never asked: it is.
  void _checkAmneziaRetry(String? locationId) {
    final retry = _amneziaRetry;
    if (retry == null ||
        !identical(retry.lineage, _sessionOperation.lineage) ||
        !retry.deadline.isAfter(DateTime.now())) {
      _amneziaRetry = null;
    } else if (retry.locationId == null || retry.locationId == locationId) {
      throw retry.error;
    }
  }

  AppNotice _amneziaNotice(
    String key, {
    AppNoticeKind kind = AppNoticeKind.error,
  }) => AppNotice(titleKey: 'connection.protocol', messageKey: key, kind: kind);

  /// [at]: the location that connection or that removal was for.
  void _explainAmneziaFailure(
    ApiFailure failure, {
    required bool amnezia,
    required String? at,
  }) {
    final shown = notice;
    if (shown == null) return;
    if (failure.code == 'device_limit') {
      notice = AppNotice(
        titleKey: 'devices.used',
        messageKey: shown.messageKey,
        arguments: {
          ...shown.arguments,
          'count': deviceList.devices.length,
          'limit': deviceList.limit,
        },
        diagnosticCode: shown.diagnosticCode,
      );
      return;
    }
    final seconds = failure.retryAfterSeconds;
    if (amnezia &&
        (failure.statusCode == 429 || failure.statusCode == 503) &&
        seconds != null &&
        seconds > 0) {
      if (!identical(_amneziaRetry?.error, failure)) {
        _keepAmneziaRetry(failure, _sessionOperation.lineage, at);
      }
      final remaining = _amneziaRetry!.deadline.difference(DateTime.now());
      notice = AppNotice(
        titleKey: shown.titleKey,
        messageKey: 'notice.retryAfter',
        arguments: {
          ...shown.arguments,
          'seconds': max(1, (remaining.inMilliseconds + 999) ~/ 1000),
        },
        diagnosticCode: shown.diagnosticCode,
      );
      return;
    }
    final key = switch (failure.code) {
      'amneziawg_profile_exists' => 'connection.amneziaConflict',
      'device_exists' when amnezia => 'connection.amneziaConflict',
      'device_identity_revoked' when amnezia => 'connection.renewAmneziaBody',
      _ => null,
    };
    if (key == null) return;
    notice = AppNotice(
      titleKey: shown.titleKey,
      messageKey: key,
      arguments: shown.arguments,
      diagnosticCode: shown.diagnosticCode,
    );
  }
}
