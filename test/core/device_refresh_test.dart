import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/core/device_inventory.dart';
import 'package:fuzevpn_android/core/ip_activation_attempt.dart';
import 'package:fuzevpn_android/core/list_refresh.dart';
import 'package:fuzevpn_android/core/session_lifecycle.dart';

void main() {
  test('a list requested during a change cannot confirm that change', () async {
    final devices = DeviceInventory();
    final reply = Completer<void>();
    final saving = devices.sendChange(() => reply.future);
    final early = devices.settleableDoubt;
    expect(devices.changePending, isTrue);
    reply.complete();
    await saving;
    expect(devices.listReceived(early), isFalse);
    expect(devices.confirmed, isFalse);
    expect(devices.listReceived(devices.settleableDoubt), isTrue);
    expect(devices.confirmed, isTrue);
  });

  for (final changedAgain in [false, true]) {
    test('a connection joins only the background read of its own change '
        '(changed again: $changedAgain)', () async {
      final devices = DeviceInventory();
      await devices.sendChange(() async {});
      final original = devices.settleableDoubt;
      final reply = Completer<void>();
      devices.rereadInBackground(() async {
        await reply.future;
        devices.listReceived(original);
      });
      if (changedAgain) await devices.sendChange(() async {});

      var reads = 0;
      final settling = devices.settleForConnection(
        IpActivationAttempt(
          matches: (_) => true,
          deviceId: 'device',
          deviceEpoch: 0,
        ),
        usesCache: true,
        joinBackground: true,
        wait: const Duration(seconds: 5),
        unauthorized: (_) => false,
        refresh: () async {
          reads++;
          devices.listReceived(devices.settleableDoubt);
        },
      );
      await pumpEventQueue();
      expect(devices.awaitingAnswer, !changedAgain);
      expect(reads, changedAgain ? 1 : 0);
      reply.complete();
      await settling;
      await pumpEventQueue();
      expect(devices.confirmed, isTrue);
      expect(reads, changedAgain ? 1 : 0);
    });
  }

  test(
    'profile renewal cannot clear a later silent start on the same node',
    () {
      final devices = DeviceInventory();
      devices.noteSilentStart('device', 'node');
      expect(devices.configurationsDoubted('device', 'node'), isNull);
      devices.noteSilentStart('device', 'node');
      final first = devices.configurationsDoubted('device', 'node')!;
      devices.noteSilentStart('device', 'node');
      final latest = devices.configurationsDoubted('device', 'node')!;
      devices.profilesRenewed(first);
      expect(devices.configurationsDoubted('device', 'node'), same(latest));
      devices.profilesRenewed(latest);
      expect(devices.hadSilentStart, isFalse);
    },
  );

  test('a finished list read stays valid only until superseded', () {
    final list = PublishedList<int, Object>(0);
    final session = SessionOperation();
    final first = list.begin(session);
    expect(first.finish(), isTrue);
    expect(first.current, isTrue);
    final next = list.begin(session);
    expect(first.current, isFalse);
    expect(first.finish(), isFalse);
    expect(list.loading, isTrue);
    session.invalidate();
    expect(next.current, isFalse);
    list.invalidate();
    expect(list.loading, isFalse);
  });
}
