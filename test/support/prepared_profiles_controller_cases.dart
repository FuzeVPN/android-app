part of '../app_controller_test.dart';

/// The native and API capabilities ship together in the Android build.
/// Use one logical device, with a quota of one, for both enrolment directions.
class _PreparedApi extends _StealthApi with _AmneziaApiSupport {
  final entriesRequestedWithActiveWireGuard = <bool>[];

  @override
  Future<DeviceConfiguration> registerDevice({
    required String token,
    required String name,
    required String publicKey,
    required String locationId,
    bool requestIpv6 = false,
  }) async {
    final configuration = await super.registerDevice(
      token: token,
      name: name,
      publicKey: publicKey,
      locationId: locationId,
      requestIpv6: requestIpv6,
    );
    profiles.add(VpnProtocol.wireGuard);
    updateDevices();
    return configuration;
  }

  @override
  Future<StealthEntries> stealthEntries({
    required String token,
    required String deviceId,
    required List<String> transports,
    required StealthEngineVersion engineVersion,
  }) {
    entriesRequestedWithActiveWireGuard.add(
      deviceId == 'device-current' && profiles.contains(VpnProtocol.wireGuard),
    );
    return super.stealthEntries(
      token: token,
      deviceId: deviceId,
      transports: transports,
      engineVersion: engineVersion,
    );
  }
}

class _PreparedTunnel extends _StealthTunnel
    with _AmneziaTunnelSupport
    implements PreparedVpnGateway {
  final cachedKeys = <(String, String, String, VpnProtocol), String>{};
  final starts = <(String, String, String, ProtocolPreference)>[];

  @override
  Future<void> cacheWireGuardProfile({
    required String accountId,
    required DeviceConfiguration configuration,
    required Location location,
    required String publicKey,
  }) async {
    final Future<void> Function()? hook = hooks['cacheWireGuardProfile'];
    if (hook != null) await hook();
    cachedKeys[(
          accountId,
          configuration.deviceId,
          location.id,
          VpnProtocol.wireGuard,
        )] =
        publicKey;
  }

  @override
  Future<void> cacheAmneziaProfile({
    required String accountId,
    required AmneziaProfile profile,
    required Location location,
    required String publicKey,
  }) async {
    cachedKeys[(
          accountId,
          profile.deviceId,
          location.id,
          VpnProtocol.amneziaWg,
        )] =
        publicKey;
  }

  @override
  Future<bool> hasCachedProfile({
    required String accountId,
    required String deviceId,
    required String locationId,
    required bool amnezia,
  }) async =>
      cachedKeys[(
        accountId,
        deviceId,
        locationId,
        amnezia ? VpnProtocol.amneziaWg : VpnProtocol.wireGuard,
      )] ==
      (amnezia ? amneziaKey : wireGuardPublicKey);

  @override
  Future<void> discardPreparedProfile({
    required String accountId,
    required String deviceId,
    required String locationId,
    required bool amnezia,
  }) async {
    cachedKeys.remove((
      accountId,
      deviceId,
      locationId,
      amnezia ? VpnProtocol.amneziaWg : VpnProtocol.wireGuard,
    ));
  }

  @override
  Future<void> connectPreparedProfile({
    required String accountId,
    required String deviceId,
    required String locationId,
    required ProtocolPreference preference,
  }) async {
    starts.add((accountId, deviceId, locationId, preference));
    if (preference == ProtocolPreference.stealth &&
        (cacheDevice != deviceId || cache?.locationId != locationId)) {
      throw const NativeVpnException('stealth_entries_unavailable');
    }
    await _answerStart(
      cachedFailuresOnce.isEmpty
          ? cachedFailure
          : cachedFailuresOnce.removeAt(0),
    );
  }
}

typedef _PreparedHarness = ({
  VpnAppController controller,
  _PreparedApi api,
  _PreparedTunnel tunnel,
  _FakeSessionStore store,
  _FakePreferences preferences,
});

Future<_PreparedHarness> _preparedHarness({
  Set<VpnProtocol> profiles = const {},
  ProtocolPreference? preference,
  UserProfile? profile,
  bool signIn = false,
  _FakeSessionStore? withStore,
  bool closed = true,
  NativeVpnException? readFailure,
  void Function(_PreparedApi, _PreparedTunnel)? prepare,
}) async {
  final api = _PreparedApi()
    ..profilesByToken['session-a'] = profile ?? _profile('user-a')
    ..locationsResult = [_amneziaLocation(), _frankfurt02]
    ..deviceConfiguration = _wireGuardConfigurationFor('device-current')
    ..profiles.addAll(profiles)
    ..updateDevices();
  final store = withStore ?? _FakeSessionStore();
  if (readFailure != null) store.readFailure = readFailure;
  if (!signIn) store.storedSession ??= _session('session-a');
  if (profiles.isNotEmpty) store.deviceIds['user-a'] = 'device-current';
  final tunnel = _PreparedTunnel();
  final preferences = _FakePreferences()
    ..selectedLocation = _frankfurt.id
    ..selectedProtocol = preference?.storageValue;
  prepare?.call(api, tunnel);
  final controller = _controller(
    api: api,
    store: store,
    preferences: preferences,
    tunnel: tunnel,
    migrationDelay: (_) async {},
  );
  if (closed) {
    addTearDown(() async {
      controller.dispose();
      await tunnel.close();
    });
  }
  await controller.initialize();
  if (signIn) {
    expect(
      await controller.signIn(email: 'client@example.test', password: 'secret'),
      isTrue,
    );
  }
  await pumpEventQueue();
  return (
    controller: controller,
    api: api,
    tunnel: tunnel,
    store: store,
    preferences: preferences,
  );
}

