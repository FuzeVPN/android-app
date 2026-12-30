part of 'app_controller.dart';

/// Device registration and migration before a connection to another location.
extension _DeviceMigration on VpnAppController {
  Future<DeviceLocationMigration?> _readLocationMigration(
    _MigrationContext context,
  ) async {
    context.check();
    final String? deviceId = context.deviceId;
    if (deviceId == null) return null;
    try {
      final DeviceLocationMigration? saved = await _sessionStore
          .readLocationMigration(userId: context.userId, deviceId: deviceId);
      context.check();
      if (saved != null && saved.deviceId != deviceId) {
        throw const CorruptLocationMigration();
      }
      return saved;
    } on CorruptLocationMigration {
      context.check();
      await _clearStoredMigration(context);
      context.check();
      return null;
    } catch (_) {
      context.check();
      rethrow;
    }
  }

  Future<void> _followLocationMigration(
    _MigrationContext context, {
    required bool refreshFirst,
  }) async {
    Object? owner;
    try {
      context.check();
      final DeviceLocationMigration? saved = context.value;
      if (saved == null || isConnecting || isIdentityBusy) return;
      // Asked for or started here, this follow replaces the one a running
      // tunnel held ([_followMigrationHeldByTunnel]).
      _heldMigrationFollow = null;
      owner = _beginConnectionWork(followsMigration: true);
      context.connectionOwner = owner;
      notice = null;
      notifyListeners();
      try {
        // A ready record only needs the device list. The migration endpoint
        // may have retired it already and no running tunnel needs to stop.
        final ready = saved.status == LocationMigrationStatus.ready;
        if (!ready) {
          // An unconfirmed stop may have left its tunnel running: asked again.
          await _stopActiveTunnelBeforeChange(
            uncertain: !VpnAppController._leavesNoTunnel(tunnelState),
          );
          context.check();
        }
        final DeviceLocationMigration current = refreshFirst && !ready
            ? await _pollLocationMigration(context, saved)
            : saved;
        context.check();
        await _waitForLocationMigration(context, current);
        context.check();
      } on SessionOperationCancelled {
        rethrow;
      } on ApiFailure catch (error) {
        context.check();
        await _handleSessionFailure(error, context.session, owner: owner);
        context.check();
        // Without an answer, nothing is known of the migration: its follow
        // starts again by itself, on the return to the app at the latest.
        if (error is ApiNetworkException) _holdMigrationFollow(context);
        _setApiFailureNotice(error);
        await _refreshAfterCapacityFailure(
          error,
          saved.targetLocationId,
          check: context.check,
        );
      } on _ControllerFailure catch (failure) {
        context.check();
        notice = _controllerFailureNotice(failure);
      } on NativeVpnException catch (error) {
        context.check();
        notice = _nativeNotice(error.code);
      } catch (_) {
        context.check();
        notice = _controllerFailureNotice(
          const _ControllerFailure('location_migration_verification_failed'),
        );
      }
    } on SessionOperationCancelled {
      // The replacing account/device owns the UI and further requests.
    } finally {
      if (owner != null && context.isCurrent && identical(owner, _work.owner)) {
        _releaseConnectionWork();
        context.connectionOwner = null;
        if (context.value == null) _tellDeviceRemoved();
        _syncTunnelMetricsTimer();
        notifyListeners();
      }
    }
  }

  /// Holds the follow of [context]'s pending migration while a tunnel runs,
  /// or after a request the network lost ([_followMigrationHeldByTunnel]).
  void _holdMigrationFollow(_MigrationContext context) {
    final DeviceLocationMigration? migration = context.value;
    if (migration == null) return;
    _heldMigrationFollow = (
      context: context,
      migrationId: migration.migrationId,
    );
  }

