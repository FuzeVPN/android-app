part of '../app_controller_test.dart';

/// Choices storage refuses to read, one by one, as a Keystore busy for a
/// moment does.
class _ChoicePreferences extends _FakePreferences {
  _ChoicePreferences(this.unreadable) {
    themeMode = 'dark';
    locale = 'es';
  }

  final Set<String> unreadable;
  final reads = <String>[];
  NativeVpnException failure = const NativeVpnException(
    'secure_storage_read_failed',
  );

  /// Holds the answer of the next reads.
  Completer<void>? pending;

  Future<String?> _read(String key, String? value) async {
    reads.add(key);
    await pending?.future;
    if (unreadable.contains(key)) throw failure;
    return value;
  }

  @override
  Future<String?> readThemeMode() => _read('theme', themeMode);
  @override
  Future<String?> readLocale() => _read('locale', locale);
  @override
  Future<String?> readSelectedProtocol() => _read('protocol', selectedProtocol);
  @override
  Future<String?> readSelectedLocation() => _read('location', selectedLocation);

  bool writeRefused = false;

  @override
  Future<void> writeSelectedLocation(String value) async {
    if (writeRefused) {
      throw const NativeVpnException('secure_storage_write_failed');
    }
    await super.writeSelectedLocation(value);
  }
}

class _SlowTheme extends _ChoicePreferences {
  _SlowTheme() : super({'locale'});

  final theme = Completer<void>();

  @override
  Future<String?> readThemeMode() async {
    await theme.future;
    return super.readThemeMode();
  }
}

class _ChoiceTunnel extends _NodeTunnel
    implements VpnNotificationLocaleGateway {
  final notificationLocales = <String?>[];

  @override
  Future<void> setNotificationLocale(String? languageCode) async =>
      notificationLocales.add(languageCode);
}

