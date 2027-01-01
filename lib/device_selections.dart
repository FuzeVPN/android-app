import 'dart:async';

import 'package:flutter/foundation.dart' show setEquals;

import 'core/excluded_apps.dart';
import 'core/favorite_locations.dart';
import 'core/session_lifecycle.dart';
import 'native_vpn_bridge.dart' show FavoriteLocationStore, SplitTunnelGateway;

/// A durable write using the controller's existing storage retry policy.
typedef SelectionWrite =
    Future<void> Function(
      Future<void> Function() write, {
      required void Function() check,
    });

/// One device-local selection. The two lists have independent queues, sharing
/// only the controller's storage retry policy and notification lifetime.
sealed class _StoredSelection {
  _StoredSelection(
    this._checked, {
    required this._isDisposed,
    required this._notify,
    required this._stored,
  });

  final Set<String> Function(Set<String>) _checked;
  final bool Function() _isDisposed;
  final void Function() _notify;
  final SelectionWrite _stored;

  // Null distinguishes unread from a successful read of an empty list.
  Set<String>? _saved;
  // Only the latest optimistic choice is visible until its write settles.
  Set<String>? _pending;
  int _revision = 0;
  Future<void>? _reading;
  Future<void> _writes = Future<void>.value();
  bool loadFailed = false;
  bool saveFailed = false;

  Set<String> get current => _pending ?? _saved ?? const <String>{};
  bool get loading => _reading != null && !loaded;
  bool get loaded => _saved != null;
  bool get saving => _pending != null;
  bool get canEdit => !_isDisposed() && loaded;

  void _notifyIfActive() {
    if (!_isDisposed()) _notify();
  }

  Future<void> _load(
    Future<Set<String>> Function()? read, {
    required bool notifyLoading,
  }) async {
    if (_isDisposed() || loaded || read == null) return;
    final pending = _reading ??= Future<void>.microtask(
      () => _readSelection(read),
    );
    final retry = loadFailed;
    loadFailed = false;
    if (notifyLoading) {
      _notify();
    } else if (retry) {
      // The exclusions page requests its read while it is being built.
      scheduleMicrotask(_notifyIfActive);
    }
    // Bound each caller's wait. A retry joins the slow read, whose late
    // result is still authoritative until the user can edit the selection.
    await pending.timeout(
      const Duration(seconds: 4),
      onTimeout: () {
        if (!_isDisposed() && !loaded) {
          loadFailed = true;
          _notify();
        }
      },
    );
  }

  void _restore(Set<String> values) {
    _saved = values;
    loadFailed = false;
  }

  Future<void> _readSelection(Future<Set<String>> Function() read) async {
    final revision = _revision;
    try {
      final saved = _checked(await read());
      if (!_isDisposed() && revision == _revision) _restore(saved);
    } catch (_) {
      if (!_isDisposed() && revision == _revision) loadFailed = true;
    } finally {
      _reading = null;
      _notifyIfActive();
    }
  }

  Future<void> _setMember(
    String id,
    bool selected,
    Future<void> Function(Set<String>)? persist,
  ) async {
    if (!canEdit || persist == null) return;
    final Set<String> next;
    try {
      final updated = Set<String>.of(current);
      final changed = selected ? updated.add(id) : updated.remove(id);
      if (!changed) return;
      next = _checked(updated);
    } catch (_) {
      saveFailed = true;
      _notify();
      return;
    }
    await _saveSelection(next, persist);
  }

  /// Await the actual write. A timeout could let an older native write
  /// finish after a more recent one.
  Future<void> _saveSelection(
    Set<String> next,
    Future<void> Function(Set<String>) persist,
  ) {
    final revision = ++_revision;
    _pending = next;
    saveFailed = false;
    final write = _writes.then((_) async {
      try {
        await _stored(
          () => persist(next),
          check: () {
            if (revision != _revision) throw const SessionOperationCancelled();
          },
        );
        // Even a superseded write is the fallback if the next one fails.
        _saved = next;
        if (!_isDisposed() && revision == _revision) saveFailed = false;
      } catch (_) {
        if (!_isDisposed() && revision == _revision) saveFailed = true;
      } finally {
        // Clearing the latest choice exposes the last durable state, even
        // when this write failed and an older one succeeded in the meantime.
        if (revision == _revision) _pending = null;
        _notifyIfActive();
      }
    });
    // Queue before notifying. A listener can make the next choice immediately.
    _writes = write;
    _notify();
    return write;
  }
}

