part of '../app_controller_test.dart';

class _OfflineStore extends _FakeSessionStore implements PendingAdmissionStore {
  bool pending = false;

  @override
  Future<bool> readStoredSessionIsPendingAdmission() async => pending;
}

/// A personal session native code renews: here, as [outcome] decides.
class _RenewableOfflineStore extends _OfflineStore
    implements SessionRenewalStore {
  Future<SessionRenewal> Function(AuthSession stored) outcome = unreachable;
  int asked = 0;

  static Future<SessionRenewal> unreachable(AuthSession stored) async =>
      throw const SessionRenewalFailure(SessionRenewalError.unavailable);

  @override
  Future<SessionRenewal> ensureFreshSession({
    String? userId,
    bool force = false,
    String? refusedAccessToken,
  }) {
    asked++;
    return outcome(storedSession!);
  }

  @override
  Future<SessionRenewal> upgradeSession({required String userId}) async =>
      SessionRenewal(renewable: true, session: storedSession!);

  @override
  Future<bool> logoutSession({String? userId, String? accessToken}) async =>
      true;
}

class _OfflineTunnel extends _PreparedTunnel implements OfflinePreparedGateway {
  PreparedTarget? target = const PreparedTarget(
    accountId: 'user-a',
    deviceId: 'device-current',
    locationId: 'frankfurt-01',
    locationName: 'Frankfurt 1',
  );
  final reads = <(ProtocolPreference, String?)>[];

  @override
  Future<PreparedTarget?> readPreparedTarget({
    required ProtocolPreference preference,
    String? locationId,
  }) async {
    reads.add((preference, locationId));
    await pause('readPreparedTarget');
    return target;
  }
}

/// A start no server answers, published as native code does: no tunnel is
/// left, and [host] tells whether its VPN host stays (Android 10+).
class _SilentServerTunnel extends _OfflineTunnel {
  _SilentServerTunnel({required this.host});

  final bool host;
  bool silent = true;

  VpnRuntimeState get failure => VpnRuntimeState(
    phase: VpnRuntimePhase.error,
    protocol: VpnProtocol.wireGuard,
    messageCode: 'wireguard_handshake_timeout',
    noTunnelLeft: true,
    hostWithoutTunnel: host,
  );

  @override
  Future<void> connectPreparedProfile({
    required String accountId,
    required String deviceId,
    required String locationId,
    required ProtocolPreference preference,
  }) async {
    if (!silent) {
      return super.connectPreparedProfile(
        accountId: accountId,
        deviceId: deviceId,
        locationId: locationId,
        preference: preference,
      );
    }
    starts.add((accountId, deviceId, locationId, preference));
    emitState(failure);
    await Future<void>(() {});
    throw const NativeVpnException('wireguard_handshake_timeout');
  }
}

/// Says « connected », as native code does, before it answers the start.
class _UnansweredTunnel extends _OfflineTunnel {
  final answered = Completer<void>();

  @override
  Future<void> connectPreparedProfile({
    required String accountId,
    required String deviceId,
    required String locationId,
    required ProtocolPreference preference,
  }) async {
    await super.connectPreparedProfile(
      accountId: accountId,
      deviceId: deviceId,
      locationId: locationId,
      preference: preference,
    );
    await answered.future;
  }
}

