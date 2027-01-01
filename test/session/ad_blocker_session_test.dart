// The account's ad blocker against the session rules: a guest token renewal
// is not a failure, a save whose answer is lost shows what the server holds,
// a missing route hides the choice and a return to the screen reads it again.
import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/app_controller.dart';
import 'package:fuzevpn_android/core/api_exception.dart';
import 'package:fuzevpn_android/core/dns_filter.dart';
import 'package:fuzevpn_android/core/models.dart';
import 'package:fuzevpn_android/core/repositories.dart';
import 'package:fuzevpn_android/native_vpn_bridge.dart';

import 'support/session_harness.dart';

const _idle = VpnRuntimeState(phase: VpnRuntimePhase.idle);
const _lost = ApiNetworkException();

Future<SessionHarness> _signedInGuest() async {
  final h = SessionHarness.guest(session('guest-token'), tunnel: _idle);
  h.store.deviceIds['guest-a'] = 'device-a';
  h.api.onDevices = storedDeviceListed;
  await h.controller.initialize();
  expect(h.controller.isSignedIn, isTrue, reason: observe(h));
  return h;
}

Future<SessionHarness> _signedInAccount() async {
  final h = SessionHarness();
  h.store.activeUser = 'registered-b';
  h.store.accountSessions['registered-b'] = session('token-b');
  h.store.deviceIds['registered-b'] = 'device-a';
  h.tunnel.state = _idle;
  await h.controller.initialize();
  expect(h.controller.isSignedIn, isTrue, reason: observe(h));
  return h;
}

List<String> _requests(SessionHarness h) =>
    h.api.dnsFilterCalls.map(((String, String) call) => call.$1).toList();

/// Another account request, refused with the first guest token: it renews.
Future<DeviceList> _refusingGuestToken(String token) async {
  if (token == 'guest-token') throw unauthorized;
  return storedDeviceListed(token);
}

