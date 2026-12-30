import 'dart:async';

import 'models.dart';
import 'repositories.dart';

/// Sampling follows tunnel transitions and changes in app visibility.
/// A stop reported outside the app starts the same network settling window
/// as a stop requested by the controller.
final class TunnelMonitor {
  TunnelMonitor(this._clock, this._refresh);

  final Duration Function() _clock;
  final Future<void> Function() _refresh;
  Duration? _lastStop;
  Duration? get lastStop => _lastStop;

  void noteStop() => _lastStop = _clock();

  bool recentlyStopped(Duration stopped) =>
      _clock() - stopped <= const Duration(seconds: 5);

  // Hidden is the only state with no visible interval. A pause into
  // inactive (notification shade, split screen) ends the previous resume
  // too, even though the app remains visible.
  Object? _visible = Object();
  bool get hidden => _visible == null;

  void pause({required bool hidden}) {
    _visible = hidden ? null : Object();
  }

  bool Function() resume() {
    final visit = _visible = Object();
    return () => identical(visit, _visible);
  }

  Timer? _timer;
  bool _reading = false;

  /// Keep sampling OpenVPN and recovering tunnels while hidden. The refresh
  /// detects failures there. Steady WireGuard sessions reconcile on resume.
  bool needsSample(VpnRuntimeState state) {
    if (!state.isConnected) return state.isWireGuardRecovery;
    return !hidden ||
        (state.protocol != VpnProtocol.wireGuard &&
            state.protocol != VpnProtocol.amneziaWg);
  }

  void sync(VpnRuntimeState state) {
    if (!needsSample(state)) {
      stopSampling();
      return;
    }
    _timer ??= Timer.periodic(const Duration(seconds: 1), (_) async {
      if (_reading) return;
      _reading = true;
      try {
        await _refresh();
      } catch (_) {
        // An unavailable sample says nothing about a proven tunnel.
      } finally {
        _reading = false;
      }
    });
  }

  void stopSampling() {
    _timer?.cancel();
    _timer = null;
    // A read already in flight still owns its slot across a timer restart.
  }
}
