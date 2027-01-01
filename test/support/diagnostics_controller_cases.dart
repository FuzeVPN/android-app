part of '../app_controller_test.dart';

void diagnosticsControllerTests() {
  group('Android diagnostics integration', () {
    test(
      'a synchronous listener can withdraw the consent being saved',
      () async {
        final h = await _diagnosticHarness();
        addTearDown(h.close);
        h.preferences.writes = 0;
        late Future<void> decline;
        void withdraw() {
          h.controller.removeListener(withdraw);
          decline = h.controller.setAutomaticDiagnostics(false);
        }

        h.controller.addListener(withdraw);
        final enable = h.controller.setAutomaticDiagnostics(true);
        await Future.wait([enable, decline]);
        expect(h.preferences.writes, 1);
        expect(h.preferences.owner, isNull);
        expect(h.controller.automaticDiagnostics, isFalse);
        expect(h.controller.diagnosticsBusy, isFalse);
        expect(h.controller.diagnosticsPreferenceFailed, isFalse);
      },
    );

    test(
      'clearing a report before the picker opens cancels the export',
      () async {
        final h = await _diagnosticHarness();
        addTearDown(h.close);
        await h.controller.runDiagnostics(sendReport: false);
        expect(h.controller.diagnosticReport, isNotNull);
        void forget() {
          if (!h.controller.diagnosticExporting) return;
          h.controller.removeListener(forget);
          h.controller.clearDiagnosticReport();
        }

        h.controller.addListener(forget);
        await h.controller.exportDiagnosticReport();
        expect(h.tunnel.exported, isNull);
        expect(h.controller.diagnosticReport, isNull);
        expect(h.controller.diagnosticExporting, isFalse);
        expect(h.controller.diagnosticExportFailed, isFalse);
      },
    );

    test('clearing a collection cannot release the following one', () async {
      final h = await _diagnosticHarness();
      addTearDown(h.close);
      final first = h.tunnel.metadataGate = Completer<void>();
      final old = h.controller.runDiagnostics(sendReport: true);
      h.controller.clearDiagnosticReport();
      final second = h.tunnel.metadataGate = Completer<void>();
      final current = h.controller.runDiagnostics(sendReport: false);
      first.complete();
      await old;
      expect(h.controller.diagnosticsBusy, isTrue);
      expect(h.controller.diagnosticReport, isNull);
      second.complete();
      await current;
      expect(h.controller.diagnosticsBusy, isFalse);
      expect(h.controller.diagnosticReport, isNotNull);
      expect(h.transport.requests, isEmpty);
    });

    test(
      'cancelling a send during collection still prepares a local report',
      () async {
        final h = await _diagnosticHarness();
        addTearDown(h.close);
        final gate = h.tunnel.metadataGate = Completer<void>();
        final pending = h.controller.runDiagnostics(sendReport: true);
        h.controller.cancelDiagnosticSending();
        expect(h.controller.diagnosticsBusy, isTrue);
        gate.complete();
        await pending;
        expect(h.controller.diagnosticReport, isNotNull);
        expect(h.controller.diagnosticsBusy, isFalse);
        expect(h.transport.requests, isEmpty);
        await h.controller.runDiagnostics(sendReport: true);
        expect(h.transport.requests, hasLength(1));
      },
    );

    test(
      'an export failure after logout cannot follow the old report',
      () async {
        final h = await _diagnosticHarness();
        addTearDown(h.close);
        await h.controller.runDiagnostics(sendReport: false);
        final gate = h.tunnel.exportGate = Completer<bool>();
        final pending = h.controller.exportDiagnosticReport();
        await h.controller.signOut();
        expect(h.controller.diagnosticReport, isNull);
        expect(h.controller.diagnosticExporting, isTrue);
        gate.completeError(
          const NativeVpnException('diagnostic_export_failed'),
        );
        await pending;
        expect(h.controller.diagnosticExporting, isFalse);
        expect(h.controller.diagnosticExportFailed, isFalse);
      },
    );

    test('late consent writes cannot re-enable after revocation', () async {
      final h = await _diagnosticHarness();
      addTearDown(h.close);
      final gate = Completer<void>();
      // The sign-in of the harness already withdrew the consent once.
      h.preferences.writes = 0;
      h.preferences.firstWriteGate = gate;
      final enable = h.controller.setAutomaticDiagnostics(true);
      await Future<void>.delayed(Duration.zero);
      final disable = h.controller.setAutomaticDiagnostics(false);
      expect(h.controller.automaticDiagnostics, isFalse);
      gate.complete();
      await Future.wait([enable, disable]);
      expect(h.preferences.enabled, isFalse);
      expect(h.controller.automaticDiagnostics, isFalse);
    });

    test(
      'late timing events from the previous account are not retained',
      () async {
        final h = await _diagnosticHarness();
        addTearDown(h.close);
        final gate = Completer<void>();
        final old = ConnectionTiming.run('http.open', () async {
          await gate.future;
          ConnectionTiming.event('http.response', status: 599);
        }, sink: (_) {});
        await h.controller.signOut();
        h.api.loginResult = _session('session-b');
        h.api.profilesByToken['session-b'] = _profile('user-b');
        expect(
          await h.controller.signIn(
            email: 'b@example.test',
            password: 'secret',
          ),
          isTrue,
        );
        gate.complete();
        await old;
        await h.controller.runDiagnostics(sendReport: false);
        final events =
            h.controller.diagnosticReport!.toJson()['events'] as List? ?? [];
        expect(
          events.where((dynamic event) => event['http_status'] == 599),
          isEmpty,
        );
      },
    );
    test(
      'manual local snapshot excludes identity and keeps unknown distinct',
      () async {
        final h = await _diagnosticHarness();
        addTearDown(h.close);
        h.tunnel.state = VpnRuntimeState(
          phase: VpnRuntimePhase.connected,
          protocol: VpnProtocol.wireGuard,
          locationId: 'private-location',
          locationName: 'private-name',
          connectedAt: DateTime.now().subtract(const Duration(seconds: 10)),
          sentBytes: 0,
          receivedBytes: 0,
        );
        h.tunnel.systemProtection = const SystemVpnProtection(lockdown: false);
        await h.controller.runDiagnostics(sendReport: false);
        expect(h.controller.diagnosticsPreparationFailed, isFalse);
        final report = h.controller.diagnosticReport!;
        final body = report.toJson();
        final snapshot = body['snapshot'] as Map;
        expect(snapshot.containsKey('always_on'), isFalse);
        expect(snapshot['lockdown'], false);
        expect(snapshot['bytes_sent'], 0);
        expect(snapshot.containsKey('kill_switch_verified'), isFalse);
        expect(body['app_version'], '2.3.4');
        expect(body['app_build'], 46002);
        for (final secret in [
          'private-location',
          'private-name',
          'session-a',
          'user-a',
          'client@example.test',
        ]) {
          expect(report.json, isNot(contains(secret)));
        }
        expect(h.transport.requests, isEmpty);
        expect(h.tunnel.disconnectCalls, 0);
        expect(h.api.ipRequests, isEmpty);
        await h.controller.exportDiagnosticReport();
        expect(h.tunnel.exported, report.json);
      },
    );

    test(
      'AmneziaWG handshake reports use the engine error and v1 protocol fallback',
      () async {
        final h = await _diagnosticHarness();
        addTearDown(h.close);
        await h.controller.setAutomaticDiagnostics(true);
        h.tunnel.emitState(
          const VpnRuntimeState(
            phase: VpnRuntimePhase.error,
            protocol: VpnProtocol.amneziaWg,
            messageCode: 'wireguard_handshake_timeout',
            locationId: 'private-location',
            excludedApps: ['private-app'],
          ),
        );
        await pumpEventQueue();
        await h.controller.runDiagnostics(sendReport: false);
        for (final json in [
          h.transport.requests.single.body!,
          h.controller.diagnosticReport!.json,
        ]) {
          final body = jsonDecode(json) as Map;
          expect(body['protocol'], 'unknown');
          expect(body['error']['code'], 'wireguard_handshake_timeout');
          expect(body['error']['stage'], 'handshake');
          expect(json, isNot(contains('private-')));
        }
      },
    );

    test(
      'diagnostic unauthorized does not invalidate the VPN session',
      () async {
        final h = await _diagnosticHarness();
        addTearDown(h.close);
        h.transport.status = 401;
        h.tunnel.state = const VpnRuntimeState(
          phase: VpnRuntimePhase.connected,
          protocol: VpnProtocol.wireGuard,
        );
        h.controller.tunnelState = h.tunnel.state;
        await h.controller.runDiagnostics(sendReport: true);
        expect(h.transport.requests, hasLength(1));
        expect(h.controller.isSignedIn, isTrue);
        expect(h.controller.token, 'session-a');
        expect(h.controller.isConnected, isTrue);
        expect(h.store.clearSessionCalls, 0);
        expect(h.tunnel.disconnectCalls, 0);
        expect(
          h.controller.diagnosticStatus,
          DiagnosticStatus.authenticationRequired,
        );
      },
    );

    test(
      'logout during collection discards the prepared account report',
      () async {
        final h = await _diagnosticHarness();
        addTearDown(h.close);
        final gate = Completer<void>();
        h.tunnel.metadataGate = gate;
        final pending = h.controller.runDiagnostics(sendReport: true);
        await Future<void>.delayed(Duration.zero);
        await h.controller.signOut();
        gate.complete();
        await pending;
        expect(h.controller.diagnosticReport, isNull);
        expect(h.transport.requests, isEmpty);
        expect(h.controller.diagnosticsBusy, isFalse);
      },
    );

    test('signed-out collection is local and cannot upload', () async {
      final h = await _diagnosticHarness(signedIn: false);
      addTearDown(h.close);
      await h.controller.runDiagnostics(sendReport: true);
      expect(h.controller.diagnosticReport, isNotNull);
      expect(h.transport.requests, isEmpty);
      expect(
        h.controller.diagnosticStatus,
        DiagnosticStatus.authenticationRequired,
      );
    });

    test(
      'automatic consent is off by default and persistently revocable',
      () async {
        final h = await _diagnosticHarness();
        addTearDown(h.close);
        expect(h.controller.automaticDiagnostics, isFalse);
        await h.controller.setAutomaticDiagnostics(true);
        expect(h.controller.automaticDiagnostics, isTrue);
        expect(h.preferences.enabled, isTrue);
        h.preferences.failWrite = true;
        await h.controller.setAutomaticDiagnostics(false);
        expect(h.controller.automaticDiagnostics, isFalse);
        expect(h.controller.diagnosticsPreferenceFailed, isTrue);
        expect(h.transport.requests, isEmpty);
      },
    );

    test('a new sign-in starts without the automatic consent of the previous '
        'one', () async {
      final h = await _diagnosticHarness();
      addTearDown(h.close);
      const VpnRuntimeState failure = VpnRuntimeState(
        phase: VpnRuntimePhase.error,
        messageCode: 'vpn_host_destroyed',
      );
      await h.controller.setAutomaticDiagnostics(true);
      h.tunnel.emitState(failure);
      await pumpEventQueue();
      // Witness: the consenting account sends its important error.
      expect(h.transport.requests, hasLength(1));

      await h.controller.signOut();
      h.api.loginResult = _session('session-b');
      h.api.profilesByToken['session-b'] = _profile('user-b');
      expect(
        await h.controller.signIn(email: 'b@example.test', password: 'secret'),
        isTrue,
      );
      await pumpEventQueue();
      expect(h.controller.automaticDiagnostics, isFalse);
      expect(h.preferences.enabled, isFalse);
      h.tunnel.emitState(failure);
      await pumpEventQueue();
      expect(h.transport.requests, hasLength(1));

      // The new account gives its own consent.
      await h.controller.setAutomaticDiagnostics(true);
      expect(h.controller.automaticDiagnostics, isTrue);
      expect(h.preferences.enabled, isTrue);
    });

    test('a late enable of the previous session cannot outlive a new '
        'sign-in', () async {
      final h = await _diagnosticHarness();
      addTearDown(h.close);
      final gate = Completer<void>();
      h.preferences
        ..writes = 0
        ..firstWriteGate = gate;
      final enable = h.controller.setAutomaticDiagnostics(true);
      await Future<void>.delayed(Duration.zero);
      await h.controller.signOut();
      h.api.loginResult = _session('session-b');
      h.api.profilesByToken['session-b'] = _profile('user-b');
      expect(
        await h.controller.signIn(email: 'b@example.test', password: 'secret'),
        isTrue,
      );
      gate.complete();
      await enable;
      await pumpEventQueue();
      expect(h.controller.automaticDiagnostics, isFalse);
      expect(h.controller.diagnosticsBusy, isFalse);
      expect(h.preferences.enabled, isFalse);
    });

    Future<(VpnAppController, _DiagnosticTunnel)> reopen(
      _DiagnosticsHarness h,
    ) async {
      await h.close();
      final tunnel = _DiagnosticTunnel();
      h.store.tunnel = tunnel;
      final controller = VpnAppController(
        api: h.api,
        sessionStore: h.store,
        preferences: h.preferences,
        tunnel: tunnel,
        diagnostics: DiagnosticService(
          transport: h.transport,
          baseUri: Uri.parse('https://synthetic.invalid/'),
          scheduleRetries: false,
        ),
      );
      addTearDown(() async {
        controller.dispose();
        await tunnel._stateEvents.close();
      });
      await controller.initialize();
      await pumpEventQueue();
      return (controller, tunnel);
    }

    test('a session restored at launch keeps its automatic consent', () async {
      final h = await _diagnosticHarness();
      await h.controller.setAutomaticDiagnostics(true);
      final (controller, _) = await reopen(h);
      expect(controller.profile?.userId, 'user-a');
      expect(controller.automaticDiagnostics, isTrue);
      expect(h.preferences.enabled, isTrue);
    });

    test(
      'a retried withdrawal survives a restart of the same account',
      () async {
        final h = await _diagnosticHarness();
        await h.controller.setAutomaticDiagnostics(true);
        h.preferences.failWrite = true;
        await h.controller.setAutomaticDiagnostics(false);
        expect(h.controller.diagnosticsWithdrawalFailed, isTrue);
        expect(h.controller.automaticDiagnostics, isFalse);
        expect(h.preferences.owner, 'user-a');
        h.preferences.failWrite = false;
        await h.controller.setAutomaticDiagnostics(false);
        expect(h.controller.diagnosticsWithdrawalFailed, isFalse);

        final (controller, tunnel) = await reopen(h);
        expect(controller.profile?.userId, 'user-a');
        expect(controller.automaticDiagnostics, isFalse);
        tunnel.emitState(
          const VpnRuntimeState(
            phase: VpnRuntimePhase.error,
            messageCode: 'vpn_host_destroyed',
          ),
        );
        await pumpEventQueue();
        expect(h.transport.requests, isEmpty);
      },
    );

    test('a failed reset and restart cannot transfer automatic reporting '
        'to another account', () async {
      final h = await _diagnosticHarness();
      await h.controller.setAutomaticDiagnostics(true);
      expect(h.preferences.owner, 'user-a');
      await h.controller.signOut();
      h.preferences.failWrite = true;
      h.api.loginResult = _session('session-b');
      h.api.profilesByToken['session-b'] = _profile('user-b');
      expect(
        await h.controller.signIn(
          email: 'b@example.test',
          password: 'synthetic',
        ),
        isTrue,
      );
      await pumpEventQueue();
      expect(h.controller.automaticDiagnostics, isFalse);
      expect(h.preferences.owner, 'user-a');
      h.preferences.failWrite = false;
      final (controller, tunnel) = await reopen(h);
      expect(controller.profile?.userId, 'user-b');
      expect(controller.automaticDiagnostics, isFalse);
      const failure = VpnRuntimeState(
        phase: VpnRuntimePhase.error,
        messageCode: 'vpn_host_destroyed',
      );
      tunnel.emitState(failure);
      await pumpEventQueue();
      expect(h.transport.requests, isEmpty);

      // Only a successful explicit opt-in by B can authorize these reports.
      h.preferences.failWrite = true;
      await controller.setAutomaticDiagnostics(true);
      expect(controller.diagnosticsPreferenceFailed, isTrue);
      expect(controller.automaticDiagnostics, isFalse);
      h.preferences.failWrite = false;
      await controller.setAutomaticDiagnostics(true);
      expect(h.preferences.owner, 'user-b');
      expect(controller.automaticDiagnostics, isTrue);
      tunnel.emitState(const VpnRuntimeState(phase: VpnRuntimePhase.idle));
      tunnel.emitState(failure);
      await pumpEventQueue();
      expect(h.transport.requests, hasLength(1));
    });

    test('a delayed consent read cannot undo a manual refusal', () async {
      final h = await _diagnosticHarness();
      await h.controller.setAutomaticDiagnostics(true);
      final gate = Completer<void>();
      h.preferences.readGate = gate;
      final (controller, _) = await reopen(h);
      expect(controller.automaticDiagnostics, isFalse);
      await controller.setAutomaticDiagnostics(false);
      gate.complete();
      await pumpEventQueue();
      expect(controller.automaticDiagnostics, isFalse);
      expect(h.preferences.owner, isNull);
    });

    test('an admission skips the previous consent and still loads '
        'the diagnostic metadata', () async {
      final readGate = Completer<void>();
      final h = await _diagnosticHarness(
        signedIn: false,
        withPreferences: _DiagnosticPreferences()
          ..owner = 'user-a'
          ..readGate = readGate,
      );
      addTearDown(h.close);
      expect(
        await h.controller.signIn(
          email: 'client@example.test',
          password: 'secret',
        ),
        isTrue,
      );
      readGate.complete();
      await pumpEventQueue();
      // An explicit admission never loads the old consent, even for A.
      expect(h.controller.automaticDiagnostics, isFalse);
      expect(h.preferences.enabled, isFalse);

      await h.controller.setAutomaticDiagnostics(true);
      h.tunnel.emitState(
        const VpnRuntimeState(
          phase: VpnRuntimePhase.error,
          messageCode: 'vpn_host_destroyed',
        ),
      );
      await pumpEventQueue();
      expect(h.transport.requests, hasLength(1));
    });

    // A stealth recovery without usable entries: native code keeps the
    // tunnel and publishes a recovery (stealth_recovery_stalled), never an
    // error. The app says why with the notice of the entries it lacks, once
    // per recovery, and records no error: nothing failed, the tunnel stays.
    test('a stalled stealth recovery is noticed once per recovery, records no '
        'error, and its notice leaves with the recovery', () async {
      final h = await _diagnosticHarness();
      addTearDown(h.close);
      await h.controller.setAutomaticDiagnostics(true);
      VpnRuntimeState recovery(String code) => VpnRuntimeState(
        phase: VpnRuntimePhase.connecting,
        protocol: VpnProtocol.wireGuard,
        transport: VpnTransport.stealth,
        messageCode: code,
      );
      const VpnRuntimeState connected = VpnRuntimeState(
        phase: VpnRuntimePhase.connected,
        protocol: VpnProtocol.wireGuard,
        transport: VpnTransport.stealth,
      );
      Future<void> publish(VpnRuntimeState state) async {
        h.tunnel.emitState(state);
        await pumpEventQueue();
      }

      await publish(connected);
      await publish(recovery('wireguard_recovering'));
      expect(h.controller.notice, isNull);

      await publish(recovery('stealth_recovery_stalled'));
      expect(h.controller.tunnelState.isStealthRecoveryStalled, isTrue);
      expect(h.controller.tunnelState.isReconnecting, isTrue);
      expect(h.controller.tunnelState.isWaitingForNetwork, isFalse);
      expect(h.controller.isTunnelActive, isTrue);
      final AppNotice shown = h.controller.notice!;
      expect(shown.titleKey, 'notice.native.title');
      expect(shown.messageKey, 'notice.native.message');
      expect(shown.arguments['code'], 'stealth_entries_unavailable');

      // Dismissed: neither the next sample, nor a wait for a network within
      // the same recovery, nor entries tried again bring it back.
      h.controller.clearNotice();
      await publish(recovery('stealth_recovery_stalled'));
      expect(h.controller.notice, isNull);
      await publish(recovery('wireguard_waiting_network'));
      await publish(recovery('stealth_recovery_stalled'));
      expect(h.controller.notice, isNull);
      await publish(recovery('wireguard_recovering'));
      await publish(recovery('stealth_recovery_stalled'));
      expect(h.controller.notice, isNull);

      // Nothing failed: no error recorded, no event carrying a code, no
      // automatic report.
      await h.controller.runDiagnostics(sendReport: false);
      final Map<String, Object?> body = h.controller.diagnosticReport!.toJson();
      expect(body.containsKey('error'), isFalse);
      expect(body['state'], 'recovering');
      final List<dynamic> events = body['events'] as List? ?? <dynamic>[];
      expect(
        events.where(
          (dynamic e) => e['source'] == 'native' && e['code'] != null,
        ),
        isEmpty,
      );
      expect(events.where((dynamic e) => e['event'] == 'error'), isEmpty);
      expect(h.transport.requests, isEmpty);

      // The tunnel proven again, then a second recovery: noticed again, and
      // the notice still shown leaves once the tunnel is back.
      await publish(connected);
      expect(h.controller.notice, isNull);
      await publish(recovery('wireguard_recovering'));
      await publish(recovery('stealth_recovery_stalled'));
      final AppNotice again = h.controller.notice!;
      expect(again.arguments['code'], 'stealth_entries_unavailable');
      // Still shown through a wait for a network of the same recovery.
      await publish(recovery('wireguard_waiting_network'));
      expect(h.controller.notice, same(again));
      await publish(connected);
      expect(h.controller.notice, isNull);
      expect(h.transport.requests, isEmpty);
    });

    // An OpenVPN recovery the encrypted storage keeps from ending: native code
    // holds the interface, tries again and says why (recovery_issue). The same
    // rules: told once per recovery, no error, gone with the recovery.
    test('an OpenVPN recovery held by the storage says so once', () async {
      final h = await _diagnosticHarness();
      addTearDown(h.close);
      await h.controller.setAutomaticDiagnostics(true);
      Future<void> publish(String status, {String? code, String? issue}) async {
        h.tunnel.emitState(
          VpnRuntimeState.fromWire(<Object?, Object?>{
            'status': status,
            'protocol': 'openvpn',
            'message_code': code,
            'recovery_issue': issue,
          }),
        );
        await pumpEventQueue();
      }

      Future<void> recovery([String? issue]) =>
          publish('connecting', code: 'openvpn_reconnecting', issue: issue);

      await publish('connected');
      await recovery();
      expect(h.controller.notice, isNull);
      await recovery('secure_storage_read_failed');
      expect(h.controller.tunnelState.isReconnecting, isTrue);
      expect(h.controller.isTunnelActive, isTrue);
      final AppNotice shown = h.controller.notice!;
      expect(shown.titleKey, 'notice.native.title');
      expect(shown.arguments['code'], 'secure_storage_read_failed');
      // The same recovery goes on: kept, then dismissed for good.
      await recovery();
      expect(h.controller.notice, same(shown));
      h.controller.clearNotice();
      await recovery('secure_storage_read_failed');
      expect(h.controller.notice, isNull);

      // Another recovery tells it again; the tunnel back takes it away.
      await publish('connected');
      await recovery('secure_storage_write_failed');
      expect(
        h.controller.notice?.arguments['code'],
        'secure_storage_write_failed',
      );
      await publish('connected');
      expect(h.controller.notice, isNull);
      // An error that ends the recovery takes its place.
      await recovery('secure_storage_read_failed');
      expect(h.transport.requests, isEmpty);
      await publish('error', code: 'openvpn_connection_timeout');
      expect(
        h.controller.notice?.arguments['code'],
        'openvpn_connection_timeout',
      );
    });

    // The restore of the permanent VPN after a restart, held by the storage the
    // same way: no tunnel, no error, and no other sign of it. Each of its tries
    // publishes its own start, through which the notice stays.
    test('a system restore held by the storage says so once', () async {
      final h = await _diagnosticHarness();
      addTearDown(h.close);
      Future<void> publish(String status, {String? code, String? issue}) async {
        h.tunnel.emitState(
          VpnRuntimeState.fromWire(<Object?, Object?>{
            'status': status,
            'protocol': 'openvpn',
            'message_code': code,
            'recovery_issue': issue,
          }),
        );
        await pumpEventQueue();
      }

      Future<void> restore([String? issue]) =>
          publish('connecting', code: 'system_vpn_restoring', issue: issue);
      Future<void> attempt() async {
        await publish('preparing');
        await publish('connecting');
      }

      await restore();
      await attempt();
      expect(h.controller.notice, isNull);
      await restore('secure_storage_read_failed');
      final AppNotice shown = h.controller.notice!;
      expect(shown.arguments['code'], 'secure_storage_read_failed');
      await attempt();
      expect(h.controller.notice, same(shown));
      await restore('secure_storage_read_failed');
      expect(h.controller.notice, same(shown));
      // Dismissed: the same restore does not bring it back.
      h.controller.clearNotice();
      await attempt();
      await restore('secure_storage_read_failed');
      expect(h.controller.notice, isNull);

      // Another restore tells it again; the tunnel back takes it away.
      await publish('connected');
      await restore('secure_storage_read_failed');
      expect(
        h.controller.notice?.arguments['code'],
        'secure_storage_read_failed',
      );
      await attempt();
      await publish('connected');
      expect(h.controller.notice, isNull);
      // So does the stop that ends the restore.
      await restore('secure_storage_read_failed');
      expect(h.controller.notice, isNotNull);
      await publish('idle');
      expect(h.controller.notice, isNull);
      expect(h.transport.requests, isEmpty);
    });

    // The stalled recovery's notice never hides what follows it: an error
    // takes its place, and a stop by the user leaves nothing shown.
    test('the notice of a stalled stealth recovery gives way to the error '
        'or the stop that ends it', () async {
      final h = await _diagnosticHarness();
      addTearDown(h.close);
      const VpnRuntimeState stalled = VpnRuntimeState(
        phase: VpnRuntimePhase.connecting,
        protocol: VpnProtocol.wireGuard,
        transport: VpnTransport.stealth,
        messageCode: 'stealth_recovery_stalled',
      );
      h.tunnel.emitState(stalled);
      await pumpEventQueue();
      expect(
        h.controller.notice?.arguments['code'],
        'stealth_entries_unavailable',
      );
      h.tunnel.emitState(
        const VpnRuntimeState(
          phase: VpnRuntimePhase.error,
          protocol: VpnProtocol.wireGuard,
          messageCode: 'tunnel_disconnected',
        ),
      );
      await pumpEventQueue();
      expect(h.controller.notice?.arguments['code'], 'tunnel_disconnected');

      h.controller.clearNotice();
      h.tunnel.emitState(stalled);
      await pumpEventQueue();
      expect(
        h.controller.notice?.arguments['code'],
        'stealth_entries_unavailable',
      );
      h.tunnel.emitState(const VpnRuntimeState(phase: VpnRuntimePhase.idle));
      await pumpEventQueue();
      expect(h.controller.notice, isNull);
    });

    test(
      'an unobserved state never produces successful checks from cached data',
      () async {
        final h = await _diagnosticHarness();
        addTearDown(h.close);
        h.controller.tunnelState = const VpnRuntimeState(
          phase: VpnRuntimePhase.connected,
          sentBytes: 12,
          receivedBytes: 15,
        );
        h.tunnel.failState = true;
        await h.controller.runDiagnostics(sendReport: false);
        final body = h.controller.diagnosticReport!.toJson();
        expect(body['state'], 'unknown');
        final snapshot = body['snapshot'] as Map;
        expect(snapshot.containsKey('bytes_sent'), isFalse);
        expect(snapshot.containsKey('freshness_ms'), isFalse);
        expect(
          (body['checks'] as List).where(
            (dynamic c) => c['result'] == 'passed',
          ),
          isEmpty,
        );
      },
    );
  });
}

