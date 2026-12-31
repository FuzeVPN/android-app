part of '../app_controller_test.dart';

void locationCapacityControllerTests() {
  group('location capacity recovery', () {
    test('a late list never replaces the full server the user chose', () async {
      final h = await _capacityHarness();
      addTearDown(h.close);
      h.api.locationsResult = [_frankfurt];
      await h.controller.refreshLocations();
      final late = _CapacityCatalogueReply();
      h.api.catalogueReplies.add(late);
      final refresh = h.controller.refreshLocations();
      await late.entered.future;
      h.api.registerDeviceFailure = const ApiException(
        statusCode: 409,
        errorCode: 'server_full',
      );
      h.api.hooks['registerDevice'] = () async =>
          h.api.locationsFailure = const ApiNetworkException();
      await h.controller.connect();
      expect(h.controller.locations, isEmpty);
      late.result.complete([_frankfurt, _frankfurt02]);
      await refresh;
      expect(h.controller.selectedLocation?.id, _frankfurt.id);
    });

    for (final (status, code) in [
      (409, 'server_full'),
      (503, 'capacity_unavailable'),
    ]) {
      for (final protocol in VpnProtocol.values) {
        for (final refreshResult in ['success', 'stale', 'failure', 'empty']) {
          test(
            '$code registration $protocol retains the target and refreshes once ($refreshResult)',
            () async {
              final amnezia = protocol == VpnProtocol.amneziaWg;
              final h = await _capacityHarness(amnezia: amnezia);
              addTearDown(h.close);
              await h.controller.selectProtocol(protocol);
              await h.controller.toggleFavoriteLocation(_frankfurt);
              final failure = ApiException(statusCode: status, errorCode: code);
              if (amnezia) {
                h.api.enrolmentFailure = failure;
              } else {
                h.api.registerDeviceFailure = failure;
              }
              final action = amnezia ? 'createAmneziaDevice' : 'registerDevice';
              h.api.hooks[action] = () async {
                switch (refreshResult) {
                  case 'success':
                    h.api.locationsResult = [_frankfurt02];
                  case 'stale':
                    h.api.locationsResult = [_frankfurt, _frankfurt02];
                  case 'failure':
                    h.api.locationsFailure = const ApiNetworkException();
                  case 'empty':
                    h.api.locationsResult = [];
                }
              };

              await h.controller.connect();

              expect(h.api.catalogueCalls, 2); // IP capability + recovery.
              expect(h.api.createdAmnezia, hasLength(amnezia ? 1 : 0));
              expect(h.api.registerDeviceCalls, hasLength(amnezia ? 0 : 1));
              expect(h.tunnel.amneziaConnections, isEmpty);
              expect(h.tunnel.wireGuardConnections, isEmpty);
              expect(h.tunnel.openVpnConnections, isEmpty);
              expect(h.controller.notice?.arguments['code'], code);
              expect(
                h.controller.locations.map((item) => item.id),
                isNot(contains(_frankfurt.id)),
              );
              expect(h.controller.selectedLocation?.id, _frankfurt.id);
              expect(h.controller.isFavoriteLocation(_frankfurt.id), isTrue);
              expect(h.preferences.saved, contains(_frankfurt.id));
              expect(h.controller.isLoadingLocations, isFalse);
              expect(h.controller.isConnecting, isFalse);

              // A temporary refusal does not prevent later readmission.
              h.api.locationsFailure = null;
              h.api.locationsResult = [_frankfurt, _frankfurt02];
              await h.controller.refreshLocations();
              expect(
                h.controller.locations.map((item) => item.id),
                contains(_frankfurt.id),
              );
              expect(h.controller.selectedLocation?.id, _frankfurt.id);
              expect(h.api.createdAmnezia, hasLength(amnezia ? 1 : 0));
              expect(h.api.registerDeviceCalls, hasLength(amnezia ? 0 : 1));
            },
          );
        }
      }

      for (final renewal in [false, true]) {
        test('$code OpenVPN profile (renewal=$renewal) does not retry', () async {
          final h = await _capacityHarness(existingDevice: true);
          addTearDown(h.close);
          await h.controller.selectProtocol(VpnProtocol.openVpn);
          final failure = ApiException(statusCode: status, errorCode: code);
          h.api.createOpenVpnFailure = failure;
          h.api.renewOpenVpnFailure = failure;
          if (renewal) {
            // The profile belongs to the active device, not the next selection.
            await h.controller.selectLocation(_frankfurt02);
            await h.controller.renewOpenVpnProfile();
          } else {
            await h.controller.connect();
          }
          expect(h.api.catalogueCalls, 2);
          expect(h.controller.notice?.arguments['code'], code);
          expect(h.controller.locations.map((item) => item.id), [
            _frankfurt02.id,
          ]);
          expect(
            h.controller.selectedLocation,
            renewal ? _frankfurt02 : _frankfurt,
          );
          expect(h.tunnel.openVpnConnections, isEmpty);
          expect(h.api.createOpenVpnCalls, renewal ? isEmpty : hasLength(1));
          expect(h.api.renewOpenVpnCalls, renewal ? 1 : 0);
          expect(h.controller.isConnecting, isFalse);
        });
      }

      for (final resume in [false, true]) {
        test(
          '$code migration (resume=$resume) refreshes without retry',
          () async {
            final h = await _capacityHarness(
              existingDevice: true,
              savedMigration: resume,
            );
            addTearDown(h.close);
            await h.controller.selectProtocol(VpnProtocol.openVpn);
            final failure = ApiException(statusCode: status, errorCode: code);
            final previous = h.controller.selectedLocation;
            if (resume) {
              h.api.getMigrationFailure = failure;
              await h.controller.resumeLocationMigration();
            } else {
              await h.controller.selectLocation(_frankfurt02);
              h.api.startMigrationFailure = failure;
              await h.controller.connect();
            }
            expect(h.api.catalogueCalls, resume ? 1 : 2);
            expect(h.controller.notice?.arguments['code'], code);
            expect(h.controller.locations.map((item) => item.id), [
              _frankfurt.id,
            ]);
            expect(
              h.controller.selectedLocation,
              resume ? previous : _frankfurt02,
            );
            expect(h.api.startMigrationCalls, resume ? isEmpty : hasLength(1));
            expect(h.api.migrationPollCalls, resume ? hasLength(1) : isEmpty);
            expect(h.controller.isLocationMigrationLocked, resume);
            expect(h.controller.isConnecting, isFalse);
            expect(h.api.registerDeviceCalls, isEmpty);
            expect(h.tunnel.openVpnConnections, isEmpty);
          },
        );
      }
    }

    for (final (status, code) in [
      (503, 'server_full'),
      (409, 'capacity_unavailable'),
      (503, 'ipv6_unavailable'),
      (409, 'device_limit'),
    ]) {
      test('unrelated $status $code does not refresh or hide', () async {
        final h = await _capacityHarness();
        addTearDown(h.close);
        h.api.registerDeviceFailure = ApiException(
          statusCode: status,
          errorCode: code,
        );
        await h.controller.connect();
        expect(h.api.catalogueCalls, 1);
        expect(h.controller.locations, hasLength(2));
        expect(h.api.registerDeviceCalls, hasLength(1));
        expect(h.controller.notice?.arguments['code'], code);
      });
    }

    test('a stale catalogue cannot resurrect the rejected location', () async {
      final h = await _capacityHarness();
      addTearDown(h.close);
      final old = _CapacityCatalogueReply();
      h.api.catalogueReplies.add(old);
      final oldRefresh = h.controller.refreshLocations();
      await old.entered.future;
      h.api.registerDeviceFailure = const ApiException(
        statusCode: 409,
        errorCode: 'server_full',
      );
      await h.controller.connect();
      old.result.complete([_frankfurt, _frankfurt02]);
      await oldRefresh;
      expect(h.controller.locations.map((item) => item.id), [_frankfurt02.id]);
      expect(h.controller.selectedLocation, _frankfurt);
      expect(h.controller.notice?.arguments['code'], 'server_full');
      expect(h.controller.isLoadingLocations, isFalse);
    });

    for (final recovered in [false, true]) {
      test(
        'a newer catalogue preserves the requested location (readmitted=$recovered)',
        () async {
          final h = await _capacityHarness();
          addTearDown(h.close);
          final recovery = _CapacityCatalogueReply();
          h.api.registerDeviceFailure = const ApiException(
            statusCode: 409,
            errorCode: 'server_full',
          );
          h.api.hooks['registerDevice'] = () async {
            h.api.catalogueReplies.add(recovery);
          };
          final connection = h.controller.connect();
          await recovery.entered.future;
          final newest = _refreshLocation('newest');
          h.api.locationsResult = [newest, if (recovered) _frankfurt];
          await h.controller.refreshLocations();
          expect(h.controller.selectedLocation, _frankfurt);
          recovery.result.complete([_frankfurt, _frankfurt02]);
          await connection;
          expect(h.controller.locations, [newest, if (recovered) _frankfurt]);
          expect(h.controller.selectedLocation, _frankfurt);
          expect(h.controller.isConnecting, isFalse);
          expect(h.controller.isLoadingLocations, isFalse);
          expect(h.api.registerDeviceCalls, hasLength(1));
          expect(h.tunnel.wireGuardConnections, isEmpty);
        },
      );
    }

    test(
      'a pending manual refresh keeps the refused location selected',
      () async {
        final h = await _capacityHarness();
        addTearDown(h.close);
        final recovery = _CapacityCatalogueReply();
        final latest = _CapacityCatalogueReply();
        h.api.registerDeviceFailure = const ApiException(
          statusCode: 409,
          errorCode: 'server_full',
        );
        h.api.hooks['registerDevice'] = () async {
          h.api.catalogueReplies.add(recovery);
        };
        final connection = h.controller.connect();
        await recovery.entered.future;
        h.api.catalogueReplies.add(latest);
        final manualRefresh = h.controller.refreshLocations();
        await latest.entered.future;
        recovery.result.complete([_frankfurt, _frankfurt02]);
        await connection;
        expect(h.controller.selectedLocation, _frankfurt);
        expect(h.controller.isLoadingLocations, isTrue);
        latest.result.complete([]);
        await manualRefresh;
        expect(h.controller.locations, isEmpty);
        expect(h.controller.selectedLocation, isNull);
        expect(h.controller.isLoadingLocations, isFalse);
        expect(h.api.registerDeviceCalls, hasLength(1));
        expect(h.tunnel.wireGuardConnections, isEmpty);
      },
    );

    test(
      'confirmed location switch refusal stops once and never reconnects',
      () async {
        final h = await _capacityHarness(existingDevice: true);
        addTearDown(h.close);
        h.tunnel.state = const VpnRuntimeState(
          phase: VpnRuntimePhase.connected,
          protocol: VpnProtocol.wireGuard,
          locationId: 'frankfurt-01',
        );
        h.controller.tunnelState = h.tunnel.state;
        h.api.registerDeviceFailure = const ApiException(
          statusCode: 409,
          errorCode: 'server_full',
        );
        await h.controller.changeLocationAndConnect(_frankfurt02);
        expect(h.tunnel.disconnectCalls, 1);
        expect(h.api.registerDeviceCalls.single.locationId, _frankfurt02.id);
        expect(h.api.catalogueCalls, 2);
        expect(h.controller.locations, [_frankfurt]);
        expect(h.controller.selectedLocation, _frankfurt02);
        expect(h.preferences.selectedLocation, _frankfurt02.id);
        expect(h.controller.notice?.arguments['code'], 'server_full');
        expect(h.controller.isChangingLocation, isFalse);
        expect(h.controller.isConnecting, isFalse);
        expect(h.tunnel.wireGuardConnections, isEmpty);
      },
    );

    test(
      'manual refresh preserves a locked migration target omitted from catalogue',
      () async {
        final h = await _capacityHarness(existingDevice: true);
        addTearDown(h.close);
        await h.controller.selectProtocol(VpnProtocol.openVpn);
        await h.controller.selectLocation(_frankfurt02);
        h.api.migrationStartResult = _locationMigration(
          status: LocationMigrationStatus.blocked,
        );
        await h.controller.connect();
        final previousMigration = h.controller.locationMigration;
        expect(previousMigration, isNotNull);
        h.api.locationsResult = [_frankfurt];
        await h.controller.refreshLocations();
        expect(h.controller.selectedLocation, _frankfurt02);
        expect(h.controller.locations, [_frankfurt]);
        expect(h.controller.locationMigration, same(previousMigration));
        expect(h.controller.isLocationMigrationLocked, isTrue);
        expect(h.api.startMigrationCalls, hasLength(1));
        expect(h.tunnel.openVpnConnections, isEmpty);
      },
    );

    test(
      'capacity refusal remains handled when catalogue omits an in-flight target',
      () async {
        final h = await _capacityHarness();
        addTearDown(h.close);
        final registerEntered = Completer<void>();
        final releaseRegister = Completer<void>();
        h.api.hooks['registerDevice'] = () async {
          registerEntered.complete();
          await releaseRegister.future;
        };
        h.api.registerDeviceFailure = const ApiException(
          statusCode: 409,
          errorCode: 'server_full',
        );
        final connection = h.controller.connect();
        await registerEntered.future;
        h.api.locationsResult = [_frankfurt02];
        await h.controller.refreshLocations();
        expect(h.controller.selectedLocation, _frankfurt);
        expect(h.controller.locations, [_frankfurt02]);
        releaseRegister.complete();
        await connection;
        expect(h.controller.notice?.arguments['code'], 'server_full');
        expect(h.controller.selectedLocation, _frankfurt);
        expect(h.api.catalogueCalls, 3); // Capability, manual, one recovery.
        expect(h.api.registerDeviceCalls, hasLength(1));
      },
    );

    test(
      'late capacity refusal from a previous session does not refresh the new one',
      () async {
        final h = await _capacityHarness();
        addTearDown(h.close);
        final registerEntered = Completer<void>();
        final releaseRegister = Completer<void>();
        h.api.hooks['registerDevice'] = () async {
          registerEntered.complete();
          await releaseRegister.future;
        };
        h.api.registerDeviceFailure = const ApiException(
          statusCode: 409,
          errorCode: 'server_full',
        );
        final connection = h.controller.connect();
        await registerEntered.future;
        await h.controller.signOut();
        h.api.loginResult = _session('session-b');
        h.api.profilesByToken['session-b'] = _profile('user-b');
        await h.controller.signIn(
          email: 'user-b@example.test',
          password: 'fixture',
        );
        final catalogueCalls = h.api.catalogueCalls;
        final latestLocations = h.controller.locations;
        releaseRegister.complete();
        await connection;
        expect(h.api.catalogueCalls, catalogueCalls);
        expect(h.controller.locations, same(latestLocations));
        expect(h.controller.notice, isNull);
        expect(h.controller.token, 'session-b');
        expect(h.tunnel.wireGuardConnections, isEmpty);
      },
    );

    for (final replacement in ['selection', 'session', 'stop']) {
      test(
        'recovery completion cannot overwrite a newer $replacement',
        () async {
          final h = await _capacityHarness();
          addTearDown(h.close);
          final recovery = _CapacityCatalogueReply();
          h.api.registerDeviceFailure = const ApiException(
            statusCode: 409,
            errorCode: 'server_full',
          );
          h.api.hooks['registerDevice'] = () async {
            h.api.catalogueReplies.add(recovery);
          };
          final connecting = h.controller.connect();
          await recovery.entered.future;
          expect(h.controller.locations.map((item) => item.id), [
            _frankfurt02.id,
          ]);
          const newerNotice = AppNotice(
            titleKey: 'newer.title',
            messageKey: 'newer.message',
          );
          switch (replacement) {
            case 'selection':
              await h.controller.selectLocation(_frankfurt02);
            case 'session':
              await h.controller.signOut();
              h.api.loginResult = _session('session-b');
              h.api.profilesByToken['session-b'] = _profile('user-b');
              await h.controller.signIn(
                email: 'user-b@example.test',
                password: 'fixture',
              );
            case 'stop':
              await h.controller.disconnect();
          }
          h.controller.notice = newerNotice;
          final previousSelection = h.controller.selectedLocation;
          final previousLocations = h.controller.locations;
          recovery.result.complete([_refreshLocation('obsolete')]);
          await connecting;
          expect(h.controller.notice, same(newerNotice));
          expect(h.controller.selectedLocation, same(previousSelection));
          expect(h.controller.locations, same(previousLocations));
          expect(h.controller.isConnecting, isFalse);
          expect(h.controller.isLoadingLocations, isFalse);
          expect(h.tunnel.wireGuardConnections, isEmpty);
        },
      );
    }

    test(
      'a catalogue omission alone preserves the running tunnel and favorites',
      () async {
        final h = await _capacityHarness(existingDevice: true);
        addTearDown(h.close);
        await h.controller.toggleFavoriteLocation(_frankfurt);
        h.tunnel.state = const VpnRuntimeState(
          phase: VpnRuntimePhase.connected,
          protocol: VpnProtocol.wireGuard,
          locationId: 'frankfurt-01',
        );
        h.controller.tunnelState = h.tunnel.state;
        h.api.locationsResult = [_frankfurt02];
        await h.controller.refreshLocations();
        expect(h.controller.locations, [_frankfurt02]);
        expect(h.controller.isConnected, isTrue);
        expect(h.controller.tunnelState.locationId, _frankfurt.id);
        expect(h.controller.isFavoriteLocation(_frankfurt.id), isTrue);
        expect(h.tunnel.disconnectCalls, 0);
      },
    );

    // The same place, without the protocol of the connection.
    Location without(VpnProtocol protocol) => Location(
      id: _frankfurt02.id,
      city: _frankfurt02.city,
      countryCode: _frankfurt02.countryCode,
      displayName: _frankfurt02.displayName,
      supportedProtocols: _frankfurt02.supportedProtocols.difference({
        protocol,
      }),
    );

    for (final protocol in [VpnProtocol.openVpn, VpnProtocol.wireGuard]) {
      test('a ${protocol.name} connection moves nothing to a location that '
          'no longer offers it', () async {
        final h = await _capacityHarness(existingDevice: true);
        addTearDown(h.close);
        await h.controller.selectProtocol(protocol);
        h.api.locationsResult = [_frankfurt, without(protocol)];
        await h.controller.changeLocationAndConnect(_frankfurt02);
        expect(h.api.catalogueCalls, 1);
        expect(h.api.startMigrationCalls, isEmpty);
        expect(h.api.registerDeviceCalls, isEmpty);
        expect(h.controller.isLocationMigrationLocked, isFalse);
        expect(
          h.controller.notice?.arguments['code'],
          'protocol_unavailable_at_location',
        );
        // The choice is the row the catalogue now publishes, and the screen
        // says why. The next connection only reads that list again before
        // the same refusal.
        expect(h.controller.selectedLocation?.id, _frankfurt02.id);
        expect(h.controller.selectedLocation?.supports(protocol), isFalse);
        final stops = h.tunnel.disconnectCalls;
        for (final failure in [null, const ApiNetworkException()]) {
          h.api
            ..catalogueCalls = 0
            ..locationsFailure = failure;
          await h.controller.connect();
          expect(h.api.catalogueCalls, 1);
          expect(h.api.startMigrationCalls, isEmpty);
          expect(h.api.registerDeviceCalls, isEmpty);
          expect(h.tunnel.disconnectCalls, stops);
          expect(h.controller.isConnecting, isFalse);
          expect(h.controller.selectedLocation?.id, _frankfurt02.id);
          expect(
            h.controller.notice?.arguments['code'],
            'protocol_unavailable_at_location',
          );
        }
      });

      for (final act in ['connection', 'change', 'return to the app']) {
        test('a location that offers ${protocol.name} again is reached '
            '($act)', () async {
          final h = await _capacityHarness(existingDevice: true);
          addTearDown(h.close);
          await h.controller.selectProtocol(protocol);
          await h.controller.selectLocation(_frankfurt02);
          h.api.locationsResult = [_frankfurt, without(protocol)];
          await h.controller.refreshLocations();
          h.api.locationsResult = [_frankfurt, _frankfurt02];
          h.api
            ..migrationStartResult = _locationMigration(
              status: LocationMigrationStatus.ready,
            )
            ..hooks['startLocationMigration'] = () async {
              h.api.deviceListResult = _devices(
                'device-current',
                location: _frankfurt02,
              );
            };
          if (act == 'return to the app') {
            h.controller.onAppPaused();
            await h.controller.onAppResumed();
            await pumpEventQueue();
            expect(h.controller.selectedLocation?.supports(protocol), isTrue);
          }
          if (act == 'change') {
            await h.controller.changeLocationAndConnect(
              h.controller.locations.last,
            );
          } else {
            await h.controller.connect();
          }
          expect(
            {
              for (final call in h.api.startMigrationCalls) call.locationId,
              for (final call in h.api.registerDeviceCalls) call.locationId,
            },
            {_frankfurt02.id},
          );
          expect(h.controller.notice, isNull);
        });
      }

      test('cancelled while the list is read again, a ${protocol.name} '
          'connection goes no further', () async {
        final h = await _capacityHarness(existingDevice: true);
        addTearDown(h.close);
        await h.controller.selectProtocol(protocol);
        await h.controller.selectLocation(_frankfurt02);
        h.api.locationsResult = [_frankfurt, without(protocol)];
        await h.controller.refreshLocations();
        final reply = _CapacityCatalogueReply();
        h.api.catalogueReplies.add(reply);
        final connecting = h.controller.connect();
        await reply.entered.future.timeout(const Duration(seconds: 2));
        expect(h.controller.canCancelConnectionAttempt, isTrue);
        await h.controller.cancelConnectionAttempt();
        reply.result.complete([_frankfurt, _frankfurt02]);
        await connecting;
        expect(h.controller.isConnecting, isFalse);
        expect(h.controller.notice, isNull);
        expect(h.api.startMigrationCalls, isEmpty);
        expect(h.api.registerDeviceCalls, isEmpty);
      });
    }

    test('the return to the app keeps a choice the list no longer '
        'holds', () async {
      final h = await _capacityHarness(existingDevice: true);
      addTearDown(h.close);
      await h.controller.selectProtocol(VpnProtocol.openVpn);
      await h.controller.selectLocation(_frankfurt02);
      h.api.locationsResult = [_frankfurt, without(VpnProtocol.openVpn)];
      await h.controller.refreshLocations();
      h.api.locationsResult = [_frankfurt];
      h.controller.onAppPaused();
      await h.controller.onAppResumed();
      await pumpEventQueue();
      expect(h.controller.locations, [_frankfurt]);
      expect(h.controller.selectedLocation?.id, _frankfurt02.id);
    });

    group('a chosen location the list omits for a moment', () {
      Future<_CapacityHarness> chosen() async {
        final h = await _capacityHarness(existingDevice: true);
        addTearDown(h.close);
        h.api.deviceListResult = _devices(
          'device-current',
          location: _frankfurt02,
        );
        await h.controller.refreshDevices();
        await h.controller.selectLocation(_frankfurt02);
        h.api.locationsResult = [_frankfurt];
        await h.controller.refreshLocations();
        // The first of the list stands in for it, as documented.
        expect(h.controller.selectedLocation?.id, _frankfurt.id);
        return h;
      }

      test('is the choice again once listed: the device stays there', () async {
        final h = await chosen();
        // Still missing: the location shown does not change again.
        h.api.locationsResult = [_refreshLocation('other-01'), _frankfurt];
        await h.controller.refreshLocations();
        expect(h.controller.selectedLocation?.id, _frankfurt.id);
        h.api.locationsResult = [_frankfurt, _frankfurt02];
        await h.controller.refreshLocations();
        expect(h.controller.selectedLocation?.id, _frankfurt02.id);
        await h.controller.connect();
        expect(h.api.registerDeviceCalls.single.locationId, _frankfurt02.id);
        expect(h.api.startMigrationCalls, isEmpty);
      });

      test('never replaces a newer choice', () async {
        final h = await chosen();
        await h.controller.selectLocation(_frankfurt);
        h.api.locationsResult = [_frankfurt, _frankfurt02];
        await h.controller.refreshLocations();
        expect(h.controller.selectedLocation?.id, _frankfurt.id);
      });

      test('does not come back under a tunnel started elsewhere', () async {
        final h = await chosen();
        h.controller.tunnelState = h.tunnel.state = VpnRuntimeState(
          phase: VpnRuntimePhase.connected,
          protocol: VpnProtocol.wireGuard,
          locationId: _frankfurt.id,
        );
        h.api.locationsResult = [_frankfurt, _frankfurt02];
        await h.controller.refreshLocations();
        expect(h.controller.selectedLocation?.id, _frankfurt.id);
        expect(h.controller.isConnected, isTrue);
      });
    });

    for (final silence in ['omitted', 'unavailable']) {
      test('a location the catalogue leaves $silence for a moment is still '
          'reached', () async {
        final h = await _capacityHarness(existingDevice: true);
        addTearDown(h.close);
        await h.controller.selectProtocol(VpnProtocol.openVpn);
        if (silence == 'omitted') {
          h.api.locationsResult = [_frankfurt];
        } else {
          h.api.locationsFailure = const ApiNetworkException();
        }
        h.api.migrationStartResult = _locationMigration(
          status: LocationMigrationStatus.blocked,
        );
        await h.controller.changeLocationAndConnect(_frankfurt02);
        expect(h.api.startMigrationCalls.single.locationId, _frankfurt02.id);
      });
    }

    // A refresh started meanwhile publishes the newest catalogue: the older
    // answer of the connection neither refuses nor admits against it.
    for (final offered in [true, false]) {
      test('the latest catalogue decides, not the connection\'s own older '
          'answer (offered=$offered)', () async {
        final h = await _capacityHarness(existingDevice: true);
        addTearDown(h.close);
        await h.controller.selectProtocol(VpnProtocol.openVpn);
        await h.controller.selectLocation(_frankfurt02);
        final own = _CapacityCatalogueReply();
        h.api.catalogueReplies.add(own);
        h.api.migrationStartResult = _locationMigration(
          status: LocationMigrationStatus.blocked,
        );
        final connecting = h.controller.connect();
        await own.entered.future;
        h.api.locationsResult = [
          _frankfurt,
          offered ? _frankfurt02 : without(VpnProtocol.openVpn),
        ];
        await h.controller.refreshLocations();
        own.result.complete([
          _frankfurt,
          offered ? without(VpnProtocol.openVpn) : _frankfurt02,
        ]);
        await connecting;
        expect(h.api.startMigrationCalls, hasLength(offered ? 1 : 0));
        expect(
          h.controller.locations.last.supports(VpnProtocol.openVpn),
          offered,
        );
      });
    }

    for (final recovery in ['empty', 'failed']) {
      test(
        'a catalogue left empty by a capacity refusal (recovery $recovery) is '
        'asked again on resume',
        () async {
          final h = await _capacityHarness();
          addTearDown(h.close);
          h.api.registerDeviceFailure = const ApiException(
            statusCode: 409,
            errorCode: 'server_full',
          );
          // With a failed recovery, the refused location is the only one the
          // server listed: its local exclusion empties the catalogue.
          if (recovery == 'failed') h.api.locationsResult = [_frankfurt];
          h.api.hooks['registerDevice'] = () async {
            if (recovery == 'empty') {
              h.api.locationsResult = [];
            } else {
              h.api.locationsFailure = const ApiNetworkException();
            }
          };

          await h.controller.connect();

          expect(h.api.catalogueCalls, 2); // IP capability + recovery.
          expect(h.controller.locations, isEmpty);
          expect(h.controller.isLoadingLocations, isFalse);

          // An empty catalogue is not a loaded one, whatever emptied it.
          h.api.locationsFailure = null;
          h.api.locationsResult = [_frankfurt, _frankfurt02];
          await h.controller.onAppResumed();
          await pumpEventQueue();
          expect(h.api.catalogueCalls, 3);
          expect(h.controller.locations, [_frankfurt, _frankfurt02]);
          expect(h.api.registerDeviceCalls, hasLength(1));
          expect(h.tunnel.wireGuardConnections, isEmpty);
        },
      );
    }
  });
}

