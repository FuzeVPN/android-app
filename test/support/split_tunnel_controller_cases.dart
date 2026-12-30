part of '../app_controller_test.dart';

const String _bank = 'org.example.bank';
const String _game = 'com.example.game';

class _SplitTunnelTunnel extends _FakeTunnel implements SplitTunnelGateway {
  Set<String> saved = <String>{};
  final List<Set<String>> writes = <Set<String>>[];
  Object? readFailure;
  Object? writeFailure;

  /// While set, a read answers what was saved when it was asked, once it
  /// completes.
  Completer<void>? readGate;

  /// While set, a write is saved once it completes.
  Completer<void>? writeGate;

  /// The next launcher queries answer when these complete, in order.
  final List<Completer<List<InstalledApp>>> launcherAnswers =
      <Completer<List<InstalledApp>>>[];

  @override
  Future<Set<String>> readExcludedApps() async {
    final Object? failure = readFailure;
    if (failure != null) throw failure;
    final Set<String> read = saved;
    await readGate?.future;
    return read;
  }

  @override
  Future<void> writeExcludedApps(Set<String> packageNames) async {
    writes.add(packageNames);
    await writeGate?.future;
    final Object? failure = writeFailure;
    if (failure != null) throw failure;
    saved = packageNames;
  }

  List<InstalledApp> apps = const <InstalledApp>[
    InstalledApp(packageName: _bank, label: 'Bank'),
    InstalledApp(packageName: _game, label: 'Game'),
  ];

  @override
  Future<List<InstalledApp>> launchableApps() async =>
      launcherAnswers.isEmpty ? apps : launcherAnswers.removeAt(0).future;

  @override
  Future<Uint8List?> appIcon(String packageName, int sizePx) async => null;
}

Future<(_SignedInHarness, _SplitTunnelTunnel)> _splitTunnelHarness({
  Set<String> saved = const <String>{},
  Future<void> Function(Duration)? delay,
}) async {
  final _SplitTunnelTunnel tunnel = _SplitTunnelTunnel()..saved = saved;
  final _SignedInHarness h = await _signedInHarness(
    delay: delay,
    withTunnel: tunnel,
  );
  h.api.locationsResult = const [_frankfurt, _frankfurt02];
  await h.controller.refreshLocations();
  return (h, tunnel);
}

/// A tunnel at Frankfurt 1, on [protocol], whose device already lives there,
/// started before an app was excluded: « Reconnecter » is offered. [choice]
/// is the saved protocol, which the tile may not have followed.
Future<(_SignedInHarness, _SplitTunnelTunnel)> _awaitingReconnection({
  required VpnProtocol protocol,
  String? choice,
  List<Location> catalogue = const [_frankfurt, _frankfurt02],
  Future<void> Function(Duration)? delay,
}) async {
  final tunnel = _SplitTunnelTunnel();
  final h = await _signedInHarness(
    delay: delay,
    withTunnel: tunnel,
    withPreferences: _FakePreferences()..selectedProtocol = choice,
  );
  addTearDown(h.close);
  h.api
    ..locationsResult = catalogue
    ..deviceListResult = _devices('device-android');
  await h.controller.refreshLocations();
  await h.controller.refreshDevices();
  h.controller.currentDeviceId = 'device-android';
  tunnel.state = VpnRuntimeState(
    phase: VpnRuntimePhase.connected,
    protocol: protocol,
    locationId: _frankfurt.id,
    excludedApps: const <String>[],
  );
  h.controller.tunnelState = tunnel.state;
  await h.controller.setAppExcluded(_bank, true);
  expect(h.controller.canReconnectToApplyExcludedApps, isTrue);
  return (h, tunnel);
}

/// The tunnel native code reports up at Frankfurt 1, started with [apps].
void _connectedWith(
  _SignedInHarness h,
  List<String>? apps, {
  List<String> skipped = const <String>[],
  SystemVpnProtection protection = const SystemVpnProtection(),
}) {
  h.tunnel.state = VpnRuntimeState(
    phase: VpnRuntimePhase.connected,
    protocol: VpnProtocol.wireGuard,
    locationId: _frankfurt.id,
    excludedApps: apps,
    skippedExclusions: skipped,
    systemProtection: protection,
  );
  h.controller.tunnelState = h.tunnel.state;
}