  /// The follow of a pending migration that the account's restoration or a
  /// guest renewal held while a tunnel ran (B1) starts by itself, once, as
  /// soon as no tunnel of this app is known to be left ([VpnAppController._leavesNoTunnel], as
  /// for that hold): that tunnel failed (the quick tile's attempt the app was
  /// opened during, for one), or a stop or a cancellation ended it. A stop
  /// refused or not confirmed proves nothing: its tunnel may still run, and
  /// its own notice stays. Left alone, the
  /// migration kept the main button inert. Work under way (a connection, an
  /// identity change, a stop) keeps it held until the next tunnel state or
  /// the end of a stop. It is dropped once its account, device or session
  /// changed, or its migration is no longer the one held, still pending; a
  /// follow asked for ([resumeLocationMigration]) replaces it. A running
  /// tunnel is still never stopped unasked.
  void _followMigrationHeldByTunnel() {
    final held = _heldMigrationFollow;
    if (held == null) return;
    final _MigrationContext context = held.context;
    final DeviceLocationMigration? migration = context.value;
    if (!context.isCurrent ||
        migration == null ||
        migration.migrationId != held.migrationId ||
        !migration.status.isPending) {
      _heldMigrationFollow = null;
      return;
    }
    if (!VpnAppController._leavesNoTunnel(tunnelState) ||
        isStartingLocationMigration ||
        isConnecting ||
        isChangingLocation ||
        isIdentityBusy ||
        isDisconnecting) {
      return;
    }
    _heldMigrationFollow = null;
    unawaited(_followLocationMigration(context, refreshFirst: true));
  }

  Future<_LocationPreparation> _prepareLocationForConnection({
    required UserProfile activeProfile,
    required SessionIdentity session,
    required Location location,
    required VpnProtocol protocol,
    required IpActivationAttempt networkAttempt,
  }) => ConnectionTiming.measure('prepare.location', () async {
    final _MigrationContext context = _migrationScope();
    context.check();
    if (context.userId != activeProfile.userId ||
        !identical(context.identity, session)) {
      throw const SessionOperationCancelled();
    }
    context.connectionOwner = _work.owner;
    try {
      final DeviceList snapshot = await _refreshDevicesForConnection(
        migrationContext: context,
        networkAttempt: networkAttempt,
      );
      context.check();
      if (context.deviceId == null) return const _LocationPreparation.ready();
      VpnDevice? device = _deviceFromSnapshot(snapshot, context.deviceId);
      // Known here, that delay refuses the connection before its tunnel is
      // stopped or its device moved; [_connectOpenVpn] reads it again.
      if (device != null && protocol == VpnProtocol.openVpn) {
        await _checkOpenVpnRequestDelay(activeProfile.userId, device.deviceId);
        context.check();
        networkAttempt.check();
      }
      if (device != null &&
          _hasAmnezia(device) &&
          device.location?.id != location.id &&
          _api is AmneziaApiRepository &&
          _tunnel is AmneziaNativeGateway) {
        // Its list of devices never read before, this connection goes to the
        // location that took the place of the chosen one: refused, the chosen
        // one is selected again ([_selectTiedLocation]).
        if (device.location?.id == _catalogue.preferredId) {
          throw const _ControllerFailure('protocol_unavailable_at_location');
        }
        // The device moves: its AmneziaWG profile, which the API keeps at
        // its node, is released first, without asking the user for it.
        if (!await _releaseAmneziaForMove(
          context,
          activeProfile,
          device,
          networkAttempt,
        )) {
          return const _LocationPreparation.ready();
        }
        final DeviceList released = await _refreshDevicesForConnection(
          migrationContext: context,
          networkAttempt: networkAttempt,
        );
        context.check();
        device = _deviceFromSnapshot(released, context.deviceId);
      }
      final amneziaDevice = _hasAmnezia(device) ? device : null;
      DeviceLocationMigration? saved =
          context.value ?? await _readLocationMigration(context);
      context.check();
      context.value = saved;
      if (saved != null && device == null) {
        // Removed elsewhere, this device has nothing left to move: this
        // connection registers it again.
        await _clearStoredMigration(context);
        saved = null;
      }
      if (saved != null) {
        _validateMigration(context, saved);
        if (saved.targetLocationId != location.id &&
            saved.status != LocationMigrationStatus.ready) {
          throw _ControllerFailure(
            'location_migration_pending',
            arguments: <String, Object?>{'target': _migrationTargetLabel()},
          );
        }
        if (saved.targetLocationId == location.id) {
          // Once ready, only the device list is read: a failure there stops
          // nothing.
          if (saved.status != LocationMigrationStatus.ready) {
            await _stopActiveTunnelBeforeChange();
            context.check();
          }
          final DeviceLocationMigration current =
              saved.status == LocationMigrationStatus.blocked
              ? await _pollLocationMigration(context, saved)
              : saved;
          context.check();
          final bool ready = await _waitForLocationMigration(context, current);
          context.check();
          return _LocationPreparation(
            ready: ready,
            migrated: ready,
            context: ready ? context : null,
            amneziaDevice: amneziaDevice,
          );
        }
      }
      if (device == null ||
          device.location == null ||
          device.location!.id == location.id) {
        return _LocationPreparation.ready(
          // Existing profiles are attached idempotently by device ID. This
          // includes a WG-only device when resuming an incomplete prefetch.
          amneziaDevice:
              _preparedGateway != null &&
                  _api is AmneziaApiRepository &&
                  device?.location?.id == location.id
              ? device
              : amneziaDevice,
          missingDevice: device == null,
        );
      }
      // WireGuard keeps its direct device registration contract.
      if (protocol == VpnProtocol.wireGuard) {
        return const _LocationPreparation.ready();
      }
      final mayReregister = _mayReregisterAt(location, device, protocol);
      if (!mayReregister ||
          (_servesMigrations(device.location!.id) &&
              _servesMigrations(location.id))) {
        try {
          final bool ready = await _migrateCurrentDeviceTo(
            context,
            location,
            saved,
            networkAttempt,
          );
          context.check();
          return _LocationPreparation(
            ready: ready,
            migrated: ready,
            context: ready ? context : null,
          );
        } on ApiFailure catch (error) {
          context.check();
          if (!mayReregister ||
              !await _needsNewOpenVpnProfile(error, context)) {
            rethrow;
          }
          context.check();
        }
      }
      await _reregisterDeviceAt(
        location,
        activeProfile: activeProfile,
        device: device,
        protocol: protocol,
        context: context,
        networkAttempt: networkAttempt,
      );
      return const _LocationPreparation.ready();
    } catch (error) {
      context.check();
      // As for a follow the network interrupted ([_followLocationMigration]).
      if (error is ApiNetworkException) _holdMigrationFollow(context);
      rethrow;
    } finally {
      if (context.isCurrent) context.connectionOwner = null;
    }
  });