Future<_CapacityHarness> _capacityHarness({
  bool existingDevice = false,
  bool savedMigration = false,
  bool amnezia = false,
}) async {
  final api = _CapacityApi()
    ..locationsResult = [
      if (amnezia)
        Location(
          id: _frankfurt.id,
          city: _frankfurt.city,
          countryCode: _frankfurt.countryCode,
          displayName: _frankfurt.displayName,
          supportedProtocols: {
            ..._frankfurt.supportedProtocols,
            VpnProtocol.amneziaWg,
          },
        )
      else
        _frankfurt,
      _frankfurt02,
    ]
    ..profilesByToken['session-a'] = _profile('user-a')
    ..deviceListResult = existingDevice
        ? _devices('device-current')
        : const DeviceList(limit: 2, devices: [])
    ..deviceConfiguration = _wireGuardConfigurationFor('device-current')
    ..openVpnActivation = _openVpnActivation('device-current');
  final store = _FakeSessionStore()..storedSession = _session('session-a');
  if (existingDevice) store.deviceIds['user-a'] = 'device-current';
  if (savedMigration) {
    store.migrations['user-a/device-current'] = _locationMigration(
      status: LocationMigrationStatus.blocked,
    );
  }
  final preferences = _FavoritesPreferences();
  final tunnel = _AmneziaTunnel();
  final controller = _controller(
    api: api,
    store: store,
    preferences: preferences,
    tunnel: tunnel,
    migrationDelay: (_) async {},
  );
  await controller.initialize();
  api.catalogueCalls = 0;
  return _CapacityHarness(api, store, tunnel, preferences, controller);
}

class _CapacityHarness {
  _CapacityHarness(
    this.api,
    this.store,
    this.tunnel,
    this.preferences,
    this.controller,
  );
  final _CapacityApi api;
  final _FakeSessionStore store;
  final _AmneziaTunnel tunnel;
  final _FavoritesPreferences preferences;
  final VpnAppController controller;
  Future<void> close() async {
    controller.dispose();
    await tunnel.close();
  }
}

class _CapacityCatalogueReply {
  final entered = Completer<void>();
  final result = Completer<List<Location>>();
}

class _CapacityApi extends _AmneziaApi {
  int catalogueCalls = 0;
  final catalogueReplies = <_CapacityCatalogueReply>[];
  @override
  Future<List<Location>> locations() {
    catalogueCalls++;
    if (catalogueReplies.isEmpty) return super.locations();
    final reply = catalogueReplies.removeAt(0);
    reply.entered.complete();
    return reply.result.future;
  }
}