Future<_DiagnosticsHarness> _diagnosticHarness({
  bool signedIn = true,
  _DiagnosticPreferences? withPreferences,
}) async {
  final api = _FakeApi()
    ..loginResult = _session('session-a')
    ..profilesByToken['session-a'] = _profile('user-a')
    ..deviceListResult = const DeviceList(limit: 2, devices: [])
    ..deviceConfiguration = _wireGuardConfiguration;
  final tunnel = _DiagnosticTunnel();
  final store = _FakeSessionStore()..tunnel = tunnel;
  final preferences = withPreferences ?? _DiagnosticPreferences();
  final transport = _DiagnosticTransport();
  final service = DiagnosticService(
    transport: transport,
    baseUri: Uri.parse('https://synthetic.invalid/'),
    scheduleRetries: false,
  );
  final controller = VpnAppController(
    api: api,
    sessionStore: store,
    preferences: preferences,
    tunnel: tunnel,
    diagnostics: service,
  );
  await controller.initialize();
  if (signedIn) {
    expect(
      await controller.signIn(email: 'client@example.test', password: 'secret'),
      isTrue,
    );
  }
  return _DiagnosticsHarness(
    api,
    tunnel,
    store,
    preferences,
    transport,
    controller,
  );
}

class _DiagnosticsHarness {
  _DiagnosticsHarness(
    this.api,
    this.tunnel,
    this.store,
    this.preferences,
    this.transport,
    this.controller,
  );
  final _FakeApi api;
  final _DiagnosticTunnel tunnel;
  final _FakeSessionStore store;
  final _DiagnosticPreferences preferences;
  final _DiagnosticTransport transport;
  final VpnAppController controller;
  Future<void> close() async {
    controller.dispose();
    await tunnel._stateEvents.close();
  }
}