void main() {
  group('a guest token renewal', () {
    test('renews a refused read and reads with the new token', () async {
      final h = await _signedInGuest();
      addTearDown(h.close);
      h.api.onDnsFilter = (String token) async {
        if (token == 'guest-token') throw unauthorized;
        return const DnsFilterSettings(adBlocking: true, available: true);
      };
      await h.controller.loadAdBlocker();
      await pumpEventQueue();
      expect(h.api.dnsFilterCalls, <(String, String)>[
        ('GET', 'guest-token'),
        ('GET', 'token-a1'),
      ], reason: observe(h));
      expect(h.controller.token, 'token-a1');
      expect(h.controller.adBlocking, isTrue);
      expect(h.controller.adBlockerLoadFailed, isFalse);
      expect(h.controller.adBlockerBusy, isFalse);
      expect(h.controller.notice, isNull);
      expect(h.store.clears, isEmpty);
    });

    test('renews a refused save and saves once more', () async {
      final h = await _signedInGuest();
      addTearDown(h.close);
      await h.controller.loadAdBlocker();
      h.api.onUpdateDnsFilter = (String token, bool adBlocking) async {
        if (token == 'guest-token') throw unauthorized;
        return h.api.dnsFilterSettings = DnsFilterSettings(
          adBlocking: adBlocking,
          available: true,
        );
      };
      await h.controller.setAdBlocking(true);
      await pumpEventQueue();
      expect(h.api.dnsFilterCalls, <(String, String)>[
        ('GET', 'guest-token'),
        ('PUT true', 'guest-token'),
        ('PUT true', 'token-a1'),
      ], reason: observe(h));
      expect(h.controller.adBlocking, isTrue);
      expect(h.controller.adBlockerSaveFailed, isFalse);
      expect(h.store.clears, isEmpty);
    });

    test(
      'renewed by another request, a late refusal reads once more',
      () async {
        final h = await _signedInGuest();
        addTearDown(h.close);
        final refused = Completer<void>();
        h.api
          ..onDnsFilter = ((String token) async {
            if (token == 'guest-token') {
              await refused.future;
              throw unauthorized;
            }
            return const DnsFilterSettings(adBlocking: true, available: true);
          })
          ..onDevices = _refusingGuestToken;
        final Future<void> load = h.controller.loadAdBlocker();
        await pumpEventQueue();
        await h.controller.refreshDevices();
        expect(h.controller.token, 'token-a1', reason: observe(h));
        refused.complete();
        await load;
        expect(h.api.createdCredentials, <String>[guestCredential]);
        expect(h.api.dnsFilterCalls, <(String, String)>[
          ('GET', 'guest-token'),
          ('GET', 'token-a1'),
        ], reason: observe(h));
        expect(h.controller.adBlocking, isTrue);
        expect(h.controller.adBlockerLoadFailed, isFalse);
        expect(h.controller.adBlockerBusy, isFalse);
        expect(h.store.clears, isEmpty);
      },
    );

    test('refused while another request\'s renewal stores its token, reads '
        'with the new token once it is adopted', () async {
      final h = await _signedInGuest();
      addTearDown(h.close);
      final refused = Completer<void>();
      final stored = Completer<void>();
      h.api
        ..onDnsFilter = ((String token) async {
          if (token == 'guest-token') {
            await refused.future;
            throw unauthorized;
          }
          return const DnsFilterSettings(adBlocking: true, available: true);
        })
        ..onDevices = _refusingGuestToken;
      h.store.onReplace = () => stored.future;
      final Future<void> load = h.controller.loadAdBlocker();
      await pumpEventQueue();
      final Future<void> devices = h.controller.refreshDevices();
      await pumpEventQueue();
      // The old operation is retired; the new token is not adopted yet.
      expect(h.store.replacements, <String>['token-a1'], reason: observe(h));
      expect(h.controller.token, 'guest-token');
      refused.complete();
      await pumpEventQueue();
      expect(h.api.dnsFilterCalls, <(String, String)>[
        ('GET', 'guest-token'),
      ], reason: observe(h));
      stored.complete();
      await devices;
      await load;
      expect(h.controller.token, 'token-a1');
      expect(h.api.createdCredentials, <String>[guestCredential]);
      expect(h.api.dnsFilterCalls, <(String, String)>[
        ('GET', 'guest-token'),
        ('GET', 'token-a1'),
      ], reason: observe(h));
      expect(h.controller.adBlocking, isTrue);
      expect(h.controller.adBlockerLoadFailed, isFalse);
      expect(h.controller.notice, isNull);
      expect(h.store.clears, isEmpty);
    });

    test(
      'renewed by another request, a save answered meanwhile holds',
      () async {
        final h = await _signedInGuest();
        addTearDown(h.close);
        await h.controller.loadAdBlocker();
        final answered = Completer<void>();
        h.api
          ..onUpdateDnsFilter = ((String _, bool adBlocking) async {
            await answered.future;
            return h.api.dnsFilterSettings = DnsFilterSettings(
              adBlocking: adBlocking,
              available: true,
            );
          })
          ..onDevices = _refusingGuestToken;
        final Future<void> save = h.controller.setAdBlocking(true);
        await pumpEventQueue();
        await h.controller.refreshDevices();
        expect(h.controller.token, 'token-a1', reason: observe(h));
        answered.complete();
        await save;
        expect(h.api.dnsFilterCalls, <(String, String)>[
          ('GET', 'guest-token'),
          ('PUT true', 'guest-token'),
        ], reason: observe(h));
        expect(h.controller.adBlocking, isTrue);
        expect(h.controller.adBlockerSaveFailed, isFalse);
        expect(h.controller.adBlockerBusy, isFalse);
      },
    );

    test('refused again fails once, without another renewal', () async {
      final h = await _signedInGuest();
      addTearDown(h.close);
      h.api.onDnsFilter = (String _) async => throw unauthorized;
      await h.controller.loadAdBlocker();
      await pumpEventQueue();
      expect(h.api.createdCredentials, <String>[guestCredential]);
      expect(h.api.dnsFilterCalls, <(String, String)>[
        ('GET', 'guest-token'),
        ('GET', 'token-a1'),
      ], reason: observe(h));
      expect(h.controller.adBlockerLoadFailed, isTrue);
      expect(h.controller.adBlockerBusy, isFalse);
      expect(h.controller.isSignedIn, isTrue);
      expect(h.store.clears, isEmpty);
    });
  });

  group('a save whose answer is lost', () {
    Future<void> saveWithLostAnswer(
      SessionHarness h, {
      Completer<DnsFilterSettings>? recovery,
    }) async {
      await h.controller.loadAdBlocker();
      expect(h.controller.adBlocking, isFalse);
      h.api.onUpdateDnsFilter = (String _, bool adBlocking) async {
        h.api.dnsFilterSettings = DnsFilterSettings(
          adBlocking: adBlocking,
          available: true,
        );
        throw _lost;
      };
      if (recovery != null) h.api.onDnsFilter = (_) => recovery.future;
      await h.controller.setAdBlocking(true);
    }

    test('shows the new choice when the server applied it', () async {
      final h = await _signedInAccount();
      addTearDown(h.close);
      await saveWithLostAnswer(h);
      expect(_requests(h), <String>['GET', 'PUT true', 'GET']);
      expect(h.controller.adBlocking, isTrue);
      expect(h.controller.adBlockerSaveFailed, isFalse);
      expect(h.controller.adBlockerLoadFailed, isFalse);
      expect(h.controller.adBlockerBusy, isFalse);
    });

    test('returns during recovery schedule one fresh read', () async {
      final h = await _signedInAccount();
      addTearDown(h.close);
      final recovery = Completer<DnsFilterSettings>();
      final save = saveWithLostAnswer(h, recovery: recovery);
      await pumpEventQueue();
      expect(_requests(h), <String>['GET', 'PUT true', 'GET']);
      final old = h.api.dnsFilterSettings;
      expect(old.adBlocking, isTrue);

      // Another device switches the blocker off after the recovery answer
      // was prepared. Neither return should race the read already under way.
      h.api
        ..onDnsFilter = null
        ..dnsFilterSettings = const DnsFilterSettings(
          adBlocking: false,
          available: true,
        );
      final first = h.controller.refreshAdBlocker();
      final second = h.controller.refreshAdBlocker();
      await pumpEventQueue();
      expect(_requests(h), <String>['GET', 'PUT true', 'GET']);
      expect(h.controller.adBlockerBusy, isTrue);
      recovery.complete(old);
      await Future.wait([save, first, second]);
      expect(_requests(h), <String>['GET', 'PUT true', 'GET', 'GET']);
      expect(h.controller.adBlocking, isFalse);
      expect(h.controller.adBlockerSaveFailed, isFalse);
      expect(h.controller.adBlockerLoadFailed, isFalse);
      expect(h.controller.adBlockerBusy, isFalse);
    });

    test('a refresh queued during recovery stays in its session', () async {
      final h = await _signedInAccount();
      addTearDown(h.close);
      final recovery = Completer<DnsFilterSettings>();
      final save = saveWithLostAnswer(h, recovery: recovery);
      await pumpEventQueue();
      expect(_requests(h), <String>['GET', 'PUT true', 'GET']);
      final refresh = h.controller.refreshAdBlocker();
      await h.controller.signOut();
      await pumpEventQueue();
      expect(
        await h.controller.signIn(
          email: 'b@example.test',
          password: 'fixture-password',
        ),
        isTrue,
        reason: observe(h),
      );
      recovery.complete(h.api.dnsFilterSettings);
      await Future.wait([save, refresh]);
      expect(_requests(h), <String>['GET', 'PUT true', 'GET']);
      expect(h.controller.adBlocking, isNull);
      expect(h.controller.adBlockerNeedsLoad, isTrue);
      expect(h.controller.adBlockerBusy, isFalse);
    });

    test('a missing route during recovery cancels the queued read', () async {
      final h = await _signedInAccount();
      addTearDown(h.close);
      final recovery = Completer<DnsFilterSettings>();
      final save = saveWithLostAnswer(h, recovery: recovery);
      await pumpEventQueue();
      expect(_requests(h), <String>['GET', 'PUT true', 'GET']);
      final refresh = h.controller.refreshAdBlocker();
      recovery.completeError(
        const ApiException(statusCode: 404, errorCode: 'not_found'),
      );
      await Future.wait([save, refresh]);
      expect(_requests(h), <String>['GET', 'PUT true', 'GET']);
      expect(h.controller.supportsAdBlocker, isFalse);
      expect(h.controller.adBlockerBusy, isFalse);
      expect(h.controller.isSignedIn, isTrue);
    });

    test('puts back and says so when the server kept the choice', () async {
      final h = await _signedInAccount();
      addTearDown(h.close);
      await h.controller.loadAdBlocker();
      h.api.onUpdateDnsFilter = (String _, bool _) async => throw _lost;
      await h.controller.setAdBlocking(true);
      expect(_requests(h), <String>['GET', 'PUT true', 'GET']);
      expect(h.controller.adBlocking, isFalse);
      expect(h.controller.adBlockerSaveFailed, isTrue);
    });

    test('shows no choice while the server value cannot be read', () async {
      final h = await _signedInAccount();
      addTearDown(h.close);
      await h.controller.loadAdBlocker();
      h.api
        ..onUpdateDnsFilter = ((String _, bool adBlocking) async {
          h.api.dnsFilterSettings = DnsFilterSettings(
            adBlocking: adBlocking,
            available: true,
          );
          throw const ApiException(statusCode: 504, errorCode: 'api_error');
        })
        ..onDnsFilter = ((String _) async => throw _lost);
      await h.controller.setAdBlocking(true);
      // The same choice, asked again twice before the value is read.
      expect(_requests(h), <String>[
        'GET',
        ...List.filled(3, 'PUT true'),
        'GET',
      ]);
      expect(h.controller.adBlocking, isNull);
      expect(h.controller.adBlockerLoadFailed, isTrue);
      expect(h.controller.adBlockerSaveFailed, isFalse);
      expect(h.controller.adBlockerNeedsLoad, isFalse);

      h.api.onDnsFilter = null;
      await h.controller.loadAdBlocker();
      expect(h.controller.adBlocking, isTrue);
      expect(h.controller.adBlockerLoadFailed, isFalse);
    });

    test('control: a refusal puts back the choice without reading', () async {
      final h = await _signedInAccount();
      addTearDown(h.close);
      await h.controller.loadAdBlocker();
      h.api.onUpdateDnsFilter = (String _, bool _) async =>
          throw const ApiException(statusCode: 429, errorCode: 'rate_limited');
      await h.controller.setAdBlocking(true);
      // Refused each of the three times.
      expect(_requests(h), <String>['GET', ...List.filled(3, 'PUT true')]);
      expect(h.controller.adBlocking, isFalse);
      expect(h.controller.adBlockerSaveFailed, isTrue);
      expect(h.controller.adBlockerLoadFailed, isFalse);
    });
  });

  group('a failed save, once the choice is read again', () {
    Future<SessionHarness> refused() async {
      final h = await _signedInAccount();
      addTearDown(h.close);
      await h.controller.loadAdBlocker();
      h.api.onUpdateDnsFilter = (String _, bool _) async =>
          throw const ApiException(statusCode: 429, errorCode: 'rate_limited');
      await h.controller.setAdBlocking(true);
      expect(h.controller.adBlockerSaveFailed, isTrue);
      return h;
    }

    test('is over when the account now holds that choice', () async {
      final h = await refused();
      h.api.dnsFilterSettings = const DnsFilterSettings(
        adBlocking: true,
        available: false,
      );
      await h.controller.refreshAdBlocker();
      expect(h.controller.adBlocking, isTrue);
      expect(h.controller.adBlockerSaveFailed, isFalse);
      expect(h.controller.adBlockerAvailable, isFalse);
    });

    test('still stands while the account keeps the other choice', () async {
      final h = await refused();
      await h.controller.refreshAdBlocker();
      expect(h.controller.adBlocking, isFalse);
      expect(h.controller.adBlockerSaveFailed, isTrue);
      // A failed read proves nothing.
      h.api.onDnsFilter = (String _) async => throw _lost;
      await h.controller.refreshAdBlocker();
      expect(h.controller.adBlockerSaveFailed, isTrue);
      expect(h.controller.adBlockerLoadFailed, isTrue);
    });
  });

  test('an answer that contradicts the saved choice says it was not '
      'saved', () async {
    final h = await _signedInAccount();
    addTearDown(h.close);
    await h.controller.loadAdBlocker();
    h.api.onUpdateDnsFilter = (String _, bool _) async =>
        h.api.dnsFilterSettings;
    await h.controller.setAdBlocking(true);
    expect(_requests(h), <String>['GET', 'PUT true']);
    expect(h.controller.adBlocking, isFalse);
    expect(h.controller.adBlockerSaveFailed, isTrue);
    expect(h.controller.adBlockerLoadFailed, isFalse);
  });

  test('a server without the route offers no ad blocker', () async {
    final h = await _signedInAccount();
    addTearDown(h.close);
    expect(h.controller.supportsAdBlocker, isTrue);
    h.api.onDnsFilter = (String _) async =>
        throw const ApiException(statusCode: 404, errorCode: 'not_found');
    await h.controller.loadAdBlocker();
    expect(h.controller.supportsAdBlocker, isFalse);
    expect(h.controller.adBlockerNeedsLoad, isFalse);
    expect(h.controller.adBlockerLoadFailed, isFalse);
    await h.controller.refreshAdBlocker();
    await h.controller.loadAdBlocker();
    expect(_requests(h), <String>['GET']);
  });

  // Android then sends the names to that provider, not to the VPN servers.
  group('a provider set in Android\'s Private DNS', () {
    Future<SessionHarness> connected({required bool adBlocking}) async {
      final h = await _signedInAccount();
      addTearDown(h.close);
      h.api.dnsFilterSettings = DnsFilterSettings(
        adBlocking: adBlocking,
        available: true,
      );
      h.tunnel.privateDns = true;
      h.tunnel.emit(connectedAt(frankfurt));
      await h.controller.loadAdBlocker();
      await pumpEventQueue();
      return h;
    }

    test('is told while the blocker is on and the VPN connected', () async {
      final h = await connected(adBlocking: true);
      expect(h.controller.adBlockerMayBeBypassed, isTrue, reason: observe(h));
      h.tunnel.emit(const VpnRuntimeState(phase: VpnRuntimePhase.connecting));
      await pumpEventQueue();
      expect(h.controller.adBlockerMayBeBypassed, isFalse);
      h.tunnel.emit(connectedAt(frankfurt));
      await pumpEventQueue();
      expect(h.controller.adBlockerMayBeBypassed, isTrue);
      // The service turned the blocker off for everyone: the card says that.
      h.api.dnsFilterSettings = const DnsFilterSettings(
        adBlocking: true,
        available: false,
      );
      await h.controller.refreshAdBlocker();
      expect(h.controller.adBlockerMayBeBypassed, isFalse);
    });

    test('says nothing while the blocker is off', () async {
      final h = await connected(adBlocking: false);
      expect(h.controller.adBlockerMayBeBypassed, isFalse);
    });

    test('is asked again at each return to the screen', () async {
      final h = await connected(adBlocking: true);
      h.tunnel.privateDns = false;
      await h.controller.refreshAdBlocker();
      await pumpEventQueue();
      expect(h.controller.adBlockerMayBeBypassed, isFalse);
      h.tunnel.privateDns = true;
      await h.controller.refreshAdBlocker();
      await pumpEventQueue();
      expect(h.controller.adBlockerMayBeBypassed, isTrue);
      // An answer that fails says nothing.
      h.tunnel.privateDnsFailure = const NativeVpnException('rpc_failed');
      await h.controller.refreshAdBlocker();
      await pumpEventQueue();
      expect(h.controller.adBlockerMayBeBypassed, isFalse);
    });
  });

  test(
    'returns during a read schedule one fresh read for this session',
    () async {
      final h = await _signedInAccount();
      addTearDown(h.close);
      await h.controller.loadAdBlocker();
      final release = Completer<DnsFilterSettings>();
      h.api.onDnsFilter = (_) => release.future;
      final read = h.controller.refreshAdBlocker();
      await pumpEventQueue();
      expect(_requests(h), <String>['GET', 'GET']);

      // Another device made a choice after the server prepared this answer.
      final old = h.api.dnsFilterSettings;
      h.api
        ..onDnsFilter = null
        ..dnsFilterSettings = const DnsFilterSettings(
          adBlocking: true,
          available: true,
        );
      final again = h.controller.refreshAdBlocker();
      final thrice = h.controller.refreshAdBlocker();
      await pumpEventQueue();
      expect(_requests(h), <String>['GET', 'GET']);
      release.complete(old);
      await Future.wait([read, again, thrice]);
      expect(_requests(h), <String>['GET', 'GET', 'GET']);
      expect(h.controller.adBlocking, isTrue);
      expect(h.controller.adBlockerBusy, isFalse);
    },
  );

  test('a queued refresh does not read on behalf of a new session', () async {
    final h = await _signedInAccount();
    addTearDown(h.close);
    final release = Completer<DnsFilterSettings>();
    h.api.onDnsFilter = (_) => release.future;
    final read = h.controller.loadAdBlocker();
    await pumpEventQueue();
    final again = h.controller.refreshAdBlocker();
    await h.controller.signOut();
    await pumpEventQueue();
    expect(
      await h.controller.signIn(
        email: 'b@example.test',
        password: 'fixture-password',
      ),
      isTrue,
      reason: observe(h),
    );
    release.complete(h.api.dnsFilterSettings);
    await Future.wait([read, again]);
    expect(_requests(h), <String>['GET']);
    expect(h.controller.adBlocking, isNull);
    expect(h.controller.adBlockerNeedsLoad, isTrue);
  });

  test('a return to the screen reads the choice again', () async {
    final h = await _signedInAccount();
    addTearDown(h.close);
    // Nothing is read before the screen asked once.
    await h.controller.refreshAdBlocker();
    expect(h.api.dnsFilterCalls, isEmpty);
    await h.controller.loadAdBlocker();
    expect(h.controller.adBlocking, isFalse);
    expect(h.controller.adBlockerAvailable, isTrue);

    // Changed on another device, then turned off for everyone.
    h.api.dnsFilterSettings = const DnsFilterSettings(
      adBlocking: true,
      available: false,
    );
    await h.controller.refreshAdBlocker();
    expect(_requests(h), <String>['GET', 'GET']);
    expect(h.controller.adBlocking, isTrue);
    expect(h.controller.adBlockerAvailable, isFalse);

    // A failed read keeps the last answer and says so.
    h.api.onDnsFilter = (String _) async => throw _lost;
    await h.controller.refreshAdBlocker();
    expect(h.controller.adBlocking, isTrue);
    expect(h.controller.adBlockerLoadFailed, isTrue);
  });
}
