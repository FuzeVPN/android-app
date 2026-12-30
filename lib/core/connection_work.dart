import 'dart:async';

import 'repositories.dart';

/// Stable across release. A guest renewal can decide whether to restart a
/// connection or resume a migration after handing over the old session.
final class ConnectionOwner {
  ConnectionOwner._(this.followsMigration);
  final bool followsMigration;
}

/// A device mutation can be waiting for renewed access, or already using it.
/// Only the latter owns the identity and can delay another session's work.
final class IdentityMutation {
  IdentityMutation({this.revokesDevice = false});
  final bool revokesDevice;
}

/// Coordinates ownership of the device identity, including tunnel starts.
/// No storage, network calls or notifications occur inside a transition.
final class ConnectionWork {
  ConnectionOwner? _owner;
  IdentityMutation? _mutation;
  IdentityMutation? _awaiting;
  Completer<void>? _release;
  int _networkEpoch = 0;
  int _stops = 0;
  bool _announced = false;

  ConnectionOwner? get owner => _owner;
  IdentityMutation? get mutation => _mutation;
  bool get identityBusy =>
      _mutation != null || _awaiting != null || _owner != null;
  bool get revoking => (_mutation ?? _awaiting)?.revokesDevice ?? false;
  bool get disconnecting => _stops != 0;
  int get networkEpoch => _networkEpoch;

  // Also writable through the controller's existing presentation API. Setting
  // the flag alone can never grant ownership or authorize an operation.
  bool connecting = false;

  ConnectionOwner begin(
    VpnRuntimeState base, {
    required bool followsMigration,
  }) {
    final owner = ConnectionOwner._(followsMigration);
    _owner = owner;
    connecting = true;
    _base = base;
    return owner;
  }

  /// A renewal may need to resume while its connection is still in flight.
  /// Wake only the current waiters. A new wait gets a new barrier.
  Future<void> waitForRelease() => (_release ??= Completer<void>()).future;
  bool get renewalWaiting => _release != null;
  void wakeRenewal() {
    _release?.complete();
    _release = null;
  }

  void release() {
    _owner = null;
    connecting = false;
    wakeRenewal();
  }

  /// The tile stays on hold across the stop and start of a location change,
  /// including the gap in which there may not be a connection owner.
  bool updateAnnouncement(bool pending) {
    if (_announced == pending) return false;
    _announced = pending;
    return true;
  }

  int nextNetworkAttempt() => ++_networkEpoch;
  void cancelNetworkAttempt() => _networkEpoch++;

  void beginStop({required bool cancelPending}) {
    _stops++;
    if (cancelPending) cancelNetworkAttempt();
  }

  void endStop() {
    assert(_stops > 0);
    _stops--;
  }

  bool awaitIdentity(IdentityMutation work) {
    if (_awaiting != null) return false;
    _awaiting = work;
    return true;
  }

  void finishWaiting(IdentityMutation work) {
    if (identical(_awaiting, work)) _awaiting = null;
  }

  IdentityMutation beginIdentity({bool revokesDevice = false}) =>
      _mutation = IdentityMutation(revokesDevice: revokesDevice);

  bool releaseIdentity(IdentityMutation owner) {
    if (!identical(_mutation, owner)) return false;
    _mutation = null;
    return true;
  }

  void retireIdentity({bool endSession = false}) {
    _mutation = null;
    // A guest rotation keeps the waiting action in its lineage. Sign-out
    // releases it even when the previous renewal never completes.
    if (endSession) _awaiting = null;
  }

  // An event supersedes any sample still being read. A foreground read also
  // yields to newer reads and to connection work that started in the meantime.
  int _events = 0;
  int _reads = 0;
  // Once native code moves on, even a repeat of the old error is new.
  VpnRuntimeState? _base;

  int get revision => _events;

  void observe(VpnRuntimeState state) {
    _events++;
    final base = _base;
    if (base != null && !_sameRuntimeStep(base, state)) _base = null;
  }

  bool Function() beginResumeRead() {
    final revision = _events;
    final owner = _owner;
    final epoch = _networkEpoch;
    final read = ++_reads;
    return () =>
        read == _reads &&
        revision == _events &&
        identical(owner, _owner) &&
        epoch == _networkEpoch;
  }

  /// A preparation may mask an old error, never a new native failure.
  bool preparing(VpnRuntimeState state, {required bool changingLocation}) {
    final starting = _owner?.followsMigration == false;
    if (!changingLocation && !starting) return false;
    final base = _base;
    return state.phase == VpnRuntimePhase.idle ||
        (state.phase == VpnRuntimePhase.error &&
            connecting &&
            base != null &&
            _sameRuntimeStep(state, base));
  }

  // Native errors may carry a protocol omitted from the controller's copy.
  static bool _sameRuntimeStep(VpnRuntimeState a, VpnRuntimeState b) =>
      a.phase == b.phase &&
      a.messageCode == b.messageCode &&
      (a.protocol == null || b.protocol == null || a.protocol == b.protocol);
}
