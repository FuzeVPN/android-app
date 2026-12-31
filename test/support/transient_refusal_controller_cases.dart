part of '../app_controller_test.dart';

/// What fails for a moment only is asked again, a few times, by the app
/// itself: a request the network drops just after a tunnel stopped, and a
/// request the API refuses while another one ends. Everything else is shown
/// at once.
void transientRefusalControllerTests() {
  const wg = VpnProtocol.wireGuard;
  const awg = VpnProtocol.amneziaWg;
  const ovpn = VpnProtocol.openVpn;
  const device = 'device-current';
  const dropped = ApiNetworkException(stage: 'http', family: 'ipv4');

  // Another change of the account holds the lock of its devices.
  const accountBusy = ApiException(
    statusCode: 409,
    errorCode: 'account_changed_concurrently',
  );
  // Another request holds the list of the node.
  const nodeBusy = ApiException(
    statusCode: 503,
    errorCode: 'node_unavailable',
    retryAfterSeconds: 2,
  );
  // The node has not confirmed the profile yet.
  const profilePending = ApiException(
    statusCode: 409,
    errorCode: 'openvpn_operation_pending',
    retryAfterSeconds: 3,
  );
  // One of the two nodes has not confirmed its list yet.
  const unready = ApiException(
    statusCode: 503,
    errorCode: 'target_unavailable',
  );

  /// Every request that changes this device or one of its profiles, with the
  /// connection that sends it.
  final requests =
      <
        String,
        ({
          String hook,
          ProtocolPreference preference,
          Set<VpnProtocol> profiles,
          bool change,
          OpenVpnCertificatePhase certificate,
          List<ApiException> refusals,
        })
      >{
        'WireGuard registration of a move': (
          hook: 'registerDevice',
          preference: ProtocolPreference.wireGuard,
          profiles: const {wg},
          change: true,
          certificate: OpenVpnCertificatePhase.missing,
          refusals: const [accountBusy, nodeBusy],
        ),
        'WireGuard registration of a new device': (
          hook: 'registerDevice',
          preference: ProtocolPreference.openVpn,
          profiles: const {},
          change: false,
          certificate: OpenVpnCertificatePhase.missing,
          refusals: const [accountBusy, nodeBusy],
        ),
        'WireGuard attachment': (
          hook: 'attachWireGuardProfile',
          preference: ProtocolPreference.openVpn,
          profiles: const {awg},
          change: false,
          certificate: OpenVpnCertificatePhase.missing,
          refusals: const [accountBusy, nodeBusy],
        ),
        'AmneziaWG creation': (
          hook: 'createAmneziaDevice',
          preference: ProtocolPreference.amneziaWg,
          profiles: const {},
          change: false,
          certificate: OpenVpnCertificatePhase.missing,
          refusals: const [accountBusy, nodeBusy],
        ),
        'AmneziaWG attachment': (
          hook: 'attachAmneziaProfile',
          preference: ProtocolPreference.amneziaWg,
          profiles: const {wg},
          change: false,
          certificate: OpenVpnCertificatePhase.missing,
          refusals: const [accountBusy, nodeBusy],
        ),
        'AmneziaWG release before a move': (
          hook: 'revokeAmneziaProfile',
          preference: ProtocolPreference.amneziaWg,
          profiles: const {wg, awg},
          change: true,
          certificate: OpenVpnCertificatePhase.missing,
          refusals: const [accountBusy, nodeBusy],
        ),
        'OpenVPN release before a WireGuard move': (
          hook: 'revokeOpenVpnProfile',
          preference: ProtocolPreference.wireGuard,
          profiles: const {wg, ovpn},
          change: true,
          certificate: OpenVpnCertificatePhase.valid,
          refusals: const [accountBusy, profilePending],
        ),
        'OpenVPN migration': (
          hook: 'startLocationMigration',
          preference: ProtocolPreference.openVpn,
          profiles: const {wg, ovpn},
          change: true,
          certificate: OpenVpnCertificatePhase.valid,
          refusals: const [accountBusy, unready],
        ),
        'OpenVPN profile creation': (
          hook: 'createOpenVpnProfile',
          preference: ProtocolPreference.openVpn,
          profiles: const {wg},
          change: false,
          certificate: OpenVpnCertificatePhase.missing,
          refusals: const [accountBusy, profilePending],
        ),
        'OpenVPN profile renewal': (
          hook: 'renewOpenVpnProfile',
          preference: ProtocolPreference.openVpn,
          profiles: const {wg, ovpn},
          change: false,
          certificate: OpenVpnCertificatePhase.expired,
          refusals: const [accountBusy, profilePending],
        ),
      };

  Future<_DeviceHarness> harness(String request, List<Duration> pauses) {
    final scenario = requests[request]!;
    return _deviceHarness(
      preference: scenario.preference,
      profiles: scenario.profiles,
      registered: scenario.profiles.isNotEmpty,
      migrationDelay: (pause) async => pauses.add(pause),
      prepare: (server, tunnel) {
        // Without the background preparation of AmneziaWG, which would send
        // some of these requests itself.
        if (scenario.preference == ProtocolPreference.openVpn &&
            !scenario.profiles.contains(awg)) {
          server.locationsResult = const [_frankfurt, _frankfurt02];
        }
        server.openVpnActivation = _openVpnActivation(device);
        // The background preparation left this request to the connection.
        server.hooks['registerDevice'] = server.hooks[scenario.hook] =
            () async => throw dropped;
        tunnel.openVpnCertificateStatus = OpenVpnCertificateStatus(
          phase: scenario.certificate,
          notAfter: scenario.certificate == OpenVpnCertificatePhase.missing
              ? null
              : DateTime.utc(2027),
          renewalPending: false,
        );
      },
    );
  }

  /// Runs the connection of [request], each of whose sendings throws what
  /// [answers] still holds.
  Future<int> connectWith(
    _DeviceHarness h,
    String request,
    List<ApiFailure> answers,
  ) async {
    final scenario = requests[request]!;
    var sent = 0;
    h.server.hooks.remove('registerDevice');
    h.server.hooks[scenario.hook] = () async {
      sent++;
      if (answers.isNotEmpty) throw answers.removeAt(0);
    };
    if (scenario.change) {
      await h.controller.changeLocationAndConnect(
        h.controller.locations.firstWhere((item) => item.id == 'frankfurt-02'),
      );
    } else {
      await h.controller.connect();
    }
    final asked = sent;
    await pumpEventQueue();
    return asked;
  }

  void expectStarted(_DeviceHarness h, String request) {
    expect(h.controller.notice, isNull);
    expect(h.server.deviceListResult.devices, hasLength(1));
    expect(
      h.controller.isConnected || h.tunnel.openVpnConnections.length == 1,
      isTrue,
    );
    expect(
      h.server.at.id,
      requests[request]!.change ? 'frankfurt-02' : 'frankfurt-01',
    );
  }

  group('A refusal that holds for a moment', () {
    for (final MapEntry(key: request, value: scenario) in requests.entries) {
      for (final refusal in scenario.refusals) {
        test('$request: ${refusal.code} is asked again', () async {
          final pauses = <Duration>[];
          final h = await harness(request, pauses);
          pauses.clear();
          final plain = await connectWith(
            await harness(request, []),
            request,
            [],
          );
          final sent = await connectWith(h, request, [refusal]);
          expect(sent, plain + 1);
          expect(
            pauses.first,
            refusal.retryAfterSeconds != null
                ? Duration(seconds: refusal.retryAfterSeconds!)
                : isIn(const [
                    Duration(milliseconds: 400),
                    Duration(seconds: 2),
                  ]),
          );
          expectStarted(h, request);
        });
      }

      test('$request: a refusal that lasts is shown after two more '
          'requests', () async {
        final pauses = <Duration>[];
        final h = await harness(request, pauses);
        pauses.clear();
        // The move refused for its two nodes has another way out, tested with
        // the moves.
        final refusal = scenario.refusals.first;
        final sent = await connectWith(
          h,
          request,
          List.filled(9, refusal, growable: true),
        );
        expect(sent, 3);
        expect(pauses, hasLength(2));
        expect(h.controller.notice?.messageKey, 'notice.retryLater');
        expect(h.controller.isConnecting, isFalse);
        expect(h.controller.isConnected, isFalse);
        expect(h.tunnel.openVpnConnections, isEmpty);
      });

      test('$request: a long delay is shown, not waited for', () async {
        final pauses = <Duration>[];
        final h = await harness(request, pauses);
        pauses.clear();
        final sent = await connectWith(h, request, [
          const ApiException(
            statusCode: 503,
            errorCode: 'node_unavailable',
            retryAfterSeconds: 90,
          ),
        ]);
        expect(sent, 1);
        expect(pauses, isEmpty);
        expect(h.controller.isConnected, isFalse);
        expect(h.tunnel.openVpnConnections, isEmpty);
      });
    }

    // A request that only reads changes nothing, and counts in no quota:
    // whatever the API or its relay answered for a moment, without a delay,
    // it is asked again too.
    for (final refusal in const [
      accountBusy,
      ApiException(statusCode: 429, errorCode: 'rate_limited'),
      ApiException(statusCode: 500, errorCode: 'server_error'),
      ApiException(statusCode: 502, errorCode: 'api_error'),
      ApiException(statusCode: 503, errorCode: 'service_unavailable'),
      ApiException(statusCode: 504, errorCode: 'api_error'),
    ]) {
      final reason = '(${refusal.statusCode} ${refusal.code})';

      test('the device list of a connection is asked for again '
          '$reason', () async {
        final pauses = <Duration>[];
        final h = await harness('OpenVPN profile creation', pauses);
        pauses.clear();
        var reads = 0;
        h.server.hooks['listDevices'] = () async {
          if (reads++ < 2) throw refusal;
        };
        await connectWith(h, 'OpenVPN profile creation', []);
        expect(reads, greaterThan(2));
        expect(pauses, const [
          Duration(milliseconds: 400),
          Duration(milliseconds: 1200),
        ]);
        expectStarted(h, 'OpenVPN profile creation');
      });

      test('the catalogue of a connection is asked for again '
          '$reason', () async {
        final h = await harness('AmneziaWG attachment', []);
        var reads = 0;
        h.server.hooks['locations'] = () async {
          if (reads++ == 0) throw refusal;
        };
        await connectWith(h, 'AmneziaWG attachment', []);
        expect(reads, 2);
        expectStarted(h, 'AmneziaWG attachment');
      });

      test('an AmneziaWG profile its server prepares is asked for again '
          '$reason', () async {
        final h = await harness('AmneziaWG attachment', []);
        h.server.enrolmentResult = _amneziaProfile(activating: true);
        var reads = 0;
        h.server.hooks['getAmneziaProfile'] = () async {
          if (reads++ == 0) throw refusal;
        };
        await connectWith(h, 'AmneziaWG attachment', []);
        expect(reads, 2);
        expectStarted(h, 'AmneziaWG attachment');
      });

      test('a migration under way is asked for again $reason', () async {
        final h = await _heldMigrationHarness(
          const VpnRuntimeState(
            phase: VpnRuntimePhase.connected,
            protocol: ovpn,
          ),
        );
        var reads = 0;
        h.api.hooks['getLocationMigration'] = () async {
          if (reads++ == 0) throw refusal;
        };
        h.tunnel.emitState(const VpnRuntimeState(phase: VpnRuntimePhase.idle));
        await pumpEventQueue();
        expect(reads, 2);
        _expectHeldMigrationFollowed(h);
      });
    }

    // The API counts each of them in its hourly limit before it answers so.
    for (final request in [
      'OpenVPN profile creation',
      'OpenVPN profile renewal',
    ]) {
      test('$request: a failure of the API without a delay is shown at '
          'once', () async {
        final h = await harness(request, []);
        expect(
          await connectWith(h, request, [
            const ApiException(
              statusCode: 503,
              errorCode: 'openvpn_signer_unavailable',
            ),
          ]),
          1,
        );
        expect(h.tunnel.openVpnConnections, isEmpty);
        expect(
          h.controller.notice?.arguments['code'],
          'openvpn_signer_unavailable',
        );
      });
    }

    for (final current in [true, false]) {
      test('the removal of ${current ? 'this device' : 'another one'} is asked '
          'for again', () async {
        final h = await harness('OpenVPN migration', []);
        final id = current ? device : 'device-other';
        if (!current) {
          h.server
            ..others.add(
              VpnDevice(
                deviceId: id,
                name: 'Other',
                location: _frankfurt,
                createdAt: null,
                profiles: const [],
              ),
            )
            ..updateDevices();
          await h.controller.refreshDevices();
        }
        var sent = 0;
        h.server.hooks['revokeDevice'] = () async {
          if (sent++ == 0) throw profilePending;
        };
        expect(
          await h.controller.revokeDevice(
            h.controller.deviceList.devices.firstWhere(
              (item) => item.deviceId == id,
            ),
          ),
          isTrue,
        );
        expect(sent, 2);
        expect(h.controller.currentDeviceId, current ? null : device);
      });
    }

    test('a certificate request repeated for its node keeps its CSR', () async {
      for (final request in [
        'OpenVPN profile creation',
        'OpenVPN profile renewal',
      ]) {
        final h = await harness(request, []);
        await connectWith(h, request, [profilePending, profilePending]);
        expectStarted(h, request);
        // The hook refuses before the fake server records the request.
        expect(h.tunnel.openVpnCsrCalls, hasLength(1));
      }
    });

    test('cancelled during the pause, nothing more is sent', () async {
      final waiting = Completer<void>(), release = Completer<void>();
      final h = await _deviceHarness(
        preference: ProtocolPreference.openVpn,
        profiles: const {wg},
        migrationDelay: (_) {
          if (!waiting.isCompleted) waiting.complete();
          return release.future;
        },
        prepare: (server, _) {
          server
            ..locationsResult = const [_frankfurt, _frankfurt02]
            ..openVpnActivation = _openVpnActivation(device);
        },
      );
      var sent = 0;
      h.server.hooks['createOpenVpnProfile'] = () async {
        sent++;
        throw profilePending;
      };
      final connecting = h.controller.connect();
      await waiting.future.timeout(const Duration(seconds: 2));
      expect(h.controller.canCancelConnectionAttempt, isTrue);
      await h.controller.cancelConnectionAttempt();
      expect(h.controller.isConnecting, isFalse);
      release.complete();
      await connecting;
      await pumpEventQueue();
      expect(sent, 1);
      expect(h.controller.notice, isNull);
      expect(h.tunnel.openVpnConnections, isEmpty);
    });

    test('the background preparation is planned again after it', () async {
      final planned = <Duration>[];
      var refusals = 3;
      final h = await runZoned(
        () => _deviceHarness(
          profiles: const {wg},
          prepare: (server, tunnel) {
            tunnel.cachedKeys.clear();
            server.hooks['registerDevice'] = () async {
              if (refusals-- > 0) throw accountBusy;
            };
            server.hooks['attachWireGuardProfile'] =
                server.hooks['registerDevice']!;
          },
        ),
        zoneSpecification: ZoneSpecification(
          createTimer: (self, parent, zone, duration, run) {
            final waits = duration >= const Duration(seconds: 1);
            if (waits) planned.add(duration);
            return parent.createTimer(
              zone,
              waits ? Duration.zero : duration,
              run,
            );
          },
        ),
      );
      await pumpEventQueue();
      // The first one bounds the wait for the startup catalogue.
      expect(planned, const [Duration(seconds: 5), Duration(seconds: 30)]);
      expect(refusals, lessThan(0));
      expect(h.tunnel.cachedKeys.keys.map((key) => key.$4), contains(wg));
    });
  });

  group('The first request after a tunnel stopped', () {
    Future<_RestoredHarness> connectedHarness(
      VpnProtocol protocol,
      List<Duration> pauses,
    ) async {
      final h = await _restoredHarness(
        events: <String>[],
        migrationDelay: (pause) async => pauses.add(pause),
        prepare: (api, store, tunnel) => tunnel.state = VpnRuntimeState(
          phase: VpnRuntimePhase.connected,
          protocol: protocol,
        ),
      );
      addTearDown(h.close);
      expect(h.controller.isConnected, isTrue);
      return h;
    }

    for (final (outcome, removed) in [
      ('dropped before the API', false),
      ('applied, with its answer lost', true),
    ]) {
      test('a removal of this device $outcome ends all the same', () async {
        final pauses = <Duration>[];
        final h = await connectedHarness(wg, pauses);
        var sent = 0;
        h.api.hooks['revokeDevice'] = () async {
          expect(h.tunnel.disconnectCalls, 1);
          if (sent++ == 0) throw dropped;
          h.api.deviceListResult = const DeviceList(limit: 2, devices: []);
          if (removed) {
            throw const ApiException(statusCode: 404, errorCode: 'not_found');
          }
        };
        expect(
          await h.controller.revokeDevice(h.controller.currentDevice!),
          isTrue,
        );
        expect(sent, 2);
        expect(pauses, const [Duration(milliseconds: 400)]);
        expect(h.controller.currentDeviceId, isNull);
        expect(h.store.deviceIds, isEmpty);
        expect(h.controller.notice?.arguments['code'], 'device_revoked');
      });
    }

    test('a removal refused as unknown at once is still a failure', () async {
      final h = await connectedHarness(wg, []);
      h.api.revokeDeviceFailure = const ApiException(
        statusCode: 404,
        errorCode: 'not_found',
      );
      expect(
        await h.controller.revokeDevice(h.controller.currentDevice!),
        isFalse,
      );
      expect(h.api.revokeDeviceIds, hasLength(1));
      expect(h.controller.currentDeviceId, device);
    });

    test('the removal of AmneziaWG reads the devices again', () async {
      final h = await _deviceHarness(preference: ProtocolPreference.amneziaWg);
      await h.controller.connect();
      await pumpEventQueue();
      expect(h.controller.isConnected, isTrue);
      await h.controller.disconnect();
      var reads = 0;
      h.server.hooks['listDevices'] = () async {
        if (reads++ == 0) throw dropped;
      };
      expect(await h.controller.revokeAmneziaProfile(), isTrue);
      expect(h.server.profiles, isNot(contains(awg)));
      expect(h.controller.notice?.kind, AppNoticeKind.success);
    });

    test('the OpenVPN release of a reconnection is sent again', () async {
      final h = await harness('OpenVPN release before a WireGuard move', []);
      h.controller.tunnelState = h.tunnel.state = const VpnRuntimeState(
        phase: VpnRuntimePhase.connected,
        protocol: ovpn,
        locationId: 'frankfurt-01',
      );
      expect(
        await connectWith(h, 'OpenVPN release before a WireGuard move', [
          dropped,
        ]),
        2,
      );
      expectStarted(h, 'OpenVPN release before a WireGuard move');
    });

    test('a blocked migration a connection reads again is followed', () async {
      final h = await _restoredHarness(
        events: [],
        migrationDelay: (_) async {},
        preferences: _FakePreferences()
          ..selectedLocation = _frankfurt02.id
          ..selectedProtocol = 'openvpn',
        prepare: (api, store, tunnel) {
          tunnel.state = const VpnRuntimeState(
            phase: VpnRuntimePhase.connected,
            protocol: ovpn,
          );
          store.migrations['user-a/$device'] = _locationMigration(
            status: LocationMigrationStatus.blocked,
          );
          api
            ..locationsResult = const [_frankfurt, _frankfurt02]
            ..deviceListResult = _devices(device)
            ..deviceConfiguration = _wireGuardConfigurationFor(device)
            ..openVpnActivation = _openVpnActivation(device)
            ..migrationPollResults.add(
              _locationMigration(status: LocationMigrationStatus.ready),
            );
        },
      );
      addTearDown(h.close);
      var reads = 0;
      h.api.hooks['getLocationMigration'] = () async {
        if (reads++ == 0) throw dropped;
        h.api.deviceListResult = _devices(device, location: _frankfurt02);
      };
      await h.controller.connect();
      await pumpEventQueue();
      expect(reads, 2);
      expect(h.controller.notice, isNull);
      expect(h.controller.locationMigration, isNull);
      expect(h.tunnel.openVpnConnections, hasLength(1));
    });

    test('a migration asked for just after the stop is sent again', () async {
      final h = await harness('OpenVPN migration', []);
      h.controller.tunnelState = h.tunnel.state = const VpnRuntimeState(
        phase: VpnRuntimePhase.connected,
        protocol: ovpn,
        locationId: 'frankfurt-01',
      );
      expect(await connectWith(h, 'OpenVPN migration', [dropped]), 2);
      expectStarted(h, 'OpenVPN migration');
      expect(h.server.revokeOpenVpnProfileIds, isEmpty);
    });
  });

  group('A held migration whose first read is lost', () {
    const running = VpnRuntimeState(
      phase: VpnRuntimePhase.connected,
      protocol: ovpn,
    );

    for (final (name, act)
        in <(String, Future<void> Function(_RestoredHarness))>[
          ('Disconnect', (h) => h.controller.requestUserDisconnect()),
          ('Resume the change', (h) => h.controller.resumeLocationMigration()),
          (
            'a stop outside the app',
            (h) async => h.tunnel.emitState(
              const VpnRuntimeState(phase: VpnRuntimePhase.idle),
            ),
          ),
        ]) {
      test('after $name, it is read again and followed to its end', () async {
        final h = await _heldMigrationHarness(running);
        h.tunnel.systemProtection = const SystemVpnProtection(
          alwaysOn: false,
          lockdown: false,
        );
        var reads = 0;
        h.api.hooks['getLocationMigration'] = () async {
          if (reads++ == 0) throw dropped;
        };
        await act(h);
        await pumpEventQueue();
        expect(reads, 2);
        _expectHeldMigrationFollowed(h);
        expect(h.controller.notice, isNull);
      });
    }

    test('without a network, the return to the app follows it', () async {
      final h = await _heldMigrationHarness(running);
      h.api.hooks['getLocationMigration'] = () async => throw dropped;
      h.tunnel.emitState(const VpnRuntimeState(phase: VpnRuntimePhase.idle));
      await pumpEventQueue();
      expect(h.controller.isLocationMigrationPending, isTrue);
      expect(h.controller.isConnecting, isFalse);
      expect(h.controller.notice?.arguments['code'], 'network_unavailable');
      h.api.hooks.remove('getLocationMigration');
      h.controller.onAppPaused();
      await h.controller.onAppResumed();
      await pumpEventQueue();
      _expectHeldMigrationFollowed(h);
      expect(h.controller.notice, isNull);
    });

    // The connection that asked for the move follows it itself: ended by a
    // lost read, it leaves the same follow behind.
    test('lost by the connection that waits for it, the return to the app '
        'follows it', () async {
      final h = await _restoredHarness(
        events: <String>[],
        migrationDelay: (_) async {},
        preferences: _FakePreferences()
          ..selectedLocation = _frankfurt.id
          ..selectedProtocol = ProtocolPreference.openVpn.storageValue,
        prepare: (api, store, tunnel) => api
          ..locationsResult = const [_frankfurt, _frankfurt02]
          ..deviceConfiguration = _wireGuardConfigurationFor(device)
          ..openVpnActivation = _openVpnActivation(device)
          ..migrationStartResult = _locationMigration(
            status: LocationMigrationStatus.draining,
          ),
      );
      addTearDown(h.close);
      h.api.hooks['getLocationMigration'] = () async =>
          throw const ApiNetworkException(code: 'network_timeout');
      await h.controller.changeLocationAndConnect(_frankfurt02);
      await pumpEventQueue();
      expect(h.api.startMigrationCalls, hasLength(1));
      expect(h.controller.isLocationMigrationPending, isTrue);
      expect(h.controller.isConnecting, isFalse);
      expect(h.controller.notice?.arguments['code'], 'network_unavailable');
      expect(h.api.migrationPollCalls, isEmpty);

      h.api.hooks.remove('getLocationMigration');
      h.api
        ..deviceListResult = _devices(device, location: _frankfurt02)
        ..migrationPollResults.add(
          _locationMigration(status: LocationMigrationStatus.ready),
        );
      h.controller.onAppPaused();
      await h.controller.onAppResumed();
      await pumpEventQueue();
      _expectHeldMigrationFollowed(h);
      expect(h.controller.notice, isNull);
    });

    test('a refusal that lasts is not asked again on return', () async {
      final h = await _heldMigrationHarness(running);
      var reads = 0;
      h.api.hooks['getLocationMigration'] = () async {
        reads++;
        throw const ApiException(statusCode: 500, errorCode: 'server_error');
      };
      h.tunnel.emitState(const VpnRuntimeState(phase: VpnRuntimePhase.idle));
      await pumpEventQueue();
      h.controller.onAppPaused();
      await h.controller.onAppResumed();
      await pumpEventQueue();
      expect(reads, 3);
      expect(h.controller.isLocationMigrationPending, isTrue);
    });
  });
}
