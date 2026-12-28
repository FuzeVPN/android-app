// A guest whose session is about to end renews it before a connection. A
// profile already prepared on the device starts without the API: a silent
// renewal holds that start as long as any other wait of the API, no more, and
// its answer still counts, however late.
import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/app_controller.dart';
import 'package:fuzevpn_android/core/amneziawg.dart';
import 'package:fuzevpn_android/core/api_exception.dart';
import 'package:fuzevpn_android/core/models.dart';
import 'package:fuzevpn_android/core/repositories.dart';
import 'package:fuzevpn_android/core/stealth.dart';
import 'package:fuzevpn_android/native_vpn_bridge.dart';

import 'support/session_harness.dart';

class _PreparedTunnel extends SessionTunnel
    implements PreparedVpnGateway, NetworkReachabilityProbe {
  NetworkReachability reachability = NetworkReachability.online;
  bool cached = true;
  final starts = <String>[];
  Future<void> Function()? onPermission;
  Future<void> Function()? onStart;

  @override
  Future<NetworkReachability> networkReachability() async => reachability;

  @override
  Future<bool> requestVpnPermission() async {
    await onPermission?.call();
    return true;
  }

  @override
  Future<bool> hasCachedProfile({
    required String accountId,
    required String deviceId,
    required String locationId,
    required bool amnezia,
  }) async => cached && !amnezia && locationId == frankfurt.id;

  @override
  Future<void> connectPreparedProfile({
    required String accountId,
    required String deviceId,
    required String locationId,
    required ProtocolPreference preference,
  }) async {
    starts.add('$accountId/$deviceId/$locationId');
    final stops = disconnectCalls;
    await onStart?.call();
    // As native code: a stop ends the start it finds under way.
    if (disconnectCalls != stops) {
      throw const NativeVpnException('session_operation_cancelled');
    }
    emit(connectedAt(frankfurt));
  }

  @override
  Future<void> cacheWireGuardProfile({
    required String accountId,
    required DeviceConfiguration configuration,
    required Location location,
    required String publicKey,
  }) async {}
  @override
  Future<void> cacheAmneziaProfile({
    required String accountId,
    required AmneziaProfile profile,
    required Location location,
    required String publicKey,
  }) async {}
  @override
  Future<void> discardPreparedProfile({
    required String accountId,
    required String deviceId,
    required String locationId,
    required bool amnezia,
  }) async {}
}

/// Which native code may also start from before the account is known.
class _OfferedTunnel extends _PreparedTunnel implements OfflinePreparedGateway {
  @override
  Future<PreparedTarget?> readPreparedTarget({
    required ProtocolPreference preference,
    String? locationId,
  }) async => const PreparedTarget(
    accountId: 'registered-b',
    deviceId: 'device-a',
    locationId: 'frankfurt-01',
    locationName: 'Frankfurt 1',
  );
}

/// A store whose native code renews personal sessions, as [renewal] decides.
class _RenewingStore extends SessionStore implements SessionRenewalStore {
  _RenewingStore(super.tunnel) : super(nativeModel: true);
  final renewal = Completer<SessionRenewal>();

  @override
  Future<SessionRenewal> ensureFreshSession({
    String? userId,
    bool force = false,
    String? refusedAccessToken,
  }) => renewal.future;
}

/// Choices the storage refuses for a while, then takes its time to give.
class _LatePreferences extends SessionPreferences {
  bool refused = true;
  Completer<void>? pending;

  Future<String?> _read(String? value) async {
    if (refused) throw const NativeVpnException('secure_storage_read_failed');
    await pending?.future;
    return value;
  }

  @override
  Future<String?> readSelectedProtocol() => _read(protocol);
  @override
  Future<String?> readSelectedLocation() => _read(location);
}

const _prepared = 'guest-a/device-a/frankfurt-01';
const _silence = ApiNetworkException(code: 'network_timeout');

