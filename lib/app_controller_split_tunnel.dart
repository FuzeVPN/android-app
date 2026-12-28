part of 'app_controller.dart';

/// Split tunneling: the apps kept out of the VPN. A change is saved at once;
/// native code applies the saved list to each new tunnel, whoever starts it.
/// A tunnel already up keeps the list it started with until it reconnects,
/// which [reconnectToApplyExcludedApps] offers.
extension VpnSplitTunnel on VpnAppController {
  SplitTunnelGateway? get _splitTunnelGateway =>
      _tunnel is SplitTunnelGateway ? _tunnel as SplitTunnelGateway : null;

  bool get supportsSplitTunneling => _splitTunnelGateway != null;

  /// The apps saved as excluded; empty until read.
  Set<String> get excludedApps => _excludedApps;
  bool get excludedAppsLoaded => _excludedAppsLoaded;
  bool get excludedAppsSaving => _excludedAppWritesPending > 0;

  /// Only a connected tunnel with a native snapshot can say which apps it
  /// excludes. Losing a launcher icon does not change an existing interface.
  List<String>? get appliedExcludedApps =>
      tunnelState.isConnected ? tunnelState.excludedApps : null;

  bool get noTunnelForExclusions =>
      tunnelState.phase == VpnRuntimePhase.idle ||
      (tunnelState.phase == VpnRuntimePhase.error && tunnelState.noTunnelLeft);

  /// Recoveries may hold a TUN with its original exclusions. Until native
  /// code reports the list again, the saved preferences say nothing about it.
  bool get excludedAppsUnknown =>
      !noTunnelForExclusions && appliedExcludedApps == null;

  /// True only when the checkboxes describe the current tunnel exactly.
  bool get excludedAppsMatchTunnel {
    final applied = appliedExcludedApps;
    return applied != null &&
        _excludedAppsLoaded &&
        applied.length == _excludedApps.length &&
        _excludedApps.containsAll(applied);
  }

  /// Ignore a saved package skipped at startup until the launcher offers it
  /// again. Never filter the applied list through the current launcher.
  bool get excludedAppsAwaitReconnect {
    final List<String>? applied = appliedExcludedApps;
    if (!_excludedAppsLoaded || applied == null) return false;
    final Set<String> skipped = tunnelState.skippedExclusions.toSet();
    final requested = _excludedApps.where(
      (app) => !skipped.contains(app) || _launcherApps?.contains(app) == true,
    );
    return !setEquals(applied.toSet(), requested.toSet());
  }

  /// Android's « Block connections without VPN » is on: Android then cuts the
  /// network of every excluded app. Known only while this app's VPN is up:
  /// without it, Android 12+ tell a lockdown whichever app the permanent VPN
  /// is, and another app's never applies this list (its apps keep its VPN).
  bool get excludedAppsBlockedByLockdown =>
      appliedExcludedApps?.isNotEmpty == true &&
      systemProtection.lockdown == true;

  Future<void> _initializeExcludedApps() => loadExcludedApps();

  /// Reads the saved list once; a failed read can be retried.
  Future<void> loadExcludedApps() async {
    final SplitTunnelGateway? gateway = _splitTunnelGateway;
    if (_disposed || _excludedAppsLoaded || gateway == null) return;
    final Future<void> read = _excludedAppsRead ??= Future<void>.microtask(
      () => _readExcludedApps(gateway),
    );
    if (excludedAppsLoadFailed) {
      excludedAppsLoadFailed = false;
      // The page asks for this read while it is being built.
      scheduleMicrotask(() {
        if (!_disposed) notifyListeners();
      });
    }
    await read.timeout(
      const Duration(seconds: 4),
      onTimeout: () {
        if (!_disposed && !_excludedAppsLoaded) {
          excludedAppsLoadFailed = true;
          notifyListeners();
        }
      },
    );
  }

  Future<void> _readExcludedApps(SplitTunnelGateway gateway) async {
    final int epoch = _excludedAppsEpoch;
    try {
      final Set<String> saved = ExcludedApps.checked(
        await gateway.readExcludedApps(),
      );
      if (_disposed || epoch != _excludedAppsEpoch) return;
      _excludedApps = saved;
      _savedExcludedApps = saved;
      _excludedAppsLoaded = true;
      excludedAppsLoadFailed = false;
    } catch (_) {
      if (!_disposed && epoch == _excludedAppsEpoch) {
        excludedAppsLoadFailed = true;
      }
    } finally {
      _excludedAppsRead = null;
      if (!_disposed) notifyListeners();
    }
  }

  /// Reads the saved list again. Native code takes out of it, when a tunnel
  /// starts, the apps uninstalled since they were chosen: the next choice
  /// would save them again. A choice made meanwhile wins.
  Future<void> _rereadExcludedApps() async {
    final SplitTunnelGateway? gateway = _splitTunnelGateway;
    if (gateway == null) return;
    await _excludedAppsRead;
    await _excludedAppWrites;
    if (_disposed || !_excludedAppsLoaded) return;
    final int epoch = _excludedAppsEpoch;
    final Set<String> saved;
    try {
      saved = ExcludedApps.checked(await gateway.readExcludedApps());
    } catch (_) {
      // Read again with the next tunnel or inventory.
      return;
    }
    if (_disposed ||
        epoch != _excludedAppsEpoch ||
        setEquals(saved, _savedExcludedApps)) {
      return;
    }
    _excludedApps = saved;
    _savedExcludedApps = saved;
    notifyListeners();
  }

