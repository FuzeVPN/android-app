import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/core/connection_work.dart';
import 'package:fuzevpn_android/core/repositories.dart';

void main() {
  const idle = VpnRuntimeState(phase: VpnRuntimePhase.idle);
  const oldError = VpnRuntimeState(
    phase: VpnRuntimePhase.error,
    messageCode: 'handshake_timeout',
  );

  test('a migration follow never claims a tunnel start, even at handover', () {
    final work = ConnectionWork();
    final follow = work.begin(idle, followsMigration: true);
    expect(work.preparing(idle, changingLocation: false), isFalse);
    work.release();
    final next = work.begin(idle, followsMigration: false);
    expect(follow.followsMigration, isTrue);
    expect(next.followsMigration, isFalse);
    expect(work.preparing(idle, changingLocation: false), isTrue);
    expect(work.identityBusy, isTrue);
  });

  test('an error repeated after a different native step stays visible', () {
    final work = ConnectionWork();
    work.begin(oldError, followsMigration: false);
    work.observe(oldError);
    expect(work.preparing(oldError, changingLocation: false), isTrue);
    work.observe(const VpnRuntimeState(phase: VpnRuntimePhase.connecting));
    work.observe(oldError);
    expect(work.preparing(oldError, changingLocation: false), isFalse);
  });

  test('a read yields to a newer read, native event or cancelled start', () {
    final work = ConnectionWork();
    final beforeResume = work.beginResumeRead();
    final latest = work.beginResumeRead();
    expect(beforeResume(), isFalse);
    expect(latest(), isTrue);
    work.observe(idle);
    expect(latest(), isFalse);
    final beforeChange = work.beginResumeRead();
    work.begin(idle, followsMigration: false);
    expect(beforeChange(), isFalse);
    final beforeCancel = work.beginResumeRead();
    work.cancelNetworkAttempt();
    expect(beforeCancel(), isFalse);
  });

  test('waking a renewal does not release the command it joined', () async {
    final work = ConnectionWork();
    final owner = work.begin(idle, followsMigration: false);
    final first = work.waitForRelease();
    expect(work.waitForRelease(), same(first));
    work.wakeRenewal();
    await first;
    expect(work.owner, same(owner));
    expect(work.renewalWaiting, isFalse);
    final next = work.waitForRelease();
    expect(next, isNot(same(first)));
    work.release();
    await next;
    expect(work.owner, isNull);
    expect(work.connecting, isFalse);
  });

  test('only ending the session drops a waiting identity action', () {
    final work = ConnectionWork();
    final old = IdentityMutation(revokesDevice: true);
    expect(work.awaitIdentity(old), isTrue);
    work.retireIdentity();
    expect(work.revoking, isTrue);
    work.retireIdentity(endSession: true);
    expect(work.identityBusy, isFalse);
    final next = IdentityMutation();
    expect(work.awaitIdentity(next), isTrue);
    work.finishWaiting(old);
    expect(work.identityBusy, isTrue);
    expect(work.revoking, isFalse);
    work.finishWaiting(next);
    expect(work.identityBusy, isFalse);
  });

  test('an old identity mutation cannot release its replacement', () {
    final work = ConnectionWork();
    final waiting = IdentityMutation(revokesDevice: true);
    expect(work.awaitIdentity(waiting), isTrue);
    expect(work.awaitIdentity(IdentityMutation()), isFalse);
    expect(work.revoking, isTrue);
    expect(work.mutation, isNull);
    work.finishWaiting(waiting);
    final old = work.beginIdentity(revokesDevice: true);
    work.retireIdentity();
    final next = work.beginIdentity();
    expect(work.releaseIdentity(old), isFalse);
    expect(work.revoking, isFalse);
    expect(work.identityBusy, isTrue);
    expect(work.releaseIdentity(next), isTrue);
    expect(work.identityBusy, isFalse);
  });

  test(
    'two simultaneous stops finish independently and retire only on cancel',
    () {
      final work = ConnectionWork();
      final epoch = work.nextNetworkAttempt();
      work.beginStop(cancelPending: false);
      expect(work.networkEpoch, epoch);
      work.beginStop(cancelPending: true);
      expect(work.networkEpoch, isNot(epoch));
      work.endStop();
      expect(work.disconnecting, isTrue);
      work.endStop();
      expect(work.disconnecting, isFalse);
    },
  );
}