void unreadChoicesTests() {
  const refused = NativeVpnException('secure_storage_read_failed');
  const told = 'notice.choicesUnread.message';
  const every = {'theme', 'locale', 'protocol', 'location'};

  /// The device, its profiles and the choices are all at Frankfurt 2, in
  /// AmneziaWG: without them, the app shows Automatic and Frankfurt 1.
  Future<(_DeviceHarness, _ChoicePreferences, _ChoiceTunnel)> start(
    Set<String> unreadable, {
    bool sessionUnreadable = false,
    NativeVpnException failure = refused,
  }) async {
    final preferences = _ChoicePreferences({...unreadable})..failure = failure;
    final tunnel = _ChoiceTunnel();
    final h = await _deviceHarness(
      preference: ProtocolPreference.amneziaWg,
      at: _frankfurt02,
      withTunnel: tunnel,
      preferences: preferences,
      readFailure: sessionUnreadable ? refused : null,
    );
    return (h, preferences, tunnel);
  }

  (ThemeMode, String?, ProtocolPreference, String?) choices(_DeviceHarness h) =>
      (
        h.controller.themeMode,
        h.controller.locale?.toLanguageTag(),
        h.controller.protocolPreference,
        h.controller.selectedLocation?.id,
      );
  final saved = (
    ThemeMode.dark,
    'es',
    ProtocolPreference.amneziaWg,
    _frankfurt02.id,
  );

  test('startup reads independent preferences together and publishes the '
      'language before waiting for connection choices', () async {
    final preferences = _ChoicePreferences({});
    final themeAndLocale = preferences.pending = Completer<void>();
    final tunnel = _ChoiceTunnel();
    final controller = _controller(
      api: _FakeApi(),
      store: _FakeSessionStore(),
      preferences: preferences,
      tunnel: tunnel,
    );
    addTearDown(() async {
      controller.dispose();
      await tunnel.close();
    });
    final startup = controller.initialize();
    await pumpEventQueue();
    expect(preferences.reads, ['theme', 'locale']);
    final connectionChoices = preferences.pending = Completer<void>();
    themeAndLocale.complete();
    await pumpEventQueue();
    expect(preferences.reads, ['theme', 'locale', 'protocol', 'location']);
    expect(controller.themeMode, ThemeMode.dark);
    expect(controller.locale?.languageCode, 'es');
    expect(tunnel.notificationLocales, ['es']);
    expect(controller.isInitializing, isTrue);
    connectionChoices.complete();
    await startup;
    expect(controller.isInitializing, isFalse);
  });

  test(
    'resume cannot lose a recovered locale while the theme is pending',
    () async {
      final preferences = _SlowTheme();
      final tunnel = _ChoiceTunnel();
      final controller = _controller(
        api: _FakeApi(),
        store: _FakeSessionStore(),
        preferences: preferences,
        tunnel: tunnel,
      );
      addTearDown(() async {
        controller.dispose();
        await tunnel.close();
      });
      final startup = controller.initialize();
      await pumpEventQueue();
      expect(preferences.reads, ['locale']);
      preferences.unreadable.clear();
      await controller.onAppResumed();
      preferences.theme.complete();
      await startup;
      expect(controller.locale?.languageCode, 'es');
      expect(tunnel.notificationLocales, ['es']);
    },
  );

  group('Choices storage cannot read at startup', () {
    for (final unreadable in [
      <String>{},
      for (final key in every) {key},
      every,
    ]) {
      for (final occasion in [
        'retry',
        'resume',
        // The theme and the language do not hold a connection back.
        if (unreadable.length != 1 ||
            unreadable.contains('protocol') ||
            unreadable.contains('location'))
          'connection',
      ]) {
        test('come back at the next $occasion ($unreadable)', () async {
          final (h, preferences, tunnel) = await start(
            unreadable,
            sessionUnreadable: occasion == 'retry',
          );
          // A choice not read is not one never made.
          expect(
            choices(h),
            unreadable.isEmpty && occasion != 'retry' ? saved : anything,
          );
          expect(
            tunnel.notificationLocales,
            unreadable.contains('locale') ? isEmpty : ['es'],
          );
          preferences.unreadable.clear();
          preferences.reads.clear();
          h.store.readFailure = null;

          switch (occasion) {
            case 'retry':
              await h.controller.retryAccountRestoration();
            case 'resume':
              await h.controller.onAppResumed();
            default:
              await h.controller.connect();
          }
          await pumpEventQueue();

          expect(h.controller.isSignedIn, isTrue);
          expect(choices(h), saved);
          expect(tunnel.notificationLocales.last, 'es');
          expect(preferences.reads.toSet(), unreadable);
          expect(preferences.reads, hasLength(unreadable.length));
          expect(h.controller.notice, isNull);
          // Nothing was moved to the location shown meanwhile.
          expect(h.server.at.id, _frankfurt02.id);
          if (occasion == 'connection') {
            expect(h.controller.isConnected, isTrue);
            expect(h.tunnel.starts, [
              (
                'user-a',
                'device-current',
                _frankfurt02.id,
                ProtocolPreference.amneziaWg,
              ),
            ]);
          } else {
            expect(h.tunnel.starts, isEmpty);
          }
        });
      }
    }

    test('are read again before the end of that startup', () async {
      final preferences = _ChoicePreferences({...every});
      final h = await _deviceHarness(
        preference: ProtocolPreference.amneziaWg,
        at: _frankfurt02,
        preferences: preferences,
        prepare: (server, _) =>
            server.hooks['me'] = () async => preferences.unreadable.clear(),
      );
      expect(choices(h), saved);
      expect(h.controller.notice, isNull);
    });

    test('are told once when they stay unread, then at each connection, '
        'which is not held back', () async {
      final (h, preferences, _) = await start({'protocol', 'location'});
      expect(h.controller.notice?.messageKey, told);
      h.controller.clearNotice();
      await h.controller.onAppResumed();
      await pumpEventQueue();
      expect(h.controller.notice, isNull);

      await h.controller.connect();
      await pumpEventQueue();
      expect(h.controller.isConnected, isTrue);
      expect(h.tunnel.starts.last.$3, h.controller.selectedLocation?.id);
      expect(h.controller.notice?.messageKey, told);

      // Read at last, they are shown and the notice goes.
      await h.controller.disconnect();
      preferences.unreadable.clear();
      await h.controller.onAppResumed();
      await pumpEventQueue();
      expect(choices(h), saved);
      expect(h.controller.notice, isNull);
    });

    test('of the interface alone are not told', () async {
      final (h, _, _) = await start({'theme', 'locale'});
      expect(h.controller.notice, isNull);
    });

    test('lost for good are choices never made', () async {
      final (h, preferences, _) = await start(
        every,
        failure: const NativeVpnException('secure_storage_corrupt'),
      );
      expect(h.controller.notice, isNull);
      preferences.reads.clear();
      await h.controller.onAppResumed();
      await h.controller.connect();
      await pumpEventQueue();
      expect(preferences.reads, isEmpty);
    });

    for (final during in [false, true]) {
      test('never replace a newer one (during the read: $during)', () async {
        final (h, preferences, tunnel) = await start(every);
        preferences.unreadable.clear();
        preferences.reads.clear();
        final pending = preferences.pending = Completer<void>();
        Future<void>? resuming;
        if (during) {
          resuming = h.controller.onAppResumed();
          await pumpEventQueue();
          expect(preferences.reads, hasLength(every.length));
        }
        final other = h.controller.locations.firstWhere(
          (location) => location.id == _frankfurt.id,
        );
        await h.controller.setThemeMode(ThemeMode.light);
        await h.controller.setLocale(const Locale('de'));
        await h.controller.selectProtocolPreference(
          ProtocolPreference.wireGuard,
        );
        await h.controller.selectLocation(other);
        pending.complete();
        await (resuming ?? h.controller.onAppResumed());
        await pumpEventQueue();
        expect(choices(h), (
          ThemeMode.light,
          'de',
          ProtocolPreference.wireGuard,
          _frankfurt.id,
        ));
        expect(tunnel.notificationLocales.last, 'de');
        if (!during) expect(preferences.reads, isEmpty);
      });
    }

    test('leave a connection the user can cancel while they are read '
        'again', () async {
      final (h, preferences, _) = await start({'protocol', 'location'});
      preferences.unreadable.clear();
      final pending = preferences.pending = Completer<void>();
      final connecting = h.controller.connect();
      await pumpEventQueue();
      expect(h.controller.isConnecting, isTrue);
      expect(h.controller.canCancelConnectionAttempt, isTrue);
      await h.controller.cancelConnectionAttempt();
      expect(h.controller.isConnecting, isFalse);
      pending.complete();
      await connecting;
      await pumpEventQueue();
      expect(h.tunnel.starts, isEmpty);
      expect(h.controller.isConnected, isFalse);
      expect(choices(h), saved);
    });

    test('never change a connection already under way', () async {
      final (h, preferences, _) = await start({'protocol', 'location'});
      final release = Completer<void>(), entered = Completer<void>();
      h.tunnel.hooks['prepareTunnelRequest'] = () async {
        entered.complete();
        await release.future;
      };
      final connecting = h.controller.connect();
      await entered.future;
      final shown = choices(h);
      preferences.unreadable.clear();
      await h.controller.onAppResumed();
      await pumpEventQueue();
      expect(choices(h), shown);
      release.complete();
      await connecting;
      await pumpEventQueue();
      expect(h.tunnel.starts.last.$3, _frankfurt.id);
      expect(h.tunnel.starts.last.$4, ProtocolPreference.automatic);
    });

    test('decide the protocol of a change of location too', () async {
      final (h, preferences, _) = await start({'protocol', 'location'});
      preferences.unreadable.clear();
      await h.controller.changeLocationAndConnect(
        h.controller.locations.firstWhere((item) => item.id == _frankfurt.id),
      );
      await pumpEventQueue();
      expect(h.controller.selectedLocation?.id, _frankfurt.id);
      expect(h.controller.protocolPreference, ProtocolPreference.amneziaWg);
      expect(h.controller.isConnected, isTrue);
      expect(h.tunnel.amneziaConnections, isNotEmpty);
      expect(h.tunnel.wireGuardConnections, isEmpty);
      expect(h.tunnel.starts, isEmpty);
    });

    // Applying a list of apps keeps the protocol of its tunnel: the choice
    // shown while the saved one is unread covers none.
    for (final choice in ProtocolPreference.values) {
      for (final read in [true, false]) {
        test('never replace the protocol of a tunnel reconnected at its place '
            '(${choice.name}, read again: $read)', () async {
          final preferences = _ChoicePreferences({'protocol'});
          final h = await _deviceHarness(
            preference: choice,
            stealth: true,
            preferences: preferences,
          );
          h.tunnel.emitState(
            VpnRuntimeState(
              phase: VpnRuntimePhase.connected,
              protocol: choice.engine,
              transport: choice == ProtocolPreference.stealth
                  ? VpnTransport.stealth
                  : VpnTransport.direct,
              locationId: _frankfurt.id,
              connectedAt: DateTime.now(),
            ),
          );
          await pumpEventQueue();
          expect(h.controller.isConnected, isTrue);
          if (read) preferences.unreadable.clear();
          h.tunnel.starts.clear();

          await h.controller.changeLocationAndConnect(
            h.controller.selectedLocation!,
            reconnect: true,
          );
          await pumpEventQueue();

          if (choice == ProtocolPreference.openVpn) {
            expect(h.tunnel.openVpnConnections, hasLength(1));
            expect(h.tunnel.starts, isEmpty);
          } else {
            expect(h.tunnel.starts.map((start) => start.$4), [
              // Its tunnel is a direct WireGuard one.
              if (choice == ProtocolPreference.automatic && !read)
                ProtocolPreference.wireGuard
              else
                choice,
            ]);
          }
          expect(
            h.controller.protocolPreference,
            read ? choice : ProtocolPreference.automatic,
          );
        });
      }
    }

    for (final by in ['the tile', 'the app', 'the permanent VPN settings']) {
      test('never start again a tunnel $by stops while its reconnection reads '
          'them', () async {
        final (h, preferences, _) = await start({'protocol'});
        await h.controller.connect();
        await pumpEventQueue();
        expect(h.controller.isConnected, isTrue);
        h.tunnel.starts.clear();
        preferences.unreadable.clear();
        final pending = preferences.pending = Completer<void>();
        final reconnecting = h.controller.changeLocationAndConnect(
          h.controller.selectedLocation!,
          reconnect: true,
        );
        await pumpEventQueue();
        // The tunnel in place protects the traffic meanwhile.
        expect(h.controller.isConnected, isTrue);
        if (by == 'the tile') {
          h.tunnel.emitState(
            const VpnRuntimeState(phase: VpnRuntimePhase.idle),
          );
        } else {
          final alwaysOn = by != 'the app';
          h.tunnel.systemProtection = SystemVpnProtection(
            alwaysOn: alwaysOn,
            lockdown: false,
          );
          await h.controller.requestUserDisconnect();
          expect(h.tunnel.openVpnSettingsCalls, alwaysOn ? 1 : 0);
        }
        await pumpEventQueue();
        pending.complete();
        await reconnecting;
        await pumpEventQueue();
        expect(h.tunnel.starts, isEmpty);
        // Android's settings, once opened, stop that one themselves.
        expect(h.controller.isConnected, by == 'the permanent VPN settings');
        expect(h.controller.isConnecting, isFalse);
      });
    }

    test('give their place to the cause of a tunnel that falls', () async {
      final (h, _, _) = await start({'protocol', 'location'});
      await h.controller.connect();
      await pumpEventQueue();
      expect(h.controller.isConnected, isTrue);
      expect(h.controller.notice?.messageKey, told);
      h.tunnel.emitState(
        const VpnRuntimeState(
          phase: VpnRuntimePhase.error,
          protocol: VpnProtocol.wireGuard,
          messageCode: 'tunnel_disconnected',
          noTunnelLeft: true,
        ),
      );
      await pumpEventQueue();
      expect(h.controller.notice?.titleKey, 'notice.native.title');
      expect(h.controller.notice?.arguments['code'], 'tunnel_disconnected');
    });

    test('give their place to the entries a Stealth recovery lacks', () async {
      final (h, _, _) = await start({'protocol', 'location'});
      await h.controller.connect();
      await pumpEventQueue();
      expect(h.controller.notice?.messageKey, told);
      h.tunnel.emitState(
        const VpnRuntimeState(
          phase: VpnRuntimePhase.connecting,
          protocol: VpnProtocol.wireGuard,
          messageCode: VpnRuntimeState.stealthRecoveryStalledCode,
        ),
      );
      await pumpEventQueue();
      expect(h.controller.notice?.titleKey, 'notice.native.title');
      expect(
        h.controller.notice?.arguments['code'],
        'stealth_entries_unavailable',
      );
    });

    test('give their place to the update Stealth asks for', () async {
      final h = await _stealthHarness(
        withPreferences: _ChoicePreferences({'protocol'}),
      );
      addTearDown(h.close);
      expect(h.controller.notice?.messageKey, told);
      h.api.entriesAnswers.add(
        const ApiException(
          statusCode: 409,
          errorCode: 'stealth_engine_outdated',
        ),
      );
      await h.controller.connect();
      await pumpEventQueue();
      expect(h.tunnel.wireGuardConnections, hasLength(1));
      expect(h.controller.stealthUpdateRequired, isTrue);
      expect(h.controller.notice?.arguments['code'], 'stealth_update_required');
    });

    test('give their place to a device removed from the account', () async {
      final (h, _, _) = await start({'protocol'});
      expect(h.controller.notice?.messageKey, told);
      h.server.removeDevice();
      await h.controller.refreshDevices();
      expect(h.controller.notice?.messageKey, 'devices.removed');
    });

    for (final unread in [false, true]) {
      test('give their place to a location chosen but not saved '
          '(protocol unread: $unread)', () async {
        final preferences = _ChoicePreferences({if (unread) 'protocol'});
        final h = await _deviceHarness(
          preference: ProtocolPreference.wireGuard,
          preferences: preferences,
        );
        expect(h.controller.notice?.messageKey, unread ? told : null);
        preferences.writeRefused = true;
        await h.controller.changeLocationAndConnect(
          h.controller.locations.firstWhere(
            (item) => item.id == _frankfurt02.id,
          ),
        );
        await pumpEventQueue();
        expect(h.controller.isConnected, isTrue);
        expect(h.controller.selectedLocation?.id, _frankfurt02.id);
        // The next launch would go back to the previous one.
        expect(preferences.selectedLocation, _frankfurt.id);
        expect(
          h.controller.notice?.messageKey,
          'notice.preferenceSave.message',
        );
      });
    }

    // The storage is asked again for a while before that is said.
    for (final since in [false, true]) {
      testWidgets('a location not saved is said, unless a connection asked '
          'since failed ($since)', (tester) async {
        final h = await _restoredHarness(
          events: [],
          preferences: _ChoicePreferences({})
            ..writeRefused = true
            ..selectedLocation = _frankfurt02.id,
        );
        h.tunnel.permissionGranted = false;
        Future<AppNotice?> failure() async {
          unawaited(h.controller.connect());
          await tester.pump(const Duration(milliseconds: 100));
          return h.controller.connectionFailure;
        }

        AppNotice? reason;
        if (!since) reason = await failure();
        unawaited(h.controller.selectLocation(_frankfurt));
        await tester.pump(const Duration(milliseconds: 100));
        if (since) reason = await failure();
        expect(reason?.arguments['code'], 'vpn_permission_denied');
        expect(h.controller.notice, same(reason));
        await tester.pump(const Duration(seconds: 1));
        await tester.pump(const Duration(seconds: 1));
        expect(h.controller.isLocationPreferenceUnsaved, isTrue);
        expect(
          h.controller.notice?.messageKey,
          since ? reason?.messageKey : 'notice.preferenceSave.message',
        );
        h.controller.dispose();
        unawaited(h.tunnel.close());
        await tester.pump(const Duration(seconds: 60));
      });
    }

    // The API refused its key before the app knew that AmneziaWG was chosen:
    // nothing on screen said so when the user acted.
    for (final gesture in ['connection', 'location change', 'reconnection']) {
      test('tell that the AmneziaWG key they need is revoked '
          '($gesture)', () async {
        final preferences = _ChoicePreferences({'protocol'});
        final h = await _deviceHarness(
          profiles: const {VpnProtocol.wireGuard},
          preference: ProtocolPreference.amneziaWg,
          preferences: preferences,
          prepare: (server, _) => server.enrolmentFailure = const ApiException(
            statusCode: 409,
            errorCode: 'device_identity_revoked',
          ),
        );
        expect(h.controller.amneziaRenewalRequired, isFalse);
        expect(h.controller.canChangeLocation, isTrue);
        final reconnects = gesture == 'reconnection';
        if (reconnects) {
          h.tunnel.emitState(
            VpnRuntimeState(
              phase: VpnRuntimePhase.connected,
              protocol: VpnProtocol.wireGuard,
              locationId: _frankfurt.id,
              connectedAt: DateTime.now(),
            ),
          );
          await pumpEventQueue();
        }
        preferences.unreadable.clear();

        if (gesture == 'connection') {
          await h.controller.connect();
        } else {
          await h.controller.changeLocationAndConnect(
            h.controller.locations.firstWhere(
              (item) => item.id == (reconnects ? _frankfurt : _frankfurt02).id,
            ),
            reconnect: reconnects,
          );
        }
        await pumpEventQueue();

        // The connection button now asks before it replaces that key.
        expect(h.controller.amneziaRenewalRequired, isTrue);
        expect(
          h.controller.notice?.arguments['code'],
          'device_identity_revoked',
        );
        expect(h.controller.notice?.messageKey, 'connection.renewAmneziaBody');
        expect(h.tunnel.clearedAmnezia, isEmpty);
        expect(h.tunnel.starts, isEmpty);
        expect(h.tunnel.disconnectCalls, 0);
        expect(h.controller.isConnected, reconnects);
        expect(h.controller.isConnecting, isFalse);
        expect(h.controller.selectedLocation?.id, _frankfurt.id);
        expect(h.server.at.id, _frankfurt.id);
      });
    }

    testWidgets('lead to the question about a revoked AmneziaWG key at the '
        'second tap', (tester) async {
      final preferences = _ChoicePreferences({'protocol'});
      final h = (await tester.runAsync(
        () => _deviceHarness(
          profiles: const {VpnProtocol.wireGuard},
          preference: ProtocolPreference.amneziaWg,
          preferences: preferences,
          prepare: (server, _) => server.enrolmentFailure = const ApiException(
            statusCode: 409,
            errorCode: 'device_identity_revoked',
          ),
        ),
      ))!;
      preferences.unreadable.clear();
      tester.view.physicalSize = const Size(800, 1400);
      tester.view.devicePixelRatio = 1;
      addTearDown(tester.view.reset);
      await tester.pumpWidget(
        MaterialApp(
          theme: FuzeVpnTheme.light(),
          locale: const Locale('fr'),
          localizationsDelegates: AppLocalizationDelegates.all,
          supportedLocales: AppLocalizations.supportedLocales,
          home: Scaffold(
            body: ListenableBuilder(
              listenable: h.controller,
              builder: (_, _) => ConnectionPage(
                controller: h.controller,
                onBrowseLocations: () {},
              ),
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();
      final connect = find.widgetWithText(FilledButton, 'Se connecter');
      final question = find.text('Renouveler l’identité AmneziaWG ?');
      await tester.tap(connect);
      await tester.pumpAndSettle();
      expect(question, findsNothing);
      final notice = find.byKey(const ValueKey('connection-error-notice'));
      for (final text in [
        'Identité VPN à renouveler',
        'L’accès AmneziaWG a été révoqué.',
      ]) {
        expect(
          find.descendant(of: notice, matching: find.textContaining(text)),
          findsOneWidget,
        );
      }
      await tester.tap(connect);
      await tester.pumpAndSettle();
      expect(question, findsOneWidget);
      expect(h.tunnel.clearedAmnezia, isEmpty);
    });

    // Its AmneziaWG profile ties this device to the location chosen, which the
    // catalogue omits for now.
    for (final occasion in ['resume', 'connection']) {
      test('keep the location of an AmneziaWG profile the catalogue omits '
          '($occasion)', () async {
        final preferences = _ChoicePreferences({'location'});
        final h = await _deviceHarness(
          preference: ProtocolPreference.amneziaWg,
          at: _frankfurt02,
          preferences: preferences,
          prepare: (server, _) => server.locationsResult = [
            for (final location in server.locationsResult)
              if (location.id != _frankfurt02.id) location,
          ],
        );
        expect(h.controller.selectedLocation?.id, _frankfurt.id);
        preferences.unreadable.clear();
        if (occasion == 'resume') await h.controller.onAppResumed();
        await h.controller.connect();
        await pumpEventQueue();
        expect(h.controller.selectedLocation?.id, _frankfurt02.id);
        expect(h.server.at.id, _frankfurt02.id);
        expect(h.server.revokedKeys, isEmpty);
      });
    }

    // The catalogue then comes before what ties the device to that location:
    // its account, its list of devices, or the choice itself.
    for (final choice in [
      ProtocolPreference.amneziaWg,
      ProtocolPreference.wireGuard,
    ]) {
      for (final late in [
        'nothing',
        'session',
        'session and choice',
        'account',
        'sign-in',
        'devices, read at the resume',
        'devices, read by the connection',
      ]) {
        test('keep that location when the catalogue comes first '
            '(late: $late, ${choice.name})', () async {
          final preferences = _ChoicePreferences({
            if (late == 'session and choice') 'location',
          });
          final h = await _deviceHarness(
            preference: choice,
            at: _frankfurt02,
            preferences: preferences,
            readFailure: switch (late) {
              'session' || 'session and choice' => refused,
              // Its key is gone: the account is closed.
              'sign-in' => const NativeVpnException('secure_storage_corrupt'),
              _ => null,
            },
            prepare: (server, _) {
              server.locationsResult = [
                for (final location in server.locationsResult)
                  if (location.id != _frankfurt02.id) location,
              ];
              Future<void> silent() async => throw const ApiNetworkException();
              if (late == 'account') server.hooks['me'] = silent;
              if (late.startsWith('devices')) {
                server.hooks['listDevices'] = silent;
              }
            },
          );
          preferences.unreadable.clear();
          h.store.readFailure = null;
          h.server.hooks.clear();
          if (late == 'sign-in') {
            expect(h.controller.hasPendingAccountRestoration, isFalse);
            expect(h.controller.isSignedIn, isFalse);
            h.server
              ..loginResult = _session('session-b')
              ..profilesByToken['session-b'] = _profile('user-a');
            await h.controller.signIn(
              email: 'client@example.test',
              password: 'secret',
            );
          }
          if (h.controller.hasPendingAccountRestoration) {
            await h.controller.retryAccountRestoration();
          }
          if (late.endsWith('resume')) await h.controller.onAppResumed();
          await pumpEventQueue();
          expect(h.controller.isSignedIn, isTrue);
          if (!late.endsWith('connection')) {
            expect(h.controller.selectedLocation?.id, _frankfurt02.id);
            expect(h.controller.selectedLocationUnlisted, isTrue);
          }

          await h.controller.connect();
          await pumpEventQueue();
          expect(h.controller.selectedLocation?.id, _frankfurt02.id);
          expect(h.controller.selectedLocationUnlisted, isTrue);
          expect(h.server.at.id, _frankfurt02.id);
          expect(h.server.revokedKeys, isEmpty);
          expect(h.controller.isConnecting, isFalse);
          // Never a tap without an effect nor a reason.
          expect(
            h.controller.isConnected || h.controller.notice != null,
            isTrue,
          );
        });
      }
    }

    /// The list of devices failed at startup and the API answers since: only
    /// a later read ties the device to the location the catalogue omits.
    Future<_DeviceHarness> withoutDevices() async {
      final h = await _deviceHarness(
        preference: ProtocolPreference.wireGuard,
        at: _frankfurt02,
        prepare: (server, _) => server
          ..locationsResult = [server.locationsResult.first]
          ..hooks['listDevices'] = () async =>
              throw const ApiNetworkException(),
      );
      h.server.hooks.clear();
      expect(h.controller.isSignedIn, isTrue);
      expect(h.controller.selectedLocation?.id, _frankfurt.id);
      return h;
    }

    test('do not bring that location back over a newer choice', () async {
      final h = await withoutDevices();
      await h.controller.selectLocation(h.controller.locations.single);
      await h.controller.refreshDevices();
      await pumpEventQueue();
      expect(h.controller.hasAmneziaProfile, isTrue);
      expect(h.controller.selectedLocation?.id, _frankfurt.id);
      await h.controller.connect();
      await pumpEventQueue();
      expect(h.controller.isConnected, isTrue);
      expect(h.server.at.id, _frankfurt.id);
    });

    test('do not bring that location back under a connection, which then says '
        'why it ends', () async {
      final h = await withoutDevices();
      final release = Completer<void>(), entered = Completer<void>();
      h.tunnel.hooks['prepareTunnelRequest'] = () async {
        entered.complete();
        await release.future;
      };
      final connecting = h.controller.connect();
      await entered.future;
      await h.controller.refreshDevices();
      expect(h.controller.hasAmneziaProfile, isTrue);
      expect(h.controller.selectedLocation?.id, _frankfurt.id);
      release.complete();
      await connecting;
      await pumpEventQueue();
      expect(
        h.controller.notice?.arguments['code'],
        'protocol_unavailable_at_location',
      );
      expect(h.controller.selectedLocation?.id, _frankfurt02.id);
      expect(h.server.revokedKeys, isEmpty);

      // Known now, that location is the one the next tap asks for.
      h.tunnel.hooks.clear();
      await h.controller.connect();
      await pumpEventQueue();
      expect(h.controller.isConnected, isTrue);
      expect(h.controller.notice, isNull);
      expect(h.server.at.id, _frankfurt02.id);
      expect(h.server.revokedKeys, isEmpty);
    });

    test('leave the target of a move still under way selected', () async {
      final preferences = _ChoicePreferences({'location'})
        ..selectedLocation = _frankfurt.id
        ..selectedProtocol = 'wireguard';
      final h = await _restoredHarness(
        events: [],
        migrationDelay: (_) async {},
        preferences: preferences,
        prepare: (api, store, _) {
          api
            ..locationsResult = const [_frankfurt02, _frankfurt]
            ..deviceConfiguration = _wireGuardConfigurationFor('device-current')
            ..hooks['getLocationMigration'] = () async =>
                throw const ApiNetworkException();
          store.migrations['user-a/device-current'] = _locationMigration(
            status: LocationMigrationStatus.draining,
          );
        },
      );
      addTearDown(h.close);
      await pumpEventQueue();
      expect(h.controller.isLocationMigrationLocked, isTrue);
      expect(h.controller.selectedLocation?.id, _frankfurt02.id);

      preferences.unreadable.clear();
      await h.controller.onAppResumed();
      await pumpEventQueue();
      expect(h.controller.isLocationMigrationLocked, isTrue);
      expect(h.controller.selectedLocation?.id, _frankfurt02.id);

      h.api
        ..hooks.remove('getLocationMigration')
        ..migrationPollResults.add(
          _locationMigration(status: LocationMigrationStatus.ready),
        )
        ..deviceListResult = _devices('device-current', location: _frankfurt02);
      await h.controller.connect();
      await pumpEventQueue();
      expect(h.controller.notice?.arguments['code'], isNull);
      expect(h.tunnel.wireGuardConnections, hasLength(1));
    });

    // Read again, the choice is the target itself: the location shown for want
    // of it is nobody's, and would bring the device back there.
    for (final occasion in ['resume', 'connection']) {
      test('select the target of a move still under way at the next '
          '$occasion', () async {
        final preferences = _ChoicePreferences({'location', 'protocol'})
          ..selectedLocation = _frankfurt02.id
          ..selectedProtocol = 'wireguard';
        final h = await _restoredHarness(
          events: [],
          migrationDelay: (_) async {},
          preferences: preferences,
          prepare: (api, store, _) {
            api
              ..locationsResult = const [_frankfurt, _frankfurt02]
              ..deviceConfiguration = _wireGuardConfigurationFor(
                'device-current',
              )
              ..hooks['getLocationMigration'] = () async =>
                  throw const ApiNetworkException();
            store.migrations['user-a/device-current'] = _locationMigration(
              status: LocationMigrationStatus.draining,
            );
          },
        );
        addTearDown(h.close);
        await pumpEventQueue();
        expect(h.controller.isLocationMigrationLocked, isTrue);
        expect(h.controller.selectedLocation?.id, _frankfurt.id);

        preferences.unreadable.clear();
        if (occasion == 'resume') {
          await h.controller.onAppResumed();
          await pumpEventQueue();
          expect(h.controller.isLocationMigrationLocked, isTrue);
          expect(h.controller.selectedLocation?.id, _frankfurt02.id);
          expect(h.controller.protocolPreference, ProtocolPreference.wireGuard);
          expect(h.controller.isProtocolPreferenceUnsaved, isFalse);
        }
        h.api
          ..hooks.remove('getLocationMigration')
          ..migrationPollResults.add(
            _locationMigration(status: LocationMigrationStatus.ready),
          )
          ..deviceListResult = _devices(
            'device-current',
            location: _frankfurt02,
          );
        await h.controller.connect();
        await pumpEventQueue();
        expect(h.controller.notice?.arguments['code'], isNull);
        expect(h.controller.selectedLocation?.id, _frankfurt02.id);
        expect(h.api.registerDeviceCalls.map((call) => call.locationId), [
          _frankfurt02.id,
        ]);
        expect(h.tunnel.wireGuardConnections, hasLength(1));
      });
    }

    testWidgets('are replaced by the protocol shown, once it is touched', (
      tester,
    ) async {
      final preferences = _ChoicePreferences({'protocol'});
      final starting = _deviceHarness(
        preference: ProtocolPreference.openVpn,
        preferences: preferences,
      );
      for (var i = 0; i < 60; i++) {
        await tester.pump(const Duration(milliseconds: 1));
      }
      final h = await starting;
      expect(h.controller.notice?.messageKey, told);
      expect(h.controller.isProtocolPreferenceUnsaved, isTrue);
      await _showProtocolOptions(tester, h.controller);
      await tester.ensureVisible(_protocolOption('automatic'));
      await tester.tap(_protocolOption('automatic'));
      await tester.pumpAndSettle();
      expect(h.controller.notice, isNull);
      expect(h.controller.isProtocolPreferenceUnsaved, isFalse);
      expect(preferences.selectedProtocol, 'automatic');

      preferences.unreadable.clear();
      final resuming = h.controller.onAppResumed();
      await tester.pump(const Duration(seconds: 1));
      await resuming;
      expect(h.controller.protocolPreference, ProtocolPreference.automatic);
    });

    test('a retry left behind never frees the next one', () async {
      final (h, preferences, _) = await start({
        'theme',
      }, sessionUnreadable: true);
      h.store.readFailure = null;
      final first = preferences.pending = Completer<void>();
      final left = h.controller.retryAccountRestoration();
      await pumpEventQueue();
      await h.controller.signOut();
      h.server
        ..loginResult = _session('session-b')
        ..profilesByToken['session-b'] = _profile('user-b')
        ..hooks['me'] = () async => throw const ApiNetworkException();
      await h.controller.signIn(
        email: 'client@example.test',
        password: 'secret',
      );
      expect(h.controller.hasPendingAccountRestoration, isTrue);
      expect(h.controller.isRestoringAccount, isFalse);

      h.server.hooks.remove('me');
      final second = preferences.pending = Completer<void>();
      final retry = h.controller.retryAccountRestoration();
      await pumpEventQueue();
      expect(h.controller.isRestoringAccount, isTrue);
      first.complete();
      await left;
      await pumpEventQueue();
      expect(h.controller.isRestoringAccount, isTrue);
      second.complete();
      await retry;
      await pumpEventQueue();
      expect(h.controller.isSignedIn, isTrue);
      expect(h.controller.profile?.userId, 'user-b');
    });

    testWidgets('stay unread after a silent read, which does not hold a '
        'connection', (tester) async {
      final starting = start({'protocol', 'location'});
      // The harness lets the event queue run out.
      for (var i = 0; i < 60; i++) {
        await tester.pump(const Duration(milliseconds: 1));
      }
      final (h, preferences, _) = await starting;
      preferences.pending = Completer<void>();
      final connecting = h.controller.connect();
      await tester.pump(const Duration(seconds: 4));
      expect(h.controller.isConnecting, isTrue);
      expect(h.tunnel.preparedTunnelRequests, isEmpty);
      await tester.pump(const Duration(seconds: 2));
      await tester.pump(const Duration(seconds: 1));
      await connecting;
      expect(h.tunnel.preparedTunnelRequests, hasLength(1));
      expect(h.controller.isConnected, isTrue);
      expect(h.controller.notice?.messageKey, told);
      await h.controller.disconnect();
      preferences
        ..unreadable.clear()
        ..pending = null;
      final resuming = h.controller.onAppResumed();
      await tester.pump(const Duration(seconds: 1));
      await resuming;
      expect(choices(h), saved);
    });
  });

  group('A prepared tunnel offered without the choices', () {
    Future<(_RestoredHarness, _ChoicePreferences, _OfflineTunnel)> offline(
      ProtocolPreference preference,
    ) async {
      final preferences = _ChoicePreferences({'protocol', 'location'})
        ..selectedLocation = _frankfurt.id
        ..selectedProtocol = preference.storageValue;
      final tunnel = _OfflineTunnel()
        ..keepEntries('device-current')
        ..stateDuringStart = VpnRuntimeState(
          phase: VpnRuntimePhase.connected,
          protocol: preference.engine,
          locationId: _frankfurt.id,
        );
      final h = await _restoredHarness(
        events: [],
        withTunnel: tunnel,
        withStore: _OfflineStore(),
        preferences: preferences,
        prepare: (api, _, _) {
          api.hooks['me'] = () async =>
              throw const ApiNetworkException(stage: 'dns');
          api.locationsFailure = const ApiNetworkException(stage: 'dns');
        },
      );
      addTearDown(h.close);
      expect(h.controller.offlinePreparedTarget, isNotNull);
      expect(tunnel.reads.last, (ProtocolPreference.automatic, null));
      preferences.unreadable.clear();
      return (h, preferences, tunnel);
    }

    for (final occasion in ['retry', 'resume', 'connection']) {
      test('follows them once read ($occasion)', () async {
        final (h, _, tunnel) = await offline(ProtocolPreference.amneziaWg);
        switch (occasion) {
          case 'retry':
            await h.controller.retryAccountRestoration();
          case 'resume':
            await h.controller.onAppResumed();
          default:
            break;
        }
        await h.controller.connectOfflinePrepared();
        await pumpEventQueue();
        expect(tunnel.reads.last, (
          ProtocolPreference.amneziaWg,
          _frankfurt.id,
        ));
        expect(tunnel.starts, [
          (
            'user-a',
            'device-current',
            _frankfurt.id,
            ProtocolPreference.amneziaWg,
          ),
        ]);
        expect(h.controller.isConnected, isTrue);
      });
    }

    // OpenVPN needs the API: nothing prepared replaces it.
    test('is withdrawn, and says so, when they have none', () async {
      final (h, _, tunnel) = await offline(ProtocolPreference.openVpn);
      await h.controller.connectOfflinePrepared();
      await pumpEventQueue();
      expect(tunnel.starts, isEmpty);
      expect(h.controller.offlinePreparedTarget, isNull);
      expect(h.controller.isConnecting, isFalse);
      expect(
        h.controller.notice?.arguments['code'],
        'cached_profile_unavailable',
      );
      expect(h.controller.hasPendingAccountRestoration, isTrue);
    });
  });
}
