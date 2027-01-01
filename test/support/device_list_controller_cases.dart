part of '../app_controller_test.dart';

/// A server that keeps where the device is and which AmneziaWG keys it
/// revoked. Once a request took effect, [answering] holds or loses its answer.
class _DeviceServer extends _PreparedApi {
  Location at = _frankfurt;
  final revokedKeys = <String>{};
  String? enrolledKey;
  Future<void> Function(String request)? answering;
  final others = <VpnDevice>[];
  int? limit;

  @override
  void updateDevices() {
    super.updateDevices();
    deviceListResult = DeviceList(
      limit: limit ?? deviceListResult.limit,
      devices: [
        for (final item in deviceListResult.devices)
          VpnDevice(
            deviceId: deviceConfiguration.deviceId,
            name: item.name,
            location: at,
            createdAt: null,
            profiles: item.profiles,
          ),
        ...others,
      ],
    );
  }

  @override
  Future<DeviceConfiguration> registerDevice({
    required String token,
    required String name,
    required String publicKey,
    required String locationId,
    bool requestIpv6 = false,
  }) async {
    if (locationId != at.id &&
        (profiles.contains(VpnProtocol.openVpn) ||
            profiles.contains(VpnProtocol.amneziaWg))) {
      throw const ApiException(
        statusCode: 409,
        errorCode: 'device_location_locked',
      );
    }
    final previous = at;
    at = locationsResult.firstWhere((item) => item.id == locationId);
    final DeviceConfiguration configuration;
    try {
      configuration = await super.registerDevice(
        token: token,
        name: name,
        publicKey: publicKey,
        locationId: locationId,
        requestIpv6: requestIpv6,
      );
    } catch (_) {
      // Refused, or never received.
      at = previous;
      rethrow;
    }
    await answering?.call('move');
    return configuration;
  }

  @override
  Future<AmneziaProfile> createAmneziaDevice({
    required String token,
    required String name,
    required String locationId,
    required String publicKey,
    bool requestIpv6 = false,
  }) async {
    at = locationsResult.firstWhere((item) => item.id == locationId);
    final created = await super.createAmneziaDevice(
      token: token,
      name: name,
      locationId: locationId,
      publicKey: publicKey,
      requestIpv6: requestIpv6,
    );
    await answering?.call('create');
    return created;
  }

  @override
  Future<DeviceLocationMigration> startLocationMigration({
    required String token,
    required String deviceId,
    required String locationId,
  }) async {
    migrationStartResult = DeviceLocationMigration(
      migrationId: 'migration-test',
      deviceId: deviceId,
      sourceLocationId: at.id,
      targetLocationId: locationId,
      status: LocationMigrationStatus.ready,
      retryAfterSeconds: null,
    );
    final result = await super.startLocationMigration(
      token: token,
      deviceId: deviceId,
      locationId: locationId,
    );
    at = locationsResult.firstWhere((item) => item.id == locationId);
    updateDevices();
    await answering?.call('move');
    return result;
  }

  @override
  Future<void> revokeAmneziaProfile({
    required String token,
    required String deviceId,
  }) async {
    await super.revokeAmneziaProfile(token: token, deviceId: deviceId);
    revokedKeys.add(enrolledKey!);
    _renameRemovedDevice();
    await answering?.call('release');
  }

  @override
  Future<void> revokeDevice({
    required String token,
    required String deviceId,
  }) async {
    await super.revokeDevice(token: token, deviceId: deviceId);
    if (deviceId == deviceConfiguration.deviceId) {
      if (profiles.contains(VpnProtocol.amneziaWg)) {
        revokedKeys.add(enrolledKey!);
      }
      removeDevice();
    } else {
      others.removeWhere((item) => item.deviceId == deviceId);
      updateDevices();
    }
    await answering?.call('remove');
  }

  @override
  AmneziaProfile _enrol(bool requestIpv6) {
    final key = attachedAmnezia.isEmpty
        ? createdAmnezia.last.$3
        : attachedAmnezia.last.$3;
    if (revokedKeys.contains(key)) {
      throw const ApiException(
        statusCode: 409,
        errorCode: 'device_identity_revoked',
      );
    }
    enrolledKey = key;
    super._enrol(requestIpv6);
    return enrolmentResult ??
        _amneziaProfile(
          dualStack: requestIpv6,
          deviceId: deviceConfiguration.deviceId,
          locationId: at.id,
        );
  }

  @override
  Future<void> revokeOpenVpnProfile({
    required String token,
    required String deviceId,
  }) async {
    await super.revokeOpenVpnProfile(token: token, deviceId: deviceId);
    profiles.remove(VpnProtocol.openVpn);
    updateDevices();
  }

  /// This phone removed from the account by another device.
  void removeDevice() {
    profiles.clear();
    updateDevices();
    _renameRemovedDevice();
  }

  /// The API removes a device with its last profile; the next one is new.
  void _renameRemovedDevice() {
    if (profiles.isEmpty) {
      deviceConfiguration = _wireGuardConfigurationFor('device-new');
    }
  }
}

/// The same for a guest, whose session is renewed once [renewal] completes.
class _GuestDeviceServer extends _DeviceServer implements GuestApiRepository {
  final renewing = Completer<void>(), renewal = Completer<void>();

  @override
  Future<GuestSessionResult> createGuestSession({
    required String guestCredential,
    bool termsAccepted = false,
    bool privacyAccepted = false,
  }) async {
    // The renewal made ahead at the start may have asked before.
    if (!renewing.isCompleted) renewing.complete();
    await renewal.future;
    return GuestSessionResult(
      session: _session('session-renewed'),
      userId: 'user-a',
    );
  }

  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

/// Only the node where the server has the device, with a profile still
/// active, answers a handshake.
class _NodeTunnel extends _PreparedTunnel implements QuickTilePlaceGateway {
  late final _DeviceServer server;

  /// The silence native code reports, or null for a node that answers.
  String? silence;

  /// The place the quick tile offers, kept as native code keeps it: that of
  /// the last proven tunnel, withdrawn before the device may leave it.
  String? tile;
  String? _tileLeft;

  @override
  Future<void> leaveQuickTilePlace({
    required String accountId,
    required String deviceId,
    required String locationId,
  }) async {
    _tileLeft = null;
    if (tile != null && tile != locationId) {
      _tileLeft = tile;
      tile = null;
    }
    await hooks['leaveQuickTilePlace']?.call();
  }

  @override
  Future<void> keepQuickTilePlace({
    required String accountId,
    required String deviceId,
  }) async {
    tile ??= _tileLeft;
    _tileLeft = null;
  }

  Future<void> _start(String locationId, Set<VpnProtocol> engines) {
    publishRefusals = true;
    final answered = engines.intersection(server.profiles);
    final serves = silence == null && locationId == server.at.id;
    if (serves && answered.isNotEmpty) {
      tile = locationId;
      _tileLeft = null;
    }
    cachedFailure = serves && answered.isNotEmpty
        ? null
        : NativeVpnException(silence ?? 'wireguard_handshake_timeout');
    stateDuringStart = VpnRuntimeState(
      phase: VpnRuntimePhase.connected,
      protocol: answered.firstOrNull,
      locationId: locationId,
    );
    return _answerStart(cachedFailure);
  }

