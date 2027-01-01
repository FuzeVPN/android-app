part of '../app_controller_test.dart';

AmneziaProfile _amneziaProfile({
  bool dualStack = false,
  bool activating = false,
  int? retryAfterSeconds,
  String deviceId = 'device-current',
  String locationId = 'frankfurt-01',
}) => AmneziaProfile.fromJson({
  'schema_version': 1,
  'protocol': 'amneziawg',
  'protocol_version': '3.1',
  'device_id': deviceId,
  'location_id': locationId,
  'state': activating ? 'activating' : 'ready',
  if (!activating) ...{
    'endpoint': '192.0.2.10:51821',
    'server_public_key': '3p7bfXt9wbTTW2HC7OQ1Nz+DQ8hbeGdNrfx+FG+IK08=',
    'ip_families': ['ipv4', if (dualStack) 'ipv6'],
    'addresses': ['10.240.0.2/32', if (dualStack) 'fd0d:295d:995b:1234::2/128'],
    'allowed_ips': ['0.0.0.0/0', if (dualStack) '::/0'],
    'dns': ['10.240.0.1'],
    'mtu': 1280,
    'persistent_keepalive_seconds': 25,
    'parameters': {
      for (var i = 1; i <= 4; i++) 'S$i': 16,
      for (var i = 1; i <= 4; i++) 'H$i': '$i',
      'HeaderProtectionKey': base64Encode(List<int>.filled(32, 7)),
      'RandomTrailers': true,
      'DisableCookies': false,
    },
  },
}, retryAfterSeconds: retryAfterSeconds);

class _AmneziaApi extends _FakeApi with _AmneziaApiSupport {}

mixin _AmneziaApiSupport on _FakeApi implements AmneziaApiRepository {
  final profiles = <VpnProtocol>{};
  final createdAmnezia = <(String, String, String, bool)>[];
  final attachedAmnezia = <(String, String, String, bool)>[];
  final attachedWireGuard = <(String, String, String, bool)>[];
  final attachWireGuardFailures = <ApiException>[];
  final readAmnezia = <(String, String)>[];
  final revokedAmnezia = <(String, String)>[];
  ApiException? enrolmentFailure;
  ApiException? revokeFailure;
  // Thrown one per call before anything else, as a request the network
  // dropped on its way.
  final revokeNetworkFailures = <ApiNetworkException>[];
  // The next release reaches the API, whose answer is lost.
  bool revokeAnswerLost = false;
  AmneziaProfile? enrolmentResult;
  AmneziaProfile? readResult;

  // The quota is full as soon as the first profile is created.
  void updateDevices() {
    deviceListResult = DeviceList(
      limit: 1,
      devices: [
        if (profiles.isNotEmpty)
          VpnDevice(
            deviceId: 'device-current',
            name: 'FuzeVPN Android',
            location: locationsResult.first,
            createdAt: null,
            profiles: [
              for (final protocol in profiles)
                VpnProfile(protocol: protocol, status: 'active'),
            ],
          ),
      ],
    );
  }

  AmneziaProfile _enrol(bool requestIpv6) {
    _throwIf(enrolmentFailure);
    profiles.add(VpnProtocol.amneziaWg);
    updateDevices();
    return enrolmentResult ?? _amneziaProfile(dualStack: requestIpv6);
  }

  @override
  Future<AmneziaProfile> createAmneziaDevice({
    required String token,
    required String name,
    required String locationId,
    required String publicKey,
    bool requestIpv6 = false,
  }) async {
    createdAmnezia.add((token, locationId, publicKey, requestIpv6));
    await pause('createAmneziaDevice');
    return _enrol(requestIpv6);
  }

  @override
  Future<AmneziaProfile> attachAmneziaProfile({
    required String token,
    required String deviceId,
    required String publicKey,
    bool requestIpv6 = false,
  }) async {
    attachedAmnezia.add((token, deviceId, publicKey, requestIpv6));
    await pause('attachAmneziaProfile');
    return _enrol(requestIpv6);
  }

  @override
  Future<AmneziaProfile> getAmneziaProfile({
    required String token,
    required String deviceId,
  }) async {
    readAmnezia.add((token, deviceId));
    await pause('getAmneziaProfile');
    return readResult ?? _amneziaProfile();
  }

  @override
  Future<DeviceConfiguration> attachWireGuardProfile({
    required String token,
    required String deviceId,
    required String publicKey,
    bool requestIpv6 = false,
  }) async {
    attachedWireGuard.add((token, deviceId, publicKey, requestIpv6));
    await pause('attachWireGuardProfile');
    if (attachWireGuardFailures.isNotEmpty) {
      throw attachWireGuardFailures.removeAt(0);
    }
    profiles.add(VpnProtocol.wireGuard);
    updateDevices();
    return _wireGuardConfigurationFor(deviceId);
  }

  @override
  Future<void> revokeAmneziaProfile({
    required String token,
    required String deviceId,
  }) async {
    revokedAmnezia.add((token, deviceId));
    await pause('revokeAmneziaProfile');
    if (revokeNetworkFailures.isNotEmpty) {
      throw revokeNetworkFailures.removeAt(0);
    }
    _throwIf(revokeFailure);
    if (!profiles.remove(VpnProtocol.amneziaWg)) {
      throw const ApiException(statusCode: 404, errorCode: 'not_found');
    }
    updateDevices();
    if (revokeAnswerLost) {
      revokeAnswerLost = false;
      throw const ApiNetworkException(stage: 'http', family: 'ipv4');
    }
  }
}

class _AmneziaTunnel extends _FakeTunnel
    with _AmneziaTunnelSupport
    implements VpnAppRequestGateway {
  final appRequests = <bool>[];

  @override
  Future<void> setAppRequest({required bool pending}) async {
    appRequests.add(pending);
  }
}

mixin _AmneziaTunnelSupport on _FakeTunnel implements AmneziaNativeGateway {
  final amneziaKeyAccounts = <String>[];
  final renewedWireGuard = <(String, String, String)>[];

  /// Null: the native answer cannot be read.
  bool? amneziaEngine = true;

  @override
  Future<bool> amneziaEngineLinked() async =>
      amneziaEngine ??
      (throw const NativeVpnException('native_operation_failed'));

  @override
  Future<String> renewRevokedWireGuardKey({
    required String accountId,
    required String deviceId,
    required String publicKey,
  }) async {
    renewedWireGuard.add((accountId, deviceId, publicKey));
    await pause('renewRevokedWireGuardKey');
    wireGuardPublicKey = 'renewed-wireguard-public-key-only';
    return wireGuardPublicKey;
  }

  final amneziaConnections = <(String, AmneziaProfile, String)>[];
  final clearedAmnezia = <(String, String?)>[];
  String amneziaKey = base64Encode(List<int>.filled(32, 9));

  /// Whether that key exists yet. Null: the native storage cannot be read.
  bool? amneziaKeyStored = false;

  @override
  Future<bool> hasAmneziaIdentity({required String accountId}) async =>
      amneziaKeyStored ??
      (throw const NativeVpnException('wireguard_identity_store_failed'));

  @override
  Future<String> getOrCreateAmneziaPublicKey({
    required String accountId,
  }) async {
    amneziaKeyAccounts.add(accountId);
    await pause('getOrCreateAmneziaPublicKey');
    amneziaKeyStored = true;
    return amneziaKey;
  }

  @override
  Future<void> connectAmneziaWg({
    required String accountId,
    required AmneziaProfile profile,
    required Location location,
  }) async {
    amneziaConnections.add((accountId, profile, location.id));
    await pause('connectAmneziaWg');
  }

  @override
  Future<void> clearAmneziaIdentity({
    required String accountId,
    required String? deviceId,
  }) async {
    clearedAmnezia.add((accountId, deviceId));
    await pause('clearAmneziaIdentity');
    amneziaKeyStored = false;
    amneziaKey = base64Encode(List<int>.filled(32, 11));
  }
}

/// Native storage that keeps the AmneziaWG key a device was registered with.
class _AmneziaStore extends _FakeSessionStore implements AmneziaDeviceStore {
  final registeredWith = <(String, String, String)>[];

  @override
  Future<void> writeAmneziaDeviceId({
    required String userId,
    required String deviceId,
    required String publicKey,
  }) {
    registeredWith.add((userId, deviceId, publicKey));
    return writeCurrentDeviceId(userId: userId, deviceId: deviceId);
  }
}

typedef _AmneziaHarness = ({
  VpnAppController controller,
  _AmneziaApi api,
  _AmneziaTunnel tunnel,
  _FakeSessionStore store,
  _FakePreferences preferences,
});

Location _amneziaLocation({bool dualStack = false, bool compatible = true}) {
  // Advertise opposite IP families to detect accidental use of the legacy
  // location capability when asking for an AmneziaWG profile.
  return Location.fromJson({
    'id': _frankfurt.id,
    'city': _frankfurt.city,
    'country_code': _frankfurt.countryCode,
    'display_name': _frankfurt.displayName,
    'supported_protocols': ['wireguard', 'openvpn', 'amneziawg'],
    'supported_ip_families': ['ipv4', if (!dualStack) 'ipv6'],
    'protocol_capabilities': {
      'amneziawg': {
        'protocol_versions': [compatible ? '3.1' : '2.0'],
        'supported_ip_families': ['ipv4', if (dualStack) 'ipv6'],
      },
    },
  });
}

Future<_AmneziaHarness> _amneziaHarness({
  Set<VpnProtocol> profiles = const {},
  ProtocolPreference preference = ProtocolPreference.amneziaWg,
  bool dualStack = false,
  bool compatible = true,
  bool guest = false,
  bool? engine = true,
  Future<void> Function(Duration)? delay,
  _FakeSessionStore? sessionStore,
}) async {
  final location = _amneziaLocation(
    dualStack: dualStack,
    compatible: compatible,
  );
  final api = _AmneziaApi()
    ..profilesByToken['session-a'] = guest
        ? const UserProfile(userId: 'user-a', identityKind: 'guest')
        : _profile('user-a')
    ..locationsResult = [location, _frankfurt02]
    ..profiles.addAll(profiles)
    ..updateDevices();
  final store = sessionStore ?? _FakeSessionStore();
  store.storedSession = _session('session-a');
  if (profiles.isNotEmpty) store.deviceIds['user-a'] = 'device-current';
  final preferences = _FakePreferences()
    ..selectedLocation = location.id
    ..selectedProtocol = preference.storageValue;
  final tunnel = _AmneziaTunnel()..amneziaEngine = engine;
  final controller = _controller(
    api: api,
    store: store,
    preferences: preferences,
    tunnel: tunnel,
    migrationDelay: delay,
  );
  addTearDown(() async {
    controller.dispose();
    await tunnel.close();
  });
  await controller.initialize();
  return (
    controller: controller,
    api: api,
    tunnel: tunnel,
    store: store,
    preferences: preferences,
  );
}

