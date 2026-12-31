// The owned HTTPS transport on its direct route, against a real TLS server:
// the name it announces and verifies, and which connections an expired
// opening, a lost race or close() end.
import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/core/api_client.dart';
import 'package:fuzevpn_android/core/hedged_http_open.dart';

import '../fixtures/api_transport/synthetic_tls_fixture.dart';

/// A TLS server behind a gate that counts the TCP connections it gets. The
/// first [stalled] ones never reach the server: their handshake hangs.
class _Gate {
  _Gate(this._server, this._gate, this.stalled) {
    _server.listen((request) async {
      requests++;
      if (request.uri.path == '/held') return;
      request.response.write('ok');
      await request.response.close();
    });
    _gate.listen((client) async {
      final int id = opened++;
      final bool stall = id < stalled;
      _sockets.add(client);
      client.done.ignore();
      final Socket? upstream = stall
          ? null
          : await Socket.connect(_gate.address, _server.port);
      if (upstream != null) {
        _sockets.add(upstream);
        upstream.done.ignore();
        upstream.listen(
          client.add,
          onDone: client.destroy,
          onError: (Object _) {},
        );
      }
      client.listen(
        (data) {
          received.addAll(data);
          upstream?.add(data);
        },
        onDone: () {
          closed.add(id);
          upstream?.destroy();
        },
        onError: (Object _) {},
      );
    });
  }

  final HttpServer _server;
  final ServerSocket _gate;
  final int stalled;
  final _sockets = <Socket>[];
  final received = <int>[];
  int opened = 0;
  final closed = <int>{};
  int requests = 0;

  static Future<_Gate> bind({
    String address = '127.0.0.1',
    int stalled = 0,
  }) async => _Gate(
    await HttpServer.bindSecure(
      address,
      0,
      SecurityContext()
        ..useCertificateChainBytes(utf8.encode(syntheticCertificatePem))
        ..usePrivateKeyBytes(utf8.encode(syntheticPrivateKeyPem)),
    ),
    await ServerSocket.bind(address, 0),
    stalled,
  );

  ApiHttpRequest request({
    String host = '127.0.0.1',
    String path = '/',
    bool ipv4Only = false,
  }) => ApiHttpRequest(
    method: 'GET',
    uri: Uri.parse('https://$host:${_gate.port}$path'),
    headers: const {},
    ipv4Only: ipv4Only,
  );

  Future<void> close() async {
    for (final Socket socket in _sockets) {
      socket.destroy();
    }
    await _gate.close();
    await _server.close(force: true);
  }
}

Future<void> _until(bool Function() reached) async {
  final watch = Stopwatch()..start();
  do {
    await Future<void>.delayed(const Duration(milliseconds: 5));
  } while (!reached() && watch.elapsed < const Duration(seconds: 5));
  expect(reached(), isTrue);
}

void main() {
  setUpAll(() {
    SecurityContext.defaultContext.setTrustedCertificatesBytes(
      utf8.encode(syntheticCertificatePem),
    );
  });

  for (final ipv4Only in [false, true]) {
    test('the handshake announces the API host by its name '
        '(${ipv4Only ? 'IPv4 only' : 'any address'})', () async {
      final gate = await _Gate.bind();
      final transport = IoApiHttpTransport();
      try {
        final response = await transport.send(
          gate.request(host: 'localhost', ipv4Only: ipv4Only),
        );
        expect(response.body, 'ok');
        // The server_name extension of the ClientHello: its type, the three
        // lengths around the host_name type, then the name.
        expect(
          latin1.decode(gate.received),
          contains('\x00\x00\x00\x0e\x00\x0c\x00\x00\x09localhost'),
        );
      } finally {
        transport.close();
        await gate.close();
      }
    });
  }

  // audit_api_corrections_test.dart proves it for the other client.
  test(
    'an IPv4-only request refuses the certificate of another host',
    () async {
      final gate = await _Gate.bind(address: '127.0.0.2');
      final transport = IoApiHttpTransport();
      try {
        await expectLater(
          transport.send(gate.request(host: '127.0.0.2', ipv4Only: true)),
          throwsA(
            isA<ApiNetworkException>().having((e) => e.stage, 'stage', 'tls'),
          ),
        );
        expect(gate.requests, 0);
      } finally {
        transport.close();
        await gate.close();
      }
    },
  );

  test('the connection that won the race survives the cancellation of the '
      'other and is reused', () async {
    final gate = await _Gate.bind(stalled: 1);
    final transport = IoApiHttpTransport(
      opener: const HedgedHttpOpen(hedgeDelay: Duration(milliseconds: 100)),
    );
    try {
      expect((await transport.send(gate.request())).body, 'ok');
      await _until(() => gate.closed.contains(0));
      expect((await transport.send(gate.request())).body, 'ok');
      expect(gate.opened, 2);
      expect(gate.closed, {0});
    } finally {
      transport.close();
      await gate.close();
    }
  });

  test('the deadline closes both openings pending in TLS and no connection of '
      'another request', () async {
    final gate = await _Gate.bind(stalled: 2);
    final transport = IoApiHttpTransport(
      requestTimeout: const Duration(milliseconds: 1500),
      opener: const HedgedHttpOpen(hedgeDelay: Duration(milliseconds: 300)),
    );
    try {
      final expired = expectLater(
        transport.send(gate.request()),
        throwsA(
          isA<ApiNetworkException>().having(
            (e) => e.code,
            'code',
            'network_timeout',
          ),
        ),
      );
      await _until(() => gate.opened == 2);
      expect((await transport.send(gate.request())).body, 'ok');
      // A slow handshake may hedge this request too.
      final int opened = gate.opened;
      expect(gate.closed, isNot(anyOf(contains(0), contains(1))));
      await expired;
      await _until(() => gate.closed.containsAll({0, 1}));
      expect((await transport.send(gate.request())).body, 'ok');
      expect(gate.opened, opened);
    } finally {
      transport.close();
      await gate.close();
    }
  });

  test('close() ends the connections of both clients and opens no '
      'other', () async {
    final gate = await _Gate.bind();
    final transport = IoApiHttpTransport();
    try {
      expect((await transport.send(gate.request())).body, 'ok');
      final held = expectLater(
        transport.send(gate.request(path: '/held', ipv4Only: true)),
        throwsA(isA<ApiNetworkException>()),
      );
      await _until(() => gate.requests == 2);
      expect(gate.opened, 2);
      expect(gate.closed, isEmpty);
      transport.close();
      await _until(() => gate.closed.length == 2);
      await held;
      for (final ipv4Only in [false, true]) {
        await expectLater(
          transport.send(gate.request(ipv4Only: ipv4Only)),
          throwsA(isA<ApiNetworkException>()),
        );
      }
      expect(gate.opened, 2);
    } finally {
      transport.close();
      await gate.close();
    }
  });
}
