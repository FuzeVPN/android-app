part of 'app_controller.dart';

/// WireGuard and OpenVPN activation and their shared device identity.
extension _ProtocolActivation on VpnAppController {
  Future<void> _activateProtocol(
    _TunnelStart start,
    _LocationPreparation preparation,
  ) => switch (start.protocol) {
    VpnProtocol.amneziaWg => _activateAmnezia(
      start.profile,
      start.network,
      preparation.context,
      missingDevice: preparation.missingDevice,
    ),
    VpnProtocol.wireGuard => _connectWireGuard(start, preparation),
    VpnProtocol.openVpn => _connectOpenVpn(
      start,
      preparation,
      // Without a profile, the move carried no certificate.
      preserveExistingCertificate:
          preparation.migrated && _activeOpenVpn(currentDevice),
    ),
  };

  Future<void> _connectWireGuard(
    _TunnelStart start,
    _LocationPreparation preparation,
  ) => ConnectionTiming.measure('wireguard.prepare_connect', () async {
    start.check();
    final (:configuration, :target) = await _ensureLogicalDevice(
      start.profile,
      start.location,
      start.network,
      preparation,
    );
    start.check();
    _settleVerificationReminder(start.operation);
    _showIpv4Fallback(start.network, configuration.network);

    // A fresh device or a completed move supersedes old prepared profiles.
    // Finish the secondary preparations here too, before native routing.
    final prepared = _preparedGateway;
    if (prepared != null) {
      _prepareProfilesInBackground(afterRegistration: true);
      await _joinProfilePreparation(start.network, start.location);
      start.check();
      if (_connectionPreference == ProtocolPreference.stealth) {
        await _stealthTransport(target: target, check: start.check);
        start.check();
      }
      await _stopTunnelInPlace();
      start.check();
      await prepared.connectPreparedProfile(
        accountId: start.profile.userId,
        deviceId: target.deviceId,
        locationId: start.location.id,
        preference: _connectionPreference,
      );
      start.check();
      return;
    }
    final transport = await _stealthTransport(
      target: target,
      check: start.check,
    );
    start.check();
    await _stopTunnelInPlace();
    start.check();
    if (transport == null) {
      await _tunnel.connectWireGuard(
        accountId: start.profile.userId,
        configuration: configuration,
        location: start.location,
      );
    } else {
      // A refusal of native code (stealth_entries_unavailable included)
      // ends the attempt: nothing is started in its place.
      await _stealthGateway!.connectWireGuardTransport(
        accountId: start.profile.userId,
        configuration: configuration,
        location: start.location,
        transport: transport,
      );
    }
    start.check();
  });

  Future<void> _connectOpenVpn(
    _TunnelStart start,
    _LocationPreparation preparation, {
    required bool preserveExistingCertificate,
  }) => ConnectionTiming.measure('openvpn.prepare_connect', () async {
    start.check();
    final device = await ConnectionTiming.measure(
      'device.ensure',
      () => _ensureLogicalDevice(
        start.profile,
        start.location,
        start.network,
        preparation,
      ),
    );
    start.check();
    final deviceId = device.configuration.deviceId;
    final context = _identityScope(
      deviceId,
      migrationContext: preparation.context,
    );
    void check() {
      start.check();
      context.check();
    }

    try {
      final OpenVpnCertificateStatus certificateStatus = await _tunnel
          .getOpenVpnCertificateStatus(
            accountId: start.profile.userId,
            deviceId: deviceId,
          );
      check();
      if (certificateStatus.retryAfterSeconds case final int wait) {
        throw VpnAppController._openVpnRequestsHeld(wait);
      }
      // Native code refuses a CSR while the engine that uses its key runs:
      // the certificate request is the one that waits for the stop.
      await _stopTunnelInPlace();
      check();
      final String csr = await _tunnel.getOrCreateOpenVpnCsr(
        accountId: start.profile.userId,
        deviceId: deviceId,
        renewal: certificateStatus.requiresRenewal,
      );
      check();
      final (:activation, :renewal) = await _requestOpenVpnActivation(
        context: context,
        accountId: start.profile.userId,
        deviceId: deviceId,
        csr: csr,
        renewal: certificateStatus.requiresRenewal,
        networkAttempt: start.network,
      );
      check();
      _showIpv4Fallback(start.network, activation.network);
      _settleVerificationReminder(start.operation);
      await _tunnel.connectOpenVpn(
        accountId: start.profile.userId,
        activation: activation,
        location: start.location,
        preserveExistingCertificate: preserveExistingCertificate,
        renewal: renewal,
      );
      check();
    } catch (_) {
      context.check();
      rethrow;
    }
  });

