// Connections kept alive across a tunnel change: Android then routes their
// packets another way and the VPN server drops them, with no end and no
// refusal. The real API client and HTTPS transport talk to a local server
// through a relay that silences the connections opened before the change.
import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/app_controller.dart';
import 'package:fuzevpn_android/core/api_client.dart';
import 'package:fuzevpn_android/core/diagnostics.dart';

import '../fixtures/api_transport/synthetic_tls_fixture.dart';
import 'support/session_harness.dart';

class _Direct extends HttpOverrides {
  @override
  String findProxyFromEnvironment(Uri uri, Map<String, String>? environment) =>
      'DIRECT';
}

class _Relay {
  _Relay(this._server, this._target) {
    _server.listen((Socket client) async {
      final int id = opened++;
      bool silenced() => id < _silencedBelow;
      _sockets.add(client);
      client.done.ignore();
      final Future<void>? held = hold?.future;
      if (held != null) await held;
      final Socket upstream = await Socket.connect(
        InternetAddress.loopbackIPv4,
        _target,
      );
      _sockets.add(upstream);
      upstream.done.ignore();
      void forward(Socket from, Socket to) => from.listen(
        (data) {
          if (!silenced()) to.add(data);
        },
        onDone: () {
          if (!silenced()) to.destroy();
        },
        onError: (Object _) {},
      );
      forward(client, upstream);
      forward(upstream, client);
    });
  }

  final ServerSocket _server;
  final int _target;
  final _sockets = <Socket>[];
  int opened = 0;
  int _silencedBelow = 0;

  /// Set: a new connection reaches the server only once it completes.
  Completer<void>? hold;

  int get port => _server.port;

  /// Whatever was open stays open and carries nothing any more.
  void silenceOpenConnections() => _silencedBelow = opened;

  Future<void> close() async {
    for (final Socket socket in _sockets) {
      socket.destroy();
    }
    await _server.close();
  }
}

/// The account comes from memory; only its ad blocker goes over the network.
class _Api extends ApiClient {
  _Api(int port)
    : super(
        baseUri: Uri.parse('https://127.0.0.1:$port/'),
        transport: IoApiHttpTransport(
          requestTimeout: const Duration(seconds: 3),
        ),
      );

  @override
  Future<UserProfile> me(String token) async => accountB;
  @override
  Future<List<Location>> locations() async => const <Location>[
    frankfurt,
    paris,
  ];
  @override
  Future<DeviceList> listDevices(String token) async =>
      const DeviceList(limit: 2, devices: <VpnDevice>[]);
}

class _DiagnosticTransport extends ApiHttpTransport {
  int renewals = 0;
  @override
  void renewConnections() => renewals++;
  @override
  Future<ApiHttpResponse> send(ApiHttpRequest request) async =>
      throw const ApiNetworkException();
}

class _Bench {
  _Bench(this.server, this.relay) : api = _Api(relay.port) {
    store = SessionStore(tunnel, nativeModel: true)
      ..activeUser = 'registered-b'
      ..accountSessions['registered-b'] = session('token-b')
      ..deviceIds['registered-b'] = 'device-a';
    controller = VpnAppController(
      api: api,
      sessionStore: store,
      preferences: SessionPreferences(),
      tunnel: tunnel,
    );
  }

  final HttpServer server;
  final _Relay relay;
  final _Api api;
  final tunnel = SessionTunnel();
  late final SessionStore store;
  late final VpnAppController controller;

  /// Set: the server answers only once it completes.
  Completer<void>? answer;

  static Future<_Bench> start() async {
    final HttpServer server = await HttpServer.bindSecure(
      InternetAddress.loopbackIPv4,
      0,
      SecurityContext()
        ..useCertificateChainBytes(utf8.encode(syntheticCertificatePem))
        ..usePrivateKeyBytes(utf8.encode(syntheticPrivateKeyPem)),
    );
    final bench = _Bench(
      server,
      _Relay(
        await ServerSocket.bind(InternetAddress.loopbackIPv4, 0),
        server.port,
      ),
    );
    server.listen((HttpRequest request) async {
      await request.drain<void>();
      final Future<void>? held = bench.answer?.future;
      if (held != null) await held;
      final bool known = request.uri.path == '/v1/me/dns-filter';
      request.response
        ..statusCode = known ? 200 : 404
        ..headers.set('cache-control', 'no-store')
        ..headers.contentType = ContentType.json
        ..write(
          jsonEncode(<String, Object?>{
            if (known) 'ad_blocking': true,
            if (known) 'available': true,
            if (known) 'updated_at': null,
          }),
        );
      await request.response.close();
    });
    await bench.controller.initialize();
    expect(bench.controller.isSignedIn, isTrue);
    return bench;
  }

  /// Reads the ad blocker; whether the server answered.
  Future<bool> read() async {
    await controller.loadAdBlocker();
    return !controller.adBlockerLoadFailed && controller.adBlocking == true;
  }

