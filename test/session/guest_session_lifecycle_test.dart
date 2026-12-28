// The life of a guest session on this device: renewed ahead of its end, at
// any moment of the app (startup, a command, a tunnel that no longer answers),
// and ended only by a refusal of the server, which is then said as such.
import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/app_controller.dart';
import 'package:fuzevpn_android/core/api_exception.dart';
import 'package:fuzevpn_android/core/models.dart';
import 'package:fuzevpn_android/core/repositories.dart';
import 'package:fuzevpn_android/native_vpn_bridge.dart';

import 'support/session_harness.dart';

const _idle = VpnRuntimeState(phase: VpnRuntimePhase.idle);
const _recovering = VpnRuntimeState(
  phase: VpnRuntimePhase.connecting,
  protocol: VpnProtocol.wireGuard,
  messageCode: 'wireguard_recovering',
  locationId: 'frankfurt-01',
);
const _unreachable = ApiNetworkException(
  code: 'network_timeout',
  stage: 'http',
);
const _claimedElsewhere = ApiException(
  statusCode: 409,
  errorCode: 'account_login_required',
);

/// A guest whose stored session ends after [remaining], with its device. A
/// session about to end once [started] could not be renewed ahead of it.
Future<SessionHarness> _guest({
  required Duration remaining,
  VpnRuntimeState tunnel = _idle,
  bool started = true,
  SessionTunnel? gateway,
}) async {
  final h = SessionHarness.guest(
    session('guest-token', DateTime.now().add(remaining)),
    tunnel: tunnel,
    gateway: gateway,
  );
  addTearDown(h.close);
  h.store.deviceIds['guest-a'] = 'device-a';
  h.api.onDevices = storedDeviceListed;
  if (started) {
    h.api.createFailures.add(_unreachable);
    await h.controller.initialize();
    await pumpEventQueue();
    expect(h.controller.isSignedIn, isTrue, reason: observe(h));
    expect(h.controller.token, 'guest-token');
    h.api.createFailures.clear();
    h.api.createdCredentials.clear();
  }
  return h;
}

/// Android tells its permanent VPN, once [hold] is over.
class _SystemTunnel extends SessionTunnel
    implements VpnSystemProtectionGateway {
  Future<void>? hold;
  Future<void>? stopping;
  NativeVpnException? stopFailure;
  int userStops = 0;

  @override
  Future<SystemVpnProtection> getSystemVpnProtection() async {
    await hold;
    return const SystemVpnProtection(alwaysOn: false, lockdown: false);
  }

  @override
  Future<void> disconnectByUser() async {
    userStops++;
    await stopping;
    if (stopFailure case final failure?) throw failure;
    await disconnect();
  }

  @override
  Future<void> prepareTunnelRequest({required String accountId}) async {}
}

Future<void> _leaveAndComeBack(SessionHarness h) async {
  h.controller.onAppPaused();
  await h.controller.onAppResumed();
  await pumpEventQueue();
}