  /// The API moves a device it finds by its WireGuard key to a destination
  /// that is ready, whatever became of the server it leaves; a key it does not
  /// know would make a second device.
  bool _mayReregisterAt(
    Location location,
    VpnDevice device,
    VpnProtocol protocol,
  ) =>
      _activeWireGuard(device) &&
      !_hasAmnezia(device) &&
      locations.any(
        (item) => item.id == location.id && item.supports(protocol),
      );

  /// Whether the server at [locationId] can take part in a migration, which
  /// needs OpenVPN at both ends and first waits for the one the device
  /// leaves: without any limit, and nothing else can change meanwhile. The
  /// catalogue drops within seconds a server that is down or in maintenance.
  /// One this app itself hides, as full, still answers.
  bool _servesMigrations(String locationId) =>
      _catalogue.rejected(locationId) ||
      locations.any(
        (item) => item.id == locationId && item.supports(VpnProtocol.openVpn),
      );

  /// Whether [error] refuses a migration, before anything was written, for a
  /// reason that ends with a new OpenVPN profile: the server left is not
  /// ready, the certificate is about to end, or its authority is not that of
  /// the destination.
  Future<bool> _needsNewOpenVpnProfile(
    ApiFailure error,
    _MigrationContext context,
  ) async {
    switch ((error.statusCode, error.code)) {
      case (503, 'target_unavailable') || (409, 'target_ca_mismatch'):
        return true;
      case (409, 'location_migration_blocked'):
        // Also the answer for a migration the server itself has blocked: only
        // the certificate kept here tells them apart. The API asks for five
        // minutes of validity; the clock of the phone may differ.
        final certificate = await _tunnel.getOpenVpnCertificateStatus(
          accountId: context.userId,
          deviceId: context.deviceId!,
        );
        return !(certificate.notAfter?.isAfter(
              DateTime.now().add(const Duration(hours: 1)),
            ) ??
            false);
      default:
        return false;
    }
  }

