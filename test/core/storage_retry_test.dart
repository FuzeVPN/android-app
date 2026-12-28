import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/core/storage_retry.dart';

void main() {
  late List<Duration> waited;
  late Duration now;
  late StorageRetry retry;

  setUp(() {
    waited = [];
    now = Duration.zero;
    retry = StorageRetry(
      delay: (pause) async => waited.add(pause),
      clock: () => now,
    );
  });

  /// An action the storage refuses [times] times.
  Future<int> Function() refusedFor(int times) {
    var asked = 0;
    return () async => ++asked <= times ? throw 'refused' : asked;
  }

  bool refused(Object error) => error == 'refused';

  test('what the storage refuses for a moment is asked again', () async {
    expect(await retry.run(refusedFor(3), refused: refused), 4);
    expect(waited, StorageRetry.pauses);
  });

  test('any other failure stands', () async {
    await expectLater(
      retry.run<void>(() async => throw 'corrupt', refused: refused),
      throwsA('corrupt'),
    );
    expect(waited, isEmpty);
  });

  test('a refusal that lasts is told, then told at once', () async {
    await expectLater(
      retry.run(refusedFor(9), refused: refused),
      throwsA('refused'),
    );
    expect(waited, StorageRetry.pauses);
    waited.clear();
    await expectLater(
      retry.run(refusedFor(1), refused: refused),
      throwsA('refused'),
    );
    expect(waited, isEmpty);

    // The storage answered: its next refusal is waited for again.
    expect(await retry.run(refusedFor(0), refused: refused), 1);
    expect(await retry.run(refusedFor(1), refused: refused), 2);
    expect(waited, StorageRetry.pauses.take(1));
  });

  test('an outage long over does not make a later refusal last', () async {
    Future<int> ask(int refusals) =>
        retry.run(refusedFor(refusals), refused: refused);
    await expectLater(ask(9), throwsA('refused'));
    // Refused again a little later, it still lasts from there.
    now += StorageRetry.outage - const Duration(seconds: 1);
    waited.clear();
    await expectLater(ask(1), throwsA('refused'));
    now += StorageRetry.outage - const Duration(seconds: 1);
    await expectLater(ask(1), throwsA('refused'));
    expect(waited, isEmpty);

    // Nothing was asked of the storage since: nothing said that it answered.
    now += StorageRetry.outage;
    expect(await ask(1), 2);
    expect(waited, StorageRetry.pauses.take(1));
  });

  test('what was cancelled during a pause is not asked again', () async {
    var asked = 0;
    var wanted = true;
    final cancelled = StorageRetry(delay: (_) async => wanted = false);
    await expectLater(
      cancelled.run<void>(
        () async {
          asked++;
          throw 'refused';
        },
        refused: refused,
        check: () {
          if (!wanted) throw 'cancelled';
        },
      ),
      throwsA('cancelled'),
    );
    expect(asked, 1);
  });
}
