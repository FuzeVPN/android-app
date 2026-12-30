part of 'app_controller.dart';

extension _AccountSettings on VpnAppController {
  /// [request] for the ad blocker or SmartDNS with the session's access, renewed first
  /// when it expires soon. A refused access ends the session as for any
  /// account request, except a guest's: its token is renewed and the request
  /// sent once more, also when another request renewed it first. An ended or
  /// replaced session answers nothing.
  Future<_AccountSettingAnswer<T>> _accountSettingRequest<T extends Object>(
    SessionOperation operation,
    Future<T> Function(String token) request, {
    bool afterGuestRenewal = false,
  }) async {
    try {
      if (_accessDueForRenewal && !await _renewAccessForOperation()) {
        return const _AccountSettingAnswer.failed(null);
      }
      operation.check();
      // Saved again, a choice is the same choice.
      final T value = await _resendPassingRefusal(
        () => _authorized(request, check: operation.check),
        check: operation.check,
        harmless: true,
      );
      // A guest token renewed meanwhile keeps the account: the answer holds.
      if (_settingRenewal(operation) == null) operation.check();
      return _AccountSettingAnswer.value(value);
    } on ApiFailure catch (error) {
      var renewed = false;
      try {
        renewed = await _handleSessionFailure(
          error,
          operation,
          allowGuestRenewal: !afterGuestRenewal,
        );
      } on SessionOperationCancelled {
        // The session ended or was replaced meanwhile, or another request
        // renewed the guest token this one was refused with.
        renewed = _isUnauthorized(error);
      }
      if (renewed && !afterGuestRenewal) {
        final SessionOperation? next = await _renewedSettingOperation(
          operation,
        );
        if (next != null) {
          return _accountSettingRequest(next, request, afterGuestRenewal: true);
        }
      }
      return _AccountSettingAnswer.failed(error);
    } on SessionOperationCancelled {
      // Another request renewed the guest token before this one was sent.
      final SessionOperation? next = afterGuestRenewal
          ? null
          : await _renewedSettingOperation(operation);
      if (next != null) {
        return _accountSettingRequest(next, request, afterGuestRenewal: true);
      }
      return const _AccountSettingAnswer.failed(null);
    }
  }

  /// [_settingRenewal] once the renewal under way, if any, has ended: it
  /// retires the old operation before it stores and adopts the new token.
  Future<SessionOperation?> _renewedSettingOperation(
    SessionOperation operation,
  ) async {
    if (operation.isCurrent) return null;
    final _GuestRenewal? renewal = _guestRenewal;
    if (renewal != null) await renewal.task;
    return _settingRenewal(operation);
  }

  /// The operation a guest token renewal put in place of [operation], whose
  /// account session goes on; null while [operation] is current, or once its
  /// session ended or was replaced.
  SessionOperation? _settingRenewal(SessionOperation operation) {
    final SessionOperation current = _sessionOperation;
    return !identical(current, operation) &&
            current.isCurrent &&
            identical(current.lineage, operation.lineage)
        ? current
        : null;
  }
}

/// One request's outcome: the server's answer, or the failure without one
/// (null when no answer can be read from it: a session ended or replaced, an
/// access that could not be renewed).
class _AccountSettingAnswer<T extends Object> {
  const _AccountSettingAnswer.value(T this.value) : failure = null;

  const _AccountSettingAnswer.failed(this.failure) : value = null;

  final T? value;
  final ApiFailure? failure;

  bool get absent => failure is ApiException && failure?.statusCode == 404;

  /// No answer, one this app refused, a success outside the contract or a
  /// server error: a write may have been applied all the same.
  bool get unconfirmed => switch (failure) {
    ApiNetworkException() || ApiProtocolException() => true,
    ApiFailure(:final int statusCode) => statusCode < 300 || statusCode >= 500,
    _ => false,
  };
}
