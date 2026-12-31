import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/core/session_lifecycle.dart';

void main() {
  test(
    'an operation already over leaves no failure without a listener',
    () async {
      final unheard = <Object>[];
      Object? thrown;
      await runZonedGuarded(() async {
        final session = SessionOperation()..invalidate();
        final scope = SessionOperation()..invalidate();
        try {
          // The outer wait refuses at once, before it listens to the inner one.
          await session.wait(scope.wait(Completer<void>().future));
        } catch (error) {
          thrown = error;
        }
        await pumpEventQueue();
      }, (error, _) => unheard.add(error));
      expect(thrown, isA<SessionOperationCancelled>());
      expect(unheard, isEmpty);
    },
  );

  test(
    'an operation whose owner changed refuses like a cancelled one',
    () async {
      final unheard = <Object>[];
      Object? thrown;
      await runZonedGuarded(() async {
        final pending = Completer<void>();
        final operation = _OwnedOperation(() => false);
        try {
          await operation.wait(pending.future);
        } catch (error) {
          thrown = error;
        }
        pending.completeError(StateError('late'));
        await pumpEventQueue();
      }, (error, _) => unheard.add(error));
      expect(thrown, isA<SessionOperationCancelled>());
      expect(unheard, isEmpty);
    },
  );

  test('a wait still reports the failure of what it waits for', () async {
    final failure = StateError('refused');
    await expectLater(
      SessionOperation().wait(Future<void>.error(failure)),
      throwsA(same(failure)),
    );
  });
}

class _OwnedOperation extends SessionOperation {
  _OwnedOperation(this.owned);
  final bool Function() owned;
  @override
  bool get isCurrent => super.isCurrent && owned();
}
