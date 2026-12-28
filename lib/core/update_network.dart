import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';

import 'api_client.dart';

/// Android 10 to 16 may leave a VPN app without any network once it is updated
/// with its tunnel up, until the device restarts. The app cannot undo it, only
/// say what helps (UpdateNotes.kt).
abstract final class UpdateNetwork {
  static const MethodChannel _channel = MethodChannel('com.fuzevpn/device');

  /// Nothing has answered the app since its last update, made with its tunnel
  /// up as far as native code can tell, on a network that Android finds good.
  static Future<bool> maybeCut() async {
    try {
      return await _channel.invokeMethod<Object?>('networkMaybeCut') == true;
    } on PlatformException {
      return false;
    } on MissingPluginException {
      return false;
    }
  }

  /// A server answered: the last update left the app its network.
  static Future<void> answered() async {
    try {
      await _channel.invokeMethod<Object?>('networkAnswered');
    } on PlatformException {
      // The advice may then be given once too often.
    } on MissingPluginException {
      // Tests and hosts without the native channel.
    }
  }
}

/// Reports the first answer of the API to [UpdateNetwork], whatever it says:
/// also one that a filter cut short once connected, or that nobody can read. A
/// network that Android keeps from the app lets nothing back at all.
class AnswerReportingTransport extends ApiHttpTransport {
  AnswerReportingTransport(this._inner, {Future<void> Function()? onAnswer})
    : _onAnswer = onAnswer ?? UpdateNetwork.answered;

  final ApiHttpTransport _inner;
  final Future<void> Function() _onAnswer;
  final _answered = ValueNotifier<bool>(false);

  /// Turns true with that first answer: the advice given until then is wrong.
  ValueListenable<bool> get answered => _answered;

  @override
  Future<ApiHttpResponse> send(ApiHttpRequest request) async {
    try {
      final ApiHttpResponse response = await _inner.send(request);
      _report();
      return response;
    } on ApiProtocolException {
      _report();
      rethrow;
    } on ApiNetworkException catch (error) {
      if (error.stage == 'tls' || error.stage == 'http') _report();
      rethrow;
    }
  }

  void _report() {
    if (_answered.value) return;
    unawaited(_onAnswer());
    _answered.value = true;
  }

  @override
  void renewConnections() => _inner.renewConnections();

  @override
  void close() => _inner.close();
}
