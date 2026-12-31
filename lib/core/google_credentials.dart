import 'package:flutter/services.dart';

import 'storage_retry.dart';

abstract interface class GoogleCredentialGateway {
  Future<GoogleCredentialCapabilities> getCapabilities();
  Future<GoogleCredentialResult> signIn({
    required String requestId,
    required String serverClientId,
    required String nonce,
  });
  Future<void> cancelSignIn({required String requestId});
  Future<void> clearCredentialState();
}

/// Private API continuations survive a lost response, unlike Google ID tokens.
/// Android checks their schema on each write and read (GooglePendingAuthPolicy).
abstract interface class GooglePendingAuthStore {
  Future<String?> readPendingAuthentication();
  Future<void> writePendingAuthentication(String payload);
  Future<void> clearPendingAuthentication();
}

class GoogleCredentialCapabilities {
  const GoogleCredentialCapabilities({required this.supported, this.reason});
  final bool supported;
  final String? reason;
}

class GoogleCredentialResult {
  const GoogleCredentialResult({
    required this.requestId,
    required this.idToken,
  });
  final String requestId;
  final String idToken;
  @override
  String toString() => 'GoogleCredentialResult(redacted: true)';
}

class GoogleCredentialException implements Exception {
  GoogleCredentialException(String code) : code = _safeError(code);
  final String code;
  @override
  String toString() => 'GoogleCredentialException($code)';
}

const _errorCodes = <String>{
  'cancelled',
  'busy',
  'unavailable',
  'interrupted',
  'no_credential',
  'invalid_request',
  'invalid_response',
  'provider_error',
  'invalid_pending_authentication',
  'secure_storage_failed',
  'secure_storage_corrupt',
};
String _safeError(Object? value) =>
    value is String && _errorCodes.contains(value) ? value : 'provider_error';
final _requestIdentifier = RegExp(r'^[A-Za-z0-9._-]{1,128}$');
final _clientIdentifier = RegExp(
  r'^[0-9]+-[A-Za-z0-9_-]+\.apps\.googleusercontent\.com$',
);
bool _printable(String value) =>
    value.codeUnits.every((unit) => unit >= 33 && unit <= 126);
bool _validRequestIdentifier(String value) =>
    value.length <= 128 &&
    _printable(value) &&
    _requestIdentifier.hasMatch(value);

/// Typed method channel. Provider messages/details and credential bundles are
/// deliberately excluded from every error and representation exposed to UI.
class NativeGoogleCredentialGateway
    implements GoogleCredentialGateway, GooglePendingAuthStore {
  NativeGoogleCredentialGateway({MethodChannel? channel})
    : _channel = channel ?? const MethodChannel('com.fuzevpn/google_auth');
  final MethodChannel _channel;
  final StorageRetry _storage = StorageRetry();

  /// The one sign-in in flight. A cancelled or finished request is no longer
  /// this object, even if a later request reuses its identifier.
  _ActiveSignIn? _active;

  @override
  Future<GoogleCredentialCapabilities> getCapabilities() async {
    final raw = await _invoke('getCapabilities');
    if (raw is! Map ||
        raw.keys.toSet().difference({'supported', 'reason'}).isNotEmpty ||
        raw['supported'] is! bool) {
      throw GoogleCredentialException('invalid_response');
    }
    final supported = raw['supported'] as bool;
    final reason = raw['reason'];
    if (supported && reason != null || !supported && reason != 'unavailable') {
      throw GoogleCredentialException('invalid_response');
    }
    return GoogleCredentialCapabilities(
      supported: supported,
      reason: reason as String?,
    );
  }

  @override
  Future<GoogleCredentialResult> signIn({
    required String requestId,
    required String serverClientId,
    required String nonce,
  }) async {
    if (!_validRequestIdentifier(requestId) ||
        serverClientId.length > 256 ||
        !_printable(serverClientId) ||
        !_clientIdentifier.hasMatch(serverClientId) ||
        nonce.isEmpty ||
        nonce.length > 1024 ||
        !_printable(nonce)) {
      throw GoogleCredentialException('invalid_request');
    }
    if (_active != null) throw GoogleCredentialException('busy');
    final active = _ActiveSignIn(requestId);
    _active = active;
    try {
      final raw = await _invoke('signIn', {
        'requestId': requestId,
        'serverClientId': serverClientId,
        'nonce': nonce,
      });
      if (!identical(_active, active)) {
        throw GoogleCredentialException('cancelled');
      }
      if (raw is! Map ||
          raw.keys.toSet().difference({'requestId', 'idToken'}).isNotEmpty ||
          raw['requestId'] != requestId ||
          raw['idToken'] is! String) {
        throw GoogleCredentialException('invalid_response');
      }
      final token = raw['idToken'] as String;
      if (token.isEmpty || token.length > 65536 || !_printable(token)) {
        throw GoogleCredentialException('invalid_response');
      }
      return GoogleCredentialResult(requestId: requestId, idToken: token);
    } catch (_) {
      if (!identical(_active, active)) {
        throw GoogleCredentialException('cancelled');
      }
      rethrow;
    } finally {
      if (identical(_active, active)) _active = null;
    }
  }

  @override
  Future<void> cancelSignIn({required String requestId}) async {
    if (!_validRequestIdentifier(requestId)) {
      throw GoogleCredentialException('invalid_request');
    }
    if (_active?.requestId == requestId) _active = null;
    await _invoke('cancelSignIn', {'requestId': requestId});
  }

  @override
  Future<void> clearCredentialState() async {
    _active = null;
    await _invoke('clearCredentialState');
  }

  @override
  Future<String?> readPendingAuthentication() async {
    final raw = await _stored('readPendingAuthentication');
    if (raw == null) return null;
    if (raw is! String) {
      throw GoogleCredentialException('secure_storage_corrupt');
    }
    return raw;
  }

  @override
  Future<void> writePendingAuthentication(String payload) async {
    await _stored('writePendingAuthentication', {'payload': payload});
  }

  @override
  Future<void> clearPendingAuthentication() async {
    await _stored('clearPendingAuthentication');
  }

  /// The ticket has one owner, who waits for each request before the next: one
  /// refused for a moment is asked again here, in the same order.
  Future<dynamic> _stored(String method, [Map<String, Object?>? arguments]) =>
      _storage.run<dynamic>(
        () => _invoke(method, arguments),
        refused: (error) =>
            error is GoogleCredentialException &&
            error.code == 'secure_storage_failed',
      );

  Future<dynamic> _invoke(
    String method, [
    Map<String, Object?>? arguments,
  ]) async {
    try {
      return await _channel.invokeMethod<dynamic>(method, arguments);
    } on PlatformException catch (error) {
      throw GoogleCredentialException(_safeError(error.code));
    } on MissingPluginException {
      throw GoogleCredentialException('unavailable');
    } catch (_) {
      throw GoogleCredentialException('provider_error');
    }
  }
}

class _ActiveSignIn {
  _ActiveSignIn(this.requestId);
  final String requestId;
}
