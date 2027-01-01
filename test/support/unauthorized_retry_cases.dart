part of '../app_controller_test.dart';

// A 401 forces one renewal of the access, then the request is sent again.
// Whatever ends the command meanwhile must also end that second sending.
void unauthorizedRetryTests() {
  const refusal = ApiException(statusCode: 401, errorCode: 'unauthorized');

  Future<(_RestoredHarness, _ForcedRenewalStore)> open({
    void Function(_AmneziaApi api, _FakeSessionStore store)? prepare,
  }) async {
    final store = _ForcedRenewalStore()
      ..storedSession = _session('session-a')
      ..deviceIds['user-a'] = 'device-current';
    final api = _AmneziaApi()
      ..profilesByToken['session-a'] = _profile('user-a')
      ..profilesByToken['rotated'] = _profile('user-a')
      ..locationsResult = [_frankfurt, _frankfurt02]
      ..profiles.addAll([VpnProtocol.wireGuard, VpnProtocol.openVpn])
      ..updateDevices()
      ..deviceConfiguration = _wireGuardConfigurationFor('device-current')
      ..openVpnActivation = _openVpnActivation('device-current');
    prepare?.call(api, store);
    final tunnel = _AmneziaTunnel();
    final controller = _controller(
      api: api,
      store: store,
      preferences: _FakePreferences()..selectedLocation = _frankfurt.id,
      tunnel: tunnel,
      migrationDelay: (_) => Future<void>.value(),
    );
    final h = _RestoredHarness(
      api: api,
      store: store,
      tunnel: tunnel,
      controller: controller,
    );
    addTearDown(h.close);
    await controller.initialize();
    await pumpEventQueue();
    return (h, store);
  }

  void refuse(_FakeApi api, ApiException? failure) => api
    ..createOpenVpnFailure = failure
    ..renewOpenVpnFailure = failure
    ..startMigrationFailure = failure
    ..getMigrationFailure = failure
    ..revokeOpenVpnProfileFailure = failure
    ..listDevicesFailure = failure;

  group('a command cancelled while a 401 renews its access', () {
    for (final action in [
      'create',
      'renew',
      'manual renewal',
      'migration',
      'migration follow',
      'release',
      'device list',
    ]) {
      for (final cancelled in [true, false]) {
        test('$action is sent ${cancelled ? 'once' : 'again'} when the user '
            '${cancelled ? 'cancels' : 'waits'}', () async {
          final (h, store) = await open(
            prepare: action != 'migration follow'
                ? null
                : (api, store) => store.migrations['user-a/device-current'] =
                      _locationMigration(
                        status: LocationMigrationStatus.blocked,
                      ),
          );
          if (action == 'migration' || action == 'release') {
            await h.controller.selectLocation(_frankfurt02);
            h.api.migrationStartResult = _locationMigration(
              status: LocationMigrationStatus.blocked,
            );
          }
          if (action == 'release') {
            h.api.registerDeviceFailures.add(
              const ApiException(
                statusCode: 409,
                errorCode: 'device_location_locked',
              ),
            );
          }
          await h.controller.selectProtocol(
            action == 'release' ? VpnProtocol.wireGuard : VpnProtocol.openVpn,
          );
          if (action == 'renew') {
            h.tunnel.openVpnCertificateStatus = OpenVpnCertificateStatus(
              phase: OpenVpnCertificatePhase.expiring,
              notAfter: DateTime.utc(2027, 1, 1),
              renewalPending: false,
            );
          }
          h.api.listDeviceTokens.clear();
          refuse(h.api, refusal);
          if (action != 'device list') h.api.listDevicesFailure = null;
          int sent() => switch (action) {
            'create' => h.api.createOpenVpnCalls.length,
            'renew' || 'manual renewal' => h.api.renewOpenVpnCalls,
            'migration' => h.api.startMigrationCalls.length,
            'migration follow' => h.api.migrationPollCalls.length,
            'release' => h.api.revokeOpenVpnProfileIds.length,
            _ => h.api.listDeviceTokens.length,
          };

          final command = switch (action) {
            'manual renewal' => h.controller.renewOpenVpnProfile(),
            'migration follow' => h.controller.resumeLocationMigration(),
            _ => h.controller.connect(),
          };
          await pumpEventQueue();
          expect(sent(), 1);
          expect(store.refreshing, isTrue);
          expect(h.controller.canCancelConnectionAttempt, isTrue);
          if (cancelled) {
            await h.controller.cancelConnectionAttempt();
            expect(h.controller.isConnecting, isFalse);
          }
          refuse(h.api, null);
          store.release.complete();
          await command;
          await pumpEventQueue();

          // The renewal itself serves the session, not the command.
          expect(h.controller.token, 'rotated');
          expect(h.controller.isSignedIn, isTrue);
          if (cancelled) {
            expect(sent(), 1);
            expect(h.tunnel.openVpnConnections, isEmpty);
            expect(h.tunnel.wireGuardConnections, isEmpty);
            expect(h.tunnel.clearedOpenVpnIdentities, isEmpty);
            if (action == 'migration') expect(h.store.migrations, isEmpty);
          } else {
            expect(sent(), greaterThan(1));
          }
        });
      }
    }

    test('a new command for another location never revives the one it '
        'replaced', () async {
      final (h, store) = await open();
      await h.controller.selectProtocol(VpnProtocol.openVpn);
      h.api.createOpenVpnFailure = refusal;
      final replaced = h.controller.connect();
      await pumpEventQueue();
      expect(h.api.createOpenVpnCalls, hasLength(1));
      expect(store.refreshing, isTrue);
      await h.controller.cancelConnectionAttempt();

      h.api.createOpenVpnFailure = null;
      h.api.listDeviceResults.add(_devices('device-current'));
      h.api.deviceListResult = _devices(
        'device-current',
        location: _frankfurt02,
      );
      await h.controller.selectLocation(_frankfurt02);
      await h.controller.connect();
      expect(h.tunnel.openVpnConnections.single.location.id, _frankfurt02.id);
      expect(h.api.createOpenVpnCalls, hasLength(2));
      store.release.complete();
      await replaced;
      await pumpEventQueue();

      expect(h.api.createOpenVpnCalls, hasLength(2));
      expect(h.tunnel.openVpnConnections, hasLength(1));
      expect(h.controller.selectedLocation?.id, _frankfurt02.id);
    });
  });

  for (final refusedAt in [1, 3]) {
    test('a 401 on device GET $refusedAt shares the three sends with '
        'temporary refusals and keeps the renewed account', () async {
      final (h, store) = await open();
      await h.controller.selectProtocol(VpnProtocol.openVpn);
      h.api.listDeviceTokens.clear();
      var calls = 0;
      h.api.hooks['listDevices'] = () async {
        h.api.listDevicesFailure = ++calls == refusedAt
            ? refusal
            : const ApiException(
                statusCode: 429,
                errorCode: 'rate_limited',
                retryAfterSeconds: 1,
              );
      };
      store.release.complete();
      await h.controller.connect();
      final access = refusedAt == 1 ? 'rotated' : 'session-a';
      expect(h.api.listDeviceTokens, ['session-a', access, access]);
      expect(h.controller.token, 'rotated');
      expect(h.controller.isSignedIn, isTrue);
      expect(h.tunnel.openVpnConnections, isEmpty);
    });
  }

  test('nothing is sent again once the account has signed out', () async {
    final (h, store) = await open();
    h.api.listDevicesFailure = refusal;
    h.api.listDeviceTokens.clear();
    final refreshing = h.controller.refreshDevices();
    await pumpEventQueue();
    expect(store.refreshing, isTrue);
    await h.controller.signOut();
    h.api.listDevicesFailure = null;
    store.release.complete();
    await refreshing;
    await pumpEventQueue();
    expect(h.api.listDeviceTokens, ['session-a']);
  });
}

/// The startup conversion returns an access far from its expiry: only a 401
/// reaches [ensureFreshSession], which waits for [release].
class _ForcedRenewalStore extends _HeldRenewalSessionStore {
  @override
  Future<SessionRenewal> upgradeSession({required String userId}) async =>
      SessionRenewal(renewable: true, session: storedSession!);
}