/// Favorite IDs survive a catalogue change, including unavailable servers.
final class FavoriteSelection extends _StoredSelection {
  FavoriteSelection(
    this._store, {
    required super.isDisposed,
    required super.notify,
    required super.stored,
  }) : super(FavoriteLocations.checked);

  final FavoriteLocationStore? _store;

  bool get atLimit => current.length >= FavoriteLocations.maximumCount;

  Future<void> load() =>
      _load(_store?.readFavoriteLocations, notifyLoading: true);

  Future<void> toggle(String id) async {
    if (current.contains(id)) return remove(id);
    if (!atLimit) await _setMember(id, true, _store?.writeFavoriteLocations);
  }

  Future<void> remove(String id) =>
      _setMember(id, false, _store?.writeFavoriteLocations);
}

/// The saved exclusions and the latest launcher inventory. A tunnel's
/// applied exclusions belong to the native snapshot and never change here.
final class ExcludedAppSelection extends _StoredSelection {
  ExcludedAppSelection(
    this._gateway, {
    required super.isDisposed,
    required super.notify,
    required super.stored,
  }) : super(ExcludedApps.checked);

  final SplitTunnelGateway? _gateway;
  int _refresh = 0;
  Set<String>? _launcherApps;
  int _launcherInventory = 0;

  Future<void> load() =>
      _load(_gateway?.readExcludedApps, notifyLoading: false);

  /// Native code removes uninstalled apps at tunnel start. A newer refresh
  /// or a change by the user takes precedence over an older answer.
  Future<void> refresh() async {
    final gateway = _gateway;
    if (gateway == null) return;
    final refresh = ++_refresh;
    await _reading;
    await _writes;
    if (!canEdit || refresh != _refresh || saving) return;
    final choices = _revision;
    final Set<String> saved;
    try {
      saved = _checked(await gateway.readExcludedApps());
    } catch (_) {
      // Read again with the next tunnel or inventory.
      return;
    }
    if (_isDisposed() ||
        refresh != _refresh ||
        choices != _revision ||
        setEquals(saved, _saved)) {
      return;
    }
    _restore(saved);
    _notify();
  }

  /// A tunnel did not find an app. An older inventory cannot prove it is back.
  void onSkipped() {
    _launcherApps = null;
    _launcherInventory++;
    unawaited(refresh());
  }

  bool awaitsReconnect(List<String>? applied, List<String> skippedApps) {
    if (!loaded || applied == null) return false;
    final skipped = skippedApps.toSet();
    final requested = current.where(
      (app) => !skipped.contains(app) || _launcherApps?.contains(app) == true,
    );
    return !setEquals(applied.toSet(), requested.toSet());
  }

  Future<void> setExcluded(String packageName, bool excluded) =>
      _setMember(packageName, excluded, _gateway?.writeExcludedApps);

  Future<List<InstalledApp>> launchableApps() async {
    final gateway = _gateway;
    if (gateway == null) return const <InstalledApp>[];
    final inventory = ++_launcherInventory;
    final choices = _revision;
    final apps = await gateway.launchableApps();
    unawaited(
      _forgetUninstalledExcludedApps(gateway, apps, inventory, choices),
    );
    return apps;
  }

  /// Do not let a reinstalled app inherit the old choice. An empty answer
  /// proves nothing. Neither can an outdated inventory erase a newer choice.
  Future<void> _forgetUninstalledExcludedApps(
    SplitTunnelGateway gateway,
    List<InstalledApp> offered,
    int inventory,
    int choices,
  ) async {
    if (offered.isEmpty || inventory != _launcherInventory) return;
    final installed = <String>{for (final app in offered) app.packageName};
    if (!setEquals(installed, _launcherApps)) {
      _launcherApps = installed;
      _notifyIfActive();
    }
    final read = loaded ? refresh() : load();
    final refreshVersion = _refresh;
    await read;
    // A newer native refresh may still be reading a shorter list. Pruning
    // the old list now would write back an app that Android just removed.
    if (!canEdit ||
        inventory != _launcherInventory ||
        choices != _revision ||
        refreshVersion != _refresh) {
      return;
    }
    final next = Set<String>.unmodifiable(current.where(installed.contains));
    if (next.length == current.length) return;
    await _saveSelection(next, gateway.writeExcludedApps);
  }
}