void main() {
  group('a token renewed while the startup still waits for the catalogue', () {
    for (final (String cause, bool renewed) in <(String, bool)>[
      ('refused by the server', true),
      ('past its end', true),
      ('kept (control)', false),
    ]) {
      test('$cause: the startup page is left', () async {
        final h = await _guest(
          remaining: cause == 'past its end'
              ? const Duration(milliseconds: 600)
              : const Duration(days: 20),
          started: false,
        );
        final catalogue = Completer<void>();
        h.api.onLocations = () => catalogue.future;
        final starting = h.controller.initialize();
        await pumpEventQueue();
        expect(h.controller.profile?.isGuest, isTrue, reason: observe(h));
        expect(h.controller.isInitializing, isTrue);
        if (cause == 'refused by the server') {
          h.api.meScript['guest-token'] = <Object>[unauthorized];
        } else if (cause == 'past its end') {
          await Future<void>.delayed(const Duration(milliseconds: 700));
        }
        await _leaveAndComeBack(h);
        expect(
          h.controller.token,
          renewed ? isNot('guest-token') : 'guest-token',
          reason: observe(h),
        );
        catalogue.complete();
        await starting;
        await pumpEventQueue();
        expect(h.controller.isInitializing, isFalse, reason: observe(h));
        expect(h.controller.locations, isNotEmpty);
      });
    }

    test('a session ended meanwhile still ends the startup by itself', () async {
      final h = await _guest(
        remaining: const Duration(days: 20),
        started: false,
      );
      final catalogue = Completer<void>();
      h.api.onLocations = () => catalogue.future;
      final starting = h.controller.initialize();
      await pumpEventQueue();
      final leaving = h.controller.signOut();
      await pumpEventQueue();
      catalogue.complete();
      await Future.wait(<Future<void>>[starting, leaving]);
      expect(h.controller.isInitializing, isFalse);
      expect(h.controller.isSignedIn, isFalse);
    });
  });

  group('a session renewed ahead of its end', () {
    test('at startup, in the background: the account keeps its session, its '
        'tunnel and its page', () async {
      final h = await _guest(
        remaining: const Duration(days: 5),
        tunnel: connectedAt(frankfurt),
        started: false,
      );
      await h.controller.initialize();
      await pumpEventQueue();
      expect(h.api.createdCredentials, [guestCredential], reason: observe(h));
      expect(h.store.replacements, ['token-a1']);
      expect(h.store.stored?.expiresAt, farExpiry);
      expect(h.controller.token, 'token-a1');
      expect(h.controller.isInitializing, isFalse);
      expect(h.controller.isGuestActionBusy, isFalse);
      expect(h.controller.isConnected, isTrue);
      expect(h.controller.notice, isNull);
      expect(h.tunnel.disconnectCalls, 0);
      expect(h.store.causes, isEmpty);
    });

    test('back in the app, once: not again at each return', () async {
      final h = await _guest(remaining: const Duration(days: 20));
      expect(h.api.createdCredentials, isEmpty, reason: observe(h));
      h.store.accountSessions['guest-a'] = session(
        'guest-token',
        DateTime.now().add(const Duration(days: 2)),
      );
      final later = h.nextProcess();
      addTearDown(later.close);
      later.tunnel.state = _recovering;
      await later.controller.initialize();
      await pumpEventQueue();
      // Not while the tunnel recovers: native code owns its resume record.
      expect(later.api.createdCredentials, isEmpty, reason: observe(later));
      later.tunnel.emit(connectedAt(frankfurt));
      // A device clock far ahead makes the new session look short too.
      later.api.createExpiry = DateTime.now().add(const Duration(days: 3));
      for (var i = 0; i < 3; i++) {
        await _leaveAndComeBack(later);
      }
      expect(later.api.createdCredentials, hasLength(1));
      expect(later.controller.token, 'token-a1');
    });

    test('control: far from its end, nothing is asked', () async {
      final h = await _guest(remaining: const Duration(days: 20));
      await _leaveAndComeBack(h);
      expect(h.api.createdCredentials, isEmpty);
      expect(h.controller.token, 'guest-token');
    });

    test('a failure keeps the current session silently, and the server\'s '
        'delay holds the next attempt', () async {
      final h = await _guest(
        remaining: const Duration(days: 5),
        started: false,
      );
      h.api.createFailures.add(
        const ApiException(
          statusCode: 429,
          errorCode: 'rate_limited',
          retryAfterSeconds: 600,
        ),
      );
      await h.controller.initialize();
      await pumpEventQueue();
      expect(h.api.createdCredentials, hasLength(1), reason: observe(h));
      await _leaveAndComeBack(h);
      expect(h.api.createdCredentials, hasLength(1));
      expect(h.controller.token, 'guest-token');
      expect(h.controller.isGuestActionBusy, isFalse);
      expect(h.controller.notice, isNull);
      expect(h.controller.guestMessageKey, isNull);
      await h.controller.connect();
      await pumpEventQueue();
      expect(h.controller.isConnected, isTrue, reason: observe(h));
    });

    test('a refusal ends nothing before the session\'s own end', () async {
      final h = await _guest(
        remaining: const Duration(days: 5),
        started: false,
      );
      h.api.createFailures.add(_claimedElsewhere);
      await h.controller.initialize();
      await pumpEventQueue();
      await _leaveAndComeBack(h);
      expect(h.api.createdCredentials, hasLength(1), reason: observe(h));
      expect(h.controller.isSignedIn, isTrue);
      expect(h.controller.token, 'guest-token');
      expect(h.controller.notice, isNull);
      expect(h.controller.guestMessageKey, isNull);
    });

    test('a connection asked meanwhile is neither cancelled nor held', () async {
      final h = await _guest(
        remaining: const Duration(days: 5),
        started: false,
      );
      final answer = Completer<void>();
      h.api.onCreate = () => answer.future;
      await h.controller.initialize();
      await pumpEventQueue();
      expect(h.controller.isInitializing, isFalse, reason: observe(h));
      expect(h.api.createdCredentials, hasLength(1));
      await h.controller.connect();
      await pumpEventQueue();
      expect(h.tunnel.connections, [frankfurt.id], reason: observe(h));
      answer.complete();
      await pumpEventQueue();
      expect(h.controller.isConnected, isTrue);
      expect(h.controller.token, 'token-a1');
    });

    test('a request its former token was refused goes on with the new one', () async {
      final h = await _guest(
        remaining: const Duration(days: 5),
        tunnel: connectedAt(frankfurt),
        started: false,
      );
      final created = Completer<void>();
      h.api.onCreate = () => created.future;
      await h.controller.initialize();
      await pumpEventQueue();
      final refused = Completer<void>();
      h.api.onDevices = (token) async {
        if (token != 'guest-token') return storedDeviceListed(token);
        await refused.future;
        throw unauthorized;
      };
      h.api.deviceTokens.clear();
      final read = h.controller.refreshDevices();
      await pumpEventQueue();
      created.complete();
      await pumpEventQueue();
      expect(h.controller.token, 'token-a1', reason: observe(h));
      refused.complete();
      await read;
      await pumpEventQueue();
      expect(h.api.deviceTokens, ['guest-token', 'token-a1']);
      expect(h.api.createdCredentials, hasLength(1));
      expect(h.controller.notice, isNull, reason: observe(h));
    });

    test('a sign-out during it is not undone', () async {
      final h = await _guest(
        remaining: const Duration(days: 5),
        started: false,
      );
      final answer = Completer<void>();
      h.api.onCreate = () => answer.future;
      await h.controller.initialize();
      await h.controller.signOut();
      answer.complete();
      await pumpEventQueue();
      expect(h.controller.isSignedIn, isFalse, reason: observe(h));
      expect(h.store.replacements, isEmpty);
      expect(h.store.stored, isNull);
    });
  });

  group('a guest restoration that failed first', () {
    test('its session past its end meanwhile, the retry resumes the '
        'guest', () async {
      final h = await _guest(
        remaining: const Duration(milliseconds: 600),
        started: false,
      );
      h.api.meScript['guest-token'] = <Object>[_unreachable, _unreachable];
      await h.controller.initialize();
      await pumpEventQueue();
      expect(h.controller.hasPendingAccountRestoration, isTrue);
      await Future<void>.delayed(const Duration(milliseconds: 700));
      await h.controller.retryAccountRestoration();
      await pumpEventQueue();
      expect(h.controller.isSignedIn, isTrue, reason: observe(h));
      expect(h.controller.token, 'token-a1');
      expect(h.store.causes, isEmpty);
    });

    test('a token refused between the profile and the device list renews it '
        'instead of ending the session', () async {
      final h = await _guest(
        remaining: const Duration(days: 20),
        started: false,
      );
      h.api.onDevices = (token) async => token == 'guest-token'
          ? throw unauthorized
          : await storedDeviceListed(token);
      await h.controller.initialize();
      await pumpEventQueue();
      expect(h.controller.isSignedIn, isTrue, reason: observe(h));
      expect(h.controller.token, 'token-a1');
      expect(h.controller.isInitializing, isFalse);
      expect(h.store.causes, isEmpty);
    });

    test('control: a refused renewal still ends that session', () async {
      final h = await _guest(
        remaining: const Duration(milliseconds: 600),
        started: false,
      );
      h.api.meScript['guest-token'] = <Object>[_unreachable, _unreachable];
      h.api.createFailures.add(unauthorized);
      await h.controller.initialize();
      await pumpEventQueue();
      await Future<void>.delayed(const Duration(milliseconds: 700));
      await h.controller.retryAccountRestoration();
      await pumpEventQueue();
      expect(h.controller.isSignedIn, isFalse, reason: observe(h));
      expect(h.store.causes, [SessionEndCause.expired]);
      expect(h.controller.notice?.arguments['code'], 'unauthorized');
    });
  });

  group('a command given while a refused guest token is being renewed', () {
    /// Its renewal is under way, held until [release] completes.
    Future<(SessionHarness, Completer<void>)> renewing({
      VpnRuntimeState tunnel = _idle,
      SessionTunnel? gateway,
    }) async {
      final h = await _guest(
        remaining: const Duration(days: 20),
        tunnel: tunnel,
        gateway: gateway,
      );
      final release = Completer<void>();
      h.api.onCreate = () => release.future;
      h.api.onDevices = (token) async => token == 'guest-token'
          ? throw unauthorized
          : await storedDeviceListed(token);
      unawaited(h.controller.refreshDevices());
      await pumpEventQueue();
      expect(h.api.createdCredentials, hasLength(1), reason: observe(h));
      expect(h.controller.isConnecting, isFalse);
      expect(h.controller.isIdentityBusy, isFalse);
      // A read sent meanwhile is answered once the token has changed.
      h.api.onDevices = (token) async {
        if (!release.isCompleted) {
          await release.future;
          await pumpEventQueue();
        }
        return storedDeviceListed(token);
      };
      return (h, release);
    }

    final commands = <String, Future<void> Function(SessionHarness h)>{
      'removing this device': (h) async {
        await h.controller.revokeDevice(h.controller.deviceList.devices.single);
        expect(h.api.revokedDevices.map((call) => call.$2), ['device-a']);
        expect(h.controller.notice, isNotNull);
      },
      'connecting': (h) async {
        await h.controller.connect();
        expect(h.tunnel.connections, [frankfurt.id]);
      },
      'changing location': (h) async {
        await h.controller.changeLocationAndConnect(paris);
        expect(h.tunnel.connections, [paris.id]);
      },
    };
    for (final MapEntry(key: name, value: command) in commands.entries) {
      test('$name waits for it, then is done with the new token', () async {
        final (h, release) = await renewing();
        final asked = command(h);
        await pumpEventQueue();
        release.complete();
        await asked;
        await pumpEventQueue();
        expect(h.controller.token, 'token-a1', reason: observe(h));
        expect(h.controller.isIdentityBusy, isFalse);
        expect(h.controller.isConnecting, isFalse);
      });
    }

    // Shown as the work it becomes: its button waits, and no other command
    // slips in before it.
    for (final (name, removal, command) in [
      (
        'a removal',
        true,
        (SessionHarness h) => h.controller.revokeDevice(
          h.controller.deviceList.devices.single,
        ),
      ),
      (
        'a new identity',
        false,
        (SessionHarness h) => h.controller.resetRevokedIdentity(),
      ),
    ]) {
      test('$name asked shows at once, before that renewal ends', () async {
        final (h, release) = await renewing();
        var told = 0;
        h.controller.addListener(() => told++);
        final asked = command(h);
        await pumpEventQueue();
        expect(told, greaterThan(0));
        expect(h.controller.isIdentityBusy, isTrue, reason: observe(h));
        expect(h.controller.isRevoking, removal);
        await h.controller.connect();
        expect(h.controller.isConnecting, isFalse);
        expect(h.api.revokedDevices, isEmpty);
        expect(h.tunnel.connections, isEmpty);
        release.complete();
        await asked;
        await pumpEventQueue();
        expect(h.controller.token, 'token-a1', reason: observe(h));
        expect(h.controller.isIdentityBusy, isFalse);
        expect(h.api.revokedDevices, hasLength(removal ? 1 : 0));
        expect(h.tunnel.connections, hasLength(removal ? 0 : 1));
      });
    }

    test('a stop during that wait cancels the connection asked', () async {
      final (h, release) = await renewing();
      final asked = h.controller.connect();
      await pumpEventQueue();
      expect(h.controller.canCancelConnectionAttempt, isTrue);
      await h.controller.cancelConnectionAttempt();
      release.complete();
      await asked;
      await pumpEventQueue();
      expect(h.tunnel.connections, isEmpty, reason: observe(h));
      expect(h.controller.isConnecting, isFalse);
      expect(h.controller.token, 'token-a1');
    });

    test('« Disconnect » stops the tunnel, its token renewed while Android '
        'told its permanent VPN', () async {
      final tunnel = _SystemTunnel();
      final (h, release) = await renewing(
        tunnel: connectedAt(frankfurt),
        gateway: tunnel,
      );
      final told = Completer<void>();
      tunnel.hold = told.future;
      final asked = h.controller.requestUserDisconnect();
      await pumpEventQueue();
      release.complete();
      await pumpEventQueue();
      expect(h.controller.token, 'token-a1', reason: observe(h));
      told.complete();
      await asked;
      expect(tunnel.userStops, 1, reason: observe(h));
      expect(h.controller.isTunnelActive, isFalse);
      expect(h.controller.isSignedIn, isTrue);
    });

    test('a stop that fails is still said, its token renewed meanwhile', () async {
      final stopped = Completer<void>();
      final tunnel = _SystemTunnel()
        ..stopping = stopped.future
        ..stopFailure = const NativeVpnException('tunnel_stop_timeout');
      final (h, release) = await renewing(
        tunnel: connectedAt(frankfurt),
        gateway: tunnel,
      );
      final asked = h.controller.requestUserDisconnect();
      await pumpEventQueue();
      expect(tunnel.userStops, 1);
      release.complete();
      await pumpEventQueue();
      expect(h.controller.token, 'token-a1', reason: observe(h));
      stopped.complete();
      await asked;
      expect(h.controller.tunnelState.phase, VpnRuntimePhase.error);
      expect(h.controller.notice, isNotNull, reason: observe(h));
    });

    test('a sign-out during that wait removes nothing', () async {
      final (h, release) = await renewing();
      final asked = h.controller.revokeDevice(
        h.controller.deviceList.devices.single,
      );
      await h.controller.signOut();
      release.complete();
      expect(await asked, isFalse);
      expect(h.api.revokedDevices, isEmpty);
      expect(h.controller.isSignedIn, isFalse);
      expect(h.controller.isRevoking, isFalse);
      expect(h.controller.isIdentityBusy, isFalse);
    });

    test('a renewal that fails for now does not stop a connection its token '
        'still allows', () async {
      final (h, release) = await renewing();
      h.api.createFailures.add(_unreachable);
      final asked = h.controller.connect();
      h.api.onDevices = storedDeviceListed;
      release.complete();
      await asked;
      await pumpEventQueue();
      expect(h.tunnel.connections, [frankfurt.id], reason: observe(h));
      expect(h.controller.token, 'guest-token');
    });
  });

  group('a guest session at its end whose renewal is refused', () {
    for (final (String name, ApiException refusal, String? message)
        in <(String, ApiException, String?)>[
          ('its purchase now belongs to an account', _claimedElsewhere,
              'guest.loginRequired'),
          ('its credential is refused', unauthorized, null),
        ]) {
      test('$name: Connect ends it as an expiry, not as a service that is '
          'unavailable for now', () async {
        final h = await _guest(remaining: const Duration(seconds: 60));
        h.api.onCreate = () async => throw refusal;
        await h.controller.connect();
        await pumpEventQueue();
        expect(h.controller.isSignedIn, isFalse, reason: observe(h));
        expect(h.store.causes, [SessionEndCause.expired]);
        expect(h.controller.notice?.arguments['code'], 'unauthorized');
        expect(h.controller.guestMessageKey, isNull);
        // What the welcome page says at the next return to the app.
        await _leaveAndComeBack(h);
        expect(h.controller.guestMessageKey, message);
      });

      test('$name, behind a running tunnel: that tunnel stays, and the expiry '
          'is said', () async {
        final h = await _guest(
          remaining: const Duration(seconds: 60),
          tunnel: connectedAt(frankfurt),
        );
        h.api.onCreate = () async => throw refusal;
        await h.controller.changeLocationAndConnect(paris);
        await pumpEventQueue();
        expect(h.tunnel.disconnectCalls, 0, reason: observe(h));
        expect(h.controller.isConnected, isTrue);
        expect(h.controller.isSignedIn, isTrue);
        expect(h.store.causes, isEmpty);
        expect(h.controller.notice?.arguments['code'], 'unauthorized');
      });
    }

    test('past its end, the return to the app says it too', () async {
      final h = await _guest(remaining: const Duration(milliseconds: 600));
      h.api.onCreate = () async => throw unauthorized;
      await Future<void>.delayed(const Duration(milliseconds: 700));
      await _leaveAndComeBack(h);
      expect(h.controller.notice?.arguments['code'], 'unauthorized');
      expect(h.controller.guestMessageKey, isNull);
    });

    for (final (String name, Object failure) in <(String, Object)>[
      (
        'a service unavailable',
        const ApiException(statusCode: 503, errorCode: 'service_unavailable'),
      ),
      ('an answer that cannot be read', const ApiProtocolException()),
    ]) {
      test('control: $name is no refusal', () async {
        final h = await _guest(remaining: const Duration(seconds: 60));
        h.api.onCreate = () async => throw failure;
        await h.controller.connect();
        await pumpEventQueue();
        expect(h.controller.isSignedIn, isTrue, reason: observe(h));
        expect(h.controller.notice?.messageKey, 'guest.serviceUnavailable');
        expect(h.store.causes, isEmpty);
      });
    }
  });

  group('a guest never created by the server', () {
    test('its unasked resume shows nothing: it needs the user\'s '
        'consent', () async {
      final h = SessionHarness();
      addTearDown(h.close);
      h.store.credential = guestCredential;
      h.store.autoResume = true;
      h.api.onCreate = () async => throw const ApiException(
        statusCode: 400,
        errorCode: 'invalid_guest_request',
      );
      await h.controller.initialize();
      await pumpEventQueue();
      for (var i = 0; i < 2; i++) {
        await _leaveAndComeBack(h);
      }
      expect(h.controller.isSignedIn, isFalse);
      expect(h.controller.guestMessageKey, isNull, reason: observe(h));
      expect(h.controller.notice, isNull);
      // The next purchase presents the same credential.
      expect(h.store.credential, guestCredential);
      expect(h.store.autoResume, isTrue);
    });

    test('control: a purchase owned by an account is still said', () async {
      final h = SessionHarness();
      addTearDown(h.close);
      h.store.credential = guestCredential;
      h.store.autoResume = true;
      h.api.onCreate = () async => throw _claimedElsewhere;
      await h.controller.initialize();
      await pumpEventQueue();
      expect(h.controller.guestMessageKey, 'guest.loginRequired');
    });
  });

  group('a location change behind a tunnel that no longer answers', () {
    /// Nothing leaves the device while that tunnel is in place.
    void blockedByTunnel(SessionHarness h) {
      Future<void> blocked() async {
        if (h.tunnel.state.phase != VpnRuntimePhase.idle) throw _unreachable;
      }

      h.api.onCreate = blocked;
      h.api.onLocations = blocked;
      h.api.onDevices = (token) async {
        await blocked();
        return storedDeviceListed(token);
      };
    }

    test('control: a valid session changes it', () async {
      final h = await _guest(
        remaining: const Duration(days: 20),
        tunnel: connectedAt(frankfurt),
      );
      h.tunnel.emit(_recovering);
      await pumpEventQueue();
      blockedByTunnel(h);
      await h.controller.changeLocationAndConnect(paris);
      await pumpEventQueue();
      expect(h.tunnel.connections, [paris.id], reason: observe(h));
    });

    for (final (String name, Duration remaining, Duration wait)
        in <(String, Duration, Duration)>[
          ('about to end', const Duration(seconds: 60), Duration.zero),
          (
            'past its end',
            const Duration(milliseconds: 600),
            const Duration(milliseconds: 700),
          ),
        ]) {
      test('a guest session $name is renewed once that tunnel is '
          'stopped', () async {
        final h = await _guest(
          remaining: remaining,
          tunnel: connectedAt(frankfurt),
        );
        h.tunnel.emit(_recovering);
        await pumpEventQueue();
        blockedByTunnel(h);
        await Future<void>.delayed(wait);
        expect(h.controller.canChangeLocation, isTrue);
        await h.controller.changeLocationAndConnect(paris);
        await pumpEventQueue();
        expect(h.tunnel.connections, [paris.id], reason: observe(h));
        expect(h.controller.token, isNot('guest-token'));
        expect(h.controller.isChangingLocation, isFalse);
      });
    }

    test('a tunnel that carries traffic is still kept until the session is '
        'renewed', () async {
      final h = await _guest(
        remaining: const Duration(seconds: 60),
        tunnel: connectedAt(frankfurt),
      );
      h.api.onCreate = () async => throw _unreachable;
      await h.controller.changeLocationAndConnect(paris);
      await pumpEventQueue();
      expect(h.tunnel.disconnectCalls, 0, reason: observe(h));
      expect(h.controller.isConnected, isTrue);
      expect(h.controller.notice?.messageKey, 'guest.serviceUnavailable');
    });
  });
}
