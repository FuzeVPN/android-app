part of '../app_controller_test.dart';

Future<_SignedInHarness> _switchHarness({VpnProtocol? active}) async {
  final h = await _signedInHarness();
  h.api.locationsResult = const [_frankfurt, _frankfurt02];
  await h.controller.refreshLocations();
  if (active != null) {
    await h.controller.selectProtocol(active);
    h.tunnel.state = VpnRuntimeState(
      phase: VpnRuntimePhase.connected,
      protocol: active,
      locationId: _frankfurt.id,
    );
    h.controller.tunnelState = h.tunnel.state;
  }
  return h;
}

Future<_SignedInHarness> _initialConnectionHarness(VpnProtocol protocol) async {
  if (protocol == VpnProtocol.amneziaWg) {
    final h = await _amneziaHarness();
    return _SignedInHarness(
      api: h.api,
      store: h.store,
      tunnel: h.tunnel,
      controller: h.controller,
    );
  }
  final h = await _signedInHarness();
  addTearDown(h.close);
  return h;
}

void locationChangeControllerTests() {
  group('protocol choice', () {
    test('an absent, unknown or saved choice is read as such', () async {
      for (final (String? saved, ProtocolPreference expected)
          in <(String?, ProtocolPreference)>[
            (null, ProtocolPreference.automatic),
            ('ikev2', ProtocolPreference.automatic),
            ('automatic', ProtocolPreference.automatic),
            ('wireguard', ProtocolPreference.wireGuard),
            ('openvpn', ProtocolPreference.openVpn),
            ('amneziawg', ProtocolPreference.amneziaWg),
            ('stealth', ProtocolPreference.stealth),
          ]) {
        final preferences = _FakePreferences()..selectedProtocol = saved;
        final h = await _signedInHarness(withPreferences: preferences);
        expect(h.controller.protocolPreference, expected, reason: saved);
        expect(h.controller.selectedProtocol, expected.engine, reason: saved);
        // Reading never rewrites the saved value.
        expect(preferences.selectedProtocol, saved);
        await h.close();
      }
    });

    test(
      'each choice is saved as is; selectProtocol names an engine',
      () async {
        final preferences = _FakePreferences();
        final h = await _signedInHarness(withPreferences: preferences);
        addTearDown(h.close);
        for (final ProtocolPreference preference in ProtocolPreference.values) {
          await h.controller.selectProtocolPreference(preference);
          expect(h.controller.protocolPreference, preference);
          expect(preferences.selectedProtocol, preference.storageValue);
        }
        await h.controller.selectProtocol(VpnProtocol.wireGuard);
        expect(h.controller.protocolPreference, ProtocolPreference.wireGuard);
        expect(preferences.selectedProtocol, 'wireguard');
        await h.controller.selectProtocol(VpnProtocol.openVpn);
        expect(h.controller.protocolPreference, ProtocolPreference.openVpn);
        expect(h.controller.selectedProtocol, VpnProtocol.openVpn);
        expect(preferences.selectedProtocol, 'openvpn');
        await h.controller.selectProtocol(VpnProtocol.amneziaWg);
        expect(h.controller.protocolPreference, ProtocolPreference.amneziaWg);
        expect(h.controller.selectedProtocol, VpnProtocol.amneziaWg);
        expect(preferences.selectedProtocol, 'amneziawg');
      },
    );

    test('a choice cannot change while the tunnel runs', () async {
      final preferences = _FakePreferences()..selectedProtocol = 'stealth';
      final h = await _signedInHarness(withPreferences: preferences);
      addTearDown(h.close);
      h.controller.tunnelState = const VpnRuntimeState(
        phase: VpnRuntimePhase.connected,
        protocol: VpnProtocol.wireGuard,
        transport: VpnTransport.stealth,
      );
      await h.controller.selectProtocolPreference(ProtocolPreference.wireGuard);
      await h.controller.selectProtocol(VpnProtocol.openVpn);
      expect(h.controller.protocolPreference, ProtocolPreference.stealth);
      expect(preferences.selectedProtocol, 'stealth');
    });

    for (final ProtocolPreference preference in <ProtocolPreference>[
      ProtocolPreference.automatic,
      ProtocolPreference.stealth,
      ProtocolPreference.wireGuard,
    ]) {
      test('a change over a WireGuard tunnel keeps the ${preference.name} '
          'choice', () async {
        final preferences = _FakePreferences()
          ..selectedProtocol = preference == ProtocolPreference.automatic
              ? null
              : preference.storageValue;
        final h = await _signedInHarness(withPreferences: preferences);
        addTearDown(h.close);
        h.api.locationsResult = const [_frankfurt, _frankfurt02];
        await h.controller.refreshLocations();
        h.tunnel.state = VpnRuntimeState(
          phase: VpnRuntimePhase.connected,
          protocol: VpnProtocol.wireGuard,
          transport: preference == ProtocolPreference.stealth
              ? VpnTransport.stealth
              : VpnTransport.direct,
          locationId: _frankfurt.id,
        );
        h.controller.tunnelState = h.tunnel.state;
        final String? saved = preferences.selectedProtocol;

        await h.controller.changeLocationAndConnect(_frankfurt02);

        expect(h.controller.protocolPreference, preference);
        expect(preferences.selectedProtocol, saved);
        if (preference == ProtocolPreference.stealth) {
          // No stealth engine in this harness.
          expect(h.tunnel.wireGuardConnections, isEmpty);
          expect(h.controller.tunnelState.messageCode,
              'stealth_entries_unavailable');
        } else {
          expect(h.tunnel.wireGuardConnections, hasLength(1));
        }
        expect(h.tunnel.openVpnConnections, isEmpty);
      });
    }

    test(
      'an old OpenVPN tunnel cannot override a manual Stealth choice',
      () async {
        final preferences = _FakePreferences()..selectedProtocol = 'stealth';
        final h = await _signedInHarness(withPreferences: preferences);
        addTearDown(h.close);
        h.api.locationsResult = const [_frankfurt, _frankfurt02];
        await h.controller.refreshLocations();
        h.tunnel.state = VpnRuntimeState(
          phase: VpnRuntimePhase.connected,
          protocol: VpnProtocol.openVpn,
          locationId: _frankfurt.id,
        );
        h.controller.tunnelState = h.tunnel.state;
        await h.controller.changeLocationAndConnect(_frankfurt02);

        expect(h.controller.protocolPreference, ProtocolPreference.stealth);
        expect(preferences.selectedProtocol, 'stealth');
        expect(h.tunnel.wireGuardConnections, isEmpty);
        expect(h.tunnel.openVpnConnections, isEmpty);
        expect(h.controller.tunnelState.messageCode,
            'stealth_entries_unavailable');
      },
    );

    for (final (String? saved, VpnProtocol tunnel, ProtocolPreference choice)
        in <(String?, VpnProtocol, ProtocolPreference)>[
          // OpenVPN started by the tile under Automatic.
          (null, VpnProtocol.openVpn, ProtocolPreference.automatic),
          (null, VpnProtocol.amneziaWg, ProtocolPreference.automatic),
          ('wireguard', VpnProtocol.openVpn, ProtocolPreference.wireGuard),
          // WireGuard started by the tile under OpenVPN.
          ('openvpn', VpnProtocol.wireGuard, ProtocolPreference.openVpn),
        ]) {
      test('a change over a ${tunnel.name} tunnel under the ${choice.name} '
          'choice obeys the saved choice', () async {
        final preferences = _FakePreferences()..selectedProtocol = saved;
        final h = await _signedInHarness(withPreferences: preferences);
        addTearDown(h.close);
        h.api.locationsResult = const [_frankfurt, _frankfurt02];
        await h.controller.refreshLocations();
        h.tunnel.state = VpnRuntimeState(
          phase: VpnRuntimePhase.connected,
          protocol: tunnel,
          locationId: _frankfurt.id,
        );
        h.controller.tunnelState = h.tunnel.state;

        await h.controller.changeLocationAndConnect(_frankfurt02);

        expect(h.controller.protocolPreference, choice);
        expect(h.controller.selectedProtocol, choice.engine);
        expect(preferences.selectedProtocol, saved);
        expect(h.controller.selectedLocation?.id, _frankfurt02.id);
        if (choice == ProtocolPreference.openVpn) {
          expect(h.tunnel.openVpnConnections, hasLength(1));
          expect(h.tunnel.wireGuardConnections, isEmpty);
        } else {
          expect(h.tunnel.wireGuardConnections, hasLength(1));
          expect(h.tunnel.openVpnConnections, isEmpty);
        }
      });
    }

    test('Automatic reconnects an old OpenVPN start using the requested '
        'node and its prepared WireGuard profile', () async {
      final h = await _preparedHarness(
        profiles: {VpnProtocol.wireGuard},
        prepare: (api, tunnel) {
          // The device is there: a profile of another place never starts.
          api.deviceListResult = _devices(
            'device-current',
            location: _frankfurt02,
          );
          tunnel
            ..keepEntries('device-current', locationId: _frankfurt02.id)
            ..cachedKeys[(
                  'user-a',
                  'device-current',
                  _frankfurt02.id,
                  VpnProtocol.wireGuard,
                )] =
                tunnel.wireGuardPublicKey;
        },
      );
      h.tunnel.state = VpnRuntimeState(
        phase: VpnRuntimePhase.connected,
        protocol: VpnProtocol.openVpn,
        locationId: _frankfurt.id,
      );
      h.controller.tunnelState = h.tunnel.state;
      h.api.listDevicesFailure = const ApiNetworkException(stage: 'connect');

      await h.controller.changeLocationAndConnect(_frankfurt02);

      expect(h.tunnel.starts, [
        (
          'user-a',
          'device-current',
          _frankfurt02.id,
          ProtocolPreference.automatic,
        ),
      ]);
      expect(h.tunnel.wireGuardConnections, isEmpty);
      expect(h.tunnel.openVpnConnections, isEmpty);
      expect(h.controller.protocolPreference, ProtocolPreference.automatic);
      expect(h.preferences.selectedProtocol, isNull);
      expect(h.controller.notice, isNull);
    });

    test('a change under Stealth whose new location has no entries ends in '
        'the refusal, never a direct tunnel', () async {
      final h = await _stealthHarness(preference: 'stealth');
      addTearDown(h.close);
      h.api.locationsResult = const [_frankfurt, _frankfurt02];
      await h.controller.refreshLocations();
      h.tunnel.state = VpnRuntimeState(
        phase: VpnRuntimePhase.connected,
        protocol: VpnProtocol.wireGuard,
        transport: VpnTransport.stealth,
        locationId: _frankfurt.id,
      );
      h.controller.tunnelState = h.tunnel.state;
      h.api.entriesAnswers.addAll(_lastingRefusal);

      await h.controller.changeLocationAndConnect(_frankfurt02);

      // The tunnel it replaced was stopped first, as before; nothing direct
      // takes its place.
      expect(h.tunnel.disconnectCalls, greaterThan(0));
      expect(h.controller.selectedLocation?.id, _frankfurt02.id);
      expect(h.api.entriesRequests, List.filled(3, 'device-current'));
      expect(h.tunnel.wireGuardConnections, isEmpty);
      expect(h.tunnel.transportConnections, isEmpty);
      expect(h.controller.tunnelState.phase, VpnRuntimePhase.error);
      expect(
        h.controller.tunnelState.messageCode,
        'stealth_entries_unavailable',
      );
      expect(h.controller.notice?.titleKey, 'notice.native.title');
      expect(
        h.controller.notice?.arguments['code'],
        'stealth_entries_unavailable',
      );
      expect(h.controller.protocolPreference, ProtocolPreference.stealth);
      expect(h.preferences.selectedProtocol, 'stealth');
    });

    test('a change asked while Stealth is shown keeps that, whatever the '
        'mode becomes while the old tunnel stops', () async {
      final h = await _stealthHarness(preference: 'stealth');
      addTearDown(h.close);
      h.api.locationsResult = const [_frankfurt, _frankfurt02];
      await h.controller.refreshLocations();
      h.tunnel.state = VpnRuntimeState(
        phase: VpnRuntimePhase.connected,
        protocol: VpnProtocol.wireGuard,
        transport: VpnTransport.stealth,
        locationId: _frankfurt.id,
      );
      h.controller.tunnelState = h.tunnel.state;
      // A read of the mode under way withdraws it during the stop, before
      // the connection begins.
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
      expect(h.controller.stealthProposable, isTrue);
      h.tunnel.hooks['disconnect'] = () async {
        if (!gate.isCompleted) gate.complete();
        await pumpEventQueue();
      };

      await h.controller.changeLocationAndConnect(_frankfurt02);

      expect(h.controller.stealthProposable, isFalse);
      expect(h.api.registerDeviceCalls, hasLength(1));
      _expectStealthUnavailable(h);
    });

    // A withdrawn option remains selected on changes and reconnects.
    for (final (
          String what,
          StealthAvailability answer,
          bool reconnect,
          bool updateRequired,
        )
        in <(String, StealthAvailability, bool, bool)>[
          (
            'a change',
            const StealthAvailability.unavailable(),
            false,
            false,
          ),
          (
            'a reconnection at the same location',
            const StealthAvailability.unavailable(),
            true,
            false,
          ),
          (
            'a change with an engine minimum above this build',
            _stealthOffered(minimum: '26.12.0'),
            false,
            true,
          ),
        ]) {
      test('$what over a Stealth tunnel whose mode was withdrawn before it '
          'was asked ends in the refusal, never a direct tunnel', () async {
        final h = await _stealthHarness(preference: 'stealth');
        addTearDown(h.close);
        h.api.locationsResult = const [_frankfurt, _frankfurt02];
        await h.controller.refreshLocations();
        h.tunnel.state = VpnRuntimeState(
          phase: VpnRuntimePhase.connected,
          protocol: VpnProtocol.wireGuard,
          transport: VpnTransport.stealth,
          locationId: _frankfurt.id,
        );
        h.controller.tunnelState = h.tunnel.state;
        // The build loses availability, but the manual choice is unchanged.
        h.api.availabilityAnswer = answer;
        await h.controller.onAppResumed();
        await pumpEventQueue();
        expect(h.api.availabilityCalls, 2);
        expect(h.controller.stealthProposable, isFalse);
        expect(
          h.controller.effectiveProtocolPreference,
          ProtocolPreference.stealth,
        );
        expect(h.controller.tunnelState.transport, VpnTransport.stealth);

        await h.controller.changeLocationAndConnect(
          reconnect ? _frankfurt : _frankfurt02,
          reconnect: reconnect,
        );

        // Refused before its stop, the Stealth tunnel in place still protects
        // the traffic; nothing direct takes its place.
        expect(h.api.registerDeviceCalls, hasLength(reconnect ? 1 : 0));
        expect(h.api.entriesRequests, isEmpty);
        expect(h.controller.selectedLocation?.id, _frankfurt.id);
        _expectStealthUnavailable(
          h,
          updateRequired: updateRequired,
          tunnelKept: true,
        );
      });
    }

    // Entries outlive a mode withdrawn since: those of the destination still
    // serve it, those of another location never do.
    for (final kept in ['frankfurt-02', 'frankfurt-01']) {
      test('once Stealth is withdrawn, a change follows the entries kept for '
          '$kept', () async {
        final h = await _stealthHarness(
          preference: 'stealth',
          prepare: (api, tunnel) {
            api
              ..locationsResult = const [_frankfurt, _frankfurt02]
              ..availabilityAnswer = const StealthAvailability.unavailable();
            tunnel.keepEntries('device-current', locationId: kept);
          },
        );
        addTearDown(h.close);
        h.tunnel.emitState(
          VpnRuntimeState(
            phase: VpnRuntimePhase.connected,
            protocol: VpnProtocol.wireGuard,
            transport: VpnTransport.direct,
            locationId: _frankfurt.id,
          ),
        );
        await pumpEventQueue();
        await h.controller.changeLocationAndConnect(_frankfurt02);
        final served = kept == _frankfurt02.id;
        expect(h.tunnel.disconnectCalls, served ? 1 : 0);
        expect(
          h.tunnel.transportConnections,
          served ? [WireGuardTransport.stealth] : isEmpty,
        );
        expect(h.tunnel.wireGuardConnections, isEmpty);
        expect(h.controller.notice, served ? isNull : isNotNull);
      });
    }

    // The tile replays a Stealth profile older than the saved choice.
    for (final offered in [true, false]) {
      test('a Stealth tunnel under a WireGuard choice is reconnected in '
          'Stealth or left in place (offered: $offered)', () async {
        final h = await _stealthHarness(
          preference: 'wireguard',
          prepare: (_, tunnel) {
            if (offered) tunnel.keepEntries('device-current');
          },
        );
        addTearDown(h.close);
        h.tunnel.state = VpnRuntimeState(
          phase: VpnRuntimePhase.connected,
          protocol: VpnProtocol.wireGuard,
          transport: VpnTransport.stealth,
          locationId: _frankfurt.id,
        );
        h.controller.tunnelState = h.tunnel.state;
        if (!offered) {
          h.api.availabilityAnswer = const StealthAvailability.unavailable();
          await h.controller.onAppResumed();
          await pumpEventQueue();
          expect(h.controller.stealthProposable, isFalse);
        }
        await h.controller.changeLocationAndConnect(
          _frankfurt,
          reconnect: true,
        );
        if (!offered) {
          _expectStealthUnavailable(
            h,
            tunnelKept: true,
            saved: ProtocolPreference.wireGuard,
          );
          return;
        }
        expect(h.tunnel.disconnectCalls, 1);
        expect(h.tunnel.transportConnections, [WireGuardTransport.stealth]);
        expect(h.tunnel.wireGuardConnections, isEmpty);
        expect(h.controller.notice, isNull);
        expect(h.controller.protocolPreference, ProtocolPreference.wireGuard);
      });
    }
  });

  group('location switching', () {
    test('a WireGuard change keeps its card to the connection card', () async {
      final h = await _switchHarness(active: VpnProtocol.wireGuard);
      addTearDown(h.close);
      final entered = Completer<void>(), release = Completer<void>();
      h.api.hooks['registerDevice'] = () async {
        entered.complete();
        await release.future;
      };
      final changing = h.controller.changeLocationAndConnect(_frankfurt02);
      await entered.future;
      expect(
        h.controller.locationChangeProgress?.protocol,
        VpnProtocol.wireGuard,
      );
      expect(h.controller.showsLocationChangeProgress, isFalse);
      expect(h.controller.presentedTunnelPhase, VpnRuntimePhase.preparing);
      release.complete();
      await changing;
      expect(h.controller.locationChangeProgress, isNull);
    });

    testWidgets('an OpenVPN change without server migration shows its card', (
      tester,
    ) async {
      final h = await _switchHarness(active: VpnProtocol.openVpn);
      addTearDown(h.close);
      final entered = Completer<void>(), release = Completer<void>();
      h.api.hooks['registerDevice'] = () async {
        entered.complete();
        await release.future;
      };
      final changing = h.controller.changeLocationAndConnect(_frankfurt02);
      await tester.pump();
      await entered.future;
      // No server migration here: the card comes from the change itself.
      expect(h.controller.locationMigration, isNull);
      final progress = h.controller.locationChangeProgress!;
      expect(progress.sourceLocationId, _frankfurt.id);
      expect(progress.targetLocationId, _frankfurt02.id);
      expect(progress.activating, isFalse);
      expect(h.controller.showsLocationChangeProgress, isTrue);
      await tester.pumpWidget(
        MaterialApp(
          theme: FuzeVpnTheme.light(),
          locale: const Locale('fr'),
          localizationsDelegates: AppLocalizationDelegates.all,
          supportedLocales: AppLocalizations.supportedLocales,
          home: Scaffold(
            body: SingleChildScrollView(
              child: LocationMigrationBanner(controller: h.controller),
            ),
          ),
        ),
      );
      expect(find.text('Changement d’emplacement'), findsOneWidget);
      expect(find.text('Frankfurt 1 → Frankfurt 2'), findsOneWidget);
      expect(
        find.text('Préparation du changement d’emplacement…'),
        findsOneWidget,
      );
      expect(find.text('Reprendre le changement'), findsNothing);
      expect(
        find.textContaining('Délai entre deux vérifications'),
        findsNothing,
      );
      h.controller.tunnelState = const VpnRuntimeState(
        phase: VpnRuntimePhase.connecting,
        protocol: VpnProtocol.openVpn,
      );
      await tester.pumpWidget(
        MaterialApp(
          theme: FuzeVpnTheme.light(),
          locale: const Locale('fr'),
          localizationsDelegates: AppLocalizationDelegates.all,
          supportedLocales: AppLocalizations.supportedLocales,
          home: Scaffold(
            body: SingleChildScrollView(
              child: LocationMigrationBanner(controller: h.controller),
            ),
          ),
        ),
      );
      expect(find.text('Activation du nouveau serveur…'), findsOneWidget);
      // Native code reports the tunnel before the change itself returns.
      h.controller.tunnelState = const VpnRuntimeState(
        phase: VpnRuntimePhase.connected,
        protocol: VpnProtocol.openVpn,
      );
      await tester.pumpWidget(
        MaterialApp(
          theme: FuzeVpnTheme.light(),
          locale: const Locale('fr'),
          localizationsDelegates: AppLocalizationDelegates.all,
          supportedLocales: AppLocalizations.supportedLocales,
          home: Scaffold(
            body: SingleChildScrollView(
              child: LocationMigrationBanner(controller: h.controller),
            ),
          ),
        ),
      );
      expect(find.text('Emplacement mis à jour.'), findsOneWidget);
      h.controller.tunnelState = const VpnRuntimeState(
        phase: VpnRuntimePhase.idle,
      );
      release.complete();
      await changing;
      expect(h.controller.showsLocationChangeProgress, isFalse);
    });

    testWidgets(
      'after the server activated the node, the card never goes back',
      (tester) async {
        final _FakeApi api = _FakeApi()
          ..profilesByToken['session-a'] = _profile('user-a')
          ..locationsResult = const <Location>[_frankfurt, _frankfurt02]
          ..deviceListResult = _devices('device-current')
          ..deviceConfiguration = _wireGuardConfigurationFor('device-current')
          ..openVpnActivation = _openVpnActivation('device-current')
          ..migrationStartResult = _locationMigration(
            status: LocationMigrationStatus.activating,
          );
        api.migrationPollResults.add(
          _locationMigration(status: LocationMigrationStatus.ready),
        );
        final _FakeSessionStore store = _FakeSessionStore()
          ..storedSession = _session('session-a')
          ..deviceIds['user-a'] = 'device-current';
        final _FakeTunnel tunnel = _FakeTunnel()
          ..state = VpnRuntimeState(
            phase: VpnRuntimePhase.connected,
            protocol: VpnProtocol.openVpn,
            locationId: _frankfurt.id,
          );
        final VpnAppController controller = _controller(
          api: api,
          store: store,
          preferences: _FakePreferences()..selectedProtocol = 'openvpn',
          tunnel: tunnel,
          migrationDelay: (_) async {},
        );
        final h = _SignedInHarness(
          api: api,
          store: store,
          tunnel: tunnel,
          controller: controller,
        );
        addTearDown(h.close);
        await controller.initialize();
        controller.tunnelState = tunnel.state;
        api.listDeviceResults.addAll(<DeviceList>[
          _devices('device-current'),
          _devices('device-current', location: _frankfurt02),
        ]);
        final entered = Completer<void>(), release = Completer<void>();
        api.hooks['registerDevice'] = () async {
          entered.complete();
          await release.future;
        };
        final changing = controller.changeLocationAndConnect(_frankfurt02);
        await tester.pump();
        await entered.future;
        // The server record is cleared at 'ready'; the change goes on.
        expect(h.controller.locationMigration, isNull);
        expect(h.controller.locationChangeProgress!.activating, isTrue);
        await tester.pumpWidget(
          MaterialApp(
            theme: FuzeVpnTheme.light(),
            locale: const Locale('fr'),
            localizationsDelegates: AppLocalizationDelegates.all,
            supportedLocales: AppLocalizations.supportedLocales,
            home: Scaffold(
              body: SingleChildScrollView(
                child: LocationMigrationBanner(controller: h.controller),
              ),
            ),
          ),
        );
        expect(find.text('Activation du nouveau serveur…'), findsOneWidget);
        expect(
          find.text('Préparation du changement d’emplacement…'),
          findsNothing,
        );
        release.complete();
        await changing;
      },
    );

    testWidgets('a server ready answer is not shown as the end of the change', (
      tester,
    ) async {
      final _FakeApi api = _FakeApi()
        ..profilesByToken['session-a'] = _profile('user-a')
        ..locationsResult = const <Location>[_frankfurt, _frankfurt02]
        ..deviceListResult = _devices('device-current')
        ..deviceConfiguration = _wireGuardConfigurationFor('device-current')
        ..openVpnActivation = _openVpnActivation('device-current')
        ..migrationStartResult = _locationMigration(
          status: LocationMigrationStatus.ready,
        );
      final _FakeSessionStore store = _FakeSessionStore()
        ..storedSession = _session('session-a')
        ..deviceIds['user-a'] = 'device-current';
      final _FakeTunnel tunnel = _FakeTunnel()
        ..state = VpnRuntimeState(
          phase: VpnRuntimePhase.connected,
          protocol: VpnProtocol.openVpn,
          locationId: _frankfurt.id,
        );
      final VpnAppController controller = _controller(
        api: api,
        store: store,
        preferences: _FakePreferences()..selectedProtocol = 'openvpn',
        tunnel: tunnel,
        migrationDelay: (_) async {},
      );
      addTearDown(() async {
        controller.dispose();
        await tunnel.close();
      });
      await controller.initialize();
      controller.tunnelState = tunnel.state;
      api.listDeviceResults.addAll(<DeviceList>[
        _devices('device-current'),
        _devices('device-current', location: _frankfurt02),
      ]);
      // Hold the device read that verifies the ready migration: its record
      // is published, the change has not connected anything yet.
      var reads = 0;
      final entered = Completer<void>(), release = Completer<void>();
      api.hooks['listDevices'] = () async {
        if (++reads != 2) return;
        entered.complete();
        await release.future;
      };
      final changing = controller.changeLocationAndConnect(_frankfurt02);
      await tester.pump();
      await entered.future;
      expect(
        controller.locationMigration?.status,
        LocationMigrationStatus.ready,
      );
      await tester.pumpWidget(
        MaterialApp(
          theme: FuzeVpnTheme.light(),
          locale: const Locale('fr'),
          localizationsDelegates: AppLocalizationDelegates.all,
          supportedLocales: AppLocalizations.supportedLocales,
          home: Scaffold(
            body: SingleChildScrollView(
              child: LocationMigrationBanner(controller: controller),
            ),
          ),
        ),
      );
      expect(find.text('Activation du nouveau serveur…'), findsOneWidget);
      expect(find.text('Emplacement mis à jour.'), findsNothing);
      release.complete();
      await changing;
    });

    testWidgets('a finished migration under verification is shown as neither '
        'done nor refused', (tester) async {
      final h = await _blockedMigrationHarness();
      addTearDown(h.close);
      h.api
        ..migrationPollResults.add(
          _locationMigration(status: LocationMigrationStatus.ready),
        )
        ..deviceListResult = _devices('device-current', location: _frankfurt02);
      final entered = Completer<void>(), release = Completer<void>();
      h.api.hooks['listDevices'] = () async {
        if (!entered.isCompleted) entered.complete();
        await release.future;
      };
      final following = h.controller.resumeLocationMigration();
      await tester.pump();
      await entered.future;
      expect(
        h.controller.locationMigration?.status,
        LocationMigrationStatus.ready,
      );
      await tester.pumpWidget(
        MaterialApp(
          theme: FuzeVpnTheme.light(),
          locale: const Locale('fr'),
          localizationsDelegates: AppLocalizationDelegates.all,
          supportedLocales: AppLocalizations.supportedLocales,
          home: Scaffold(
            body: SingleChildScrollView(
              child: LocationMigrationBanner(controller: h.controller),
            ),
          ),
        ),
      );
      expect(find.text('Changement non confirmé'), findsNothing);
      expect(find.text('Emplacement mis à jour.'), findsNothing);
      expect(find.text('Activation du nouveau serveur…'), findsOneWidget);
      release.complete();
      await following;
      expect(h.controller.locationMigration, isNull);
    });

    test('a retry shows its own progress, not the previous error', () async {
      final h = await _signedInHarness();
      addTearDown(h.close);
      h.controller.tunnelState = const VpnRuntimeState(
        phase: VpnRuntimePhase.error,
        messageCode: 'tunnel_start_failed',
      );
      final entered = Completer<void>(), release = Completer<void>();
      h.api.hooks['locations'] = () async {
        entered.complete();
        await release.future;
      };
      final connecting = h.controller.connect();
      await entered.future;
      expect(h.controller.tunnelState.phase, VpnRuntimePhase.error);
      expect(h.controller.presentedTunnelPhase, VpnRuntimePhase.preparing);
      // A resume repeats native code's stored error (with the protocol the
      // controller's own copy lacks) and refreshes the system protection:
      // neither is a step of this attempt.
      h.tunnel.emitState(
        const VpnRuntimeState(
          phase: VpnRuntimePhase.error,
          protocol: VpnProtocol.wireGuard,
          messageCode: 'tunnel_start_failed',
        ),
      );
      await Future<void>.delayed(Duration.zero);
      await h.controller.refreshSystemProtection();
      expect(h.controller.presentedTunnelPhase, VpnRuntimePhase.preparing);
      // A new error, from native code or from this attempt, shows at once.
      h.controller.tunnelState = const VpnRuntimeState(
        phase: VpnRuntimePhase.error,
        messageCode: 'openvpn_tls_failed',
      );
      expect(h.controller.presentedTunnelPhase, VpnRuntimePhase.error);
      h.controller.tunnelState = const VpnRuntimeState(
        phase: VpnRuntimePhase.idle,
      );
      release.complete();
      await connecting;
      expect(h.controller.isConnecting, isFalse);
      expect(h.controller.presentedTunnelPhase, h.controller.tunnelState.phase);
    });

    test(
      'last stop notification immediately unlocks location changes',
      () async {
        final h = await _switchHarness(active: VpnProtocol.wireGuard);
        addTearDown(h.close);
        final stop = Completer<void>();
        h.tunnel.hooks['disconnect'] = () => stop.future;
        final availability = <bool>[];
        h.controller.addListener(
          () => availability.add(h.controller.canChangeLocation),
        );
        final disconnecting = h.controller.disconnect();
        await Future<void>.delayed(Duration.zero);
        expect(availability.last, isFalse);
        stop.complete();
        await disconnecting;
        expect(h.controller.canChangeLocation, isTrue);
        expect(availability.last, isTrue);
      },
    );

    for (final active in <VpnProtocol?>[
      null,
      VpnProtocol.wireGuard,
      VpnProtocol.openVpn,
    ]) {
      test(
        'stops then connects once, preserving the chosen protocol ($active)',
        () async {
          final h = await _switchHarness(active: active);
          addTearDown(h.close);
          expect(h.controller.canChangeLocation, isTrue);
          await h.controller.changeLocationAndConnect(_frankfurt02);
          expect(h.tunnel.disconnectCalls, active == null ? 0 : 1);
          expect(h.tunnel.disconnectByUserCalls, 0);
          expect(h.tunnel.openVpnSettingsCalls, 0);
          expect(h.controller.selectedLocation?.id, _frankfurt02.id);
          expect(h.api.registerDeviceCalls.single.locationId, _frankfurt02.id);
          expect(
            h.tunnel.openVpnConnections,
            active == VpnProtocol.openVpn ? hasLength(1) : isEmpty,
          );
          expect(
            h.tunnel.wireGuardConnections,
            active == VpnProtocol.openVpn ? isEmpty : hasLength(1),
          );
          expect(h.controller.isChangingLocation, isFalse);
          expect(
            h.controller.notice?.arguments['code'],
            isNot('location_migration_ready'),
          );
        },
      );
    }

    test(
      'does not stop for a target unsupported by the chosen protocol',
      () async {
        final h = await _switchHarness(active: VpnProtocol.openVpn);
        addTearDown(h.close);
        const unsupported = Location(
          id: 'wg-only',
          city: 'Test',
          countryCode: 'DE',
          displayName: 'Test',
          supportedProtocols: {VpnProtocol.wireGuard},
        );
        h.controller.locations = [...h.controller.locations, unsupported];
        await h.controller.changeLocationAndConnect(unsupported);
        expect(h.tunnel.disconnectCalls, 0);
        expect(h.controller.isConnected, isTrue);
        expect(h.controller.selectedLocation?.id, _frankfurt.id);
        expect(
          h.controller.notice?.arguments['code'],
          'protocol_unavailable_at_location',
        );
      },
    );

    for (final lostP2p in [false, true]) {
      test('a change losing ${lostP2p ? 'P2P' : 'OpenVPN'} during the '
          'certificate read keeps the current tunnel', () async {
        final h = await _switchHarness(active: VpnProtocol.openVpn);
        addTearDown(h.close);
        h.controller.currentDeviceId = 'device-android';
        h.api.deviceListResult = _devices('device-android');
        await h.controller.refreshDevices();
        const target = Location(
          id: 'frankfurt-02',
          city: 'Frankfurt',
          countryCode: 'DE',
          displayName: 'Frankfurt 2',
          supportedProtocols: {VpnProtocol.wireGuard, VpnProtocol.openVpn},
          p2pAllowed: true,
        );
        h.api.locationsResult = const [_frankfurt, target];
        await h.controller.refreshLocations();
        final entered = Completer<void>();
        final release = Completer<void>();
        h.tunnel.hooks['getOpenVpnCertificateStatus'] = () {
          entered.complete();
          return release.future;
        };
        final changing = h.controller.changeLocationAndConnect(target);
        await entered.future;
        h.api.locationsResult = [
          _frankfurt,
          Location(
            id: target.id,
            city: target.city,
            countryCode: target.countryCode,
            displayName: target.displayName,
            supportedProtocols: {
              VpnProtocol.wireGuard,
              if (lostP2p) VpnProtocol.openVpn,
            },
            p2pAllowed: !lostP2p,
          ),
        ];
        await h.controller.refreshLocations();
        release.complete();
        await changing;
        expect(h.tunnel.disconnectCalls, 0);
        expect(h.controller.isConnected, isTrue);
        expect(h.controller.isChangingLocation, isFalse);
        expect(h.controller.selectedLocation?.id, _frankfurt.id);
        expect(h.api.registerDeviceCalls, isEmpty);
        expect(h.api.startMigrationCalls, isEmpty);
        final refusal = h.controller.connectionFailure;
        if (lostP2p) {
          expect(refusal?.messageKey, 'locations.p2pWithdrawn');
          expect(refusal?.arguments['name'], target.displayName);
        } else {
          expect(
            refusal?.arguments['code'],
            'protocol_unavailable_at_location',
          );
        }
      });
    }

    // What this device already knows refuses the new connection: stopping the
    // tunnel for it would only expose the traffic.
    for (final refusal in [
      'subscription',
      'certificate delay',
      'unreadable certificate',
      'AmneziaWG delay',
    ]) {
      test('a change its known $refusal refuses stops nothing', () async {
        final openVpn = refusal.contains('certificate');
        final amnezia = refusal == 'AmneziaWG delay';
        final _SignedInHarness h;
        if (amnezia) {
          final a = await _amneziaHarness(
            profiles: {VpnProtocol.amneziaWg, VpnProtocol.wireGuard},
          );
          h = _SignedInHarness(
            api: a.api,
            store: a.store,
            tunnel: a.tunnel,
            controller: a.controller,
          );
          h.api.locationsResult = [
            for (final location in h.controller.locations)
              Location(
                id: location.id,
                city: location.city,
                countryCode: location.countryCode,
                displayName: location.displayName,
                supportedProtocols: VpnProtocol.values.toSet(),
              ),
          ];
          await h.controller.refreshLocations();
          // The API's own delay, met by an earlier attempt.
          a.api.enrolmentFailure = const ApiException(
            statusCode: 429,
            errorCode: 'rate_limited',
            retryAfterSeconds: 1200,
          );
          await h.controller.connect();
          expect(h.controller.notice?.messageKey, 'notice.retryAfter');
          h.controller.clearNotice();
          h.tunnel.state = VpnRuntimeState(
            phase: VpnRuntimePhase.connected,
            protocol: VpnProtocol.wireGuard,
            locationId: _frankfurt.id,
          );
          h.controller.tunnelState = h.tunnel.state;
        } else {
          h = await _switchHarness(
            active: openVpn ? VpnProtocol.openVpn : VpnProtocol.wireGuard,
          );
          addTearDown(h.close);
        }
        switch (refusal) {
          case 'subscription':
            h.api.profilesByToken[h.controller.token!] = UserProfile(
              userId: h.controller.profile!.userId,
              canUseVpn: false,
            );
            expect(await h.controller.refreshGuestAccount(), isTrue);
          case 'certificate delay':
            h.controller.currentDeviceId = 'device-android';
            h.api.deviceListResult = _devices('device-android');
            await h.controller.refreshDevices();
            h.tunnel.openVpnRetryAfterSeconds = 1200;
          case 'unreadable certificate':
            h.controller.currentDeviceId = 'device-android';
            h.api.deviceListResult = _devices('device-android');
            await h.controller.refreshDevices();
            h.tunnel.hooks['getOpenVpnCertificateStatus'] = () async =>
                throw const NativeVpnException('secure_storage_read_failed');
        }
        final stopsBefore = h.tunnel.disconnectCalls;
        final registered = h.api.registerDeviceCalls.length;
        expect(h.controller.canChangeLocation, isTrue);
        await h.controller.changeLocationAndConnect(_frankfurt02);
        expect(h.tunnel.disconnectCalls, stopsBefore);
        expect(h.controller.isConnected, isTrue);
        expect(h.controller.tunnelState, same(h.tunnel.state));
        expect(h.controller.isChangingLocation, isFalse);
        expect(h.controller.isConnecting, isFalse);
        // The refused destination replaces neither the choice nor the device.
        expect(h.controller.selectedLocation?.id, _frankfurt.id);
        expect(h.api.registerDeviceCalls, hasLength(registered));
        expect(h.api.startMigrationCalls, isEmpty);
        switch (refusal) {
          case 'subscription':
            expect(h.controller.notice?.messageKey, 'guest.premiumRequired');
          case 'certificate delay':
            expect(h.controller.notice?.messageKey, 'notice.retryAfter');
            expect(h.controller.notice?.arguments['seconds'], 1200);
          case 'unreadable certificate':
            expect(
              h.controller.notice?.arguments['code'],
              'secure_storage_read_failed',
            );
          case 'AmneziaWG delay':
            expect(h.controller.notice?.messageKey, 'notice.retryAfter');
            expect(
              h.controller.notice?.arguments['seconds'],
              inInclusiveRange(1190, 1200),
            );
        }
        // The user may still stop the VPN.
        h.tunnel.systemProtection = const SystemVpnProtection(
          alwaysOn: false,
          lockdown: false,
        );
        await h.controller.requestUserDisconnect();
        expect(h.tunnel.disconnectByUserCalls, 1);
      });
    }

    test(
      'double tap and competing connect cannot restart before stop completes',
      () async {
        final h = await _switchHarness(active: VpnProtocol.wireGuard);
        addTearDown(h.close);
        final stop = Completer<void>();
        h.tunnel.hooks['disconnect'] = () => stop.future;
        final changing = h.controller.changeLocationAndConnect(_frankfurt02);
        await Future<void>.delayed(Duration.zero);
        expect(h.controller.isChangingLocation, isTrue);
        expect(h.controller.canChangeLocation, isFalse);
        await h.controller.changeLocationAndConnect(_frankfurt02);
        await h.controller.connect();
        expect(h.tunnel.disconnectCalls, 1);
        expect(h.api.registerDeviceCalls, isEmpty);
        expect(h.controller.selectedLocation?.id, _frankfurt.id);
        stop.complete();
        await changing;
        expect(h.tunnel.wireGuardConnections, hasLength(1));
      },
    );

    test('failed stop and late idle never select or restart', () async {
      final h = await _switchHarness(active: VpnProtocol.wireGuard);
      addTearDown(h.close);
      h.tunnel.disconnectFailure = const NativeVpnException(
        'wireguard_stop_timeout',
      );
      await h.controller.changeLocationAndConnect(_frankfurt02);
      expect(h.controller.tunnelState.phase, VpnRuntimePhase.error);
      h.tunnel._stateEvents.add(
        const VpnRuntimeState(phase: VpnRuntimePhase.idle),
      );
      await Future<void>.delayed(Duration.zero);
      expect(h.controller.selectedLocation?.id, _frankfurt.id);
      expect(h.api.registerDeviceCalls, isEmpty);
      expect(h.tunnel.wireGuardConnections, isEmpty);
    });

    testWidgets('idle before a stop timeout cancels only the move', (
      tester,
    ) async {
      final h = await _switchHarness(active: VpnProtocol.wireGuard);
      addTearDown(h.close);
      final stop = Completer<void>();
      h.tunnel.hooks['disconnect'] = () => stop.future;
      final changing = h.controller.changeLocationAndConnect(_frankfurt02);
      await tester.pump();
      expect(h.tunnel.disconnectCalls, 1);
      h.tunnel.emitState(const VpnRuntimeState(phase: VpnRuntimePhase.idle));
      await tester.pump();
      await tester.pump(const Duration(seconds: 16));
      await changing;
      expect(h.controller.notice?.arguments['code'], 'tunnel_stop_failed');
      expect(h.controller.tunnelState.noTunnelLeft, isTrue);
      stop.complete();
      await tester.pump();
      expect(h.tunnel.wireGuardConnections, isEmpty);
      expect(h.api.registerDeviceCalls, isEmpty);
      expect(h.controller.selectedLocation?.id, _frankfurt.id);
    });

    testWidgets('timed out stop cannot restart after late completion', (
      tester,
    ) async {
      final h = await _switchHarness(active: VpnProtocol.wireGuard);
      addTearDown(h.close);
      final stop = Completer<void>();
      h.tunnel.hooks['disconnect'] = () => stop.future;
      final changing = h.controller.changeLocationAndConnect(_frankfurt02);
      await tester.pump();
      await tester.pump(const Duration(seconds: 16));
      await changing;
      expect(
        h.controller.notice?.arguments['code'],
        'flutter_disconnect_timeout',
      );
      stop.complete();
      await tester.pump();
      h.tunnel._stateEvents.add(
        const VpnRuntimeState(phase: VpnRuntimePhase.idle),
      );
      await tester.pump();
      expect(h.api.registerDeviceCalls, isEmpty);
      expect(h.controller.selectedLocation?.id, _frankfurt.id);
    });

    test(
      'a cancelled move cannot release the quick tile during the next stop',
      () async {
        final h = await _amneziaHarness(
          profiles: {VpnProtocol.wireGuard},
          preference: ProtocolPreference.wireGuard,
        );
        final preparing = Completer<void>();
        h.tunnel.hooks['prepareTunnelRequest'] = () => preparing.future;
        final cancelled = h.controller.changeLocationAndConnect(_frankfurt02);
        await pumpEventQueue();
        expect(h.tunnel.preparedTunnelRequests, ['user-a']);
        await h.controller.cancelConnectionAttempt();
        expect(h.tunnel.appRequests, [true, false]);

        // Android restarted the original tunnel. The new move must hold
        // the tile from the start of its stop through the next connection.
        h.tunnel.emitState(
          VpnRuntimeState(
            phase: VpnRuntimePhase.connected,
            protocol: VpnProtocol.wireGuard,
            locationId: _frankfurt.id,
          ),
        );
        await pumpEventQueue();
        final stopping = Completer<void>();
        h.tunnel.hooks['disconnect'] = () => stopping.future;
        final next = h.controller.changeLocationAndConnect(_frankfurt02);
        await pumpEventQueue();
        expect(h.controller.isDisconnecting, isTrue);
        preparing.complete();
        await cancelled;
        expect(h.tunnel.appRequests, [true, false, true]);
        stopping.complete();
        await next;
        expect(h.tunnel.appRequests, [true, false, true, false]);
        expect(h.tunnel.wireGuardConnections, hasLength(1));
      },
    );

    for (final cancel in [
      'user settings',
      'disconnect',
      'location',
      'logout',
      'device',
    ]) {
      test('cancels during stop on $cancel', () async {
        final h = await _switchHarness(active: VpnProtocol.wireGuard);
        addTearDown(h.close);
        final stop = Completer<void>();
        h.tunnel.hooks['disconnect'] = () => stop.future;
        final changing = h.controller.changeLocationAndConnect(_frankfurt02);
        await Future<void>.delayed(Duration.zero);
        Future<void>? extraStop;
        switch (cancel) {
          case 'user settings':
            h.tunnel.systemProtection = const SystemVpnProtection(
              alwaysOn: true,
            );
            await h.controller.requestUserDisconnect();
          case 'disconnect':
            extraStop = h.controller.disconnect();
          case 'location':
            await h.controller.selectLocation(_frankfurt);
          case 'logout':
            extraStop = h.controller.signOut();
          case 'device':
            h.controller.currentDeviceId = 'different-device';
        }
        stop.complete();
        await changing;
        await extraStop;
        expect(h.api.registerDeviceCalls, isEmpty);
        expect(h.tunnel.wireGuardConnections, isEmpty);
        expect(h.tunnel.openVpnConnections, isEmpty);
        expect(h.controller.isChangingLocation, isFalse);
      });
    }

    for (final state in [
      LocationMigrationStatus.draining,
      LocationMigrationStatus.blocked,
    ]) {
      test('keeps $state visible and resumable after workflow ends', () async {
        final h = await _restoredHarness(
          events: [],
          migrationDelay: (_) async {},
        );
        addTearDown(h.close);
        h.api.locationsResult = const [_frankfurt, _frankfurt02];
        await h.controller.refreshLocations();
        h.api.migrationStartResult = _locationMigration(status: state);
        await h.controller.selectProtocol(VpnProtocol.openVpn);
        h.controller.tunnelState = const VpnRuntimeState(
          phase: VpnRuntimePhase.connected,
          protocol: VpnProtocol.openVpn,
          locationId: 'frankfurt-01',
        );
        await h.controller.changeLocationAndConnect(_frankfurt02);
        expect(h.controller.isChangingLocation, isFalse);
        expect(h.controller.locationMigration?.status, state);
        expect(h.controller.canChangeLocation, isFalse);
        expect(h.tunnel.openVpnConnections, isEmpty);
        h.api.migrationPollResults.add(
          _locationMigration(status: LocationMigrationStatus.ready),
        );
        h.api.deviceListResult = _devices(
          'device-current',
          location: _frankfurt02,
        );
        await h.controller.resumeLocationMigration();
        expect(h.controller.locationMigration, isNull);
        expect(
          h.controller.notice?.arguments['code'],
          isNot('location_migration_ready'),
        );
      });
    }

    test('a migration still pending when its change ends is followed '
        'afterwards', () async {
      final h = await _restoredHarness(
        events: [],
        migrationDelay: (_) async {},
      );
      addTearDown(h.close);
      h.api.locationsResult = const [_frankfurt, _frankfurt02];
      await h.controller.refreshLocations();
      h.api.migrationStartResult = _locationMigration(
        status: LocationMigrationStatus.draining,
      );
      h.api.hooks['getLocationMigration'] = () async =>
          throw const ApiNetworkException();
      await h.controller.selectProtocol(VpnProtocol.openVpn);
      h.controller.tunnelState = const VpnRuntimeState(
        phase: VpnRuntimePhase.connected,
        protocol: VpnProtocol.openVpn,
        locationId: 'frankfurt-01',
      );
      await h.controller.changeLocationAndConnect(_frankfurt02);
      expect(h.controller.isChangingLocation, isFalse);
      expect(h.controller.isLocationMigrationPending, isTrue);
      expect(h.api.startMigrationCalls, hasLength(1));

      // The next tunnel state starts the follow the lost request held.
      final entered = Completer<void>(), release = Completer<void>();
      h.api.hooks['getLocationMigration'] = () {
        entered.complete();
        return release.future;
      };
      h.api.migrationPollResults.add(
        _locationMigration(status: LocationMigrationStatus.ready),
      );
      h.api.deviceListResult = _devices(
        'device-current',
        location: _frankfurt02,
      );
      h.tunnel.emitState(const VpnRuntimeState(phase: VpnRuntimePhase.idle));
      await entered.future.timeout(const Duration(seconds: 2));
      expect(h.controller.isConnecting, isTrue);
      expect(h.controller.isLocationMigrationPending, isTrue);
      release.complete();
      await pumpEventQueue();
      expect(h.controller.isConnecting, isFalse);
      expect(h.controller.locationMigration, isNull);
      expect(h.store.migrations, isEmpty);
      expect(h.controller.activeDeviceLocation?.id, _frankfurt02.id);
      expect(h.api.startMigrationCalls, hasLength(1));
      expect(h.tunnel.openVpnConnections, isEmpty);
    });

    test(
      'cancelling a pending migration retains its lock without restarting',
      () async {
        final pause = Completer<void>();
        final h = await _restoredHarness(
          events: [],
          migrationDelay: (_) => pause.future,
        );
        addTearDown(h.close);
        h.api.locationsResult = const [_frankfurt, _frankfurt02];
        await h.controller.refreshLocations();
        h.api.migrationStartResult = _locationMigration(
          status: LocationMigrationStatus.draining,
        );
        await h.controller.selectProtocol(VpnProtocol.openVpn);
        h.controller.tunnelState = const VpnRuntimeState(
          phase: VpnRuntimePhase.connected,
          protocol: VpnProtocol.openVpn,
          locationId: 'frankfurt-01',
        );
        final changing = h.controller.changeLocationAndConnect(_frankfurt02);
        await Future<void>.delayed(Duration.zero);
        expect(
          h.controller.locationMigration?.status,
          LocationMigrationStatus.draining,
        );
        h.tunnel.systemProtection = const SystemVpnProtection(alwaysOn: true);
        await h.controller.requestUserDisconnect();
        pause.complete();
        await changing;
        expect(
          h.controller.locationMigration?.status,
          LocationMigrationStatus.draining,
        );
        expect(h.controller.canChangeLocation, isFalse);
        expect(h.tunnel.openVpnConnections, isEmpty);
      },
    );

    test('a stop while registration waits cancels native start', () async {
      final h = await _switchHarness();
      addTearDown(h.close);
      final registration = Completer<void>();
      h.api.hooks['registerDevice'] = () => registration.future;
      final changing = h.controller.changeLocationAndConnect(_frankfurt02);
      await Future<void>.delayed(Duration.zero);
      await h.controller.disconnect();
      registration.complete();
      await changing;
      expect(h.tunnel.wireGuardConnections, isEmpty);
    });

    test(
      'reconnecting is available but transitional operations are locked',
      () async {
        final h = await _switchHarness();
        addTearDown(h.close);
        h.controller.tunnelState = const VpnRuntimeState(
          phase: VpnRuntimePhase.connecting,
          protocol: VpnProtocol.openVpn,
          messageCode: 'openvpn_reconnecting',
        );
        expect(h.controller.canChangeLocation, isTrue);
        for (final phase in [
          VpnRuntimePhase.authorizing,
          VpnRuntimePhase.preparing,
          VpnRuntimePhase.connecting,
          VpnRuntimePhase.disconnecting,
        ]) {
          h.controller.tunnelState = VpnRuntimeState(phase: phase);
          expect(h.controller.canChangeLocation, isFalse, reason: phase.name);
        }
        h.controller.tunnelState = const VpnRuntimeState(
          phase: VpnRuntimePhase.idle,
        );
        h.controller.isConnecting = true;
        expect(h.controller.canChangeLocation, isFalse);
        h.controller.isConnecting = false;
        final sessionIdentity = h.controller.locationChangeSessionIdentity;
        await h.controller.signOut();
        expect(h.controller.canChangeLocation, isFalse);
        await h.controller.signIn(
          email: 'client@example.test',
          password: 'secret',
        );
        expect(
          identical(
            sessionIdentity,
            h.controller.locationChangeSessionIdentity,
          ),
          isFalse,
        );
      },
    );
  });

  group('connection cancellation and migration ownership', () {
    setUpAll(() async {
      if (!const bool.fromEnvironment('FUZEVPN_AUDIT_CAPTURES')) return;
      TestWidgetsFlutterBinding.ensureInitialized();
      await (FontLoader(
        'Archivo',
      )..addFont(rootBundle.load('assets/fonts/Archivo-Variable.ttf'))).load();
      await (FontLoader(
        'MaterialIcons',
      )..addFont(rootBundle.load('fonts/MaterialIcons-Regular.otf'))).load();
    });

    Future<void> showControls(
      WidgetTester tester,
      VpnAppController controller,
    ) => tester.pumpWidget(
      MaterialApp(
        theme: FuzeVpnTheme.light(),
        locale: const Locale('fr'),
        localizationsDelegates: AppLocalizationDelegates.all,
        supportedLocales: AppLocalizations.supportedLocales,
        home: Scaffold(
          body: ListenableBuilder(
            listenable: controller,
            builder: (context, _) => RepaintBoundary(
              key: const ValueKey('connection-audit-preview'),
              child: ColoredBox(
                color: Theme.of(context).scaffoldBackgroundColor,
                child: SingleChildScrollView(
                  padding: const EdgeInsets.all(24),
                  child: Column(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      PrimaryVpnAction(controller: controller),
                      const SizedBox(height: 16),
                      ProtocolOptions(controller: controller),
                    ],
                  ),
                ),
              ),
            ),
          ),
        ),
      ),
    );

    testWidgets('protocol tap cannot abandon an accepted migration', (
      tester,
    ) async {
      final h = await _restoredHarness(
        events: [],
        migrationDelay: (_) async {},
      );
      addTearDown(h.close);
      h.api.locationsResult = const [_frankfurt, _frankfurt02];
      await h.controller.refreshLocations();
      await h.controller.selectProtocol(VpnProtocol.openVpn);
      h.controller.tunnelState = const VpnRuntimeState(
        phase: VpnRuntimePhase.connected,
        protocol: VpnProtocol.openVpn,
        locationId: 'frankfurt-01',
      );
      final entered = Completer<void>(), release = Completer<void>();
      h.api.hooks['startLocationMigration'] = () async {
        entered.complete();
        await release.future;
      };
      h.api.migrationStartResult = _locationMigration(
        status: LocationMigrationStatus.blocked,
      );
      final changing = h.controller.changeLocationAndConnect(_frankfurt02);
      await tester.pump();
      await entered.future;
      await showControls(tester, h.controller);
      await tester.tap(find.byType(ExpansionTile));
      await tester.pumpAndSettle();
      final protocol = find.widgetWithText(ProtocolOptionTile, 'WireGuard');
      expect(tester.widget<ProtocolOptionTile>(protocol).onSelected, isNull);
      await tester.tap(protocol);
      await h.controller.selectProtocol(VpnProtocol.wireGuard);
      expect(h.controller.selectedProtocol, VpnProtocol.openVpn);
      expect(h.controller.isConnecting, isTrue);
      expect(h.controller.isStartingLocationMigration, isTrue);
      if (const bool.fromEnvironment('FUZEVPN_AUDIT_CAPTURES')) {
        await expectLater(
          find.byKey(const ValueKey('connection-audit-preview')),
          matchesGoldenFile(
            '../build/reports/audit-fixes-2026-09-30/connection-protocol-locked.png',
          ),
        );
      }
      release.complete();
      await changing;
      await tester.pump();
      expect(
        h.controller.locationMigration?.status,
        LocationMigrationStatus.blocked,
      );
      expect(h.store.migrations['user-a/device-current'], isNotNull);
      expect(h.tunnel.openVpnConnections, isEmpty);
      expect(h.api.migrationPollCalls, isEmpty);
      h.api.migrationPollResults.add(
        _locationMigration(status: LocationMigrationStatus.ready),
      );
      h.api.deviceListResult = _devices(
        'device-current',
        location: _frankfurt02,
      );
      await h.controller.resumeLocationMigration();
      expect(h.controller.locationMigration, isNull);
      expect(h.tunnel.openVpnConnections, isEmpty);
    });

    for (final status in LocationMigrationStatus.values) {
      test(
        'late accepted $status migration survives cancel without connecting',
        () async {
          final h = await _restoredHarness(
            events: [],
            migrationDelay: (_) async {},
          );
          addTearDown(h.close);
          h.api.locationsResult = const [_frankfurt, _frankfurt02];
          await h.controller.refreshLocations();
          await h.controller.selectProtocol(VpnProtocol.openVpn);
          final entered = Completer<void>(), release = Completer<void>();
          h.api.hooks['startLocationMigration'] = () async {
            entered.complete();
            await release.future;
          };
          h.api.migrationStartResult = _locationMigration(status: status);
          final changing = h.controller.changeLocationAndConnect(_frankfurt02);
          await entered.future;
          await h.controller.cancelConnectionAttempt();
          expect(h.controller.isConnecting, isFalse);
          expect(h.controller.isLocationMigrationLocked, isTrue);
          await h.controller.selectProtocol(VpnProtocol.wireGuard);
          await h.controller.connect();
          expect(h.controller.selectedProtocol, VpnProtocol.openVpn);
          expect(h.api.startMigrationCalls, isEmpty);
          release.complete();
          await changing;
          expect(h.controller.isStartingLocationMigration, isFalse);
          expect(h.controller.locationMigration?.status, status);
          expect(h.store.migrations['user-a/device-current']?.status, status);
          expect(h.api.migrationPollCalls, isEmpty);
          expect(h.tunnel.openVpnConnections, isEmpty);
          expect(h.tunnel.wireGuardConnections, isEmpty);
          h.api.migrationPollResults.add(
            _locationMigration(status: LocationMigrationStatus.ready),
          );
          h.api.deviceListResult = _devices(
            'device-current',
            location: _frankfurt02,
          );
          await h.controller.resumeLocationMigration();
          expect(h.controller.locationMigration, isNull);
          expect(h.tunnel.openVpnConnections, isEmpty);
        },
      );
    }

    for (final replacement in ['device ABA', 'session ABA', 'account']) {
      test(
        'late accepted migration cannot survive $replacement replacement',
        () async {
          final h = await _restoredHarness(events: []);
          addTearDown(h.close);
          h.api.locationsResult = const [_frankfurt, _frankfurt02];
          await h.controller.refreshLocations();
          await h.controller.selectProtocol(VpnProtocol.openVpn);
          final entered = Completer<void>(), release = Completer<void>();
          h.api.hooks['startLocationMigration'] = () async {
            entered.complete();
            await release.future;
          };
          final changing = h.controller.changeLocationAndConnect(_frankfurt02);
          await entered.future;
          await h.controller.cancelConnectionAttempt();
          if (replacement == 'device ABA') {
            h.controller.currentDeviceId = 'device-new';
            h.controller.currentDeviceId = 'device-current';
          } else {
            await h.controller.signOut();
            if (replacement == 'account') {
              h.api.loginResult = _session('session-b');
              h.api.profilesByToken['session-b'] = _profile('user-b');
              h.api.deviceListResult = _devices('device-b');
              h.store.deviceIds['user-b'] = 'device-b';
            }
            await h.controller.signIn(
              email: 'client@example.test',
              password: 'secret',
            );
          }
          release.complete();
          await changing;
          expect(h.store.migrations, isEmpty);
          expect(h.controller.locationMigration, isNull);
          expect(h.api.migrationPollCalls, isEmpty);
          expect(h.tunnel.openVpnConnections, isEmpty);
        },
      );
    }

    for (final protocol in VpnProtocol.values) {
      final stages = [
        'prepareTunnelRequest',
        'locations',
        'requestVpnPermission',
        ...switch (protocol) {
          VpnProtocol.wireGuard => ['registerDevice', 'connectWireGuard'],
          VpnProtocol.openVpn => [
            'registerDevice',
            'createOpenVpnProfile',
            'getOrCreateOpenVpnCsr',
            'connectOpenVpn',
          ],
          VpnProtocol.amneziaWg => [
            'getOrCreateAmneziaPublicKey',
            'createAmneziaDevice',
            'connectAmneziaWg',
          ],
        },
      ];
      for (final stage in stages) {
        testWidgets('initial $protocol connection can cancel during $stage', (
          tester,
        ) async {
          final h = await _initialConnectionHarness(protocol);
          await h.controller.selectProtocol(protocol);
          final entered = Completer<void>(), release = Completer<void>();
          Future<void> pause() async {
            entered.complete();
            await release.future;
          }

          if ([
            'locations',
            'registerDevice',
            'createOpenVpnProfile',
            'createAmneziaDevice',
          ].contains(stage)) {
            h.api.hooks[stage] = pause;
          } else {
            h.tunnel.hooks[stage] = pause;
          }
          final connecting = h.controller.connect();
          await tester.pump();
          expect(entered.isCompleted, isTrue, reason: '$protocol: $stage');
          if (stage == 'requestVpnPermission') {
            h.controller.tunnelState = VpnRuntimeState(
              phase: VpnRuntimePhase.authorizing,
              protocol: protocol,
            );
          } else if (stage.startsWith('connect')) {
            h.controller.tunnelState = VpnRuntimeState(
              phase: VpnRuntimePhase.connecting,
              protocol: protocol,
            );
          }
          // The card states the attempt from the tap, like the Cancel button.
          expect(
            h.controller.presentedTunnelPhase,
            stage == 'requestVpnPermission'
                ? VpnRuntimePhase.authorizing
                : stage.startsWith('connect')
                ? VpnRuntimePhase.connecting
                : VpnRuntimePhase.preparing,
          );
          await showControls(tester, h.controller);
          final cancel = find.widgetWithText(FilledButton, 'Annuler');
          expect(tester.widget<FilledButton>(cancel).onPressed, isNotNull);
          if (stage == 'registerDevice' &&
              protocol == VpnProtocol.openVpn &&
              const bool.fromEnvironment('FUZEVPN_AUDIT_CAPTURES')) {
            await expectLater(
              find.byKey(const ValueKey('connection-audit-preview')),
              matchesGoldenFile(
                '../build/reports/audit-fixes-2026-09-30/connection-cancel.png',
              ),
            );
          }
          final stopping = Completer<void>();
          h.tunnel.hooks['disconnect'] = () => stopping.future;
          await tester.tap(cancel);
          await tester.pump();
          expect(h.controller.isDisconnecting, isTrue);
          expect(h.controller.isConnecting, isFalse);
          expect(h.tunnel.disconnectCalls, 1);
          await h.controller.connect();
          final tunnel = h.tunnel;
          int connectionCalls() =>
              tunnel.wireGuardConnections.length +
              tunnel.openVpnConnections.length +
              (tunnel is _AmneziaTunnel ? tunnel.amneziaConnections.length : 0);
          final before = connectionCalls();
          stopping.complete();
          await tester.pump();
          release.complete();
          await connecting;
          await tester.pump();
          expect(h.controller.tunnelState.phase, VpnRuntimePhase.idle);
          expect(h.controller.isDisconnecting, isFalse);
          expect(connectionCalls(), before);
          expect(before, stage.startsWith('connect') ? 1 : 0);
          expect(h.controller.notice, isNull);
        });
      }
    }

    for (final phase in [
      VpnRuntimePhase.authorizing,
      VpnRuntimePhase.preparing,
      VpnRuntimePhase.connecting,
    ]) {
      testWidgets('native $phase can cancel after controller future returns', (
        tester,
      ) async {
        final h = await _signedInHarness();
        addTearDown(h.close);
        h.controller.tunnelState = VpnRuntimeState(
          phase: phase,
          protocol: VpnProtocol.openVpn,
        );
        expect(h.controller.isConnecting, isFalse);
        await showControls(tester, h.controller);
        await tester.tap(find.widgetWithText(FilledButton, 'Annuler'));
        await tester.pump();
        expect(h.tunnel.disconnectCalls, 1);
        expect(h.controller.tunnelState.phase, VpnRuntimePhase.idle);
        expect(h.tunnel.openVpnConnections, isEmpty);
      });
    }

    // VM 31/10, Android 14 tablet: the tunnel connected while the last frame
    // still showed Annuler; the tap then hit a controller already connected.
    testWidgets(
      'a stale Annuler tap after the tunnel connected still stops it',
      (tester) async {
        final h = await _signedInHarness();
        addTearDown(h.close);
        h.tunnel.systemProtection = const SystemVpnProtection(
          alwaysOn: false,
          lockdown: false,
        );
        h.controller.tunnelState = const VpnRuntimeState(
          phase: VpnRuntimePhase.connecting,
          protocol: VpnProtocol.wireGuard,
        );
        await showControls(tester, h.controller);
        final cancel = find.widgetWithText(FilledButton, 'Annuler');
        expect(cancel, findsOneWidget);
        h.controller.tunnelState = const VpnRuntimeState(
          phase: VpnRuntimePhase.connected,
          protocol: VpnProtocol.wireGuard,
        );
        expect(h.controller.canCancelConnectionAttempt, isFalse);
        // No pump: the tap hits the frame that still shows Annuler.
        await tester.tap(cancel);
        await tester.pump();
        await tester.pump();
        expect(h.tunnel.openVpnSettingsCalls, 0);
        expect(h.tunnel.disconnectByUserCalls, 1);
        expect(h.tunnel.disconnectCalls, 1);
        expect(h.controller.tunnelState.phase, VpnRuntimePhase.idle);
      },
    );

    test(
      'a failed cancellation keeps the native stop error actionable',
      () async {
        final h = await _signedInHarness();
        addTearDown(h.close);
        final entered = Completer<void>(), release = Completer<void>();
        h.api.hooks['registerDevice'] = () async {
          entered.complete();
          await release.future;
        };
        final connecting = h.controller.connect();
        await entered.future;
        h.tunnel.disconnectFailure = const NativeVpnException(
          'wireguard_stop_timeout',
        );
        await h.controller.cancelConnectionAttempt();
        release.complete();
        await connecting;
        expect(h.controller.tunnelState.phase, VpnRuntimePhase.error);
        expect(h.controller.tunnelState.messageCode, 'wireguard_stop_timeout');
        expect(h.controller.notice, isNotNull);
        expect(h.tunnel.wireGuardConnections, isEmpty);
      },
    );

    for (final protocol in VpnProtocol.values) {
      testWidgets('a hidden app samples $protocol only when needed', (
        tester,
      ) async {
        final h = await _signedInHarness();
        addTearDown(h.close);
        h.tunnel.emitState(
          VpnRuntimeState(phase: VpnRuntimePhase.connected, protocol: protocol),
        );
        await tester.pump();
        // Inactive (split screen, notification shade): still on screen.
        h.controller.onAppPaused(hidden: false);
        final visible = h.tunnel.getStateCalls;
        await tester.pump(const Duration(seconds: 3));
        expect(h.tunnel.getStateCalls - visible, greaterThan(1));
        h.controller.onAppPaused();
        // Shown again without focus (hidden -> inactive): sampling resumes.
        h.controller.onAppPaused(hidden: false);
        final shown = h.tunnel.getStateCalls;
        await tester.pump(const Duration(seconds: 3));
        expect(h.tunnel.getStateCalls - shown, greaterThan(1));
        h.controller.onAppPaused();
        final before = h.tunnel.getStateCalls;
        await tester.pump(const Duration(seconds: 5));
        // OpenVPN keeps sampling: it is one of its failure detection paths.
        expect(
          h.tunnel.getStateCalls - before,
          protocol == VpnProtocol.openVpn ? greaterThan(3) : 0,
        );
        await h.controller.onAppResumed();
        final resumed = h.tunnel.getStateCalls;
        await tester.pump(const Duration(seconds: 3));
        expect(h.tunnel.getStateCalls - resumed, greaterThan(1));
        h.tunnel.emitState(const VpnRuntimeState(phase: VpnRuntimePhase.idle));
        await tester.pump();
      });
    }

    test(
      'a sample that only moves counters notifies only the metrics',
      () async {
        final h = await _signedInHarness();
        addTearDown(h.close);
        h.tunnel.emitState(
          const VpnRuntimeState(
            phase: VpnRuntimePhase.connected,
            protocol: VpnProtocol.wireGuard,
            receivedBytes: 1,
            sentBytes: 1,
          ),
        );
        await Future<void>.delayed(Duration.zero);
        var notified = 0, samples = 0;
        h.controller.addListener(() => notified++);
        h.controller.tunnelSamples.addListener(() => samples++);
        h.tunnel.emitState(
          const VpnRuntimeState(
            phase: VpnRuntimePhase.connected,
            protocol: VpnProtocol.wireGuard,
            receivedBytes: 2048,
            sentBytes: 512,
          ),
        );
        await Future<void>.delayed(Duration.zero);
        expect(h.controller.tunnelState.receivedBytes, 2048);
        expect(samples, 1);
        expect(notified, 0);
        // Anything else (here the end of the tunnel) still notifies everyone.
        h.tunnel.emitState(const VpnRuntimeState(phase: VpnRuntimePhase.idle));
        await Future<void>.delayed(Duration.zero);
        expect(samples, 2);
        expect(notified, greaterThan(0));
      },
    );

    test('a sample that also changes the transport notifies everyone', () async {
      final h = await _signedInHarness();
      addTearDown(h.close);
      VpnRuntimeState through(VpnTransport transport, int received) =>
          VpnRuntimeState(
            phase: VpnRuntimePhase.connected,
            protocol: VpnProtocol.wireGuard,
            transport: transport,
            receivedBytes: received,
          );
      h.tunnel.emitState(through(VpnTransport.stealth, 1));
      await Future<void>.delayed(Duration.zero);
      // The banner names the protocol from this value.
      VpnTransport? shown = h.controller.tunnelState.transport;
      h.controller.addListener(
        () => shown = h.controller.tunnelState.transport,
      );
      h.tunnel.emitState(through(VpnTransport.direct, 2));
      await Future<void>.delayed(Duration.zero);
      expect(shown, VpnTransport.direct);
    });

    testWidgets('unavailable counters stay distinct from measured zero', (
      tester,
    ) async {
      final h = await _signedInHarness();
      addTearDown(h.close);
      h.controller.tunnelState = const VpnRuntimeState(
        phase: VpnRuntimePhase.connected,
        protocol: VpnProtocol.openVpn,
        locationName: 'Frankfurt 1',
      );
      await tester.pumpWidget(
        MaterialApp(
          locale: const Locale('fr'),
          localizationsDelegates: AppLocalizationDelegates.all,
          supportedLocales: AppLocalizations.supportedLocales,
          home: Scaffold(body: TunnelMetricsCard(controller: h.controller)),
        ),
      );
      await tester.tap(find.byType(ExpansionTile));
      await tester.pumpAndSettle();
      expect(find.text('—'), findsNWidgets(3));
      expect(find.text('0 B'), findsNothing);
      h.controller.tunnelState = const VpnRuntimeState(
        phase: VpnRuntimePhase.connected,
        protocol: VpnProtocol.openVpn,
        locationName: 'Frankfurt 1',
        receivedBytes: 0,
        sentBytes: 0,
      );
      await tester.pumpWidget(
        MaterialApp(
          locale: const Locale('fr'),
          localizationsDelegates: AppLocalizationDelegates.all,
          supportedLocales: AppLocalizations.supportedLocales,
          home: Scaffold(body: TunnelMetricsCard(controller: h.controller)),
        ),
      );
      expect(find.text('—'), findsOneWidget);
      expect(find.text('0 B'), findsNWidgets(2));
    });
  });

  group('A16-ui-l10n-02 slow location migration notice', () {
    test('names the destination of a migration still draining', () async {
      final api = _FakeApi()
        ..profilesByToken['session-a'] = _profile('user-a')
        ..locationsResult = [_frankfurt, _frankfurt02]
        ..deviceListResult = _devices('device-current')
        ..deviceConfiguration = _wireGuardConfigurationFor('device-current')
        ..openVpnActivation = _openVpnActivation('device-current');
      final store = _FakeSessionStore()
        ..storedSession = _session('session-a')
        ..deviceIds['user-a'] = 'device-current';
      final tunnel = _FakeTunnel();
      final controller = VpnAppController(
        api: api,
        sessionStore: store..tunnel = tunnel,
        preferences: _FakePreferences()..selectedProtocol = 'openvpn',
        tunnel: tunnel,
        migrationDelay: (_) => Future<void>.value(),
        migrationMaxPollAttempts: 1,
      );
      addTearDown(() async {
        controller.dispose();
        await tunnel.close();
      });
      await controller.initialize();
      await controller.selectProtocol(VpnProtocol.openVpn);
      await controller.selectLocation(_frankfurt02);
      api.migrationStartResult = _locationMigration(
        status: LocationMigrationStatus.draining,
      );
      api.migrationPollResults.add(
        _locationMigration(status: LocationMigrationStatus.draining),
      );
      await controller.connect();
      expect(controller.notice?.arguments['code'], 'location_migration_slow');
      expect(controller.notice?.kind, AppNoticeKind.information);
      expect(controller.notice?.arguments['target'], _frankfurt02.displayName);
      expect(controller.locationMigration?.targetLocationId, _frankfurt02.id);
      expect(tunnel.openVpnConnections, isEmpty);
    });
  });
}
