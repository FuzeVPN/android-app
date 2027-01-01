// The account's SmartDNS against the session rules: a guest is not offered
// it, only the address that was shown is authorized and never through the
// VPN, a change whose answer is lost shows what the server holds, a refusal
// says why, a missing route hides it and a return to the screen reads it
// again.
import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/app_controller.dart';
import 'package:fuzevpn_android/core/api_exception.dart';
import 'package:fuzevpn_android/core/repositories.dart';
import 'package:fuzevpn_android/core/smart_dns.dart';

import 'support/session_harness.dart';

const _idle = VpnRuntimeState(phase: VpnRuntimePhase.idle);
const _lost = ApiNetworkException();

Future<SessionHarness> _signedInGuest() async {
  final h = SessionHarness.guest(session('guest-token'), tunnel: _idle);
  h.store.deviceIds['guest-a'] = 'device-a';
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

/// A signed-in account whose SmartDNS state was read once; [authorized] is
/// the address the server holds for it, if any.
Future<SessionHarness> _loaded({String? authorized = '81.2.69.160'}) async {
  final h = await _signedInAccount();
  h.api.smartDnsStatus = h.api.smartDnsWith(
    ip: authorized,
    keepIp: authorized != null,
  );
  await h.controller.loadSmartDns();
  expect(h.controller.smartDns, h.api.smartDnsStatus, reason: observe(h));
  return h;
}

List<String> _requests(SessionHarness h) =>
    h.api.smartDnsCalls.map(((String, String) call) => call.$1).toList();

ApiException _refusal(int statusCode, String code) =>
    ApiException(statusCode: statusCode, errorCode: code);

/// Holds the next reads of the state until the returned completer completes;
/// they then answer what the server holds.
Completer<void> _holdReads(SessionHarness h) {
  final release = Completer<void>();
  h.api.onSmartDns = (String _) async {
    await release.future;
    return h.api.smartDnsStatus = h.api.smartDnsWith();
  };
  return release;
}

void main() {
  test('a guest is not offered SmartDNS and nothing is asked', () async {
    final h = await _signedInGuest();
    addTearDown(h.close);
    expect(h.controller.supportsSmartDns, isFalse);
    expect(h.controller.smartDnsNeedsLoad, isFalse);
    await h.controller.loadSmartDns();
    await h.controller.refreshSmartDns();
    await h.controller.chooseSmartDnsNode('london-01');
    await h.controller.removeSmartDnsIp();
    expect(h.api.smartDnsCalls, isEmpty);
    expect(h.controller.smartDns, isNull);
  });

  test('a session the service limits is not offered SmartDNS', () async {
    final h = await _signedInAccount();
    addTearDown(h.close);
    expect(h.controller.supportsSmartDns, isTrue);
    expect(h.controller.smartDnsNeedsLoad, isTrue);
    h.api.onSmartDns = (String _) async =>
        throw _refusal(409, 'account_login_required');
    await h.controller.loadSmartDns();
    expect(h.controller.supportsSmartDns, isFalse);
    expect(h.controller.smartDnsLoadFailed, isFalse);
    expect(h.controller.isSignedIn, isTrue);
    await h.controller.loadSmartDns();
    expect(_requests(h), <String>['GET']);
  });

  test('a server without the route offers no SmartDNS', () async {
    final h = await _signedInAccount();
    addTearDown(h.close);
    h.api.onSmartDns = (String _) async => throw _refusal(404, 'not_found');
    await h.controller.loadSmartDns();
    expect(h.controller.supportsSmartDns, isFalse);
    expect(h.controller.smartDnsNeedsLoad, isFalse);
    expect(h.controller.smartDnsLoadFailed, isFalse);
    await h.controller.refreshSmartDns();
    await h.controller.loadSmartDns();
    expect(_requests(h), <String>['GET']);
  });

  for (final refusal in [
    _refusal(404, 'not_found'),
    _refusal(409, 'account_login_required'),
  ]) {
    test('a refresh withdrawing SmartDNS drops the state and queued change '
        '(${refusal.code})', () async {
      final h = await _loaded();
      addTearDown(h.close);
      final release = Completer<void>();
      h.api.onSmartDns = (_) async {
        await release.future;
        throw refusal;
      };
      final read = h.controller.refreshSmartDns();
      final save = h.controller.chooseSmartDnsNode('london-01');
      expect(h.controller.smartDnsChoice, 'london-01');
      release.complete();
      await Future.wait([read, save]);
      expect(h.controller.isSignedIn, isTrue);
      expect(h.controller.supportsSmartDns, isFalse);
      expect(h.controller.smartDns, isNull);
      expect(h.controller.smartDnsCurrentIp, isNull);
      expect(h.controller.smartDnsChoice, isNull);
      expect(h.controller.smartDnsFailure, isNull);
      expect(h.controller.smartDnsBusy, isFalse);
      await h.controller.refreshSmartDns();
      expect(_requests(h), <String>['GET', 'GET']);
    });

    test('SmartDNS withdrawn while saving clears the loaded state '
        '(${refusal.code})', () async {
      final h = await _loaded();
      addTearDown(h.close);
      h.api.onRemoveSmartDnsIp = (_) async => throw refusal;
      await h.controller.removeSmartDnsIp();
      expect(h.controller.isSignedIn, isTrue);
      expect(h.controller.supportsSmartDns, isFalse);
      expect(h.controller.smartDns, isNull);
      expect(h.controller.smartDnsChoice, isNull);
      expect(h.controller.smartDnsCurrentIp, isNull);
      expect(h.controller.smartDnsFailure, isNull);
      expect(h.controller.smartDnsLoadFailed, isFalse);
      await h.controller.authorizeSmartDnsIp();
      await h.controller.chooseSmartDnsNode('london-01');
      await h.controller.removeSmartDnsIp();
      expect(_requests(h), <String>['GET', 'DELETE']);
    });
  }

  test('a refused access ends the session like any account request', () async {
    final h = await _signedInAccount();
    addTearDown(h.close);
    h.api.onSmartDns = (String _) async => throw unauthorized;
    await h.controller.loadSmartDns();
    await pumpEventQueue();
    expect(h.controller.isSignedIn, isFalse, reason: observe(h));
    expect(h.controller.supportsSmartDns, isFalse);
    expect(h.controller.smartDns, isNull);
  });

  group('the chosen server', () {
    test('is saved and shown from the server answer', () async {
      final h = await _loaded();
      addTearDown(h.close);
      expect(h.controller.smartDnsChoice, SmartDnsStatus.defaultChoice);
      final answered = Completer<void>();
      h.api.onChooseSmartDnsNode = (String _, String node) async {
        await answered.future;
        return h.api.smartDnsStatus = h.api.smartDnsWith(choice: node);
      };

      final Future<void> save = h.controller.chooseSmartDnsNode(
        'philadelphia-01',
      );
      // Shown at once, and nothing else starts meanwhile.
      expect(h.controller.smartDnsChoice, 'philadelphia-01');
      expect(h.controller.smartDnsBusy, isTrue);
      await h.controller.chooseSmartDnsNode('london-01');
      await h.controller.removeSmartDnsIp();
      await h.controller.loadSmartDns();
      answered.complete();
      await save;
      h.api.onChooseSmartDnsNode = null;

      expect(h.api.smartDnsCalls, <(String, String)>[
        ('GET', 'token-b'),
        ('PUT philadelphia-01', 'token-b'),
      ]);
      expect(h.controller.smartDnsChoice, 'philadelphia-01');
      expect(h.controller.smartDns?.effectiveNode, smartDnsPhiladelphia);
      expect(h.controller.smartDnsBusy, isFalse);
      expect(h.controller.smartDnsFailure, isNull);

      // The same choice again asks nothing.
      await h.controller.chooseSmartDnsNode('philadelphia-01');
      await h.controller.chooseSmartDnsNode(SmartDnsStatus.defaultChoice);
      expect(_requests(h), <String>[
        'GET',
        'PUT philadelphia-01',
        'PUT default',
      ]);
      expect(h.controller.smartDnsChoice, SmartDnsStatus.defaultChoice);
    });

    test('refused as no longer offered, is put back and the servers are read '
        'again', () async {
      final h = await _loaded();
      addTearDown(h.close);
      h.api.onChooseSmartDnsNode = (String _, String _) async {
        // The server left the list meanwhile.
        h.api.smartDnsStatus = SmartDnsStatus(
          available: true,
          eligible: true,
          dnsServers: h.api.smartDnsStatus.dnsServers,
          ip: h.api.smartDnsStatus.ip,
          effectiveNode: smartDnsLondon,
          defaultNode: smartDnsLondon,
          nodes: const <SmartDnsNode>[smartDnsLondon],
        );
        throw _refusal(409, 'smartdns_node_unavailable');
      };
      await h.controller.chooseSmartDnsNode('philadelphia-01');
      expect(_requests(h), <String>['GET', 'PUT philadelphia-01', 'GET']);
      expect(h.controller.smartDnsChoice, SmartDnsStatus.defaultChoice);
      expect(h.controller.smartDns?.nodes, <SmartDnsNode>[smartDnsLondon]);
      expect(h.controller.smartDnsFailure, SmartDnsFailure.nodeUnavailable);
      expect(h.controller.smartDnsLoadFailed, isFalse);
      expect(h.controller.smartDnsBusy, isFalse);

      // The next change clears the message.
      h.api.onChooseSmartDnsNode = null;
      await h.controller.chooseSmartDnsNode('london-01');
      expect(h.controller.smartDnsFailure, isNull);
      expect(h.controller.smartDnsChoice, 'london-01');
    });

    test('refused while SmartDNS is turned off, shows it unavailable', () async {
      final h = await _loaded();
      addTearDown(h.close);
      h.api.onChooseSmartDnsNode = (String _, String _) async =>
          throw _refusal(409, 'smartdns_unavailable');
      await h.controller.chooseSmartDnsNode('philadelphia-01');
      expect(_requests(h), <String>['GET', 'PUT philadelphia-01']);
      expect(h.controller.smartDnsChoice, SmartDnsStatus.defaultChoice);
      expect(h.controller.smartDns?.available, isFalse);
      expect(h.controller.smartDns?.ip, '81.2.69.160');
      expect(h.controller.smartDnsFailure, SmartDnsFailure.save);
    });

    test('refused by the rate limit, says to wait', () async {
      final h = await _loaded();
      addTearDown(h.close);
      h.api.onChooseSmartDnsNode = (String _, String _) async =>
          throw _refusal(429, 'rate_limited');
      await h.controller.chooseSmartDnsNode('philadelphia-01');
      // Refused each of the three times.
      expect(_requests(h), <String>[
        'GET',
        ...List.filled(3, 'PUT philadelphia-01'),
      ]);
      expect(h.controller.smartDnsChoice, SmartDnsStatus.defaultChoice);
      expect(h.controller.smartDnsFailure, SmartDnsFailure.rateLimited);
      expect(h.controller.smartDns?.available, isTrue);
    });

    test('refused for another reason, is put back without reading', () async {
      final h = await _loaded();
      addTearDown(h.close);
      h.api.onChooseSmartDnsNode = (String _, String _) async =>
          throw _refusal(400, 'invalid_request');
      await h.controller.chooseSmartDnsNode('philadelphia-01');
      expect(_requests(h), <String>['GET', 'PUT philadelphia-01']);
      expect(h.controller.smartDnsChoice, SmartDnsStatus.defaultChoice);
      expect(h.controller.smartDnsFailure, SmartDnsFailure.save);
      expect(h.controller.smartDnsLoadFailed, isFalse);
    });
  });

  group('a change whose answer is lost', () {
    test('shows the new choice when the server applied it', () async {
      final h = await _loaded();
      addTearDown(h.close);
      h.api.onChooseSmartDnsNode = (String _, String node) async {
        h.api.smartDnsStatus = h.api.smartDnsWith(choice: node);
        throw _lost;
      };
      await h.controller.chooseSmartDnsNode('philadelphia-01');
      expect(_requests(h), <String>['GET', 'PUT philadelphia-01', 'GET']);
      expect(h.controller.smartDnsChoice, 'philadelphia-01');
      expect(h.controller.smartDnsFailure, isNull);
      expect(h.controller.smartDnsLoadFailed, isFalse);
      expect(h.controller.smartDnsBusy, isFalse);
    });

    test('puts back and says so when the server kept the choice', () async {
      final h = await _loaded();
      addTearDown(h.close);
      h.api.onChooseSmartDnsNode = (String _, String _) async => throw _lost;
      await h.controller.chooseSmartDnsNode('philadelphia-01');
      expect(_requests(h), <String>['GET', 'PUT philadelphia-01', 'GET']);
      expect(h.controller.smartDnsChoice, SmartDnsStatus.defaultChoice);
      expect(h.controller.smartDnsFailure, SmartDnsFailure.save);
    });

    test('shows no state while the server value cannot be read', () async {
      final h = await _loaded();
      addTearDown(h.close);
      h.api
        ..onRemoveSmartDnsIp = ((String _) async {
          h.api.smartDnsStatus = h.api.smartDnsWith(keepIp: false);
          throw _refusal(504, 'api_error');
        })
        ..onSmartDns = ((String _) async => throw _lost);
      await h.controller.removeSmartDnsIp();
      // The same change, asked again twice before the state is read.
      final requests = <String>['GET', ...List.filled(3, 'DELETE'), 'GET'];
      expect(_requests(h), requests);
      expect(h.controller.smartDns, isNull);
      expect(h.controller.smartDnsChoice, isNull);
      expect(h.controller.smartDnsLoadFailed, isTrue);
      expect(h.controller.smartDnsFailure, isNull);
      expect(h.controller.smartDnsNeedsLoad, isFalse);

      // Nothing changes on a state that is not known.
      await h.controller.chooseSmartDnsNode('philadelphia-01');
      expect(_requests(h), requests);

      h.api.onSmartDns = null;
      await h.controller.loadSmartDns();
      expect(h.controller.smartDns?.ip, isNull);
      expect(h.controller.smartDnsLoadFailed, isFalse);
    });
  });

  group('the authorized address', () {
    test('is withdrawn and the chosen server kept', () async {
      final h = await _loaded();
      addTearDown(h.close);
      await h.controller.chooseSmartDnsNode('philadelphia-01');
      final Future<void> removal = h.controller.removeSmartDnsIp();
      expect(h.controller.smartDnsBusy, isTrue);
      await removal;
      expect(h.api.smartDnsCalls.last, ('DELETE', 'token-b'));
      expect(h.controller.smartDns?.ip, isNull);
      expect(h.controller.smartDnsChoice, 'philadelphia-01');
      expect(h.controller.smartDnsFailure, isNull);
      expect(h.controller.smartDnsBusy, isFalse);

      // Nothing is left to withdraw.
      await h.controller.removeSmartDnsIp();
      expect(_requests(h), <String>['GET', 'PUT philadelphia-01', 'DELETE']);
    });

    test('kept by a refusal, stays shown with the reason', () async {
      final h = await _loaded();
      addTearDown(h.close);
      h.api.onRemoveSmartDnsIp = (String _) async =>
          throw _refusal(429, 'rate_limited');
      await h.controller.removeSmartDnsIp();
      expect(h.controller.smartDns?.ip, '81.2.69.160');
      expect(h.controller.smartDnsFailure, SmartDnsFailure.rateLimited);
    });
  });

  group('the address of the home', () {
    test('is authorized as shown, once read again', () async {
      final h = await _loaded(authorized: null);
      addTearDown(h.close);
      expect(h.controller.smartDns?.ip, isNull);
      expect(h.controller.smartDnsCurrentIp, '81.2.69.160');

      final Future<void> authorization = h.controller.authorizeSmartDnsIp();
      expect(h.controller.smartDnsBusy, isTrue);
      await authorization;

      expect(h.api.smartDnsCalls, <(String, String)>[
        ('GET', 'token-b'),
        ('GET', 'token-b'),
        ('PUT ip', 'token-b'),
      ]);
      expect(h.controller.smartDns?.ip, '81.2.69.160');
      expect(h.controller.smartDns?.currentIpMatches, isTrue);
      expect(h.controller.smartDns?.changesLeft, 2);
      expect(h.controller.smartDnsFailure, isNull);
      expect(h.controller.smartDnsBusy, isFalse);

      // The authorized address is not authorized again.
      await h.controller.authorizeSmartDnsIp();
      expect(_requests(h), <String>['GET', 'GET', 'PUT ip']);
    });

    test('replaces the address of another network', () async {
      final h = await _loaded(authorized: '81.2.69.161');
      addTearDown(h.close);
      expect(h.controller.smartDns?.currentIpMatches, isFalse);
      await h.controller.authorizeSmartDnsIp();
      expect(_requests(h), <String>['GET', 'GET', 'PUT ip']);
      expect(h.controller.smartDns?.ip, '81.2.69.160');
      expect(h.controller.smartDnsFailure, isNull);
    });

    test('changed since it was shown, is not authorized', () async {
      final h = await _loaded(authorized: null);
      addTearDown(h.close);
      // The device left the Wi-Fi of the home meanwhile.
      h.api.smartDnsCallerIp = '81.2.69.170';
      await h.controller.authorizeSmartDnsIp();
      expect(_requests(h), <String>['GET', 'GET']);
      expect(h.controller.smartDns?.ip, isNull);
      expect(h.controller.smartDnsCurrentIp, '81.2.69.170');
      expect(h.controller.smartDnsFailure, SmartDnsFailure.save);
      expect(h.controller.smartDnsBusy, isFalse);

      // The address now shown can be authorized.
      await h.controller.authorizeSmartDnsIp();
      expect(_requests(h), <String>['GET', 'GET', 'GET', 'PUT ip']);
      expect(h.controller.smartDns?.ip, '81.2.69.170');
      expect(h.controller.smartDnsFailure, isNull);
    });

    test('replaced by the one of a network joined in the meantime, says which '
        'one to check', () async {
      final h = await _loaded(authorized: null);
      addTearDown(h.close);
      // Between the check and the authorization, the phone left the Wi-Fi.
      h.api.onAuthorizeSmartDnsIp = (String _) async {
        h.api.smartDnsCallerIp = '81.2.69.170';
        return h.api.smartDnsStatus = h.api.smartDnsWith(ip: '81.2.69.170');
      };
      await h.controller.authorizeSmartDnsIp();
      expect(h.controller.smartDns?.ip, '81.2.69.170');
      expect(h.controller.smartDnsFailure, SmartDnsFailure.networkChanged);

      // The answer lost, what the server holds says the same.
      final other = await _loaded(authorized: null);
      addTearDown(other.close);
      other.api.onAuthorizeSmartDnsIp = (String _) async {
        other.api.smartDnsCallerIp = '81.2.69.170';
        other.api.smartDnsStatus = other.api.smartDnsWith(ip: '81.2.69.170');
        throw _lost;
      };
      await other.controller.authorizeSmartDnsIp();
      expect(other.controller.smartDns?.ip, '81.2.69.170');
      expect(other.controller.smartDnsFailure, SmartDnsFailure.networkChanged);
    });

    test('left for the authorized one, does not announce a failure', () async {
      final h = await _loaded(authorized: '81.2.69.160');
      addTearDown(h.close);
      h.api.smartDnsCallerIp = '81.2.69.170';
      await h.controller.loadSmartDns();
      expect(h.controller.smartDnsCurrentIp, '81.2.69.170');
      // Back on the Wi-Fi of the home, whose address is the authorized one.
      h.api.smartDnsCallerIp = '81.2.69.160';
      await h.controller.authorizeSmartDnsIp();
      expect(_requests(h), <String>['GET', 'GET', 'GET']);
      expect(h.controller.smartDns?.currentIpMatches, isTrue);
      expect(h.controller.smartDnsFailure, SmartDnsFailure.networkChanged);
    });

    test('unknown to the service, offers nothing to authorize', () async {
      final h = await _signedInAccount();
      addTearDown(h.close);
      h.api.smartDnsCallerIp = null;
      await h.controller.loadSmartDns();
      expect(h.controller.smartDnsCurrentIp, isNull);
      await h.controller.authorizeSmartDnsIp();
      expect(_requests(h), <String>['GET']);
    });

    test('is never read or authorized through the VPN', () async {
      final h = await _loaded(authorized: null);
      addTearDown(h.close);
      h.tunnel.emit(connectedAt(frankfurt));
      await pumpEventQueue();
      expect(h.controller.smartDnsThroughVpn, isTrue);
      expect(h.controller.smartDnsCurrentIp, isNull);
      await h.controller.authorizeSmartDnsIp();
      expect(_requests(h), <String>['GET']);

      // Read through the tunnel, the address is a server's: it is not shown,
      // and the state is read again once the tunnel has stopped.
      h.api.smartDnsCallerIp = '51.15.0.10';
      await h.controller.refreshSmartDns();
      expect(h.controller.smartDns?.currentIp, '51.15.0.10');
      expect(h.controller.smartDnsCurrentIp, isNull);
      expect(h.controller.smartDnsNeedsLoad, isFalse);

      h.tunnel.emit(_idle);
      await pumpEventQueue();
      expect(h.controller.smartDnsThroughVpn, isFalse);
      expect(h.controller.smartDnsCurrentIp, isNull);
      expect(h.controller.smartDnsNeedsLoad, isTrue);
      h.api.smartDnsCallerIp = '81.2.69.160';
      await h.controller.loadSmartDns();
      expect(h.controller.smartDnsNeedsLoad, isFalse);
      expect(h.controller.smartDnsCurrentIp, '81.2.69.160');
    });

    test('is not taken from a tunnel an error may have left up', () async {
      final h = await _loaded(authorized: null);
      addTearDown(h.close);
      // An engine that did not confirm its stop: native code still names the
      // location of the tunnel.
      h.tunnel.emit(
        VpnRuntimeState.fromWire(<Object?, Object?>{
          'status': 'error',
          'protocol': 'wireguard',
          'message_code': 'wireguard_stop_timeout',
          'location_id': frankfurt.id,
          'location_name': frankfurt.displayName,
        }),
      );
      await pumpEventQueue();
      expect(h.controller.tunnelState.phase, VpnRuntimePhase.error);
      expect(h.controller.tunnelState.noTunnelLeft, isFalse);
      h.api.smartDnsCallerIp = '51.15.0.10';
      await h.controller.refreshSmartDns();
      expect(h.controller.smartDnsThroughVpn, isTrue);
      expect(h.controller.smartDnsCurrentIp, isNull);
      await h.controller.authorizeSmartDnsIp();
      expect(_requests(h), <String>['GET', 'GET']);

      // An error that left no tunnel hides nothing.
      h.tunnel.emit(
        VpnRuntimeState.fromWire(const <Object?, Object?>{
          'status': 'error',
          'protocol': 'wireguard',
          'message_code': 'wireguard_handshake_timeout',
        }),
      );
      await pumpEventQueue();
      expect(h.controller.tunnelState.noTunnelLeft, isTrue);
      expect(h.controller.smartDnsThroughVpn, isFalse);
      expect(h.controller.smartDnsNeedsLoad, isTrue);
      h.api.smartDnsCallerIp = '81.2.69.160';
      await h.controller.loadSmartDns();
      expect(h.controller.smartDnsCurrentIp, '81.2.69.160');
    });

    test('refused by the service, says why and authorizes nothing', () async {
      for (final (String code, SmartDnsFailure failure)
          in <(String, SmartDnsFailure)>[
            ('smartdns_ip_is_vpn', SmartDnsFailure.vpn),
            ('smartdns_ipv4_required', SmartDnsFailure.ipv4Required),
            ('smartdns_ip_not_public', SmartDnsFailure.notPublic),
            ('smartdns_ip_taken', SmartDnsFailure.taken),
            (
              'smartdns_ip_unverified',
              SmartDnsFailure.temporarilyUnavailable,
            ),
            ('confirmation_required', SmartDnsFailure.save),
          ]) {
        final h = await _loaded(authorized: null);
        addTearDown(h.close);
        h.api.onAuthorizeSmartDnsIp = (String _) async =>
            throw _refusal(code == 'confirmation_required' ? 400 : 409, code);
        await h.controller.authorizeSmartDnsIp();
        expect(_requests(h), <String>['GET', 'GET', 'PUT ip'], reason: code);
        expect(h.controller.smartDns?.ip, isNull, reason: code);
        expect(h.controller.smartDnsFailure, failure, reason: code);
        expect(h.controller.smartDnsBusy, isFalse, reason: code);
        expect(h.controller.isSignedIn, isTrue, reason: code);
      }
    });

    test('refused without a subscription, shows the account as such', () async {
      final h = await _loaded(authorized: null);
      addTearDown(h.close);
      h.api.onAuthorizeSmartDnsIp = (String _) async =>
          throw _refusal(403, 'subscription_required');
      await h.controller.authorizeSmartDnsIp();
      expect(h.controller.smartDns?.eligible, isFalse);
      expect(h.controller.smartDns?.ip, isNull);
      expect(h.controller.smartDnsFailure, isNull);
    });

    test('refused after three changes, shows when the next one is', () async {
      final h = await _loaded(authorized: null);
      addTearDown(h.close);
      h.api.onAuthorizeSmartDnsIp = (String _) async => throw const ApiException(
        statusCode: 429,
        errorCode: 'smartdns_ip_change_limited',
        retryAfterSeconds: 3600,
      );
      final DateTime before = DateTime.now().toUtc();
      await h.controller.authorizeSmartDnsIp();
      expect(h.controller.smartDnsFailure, SmartDnsFailure.changeLimited);
      expect(h.controller.smartDns?.changesLeft, 0);
      final DateTime next = h.controller.smartDns!.nextChangeAt!;
      expect(next.isBefore(before.add(const Duration(minutes: 59))), isFalse);
      expect(next.isAfter(before.add(const Duration(minutes: 61))), isFalse);
    });

    test('whose authorization answer is lost, shows what the server '
        'holds', () async {
      final h = await _loaded(authorized: null);
      addTearDown(h.close);
      h.api.onAuthorizeSmartDnsIp = (String _) async {
        h.api.smartDnsStatus = h.api.smartDnsWith(ip: '81.2.69.160');
        throw _lost;
      };
      await h.controller.authorizeSmartDnsIp();
      expect(_requests(h), <String>['GET', 'GET', 'PUT ip', 'GET']);
      expect(h.controller.smartDns?.ip, '81.2.69.160');
      expect(h.controller.smartDnsFailure, isNull);

      // Kept by the server, the previous state is put back and says so.
      final other = await _loaded(authorized: null);
      addTearDown(other.close);
      other.api.onAuthorizeSmartDnsIp = (String _) async => throw _lost;
      await other.controller.authorizeSmartDnsIp();
      expect(other.controller.smartDns?.ip, isNull);
      expect(other.controller.smartDnsFailure, SmartDnsFailure.save);
    });
  });

  test('a return to the screen reads the state again', () async {
    final h = await _signedInAccount();
    addTearDown(h.close);
    // Nothing is read before the screen asked once.
    await h.controller.refreshSmartDns();
    expect(h.api.smartDnsCalls, isEmpty);
    await h.controller.loadSmartDns();
    expect(h.controller.smartDns?.ip, '81.2.69.160');
    expect(h.controller.smartDnsNeedsLoad, isFalse);

    // The address was replaced in the customer area meanwhile.
    h.api.smartDnsStatus = SmartDnsStatus(
      available: false,
      eligible: true,
      dnsServers: const <String>['51.15.0.10'],
      ip: '81.2.69.161',
    );
    await h.controller.refreshSmartDns();
    expect(_requests(h), <String>['GET', 'GET']);
    expect(h.controller.smartDns?.ip, '81.2.69.161');
    expect(h.controller.smartDns?.available, isFalse);

    // A failed read keeps the last answer and says so.
    h.api.onSmartDns = (String _) async => throw _lost;
    await h.controller.refreshSmartDns();
    expect(h.controller.smartDns?.ip, '81.2.69.161');
    expect(h.controller.smartDnsLoadFailed, isTrue);

    h.api.onSmartDns = null;
    await h.controller.loadSmartDns();
    expect(h.controller.smartDnsLoadFailed, isFalse);
  });

  group('a refusal', () {
    Future<SessionHarness> refused() async {
      final h = await _loaded(authorized: null);
      h.api.onAuthorizeSmartDnsIp = (String _) async =>
          throw _refusal(409, 'smartdns_ip_not_public');
      await h.controller.authorizeSmartDnsIp();
      expect(h.controller.smartDnsFailure, SmartDnsFailure.notPublic);
      return h;
    }

    test('ends with a read that succeeds on a return', () async {
      final h = await refused();
      addTearDown(h.close);
      h.api.smartDnsCallerIp = '81.2.69.170';
      await h.controller.refreshSmartDns();
      expect(h.controller.smartDnsCurrentIp, '81.2.69.170');
      expect(h.controller.smartDnsFailure, isNull);
    });

    test('stays while the state cannot be read again', () async {
      final h = await refused();
      addTearDown(h.close);
      h.api.onSmartDns = (String _) async => throw _lost;
      await h.controller.refreshSmartDns();
      expect(h.controller.smartDnsLoadFailed, isTrue);
      expect(h.controller.smartDnsFailure, SmartDnsFailure.notPublic);
    });
  });

  group('a change asked while the state is read', () {
    test('follows the read: the address is withdrawn', () async {
      final h = await _loaded();
      addTearDown(h.close);
      final Completer<void> release = _holdReads(h);
      final Future<void> read = h.controller.refreshSmartDns();
      final Future<void> removal = h.controller.removeSmartDnsIp();
      await pumpEventQueue();
      expect(_requests(h), <String>['GET', 'GET']);
      expect(h.controller.smartDnsBusy, isTrue);
      release.complete();
      await Future.wait(<Future<void>>[read, removal]);
      expect(_requests(h), <String>['GET', 'GET', 'DELETE']);
      expect(h.controller.smartDns?.ip, isNull);
      expect(h.controller.smartDnsFailure, isNull);
      expect(h.controller.smartDnsBusy, isFalse);
    });

    test('follows a read that fails, too', () async {
      final h = await _loaded();
      addTearDown(h.close);
      final release = Completer<void>();
      h.api.onSmartDns = (String _) async {
        await release.future;
        throw _lost;
      };
      final Future<void> read = h.controller.refreshSmartDns();
      final Future<void> removal = h.controller.removeSmartDnsIp();
      release.complete();
      await Future.wait(<Future<void>>[read, removal]);
      expect(_requests(h), <String>['GET', 'GET', 'DELETE']);
      expect(h.controller.smartDns?.ip, isNull);
      expect(h.controller.smartDnsLoadFailed, isFalse);
    });

    test('shows the chosen server at once', () async {
      final h = await _loaded();
      addTearDown(h.close);
      final Completer<void> release = _holdReads(h);
      final Future<void> read = h.controller.refreshSmartDns();
      final Future<void> save = h.controller.chooseSmartDnsNode('london-01');
      expect(h.controller.smartDnsChoice, 'london-01');
      release.complete();
      await Future.wait(<Future<void>>[read, save]);
      expect(_requests(h), <String>['GET', 'GET', 'PUT london-01']);
      expect(h.controller.smartDnsChoice, 'london-01');
    });

    test('asks nothing when the read shows it done', () async {
      final h = await _loaded();
      addTearDown(h.close);
      // Withdrawn meanwhile in the customer area.
      final Completer<void> release = _holdReads(h);
      h.api.smartDnsStatus = h.api.smartDnsWith(keepIp: false);
      final Future<void> read = h.controller.refreshSmartDns();
      final Future<void> removal = h.controller.removeSmartDnsIp();
      release.complete();
      await Future.wait(<Future<void>>[read, removal]);
      expect(_requests(h), <String>['GET', 'GET']);
      expect(h.controller.smartDns?.ip, isNull);
      expect(h.controller.smartDnsFailure, isNull);
      expect(h.controller.smartDnsBusy, isFalse);
    });

    test('is dropped with its session', () async {
      final h = await _loaded();
      addTearDown(h.close);
      final Completer<void> release = _holdReads(h);
      final Future<void> read = h.controller.refreshSmartDns();
      final Future<void> removal = h.controller.removeSmartDnsIp();
      await h.controller.signOut();
      await pumpEventQueue();
      // The next session, perhaps of another account, is open by then.
      expect(
        await h.controller.signIn(
          email: 'b@example.test',
          password: 'fixture-password',
        ),
        isTrue,
        reason: observe(h),
      );
      release.complete();
      await Future.wait(<Future<void>>[read, removal]);
      expect(_requests(h), <String>['GET', 'GET']);
    });
  });

  test('a return during a read reads once more after it', () async {
    final h = await _loaded();
    addTearDown(h.close);
    // Asked on the network the phone is about to leave.
    final release = Completer<void>();
    h.api.onSmartDns = (String _) async {
      final SmartDnsStatus seen = h.api.smartDnsWith();
      await release.future;
      return seen;
    };
    final Future<void> read = h.controller.refreshSmartDns();
    h.api.smartDnsCallerIp = '81.2.69.170';
    final Future<void> again = h.controller.refreshSmartDns();
    final Future<void> thrice = h.controller.refreshSmartDns();
    release.complete();
    await Future.wait(<Future<void>>[read, again, thrice]);
    expect(_requests(h), <String>['GET', 'GET', 'GET']);
    expect(h.controller.smartDns?.currentIp, '81.2.69.170');
  });

  group('a read that no IPv4 connection carried', () {
    const noRoute = ApiNetworkException(stage: 'connect', family: 'ipv4');
    const noAddress = ApiNetworkException(stage: 'dns');

    for (final failure in [noRoute, noAddress]) {
      test('says so when the API answers otherwise (${failure.stage})',
          () async {
        final h = await _signedInAccount();
        addTearDown(h.close);
        h.api.onSmartDns = (String _) async => throw failure;
        await h.controller.loadSmartDns();
        expect(h.controller.smartDnsLoadFailed, isTrue);
        expect(h.controller.smartDnsWithoutIpv4, isTrue);
        expect(h.controller.smartDnsBusy, isFalse);

        h.api.onSmartDns = null;
        await h.controller.loadSmartDns();
        expect(h.controller.smartDnsLoadFailed, isFalse);
        expect(h.controller.smartDnsWithoutIpv4, isFalse);
      });
    }

    test('is read once more first: a passing failure is no reason', () async {
      final h = await _signedInAccount();
      addTearDown(h.close);
      h.api.onSmartDns = (String _) async {
        h.api.onSmartDns = null;
        throw noRoute;
      };
      await h.controller.loadSmartDns();
      expect(_requests(h), <String>['GET', 'GET']);
      expect(h.controller.smartDns, isNotNull);
      expect(h.controller.smartDnsLoadFailed, isFalse);
      expect(h.controller.smartDnsWithoutIpv4, isFalse);
    });

    test('is a plain failure while nothing else reaches the API', () async {
      final h = await _signedInAccount();
      addTearDown(h.close);
      h.api
        ..locationsFailure = noAddress
        ..onSmartDns = ((String _) async => throw noRoute);
      await h.controller.loadSmartDns();
      expect(_requests(h), <String>['GET']);
      expect(h.controller.smartDnsLoadFailed, isTrue);
      expect(h.controller.smartDnsWithoutIpv4, isFalse);
    });

    test('is not blamed on this network through the VPN', () async {
      final h = await _signedInAccount();
      addTearDown(h.close);
      h.tunnel.emit(connectedAt(frankfurt));
      await pumpEventQueue();
      expect(h.controller.smartDnsThroughVpn, isTrue);
      h.api.onSmartDns = (String _) async => throw noRoute;
      await h.controller.loadSmartDns();
      expect(_requests(h), <String>['GET']);
      expect(h.controller.smartDnsLoadFailed, isTrue);
      expect(h.controller.smartDnsWithoutIpv4, isFalse);
    });

    test('is not guessed from another failure', () async {
      final h = await _signedInAccount();
      addTearDown(h.close);
      for (final failure in <ApiFailure>[
        _lost,
        const ApiNetworkException(code: 'network_timeout'),
        const ApiNetworkException(stage: 'tls', family: 'ipv4'),
        _refusal(503, 'server_error'),
      ]) {
        h.api.smartDnsCalls.clear();
        final int catalogue = h.api.locationCalls;
        h.api.onSmartDns = (String _) async => throw failure;
        await h.controller.loadSmartDns();
        // A refusal of a moment is asked again twice first.
        final asked = failure is ApiException ? 3 : 1;
        expect(_requests(h), List.filled(asked, 'GET'));
        expect(h.api.locationCalls, catalogue);
        expect(h.controller.smartDnsLoadFailed, isTrue);
        expect(h.controller.smartDnsWithoutIpv4, isFalse);
      }
    });

    test('says nothing for an account signed out meanwhile', () async {
      final h = await _signedInAccount();
      addTearDown(h.close);
      final catalogue = Completer<void>();
      h.api
        ..onLocations = (() => catalogue.future)
        ..onSmartDns = ((String _) async => throw noRoute);
      final Future<void> loading = h.controller.loadSmartDns();
      await pumpEventQueue();
      await h.controller.signOut();
      catalogue.complete();
      await loading;
      expect(_requests(h), <String>['GET']);
      expect(h.controller.smartDnsWithoutIpv4, isFalse);
    });
  });

  test('another account session reads its own state', () async {
    final h = await _loaded();
    addTearDown(h.close);
    await h.controller.signOut();
    await pumpEventQueue();
    expect(h.controller.isSignedIn, isFalse, reason: observe(h));
    expect(h.controller.smartDns, isNull);
    expect(h.controller.supportsSmartDns, isFalse);
  });
}
