import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/core/models.dart';
import 'package:fuzevpn_android/core/repositories.dart';
import 'package:fuzevpn_android/session_renewals.dart';

AuthSession _session(String token) =>
    AuthSession(accessToken: token, expiresAt: DateTime.utc(2040));

final class _Store extends Fake implements SessionRenewalStore {
  final reads = <Completer<SessionRenewal>>[];
  final logouts = <Completer<bool>>[];

  @override
  Future<SessionRenewal> ensureFreshSession({
    String? userId,
    bool force = false,
    String? refusedAccessToken,
  }) {
    final read = Completer<SessionRenewal>();
    reads.add(read);
    return read.future;
  }

  @override
  Future<bool> logoutSession({String? userId, String? accessToken}) {
    final write = Completer<bool>();
    logouts.add(write);
    return write.future;
  }
}

void main() {
  late _Store store;
  late SessionRenewals renewals;
  setUp(() {
    store = _Store();
    renewals = SessionRenewals(store, preparedWait: const Duration(seconds: 5));
  });

  test('only an explicit rotation keeps the adopted identity', () {
    final first = _session('same');
    final identity = renewals.identityOf(first)!;
    final next = _session('next');
    renewals.markAdopted(first);
    renewals.carryIdentity(identity, next);
    expect(renewals.identityOf(next), same(identity));
    expect(renewals.identityOf(next)!.adopted, isTrue);
    expect(renewals.identityOf(_session('same'))!.adopted, isFalse);
  });

  testWidgets('a retired owner cannot send a queued read, adopt a late answer '
      'or release the next request', (tester) async {
    // The serial queue must start on this test's controlled clock.
    renewals = SessionRenewals(store, preparedWait: const Duration(seconds: 5));
    final old = renewals.identityOf(_session('old'))!;
    final active = renewals.identityOf(_session('active'))!;
    final operation = SessionOperation();
    final adopted = <SessionIdentity>[];
    Future<AccessFreshness> read(SessionIdentity owner) => renewals.refresh(
      owner,
      userId: 'account',
      current: () => identical(owner, active) || operation.isCurrent,
      adopt: (identity, _) => adopted.add(identity),
    );

    final running = read(old);
    await tester.pump();
    expect(store.reads, hasLength(1));
    final queued = renewals.restore(old, wanted: () => operation.isCurrent);
    operation.invalidate();
    final next = read(active);
    final answer = renewals.answerBeforeStart!;
    await tester.pump();
    expect(store.reads, hasLength(1));
    store.reads.first.complete(
      SessionRenewal(renewable: true, session: _session('old2')),
    );
    await tester.pump();
    expect(await running, AccessFreshness.unsupported);
    expect(await queued, (AccessFreshness.unsupported, null));
    expect(adopted, isEmpty);
    expect(store.reads, hasLength(2));
    expect(renewals.answerBeforeStart, same(answer));

    // The prepared connection gets its answer at the original deadline.
    await tester.pump(const Duration(seconds: 4));
    final joined = read(active);
    await tester.pump(const Duration(seconds: 1));
    expect(await answer, isFalse);
    expect(store.reads, hasLength(2));
    store.reads.last.complete(
      SessionRenewal(renewable: true, session: _session('active2')),
    );
    await tester.pump();
    expect(await next, AccessFreshness.fresh);
    expect(await joined, AccessFreshness.fresh);
    expect(adopted, [active]);
    expect(renewals.answerBeforeStart, isNull);
  });

  test('concurrent 401s share both identity and token, even across a late '
      'failure of the previous owner', () async {
    final first = renewals.identityOf(_session('same'))!;
    final second = renewals.identityOf(_session('same'))!;
    final old = Completer<AccessFreshness>();
    final fresh = Completer<AccessFreshness>();
    final failure = expectLater(
      renewals.afterUnauthorized(first, 'same', () => old.future),
      throwsStateError,
    );
    final replacement = renewals.afterUnauthorized(
      second,
      'same',
      () => fresh.future,
    );
    old.completeError(StateError('retired'));
    await failure;
    final joined = renewals.afterUnauthorized(
      second,
      'same',
      () => fail('duplicate rotation'),
    );
    expect(joined, same(replacement));
    final other = renewals.afterUnauthorized(
      second,
      'different',
      () async => AccessFreshness.refused,
    );
    fresh.complete(AccessFreshness.fresh);
    expect(await replacement, AccessFreshness.fresh);
    expect(await joined, AccessFreshness.fresh);
    expect(await other, AccessFreshness.refused);
  });

  test('a guest billing result from an old lineage cannot release a newer '
      'renewal of the same kind', () {
    final old = SessionOperation();
    final next = SessionOperation();
    bool begin(SessionOperation operation) => renewals
        .beginGuestBillingRenewal<String>(operation.lineage, joining: false);
    expect(begin(old), isTrue);
    expect(begin(next), isTrue);
    renewals.finishGuestBillingRequest<String>(old.lineage);
    expect(begin(SessionOperation(lineage: next.lineage)), isFalse);
    expect(
      renewals.beginGuestBillingRenewal<int>(next.lineage, joining: false),
      isTrue,
    );
    expect(
      renewals.beginGuestBillingRenewal<String>(next.lineage, joining: true),
      isTrue,
    );
    renewals.finishGuestBillingRequest<String>(next.lineage);
    expect(begin(next), isTrue);
  });

  test('an old logout write cannot release a newer one and a failed write '
      'does not block cleanup', () async {
    final first = renewals.beginLogout()!;
    final waiting = renewals.waitForLogout()!;
    final failure = expectLater(renewals.beginLogout()!, throwsStateError);
    store.logouts.first.complete(false);
    expect(await first, isFalse);
    await waiting;
    final newer = renewals.waitForLogout()!;
    store.logouts.last.completeError(StateError('not durable'));
    await failure;
    await newer;
    expect(renewals.waitForLogout(), isNull);
  });
}