  /// Moves this device to [location] without a migration, as the API allows
  /// ([_mayReregisterAt]): its OpenVPN profile, which holds it where it is, is
  /// revoked, and the same WireGuard key is registered at the destination.
  /// The connection then makes a new profile there. Interrupted at any step,
  /// the device is still this one, and the next connection goes on from there.
  Future<void> _reregisterDeviceAt(
    Location location, {
    required UserProfile activeProfile,
    required VpnDevice device,
    required VpnProtocol protocol,
    required _MigrationContext context,
    required IpActivationAttempt networkAttempt,
  }) async {
    await _stopActiveTunnelBeforeChange();
    context.check();
    networkAttempt.check();
    // Only the record of a move already over is left here.
    if (context.value != null) await _clearStoredMigration(context);
    // Without a profile left, the API confirms its revocation all the same:
    // an attempt interrupted after it may have kept the revoked keys here.
    if (protocol == VpnProtocol.openVpn || _activeOpenVpn(device)) {
      await _releaseOpenVpnForWireGuard(
        activeProfile: activeProfile,
        networkAttempt: networkAttempt,
        migrationContext: context,
      );
    }
    // OpenVPN registers its device itself ([_connectOpenVpn]); AmneziaWG
    // attaches its profile where the device already is.
    if (protocol == VpnProtocol.amneziaWg) {
      await ConnectionTiming.measure(
        'device.ensure',
        () => _ensureLogicalDevice(activeProfile, location, networkAttempt),
      );
    }
  }

  /// The contexts given are those of the command that needs the list: once
  /// one of them ends, the request is not sent (again).
  Future<DeviceList> _refreshDevicesForConnection({
    _MigrationContext? migrationContext,
    _IdentityOperation? identityContext,
    IpActivationAttempt? networkAttempt,
  }) async {
    final SessionOperation operation = _sessionOperation;
    operation.check();
    migrationContext?.check();
    final read = _devices.begin(operation);
    notifyListeners();
    final doubt = _inventory.settleableDoubt;
    void check() {
      operation.check();
      migrationContext?.check();
      identityContext?.check();
      networkAttempt?.check();
    }

    try {
      final DeviceList received = await _resendAfterTunnelStop(
        () => _authorized(_api.listDevices, check: check),
        check: check,
        directRead: true,
      );
      operation.check();
      migrationContext?.check();
      if (read.current) _publishDevices(received, doubt);
      // Connection admission uses its own checked snapshot; a newer UI refresh
      // may own publication without changing this operation's input mid-flight.
      return received;
    } on ApiFailure {
      if (read.current) deviceListMayBeOutdated = true;
      rethrow;
    } finally {
      if (read.finish()) notifyListeners();
    }
  }

  VpnDevice? _deviceFromSnapshot(DeviceList snapshot, String? deviceId) =>
      snapshot.devices.cast<VpnDevice?>().firstWhere(
        (device) => device?.deviceId == deviceId,
        orElse: () => null,
      );

  bool _confirmsMigration(
    DeviceList snapshot,
    DeviceLocationMigration record,
  ) =>
      _deviceFromSnapshot(snapshot, record.deviceId)?.location?.id ==
      record.targetLocationId;

