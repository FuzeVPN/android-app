import 'dart:async';
import 'dart:typed_data';

import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/core/excluded_apps.dart';
import 'package:fuzevpn_android/device_selections.dart';
import 'package:fuzevpn_android/native_vpn_bridge.dart';

class _Preferences implements FavoriteLocationStore, SplitTunnelGateway {
  final reads = Completer<Set<String>>();
  final writes = <Set<String>>[];
  final firstWrite = Completer<void>();
  Set<String> exclusions = const {};

  @override
  Future<Set<String>> readFavoriteLocations() => reads.future;

  @override
  Future<void> writeFavoriteLocations(Set<String> ids) async {
    writes.add(ids);
    if (writes.length == 1) {
      await firstWrite.future;
    } else {
      throw StateError('storage unavailable');
    }
  }

  @override
  Future<Set<String>> readExcludedApps() async => exclusions;

  @override
  Future<void> writeExcludedApps(Set<String> ids) async {
    exclusions = ids;
  }

  @override
  Future<List<InstalledApp>> launchableApps() async => const [];

  @override
  Future<Uint8List?> appIcon(String packageName, int sizePx) async => null;
}

Future<void> _write(
  Future<void> Function() write, {
  required void Function() check,
}) => write();

void main() {
  test('a failed last write uses the preceding success, even when '
      'superseded, without holding the other list', () async {
    final store = _Preferences()..reads.complete({'a'});
    final favorites = FavoriteSelection(
      store,
      isDisposed: () => false,
      notify: () {},
      stored: _write,
    );
    final exclusions = ExcludedAppSelection(
      store,
      isDisposed: () => false,
      notify: () {},
      stored: _write,
    );
    await Future.wait([favorites.load(), exclusions.load()]);
    final first = favorites.toggle('b');
    final last = favorites.toggle('c');
    await exclusions.setExcluded('org.example.app', true);
    expect(store.exclusions, {'org.example.app'});
    expect(exclusions.saving, isFalse);
    expect(favorites.saving, isTrue);
    expect(favorites.current, {'a', 'b', 'c'});
    expect(store.writes, hasLength(1));

    store.firstWrite.complete();
    await Future.wait([first, last]);
    expect(favorites.current, {'a', 'b'});
    expect(favorites.saveFailed, isTrue);
    expect(favorites.saving, isFalse);
    expect(exclusions.saveFailed, isFalse);
    expect(() => favorites.current.add('c'), throwsUnsupportedError);
  });

  test('a scheduled storage retry cannot replace a newer choice', () async {
    final store = _Preferences()..reads.complete({'a'});
    final retry = Completer<void>();
    var attempts = 0;
    final favorites = FavoriteSelection(
      store,
      isDisposed: () => false,
      notify: () {},
      stored: (write, {required check}) async {
        if (++attempts == 1) {
          await retry.future;
          check();
        }
        await write();
      },
    );
    await favorites.load();
    final first = favorites.toggle('b');
    await pumpEventQueue();
    expect(attempts, 1);
    final second = favorites.toggle('c');
    retry.complete();
    store.firstWrite.complete();
    await Future.wait([first, second]);
    expect(store.writes, [
      {'a', 'b', 'c'},
    ]);
    expect(favorites.current, store.writes.single);
    expect(favorites.saveFailed, isFalse);
  });

  test('disposing during a read leaves the selection unpublished', () async {
    final store = _Preferences();
    var disposed = false;
    var notifications = 0;
    final favorites = FavoriteSelection(
      store,
      isDisposed: () => disposed,
      notify: () => notifications++,
      stored: _write,
    );
    final read = favorites.load();
    expect(favorites.loading, isTrue);
    expect(notifications, 1);
    disposed = true;
    store.reads.complete({'a'});
    await read;
    await favorites.toggle('b');
    expect(notifications, 1);
    expect(favorites.loaded, isFalse);
    expect(favorites.current, isEmpty);
    expect(store.writes, isEmpty);
  });
}
