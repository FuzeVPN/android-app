import 'dart:async';

import 'core/models.dart';
import 'core/repositories.dart';
import 'native_vpn_bridge.dart' show NativeVpnException;

/// Coordinates native access requests for one app controller. A new admission
/// has its own identity even if it happens to reuse the same token. A token
/// rotation within a session keeps the existing identity.
final class SessionRenewals {
  SessionRenewals(this._store, {required this._preparedWait});

  final SessionRenewalStore? _store;
  final Duration _preparedWait;
  static const _renewalWaitLimit = Duration(seconds: 25);
  final _identities = Expando<SessionIdentity>('sessionIdentity');
  Future<void> _queue = Future<void>.value();
  _AccessRequest? _accessRequest;
  _UnauthorizedRenewal? _unauthorizedRenewal;
  Future<void>? _pendingLogout;
  // Weak keys: a billing retry outlives a token rotation, never the lineage.
  final _guestBillingRenewals = Expando<Set<Type>>('guestBillingRenewals');

  SessionIdentity? identityOf(AuthSession? session) =>
      session == null ? null : _identities[session] ??= SessionIdentity._();

  void markAdopted(AuthSession? session) {
    identityOf(session)?._adopted = true;
  }

  /// Called after the owner checked that this answer still belongs to it.
  void carryIdentity(SessionIdentity identity, AuthSession renewed) {
    _identities[renewed] = identity;
  }

  /// At startup the caller checks admission again before adopting the answer.
  Future<(AccessFreshness, SessionRenewal?)> restore(
    SessionIdentity identity, {
    required bool Function() wanted,
  }) => _askRenewal(identity, upgrade: false, wanted: wanted);

  /// Serialize native requests so their answers are adopted in order. An
  /// [upgrade] converts the session. A [refusedAccess] forces renewal unless
  /// native code already holds a different access. A request no longer
  /// [wanted] is skipped before touching storage.
  ///
  /// Only an explicit refusal or an expired refresh grant ends a session.
  /// A timeout keeps it, as do temporary network or storage failures.
  Future<(AccessFreshness, SessionRenewal?)> _askRenewal(
    SessionIdentity identity, {
    required bool upgrade,
    required bool Function() wanted,
    String? userId,
    String? refusedAccess,
  }) {
    final SessionRenewalStore? store = _store;
    if (store == null || (upgrade && userId == null)) {
      return Future.value((AccessFreshness.unsupported, null));
    }
    final result = _queue.then<(AccessFreshness, SessionRenewal?)>((_) async {
      if (!wanted()) return (AccessFreshness.unsupported, null);

      // Only a definitive answer settles a conversion. A malformed request
      // or a bridge without this method cannot be helped by another attempt.
      (AccessFreshness, SessionRenewal?) finish(
        AccessFreshness outcome, [
        SessionRenewal? renewal,
      ]) {
        if (upgrade && !outcome.isTemporary) identity._upgradeSettled = true;
        return (outcome, renewal);
      }

      try {
        final request = upgrade
            ? store.upgradeSession(userId: userId!)
            : store.ensureFreshSession(
                userId: userId,
                force: refusedAccess != null,
                refusedAccessToken: refusedAccess,
              );
        final renewal = await request.timeout(_renewalWaitLimit);
        identity._renewal = renewal.renewable
            ? AccessRenewal.renewable
            : AccessRenewal.classic;
        return finish(AccessFreshness.fresh, renewal);
      } on SessionRenewalFailure catch (failure) {
        return finish(switch (failure.error) {
          SessionRenewalError.unauthorized ||
          SessionRenewalError.refreshExpired => AccessFreshness.refused,
          SessionRenewalError.invalid when upgrade =>
            AccessFreshness.unsupported,
          // A retry delay means the service answered.
          SessionRenewalError.unavailable
              when failure.retryAfterSeconds == null =>
            AccessFreshness.unreachable,
          SessionRenewalError.unavailable ||
          SessionRenewalError.invalid => AccessFreshness.unavailable,
        });
      } on NativeVpnException catch (error) {
        if (identity.renewal != AccessRenewal.renewable &&
            (error.code == 'native_bridge_unavailable' ||
                error.code == 'invalid_arguments')) {
          return finish(AccessFreshness.unsupported);
        }
        return finish(AccessFreshness.ofNativeFailure(error.code));
      } on TimeoutException {
        return finish(AccessFreshness.unreachable);
      } catch (_) {
        return finish(AccessFreshness.unavailable);
      }
    });
    _queue = result.then<void>((_) {}, onError: (Object _, StackTrace _) {});
    return result;
  }

  /// A plain refresh joins the most recent request for the same identity,
  /// including one that converts or rotates the token. This bounds the wait
  /// on a silent network. An explicit conversion or rotation must still run.
  Future<AccessFreshness> refresh(
    SessionIdentity identity, {
    bool upgrade = false,
    required String? userId,
    required bool Function() current,
    required void Function(SessionIdentity, SessionRenewal) adopt,
    String? refusedAccess,
  }) {
    final _AccessRequest? underWay = _accessRequest;
    if (underWay != null &&
        !upgrade &&
        refusedAccess == null &&
        identical(underWay.identity, identity)) {
      return underWay.outcome;
    }

    Future<AccessFreshness> requestAccess() async {
      final (outcome, renewal) = await _askRenewal(
        identity,
        upgrade: upgrade,
        refusedAccess: refusedAccess,
        userId: userId,
        wanted: current,
      );
      // A session that ended meanwhile decides nothing from this answer.
      if (!current()) return AccessFreshness.unsupported;
      if (renewal != null) adopt(identity, renewal);
      return outcome;
    }

    final request = _AccessRequest(identity, requestAccess(), _preparedWait);
    _accessRequest = request;
    return request.outcome.whenComplete(() {
      if (identical(_accessRequest, request)) _accessRequest = null;
    });
  }