void amneziaControllerTests() {
  const awg = VpnProtocol.amneziaWg;
  const wg = VpnProtocol.wireGuard;
  const binding = ('session-a', 'device-current');

  group('Public catalogue Retry-After', () {
    const limited = ApiException(
      statusCode: 429,
      errorCode: 'rate_limited',
      retryAfterSeconds: 90,
    );

    test(
      'a move needing AmneziaWG capabilities waits before stopping',
      () async {
        var now = Duration.zero;
        final h = await _deviceHarness(
          preference: ProtocolPreference.amneziaWg,
          storageClock: () => now,
        );
        final target = h.server.locationsResult.last;
        h.controller.tunnelState = h.tunnel.state = VpnRuntimeState(
          phase: VpnRuntimePhase.connected,
          protocol: awg,
          locationId: _frankfurt.id,
        );
        var calls = 0;
        h.server.hooks['locations'] = () async {
          calls++;
        };
        h.server.locationsFailure = limited;
        await h.controller.refreshLocations();
        h.server.locationsFailure = null;
        now = const Duration(milliseconds: 89999);
        await h.controller.changeLocationAndConnect(target);
        await pumpEventQueue();
        expect(calls, 1);
        expect(h.tunnel.disconnectCalls, 0);
        expect(h.controller.isConnected, isTrue);
        expect(h.controller.isChangingLocation, isFalse);
        expect(h.controller.selectedLocation?.id, _frankfurt.id);
        expect(h.controller.connectionFailure?.messageKey, 'notice.retryAfter');
        expect(h.controller.connectionFailure?.arguments['seconds'], 1);
        expect(h.server.revokedAmnezia, isEmpty);
        expect(h.server.startMigrationCalls, isEmpty);
        expect(h.tunnel.amneziaConnections, isEmpty);
        expect(h.tunnel.starts, isEmpty);

        now = const Duration(seconds: 90);
        await h.controller.changeLocationAndConnect(target);
        await pumpEventQueue();
        expect(calls, 2);
        expect(h.tunnel.disconnectCalls, 1);
        expect(h.server.startMigrationCalls, hasLength(1));
        expect(h.controller.isConnected, isTrue);
        expect(h.controller.tunnelState.protocol, awg);
        expect(h.controller.tunnelState.locationId, target.id);
      },
    );

    test('a prepared AmneziaWG destination needs no catalogue read', () async {
      final h = await _deviceHarness(
        preference: ProtocolPreference.amneziaWg,
        at: _frankfurt02,
        selected: _frankfurt,
        prepare: (server, _) {
          // Only the destination offers AmneziaWG.
          server.locationsResult = [_frankfurt, server.locationsResult.last];
        },
      );
      expect(h.controller.selectedLocation?.id, _frankfurt.id);
      expect(h.controller.amneziaProposable, isFalse);
      h.controller.tunnelState = h.tunnel.state = VpnRuntimeState(
        phase: VpnRuntimePhase.connected,
        protocol: wg,
        locationId: _frankfurt.id,
      );
      var calls = 0;
      h.server.hooks['locations'] = () async {
        calls++;
      };
      h.server.locationsFailure = limited;
      await h.controller.refreshLocations();
      await h.controller.changeLocationAndConnect(
        h.server.locationsResult.last,
      );
      await pumpEventQueue();
      expect(calls, 1);
      expect(h.tunnel.starts.single.$3, _frankfurt02.id);
      expect(h.controller.isConnected, isTrue);
      expect(h.controller.tunnelState.protocol, awg);
      expect(h.controller.tunnelState.locationId, _frankfurt02.id);
    });

    for (final protocol in [wg, VpnProtocol.openVpn]) {
      test('$protocol can omit the IP capability read', () async {
        final h = await _signedInHarness();
        addTearDown(h.close);
        await h.controller.selectProtocol(protocol);
        var calls = 0;
        h.api.hooks['locations'] = () async {
          calls++;
        };
        h.api.locationsFailure = limited;
        await h.controller.refreshLocations();
        await h.controller.connect();
        expect(calls, 1);
        expect(h.api.ipRequests.first, ('registerDevice', false));
        expect(h.tunnel.wireGuardConnections.length, protocol == wg ? 1 : 0);
        expect(h.tunnel.openVpnConnections.length, protocol == wg ? 0 : 1);
      });
    }

    test(
      'a public 401 from a previous session never expires this one',
      () async {
        final h = await _amneziaHarness();
        var calls = 0;
        h.api.hooks['locations'] = () async {
          calls++;
        };
        h.api.locationsFailure = const ApiException(
          statusCode: 401,
          errorCode: 'unauthorized',
          retryAfterSeconds: 90,
        );
        await h.controller.refreshLocations();
        h.api.locationsFailure = null;
        await h.controller.signOut();
        h.api.loginResult = _session('session-b');
        h.api.profilesByToken['session-b'] = _profile('user-b');
        expect(
          await h.controller.signIn(
            email: 'b@example.test',
            password: 'fixture',
          ),
          isTrue,
        );
        await h.controller.connect();
        await pumpEventQueue();
        expect(calls, 1);
        expect(h.controller.token, 'session-b');
        expect(h.controller.profile?.userId, 'user-b');
        expect(h.controller.connectionFailure?.messageKey, 'notice.retryAfter');
        expect(h.tunnel.amneziaConnections, isEmpty);
      },
    );

    for (final error in const [
      limited,
      ApiException(
        statusCode: 503,
        errorCode: 'node_unavailable',
        retryAfterSeconds: 90,
      ),
    ]) {
      for (final previous in [false, true]) {
        test('${error.statusCode} on ${previous ? 'earlier' : 'current'} read '
            'does not block a profile removal', () async {
          final h = await _amneziaHarness(profiles: {wg, awg});
          var calls = 0;
          h.api.hooks['locations'] = () async {
            calls++;
          };
          h.api.locationsFailure = error;
          if (previous) await h.controller.refreshLocations();
          await h.controller.connect();
          expect(
            h.controller.connectionFailure?.messageKey,
            'notice.retryAfter',
          );
          expect(h.controller.canRevokeAmneziaProfile, isTrue);
          expect(await h.controller.revokeAmneziaProfile(), isTrue);
          expect(h.api.revokedAmnezia, [binding]);
          expect(calls, 1);
        });
      }
    }
  });

  group('AmneziaWG controller', () {
    // The catalogue no longer lists the server an AmneziaWG profile ties this
    // device to. Another one taken in its place released that profile and
    // moved the device, for a country nobody had chosen.
    for (final profiles in [
      {awg, wg},
      {awg},
    ]) {
      test('a catalogue without this device\'s server selects no other one '
          '($profiles)', () async {
        final h = await _amneziaHarness(
          profiles: profiles,
          preference: ProtocolPreference.wireGuard,
        );
        final bound = h.controller.selectedLocation;
        expect(h.controller.selectedLocationUnlisted, isFalse);
        h.api.locationsResult = [_frankfurt02];
        await h.controller.refreshLocations();
        expect(h.controller.selectedLocation, same(bound));
        expect(h.controller.selectedLocationUnlisted, isTrue);
        expect(h.controller.canChangeLocation, isTrue);

        await h.controller.connect();
        expect(h.api.revokedAmnezia, isEmpty);
        expect(h.api.startMigrationCalls, isEmpty);
        expect(
          h.api.registerDeviceCalls.map((call) => call.locationId),
          isNot(contains(_frankfurt02.id)),
        );
        await h.controller.disconnect();

        // Listed again: its row replaces the one kept.
        h.api.locationsResult = [_frankfurt02, _amneziaLocation()];
        await h.controller.refreshLocations();
        expect(
          h.controller.selectedLocation,
          same(h.controller.locations.last),
        );
        expect(h.controller.selectedLocationUnlisted, isFalse);
      });
    }

    test('at startup too, the server of this device is not replaced', () async {
      final api = _AmneziaApi()
        ..profilesByToken['session-a'] = _profile('user-a')
        ..profiles.addAll({awg, wg})
        ..updateDevices()
        ..locationsResult = [_frankfurt02];
      final tunnel = _AmneziaTunnel();
      final controller = _controller(
        api: api,
        store: _FakeSessionStore()
          ..storedSession = _session('session-a')
          ..deviceIds['user-a'] = 'device-current',
        preferences: _FakePreferences()..selectedLocation = _frankfurt.id,
        tunnel: tunnel,
      );
      addTearDown(() async {
        controller.dispose();
        await tunnel.close();
      });
      await controller.initialize();
      expect(controller.currentDevice?.location?.id, _frankfurt.id);
      expect(controller.selectedLocation?.id, _frankfurt.id);
      expect(controller.selectedLocationUnlisted, isTrue);
    });

    // Applying a list of excluded apps, on a build without prepared profiles.
    for (final refused in [false, true]) {
      test('a reconnection keeps the AmneziaWG tunnel until its profile is '
          'read (refused=$refused)', () async {
        final h = await _amneziaHarness(profiles: {awg});
        h.tunnel.state = VpnRuntimeState(
          phase: VpnRuntimePhase.connected,
          protocol: awg,
          locationId: _frankfurt.id,
        );
        h.controller.tunnelState = h.tunnel.state;
        if (refused) {
          h.api.enrolmentFailure = const ApiException(
            statusCode: 503,
            errorCode: 'server_error',
          );
        }
        final stopsAtRequest = <int>[];
        h.api.hooks['attachAmneziaProfile'] = () async =>
            stopsAtRequest.add(h.tunnel.disconnectCalls);
        await h.controller.changeLocationAndConnect(
          h.controller.selectedLocation!,
          reconnect: true,
        );
        expect(stopsAtRequest, [0]);
        expect(h.tunnel.disconnectCalls, refused ? 0 : 1);
        expect(h.tunnel.amneziaConnections, hasLength(refused ? 0 : 1));
        expect(h.controller.isConnected, refused);
        expect(h.controller.notice, refused ? isNotNull : isNull);
      });
    }

    // Erasing the key stops its own tunnel natively. Unless the controller
    // stopped it first, the reconnection would believe that it was stopped
    // elsewhere, and end with no tunnel at all.
    test('a reconnection stops its AmneziaWG tunnel before it erases the key '
        'the API revoked', () async {
      final h = await _amneziaHarness(profiles: {awg, wg});
      h.api.revokeAnswerLost = true;
      await h.controller.revokeAmneziaProfile();
      await h.controller.refreshDevices();
      expect(h.controller.hasAmneziaProfile, isFalse);
      expect(h.tunnel.clearedAmnezia, isEmpty);
      h.tunnel.emitState(
        VpnRuntimeState(
          phase: VpnRuntimePhase.connected,
          protocol: awg,
          locationId: _frankfurt.id,
        ),
      );
      await pumpEventQueue();
      final erasedOver = <VpnRuntimePhase>[];
      h.tunnel.hooks['clearAmneziaIdentity'] = () async {
        erasedOver.add(h.tunnel.state.phase);
        if (h.tunnel.state.phase == VpnRuntimePhase.connected) {
          h.tunnel.emitState(
            const VpnRuntimeState(phase: VpnRuntimePhase.idle),
          );
          await pumpEventQueue();
        }
      };
      await h.controller.changeLocationAndConnect(
        h.controller.selectedLocation!,
        reconnect: true,
      );
      expect(erasedOver, [VpnRuntimePhase.idle]);
      expect(h.tunnel.disconnectCalls, 1);
      expect(h.tunnel.amneziaConnections, hasLength(1));
      expect(h.controller.notice, isNull);
    });

    // The request that follows the stop can die with the sockets of the VPN.
    // A profile is attached by the identifier of its device. That the API
    // gives back the device of an AmneziaWG key it already knows is proven
    // nowhere: a creation that may have arrived is not repeated.
    for (final (request, stage) in [
      ('attachAmneziaProfile', 'http'),
      ('createAmneziaDevice', 'connect'),
      ('createAmneziaDevice', 'http'),
    ]) {
      test('$request lost as the tunnel stopped is sent again only without '
          'the risk of a second device ($stage)', () async {
        final creates = request == 'createAmneziaDevice';
        final pauses = <Duration>[];
        final h = await _amneziaHarness(
          profiles: creates ? {awg} : {awg, wg},
          delay: (pause) async => pauses.add(pause),
        );
        if (creates) {
          h.api.profiles.clear();
          h.api.updateDevices();
        } else {
          h.api.revokeAnswerLost = true;
          await h.controller.revokeAmneziaProfile();
          await h.controller.refreshDevices();
        }
        h.tunnel.emitState(
          VpnRuntimeState(
            phase: VpnRuntimePhase.connected,
            protocol: awg,
            locationId: _frankfurt.id,
          ),
        );
        await pumpEventQueue();
        final stopsAtRequest = <int>[];
        h.api.hooks[request] = () async {
          stopsAtRequest.add(h.tunnel.disconnectCalls);
          if (stopsAtRequest.length == 1) {
            throw ApiNetworkException(stage: stage, family: 'ipv4');
          }
        };
        await h.controller.changeLocationAndConnect(
          h.controller.selectedLocation!,
          reconnect: true,
        );
        final again = !creates || stage == 'connect';
        expect(stopsAtRequest, again ? [1, 1] : [1]);
        expect(pauses, again ? [const Duration(milliseconds: 400)] : isEmpty);
        final keys = creates
            ? {for (final call in h.api.createdAmnezia) call.$3}
            : {for (final call in h.api.attachedAmnezia) call.$3};
        expect(keys, hasLength(1));
        expect(h.tunnel.amneziaConnections, hasLength(again ? 1 : 0));
        expect(h.controller.notice, again ? isNull : isNotNull);
      });
    }

    test('a reconnection whose AmneziaWG key was refused follows the saved '
        'choice, as that key can start nothing', () async {
      final h = await _amneziaHarness(profiles: {awg, wg});
      h.api.enrolmentFailure = const ApiException(
        statusCode: 409,
        errorCode: 'device_identity_revoked',
      );
      await h.controller.connect();
      expect(h.controller.amneziaRenewalRequired, isTrue);
      await h.controller.selectProtocol(wg);
      h.tunnel.emitState(
        VpnRuntimeState(
          phase: VpnRuntimePhase.connected,
          protocol: awg,
          locationId: _frankfurt.id,
        ),
      );
      await pumpEventQueue();
      await h.controller.changeLocationAndConnect(
        h.controller.selectedLocation!,
        reconnect: true,
      );
      expect(h.tunnel.disconnectCalls, 1);
      expect(h.tunnel.wireGuardConnections, hasLength(1));
      expect(h.controller.notice, isNull);
    });

    for (final gone in ['profile', 'device']) {
      test('once its $gone is gone, the catalogue selects again', () async {
        final h = await _amneziaHarness(
          profiles: {awg, wg},
          preference: ProtocolPreference.wireGuard,
        );
        final listed = h.api.locationsResult;
        h.api.locationsResult = [_frankfurt02];
        await h.controller.refreshLocations();
        expect(h.controller.selectedLocation?.id, _frankfurt.id);
        if (gone == 'profile') {
          h.api
            ..locationsResult = listed
            ..profiles.remove(awg)
            ..updateDevices()
            ..locationsResult = [_frankfurt02];
          await h.controller.refreshDevices();
          expect(h.controller.currentDevice?.location?.id, _frankfurt.id);
        } else {
          h.controller.currentDeviceId = null;
        }
        await h.controller.refreshLocations();
        expect(h.controller.selectedLocation?.id, _frankfurt02.id);
        expect(h.controller.selectedLocationUnlisted, isFalse);
      });
    }

    testWidgets('the connection page says that the selected server is not '
        'available', (tester) async {
      final h = await _amneziaHarness(
        profiles: {awg, wg},
        preference: ProtocolPreference.wireGuard,
      );
      await tester.pumpWidget(
        MaterialApp(
          theme: FuzeVpnTheme.light(),
          locale: const Locale('fr'),
          localizationsDelegates: AppLocalizationDelegates.all,
          supportedLocales: AppLocalizations.supportedLocales,
          home: Scaffold(
            body: SingleChildScrollView(
              child: ListenableBuilder(
                listenable: h.controller,
                builder: (_, _) => ConnectionLocationSelector(
                  controller: h.controller,
                  onPressed: () {},
                ),
              ),
            ),
          ),
        ),
      );
      expect(find.text('Emplacement indisponible'), findsNothing);
      h.api.locationsResult = [_frankfurt02];
      await h.controller.refreshLocations();
      await tester.pumpAndSettle();
      expect(find.text('Emplacement indisponible'), findsOneWidget);
      expect(
        tester.widget<InkWell>(find.byType(InkWell).first).onTap,
        isNotNull,
      );
    });

    test(
      'Automatic can start on a gateway without profile preparation',
      () async {
        final h = await _amneziaHarness(
          preference: ProtocolPreference.automatic,
        );
        expect(h.controller.amneziaProposable, isTrue);
        await h.controller.connect();
        expect(h.tunnel.wireGuardConnections, hasLength(1));
        expect(h.tunnel.amneziaKeyAccounts, isEmpty);
        expect(h.api.createdAmnezia, isEmpty);
      },
    );

    test('a saved choice on an incompatible node never falls back', () async {
      final h = await _amneziaHarness(compatible: false);
      expect(h.controller.amneziaProposable, isFalse);
      await h.controller.connect();
      expect(h.controller.notice, isNotNull);
      expect(h.preferences.selectedProtocol, 'amneziawg');
      expect(h.tunnel.amneziaKeyAccounts, isEmpty);
      expect(h.tunnel.wireGuardConnections, isEmpty);
      expect(h.tunnel.openVpnConnections, isEmpty);
    });

    test('a build without the engine never enrols a profile', () async {
      final h = await _amneziaHarness(engine: false);
      expect(h.controller.amneziaProposable, isFalse);
      await h.controller.connect();
      expect(h.controller.notice, isNotNull);
      expect(h.preferences.selectedProtocol, 'amneziawg');
      expect(h.tunnel.amneziaKeyAccounts, isEmpty);
      expect(h.api.createdAmnezia, isEmpty);
      expect(h.tunnel.amneziaConnections, isEmpty);
      expect(h.tunnel.wireGuardConnections, isEmpty);
      await h.controller.selectProtocol(wg);
      await h.controller.connect();
      expect(h.tunnel.wireGuardConnections, hasLength(1));
      expect(h.tunnel.amneziaKeyAccounts, isEmpty);
      expect(h.api.attachedAmnezia, isEmpty);
    });

    test('an unreadable engine is asked again before any enrolment', () async {
      final h = await _amneziaHarness(engine: null);
      await h.controller.connect();
      expect(h.controller.notice, isNotNull);
      expect(h.tunnel.amneziaKeyAccounts, isEmpty);
      expect(h.api.createdAmnezia, isEmpty);
      h.tunnel.amneziaEngine = true;
      await h.controller.connect();
      expect(h.api.createdAmnezia, hasLength(1));
      expect(h.tunnel.amneziaConnections, hasLength(1));
      expect(h.controller.notice, isNull);
    });

    test('a node withdrawn at connection time cannot be enrolled', () async {
      final h = await _amneziaHarness();
      expect(h.controller.amneziaProposable, isTrue);
      h.api.locationsResult = [_frankfurt];
      await h.controller.connect();
      expect(h.controller.notice, isNotNull);
      expect(h.api.createdAmnezia, isEmpty);
      expect(h.tunnel.amneziaConnections, isEmpty);
      expect(h.tunnel.wireGuardConnections, isEmpty);
    });

    test('the reminder of an unconfirmed address outlives a connection and '
        'never holds it', () async {
      final h = await _amneziaHarness();
      h.api.profilesByToken['session-a'] = const UserProfile(
        userId: 'user-a',
        email: 'user-a@example.test',
        emailVerified: false,
        hasSessionCapabilities: true,
        canManageAccount: true,
        canUseVpn: true,
      );
      await h.controller.refreshGuestAccount();
      h.controller.mayNeedEmailVerification = true;
      h.preferences
        ..verificationWrites = 0
        ..failVerificationWrite = true;
      await h.controller.connect();
      expect(h.tunnel.amneziaConnections, hasLength(1));
      expect(h.controller.notice, isNull);
      expect(h.controller.mayNeedEmailVerification, isTrue);
      expect(h.preferences.verificationWrites, 0);
    });

    test('explicit selection creates a first dual-stack device', () async {
      final h = await _amneziaHarness(
        preference: ProtocolPreference.automatic,
        dualStack: true,
      );
      await h.controller.selectProtocolPreference(ProtocolPreference.amneziaWg);
      expect(h.preferences.selectedProtocol, 'amneziawg');
      await h.controller.connect();
      expect(h.tunnel.amneziaKeyAccounts, ['user-a']);
      expect(h.tunnel.wireGuardKeyAccounts, isEmpty);
      expect(h.api.createdAmnezia, [
        ('session-a', _frankfurt.id, h.tunnel.amneziaKey, true),
      ]);
      expect(h.api.attachedAmnezia, isEmpty);
      expect(h.api.registerDeviceCalls, isEmpty);
      expect(h.store.deviceIds['user-a'], 'device-current');
      final (account, profile, location) = h.tunnel.amneziaConnections.single;
      expect(account, 'user-a');
      expect(profile.dualStack, isTrue);
      expect(location, _frankfurt.id);
      expect(h.controller.isConnected, isFalse);
      h.tunnel.emitConnected(awg);
      await pumpEventQueue();
      expect(h.controller.isConnected, isTrue);
    });

    for (final guest in [false, true]) {
      test(
        'attaches IPv4 at quota on the same device (guest=$guest)',
        () async {
          final h = await _amneziaHarness(profiles: {wg}, guest: guest);
          expect(h.controller.profile?.isGuest, guest);
          await h.controller.connect();
          expect(h.api.attachedAmnezia, [
            ('session-a', 'device-current', h.tunnel.amneziaKey, false),
          ]);
          expect(h.api.createdAmnezia, isEmpty);
          expect(h.api.registerDeviceCalls, isEmpty);
          expect(h.tunnel.amneziaConnections.single.$2.dualStack, isFalse);
          expect(h.controller.currentDeviceId, 'device-current');
          expect(h.api.revokeDeviceIds, isEmpty);
        },
      );
    }

    test(
      'a removed guest device reuses its key until explicit renewal',
      () async {
        final h = await _amneziaHarness(profiles: {awg}, guest: true);
        final previousKey = h.tunnel.amneziaKey;
        h.api.profiles.clear();
        h.api.updateDevices();
        h.api.enrolmentFailure = const ApiException(
          statusCode: 409,
          errorCode: 'device_identity_revoked',
        );
        await h.controller.connect();
        expect(h.api.createdAmnezia.single.$3, previousKey);
        expect(h.api.attachedAmnezia, isEmpty);
        expect(h.controller.amneziaRenewalRequired, isTrue);
        expect(h.store.deviceIds['user-a'], 'device-current');
        expect(h.tunnel.clearedAmnezia, isEmpty);
        expect(h.tunnel.clearedAccountIds, isEmpty);
        h.api.enrolmentFailure = null;
        await h.controller.confirmAmneziaRenewal();
        expect(h.api.createdAmnezia, hasLength(2));
        expect(h.api.createdAmnezia.last.$3, isNot(previousKey));
        expect(h.api.revokedAmnezia, isEmpty);
        expect(h.api.revokeDeviceIds, isEmpty);
        expect(h.tunnel.amneziaConnections, hasLength(1));
        expect(h.controller.deviceList.devices, hasLength(1));
      },
    );

    // « Se connecter » asks for this renewal: its failure is the reason the
    // status card gives, whatever step it comes from.
    for (final (what, code, prepare)
        in <(String, String, void Function(_AmneziaHarness))>[
          (
            'the list cannot be read',
            'target_unavailable',
            (h) => h.api.hooks['listDevices'] = () async =>
                throw const ApiException(
                  statusCode: 503,
                  errorCode: 'node_unavailable',
                ),
          ),
          (
            'the key cannot be erased',
            'identity_renewal_unexpected',
            (h) => h.tunnel.hooks['clearAmneziaIdentity'] = () async =>
                throw const NativeVpnException('secure_storage_read_failed'),
          ),
          (
            'the new key is refused',
            'server_full',
            (h) => h.api.enrolmentFailure = const ApiException(
              statusCode: 409,
              errorCode: 'server_full',
            ),
          ),
        ]) {
      test('a confirmed renewal says why it did not connect: $what', () async {
        final h = await _amneziaHarness(profiles: {awg});
        h.api.profiles.clear();
        h.api.updateDevices();
        h.api.enrolmentFailure = const ApiException(
          statusCode: 409,
          errorCode: 'device_identity_revoked',
        );
        await h.controller.connect();
        expect(h.controller.amneziaRenewalRequired, isTrue);
        h.api.enrolmentFailure = null;
        prepare(h);
        await h.controller.confirmAmneziaRenewal();
        expect(h.tunnel.amneziaConnections, isEmpty);
        expect(h.controller.notice?.arguments['code'], code);
        expect(h.controller.connectionFailure, same(h.controller.notice));
      });
    }

    test('a failed device listing can never trigger a replacement', () async {
      final h = await _amneziaHarness(profiles: {awg});
      h.api.hooks['listDevices'] = () async {
        throw const ApiException(
          statusCode: 503,
          errorCode: 'node_unavailable',
        );
      };
      await h.controller.connect();
      expect(h.api.createdAmnezia, isEmpty);
      expect(h.api.attachedAmnezia, isEmpty);
      expect(h.tunnel.amneziaKeyAccounts, isEmpty);
      expect(h.store.deviceIds['user-a'], 'device-current');
    });

    for (final cancel in [false, true]) {
      test('202 binds before polling and honors Cancel ($cancel)', () async {
        final release = Completer<void>();
        final waits = <Duration>[];
        final h = await _amneziaHarness(
          delay: (duration) {
            waits.add(duration);
            return release.future;
          },
        );
        h.api.enrolmentResult = _amneziaProfile(
          activating: true,
          retryAfterSeconds: 3,
        );
        final connecting = h.controller.connect();
        await pumpEventQueue();
        expect(waits, [const Duration(seconds: 3)]);
        expect(h.store.deviceIds['user-a'], 'device-current');
        expect(h.api.readAmnezia, isEmpty);
        expect(h.tunnel.amneziaConnections, isEmpty);
        if (cancel) await h.controller.cancelConnectionAttempt();
        release.complete();
        await connecting;
        expect(h.api.createdAmnezia, hasLength(1));
        expect(h.api.readAmnezia, [if (!cancel) binding]);
        expect(h.tunnel.amneziaConnections, hasLength(cancel ? 0 : 1));
        if (!cancel) {
          expect(h.tunnel.amneziaConnections.single.$2.isReady, isTrue);
        }
        expect(h.controller.currentDeviceId, 'device-current');
        expect(h.api.revokedAmnezia, isEmpty);
        expect(h.tunnel.clearedAmnezia, isEmpty);
      });
    }

    for (final (engine, activating) in [
      (awg, true),
      (awg, false),
      (wg, false),
    ]) {
      for (final waits in [false, true]) {
        test('a device created for a cancelled connection is kept, and the '
            'next one uses it (${engine.name}, activating=$activating, '
            'during the answer=$waits)', () async {
          final h = await _amneziaHarness(
            preference: engine == awg
                ? ProtocolPreference.amneziaWg
                : ProtocolPreference.wireGuard,
          );
          h.api.deviceConfiguration = _wireGuardConfigurationFor(
            'device-current',
          );
          final entered = Completer<void>(), release = Completer<void>();
          final request = engine == awg
              ? 'createAmneziaDevice'
              : 'registerDevice';
          h.api.enrolmentResult = _amneziaProfile(activating: activating);
          h.api.hooks[request] = () async {
            entered.complete();
            await release.future;
          };
          final cancelled = h.controller.connect();
          await entered.future;
          await h.controller.cancelConnectionAttempt();
          h.api.hooks.remove(request);
          Future<void>? next;
          if (waits) {
            next = h.controller.connect();
            await pumpEventQueue();
          }
          if (!waits) {
            release.complete();
            await cancelled;
            expect(h.controller.currentDeviceId, 'device-current');
            expect(h.store.deviceIds['user-a'], 'device-current');
            expect(
              h.controller.currentDevice?.profiles.single.protocol,
              engine,
            );
            expect(h.controller.isConnecting, isFalse);
            expect(h.controller.notice, isNull);
            expect(h.tunnel.amneziaConnections, isEmpty);
            expect(h.tunnel.wireGuardConnections, isEmpty);
          }
          h.api.enrolmentResult = null;
          if (engine == wg) {
            h.api
              ..profiles.add(wg)
              ..updateDevices();
          }
          if (waits) {
            release.complete();
            await cancelled;
          } else {
            next = h.controller.connect();
          }
          await next;
          expect(h.controller.currentDeviceId, 'device-current');
          if (engine == awg) {
            expect(h.api.createdAmnezia, hasLength(1));
            expect(h.api.attachedAmnezia, hasLength(1));
            expect(h.tunnel.amneziaConnections, hasLength(1));
          } else {
            expect(h.tunnel.wireGuardConnections, hasLength(1));
          }
        });
      }
    }

    for (final cancelled in [false, true]) {
      test('a device registered in place of a removed one is bound with its '
          'key (cancelled=$cancelled)', () async {
        final store = _AmneziaStore()..deviceIds['user-a'] = 'device-old';
        final h = await _amneziaHarness(sessionStore: store);
        expect(h.controller.currentDeviceId, 'device-old');
        final entered = Completer<void>(), release = Completer<void>();
        h.api.hooks['createAmneziaDevice'] = () async {
          entered.complete();
          await release.future;
        };
        final connecting = h.controller.connect();
        await entered.future;
        if (cancelled) await h.controller.cancelConnectionAttempt();
        release.complete();
        await connecting;
        expect(store.registeredWith, [
          ('user-a', 'device-current', h.tunnel.amneziaKey),
        ]);
        expect(h.controller.currentDeviceId, 'device-current');
        expect(h.tunnel.amneziaConnections, hasLength(cancelled ? 0 : 1));
      });
    }

    test('a device created for a session that ended is never bound', () async {
      final h = await _amneziaHarness();
      final entered = Completer<void>(), release = Completer<void>();
      h.api.hooks['createAmneziaDevice'] = () async {
        entered.complete();
        await release.future;
      };
      final connecting = h.controller.connect();
      await entered.future;
      await h.controller.signOut();
      release.complete();
      await connecting;
      expect(h.controller.currentDeviceId, isNull);
      expect(h.store.deviceIds['user-a'], isNull);
      expect(h.controller.deviceList.devices, isEmpty);
    });

    test(
      'activation timeout keeps the slot and the next tap reuses it',
      () async {
        final waits = <Duration>[];
        final h = await _amneziaHarness(
          delay: (duration) async {
            waits.add(duration);
            if (waits.length > 100) {
              throw StateError('Unbounded activation wait');
            }
          },
        );
        final pending = _amneziaProfile(activating: true);
        h.api.enrolmentResult = pending;
        h.api.readResult = pending;
        await h.controller.connect();
        expect(waits, isNotEmpty);
        expect(waits, everyElement(const Duration(seconds: 2)));
        expect(h.api.readAmnezia, hasLength(waits.length));
        expect(h.controller.notice?.messageKey, 'connection.amneziaActivating');
        expect(h.controller.hasAmneziaProfile, isTrue);
        expect(h.tunnel.amneziaConnections, isEmpty);
        h.api.enrolmentResult = null;
        await h.controller.connect();
        expect(h.api.createdAmnezia, hasLength(1));
        expect(h.api.attachedAmnezia, [
          (
            'session-a',
            'device-current',
            h.api.createdAmnezia.single.$3,
            false,
          ),
        ]);
        expect(h.tunnel.amneziaConnections, hasLength(1));
      },
    );

    test('a ready GET arriving after sign-out cannot start a tunnel', () async {
      final h = await _amneziaHarness(profiles: {awg}, delay: (_) async {});
      final release = Completer<void>();
      h.api.enrolmentResult = _amneziaProfile(activating: true);
      h.api.hooks['getAmneziaProfile'] = () => release.future;
      final connecting = h.controller.connect();
      await pumpEventQueue();
      expect(h.api.readAmnezia, [binding]);
      await h.controller.signOut();
      release.complete();
      await connecting;
      expect(h.controller.currentDeviceId, isNull);
      expect(h.tunnel.amneziaConnections, isEmpty);
    });

    test('a mismatched device on GET is never sent to Android', () async {
      final h = await _amneziaHarness(profiles: {awg}, delay: (_) async {});
      h.api.enrolmentResult = _amneziaProfile(activating: true);
      h.api.readResult = _amneziaProfile(deviceId: 'other-device');
      await h.controller.connect();
      expect(h.api.readAmnezia, [binding]);
      expect(h.tunnel.amneziaConnections, isEmpty);
      expect(h.store.deviceIds['user-a'], 'device-current');
      expect(h.controller.notice, isNotNull);
    });

    test(
      'an expired session cannot start a tunnel or change the device',
      () async {
        final h = await _amneziaHarness(profiles: {wg});
        h.api.enrolmentFailure = const ApiException(
          statusCode: 401,
          errorCode: 'unauthorized',
        );
        await h.controller.connect();
        expect(h.controller.isSignedIn, isFalse);
        expect(h.store.storedSession, isNull);
        expect(h.tunnel.amneziaConnections, isEmpty);
        expect(h.api.revokedAmnezia, isEmpty);
        expect(h.api.revokeDeviceIds, isEmpty);
      },
    );

    for (final dualStack in [true, false]) {
      test(
        'IPv6 lock requires a dual-stack GET (dualStack=$dualStack)',
        () async {
          final h = await _amneziaHarness(profiles: {awg});
          h.api.enrolmentFailure = const ApiException(
            statusCode: 409,
            errorCode: 'amneziawg_ipv6_profile_locked',
          );
          h.api.readResult = _amneziaProfile(dualStack: dualStack);
          await h.controller.connect();
          expect(h.api.readAmnezia, [binding]);
          if (dualStack) {
            expect(h.tunnel.amneziaConnections.single.$2.dualStack, isTrue);
          } else {
            expect(h.tunnel.amneziaConnections, isEmpty);
            expect(h.controller.notice, isNotNull);
          }
          expect(h.tunnel.wireGuardConnections, isEmpty);
        },
      );
    }

    for (final (status, code) in [
      (429, 'rate_limited'),
      (503, 'node_unavailable'),
    ]) {
      test(
        '$status Retry-After blocks an early tap and keeps the key',
        () async {
          final h = await _amneziaHarness(profiles: {wg});
          h.api.enrolmentFailure = ApiException(
            statusCode: status,
            errorCode: code,
            retryAfterSeconds: 60,
          );
          await h.controller.connect();
          h.api.enrolmentFailure = null;
          await h.controller.connect();
          expect(h.api.attachedAmnezia, hasLength(1));
          expect(h.tunnel.amneziaConnections, isEmpty);
          expect(h.tunnel.wireGuardConnections, isEmpty);
          expect(h.tunnel.clearedAmnezia, isEmpty);
          expect(h.tunnel.clearedAccountIds, isEmpty);
          expect(h.store.deviceIds['user-a'], 'device-current');
        },
      );
    }

    // The delay of a 429 holds the account: every location waits for it. That
    // of a 503 only says that one server is unavailable.
    for (final (status, code, asked) in [
      (429, 'rate_limited', false),
      (503, 'node_unavailable', true),
      (503, 'capacity_unavailable', true),
    ]) {
      for (final running in [false, true]) {
        test('$status $code with a delay at one location '
            '${asked ? 'leaves another one free' : 'holds the others'} '
            '(tunnel running: $running)', () async {
          final h = await _deviceHarness(
            preference: ProtocolPreference.amneziaWg,
            profiles: const {wg},
            prepare: (server, _) => server.enrolmentFailure = ApiException(
              statusCode: status,
              errorCode: code,
              retryAfterSeconds: 600,
            ),
          );
          await h.controller.connect();
          await pumpEventQueue();
          expect(h.controller.isConnected, isFalse);
          expect(h.controller.notice?.arguments['seconds'], greaterThan(590));
          final attached = h.server.attachedAmnezia.length;
          h.server.enrolmentFailure = null;
          if (running) {
            h.controller.tunnelState = h.tunnel.state = const VpnRuntimeState(
              phase: VpnRuntimePhase.connected,
              protocol: wg,
              locationId: 'frankfurt-01',
            );
          }
          final other = h.server.locationsResult.last;
          await h.controller.changeLocationAndConnect(other);
          await pumpEventQueue();
          expect(
            h.controller.locations.map((item) => item.id),
            contains(other.id),
          );
          if (!asked) {
            expect(h.server.attachedAmnezia, hasLength(attached));
            expect(h.server.startMigrationCalls, isEmpty);
            expect(h.controller.isConnected, running);
            expect(h.controller.notice?.messageKey, 'notice.retryAfter');
            return;
          }
          expect(h.server.at.id, other.id);
          expect(h.controller.isConnected, isTrue);
          expect(h.controller.tunnelState.protocol, awg);
          expect(h.controller.tunnelState.locationId, other.id);
          // The first one still waits, and is not asked meanwhile.
          await h.controller.disconnect();
          await h.controller.changeLocationAndConnect(
            h.server.locationsResult.first,
          );
          await pumpEventQueue();
          expect(h.server.at.id, other.id);
          expect(h.controller.notice?.messageKey, 'notice.retryAfter');
        });
      }
    }

    test(
      'a revoked key needs confirmation before retrying attachment',
      () async {
        final h = await _amneziaHarness(profiles: {wg});
        final oldKey = h.tunnel.amneziaKey;
        h.api.enrolmentFailure = const ApiException(
          statusCode: 409,
          errorCode: 'device_identity_revoked',
        );
        await h.controller.connect();
        expect(h.controller.amneziaRenewalRequired, isTrue);
        h.api.enrolmentFailure = null;
        await h.controller.connect();
        expect(h.controller.amneziaRenewalRequired, isTrue);
        expect(h.api.attachedAmnezia, hasLength(1));
        expect(h.tunnel.amneziaKeyAccounts, hasLength(1));
        expect(h.tunnel.clearedAmnezia, isEmpty);
        expect(h.tunnel.amneziaConnections, isEmpty);
        await h.controller.confirmAmneziaRenewal();
        expect(h.controller.amneziaRenewalRequired, isFalse);
        expect(h.tunnel.clearedAmnezia, [('user-a', 'device-current')]);
        expect(h.tunnel.clearedAccountIds, isEmpty);
        expect(h.tunnel.amneziaKey, isNot(oldKey));
        expect(h.api.attachedAmnezia.last.$3, h.tunnel.amneziaKey);
        expect(h.tunnel.amneziaConnections, hasLength(1));
        expect(h.api.revokedAmnezia, isEmpty);
        expect(h.api.revokeDeviceIds, isEmpty);
      },
    );

    test(
      'a refused slot uses the account quota, not a local default',
      () async {
        final h = await _amneziaHarness();
        h.api.profiles.add(wg);
        h.api.updateDevices();
        h.api.enrolmentFailure = const ApiException(
          statusCode: 409,
          errorCode: 'device_limit',
        );
        await h.controller.connect();
        expect(h.controller.notice?.titleKey, 'devices.used');
        expect(h.controller.notice?.arguments['count'], 1);
        expect(h.controller.notice?.arguments['limit'], 1);
        expect(h.tunnel.clearedAmnezia, isEmpty);
      },
    );

    test('server reference stays separate from the diagnostic code', () async {
      final h = await _amneziaHarness();
      h.api.enrolmentFailure = const ApiException(
        statusCode: 500,
        errorCode: 'server_error',
        requestId: 'req-test-01',
      );
      await h.controller.connect();
      expect(h.controller.notice?.requestId, 'req-test-01');
      expect(
        h.controller.notice?.diagnosticCode,
        isNot(contains('req-test-01')),
      );
      expect(h.tunnel.amneziaConnections, isEmpty);
    });

    test('a 429 that arrives after Cancel still delays the next '
        'enrolment', () async {
      final h = await _amneziaHarness();
      final answer = Completer<void>();
      h.api.hooks['createAmneziaDevice'] = () => answer.future;
      h.api.enrolmentFailure = const ApiException(
        statusCode: 429,
        errorCode: 'rate_limited',
        retryAfterSeconds: 1200,
      );
      final cancelled = h.controller.connect();
      await pumpEventQueue();
      expect(h.api.createdAmnezia, hasLength(1));
      await h.controller.cancelConnectionAttempt();
      answer.complete();
      await cancelled;
      expect(h.controller.notice, isNull);

      await h.controller.connect();
      expect(h.api.createdAmnezia, hasLength(1));
      expect(h.controller.notice?.messageKey, 'notice.retryAfter');
      expect(
        h.controller.notice?.arguments['seconds'],
        inInclusiveRange(1190, 1200),
      );
      expect(h.tunnel.amneziaConnections, isEmpty);
    });

    test('WireGuard attaches to an AmneziaWG-only device at quota', () async {
      final h = await _amneziaHarness(profiles: {awg}, dualStack: true);
      expect(h.controller.amneziaOnlyProfile, isTrue);
      await h.controller.selectProtocol(wg);
      await h.controller.connect();
      expect(h.api.registerDeviceCalls, isEmpty);
      expect(h.api.attachedWireGuard, [
        ('session-a', 'device-current', h.tunnel.wireGuardPublicKey, false),
      ]);
      expect(
        h.tunnel.wireGuardConnections.single.configuration.deviceId,
        'device-current',
      );
      expect(h.api.revokedAmnezia, isEmpty);
      expect(h.tunnel.clearedAccountIds, isEmpty);
    });

    const revokedWireGuard = ApiException(
      statusCode: 409,
      errorCode: 'device_identity_revoked',
    );

    for (final secondRefusal in [false, true]) {
      test(
        'renews only the rejected WG attachment once (refused twice=$secondRefusal)',
        () async {
          final h = await _amneziaHarness(
            profiles: {awg},
            preference: ProtocolPreference.wireGuard,
            guest: true,
            dualStack: true,
          );
          final original = h.tunnel.wireGuardPublicKey;
          final preserved = h.tunnel.amneziaKey;
          h.api.attachWireGuardFailures.addAll([
            revokedWireGuard,
            if (secondRefusal) revokedWireGuard,
          ]);
          await h.controller.connect();
          expect(h.tunnel.renewedWireGuard, [
            ('user-a', 'device-current', original),
          ]);
          expect(h.api.attachedWireGuard, [
            ('session-a', 'device-current', original, false),
            ('session-a', 'device-current', h.tunnel.wireGuardPublicKey, false),
          ]);
          expect(h.tunnel.wireGuardPublicKey, isNot(original));
          expect(
            h.tunnel.wireGuardConnections,
            hasLength(secondRefusal ? 0 : 1),
          );
          expect(h.api.registerDeviceCalls, isEmpty);
          expect(h.api.revokeDeviceIds, isEmpty);
          expect(h.api.revokedAmnezia, isEmpty);
          expect(h.tunnel.clearedAmnezia, isEmpty);
          expect(h.tunnel.clearedAccountIds, isEmpty);
          expect(h.tunnel.amneziaKey, preserved);
          expect(h.controller.amneziaOnlyProfile, secondRefusal);
          expect(h.controller.currentDeviceId, 'device-current');
          expect(h.store.deviceIds['user-a'], 'device-current');
        },
      );
    }

    test(
      'a WireGuard attachment conflict cannot trigger key replacement',
      () async {
        final h = await _amneziaHarness(
          profiles: {awg},
          preference: ProtocolPreference.wireGuard,
        );
        h.api.attachWireGuardFailures.add(
          const ApiException(
            statusCode: 409,
            errorCode: 'wireguard_profile_exists',
          ),
        );
        await h.controller.connect();
        expect(h.tunnel.renewedWireGuard, isEmpty);
        expect(h.api.attachedWireGuard, hasLength(1));
        expect(h.tunnel.clearedAccountIds, isEmpty);
        expect(h.controller.amneziaOnlyProfile, isTrue);
      },
    );

    // Native code replaces no key while a tunnel runs: the one a
    // reconnection keeps until the end is stopped before this too.
    for (final (running, choice) in [
      (wg, ProtocolPreference.wireGuard),
      (VpnProtocol.openVpn, ProtocolPreference.openVpn),
    ]) {
      test('a ${running.name} reconnection stops its tunnel before the '
          'rejected WG key is renewed', () async {
        final h = await _amneziaHarness(
          profiles: {awg, VpnProtocol.openVpn},
          preference: choice,
        );
        h.tunnel.emitState(
          VpnRuntimeState(
            phase: VpnRuntimePhase.connected,
            protocol: running,
            locationId: _frankfurt.id,
          ),
        );
        await pumpEventQueue();
        final renewedOver = <VpnRuntimePhase>[];
        h.tunnel.hooks['renewRevokedWireGuardKey'] = () async {
          renewedOver.add(h.tunnel.state.phase);
          if (h.tunnel.state.phase != VpnRuntimePhase.idle) {
            throw const NativeVpnException('wireguard_identity_in_use');
          }
        };
        h.api.attachWireGuardFailures.add(revokedWireGuard);
        await h.controller.changeLocationAndConnect(
          h.controller.selectedLocation!,
          reconnect: true,
        );
        expect(renewedOver, [VpnRuntimePhase.idle]);
        expect(h.api.attachedWireGuard, hasLength(2));
        expect(h.tunnel.disconnectCalls, 1);
        expect(
          h.tunnel.wireGuardConnections.length +
              h.tunnel.openVpnConnections.length,
          1,
        );
        expect(h.controller.notice, isNull);
      });
    }

    for (final beforeRenewal in [false, true]) {
      test(
        'a cancelled WG attachment never retries (before renewal=$beforeRenewal)',
        () async {
          final h = await _amneziaHarness(
            profiles: {awg},
            preference: ProtocolPreference.wireGuard,
          );
          final entered = Completer<void>();
          final release = Completer<void>();
          Future<void> wait() {
            entered.complete();
            return release.future;
          }

          if (beforeRenewal) {
            h.api.hooks['attachWireGuardProfile'] = wait;
          } else {
            h.tunnel.hooks['renewRevokedWireGuardKey'] = wait;
          }
          h.api.attachWireGuardFailures.add(revokedWireGuard);
          final connecting = h.controller.connect();
          await entered.future;
          if (beforeRenewal) {
            await h.controller.cancelConnectionAttempt();
          } else {
            await h.controller.signOut();
          }
          release.complete();
          await connecting;
          expect(h.tunnel.renewedWireGuard, hasLength(beforeRenewal ? 0 : 1));
          expect(h.api.attachedWireGuard, hasLength(1));
          expect(h.api.registerDeviceCalls, isEmpty);
          expect(h.tunnel.wireGuardConnections, isEmpty);
          expect(h.api.revokedAmnezia, isEmpty);
          expect(h.api.revokeDeviceIds, isEmpty);
        },
      );
    }

    test('a location change releases AmneziaWG itself and keeps the other '
        'profiles', () async {
      final h = await _amneziaHarness(
        profiles: {awg, wg, VpnProtocol.openVpn},
        preference: ProtocolPreference.wireGuard,
      );
      expect(h.controller.canChangeLocation, isTrue);
      await h.controller.changeLocationAndConnect(_frankfurt02);
      expect(h.api.revokedAmnezia, [binding]);
      expect(h.tunnel.clearedAmnezia, [('user-a', 'device-current')]);
      expect(h.api.revokeOpenVpnProfileIds, isEmpty);
      expect(h.api.revokeDeviceIds, isEmpty);
      expect(h.tunnel.clearedAccountIds, isEmpty);
      expect(h.controller.hasAmneziaProfile, isFalse);
      expect(h.controller.notice, isNull);
      expect(h.controller.selectedLocation?.id, _frankfurt02.id);
      expect(h.tunnel.wireGuardConnections, hasLength(1));
      // The quick tile is told of this work, and of its end (A7).
      expect(h.tunnel.appRequests, [true, false]);
    });

    // VM campaign of 14/12, D3: Android destroys the sockets of the VPN's
    // network as the tunnel stops, and the release that follows died with
    // them, which left the user disconnected.
    test('a release the network dropped as the tunnel stopped is sent '
        'again', () async {
      final pauses = <Duration>[];
      final h = await _amneziaHarness(
        profiles: {awg, wg, VpnProtocol.openVpn},
        preference: ProtocolPreference.wireGuard,
        delay: (pause) async => pauses.add(pause),
      );
      h.api.revokeNetworkFailures.add(
        const ApiNetworkException(stage: 'http', family: 'ipv4'),
      );
      await h.controller.changeLocationAndConnect(_frankfurt02);
      expect(h.api.revokedAmnezia, [binding, binding]);
      expect(pauses.first, const Duration(milliseconds: 400));
      expect(h.controller.notice, isNull);
      expect(h.controller.hasAmneziaProfile, isFalse);
      expect(h.tunnel.clearedAmnezia, [('user-a', 'device-current')]);
      expect(h.controller.selectedLocation?.id, _frankfurt02.id);
      expect(h.tunnel.wireGuardConnections, hasLength(1));
    });

    test('the catalogue read lost as the tunnel stopped is read again: an '
        'AmneziaWG change of location goes on', () async {
      final pauses = <Duration>[];
      final h = await _amneziaHarness(
        profiles: {awg, wg, VpnProtocol.openVpn},
        delay: (pause) async => pauses.add(pause),
      );
      final second = Location.fromJson({
        'id': _frankfurt02.id,
        'city': _frankfurt02.city,
        'country_code': _frankfurt02.countryCode,
        'display_name': _frankfurt02.displayName,
        'supported_protocols': ['wireguard', 'openvpn', 'amneziawg'],
        'supported_ip_families': ['ipv4'],
        'protocol_capabilities': {
          'amneziawg': {
            'protocol_versions': ['3.1'],
            'supported_ip_families': ['ipv4'],
          },
        },
      });
      h.api.locationsResult = [h.api.locationsResult.first, second];
      await h.controller.refreshLocations();
      await h.controller.connect();
      h.tunnel.emitConnected(awg);
      await pumpEventQueue();
      expect(h.controller.isConnected, isTrue);
      var reads = 0;
      h.api.hooks['locations'] = () async {
        if (reads++ == 0) {
          throw const ApiNetworkException(stage: 'http', family: 'ipv4');
        }
      };
      // The tile is told of the change before its tunnel stops (A7).
      h.tunnel.appRequests.clear();
      List<bool>? toldAtStop;
      h.tunnel.hooks['disconnect'] = () async {
        toldAtStop ??= List.of(h.tunnel.appRequests);
      };
      await h.controller.changeLocationAndConnect(second);
      expect(toldAtStop, [true]);
      expect(h.tunnel.appRequests, [true, false]);
      expect(reads, greaterThan(1));
      expect(pauses.first, const Duration(milliseconds: 400));
      expect(h.controller.notice?.messageKey, isNot(contains('network')));
      expect(h.api.revokedAmnezia, [binding]);
      expect(h.controller.selectedLocation?.id, second.id);
    });

    test('with no tunnel just stopped, a catalogue the network refuses is '
        'read once', () async {
      final pauses = <Duration>[];
      final h = await _amneziaHarness(
        profiles: {awg, wg},
        delay: (pause) async => pauses.add(pause),
      );
      var reads = 0;
      h.api.hooks['locations'] = () async {
        reads++;
        throw const ApiNetworkException(stage: 'connect', family: 'ipv4');
      };
      await h.controller.connect();
      expect(reads, 1);
      expect(pauses, isEmpty);
      expect(h.controller.isConnected, isFalse);
    });

    test('a release whose answer was lost finds the profile gone and the '
        'move goes on', () async {
      final h = await _amneziaHarness(
        profiles: {awg, wg, VpnProtocol.openVpn},
        preference: ProtocolPreference.wireGuard,
        delay: (_) async {},
      );
      h.api.revokeAnswerLost = true;
      await h.controller.changeLocationAndConnect(_frankfurt02);
      expect(h.api.revokedAmnezia, [binding, binding]);
      expect(h.controller.notice, isNull);
      expect(h.controller.hasAmneziaProfile, isFalse);
      expect(h.tunnel.clearedAmnezia, [('user-a', 'device-current')]);
      expect(h.tunnel.wireGuardConnections, hasLength(1));
    });

    test('a release the network keeps dropping is given up after three '
        'sends, and one that timed out is not sent again', () async {
      final h = await _amneziaHarness(
        profiles: {awg, wg},
        preference: ProtocolPreference.wireGuard,
        delay: (_) async {},
      );
      h.api.revokeNetworkFailures.addAll(const [
        ApiNetworkException(stage: 'http', family: 'ipv4'),
        ApiNetworkException(stage: 'connect', family: 'ipv4'),
        ApiNetworkException(),
      ]);
      await h.controller.changeLocationAndConnect(_frankfurt02);
      expect(h.api.revokedAmnezia, [binding, binding, binding]);
      expect(h.controller.notice, isNotNull);
      expect(h.controller.hasAmneziaProfile, isTrue);
      expect(h.tunnel.clearedAmnezia, isEmpty);
      expect(h.tunnel.wireGuardConnections, isEmpty);
      expect(h.tunnel.appRequests.last, isFalse);

      h.api.revokedAmnezia.clear();
      h.api.revokeNetworkFailures.add(
        const ApiNetworkException(code: 'network_timeout'),
      );
      await h.controller.changeLocationAndConnect(_frankfurt02);
      expect(h.api.revokedAmnezia, [binding]);
      expect(h.controller.hasAmneziaProfile, isTrue);
    });

    test('a profile attached after the choice of a location is released at '
        'the connection', () async {
      final h = await _amneziaHarness(
        profiles: {wg, VpnProtocol.openVpn},
        preference: ProtocolPreference.wireGuard,
      );
      await h.controller.selectLocation(_frankfurt02);
      expect(h.controller.selectedLocation?.id, _frankfurt02.id);
      h.api.profiles.add(awg);
      h.api.updateDevices();
      await h.controller.connect();
      expect(h.controller.notice, isNull);
      expect(h.api.revokedAmnezia, [binding]);
      expect(h.api.revokeOpenVpnProfileIds, isEmpty);
      expect(h.api.revokeDeviceIds, isEmpty);
      expect(h.controller.selectedLocation?.id, _frankfurt02.id);
      expect(h.preferences.selectedLocation, _frankfurt02.id);
      expect(h.tunnel.wireGuardConnections, hasLength(1));
    });

    test('a device whose only profile is AmneziaWG is registered again at '
        'the new location', () async {
      final h = await _amneziaHarness(
        profiles: {awg},
        preference: ProtocolPreference.wireGuard,
      );
      await h.controller.changeLocationAndConnect(_frankfurt02);
      expect(h.api.revokedAmnezia, [binding]);
      // The API removes the device with its last profile: no DELETE of the
      // device, and the local identity that named it is replaced.
      expect(h.api.revokeDeviceIds, isEmpty);
      expect(h.tunnel.clearedAccountIds, ['user-a']);
      expect(h.controller.notice, isNull);
      expect(h.api.registerDeviceCalls, hasLength(1));
      expect(h.tunnel.wireGuardConnections, hasLength(1));
      expect(h.controller.selectedLocation?.id, _frankfurt02.id);
    });

    // The API lets such a session register one device, once: removed with its
    // last profile, that device would be lost to it.
    group('a session limited to a device whose only profile is AmneziaWG', () {
      const claimedElsewhere = UserProfile(
        userId: 'user-a',
        profileRedacted: true,
        canManageAccount: false,
      );
      Future<_AmneziaHarness> opened({required bool guest}) async {
        final h = await _amneziaHarness(
          profiles: {awg},
          guest: true,
          preference: ProtocolPreference.wireGuard,
        );
        if (!guest) {
          h.api.profilesByToken['session-a'] = claimedElsewhere;
          await h.controller.refreshGuestAccount();
        }
        expect(h.controller.profile?.isGuest, guest);
        expect(h.controller.profile?.canManageAccount, isFalse);
        return h;
      }

      for (final guest in [true, false]) {
        test('keeps it through a change of location (guest: $guest)', () async {
          final h = await opened(guest: guest);
          h.api.hooks['attachWireGuardProfile'] = () async =>
              expect(h.api.revokedAmnezia, isEmpty);
          // The API moves the device of the key it already knows.
          h.api.deviceConfiguration = _wireGuardConfigurationFor(
            'device-current',
          );
          await h.controller.changeLocationAndConnect(_frankfurt02);
          expect(h.api.attachedWireGuard, hasLength(1));
          expect(h.api.attachedWireGuard.single.$2, 'device-current');
          expect(
            h.api.registerDeviceCalls.single.publicKey,
            h.api.attachedWireGuard.single.$3,
          );
          expect(h.api.revokedAmnezia, [binding]);
          expect(h.api.profiles, {wg});
          expect(h.api.revokeDeviceIds, isEmpty);
          expect(h.tunnel.clearedAccountIds, isEmpty);
          expect(h.controller.currentDeviceId, 'device-current');
          expect(h.tunnel.wireGuardConnections, hasLength(1));
          expect(h.controller.selectedLocation?.id, _frankfurt02.id);
          expect(h.controller.notice, isNull);
        });

        test('stays where it is without another profile (guest: $guest)', () async {
          final h = await opened(guest: guest);
          h.api.attachWireGuardFailures.add(
            const ApiException(
              statusCode: 409,
              errorCode: 'wireguard_profile_exists',
            ),
          );
          await h.controller.changeLocationAndConnect(_frankfurt02);
          expect(h.api.revokedAmnezia, isEmpty);
          expect(h.tunnel.clearedAccountIds, isEmpty);
          expect(h.controller.hasAmneziaProfile, isTrue);
          expect(h.controller.currentDeviceId, 'device-current');
          expect(h.controller.notice?.titleKey, 'devices.title');
          expect(h.controller.notice?.messageKey, 'guest.deviceBlocked');
          expect(h.controller.noticeNeedsAccount, isTrue);
          // Its device is still there.
          expect(h.controller.deviceNeedsAccount, isFalse);
        });
      }

      // The API attaches that profile where the device still is: what it
      // refuses there says nothing of the location chosen.
      for (final (guest, status, code) in [
        (true, 503, 'capacity_unavailable'),
        (false, 503, 'capacity_unavailable'),
        (true, 409, 'server_full'),
        (true, 503, 'node_unavailable'),
      ]) {
        test('blames the server it cannot leave, not the one chosen '
            '($code, guest: $guest)', () async {
          final h = await opened(guest: guest);
          final offered = [for (final item in h.controller.locations) item.id];
          expect(offered, contains(_frankfurt02.id));
          for (var tries = 0; tries < 2; tries++) {
            h.api.attachWireGuardFailures.add(
              ApiException(statusCode: status, errorCode: code),
            );
            await h.controller.changeLocationAndConnect(_frankfurt02);
            await pumpEventQueue();
          }
          expect([for (final item in h.controller.locations) item.id], offered);
          expect(h.controller.isConnecting, isFalse);
          expect(h.api.registerDeviceCalls, isEmpty);
          expect(h.api.revokedAmnezia, isEmpty);
          expect(h.controller.hasAmneziaProfile, isTrue);
          final notice = h.controller.notice!;
          expect(notice.titleKey, 'notice.controller.title');
          expect(notice.arguments['code'], 'location_migration_blocked');
          expect(notice.messageKey, 'guest.deviceHeld');
          expect(notice.diagnosticCode, contains(code));
          expect(h.controller.noticeNeedsAccount, isTrue);
          expect(h.controller.deviceNeedsAccount, isFalse);
          // That server answers again: the move goes through.
          h.api.deviceConfiguration = _wireGuardConfigurationFor(
            'device-current',
          );
          await h.controller.changeLocationAndConnect(_frankfurt02);
          expect(h.tunnel.wireGuardConnections, hasLength(1));
          expect(h.controller.notice, isNull);
        });
      }

      test('stays where it is when the service fails', () async {
        final h = await opened(guest: true);
        h.api.attachWireGuardFailures.add(
          const ApiException(statusCode: 500, errorCode: 'server_error'),
        );
        await h.controller.changeLocationAndConnect(_frankfurt02);
        expect(h.api.revokedAmnezia, isEmpty);
        expect(h.controller.hasAmneziaProfile, isTrue);
        expect(h.controller.notice?.titleKey, 'notice.api.title');
        expect(h.controller.noticeNeedsAccount, isFalse);
      });

      test('its own refusal still withdraws the location chosen', () async {
        final h = await opened(guest: true);
        h.api.registerDeviceFailures.add(
          const ApiException(statusCode: 409, errorCode: 'server_full'),
        );
        await h.controller.changeLocationAndConnect(_frankfurt02);
        await pumpEventQueue();
        expect(h.api.registerDeviceCalls, hasLength(1));
        expect([
          for (final item in h.controller.locations) item.id,
        ], isNot(contains(_frankfurt02.id)));
        expect(h.controller.notice?.arguments['code'], 'server_full');
        expect(h.controller.currentDeviceId, 'device-current');
      });

      test('is told to use an account once the API refuses another key', () async {
        final h = await _amneziaHarness(profiles: {awg}, guest: true);
        h.api.profilesByToken['session-a'] = claimedElsewhere;
        await h.controller.refreshGuestAccount();
        h.api.profiles.clear();
        h.api.updateDevices();
        h.api.enrolmentFailure = const ApiException(
          statusCode: 409,
          errorCode: 'account_login_required',
        );
        await h.controller.connect();
        // Its former key, then a fresh one.
        expect(h.api.createdAmnezia, hasLength(2));
        expect(h.tunnel.clearedAccountIds, ['user-a']);
        expect(h.tunnel.amneziaConnections, isEmpty);
        expect(h.controller.notice?.titleKey, 'notice.controller.title');
        expect(h.controller.notice?.messageKey, 'guest.deviceBlocked');
        expect(h.controller.deviceNeedsAccount, isTrue);
      });
    });

    test(
      'a release the API refuses moves nothing and keeps the profile',
      () async {
        final h = await _amneziaHarness(
          profiles: {awg, wg},
          preference: ProtocolPreference.wireGuard,
        );
        h.api.revokeFailure = const ApiException(
          statusCode: 503,
          errorCode: 'node_unavailable',
        );
        await h.controller.changeLocationAndConnect(_frankfurt02);
        expect(h.api.revokedAmnezia, [binding]);
        expect(h.controller.notice, isNotNull);
        expect(h.controller.hasAmneziaProfile, isTrue);
        expect(h.tunnel.clearedAmnezia, isEmpty);
        expect(h.tunnel.clearedAccountIds, isEmpty);
        expect(h.api.registerDeviceCalls, isEmpty);
        expect(h.api.startMigrationCalls, isEmpty);
        expect(h.tunnel.wireGuardConnections, isEmpty);
      },
    );

    test('an attachment racing the move never costs OpenVPN, and the next '
        'attempt releases it', () async {
      final h = await _amneziaHarness(
        profiles: {wg, VpnProtocol.openVpn},
        preference: ProtocolPreference.wireGuard,
      );
      await h.controller.selectLocation(_frankfurt02);
      h.api.hooks['registerDevice'] = () async {
        h.api.hooks.remove('registerDevice');
        h.api.profiles.add(awg);
        h.api.updateDevices();
        throw const ApiException(
          statusCode: 409,
          errorCode: 'device_location_locked',
        );
      };
      await h.controller.connect();
      expect(h.controller.notice, isNotNull);
      expect(h.api.revokeOpenVpnProfileIds, isEmpty);
      expect(h.api.revokedAmnezia, isEmpty);
      expect(h.api.revokeDeviceIds, isEmpty);
      expect(h.tunnel.wireGuardConnections, isEmpty);
      await h.controller.connect();
      expect(h.api.revokedAmnezia, [binding]);
      expect(h.api.revokeOpenVpnProfileIds, isEmpty);
      expect(h.api.revokeDeviceIds, isEmpty);
      expect(h.tunnel.wireGuardConnections, hasLength(1));
    });

    test('with both keys revoked, WireGuard renews its own alone and '
        'connects', () async {
      const revoked = ApiException(
        statusCode: 409,
        errorCode: 'device_identity_revoked',
      );
      final h = await _amneziaHarness(profiles: {awg, wg});
      h.api.profiles.clear();
      h.api.updateDevices();
      h.api.enrolmentFailure = revoked;
      await h.controller.connect();
      expect(h.controller.amneziaRenewalRequired, isTrue);
      await h.controller.selectProtocol(wg);
      h.api.deviceConfiguration = _wireGuardConfigurationFor('device-new');
      final refused = h.tunnel.wireGuardPublicKey;
      h.api.registerDeviceFailures.add(revoked);
      await h.controller.connect();
      expect(h.tunnel.renewedWireGuard, [
        ('user-a', 'device-current', refused),
      ]);
      expect(
        [for (final call in h.api.registerDeviceCalls) call.publicKey],
        [refused, h.tunnel.wireGuardPublicKey],
      );
      expect(h.tunnel.wireGuardConnections, hasLength(1));
      expect(h.controller.currentDeviceId, 'device-new');
      expect(h.controller.notice, isNull);
      // Nothing was replaced for the AmneziaWG key without a confirmation;
      // Android erases it with the device it belonged to.
      expect(h.tunnel.clearedAccountIds, isEmpty);
      expect(h.tunnel.clearedAmnezia, isEmpty);
      await h.controller.selectProtocol(awg);
      expect(h.controller.amneziaRenewalRequired, isFalse);
    });

    test(
      'a WireGuard key refused twice is reported, not renewed forever',
      () async {
        const revoked = ApiException(
          statusCode: 409,
          errorCode: 'device_identity_revoked',
        );
        final h = await _amneziaHarness(profiles: {awg, wg});
        h.api.profiles.clear();
        h.api.updateDevices();
        h.api.enrolmentFailure = revoked;
        await h.controller.connect();
        await h.controller.selectProtocol(wg);
        h.api.registerDeviceFailure = revoked;
        await h.controller.connect();
        expect(h.api.registerDeviceCalls, hasLength(2));
        expect(h.tunnel.renewedWireGuard, hasLength(1));
        expect(h.tunnel.wireGuardConnections, isEmpty);
        expect(
          h.controller.notice?.arguments['code'],
          'device_identity_revoked',
        );
        await h.controller.selectProtocol(awg);
        expect(h.controller.amneziaRenewalRequired, isTrue);
      },
    );

    test('a revoked AmneziaWG key no longer locks the location of a device '
        'that carries OpenVPN', () async {
      const ovpn = VpnProtocol.openVpn;
      final h = await _amneziaHarness(profiles: {wg, ovpn});
      h.api.enrolmentFailure = const ApiException(
        statusCode: 409,
        errorCode: 'device_identity_revoked',
      );
      await h.controller.connect();
      expect(h.controller.amneziaRenewalRequired, isTrue);
      await h.controller.selectProtocol(wg);
      h.api.registerDeviceFailures.add(
        const ApiException(
          statusCode: 409,
          errorCode: 'device_location_locked',
        ),
      );
      await h.controller.changeLocationAndConnect(_frankfurt02);
      expect(h.api.revokeOpenVpnProfileIds, ['device-current']);
      expect(h.tunnel.wireGuardConnections, hasLength(1));
      expect(h.tunnel.clearedAmnezia, isEmpty);
      expect(h.tunnel.clearedAccountIds, isEmpty);
    });

    for (final (code, title, message, reference) in [
      (
        'wireguard_stop_timeout',
        'Arrêt AmneziaWG non confirmé',
        'Le moteur AmneziaWG n’a pas confirmé la libération de l’interface '
            'VPN dans le délai imparti.',
        'AWG-STOP · wireguard_stop_timeout',
      ),
      (
        'wireguard_handshake_timeout',
        'AmneziaWG ne répond pas',
        'Échec de la connexion AmneziaWG. Essayez un autre protocole ou un '
            'autre réseau.',
        'AWG-HANDSHAKE · wireguard_handshake_timeout',
      ),
    ]) {
      test('$code under AmneziaWG names its engine and what failed', () async {
        final h = await _amneziaHarness(profiles: {awg});
        final stops = code.contains('stop');
        if (stops) {
          h.tunnel.emitConnected(awg);
          await pumpEventQueue();
          h.tunnel.disconnectFailure = NativeVpnException(code);
          await h.controller.disconnect();
          expect(h.controller.tunnelState.noTunnelLeft, isFalse);
        } else {
          h.tunnel.hooks['connectAmneziaWg'] = () async =>
              throw NativeVpnException(code);
          await h.controller.connect();
        }
        final notice = h.controller.notice!;
        final strings = lookupAppLocalizations(const Locale('fr'));
        String text(String key) =>
            AppCopy.resolve(strings, key, arguments: notice.arguments);
        expect(text(notice.titleKey), title);
        expect(text(notice.messageKey), message);
        expect(notice.diagnosticCode, reference);
        // The same error reported again by native code is not a second one.
        final reported = VpnRuntimeState(
          phase: VpnRuntimePhase.error,
          protocol: awg,
          messageCode: code,
        );
        h.tunnel.emitState(reported);
        await pumpEventQueue();
        expect(h.controller.notice, same(notice));
        h.controller.clearNotice();
        h.tunnel.emitState(reported);
        await pumpEventQueue();
        expect(h.controller.notice, isNull);
      });
    }

    test('profile removal is refused until the tunnel has stopped', () async {
      final h = await _amneziaHarness(profiles: {awg});
      h.tunnel.emitConnected(awg);
      await pumpEventQueue();
      expect(h.controller.canRevokeAmneziaProfile, isFalse);
      expect(await h.controller.revokeAmneziaProfile(), isFalse);
      expect(h.api.revokedAmnezia, isEmpty);
      expect(h.tunnel.clearedAccountIds, isEmpty);
      expect(h.controller.isConnected, isTrue);
    });

    for (final last in [false, true]) {
      test(
        'explicit profile removal (last=$last) cleans only its scope',
        () async {
          final h = await _amneziaHarness(profiles: {awg, if (!last) wg});
          expect(h.controller.hasAmneziaProfile, isTrue);
          expect(h.controller.canRevokeAmneziaProfile, isTrue);
          expect(h.controller.amneziaOnlyProfile, last);
          expect(await h.controller.revokeAmneziaProfile(), isTrue);
          expect(h.api.revokedAmnezia, [binding]);
          expect(h.api.revokeDeviceIds, isEmpty);
          expect(h.controller.hasAmneziaProfile, isFalse);
          expect(h.tunnel.clearedAmnezia, [
            if (!last) ('user-a', 'device-current'),
          ]);
          expect(h.tunnel.clearedAccountIds, [if (last) 'user-a']);
          expect(h.tunnel.clearedExpectedDeviceIds, [
            if (last) 'device-current',
          ]);
          expect(h.controller.currentDeviceId, last ? null : 'device-current');
          expect(h.store.deviceIds['user-a'], last ? null : 'device-current');
          expect(h.controller.notice?.messageKey, 'connection.amneziaRemoved');
          expect(h.controller.notice?.kind, AppNoticeKind.success);
        },
      );
    }

    for (final whole in [false, true]) {
      test(
        'an earlier profile stays removable without the engine (device=$whole)',
        () async {
          final h = await _amneziaHarness(profiles: {awg, wg}, engine: false);
          expect(h.controller.hasAmneziaProfile, isTrue);
          expect(h.controller.canRevokeAmneziaProfile, isTrue);
          if (whole) {
            final device = h.controller.currentDevice!;
            expect(await h.controller.revokeDevice(device), isTrue);
            expect(h.api.revokeDeviceIds, ['device-current']);
            expect(h.tunnel.clearedAccountIds, ['user-a']);
          } else {
            expect(await h.controller.revokeAmneziaProfile(), isTrue);
            expect(h.api.revokedAmnezia, [binding]);
            expect(h.tunnel.clearedAmnezia, [('user-a', 'device-current')]);
          }
          expect(h.controller.hasAmneziaProfile, isFalse);
        },
      );
    }

    test('a changed removal scope requires another confirmation', () async {
      final h = await _amneziaHarness(profiles: {awg, wg});
      expect(h.controller.amneziaOnlyProfile, isFalse);
      h.api.profiles.remove(wg);
      h.api.updateDevices();
      expect(await h.controller.revokeAmneziaProfile(), isFalse);
      expect(h.controller.amneziaOnlyProfile, isTrue);
      expect(h.api.revokedAmnezia, isEmpty);
      expect(h.tunnel.clearedAmnezia, isEmpty);
      expect(h.tunnel.clearedAccountIds, isEmpty);
    });

    test('failed removal keeps the binding and native identity', () async {
      final h = await _amneziaHarness(profiles: {awg});
      h.api.revokeFailure = const ApiException(
        statusCode: 503,
        errorCode: 'node_unavailable',
      );
      expect(await h.controller.revokeAmneziaProfile(), isFalse);
      expect(h.controller.hasAmneziaProfile, isTrue);
      expect(h.tunnel.clearedAmnezia, isEmpty);
      expect(h.tunnel.clearedAccountIds, isEmpty);
      expect(h.store.deviceIds['user-a'], 'device-current');
    });
  });
}
