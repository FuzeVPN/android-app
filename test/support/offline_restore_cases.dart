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
      preferences: _FakePreferences()
        ..selectedLocation = selected
        ..selectedProtocol = preference?.storageValue,
      prepare: (api, _, _) {
        api.hooks['me'] = () async => throw failure;
        api.locationsFailure = offline;
        prepare?.call(offlineStore);
      },
    );
    addTearDown(h.close);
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

      testWidgets('a silent network offers it after the wait', (tester) async {
        final tunnel = _OfflineTunnel();
        final store = _RenewableOfflineStore()
          ..outcome = (_) => Completer<SessionRenewal>().future;
        VpnAppController? restored;
        unawaited(
          restore(
            tunnel,
            store: store,
            prepare: (store) =>
                store.storedSession = access(const Duration(minutes: -30)),
          ).then((h) => restored = h.controller),
        );
        await tester.pump(const Duration(seconds: 24));
        expect(restored, isNull);
        await tester.pump(const Duration(seconds: 2));
        await tester.pump();
        expect(restored?.offlinePreparedTarget, isNotNull);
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
  });
}
