part of '../app_controller_test.dart';

// Stealth contract §3.2 and §3.3: Automatic and Stealth connections, the
// rules of the entries routes, a start without the API, and the offline /
// unreachable API notices.

StealthAvailability _stealthOffered({
  List<String> locations = const <String>['frankfurt-01'],
  String minimum = '26.11.9',
}) => StealthAvailability.fromJson(<String, dynamic>{
  'available': true,
  'location_ids': locations,
  'transports': <String>['vless-reality-raw', 'vless-reality-xhttp'],
  'engine': <String, dynamic>{'name': 'xray-core', 'min_version': minimum},
});

String _stealthStamp(DateTime value) =>
    '${value.toUtc().toIso8601String().substring(0, 19)}Z';

StealthEntries _stealthEntriesFor(
  String deviceId, {
  DateTime? refreshAfter,
  DateTime? validUntil,
}) {
  final DateTime now = DateTime.now().toUtc();
  final String payload = jsonEncode(<String, Object?>{
    'device_id': deviceId,
    'wireguard': <String, Object?>{'persistent_keepalive': 25},
    'entries': <Object?>[
      <String, Object?>{
        'entry_id': 'ent_first',
        'address': '203.0.113.24',
        'port': 443,
        'transports': <Object?>[
          <String, Object?>{
            'type': 'vless-reality-raw',
            'uuid': '0f8fad5b-d9cb-469f-a165-70867728950e',
            'server_name': 'www.exemple-voisin.test',
            'public_key': 'A' * 43,
            'short_id': 'ab12',
            'fingerprint': 'chrome',
          },
        ],
      },
    ],
    'policy': <String, Object?>{
      'max_parallel_connections': 3,
      'order': 'as_listed',
    },
    'refresh_after': _stealthStamp(
      refreshAfter ?? now.add(const Duration(hours: 72)),
    ),
    'valid_until': _stealthStamp(
      validUntil ?? now.add(const Duration(days: 14)),
    ),
  });
  return StealthEntries.parse(
    payload,
    jsonDecode(payload) as Map<String, dynamic>,
  );
}

/// A 500 that lasts: asked again twice before it is told.
const List<ApiException> _lastingRefusal = <ApiException>[
  ApiException(statusCode: 500, errorCode: 'server_error'),
  ApiException(statusCode: 500, errorCode: 'server_error'),
  ApiException(statusCode: 500, errorCode: 'server_error'),
];

class _StealthApi extends _FakeApi implements StealthApiRepository {
  /// A [StealthAvailability] or the [ApiFailure] GET answers.
  Object availabilityAnswer = _stealthOffered();

  /// Queued answers of POST (entries, failures, or a future of either);
  /// fresh entries after.
  final List<Object> entriesAnswers = <Object>[];
  int availabilityCalls = 0;
  final List<String> entriesRequests = <String>[];

  /// While set, GET answers only once it completes.
  Completer<void>? availabilityGate;

  @override
  Future<StealthAvailability> stealthAvailability(String token) async {
    availabilityCalls++;
    final Completer<void>? gate = availabilityGate;
    if (gate != null) await gate.future;
    final Object answer = availabilityAnswer;
    if (answer is ApiFailure) throw answer;
    return answer as StealthAvailability;
  }

  @override
  Future<StealthEntries> stealthEntries({
    required String token,
    required String deviceId,
    required List<String> transports,
    required StealthEngineVersion engineVersion,
  }) async {
    entriesRequests.add(deviceId);
    // Also called while a widget test pumps, where expect() is refused.
    expectSync(transports, stealthKnownTransports);
    expectSync(engineVersion.toString(), '26.11.9');
    final Object queued = entriesAnswers.isEmpty
        ? _stealthEntriesFor(deviceId)
        : entriesAnswers.removeAt(0);
    final Object answer = queued is Future<Object> ? await queued : queued;
    if (answer is ApiFailure) throw answer;
    return answer as StealthEntries;
  }
}

class _StealthTunnel extends _FakeTunnel implements StealthNativeGateway {
  StealthEngineStatus engine = StealthEngineStatus.fromWire(<String, Object?>{
    'available': true,
    'version': '26.11.9',
  });

  /// A [NetworkReachability], or what the probe throws.
  Object reachability = NetworkReachability.online;
  StealthCacheStatus? cache;
  String? cacheDevice;
  String fingerprint = '0123456789abcdef';

  /// The fingerprints of the next imports, then [fingerprint].
  final List<String> nextFingerprints = <String>[];
  final List<String> imports = <String>[];
  int clears = 0;
  int probes = 0;
  final List<WireGuardTransport> transportConnections = <WireGuardTransport>[];
  final List<String> cachedConnections = <String>[];
  NativeVpnException? transportFailure;
  NativeVpnException? cachedFailure;

  /// Failures of the next cached starts, one each, before [cachedFailure].
  final List<NativeVpnException> cachedFailuresOnce = <NativeVpnException>[];

  /// What native code publishes before it answers a start, as the real one
  /// does: `connected` once the tunnel is proven, or the error it refuses
  /// the start with (when [publishRefusals]).
  VpnRuntimeState? stateDuringStart;
  bool publishRefusals = false;

  /// Entries native code keeps from a previous run.
  void keepEntries(
    String deviceId, {
    String locationId = 'frankfurt-01',
    String destination = '198.51.100.10:51820',
    DateTime? refreshAfter,
    DateTime? validUntil,
  }) {
    final DateTime now = DateTime.now().toUtc();
    cacheDevice = deviceId;
    cache = StealthCacheStatus(
      refreshAfter: refreshAfter ?? now.add(const Duration(hours: 72)),
      validUntil: validUntil ?? now.add(const Duration(days: 14)),
      fingerprint: fingerprint,
      locationId: locationId,
      destination: destination,
    );
  }

  /// Publishes what native code says before it answers, and lets the
  /// controller see it first.
  Future<void> _answerStart(NativeVpnException? failure) async {
    final VpnRuntimeState? published = failure == null
        ? stateDuringStart
        : publishRefusals
        ? VpnRuntimeState(
            phase: VpnRuntimePhase.error,
            protocol: VpnProtocol.wireGuard,
            messageCode: failure.code,
          )
        : null;
    if (published != null) {
      emitState(published);
      await Future<void>(() {});
    }
    if (failure != null) throw failure;
  }

  @override
  Future<StealthEngineStatus> stealthEngine() async => engine;

  @override
  Future<StealthCacheStatus> importStealthEntries({
    required String accountId,
    required String locationId,
    required String destination,
    required StealthEntries entries,
  }) async {
    imports.add('${entries.deviceId}/$locationId/$destination');
    if (nextFingerprints.isNotEmpty) fingerprint = nextFingerprints.removeAt(0);
    cacheDevice = entries.deviceId;
    cache = StealthCacheStatus(
      refreshAfter: entries.refreshAfter,
      validUntil: entries.validUntil,
      fingerprint: fingerprint,
      locationId: locationId,
      destination: destination,
    );
    return StealthCacheStatus(
      refreshAfter: entries.refreshAfter,
      validUntil: entries.validUntil,
      fingerprint: fingerprint,
    );
  }

  @override
  Future<StealthCacheStatus?> stealthStatus({
    required String accountId,
    required String deviceId,
  }) async => cacheDevice == deviceId ? cache : null;

  @override
  Future<void> clearStealthEntries({required String accountId}) async {
    clears++;
    cache = null;
    cacheDevice = null;
  }

  @override
  Future<NetworkReachability> networkReachability() async {
    probes++;
    final Object answer = reachability;
    if (answer is NetworkReachability) return answer;
    throw answer;
  }

  @override
  Future<void> connectWireGuardTransport({
    required String accountId,
    required DeviceConfiguration configuration,
    required Location location,
    required WireGuardTransport transport,
  }) async {
    transportConnections.add(transport);
    final NativeVpnException? failure = transportFailure;
    transportFailure = null;
    await _answerStart(failure);
  }

  @override
  Future<void> connectCachedWireGuard({
    required String accountId,
    required String deviceId,
    required String locationId,
    required WireGuardTransport transport,
  }) async {
    cachedConnections.add('$deviceId/$locationId/${transport.wireValue}');
    await _answerStart(
      cachedFailuresOnce.isEmpty
          ? cachedFailure
          : cachedFailuresOnce.removeAt(0),
    );
  }
}

class _StealthHarness {
  _StealthHarness(this.api, this.tunnel, this.preferences, this.controller);

  final _StealthApi api;
  final _StealthTunnel tunnel;
  final _FakePreferences preferences;
  final VpnAppController controller;

  Future<void> close() async {
    controller.dispose();
    await tunnel.close();
  }
}

/// The test's clock for the waits the controller bounds: a wait ends only
/// when the test lets the time pass.
class _StealthClock {
  final List<Duration> waits = <Duration>[];
  final List<Completer<void>> _pending = <Completer<void>>[];

  Future<void> call(Duration duration) {
    waits.add(duration);
    final Completer<void> elapsed = Completer<void>();
    _pending.add(elapsed);
    return elapsed.future;
  }

  /// Lets every wait asked so far end.
  void elapse() {
    for (final Completer<void> elapsed in _pending) {
      elapsed.complete();
    }
    _pending.clear();
  }
}

/// A restored account with device-current at frankfurt-01, once the
/// startup read of the mode has settled.
Future<_StealthHarness> _stealthHarness({
  String? preference,
  void Function(_StealthApi, _StealthTunnel)? prepare,
  _StealthClock? clock,
  _FakePreferences? withPreferences,
}) async {
  final _StealthApi api = _StealthApi()
    ..profilesByToken['session-a'] = _profile('user-a')
    ..deviceListResult = _devices('device-current')
    ..deviceConfiguration = _wireGuardConfigurationFor('device-current');
  final _FakeSessionStore store = _FakeSessionStore()
    ..storedSession = _session('session-a')
    ..deviceIds['user-a'] = 'device-current';
  final _StealthTunnel tunnel = _StealthTunnel();
  final _FakePreferences preferences =
      (withPreferences ?? _FakePreferences())..selectedProtocol = preference;
  prepare?.call(api, tunnel);
  final VpnAppController controller = _controller(
    api: api,
    store: store,
    preferences: preferences,
    tunnel: tunnel,
    stealthDelay: clock?.call,
  );
  await controller.initialize();
  await pumpEventQueue();
  return _StealthHarness(api, tunnel, preferences, controller);
}