  /// The deadline starts with the access request, even if Connect comes later.
  Future<bool>? get answerBeforeStart => _accessRequest?.answered;

  /// A 401 can trigger a conversion followed by a forced rotation. Concurrent
  /// refusals of the same access join that entire sequence. A stale completion
  /// must leave any newer sequence in place.
  Future<AccessFreshness> afterUnauthorized(
    SessionIdentity identity,
    String refused,
    Future<AccessFreshness> Function() renew,
  ) {
    final shared = _unauthorizedRenewal;
    if (shared != null &&
        shared.refused == refused &&
        identical(shared.identity, identity)) {
      return shared.outcome;
    }
    final entry = _UnauthorizedRenewal(refused, identity, renew());
    _unauthorizedRenewal = entry;
    // All callers share the original future, including its error.
    entry.outcome.whenComplete(() {
      if (identical(_unauthorizedRenewal, entry)) _unauthorizedRenewal = null;
    }).ignore();
    return entry.outcome;
  }

  /// A guest renewal restarts billing. A second refusal of the restarted
  /// request must not launch yet another renewal. A request may still join
  /// a renewal already in progress.
  bool beginGuestBillingRenewal<T>(Object lineage, {required bool joining}) {
    final renewed = _guestBillingRenewals[lineage] ??= <Type>{};
    return renewed.add(T) || joining;
  }

  void finishGuestBillingRequest<T>(Object lineage) {
    _guestBillingRenewals[lineage]?.remove(T);
  }

  /// Session clearing waits for the native logout write even on failure.
  /// The caller separately owns the access-token fallback.
  Future<bool>? beginLogout({String? userId, String? accessToken}) {
    final logout = _store?.logoutSession(
      userId: userId,
      accessToken: accessToken,
    );
    if (logout == null) return null;
    _pendingLogout = logout.then<void>(
      (_) {},
      onError: (Object _, StackTrace _) {},
    );
    return logout;
  }

  Future<void>? waitForLogout() {
    final pending = _pendingLogout;
    return pending?.whenComplete(() {
      if (identical(_pendingLogout, pending)) _pendingLogout = null;
    });
  }
}

/// What native code last reported about renewing a session.
enum AccessRenewal { unknown, classic, renewable }

/// One account session across the renewals of its access token (contract
/// session-renewal): work started with a previous token continues with the
/// renewed one. Any other session has its own, even with an equal token: a
/// login, a session read back from storage, a guest admission or a guest
/// token renewal.
final class SessionIdentity {
  SessionIdentity._();
  AccessRenewal get renewal => _renewal;
  bool get adopted => _adopted;
  bool get upgradeSettled => _upgradeSettled;

  bool beginUpgrade() {
    if (_renewal == AccessRenewal.renewable || _upgradeSettled || _upgrading) {
      return false;
    }
    _upgrading = true;
    return true;
  }

  void finishUpgrade() => _upgrading = false;

  AccessRenewal _renewal = AccessRenewal.unknown;
  // The conversion was answered (or cannot be asked): this process does not
  // ask it again. A temporary failure leaves it owed.
  bool _upgradeSettled = false;
  bool _upgrading = false;
  // A session the server opened here became the one of this app.
  bool _adopted = false;
}

/// How a request to native code about the current access ended.
enum AccessFreshness {
  /// The access native code returned was adopted, renewed or not.
  fresh,

  /// A temporary failure: the local session is kept.
  unavailable,

  /// The same without any answer of the service: a prepared tunnel may start
  /// without it.
  unreachable,

  /// The same because the storage of this phone could not be read, or could
  /// not be written (a full phone): nothing was asked of the service.
  storageUnreadable('secure_storage_read_failed'),
  storageUnwritable('secure_storage_write_failed'),

  /// The session can no longer be renewed: it ends as an expiry.
  refused,

  /// Nothing renews it here (no native owner, a stale request, a defect):
  /// the historical behaviour applies.
  unsupported;

  const AccessFreshness([this.storageCode]);

  factory AccessFreshness.ofNativeFailure(String code) => switch (code) {
    'secure_storage_read_failed' ||
    'secure_storage_corrupt' => storageUnreadable,
    'secure_storage_write_failed' => storageUnwritable,
    _ => unavailable,
  };

  /// The native code that names the storage failure to the user.
  final String? storageCode;

  bool get isTemporary =>
      this == unavailable || this == unreachable || storageCode != null;
}

/// A request to native code about the access of [identity]'s session.
class _AccessRequest {
  _AccessRequest(this.identity, this.outcome, Duration preparedWait)
    : answered = outcome
          .then(
            (result) => result != AccessFreshness.unreachable,
            onError: (Object _, StackTrace _) => true,
          )
          .timeout(preparedWait, onTimeout: () => false);
  final SessionIdentity identity;
  final Future<AccessFreshness> outcome;

  /// False once it ended without an answer of the service, or stayed so for as
  /// long as a connection that does not need the API waits for it, whenever
  /// that connection was asked for.
  final Future<bool> answered;
}

/// The renewal asked after a 401 to [refused], in [identity]'s session.
class _UnauthorizedRenewal {
  _UnauthorizedRenewal(this.refused, this.identity, this.outcome);
  final String refused;
  final SessionIdentity identity;
  final Future<AccessFreshness> outcome;
}