void splitTunnelControllerTests() {
  group('split tunneling', () {
    test(
      'the saved list is read at start and each change saved at once',
      () async {
        final (h, tunnel) = await _splitTunnelHarness(saved: {_bank});
        addTearDown(h.close);
        expect(h.controller.supportsSplitTunneling, isTrue);
        expect(h.controller.excludedAppsLoaded, isTrue);
        expect(h.controller.excludedApps, {_bank});
        await h.controller.setAppExcluded(_game, true);
        expect(tunnel.writes.last, {_bank, _game});
        expect(h.controller.excludedApps, {_bank, _game});
        await h.controller.setAppExcluded(_bank, false);
        expect(tunnel.writes.last, {_game});
        expect(h.controller.excludedApps, {_game});
        // Nothing changes: nothing is written.
        await h.controller.setAppExcluded(_bank, false);
        expect(tunnel.writes, hasLength(2));
        expect(h.controller.excludedAppsSaveFailed, isFalse);
      },
    );

    test(
      'a listener can change exclusions during the first notification',
      () async {
        final (h, tunnel) = await _splitTunnelHarness();
        addTearDown(h.close);
        late Future<void> second;
        void chooseAgain() {
          h.controller.removeListener(chooseAgain);
          second = h.controller.setAppExcluded(_game, true);
        }

        h.controller.addListener(chooseAgain);
        final first = h.controller.setAppExcluded(_bank, true);
        await Future.wait([first, second]);
        expect(tunnel.writes, [
          {_bank},
          {_bank, _game},
        ]);
        expect(tunnel.saved, h.controller.excludedApps);
        expect(h.controller.excludedAppsSaving, isFalse);
      },
    );

    test('a refused save restores the saved list and says so', () async {
      final (h, tunnel) = await _splitTunnelHarness(saved: {_bank});
      addTearDown(h.close);
      tunnel.writeFailure = const NativeVpnException(
        'secure_storage_write_failed',
      );
      await h.controller.setAppExcluded(_game, true);
      expect(h.controller.excludedApps, {_bank});
      expect(h.controller.excludedAppsSaveFailed, isTrue);
      tunnel.writeFailure = null;
      await h.controller.setAppExcluded(_game, true);
      expect(h.controller.excludedApps, {_bank, _game});
      expect(h.controller.excludedAppsSaveFailed, isFalse);
    });

    test(
      'anything else than a package name never reaches native code',
      () async {
        final (h, tunnel) = await _splitTunnelHarness();
        addTearDown(h.close);
        await h.controller.setAppExcluded('not a package', true);
        expect(tunnel.writes, isEmpty);
        expect(h.controller.excludedApps, isEmpty);
        expect(h.controller.excludedAppsSaveFailed, isTrue);
      },
    );

    test(
      'an unreadable list is retried and changes nothing meanwhile',
      () async {
        final _SplitTunnelTunnel tunnel = _SplitTunnelTunnel()
          ..readFailure = const NativeVpnException(
            'secure_storage_read_failed',
          );
        final _SignedInHarness h = await _signedInHarness(withTunnel: tunnel);
        addTearDown(h.close);
        expect(h.controller.excludedAppsLoaded, isFalse);
        expect(h.controller.excludedAppsLoadFailed, isTrue);
        await h.controller.setAppExcluded(_bank, true);
        expect(tunnel.writes, isEmpty);
        tunnel
          ..readFailure = null
          ..saved = {_game};
        await h.controller.loadExcludedApps();
        expect(h.controller.excludedAppsLoaded, isTrue);
        expect(h.controller.excludedApps, {_game});
      },
    );

    test('a tunnel started with another list offers a reconnection at its '
        'location, which is not a stop by the user', () async {
      final (h, tunnel) = await _splitTunnelHarness();
      addTearDown(h.close);
      _connectedWith(h, const <String>[]);
      expect(h.controller.excludedAppsAwaitReconnect, isFalse);
      await h.controller.setAppExcluded(_bank, true);
      expect(h.controller.excludedAppsAwaitReconnect, isTrue);
      expect(h.controller.canReconnectToApplyExcludedApps, isTrue);
      await h.controller.reconnectToApplyExcludedApps();
      expect(tunnel.disconnectCalls, 1);
      expect(tunnel.disconnectByUserCalls, 0);
      expect(tunnel.wireGuardConnections, hasLength(1));
      expect(h.controller.selectedLocation?.id, _frankfurt.id);
      // Native code reports the new tunnel with the saved list.
      _connectedWith(h, const <String>[_bank]);
      expect(h.controller.excludedAppsAwaitReconnect, isFalse);
      expect(h.controller.canReconnectToApplyExcludedApps, isFalse);
    });

    test('a server missing from the catalogue prevents a split tunnel '
        'reconnection before any stop', () async {
      final (h, tunnel) = await _splitTunnelHarness();
      addTearDown(h.close);
      _connectedWith(h, const <String>[]);
      await h.controller.setAppExcluded(_bank, true);
      h.api.locationsResult = const [_frankfurt02];
      await h.controller.refreshLocations();
      expect(h.controller.excludedAppsAwaitReconnect, isTrue);
      expect(h.controller.excludedAppsTargetUnavailable, isTrue);
      expect(h.controller.canReconnectToApplyExcludedApps, isFalse);
      await h.controller.reconnectToApplyExcludedApps();
      expect(tunnel.disconnectCalls, 0);
      expect(h.controller.isConnected, isTrue);
      h.api.locationsResult = const [_frankfurt];
      await h.controller.refreshLocations();
      expect(h.controller.excludedAppsTargetUnavailable, isFalse);
      expect(h.controller.canReconnectToApplyExcludedApps, isTrue);
    });

    test('without a connected tunnel, or a list it did not name, nothing is '
        'offered', () async {
      final (h, tunnel) = await _splitTunnelHarness(saved: {_bank});
      addTearDown(h.close);
      expect(h.controller.excludedAppsAwaitReconnect, isFalse);
      await h.controller.reconnectToApplyExcludedApps();
      expect(tunnel.wireGuardConnections, isEmpty);
      _connectedWith(h, null);
      expect(h.controller.excludedAppsAwaitReconnect, isFalse);
      _connectedWith(h, const <String>[_bank]);
      expect(h.controller.excludedAppsAwaitReconnect, isFalse);
      h.controller.tunnelState = VpnRuntimeState(
        phase: VpnRuntimePhase.connecting,
        protocol: VpnProtocol.wireGuard,
        excludedApps: const <String>[],
      );
      expect(h.controller.excludedAppsAwaitReconnect, isFalse);
    });

    test('Android blocking connections without VPN is reported only for '
        'excluded apps', () async {
      final (h, _) = await _splitTunnelHarness();
      addTearDown(h.close);
      const SystemVpnProtection lockdown = SystemVpnProtection(
        alwaysOn: true,
        lockdown: true,
      );
      _connectedWith(h, const <String>[], protection: lockdown);
      expect(h.controller.excludedAppsBlockedByLockdown, isFalse);
      await h.controller.setAppExcluded(_bank, true);
      expect(h.controller.excludedAppsBlockedByLockdown, isFalse);
      _connectedWith(h, null, protection: lockdown);
      expect(h.controller.excludedAppsBlockedByLockdown, isFalse);
      _connectedWith(h, const <String>[_bank], protection: lockdown);
      expect(h.controller.excludedAppsBlockedByLockdown, isTrue);
      await h.controller.setAppExcluded(_bank, false);
      expect(h.controller.excludedAppsBlockedByLockdown, isTrue);
      _connectedWith(
        h,
        const <String>[_bank],
        protection: const SystemVpnProtection(alwaysOn: true, lockdown: false),
      );
      expect(h.controller.excludedAppsBlockedByLockdown, isFalse);
      // Unknown: never presented as on.
      _connectedWith(h, const <String>[_bank]);
      expect(h.controller.excludedAppsBlockedByLockdown, isFalse);
    });

    // Third review of D1 and D2 (27/11): without a tunnel of this app,
    // Android 12+ tell the lockdown whichever app the permanent VPN is. Another
    // app's (its VPN up, FuzeVPN idle) never applies this list: the checked
    // apps keep that VPN, and the conditional note stays.
    test('a lockdown known without a tunnel of this app is never presented as '
        'cutting the excluded apps', () async {
      final (h, _) = await _splitTunnelHarness(saved: {_bank});
      addTearDown(h.close);
      const SystemVpnProtection anotherAppsLockdown = SystemVpnProtection(
        lockdown: true,
      );
      for (final VpnRuntimeState state in <VpnRuntimeState>[
        const VpnRuntimeState(
          phase: VpnRuntimePhase.idle,
          systemProtection: anotherAppsLockdown,
        ),
        const VpnRuntimeState(
          phase: VpnRuntimePhase.error,
          messageCode: 'vpn_permission_other_vpn',
          systemProtection: anotherAppsLockdown,
        ),
        const VpnRuntimeState(
          phase: VpnRuntimePhase.connecting,
          protocol: VpnProtocol.wireGuard,
          messageCode: 'system_vpn_restoring',
          systemProtection: anotherAppsLockdown,
        ),
      ]) {
        h.controller.tunnelState = state;
        expect(
          h.controller.excludedAppsBlockedByLockdown,
          isFalse,
          reason: '${state.phase}',
        );
      }
      // This app's tunnel up: Android's answer is its own.
      _connectedWith(h, const <String>[_bank], protection: anotherAppsLockdown);
      expect(h.controller.excludedAppsBlockedByLockdown, isTrue);
    });

    test('reading the launcher apps forgets the saved apps no longer '
        'installed', () async {
      const String gone = 'org.example.gone';
      final (h, tunnel) = await _splitTunnelHarness(saved: {_bank, gone});
      addTearDown(h.close);
      expect(h.controller.excludedApps, {_bank, gone});
      expect(await h.controller.launchableApps(), hasLength(2));
      await pumpEventQueue();
      expect(tunnel.writes, <Set<String>>[
        {_bank},
      ]);
      expect(tunnel.saved, {_bank});
      expect(h.controller.excludedApps, {_bank});
      expect(h.controller.excludedAppsSaveFailed, isFalse);
      // Nothing left to forget: nothing is written.
      await h.controller.launchableApps();
      await pumpEventQueue();
      expect(tunnel.writes, hasLength(1));
    });

    test('an uninstalled app in the tunnel\'s list awaits no reconnection, '
        'saved or forgotten', () async {
      const String gone = 'org.example.gone';
      final (h, tunnel) = await _splitTunnelHarness(
        saved: {_bank, gone},
        delay: (_) async {},
      );
      addTearDown(h.close);
      _connectedWith(h, const <String>[_bank], skipped: const [gone]);
      expect(h.controller.excludedAppsAwaitReconnect, isFalse);
      // The forgetting fails first, then succeeds.
      tunnel.writeFailure = const NativeVpnException(
        'secure_storage_write_failed',
      );
      await h.controller.launchableApps();
      await pumpEventQueue();
      expect(h.controller.excludedApps, {_bank, gone});
      expect(h.controller.excludedAppsAwaitReconnect, isFalse);
      tunnel.writeFailure = null;
      await h.controller.launchableApps();
      await pumpEventQueue();
      expect(tunnel.saved, {_bank});
      expect(h.controller.excludedAppsAwaitReconnect, isFalse);
      expect(h.controller.canReconnectToApplyExcludedApps, isFalse);
      // A change for an app still installed awaits the next connection.
      await h.controller.setAppExcluded(_bank, false);
      expect(h.controller.excludedAppsAwaitReconnect, isTrue);
      await h.controller.setAppExcluded(_bank, true);
      expect(h.controller.excludedAppsAwaitReconnect, isFalse);
      await h.controller.setAppExcluded(_game, true);
      expect(h.controller.excludedAppsAwaitReconnect, isTrue);
    });

    test('an app that loses its launcher remains in the current tunnel '
        'until a new tunnel reports its removal', () async {
      final (h, tunnel) = await _splitTunnelHarness(saved: {_bank});
      addTearDown(h.close);
      _connectedWith(h, const [_bank]);
      tunnel.apps = const [InstalledApp(packageName: _game, label: 'Game')];
      await h.controller.launchableApps();
      await pumpEventQueue();
      expect(tunnel.saved, isEmpty);
      expect(h.controller.appliedExcludedApps, [_bank]);
      expect(h.controller.excludedAppsAwaitReconnect, isTrue);
      _connectedWith(h, const []);
      expect(h.controller.excludedAppsAwaitReconnect, isFalse);
    });

    test('a launcher result from before startup cannot override an '
        'exclusion Android skipped', () async {
      final (h, tunnel) = await _splitTunnelHarness(saved: {_bank});
      addTearDown(h.close);
      await h.controller.launchableApps();
      await pumpEventQueue();
      tunnel.emitState(
        VpnRuntimeState(
          phase: VpnRuntimePhase.connected,
          protocol: VpnProtocol.wireGuard,
          locationId: _frankfurt.id,
          excludedApps: const [],
          skippedExclusions: const [_bank],
        ),
      );
      await pumpEventQueue();
      expect(h.controller.appliedExcludedApps, isEmpty);
      expect(h.controller.excludedAppsAwaitReconnect, isFalse);
      // Only a new launcher query can prove the app is available again.
      await h.controller.launchableApps();
      await pumpEventQueue();
      expect(h.controller.excludedAppsAwaitReconnect, isTrue);
    });

    test(
      'an app skipped at startup can be selected again once reinstalled',
      () async {
        final (h, _) = await _splitTunnelHarness();
        addTearDown(h.close);
        _connectedWith(h, const [], skipped: const [_bank]);
        await h.controller.launchableApps();
        await h.controller.setAppExcluded(_bank, true);
        expect(h.controller.excludedAppsAwaitReconnect, isTrue);
      },
    );

    // Two inventories overlap when the page is closed and opened again.
    test('an inventory older than the choice or than another one erases '
        'nothing', () async {
      final (h, tunnel) = await _splitTunnelHarness();
      addTearDown(h.close);
      const withoutBank = [InstalledApp(packageName: _game, label: 'Game')];
      final older = Completer<List<InstalledApp>>();
      tunnel.launcherAnswers.add(older);
      final first = h.controller.launchableApps();
      await h.controller.launchableApps();
      await h.controller.setAppExcluded(_bank, true);
      older.complete(withoutBank);
      expect(await first, hasLength(1));
      await pumpEventQueue();
      expect(tunnel.writes, [
        {_bank},
      ]);
      expect(h.controller.excludedApps, {_bank});

      // The choice alone is enough: it was made after this one was asked.
      final late = Completer<List<InstalledApp>>();
      tunnel.launcherAnswers.add(late);
      await h.controller.setAppExcluded(_bank, false);
      final second = h.controller.launchableApps();
      await h.controller.setAppExcluded(_bank, true);
      late.complete(withoutBank);
      await second;
      await pumpEventQueue();
      expect(tunnel.saved, {_bank});
      expect(h.controller.excludedApps, {_bank});

      // Nor does one overtaken while the saved list is read again.
      final reading = tunnel.readGate = Completer<void>();
      tunnel.launcherAnswers.add(Completer()..complete(withoutBank));
      await h.controller.launchableApps();
      await pumpEventQueue();
      await h.controller.launchableApps();
      reading.complete();
      await pumpEventQueue();
      expect(tunnel.saved, {_bank});
      expect(h.controller.excludedApps, {_bank});
    });

    test('an inventory asked before the tunnel said an app is gone does not '
        'bring it back', () async {
      final (h, tunnel) = await _splitTunnelHarness(saved: {_bank});
      addTearDown(h.close);
      final answer = Completer<List<InstalledApp>>();
      tunnel.launcherAnswers.add(answer);
      final inventory = h.controller.launchableApps();
      tunnel.emitState(
        VpnRuntimeState(
          phase: VpnRuntimePhase.connected,
          protocol: VpnProtocol.wireGuard,
          locationId: _frankfurt.id,
          excludedApps: const [],
          skippedExclusions: const [_bank],
        ),
      );
      await pumpEventQueue();
      expect(h.controller.excludedAppsAwaitReconnect, isFalse);
      answer.complete(tunnel.apps);
      expect(await inventory, hasLength(2));
      await pumpEventQueue();
      expect(h.controller.excludedAppsAwaitReconnect, isFalse);
    });

    group('an app native code forgot', () {
      const gone = 'org.example.gone';

      // What native code publishes once a start found [gone] uninstalled.
      Future<void> startForgets(_SplitTunnelTunnel tunnel) async {
        tunnel.saved = {_bank};
        tunnel.emitState(
          VpnRuntimeState(
            phase: VpnRuntimePhase.connected,
            protocol: VpnProtocol.wireGuard,
            locationId: _frankfurt.id,
            excludedApps: const [_bank],
            skippedExclusions: const [gone],
          ),
        );
        await pumpEventQueue();
      }

      test('an older storage read cannot restore the removed app', () async {
        final (h, tunnel) = await _splitTunnelHarness(saved: {_bank, gone});
        addTearDown(h.close);
        final older = tunnel.readGate = Completer<void>();
        await h.controller.launchableApps();
        await pumpEventQueue();

        tunnel.readGate = null;
        await startForgets(tunnel);
        expect(h.controller.excludedApps, {_bank});
        older.complete();
        await pumpEventQueue();

        expect(h.controller.excludedApps, {_bank});
        expect(tunnel.writes, isEmpty);
        await h.controller.setAppExcluded(_game, true);
        expect(tunnel.saved, {_bank, _game});
      });

      test(
        'an inventory cannot prune an old list during a newer native read',
        () async {
          final (h, tunnel) = await _splitTunnelHarness(
            saved: {_bank, _game, gone},
          );
          addTearDown(h.close);
          // The launcher offers the bank and the game. It would drop only gone.
          final inventory = tunnel.readGate = Completer<void>();
          await h.controller.launchableApps();
          await pumpEventQueue();

          // Android has already removed both gone and the game, e.g. on an
          // earlier failed start. This connection names no skipped packages.
          final latest = tunnel.readGate = Completer<void>();
          tunnel
            ..saved = {_bank}
            ..emitState(
              VpnRuntimeState(
                phase: VpnRuntimePhase.connected,
                protocol: VpnProtocol.wireGuard,
                locationId: _frankfurt.id,
                excludedApps: const [_bank],
              ),
            );
          await pumpEventQueue();
          inventory.complete();
          await pumpEventQueue();
          latest.complete();
          await pumpEventQueue();
          expect(tunnel.writes, isEmpty);
          expect(tunnel.saved, {_bank});
          expect(h.controller.excludedApps, {_bank});
        },
      );

      test('does not come back with the next choice', () async {
        final (h, tunnel) = await _splitTunnelHarness(saved: {_bank, gone});
        addTearDown(h.close);
        await startForgets(tunnel);
        expect(h.controller.excludedApps, {_bank});
        expect(h.controller.excludedAppsMatchTunnel, isTrue);
        expect(tunnel.writes, isEmpty);
        await h.controller.setAppExcluded(_game, true);
        expect(tunnel.saved, {_bank, _game});
      });

      test('in a start that failed is not kept by the next one', () async {
        final (h, tunnel) = await _splitTunnelHarness(saved: {_bank, gone});
        addTearDown(h.close);
        // Only a connected tunnel names what it skipped: that start never did,
        // and the next one no longer finds [gone] in the saved list.
        tunnel
          ..saved = {_bank}
          ..emitState(
            const VpnRuntimeState(
              phase: VpnRuntimePhase.error,
              messageCode: 'wireguard_handshake_timeout',
              noTunnelLeft: true,
            ),
          )
          ..emitState(
            VpnRuntimeState(
              phase: VpnRuntimePhase.connected,
              protocol: VpnProtocol.wireGuard,
              locationId: _frankfurt.id,
              excludedApps: const [_bank],
            ),
          );
        await pumpEventQueue();
        expect(h.controller.excludedApps, {_bank});
        expect(h.controller.excludedAppsAwaitReconnect, isFalse);
        expect(h.controller.excludedAppsMatchTunnel, isTrue);
        expect(tunnel.writes, isEmpty);
      });

      test('is not shown as excluded once installed again', () async {
        final (h, tunnel) = await _splitTunnelHarness(saved: {_bank, gone});
        addTearDown(h.close);
        // A start that failed publishes no list: the page reads it.
        tunnel
          ..saved = {_bank}
          ..apps = [
            ...tunnel.apps,
            const InstalledApp(packageName: gone, label: 'Installed again'),
          ];
        expect(await h.controller.launchableApps(), hasLength(3));
        await pumpEventQueue();
        expect(h.controller.excludedApps, {_bank});
        expect(tunnel.writes, isEmpty);
      });

      test('never takes a choice made meanwhile with it', () async {
        final (h, tunnel) = await _splitTunnelHarness(saved: {_bank, gone});
        addTearDown(h.close);
        final gate = tunnel.readGate = Completer<void>();
        await startForgets(tunnel);
        await h.controller.setAppExcluded(_game, true);
        gate.complete();
        await pumpEventQueue();
        expect(h.controller.excludedApps, contains(_game));
        expect(tunnel.saved, contains(_game));
        expect(h.controller.excludedApps, tunnel.saved);
      });

      test('never hides a choice still being saved', () async {
        final (h, tunnel) = await _splitTunnelHarness(saved: {_bank, gone});
        addTearDown(h.close);
        final gate = tunnel.writeGate = Completer<void>();
        final choice = h.controller.setAppExcluded(_game, true);
        await startForgets(tunnel);
        expect(h.controller.excludedApps, contains(_game));
        gate.complete();
        await choice;
        await pumpEventQueue();
        expect(h.controller.excludedApps, contains(_game));
        expect(h.controller.excludedApps, tunnel.saved);
      });

      test('leaves a list still being read for the first time', () async {
        final tunnel = _SplitTunnelTunnel()..saved = {_bank, gone};
        final gate = tunnel.readGate = Completer<void>();
        final h = await _signedInHarness(withTunnel: tunnel);
        addTearDown(h.close);
        expect(h.controller.excludedAppsLoaded, isFalse);
        await startForgets(tunnel);
        gate.complete();
        await pumpEventQueue();
        expect(h.controller.excludedAppsLoaded, isTrue);
        expect(h.controller.excludedApps, {_bank});
      });
    });

    test('an empty launcher answer forgets nothing', () async {
      final (h, tunnel) = await _splitTunnelHarness(saved: {_bank});
      addTearDown(h.close);
      tunnel.apps = const <InstalledApp>[];
      expect(await h.controller.launchableApps(), isEmpty);
      await pumpEventQueue();
      expect(tunnel.writes, isEmpty);
      expect(h.controller.excludedApps, {_bank});
    });

    test('a list read after the launcher apps is cleaned too', () async {
      const String gone = 'org.example.gone';
      final _SplitTunnelTunnel tunnel = _SplitTunnelTunnel()
        ..saved = {_game, gone}
        ..readFailure = const NativeVpnException('secure_storage_read_failed');
      final _SignedInHarness h = await _signedInHarness(withTunnel: tunnel);
      addTearDown(h.close);
      expect(h.controller.excludedAppsLoaded, isFalse);
      tunnel.readFailure = null;
      expect(await h.controller.launchableApps(), hasLength(2));
      await pumpEventQueue();
      expect(h.controller.excludedAppsLoaded, isTrue);
      expect(tunnel.saved, {_game});
      expect(h.controller.excludedApps, {_game});
    });

    // Between the stop and the next interface, every app leaves by the usual
    // network with the user's real address: nothing the API can answer
    // before may wait in that gap. OpenVPN's new certificate cannot: native
    // code refuses its request while the engine that uses the key runs.
    for (final (protocol, choice, beforeStop) in [
      (VpnProtocol.wireGuard, 'wireguard', ['listDevices', 'registerDevice']),
      (VpnProtocol.openVpn, 'openvpn', ['listDevices', 'registerDevice']),
    ]) {
      test('a reconnection for the list stops the ${protocol.name} tunnel '
          'only once the next one can start', () async {
        final (h, tunnel) = await _awaitingReconnection(
          protocol: protocol,
          choice: choice,
        );
        final running = <String>[];
        for (final call in ['listDevices', 'registerDevice']) {
          h.api.hooks[call] = () async {
            if (tunnel.disconnectCalls == 0) running.add(call);
          };
        }
        await h.controller.reconnectToApplyExcludedApps();
        expect(running, beforeStop);
        expect(tunnel.disconnectCalls, 1);
        expect(
          protocol == VpnProtocol.openVpn
              ? tunnel.openVpnConnections
              : tunnel.wireGuardConnections,
          hasLength(1),
        );
        expect(h.controller.notice, isNull);
      });
    }

    // The certificate is the first request after the stop, which Android
    // makes with sockets it is destroying: lost there, it left the user with
    // no tunnel at all.
    test('a certificate request the network dropped as the tunnel stopped is '
        'sent again', () async {
      final pauses = <Duration>[];
      final (h, tunnel) = await _awaitingReconnection(
        protocol: VpnProtocol.openVpn,
        choice: 'openvpn',
        delay: (pause) async => pauses.add(pause),
      );
      h.api.ipFailures['createOpenVpnProfile'] = [
        const ApiNetworkException(stage: 'http', family: 'ipv4'),
      ];
      await h.controller.reconnectToApplyExcludedApps();
      expect(tunnel.disconnectCalls, 1);
      expect(pauses, [const Duration(milliseconds: 400)]);
      expect(h.api.csrRequests, hasLength(2));
      expect(h.api.csrRequests.toSet(), hasLength(1));
      expect(tunnel.openVpnConnections, hasLength(1));
      expect(h.controller.notice, isNull);
    });

    // Without its device, or with its identity refused, the registration is
    // that first request. The API knows a device by its public key: the same
    // key, sent again, finds the device of an answer that was lost.
    for (final (refused, protocol, choice) in [
      (true, VpnProtocol.wireGuard, 'wireguard'),
      (true, VpnProtocol.openVpn, 'openvpn'),
      (false, VpnProtocol.wireGuard, 'wireguard'),
      (false, VpnProtocol.openVpn, 'openvpn'),
    ]) {
      test('a registration the network dropped as the tunnel stopped is sent '
          'again with the same key (${protocol.name}, '
          '${refused ? 'identity refused' : 'device removed'})', () async {
        final pauses = <Duration>[];
        final (h, tunnel) = await _awaitingReconnection(
          protocol: protocol,
          choice: choice,
          delay: (pause) async => pauses.add(pause),
        );
        h.api.registerDeviceFailures.addAll([
          if (refused)
            const ApiException(
              statusCode: 409,
              errorCode: 'device_identity_revoked',
            ),
          const ApiNetworkException(stage: 'http', family: 'ipv4'),
        ]);
        if (!refused) {
          h.api.deviceListResult = const DeviceList(limit: 2, devices: []);
        }
        await h.controller.reconnectToApplyExcludedApps();
        expect(tunnel.disconnectCalls, 1);
        expect(pauses, [const Duration(milliseconds: 400)]);
        final sent = h.api.registerDeviceCalls.skip(refused ? 1 : 0).toList();
        expect(sent, hasLength(2));
        expect(
          {for (final call in sent) (call.publicKey, call.locationId)},
          {(h.tunnel.wireGuardPublicKey, _frankfurt.id)},
        );
        expect(
          tunnel.openVpnConnections.length + tunnel.wireGuardConnections.length,
          1,
        );
        expect(h.controller.notice, isNull);
      });
    }

    // The user's stop wins at once, whether the tunnel in place still runs or
    // its certificate request waits to be sent again.
    for (final stopped in [false, true]) {
      test('a stop asked while a reconnection prepares wins (tunnel already '
          'stopped: $stopped)', () async {
        final entered = Completer<void>();
        final release = Completer<void>();
        Future<void> wait() {
          entered.complete();
          return release.future;
        }

        final (h, tunnel) = await _awaitingReconnection(
          protocol: VpnProtocol.openVpn,
          choice: 'openvpn',
          delay: (_) => wait(),
        );
        tunnel.systemProtection = const SystemVpnProtection(
          alwaysOn: false,
          lockdown: false,
        );
        if (stopped) {
          h.api.ipFailures['createOpenVpnProfile'] = [
            const ApiNetworkException(stage: 'http', family: 'ipv4'),
          ];
        } else {
          h.api.hooks['registerDevice'] = wait;
        }
        final reconnecting = h.controller.reconnectToApplyExcludedApps();
        await entered.future;
        expect(tunnel.disconnectCalls, stopped ? 1 : 0);
        expect(h.controller.isConnected, !stopped);
        // « Se déconnecter » while connected, « Annuler » once it is not.
        await (stopped
            ? h.controller.cancelConnectionAttempt()
            : h.controller.requestUserDisconnect());
        expect(h.controller.isConnecting, isFalse);
        expect(h.controller.isChangingLocation, isFalse);
        expect(h.controller.tunnelState.phase, VpnRuntimePhase.idle);
        release.complete();
        await reconnecting;
        await pumpEventQueue();
        expect(h.api.csrRequests, hasLength(stopped ? 1 : 0));
        expect(tunnel.openVpnConnections, isEmpty);
        expect(h.controller.tunnelState.phase, VpnRuntimePhase.idle);
        expect(h.controller.notice, isNull);
      });
    }

    // Its tunnel can fail while its reconnection prepares. Native code either
    // says that nothing is left of it, or its stop is asked and confirmed
    // before another one starts.
    for (final (protocol, choice) in [
      (VpnProtocol.wireGuard, 'wireguard'),
      (VpnProtocol.openVpn, 'openvpn'),
    ]) {
      for (final left in [false, true]) {
        test('a ${protocol.name} tunnel that fails while its reconnection '
            'prepares is ${left ? 'not ' : ''}stopped again', () async {
          final (h, tunnel) = await _awaitingReconnection(
            protocol: protocol,
            choice: choice,
          );
          h.api.hooks['listDevices'] = () async {
            h.api.hooks.remove('listDevices');
            tunnel.emitState(
              VpnRuntimeState(
                phase: VpnRuntimePhase.error,
                protocol: protocol,
                messageCode: '${protocol.name.toLowerCase()}_failed',
                locationId: left ? null : _frankfurt.id,
                noTunnelLeft: left,
              ),
            );
            await pumpEventQueue();
          };
          // As native code reports the start that follows, then its failure.
          final change = <bool>[];
          final method = protocol == VpnProtocol.openVpn
              ? 'connectOpenVpn'
              : 'connectWireGuard';
          tunnel.hooks[method] = () async {
            change.add(tunnel.disconnectCalls > 0);
            tunnel._stateEvents.add(
              VpnRuntimeState(
                phase: VpnRuntimePhase.disconnecting,
                protocol: protocol,
              ),
            );
            await pumpEventQueue();
            throw const NativeVpnException('native_operation_failed');
          };
          await h.controller.reconnectToApplyExcludedApps();
          // OpenVPN's engine is stopped whatever its error says (A09-01).
          expect(change, [!left || protocol == VpnProtocol.openVpn]);
          expect(h.controller.isConnecting, isFalse);
          expect(h.controller.isChangingLocation, isFalse);
          expect(
            h.controller.notice?.arguments['code'],
            'native_operation_failed',
          );
          expect(h.controller.tunnelState.phase, VpnRuntimePhase.error);
        });
      }
    }

    // Whatever refuses the next tunnel, the one in place keeps protecting
    // the traffic, still shown connected, and the refusal is explained.
    for (final refusal in [
      'subscription',
      'registration',
      'protocol withdrawn',
      'network',
      'certificate delay',
    ]) {
      test('a reconnection for the list refused by its $refusal leaves the '
          'tunnel in place', () async {
        final openVpn = refusal == 'certificate delay';
        final (h, tunnel) = await _awaitingReconnection(
          protocol: openVpn ? VpnProtocol.openVpn : VpnProtocol.wireGuard,
          choice: openVpn ? 'openvpn' : 'wireguard',
        );
        switch (refusal) {
          case 'subscription':
            h.api.profilesByToken[h.controller.token!] = UserProfile(
              userId: h.controller.profile!.userId,
              canUseVpn: false,
            );
            expect(await h.controller.refreshGuestAccount(), isTrue);
          case 'registration':
            h.api.registerDeviceFailure = const ApiException(
              statusCode: 403,
              errorCode: 'subscription_required',
            );
          case 'protocol withdrawn':
            h.api.locationsResult = const [
              Location(
                id: 'frankfurt-01',
                city: 'Frankfurt',
                countryCode: 'DE',
                displayName: 'Frankfurt 1',
                supportedProtocols: {VpnProtocol.openVpn},
              ),
            ];
          case 'network':
            h.api.listDevicesFailure = const ApiNetworkException();
          case 'certificate delay':
            tunnel.openVpnRetryAfterSeconds = 1200;
        }
        await h.controller.reconnectToApplyExcludedApps();
        expect(tunnel.disconnectCalls, 0);
        expect(tunnel.wireGuardConnections, isEmpty);
        expect(tunnel.openVpnConnections, isEmpty);
        expect(h.api.createOpenVpnCalls, isEmpty);
        expect(h.controller.tunnelState, same(tunnel.state));
        expect(h.controller.isConnected, isTrue);
        expect(h.controller.isConnecting, isFalse);
        expect(h.controller.isChangingLocation, isFalse);
        expect(h.controller.notice, isNotNull);
        if (refusal == 'subscription') {
          expect(h.controller.notice?.messageKey, 'guest.premiumRequired');
        }
        if (refusal == 'protocol withdrawn') {
          expect(
            h.controller.notice?.arguments['code'],
            'protocol_unavailable_at_location',
          );
        }
        if (refusal == 'certificate delay') {
          expect(h.controller.notice?.arguments['code'], 'rate_limited');
          expect(h.controller.notice?.arguments['seconds'], 1200);
        }
        // Stopping stays possible, and « Reconnecter » once it can work.
        expect(h.controller.excludedAppsAwaitReconnect, isTrue);
        tunnel.systemProtection = const SystemVpnProtection(
          alwaysOn: false,
          lockdown: false,
        );
        await h.controller.requestUserDisconnect();
        expect(tunnel.disconnectByUserCalls, 1);
      });
    }

    for (final ended in [VpnRuntimePhase.disconnecting, VpnRuntimePhase.idle]) {
      test('a tunnel stopped elsewhere while its reconnection prepares is '
          'not started again (${ended.name})', () async {
        final (h, tunnel) = await _awaitingReconnection(
          protocol: VpnProtocol.wireGuard,
          choice: 'wireguard',
        );
        final entered = Completer<void>();
        final reply = Completer<void>();
        h.api.hooks['listDevices'] = () async {
          entered.complete();
          await reply.future;
        };
        final reconnecting = h.controller.reconnectToApplyExcludedApps();
        await entered.future;
        expect(h.controller.isConnected, isTrue);
        // The quick tile, the notification or Android's settings.
        tunnel.state = VpnRuntimeState(phase: ended);
        tunnel._stateEvents.add(tunnel.state);
        await pumpEventQueue();
        expect(h.controller.isChangingLocation, isFalse);
        expect(h.controller.isConnecting, isFalse);
        reply.complete();
        await reconnecting;
        expect(tunnel.wireGuardConnections, isEmpty);
        expect(tunnel.disconnectCalls, 0);
        expect(h.api.registerDeviceCalls, isEmpty);
      });
    }

    testWidgets('the change card does not take the tunnel to replace for the '
        'end of the change', (tester) async {
      final (h, tunnel) = await _awaitingReconnection(
        protocol: VpnProtocol.openVpn,
        choice: 'openvpn',
      );
      final entered = Completer<void>(), release = Completer<void>();
      h.api.hooks['registerDevice'] = () async {
        entered.complete();
        await release.future;
      };
      final reconnecting = h.controller.reconnectToApplyExcludedApps();
      await tester.pump();
      await entered.future;
      expect(tunnel.disconnectCalls, 0);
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
      expect(find.text('Emplacement mis à jour.'), findsNothing);
      expect(
        find.text('Préparation du changement d’emplacement…'),
        findsOneWidget,
      );
      release.complete();
      await reconnecting;
    });

    for (final protocol in [VpnProtocol.wireGuard, VpnProtocol.openVpn]) {
      test('a ${protocol.name} tunnel whose stop is not confirmed is not '
          'replaced, and says so', () async {
        final (h, tunnel) = await _awaitingReconnection(
          protocol: protocol,
          choice: protocol == VpnProtocol.openVpn ? 'openvpn' : 'wireguard',
        );
        final code = '${protocol.name.toLowerCase()}_stop_timeout';
        tunnel.disconnectFailure = NativeVpnException(code);
        await h.controller.reconnectToApplyExcludedApps();
        expect(tunnel.disconnectCalls, 1);
        expect(tunnel.wireGuardConnections, isEmpty);
        expect(tunnel.openVpnConnections, isEmpty);
        expect(h.api.createOpenVpnCalls, isEmpty);
        expect(h.controller.tunnelState.phase, VpnRuntimePhase.error);
        expect(h.controller.tunnelState.messageCode, code);
        // An engine kept by a failed stop is still OpenVPN's to stop.
        expect(h.controller.tunnelState.protocol, protocol);
        expect(h.controller.notice?.arguments['code'], code);
        expect(h.controller.isConnecting, isFalse);
      });
    }

    // The tile started an older OpenVPN profile: applying the list keeps the
    // tunnel's protocol, and never rewrites the saved choice.
    for (final choice in <String?>[null, 'wireguard']) {
      test('a reconnection for the list keeps the OpenVPN tunnel\'s protocol '
          'under the ${choice ?? 'absent'} choice', () async {
        final (h, tunnel) = await _awaitingReconnection(
          protocol: VpnProtocol.openVpn,
          choice: choice,
        );
        final saved = h.controller.protocolPreference;
        await h.controller.reconnectToApplyExcludedApps();
        expect(tunnel.disconnectCalls, 1);
        expect(tunnel.openVpnConnections, hasLength(1));
        expect(tunnel.wireGuardConnections, isEmpty);
        expect(h.controller.protocolPreference, saved);
        expect(h.controller.notice, isNull);
        // The next connection follows the saved choice again.
        await h.controller.disconnect();
        await h.controller.connect();
        expect(tunnel.wireGuardConnections, hasLength(1));
        expect(tunnel.openVpnConnections, hasLength(1));
      });
    }

    test('a reconnection for the list works where only the tunnel\'s protocol '
        'is offered', () async {
      final (h, tunnel) = await _awaitingReconnection(
        protocol: VpnProtocol.openVpn,
        choice: 'wireguard',
        catalogue: const [
          Location(
            id: 'frankfurt-01',
            city: 'Frankfurt',
            countryCode: 'DE',
            displayName: 'Frankfurt 1',
            supportedProtocols: <VpnProtocol>{VpnProtocol.openVpn},
          ),
          _frankfurt02,
        ],
      );
      await h.controller.reconnectToApplyExcludedApps();
      expect(h.controller.notice, isNull);
      expect(tunnel.disconnectCalls, 1);
      expect(tunnel.openVpnConnections, hasLength(1));
    });

    test('a platform without split tunneling offers nothing', () async {
      final _SignedInHarness h = await _signedInHarness();
      addTearDown(h.close);
      expect(h.controller.supportsSplitTunneling, isFalse);
      expect(await h.controller.launchableApps(), isEmpty);
      await h.controller.setAppExcluded(_bank, true);
      expect(h.controller.excludedApps, isEmpty);
    });
  });
}