void preparedProfilesControllerTests() {
  const wg = VpnProtocol.wireGuard;
  const awg = VpnProtocol.amneziaWg;
  const device = 'device-current';
  const account = 'user-a';
  const target = 'frankfurt-01';

  void expectProvisioned(_PreparedHarness h) {
    expect(h.store.deviceIds[account], device);
    expect(h.controller.currentDeviceId, device);
    expect(h.controller.selectedLocation?.id, target);
    expect(h.api.profiles, {wg, awg});
    expect(h.api.deviceListResult.devices.single.deviceId, device);
    expect(h.api.createdAmnezia, isEmpty);
    expect(h.api.createOpenVpnCalls, isEmpty);
    expect(h.api.startMigrationCalls, isEmpty);
    expect(h.api.revokeDeviceIds, isEmpty);
    expect(h.tunnel.cachedKeys, {
      (account, device, target, wg): h.tunnel.wireGuardPublicKey,
      (account, device, target, awg): h.tunnel.amneziaKey,
    });
    expect(h.tunnel.amneziaKey, isNot(h.tunnel.wireGuardPublicKey));
    expect(h.api.entriesRequests, [device]);
    expect(h.api.entriesRequestedWithActiveWireGuard, [true]);
    expect(h.tunnel.imports, ['$device/$target/198.51.100.10:51820']);
  }

  void expectNoTunnel(_PreparedHarness h) {
    expect(h.tunnel.permissionCalls, 0);
    expect(h.tunnel.preparedTunnelRequests, isEmpty);
    expect(h.tunnel.starts, isEmpty);
    expect(h.tunnel.cachedConnections, isEmpty);
    expect(h.tunnel.transportConnections, isEmpty);
    expect(h.tunnel.wireGuardConnections, isEmpty);
    expect(h.tunnel.amneziaConnections, isEmpty);
    expect(h.tunnel.openVpnConnections, isEmpty);
  }

  Future<int> secondsBefore(
    WidgetTester tester,
    bool Function() reached,
  ) async {
    var seconds = 0;
    await tester.pump();
    while (!reached() && seconds < 120) {
      await tester.pump(const Duration(seconds: 1));
      seconds++;
    }
    return seconds;
  }

  /// Within the test: no timer may outlive it.
  Future<void> close(WidgetTester tester, _PreparedHarness h) async {
    h.controller.dispose();
    unawaited(h.tunnel.close());
    await tester.pump(const Duration(seconds: 60));
  }

  group('Prepared profiles', () {
    for (final signIn in [false, true]) {
      test(
        'prepares on account activation before a tap (signIn=$signIn)',
        () async {
          final h = await _preparedHarness(signIn: signIn);
          expect(h.controller.protocolPreference, ProtocolPreference.automatic);
          final creation = h.api.registerDeviceCalls.single;
          expect(creation.locationId, target);
          expect(creation.publicKey, h.tunnel.wireGuardPublicKey);
          expect(h.api.attachedAmnezia, [
            ('session-a', device, h.tunnel.amneziaKey, false),
          ]);
          expectProvisioned(h);
          expectNoTunnel(h);
        },
      );
    }

    for (final initial in [
      {wg},
      {awg},
      {wg, awg},
    ]) {
      test('a guest at quota reuses the device holding $initial', () async {
        final h = await _preparedHarness(
          profiles: initial,
          profile: const UserProfile(userId: account, identityKind: 'guest'),
        );
        expect(h.api.registerDeviceCalls, isEmpty);
        expect(h.api.attachedWireGuard, [
          ('session-a', device, h.tunnel.wireGuardPublicKey, true),
        ]);
        expectProvisioned(h);
        expectNoTunnel(h);
      });
    }

    test('a session read only at the retry is prepared all the same', () async {
      final h = await _preparedHarness(
        profiles: {wg},
        readFailure: const NativeVpnException('secure_storage_read_failed'),
      );
      expect(h.controller.hasPendingAccountRestoration, isTrue);
      expect(h.tunnel.cachedKeys, isEmpty);
      expect(h.api.availabilityCalls, 0);

      h.store.readFailure = null;
      await h.controller.retryAccountRestoration();
      expect(h.controller.isSignedIn, isTrue);
      await pumpEventQueue();
      expectProvisioned(h);
      expect(h.api.availabilityCalls, 1);
      expectNoTunnel(h);
    });

    for (final silent in ['stored session', 'account']) {
      test('leaving a retry whose $silent stays silent frees the next '
          'account', () async {
        final h = await _preparedHarness(
          profiles: {wg},
          readFailure: const NativeVpnException('secure_storage_read_failed'),
        );
        h.store.readFailure = null;
        final pending = Completer<void>();
        final Map<String, Future<void> Function()> hooks;
        final String request;
        if (silent == 'account') {
          (hooks, request) = (h.api.hooks, 'me');
        } else {
          (hooks, request) = (h.store.hooks, 'readSession');
        }
        hooks[request] = () => pending.future;
        final retry = h.controller.retryAccountRestoration();
        await pumpEventQueue();
        expect(h.controller.isRestoringAccount, isTrue);

        await h.controller.signOut();
        expect(h.controller.isRestoringAccount, isFalse);
        hooks.remove(request);
        h.api
          ..loginResult = _session('session-b')
          ..profilesByToken['session-b'] = _profile('user-b');
        expect(
          await h.controller.signIn(
            email: 'client@example.test',
            password: 'secret',
          ),
          isTrue,
        );
        expect(h.controller.isSignedIn, isTrue);

        // Its late answer neither ends nor replaces that account.
        pending.complete();
        await retry;
        await pumpEventQueue();
        expect(h.controller.isSignedIn, isTrue);
        expect(h.controller.profile?.userId, 'user-b');
        expect(h.controller.token, 'session-b');
      });
    }

    // The API answers the first registration, then a write that follows it is
    // refused: the tap waiting for that device goes on with it.
    for (final write in ['writeCurrentDeviceId', 'cacheWireGuardProfile']) {
      for (final preference in ProtocolPreference.values) {
        for (final lasting in [false, true]) {
          test('a tap waiting for the first device is never lost when $write '
              'fails (${preference.name}, lasting: $lasting)', () async {
            final entered = Completer<void>(), answer = Completer<void>();
            final h = await _deviceHarness(
              profiles: {},
              registered: false,
              preference: preference,
              prepare: (server, _) =>
                  server.hooks['registerDevice'] = () async {
                    if (!entered.isCompleted) entered.complete();
                    await answer.future;
                  },
            );
            await entered.future;
            final hooks = write == 'writeCurrentDeviceId'
                ? h.store.hooks
                : h.tunnel.hooks;
            var failures = 0;
            hooks[write] = () async {
              failures++;
              if (!lasting) hooks.remove(write);
              throw const NativeVpnException('secure_storage_write_failed');
            };
            final tap = h.controller.connect();
            await pumpEventQueue();
            expect(h.controller.isConnecting, isTrue);
            answer.complete();
            await tap;
            await pumpEventQueue();

            // An AmneziaWG connection needs no WireGuard cache.
            final needed =
                write == 'writeCurrentDeviceId' ||
                preference != ProtocolPreference.amneziaWg;
            // Refused, the write itself is asked again.
            expect(failures, lasting ? greaterThan(1) : 1);
            expect(h.controller.currentDeviceId, device);
            expect(h.server.deviceListResult.devices, hasLength(1));
            expect(h.controller.isConnecting, isFalse);
            if (lasting && needed) {
              expect(
                h.controller.notice?.arguments['code'],
                'secure_storage_write_failed',
              );
            } else {
              expect(h.controller.notice, isNull);
              expect(
                h.tunnel.starts.length +
                    h.tunnel.wireGuardConnections.length +
                    h.tunnel.amneziaConnections.length +
                    h.tunnel.openVpnConnections.length,
                greaterThan(0),
              );
              expect(h.store.deviceIds[account], device);
            }
          });
        }
      }
    }

    test('a tap waiting for an AmneziaWG key the API refuses says why it '
        'ends', () async {
      final entered = Completer<void>(), answer = Completer<void>();
      final h = await _deviceHarness(
        profiles: {VpnProtocol.wireGuard},
        preference: ProtocolPreference.amneziaWg,
        prepare: (server, _) => server
          ..enrolmentFailure = const ApiException(
            statusCode: 409,
            errorCode: 'device_identity_revoked',
          )
          ..hooks['attachAmneziaProfile'] = () async {
            if (!entered.isCompleted) entered.complete();
            await answer.future;
          },
      );
      await entered.future;
      final tap = h.controller.connect();
      await pumpEventQueue();
      expect(h.controller.isConnecting, isTrue);
      answer.complete();
      await tap;
      await pumpEventQueue();
      expect(h.controller.isConnecting, isFalse);
      expect(h.controller.isConnected, isFalse);
      expect(h.controller.amneziaRenewalRequired, isTrue);
      expect(h.controller.notice?.messageKey, 'connection.renewAmneziaBody');
      // The refused key is neither sent again nor replaced.
      expect(h.server.attachedAmnezia, hasLength(1));
      expect(h.tunnel.clearedAmnezia, isEmpty);
    });

    // The key is refused while the session is renewed for the gesture.
    for (final change in [false, true]) {
      test('a guest renewed for a connection learns that the AmneziaWG key it '
          'needs is revoked (location change: $change)', () async {
        const guest = UserProfile(userId: account, identityKind: 'guest');
        final entered = Completer<void>(), answer = Completer<void>();
        final server = _GuestDeviceServer();
        final h = await _deviceHarness(
          profiles: {VpnProtocol.wireGuard},
          preference: ProtocolPreference.amneziaWg,
          withServer: server,
          withStore: _RenewableGoogleStore()
            ..storedSession = AuthSession(
              accessToken: 'session-a',
              expiresAt: DateTime.now().add(const Duration(minutes: 1)),
            ),
          prepare: (server, _) => server
            ..profilesByToken['session-a'] = guest
            ..profilesByToken['session-renewed'] = guest
            ..enrolmentFailure = const ApiException(
              statusCode: 409,
              errorCode: 'device_identity_revoked',
            )
            ..hooks['attachAmneziaProfile'] = () async {
              if (!entered.isCompleted) entered.complete();
              await answer.future;
            },
        );
        await entered.future;
        expect(h.controller.canChangeLocation, isTrue);
        final gesture = change
            ? h.controller.changeLocationAndConnect(
                h.controller.locations.firstWhere(
                  (item) => item.id == _frankfurt02.id,
                ),
              )
            : h.controller.connect();
        await server.renewing.future;
        answer.complete();
        await pumpEventQueue();
        expect(h.controller.amneziaRenewalRequired, isTrue);
        server.renewal.complete();
        await gesture;
        await pumpEventQueue();
        expect(h.controller.token, 'session-renewed');
        expect(h.controller.isConnected, isFalse);
        expect(h.controller.isConnecting, isFalse);
        expect(h.controller.notice?.messageKey, 'connection.renewAmneziaBody');
        expect(h.server.at.id, _frankfurt.id);
        expect(h.tunnel.clearedAmnezia, isEmpty);
      });
    }

    test('an ineligible account creates neither keys nor profiles', () async {
      final h = await _preparedHarness(
        profile: const UserProfile(userId: account, canUseVpn: false),
      );
      expect(h.api.registerDeviceCalls, isEmpty);
      expect(h.api.createdAmnezia, isEmpty);
      expect(h.api.entriesRequests, isEmpty);
      expect(h.tunnel.cachedKeys, isEmpty);
      expect(h.tunnel.wireGuardKeyAccounts, isEmpty);
      expect(h.tunnel.amneziaKeyAccounts, isEmpty);
      expectNoTunnel(h);
    });

    test(
      'a missing local device at quota never adopts a different one',
      () async {
        final h = await _preparedHarness(
          prepare: (api, _) {
            api.deviceListResult = DeviceList(
              limit: 1,
              devices: _devices('another-device').devices,
            );
          },
        );
        expect(h.api.registerDeviceCalls, isEmpty);
        expect(h.api.attachedWireGuard, isEmpty);
        expect(h.api.attachedAmnezia, isEmpty);
        expect(h.api.entriesRequests, isEmpty);
        expect(h.tunnel.cachedKeys, isEmpty);
        expect(h.controller.currentDeviceId, isNull);
        expectNoTunnel(h);
      },
    );

    test(
      'a failed attachment never replaces the device or asks for entries',
      () async {
        final h = await _preparedHarness(
          profiles: {awg},
          prepare: (api, _) => api.attachWireGuardFailures.add(
            const ApiException(
              statusCode: 409,
              errorCode: 'wireguard_profile_exists',
            ),
          ),
        );
        expect(h.api.registerDeviceCalls, isEmpty);
        expect(h.api.createdAmnezia, isEmpty);
        expect(h.api.revokeDeviceIds, isEmpty);
        expect(h.api.entriesRequests, isEmpty);
        expect(h.store.deviceIds[account], device);
        expect(
          h.tunnel.cachedKeys.containsKey((account, device, target, wg)),
          isFalse,
        );
        expectNoTunnel(h);
      },
    );

    test(
      'a new API response completes a previously interrupted preparation',
      () async {
        final h = await _preparedHarness(
          prepare: (api, _) =>
              api.registerDeviceFailure = const ApiNetworkException(),
        );
        expect(h.api.registerDeviceCalls, hasLength(1));
        expect(h.api.entriesRequests, isEmpty);
        expect(h.tunnel.cachedKeys, isEmpty);
        expect(h.controller.notice, isNull);
        h.api.registerDeviceFailure = null;
        await h.controller.refreshDevices();
        await pumpEventQueue();
        expectProvisioned(h);
        expectNoTunnel(h);
      },
    );

    test('an enrolment in flight is shared with refreshes and a tap', () async {
      final reply = Completer<void>();
      final h = await _preparedHarness(
        prepare: (api, _) => api.hooks['registerDevice'] = () => reply.future,
      );
      expect(h.controller.isSignedIn, isTrue);
      expect(h.controller.isConnecting, isFalse);
      expect(h.tunnel.wireGuardKeyAccounts, [account]);
      await h.controller.refreshDevices();
      final connecting = h.controller.connect();
      await pumpEventQueue();
      reply.complete();
      await connecting;
      await pumpEventQueue();
      expect(h.api.registerDeviceCalls, hasLength(1));
      expect(h.api.attachedAmnezia, hasLength(1));
      expectProvisioned(h);
      expect(h.tunnel.starts, [
        (account, device, target, ProtocolPreference.automatic),
      ]);
    });

    test(
      'a late registration after logout cannot bind or cache anything',
      () async {
        final reply = Completer<void>();
        final h = await _preparedHarness(
          prepare: (api, _) => api.hooks['registerDevice'] = () => reply.future,
        );
        expect(h.tunnel.wireGuardKeyAccounts, [account]);
        await h.controller.signOut();
        reply.complete();
        await pumpEventQueue();
        expect(h.api.entriesRequests, isEmpty);
        expect(h.api.attachedAmnezia, isEmpty);
        expect(h.tunnel.cachedKeys, isEmpty);
        expect(h.store.deviceIds[account], isNull);
        expect(h.controller.isSignedIn, isFalse);
        expectNoTunnel(h);
      },
    );

    test(
      'a removed device invalidates both cached profiles without replacing it',
      () async {
        final h = await _preparedHarness(profiles: {wg, awg});
        expectProvisioned(h);
        h.api
          ..profiles.clear()
          ..updateDevices();
        await h.controller.refreshDevices();
        await pumpEventQueue();
        expect(h.tunnel.cachedKeys, isEmpty);
        expect(h.api.registerDeviceCalls, isEmpty);
        expect(h.api.createdAmnezia, isEmpty);
        expect(h.api.entriesRequests, [device]);
        expectNoTunnel(h);
      },
    );

    test(
      'a node without a common AmneziaWG version retains WG and Stealth',
      () async {
        final h = await _preparedHarness(
          prepare: (api, _) =>
              api.locationsResult = [_amneziaLocation(compatible: false)],
        );
        expect(h.api.attachedAmnezia, isEmpty);
        expect(h.api.createdAmnezia, isEmpty);
        expect(h.tunnel.amneziaKeyAccounts, isEmpty);
        expect(h.tunnel.cachedKeys, {
          (account, device, target, wg): h.tunnel.wireGuardPublicKey,
        });
        expect(h.tunnel.imports, ['$device/$target/198.51.100.10:51820']);
        await h.controller.connect();
        expect(h.tunnel.starts, [
          (account, device, target, ProtocolPreference.automatic),
        ]);
        expect(h.tunnel.openVpnConnections, isEmpty);
      },
    );

    test(
      'a 202 profile is cached only after activation, without blocking Stealth',
      () async {
        final reply = Completer<void>();
        final h = await _preparedHarness(
          prepare: (api, _) {
            api.enrolmentResult = _amneziaProfile(activating: true);
            api.hooks['getAmneziaProfile'] = () => reply.future;
          },
        );
        expect(h.api.readAmnezia, [('session-a', device)]);
        expect(h.tunnel.cachedKeys.keys, [(account, device, target, wg)]);
        expect(h.api.entriesRequests, [device]);
        expectNoTunnel(h);
        reply.complete();
        await pumpEventQueue();
        expectProvisioned(h);
      },
    );

    test('a late AmneziaWG GET cannot reintroduce a removed device', () async {
      final reply = Completer<void>();
      final h = await _preparedHarness(
        profiles: {wg},
        prepare: (api, _) {
          api.enrolmentResult = _amneziaProfile(activating: true);
          api.hooks['getAmneziaProfile'] = () => reply.future;
        },
      );
      expect(h.api.readAmnezia, [('session-a', device)]);
      expect(h.tunnel.cachedKeys.keys, [(account, device, target, wg)]);
      h.api
        ..profiles.clear()
        ..updateDevices();
      await h.controller.refreshDevices();
      reply.complete();
      await pumpEventQueue();
      expect(h.controller.deviceList.devices, isEmpty);
      expect(h.tunnel.cachedKeys, isEmpty);
      expect(h.api.attachedAmnezia, hasLength(1));
      expect(h.api.registerDeviceCalls, isEmpty);
      expect(h.api.createdAmnezia, isEmpty);
      expectNoTunnel(h);
    });

    test(
      'a profile returned for another device is never cached or selected',
      () async {
        final h = await _preparedHarness(
          profiles: {wg},
          prepare: (api, _) =>
              api.enrolmentResult = _amneziaProfile(deviceId: 'another-device'),
        );
        expect(h.tunnel.cachedKeys.keys, [(account, device, target, wg)]);
        expect(h.controller.currentDeviceId, device);
        expect(h.controller.selectedLocation?.id, target);
        expect(h.api.registerDeviceCalls, isEmpty);
        expect(h.api.createdAmnezia, isEmpty);
        expect(h.api.entriesRequests, [device]);
        expectNoTunnel(h);
      },
    );

    for (final (preference, existing) in [
      (ProtocolPreference.automatic, {wg, awg}),
      (ProtocolPreference.automatic, {wg}),
      (ProtocolPreference.automatic, {awg}),
      (ProtocolPreference.stealth, {wg}),
      (ProtocolPreference.wireGuard, {wg}),
      (ProtocolPreference.amneziaWg, {awg}),
    ]) {
      test(
        '$preference uses cached $existing during a blocked refresh',
        () async {
          final reply = Completer<void>();
          final h = await _preparedHarness(
            profiles: existing,
            preference: preference,
            prepare: (api, tunnel) {
              if (existing.contains(wg)) {
                tunnel
                  ..keepEntries(device)
                  ..cachedKeys[(account, device, target, wg)] =
                      tunnel.wireGuardPublicKey;
              }
              if (existing.contains(awg)) {
                tunnel.cachedKeys[(account, device, target, awg)] =
                    tunnel.amneziaKey;
              }
              for (final method in [
                'registerDevice',
                'attachWireGuardProfile',
                'attachAmneziaProfile',
              ]) {
                api.hooks[method] = () => reply.future;
              }
            },
          );
          final connecting = h.controller.connect();
          await pumpEventQueue();
          final launched = h.tunnel.starts.toList();
          final initialRequests = h.api.entriesRequests.toList();
          reply.complete();
          await connecting;
          expect(launched, [(account, device, target, preference)]);
          expect(initialRequests, isEmpty);
          expect(h.tunnel.openVpnConnections, isEmpty);
        },
      );
    }

    test(
      'a timeout reported after a proven connection refreshes entries once',
      () async {
        final h = await _preparedHarness(
          preference: ProtocolPreference.stealth,
        );
        expectProvisioned(h);
        await h.controller.connect();
        h.tunnel.emitState(
          const VpnRuntimeState(
            phase: VpnRuntimePhase.connected,
            protocol: wg,
            transport: VpnTransport.stealth,
            locationId: target,
          ),
        );
        await pumpEventQueue();
        expect(h.controller.isConnected, isTrue);
        for (var event = 0; event < 2; event++) {
          h.tunnel.emitState(
            const VpnRuntimeState(
              phase: VpnRuntimePhase.error,
              protocol: wg,
              transport: VpnTransport.stealth,
              locationId: target,
              messageCode: 'stealth_handshake_timeout',
            ),
          );
          await pumpEventQueue();
          expect(h.api.entriesRequests, [device, device]);
        }
        expect(h.tunnel.starts, [
          (account, device, target, ProtocolPreference.stealth),
        ]);
        expect(h.tunnel.wireGuardConnections, isEmpty);
      },
    );

    for (final fromGet in [true, false]) {
      test(
        'an unsupported engine invalidates only the Stealth entries (GET=$fromGet)',
        () async {
          final h = await _preparedHarness(
            profiles: {wg, awg},
            prepare: (api, tunnel) {
              tunnel.keepEntries(
                device,
                refreshAfter: DateTime.now().toUtc().subtract(
                  const Duration(minutes: 5),
                ),
              );
              if (fromGet) {
                api.availabilityAnswer = _stealthOffered(minimum: '26.12.0');
              } else {
                api.entriesAnswers.add(
                  const ApiException(
                    statusCode: 409,
                    errorCode: 'stealth_engine_outdated',
                  ),
                );
              }
            },
          );
          expect(h.controller.stealthUpdateRequired, isTrue);
          expect(h.tunnel.cache, isNull);
          expect(h.tunnel.cachedKeys, hasLength(2));
          expect(h.api.entriesRequests, fromGet ? isEmpty : [device]);
          await h.controller.connect();
          expect(h.tunnel.starts, [
            (account, device, target, ProtocolPreference.automatic),
          ]);
          expect(h.tunnel.openVpnConnections, isEmpty);
        },
      );
    }

    test('what is told about Stealth while the VPN starts is not why a '
        'connection failed', () async {
      final h = await _preparedHarness(
        profiles: {wg, awg},
        prepare: (_, tunnel) => tunnel.stateDuringStart = const VpnRuntimeState(
          phase: VpnRuntimePhase.connected,
          protocol: wg,
          locationId: target,
        ),
      );
      h.tunnel.keepEntries(
        device,
        validUntil: DateTime.now().toUtc().subtract(const Duration(hours: 1)),
      );
      h.api.entriesAnswers.add(
        const ApiException(
          statusCode: 409,
          errorCode: 'stealth_engine_outdated',
        ),
      );
      await h.controller.connect();
      expect(h.controller.isConnected, isTrue);
      expect(h.controller.notice?.arguments['code'], 'stealth_update_required');
      expect(h.controller.connectionFailure, isNull);
    });

    for (final preference in ProtocolPreference.values) {
      test('API unreachable after preparation with $preference', () async {
        final h = await _preparedHarness(preference: preference);
        expectProvisioned(h);
        expectNoTunnel(h);
        h.api
          ..listDevicesFailure = const ApiNetworkException()
          ..locationsFailure = const ApiNetworkException()
          ..registerDeviceFailure = const ApiNetworkException();
        await h.controller.connect();
        expect(h.tunnel.openVpnConnections, isEmpty);
        if (preference == ProtocolPreference.openVpn) {
          expect(h.tunnel.starts, isEmpty);
          expect(h.controller.notice, isNotNull);
        } else {
          expect(h.tunnel.starts, [(account, device, target, preference)]);
          expect(h.tunnel.permissionCalls, 1);
          expect(h.controller.notice, isNull);
        }
        expect(h.tunnel.amneziaConnections, isEmpty);
        expect(h.tunnel.wireGuardConnections, isEmpty);
        expect(h.tunnel.transportConnections, isEmpty);
        expect(h.tunnel.cachedConnections, isEmpty);
      });
    }

    test(
      'Automatic still tries both prepared profiles without entries',
      () async {
        final h = await _preparedHarness(
          prepare: (api, _) =>
              api.availabilityAnswer = const StealthAvailability.unavailable(),
        );
        expect(h.api.entriesRequests, isEmpty);
        expect(h.tunnel.cachedKeys, hasLength(2));
        await h.controller.connect();
        expect(h.tunnel.starts, [
          (account, device, target, ProtocolPreference.automatic),
        ]);
        expect(h.tunnel.openVpnConnections, isEmpty);
        h.tunnel.emitConnected(awg);
        await pumpEventQueue();
        expect(h.controller.isConnected, isTrue);
        expect(h.controller.tunnelState.protocol, awg);
        expect(h.controller.protocolPreference, ProtocolPreference.automatic);
        expect(h.controller.selectedLocation?.id, target);
      },
    );

    // Applying a list of excluded apps: the tile may have started another
    // protocol than the saved one, and Automatic may have fallen back.
    // Stealth is a choice of its own: its tunnel never becomes a direct one
    // for a list of apps.
    const direct = VpnTransport.direct;
    const stealth = VpnTransport.stealth;
    for (final (running, transport, saved, asked) in [
      (awg, direct, ProtocolPreference.automatic, ProtocolPreference.automatic),
      (wg, direct, ProtocolPreference.stealth, ProtocolPreference.stealth),
      (wg, direct, ProtocolPreference.openVpn, ProtocolPreference.wireGuard),
      (wg, direct, ProtocolPreference.amneziaWg, ProtocolPreference.wireGuard),
      (awg, direct, ProtocolPreference.wireGuard, ProtocolPreference.amneziaWg),
      (wg, stealth, ProtocolPreference.automatic, ProtocolPreference.automatic),
      (wg, stealth, ProtocolPreference.stealth, ProtocolPreference.stealth),
      (wg, stealth, ProtocolPreference.wireGuard, ProtocolPreference.stealth),
      (wg, stealth, ProtocolPreference.openVpn, ProtocolPreference.stealth),
      (wg, stealth, ProtocolPreference.amneziaWg, ProtocolPreference.stealth),
    ]) {
      for (final granted in [true, false]) {
        test(
          'a ${running.name} tunnel (${transport.name}) under ${saved.name} is '
          'reconnected as ${asked.name}, stopped once Android allows it '
          '($granted)',
          () async {
            final h = await _preparedHarness(
              profiles: {wg, awg},
              preference: saved,
            );
            h.tunnel.state = VpnRuntimeState(
              phase: VpnRuntimePhase.connected,
              protocol: running,
              transport: transport,
              locationId: target,
            );
            h.controller.tunnelState = h.tunnel.state;
            h.tunnel.permissionGranted = granted;
            final requests = h.api.registerDeviceCalls.length;
            final permissionsAtStop = <int>[];
            h.tunnel.hooks['disconnect'] = () async =>
                permissionsAtStop.add(h.tunnel.permissionCalls);
            await h.controller.changeLocationAndConnect(
              h.controller.selectedLocation!,
              reconnect: true,
            );
            expect(permissionsAtStop, granted ? [1] : isEmpty);
            expect(
              h.tunnel.starts,
              granted ? [(account, device, target, asked)] : isEmpty,
            );
            expect(h.tunnel.openVpnConnections, isEmpty);
            expect(h.api.registerDeviceCalls, hasLength(requests));
            expect(h.controller.protocolPreference, saved);
            expect(h.controller.isConnected, !granted);
            expect(h.controller.notice, granted ? isNull : isNotNull);
          },
        );
      }
    }

    // A renewable session whose access is about to expire, as after an hour
    // away from the app. Native code starts a prepared profile without it.
    group('with an access to renew', () {
      Future<_PreparedHarness> opened(
        WidgetTester tester,
        _RenewableOfflineStore store, {
        ProtocolPreference preference = ProtocolPreference.wireGuard,
      }) async {
        store
          ..storedSession = AuthSession(
            accessToken: 'session-a',
            expiresAt: DateTime.now().toUtc().add(const Duration(minutes: 2)),
          )
          ..outcome = (stored) async =>
              SessionRenewal(renewable: true, session: stored);
        // Born in simulated time, as every wait of the controller.
        _PreparedHarness? harness;
        unawaited(
          _preparedHarness(
            profiles: {wg, awg},
            preference: preference,
            withStore: store,
            closed: false,
            prepare: (_, tunnel) =>
                tunnel.stateDuringStart = const VpnRuntimeState(
                  phase: VpnRuntimePhase.connected,
                  protocol: wg,
                  locationId: target,
                ),
          ).then((value) => harness = value),
        );
        for (var i = 0; i < 100; i++) {
          await tester.pump(const Duration(milliseconds: 1));
        }
        final h = harness!;
        expect(h.controller.isSignedIn, isTrue);
        expect(h.tunnel.cachedKeys, hasLength(2));
        expect(h.tunnel.imports, hasLength(1));
        return h;
      }

      /// Nothing answers from now on: a request ends with the delay of the API
      /// client, a renewal only with the controller's own.
      Completer<SessionRenewal> silence(
        _PreparedHarness h,
        _RenewableOfflineStore store,
      ) {
        final answer = Completer<SessionRenewal>();
        store.outcome = (_) => answer.future;
        for (final request in [
          'me',
          'locations',
          'listDevices',
          'registerDevice',
          'startLocationMigration',
          'attachWireGuardProfile',
          'attachAmneziaProfile',
          'getAmneziaProfile',
        ]) {
          h.api.hooks[request] = () => Future.delayed(
            const Duration(seconds: 20),
            () => throw const ApiNetworkException(code: 'network_timeout'),
          );
        }
        return answer;
      }

      for (final preference in [
        ProtocolPreference.automatic,
        ProtocolPreference.wireGuard,
        ProtocolPreference.amneziaWg,
        ProtocolPreference.stealth,
      ]) {
        for (final (what, silent, resumed) in [
          ('an API that answers', false, false),
          ('a silent API', true, false),
          ('a silent API, on return to the app', true, true),
        ]) {
          testWidgets('${preference.name}: $what holds a prepared start '
              '${silent ? '5 s at most' : 'no longer than its answer'}', (
            tester,
          ) async {
            final store = _RenewableOfflineStore();
            final h = await opened(tester, store, preference: preference);
            final asked = store.asked;
            if (silent) silence(h, store);
            if (resumed) {
              unawaited(h.controller.onAppResumed());
              await tester.pump();
            }
            unawaited(h.controller.connect());
            final waited = await secondsBefore(
              tester,
              () => h.tunnel.starts.isNotEmpty,
            );
            await tester.pump();
            expect(waited, silent ? lessThanOrEqualTo(5) : 0);
            expect(h.tunnel.starts, [(account, device, target, preference)]);
            expect(h.controller.isConnected, isTrue);
            // A tap joins the renewal the return to the app asked for.
            if (resumed) expect(store.asked, asked + 1);
            await close(tester, h);
          });
        }
      }

      testWidgets('a list in doubt adds nothing to that wait', (tester) async {
        final store = _RenewableOfflineStore();
        final h = await opened(tester, store);
        // The API stops answering at a move, whose outcome only a new list
        // would tell.
        for (final move in ['registerDevice', 'startLocationMigration']) {
          h.api.hooks[move] = () async {
            silence(h, store);
            throw const ApiNetworkException(code: 'network_timeout');
          };
        }
        unawaited(h.controller.changeLocationAndConnect(_frankfurt02));
        await tester.pump(const Duration(seconds: 1));
        expect(h.controller.isChangingLocation, isFalse);
        expect(h.tunnel.starts, isEmpty);
        unawaited(
          h.controller.changeLocationAndConnect(h.controller.locations.first),
        );
        expect(
          await secondsBefore(tester, () => h.tunnel.starts.isNotEmpty),
          lessThanOrEqualTo(5),
        );
        await tester.pump();
        expect(h.controller.isConnected, isTrue);
        await close(tester, h);
      });

      // A wait of the API can also end without an answer, before its own limit:
      // the phone's network gives up. It is then the last one all the same.
      const givesUp = Duration(seconds: 4);
      Future<void> noAnswer() => Future.delayed(
        givesUp,
        () => throw const ApiNetworkException(code: 'network_timeout'),
      );

      /// The API stops answering at a move: only a new list would tell where
      /// the device is.
      Future<void> loseMove(
        WidgetTester tester,
        _PreparedHarness h,
        void Function() then,
      ) async {
        for (final move in ['registerDevice', 'startLocationMigration']) {
          h.api.hooks[move] = () async {
            then();
            throw const ApiNetworkException(code: 'network_timeout');
          };
        }
        unawaited(h.controller.changeLocationAndConnect(_frankfurt02));
        await tester.pump(const Duration(seconds: 1));
        expect(h.controller.isChangingLocation, isFalse);
        expect(h.tunnel.starts, isEmpty);
      }

      testWidgets('a renewal that gives up leaves nothing more to wait for', (
        tester,
      ) async {
        final store = _RenewableOfflineStore();
        final h = await opened(tester, store);
        await loseMove(tester, h, () {
          silence(h, store);
          store.outcome = (_) => Future.delayed(
            givesUp,
            () => throw const SessionRenewalFailure(
              SessionRenewalError.unavailable,
            ),
          );
        });
        // The renewal of that move ends too.
        await tester.pump(const Duration(seconds: 5));
        unawaited(
          h.controller.changeLocationAndConnect(h.controller.locations.first),
        );
        expect(
          await secondsBefore(tester, () => h.tunnel.starts.isNotEmpty),
          givesUp.inSeconds,
        );
        await tester.pump();
        expect(h.controller.isConnected, isTrue);
        await close(tester, h);
      });

      testWidgets('a list that gives up leaves nothing more to wait for', (
        tester,
      ) async {
        final store = _RenewableOfflineStore();
        final h = await opened(
          tester,
          store,
          preference: ProtocolPreference.automatic,
        );
        await loseMove(tester, h, () {
          // The access is renewed at once, unlike everything after it.
          h.api.hooks['listDevices'] = noAnswer;
          h.api.entriesAnswers.add(Completer<Object>().future);
        });
        h.tunnel.keepEntries(
          device,
          validUntil: DateTime.now().toUtc().subtract(const Duration(hours: 1)),
        );
        unawaited(
          h.controller.changeLocationAndConnect(h.controller.locations.first),
        );
        expect(
          await secondsBefore(tester, () => h.tunnel.starts.isNotEmpty),
          givesUp.inSeconds,
        );
        await tester.pump();
        expect(h.controller.isConnected, isTrue);
        await close(tester, h);
      });

      testWidgets('configurations that give up leave nothing more to wait for', (
        tester,
      ) async {
        final store = _RenewableOfflineStore();
        final h = await opened(tester, store);
        h.tunnel
          ..publishRefusals = true
          ..cachedFailuresOnce.addAll([
            const NativeVpnException('wireguard_handshake_timeout'),
            const NativeVpnException('wireguard_handshake_timeout'),
          ]);
        h.api.attachedWireGuard.clear();
        unawaited(h.controller.connect());
        await tester.pump(const Duration(seconds: 1));
        h.api.hooks['attachWireGuardProfile'] = noAnswer;
        unawaited(h.controller.connect());
        await tester.pump(const Duration(milliseconds: 100));
        await tester.pump(const Duration(milliseconds: 100));
        expect(h.controller.isConnecting, isFalse);
        expect(h.tunnel.starts, hasLength(2));
        store.outcome = (_) => Completer<SessionRenewal>().future;
        unawaited(h.controller.connect());
        expect(
          await secondsBefore(tester, () => h.tunnel.starts.length == 3),
          givesUp.inSeconds,
        );
        await tester.pump();
        expect(h.controller.isConnected, isTrue);
        await close(tester, h);
      });

      testWidgets('stealth entries to renew add nothing to it', (tester) async {
        final store = _RenewableOfflineStore();
        final h = await opened(
          tester,
          store,
          preference: ProtocolPreference.automatic,
        );
        silence(h, store);
        h.api.entriesAnswers.add(Completer<Object>().future);
        h.tunnel.keepEntries(
          device,
          validUntil: DateTime.now().toUtc().subtract(const Duration(hours: 1)),
        );
        unawaited(h.controller.connect());
        expect(
          await secondsBefore(tester, () => h.tunnel.starts.isNotEmpty),
          5,
        );
        await close(tester, h);
      });

      testWidgets('configurations asked for again add nothing to it', (
        tester,
      ) async {
        final store = _RenewableOfflineStore();
        final h = await opened(tester, store);
        // A second start in a row that no node answers asks for them, and the
        // API stops answering there.
        h.tunnel
          ..publishRefusals = true
          ..cachedFailuresOnce.addAll([
            const NativeVpnException('wireguard_handshake_timeout'),
            const NativeVpnException('wireguard_handshake_timeout'),
          ]);
        h.api.attachedWireGuard.clear();
        unawaited(h.controller.connect());
        await tester.pump(const Duration(seconds: 1));
        expect(h.controller.isConnecting, isFalse);
        expect(h.api.attachedWireGuard, isEmpty);
        h.api.hooks['attachWireGuardProfile'] = () => Completer<void>().future;
        unawaited(h.controller.connect());
        await tester.pump(const Duration(seconds: 1));
        expect(h.controller.isConnecting, isFalse);
        expect(h.tunnel.starts, hasLength(2));
        silence(h, store);
        unawaited(h.controller.connect());
        expect(
          await secondsBefore(tester, () => h.tunnel.starts.length == 3),
          5,
        );
        await tester.pump();
        expect(h.controller.isConnected, isTrue);
        await close(tester, h);
      });

      testWidgets('a renewal already silent for long holds nothing more', (
        tester,
      ) async {
        final store = _RenewableOfflineStore();
        final h = await opened(tester, store);
        silence(h, store);
        unawaited(h.controller.onAppResumed());
        await tester.pump(const Duration(seconds: 10));
        unawaited(h.controller.connect());
        expect(
          await secondsBefore(tester, () => h.tunnel.starts.isNotEmpty),
          0,
        );
        await close(tester, h);
      });

      testWidgets('its late answer is adopted under the tunnel', (
        tester,
      ) async {
        final store = _RenewableOfflineStore();
        final h = await opened(tester, store);
        final answer = silence(h, store);
        unawaited(h.controller.connect());
        await tester.pump(const Duration(seconds: 6));
        expect(h.controller.isConnected, isTrue);
        expect(h.controller.token, 'session-a');
        answer.complete(
          SessionRenewal(
            renewable: true,
            session: AuthSession(
              accessToken: 'session-renewed',
              expiresAt: DateTime.now().toUtc().add(const Duration(hours: 1)),
            ),
          ),
        );
        await tester.pump();
        expect(h.controller.token, 'session-renewed');
        expect(h.controller.isConnected, isTrue);
        expect(h.tunnel.starts, hasLength(1));
        expect(h.tunnel.disconnectCalls, 0);
        await close(tester, h);
      });

      testWidgets('its late refusal still ends the session', (tester) async {
        final store = _RenewableOfflineStore();
        final h = await opened(tester, store);
        final answer = silence(h, store);
        unawaited(h.controller.connect());
        await tester.pump(const Duration(seconds: 6));
        expect(h.controller.isConnected, isTrue);
        answer.completeError(
          const SessionRenewalFailure(SessionRenewalError.refreshExpired),
        );
        await tester.pump(const Duration(seconds: 1));
        expect(h.controller.isSignedIn, isFalse);
        expect(h.controller.isConnected, isFalse);
        expect(h.tunnel.disconnectCalls, 1);
        expect(h.controller.notice?.arguments['code'], 'unauthorized');
        await close(tester, h);
      });

      testWidgets('Cancel during that wait starts nothing', (tester) async {
        final store = _RenewableOfflineStore();
        final h = await opened(tester, store);
        final answer = silence(h, store);
        unawaited(h.controller.connect());
        await tester.pump(const Duration(seconds: 2));
        expect(h.controller.canCancelConnectionAttempt, isTrue);
        await h.controller.cancelConnectionAttempt();
        expect(h.controller.isConnecting, isFalse);
        await tester.pump(const Duration(seconds: 10));
        answer.complete(
          SessionRenewal(renewable: true, session: store.storedSession!),
        );
        await tester.pump(const Duration(seconds: 1));
        expect(h.tunnel.starts, isEmpty);
        expect(h.controller.tunnelState.phase, VpnRuntimePhase.idle);
        await close(tester, h);
      });

      // Without a profile native code can start, the API is needed: its
      // access is awaited, once, before anything is asked of it.
      for (final (what, prepare) in [
        (
          'no prepared profile',
          (_PreparedHarness h) => h.tunnel.cachedKeys.clear(),
        ),
        (
          'one native code refuses',
          (_PreparedHarness h) => h.tunnel.cachedFailuresOnce.add(
            const NativeVpnException('cached_profile_unavailable'),
          ),
        ),
      ]) {
        testWidgets('$what: the renewal is awaited before the API', (
          tester,
        ) async {
          final store = _RenewableOfflineStore();
          final h = await opened(tester, store);
          prepare(h);
          final asked = store.asked;
          final answer = silence(h, store);
          h.api.hooks.clear();
          h.api.attachedWireGuard.clear();
          unawaited(h.controller.onAppResumed());
          await tester.pump();
          unawaited(h.controller.connect());
          await tester.pump(const Duration(seconds: 20));
          expect(h.api.attachedWireGuard, isEmpty);
          expect(h.controller.canCancelConnectionAttempt, isTrue);
          answer.complete(
            SessionRenewal(
              renewable: true,
              session: AuthSession(
                accessToken: 'session-renewed',
                expiresAt: DateTime.now().toUtc().add(const Duration(hours: 1)),
              ),
            ),
          );
          await tester.pump(const Duration(seconds: 1));
          expect(store.asked, asked + 1);
          expect(h.api.attachedWireGuard, [
            ('session-renewed', device, h.tunnel.wireGuardPublicKey, true),
          ]);
          expect(h.controller.isConnected, isTrue);
          await close(tester, h);
        });
      }
    });

    // The first profiles of a device: Automatic has WireGuard already, and the
    // others are still asked for.
    for (final (what, request, limit) in [
      ('an API that answers', null, 0),
      ('a silent API', 'attachAmneziaProfile', 5),
      // It answered: the node takes its time, and is worth a longer wait.
      ('a node slow to activate AmneziaWG', 'getAmneziaProfile', 10),
    ]) {
      testWidgets('$what holds a first start $limit s', (tester) async {
        _PreparedHarness? harness;
        final node = Completer<void>();
        unawaited(
          _preparedHarness(
            profiles: {wg},
            preference: ProtocolPreference.automatic,
            closed: false,
            prepare: (api, tunnel) {
              if (request != null) {
                api
                  ..enrolmentResult = _amneziaProfile(activating: true)
                  ..hooks[request] = () => node.future;
              }
              tunnel.stateDuringStart = const VpnRuntimeState(
                phase: VpnRuntimePhase.connected,
                protocol: wg,
                locationId: target,
              );
            },
          ).then((value) => harness = value),
        );
        for (var i = 0; i < 100; i++) {
          await tester.pump(const Duration(milliseconds: 1));
        }
        final h = harness!;
        expect(
          h.tunnel.cachedKeys,
          contains((account, device, target, wg)),
        );
        unawaited(h.controller.connect());
        expect(
          await secondsBefore(tester, () => h.tunnel.starts.isNotEmpty),
          limit,
        );
        await tester.pump();
        expect(h.controller.isConnected, isTrue);
        // What was still asked for is kept for the next start.
        if (request != null) {
          expect(h.tunnel.cachedKeys, hasLength(1));
          node.complete();
          await tester.pump(const Duration(seconds: 3));
        }
        expect(h.tunnel.cachedKeys, hasLength(2));
        expect(h.tunnel.starts, hasLength(1));
        await close(tester, h);
      });
    }

    test('unavailable Stealth never becomes a prepared direct start', () async {
      final h = await _preparedHarness(
        preference: ProtocolPreference.stealth,
        prepare: (api, _) =>
            api.availabilityAnswer = const StealthAvailability.unavailable(),
      );
      await h.controller.connect();
      expect(
        h.controller.effectiveProtocolPreference,
        ProtocolPreference.stealth,
      );
      expect(h.controller.notice, isNotNull);
      expect(
        h.tunnel.starts.map((start) => start.$4),
        everyElement(ProtocolPreference.stealth),
      );
      expect(h.tunnel.transportConnections, isEmpty);
      expect(h.tunnel.wireGuardConnections, isEmpty);
      expect(h.tunnel.amneziaConnections, isEmpty);
      expect(h.tunnel.openVpnConnections, isEmpty);
    });
  });
}
