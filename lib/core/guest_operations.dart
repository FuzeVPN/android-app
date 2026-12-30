import 'dart:async';

import 'api_exception.dart';
import 'guest_accounts.dart';
import 'models.dart';
import 'play_billing.dart';
import 'session_lifecycle.dart';

/// Explicit guest actions are exclusive. A Google intent is an action too,
/// but unlike checkout it must not suppress the automatic restore on sign-in.
final class GuestActions {
  Object? _owner;
  Object? get owner => _owner;
  Object? get googleOwner => _owner is _GoogleIntent ? _owner : null;
  bool get allowAutoRestore => _owner == null || googleOwner != null;

  bool begin(Object owner) {
    if (_owner != null) return false;
    _owner = owner;
    return true;
  }

  /// A completion from an old session cannot release a newer action.
  bool release(Object owner) {
    if (!identical(owner, _owner)) return false;
    _owner = null;
    return true;
  }

  void followGoogle({required bool pending, required bool guest}) {
    if (pending && guest && _owner == null) {
      _owner = _GoogleIntent();
    } else if (!pending && googleOwner != null) {
      _owner = null;
    }
  }

  void invalidate() => _owner = null;
}

final class _GoogleIntent {}

/// A failed renewal holds automatic recovery for the full Retry-After.
/// The delay for purchases and claims is independent and at most one minute.
final class GuestRetry {
  GuestRetry(this._changed);

  final void Function() _changed;
  _Delay? _action;
  _Delay? _renewal;

  bool get actionsHeld => _action != null;
  bool get renewalHeld => _renewal?.deadline.isAfter(DateTime.now()) ?? false;

  DateTime? retryAfter({required bool recoveryDeferred}) =>
      recoveryDeferred && renewalHeld ? _renewal!.deadline : _action?.deadline;

  void hold(int seconds, {required bool renewal}) {
    _action?.timer.cancel();
    _action = _delay(seconds.clamp(1, 60), () => _action = null);
    if (!renewal) return;
    clearRenewal();
    if (seconds > 60) {
      _renewal = _delay(
        seconds.clamp(1, ApiRetryAfter.maximumSeconds),
        () => _renewal = null,
      );
    }
  }

  _Delay _delay(int seconds, void Function() release) {
    final delay = Duration(seconds: seconds);
    return (
      deadline: DateTime.now().add(delay),
      timer: Timer(delay, () {
        release();
        _changed();
      }),
    );
  }

  void clearRenewal() {
    _renewal?.timer.cancel();
    _renewal = null;
  }

  void clear() {
    _action?.timer.cancel();
    _action = null;
    clearRenewal();
  }
}

typedef _Delay = ({DateTime deadline, Timer timer});

/// One session request per credential. The last holder returns the session
/// for cleanup unless a write may have persisted it. No credential escapes.
final class GuestSessions {
  final Map<Object, _OpenedGuestSession> _held = {};

  Future<GuestSessionResult> open(
    Object holder,
    String credential, {
    required Future<GuestSessionResult> Function(void Function() check) request,
    required void Function() check,
    required bool Function(ApiFailure error) refused,
    required Future<void> Function() pause,
  }) async {
    for (;;) {
      // A lazy view also sees holders that join or leave before a retry.
      final holders = _held.values.where((e) => e.credential == credential);
      void checkIfAlone() {
        if (holders.length < 2) check();
      }

      final shared = holders.firstOrNull;
      final opened =
          shared ?? _OpenedGuestSession(credential, request(checkIfAlone));
      _held[holder] = opened;
      try {
        final result = await opened.answer!;
        opened.session = result.session;
        return result;
      } catch (error) {
        _held.remove(holder);
        // Only a joiner retries a transient refusal of its predecessor.
        if (shared == null ||
            error is! ApiFailure ||
            error.retryAfterSeconds != null ||
            refused(error)) {
          rethrow;
        }
        check();
        await pause();
        check();
      }
    }
  }

  /// Purchases and restorations receive an unshared session.
  void received(Object holder, AuthSession session) {
    _held[holder] = _OpenedGuestSession.received(session);
  }

  AuthSession? leave(Object holder, {required bool stored}) {
    final opened = _held.remove(holder);
    if (opened == null || stored || _held.containsValue(opened)) return null;
    return opened.session;
  }
}

final class _OpenedGuestSession {
  _OpenedGuestSession(
    String this.credential,
    Future<GuestSessionResult> this.answer,
  );
  _OpenedGuestSession.received(AuthSession this.session)
    : credential = null,
      answer = null;
  final String? credential;
  final Future<GuestSessionResult>? answer;
  AuthSession? session;
}