Future<_StealthHarness> _twoStealthLocations() => _stealthHarness(
  preference: 'stealth',
  prepare: (api, tunnel) {
    api.locationsResult = const <Location>[_frankfurt, _frankfurt02];
    api.availabilityAnswer = _stealthOffered(
      locations: const ['frankfurt-01', 'frankfurt-02'],
    );
  },
);

const _anotherEndpoint = DeviceConfiguration(
  deviceId: 'device-current',
  address: '10.10.0.2/32',
  dns: <String>['1.1.1.1', '1.0.0.1'],
  serverPublicKey: 'server-public-key-only',
  endpoint: '198.51.100.11:51820',
  allowedIps: <String>['0.0.0.0/0'],
);

void _expectStealthUnavailable(
  _StealthHarness h, {
  bool updateRequired = false,
  bool tunnelKept = false,
  ProtocolPreference saved = ProtocolPreference.stealth,
}) {
  expect(h.controller.protocolPreference, saved);
  expect(h.controller.effectiveProtocolPreference, saved);
  expect(h.preferences.selectedProtocol, saved.storageValue);
  expect(h.tunnel.wireGuardConnections, isEmpty);
  expect(h.tunnel.openVpnConnections, isEmpty);
  expect(h.tunnel.transportConnections, isEmpty);
  expect(h.tunnel.cachedConnections, isEmpty);
  if (tunnelKept) {
    expect(h.tunnel.disconnectCalls, 0);
    expect(h.controller.tunnelState.transport, VpnTransport.stealth);
    expect(h.controller.isConnected, isTrue);
  } else {
    expect(h.controller.tunnelState.phase, VpnRuntimePhase.error);
    expect(h.controller.tunnelState.messageCode, 'stealth_entries_unavailable');
  }
  expect(h.controller.notice?.titleKey, 'notice.controller.title');
  expect(
    h.controller.notice?.arguments['code'],
    updateRequired ? 'stealth_update_required' : 'stealth_preference_unavailable',
  );
}

