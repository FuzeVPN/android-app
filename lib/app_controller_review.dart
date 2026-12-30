part of 'app_controller.dart';

/// Storage and Play are optional. A platform without either never prompts.
extension _ReviewPrompt on VpnAppController {
  InAppReviewGateway? get _reviewGateway =>
      _tunnel is InAppReviewGateway ? _tunnel as InAppReviewGateway : null;

  _PlayReviews? _createReviewPrompt() {
    final gateway = _reviewGateway;
    if (gateway == null) return null;
    return _PlayReviews(
      gateway,
      canShow: () => !_disposed && !_monitor.hidden,
      save: (state) => _stored(
        () => gateway.writeReviewPromptState(state.encode()),
        check: () {
          if (_disposed) throw const SessionOperationCancelled();
        },
      ),
    );
  }
}

/// Connection counts and Play requests share one read-change-write queue.
/// A stop sent to Android settings is counted only on return to the app.
final class _PlayReviews {
  _PlayReviews(this._gateway, {required this._canShow, required this._save});

  final InAppReviewGateway _gateway;
  final bool Function() _canShow;
  final Future<void> Function(ReviewPromptState) _save;
  Future<void> _writes = Future<void>.value();
  Object? _settingsStop;

  /// The recovery or restore of a connection already counted does not
  /// count again.
  void _noteTunnelForReview(VpnRuntimeState previous, VpnRuntimeState state) {
    if (!state.isConnected ||
        previous.isConnected ||
        previous.isWireGuardRecovery ||
        previous.messageCode == 'openvpn_reconnecting' ||
        previous.messageCode == 'system_vpn_restoring') {
      return;
    }
    _updateReviewPrompt((current) async => current.withConnection());
  }

  /// A failed launch can withdraw only its own pending visit.
  void Function() expectSettingsStop(bool wasConnected) {
    final visit = _settingsStop = wasConnected ? Object() : null;
    return () {
      if (identical(_settingsStop, visit)) _settingsStop = null;
    };
  }

  void _afterReturnFromVpnSettings(VpnRuntimeState state) {
    if (_settingsStop == null) return;
    _settingsStop = null;
    _afterUserStop(state);
  }

  /// Only a user stop that left the tunnel idle without an error qualifies.
  void _afterUserStop(VpnRuntimeState state) {
    if (state.phase != VpnRuntimePhase.idle || state.messageCode != null) {
      return;
    }
    _updateReviewPrompt((current) async {
      final now = DateTime.now();
      if (!_canShow() || !current.isDue(now)) return null;
      return await _gateway.requestInAppReview()
          ? current.requested(now)
          : null;
    });
  }

  void _updateReviewPrompt(
    Future<ReviewPromptState?> Function(ReviewPromptState current) change,
  ) {
    _writes = _writes.then((_) async {
      try {
        final current = ReviewPromptState.decode(
          await _gateway.readReviewPromptState(),
        );
        final next = await change(current);
        if (next != null) await _save(next);
      } catch (_) {
        // Optional: a lasting storage or Play failure is never shown.
      }
    });
  }
}