  Future<bool> _migrateCurrentDeviceTo(
    _MigrationContext context,
    Location location,
    DeviceLocationMigration? saved,
    IpActivationAttempt networkAttempt,
  ) async {
    context.check();
    final String? deviceId = context.deviceId;
    if (deviceId == null) return true;
    await _stopActiveTunnelBeforeChange();
    context.check();
    if (saved != null && saved.targetLocationId != location.id) {
      if (saved.status != LocationMigrationStatus.ready) {
        throw _ControllerFailure(
          'location_migration_pending',
          arguments: <String, Object?>{'target': _migrationTargetLabel()},
        );
      }
      await _clearStoredMigration(context);
      context.check();
    }
    final DeviceLocationMigration migration;
    bool recordStored = false;
    if (saved != null && saved.targetLocationId == location.id) {
      migration = saved;
    } else {
      void check() {
        context.check();
        networkAttempt.check();
      }

      // The first request after the stop of a tunnel. Asked again, a move
      // already accepted is given back as it is.
      migration = await _resendAfterTunnelStop(() async {
        // The POST can be accepted after the local connection is cancelled.
        // Keep its account/device ownership separate from the continuation.
        _migrationStartRequest = context;
        notifyListeners();
        try {
          final DeviceLocationMigration accepted = await _authorized(
            (access) => _sendDeviceMove(
              location,
              () => _api.startLocationMigration(
                token: access,
                deviceId: deviceId,
                locationId: location.id,
              ),
              check: context.check,
            ),
            check: context.check,
          );
          await _retainAcceptedMigration(context, accepted, location.id);
          return accepted;
        } finally {
          if (identical(_migrationStartRequest, context)) {
            _migrationStartRequest = null;
            notifyListeners();
          }
        }
      }, check: check);
      recordStored = true;
    }
    context.check();
    _validateMigration(context, migration, targetLocationId: location.id);
    return _waitForLocationMigration(
      context,
      migration,
      recordStored: recordStored,
    );
  }

  /// Executes the documented transition for a logical device whose OpenVPN
  /// profile locks its location: to WireGuard, or to a new OpenVPN profile
  /// ([_reregisterDeviceAt]). Server revocation is completed first;
  /// only then is the matching local OpenVPN identity removed. The WireGuard
  /// key, logical device id and account session are deliberately untouched.
  Future<void> _releaseOpenVpnForWireGuard({
    required UserProfile activeProfile,
    required IpActivationAttempt networkAttempt,
    _MigrationContext? migrationContext,
  }) async {
    final SessionOperation operation = _sessionOperation;
    operation.check();
    migrationContext?.check();
    final String? deviceId = currentDeviceId;
    if (deviceId == null) {
      throw const _ControllerFailure('invalid_device');
    }
    // The answer can come after the user cancelled and connected again: the
    // cleanup names the keys as they are now, not those used by then.
    final int identityUse = await _tunnel.getOpenVpnIdentityUse();
    operation.check();
    networkAttempt.check();
    migrationContext?.check();
    void check() {
      operation.check();
      networkAttempt.check();
      migrationContext?.check();
    }

    await _resendAfterTunnelStop(
      () => _authorized(
        (access) =>
            _api.revokeOpenVpnProfile(token: access, deviceId: deviceId),
        check: check,
      ),
      check: check,
    );
    operation.check();
    // A cancellation does not keep the keys the API has just revoked.
    migrationContext?.checkAccount();
    await _stored(
      () => _tunnel.clearOpenVpnIdentity(
        accountId: activeProfile.userId,
        deviceId: deviceId,
        identityUse: identityUse,
      ),
      check: () {
        operation.check();
        migrationContext?.checkAccount();
      },
    );
    operation.check();
    migrationContext?.check();
  }

  void _validateMigration(
    _MigrationContext context,
    DeviceLocationMigration value, {
    DeviceLocationMigration? expected,
    String? targetLocationId,
    bool checkContinuation = true,
  }) {
    if (checkContinuation) {
      context.check();
    } else {
      context.checkAccount();
    }
    if (context.deviceId == null ||
        value.deviceId != context.deviceId ||
        (targetLocationId != null &&
            value.targetLocationId != targetLocationId) ||
        (expected != null &&
            (value.migrationId != expected.migrationId ||
                value.targetLocationId != expected.targetLocationId ||
                value.sourceLocationId != expected.sourceLocationId))) {
      throw const _ControllerFailure('location_migration_conflict');
    }
  }

