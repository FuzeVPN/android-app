import 'dart:convert';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/core/amneziawg.dart';
import 'package:fuzevpn_android/core/connection_timing.dart';
import 'package:fuzevpn_android/core/models.dart';
import 'package:fuzevpn_android/native_vpn_bridge.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  const channel = MethodChannel('fuzevpn.amneziawg.contract.test');
  final messenger =
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
  final calls = <MethodCall>[];
  final responses = <String, Object?>{};
  final AmneziaNativeGateway bridge = NativeVpnBridge(channel: channel);
  final clientKey = base64Encode(List<int>.filled(32, 250));
  final replacementKey = base64Encode(List<int>.filled(32, 8));
  final serverKey = base64Encode(List<int>.filled(32, 3));
  final headerKey = base64Encode(List<int>.filled(32, 5));
  const location = Location(
    id: 'test-01',
    city: 'Paris',
    countryCode: 'FR',
    displayName: 'Paris 01',
    supportedProtocols: {VpnProtocol.amneziaWg},
    supportsAmneziaIpv6: true,
  );
  const pending = <String, dynamic>{
    'schema_version': 1,
    'protocol': 'amneziawg',
    'protocol_version': '3.1',
    'device_id': 'device-a',
    'location_id': 'test-01',
    'state': 'activating',
  };
  final ready = <String, dynamic>{
    ...pending,
    'state': 'ready',
    'endpoint': '192.0.2.10:51821',
    'server_public_key': serverKey,
    'ip_families': ['ipv4', 'ipv6'],
    'addresses': ['10.240.0.2/32', 'fd0d:295d:995b:1234::2/128'],
    'allowed_ips': ['0.0.0.0/0', '::/0'],
    'dns': ['10.240.0.1'],
    'mtu': 1280,
    'persistent_keepalive_seconds': 25,
    'parameters': {
      for (var i = 1; i <= 4; i++) 'S$i': 16,
      for (var i = 1; i <= 4; i++) 'H$i': '$i',
      'HeaderProtectionKey': headerKey,
      'RandomTrailers': true,
      'DisableCookies': false,
    },
  };

  setUp(() {
    calls.clear();
    responses.clear();
    messenger.setMockMethodCallHandler(channel, (call) async {
      calls.add(call);
      return responses[call.method];
    });
  });
  tearDown(() => messenger.setMockMethodCallHandler(channel, null));

  test(
    'a separate native key and the full direct dual-stack profile',
    () async {
      responses['getOrCreateAmneziaPublicKey'] = clientKey;
      expect(
        await bridge.getOrCreateAmneziaPublicKey(accountId: 'user-a'),
        clientKey,
      );
      expect(calls.single.method, 'getOrCreateAmneziaPublicKey');
      expect(calls.single.arguments, {'account_id': 'user-a'});
      await bridge.connectAmneziaWg(
        accountId: 'user-a',
        profile: AmneziaProfile.fromJson(ready),
        location: location,
      );
      expect(calls, hasLength(2));
      expect(calls.last.method, 'connectAmneziaWg');
      expect(calls.last.arguments, {
        ...ready,
        'account_id': 'user-a',
        'location_name': 'Paris 01',
      });
    },
  );

  test('revoked WireGuard renewal identifies the old device and key', () async {
    responses['renewRevokedWireGuardKey'] = replacementKey;
    final result = await bridge.renewRevokedWireGuardKey(
      accountId: 'user-a',
      deviceId: 'device-a',
      publicKey: clientKey,
    );
    expect(result, replacementKey);
    expect(calls.single.method, 'renewRevokedWireGuardKey');
    expect(calls.single.arguments, {
      'account_id': 'user-a',
      'device_id': 'device-a',
      'public_key': clientKey,
    });
  });

  test('WireGuard renewal rejects malformed and unchanged keys', () async {
    Future<String> renew(String key) => bridge.renewRevokedWireGuardKey(
      accountId: 'user-a',
      deviceId: 'device-a',
      publicKey: key,
    );

    final failure = throwsA(
      isA<NativeVpnException>().having(
        (e) => e.code,
        'code',
        'key_generation_failed',
      ),
    );
    final zeroKey = base64Encode(List<int>.filled(32, 0));
    for (final invalid in ['', zeroKey, clientKey.substring(1)]) {
      await expectLater(renew(invalid), failure);
    }
    expect(calls, isEmpty);
    for (final invalid in [null, 1, '', zeroKey, clientKey]) {
      responses['renewRevokedWireGuardKey'] = invalid;
      await expectLater(renew(clientKey), failure);
    }
    expect(calls, hasLength(5));
  });

  test('malformed public keys never reach registration', () async {
    for (final value in <Object?>[
      null,
      1,
      '',
      clientKey.replaceAll('=', ''),
      base64UrlEncode(List<int>.filled(32, 250)),
      base64Encode(List<int>.filled(32, 0)),
      base64Encode(List<int>.filled(31, 4)),
      base64Encode(List<int>.filled(33, 4)),
      '!' * 44,
    ]) {
      responses['getOrCreateAmneziaPublicKey'] = value;
      await expectLater(
        bridge.getOrCreateAmneziaPublicKey(accountId: 'user-a'),
        throwsA(
          isA<NativeVpnException>().having(
            (e) => e.code,
            'code',
            'key_generation_failed',
          ),
        ),
      );
    }
  });

  test('only a ready profile for the selected capable node is sent', () async {
    const unsupported = Location(
      id: 'test-01',
      city: 'Paris',
      countryCode: 'FR',
      displayName: 'Paris 01',
      supportedProtocols: {VpnProtocol.wireGuard},
    );
    for (final (profile, node) in [
      (AmneziaProfile.fromJson(pending), location),
      (AmneziaProfile.fromJson({...ready, 'location_id': 'test-02'}), location),
      (AmneziaProfile.fromJson(ready), unsupported),
    ]) {
      await expectLater(
        bridge.connectAmneziaWg(
          accountId: 'user-a',
          profile: profile,
          location: node,
        ),
        throwsA(isA<NativeVpnException>()),
      );
    }
    expect(calls, isEmpty);
  });

  test(
    'revocation targets just this identity, even before enrolment',
    () async {
      for (final id in <String?>['device-a', null]) {
        await bridge.clearAmneziaIdentity(accountId: 'user-a', deviceId: id);
        expect(calls.last.method, 'clearAmneziaIdentity');
        expect(calls.last.arguments, {'account_id': 'user-a', 'device_id': id});
      }
      expect(calls, hasLength(2));
    },
  );

  test('timings contain fixed RPC names and no profile data', () async {
    responses['getOrCreateAmneziaPublicKey'] = clientKey;
    responses['renewRevokedWireGuardKey'] = replacementKey;
    final lines = <String>[];
    await ConnectionTiming.run('connection', () async {
      await bridge.renewRevokedWireGuardKey(
        accountId: 'user-a',
        deviceId: 'device-a',
        publicKey: clientKey,
      );
      await bridge.getOrCreateAmneziaPublicKey(accountId: 'user-a');
      await bridge.connectAmneziaWg(
        accountId: 'user-a',
        profile: AmneziaProfile.fromJson(ready),
        location: location,
      );
      await bridge.clearAmneziaIdentity(
        accountId: 'user-a',
        deviceId: 'device-a',
      );
    }, sink: lines.add);
    final output = lines.join('\n');
    for (final method in [
      'renewRevokedWireGuardKey',
      'getOrCreateAmneziaPublicKey',
      'connectAmneziaWg',
      'clearAmneziaIdentity',
    ]) {
      expect(output, contains('rpc.$method'));
    }
    for (final sensitive in [
      'user-a',
      'device-a',
      'test-01',
      '192.0.2.10',
      'HeaderProtectionKey',
      clientKey,
      replacementKey,
      serverKey,
      headerKey,
    ]) {
      expect(output, isNot(contains(sensitive)));
    }
  });
}