class _DiagnosticPreferences extends _FakePreferences
    implements DiagnosticPreferenceStore {
  String? owner;
  bool get enabled => owner != null;
  bool failWrite = false;
  Completer<void>? firstWriteGate;

  /// Holds a read, which answers with the value stored when it began.
  Completer<void>? readGate;
  int writes = 0;
  @override
  Future<bool> readAutomaticDiagnostics({required String userId}) async {
    final bool value = owner == userId;
    await readGate?.future;
    return value;
  }

  @override
  Future<void> writeAutomaticDiagnostics(String? userId) async {
    if (++writes == 1) await firstWriteGate?.future;
    if (failWrite) throw StateError('storage');
    owner = userId;
  }
}

class _DiagnosticTunnel extends _FakeTunnel
    implements DiagnosticPlatformGateway {
  String? exported;
  Completer<bool>? exportGate;
  Completer<void>? metadataGate;
  bool failState = false;
  @override
  Future<VpnRuntimeState> diagnosticSnapshot() async {
    if (failState) throw StateError('unavailable');
    return state;
  }

  @override
  Future<VpnRuntimeState> getState() async {
    if (failState) throw StateError('unavailable');
    return state;
  }

  @override
  Future<Map<String, Object?>> diagnosticMetadata() async {
    await metadataGate?.future;
    return {
      'app_version': '2.3.4',
      'app_build': 46002,
      'environment': {
        'os_family': 'android',
        'android_sdk': 35,
        'build_mode': 'release',
      },
    };
  }

  @override
  Future<bool> exportDiagnosticReport(String json) async {
    exported = json;
    return await exportGate?.future ?? true;
  }
}

class _DiagnosticTransport extends ApiHttpTransport {
  int status = 201;
  final requests = <ApiHttpRequest>[];
  @override
  Future<ApiHttpResponse> send(ApiHttpRequest request) async {
    requests.add(request);
    final body = jsonDecode(request.body!) as Map;
    final now = DateTime.now().toUtc();
    return ApiHttpResponse(
      statusCode: status,
      headers: {},
      body: jsonEncode(
        status == 201
            ? {
                'status': 'received',
                'duplicate': false,
                'report_id': '11111111-1111-4111-8111-111111111111',
                'client_report_id': body['report_id'],
                'received_at': now.toIso8601String(),
                'expires_at': now
                    .add(const Duration(days: 30))
                    .toIso8601String(),
              }
            : {'error': 'unauthorized'},
      ),
    );
  }
}