  @override
  Future<void> connectPreparedProfile({
    required String accountId,
    required String deviceId,
    required String locationId,
    required ProtocolPreference preference,
  }) {
    starts.add((accountId, deviceId, locationId, preference));
    return _start(locationId, switch (preference) {
      ProtocolPreference.amneziaWg => {VpnProtocol.amneziaWg},
      ProtocolPreference.automatic => {
        VpnProtocol.wireGuard,
        VpnProtocol.amneziaWg,
      },
      _ => {VpnProtocol.wireGuard},
    });
  }

  @override
  Future<void> connectAmneziaWg({
    required String accountId,
    required AmneziaProfile profile,
    required Location location,
  }) async {
    await super.connectAmneziaWg(
      accountId: accountId,
      profile: profile,
      location: location,
    );
    await _start(location.id, {VpnProtocol.amneziaWg});
  }
}

typedef _DeviceHarness = ({
  VpnAppController controller,
  _DeviceServer server,
  _NodeTunnel tunnel,
  _FakeSessionStore store,
});

/// [sleep]: the phone sleeps, its clock moves on and its timers do not.
typedef _MissedList =
    Future<void> Function(
      Future<void> Function(int second) at,
      _DeviceHarness Function() harness,
      int Function() reads,
      void Function(int seconds) sleep,
    );

/// A device already prepared at [at], where the app starts.
Future<_DeviceHarness> _deviceHarness({
  Set<VpnProtocol> profiles = const {
    VpnProtocol.wireGuard,
    VpnProtocol.amneziaWg,
  },
  ProtocolPreference preference = ProtocolPreference.automatic,
  Location at = _frankfurt,
  Location? selected,
  bool stealth = false,
  bool registered = true,
  Future<void> Function(Duration)? migrationDelay,
  Duration Function()? storageClock,
  _NodeTunnel? withTunnel,
  _FakePreferences? preferences,
  NativeVpnException? readFailure,
  _DeviceServer? withServer,
  _FakeSessionStore? withStore,
  void Function(_DeviceServer, _NodeTunnel)? prepare,
}) async {
  const device = 'device-current';
  final tunnel = (withTunnel ?? _NodeTunnel())
    ..keepEntries(device, locationId: at.id);
  final locations = [
    for (final location in [_frankfurt, _frankfurt02])
      Location.fromJson({
        'id': location.id,
        'city': location.city,
        'country_code': location.countryCode,
        'display_name': location.displayName,
        'supported_protocols': ['wireguard', 'openvpn', 'amneziawg'],
        'supported_ip_families': ['ipv4'],
        'protocol_capabilities': {
          'amneziawg': {
            'protocol_versions': ['3.1'],
            'supported_ip_families': ['ipv4'],
          },
        },
      }),
  ];
  for (final protocol in profiles) {
    if (protocol == VpnProtocol.openVpn) continue;
    tunnel.cachedKeys[(
      'user-a',
      device,
      at.id,
      protocol,
    )] = protocol == VpnProtocol.amneziaWg
        ? tunnel.amneziaKey
        : tunnel.wireGuardPublicKey;
  }
  final server = (withServer ?? _DeviceServer())
    ..profilesByToken['session-a'] = _profile('user-a')
    ..locationsResult = locations
    ..at = locations.firstWhere((location) => location.id == at.id)
    ..enrolledKey = tunnel.amneziaKey
    ..deviceConfiguration = _wireGuardConfigurationFor(device)
    ..profiles.addAll(profiles)
    ..updateDevices();
  if (!stealth) {
    server.availabilityAnswer = const StealthAvailability.unavailable();
  }
  tunnel
    ..server = server
    ..tile = profiles.isEmpty ? null : at.id;
  prepare?.call(server, tunnel);
  final store = (withStore ?? _FakeSessionStore())
    ..storedSession ??= _session('session-a')
    ..readFailure = readFailure;
  if (registered) store.deviceIds['user-a'] = device;
  final controller = _controller(
    api: server,
    store: store,
    preferences: (preferences ?? _FakePreferences())
      ..selectedLocation = (selected ?? at).id
      ..selectedProtocol = preference.storageValue,
    tunnel: tunnel,
    migrationDelay: migrationDelay ?? (_) async {},
    storageClock: storageClock,
  );
  addTearDown(() async {
    controller.dispose();
    await tunnel.close();
  });
  await controller.initialize();
  await pumpEventQueue();
  return (controller: controller, server: server, tunnel: tunnel, store: store);
}

void deviceListControllerTests() {
  const wg = VpnProtocol.wireGuard;
  const awg = VpnProtocol.amneziaWg;
  const ovpn = VpnProtocol.openVpn;
  const device = 'device-current';

  Future<void> tap(_DeviceHarness h) async {
    await h.controller.connect();
    await pumpEventQueue();
  }

  /// The change to the other location took effect on the server; the user
  /// cancelled first, or the answer was lost.
  Future<void> interruptedChange(
    _DeviceHarness h,
    Location target,
    String request, {
    required bool cancelled,
  }) async {
    final entered = Completer<void>(), release = Completer<void>();
    h.server.answering = (answered) async {
      if (answered != request) return;
      if (!cancelled) {
        throw const ApiNetworkException(code: 'network_timeout');
      }
      entered.complete();
      await release.future;
    };
    final changing = h.controller.changeLocationAndConnect(
      h.server.locationsResult.firstWhere((item) => item.id == target.id),
    );
    if (cancelled) {
      await entered.future;
      expect(h.controller.canCancelConnectionAttempt, isTrue);
      await h.controller.cancelConnectionAttempt();
      release.complete();
    }
    await changing;
    h.server.answering = null;
    await pumpEventQueue();
    expect(h.controller.isConnected, isFalse);
  }

  group('Device list in doubt', () {
    for (final (preference, silence, stealth) in [
      (ProtocolPreference.wireGuard, 'wireguard_handshake_timeout', false),
      (ProtocolPreference.automatic, 'wireguard_handshake_timeout', false),
      (ProtocolPreference.automatic, 'stealth_handshake_timeout', true),
      (ProtocolPreference.stealth, 'stealth_handshake_timeout', true),
      (ProtocolPreference.amneziaWg, 'wireguard_handshake_timeout', false),
    ]) {
      test('a phone removed elsewhere registers again after one silent start '
          '(${preference.name}, $silence)', () async {
        final h = await _deviceHarness(
          preference: preference,
          stealth: stealth,
        );
        h.server.removeDevice();
        h.tunnel.silence = silence;
        await tap(h);
        expect(h.tunnel.starts, hasLength(1));
        expect(h.controller.currentDevice, isNull);
        expect(h.tunnel.cachedKeys, isEmpty);
        expect(h.server.registerDeviceCalls, isEmpty);
        expect(h.server.createdAmnezia, isEmpty);
        // The cause replaces the advice to change protocol or network, and
        // the reason of that start in the status card with it.
        expect(h.controller.notice?.messageKey, 'devices.removed');
        expect(h.controller.connectionFailure, same(h.controller.notice));
        h.tunnel.silence = null;
        await tap(h);
        expect(h.controller.isConnected, isTrue);
        expect(h.controller.notice, isNull);
        expect(
          h.server.registerDeviceCalls.length + h.server.createdAmnezia.length,
          1,
        );
      });
    }

    test(
      'a start of the tile that no node answers has the list read again',
      () async {
        final h = await _deviceHarness();
        final reads = h.server.listDeviceTokens.length;
        h.server.removeDevice();
        for (var event = 0; event < 2; event++) {
          h.tunnel.emitState(
            const VpnRuntimeState(
              phase: VpnRuntimePhase.error,
              protocol: wg,
              messageCode: 'wireguard_handshake_timeout',
            ),
          );
          await pumpEventQueue();
        }
        expect(h.server.listDeviceTokens.length, reads + 1);
        expect(h.controller.currentDevice, isNull);
        expect(h.tunnel.starts, isEmpty);
      },
    );

    test('entries refused as those of an unknown device have the list read '
        'again', () async {
      final h = await _deviceHarness(
        stealth: true,
        prepare: (server, tunnel) => tunnel.keepEntries(
          device,
          refreshAfter: DateTime.now().subtract(const Duration(minutes: 1)),
        ),
      );
      expect(h.server.entriesRequests, [device]);
      h.tunnel.keepEntries(
        device,
        refreshAfter: DateTime.now().subtract(const Duration(minutes: 1)),
      );
      h.server
        ..removeDevice()
        ..entriesAnswers.add(
          const ApiException(statusCode: 404, errorCode: 'not_found'),
        );
      final reads = h.server.listDeviceTokens.length;
      await h.controller.onAppResumed();
      await pumpEventQueue();
      expect(h.server.entriesRequests, [device, device]);
      expect(h.server.listDeviceTokens.length, reads + 1);
      expect(h.controller.currentDevice, isNull);
    });

    test('without the API the profile stays usable and the list is read at the '
        'next occasion', () async {
      final h = await _deviceHarness(preference: ProtocolPreference.wireGuard);
      h.server
        ..listDevicesFailure = const ApiNetworkException()
        ..locationsFailure = const ApiNetworkException();
      h.tunnel.silence = 'wireguard_handshake_timeout';
      await tap(h);
      expect(
        h.controller.notice?.arguments['code'],
        'wireguard_handshake_timeout',
      );
      expect(h.tunnel.cachedKeys, hasLength(2));
      await tap(h);
      expect(h.tunnel.starts, hasLength(2));
      expect(h.server.registerDeviceCalls, isEmpty);
      h.tunnel.silence = null;
      await tap(h);
      expect(h.controller.isConnected, isTrue);
      expect(h.tunnel.starts, hasLength(3));
    });

    test('silent starts read the list once, then ask for the configuration '
        'again', () async {
      final h = await _deviceHarness();
      final reads = h.server.listDeviceTokens.length;
      expect(h.server.attachedWireGuard, isEmpty);
      expect(h.server.attachedAmnezia, isEmpty);
      h.tunnel.silence = 'wireguard_handshake_timeout';
      await tap(h);
      expect(h.server.listDeviceTokens.length, reads + 1);
      expect(h.server.attachedWireGuard, isEmpty);
      await tap(h);
      expect(h.server.listDeviceTokens.length, reads + 1);
      expect(h.server.attachedWireGuard, hasLength(1));
      expect(h.server.attachedAmnezia, hasLength(1));
      expect(h.server.registerDeviceCalls, isEmpty);
      await tap(h);
      expect(h.tunnel.starts, hasLength(3));
      expect(h.server.attachedWireGuard, hasLength(1));
      // The next start waits for the configuration being asked for again.
      final entered = Completer<void>(), release = Completer<void>();
      h.server.hooks['attachWireGuardProfile'] = () async {
        entered.complete();
        await release.future;
      };
      await tap(h);
      await entered.future;
      final next = h.controller.connect();
      await pumpEventQueue();
      expect(h.tunnel.starts, hasLength(4));
      h.server.hooks.remove('attachWireGuardProfile');
      release.complete();
      await next;
      await pumpEventQueue();
      expect(h.tunnel.starts, hasLength(5));
      expect(h.server.attachedWireGuard, hasLength(2));
      // A tunnel that came up ends the count.
      h.tunnel.silence = null;
      await tap(h);
      expect(h.controller.isConnected, isTrue);
      await h.controller.disconnect();
      h.tunnel.silence = 'wireguard_handshake_timeout';
      await tap(h);
      expect(h.server.attachedWireGuard, hasLength(2));
    });

    // The same rule when each start comes from a location the user confirms.
    test('silent starts of a change of location also ask for the configuration '
        'again', () async {
      final h = await _deviceHarness();
      h.tunnel.silence = 'wireguard_handshake_timeout';
      for (var change = 0; change < 2; change++) {
        expect(h.server.attachedWireGuard, isEmpty);
        await h.controller.changeLocationAndConnect(
          h.server.locationsResult.first,
        );
        await pumpEventQueue();
      }
      expect(h.tunnel.starts, hasLength(2));
      expect(h.server.attachedWireGuard, hasLength(1));
      expect(h.server.attachedAmnezia, hasLength(1));
    });

    // The permanent VPN brought WireGuard back while the saved choice is
    // OpenVPN: the reconnection keeps the protocol of the tunnel, and that one
    // starts from a prepared profile.
    test('a reconnection settles the list for the protocol it starts, not for '
        'the saved choice', () async {
      final h = await _deviceHarness(
        preference: ProtocolPreference.wireGuard,
        profiles: {wg},
      );
      h.server.hooks['registerDevice'] = () async =>
          h.server.hooks['listDevices'] = () async =>
              throw const ApiNetworkException();
      await interruptedChange(h, _frankfurt02, 'move', cancelled: false);
      expect(h.server.at.id, _frankfurt02.id);
      expect(h.controller.currentDevice?.location?.id, _frankfurt.id);
      await h.controller.selectProtocol(ovpn);
      h.server.hooks.remove('listDevices');
      h.tunnel.emitState(
        VpnRuntimeState(
          phase: VpnRuntimePhase.connected,
          protocol: wg,
          locationId: _frankfurt.id,
        ),
      );
      await pumpEventQueue();
      await h.controller.changeLocationAndConnect(
        h.server.locationsResult.first,
        reconnect: true,
      );
      await pumpEventQueue();
      expect(h.tunnel.starts, hasLength(1));
      expect(h.server.at.id, _frankfurt.id);
      expect(h.controller.isConnected, isTrue);
    });

    for (final (preference, profiles) in [
      (ProtocolPreference.wireGuard, {wg}),
      (ProtocolPreference.automatic, {wg}),
      (ProtocolPreference.openVpn, {wg, ovpn}),
    ]) {
      for (final cancelled in [true, false]) {
        test('a move the server made and the app did not see leaves no trust '
            'in the previous node '
            '(${preference.name}, cancelled=$cancelled)', () async {
          final h = await _deviceHarness(
            preference: preference,
            profiles: profiles,
          );
          await interruptedChange(
            h,
            _frankfurt02,
            'move',
            cancelled: cancelled,
          );
          expect(h.server.at.id, _frankfurt02.id);
          if (preference == ProtocolPreference.openVpn) {
            if (cancelled) {
              // The accepted migration is known: a connection finishes it.
              await h.controller.connect();
              await pumpEventQueue();
              expect(h.controller.locationMigration, isNull);
              expect(h.controller.currentDevice?.location?.id, _frankfurt02.id);
            }
            // This tunnel double only starts WireGuard.
            await h.controller.selectProtocol(wg);
          }
          final starts = h.tunnel.starts.length;
          await h.controller.changeLocationAndConnect(
            h.server.locationsResult.first,
          );
          await pumpEventQueue();
          expect(h.controller.isConnected, isTrue);
          expect(h.server.at.id, _frankfurt.id);
          expect(h.tunnel.starts.length, starts + 1);
        });
      }
    }

    test('a move refused by the API leaves the list trusted', () async {
      final h = await _deviceHarness(
        preference: ProtocolPreference.wireGuard,
        profiles: {wg},
      );
      h.server.registerDeviceFailures.add(
        const ApiException(statusCode: 409, errorCode: 'no_capacity'),
      );
      await h.controller.changeLocationAndConnect(
        h.server.locationsResult.last,
      );
      await pumpEventQueue();
      final reads = h.server.listDeviceTokens.length;
      h.server.hooks['listDevices'] = () => Completer<void>().future;
      await h.controller.changeLocationAndConnect(
        h.server.locationsResult.first,
      );
      expect(h.controller.isConnected, isTrue);
      expect(h.server.listDeviceTokens.length, reads);
    });

    test('a move lost with an API that no longer answers still starts the '
        'profile kept here', () async {
      final h = await _deviceHarness(
        preference: ProtocolPreference.wireGuard,
        profiles: {wg},
      );
      // The request never reached the server.
      h.server.hooks['registerDevice'] = () async =>
          throw const ApiNetworkException(code: 'network_timeout');
      await h.controller.changeLocationAndConnect(
        h.server.locationsResult.last,
      );
      h.server.hooks['listDevices'] = () => Completer<void>().future;
      await h.controller.changeLocationAndConnect(
        h.server.locationsResult.first,
      );
      await pumpEventQueue();
      expect(h.controller.isConnected, isTrue);
      expect(h.tunnel.starts, hasLength(1));
    });

    test('Cancel ends a connection that is reading the list again', () async {
      final h = await _deviceHarness(
        preference: ProtocolPreference.wireGuard,
        profiles: {wg},
      );
      await interruptedChange(h, _frankfurt02, 'move', cancelled: false);
      final entered = Completer<void>(), release = Completer<void>();
      h.server.hooks['listDevices'] = () async {
        if (!entered.isCompleted) entered.complete();
        await release.future;
      };
      final changing = h.controller.changeLocationAndConnect(
        h.server.locationsResult.first,
      );
      await entered.future;
      await h.controller.cancelConnectionAttempt();
      expect(h.controller.isConnecting, isFalse);
      release.complete();
      await changing;
      await pumpEventQueue();
      expect(h.tunnel.starts, isEmpty);
      expect(h.controller.currentDevice?.location?.id, _frankfurt02.id);
    });

    test(
      'silent starts leave the list alone until the delay the API asked for',
      () async {
        final h = await _deviceHarness(
          profiles: {wg},
          prepare: (server, _) =>
              server.hooks['attachAmneziaProfile'] = () async =>
                  throw const ApiException(
                    statusCode: 429,
                    errorCode: 'rate_limited',
                    retryAfterSeconds: 300,
                  ),
        );
        final reads = h.server.listDeviceTokens.length;
        h.tunnel.silence = 'wireguard_handshake_timeout';
        await tap(h);
        expect(h.tunnel.starts, hasLength(1));
        expect(h.server.listDeviceTokens.length, reads);
        // The user asks for a connection: that one reads it.
        await tap(h);
        expect(h.server.listDeviceTokens.length, reads + 1);
      },
    );

    test('an AmneziaWG creation whose answer is lost is not followed by a '
        'second device', () async {
      final h = await _deviceHarness(
        profiles: {},
        registered: false,
        preference: ProtocolPreference.amneziaWg,
        prepare: (server, _) => server
          ..limit = 2
          ..updateDevices()
          ..registerDeviceFailures.add(
            const ApiException(statusCode: 409, errorCode: 'no_capacity'),
          ),
      );
      expect(h.server.registerDeviceCalls, hasLength(1));
      h.server.answering = (request) async =>
          throw const ApiNetworkException(code: 'network_timeout');
      await tap(h);
      expect(h.server.createdAmnezia, hasLength(1));
      expect(h.controller.deviceList.devices, hasLength(1));
      expect(h.server.registerDeviceCalls, hasLength(1));
      // The same key finds that device again.
      h.server.answering = null;
      await tap(h);
      expect(h.controller.currentDeviceId, 'device-current');
      expect(h.controller.isConnected, isTrue);
      expect(
        h.server.createdAmnezia.map((created) => created.$3).toSet(),
        hasLength(1),
      );
    });

    // The process ended before the answer: only the AmneziaWG key is left of
    // that creation, and the listed device is the one it made.
    for (final preference in [
      ProtocolPreference.amneziaWg,
      ProtocolPreference.automatic,
    ]) {
      test('nor after the end of the process (${preference.name})', () async {
        final h = await _deviceHarness(
          profiles: {awg},
          registered: false,
          preference: preference,
          prepare: (server, tunnel) {
            server
              ..limit = 2
              ..updateDevices();
            tunnel
              ..cachedKeys.clear()
              ..amneziaKeyStored = true;
          },
        );
        await h.controller.refreshDevices();
        await pumpEventQueue();
        expect(h.server.registerDeviceCalls, isEmpty);
        expect(h.controller.deviceList.devices, hasLength(1));
        // The same key finds that device again.
        await h.controller.selectProtocolPreference(
          ProtocolPreference.amneziaWg,
        );
        await tap(h);
        expect(h.server.createdAmnezia.single.$3, h.tunnel.amneziaKey);
        expect(h.controller.currentDeviceId, 'device-current');
        expect(h.controller.isConnected, isTrue);
      });
    }

    // Nothing says that a creation was lost, or the list shows that it made
    // no device: the first registration waits for nobody.
    for (final (stored, listed, registers) in <(bool?, bool, bool)>[
      (false, true, true),
      (true, false, true),
      (null, true, false),
    ]) {
      test('a phone with no device is prepared unless its AmneziaWG key may '
          'have one (key=$stored, listed=$listed)', () async {
        final h = await _deviceHarness(
          profiles: {},
          registered: false,
          prepare: (server, tunnel) {
            if (listed) {
              server.others.add(
                VpnDevice(
                  deviceId: 'device-other',
                  name: 'Other phone',
                  location: _frankfurt,
                  createdAt: null,
                  profiles: const [VpnProfile(protocol: wg, status: 'active')],
                ),
              );
            }
            server
              ..limit = 2
              ..updateDevices();
            tunnel.amneziaKeyStored = stored;
          },
        );
        expect(h.server.registerDeviceCalls, hasLength(registers ? 1 : 0));
        expect(h.controller.currentDeviceId, registers ? device : isNull);
      });
    }
  });

  group('Quick tile of a device that may have moved', () {
    for (final (preference, profiles) in [
      (ProtocolPreference.wireGuard, {wg}),
      (ProtocolPreference.automatic, {wg}),
      // OpenVPN moves the device by its registration, then by a migration.
      (ProtocolPreference.openVpn, {wg}),
      (ProtocolPreference.openVpn, {wg, ovpn}),
    ]) {
      final what = '${preference.name}, ${profiles.length} profile(s)';
      for (final cancelled in [true, false]) {
        test('no longer offers its former place after a lost or cancelled '
            'answer ($what, cancelled=$cancelled)', () async {
          final h = await _deviceHarness(
            preference: preference,
            profiles: profiles,
          );
          expect(h.tunnel.tile, _frankfurt.id);
          await interruptedChange(
            h,
            _frankfurt02,
            'move',
            cancelled: cancelled,
          );
          expect(h.server.at.id, _frankfurt02.id);
          expect(h.tunnel.tile, isNull);
        });
      }

      for (final (failure, moved) in <(ApiFailure, bool)>[
        // Refused, or never sent: the device is where it was.
        (const ApiException(statusCode: 409, errorCode: 'server_full'), false),
        (const ApiException(statusCode: 429, errorCode: 'rate_limited'), false),
        (
          const ApiException(
            statusCode: 503,
            errorCode: 'capacity_unavailable',
          ),
          false,
        ),
        (const ApiNetworkException(stage: 'dns'), false),
        (const ApiNetworkException(stage: 'connect'), false),
        (const ApiNetworkException(stage: 'tls'), false),
        // Nothing says what the API did.
        (const ApiException(statusCode: 502, errorCode: 'api_error'), true),
        (const ApiNetworkException(stage: 'http'), true),
        (const ApiNetworkException(code: 'network_timeout'), true),
        (const ApiProtocolException(), true),
      ]) {
        test('${moved ? 'no longer offers' : 'keeps'} its place after '
            '$failure ($what)', () async {
          final h = await _deviceHarness(
            preference: preference,
            profiles: profiles,
          );
          h.server
            ..registerDeviceFailure = failure
            ..startMigrationFailure = failure;
          String? offered = '';
          for (final request in ['registerDevice', 'startLocationMigration']) {
            h.server.hooks[request] = () async => offered = h.tunnel.tile;
          }
          await h.controller.changeLocationAndConnect(
            h.server.locationsResult.last,
          );
          await pumpEventQueue();
          expect(offered, isNull, reason: 'while the request is under way');
          expect(h.tunnel.tile, moved ? isNull : _frankfurt.id);
        });
      }

      test(
        'keeps its place when Cancel comes before the request ($what)',
        () async {
          final h = await _deviceHarness(
            preference: preference,
            profiles: profiles,
          );
          h.tunnel.hooks['leaveQuickTilePlace'] = () =>
              h.controller.cancelConnectionAttempt();
          await h.controller.changeLocationAndConnect(
            h.server.locationsResult.last,
          );
          await pumpEventQueue();
          expect(h.server.registerDeviceCalls, isEmpty);
          expect(h.server.startMigrationCalls, isEmpty);
          expect(h.server.at.id, _frankfurt.id);
          expect(h.tunnel.tile, _frankfurt.id);
        },
      );
    }

    test(
      'a refusal after Cancel gives back nothing over the next move',
      () async {
        final h = await _deviceHarness(
          preference: ProtocolPreference.wireGuard,
          profiles: {wg},
        );
        final posted = Completer<void>(), refused = Completer<void>();
        h.server.hooks['registerDevice'] = () async {
          posted.complete();
          await refused.future;
          throw const ApiException(statusCode: 409, errorCode: 'server_full');
        };
        final first = h.controller.changeLocationAndConnect(
          h.server.locationsResult.last,
        );
        await posted.future;
        await h.controller.cancelConnectionAttempt();
        h.server.hooks.remove('registerDevice');
        // The next move waits for that answer, then loses its own.
        final second = interruptedChange(
          h,
          _frankfurt02,
          'move',
          cancelled: false,
        );
        await pumpEventQueue();
        refused.complete();
        await Future.wait([first, second]);
        expect(h.tunnel.tile, isNull);
      },
    );
  });

  group('Device removed from the account', () {
    const restoring = VpnRuntimeState(
      phase: VpnRuntimePhase.connecting,
      protocol: wg,
      messageCode: 'system_vpn_restoring',
    );
    Future<_DeviceHarness> opened({required bool removed}) => _deviceHarness(
      profiles: {wg},
      prepare: (server, tunnel) {
        tunnel.state = restoring;
        if (removed) server.removeDevice();
      },
    );

    test('is told once while Android keeps restoring its VPN, which keeps '
        'running', () async {
      final h = await opened(removed: true);
      expect(h.controller.tunnelState.isReconnecting, isTrue);
      final notice = h.controller.notice!;
      expect(notice.messageKey, 'devices.removedVpnOn');
      expect(notice.titleKey, 'notice.controller.title');
      expect(notice.arguments['code'], 'device_revoked');
      expect(h.tunnel.disconnectCalls + h.tunnel.disconnectByUserCalls, 0);
      h.controller.clearNotice();
      await h.controller.refreshDevices();
      await pumpEventQueue();
      expect(h.controller.notice, isNull);
      await h.controller.requestUserDisconnect();
      await tap(h);
      expect(h.server.registerDeviceCalls, hasLength(1));
      expect(h.controller.isConnected, isTrue);
      expect(h.controller.notice, isNull);
    });

    // A phone whose guest became an account on another one keeps a session
    // that registers no device again.
    const claimedElsewhere = UserProfile(
      userId: 'user-a',
      profileRedacted: true,
      canManageAccount: false,
    );

    test('is sent to its account when only the account can register it', () async {
      final h = await _deviceHarness(
        profiles: {wg},
        prepare: (server, tunnel) =>
            server.profilesByToken['session-a'] = claimedElsewhere,
      );
      expect(h.controller.deviceNeedsAccount, isFalse);
      h.server.removeDevice();
      await h.controller.refreshDevices();
      expect(h.controller.notice?.titleKey, 'notice.controller.title');
      expect(h.controller.notice?.messageKey, 'guest.deviceBlocked');
      expect(h.controller.noticeNeedsAccount, isTrue);
      expect(h.controller.deviceNeedsAccount, isTrue);
    });

    test('is told first to stop a VPN that carries nothing any more', () async {
      final h = await _deviceHarness(
        profiles: {wg},
        prepare: (server, tunnel) {
          server.profilesByToken['session-a'] = claimedElsewhere;
          tunnel.state = restoring;
          server.removeDevice();
        },
      );
      expect(h.controller.notice?.messageKey, 'guest.deviceRemovedVpnOn');
      // Its sign-in would leave through that VPN.
      expect(h.controller.noticeNeedsAccount, isFalse);
      expect(h.tunnel.disconnectCalls + h.tunnel.disconnectByUserCalls, 0);
    });

    test('a device still listed is told nothing', () async {
      final h = await opened(removed: false);
      expect(h.controller.tunnelState.isReconnecting, isTrue);
      expect(h.controller.notice, isNull);
    });

    test(
      'a return to the app during a reconnection reads the list again',
      () async {
        final h = await opened(removed: false);
        final reads = h.server.listDeviceTokens.length;
        h.server.removeDevice();
        for (var resumed = 0; resumed < 2; resumed++) {
          await h.controller.onAppResumed();
          await pumpEventQueue();
        }
        expect(h.server.listDeviceTokens.length, reads + 1);
        expect(h.controller.notice?.messageKey, 'devices.removedVpnOn');
        expect(h.controller.tunnelState.isReconnecting, isTrue);
      },
    );

    test('never replaces another notice, and waits for its turn', () async {
      final h = await _deviceHarness(profiles: {wg});
      h.controller.notice = const AppNotice(
        titleKey: 'billing.title',
        messageKey: 'guest.premiumRequired',
      );
      h.server.removeDevice();
      await h.controller.refreshDevices();
      expect(h.controller.notice?.messageKey, 'guest.premiumRequired');
      h.controller.clearNotice();
      await h.controller.refreshDevices();
      expect(h.controller.notice?.messageKey, 'devices.removed');
      // No start failed: it is not the reason of one.
      expect(h.controller.connectionFailure, isNull);
    });

    test(
      'a removal read during the next silent start is told in its place',
      () async {
        final h = await _deviceHarness(
          preference: ProtocolPreference.wireGuard,
        );
        h.server.removeDevice();
        h.tunnel.silence = 'wireguard_handshake_timeout';
        final list = Completer<void>();
        h.server.hooks['listDevices'] = () => list.future;
        await tap(h);
        expect(h.controller.notice?.messageKey, 'notice.native.message');
        final asked = Completer<void>(), granted = Completer<void>();
        h.tunnel.hooks['requestVpnPermission'] = () async {
          asked.complete();
          await granted.future;
        };
        final second = h.controller.connect();
        await asked.future;
        list.complete();
        await pumpEventQueue();
        granted.complete();
        await second;
        expect(h.tunnel.starts, hasLength(2));
        expect(h.controller.currentDevice, isNull);
        expect(h.controller.notice?.messageKey, 'devices.removed');
      },
    );

    test(
      'a list asked for before the first registration tells no removal',
      () async {
        final h = await _deviceHarness(
          profiles: {},
          registered: false,
          prepare: (server, _) => server.registerDeviceFailures.add(
            const ApiException(statusCode: 409, errorCode: 'no_capacity'),
          ),
        );
        final posted = Completer<void>(), answer = Completer<void>();
        h.server.hooks['registerDevice'] = () {
          posted.complete();
          return answer.future;
        };
        await h.controller.refreshDevices();
        await posted.future;
        // Read by the API before the device exists, answered while its
        // identifier is being written.
        h.server.listDeviceResults.add(
          const DeviceList(limit: 2, devices: <VpnDevice>[]),
        );
        final list = Completer<void>(), written = Completer<void>();
        h.server.hooks['listDevices'] = () => list.future;
        h.store.hooks['writeCurrentDeviceId'] = () => written.future;
        final reading = h.controller.refreshDevices();
        await pumpEventQueue();
        answer.complete();
        await pumpEventQueue();
        expect(h.controller.currentDeviceId, 'device-current');
        list.complete();
        await reading;
        expect(h.controller.notice, isNull);
        written.complete();
        await pumpEventQueue();
        expect(h.controller.notice, isNull);
        expect(h.controller.currentDevice, isNotNull);
      },
    );

    test('a removal asked on this device keeps its own answer', () async {
      final h = await _deviceHarness(profiles: {wg});
      expect(
        await h.controller.revokeDevice(h.controller.currentDevice!),
        isTrue,
      );
      await pumpEventQueue();
      expect(h.controller.notice?.messageKey, 'notice.controller.message');
      expect(h.controller.notice?.kind, AppNoticeKind.success);
    });
  });

  group('An AmneziaWG profile whose key is no longer here', () {
    for (final moves in [true, false]) {
      test('gives way as its message says '
          '(${moves ? 'another location' : 'device removed'})', () async {
        const lost = 'KiMmxBdQm3iPVnDPQPJ4nAsBKjKiTMDJ7HSFXqpYf2A=';
        final h = await _deviceHarness(
          preference: ProtocolPreference.amneziaWg,
          prepare: (server, tunnel) {
            server.enrolledKey = lost;
            tunnel.cachedKeys.removeWhere((key, _) => key.$4 == awg);
            server.hooks['attachAmneziaProfile'] = () async {
              if (server.profiles.contains(awg) &&
                  server.enrolledKey != server.attachedAmnezia.last.$3) {
                throw const ApiException(
                  statusCode: 409,
                  errorCode: 'amneziawg_profile_exists',
                );
              }
            };
          },
        );
        await tap(h);
        expect(h.controller.isConnected, isFalse);
        expect(h.controller.notice?.messageKey, 'connection.amneziaConflict');
        if (moves) {
          await h.controller.changeLocationAndConnect(
            h.server.locationsResult.last,
          );
          await pumpEventQueue();
        } else {
          final current = h.controller.currentDevice!;
          expect(await h.controller.revokeDevice(current), isTrue);
          await tap(h);
        }
        expect(h.controller.isConnected, isTrue);
        expect(h.controller.tunnelState.protocol, awg);
        expect(h.server.revokedKeys, {lost});
        expect(h.server.enrolledKey, h.tunnel.amneziaKey);
      });
    }
  });

  group('AmneziaWG key revoked by the app', () {
    for (final (preference, profiles) in [
      (ProtocolPreference.automatic, {wg, awg}),
      (ProtocolPreference.amneziaWg, {wg, awg}),
      (ProtocolPreference.amneziaWg, {awg}),
    ]) {
      for (final cancelled in [true, false]) {
        test('is never presented again after an interrupted move '
            '(${preference.name}, ${profiles.length} profile(s), '
            'cancelled=$cancelled)', () async {
          final h = await _deviceHarness(
            preference: preference,
            profiles: profiles,
          );
          final revoked = h.tunnel.amneziaKey;
          await interruptedChange(
            h,
            _frankfurt02,
            'release',
            cancelled: cancelled,
          );
          expect(h.server.revokedKeys, {revoked});
          if (cancelled) {
            expect(h.tunnel.amneziaKey, isNot(revoked));
            expect(h.controller.hasAmneziaProfile, isFalse);
          }
          await h.controller.changeLocationAndConnect(
            h.server.locationsResult.last,
          );
          await pumpEventQueue();
          expect(h.controller.isConnected, isTrue);
          expect(h.controller.amneziaRenewalRequired, isFalse);
          expect(h.server.profiles, {wg, awg});
          expect(h.server.enrolledKey, h.tunnel.amneziaKey);
          expect(h.server.enrolledKey, isNot(revoked));
          expect(h.tunnel.clearedAmnezia, hasLength(1));
        });
      }
    }

    test('is erased once the connection that followed is over', () async {
      final h = await _deviceHarness();
      final revoked = h.tunnel.amneziaKey;
      final entered = Completer<void>(), release = Completer<void>();
      h.server.answering = (_) async {
        h.server.answering = null;
        entered.complete();
        await release.future;
      };
      final changing = h.controller.changeLocationAndConnect(
        h.server.locationsResult.last,
      );
      await entered.future;
      await h.controller.cancelConnectionAttempt();
      final returning = h.controller.changeLocationAndConnect(
        h.server.locationsResult.first,
      );
      await pumpEventQueue();
      expect(h.tunnel.starts, isEmpty);
      release.complete();
      await Future.wait([changing, returning]);
      await pumpEventQueue();
      expect(h.controller.isConnected, isTrue);
      expect(h.controller.tunnelState.protocol, wg);
      expect(h.server.revokedKeys, {revoked});
      expect(h.server.profiles, {wg, awg});
      expect(h.server.enrolledKey, isNot(revoked));
    });

    for (final (status, code) in [
      (503, 'node_unavailable'),
      (409, 'operation_in_progress'),
    ]) {
      test('a release the API did not apply keeps the key ($status)', () async {
        final h = await _deviceHarness(
          preference: ProtocolPreference.amneziaWg,
        );
        final key = h.tunnel.amneziaKey;
        h.server.revokeFailure = ApiException(
          statusCode: status,
          errorCode: code,
        );
        await h.controller.changeLocationAndConnect(
          h.server.locationsResult.last,
        );
        await h.controller.changeLocationAndConnect(
          h.server.locationsResult.first,
        );
        await pumpEventQueue();
        expect(h.controller.isConnected, isTrue);
        expect(h.controller.hasAmneziaProfile, isTrue);
        expect(h.tunnel.amneziaKey, key);
        expect(h.tunnel.clearedAmnezia, isEmpty);
      });
    }

    test(
      'is erased when the answer to the removal of the device is lost',
      () async {
        final h = await _deviceHarness(
          preference: ProtocolPreference.amneziaWg,
        );
        final revoked = h.tunnel.amneziaKey;
        h.server.answering = (_) async =>
            throw const ApiNetworkException(code: 'network_timeout');
        expect(
          await h.controller.revokeDevice(h.controller.currentDevice!),
          isFalse,
        );
        h.server.answering = null;
        await h.controller.connect();
        await pumpEventQueue();
        expect(h.controller.isConnected, isTrue);
        expect(h.controller.currentDeviceId, 'device-new');
        expect(h.server.enrolledKey, isNot(revoked));
      },
    );
  });

  group('Release of the last profile', () {
    for (final profiles in [
      {awg},
      {awg, wg},
    ]) {
      final what = '${profiles.length} profile(s)';
      test(
        'the connection keeps Cancel and its signal to the tile ($what)',
        () async {
          final h = await _deviceHarness(
            preference: ProtocolPreference.wireGuard,
            profiles: profiles,
            selected: _frankfurt02,
          );
          final entered = Completer<void>(), release = Completer<void>();
          h.server.hooks['registerDevice'] = () async {
            entered.complete();
            await release.future;
          };
          final connecting = h.controller.connect();
          await entered.future;
          expect(h.server.revokedAmnezia, hasLength(1));
          expect(h.controller.isConnecting, isTrue);
          expect(h.controller.canCancelConnectionAttempt, isTrue);
          release.complete();
          await connecting;
          expect(h.controller.isConnected, isTrue);
        },
      );

      test('a refused registration is shown ($what)', () async {
        final h = await _deviceHarness(
          preference: ProtocolPreference.wireGuard,
          profiles: profiles,
          selected: _frankfurt02,
        );
        h.server.registerDeviceFailure = const ApiException(
          statusCode: 503,
          errorCode: 'node_unavailable',
        );
        AppNotice? shown;
        h.controller.addListener(() => shown = h.controller.notice);
        await h.controller.connect();
        expect(h.server.registerDeviceCalls, hasLength(1));
        expect(h.controller.notice, isNotNull);
        expect(shown, same(h.controller.notice));
      });
    }

    test('the removed device leaves the list', () async {
      final h = await _deviceHarness(
        preference: ProtocolPreference.wireGuard,
        profiles: {awg},
        selected: _frankfurt02,
      );
      await tap(h);
      expect(h.controller.isConnected, isTrue);
      expect(h.controller.currentDeviceId, 'device-new');
      expect(
        [for (final item in h.controller.deviceList.devices) item.deviceId],
        ['device-new'],
      );
    });
  });

  group('Confirmed removal', () {
    for (final current in [true, false]) {
      test('a removed device leaves the list even when it cannot be read again '
          '(current=$current)', () async {
        final h = await _deviceHarness(
          prepare: (server, _) {
            server.others.add(
              const VpnDevice(
                deviceId: 'device-other',
                name: 'Autre',
                location: _frankfurt,
                createdAt: null,
                profiles: [VpnProfile(protocol: wg, status: 'active')],
              ),
            );
            server.updateDevices();
          },
        );
        expect(h.controller.deviceList.devices, hasLength(2));
        h.server.answering = (_) async =>
            h.server.listDevicesFailure = const ApiNetworkException();
        final removed = h.controller.deviceList.devices.firstWhere(
          (item) => (item.deviceId == device) == current,
        );
        expect(await h.controller.revokeDevice(removed), isTrue);
        expect(
          h.controller.deviceList.devices.single.deviceId,
          isNot(removed.deviceId),
        );
        expect(h.controller.notice?.arguments['code'], 'device_revoked');
        expect(h.controller.notice?.kind, AppNoticeKind.success);
        expect(h.controller.deviceListMayBeOutdated, isTrue);
        h.server.listDevicesFailure = null;
        await h.controller.refreshDevices();
        expect(h.controller.deviceListMayBeOutdated, isFalse);
      });
    }

    for (final (name, failure) in const <(String, ApiFailure)>[
      ('a lost network', ApiNetworkException(code: 'network_timeout')),
      (
        'a delay from the API',
        ApiException(
          statusCode: 503,
          errorCode: 'server_busy',
          retryAfterSeconds: 60,
        ),
      ),
    ]) {
      testWidgets('a list missed at startup comes back by itself after $name', (
        tester,
      ) async {
        _DeviceHarness? opened;
        var elapsed = 0;
        unawaited(
          _deviceHarness(
            storageClock: () => Duration(seconds: elapsed),
            prepare: (server, _) =>
                server.hooks['listDevices'] = () async {
                  await Future<void>.delayed(const Duration(seconds: 8));
                  throw failure;
                },
          ).then((value) => opened = value),
        );
        Future<void> seconds(int count) async {
          for (var second = 0; second < count; second++) {
            elapsed++;
            await tester.pump(const Duration(seconds: 1));
          }
          await tester.pump();
        }

        await seconds(20);
        final h = opened!;
        expect(h.controller.isSignedIn, isTrue);
        expect(h.controller.deviceList.devices, isEmpty);
        expect(h.controller.isLoadingDevices, isFalse);
        h.server.hooks.remove('listDevices');
        await seconds(90);
        expect(h.controller.currentDevice?.deviceId, 'device-current');
        expect(h.controller.deviceListMayBeOutdated, isFalse);
        expect(h.controller.notice, isNull);
        await seconds(120);
      });
    }

    for (final (name, delay, run) in <(String, int?, _MissedList)>[
      (
        'read again at the end of a short delay',
        3,
        (at, h, reads, _) async {
          await at(18);
          expect(h().controller.currentDevice?.deviceId, 'device-current');
        },
      ),
      (
        'not asked for again and again',
        1,
        (at, h, reads, _) async {
          await at(300);
          // Three requests per read, a read every thirty seconds at most.
          expect(reads(), inInclusiveRange(4, 33));
        },
      ),
      (
        'holds no preparation once read by hand',
        3,
        (at, h, reads, _) async {
          await at(25);
          h().server.hooks.remove('listDevices');
          unawaited(h().controller.refreshDevices());
          await at(28);
          expect(h().tunnel.cachedKeys, hasLength(2));
        },
      ),
      (
        'holds no preparation after a sleep longer than the delay',
        300,
        (at, h, reads, sleep) async {
          await at(20);
          unawaited(h().controller.selectLocation(_frankfurt02));
          unawaited(h().controller.selectLocation(_frankfurt));
          // The read of the timer set then is held until the delay ends.
          await at(60);
          sleep(320);
          h().server.hooks.remove('listDevices');
          unawaited(h().controller.refreshDevices());
          await at(383);
          expect(h().tunnel.cachedKeys, hasLength(2));
        },
      ),
      (
        'still asked for once another location is chosen',
        null,
        (at, h, reads, _) async {
          await at(12);
          unawaited(h().controller.selectLocation(_frankfurt02));
          await at(20);
        },
      ),
    ]) {
      testWidgets('a list missed at startup, $name', (tester) async {
        _DeviceHarness? opened;
        var elapsed = 0;
        var reads = 0;
        unawaited(
          _deviceHarness(
            profiles: {VpnProtocol.wireGuard},
            storageClock: () => Duration(seconds: elapsed),
            migrationDelay: Future<void>.delayed,
            prepare: (server, _) => server.hooks['listDevices'] = () async {
              reads++;
              // Back after ten seconds, but for the outages that last.
              if (name.startsWith('read again') && elapsed >= 10) return;
              // The opening gives up on the first answers, never shown.
              if (elapsed < 4) {
                await Future<void>.delayed(const Duration(seconds: 2));
              }
              throw delay == null
                  ? const ApiNetworkException(code: 'network_timeout')
                  : ApiException(
                      statusCode: 503,
                      errorCode: 'server_busy',
                      retryAfterSeconds: delay,
                    );
            },
          ).then((value) => opened = value),
        );
        Future<void> at(int second) async {
          while (elapsed < second) {
            elapsed++;
            await tester.pump(const Duration(seconds: 1));
          }
          await tester.pump();
        }

        await run(
          at,
          () => opened!,
          () => reads,
          (seconds) => elapsed += seconds,
        );
        final h = opened!;
        h.server.hooks.remove('listDevices');
        await at(elapsed + 60);
        expect(h.controller.currentDevice?.deviceId, 'device-current');
        await at(elapsed + 120);
      });
    }

    test('the short rest of a delay is waited for by a connection', () async {
      var now = Duration.zero;
      final waits = <Completer<void>>[];
      final h = await _signedInHarness(
        clock: () => now,
        delay: (_) {
          waits.add(Completer<void>());
          return waits.last.future;
        },
      );
      addTearDown(h.close);
      await h.controller.selectProtocol(VpnProtocol.openVpn);
      h.api.listDevicesFailure = const ApiException(
        statusCode: 503,
        errorCode: 'node_unavailable',
        retryAfterSeconds: 60,
      );
      await h.controller.refreshDevices();
      h.api.listDevicesFailure = null;
      now = const Duration(seconds: 56);
      final connection = h.controller.connect();
      await pumpEventQueue();
      expect(h.controller.isConnecting, isTrue);
      expect(waits, hasLength(1));
      // A timer can end a moment before the clock says so.
      now = const Duration(milliseconds: 59999);
      waits.single.complete();
      await connection;
      expect(h.tunnel.openVpnConnections, hasLength(1));
      expect(h.controller.notice, isNull);
    });

    // The app's own clock stops while the phone sleeps: here it never moves.
    test('a delay that ended during a sleep is over', () async {
      final h = await _signedInHarness(clock: () => Duration.zero);
      addTearDown(h.close);
      const refused = ApiException(
        statusCode: 429,
        errorCode: 'rate_limited',
        retryAfterSeconds: 6,
      );
      h.api
        ..listDevicesFailure = refused
        ..locationsFailure = refused;
      await h.controller.refreshDevices();
      await h.controller.refreshLocations();
      h.api
        ..listDevicesFailure = null
        ..locationsFailure = null;
      var devices = 0;
      var locations = 0;
      h.api.hooks['listDevices'] = () async => devices++;
      h.api.hooks['locations'] = () async => locations++;
      await Future<void>.delayed(const Duration(milliseconds: 6100));
      await h.controller.refreshDevices();
      await h.controller.refreshLocations();
      expect((devices, locations), (1, 1));
    });

    test(
      'a list missed at startup or by a connection is said to be old',
      () async {
        final h = await _deviceHarness(
          prepare: (server, _) =>
              server.listDevicesFailure = const ApiNetworkException(),
        );
        expect(h.controller.isSignedIn, isTrue);
        expect(h.controller.deviceListMayBeOutdated, isTrue);
        h.server.listDevicesFailure = null;
        await h.controller.refreshDevices();
        expect(h.controller.deviceListMayBeOutdated, isFalse);
        h.server.listDevicesFailure = const ApiNetworkException();
        await h.controller.changeLocationAndConnect(
          h.server.locationsResult.last,
        );
        expect(h.controller.isConnected, isFalse);
        expect(h.controller.deviceList.devices, hasLength(1));
        expect(h.controller.deviceListMayBeOutdated, isTrue);
      },
    );
  });
}
