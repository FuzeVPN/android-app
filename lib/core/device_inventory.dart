import 'dart:async';

import 'api_exception.dart';
import 'ip_activation_attempt.dart';

/// The device list may be unknown, read successfully or stale after a failed
/// refresh. A change with no answer independently calls for a new read, even
/// if the last read succeeded.
final class DeviceInventory {
  bool _known = false;
  bool get known => _known;
  bool lastReadFailed = false;

  /// On restoration there is no previous list to keep. A failed refresh
  /// instead leaves the previous list in place.
  void restoreFailed() {
    _known = false;
    lastReadFailed = true;
  }

  DeviceDoubt? _doubt;
  bool get inDoubt => _doubt != null;
  bool get changePending => _doubt?._pending == true;
  bool get confirmed => known && !inDoubt;

  /// A list requested during a change cannot settle it. Capture this marker
  /// when sending the request, then return it to [listReceived].
  DeviceDoubt? get settleableDoubt => changePending ? null : _doubt;

  bool listReceived(DeviceDoubt? requestedFor) {
    _known = true;
    lastReadFailed = false;
    if (!identical(requestedFor, _doubt)) return false;
    _doubt = null;
    return true;
  }

  void changeApplied() {
    if (!changePending) _doubt = null;
  }

  /// A 404 signals an outdated list. No answer or a server error may mean
  /// the change was applied. Only a definitive refusal undoes this doubt.
  static bool refused(ApiFailure error) {
    final status = error.statusCode ?? 0;
    return status >= 400 && status < 500 && status != 404;
  }

  /// A creation, move or removal can outlive its caller. An older change
  /// may still be pending, and a newer one owns its own answer.
  Future<T> sendChange<T>(Future<T> Function() send) async {
    final previous = _doubt;
    final answer = Completer<void>();
    final sent = DeviceDoubt._(answer, changePending ? previous : null);
    _doubt = sent;
    try {
      return await send();
    } on ApiFailure catch (error) {
      if (identical(sent, _doubt) && refused(error)) _doubt = previous;
      rethrow;
    } finally {
      answer.complete();
    }
  }

  // A list read prompted only by a silent node is rate limited. A real device
  // change can require a foreground read sooner, even during a background one.
  static const _rereadPause = Duration(seconds: 30);
  Stopwatch? _sinceRead;
  ({DeviceDoubt doubt, Future<void> done})? _reading;
  bool get _recentlyReread =>
      _sinceRead != null && _sinceRead!.elapsed < _rereadPause;

  void suspectRemoval() {
    if (!_recentlyReread) _doubt ??= DeviceDoubt._();
  }

  void _startRead() => _sinceRead = Stopwatch()..start();

  void rereadInBackground(Future<void> Function() refresh) {
    final doubt = settleableDoubt;
    if (_reading != null || _recentlyReread || doubt == null) return;
    _startRead();
    final done = refresh().whenComplete(() => _reading = null);
    _reading = (doubt: doubt, done: done);
    unawaited(done);
  }

  IpActivationAttempt? _waiting;
  bool get awaitingAnswer => _waiting != null;

  /// A cancelled registration can still occupy a slot. The connection
  /// waiting for that device adopts its binding and the resulting epoch.
  void adoptCreatedDevice(String deviceId, int epoch) {
    _waiting?.deviceId = deviceId;
    _waiting?.deviceEpoch = epoch;
    registered();
  }

  Future<void> settleForConnection(
    IpActivationAttempt attempt, {
    required bool usesCache,
    required bool joinBackground,
    required Duration wait,
    required Future<void> Function() refresh,
    required bool Function(ApiFailure) unauthorized,
  }) async {
    final doubt = _doubt;
    if (doubt == null || attempt.apiSilent) return;
    final reread = usesCache && (doubt._answer != null || !_recentlyReread);
    if (!reread && !doubt._pending) return;
    Future<void> waitForChange() async {
      await doubt._answered;
      if (!reread || !identical(_waiting, attempt) || !inDoubt) return;
      // A lost change may already have prompted a background read. Join it
      // within the same timeout, including its Retry-After, instead of racing
      // two reads of that change. A different change needs its own answer.
      final reading = _reading;
      if (joinBackground &&
          reading != null &&
          identical(reading.doubt, _doubt)) {
        await reading.done;
        if (!identical(_waiting, attempt) || !inDoubt) return;
      }
      attempt.check();
      _startRead();
      await refresh();
    }

    _waiting = attempt;
    try {
      await waitForChange().timeout(wait);
    } on TimeoutException {
      // A read already sent can still settle the doubt after the deadline.
      attempt.apiSilent = true;
    } on ApiFailure catch (error) {
      if (unauthorized(error)) rethrow;
      attempt.apiSilent = ApiErrorMessages.networkFailure(error);
    } finally {
      if (identical(_waiting, attempt)) _waiting = null;
    }
    attempt.check();
  }

  // One silent start asks for the list. Two or more on the same device
  // and at the same location also ask for both configurations again.
  SilentStart? _silent;
  bool get hadSilentStart => _silent != null;

  void noteSilentStart(String device, String location) {
    final target = (device, location);
    _silent = SilentStart._(target, _silent?._target == target);
    suspectRemoval();
  }

  SilentStart? configurationsDoubted(String? device, String location) {
    final last = _silent;
    return last != null && last._repeated && last._target == (device, location)
        ? last
        : null;
  }

  void profilesRenewed(SilentStart renewal) {
    if (identical(_silent, renewal)) _silent = null;
  }

  void tunnelProven() => _silent = null;

  // A voluntary removal forbids automatic re-enrolment in this session.
  // A new registration, or a new account, releases that prohibition.
  Object? _removedIn;
  void removedByUser(Object lineage) => _removedIn = lineage;
  bool removedIn(Object lineage) => identical(_removedIn, lineage);
  void registered() => _removedIn = null;

  // Only the current binding is affected. Blocking can precede its notice.
  int? _blockedAt;
  int? _announcedAt;
  bool needsAccount(int epoch) => _blockedAt == epoch;
  bool removalTold(int epoch) => _announcedAt == epoch;
  void requireAccount(int epoch) => _blockedAt = epoch;

  void announceRemoval(int epoch, {required bool blocked}) {
    _announcedAt = epoch;
    if (blocked) requireAccount(epoch);
  }
}

/// Opaque marker for a list read. A pending change may be applied even after
/// the answer to a later change, so the connection waits for both.
final class DeviceDoubt {
  DeviceDoubt._([this._answer, this._earlier]);

  final Completer<void>? _answer;
  final DeviceDoubt? _earlier;

  bool get _pending =>
      _answer?.isCompleted == false || _earlier?._pending == true;

  Future<void> get _answered async {
    await _answer?.future;
    await _earlier?._answered;
  }
}

/// A renewal can clear only the sequence of silent starts it observed.
final class SilentStart {
  SilentStart._(this._target, this._repeated);
  final (String, String) _target;
  final bool _repeated;
}