void offlineRestoreTests() {
  const account = 'user-a';
  const device = 'device-current';
  const location = 'frankfurt-01';
  const offline = ApiNetworkException(stage: 'dns');

  Future<_RestoredHarness> restore(
    _OfflineTunnel tunnel, {
    ProtocolPreference? preference,
    String? selected = location,
    ApiFailure failure = offline,
    _OfflineStore? store,
    void Function(_OfflineStore)? prepare,
    FutureOr<void> Function(_RestoredHarness)? launching,
    _FakePreferences? preferences,
  }) async {
    tunnel
      ..keepEntries(device)
      ..stateDuringStart = VpnRuntimeState(
        phase: VpnRuntimePhase.connected,
        protocol: preference?.engine ?? VpnProtocol.amneziaWg,
        transport: preference == ProtocolPreference.stealth
            ? VpnTransport.stealth
            : VpnTransport.direct,
        locationId: location,
        locationName: 'Frankfurt 1',
      );
    final offlineStore = store ?? _OfflineStore();
    final h = await _restoredHarness(
      events: [],
      withTunnel: tunnel,
      withStore: offlineStore,
      preferences: (preferences ?? _FakePreferences())
        ..selectedLocation = selected
        ..selectedProtocol = preference?.storageValue,
      prepare: (api, _, _) {
        api.hooks['me'] = () async => throw failure;
        api.locationsFailure = offline;
        prepare?.call(offlineStore);
      },
      launching: launching,
    );
    // Launched in simulated time, it is closed within its test.
    if (launching == null) addTearDown(h.close);
    return h;
  }

  group('Cold offline restoration', () {
    for (final preference in [
      ProtocolPreference.automatic,
      ProtocolPreference.wireGuard,
      ProtocolPreference.amneziaWg,
      ProtocolPreference.stealth,
    ]) {
      test(
        'keeps ${preference.name} and retries /me only after proof',
        () async {
          final tunnel = _OfflineTunnel();
          final h = await restore(
            tunnel,
            preference: preference == ProtocolPreference.automatic
                ? null
                : preference,
          );
          expect(h.controller.isSignedIn, isFalse);
          expect(h.controller.profile, isNull);
          expect(h.controller.hasPendingAccountRestoration, isTrue);
          expect(
            h.controller.offlinePreparedTarget?.locationName,
            'Frankfurt 1',
          );
          expect(tunnel.reads.first, (preference, location));
          expect(tunnel.starts, isEmpty);
          expect(tunnel.permissionCalls, 0);
          h.api.hooks['me'] = () async {
            expect(tunnel.starts, [(account, device, location, preference)]);
            expect(h.controller.isSignedIn, isFalse);
          };
          h.api.locationsFailure = null;
          await h.controller.connectOfflinePrepared();
          await pumpEventQueue();
          expect(tunnel.permissionCalls, 1);
          expect(h.api.meTokens, ['session-a']);
          expect(h.controller.isSignedIn, isTrue);
          expect(h.controller.currentDeviceId, device);
          expect(h.controller.isConnected, isTrue);
          expect(h.controller.offlinePreparedTarget, isNull);
          expect(h.api.registerDeviceCalls, isEmpty);
          expect(h.api.startMigrationCalls, isEmpty);
          expect(h.api.createOpenVpnCalls, isEmpty);
          expect(tunnel.wireGuardConnections, isEmpty);
          expect(tunnel.amneziaConnections, isEmpty);
          expect(tunnel.openVpnConnections, isEmpty);
        },
      );
    }

    test(
      'a second API failure keeps the live tunnel and pending account',
      () async {
        final tunnel = _OfflineTunnel();
        final h = await restore(tunnel, selected: null);
        expect(tunnel.reads.first, (ProtocolPreference.automatic, null));
        await h.controller.connectOfflinePrepared();
        expect(h.controller.isConnected, isTrue);
        expect(h.controller.hasPendingAccountRestoration, isTrue);
        expect(h.controller.profile, isNull);
        await h.controller.connectOfflinePrepared();
        expect(tunnel.starts, hasLength(1));
        expect(tunnel.disconnectCalls, 0);
      },
    );

    test('an unexpected failure is recorded for the diagnostics', () async {
      final tunnel = _OfflineTunnel()
        ..keepEntries(device)
        ..hooks['requestVpnPermission'] = () async => throw StateError('test');
      final controller = VpnAppController(
        api: _FakeApi()
          ..hooks['me'] = () async {
            throw offline;
          }
          ..locationsFailure = offline,
        sessionStore: _OfflineStore()
          ..tunnel = tunnel
          ..storedSession = _session('session-a')
          ..deviceIds[account] = device,
        preferences: _FakePreferences()..selectedLocation = location,
        tunnel: tunnel,
        diagnostics: DiagnosticService(
          transport: _DiagnosticTransport(),
          baseUri: Uri.parse('https://synthetic.invalid/'),
          scheduleRetries: false,
        )..setMetadata(const {'app_version': '2.3.4'}),
      );
      addTearDown(() async {
        controller.dispose();
        await tunnel.close();
      });
      await controller.initialize();
      await controller.connectOfflinePrepared();
      expect(tunnel.starts, isEmpty);
      expect(controller.tunnelState.messageCode, 'tunnel_start_failed');
      expect(controller.notice?.arguments['code'], 'tunnel_start_unexpected');

      await controller.runDiagnostics(sendReport: false);
      final events =
          controller.diagnosticReport!.toJson()['events'] as List<Object?>;
      expect(
        events.map((event) => (event! as Map)['code']),
        contains('tunnel_start_unexpected'),
      );
      expect(
        controller.notice?.diagnosticCode,
        'APP-CONNECT · tunnel_start_unexpected',
      );
    });

    test('a failed handshake never retries /me or changes protocol', () async {
      final tunnel = _OfflineTunnel()
        ..publishRefusals = true
        ..cachedFailure = const NativeVpnException('stealth_handshake_timeout');
      final h = await restore(tunnel, preference: ProtocolPreference.stealth);
      h.api.hooks.remove('me');
      await h.controller.connectOfflinePrepared();
      expect(tunnel.starts, [
        (account, device, location, ProtocolPreference.stealth),
      ]);
      expect(h.api.meTokens, isEmpty);
      expect(h.controller.isConnected, isFalse);
      expect(h.controller.hasPendingAccountRestoration, isTrue);
      expect(tunnel.openVpnConnections, isEmpty);
      expect(tunnel.wireGuardConnections, isEmpty);
    });

    test(
      'a defect of the client offers nothing and keeps the account',
      () async {
        final tunnel = _OfflineTunnel();
        final h = await restore(
          tunnel,
          failure: const ApiNetworkException(stage: 'client'),
        );
        expect(tunnel.reads, isEmpty);
        expect(h.controller.offlinePreparedTarget, isNull);
        expect(h.controller.hasPendingAccountRestoration, isTrue);

        // The network failing next is offered as usual.
        h.api.hooks['me'] = () async => throw offline;
        await h.controller.retryAccountRestoration();
        expect(h.controller.offlinePreparedTarget, isNotNull);

        // And a defect after it withdraws the offer, not the account.
        h.api.hooks['me'] = () async =>
            throw const ApiNetworkException(stage: 'client');
        await h.controller.retryAccountRestoration();
        expect(h.controller.offlinePreparedTarget, isNull);
        expect(h.controller.hasPendingAccountRestoration, isTrue);
        expect(tunnel.starts, isEmpty);
      },
    );

    group('of a renewable account', () {
      AuthSession access(Duration left, [String token = 'session-a']) =>
          AuthSession(
            accessToken: token,
            expiresAt: DateTime.now().toUtc().add(left),
          );

      // An hour after the last launch, only its renewal outlives the access.
      for (final left in const [Duration(minutes: 2), Duration(minutes: -30)]) {
        test(
          'offers the prepared node without network (access: $left)',
          () async {
            final tunnel = _OfflineTunnel();
            final store = _RenewableOfflineStore();
            final h = await restore(
              tunnel,
              store: store,
              prepare: (store) => store.storedSession = access(left),
            );
            expect(store.asked, 1);
            expect(h.controller.hasPendingAccountRestoration, isTrue);
            expect(
              h.controller.offlinePreparedTarget?.locationName,
              'Frankfurt 1',
            );
            await h.controller.retryAccountRestoration();
            expect(
              h.controller.offlinePreparedTarget?.locationName,
              'Frankfurt 1',
            );
            expect(h.store.clearSessionCalls, 0);
            expect(tunnel.starts, isEmpty);

            // The tunnel up, the renewal and the account go through it.
            store.outcome = (_) async => SessionRenewal(
              renewable: true,
              session: store.storedSession = access(
                const Duration(hours: 1),
                'session-renewed',
              ),
            );
            h.api
              ..profilesByToken['session-renewed'] = _profile(account)
              ..locationsFailure = null
              ..hooks.remove('me');
            await h.controller.connectOfflinePrepared();
            await pumpEventQueue();
            expect(tunnel.starts, [
              (account, device, location, ProtocolPreference.automatic),
            ]);
            expect(h.controller.isConnected, isTrue);
            expect(h.controller.isSignedIn, isTrue);
          },
        );
      }

      test('keeps the offer once its access expires', () async {
        final h = await restore(
          _OfflineTunnel(),
          store: _RenewableOfflineStore(),
          prepare: (store) =>
              store.storedSession = access(const Duration(milliseconds: 300)),
        );
        expect(h.controller.offlinePreparedTarget, isNotNull);
        await Future<void>.delayed(const Duration(milliseconds: 350));
        expect(h.controller.offlinePreparedTarget, isNotNull);
      });

      test('withdraws it with the access of a classic session', () async {
        final h = await restore(
          _OfflineTunnel(),
          store: _RenewableOfflineStore()
            ..outcome = (stored) async =>
                SessionRenewal(renewable: false, session: stored),
          prepare: (store) =>
              store.storedSession = access(const Duration(milliseconds: 300)),
        );
        expect(h.controller.offlinePreparedTarget, isNotNull);
        await Future<void>.delayed(const Duration(milliseconds: 350));
        expect(h.controller.offlinePreparedTarget, isNull);
      });

      test('offers nothing once the service answered the renewal', () async {
        final tunnel = _OfflineTunnel();
        final store = _RenewableOfflineStore();
        final h = await restore(
          tunnel,
          store: store,
          prepare: (store) =>
              store.storedSession = access(const Duration(minutes: -30)),
        );
        expect(h.controller.offlinePreparedTarget, isNotNull);
        store.outcome = (_) async => throw const SessionRenewalFailure(
          SessionRenewalError.unavailable,
          retryAfterSeconds: 30,
        );
        await h.controller.retryAccountRestoration();
        expect(h.controller.hasPendingAccountRestoration, isTrue);
        expect(h.controller.offlinePreparedTarget, isNull);
        await h.controller.connectOfflinePrepared();
        expect(tunnel.starts, isEmpty);
      });

      for (final reason in ['refused', 'classic']) {
        test('offers nothing for an ended session ($reason)', () async {
          final tunnel = _OfflineTunnel();
          final store = _RenewableOfflineStore()
            ..outcome = (stored) async => reason == 'classic'
                ? SessionRenewal(renewable: false, session: stored)
                : throw const SessionRenewalFailure(
                    SessionRenewalError.refreshExpired,
                  );
          final h = await restore(
            tunnel,
            store: store,
            prepare: (store) =>
                store.storedSession = access(const Duration(minutes: -30)),
          );
          expect(h.controller.offlinePreparedTarget, isNull);
          expect(h.controller.hasPendingAccountRestoration, isFalse);
          expect(tunnel.reads, isEmpty);
        });
      }

      // As long as any connection that does not need the service waits for it.
      testWidgets('a silent network offers it after 5 s', (tester) async {
        final tunnel = _OfflineTunnel();
        final store = _RenewableOfflineStore()
          ..outcome = (_) => Completer<SessionRenewal>().future;
        late final VpnAppController controller;
        var restored = false;
        unawaited(
          restore(
            tunnel,
            store: store,
            prepare: (store) =>
                store.storedSession = access(const Duration(minutes: -30)),
            launching: (h) => controller = h.controller,
          ).then((_) => restored = true),
        );
        await tester.pump(const Duration(seconds: 4));
        expect(controller.offlinePreparedTarget, isNull);
        await tester.pump(const Duration(seconds: 2));
        await tester.pump();
        expect(controller.offlinePreparedTarget, isNotNull);
        // The renewal is still waited for, as long as before.
        expect(controller.isInitializing, isTrue);
        await tester.pump(const Duration(seconds: 18));
        expect(restored, isFalse);
        await tester.pump(const Duration(seconds: 2));
        await tester.pump();
        expect(restored, isTrue);
        expect(controller.offlinePreparedTarget, isNotNull);
        expect(controller.hasPendingAccountRestoration, isTrue);
        expect(store.asked, 1);
        controller.dispose();
      });

      testWidgets('a storage refused after the offer takes it off the screen '
          'and says why', (tester) async {
        final tunnel = _OfflineTunnel();
        final answer = Completer<SessionRenewal>();
        final store = _RenewableOfflineStore()..outcome = (_) => answer.future;
        late final VpnAppController controller;
        unawaited(
          restore(
            tunnel,
            store: store,
            prepare: (store) =>
                store.storedSession = access(const Duration(minutes: -30)),
            launching: (h) {
              controller = h.controller;
              h.api.hooks['locations'] = () => Completer<void>().future;
            },
          ),
        );
        await tester.pump();
        await tester.pumpWidget(
          FuzeVpnApp(controller: controller, autoInitialize: false),
        );
        final connect = find.byKey(const ValueKey('restoration-connect-vpn'));
        await tester.pump(const Duration(seconds: 6));
        await tester.pump();
        expect(connect, findsOneWidget);
        answer.completeError(
          const NativeVpnException('secure_storage_read_failed'),
        );
        await tester.pump(const Duration(seconds: 1));
        await tester.pump();
        expect(controller.offlinePreparedTarget, isNull);
        expect(controller.notice, isNotNull);
        expect(connect, findsNothing);
        await tester.pumpWidget(const SizedBox.shrink());
        controller.dispose();
        await tester.pump(const Duration(seconds: 60));
      });

      // The renewal still owns the session: a start asked for meanwhile runs
      // from it, never past its refusal.
      for (final refused in [false, true]) {
        testWidgets('a start during a silent renewal '
            '(refused: $refused)', (tester) async {
          final tunnel = _OfflineTunnel();
          final answer = Completer<SessionRenewal>();
          final store = _RenewableOfflineStore()
            ..outcome = (_) => answer.future;
          late final _RestoredHarness h;
          unawaited(
            restore(
              tunnel,
              store: store,
              prepare: (store) =>
                  store.storedSession = access(const Duration(minutes: -30)),
              launching: (harness) {
                harness.api.hooks.remove('me');
                harness.api.locationsFailure = null;
                h = harness;
              },
            ),
          );
          await tester.pump(const Duration(seconds: 6));
          await tester.pump();
          final permission = Completer<void>();
          tunnel.hooks['requestVpnPermission'] = () => permission.future;
          unawaited(h.controller.connectOfflinePrepared());
          await tester.pump(const Duration(seconds: 1));
          expect(h.controller.isConnecting, isTrue);

          if (refused) {
            answer.completeError(
              const SessionRenewalFailure(SessionRenewalError.refreshExpired),
            );
          } else {
            store.storedSession = access(const Duration(hours: 1));
            answer.complete(
              SessionRenewal(renewable: true, session: store.storedSession!),
            );
          }
          await tester.pump(const Duration(seconds: 1));
          expect(tunnel.starts, isEmpty);
          permission.complete();
          await tester.pump(const Duration(seconds: 1));
          await tester.pump();
          expect(tunnel.starts, hasLength(refused ? 0 : 1));
          expect(h.controller.isConnected, !refused);
          expect(h.controller.isConnecting, isFalse);
          expect(h.controller.isSignedIn, !refused);
          expect(h.controller.hasPendingAccountRestoration, isFalse);
          expect(h.controller.isInitializing, isFalse);
          expect(store.asked, 1);
          h.controller.dispose();
          unawaited(tunnel.close());
          await tester.pump(const Duration(seconds: 60));
        });
      }

      testWidgets('a failed start keeps its reason once a silent renewal gives '
          'up', (tester) async {
        final tunnel = _SilentServerTunnel(host: false);
        final store = _RenewableOfflineStore()
          ..outcome = (_) => Completer<SessionRenewal>().future;
        late final VpnAppController controller;
        unawaited(
          restore(
            tunnel,
            store: store,
            prepare: (store) =>
                store.storedSession = access(const Duration(minutes: -30)),
            launching: (h) => controller = h.controller,
          ),
        );
        await tester.pump(const Duration(seconds: 6));
        await tester.pump();
        unawaited(controller.connectOfflinePrepared());
        await tester.pump(const Duration(seconds: 1));
        final reason = controller.notice;
        expect(reason?.arguments['code'], 'wireguard_handshake_timeout');
        await tester.pump(const Duration(seconds: 20));
        await tester.pump();
        expect(controller.isInitializing, isFalse);
        expect(controller.hasPendingAccountRestoration, isTrue);
        expect(controller.notice, same(reason));
        controller.dispose();
        unawaited(tunnel.close());
        await tester.pump(const Duration(seconds: 60));
      });

      test('a retry shows its progress and is sent once', () async {
        final store = _RenewableOfflineStore();
        final h = await restore(
          _OfflineTunnel(),
          store: store,
          prepare: (store) =>
              store.storedSession = access(const Duration(minutes: -30)),
        );
        final answer = Completer<SessionRenewal>();
        store.outcome = (_) => answer.future;
        final restoring = <bool>[];
        h.controller.addListener(
          () => restoring.add(h.controller.isRestoringAccount),
        );
        final retry = h.controller.retryAccountRestoration();
        expect(restoring, [true]);
        expect(h.controller.offlinePreparedTarget, isNull);
        await h.controller.retryAccountRestoration();
        await pumpEventQueue();
        expect(store.asked, 2);
        answer.completeError(
          const SessionRenewalFailure(SessionRenewalError.unavailable),
        );
        await retry;
        expect(restoring.last, isFalse);
        expect(h.controller.isRestoringAccount, isFalse);
        expect(h.controller.offlinePreparedTarget, isNotNull);
      });
    });

    // The answer says nothing against the account: only that it cannot be
    // read now, as when the network fails at the next try.
    for (final (status, code) in [
      (503, 'service_unavailable'),
      (500, 'server_error'),
      (429, 'rate_limited'),
    ]) {
      test('a $status of the service offers nothing itself, and leaves the '
          'offer to a later network failure', () async {
        final tunnel = _OfflineTunnel();
        final h = await restore(
          tunnel,
          failure: ApiException(statusCode: status, errorCode: code),
        );
        expect(tunnel.reads, isEmpty);
        expect(h.controller.offlinePreparedTarget, isNull);
        expect(h.controller.hasPendingAccountRestoration, isTrue);
        h.api.hooks['me'] = () async => throw offline;
        await h.controller.retryAccountRestoration();
        expect(h.controller.offlinePreparedTarget, isNotNull);
        // And it withdraws an offer already made, for that answer only.
        h.api.hooks['me'] = () async =>
            throw ApiException(statusCode: status, errorCode: code);
        await h.controller.retryAccountRestoration();
        expect(h.controller.offlinePreparedTarget, isNull);
        await h.controller.connectOfflinePrepared();
        expect(tunnel.starts, isEmpty);
      });
    }

    test('a subsequent account refusal withdraws the local action', () async {
      final tunnel = _OfflineTunnel();
      final h = await restore(tunnel);
      expect(h.controller.offlinePreparedTarget, isNotNull);
      h.api.hooks['me'] = () async => throw const ApiException(
        statusCode: 403,
        errorCode: 'subscription_required',
      );
      await h.controller.retryAccountRestoration();
      expect(h.controller.offlinePreparedTarget, isNull);
      await h.controller.connectOfflinePrepared();
      expect(tunnel.starts, isEmpty);
      // For good: no failure of the network brings it back.
      if (h.controller.hasPendingAccountRestoration) {
        h.api.hooks['me'] = () async => throw offline;
        await h.controller.retryAccountRestoration();
        expect(h.controller.offlinePreparedTarget, isNull);
      }
    });

    for (final reason in [
      'OpenVPN',
      'unbound session',
      'expired',
      'subscription refused',
      'missing',
      'wrong location',
      'other device',
      'migration',
      'revocation',
    ]) {
      test('does not start a prepared profile for $reason', () async {
        final tunnel = _OfflineTunnel();
        if (reason == 'missing') tunnel.target = null;
        if (reason == 'revocation') {
          tunnel.pendingRevocation = OpenVpnRevocationResult(
            accountId: account,
            deviceId: device,
            csrSha256: sha256
                .convert(utf8.encode(tunnel.openVpnCsr))
                .toString(),
          );
        }
        final h = await restore(
          tunnel,
          selected: reason == 'wrong location' ? 'frankfurt-02' : location,
          preference: reason == 'OpenVPN' ? ProtocolPreference.openVpn : null,
          failure: reason == 'subscription refused'
              ? const ApiException(
                  statusCode: 403,
                  errorCode: 'subscription_required',
                )
              : offline,
          prepare: (store) {
            if (reason == 'unbound session') store.pending = true;
            if (reason == 'expired') {
              store.storedSession = AuthSession(
                accessToken: 'session-a',
                expiresAt: DateTime.utc(2000),
              );
            }
            if (reason == 'other device') {
              store.deviceIds[account] = 'replacement';
            }
            if (reason == 'migration') {
              store.migrations['$account/$device'] = _locationMigration(
                status: LocationMigrationStatus.draining,
              );
            }
          },
        );
        expect(h.controller.offlinePreparedTarget, isNull);
        await h.controller.connectOfflinePrepared();
        expect(tunnel.preparedTunnelRequests, isEmpty);
        expect(tunnel.permissionCalls, 0);
        expect(tunnel.starts, isEmpty);
        expect(tunnel.openVpnConnections, isEmpty);
      });
    }

    for (final reason in [
      'permission',
      'disclosure',
      'different session',
      'removed profile',
    ]) {
      test('checks $reason again before starting', () async {
        final tunnel = _OfflineTunnel();
        final h = await restore(tunnel);
        expect(h.controller.offlinePreparedTarget, isNotNull);
        tunnel.hooks['requestVpnPermission'] = () async {
          if (reason == 'permission') tunnel.permissionGranted = false;
          if (reason == 'disclosure') throw const VpnDisclosureCancelled();
          if (reason == 'different session') {
            h.store.storedSession = _session('session-b');
          }
          if (reason == 'removed profile') tunnel.target = null;
        };
        await h.controller.connectOfflinePrepared();
        expect(h.controller.isConnecting, isFalse);
        expect(h.controller.isSignedIn, isFalse);
        expect(tunnel.starts, isEmpty);
        expect(h.api.meTokens, isEmpty);
      });
    }

    for (final logout in [false, true]) {
      test('cancels a pending permission (logout=$logout)', () async {
        final tunnel = _OfflineTunnel();
        final h = await restore(tunnel);
        expect(h.controller.offlinePreparedTarget, isNotNull);
        final entered = Completer<void>();
        final release = Completer<void>();
        tunnel.hooks['requestVpnPermission'] = () {
          entered.complete();
          return release.future;
        };
        final connecting = h.controller.connectOfflinePrepared();
        await entered.future.timeout(const Duration(seconds: 3));
        await h.controller.connectOfflinePrepared();
        h.api.hooks.remove('me');
        await h.controller.retryAccountRestoration();
        expect(h.api.meTokens, isEmpty);
        if (logout) {
          await h.controller.signOut();
        } else {
          await h.controller.requestUserDisconnect();
        }
        release.complete();
        await connecting;
        expect(tunnel.starts, isEmpty);
        expect(h.controller.isConnecting, isFalse);
        expect(h.controller.isSignedIn, isFalse);
        if (logout) expect(h.controller.offlinePreparedTarget, isNull);
      });
    }

    testWidgets('offers the prepared node on the restoration page', (
      tester,
    ) async {
      final tunnel = _OfflineTunnel();
      final h = await tester.runAsync(() => restore(tunnel));
      await tester.pumpWidget(
        FuzeVpnApp(controller: h!.controller, autoInitialize: false),
      );
      await tester.pumpAndSettle();
      final connect = find.byKey(const ValueKey('restoration-connect-vpn'));
      expect(connect, findsOneWidget);
      expect(find.textContaining('Frankfurt 1'), findsOneWidget);
      await tester.ensureVisible(connect);
      await tester.tap(connect);
      await tester.pumpAndSettle();
      expect(tunnel.starts, [
        (account, device, location, ProtocolPreference.automatic),
      ]);
      expect(
        find.byKey(const ValueKey('restoration-disconnect-vpn')),
        findsOneWidget,
      );
      expect(connect, findsNothing);
      expect(tester.takeException(), isNull);
      await tester.pumpWidget(const SizedBox.shrink());
    });

    // The start is the only way to connect while the service is out of reach:
    // the stop of a VPN host kept without a tunnel comes beside it.
    for (final bool host in [false, true]) {
      testWidgets('a start no server answered can be tried again '
          '(VPN host kept: $host)', (tester) async {
        final tunnel = _SilentServerTunnel(host: host);
        final h = await tester.runAsync(() => restore(tunnel));
        await tester.pumpWidget(
          FuzeVpnApp(controller: h!.controller, autoInitialize: false),
        );
        await tester.pumpAndSettle();
        final connect = find.byKey(const ValueKey('restoration-connect-vpn'));
        final retry = find.byKey(const ValueKey('retry-account-restoration'));
        for (final button in [connect, retry]) {
          await tester.ensureVisible(button);
          await tester.tap(button);
          await tester.pumpAndSettle();
          expect(tunnel.starts, hasLength(1));
          expect(connect, findsOneWidget);
          expect(
            find.byKey(const ValueKey('restoration-disconnect-vpn')),
            host ? findsOneWidget : findsNothing,
          );
        }
        tunnel.silent = false;
        await tester.ensureVisible(connect);
        await tester.tap(connect);
        await tester.pumpAndSettle();
        expect(tunnel.starts, hasLength(2));
        expect(h.controller.isConnected, isTrue);
        expect(connect, findsNothing);
        await tester.pumpWidget(const SizedBox.shrink());
      });

      test('the app opened on that error offers the prepared node '
          '(VPN host kept: $host)', () async {
        final tunnel = _SilentServerTunnel(host: host);
        tunnel.state = tunnel.failure;
        final h = await restore(tunnel);
        expect(h.controller.canStopHostWithoutTunnel, host);
        expect(h.controller.offlinePreparedTarget, isNotNull);
      });
    }

    test('an error that may leave a tunnel offers no other start', () async {
      final tunnel = _OfflineTunnel()
        ..state = const VpnRuntimeState(
          phase: VpnRuntimePhase.error,
          messageCode: 'tunnel_stop_failed',
        );
      final h = await restore(tunnel);
      expect(h.controller.offlinePreparedTarget, isNull);
      await h.controller.connectOfflinePrepared();
      expect(tunnel.starts, isEmpty);
    });
  });

  // The service does not refuse: it says nothing. It then holds back the
  // account alone, for as long as its requests last.
  group('Silent service', () {
    /// The app being opened on [tunnel]: /me answers when the completer does,
    /// or fails after twenty seconds; so does the catalogue, unless it stays
    /// [catalogueSilent] or waits for [catalogue]. The app is [shown] from the
    /// start, as on a phone. The
    /// device list answers at once, or like a network lost with each start when
    /// [devicesNeedTunnel].
    Future<(_RestoredHarness, Completer<void>)> launch(
      WidgetTester tester,
      _OfflineTunnel tunnel, {
      bool catalogueSilent = false,
      Completer<void>? catalogue,
      bool devicesNeedTunnel = false,
      Future<void> Function()? onDeviceSend,
      ApiFailure? deviceFailure,
      bool shown = false,
      ProtocolPreference? preference,
      _FakePreferences? preferences,
    }) async {
      final answer = Completer<void>();
      final mounted = Completer<void>();
      Future<void> silence([Completer<void>? other]) =>
          (other ?? answer).future.timeout(
            const Duration(seconds: 20),
            onTimeout: () =>
                throw const ApiNetworkException(code: 'network_timeout'),
          );
      late final _RestoredHarness harness;
      unawaited(
        restore(
          tunnel,
          preference: preference,
          preferences: preferences,
          launching: (h) {
            h.api.hooks['me'] = silence;
            h.api.hooks['locations'] = () =>
                silence(catalogueSilent ? Completer<void>() : catalogue);
            h.api.locationsFailure = null;
            h.api.listDevicesFailure = deviceFailure;
            if (onDeviceSend != null) {
              h.api.hooks['listDevices'] = onDeviceSend;
            }
            if (devicesNeedTunnel) {
              h.api.hooks['listDevices'] = () async {
                if (!h.controller.isConnected) await Completer<void>().future;
              };
            }
            harness = h;
            return mounted.future;
          },
        ),
      );
      await tester.pump();
      if (shown) {
        await tester.pumpWidget(
          FuzeVpnApp(controller: harness.controller, autoInitialize: false),
        );
      }
      mounted.complete();
      await tester.pump();
      return (harness, answer);
    }

    Future<void> wait(WidgetTester tester, int seconds) async {
      await tester.pump();
      for (var second = 0; second < seconds; second++) {
        await tester.pump(const Duration(seconds: 1));
      }
      await tester.pump();
    }

    /// Within the test: no timer may outlive it.
    Future<void> close(WidgetTester tester, _RestoredHarness h) async {
      h.controller.dispose();
      unawaited(h.tunnel.close());
      await tester.pump(const Duration(seconds: 60));
    }

    void answers(_RestoredHarness h) => h.api.hooks
      ..remove('me')
      ..remove('locations');

    testWidgets('offers the prepared node after 5 s, and asks again through '
        'it once the first request gave up', (tester) async {
      final tunnel = _OfflineTunnel();
      final (h, _) = await launch(tester, tunnel);
      await wait(tester, 4);
      expect(h.controller.offlinePreparedTarget, isNull);
      await wait(tester, 2);
      expect(h.controller.offlinePreparedTarget?.locationName, 'Frankfurt 1');
      expect(h.controller.isInitializing, isTrue);
      expect(tunnel.starts, isEmpty);
      expect(tunnel.permissionCalls, 0);

      unawaited(h.controller.connectOfflinePrepared());
      await wait(tester, 1);
      expect(tunnel.starts, [
        (account, device, location, ProtocolPreference.automatic),
      ]);
      expect(h.controller.isConnected, isTrue);
      expect(h.controller.isConnecting, isFalse);
      expect(h.controller.isSignedIn, isFalse);
      expect(h.controller.offlinePreparedTarget, isNull);

      answers(h);
      expect(h.api.meTokens, isEmpty);
      await wait(tester, 14);
      expect(h.api.meTokens, ['session-a']);
      expect(h.controller.isSignedIn, isTrue);
      expect(h.controller.isInitializing, isFalse);
      expect(h.controller.isConnected, isTrue);
      expect(h.controller.notice, isNull);
      expect(tunnel.starts, hasLength(1));
      expect(tunnel.disconnectCalls, 0);
      await close(tester, h);
    });

    testWidgets('offers nothing before 5 s', (tester) async {
      final tunnel = _OfflineTunnel();
      final (h, answer) = await launch(tester, tunnel);
      await wait(tester, 4);
      answer.complete();
      await wait(tester, 3);
      expect(h.controller.isSignedIn, isTrue);
      expect(h.controller.offlinePreparedTarget, isNull);
      expect(tunnel.reads, isEmpty);
      expect(tunnel.starts, isEmpty);
      await close(tester, h);
    });

    testWidgets('a late answer keeps the devices read before the offer', (
      tester,
    ) async {
      final tunnel = _OfflineTunnel();
      final (h, answer) = await launch(tester, tunnel);
      await wait(tester, 6);
      expect(h.controller.offlinePreparedTarget, isNotNull);
      expect(h.api.listDeviceTokens, ['session-a']);
      var readAgain = false;
      h.api.hooks['listDevices'] = () {
        readAgain = true;
        return Completer<void>().future;
      };
      answer.complete();
      await wait(tester, 1);
      expect(readAgain, isFalse);
      expect(h.controller.isSignedIn, isTrue);
      expect(h.controller.isInitializing, isFalse);
      expect(h.controller.currentDevice?.deviceId, device);
      expect(h.controller.offlinePreparedTarget, isNull);
      await h.controller.connectOfflinePrepared();
      expect(tunnel.starts, isEmpty);
      await close(tester, h);
    });

    testWidgets('an answer during that start waits for its end', (
      tester,
    ) async {
      final tunnel = _OfflineTunnel();
      final (h, answer) = await launch(tester, tunnel);
      await wait(tester, 6);
      final permission = Completer<void>();
      tunnel.hooks['requestVpnPermission'] = () => permission.future;
      unawaited(h.controller.connectOfflinePrepared());
      await wait(tester, 1);
      answer.complete();
      await wait(tester, 2);
      expect(h.controller.isConnecting, isTrue);
      expect(h.controller.isSignedIn, isFalse);
      permission.complete();
      await wait(tester, 1);
      expect(tunnel.starts, hasLength(1));
      expect(h.controller.isConnected, isTrue);
      expect(h.controller.isConnecting, isFalse);
      expect(h.controller.isSignedIn, isTrue);
      expect(h.api.meTokens, ['session-a']);
      expect(h.api.listDeviceTokens, ['session-a']);
      expect(h.controller.currentDevice?.deviceId, device);
      expect(h.controller.notice, isNull);
      expect(tunnel.disconnectCalls, 0);
      await close(tester, h);
    });

    testWidgets('the offer leaves the screen as soon as the service answers, '
        'even if the devices stay silent', (tester) async {
      final tunnel = _OfflineTunnel();
      final (h, answer) = await launch(
        tester,
        tunnel,
        devicesNeedTunnel: true,
        shown: true,
      );
      final connect = find.byKey(const ValueKey('restoration-connect-vpn'));
      await wait(tester, 6);
      expect(connect, findsOneWidget);
      var readAgain = false;
      h.api.hooks['listDevices'] = () async {
        readAgain = true;
      };
      answer.complete();
      await wait(tester, 1);
      expect(readAgain, isFalse);
      expect(h.controller.offlinePreparedTarget, isNull);
      expect(connect, findsNothing);
      await close(tester, h);
    });

    for (final cancelled in [false, true]) {
      testWidgets('a later offline start reads its own device list when '
          'the first start stopped after /me failed (cancel: $cancelled)', (
        tester,
      ) async {
        final tunnel = _OfflineTunnel();
        final (h, answer) = await launch(
          tester,
          tunnel,
          deviceFailure: cancelled
              ? const ApiException(statusCode: 403, errorCode: 'forbidden')
              : null,
        );
        await wait(tester, 6);
        expect(h.api.listDeviceTokens, ['session-a']);
        final permission = Completer<void>();
        tunnel.hooks['requestVpnPermission'] = () => permission.future;
        tunnel.permissionGranted = cancelled;
        unawaited(h.controller.connectOfflinePrepared());
        await wait(tester, 1);
        expect(h.controller.isConnecting, isTrue);
        answers(h);
        answer.completeError(const ApiNetworkException(stage: 'http'));
        await wait(tester, 1);
        expect(h.controller.isRestoringAccount, isFalse);
        expect(h.controller.isConnecting, isTrue);
        if (cancelled) {
          await h.controller.cancelConnectionAttempt();
        } else {
          permission.complete();
        }
        await wait(tester, 2);
        expect(h.controller.offlinePreparedTarget, isNotNull);
        tunnel.hooks.remove('requestVpnPermission');
        tunnel.permissionGranted = true;
        h.api
          ..listDevicesFailure = null
          ..deviceListResult = _devices(device, location: _frankfurt02);
        unawaited(h.controller.connectOfflinePrepared());
        await wait(tester, 1);
        if (cancelled) permission.complete();
        await wait(tester, 1);
        expect(h.controller.isConnected, isTrue);
        expect(h.controller.isSignedIn, isTrue);
        expect(h.api.listDeviceTokens, ['session-a', 'session-a']);
        expect(h.controller.currentDevice?.location?.id, _frankfurt02.id);
        await close(tester, h);
      });
    }

    for (final loseBeforeStorage in [false, true]) {
      testWidgets('a device GET lost after five seconds is recovered '
          '(lost before migration read completed: $loseBeforeStorage)', (
        tester,
      ) async {
        final pending = Completer<void>();
        final storage = Completer<void>();
        var sends = 0;
        var reading = false;
        final (h, answer) = await launch(
          tester,
          _OfflineTunnel(),
          onDeviceSend: () async {
            if (++sends == 1) await pending.future;
          },
        );
        h.store.hooks['readLocationMigration'] = () {
          reading = true;
          return storage.future;
        };
        Future<void> loseFirstRead() async {
          pending.completeError(const ApiNetworkException(stage: 'http'));
          await tester.pump();
        }

        answer.complete();
        await wait(tester, 5);
        expect(sends, 1);
        expect(reading, isTrue);
        expect(h.controller.isSignedIn, isFalse);
        if (loseBeforeStorage) await loseFirstRead();
        storage.complete();
        await tester.pump();
        if (!loseBeforeStorage) await loseFirstRead();
        await wait(tester, 1);
        expect(h.controller.isSignedIn, isTrue);
        expect(sends, 2);
        expect(h.controller.currentDevice?.deviceId, device);
        expect(h.controller.notice, isNull);
        await close(tester, h);
      });
    }

    for (final limited in [false, true]) {
      testWidgets('the automatic retry of /me through the new tunnel '
          'keeps the first device reply (limited: $limited)', (tester) async {
        final (h, _) = await launch(
          tester,
          _OfflineTunnel(),
          deviceFailure: limited
              ? const ApiException(
                  statusCode: 429,
                  errorCode: 'rate_limited',
                  retryAfterSeconds: 90,
                )
              : null,
        );
        await wait(tester, 6);
        expect(h.api.listDeviceTokens, ['session-a']);
        unawaited(h.controller.connectOfflinePrepared());
        await wait(tester, 1);
        expect(h.controller.isConnected, isTrue);
        expect(h.controller.isSignedIn, isFalse);
        answers(h);
        var rereads = 0;
        h.api.hooks['listDevices'] = () {
          rereads++;
          return Completer<void>().future;
        };
        // At t=20 the first /me times out. Its retry succeeds immediately.
        await wait(tester, 14);
        expect(h.api.meTokens, ['session-a']);
        expect(rereads, 0);
        expect(h.controller.isSignedIn, isTrue);
        expect(h.controller.currentDevice?.deviceId, limited ? null : device);
        expect(h.controller.deviceListMayBeOutdated, limited);
        await close(tester, h);
      });
    }

    testWidgets('a silent device list holds the account back 5 s at most, and '
        'is asked again', (tester) async {
      final tunnel = _OfflineTunnel();
      final (h, answer) = await launch(tester, tunnel, devicesNeedTunnel: true);
      answer.complete();
      await wait(tester, 4);
      expect(h.controller.isSignedIn, isFalse);
      h.api.hooks.remove('listDevices');
      await wait(tester, 2);
      expect(h.controller.isInitializing, isFalse);
      expect(h.controller.isSignedIn, isTrue);
      expect(h.controller.notice, isNull);
      expect(h.controller.currentDevice?.deviceId, device);
      await close(tester, h);
    });

    for (final succeeds in [true, false]) {
      testWidgets('the device retry at six seconds keeps its budget after '
          'admission (success: $succeeds)', (tester) async {
        final (h, answer) = await launch(
          tester,
          _OfflineTunnel(),
          deviceFailure: const ApiException(
            statusCode: 429,
            errorCode: 'rate_limited',
            retryAfterSeconds: 3,
          ),
        );
        answer.complete();
        await wait(tester, 2);
        expect(h.api.listDeviceTokens, hasLength(1));
        await wait(tester, 3);
        expect(h.controller.isSignedIn, isTrue);
        expect(h.api.listDeviceTokens, hasLength(2));
        if (succeeds) h.api.listDevicesFailure = null;
        await wait(tester, 1);
        expect(h.api.listDeviceTokens, hasLength(3));
        expect(h.controller.currentDevice?.deviceId, succeeds ? device : null);
        await wait(tester, 7);
        expect(h.api.listDeviceTokens, hasLength(3));
        expect(h.controller.notice, isNull);
        await close(tester, h);
      });
    }

    for (final longFirst in [true, false]) {
      testWidgets('overlapping device reads keep the longer delay '
          '(long reply first: $longFirst)', (tester) async {
        final first = Completer<void>();
        final replacement = Completer<void>();
        var sends = 0;
        final (h, answer) = await launch(
          tester,
          _OfflineTunnel(),
          onDeviceSend: () async {
            sends++;
            if (sends == 1) await first.future;
            if (sends == 2) await replacement.future;
          },
        );
        answer.complete();
        await wait(tester, 5);
        expect(sends, 2);
        expect(h.controller.isSignedIn, isTrue);
        Future<void> refuse(Completer<void> read, int seconds) async {
          read.completeError(
            ApiException(
              statusCode: 429,
              errorCode: 'rate_limited',
              retryAfterSeconds: seconds,
            ),
          );
          await tester.pump();
        }

        if (longFirst) await refuse(first, 90);
        await refuse(replacement, 3);
        if (!longFirst) await refuse(first, 90);
        await wait(tester, 4);
        expect(sends, 2);
        await h.controller.refreshDevices();
        expect(sends, 2);
        expect(h.controller.deviceListMayBeOutdated, isTrue);
        await close(tester, h);
      });
    }

    testWidgets('Connect without a cache leaves the scheduled device GET '
        'in place during admission', (tester) async {
      final tunnel = _OfflineTunnel();
      final (h, answer) = await launch(
        tester,
        tunnel,
        preference: ProtocolPreference.openVpn,
        deviceFailure: const ApiException(
          statusCode: 429,
          errorCode: 'rate_limited',
          retryAfterSeconds: 3,
        ),
      );
      answer.complete();
      await wait(tester, 5);
      expect(h.controller.isSignedIn, isTrue);
      expect(h.controller.isLoadingDevices, isTrue);
      expect(h.api.listDeviceTokens, hasLength(2));
      h.api.listDevicesFailure = null;
      unawaited(h.controller.connect());
      await tester.pump();
      expect(h.api.listDeviceTokens, hasLength(2));
      expect(h.controller.isLoadingDevices, isTrue);
      await wait(tester, 1);
      expect(h.api.listDeviceTokens, hasLength(3));
      expect(h.controller.currentDevice?.deviceId, device);
      expect(h.controller.isLoadingDevices, isFalse);
      expect(tunnel.openVpnConnections, isEmpty);
      await close(tester, h);
    });

    testWidgets('resume at five seconds joins the scheduled device retry', (
      tester,
    ) async {
      final times = <int>[];
      var second = 0;
      final (h, answer) = await launch(
        tester,
        _OfflineTunnel(),
        onDeviceSend: () async => times.add(second),
        deviceFailure: const ApiException(
          statusCode: 429,
          errorCode: 'rate_limited',
          retryAfterSeconds: 3,
        ),
      );
      answer.complete();
      await tester.pump();
      for (second = 1; second <= 12; second++) {
        await wait(tester, 1);
        if (second == 5) {
          expect(times, [0, 3]);
          expect(h.controller.isSignedIn, isTrue);
          expect(h.controller.isLoadingDevices, isTrue);
          h.controller.onAppPaused();
          unawaited(h.controller.onAppResumed());
          await tester.pump();
        }
      }
      expect(times, [0, 3, 6]);
      expect(h.controller.isLoadingDevices, isFalse);
      await close(tester, h);
    });

    testWidgets('admission keeps a silent final device read and its answer', (
      tester,
    ) async {
      final (h, answer) = await launch(
        tester,
        _OfflineTunnel(),
        deviceFailure: const ApiException(
          statusCode: 429,
          errorCode: 'rate_limited',
          retryAfterSeconds: 2,
        ),
      );
      answer.complete();
      await wait(tester, 3);
      expect(h.api.listDeviceTokens, hasLength(2));
      final last = Completer<void>();
      var sends = 0;
      h.api.listDevicesFailure = null;
      h.api.hooks['listDevices'] = () {
        sends++;
        return last.future;
      };
      await wait(tester, 3);
      expect(h.controller.isSignedIn, isTrue);
      expect(sends, 1);
      h.controller.onAppPaused();
      unawaited(h.controller.onAppResumed());
      await wait(tester, 1);
      expect(sends, 1);
      last.complete();
      await wait(tester, 1);
      expect(h.controller.currentDevice?.deviceId, device);
      expect(h.api.listDeviceTokens, hasLength(3));
      await close(tester, h);
    });

    testWidgets('a silent catalogue holds the account back 5 s at most', (
      tester,
    ) async {
      final tunnel = _OfflineTunnel();
      final (h, answer) = await launch(tester, tunnel, catalogueSilent: true);
      answer.complete();
      await wait(tester, 4);
      expect(h.controller.isSignedIn, isTrue);
      expect(h.controller.isInitializing, isTrue);
      await wait(tester, 2);
      expect(h.controller.isInitializing, isFalse);
      expect(h.controller.isLoadingLocations, isTrue);
      expect(h.controller.notice, isNull);
      // Its failure is still told, on the home page.
      await wait(tester, 20);
      expect(h.controller.notice, isNotNull);
      await close(tester, h);
    });

    testWidgets('a device list that stays silent is not blamed on the home '
        'page', (tester) async {
      final tunnel = _OfflineTunnel();
      final (h, answer) = await launch(tester, tunnel, devicesNeedTunnel: true);
      answer.complete();
      await wait(tester, 4);
      h.api.hooks['listDevices'] = () => Future<void>.delayed(
        const Duration(seconds: 20),
        () => throw const ApiNetworkException(code: 'network_timeout'),
      );
      await wait(tester, 2);
      expect(h.controller.isSignedIn, isTrue);
      await wait(tester, 21);
      expect(h.controller.notice, isNull);
      expect(h.controller.deviceListMayBeOutdated, isTrue);
      await close(tester, h);
    });

    testWidgets('Connect asks for a silent catalogue again, and tells its '
        'failure', (tester) async {
      final tunnel = _OfflineTunnel();
      final (h, answer) = await launch(tester, tunnel, catalogueSilent: true);
      answer.complete();
      await wait(tester, 26);
      // The startup request failed, and a background one took over.
      expect(h.controller.isLoadingLocations, isTrue);
      h.controller.clearNotice();
      unawaited(h.controller.connect());
      await wait(tester, 21);
      expect(h.controller.notice, isNotNull);

      h.controller.clearNotice();
      expect(h.controller.isLoadingLocations, isFalse);
      unawaited(h.controller.refreshLocations(quiet: true));
      answers(h);
      unawaited(h.controller.connect());
      await wait(tester, 1);
      expect(h.controller.selectedLocation, isNotNull);
      expect(h.controller.notice, isNull);
      await close(tester, h);
    });

    testWidgets('Connect retries the slow catalogue once and reports an '
        'empty answer without starting the VPN', (tester) async {
      final tunnel = _OfflineTunnel();
      final (h, answer) = await launch(
        tester,
        tunnel,
        catalogueSilent: true,
        shown: true,
      );
      answer.complete();
      await wait(tester, 7);
      expect(h.controller.isLoadingLocations, isTrue);
      final action = find.byType(PrimaryVpnAction);
      FilledButton button() => tester.widget<FilledButton>(
        find.descendant(
          of: action,
          matching: find.byWidgetPredicate((widget) => widget is FilledButton),
        ),
      );
      final reply = Completer<void>();
      var requests = 0;
      h.api
        ..locationsResult = const []
        ..hooks['locations'] = () {
          requests++;
          return reply.future;
        };
      final press = button().onPressed!;
      press();
      press();
      await wait(tester, 1);
      expect(requests, 1);
      expect(button().onPressed, isNull);
      expect(
        find.descendant(of: action, matching: find.text('Refresh')),
        findsOneWidget,
      );
      unawaited(h.controller.connect());
      await wait(tester, 1);
      expect(requests, 1);

      reply.complete();
      await wait(tester, 1);
      expect(button().onPressed, isNotNull);
      expect(
        find.descendant(
          of: find.byKey(const ValueKey('connection-error-notice')),
          matching: find.text('No locations available'),
        ),
        findsOneWidget,
      );
      expect(h.controller.selectedLocation, isNull);
      h.api.locationsResult = const [_frankfurt];
      button().onPressed!();
      await wait(tester, 1);
      expect(requests, 2);
      expect(h.controller.selectedLocation?.id, _frankfurt.id);
      expect(h.controller.notice, isNull);
      expect(tunnel.permissionCalls, 0);
      expect(tunnel.starts, isEmpty);
      await tester.pumpWidget(const SizedBox.shrink());
      await close(tester, h);
    });

    testWidgets('Connect keeps the server list already on its way', (
      tester,
    ) async {
      final tunnel = _OfflineTunnel();
      final (h, answer) = await launch(tester, tunnel, catalogueSilent: true);
      answer.complete();
      await wait(tester, 26);
      // The network is slow, not dead: each answer takes six seconds.
      h.api.hooks['locations'] = () =>
          Future<void>.delayed(const Duration(seconds: 6));
      unawaited(h.controller.refreshLocations(quiet: true));
      await wait(tester, 5);
      expect(h.controller.locations, isEmpty);
      unawaited(h.controller.connect());
      var shown = 0;
      h.controller.addListener(() => shown = h.controller.locations.length);
      await wait(tester, 2);
      expect(shown, 1);
      await close(tester, h);
    });

    testWidgets('a request lost after the servers came says nothing', (
      tester,
    ) async {
      final tunnel = _OfflineTunnel();
      final catalogue = Completer<void>();
      final (h, answer) = await launch(tester, tunnel, catalogue: catalogue);
      answer.complete();
      await wait(tester, 7);
      h.api.hooks['locations'] = () => Future<void>.delayed(
        const Duration(seconds: 8),
        () => throw const ApiNetworkException(stage: 'http'),
      );
      unawaited(h.controller.connect());
      await wait(tester, 1);
      catalogue.complete();
      await wait(tester, 12);
      expect(h.controller.locations, hasLength(1));
      expect(h.controller.isLoadingLocations, isFalse);
      expect(h.controller.notice, isNull);
      await close(tester, h);
    });

    testWidgets('Connect keeps the list the startup asked for', (tester) async {
      final tunnel = _OfflineTunnel();
      final catalogue = Completer<void>();
      final (h, answer) = await launch(tester, tunnel, catalogue: catalogue);
      answer.complete();
      await wait(tester, 7);
      expect(h.controller.isInitializing, isFalse);
      final retry = Completer<void>();
      h.api.hooks['locations'] = () => retry.future;
      unawaited(h.controller.connect());
      catalogue.complete();
      await wait(tester, 1);
      expect(h.controller.selectedLocation, isNotNull);
      expect(h.controller.isFindingLocation, isFalse);
      h.api.locationsResult = const [];
      retry.complete();
      await wait(tester, 1);
      expect(h.controller.selectedLocation?.id, _frankfurt.id);
      expect(h.controller.notice, isNull);
      await close(tester, h);
    });

    testWidgets('a protocol chosen by hand stays offered while the servers '
        'load', (tester) async {
      final tunnel = _OfflineTunnel();
      final (h, answer) = await launch(
        tester,
        tunnel,
        catalogueSilent: true,
        shown: true,
        preference: ProtocolPreference.stealth,
      );
      answer.complete();
      await wait(tester, 7);
      expect(h.controller.isInitializing, isFalse);
      expect(h.controller.locations, isEmpty);
      expect(find.textContaining('Stealth unavailable'), findsNothing);
      // Nor do the five choices, which wait for a server to be selected.
      final options = find.byKey(
        const PageStorageKey<String>('connection-options'),
      );
      await tester.ensureVisible(options);
      await tester.pump();
      await tester.tap(options);
      await wait(tester, 1);
      final tiles = tester.widgetList<ProtocolOptionTile>(
        find.byType(ProtocolOptionTile),
      );
      expect(tiles, hasLength(5));
      expect(tiles.map((tile) => tile.onSelected), everyElement(isNull));
      expect(find.textContaining('unavailable'), findsNothing);
      await tester.pumpWidget(const SizedBox.shrink());
      await close(tester, h);
    });

    for (final (failure, retry) in <(ApiFailure, bool)>[
      (const ApiNetworkException(), true),
      (const ApiNetworkException(stage: 'client'), false),
      (
        const ApiException(
          statusCode: 429,
          errorCode: 'rate_limited',
          retryAfterSeconds: 90,
        ),
        false,
      ),
    ]) {
      testWidgets('a prepared tunnel retries only a lost device request '
          '($failure)', (tester) async {
        final tunnel = _OfflineTunnel();
        final (h, answer) = await launch(
          tester,
          tunnel,
          deviceFailure: failure,
        );
        await wait(tester, 6);
        expect(h.api.listDeviceTokens, ['session-a']);
        h.api.listDevicesFailure = null;
        unawaited(h.controller.connectOfflinePrepared());
        await wait(tester, 1);
        expect(h.controller.isConnected, isTrue);
        answer.complete();
        await wait(tester, 1);
        expect(h.controller.isSignedIn, isTrue);
        expect(h.api.listDeviceTokens, hasLength(retry ? 2 : 1));
        expect(h.controller.currentDevice?.deviceId, retry ? device : null);
        await close(tester, h);
      });
    }

    testWidgets('a device list lost to that start is asked again through it', (
      tester,
    ) async {
      final tunnel = _OfflineTunnel();
      final (h, answer) = await launch(
        tester,
        tunnel,
        devicesNeedTunnel: true,
      );
      await wait(tester, 6);
      final permission = Completer<void>();
      tunnel.hooks['requestVpnPermission'] = () => permission.future;
      unawaited(h.controller.connectOfflinePrepared());
      await wait(tester, 1);
      answer.complete();
      permission.complete();
      await wait(tester, 1);
      expect(h.controller.isConnected, isTrue);
      expect(h.controller.isSignedIn, isTrue);
      expect(h.controller.currentDevice?.deviceId, device);
      expect(h.controller.notice, isNull);
      await close(tester, h);
    });

    for (final (status, code, ends) in [
      (401, 'unauthorized', true),
      (403, 'subscription_required', false),
    ]) {
      testWidgets('a late $status before the tunnel starts: nothing does', (
        tester,
      ) async {
        final tunnel = _OfflineTunnel();
        final (h, answer) = await launch(tester, tunnel);
        await wait(tester, 6);
        final permission = Completer<void>();
        tunnel.hooks['requestVpnPermission'] = () => permission.future;
        unawaited(h.controller.connectOfflinePrepared());
        await wait(tester, 1);
        expect(h.controller.isConnecting, isTrue);
        answer.completeError(ApiException(statusCode: status, errorCode: code));
        await wait(tester, 1);
        permission.complete();
        await wait(tester, 2);
        expect(tunnel.starts, isEmpty);
        expect(h.controller.isConnecting, isFalse);
        expect(h.controller.offlinePreparedTarget, isNull);
        expect(h.controller.hasPendingAccountRestoration, !ends);
        expect(h.controller.notice, isNotNull);
        expect(h.store.clearSessionCalls, ends ? 1 : 0);
        await close(tester, h);
      });
    }

    testWidgets('a late 401 while the tunnel starts takes it down', (
      tester,
    ) async {
      final tunnel = _UnansweredTunnel();
      final (h, answer) = await launch(tester, tunnel);
      await wait(tester, 6);
      unawaited(h.controller.connectOfflinePrepared());
      await wait(tester, 1);
      expect(tunnel.starts, hasLength(1));
      expect(h.controller.isConnecting, isTrue);
      answer.completeError(
        const ApiException(statusCode: 401, errorCode: 'unauthorized'),
      );
      await wait(tester, 1);
      tunnel.answered.complete();
      await wait(tester, 2);
      expect(tunnel.disconnectCalls, greaterThan(0));
      expect(h.controller.isConnected, isFalse);
      expect(h.controller.isConnecting, isFalse);
      expect(h.controller.hasPendingAccountRestoration, isFalse);
      expect(h.store.clearSessionCalls, 1);
      await close(tester, h);
    });

    // Storage refused the choices at first, and the app came back to the
    // front before the service answered: they are read again in between.
    group('with choices read meanwhile', () {
      Future<(_RestoredHarness, Completer<void>)> reread(
        WidgetTester tester,
        _OfflineTunnel tunnel, {
        required int after,
        ProtocolPreference preference = ProtocolPreference.amneziaWg,
      }) async {
        final preferences = _ChoicePreferences({'protocol', 'location'});
        final (h, answer) = await launch(
          tester,
          tunnel,
          preference: preference,
          preferences: preferences,
        );
        await wait(tester, after);
        preferences.unreadable.clear();
        unawaited(h.controller.onAppResumed());
        await wait(tester, 1);
        expect(h.controller.protocolPreference, preference);
        expect(h.controller.isInitializing, isTrue);
        return (h, answer);
      }

      const chosen = (ProtocolPreference.amneziaWg, location);

      testWidgets('the same wait ends with them', (tester) async {
        final tunnel = _OfflineTunnel();
        final (h, _) = await reread(tester, tunnel, after: 2);
        expect(tunnel.reads, isEmpty);
        await wait(tester, 1);
        expect(h.controller.offlinePreparedTarget, isNull);
        await wait(tester, 2);
        expect(tunnel.reads, [chosen]);
        expect(h.controller.offlinePreparedTarget, isNotNull);
        await close(tester, h);
      });

      testWidgets('an offer already made follows them', (tester) async {
        final tunnel = _OfflineTunnel();
        final (h, _) = await reread(tester, tunnel, after: 6);
        expect(tunnel.reads, [(ProtocolPreference.automatic, null), chosen]);
        unawaited(h.controller.connectOfflinePrepared());
        await wait(tester, 1);
        expect(tunnel.starts, [
          (account, device, location, ProtocolPreference.amneziaWg),
        ]);
        expect(h.controller.isConnected, isTrue);
        await close(tester, h);
      });

      testWidgets('an answer during that start still waits for its end', (
        tester,
      ) async {
        final tunnel = _OfflineTunnel();
        final (h, answer) = await reread(tester, tunnel, after: 6);
        final permission = Completer<void>();
        tunnel.hooks['requestVpnPermission'] = () => permission.future;
        unawaited(h.controller.connectOfflinePrepared());
        await wait(tester, 1);
        answer.complete();
        await wait(tester, 2);
        expect(h.controller.isConnecting, isTrue);
        expect(h.controller.isSignedIn, isFalse);
        permission.complete();
        await wait(tester, 1);
        expect(tunnel.starts, hasLength(1));
        expect(h.controller.isConnected, isTrue);
        expect(h.controller.isSignedIn, isTrue);
        await close(tester, h);
      });

      testWidgets('a service that is down still withdraws the offer', (
        tester,
      ) async {
        final tunnel = _OfflineTunnel();
        final (h, answer) = await reread(tester, tunnel, after: 6);
        expect(h.controller.offlinePreparedTarget, isNotNull);
        answer.completeError(
          const ApiException(statusCode: 503, errorCode: 'service_unavailable'),
        );
        await wait(tester, 1);
        expect(h.controller.offlinePreparedTarget, isNull);
        expect(h.controller.hasPendingAccountRestoration, isTrue);
        await close(tester, h);
      });

      // Nothing prepared replaces OpenVPN, which needs the service.
      for (final after in [2, 6]) {
        testWidgets('OpenVPN offers nothing (after $after s)', (tester) async {
          final tunnel = _OfflineTunnel();
          final (h, _) = await reread(
            tester,
            tunnel,
            after: after,
            preference: ProtocolPreference.openVpn,
          );
          expect(h.controller.offlinePreparedTarget, isNull);
          final reads = tunnel.reads.length;
          await wait(tester, 30);
          expect(h.controller.offlinePreparedTarget, isNull);
          expect(tunnel.reads, hasLength(reads));
          expect(tunnel.starts, isEmpty);
          await close(tester, h);
        });
      }
    });

    // « Connect », on that offer, reads them again first.
    group('with choices it reads first', () {
      Future<(_RestoredHarness, Completer<void>, Completer<void>)> connecting(
        WidgetTester tester,
        _OfflineTunnel tunnel, {
        ProtocolPreference preference = ProtocolPreference.amneziaWg,
      }) async {
        final preferences = _ChoicePreferences({'protocol', 'location'});
        final (h, answer) = await launch(
          tester,
          tunnel,
          preference: preference,
          preferences: preferences,
        );
        await wait(tester, 6);
        expect(h.controller.offlinePreparedTarget, isNotNull);
        preferences.unreadable.clear();
        final read = preferences.pending = Completer<void>();
        unawaited(h.controller.connectOfflinePrepared());
        await wait(tester, 1);
        expect(h.controller.isConnecting, isTrue);
        return (h, answer, read);
      }

      const down = ApiException(
        statusCode: 503,
        errorCode: 'service_unavailable',
      );

      for (final refusal in [null, down]) {
        testWidgets('a start outlives the answer that comes meanwhile '
            '(${refusal?.statusCode ?? 200})', (tester) async {
          final tunnel = _OfflineTunnel();
          final (h, answer, read) = await connecting(tester, tunnel);
          refusal == null ? answer.complete() : answer.completeError(refusal);
          await wait(tester, 1);
          read.complete();
          await wait(tester, 5);
          expect(tunnel.starts, [
            (account, device, location, ProtocolPreference.amneziaWg),
          ]);
          expect(h.controller.isConnected, isTrue);
          expect(h.controller.isSignedIn, refusal == null);
          expect(
            h.controller.notice?.arguments['code'],
            isNot('cached_profile_unavailable'),
          );
          await close(tester, h);
        });
      }

      testWidgets('a start without a prepared node for them keeps that reason '
          'once the service gives up', (tester) async {
        final tunnel = _OfflineTunnel();
        final (h, _, read) = await connecting(
          tester,
          tunnel,
          preference: ProtocolPreference.openVpn,
        );
        read.complete();
        await wait(tester, 1);
        final reason = h.controller.notice;
        expect(reason?.arguments['code'], 'cached_profile_unavailable');
        expect(h.controller.isConnecting, isFalse);
        await wait(tester, 20);
        expect(h.controller.isInitializing, isFalse);
        expect(h.controller.notice, same(reason));
        expect(tunnel.starts, isEmpty);
        await close(tester, h);
      });

      // That reason also says that the service is out of reach.
      for (final refusal in [
        null,
        const ApiException(statusCode: 403, errorCode: 'subscription_required'),
      ]) {
        testWidgets('it is not given once the service answered '
            '(${refusal?.statusCode ?? 200})', (tester) async {
          final tunnel = _OfflineTunnel();
          final (h, answer, read) = await connecting(
            tester,
            tunnel,
            preference: ProtocolPreference.openVpn,
          );
          refusal == null ? answer.complete() : answer.completeError(refusal);
          await wait(tester, 1);
          read.complete();
          await wait(tester, 2);
          expect(h.controller.isInitializing, isFalse);
          expect(h.controller.isSignedIn, refusal == null);
          expect(h.controller.isConnecting, isFalse);
          expect(h.controller.notice?.arguments['code'], refusal?.code);
          expect(tunnel.starts, isEmpty);
          await close(tester, h);
        });
      }
    });

    testWidgets('a service that is down withdraws the offer', (tester) async {
      final tunnel = _OfflineTunnel();
      final (h, answer) = await launch(tester, tunnel);
      await wait(tester, 6);
      expect(h.controller.offlinePreparedTarget, isNotNull);
      answer.completeError(
        const ApiException(statusCode: 503, errorCode: 'service_unavailable'),
      );
      await wait(tester, 1);
      expect(h.controller.offlinePreparedTarget, isNull);
      expect(h.controller.hasPendingAccountRestoration, isTrue);
      await h.controller.connectOfflinePrepared();
      expect(tunnel.starts, isEmpty);
      await close(tester, h);
    });

    // Asked to wait four seconds, then met by silence: that silence is
    // counted from the second request, not from the first.
    testWidgets('a service that asks to wait is not silent', (tester) async {
      final tunnel = _OfflineTunnel();
      final (h, answer) = await launch(tester, tunnel);
      await wait(tester, 2);
      answer.completeError(
        const ApiException(
          statusCode: 503,
          errorCode: 'service_unavailable',
          retryAfterSeconds: 4,
        ),
      );
      h.api.hooks['me'] = () => Completer<void>().future.timeout(
        const Duration(seconds: 20),
        onTimeout: () =>
            throw const ApiNetworkException(code: 'network_timeout'),
      );
      await wait(tester, 8);
      expect(tunnel.reads, isEmpty);
      expect(h.controller.offlinePreparedTarget, isNull);
      expect(h.controller.isInitializing, isTrue);
      await wait(tester, 3);
      expect(h.controller.offlinePreparedTarget, isNotNull);
      await close(tester, h);
    });

    for (final logout in [false, true]) {
      testWidgets('that start can be given up (logout: $logout)', (
        tester,
      ) async {
        final tunnel = _OfflineTunnel();
        final (h, answer) = await launch(tester, tunnel);
        await wait(tester, 6);
        final permission = Completer<void>();
        tunnel.hooks['requestVpnPermission'] = () => permission.future;
        unawaited(h.controller.connectOfflinePrepared());
        await wait(tester, 1);
        expect(h.controller.canCancelConnectionAttempt, isTrue);
        unawaited(
          logout
              ? h.controller.signOut()
              : h.controller.cancelConnectionAttempt(),
        );
        await wait(tester, 1);
        expect(h.controller.isConnecting, isFalse);
        permission.complete();
        await wait(tester, 1);
        expect(tunnel.starts, isEmpty);
        answer.complete();
        await wait(tester, 2);
        expect(tunnel.starts, isEmpty);
        expect(h.controller.isConnected, isFalse);
        expect(h.controller.isSignedIn, !logout);
        expect(h.controller.isInitializing, isFalse);
        await close(tester, h);
      });
    }

    testWidgets('a failed start keeps its reason once the service gives up', (
      tester,
    ) async {
      final tunnel = _SilentServerTunnel(host: false);
      final (h, _) = await launch(tester, tunnel);
      await wait(tester, 6);
      unawaited(h.controller.connectOfflinePrepared());
      await wait(tester, 1);
      final reason = h.controller.notice;
      expect(reason?.arguments['code'], 'wireguard_handshake_timeout');
      expect(h.controller.offlinePreparedTarget, isNotNull);
      await wait(tester, 20);
      expect(h.controller.isInitializing, isFalse);
      expect(h.controller.notice, same(reason));
      expect(h.controller.offlinePreparedTarget, isNotNull);
      expect(tunnel.starts, hasLength(1));
      expect(h.api.meTokens, isEmpty);
      await close(tester, h);
    });

    // Down during a start, which takes the offer away, then silent.
    for (final busyAgain in [false, true]) {
      testWidgets('a silence that ends during a start offers the node again once '
          'that start failed (busy again: $busyAgain)', (tester) async {
        final tunnel = _OfflineTunnel()
          ..cachedFailure = const NativeVpnException(
            'wireguard_handshake_timeout',
          );
        final (h, answer) = await launch(tester, tunnel);
        await wait(tester, 6);
        final permission = Completer<void>();
        tunnel.hooks['requestVpnPermission'] = () => permission.future;
        unawaited(h.controller.connectOfflinePrepared());
        await wait(tester, 1);
        const down = ApiException(
          statusCode: 503,
          errorCode: 'service_unavailable',
        );
        var next = Completer<void>();
        h.api.hooks['me'] = () => next.future.timeout(
          const Duration(seconds: 20),
          onTimeout: () =>
              throw const ApiNetworkException(code: 'network_timeout'),
        );
        answer.completeError(down);
        await wait(tester, 8);
        expect(h.controller.isConnecting, isTrue);
        if (busyAgain) {
          final busy = next;
          next = Completer<void>();
          busy.completeError(down);
          await tester.pump();
        }
        permission.complete();
        await wait(tester, 0);
        expect(h.controller.isConnecting, isFalse);
        expect(h.controller.isInitializing, isTrue);
        final reason = h.controller.notice;
        expect(reason?.arguments['code'], 'wireguard_handshake_timeout');
        if (busyAgain) {
          expect(h.controller.offlinePreparedTarget, isNull);
          await wait(tester, 4);
          expect(h.controller.offlinePreparedTarget, isNull);
          await wait(tester, 4);
        }
        expect(h.controller.offlinePreparedTarget, isNotNull);
        expect(h.controller.notice, same(reason));
        await close(tester, h);
      });
    }

    // Neither failure came from native code, which would tell it by itself.
    for (final (what, prepare) in <(String, void Function(_OfflineTunnel))>[
      ('a refused permission', (tunnel) => tunnel.permissionGranted = false),
      ('a removed profile', (tunnel) => tunnel.target = null),
    ]) {
      testWidgets('$what, once closed, is not told again when the account '
          'opens', (tester) async {
        final tunnel = _OfflineTunnel();
        final (h, answer) = await launch(tester, tunnel);
        await wait(tester, 6);
        prepare(tunnel);
        unawaited(h.controller.connectOfflinePrepared());
        await wait(tester, 1);
        expect(h.controller.isConnecting, isFalse);
        expect(h.controller.notice, isNotNull);
        h.controller.clearNotice();
        answer.complete();
        await wait(tester, 2);
        expect(h.controller.isSignedIn, isTrue);
        expect(h.controller.notice, isNull);
        await close(tester, h);
      });
    }

    for (final answered in [false, true]) {
      testWidgets('a start asked again after Cancel is waited for in its turn '
          '(the account answered during the first: $answered)', (tester) async {
        final tunnel = _OfflineTunnel();
        final (h, answer) = await launch(tester, tunnel);
        await wait(tester, 6);
        final first = Completer<void>();
        tunnel.hooks['prepareTunnelRequest'] = () => first.future;
        unawaited(h.controller.connectOfflinePrepared());
        await wait(tester, 1);
        if (answered) answer.complete();
        await wait(tester, 1);
        await h.controller.cancelConnectionAttempt();
        expect(h.controller.offlinePreparedTarget, isNotNull);
        tunnel.hooks.remove('prepareTunnelRequest');
        final permission = Completer<void>();
        tunnel.hooks['requestVpnPermission'] = () => permission.future;
        unawaited(h.controller.connectOfflinePrepared());
        await wait(tester, 1);
        // The end of the start given up is not the end of this one.
        first.complete();
        await wait(tester, 1);
        expect(h.controller.isConnecting, isTrue);
        expect(h.controller.isSignedIn, isFalse);
        if (!answered) answer.complete();
        await wait(tester, 1);
        permission.complete();
        await wait(tester, 2);
        expect(tunnel.starts, hasLength(1));
        expect(h.controller.isConnected, isTrue);
        expect(h.controller.isSignedIn, isTrue);
        await close(tester, h);
      });
    }

    testWidgets('an answer drops the search it overtakes', (tester) async {
      final tunnel = _OfflineTunnel();
      final (h, answer) = await launch(tester, tunnel);
      final read = Completer<void>();
      tunnel.hooks['readPreparedTarget'] = () => read.future;
      await wait(tester, 6);
      expect(tunnel.reads, hasLength(1));
      answer.completeError(
        const ApiException(statusCode: 503, errorCode: 'service_unavailable'),
      );
      await wait(tester, 1);
      read.complete();
      await wait(tester, 1);
      expect(h.controller.hasPendingAccountRestoration, isTrue);
      expect(h.controller.offlinePreparedTarget, isNull);
      await close(tester, h);
    });

    testWidgets('an account other than the one offered is not opened', (
      tester,
    ) async {
      final tunnel = _OfflineTunnel();
      final (h, answer) = await launch(tester, tunnel);
      await wait(tester, 6);
      expect(h.controller.offlinePreparedTarget, isNotNull);
      h.api.profilesByToken['session-a'] = _profile('user-b');
      answer.complete();
      await wait(tester, 2);
      expect(h.api.meTokens, ['session-a']);
      expect(h.controller.isSignedIn, isFalse);
      expect(h.controller.hasPendingAccountRestoration, isTrue);
      expect(h.controller.offlinePreparedTarget, isNull);
      expect(h.controller.notice, isNotNull);
      await close(tester, h);
    });

    testWidgets('a retry asked before the end of startup changes nothing', (
      tester,
    ) async {
      final tunnel = _OfflineTunnel();
      final (h, answer) = await launch(tester, tunnel, catalogueSilent: true);
      await wait(tester, 6);
      answer.completeError(
        const ApiException(statusCode: 503, errorCode: 'service_unavailable'),
      );
      // Told once asked three times.
      await wait(tester, 2);
      // Startup still waits for the catalogue.
      expect(h.controller.isInitializing, isTrue);
      expect(h.controller.hasPendingAccountRestoration, isTrue);
      final reason = h.controller.notice;
      expect(reason, isNotNull);
      answers(h);
      await h.controller.retryAccountRestoration();
      expect(h.api.meTokens, isEmpty);
      expect(h.controller.notice, same(reason));
      await close(tester, h);
    });

    testWidgets('a retry is offered the prepared node after 5 s too', (
      tester,
    ) async {
      final tunnel = _OfflineTunnel();
      final (h, _) = await launch(tester, tunnel);
      await wait(tester, 21);
      expect(h.controller.isInitializing, isFalse);
      expect(h.controller.offlinePreparedTarget, isNotNull);
      unawaited(h.controller.retryAccountRestoration());
      await wait(tester, 4);
      expect(h.controller.isRestoringAccount, isTrue);
      expect(h.controller.offlinePreparedTarget, isNull);
      await wait(tester, 2);
      expect(h.controller.offlinePreparedTarget, isNotNull);
      unawaited(h.controller.connectOfflinePrepared());
      await wait(tester, 1);
      expect(h.controller.isConnected, isTrue);
      answers(h);
      await wait(tester, 15);
      expect(h.controller.isSignedIn, isTrue);
      expect(tunnel.starts, hasLength(1));
      await close(tester, h);
    });

    testWidgets('the startup page gives way to the offer, and does not come '
        'back', (tester) async {
      final tunnel = _OfflineTunnel();
      final (h, answer) = await launch(tester, tunnel, catalogueSilent: true);
      await tester.pumpWidget(
        FuzeVpnApp(controller: h.controller, autoInitialize: false),
      );
      final page = find.byKey(const ValueKey('account-restoration-page'));
      final connect = find.byKey(const ValueKey('restoration-connect-vpn'));
      final retry = find.byKey(const ValueKey('retry-account-restoration'));
      await wait(tester, 4);
      expect(page, findsNothing);
      await wait(tester, 2);
      expect(page, findsOneWidget);
      expect(connect, findsOneWidget);
      // The first request still owns the retry, and shows it.
      expect(tester.widget<ButtonStyleButton>(retry).onPressed, isNull);
      expect(
        find.descendant(
          of: retry,
          matching: find.byType(CircularProgressIndicator),
        ),
        findsOneWidget,
      );

      // Asked there, a start is stopped there, although Android says nothing
      // of its permanent VPN before a VPN is established (Android 12+).
      expect(h.controller.systemProtection.alwaysOn, isNull);
      final permission = Completer<void>();
      tunnel.hooks['requestVpnPermission'] = () => permission.future;
      await tester.ensureVisible(connect);
      await tester.tap(connect);
      await wait(tester, 1);
      final stop = find.byKey(const ValueKey('restoration-disconnect-vpn'));
      expect(h.controller.isConnecting, isTrue);
      await tester.ensureVisible(stop);
      await tester.tap(stop);
      await wait(tester, 1);
      permission.complete();
      await wait(tester, 1);
      expect(tunnel.starts, isEmpty);
      expect(h.controller.isConnecting, isFalse);
      expect(h.controller.isInitializing, isTrue);
      expect(page, findsOneWidget);
      expect(connect, findsOneWidget);
      answer.completeError(
        const ApiException(statusCode: 503, errorCode: 'service_unavailable'),
      );
      await wait(tester, 1);
      // Startup still waits for the catalogue.
      expect(h.controller.isInitializing, isTrue);
      expect(connect, findsNothing);
      expect(page, findsOneWidget);
      await tester.pumpWidget(const SizedBox.shrink());
      await close(tester, h);
    });

    testWidgets('the end of startup leaves the language list open', (
      tester,
    ) async {
      final (h, _) = await launch(tester, _OfflineTunnel(), shown: true);
      await wait(tester, 6);
      final languages = find.byKey(
        const ValueKey('restoration-language-settings'),
      );
      await tester.ensureVisible(languages);
      await tester.tap(languages);
      await wait(tester, 1);
      expect(find.byType(BottomSheet), findsOneWidget);
      await wait(tester, 15);
      expect(h.controller.isInitializing, isFalse);
      expect(h.controller.hasPendingAccountRestoration, isTrue);
      expect(find.byType(BottomSheet), findsOneWidget);
      await tester.pumpWidget(const SizedBox.shrink());
      await close(tester, h);
    });

    for (final retry in [false, true]) {
      testWidgets('${retry ? 'a retry' : 'a start'} that fails leaves the '
          'language list open', (tester) async {
        final tunnel = _OfflineTunnel()..permissionGranted = false;
        final (h, _) = await launch(tester, tunnel, shown: true);
        await wait(tester, 21);
        expect(h.controller.isInitializing, isFalse);
        final permission = Completer<void>();
        tunnel.hooks['requestVpnPermission'] = () => permission.future;
        unawaited(
          retry
              ? h.controller.retryAccountRestoration()
              : h.controller.connectOfflinePrepared(),
        );
        await wait(tester, 1);
        bool busy() =>
            h.controller.isConnecting || h.controller.isRestoringAccount;
        expect(busy(), isTrue);
        final languages = find.byKey(
          const ValueKey('restoration-language-settings'),
        );
        await tester.ensureVisible(languages);
        await tester.tap(languages);
        await wait(tester, 1);
        expect(find.byType(BottomSheet), findsOneWidget);
        permission.complete();
        await wait(tester, retry ? 20 : 3);
        expect(busy(), isFalse);
        expect(h.controller.hasPendingAccountRestoration, isTrue);
        expect(h.controller.notice, isNotNull);
        expect(find.byType(BottomSheet), findsOneWidget);
        await tester.pumpWidget(const SizedBox.shrink());
        await close(tester, h);
      });
    }

    testWidgets('the end of a retry leaves open the question a start asks', (
      tester,
    ) async {
      final tunnel = _OfflineTunnel();
      final (h, _) = await launch(tester, tunnel);
      await tester.pumpWidget(
        FuzeVpnApp(controller: h.controller, autoInitialize: false),
      );
      final page = find.byKey(const ValueKey('account-restoration-page'));
      await wait(tester, 21);
      unawaited(h.controller.retryAccountRestoration());
      await wait(tester, 6);
      // As the disclosure asked before the Android permission.
      final context = tester.element(page);
      tunnel.hooks['requestVpnPermission'] = () => showDialog<void>(
        context: context,
        builder: (_) => const AlertDialog(content: Text('question')),
      );
      unawaited(h.controller.connectOfflinePrepared());
      await wait(tester, 1);
      expect(find.text('question'), findsOneWidget);
      await wait(tester, 15);
      expect(h.controller.isRestoringAccount, isFalse);
      expect(h.controller.isConnecting, isTrue);
      expect(find.text('question'), findsOneWidget);
      Navigator.of(tester.element(find.text('question'))).pop();
      await wait(tester, 1);
      expect(h.controller.isConnected, isTrue);
      await tester.pumpWidget(const SizedBox.shrink());
      await close(tester, h);
    });

    testWidgets('a permanent VPN just established is stopped in Android '
        'settings there too', (tester) async {
      final tunnel = _UnansweredTunnel()
        ..systemProtection = const SystemVpnProtection(
          alwaysOn: true,
          lockdown: false,
        );
      final (h, _) = await launch(tester, tunnel);
      await tester.pumpWidget(
        FuzeVpnApp(controller: h.controller, autoInitialize: false),
      );
      await wait(tester, 6);
      final connect = find.byKey(const ValueKey('restoration-connect-vpn'));
      await tester.ensureVisible(connect);
      await tester.tap(connect);
      await wait(tester, 1);
      expect(h.controller.isConnecting, isTrue);
      expect(h.controller.isConnected, isTrue);
      final stop = find.byKey(const ValueKey('restoration-disconnect-vpn'));
      await tester.ensureVisible(stop);
      await tester.tap(stop);
      await wait(tester, 1);
      expect(tunnel.openVpnSettingsCalls, 1);
      expect(tunnel.disconnectCalls, 0);
      expect(h.controller.isConnected, isTrue);
      tunnel.answered.complete();
      await wait(tester, 1);
      await tester.pumpWidget(const SizedBox.shrink());
      await close(tester, h);
    });

    testWidgets('without a prepared node the startup page stays', (
      tester,
    ) async {
      final tunnel = _OfflineTunnel()..target = null;
      final (h, _) = await launch(tester, tunnel);
      await tester.pumpWidget(
        FuzeVpnApp(controller: h.controller, autoInitialize: false),
      );
      final page = find.byKey(const ValueKey('account-restoration-page'));
      await wait(tester, 8);
      expect(h.controller.offlinePreparedTarget, isNull);
      expect(page, findsNothing);
      await wait(tester, 14);
      expect(page, findsOneWidget);
      expect(h.controller.hasPendingAccountRestoration, isTrue);
      await tester.pumpWidget(const SizedBox.shrink());
      await close(tester, h);
    });
  });
}