  Future<void> emit(VpnRuntimeState state) async {
    tunnel.emit(state);
    await pumpEventQueue();
  }

  Future<void> close() async {
    controller.dispose();
    await tunnel.close();
    api.close();
    await relay.close();
    await server.close(force: true);
  }
}

void main() {
  setUpAll(() {
    SecurityContext.defaultContext.setTrustedCertificatesBytes(
      utf8.encode(syntheticCertificatePem),
    );
  });

  void bench(String name, Future<void> Function(_Bench bench) body) => test(
    name,
    () => HttpOverrides.runWithHttpOverrides(() async {
      final _Bench b = await _Bench.start();
      try {
        await body(b);
      } finally {
        await b.close();
      }
    }, _Direct()),
  );

  bench('a read after the tunnel came up opens a new connection', (b) async {
    expect(await b.read(), isTrue);
    b.relay.silenceOpenConnections();
    await b.emit(connectedAt(frankfurt));
    expect(await b.read(), isTrue);
  });

  bench('a read after a requested stop opens a new connection', (b) async {
    await b.emit(connectedAt(frankfurt));
    expect(await b.read(), isTrue);
    b.relay.silenceOpenConnections();
    await b.controller.disconnect();
    expect(await b.read(), isTrue);
  });

  bench('a read after native code stopped or moved the tunnel opens a new '
      'connection', (b) async {
    await b.emit(connectedAt(frankfurt));
    for (final next in <VpnRuntimeState>[
      // Another tunnel, with no state reported in between.
      VpnRuntimeState(
        phase: VpnRuntimePhase.connected,
        protocol: VpnProtocol.wireGuard,
        locationId: paris.id,
        connectedAt: DateTime.utc(2026, 12, 22, 9),
      ),
      const VpnRuntimeState(phase: VpnRuntimePhase.idle),
    ]) {
      expect(await b.read(), isTrue);
      b.relay.silenceOpenConnections();
      await b.emit(next);
      expect(await b.read(), isTrue, reason: '${next.phase}');
    }
  });

  bench('a read after the app came back opens a new connection', (b) async {
    expect(await b.read(), isTrue);
    b.controller.onAppPaused();
    b.relay.silenceOpenConnections();
    await b.controller.onAppResumed();
    expect(await b.read(), isTrue);
  });

  bench('the counters of a steady tunnel keep the connection', (b) async {
    VpnRuntimeState sample(int bytes) => VpnRuntimeState(
      phase: VpnRuntimePhase.connected,
      protocol: VpnProtocol.wireGuard,
      locationId: frankfurt.id,
      connectedAt: DateTime.utc(2026, 12, 22, 9),
      receivedBytes: bytes,
      sentBytes: bytes,
    );
    await b.emit(sample(0));
    expect(await b.read(), isTrue);
    final int opened = b.relay.opened;
    for (var bytes = 1; bytes < 4; bytes++) {
      await b.emit(sample(bytes));
      expect(await b.read(), isTrue);
    }
    expect(b.relay.opened, opened);
  });

  bench('a tunnel change ends no request under way', (b) async {
    // Its answer is awaited.
    final answer = b.answer = Completer<void>();
    final Future<bool> answered = b.read();
    await Future<void>.delayed(const Duration(milliseconds: 200));
    await b.emit(connectedAt(frankfurt));
    answer.complete();
    expect(await answered, isTrue);
    b.answer = null;

    // Its connection is being opened.
    final hold = b.relay.hold = Completer<void>();
    await b.emit(const VpnRuntimeState(phase: VpnRuntimePhase.idle));
    final Future<bool> opening = b.read();
    await Future<void>.delayed(const Duration(milliseconds: 200));
    await b.emit(connectedAt(frankfurt));
    hold.complete();
    expect(await opening, isTrue);
  });

  test('diagnostics leave the old connections too, also while a session '
      'ends', () async {
    final transport = _DiagnosticTransport();
    final h = SessionHarness.guest(
      session('guest-token'),
      tunnel: const VpnRuntimeState(phase: VpnRuntimePhase.idle),
      diagnostics: DiagnosticService(
        transport: transport,
        baseUri: ApiClient.productionBaseUri,
        scheduleRetries: false,
      ),
    );
    addTearDown(h.close);
    await h.controller.initialize();
    expect(transport.renewals, 0);

    h.tunnel.emit(connectedAt(frankfurt));
    await pumpEventQueue();
    expect(transport.renewals, 1);

    // The state behind an end in progress never reaches the screens.
    h.tunnel.emit(
      const VpnRuntimeState(
        phase: VpnRuntimePhase.disconnecting,
        sessionTermination: SessionTerminationResult(
          tunnelStopped: false,
          sessionCleared: false,
          inProgress: true,
        ),
      ),
    );
    await pumpEventQueue();
    expect(h.controller.sessionTermination, isNotNull);
    expect(h.controller.tunnelState.phase, VpnRuntimePhase.connected);
    expect(transport.renewals, 2);
  });
}