/// Replaced at each session end. Reads and early renewal of the old account
/// can still finish, but never block the next one. Home admission is a UI
/// marker only. It never grants access to the VPN.
final class GuestAccount {
  final profiles = GuestProfileReads();
  final ahead = GuestAdvanceRenewal();
  String? _admitted;
  String? _unread;

  bool hasHome(String? userId) => userId != null && _admitted == userId;
  String? get unreadHome => _unread;

  void rememberHome(String userId) => _admitted = userId;
  void finishHomeRead({String? retryFor}) => _unread = retryFor;

  /// Older installs have no marker. An existing VPN identity or a past
  /// Play subscription also confirms that this guest reached home before.
  bool activateHome(
    UserProfile profile,
    BillingSubscription? subscription, {
    required bool hasDevice,
  }) {
    if (!profile.isGuest || hasHome(profile.userId)) return false;
    final verified = profile.canUseVpn && subscription?.hasAccess == true;
    final previous =
        subscription?.provider == 'google_play' &&
        subscription?.expiresAt != null &&
        const {
          'expired',
          'canceled',
          'past_due',
          'withdrawn',
        }.contains(subscription?.status);
    if (!verified && !hasDevice && !previous) return false;
    rememberHome(profile.userId);
    return true;
  }
}

/// Changes during a read require another pass. All callers share the final
/// answer, including billing when a previous profile read failed.
final class GuestProfileReads {
  bool _queued = false;
  Future<bool>? _active;
  _AccessRead? _access;

  Future<bool> refresh(
    Future<bool> Function() read, {
    required bool Function() canRepeat,
  }) {
    final existing = _active;
    if (existing != null) {
      _queued = true;
      return existing;
    }
    final done = Completer<bool>();
    _active = done.future;
    unawaited(() async {
      try {
        bool refreshed;
        do {
          _queued = false;
          refreshed = await read();
        } while (_queued && canRepeat());
        final access = _access;
        if (refreshed && access?.succeeded == false) access!.succeeded = true;
        done.complete(refreshed);
      } catch (_) {
        done.complete(false);
      } finally {
        _active = null;
        _queued = false;
      }
    }());
    return done.future;
  }

  /// Repeat the same access only when billing is idle and the read failed
  /// or its profile still does not reflect that access.
  Object? requestAccess(
    bool? access, {
    required bool billingBusy,
    required bool profileAwaited,
  }) {
    final last = _access;
    if (last != null && last.access == access) {
      if (billingBusy || last.succeeded == null) return null;
      if (last.succeeded == true && !profileAwaited) return null;
    }
    return _access = _AccessRead(access);
  }

  bool isCurrent(Object read) => identical(read, _access);

  void record(Object read, bool? succeeded) {
    if (isCurrent(read)) _access!.succeeded = succeeded;
  }

  void forgetAccess() => _access = null;
}

final class _AccessRead {
  _AccessRead(this.access);
  final bool? access;
  bool? succeeded;
}

/// Background renewal keeps the old token valid. Only the storage stage
/// blocks guest actions, and a cancellation imposes no retry delay.
final class GuestAdvanceRenewal {
  static const _lead = Duration(days: 10);
  static const _day = Duration(days: 1);

  _AdvancePhase _phase = _AdvancePhase.idle;
  DateTime? _after;
  bool get storing => _phase == _AdvancePhase.storing;

  void runIfDue(
    AuthSession session, {
    required bool issuedHere,
    required bool Function() available,
    required Future<void> Function() renew,
    required bool Function(Object error) temporary,
  }) {
    final now = DateTime.now();
    // Only clock skew or days spent in this process could make a freshly
    // issued session appear close to expiry.
    if (issuedHere) _after ??= now.add(_day);
    if (_phase != _AdvancePhase.idle ||
        !session.expiresAt.isAfter(now) ||
        session.expiresAt.isAfter(now.add(_lead)) ||
        (_after?.isAfter(now) ?? false) ||
        !available()) {
      return;
    }
    _phase = _AdvancePhase.requesting;
    unawaited(() async {
      var delay = _day;
      try {
        await renew();
      } on SessionOperationCancelled {
        // Another action owns the session now. Retry on the next resume.
        return;
      } catch (error) {
        if (temporary(error)) {
          final seconds = error is ApiFailure ? error.retryAfterSeconds : null;
          delay = Duration(
            seconds: (seconds ?? 0).clamp(600, ApiRetryAfter.maximumSeconds),
          );
        }
      } finally {
        _phase = _AdvancePhase.idle;
      }
      _after = DateTime.now().add(delay);
    }());
  }

  void beginStorage() => _phase = _AdvancePhase.storing;

  bool finishStorage() {
    if (!storing) return false;
    // Storage has released other guest actions, but the operation itself
    // must finish before another advance renewal can begin.
    _phase = _AdvancePhase.requesting;
    return true;
  }
}

enum _AdvancePhase { idle, requesting, storing }
