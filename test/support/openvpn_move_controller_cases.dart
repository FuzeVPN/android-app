part of '../app_controller_test.dart';

/// The API moves a device with an OpenVPN or an AmneziaWG profile only while
/// the server it leaves is ready too: one that is down or in maintenance held
/// its devices, whatever the destination. It refuses the same move once the
/// OpenVPN certificate has expired. The device then moves as the API allows
/// without a migration: its OpenVPN profile is revoked, the same WireGuard key
/// is registered at the destination, and a new profile is made there.
void openVpnMoveControllerTests() {
  const wg = VpnProtocol.wireGuard;
  const ovpn = VpnProtocol.openVpn;
  const device = 'device-current';
  const unready = ApiException(
    statusCode: 503,
    errorCode: 'target_unavailable',
  );
  const blocked = ApiException(
    statusCode: 409,
    errorCode: 'location_migration_blocked',
  );

  /// Settled at Frankfurt 1 with both profiles. A certificate the API issues
  /// makes its profile exist there, and locks the device to its location. The
  /// signer gives back the certificate it made for the same server and CSR,
  /// and the API refuses the one a revocation reached.
  Future<_DeviceHarness> moveHarness({
    ProtocolPreference preference = ProtocolPreference.openVpn,
    Set<VpnProtocol> profiles = const {wg, ovpn},
    ApiFailure? refusal,
    List<Duration>? pauses,
    Duration Function()? clock,
    _FakeSessionStore? store,
    void Function(_DeviceServer, _NodeTunnel)? prepare,
  }) => _deviceHarness(
    preference: preference,
    profiles: profiles,
    migrationDelay: (pause) async => pauses?.add(pause),
    storageClock: clock,
    withStore: store,
    prepare: (server, tunnel) {
      final revoked = <(String, String)>{};
      server
        ..openVpnActivation = _openVpnActivation(device)
        ..startMigrationFailure = refusal
        // Without AmneziaWG at either end: the subject is OpenVPN.
        ..locationsResult = [
          if (preference == ProtocolPreference.amneziaWg)
            ...server.locationsResult
          else ...const [_frankfurt, _frankfurt02],
        ]
        ..hooks['createOpenVpnProfile'] = () async {
          if (server.createOpenVpnFailure != null) return;
          if (revoked.contains((server.at.id, tunnel.openVpnCsr))) {
            throw const ApiException(
              statusCode: 503,
              errorCode: 'openvpn_signer_invalid_response',
            );
          }
          server.profiles.add(ovpn);
          server.updateDevices();
        }
        ..hooks['renewOpenVpnProfile'] = () async {
          if (!server.profiles.contains(ovpn)) {
            throw const ApiException(statusCode: 404, errorCode: 'not_found');
          }
        }
        ..hooks['revokeOpenVpnProfile'] = () async {
          if (server.revokeOpenVpnProfileFailure != null) return;
          if (server.profiles.remove(ovpn)) {
            revoked.add((server.at.id, tunnel.openVpnCsr));
            server.updateDevices();
          }
        };
      // Native code keeps a certificate through a migration, and refuses
      // another one for it.
      tunnel.hooks['connectOpenVpn'] = () async {
        if (tunnel.openVpnConnections.last.preserveExistingCertificate &&
            revoked.any((item) => item.$2 == tunnel.openVpnCsr)) {
          throw const NativeVpnException(
            'openvpn_migration_certificate_mismatch',
          );
        }
      };
      prepare?.call(server, tunnel);
    },
  );

  Future<void> change(_DeviceHarness h) async {
    await h.controller.changeLocationAndConnect(
      h.controller.locations.firstWhere((item) => item.id == _frankfurt02.id),
    );
    await pumpEventQueue();
  }

  /// One device, the same, at the destination with a profile made there.
  void expectMovedWithNewProfile(_DeviceHarness h) {
    expect(h.server.revokeOpenVpnProfileIds.toSet(), {device});
    expect(h.tunnel.clearedOpenVpnIdentities.toSet(), {'user-a/$device'});
    expect(h.server.at.id, _frankfurt02.id);
    expect(h.server.deviceListResult.devices.single.deviceId, device);
    expect(h.server.revokeDeviceIds, isEmpty);
    expect(h.controller.currentDeviceId, device);
    expect(h.store.deviceIds['user-a'], device);
    expect(
      h.server.registerDeviceCalls.map((call) => call.publicKey).toSet(),
      hasLength(1),
      reason: 'another key would make a second device',
    );
    expect(h.server.createOpenVpnCalls.last.csrPem, h.tunnel.openVpnCsr);
    expect(h.tunnel.openVpnConnections.single.location.id, _frankfurt02.id);
    expect(
      h.tunnel.openVpnConnections.single.preserveExistingCertificate,
      isFalse,
    );
    expect(h.controller.isLocationMigrationLocked, isFalse);
    expect(h.store.migrations, isEmpty);
    expect(h.controller.notice, isNull);
  }

  group('OpenVPN move after the tunnel stops', () {
    const lost = ApiNetworkException(stage: 'http', family: 'ipv4');
    const afterWindow = Duration(milliseconds: 5100);
    late Duration now;

    Future<_DeviceHarness> connected(
      List<Duration> pauses, {
      _FakeSessionStore? store,
    }) async {
      now = Duration.zero;
      final h = await moveHarness(
        pauses: pauses,
        clock: () => now,
        store: store,
      );
      h.tunnel.emitConnected(ovpn);
      await pumpEventQueue();
      expect(h.controller.isConnected, isTrue);
      return h;
    }

    test('the first catalogue read can recover a late HTTP loss', () async {
      final pauses = <Duration>[];
      final h = await connected(pauses);
      var reads = 0;
      h.server.hooks['locations'] = () async {
        if (++reads != 1) return;
        now = afterWindow;
        throw lost;
      };
      await change(h);
      expect(reads, 2);
      expect(pauses, const [Duration(milliseconds: 400)]);
      expect(h.server.startMigrationCalls, hasLength(1));
      expect(h.tunnel.openVpnConnections.single.location.id, _frankfurt02.id);
    });

    test('a read sent immediately but lost after five seconds is repeated '
        'without starting the move twice', () async {
      final pauses = <Duration>[];
      final h = await connected(pauses);
      var reads = 0;
      h.server.hooks['listDevices'] = () async {
        if (++reads != 1) return;
        now = afterWindow;
        throw lost;
      };
      await change(h);
      expect(h.tunnel.disconnectCalls, 1);
      expect(pauses, const [Duration(milliseconds: 400)]);
      expect(h.server.startMigrationCalls.single.deviceId, device);
      expect(h.server.at.id, _frankfurt02.id);
      expect(h.tunnel.openVpnConnections.single.location.id, _frankfurt02.id);
      expect(h.server.revokeDeviceIds, isEmpty);
      expect(h.controller.notice, isNull);
    });

    test('a second loss outside the window ends the move', () async {
      final pauses = <Duration>[];
      final h = await connected(pauses);
      var reads = 0;
      h.server.hooks['listDevices'] = () async {
        reads++;
        now = afterWindow;
        throw lost;
      };
      await change(h);
      expect(reads, 2);
      expect(pauses, const [Duration(milliseconds: 400)]);
      expect(h.server.startMigrationCalls, isEmpty);
      expect(h.tunnel.openVpnConnections, isEmpty);
      expect(h.controller.notice?.arguments['code'], 'api_unreachable');
      expect(
        h.controller.notice?.diagnosticCode,
        'API-NETWORK · network_unavailable/http/ipv4/online',
      );
    });

    test('a send deferred by the API starts outside the window', () async {
      final pauses = <Duration>[];
      final h = await connected(pauses);
      var reads = 0;
      h.server.hooks['listDevices'] = () async {
        if (++reads == 1) {
          now = afterWindow;
          throw const ApiException(
            statusCode: 409,
            errorCode: 'account_changed_concurrently',
          );
        }
        throw lost;
      };
      await change(h);
      expect(reads, 2);
      expect(pauses, const [Duration(milliseconds: 400)]);
      expect(h.server.startMigrationCalls, isEmpty);
      expect(h.tunnel.openVpnConnections, isEmpty);
    });

    test('a read sent after a slow 401 renewal gets no late retry', () async {
      final pauses = <Duration>[];
      final store = _ForcedRenewalStore();
      final h = await connected(pauses, store: store);
      var reads = 0;
      h.server.hooks['listDevices'] = () async {
        if (++reads == 1) {
          throw const ApiException(statusCode: 401, errorCode: 'unauthorized');
        }
        throw lost;
      };
      final changing = change(h);
      await pumpEventQueue();
      expect(store.refreshing, isTrue);
      now = afterWindow;
      store.release.complete();
      await changing;
      expect(reads, 2);
      expect(pauses, isEmpty);
      expect(h.server.startMigrationCalls, isEmpty);
      expect(h.tunnel.openVpnConnections, isEmpty);
    });

    test('a move delayed by the tile is not repeated', () async {
      final pauses = <Duration>[];
      final h = await connected(pauses);
      h.tunnel.hooks['leaveQuickTilePlace'] = () async {
        now = afterWindow;
      };
      h.server.startMigrationFailure = lost;
      await change(h);
      expect(now, afterWindow);
      expect(h.server.startMigrationCalls, hasLength(1));
      expect(pauses, isEmpty);
      expect(h.tunnel.openVpnConnections, isEmpty);
    });

    test('cancellation before a late loss prevents another read', () async {
      final pauses = <Duration>[];
      final h = await connected(pauses);
      final entered = Completer<void>(), release = Completer<void>();
      var reads = 0;
      h.server.hooks['listDevices'] = () async {
        if (++reads != 1) return;
        entered.complete();
        await release.future;
        throw lost;
      };
      final changing = change(h);
      await entered.future.timeout(const Duration(seconds: 2));
      now = afterWindow;
      await h.controller.cancelConnectionAttempt();
      release.complete();
      await changing;
      expect(reads, 1);
      expect(pauses, isEmpty);
      expect(h.server.startMigrationCalls, isEmpty);
      expect(h.tunnel.openVpnConnections, isEmpty);
      expect(h.controller.notice, isNull);
    });

    for (final (failure, attempts) in const [
      (lost, 3),
      (ApiNetworkException(code: 'network_timeout'), 1),
      (ApiNetworkException(stage: 'client'), 1),
    ]) {
      test('a persistent $failure ends the move after $attempts '
          'requests', () async {
        final pauses = <Duration>[];
        final h = await connected(pauses);
        var reads = 0;
        h.server.hooks['listDevices'] = () async {
          reads++;
          throw failure;
        };
        await change(h);
        expect(reads, attempts);
        expect(pauses, hasLength(attempts - 1));
        expect(h.server.startMigrationCalls, isEmpty);
        expect(h.tunnel.openVpnConnections, isEmpty);
        expect(h.controller.notice, isNotNull);
      });
    }
  });

  group('A move the server left cannot confirm', () {
    test('a device leaves a location whose server is not ready', () async {
      final pauses = <Duration>[];
      final h = await moveHarness(refusal: unready, pauses: pauses);
      await change(h);
      // Asked again first: a server only late to confirm its list is ready a
      // moment later, and its profile then follows the device.
      expect(h.server.startMigrationCalls, hasLength(3));
      expect(pauses, const [Duration(seconds: 2), Duration(seconds: 2)]);
      expectMovedWithNewProfile(h);
    });

    test('a location missing from the catalogue is left without a migration '
        'that would wait for it', () async {
      final h = await moveHarness();
      h.server.locationsResult = const [_frankfurt02];
      // [at] is still where the server keeps the device.
      expect(h.server.at.id, _frankfurt.id);
      await change(h);
      expect(h.server.startMigrationCalls, isEmpty);
      expectMovedWithNewProfile(h);
    });

    test('a location that no longer offers OpenVPN is left the same '
        'way', () async {
      final h = await moveHarness();
      h.server.locationsResult = [
        Location(
          id: _frankfurt.id,
          city: _frankfurt.city,
          countryCode: _frankfurt.countryCode,
          displayName: _frankfurt.displayName,
          supportedProtocols: const {wg},
        ),
        _frankfurt02,
      ];
      await change(h);
      expect(h.server.startMigrationCalls, isEmpty);
      expectMovedWithNewProfile(h);
    });

    test('a destination missing from the catalogue costs no profile', () async {
      final h = await moveHarness(refusal: unready);
      h.server.locationsResult = const [_frankfurt];
      await change(h);
      expect(h.server.startMigrationCalls, hasLength(3));
      expect(h.server.revokeOpenVpnProfileIds, isEmpty);
      expect(h.tunnel.clearedOpenVpnIdentities, isEmpty);
      expect(h.server.at.id, _frankfurt.id);
      expect(h.tunnel.openVpnConnections, isEmpty);
      expect(h.controller.notice?.arguments['code'], 'target_unavailable');
    });

    test('a device the API could not find again by its WireGuard key is not '
        'released', () async {
      final h = await moveHarness(refusal: unready);
      // Only OpenVPN is left on the server for this device.
      h.server.profiles.remove(wg);
      h.server.updateDevices();
      await change(h);
      expect(h.server.revokeOpenVpnProfileIds, isEmpty);
      expect(h.server.registerDeviceCalls, isEmpty);
      expect(h.controller.notice?.arguments['code'], 'target_unavailable');
    });

    for (final (reason, sibling, asked) in [
      ('its server is not ready', false, 3),
      ('its server is not ready', true, 3),
      ('it is missing from the catalogue', false, 0),
      ('the destination has no OpenVPN', false, 0),
    ]) {
      test('an AmneziaWG change leaves its location when $reason '
          '(OpenVPN profile: $sibling)', () async {
        final h = await moveHarness(
          preference: ProtocolPreference.amneziaWg,
          profiles: {wg, VpnProtocol.amneziaWg, if (sibling) ovpn},
          refusal: unready,
        );
        final [source, destination] = h.server.locationsResult;
        h.server.locationsResult = [
          if (reason != 'it is missing from the catalogue') source,
          if (reason != 'the destination has no OpenVPN')
            destination
          else
            Location(
              id: destination.id,
              city: destination.city,
              countryCode: destination.countryCode,
              displayName: destination.displayName,
              supportedProtocols: const {wg, VpnProtocol.amneziaWg},
            ),
        ];
        await change(h);
        expect(h.server.startMigrationCalls, hasLength(asked));
        expect(h.server.revokeOpenVpnProfileIds.toSet(), {if (sibling) device});
        expect(h.server.at.id, _frankfurt02.id);
        expect(h.server.deviceListResult.devices.single.deviceId, device);
        expect(h.server.revokeDeviceIds, isEmpty);
        expect(h.controller.isConnected, isTrue);
        expect(h.controller.tunnelState.protocol, VpnProtocol.amneziaWg);
        expect(h.controller.tunnelState.locationId, _frankfurt02.id);
        expect(h.controller.notice, isNull);
      });
    }

    // Whatever step fails, the device is still one the next tap finishes to
    // move, and nothing starts meanwhile.
    for (final (step, failed) in <(String, void Function(_DeviceHarness))>[
      (
        'the revocation',
        (h) => h.server.revokeOpenVpnProfileFailure = const ApiException(
          statusCode: 503,
          errorCode: 'openvpn_signer_unavailable',
        ),
      ),
      (
        'the registration',
        (h) => h.server.registerDeviceFailure = const ApiException(
          statusCode: 503,
          errorCode: 'node_unavailable',
        ),
      ),
      (
        'the new profile',
        (h) => h.server.createOpenVpnFailure = const ApiNetworkException(),
      ),
    ]) {
      test('after $step failed, the next connection ends the move', () async {
        final h = await moveHarness(refusal: unready);
        failed(h);
        await change(h);
        expect(h.tunnel.openVpnConnections, isEmpty);
        expect(h.controller.notice, isNotNull);
        expect(h.controller.isConnecting, isFalse);
        expect(h.controller.isLocationMigrationLocked, isFalse);
        expect(h.server.revokeDeviceIds, isEmpty);
        expect(h.server.deviceListResult.devices.single.deviceId, device);
        if (step == 'the revocation') {
          // Nothing is erased before the API has confirmed it.
          expect(h.server.at.id, _frankfurt.id);
          expect(h.server.profiles, contains(ovpn));
          expect(h.tunnel.clearedOpenVpnIdentities, isEmpty);
        }
        h.server
          ..revokeOpenVpnProfileFailure = null
          ..registerDeviceFailure = null
          ..createOpenVpnFailure = null;
        await h.controller.connect();
        await pumpEventQueue();
        expectMovedWithNewProfile(h);
      });

      test('cancelled during $step, nothing follows; the next connection ends '
          'the move', () async {
        final h = await moveHarness(refusal: unready);
        final entered = Completer<void>(), release = Completer<void>();
        final request = switch (step) {
          'the revocation' => 'revokeOpenVpnProfile',
          'the registration' => 'registerDevice',
          _ => 'createOpenVpnProfile',
        };
        final before = h.server.hooks[request];
        h.server.hooks[request] = () async {
          await before?.call();
          if (!entered.isCompleted) {
            entered.complete();
            await release.future;
          }
        };
        final changing = h.controller.changeLocationAndConnect(
          h.controller.locations.last,
        );
        await entered.future.timeout(const Duration(seconds: 2));
        expect(h.controller.canCancelConnectionAttempt, isTrue);
        await h.controller.cancelConnectionAttempt();
        release.complete();
        await changing;
        await pumpEventQueue();
        expect(h.tunnel.openVpnConnections, isEmpty);
        expect(h.controller.isConnecting, isFalse);
        expect(h.controller.notice, isNull);
        await h.controller.connect();
        await pumpEventQueue();
        expect(h.server.at.id, _frankfurt02.id);
        expect(h.server.deviceListResult.devices.single.deviceId, device);
        expect(h.server.revokeDeviceIds, isEmpty);
        expect(h.tunnel.openVpnConnections, hasLength(1));
      });
    }

    test('cancelled while the move is about to be asked again, nothing is '
        'sent', () async {
      final waiting = Completer<void>(), release = Completer<void>();
      final h = await _deviceHarness(
        preference: ProtocolPreference.openVpn,
        profiles: const {wg, ovpn},
        migrationDelay: (_) {
          if (!waiting.isCompleted) waiting.complete();
          return release.future;
        },
        prepare: (server, _) => server
          ..locationsResult = const [_frankfurt, _frankfurt02]
          ..startMigrationFailure = unready,
      );
      final changing = h.controller.changeLocationAndConnect(_frankfurt02);
      await waiting.future.timeout(const Duration(seconds: 2));
      // The pause holds nothing back: another connection may start at once.
      expect(h.controller.isStartingLocationMigration, isFalse);
      await h.controller.cancelConnectionAttempt();
      release.complete();
      await changing;
      await pumpEventQueue();
      expect(h.server.startMigrationCalls, hasLength(1));
      expect(h.server.revokeOpenVpnProfileIds, isEmpty);
      expect(h.tunnel.openVpnConnections, isEmpty);
      expect(h.controller.notice, isNull);
    });
  });

  // The API has revoked the profile, or will, and its keys are still here. The
  // device has not moved: one tap connects it, there or at the destination.
  group('Keys of an OpenVPN profile the API no longer has', () {
    const entries = {
      'cancelled during the revocation',
      'cancelled during the revocation for AmneziaWG',
      'the answer to the revocation lost',
      'the revocation refused, then ended by the server',
      'the app killed before it erased them',
    };

    Future<_DeviceHarness> interrupted(
      String entry, {
      required bool expired,
    }) async {
      final amnezia = entry.endsWith('AmneziaWG');
      final h = await moveHarness(
        preference: amnezia
            ? ProtocolPreference.amneziaWg
            : ProtocolPreference.openVpn,
        profiles: {wg, ovpn, if (amnezia) VpnProtocol.amneziaWg},
        refusal: expired && !amnezia ? blocked : unready,
        prepare: (_, tunnel) =>
            tunnel.openVpnCertificateStatus = OpenVpnCertificateStatus(
              phase: expired
                  ? OpenVpnCertificatePhase.expired
                  : OpenVpnCertificatePhase.valid,
              notAfter: DateTime.now().add(Duration(days: expired ? -3 : 60)),
              renewalPending: false,
            ),
      );
      final revoke = h.server.hooks['revokeOpenVpnProfile']!;
      switch (entry) {
        case 'the app killed before it erased them':
          await revoke();
          await h.controller.refreshDevices();
        case 'the revocation refused, then ended by the server':
          h.server.revokeOpenVpnProfileFailure = const ApiException(
            statusCode: 503,
            errorCode: 'openvpn_signer_unavailable',
          );
          await change(h);
          h.server.revokeOpenVpnProfileFailure = null;
          await revoke();
        case 'the answer to the revocation lost':
          h.server.hooks['revokeOpenVpnProfile'] = () async {
            await revoke();
            throw const ApiNetworkException(code: 'network_timeout');
          };
          await change(h);
        default:
          final entered = Completer<void>(), release = Completer<void>();
          h.server.hooks['revokeOpenVpnProfile'] = () async {
            await revoke();
            entered.complete();
            await release.future;
          };
          final changing = change(h);
          await entered.future.timeout(const Duration(seconds: 2));
          expect(h.controller.canCancelConnectionAttempt, isTrue);
          await h.controller.cancelConnectionAttempt();
          release.complete();
          await changing;
          expect(h.controller.notice, isNull);
          // Confirmed, the revocation erases them all the same.
          expect(h.tunnel.clearedOpenVpnIdentities, hasLength(1));
      }
      // Both servers are ready again.
      h.server
        ..hooks['revokeOpenVpnProfile'] = revoke
        ..startMigrationFailure = null;
      if (amnezia) await h.controller.selectProtocol(ovpn);
      expect(h.server.at.id, _frankfurt.id);
      expect(h.server.profiles, isNot(contains(ovpn)));
      expect(h.tunnel.openVpnConnections, isEmpty);
      return h;
    }

    for (final entry in entries) {
      for (final expired in [false, true]) {
        for (final location in [_frankfurt, _frankfurt02]) {
          test('$entry (certificate expired: $expired): the next tap connects '
              'at ${location.id}', () async {
            final h = await interrupted(entry, expired: expired);
            await h.controller.changeLocationAndConnect(
              h.controller.locations.firstWhere(
                (item) => item.id == location.id,
              ),
            );
            await pumpEventQueue();
            expect(h.controller.notice?.arguments, isNull);
            expect(h.tunnel.openVpnConnections, hasLength(1));
            expect(
              h.tunnel.openVpnConnections.single.preserveExistingCertificate,
              isFalse,
            );
            expect(h.server.at.id, location.id);
            expect(h.server.profiles, contains(ovpn));
            expect(h.server.deviceListResult.devices.single.deviceId, device);
            expect(h.server.revokeDeviceIds, isEmpty);
            expect(h.controller.currentDeviceId, device);
            expect(
              h.server.registerDeviceCalls.map((call) => call.publicKey),
              everyElement(h.tunnel.wireGuardPublicKey),
              reason: 'another key would make a second device',
            );
          });
        }
      }
    }

    test('a renewal asked for creates a new profile instead', () async {
      final h = await interrupted(
        'the app killed before it erased them',
        expired: true,
      );
      await h.controller.renewOpenVpnProfile();
      await pumpEventQueue();
      expect(h.controller.notice?.arguments, isNull);
      expect(h.server.profiles, contains(ovpn));
      expect(h.tunnel.openVpnConnections.single.renewal, isFalse);
      expect(h.tunnel.openVpnConnections.single.location.id, _frankfurt.id);
    });

    // Without the proof that the profile is gone, they may still be in use.
    for (final (refusal, expired) in const [
      (
        ApiException(
          statusCode: 503,
          errorCode: 'openvpn_signer_invalid_response',
        ),
        false,
      ),
      (ApiException(statusCode: 404, errorCode: 'not_found'), true),
    ]) {
      test(
        'a profile the list still shows keeps them (${refusal.code})',
        () async {
          final h = await moveHarness(
            prepare: (_, tunnel) =>
                tunnel.openVpnCertificateStatus = OpenVpnCertificateStatus(
                  phase: expired
                      ? OpenVpnCertificatePhase.expired
                      : OpenVpnCertificatePhase.valid,
                  notAfter: DateTime.now().add(
                    Duration(days: expired ? -3 : 60),
                  ),
                  renewalPending: false,
                ),
          );
          var sent = 0;
          h.server.hooks[expired
              ? 'renewOpenVpnProfile'
              : 'createOpenVpnProfile'] = () async {
            sent++;
            throw refusal;
          };
          final csr = h.tunnel.openVpnCsr;
          await h.controller.connect();
          await pumpEventQueue();
          expect(sent, 1);
          expect(h.tunnel.clearedOpenVpnIdentities, isEmpty);
          expect(h.tunnel.openVpnCsr, csr);
          expect(
            h.controller.notice?.arguments['code'],
            expired ? refusal.code : 'openvpn_signer_unavailable',
          );
        },
      );
    }

    test('replaced once, a second refusal is shown', () async {
      final h = await moveHarness(profiles: const {wg});
      var sent = 0;
      h.server.hooks['createOpenVpnProfile'] = () async {
        sent++;
        throw const ApiException(
          statusCode: 503,
          errorCode: 'openvpn_signer_invalid_response',
        );
      };
      await h.controller.connect();
      await pumpEventQueue();
      expect(sent, 2);
      expect(h.tunnel.clearedOpenVpnIdentities, hasLength(1));
      expect(h.tunnel.openVpnConnections, isEmpty);
      expect(
        h.controller.notice?.arguments['code'],
        'openvpn_signer_unavailable',
      );
    });

    test('cancelled before the refusal, nothing more is asked', () async {
      final entered = Completer<void>(), release = Completer<void>();
      final h = await moveHarness(profiles: const {wg});
      var sent = 0;
      h.server.hooks['createOpenVpnProfile'] = () async {
        sent++;
        entered.complete();
        await release.future;
        throw const ApiException(
          statusCode: 503,
          errorCode: 'openvpn_signer_invalid_response',
        );
      };
      final connecting = h.controller.connect();
      await entered.future.timeout(const Duration(seconds: 2));
      await h.controller.cancelConnectionAttempt();
      release.complete();
      await connecting;
      await pumpEventQueue();
      expect(sent, 1);
      expect(h.tunnel.openVpnCsrCalls, hasLength(1));
      expect(h.tunnel.openVpnConnections, isEmpty);
      expect(h.controller.notice, isNull);
    });
  });

  group('A move refused for the OpenVPN certificate', () {
    for (final (certificate, phase, left, moves) in const [
      ('an expired', OpenVpnCertificatePhase.expired, Duration(days: -1), true),
      // Less than the five minutes the API asks for.
      (
        'an ending',
        OpenVpnCertificatePhase.expiring,
        Duration(minutes: 3),
        true,
      ),
      ('no', OpenVpnCertificatePhase.missing, null, true),
      // The API blocked a migration itself: a new profile changes nothing.
      (
        'an ageing',
        OpenVpnCertificatePhase.expiring,
        Duration(days: 10),
        false,
      ),
      ('a valid', OpenVpnCertificatePhase.valid, Duration(days: 60), false),
    ]) {
      test(
        'with $certificate certificate, it '
        '${moves ? 'is made with a new profile' : 'stays refused'}',
        () async {
          final h = await moveHarness(
            refusal: blocked,
            prepare: (_, tunnel) =>
                tunnel.openVpnCertificateStatus = OpenVpnCertificateStatus(
                  phase: phase,
                  notAfter: left == null ? null : DateTime.now().add(left),
                  renewalPending: false,
                ),
          );
          await change(h);
          expect(h.server.startMigrationCalls, hasLength(1));
          expect(h.server.renewOpenVpnCalls, 0);
          if (moves) return expectMovedWithNewProfile(h);
          expect(h.server.revokeOpenVpnProfileIds, isEmpty);
          expect(h.server.at.id, _frankfurt.id);
          expect(h.tunnel.openVpnConnections, isEmpty);
          expect(
            h.controller.notice?.arguments['code'],
            'location_migration_blocked',
          );
        },
      );
    }

    test('for its authority, it is made with a new profile', () async {
      final h = await moveHarness(
        refusal: const ApiException(
          statusCode: 409,
          errorCode: 'target_ca_mismatch',
        ),
      );
      await change(h);
      expect(h.server.startMigrationCalls, hasLength(1));
      expectMovedWithNewProfile(h);
    });

    test('for another reason, it stays refused', () async {
      for (final code in ['location_migration_conflict', 'server_full']) {
        final h = await moveHarness(
          refusal: ApiException(statusCode: 409, errorCode: code),
        );
        await change(h);
        expect(h.server.startMigrationCalls, hasLength(1), reason: code);
        expect(h.server.revokeOpenVpnProfileIds, isEmpty, reason: code);
        expect(h.server.at.id, _frankfurt.id, reason: code);
        expect(h.controller.notice?.arguments['code'], code);
      }
    });
  });

  group('A migration the API no longer knows', () {
    const forgotten = ApiException(statusCode: 404, errorCode: 'not_found');

    Future<_RestoredHarness> forgottenHarness(
      LocationMigrationStatus status, {
      required DeviceList devices,
      ApiFailure? listFailure,
      bool followed = true,
    }) async {
      final h = await _restoredHarness(
        events: [],
        migrationDelay: (_) async {},
        preferences: _FakePreferences()
          ..selectedLocation = _frankfurt02.id
          ..selectedProtocol = 'openvpn',
        prepare: (api, store, tunnel) {
          if (!followed) {
            tunnel.state = const VpnRuntimeState(
              phase: VpnRuntimePhase.connected,
              protocol: VpnProtocol.wireGuard,
            );
          }
          store.migrations['user-a/$device'] = _locationMigration(
            status: status,
          );
          api
            ..locationsResult = const [_frankfurt, _frankfurt02]
            ..deviceListResult = devices
            ..deviceConfiguration = _wireGuardConfigurationFor(device)
            ..openVpnActivation = _openVpnActivation(device)
            ..getMigrationFailure = forgotten;
          if (listFailure != null) {
            // The restoration reads the list; the follow cannot.
            var reads = 0;
            api.hooks['listDevices'] = () async {
              if (reads++ > 0) throw listFailure;
            };
          }
        },
      );
      addTearDown(h.close);
      await pumpEventQueue();
      return h;
    }

    void expectSettled(_RestoredHarness h) {
      expect(h.store.migrations, isEmpty);
      expect(h.controller.locationMigration, isNull);
      expect(h.controller.isLocationMigrationLocked, isFalse);
      expect(h.controller.canSelectProtocol, isTrue);
      expect(h.controller.isConnecting, isFalse);
    }

    for (final status in [
      LocationMigrationStatus.draining,
      LocationMigrationStatus.activating,
    ]) {
      test('${status.name}: the device at its destination ends it', () async {
        final h = await forgottenHarness(
          status,
          devices: _devices(device, location: _frankfurt02),
        );
        expect(h.api.migrationPollCalls, hasLength(1));
        expectSettled(h);
        expect(h.controller.notice, isNull);
        await h.controller.connect();
        expect(h.api.startMigrationCalls, isEmpty);
        expect(h.tunnel.openVpnConnections, hasLength(1));
      });

      test('${status.name}: the device elsewhere ends it, and the change is '
          'said not confirmed', () async {
        final h = await forgottenHarness(status, devices: _devices(device));
        expectSettled(h);
        expect(
          h.controller.notice?.arguments['code'],
          'location_migration_verification_failed',
        );
        // The next connection asks for a move of its own.
        h.api.hooks['startLocationMigration'] = () async =>
            h.api.deviceListResult = _devices(device, location: _frankfurt02);
        await h.controller.connect();
        expect(h.api.startMigrationCalls, hasLength(1));
        expect(h.tunnel.openVpnConnections, hasLength(1));
      });

      test('${status.name}: a removed device ends it', () async {
        final h = await forgottenHarness(
          status,
          devices: const DeviceList(limit: 2, devices: []),
        );
        expectSettled(h);
      });

      test('${status.name}: a list that cannot be read keeps it, to be resumed '
          'later', () async {
        final h = await forgottenHarness(
          status,
          devices: _devices(device, location: _frankfurt02),
          listFailure: const ApiException(
            statusCode: 503,
            errorCode: 'service_unavailable',
          ),
        );
        expect(h.store.migrations, hasLength(1));
        expect(h.controller.isLocationMigrationPending, isTrue);
        h.api.hooks.remove('listDevices');
        await h.controller.resumeLocationMigration();
        await pumpEventQueue();
        expectSettled(h);
      });
    }

    test('a connection to its destination settles it too', () async {
      final h = await forgottenHarness(
        LocationMigrationStatus.draining,
        devices: _devices(device, location: _frankfurt02),
        followed: false,
      );
      expect(h.api.migrationPollCalls, isEmpty);
      h.tunnel.state = const VpnRuntimeState(phase: VpnRuntimePhase.idle);
      h.controller.tunnelState = h.tunnel.state;
      await h.controller.connect();
      await pumpEventQueue();
      expectSettled(h);
      expect(h.api.startMigrationCalls, isEmpty);
      expect(h.tunnel.openVpnConnections, hasLength(1));
    });
  });
}