  /// Both protocols register the same logical device before opening a tunnel.
  Future<({DeviceConfiguration configuration, _StealthTarget target})>
  _ensureLogicalDevice(
    UserProfile activeProfile,
    Location location,
    IpActivationAttempt networkAttempt, [
    _LocationPreparation preparation = const _LocationPreparation.ready(),
  ]) async {
    final operation = _sessionOperation;
    final migrationContext = preparation.context;
    void check() {
      operation.check();
      networkAttempt.check();
      migrationContext?.check();
    }

    check();
    final String publicKey = await _tunnel.getOrCreateWireGuardPublicKey(
      accountId: activeProfile.userId,
    );
    check();
    final registration = await _wireGuardConfiguration(
      networkAttempt,
      preparation.amneziaDevice,
      publicKey,
      location,
    );
    final configuration = registration.configuration;
    check();
    final expectedDeviceId = preparation.migrated
        ? migrationContext?.deviceId
        : null;
    if (expectedDeviceId != null &&
        configuration.deviceId != expectedDeviceId) {
      throw const _ControllerFailure('location_migration_device_changed');
    }
    final target = await _rememberDevice(
      activeProfile.userId,
      configuration,
      location,
      publicKey: registration.publicKey,
      networkAttempt: networkAttempt,
      migrationContext: migrationContext,
    );
    check();
    return (configuration: configuration, target: target);
  }

  Future<_StealthTarget> _rememberDevice(
    String userId,
    DeviceConfiguration configuration,
    Location location, {
    required String publicKey,
    required IpActivationAttempt networkAttempt,
    _MigrationContext? migrationContext,
  }) async {
    final SessionOperation operation = _sessionOperation;
    operation.check();
    migrationContext?.check();
    networkAttempt.check();
    // Both protocols register the logical device. A new endpoint
    // supersedes any previous target, including for requests in flight.
    final _StealthTarget target = (
      accountId: userId,
      deviceId: configuration.deviceId,
      locationId: location.id,
      destination: configuration.endpoint,
    );
    _stealthStateForSession()?.target = target;
    final String? replaced = currentDeviceId;
    currentDeviceId = target.deviceId;
    networkAttempt.deviceId = currentDeviceId;
    networkAttempt.deviceEpoch = _deviceEpoch;
    await _sessionWrite(operation, () {
      networkAttempt.check();
      return _sessionStore.writeCurrentDeviceId(
        userId: userId,
        deviceId: target.deviceId,
      );
    }, migrationContext: migrationContext);
    // The AmneziaWG key of a replaced device leaves with it.
    if (replaced != null && replaced != target.deviceId) {
      _amneziaRenewalLineage = null;
    }
    operation.check();
    migrationContext?.check();
    networkAttempt.check();
    final gateway = _preparedGateway;
    if (gateway != null && location.supports(VpnProtocol.wireGuard)) {
      _inventory.registered();
      final profiles = currentDevice?.profiles ?? const <VpnProfile>[];
      _updateProfiles(target.deviceId, location, [
        for (final item in profiles)
          if (item.protocol != VpnProtocol.wireGuard) item,
        const VpnProfile(protocol: VpnProtocol.wireGuard, status: 'active'),
      ]);
      await _sessionWrite(
        operation,
        () => gateway.cacheWireGuardProfile(
          accountId: userId,
          configuration: configuration,
          location: location,
          publicKey: publicKey,
        ),
        migrationContext: migrationContext,
        networkAttempt: networkAttempt,
      );
      networkAttempt.check();
      migrationContext?.check();
    }
    return target;
  }
}
