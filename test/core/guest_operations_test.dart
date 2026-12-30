import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/core/api_exception.dart';
import 'package:fuzevpn_android/core/guest_accounts.dart';
import 'package:fuzevpn_android/core/guest_operations.dart';
import 'package:fuzevpn_android/core/models.dart';
import 'package:fuzevpn_android/core/session_lifecycle.dart';

AuthSession _session() => AuthSession(
  accessToken: 'guest-test',
  expiresAt: DateTime.now().add(const Duration(days: 3)),
);

void main() {
  test('an old action cannot release its successor or a Google intent', () {
    final actions = GuestActions();
    final purchase = Object();
    expect(actions.begin(purchase), isTrue);
    actions.followGoogle(pending: true, guest: true);
    expect(actions.owner, same(purchase));
    expect(actions.googleOwner, isNull);
    expect(actions.allowAutoRestore, isFalse);
    actions.invalidate();
    actions.followGoogle(pending: true, guest: true);
    final intent = actions.googleOwner!;
    expect(actions.allowAutoRestore, isTrue);
    expect(actions.release(purchase), isFalse);
    expect(actions.begin(purchase), isFalse);
    expect(actions.owner, same(intent));
    actions.followGoogle(pending: false, guest: false);
    expect(actions.owner, isNull);
  });

  testWidgets('a purchase delay cannot shorten the renewal delay', (
    tester,
  ) async {
    var events = 0;
    final retry = GuestRetry(() => events++);
    retry.hold(300, renewal: true);
    final renewal = retry.retryAfter(recoveryDeferred: true);
    expect(renewal, isNotNull);
    await tester.pump(const Duration(seconds: 60));
    expect(events, 1);
    expect(retry.actionsHeld, isFalse);
    expect(retry.renewalHeld, isTrue);
    retry.hold(3, renewal: false);
    expect(retry.actionsHeld, isTrue);
    expect(retry.retryAfter(recoveryDeferred: true), renewal);
    expect(retry.retryAfter(recoveryDeferred: false), isNot(renewal));
    retry.clear();
    await tester.pump(const Duration(minutes: 5));
    expect(events, 1);
    expect(retry.actionsHeld || retry.renewalHeld, isFalse);
  });

  test('a superseded access read cannot change a later decision', () {
    final reads = GuestProfileReads();
    Object? request(bool access) =>
        reads.requestAccess(access, billingBusy: false, profileAwaited: false);
    final old = request(false)!;
    final current = request(true)!;
    reads.record(old, false);
    expect(request(true), isNull);
    reads.record(current, true);
    expect(request(true), isNull);
    reads.forgetAccess();
    expect(reads.isCurrent(current), isFalse);
    expect(request(true), isNotNull);
  });

  test('concurrent profile reads share the last of two passes', () async {
    final reads = GuestProfileReads();
    var count = 0;
    final first = Completer<bool>();
    Future<bool> refresh() => reads.refresh(
      () => ++count == 1 ? first.future : Future.value(true),
      canRepeat: () => true,
    );
    final pending = refresh();
    expect(refresh(), same(pending));
    expect(refresh(), same(pending));
    expect(count, 1);
    first.complete(false);
    expect(await pending, isTrue);
    expect(count, 2);
    expect(await refresh(), isTrue);
    expect(count, 3);
  });

  test('only the last holder releases a shared guest session', () async {
    final opened = GuestSessions();
    final answer = Completer<GuestSessionResult>();
    var requests = 0;
    Future<GuestSessionResult> open(Object holder) => opened.open(
      holder,
      'test-credential',
      request: (_) {
        requests++;
        return answer.future;
      },
      check: () {},
      refused: (_) => false,
      pause: () async {},
    );
    final first = Object();
    final second = Object();
    final one = open(first);
    final two = open(second);
    expect(requests, 1);
    final result = GuestSessionResult(session: _session(), userId: 'guest');
    answer.complete(result);
    expect(await one, same(result));
    expect(await two, same(result));
    expect(opened.leave(first, stored: false), isNull);
    expect(opened.leave(second, stored: false), same(result.session));
    expect(opened.leave(second, stored: false), isNull);
    opened.received(first, result.session);
    expect(opened.leave(first, stored: true), isNull);
  });

  test(
    'a joiner observes Retry-After without opening a second session',
    () async {
      final opened = GuestSessions();
      final answer = Completer<GuestSessionResult>();
      var requests = 0;
      Future<void> start() => expectLater(
        opened.open(
          Object(),
          'test-credential',
          request: (_) {
            requests++;
            return answer.future;
          },
          check: () {},
          refused: (_) => false,
          pause: () async => fail('server asked us to wait'),
        ),
        throwsA(isA<ApiException>()),
      );
      final one = start();
      final two = start();
      answer.completeError(
        const ApiException(
          statusCode: 503,
          errorCode: 'unavailable',
          retryAfterSeconds: 30,
        ),
      );
      await Future.wait([one, two]);
      expect(requests, 1);
    },
  );

  test(
    'an advance renewal can retry cancellation but waits after success',
    () async {
      final early = GuestAdvanceRenewal();
      final answer = Completer<void>();
      final session = _session();
      var requests = 0;
      void start() => early.runIfDue(
        session,
        issuedHere: false,
        available: () => true,
        renew: () async {
          if (++requests == 1) await answer.future;
        },
        temporary: (_) => false,
      );
      start();
      start();
      expect(requests, 1);
      answer.completeError(const SessionOperationCancelled());
      await pumpEventQueue();
      start();
      expect(requests, 2);
      await pumpEventQueue();
      start();
      expect(requests, 2);
    },
  );
}