  /// A tunnel started without some of the saved apps, which Android did not
  /// find. An inventory asked before cannot prove that they are back.
  void _onExclusionsSkipped() {
    _launcherApps = null;
    _launcherInventory++;
    unawaited(_rereadExcludedApps());
  }

  /// Optimistic, with ordered durable writes: a failure restores the last
  /// saved list, and a late result never overwrites a newer choice.
  Future<void> setAppExcluded(String packageName, bool excluded) async {
    final SplitTunnelGateway? gateway = _splitTunnelGateway;
    if (_disposed || !_excludedAppsLoaded || gateway == null) return;
    final Set<String> next;
    try {
      final Set<String> updated = Set<String>.of(_excludedApps);
      if (excluded) {
        updated.add(packageName);
      } else {
        updated.remove(packageName);
      }
      next = ExcludedApps.checked(updated);
    } catch (_) {
      excludedAppsSaveFailed = true;
      notifyListeners();
      return;
    }
    if (setEquals(next, _excludedApps)) return;
    await _saveExcludedApps(gateway, next);
  }

  Future<void> _saveExcludedApps(
    SplitTunnelGateway gateway,
    Set<String> next,
  ) async {
    final int epoch = ++_excludedAppsEpoch;
    _excludedApps = next;
    _excludedAppWritesPending++;
    excludedAppsSaveFailed = false;
    notifyListeners();
    final Future<void> write = _excludedAppWrites.then((_) async {
      try {
        await _stored(
          () => gateway.writeExcludedApps(next),
          check: () {
            if (epoch != _excludedAppsEpoch) {
              throw const SessionOperationCancelled();
            }
          },
        );
        _savedExcludedApps = next;
        if (!_disposed && epoch == _excludedAppsEpoch) {
          excludedAppsSaveFailed = false;
        }
      } catch (_) {
        if (!_disposed && epoch == _excludedAppsEpoch) {
          _excludedApps = _savedExcludedApps;
          excludedAppsSaveFailed = true;
        }
      } finally {
        _excludedAppWritesPending--;
        if (!_disposed) notifyListeners();
      }
    });
    _excludedAppWrites = write;
    await write;
  }

  /// The apps the screen offers: those with an icon in the launcher. The
  /// saved list then forgets the apps no longer among them.
  Future<List<InstalledApp>> launchableApps() async {
    final SplitTunnelGateway? gateway = _splitTunnelGateway;
    if (gateway == null) return const <InstalledApp>[];
    final int inventory = ++_launcherInventory;
    final int choices = _excludedAppsEpoch;
    final List<InstalledApp> apps = await gateway.launchableApps();
    unawaited(
      _forgetUninstalledExcludedApps(gateway, apps, inventory, choices),
    );
    return apps;
  }

  /// Removes from the saved list the apps that [offered] no longer contains
  /// (uninstalled, disabled or without a launcher icon): the screen has no
  /// row for them, Android refuses to exclude an unknown package, and an app
  /// installed later under the same name must not inherit the choice. An
  /// empty answer proves nothing, nor does one overtaken by another
  /// [inventory] or by a tunnel that did not find an app, and none erases a
  /// choice made since it was asked ([choices]).
  Future<void> _forgetUninstalledExcludedApps(
    SplitTunnelGateway gateway,
    List<InstalledApp> offered,
    int inventory,
    int choices,
  ) async {
    if (offered.isEmpty || inventory != _launcherInventory) return;
    final Set<String> installed = <String>{
      for (final InstalledApp app in offered) app.packageName,
    };
    if (!setEquals(installed, _launcherApps)) {
      _launcherApps = installed;
      if (!_disposed) notifyListeners();
    }
    await (_excludedAppsLoaded ? _rereadExcludedApps() : loadExcludedApps());
    if (_disposed ||
        !_excludedAppsLoaded ||
        inventory != _launcherInventory ||
        choices != _excludedAppsEpoch) {
      return;
    }
    final Set<String> next = _excludedApps.where(installed.contains).toSet();
    if (next.length == _excludedApps.length) return;
    await _saveExcludedApps(gateway, next);
  }

  Future<Uint8List?> appIcon(String packageName, int sizePx) async {
    final SplitTunnelGateway? gateway = _splitTunnelGateway;
    if (gateway == null) return null;
    try {
      return await gateway.appIcon(packageName, sizePx);
    } catch (_) {
      return null;
    }
  }

  /// Reconnecting must never switch to a different, merely selected server.
  Location? get _excludedAppsTarget {
    final id = tunnelState.locationId;
    final protocol = tunnelState.protocol;
    if (id == null || protocol == null) return null;
    return locations
        .where((location) => location.id == id && location.supports(protocol))
        .firstOrNull;
  }

  bool get excludedAppsTargetUnavailable =>
      excludedAppsAwaitReconnect && _excludedAppsTarget == null;

  bool get canReconnectToApplyExcludedApps =>
      excludedAppsAwaitReconnect &&
      !excludedAppsSaving &&
      _canConnectAtLocation &&
      !amneziaRenewalRequired &&
      _excludedAppsTarget != null;

  /// Reconnects the current tunnel at its location, with its protocol, so
  /// that the saved list applies now. Android only applies a list when it
  /// establishes a VPN interface: between the two, every app uses the usual
  /// network, which the page says before the tap, unless Android blocks the
  /// traffic outside the VPN. That gap is kept short: the tunnel in place is
  /// stopped only once the next one can start.
  Future<void> reconnectToApplyExcludedApps() async {
    if (!canReconnectToApplyExcludedApps) return;
    await changeLocationAndConnect(_excludedAppsTarget!, reconnect: true);
  }
}