void stealthControllerTests() {
  group('stealth: Automatic', () {
    test('a build without the stealth gateway connects as before', () async {
      final h = await _signedInHarness();
      addTearDown(h.close);
      expect(h.controller.protocolPreference, ProtocolPreference.automatic);
      expect(h.controller.stealthProposable, isFalse);
      await h.controller.connect();
      expect(h.tunnel.wireGuardConnections, hasLength(1));
      expect(h.controller.notice, isNull);
    });

    test('without an engine, the mode is never read and WireGuard connects '
        'as before', () async {
      final h = await _stealthHarness(
        prepare: (api, tunnel) =>
            tunnel.engine = const StealthEngineStatus.unavailable(),
      );
      addTearDown(h.close);
      await h.controller.connect();
      expect(h.api.availabilityCalls, 0);
      expect(h.api.entriesRequests, isEmpty);
      expect(h.tunnel.wireGuardConnections, hasLength(1));
      expect(h.tunnel.transportConnections, isEmpty);
      expect(h.controller.notice, isNull);
    });

    test('a mode not offered ({"available":false}) asks no entries and '
        'connects directly', () async {
      final h = await _stealthHarness(
        prepare: (api, tunnel) =>
            api.availabilityAnswer = const StealthAvailability.unavailable(),
      );
      addTearDown(h.close);
      expect(h.controller.stealthProposable, isFalse);
      await h.controller.connect();
      // The answer read at startup decides: the connection never reads it.
      expect(h.api.availabilityCalls, 1);
      expect(h.api.entriesRequests, isEmpty);
      expect(h.tunnel.imports, isEmpty);
      expect(h.tunnel.wireGuardConnections, hasLength(1));
      expect(h.tunnel.transportConnections, isEmpty);
      expect(h.controller.notice, isNull);
    });

    test('an availability still unknown is read once by the connection, '
        'which waits for it two seconds at most, then connects directly',
        () async {
      final _StealthClock clock = _StealthClock();
      final h = await _stealthHarness(
        clock: clock,
        prepare: (api, tunnel) =>
            api.availabilityAnswer = const ApiNetworkException(),
      );
      addTearDown(h.close);
      expect(h.api.availabilityCalls, 1);
      expect(h.controller.stealthProposable, isFalse);
      // The connection's read gets no answer.
      final Completer<void> gate = Completer<void>();
      addTearDown(() {
        if (!gate.isCompleted) gate.complete();
      });
      h.api
        ..availabilityAnswer = _stealthOffered()
        ..availabilityGate = gate;
      var connected = false;
      final Future<void> connecting = h.controller.connect().then(
        (_) => connected = true,
      );
      await pumpEventQueue();
      expect(h.api.availabilityCalls, 2);
      expect(clock.waits, <Duration>[const Duration(seconds: 2)]);
      expect(connected, isFalse);
      expect(h.tunnel.wireGuardConnections, isEmpty);
      // Two seconds later: the direct connection, without the mode.
      clock.elapse();
      await connecting;
      expect(connected, isTrue);
      expect(h.tunnel.wireGuardConnections, hasLength(1));
      expect(h.tunnel.transportConnections, isEmpty);
      expect(h.api.entriesRequests, isEmpty);
      expect(h.controller.notice, isNull);
      // The late answer is kept: the next connection reads nothing.
      gate.complete();
      await pumpEventQueue();
      expect(h.controller.stealthProposable, isTrue);
      h.api.availabilityGate = null;
      await h.controller.connect();
      expect(h.api.availabilityCalls, 2);
      expect(h.tunnel.transportConnections, <WireGuardTransport>[
        WireGuardTransport.auto,
      ]);
    });

    test('a slow background read under way never holds the connection',
        () async {
      final _StealthClock clock = _StealthClock();
      final h = await _stealthHarness(clock: clock);
      addTearDown(h.close);
      expect(h.api.availabilityCalls, 1);
      final Completer<void> gate = Completer<void>();
      addTearDown(() {
        if (!gate.isCompleted) gate.complete();
      });
      h.api.availabilityGate = gate;
      // A return to the foreground reads the mode again; no answer comes.
      await h.controller.onAppResumed();
      await pumpEventQueue();
      expect(h.api.availabilityCalls, 2);
      var connected = false;
      final Future<void> connecting = h.controller.connect().then(
        (_) => connected = true,
      );
      await pumpEventQueue();
      expect(connected, isTrue);
      await connecting;
      // The mode known from startup decides, with no wait at all.
      expect(clock.waits, isEmpty);
      expect(h.api.availabilityCalls, 2);
      expect(h.api.entriesRequests, <String>['device-current']);
      expect(h.tunnel.transportConnections, <WireGuardTransport>[
        WireGuardTransport.auto,
      ]);
      gate.complete();
      await pumpEventQueue();
    });

    test('Automatic waits two seconds at most for entries renewed in the '
        'background, then decides with the entries kept', () async {
      final _StealthClock clock = _StealthClock();
      final h = await _stealthHarness(clock: clock);
      addTearDown(h.close);
      final DateTime due = DateTime.now().toUtc().subtract(
        const Duration(minutes: 1),
      );
      final Completer<Object> renewal = Completer<Object>();
      addTearDown(() {
        if (!renewal.isCompleted) {
          renewal.complete(_stealthEntriesFor('device-current'));
        }
      });
      // Entries already due once imported, then a renewal that hangs.
      h.api.entriesAnswers.addAll(<Object>[
        _stealthEntriesFor('device-current', refreshAfter: due),
        renewal.future,
      ]);
      await h.controller.connect();
      await h.controller.onAppResumed();
      await pumpEventQueue();
      expect(h.api.entriesRequests, hasLength(2));
      var connected = false;
      final Future<void> connecting = h.controller.connect().then(
        (_) => connected = true,
      );
      await pumpEventQueue();
      expect(clock.waits, <Duration>[const Duration(seconds: 2)]);
      expect(connected, isFalse);
      clock.elapse();
      await connecting;
      // Nothing more is asked; the entries kept still serve.
      expect(h.api.entriesRequests, hasLength(2));
      expect(h.tunnel.transportConnections, <WireGuardTransport>[
        WireGuardTransport.auto,
        WireGuardTransport.auto,
      ]);
      expect(h.tunnel.imports, hasLength(1));
      renewal.complete(_stealthEntriesFor('device-current'));
      await pumpEventQueue();
      expect(h.tunnel.imports, hasLength(2));
    });

    test('Stealth waits for entries renewed in the background and connects '
        'with them', () async {
      final _StealthClock clock = _StealthClock();
      final h = await _stealthHarness(preference: 'stealth', clock: clock);
      addTearDown(h.close);
      final DateTime due = DateTime.now().toUtc().subtract(
        const Duration(minutes: 1),
      );
      final Completer<Object> renewal = Completer<Object>();
      addTearDown(() {
        if (!renewal.isCompleted) {
          renewal.complete(_stealthEntriesFor('device-current'));
        }
      });
      h.api.entriesAnswers.addAll(<Object>[
        _stealthEntriesFor('device-current', refreshAfter: due),
        renewal.future,
      ]);
      await h.controller.connect();
      await h.controller.onAppResumed();
      await pumpEventQueue();
      expect(h.api.entriesRequests, hasLength(2));
      var connected = false;
      final Future<void> connecting = h.controller.connect().then(
        (_) => connected = true,
      );
      await pumpEventQueue();
      expect(connected, isFalse);
      renewal.complete(_stealthEntriesFor('device-current'));
      await connecting;
      expect(clock.waits, isEmpty);
      // The renewed entries serve: no third request.
      expect(h.api.entriesRequests, hasLength(2));
      expect(h.tunnel.imports, hasLength(2));
      expect(h.tunnel.transportConnections, <WireGuardTransport>[
        WireGuardTransport.stealth,
        WireGuardTransport.stealth,
      ]);
      expect(h.controller.notice, isNull);
    });

    test('an offered mode imports the entries first, then asks for auto',
        () async {
      final h = await _stealthHarness();
      addTearDown(h.close);
      expect(h.controller.stealthProposable, isTrue);
      // Startup reads the mode, never the entries: no destination is known.
      expect(h.api.availabilityCalls, 1);
      expect(h.api.entriesRequests, isEmpty);
      await h.controller.connect();
      expect(h.api.entriesRequests, <String>['device-current']);
      expect(h.tunnel.imports, <String>[
        'device-current/frankfurt-01/198.51.100.10:51820',
      ]);
      expect(h.tunnel.transportConnections, <WireGuardTransport>[
        WireGuardTransport.auto,
      ]);
      expect(h.tunnel.wireGuardConnections, isEmpty);
      expect(h.controller.notice, isNull);
      expect(h.preferences.selectedProtocol, isNull);
    });

    test('an engine below the minimum is not offered the mode', () async {
      final h = await _stealthHarness(
        prepare: (api, tunnel) =>
            api.availabilityAnswer = _stealthOffered(minimum: '26.12.0'),
      );
      addTearDown(h.close);
      expect(h.controller.stealthProposable, isFalse);
      expect(h.controller.stealthUpdateRequired, isTrue);
      await h.controller.connect();
      expect(h.api.entriesRequests, isEmpty);
      expect(h.tunnel.wireGuardConnections, hasLength(1));
    });

    test('GET 404 hides the mode unless valid entries are kept', () async {
      final h = await _stealthHarness(
        prepare: (api, tunnel) => api.availabilityAnswer = const ApiException(
          statusCode: 404,
          errorCode: 'api_error',
        ),
      );
      addTearDown(h.close);
      expect(h.controller.stealthProposable, isFalse);
      h.tunnel.keepEntries('device-current');
      await h.controller.connect();
      // No POST on an API older than the mode: the cache serves.
      expect(h.api.entriesRequests, isEmpty);
      expect(h.controller.stealthProposable, isTrue);
      expect(h.tunnel.transportConnections, <WireGuardTransport>[
        WireGuardTransport.auto,
      ]);
    });

    test('GET 409 account_login_required never offers the mode', () async {
      final h = await _stealthHarness(
        prepare: (api, tunnel) {
          api.availabilityAnswer = const ApiException(
            statusCode: 409,
            errorCode: 'account_login_required',
          );
          tunnel.keepEntries('device-current');
        },
      );
      addTearDown(h.close);
      expect(h.controller.stealthProposable, isFalse);
      await h.controller.connect();
      expect(h.tunnel.wireGuardConnections, hasLength(1));
      expect(h.tunnel.transportConnections, isEmpty);
    });

    test('GET 429, 500 and 409 account_changed_concurrently keep what was '
        'known', () async {
      for (final failure in const <ApiFailure>[
        ApiException(statusCode: 429, errorCode: 'rate_limited'),
        ApiException(statusCode: 500, errorCode: 'server_error'),
        ApiException(statusCode: 409, errorCode: 'account_changed_concurrently'),
      ]) {
        final h = await _stealthHarness();
        h.api.availabilityAnswer = failure;
        await h.controller.connect();
        expect(h.controller.stealthProposable, isTrue, reason: '$failure');
        expect(h.tunnel.transportConnections, <WireGuardTransport>[
          WireGuardTransport.auto,
        ]);
        await h.close();
      }
    });
  });

  group('stealth: Stealth chosen', () {
    test('a device delay requires Stealth entries for the destination '
        'before stopping', () async {
      const device = 'device-current';
      final h = await _deviceHarness(
        preference: ProtocolPreference.stealth,
        at: _frankfurt02,
        selected: _frankfurt,
        stealth: true,
        storageClock: () => Duration.zero,
        prepare: (server, tunnel) {
          server.availabilityAnswer = _stealthOffered(
            locations: [_frankfurt.id, _frankfurt02.id],
          );
          tunnel.keepEntries(device, locationId: _frankfurt.id);
        },
      );
      h.controller.tunnelState = h.tunnel.state = VpnRuntimeState(
        phase: VpnRuntimePhase.connected,
        protocol: VpnProtocol.wireGuard,
        locationId: _frankfurt.id,
      );
      final target = h.server.locationsResult.last;
      h.server.listDeviceTokens.clear();
      h.server.listDevicesFailure = const ApiException(
        statusCode: 429,
        errorCode: 'rate_limited',
        retryAfterSeconds: 90,
      );
      await h.controller.refreshDevices();
      h.server.listDevicesFailure = null;
      expect(h.controller.stealthProposable, isTrue);
      await h.controller.changeLocationAndConnect(target);
      await pumpEventQueue();
      expect(h.tunnel.disconnectCalls, 0);
      expect(h.tunnel.starts, isEmpty);
      expect(h.controller.isConnected, isTrue);
      expect(h.controller.selectedLocation?.id, _frankfurt.id);
      expect(h.controller.connectionFailure?.arguments['seconds'], 90);
      expect(h.server.listDeviceTokens, hasLength(1));

      // The same move can proceed during the delay with matching entries.
      h.tunnel.keepEntries(device, locationId: target.id);
      await h.controller.changeLocationAndConnect(target);
      await pumpEventQueue();
      expect(h.server.listDeviceTokens, hasLength(1));
      expect(h.tunnel.disconnectCalls, 1);
      expect(h.tunnel.starts.single, (
        'user-a',
        device,
        target.id,
        ProtocolPreference.stealth,
      ));
      expect(h.controller.isConnected, isTrue);
      expect(h.controller.tunnelState.locationId, target.id);
    });

    test('the entries are asked once, then the cache serves', () async {
      final h = await _stealthHarness(preference: 'stealth');
      addTearDown(h.close);
      expect(h.controller.effectiveProtocolPreference,
          ProtocolPreference.stealth);
      await h.controller.connect();
      await h.controller.connect();
      expect(h.api.entriesRequests, <String>['device-current']);
      expect(h.tunnel.transportConnections, <WireGuardTransport>[
        WireGuardTransport.stealth,
        WireGuardTransport.stealth,
      ]);
      expect(h.tunnel.wireGuardConnections, isEmpty);
      // The registration stays the one of WireGuard, fresh each time.
      expect(h.api.registerDeviceCalls, hasLength(2));
    });

    test('an availability still unknown is waited for, without the bound of '
        'Automatic, then the entries are asked and Stealth connects',
        () async {
      final _StealthClock clock = _StealthClock();
      final h = await _stealthHarness(
        preference: 'stealth',
        clock: clock,
        prepare: (api, tunnel) =>
            api.availabilityAnswer = const ApiNetworkException(),
      );
      addTearDown(h.close);
      expect(h.api.availabilityCalls, 1);
      expect(h.controller.stealthProposable, isFalse);
      // The connection's read answers late.
      final Completer<void> gate = Completer<void>();
      addTearDown(() {
        if (!gate.isCompleted) gate.complete();
      });
      h.api
        ..availabilityAnswer = _stealthOffered()
        ..availabilityGate = gate;
      var connected = false;
      final Future<void> connecting = h.controller.connect().then(
        (_) => connected = true,
      );
      await pumpEventQueue();
      expect(h.api.availabilityCalls, 2);
      // No bound: the time passing never sends the direct connection.
      expect(clock.waits, isEmpty);
      clock.elapse();
      await pumpEventQueue();
      expect(connected, isFalse);
      expect(h.tunnel.wireGuardConnections, isEmpty);
      expect(h.api.entriesRequests, isEmpty);
      gate.complete();
      await connecting;
      expect(h.api.availabilityCalls, 2);
      expect(h.api.entriesRequests, <String>['device-current']);
      expect(h.tunnel.wireGuardConnections, isEmpty);
      expect(h.tunnel.transportConnections, <WireGuardTransport>[
        WireGuardTransport.stealth,
      ]);
      expect(clock.waits, isEmpty);
      expect(h.controller.notice, isNull);
    });

    test('entries past their refresh date are asked again', () async {
      final h = await _stealthHarness(preference: 'stealth');
      addTearDown(h.close);
      h.api.entriesAnswers.add(
        _stealthEntriesFor(
          'device-current',
          refreshAfter: DateTime.now().toUtc().subtract(
            const Duration(minutes: 1),
          ),
        ),
      );
      await h.controller.connect();
      await h.controller.connect();
      expect(h.api.entriesRequests, hasLength(2));
    });

    test('fresh entries kept by native code serve the first connection of '
        'a process: no request', () async {
      final h = await _stealthHarness(
        preference: 'stealth',
        prepare: (api, tunnel) => tunnel.keepEntries('device-current'),
      );
      addTearDown(h.close);
      await h.controller.connect();
      expect(h.api.entriesRequests, isEmpty);
      expect(h.tunnel.transportConnections, <WireGuardTransport>[
        WireGuardTransport.stealth,
      ]);
      expect(h.controller.notice, isNull);
    });

    test('entries kept for another destination are asked for this one',
        () async {
      final h = await _stealthHarness(
        preference: 'stealth',
        prepare: (api, tunnel) => tunnel.keepEntries(
          'device-current',
          destination: '203.0.113.99:51820',
        ),
      );
      addTearDown(h.close);
      await h.controller.connect();
      expect(h.api.entriesRequests, <String>['device-current']);
      expect(h.tunnel.imports, <String>[
        'device-current/frankfurt-01/198.51.100.10:51820',
      ]);
      expect(h.tunnel.transportConnections, <WireGuardTransport>[
        WireGuardTransport.stealth,
      ]);
    });

    test('any POST failure with valid entries connects with the cache',
        () async {
      for (final failures in const <List<ApiFailure>>[
        _lastingRefusal,
        [ApiNetworkException(stage: 'connect')],
        [ApiException(statusCode: 409, errorCode: 'stealth_unavailable')],
      ]) {
        final failure = failures.first;
        final h = await _stealthHarness(
          preference: 'stealth',
          prepare: (api, tunnel) => tunnel.keepEntries(
            'device-current',
            refreshAfter: DateTime.now().toUtc().subtract(
              const Duration(minutes: 1),
            ),
          ),
        );
        h.api.entriesAnswers.addAll(failures);
        await h.controller.connect();
        expect(
          h.api.entriesRequests,
          hasLength(failures.length),
          reason: '$failure',
        );
        expect(h.tunnel.transportConnections, <WireGuardTransport>[
          WireGuardTransport.stealth,
        ], reason: '$failure');
        expect(h.controller.notice, isNull, reason: '$failure');
        await h.close();
      }
    });

    test('409 stealth_unavailable keeps Stealth on every retry until '
        'entries become available', () async {
      final h = await _stealthHarness(preference: 'stealth');
      addTearDown(h.close);
      h.api.entriesAnswers.addAll(const <ApiFailure>[
        ApiException(statusCode: 409, errorCode: 'stealth_unavailable'),
        ApiException(statusCode: 409, errorCode: 'stealth_unavailable'),
        ApiException(statusCode: 409, errorCode: 'stealth_unavailable'),
      ]);
      for (var attempt = 1; attempt <= 3; attempt++) {
        await h.controller.connect();
        expect(h.api.entriesRequests, hasLength(attempt));
        expect(h.controller.stealthProposable, isFalse);
        _expectStealthUnavailable(h);
        // Returning to the foreground alone cannot bypass the refusal.
        await h.controller.onAppResumed();
        await pumpEventQueue();
        expect(h.api.entriesRequests, hasLength(attempt));
      }

      await h.controller.connect();
      expect(h.api.entriesRequests, hasLength(4));
      expect(h.tunnel.transportConnections, [WireGuardTransport.stealth]);
      expect(h.tunnel.wireGuardConnections, isEmpty);
      expect(h.tunnel.cachedConnections, isEmpty);
      expect(h.controller.notice, isNull);
      expect(h.preferences.selectedProtocol, 'stealth');
    });

    test('Stealth shown, no entries: never a direct connection, whatever '
        'the POST answers', () async {
      for (final (List<ApiFailure> failures, int requests)
          in const <(List<ApiFailure>, int)>[
            // A later occasion asks again: both attempts are refused.
            (
              <ApiFailure>[..._lastingRefusal, ..._lastingRefusal],
              6,
            ),
            (
              <ApiFailure>[
                ApiNetworkException(stage: 'connect'),
                ApiNetworkException(stage: 'connect'),
              ],
              2,
            ),
            // Held back, or never sent again: one request.
            (
              <ApiFailure>[
                ApiException(
                  statusCode: 429,
                  errorCode: 'rate_limited',
                  retryAfterSeconds: 30,
                ),
              ],
              1,
            ),
            (
              <ApiFailure>[
                ApiException(
                  statusCode: 400,
                  errorCode: 'invalid_stealth_request',
                ),
              ],
              1,
            ),
          ]) {
        final String reason = '${failures.first}';
        final h = await _stealthHarness(preference: 'stealth');
        h.api.entriesAnswers.addAll(failures);
        for (var attempt = 0; attempt < 2; attempt++) {
          await h.controller.connect();
          expect(h.tunnel.wireGuardConnections, isEmpty, reason: reason);
          expect(h.tunnel.transportConnections, isEmpty, reason: reason);
          expect(h.tunnel.cachedConnections, isEmpty, reason: reason);
          expect(h.controller.tunnelState.phase, VpnRuntimePhase.error,
              reason: reason);
          expect(h.controller.tunnelState.messageCode,
              'stealth_entries_unavailable', reason: reason);
          // The mode is still offered: Stealth stays shown, and the notice
          // names the remedy at hand (choose Automatic).
          expect(h.controller.notice?.titleKey, 'notice.native.title',
              reason: reason);
          expect(h.controller.notice?.arguments['code'],
              'stealth_entries_unavailable', reason: reason);
          expect(h.controller.notice?.diagnosticCode,
              'WG-STEALTH · stealth_entries_unavailable', reason: reason);
          expect(h.controller.effectiveProtocolPreference,
              ProtocolPreference.stealth, reason: reason);
          expect(h.preferences.selectedProtocol, 'stealth', reason: reason);
        }
        expect(h.api.entriesRequests, hasLength(requests), reason: reason);
        expect(h.api.registerDeviceCalls, hasLength(2), reason: reason);
        await h.close();
      }
    });

    test('the user chooses Automatic after the refusal and connects',
        () async {
      final h = await _stealthHarness(preference: 'stealth');
      addTearDown(h.close);
      h.api.entriesAnswers.addAll(const <ApiFailure>[
        ..._lastingRefusal,
        // Automatic goes on without asking again.
        ApiException(statusCode: 500, errorCode: 'server_error'),
      ]);
      await h.controller.connect();
      expect(h.tunnel.wireGuardConnections, isEmpty);
      expect(h.controller.tunnelState.phase, VpnRuntimePhase.error);
      expect(h.controller.canSelectProtocol, isTrue);
      await h.controller.selectProtocolPreference(ProtocolPreference.automatic);
      expect(h.preferences.selectedProtocol, 'automatic');
      // Automatic without entries: the direct connection, by the user's
      // own choice, and nothing to say.
      await h.controller.connect();
      expect(h.tunnel.wireGuardConnections, hasLength(1));
      expect(h.tunnel.transportConnections, isEmpty);
      expect(h.controller.notice, isNull);
      // With entries again, Automatic may try Stealth after WireGuard.
      await h.controller.connect();
      expect(h.tunnel.transportConnections, <WireGuardTransport>[
        WireGuardTransport.auto,
      ]);
      expect(h.tunnel.wireGuardConnections, hasLength(1));
    });

    test('entries kept for another location never start a direct '
        'connection', () async {
      // The mode offered and the request refused, then an API older than
      // the mode (GET 404), where the entries kept alone offer it: nothing
      // is asked.
      for (final bool offered in <bool>[true, false]) {
        final String reason = offered ? 'POST 500' : 'GET 404';
        final h = await _stealthHarness(
          preference: 'stealth',
          prepare: (api, tunnel) {
            tunnel.keepEntries('device-current', locationId: 'frankfurt-02');
            if (!offered) {
              api.availabilityAnswer = const ApiException(
                statusCode: 404,
                errorCode: 'api_error',
              );
            }
          },
        );
        h.api.entriesAnswers.addAll(_lastingRefusal);
        expect(h.controller.effectiveProtocolPreference,
            ProtocolPreference.stealth, reason: reason);
        await h.controller.connect();
        expect(h.api.entriesRequests, hasLength(offered ? 3 : 0),
            reason: reason);
        expect(h.tunnel.wireGuardConnections, isEmpty, reason: reason);
        expect(h.tunnel.transportConnections, isEmpty, reason: reason);
        expect(h.controller.tunnelState.phase, VpnRuntimePhase.error,
            reason: reason);
        expect(h.controller.notice?.titleKey, 'notice.native.title',
            reason: reason);
        expect(h.controller.notice?.arguments['code'],
            'stealth_entries_unavailable', reason: reason);
        expect(h.controller.effectiveProtocolPreference,
            ProtocolPreference.stealth, reason: reason);
        await h.close();
      }
    });

    test('Stealth stays selected when availability is false', () async {
      final h = await _stealthHarness(
        preference: 'stealth',
        prepare: (api, tunnel) =>
            api.availabilityAnswer = const StealthAvailability.unavailable(),
      );
      addTearDown(h.close);
      for (var attempt = 0; attempt < 2; attempt++) {
        await h.controller.connect();
        expect(h.api.entriesRequests, isEmpty);
        _expectStealthUnavailable(h);
      }
    });

    test('withdrawal during registration never changes the chosen protocol',
        () async {
      final h = await _stealthHarness(preference: 'stealth');
      addTearDown(h.close);
      // A return to the foreground reads the mode again; its answer, which
      // withdraws the mode, comes while the connection registers the device.
      final Completer<void> gate = Completer<void>();
      addTearDown(() {
        if (!gate.isCompleted) gate.complete();
      });
      h.api
        ..availabilityAnswer = const StealthAvailability.unavailable()
        ..availabilityGate = gate;
      await h.controller.onAppResumed();
      await pumpEventQueue();
      expect(h.api.availabilityCalls, 2);
      expect(h.controller.effectiveProtocolPreference,
          ProtocolPreference.stealth);
      h.api.hooks['registerDevice'] = () async {
        gate.complete();
        await pumpEventQueue();
      };
      await h.controller.connect();
      expect(h.api.registerDeviceCalls, hasLength(1));
      expect(h.controller.stealthProposable, isFalse);
      expect(h.api.entriesRequests, isEmpty);
      _expectStealthUnavailable(h);
    });

    test('Stealth saved, availability initially unknown, then offered: '
        'without entries the attempt fails', () async {
      final h = await _stealthHarness(
        preference: 'stealth',
        prepare: (api, tunnel) =>
            api.availabilityAnswer = const ApiNetworkException(),
      );
      addTearDown(h.close);
      expect(h.controller.effectiveProtocolPreference,
          ProtocolPreference.stealth);
      // The connection's own read offers the mode, late.
      final Completer<void> gate = Completer<void>();
      addTearDown(() {
        if (!gate.isCompleted) gate.complete();
      });
      h.api
        ..availabilityAnswer = _stealthOffered()
        ..availabilityGate = gate
        ..entriesAnswers.addAll(_lastingRefusal);
      final Future<void> connecting = h.controller.connect();
      await pumpEventQueue();
      expect(h.api.availabilityCalls, 2);
      expect(h.tunnel.wireGuardConnections, isEmpty);
      gate.complete();
      await connecting;
      expect(h.controller.effectiveProtocolPreference,
          ProtocolPreference.stealth);
      expect(h.api.entriesRequests, List.filled(3, 'device-current'));
      expect(h.tunnel.wireGuardConnections, isEmpty);
      expect(h.tunnel.transportConnections, isEmpty);
      expect(h.controller.tunnelState.phase, VpnRuntimePhase.error);
      expect(h.controller.notice?.titleKey, 'notice.native.title');
      expect(h.controller.notice?.arguments['code'],
          'stealth_entries_unavailable');
    });

    test('Stealth saved, entries obtained late then refused by native code: '
        'the refusal, never a direct connection',
        () async {
      final h = await _stealthHarness(
        preference: 'stealth',
        prepare: (api, tunnel) => api.availabilityAnswer = const ApiException(
          statusCode: 500,
          errorCode: 'server_error',
        ),
      );
      addTearDown(h.close);
      expect(h.controller.effectiveProtocolPreference,
          ProtocolPreference.stealth);
      h.api.availabilityAnswer = _stealthOffered();
      h.tunnel.transportFailure = const NativeVpnException(
        'stealth_entries_unavailable',
      );
      await h.controller.connect();
      expect(h.tunnel.imports, hasLength(1));
      expect(h.tunnel.transportConnections, <WireGuardTransport>[
        WireGuardTransport.stealth,
      ]);
      expect(h.tunnel.wireGuardConnections, isEmpty);
      expect(h.controller.tunnelState.phase, VpnRuntimePhase.error);
      expect(h.controller.notice?.titleKey, 'notice.native.title');
      expect(h.controller.notice?.arguments['code'],
          'stealth_entries_unavailable');
    });

    test('404 and 409 device_not_wireguard clear the entries and are never '
        'asked again for this device', () async {
      for (final failure in const <ApiFailure>[
        ApiException(statusCode: 404, errorCode: 'not_found'),
        ApiException(statusCode: 409, errorCode: 'device_not_wireguard'),
      ]) {
        final h = await _stealthHarness(
          prepare: (api, tunnel) => tunnel.keepEntries(
            'device-current',
            refreshAfter: DateTime.now().toUtc().subtract(
              const Duration(minutes: 1),
            ),
          ),
        );
        h.api.entriesAnswers.add(failure);
        await h.controller.connect();
        expect(h.tunnel.clears, 1, reason: '$failure');
        expect(h.controller.stealthProposable, isFalse, reason: '$failure');
        expect(h.tunnel.wireGuardConnections, hasLength(1));
        await h.controller.connect();
        expect(h.api.entriesRequests, hasLength(1), reason: '$failure');
        expect(h.tunnel.transportConnections, isEmpty);
        await h.close();
      }
    });

    test('409 stealth_engine_outdated fails the attempt with the update to '
        'make, and is not asked again with this engine', () async {
      final h = await _stealthHarness(preference: 'stealth');
      addTearDown(h.close);
      h.api.entriesAnswers.add(
        const ApiException(statusCode: 409, errorCode: 'stealth_engine_outdated'),
      );
      await h.controller.connect();
      // Stealth was shown: no direct connection in its place.
      expect(h.tunnel.wireGuardConnections, isEmpty);
      expect(h.tunnel.transportConnections, isEmpty);
      expect(h.controller.tunnelState.phase, VpnRuntimePhase.error);
      expect(h.controller.tunnelState.messageCode,
          'stealth_entries_unavailable');
      expect(h.controller.notice?.arguments['code'], 'stealth_update_required');
      expect(h.controller.notice?.titleKey, 'notice.controller.title');
      expect(h.controller.stealthUpdateRequired, isTrue);
      expect(h.controller.stealthProposable, isFalse);
      await h.controller.connect();
      expect(h.api.entriesRequests, hasLength(1));
      _expectStealthUnavailable(h, updateRequired: true);
    });

    test('409 account_changed_concurrently is asked once more', () async {
      final h = await _stealthHarness(preference: 'stealth');
      addTearDown(h.close);
      h.api.entriesAnswers.add(
        const ApiException(
          statusCode: 409,
          errorCode: 'account_changed_concurrently',
        ),
      );
      await h.controller.connect();
      expect(h.api.entriesRequests, hasLength(2));
      expect(h.tunnel.transportConnections, <WireGuardTransport>[
        WireGuardTransport.stealth,
      ]);
    });

    test('400 is never sent again; 429 holds requests without delaying the '
        'connection', () async {
      for (final failure in const <ApiFailure>[
        ApiException(statusCode: 400, errorCode: 'invalid_stealth_request'),
        ApiException(statusCode: 400, errorCode: 'invalid_json'),
        ApiException(
          statusCode: 429,
          errorCode: 'rate_limited',
          retryAfterSeconds: 30,
        ),
      ]) {
        final h = await _stealthHarness(
          preference: 'stealth',
          prepare: (api, tunnel) => tunnel.keepEntries(
            'device-current',
            refreshAfter: DateTime.now().toUtc().subtract(
              const Duration(minutes: 1),
            ),
          ),
        );
        h.api.entriesAnswers.add(failure);
        await h.controller.connect();
        await h.controller.connect();
        expect(h.api.entriesRequests, hasLength(1), reason: '$failure');
        expect(h.tunnel.transportConnections, <WireGuardTransport>[
          WireGuardTransport.stealth,
          WireGuardTransport.stealth,
        ], reason: '$failure');
        await h.close();
      }
    });

    test('every candidate failed: one direct request, then none before the '
        'refresh date while the same entries come back', () async {
      final h = await _stealthHarness(preference: 'stealth');
      addTearDown(h.close);
      h.tunnel.transportFailure = const NativeVpnException(
        'stealth_handshake_timeout',
      );
      await h.controller.connect();
      await pumpEventQueue();
      expect(h.controller.notice?.titleKey, 'notice.native.title');
      expect(h.controller.notice?.arguments['code'],
          'stealth_handshake_timeout');
      expect(h.controller.notice?.diagnosticCode,
          'WG-STEALTH · stealth_handshake_timeout');
      expect(h.controller.tunnelState.messageCode, 'stealth_handshake_timeout');
      // The import, then the one request after the failure.
      expect(h.api.entriesRequests, hasLength(2));
      h.tunnel.transportFailure = const NativeVpnException(
        'stealth_handshake_timeout',
      );
      await h.controller.connect();
      await pumpEventQueue();
      expect(h.api.entriesRequests, hasLength(2));
    });

    for (final (name, location, newEndpoint) in const [
      ('location', _frankfurt02, false),
      ('endpoint', _frankfurt, true),
      ('location and endpoint', _frankfurt02, true),
    ]) {
      test('identical entries after a timeout still allow a new $name', () async {
        final h = await _twoStealthLocations();
        addTearDown(h.close);
        h.tunnel
          ..publishRefusals = true
          ..transportFailure = const NativeVpnException(
            'stealth_handshake_timeout',
          );
        await h.controller.connect();
        await pumpEventQueue();
        expect(h.tunnel.imports, [
          'device-current/frankfurt-01/198.51.100.10:51820',
          'device-current/frankfurt-01/198.51.100.10:51820',
        ]);
        expect(
          h.controller.tunnelState.messageCode,
          'stealth_handshake_timeout',
        );
        expect(h.controller.isStealthLocation(location), isTrue);
        if (newEndpoint) h.api.deviceConfiguration = _anotherEndpoint;
        await h.controller.changeLocationAndConnect(location);
        await pumpEventQueue();
        expect(h.api.registerDeviceCalls.map((c) => c.locationId), [
          _frankfurt.id,
          location.id,
        ]);
        expect(h.api.entriesRequests, hasLength(3));
        expect(
          h.tunnel.imports.last,
          'device-current/${location.id}/${h.api.deviceConfiguration.endpoint}',
        );
        expect(h.tunnel.transportConnections, [
          WireGuardTransport.stealth,
          WireGuardTransport.stealth,
        ]);
        expect(h.tunnel.wireGuardConnections, isEmpty);
      });
    }

    test(
      'new entries after a failure are asked again at the next one',
      () async {
        final h = await _stealthHarness(preference: 'stealth');
        addTearDown(h.close);
        h.tunnel.nextFingerprints.addAll(<String>[
          '1111111111111111',
          '2222222222222222',
        ]);
        h.tunnel.transportFailure = const NativeVpnException(
          'stealth_handshake_timeout',
        );
        await h.controller.connect();
        await pumpEventQueue();
        expect(h.api.entriesRequests, hasLength(2));
        h.tunnel.transportFailure = const NativeVpnException(
          'stealth_handshake_timeout',
        );
        await h.controller.connect();
        await pumpEventQueue();
        expect(h.api.entriesRequests, hasLength(3));
      },
    );

    test('entries native code no longer holds: its refusal, never a direct '
        'connection instead', () async {
      final h = await _stealthHarness(preference: 'stealth');
      addTearDown(h.close);
      h.tunnel.transportFailure = const NativeVpnException(
        'stealth_entries_unavailable',
      );
      await h.controller.connect();
      expect(h.tunnel.transportConnections, <WireGuardTransport>[
        WireGuardTransport.stealth,
      ]);
      expect(h.tunnel.wireGuardConnections, isEmpty);
      expect(h.controller.notice?.titleKey, 'notice.native.title');
      expect(h.controller.notice?.arguments['code'],
          'stealth_entries_unavailable');
      expect(h.controller.notice?.diagnosticCode,
          'WG-STEALTH · stealth_entries_unavailable');
      expect(h.controller.tunnelState.phase, VpnRuntimePhase.error);
      expect(h.controller.tunnelState.messageCode,
          'stealth_entries_unavailable');
      // The entries as known here stay: Stealth is still the choice shown.
      expect(h.controller.effectiveProtocolPreference,
          ProtocolPreference.stealth);
    });

    test('the refusal native code publishes before answering stays the '
        'error shown', () async {
      final h = await _stealthHarness(preference: 'stealth');
      addTearDown(h.close);
      h.tunnel
        ..publishRefusals = true
        ..transportFailure = const NativeVpnException(
          'stealth_entries_unavailable',
        );
      await h.controller.connect();
      expect(h.tunnel.wireGuardConnections, isEmpty);
      expect(h.tunnel.transportConnections, <WireGuardTransport>[
        WireGuardTransport.stealth,
      ]);
      expect(h.controller.notice?.titleKey, 'notice.native.title');
      expect(h.controller.notice?.arguments['code'],
          'stealth_entries_unavailable');
      expect(h.controller.tunnelState.phase, VpnRuntimePhase.error);
    });

    test('Stealth stays selected when the engine is unavailable', () async {
      final h = await _stealthHarness(
        preference: 'stealth',
        prepare: (api, tunnel) =>
            tunnel.engine = const StealthEngineStatus.unavailable(),
      );
      addTearDown(h.close);
      expect(h.controller.selectedProtocol, VpnProtocol.wireGuard);
      for (var attempt = 0; attempt < 2; attempt++) {
        await h.controller.connect();
        expect(h.api.availabilityCalls, 0);
        expect(h.api.entriesRequests, isEmpty);
        _expectStealthUnavailable(h);
      }
    });

    test('Stealth saved without the gateway cannot connect directly',
        () async {
      final preferences = _FakePreferences()..selectedProtocol = 'stealth';
      final h = await _signedInHarness(withPreferences: preferences);
      addTearDown(h.close);
      await h.controller.connect();
      expect(h.controller.effectiveProtocolPreference,
          ProtocolPreference.stealth);
      expect(h.tunnel.wireGuardConnections, isEmpty);
      expect(h.tunnel.openVpnConnections, isEmpty);
      expect(h.controller.tunnelState.phase, VpnRuntimePhase.error);
      expect(h.controller.notice?.arguments['code'],
          'stealth_preference_unavailable');
      expect(preferences.selectedProtocol, 'stealth');
    });

    test('WireGuard chosen never reads the mode', () async {
      final h = await _stealthHarness(preference: 'wireguard');
      addTearDown(h.close);
      final int startupReads = h.api.availabilityCalls;
      await h.controller.connect();
      expect(h.api.availabilityCalls, startupReads);
      expect(h.api.entriesRequests, isEmpty);
      expect(h.tunnel.wireGuardConnections, hasLength(1));
      expect(h.tunnel.transportConnections, isEmpty);
    });

    test('Stealth locations: offered, current or cached, with WireGuard',
        () async {
      final h = await _stealthHarness(
        preference: 'stealth',
        prepare: (api, tunnel) => api.availabilityAnswer = _stealthOffered(
          locations: const <String>['warsaw-01'],
        ),
      );
      addTearDown(h.close);
      const Location warsaw = Location(
        id: 'warsaw-01',
        city: 'Warsaw',
        countryCode: 'PL',
        displayName: 'Warsaw 1',
        supportedProtocols: <VpnProtocol>{VpnProtocol.wireGuard},
      );
      const Location openVpnOnly = Location(
        id: 'warsaw-01',
        city: 'Warsaw',
        countryCode: 'PL',
        displayName: 'Warsaw 1',
        supportedProtocols: <VpnProtocol>{VpnProtocol.openVpn},
      );
      await h.controller.refreshDevices();
      expect(h.controller.isStealthLocation(warsaw), isTrue);
      expect(h.controller.isStealthLocation(openVpnOnly), isFalse);
      // The device's current location, absent from location_ids.
      expect(h.controller.isStealthLocation(_frankfurt), isTrue);
      expect(h.controller.isStealthLocation(_frankfurt02), isFalse);
    });
  });

  group('stealth: a refusal already received keeps the tunnel', () {
    for (final (name, refusal) in const <(String, ApiException)>[
      (
        'a delay to wait for',
        ApiException(
          statusCode: 429,
          errorCode: 'rate_limited',
          retryAfterSeconds: 30,
        ),
      ),
      (
        'a request never sent again',
        ApiException(statusCode: 400, errorCode: 'invalid_stealth_request'),
      ),
    ]) {
      test('a change of location after $name', () async {
        final h = await _twoStealthLocations();
        addTearDown(h.close);
        h.tunnel.stateDuringStart = const VpnRuntimeState(
          phase: VpnRuntimePhase.connected,
          protocol: VpnProtocol.wireGuard,
          transport: VpnTransport.stealth,
          locationId: 'frankfurt-01',
        );
        await h.controller.connect();
        await pumpEventQueue();
        h.tunnel.keepEntries(
          'device-current',
          refreshAfter: DateTime.now().toUtc().subtract(
            const Duration(minutes: 1),
          ),
        );
        h.api.entriesAnswers.add(refusal);
        h.controller.onAppPaused();
        await h.controller.onAppResumed();
        await pumpEventQueue();
        expect(h.api.entriesRequests, hasLength(2));
        expect(h.controller.isConnected, isTrue);

        await h.controller.changeLocationAndConnect(_frankfurt02);
        await pumpEventQueue();
        expect(h.tunnel.disconnectCalls, 0);
        expect(h.controller.isConnected, isTrue);
        expect(h.controller.tunnelState.locationId, 'frankfurt-01');
        expect(
          h.controller.notice?.arguments['code'],
          'stealth_entries_unavailable',
        );
      });
    }
  });

  group('stealth: occasions to read the mode and renew the entries', () {
    test(
      'direct WireGuard replaces the previous target for background imports',
      () async {
        final h = await _twoStealthLocations();
        addTearDown(h.close);
        h.api.entriesAnswers.addAll(_lastingRefusal);
        await h.controller.connect();
        expect(
          h.controller.tunnelState.messageCode,
          'stealth_entries_unavailable',
        );
        expect(h.tunnel.imports, isEmpty);

        await h.controller.selectProtocol(VpnProtocol.wireGuard);
        h.api.deviceConfiguration = _anotherEndpoint;
        await h.controller.changeLocationAndConnect(_frankfurt02);
        expect(h.tunnel.wireGuardConnections, hasLength(1));
        h.tunnel.emitState(
          const VpnRuntimeState(
            phase: VpnRuntimePhase.connected,
            protocol: VpnProtocol.wireGuard,
            locationId: 'frankfurt-02',
          ),
        );
        await pumpEventQueue();
        await h.controller.disconnect();
        h.api.deviceListResult = _devices(
          'device-current',
          location: _frankfurt02,
        );
        await h.controller.refreshDevices();
        expect(h.controller.currentDevice?.location?.id, 'frankfurt-02');
        h.controller.onAppPaused();
        await h.controller.onAppResumed();
        await pumpEventQueue();
        expect(h.api.entriesRequests, hasLength(3));
        expect(h.tunnel.imports, isEmpty);

        // When entries are wanted again, only the new destination is eligible.
        await h.controller.selectProtocolPreference(ProtocolPreference.stealth);
        await h.controller.onAppResumed();
        await pumpEventQueue();
        expect(h.tunnel.imports, [
          'device-current/frankfurt-02/198.51.100.11:51820',
        ]);
      },
    );

    test(
      'a late response for the old peer is not imported after a direct start',
      () async {
        final h = await _twoStealthLocations();
        addTearDown(h.close);
        final pending = Completer<Object>();
        h.api.entriesAnswers.addAll([
          _stealthEntriesFor('device-current'),
          pending.future,
        ]);
        h.tunnel.transportFailure = const NativeVpnException(
          'stealth_handshake_timeout',
        );
        await h.controller.connect();
        await pumpEventQueue();
        expect(h.api.entriesRequests, hasLength(2));
        await h.controller.selectProtocol(VpnProtocol.wireGuard);
        h.api.deviceConfiguration = _anotherEndpoint;
        await h.controller.changeLocationAndConnect(_frankfurt02);
        expect(h.tunnel.wireGuardConnections, hasLength(1));
        pending.complete(_stealthEntriesFor('device-current'));
        await pumpEventQueue();
        expect(h.tunnel.imports, [
          'device-current/frankfurt-01/198.51.100.10:51820',
        ]);
      },
    );

    test('a connection proven while it starts asks due entries again, '
        'through the tunnel, after a failed request before it', () async {
      final h = await _stealthHarness(
        prepare: (api, tunnel) => tunnel.keepEntries(
          'device-current',
          refreshAfter: DateTime.now().toUtc().subtract(
            const Duration(minutes: 1),
          ),
        ),
      );
      addTearDown(h.close);
      h.api.entriesAnswers.add(
        const ApiException(statusCode: 500, errorCode: 'server_error'),
      );
      // Native code says `connected` before it answers the start.
      h.tunnel.stateDuringStart = const VpnRuntimeState(
        phase: VpnRuntimePhase.connected,
        protocol: VpnProtocol.wireGuard,
        locationId: 'frankfurt-01',
      );
      await h.controller.connect();
      await pumpEventQueue();
      expect(h.tunnel.transportConnections, <WireGuardTransport>[
        WireGuardTransport.auto,
      ]);
      expect(h.api.entriesRequests, <String>[
        'device-current',
        'device-current',
      ]);
      expect(h.tunnel.imports, hasLength(1));
    });

    test(
      'a late Retry-After still prevents a request at the new location',
      () async {
        final h = await _twoStealthLocations();
        addTearDown(h.close);
        final pending = Completer<Object>();
        h.api.entriesAnswers.addAll([
          _stealthEntriesFor('device-current'),
          pending.future,
        ]);
        h.tunnel.transportFailure = const NativeVpnException(
          'stealth_handshake_timeout',
        );
        await h.controller.connect();
        await pumpEventQueue();
        expect(h.api.entriesRequests, hasLength(2));
        h.api.deviceConfiguration = _anotherEndpoint;
        final change = h.controller.changeLocationAndConnect(_frankfurt02);
        await pumpEventQueue();
        expect(h.api.registerDeviceCalls.last.locationId, _frankfurt02.id);
        pending.complete(
          const ApiException(
            statusCode: 429,
            errorCode: 'rate_limited',
            retryAfterSeconds: 60,
          ),
        );
        await change;
        expect(h.api.entriesRequests, hasLength(2));
        expect(
          h.controller.tunnelState.messageCode,
          'stealth_entries_unavailable',
        );
        expect(h.tunnel.wireGuardConnections, isEmpty);
        expect(h.tunnel.transportConnections, [WireGuardTransport.stealth]);
      },
    );

    test('a tunnel native code started alone renews the entries kept for '
        'its location', () async {
      final h = await _stealthHarness(
        prepare: (api, tunnel) => tunnel.keepEntries(
          'device-current',
          refreshAfter: DateTime.now().toUtc().subtract(
            const Duration(minutes: 1),
          ),
        ),
      );
      addTearDown(h.close);
      expect(h.api.entriesRequests, isEmpty);
      h.tunnel.emitState(
        const VpnRuntimeState(
          phase: VpnRuntimePhase.connected,
          protocol: VpnProtocol.wireGuard,
          locationId: 'frankfurt-02',
        ),
      );
      await pumpEventQueue();
      // Another location: those entries do not serve it.
      expect(h.api.entriesRequests, isEmpty);
      h.tunnel.emitState(const VpnRuntimeState(phase: VpnRuntimePhase.idle));
      await pumpEventQueue();
      h.tunnel.emitState(
        const VpnRuntimeState(
          phase: VpnRuntimePhase.connected,
          protocol: VpnProtocol.wireGuard,
          locationId: 'frankfurt-01',
        ),
      );
      await pumpEventQueue();
      expect(h.api.entriesRequests, <String>['device-current']);
      expect(h.tunnel.imports, <String>[
        'device-current/frankfurt-01/198.51.100.10:51820',
      ]);
    });

    test('a sign-in reads whether the mode is offered at once', () async {
      final _StealthApi api = _StealthApi()
        ..loginResult = _session('session-a')
        ..profilesByToken['session-a'] = _profile('user-a')
        ..deviceListResult = _devices('device-current');
      final _FakeSessionStore store = _FakeSessionStore()
        ..deviceIds['user-a'] = 'device-current';
      final _StealthTunnel tunnel = _StealthTunnel();
      final VpnAppController controller = _controller(
        api: api,
        store: store,
        preferences: _FakePreferences(),
        tunnel: tunnel,
      );
      addTearDown(() async {
        controller.dispose();
        await tunnel.close();
      });
      await controller.initialize();
      await pumpEventQueue();
      expect(api.availabilityCalls, 0);
      expect(controller.stealthProposable, isFalse);
      expect(
        await controller.signIn(
          email: 'client@example.test',
          password: 'secret',
        ),
        isTrue,
      );
      await pumpEventQueue();
      expect(api.availabilityCalls, 1);
      expect(controller.stealthProposable, isTrue);
    });

    test('startup reads the mode once', () async {
      final h = await _stealthHarness();
      addTearDown(h.close);
      expect(h.api.availabilityCalls, 1);
    });
  });

  group('stealth: the API cannot be reached', () {
    const account = 'user-a', device = 'device-current', here = 'frankfurt-01';
    const wg = VpnProtocol.wireGuard;

    /// The device's profiles and its entries are already kept by native code
    /// when the app opens; the API then fails with [failure].
    Future<_PreparedHarness> prepared({
      required ApiFailure failure,
      ProtocolPreference preference = ProtocolPreference.automatic,
      void Function(_PreparedApi, _PreparedTunnel)? prepare,
    }) async {
      const awg = VpnProtocol.amneziaWg;
      final h = await _preparedHarness(
        profiles: {wg, awg},
        preference: preference,
        prepare: (api, tunnel) {
          tunnel
            ..keepEntries(device)
            ..cachedKeys[(account, device, here, wg)] =
                tunnel.wireGuardPublicKey
            ..cachedKeys[(account, device, here, awg)] = tunnel.amneziaKey;
          prepare?.call(api, tunnel);
        },
      );
      expect(h.tunnel.starts, isEmpty);
      expect(h.api.entriesRequests, isEmpty);
      h.api
        ..listDevicesFailure = failure
        ..registerDeviceFailure = failure;
      return h;
    }

    void expectNothingElseStarted(_PreparedHarness h, {String? reason}) {
      expect(h.tunnel.cachedConnections, isEmpty, reason: reason);
      expect(h.tunnel.transportConnections, isEmpty, reason: reason);
      expect(h.tunnel.wireGuardConnections, isEmpty, reason: reason);
      expect(h.tunnel.amneziaConnections, isEmpty, reason: reason);
      expect(h.tunnel.openVpnConnections, isEmpty, reason: reason);
    }

    test(
      'Automatic starts the prepared profile from a present network',
      () async {
        for (final reachability in const <NetworkReachability>[
          NetworkReachability.online,
          NetworkReachability.unvalidated,
        ]) {
          final h = await prepared(
            failure: const ApiNetworkException(stage: 'connect'),
          );
          h.tunnel.reachability = reachability;
          await h.controller.connect();
          expect(h.tunnel.starts, [
            (account, device, here, ProtocolPreference.automatic),
          ], reason: '$reachability');
          expect(h.tunnel.permissionCalls, greaterThan(0));
          expect(h.controller.notice, isNull, reason: '$reachability');
          expectNothingElseStarted(h, reason: '$reachability');
        }
      },
    );

    // Only without the gateway of prepared profiles: with it, a profile that
    // is ready starts before the API is asked.
    for (final preference in const <String?>[null, 'stealth']) {
      test('a defect of the client starts nothing without the API '
          '(${preference ?? 'automatic'})', () async {
        final h = await _stealthHarness(
          preference: preference,
          prepare: (api, tunnel) => tunnel.keepEntries('device-current'),
        );
        addTearDown(h.close);
        final int probes = h.tunnel.probes;
        h.api.listDevicesFailure = const ApiNetworkException(stage: 'client');
        h.api.registerDeviceFailure = const ApiNetworkException(
          stage: 'client',
        );
        await h.controller.connect();
        expect(h.tunnel.cachedConnections, isEmpty);
        expect(h.tunnel.transportConnections, isEmpty);
        expect(h.tunnel.probes, probes);
        expect(h.controller.isConnected, isFalse);
        expect(h.controller.isSignedIn, isTrue);
        expect(h.controller.notice?.messageKey, 'notice.generic.message');
      });
    }

    test('Stealth starts it through Stealth with its entries', () async {
      final h = await prepared(
        preference: ProtocolPreference.stealth,
        failure: const ApiNetworkException(stage: 'tls'),
      );
      await h.controller.connect();
      expect(h.tunnel.starts, [
        (account, device, here, ProtocolPreference.stealth),
      ]);
      expectNothingElseStarted(h);
    });

    test('Stealth cannot use a direct profile with expired entries', () async {
      final expired = DateTime.now().toUtc().subtract(const Duration(hours: 1));
      const failure = ApiNetworkException(stage: 'tls');
      final h = await prepared(
        preference: ProtocolPreference.stealth,
        failure: failure,
      );
      h.tunnel.keepEntries(
        device,
        refreshAfter: expired.subtract(const Duration(days: 1)),
        validUntil: expired,
      );
      h.api.entriesAnswers.add(failure);
      await h.controller.connect();
      expect(h.tunnel.starts, isEmpty);
      expectNothingElseStarted(h);
      expect(
        h.controller.notice?.arguments['code'],
        'stealth_entries_unavailable',
      );
      expect(
        h.controller.effectiveProtocolPreference,
        ProtocolPreference.stealth,
      );
      expect(h.preferences.selectedProtocol, 'stealth');
    });

    test('Stealth whose entries do not serve the prepared profile ends in '
        'the refusal of native code, never started as Automatic', () async {
      final h = await prepared(
        preference: ProtocolPreference.stealth,
        failure: const ApiNetworkException(stage: 'tls'),
      );
      h.tunnel
        ..publishRefusals = true
        ..cachedFailuresOnce.add(
          const NativeVpnException('stealth_entries_unavailable'),
        );
      await h.controller.connect();
      expect(h.tunnel.starts, [
        (account, device, here, ProtocolPreference.stealth),
      ]);
      expectNothingElseStarted(h);
      expect(h.controller.notice?.titleKey, 'notice.native.title');
      expect(
        h.controller.notice?.arguments['code'],
        'stealth_entries_unavailable',
      );
      expect(h.controller.tunnelState.phase, VpnRuntimePhase.error);
      expect(
        h.controller.tunnelState.messageCode,
        'stealth_entries_unavailable',
      );
    });

    // The API gave this process the destination of the profile, or never did.
    for (final (bool known, String title, String code)
        in const <(bool, String, String)>[
          (true, 'notice.native.title', 'stealth_entries_unavailable'),
          (false, 'notice.api.title', 'api_unreachable'),
        ]) {
      test('Stealth shown, entries of another location: the prepared profile '
          'never starts, not even as Automatic (known: $known)', () async {
        const failure = ApiNetworkException(stage: 'tls');
        void keepOther(_PreparedTunnel tunnel) =>
            tunnel.keepEntries(device, locationId: 'frankfurt-02');
        final h = await prepared(
          preference: ProtocolPreference.stealth,
          failure: failure,
          prepare: (api, tunnel) {
            if (known) return;
            keepOther(tunnel);
            api.hooks['attachWireGuardProfile'] = () async => throw failure;
          },
        );
        if (known) keepOther(h.tunnel);
        h.api.entriesAnswers.add(failure);
        await h.controller.connect();
        expect(h.tunnel.starts, isEmpty);
        expectNothingElseStarted(h);
        expect(h.controller.notice?.titleKey, title);
        expect(h.controller.notice?.arguments['code'], code);
        expect(
          h.controller.effectiveProtocolPreference,
          ProtocolPreference.stealth,
        );
      });
    }

    test('a start without the API renews the entries through the tunnel, '
        'once proven and at a return to the foreground', () async {
      final DateTime due = DateTime.now().toUtc().subtract(
        const Duration(minutes: 1),
      );
      const failure = ApiNetworkException(stage: 'tls');
      final h = await prepared(failure: failure);
      await h.controller.connect();
      expect(h.tunnel.starts, hasLength(1));
      // Fresh entries: nothing to ask.
      await h.controller.onAppResumed();
      await pumpEventQueue();
      expect(h.api.entriesRequests, isEmpty);
      // Past their refresh date, with the API reachable again.
      h.tunnel.keepEntries(device, refreshAfter: due);
      await h.controller.onAppResumed();
      await pumpEventQueue();
      expect(h.api.entriesRequests, <String>[device]);
      expect(h.tunnel.imports, <String>['$device/$here/198.51.100.10:51820']);

      // A new start without the API, proven while it runs.
      final h2 = await prepared(failure: failure);
      h2.tunnel
        ..keepEntries(device, refreshAfter: due)
        ..stateDuringStart = const VpnRuntimeState(
          phase: VpnRuntimePhase.connected,
          protocol: wg,
          locationId: here,
        );
      await h2.controller.connect();
      await pumpEventQueue();
      expect(h2.tunnel.starts, hasLength(1));
      expect(h2.api.entriesRequests, <String>[device]);
    });

    // Native code holds no profile it can start: the failed request is what
    // is said, with what the phone sees of its network.
    for (final (
          ProtocolPreference preference,
          NetworkReachability seen,
          String code,
          String message,
        )
        in const <(ProtocolPreference, NetworkReachability, String, String)>[
          (
            ProtocolPreference.automatic,
            NetworkReachability.online,
            'api_unreachable',
            'notice.api.message',
          ),
          (
            ProtocolPreference.stealth,
            NetworkReachability.online,
            'api_unreachable',
            'notice.api.message',
          ),
          (
            ProtocolPreference.wireGuard,
            NetworkReachability.online,
            'api_unreachable',
            'notice.apiUnreachable.stealth',
          ),
          (
            ProtocolPreference.automatic,
            NetworkReachability.offline,
            'network_offline',
            'notice.api.message',
          ),
          (
            ProtocolPreference.automatic,
            NetworkReachability.captive,
            'network_captive_portal',
            'notice.api.message',
          ),
          (
            ProtocolPreference.automatic,
            NetworkReachability.unvalidated,
            'network_unvalidated',
            'notice.api.message',
          ),
        ]) {
      test('no prepared profile, ${preference.name}, ${seen.name}: $code is '
          'said', () async {
        final h = await prepared(
          preference: preference,
          failure: const ApiNetworkException(stage: 'dns'),
        );
        h.tunnel
          ..reachability = seen
          ..cachedFailure = const NativeVpnException(
            'cached_profile_unavailable',
          );
        await h.controller.connect();
        expect(h.tunnel.starts, [(account, device, here, preference)]);
        expectNothingElseStarted(h);
        expect(h.controller.notice?.titleKey, 'notice.api.title');
        expect(h.controller.notice?.arguments['code'], code);
        expect(h.controller.notice?.messageKey, message);
        expect(
          h.controller.notice?.diagnosticCode,
          'API-NETWORK · network_unavailable/dns/${seen.wireValue}',
        );
      });
    }

    for (final preference in const [
      ProtocolPreference.automatic,
      ProtocolPreference.stealth,
    ]) {
      test('no prepared profile and a defect of the client: nothing starts '
          '(${preference.name})', () async {
        final h = await prepared(
          preference: preference,
          failure: const ApiNetworkException(stage: 'client'),
        );
        h.tunnel.cachedKeys.clear();
        final int probes = h.tunnel.probes;
        await h.controller.connect();
        expect(h.tunnel.starts, isEmpty);
        expectNothingElseStarted(h);
        expect(h.tunnel.probes, probes);
        expect(h.controller.isConnected, isFalse);
        expect(h.controller.isSignedIn, isTrue);
        expect(h.controller.notice?.messageKey, 'notice.generic.message');
      });

      test('${preference.name} refreshes entries once after a prepared '
          'timeout', () async {
        final h = await prepared(
          preference: preference,
          failure: const ApiNetworkException(stage: 'connect'),
        );
        h.tunnel
          ..publishRefusals = true
          ..cachedFailure = const NativeVpnException(
            'stealth_handshake_timeout',
          );
        for (var attempt = 1; attempt <= 2; attempt++) {
          await h.controller.connect();
          await pumpEventQueue();
          expect(
            h.tunnel.starts,
            List.filled(attempt, (account, device, here, preference)),
          );
          expect(
            h.controller.tunnelState.messageCode,
            'stealth_handshake_timeout',
          );
          expect(h.api.entriesRequests, [device]);
          expect(h.tunnel.imports, ['$device/$here/198.51.100.10:51820']);
          expectNothingElseStarted(h);
        }
      });
    }

    test('a native failure of the prepared start shows its own '
        'notice', () async {
      final h = await prepared(failure: const ApiNetworkException());
      h.tunnel.cachedFailure = const NativeVpnException(
        'stealth_handshake_timeout',
      );
      h.api.entriesAnswers.add(const ApiNetworkException());
      await h.controller.connect();
      await pumpEventQueue();
      expect(h.api.entriesRequests, [device]);
      expect(h.tunnel.imports, isEmpty);
      expect(h.tunnel.starts, hasLength(1));
      expect(
        h.controller.notice?.arguments['code'],
        'stealth_handshake_timeout',
      );
      expect(h.controller.tunnelState.phase, VpnRuntimePhase.error);
    });

    // As above, only without the gateway of prepared profiles.
    test('offline, a captive portal, a network without Internet: no cached '
        'start, the network is said', () async {
      for (final (reachability, code) in const [
        (NetworkReachability.offline, 'network_offline'),
        (NetworkReachability.captive, 'network_captive_portal'),
      ]) {
        final h = await _stealthHarness(
          prepare: (api, tunnel) => tunnel.keepEntries('device-current'),
        );
        h.tunnel.reachability = reachability;
        h.api.listDevicesFailure = const ApiNetworkException(stage: 'dns');
        await h.controller.connect();
        expect(h.tunnel.cachedConnections, isEmpty, reason: code);
        expect(h.controller.notice?.arguments['code'], code);
        expect(
          h.controller.notice?.diagnosticCode,
          'API-NETWORK · network_unavailable/dns/${reachability.wireValue}',
        );
        await h.close();
      }
      // Without entries, an unvalidated network has no cached start either.
      final h = await _stealthHarness(
        prepare: (api, tunnel) =>
            api.availabilityAnswer = const StealthAvailability.unavailable(),
      );
      addTearDown(h.close);
      h.tunnel.reachability = NetworkReachability.unvalidated;
      h.api.listDevicesFailure = const ApiNetworkException();
      await h.controller.connect();
      expect(h.tunnel.cachedConnections, isEmpty);
      expect(h.controller.notice?.arguments['code'], 'network_unvalidated');
    });

    test('Automatic without the mode on offer never starts from the cache',
        () async {
      final h = await _stealthHarness(
        prepare: (api, tunnel) =>
            api.availabilityAnswer = const StealthAvailability.unavailable(),
      );
      addTearDown(h.close);
      h.api.listDevicesFailure = const ApiNetworkException();
      await h.controller.connect();
      expect(h.tunnel.cachedConnections, isEmpty);
      expect(h.controller.notice?.arguments['code'], 'api_unreachable');
      expect(h.controller.notice?.messageKey, 'notice.api.message');
    });

    test('WireGuard chosen while the mode is offered: advice to choose '
        'Automatic or Stealth, no cached start', () async {
      final h = await _stealthHarness(preference: 'wireguard');
      addTearDown(h.close);
      h.tunnel.keepEntries('device-current');
      h.api.listDevicesFailure = const ApiNetworkException();
      await h.controller.connect();
      expect(h.tunnel.cachedConnections, isEmpty);
      expect(h.controller.notice?.arguments['code'], 'api_unreachable');
      expect(h.controller.notice?.messageKey, 'notice.apiUnreachable.stealth');
    });

    // The advice is given only where Automatic or Stealth could start
    // without the API: WireGuard chosen, a failure of the network itself,
    // and entries this device keeps for the location chosen. The mode
    // offered by the API alone is not enough, and OpenVPN never starts from
    // the cache.
    for (final (
          String name,
          String preference,
          String? entriesAt,
          ApiFailure failure,
        )
        in const <(String, String, String?, ApiFailure)>[
          ('without entries', 'wireguard', null, ApiNetworkException()),
          (
            'with entries for another location',
            'wireguard',
            'frankfurt-02',
            ApiNetworkException(),
          ),
          ('OpenVPN chosen', 'openvpn', 'frankfurt-01', ApiNetworkException()),
          (
            'a redirection from a validated network',
            'wireguard',
            'frankfurt-01',
            ApiException(statusCode: 302, errorCode: 'api_error'),
          ),
        ]) {
      test('the mode offered, $name: no advice to choose Automatic or '
          'Stealth', () async {
        final h = await _stealthHarness(preference: preference);
        addTearDown(h.close);
        if (entriesAt != null) {
          h.tunnel.keepEntries('device-current', locationId: entriesAt);
        }
        expect(h.controller.stealthProposable, isTrue);
        expect(h.controller.selectedLocation?.id, 'frankfurt-01');
        h.api.listDevicesFailure = failure;
        await h.controller.connect();
        expect(h.tunnel.cachedConnections, isEmpty);
        expect(h.controller.notice?.arguments['code'], 'api_unreachable');
        expect(h.controller.notice?.messageKey, 'notice.api.message');
      });
    }

    test('another API notice gives the advice on the same terms', () async {
      final h = await _stealthHarness(preference: 'wireguard');
      addTearDown(h.close);
      h.api.locationsFailure = const ApiNetworkException();
      await h.controller.refreshLocations();
      await pumpEventQueue();
      expect(h.controller.notice?.arguments['code'], 'api_unreachable');
      expect(h.controller.notice?.messageKey, 'notice.api.message');

      h.controller.clearNotice();
      h.tunnel.keepEntries('device-current');
      await h.controller.refreshLocations();
      await pumpEventQueue();
      expect(h.controller.notice?.arguments['code'], 'api_unreachable');
      expect(h.controller.notice?.messageKey, 'notice.apiUnreachable.stealth');
    });

    test('a failed or unknown probe keeps the current message', () async {
      for (final Object answer in <Object>[
        NetworkReachability.unknown,
        const NativeVpnException('native_bridge_unavailable'),
      ]) {
        final h = await _stealthHarness();
        h.tunnel.reachability = answer;
        h.api.listDevicesFailure = const ApiNetworkException(stage: 'dns');
        await h.controller.connect();
        expect(h.controller.notice?.arguments['code'], 'network_unavailable');
        expect(h.controller.notice?.diagnosticCode,
            'API-NETWORK · network_unavailable/dns');
        await h.close();
      }
    });

    test('a server answer is never probed; a redirection is', () async {
      final h = await _stealthHarness();
      addTearDown(h.close);
      h.api.listDevicesFailure = const ApiException(
        statusCode: 500,
        errorCode: 'server_error',
      );
      await h.controller.connect();
      expect(h.tunnel.probes, 0);
      expect(h.controller.notice?.arguments['code'], 'server_error');
      h.tunnel.reachability = NetworkReachability.captive;
      h.api.listDevicesFailure = const ApiException(
        statusCode: 302,
        errorCode: 'api_error',
      );
      await h.controller.connect();
      expect(h.tunnel.probes, 1);
      expect(h.controller.notice?.arguments['code'], 'network_captive_portal');
      expect(h.controller.notice?.diagnosticCode,
          'API-HTTP-302 · api_error/captive');
    });

    test('other API notices are told again once the probe answers', () async {
      final h = await _stealthHarness();
      addTearDown(h.close);
      h.tunnel.reachability = NetworkReachability.offline;
      h.api.locationsFailure = const ApiNetworkException();
      await h.controller.refreshLocations();
      // At once, as before; then refined, recorded once.
      await pumpEventQueue();
      expect(h.controller.notice?.arguments['code'], 'network_offline');
      expect(h.controller.notice?.diagnosticCode,
          'API-NETWORK · network_unavailable/offline');
      // The refined notice is still that failure's: the next read that
      // succeeds withdraws it.
      h.api.locationsFailure = null;
      await h.controller.refreshLocations();
      expect(h.controller.notice, isNull);
    });

    test('a tunnel of this app running: no probe, the current message',
        () async {
      final h = await _stealthHarness();
      addTearDown(h.close);
      h.tunnel.emitConnected(VpnProtocol.wireGuard);
      await pumpEventQueue();
      h.api.locationsFailure = const ApiNetworkException();
      await h.controller.refreshLocations();
      await pumpEventQueue();
      expect(h.tunnel.probes, 0);
      expect(h.controller.notice?.arguments['code'], 'network_unavailable');
    });
  });
}