  Future<void> _retainAcceptedMigration(
    _MigrationContext context,
    DeviceLocationMigration migration,
    String targetLocationId,
  ) async {
    _validateMigration(
      context,
      migration,
      targetLocationId: targetLocationId,
      checkContinuation: false,
    );
    // Publish before writing so a storage failure still leaves a resumable
    // record in this session. Rebinding never revives the cancelled owner.
    final record = context.isCurrent ? context : _migrationScope();
    record.value = migration;
    notifyListeners();
    await _sessionWrite(context.session, () {
      context.checkAccount();
      return _sessionStore.writeLocationMigration(
        userId: context.userId,
        migration: migration,
      );
    });
    context.checkAccount();
  }

  Future<DeviceLocationMigration> _pollLocationMigration(
    _MigrationContext context,
    DeviceLocationMigration previous,
  ) async {
    _validateMigration(context, previous);
    final DeviceLocationMigration received;
    try {
      // It can be the first request after the stop of a tunnel.
      received = await _resendAfterTunnelStop(
        () => _authorized(
          (access) => _api.getLocationMigration(
            token: access,
            deviceId: previous.deviceId,
            migrationId: previous.migrationId,
          ),
          check: context.check,
        ),
        check: context.check,
        directRead: true,
      );
    } on ApiFailure catch (error) {
      context.check();
      if (error.statusCode != 404) rethrow;
      return _settleForgottenMigration(context, previous);
    }
    context.check();
    _validateMigration(context, received, expected: previous);
    return received;
  }

  /// The API no longer knows [previous]: asking again gets the same answer,
  /// and the record kept the location and the protocol locked. The device
  /// list, never trusted alone for a pending migration, now tells how it
  /// ended. A list that cannot be read keeps the record.
  Future<DeviceLocationMigration> _settleForgottenMigration(
    _MigrationContext context,
    DeviceLocationMigration previous,
  ) async {
    final DeviceList snapshot = await _refreshDevicesForConnection(
      migrationContext: context,
    );
    context.check();
    if (_confirmsMigration(snapshot, previous)) {
      return DeviceLocationMigration(
        migrationId: previous.migrationId,
        deviceId: previous.deviceId,
        sourceLocationId: previous.sourceLocationId,
        targetLocationId: previous.targetLocationId,
        status: LocationMigrationStatus.ready,
      );
    }
    await _clearStoredMigration(context);
    throw const _ControllerFailure('location_migration_verification_failed');
  }

  Future<void> _clearStoredMigration(_MigrationContext context) async {
    context.check();
    final String? deviceId = context.deviceId;
    if (deviceId == null) return;
    try {
      await _sessionWrite(context.session, () {
        context.check();
        return _sessionStore.clearLocationMigration(
          userId: context.userId,
          deviceId: deviceId,
        );
      });
    } catch (_) {
      context.check();
      rethrow;
    }
    context.check();
    context.value = null;
  }