void main() {
  /// A guest signed in, ninety seconds before the end of its session, once
  /// the API has fallen silent: [answer] ends each request to renew it, which
  /// gives up by itself after twenty seconds.
  Future<(SessionHarness, _PreparedTunnel, Completer<void>)> silent(
    WidgetTester tester, {
    SessionPreferences? preferences,
    List<Location>? catalogue,
  }) async {
    final tunnel = _PreparedTunnel();
    final h = SessionHarness.guest(
      session('guest-token', DateTime.now().add(const Duration(seconds: 90))),
      tunnel: const VpnRuntimeState(phase: VpnRuntimePhase.idle),
      gateway: tunnel,
      preferences: preferences,
    );
    if (catalogue != null) h.api.catalogue = catalogue;
    h.store.deviceIds['guest-a'] = 'device-a';
    h.api.onDevices = (_) async => const DeviceList(
      limit: 2,
      devices: <VpnDevice>[
        VpnDevice(
          deviceId: 'device-a',
          name: 'FuzeVPN Android',
          location: frankfurt,
          createdAt: null,
          profiles: <VpnProfile>[
            VpnProfile(protocol: VpnProtocol.wireGuard, status: 'active'),
          ],
        ),
      ],
    );
    // The renewal made ahead, in the background, met no network either.
    h.api.createFailures.add(const ApiNetworkException());
    // Born in simulated time, as every wait of the controller.
    unawaited(h.controller.initialize());
    for (var turn = 0; turn < 50; turn++) {
      await tester.pump(const Duration(milliseconds: 1));
    }
    expect(h.controller.isSignedIn, isTrue, reason: observe(h));
    expect(h.controller.token, 'guest-token');
    h.api.createdCredentials.clear();
    final answer = Completer<void>();
    h.api.onCreate = () => answer.future.timeout(
      const Duration(seconds: 20),
      onTimeout: () => throw _silence,
    );
    return (h, tunnel, answer);
  }

  Future<void> wait(WidgetTester tester, int seconds) async {
    await tester.pump();
    for (var second = 0; second < seconds; second++) {
      await tester.pump(const Duration(seconds: 1));
    }
    await tester.pump();
  }

  /// Within the test: no timer may outlive it.
  Future<void> close(WidgetTester tester, SessionHarness h) async {
    h.controller.dispose();
    unawaited(h.tunnel.close());
    await tester.pump(const Duration(seconds: 60));
  }

  testWidgets('a silent renewal holds a prepared start 5 s at most, then is '
      'adopted without stopping it', (tester) async {
    final (h, tunnel, answer) = await silent(tester);
    unawaited(h.controller.connect());
    await wait(tester, 4);
    expect(tunnel.starts, isEmpty);
    expect(h.controller.isConnecting, isTrue);
    expect(h.controller.canCancelConnectionAttempt, isTrue);
    await wait(tester, 2);
    expect(tunnel.starts, [_prepared], reason: observe(h));
    expect(h.controller.isConnected, isTrue);
    expect(h.controller.isConnecting, isFalse);
    expect(h.controller.token, 'guest-token');

    answer.complete();
    await wait(tester, 1);
    expect(h.controller.token, 'token-a1', reason: observe(h));
    expect(h.store.replacements, ['token-a1']);
    expect(h.controller.isConnected, isTrue);
    expect(h.controller.isGuestActionBusy, isFalse);
    expect(h.controller.notice, isNull);
    expect(h.api.createdCredentials, hasLength(1));
    expect(tunnel.disconnectCalls, 0);
    expect(tunnel.starts, hasLength(1));
    await close(tester, h);
  });

  testWidgets('an answer during that start waits for its end', (tester) async {
    final (h, tunnel, answer) = await silent(tester);
    final started = Completer<void>();
    tunnel.onStart = () => started.future;
    unawaited(h.controller.connect());
    await wait(tester, 6);
    expect(tunnel.starts, [_prepared], reason: observe(h));
    answer.complete();
    await wait(tester, 2);
    // The new session would retire the connection under way.
    expect(h.store.replacements, isEmpty);
    expect(h.controller.isConnecting, isTrue);
    started.complete();
    await wait(tester, 1);
    expect(h.controller.isConnected, isTrue, reason: observe(h));
    expect(h.controller.isConnecting, isFalse);
    expect(h.controller.token, 'token-a1');
    expect(h.controller.notice, isNull);
    expect(tunnel.disconnectCalls, 0);
    await close(tester, h);
  });

  // What a connection reads before it starts can take as long as the answer.
  testWidgets('an answer while that start reads the choices again does not '
      'end it', (tester) async {
    final preferences = _LatePreferences();
    final (h, tunnel, answer) = await silent(tester, preferences: preferences);
    expect(h.controller.isProtocolPreferenceUnsaved, isTrue);
    preferences.refused = false;
    final read = preferences.pending = Completer<void>();
    unawaited(h.controller.connect());
    await wait(tester, 6);
    expect(tunnel.starts, isEmpty);
    expect(h.controller.isConnecting, isTrue);
    answer.complete();
    await wait(tester, 1);
    // The new session would retire the connection under way.
    expect(h.store.replacements, isEmpty);
    expect(h.controller.canCancelConnectionAttempt, isTrue);
    read.complete();
    await wait(tester, 2);
    expect(h.controller.token, 'token-a1');
    expect(tunnel.starts, [_prepared], reason: observe(h));
    expect(h.controller.isConnected, isTrue);
    expect(h.controller.isConnecting, isFalse);
    await close(tester, h);
  });

  testWidgets('an answer while that start reads the list again leaves it its '
      'reason', (tester) async {
    final (h, tunnel, answer) = await silent(
      tester,
      catalogue: const <Location>[
        Location(
          id: 'frankfurt-01',
          city: 'Frankfurt',
          countryCode: 'DE',
          displayName: 'Frankfurt 1',
          supportedProtocols: <VpnProtocol>{VpnProtocol.openVpn},
        ),
      ],
    );
    final read = Completer<void>();
    h.api.onLocations = () => read.future;
    unawaited(h.controller.connect());
    await wait(tester, 6);
    expect(h.controller.isConnecting, isTrue);
    answer.complete();
    await wait(tester, 1);
    // The new session would retire the connection under way.
    expect(h.store.replacements, isEmpty);
    expect(h.controller.canCancelConnectionAttempt, isTrue);
    read.complete();
    await wait(tester, 2);
    expect(h.controller.token, 'token-a1');
    expect(tunnel.starts, isEmpty);
    expect(h.controller.isConnecting, isFalse);
    expect(
      h.controller.connectionFailure?.arguments['code'],
      'protocol_unavailable_at_location',
      reason: observe(h),
    );
    await close(tester, h);
  });

  testWidgets('an answer while that start reads the list again leaves it what '
      'it read', (tester) async {
    final (h, tunnel, answer) = await silent(
      tester,
      catalogue: const <Location>[
        Location(
          id: 'frankfurt-01',
          city: 'Frankfurt',
          countryCode: 'DE',
          displayName: 'Frankfurt 1',
          supportedProtocols: <VpnProtocol>{VpnProtocol.openVpn},
        ),
      ],
    );
    final read = Completer<void>();
    h.api
      ..catalogue = const <Location>[frankfurt, paris]
      ..onLocations = () => read.future;
    unawaited(h.controller.connect());
    await wait(tester, 6);
    answer.complete();
    await wait(tester, 1);
    read.complete();
    await wait(tester, 2);
    expect(tunnel.starts, [_prepared], reason: observe(h));
    expect(h.controller.isConnected, isTrue);
    expect(h.controller.notice, isNull);
    expect(h.controller.token, 'token-a1');
    await close(tester, h);
  });

  for (final storing in [false, true]) {
    testWidgets('Cancel wins over an answer received while that start reads '
        'the choices again (session being stored: $storing)', (tester) async {
      final preferences = _LatePreferences();
      final (h, tunnel, answer) = await silent(
        tester,
        preferences: preferences,
      );
      preferences.refused = false;
      final read = preferences.pending = Completer<void>();
      final stored = Completer<void>();
      if (storing) h.store.onReplace = () => stored.future;
      unawaited(h.controller.connect());
      await wait(tester, 6);
      answer.complete();
      await wait(tester, 1);
      if (storing) {
        read.complete();
        await wait(tester, 1);
        expect(h.store.replacements, ['token-a1']);
      }
      expect(h.controller.isConnecting, isTrue);
      expect(h.controller.canCancelConnectionAttempt, isTrue);
      await h.controller.cancelConnectionAttempt();
      storing ? stored.complete() : read.complete();
      await wait(tester, 2);
      expect(tunnel.starts, isEmpty, reason: observe(h));
      expect(h.controller.isConnected, isFalse);
      expect(h.controller.isConnecting, isFalse);
      expect(h.controller.token, 'token-a1');
      await close(tester, h);
    });
  }

  testWidgets('an answer to a start given up waits for what a change of '
      'location reads again', (tester) async {
    final (h, _, answer) = await silent(
      tester,
      catalogue: const <Location>[
        frankfurt,
        Location(
          id: 'paris-01',
          city: 'Paris',
          countryCode: 'FR',
          displayName: 'Paris 1',
          supportedProtocols: <VpnProtocol>{VpnProtocol.openVpn},
        ),
      ],
    );
    unawaited(h.controller.connect());
    await wait(tester, 1);
    await h.controller.cancelConnectionAttempt();
    final read = Completer<void>();
    h.api
      ..catalogue = const <Location>[frankfurt, paris]
      ..onLocations = () => read.future;
    unawaited(
      h.controller.changeLocationAndConnect(
        h.controller.locations.firstWhere((item) => item.id == paris.id),
      ),
    );
    await wait(tester, 1);
    answer.complete();
    await wait(tester, 1);
    expect(h.controller.canCancelConnectionAttempt, isTrue);
    read.complete();
    await wait(tester, 2);
    expect(h.controller.token, 'token-a1');
    expect(h.api.registered, hasLength(1), reason: observe(h));
    expect(
      h.controller.connectionFailure?.arguments['code'],
      isNot('protocol_unavailable_at_location'),
    );
    await close(tester, h);
  });

  testWidgets('a renewal silent for long holds nothing more', (tester) async {
    final (h, tunnel, _) = await silent(tester);
    unawaited(h.controller.connect());
    await wait(tester, 6);
    expect(h.controller.isConnected, isTrue, reason: observe(h));
    await h.controller.requestUserDisconnect();
    await wait(tester, 1);
    expect(h.controller.isConnected, isFalse);
    unawaited(h.controller.connect());
    await wait(tester, 0);
    expect(tunnel.starts, hasLength(2), reason: observe(h));
    expect(h.controller.isConnected, isTrue);
    expect(h.api.createdCredentials, hasLength(1));
    await close(tester, h);
  });

  testWidgets('that silence is the only one a start waits through', (
    tester,
  ) async {
    final (h, tunnel, _) = await silent(tester);
    final silence = h.api.onCreate;
    // The API stops answering at a move of the device: only a new list would
    // tell where it is.
    h.api
      ..onCreate = null
      ..createExpiry = DateTime.now().add(const Duration(seconds: 90))
      ..onRegister = (_, _) async {
        h.api.onDevices = (_) => Completer<DeviceList>().future;
        throw _silence;
      };
    unawaited(h.controller.changeLocationAndConnect(paris));
    await wait(tester, 1);
    expect(h.api.registered, hasLength(1), reason: observe(h));
    expect(h.controller.isChangingLocation, isFalse);
    h.api.onCreate = silence;
    await h.controller.selectLocation(frankfurt);
    unawaited(h.controller.connect());
    await wait(tester, 4);
    expect(tunnel.starts, isEmpty);
    await wait(tester, 2);
    expect(tunnel.starts, [_prepared], reason: observe(h));
    expect(h.controller.isConnected, isTrue);
    await close(tester, h);
  });

  for (final (what, prepare) in <(String, void Function(_PreparedTunnel))>[
    ('without a prepared profile', (tunnel) => tunnel.cached = false),
    (
      'without a network',
      (tunnel) => tunnel.reachability = NetworkReachability.offline,
    ),
    (
      'behind a captive portal',
      (tunnel) => tunnel.reachability = NetworkReachability.captive,
    ),
  ]) {
    testWidgets('$what the renewal is waited for as before', (tester) async {
      final (h, tunnel, _) = await silent(tester);
      prepare(tunnel);
      unawaited(h.controller.connect());
      await wait(tester, 19);
      expect(tunnel.starts, isEmpty);
      expect(h.controller.isConnecting, isTrue);
      await wait(tester, 2);
      expect(tunnel.starts, isEmpty);
      expect(tunnel.connections, isEmpty);
      expect(h.controller.isConnecting, isFalse);
      expect(h.controller.notice, isNotNull, reason: observe(h));
      expect(h.controller.token, 'guest-token');
      await close(tester, h);
    });
  }

  testWidgets('a late refusal before the tunnel starts ends the session, and '
      'nothing starts', (tester) async {
    final (h, tunnel, answer) = await silent(tester);
    h.api.createFailures.add(unauthorized);
    final permission = Completer<void>();
    tunnel.onPermission = () => permission.future;
    unawaited(h.controller.connect());
    await wait(tester, 6);
    expect(h.controller.isConnecting, isTrue);
    answer.complete();
    await wait(tester, 1);
    permission.complete();
    await wait(tester, 2);
    expect(tunnel.starts, isEmpty, reason: observe(h));
    expect(h.controller.isSignedIn, isFalse);
    expect(h.controller.isConnecting, isFalse);
    expect(h.store.clears, [true]);
    expect(h.controller.notice?.arguments['code'], 'unauthorized');
    await close(tester, h);
  });

  testWidgets('a late refusal while the tunnel comes up ends the session with '
      'it', (tester) async {
    final (h, tunnel, answer) = await silent(tester);
    h.api.createFailures.add(unauthorized);
    final handshake = Completer<void>();
    tunnel.onStart = () {
      tunnel.emit(
        const VpnRuntimeState(
          phase: VpnRuntimePhase.connecting,
          protocol: VpnProtocol.wireGuard,
        ),
      );
      return handshake.future;
    };
    unawaited(h.controller.connect());
    await wait(tester, 6);
    expect(tunnel.starts, [_prepared], reason: observe(h));
    expect(h.controller.isConnecting, isTrue);
    expect(h.controller.isConnected, isFalse);
    answer.complete();
    await wait(tester, 1);
    expect(tunnel.disconnectCalls, greaterThan(0), reason: observe(h));
    expect(h.controller.isSignedIn, isFalse);
    expect(h.controller.isConnecting, isFalse);
    expect(h.store.clears, [true]);
    expect(h.controller.notice?.arguments['code'], 'unauthorized');
    handshake.complete();
    await wait(tester, 2);
    expect(h.controller.isConnected, isFalse, reason: observe(h));
    await close(tester, h);
  });

  testWidgets('a late refusal is said, and never stops a tunnel already up', (
    tester,
  ) async {
    final (h, tunnel, answer) = await silent(tester);
    h.api.createFailures.add(unauthorized);
    unawaited(h.controller.connect());
    await wait(tester, 6);
    expect(h.controller.isConnected, isTrue, reason: observe(h));
    answer.complete();
    await wait(tester, 1);
    expect(h.controller.isConnected, isTrue, reason: observe(h));
    expect(tunnel.disconnectCalls, 0);
    expect(h.store.clears, isEmpty);
    expect(h.controller.notice?.arguments['code'], 'unauthorized');
    await close(tester, h);
  });

  for (final cancelled in [true, false]) {
    testWidgets('a late refusal with no start under way is said, and the next '
        'connection ends the session (${cancelled ? 'Cancel' : 'a start that '
                  'failed'})', (tester) async {
      final (h, tunnel, answer) = await silent(tester);
      h.api.createFailures.addAll(const [unauthorized, unauthorized]);
      final permission = Completer<void>();
      if (cancelled) {
        tunnel.onPermission = () => permission.future;
      } else {
        tunnel.onStart = () async {
          const code = 'wireguard_handshake_timeout';
          tunnel.emit(
            const VpnRuntimeState(
              phase: VpnRuntimePhase.error,
              protocol: VpnProtocol.wireGuard,
              messageCode: code,
              noTunnelLeft: true,
            ),
          );
          throw const NativeVpnException(code);
        };
      }
      unawaited(h.controller.connect());
      await wait(tester, 6);
      if (cancelled) {
        await h.controller.cancelConnectionAttempt();
        permission.complete();
        await wait(tester, 1);
      }
      expect(h.controller.isConnecting, isFalse, reason: observe(h));
      final int starts = tunnel.starts.length;
      expect(starts, cancelled ? 0 : 1);

      answer.complete();
      await wait(tester, 1);
      expect(h.controller.notice?.arguments['code'], 'unauthorized');
      expect(h.controller.isSignedIn, isTrue, reason: observe(h));
      expect(h.store.clears, isEmpty);

      unawaited(h.controller.connect());
      await wait(tester, 2);
      expect(h.controller.isSignedIn, isFalse, reason: observe(h));
      expect(h.controller.isConnecting, isFalse);
      expect(h.store.clears, [true]);
      expect(tunnel.starts, hasLength(starts));
      await close(tester, h);
    });
  }

  for (final atPermission in [false, true]) {
    testWidgets('Cancel wins over the silence and over the late answer '
        '(at the permission: $atPermission)', (tester) async {
      final (h, tunnel, answer) = await silent(tester);
      final permission = Completer<void>();
      tunnel.onPermission = () => permission.future;
      unawaited(h.controller.connect());
      await wait(tester, atPermission ? 6 : 3);
      expect(h.controller.canCancelConnectionAttempt, isTrue);
      await h.controller.cancelConnectionAttempt();
      expect(h.controller.isConnecting, isFalse);
      permission.complete();
      await wait(tester, 4);
      expect(tunnel.starts, isEmpty, reason: observe(h));
      answer.complete();
      await wait(tester, 2);
      expect(tunnel.starts, isEmpty);
      expect(tunnel.connections, isEmpty);
      expect(h.controller.token, 'token-a1');
      expect(h.controller.isConnecting, isFalse);
      await close(tester, h);
    });
  }

  testWidgets('a refused account offers nothing while the guest behind it '
      'cannot come back', (tester) async {
    final tunnel = _OfferedTunnel();
    final store = _RenewingStore(tunnel)
      ..activeUser = 'registered-b'
      ..accountSessions['registered-b'] = session(
        'token-b',
        DateTime.now().subtract(const Duration(minutes: 30)),
      )
      ..deviceIds['registered-b'] = 'device-a'
      ..credential = guestCredential
      ..autoResume = true;
    final controller = VpnAppController(
      api: SessionApi()..createFailures.add(const ApiNetworkException()),
      sessionStore: store,
      preferences: SessionPreferences(),
      tunnel: tunnel,
    );
    unawaited(controller.initialize());
    await wait(tester, 6);
    expect(controller.offlinePreparedTarget, isNotNull);
    store.renewal.completeError(
      const SessionRenewalFailure(SessionRenewalError.refreshExpired),
    );
    await wait(tester, 1);
    // The refused session is kept for the guest, not for its own tunnel.
    expect(controller.hasPendingAccountRestoration, isTrue);
    expect(controller.isInitializing, isFalse);
    expect(controller.offlinePreparedTarget, isNull);
    await controller.connectOfflinePrepared();
    expect(tunnel.starts, isEmpty);
    controller.dispose();
    unawaited(tunnel.close());
    await tester.pump(const Duration(seconds: 60));
  });

  testWidgets('a start that needs the API after all gets its renewal', (
    tester,
  ) async {
    final (h, tunnel, answer) = await silent(tester);
    // The prepared start is refused, and the API, back, refuses the token.
    tunnel.onStart = () async {
      answer.complete();
      tunnel.cached = false;
      throw const NativeVpnException('cached_profile_unavailable');
    };
    h.api.onRegister = (token, _) async {
      if (token == 'guest-token') throw unauthorized;
      return deviceConfiguration;
    };
    unawaited(h.controller.connect());
    await wait(tester, 10);
    // Neither waits for the other for ever.
    expect(h.controller.isConnecting, isFalse, reason: observe(h));
    expect(h.controller.isGuestActionBusy, isFalse);
    expect(h.controller.token, 'token-a1');
    expect(h.store.clears, isEmpty);
    await close(tester, h);
  });

  testWidgets('a start whose device was removed elsewhere joins its renewal '
      'and ends', (tester) async {
    final (h, tunnel, answer) = await silent(tester);
    tunnel.onStart = () async {
      answer.complete();
      tunnel.cached = false;
      throw const NativeVpnException('cached_profile_unavailable');
    };
    h.api.onDevices = (_) async =>
        const DeviceList(limit: 2, devices: <VpnDevice>[]);
    h.api.onRegister = (_, _) async => throw const ApiException(
      statusCode: 409,
      errorCode: 'account_login_required',
    );
    unawaited(h.controller.connect());
    await wait(tester, 10);
    // The connection waited for that renewal, and the renewal for its end.
    expect(h.controller.isConnecting, isFalse, reason: observe(h));
    expect(h.controller.isGuestActionBusy, isFalse);
    expect(h.controller.token, 'token-a1');
    expect(h.controller.notice?.messageKey, 'guest.deviceBlocked');
    expect(h.api.createdCredentials, hasLength(1));
    expect(h.store.clears, isEmpty);
    await close(tester, h);
  });
}
