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
  Set<String> get excludedApps => _exclusions.current;
  bool get excludedAppsLoaded => _exclusions.loaded;
  bool get excludedAppsSaving => _exclusions.saving;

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
        excludedAppsLoaded &&
        applied.length == excludedApps.length &&
        excludedApps.containsAll(applied);
  }

  /// Ignore a saved package skipped at startup until the launcher offers it
  /// again. Never filter the applied list through the current launcher.
  bool get excludedAppsAwaitReconnect => _exclusions.awaitsReconnect(
    appliedExcludedApps,
    tunnelState.skippedExclusions,
  );

  /// Android's « Block connections without VPN » is on: Android then cuts the
  /// network of every excluded app. Known only while this app's VPN is up:
  /// without it, Android 12+ tell a lockdown whichever app the permanent VPN
  /// is, and another app's never applies this list (its apps keep its VPN).
  bool get excludedAppsBlockedByLockdown =>
      appliedExcludedApps?.isNotEmpty == true &&
      systemProtection.lockdown == true;

  /// Reads the saved list once; a failed read can be retried.
  Future<void> loadExcludedApps() => _exclusions.load();

  /// Optimistic, with ordered durable writes. A failure restores the last
  /// saved list, and a late result never overwrites a newer choice.
  Future<void> setAppExcluded(String packageName, bool excluded) =>
      _exclusions.setExcluded(packageName, excluded);

  /// The apps the screen offers. Uninstalled apps are pruned from the saved list.
  Future<List<InstalledApp>> launchableApps() => _exclusions.launchableApps();

  Future<Uint8List?> appIcon(String packageName, int sizePx) async {
    try {
      return await _splitTunnelGateway?.appIcon(packageName, sizePx);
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
