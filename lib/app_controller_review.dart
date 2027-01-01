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
  ReviewPromptState? _lastRequest;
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
    _updateReviewPrompt((current) => _save(current.withConnection()));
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
      if (!_canShow() || !current.isDue(now)) return;
      // Preparing the card can fail. Native code commits the reservation only
      // when it is ready to launch. Losing the reply still counts as a launch.
      final previous = _lastRequest;
      final reserved = current.requested(now);
      _lastRequest = reserved;
      if (!await _gateway.requestInAppReview(reservation: reserved.encode())) {
        _lastRequest = previous;
      }
    });
  }

  void _updateReviewPrompt(
    Future<void> Function(ReviewPromptState current) change,
  ) {
    _writes = _writes.then((_) async {
      try {
        final stored = ReviewPromptState.decode(
          await _gateway.readReviewPromptState(),
        );
        // A stale read must not undo a request when counting a connection.
        final last = _lastRequest;
        await change(
          last != null && stored.requests < last.requests ? last : stored,
        );
      } catch (_) {
        // Optional: a lasting storage or Play failure is never shown.
      }
    });
  }
}
