// The owned socket factory refuses a certificate the platform does not trust,
// for both clients of the transport. These cases have their own test isolate:
// the other files trust the synthetic certificate in
// SecurityContext.defaultContext, and that trust cannot be withdrawn.
import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/core/api_client.dart';

import '../fixtures/api_transport/synthetic_tls_fixture.dart';

void main() {
  for (final ipv4Only in [false, true]) {
    test('an untrusted certificate ends the opening in TLS, before any request '
        '(${ipv4Only ? 'IPv4 only' : 'any address'})', () async {
      final server = await HttpServer.bindSecure(
        InternetAddress.loopbackIPv4,
        0,
        SecurityContext()
          ..useCertificateChainBytes(utf8.encode(syntheticCertificatePem))
          ..usePrivateKeyBytes(utf8.encode(syntheticPrivateKeyPem)),
      );
      var requests = 0;
      server.listen((request) async {
        requests++;
        await request.response.close();
      });
      final transport = IoApiHttpTransport();
      try {
        for (final host in ['127.0.0.1', 'localhost']) {
          await expectLater(
            transport.send(
              ApiHttpRequest(
                method: 'GET',
                uri: Uri.parse('https://$host:${server.port}/'),
                headers: const {'authorization': 'Bearer synthetic-only'},
                ipv4Only: ipv4Only,
              ),
            ),
            throwsA(
              isA<ApiNetworkException>().having((e) => e.stage, 'stage', 'tls'),
            ),
          );
        }
        expect(requests, 0);
      } finally {
        transport.close();
        await server.close(force: true);
      }
    });
  }
}