  /// [recordStored]: [migration] was just written successfully (the accepted
  /// POST), so its first pending cycle need not write it again.
  Future<bool> _waitForLocationMigration(
    _MigrationContext context,
    DeviceLocationMigration migration, {
    bool recordStored = false,
  }) => ConnectionTiming.measure('migration.total', () async {
    _validateMigration(context, migration);
    DeviceLocationMigration current = migration;
    // The record this loop knows to be stored. A poll that repeats it is not
    // written again: each write is an encrypted record and a full-file commit.
    Map<String, Object?>? written = recordStored
        ? migration.toStorageJson()
        : null;
    int unhintedWaits = 0;
    for (int attempt = 0; ; attempt++) {
      context.check();
      if (current.status == LocationMigrationStatus.activating ||
          current.status == LocationMigrationStatus.ready) {
        _noteLocationChangeActivation();
      }
      if (current.status == LocationMigrationStatus.blocked) {
        if (_deviceGone) {
          // Removed elsewhere: the API blocks its migration for good.
          await _clearStoredMigration(context);
          return false;
        }
        await _storeLocationMigration(context, current);
        context.check();
        notice = _controllerNotice('location_migration_blocked');
        notifyListeners();
        return false;
      }
      if (current.status == LocationMigrationStatus.ready) {
        // Kept before it is verified: after a failed read of the devices, or
        // the end of the process, its follow only reads them again
        // ([_followLocationMigration]). The API may have retired its address,
        // and nothing is left to stop. A failed write changes nothing for
        // this session, which holds it in memory: the check goes on.
        if (!identical(context.value, current)) {
          context.value = current;
          await _safe<void>(_storeLocationMigration(context, current));
          context.check();
        }
        final DeviceList snapshot = await _refreshDevicesForConnection(
          migrationContext: context,
        );
        context.check();
        if (!_confirmsMigration(snapshot, current)) {
          if (_deviceFromSnapshot(snapshot, current.deviceId) == null) {
            // Removed elsewhere, it has nothing left to move.
            await _clearStoredMigration(context);
          }
          throw const _ControllerFailure(
            'location_migration_verification_failed',
          );
        }
        // A follow can finish without a new registration. The old
        // location no longer describes the device's WireGuard endpoint.
        if (_stealth?.target?.locationId != current.targetLocationId) {
          _stealth?.target = null;
        }
        await _clearStoredMigration(context);
        context.check();
        notifyListeners();
        return true;
      }
      if (attempt >= _migrationMaxPollAttempts) break;
      final Map<String, Object?> record = current.toStorageJson();
      if (written != null && mapEquals(written, record)) {
        _validateMigration(context, current);
        context.value = current;
      } else {
        await _storeLocationMigration(context, current);
        written = record;
      }
      context.check();
      notifyListeners();
      // A server hint is always honoured. Without one, check again after
      // 0.5 s and 1 s before settling on 2 s, so a migration that finishes
      // quickly does not hold the change for whole periods.
      final int? hint = current.retryAfterSeconds;
      final Duration wait = hint != null
          ? Duration(seconds: hint)
          : switch (unhintedWaits++) {
              0 => const Duration(milliseconds: 500),
              1 => const Duration(seconds: 1),
              _ => const Duration(seconds: 2),
            };
      await ConnectionTiming.measure(
        'migration.retry_wait',
        () => context.wait(_migrationDelay(wait)),
      );
      context.check();
      current = await _pollLocationMigration(context, current);
      context.check();
    }
    await _storeLocationMigration(context, current);
    context.check();
    notice = _controllerNotice(
      'location_migration_slow',
      arguments: <String, Object?>{
        'target': _migrationTargetLabel(current.targetLocationId),
      },
    );
    notifyListeners();
    return false;
  });

  Future<void> _storeLocationMigration(
    _MigrationContext context,
    DeviceLocationMigration migration,
  ) async {
    _validateMigration(context, migration);
    await _sessionWrite(context.session, () {
      _validateMigration(context, migration);
      return _sessionStore.writeLocationMigration(
        userId: context.userId,
        migration: migration,
      );
    });
    context.check();
    context.value = migration;
  }
}

class _LocationPreparation {
  const _LocationPreparation({
    required this.ready,
    required this.migrated,
    this.context,
    this.amneziaDevice,
  }) : missingDevice = false;

  final VpnDevice? amneziaDevice;
  final bool missingDevice;

  const _LocationPreparation.ready({
    this.amneziaDevice,
    this.missingDevice = false,
  }) : ready = true,
       migrated = false,
       context = null;

  final bool ready;
  final bool migrated;
  final _MigrationContext? context;
}

/// Ephemeral ownership only; the encrypted migration wire format is unchanged.
class _MigrationContext extends SessionOperation {
  _MigrationContext({
    required this.session,
    required this.userId,
    required this.identity,
    required this.deviceId,
    required this.matchesAccount,
    required this.matches,
  });
  final SessionOperation session;
  final String userId;
  // Its requests send the session's current access token.
  final SessionIdentity identity;
  final String? deviceId;
  final bool Function() matchesAccount;
  final bool Function() matches;
  DeviceLocationMigration? value;
  Object? connectionOwner;

  bool get isAccountCurrent => session.isCurrent && matchesAccount();

  void checkAccount() {
    if (!isAccountCurrent) throw const SessionOperationCancelled();
  }

  @override
  bool get isCurrent => super.isCurrent && isAccountCurrent && matches();

  @override
  void check() {
    if (!isCurrent) throw const SessionOperationCancelled();
  }

  @override
  Future<void> wait(Future<void> pending) => session.wait(super.wait(pending));
}
