/// Android refuses the encrypted storage at times, for a moment: the Keystore
/// is busy, or a commit fails. Nothing is lost then, and what was asked is
/// asked again after the pauses native code uses for its own work.
///
/// A refusal that outlasts them is told, and the next ones at once: what the
/// user does then costs no pause each time. That ends as soon as the storage
/// answers, or [outage] after its last refusal: nothing may have been asked
/// of it in between, and its next refusal says nothing of an old one.
class StorageRetry {
  /// [clock] never goes back, whatever happens to the time of the device.
  StorageRetry({
    Future<void> Function(Duration)? delay,
    Duration Function()? clock,
  }) : _delay = delay ?? Future<void>.delayed,
       _clock = clock ?? monotonic;

  static const List<Duration> pauses = <Duration>[
    Duration(milliseconds: 150),
    Duration(milliseconds: 350),
    Duration(seconds: 1),
  ];

  /// The same as in native code, for its own accesses.
  static const Duration outage = Duration(seconds: 10);

  static final Stopwatch _watch = Stopwatch()..start();
  static Duration monotonic() => _watch.elapsed;

  final Future<void> Function(Duration) _delay;
  final Duration Function() _clock;

  /// When the storage last refused something, after all the pauses.
  Duration? _outageAt;

  bool get _lasting => switch (_outageAt) {
    final Duration at => _clock() - at < outage,
    null => false,
  };

  /// [refused] recognizes a refusal of the storage: any other error stands.
  /// [check] throws once [action] is no longer wanted, during a pause too:
  /// what was cancelled is never stored afterwards.
  Future<T> run<T>(
    Future<T> Function() action, {
    required bool Function(Object error) refused,
    void Function()? check,
  }) async {
    for (var asked = 0; ; asked++) {
      try {
        final T value = await action();
        _outageAt = null;
        return value;
      } catch (error) {
        if (!refused(error)) rethrow;
        if (_lasting || asked == pauses.length) {
          _outageAt = _clock();
          rethrow;
        }
      }
      check?.call();
      await _delay(pauses[asked]);
      check?.call();
    }
  }
}
