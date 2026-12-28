import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/core/api_exception.dart';
import 'package:fuzevpn_android/core/stealth.dart' show NetworkReachability;

void main() {
  group('ApiException', () {
    test('parse le code public et Retry-After sans conserver le corps', () {
      final ApiException error = ApiException.fromResponse(
        statusCode: 429,
        retryAfterHeader: '18',
        body:
            '{"error":"verification_email_cooldown","retry_after_seconds":42,"detail":"token-secret tls-secret"}',
      );

      expect(error.statusCode, 429);
      expect(error.errorCode, 'verification_email_cooldown');
      expect(error.retryAfterSeconds, 18);
      expect(error.toString(), isNot(contains('token-secret')));
      expect(error.toString(), isNot(contains('tls-secret')));
    });

    test('utilise le délai JSON si l en-tête est absent', () {
      final ApiException error = ApiException.fromResponse(
        statusCode: 429,
        body: '{"error":"rate_limited","retry_after_seconds":42}',
      );

      expect(error.errorCode, 'rate_limited');
      expect(error.retryAfterSeconds, 42);
    });

    test('rejette les codes non fiables et borne les délais excessifs', () {
      final ApiException error = ApiException.fromResponse(
        statusCode: 500,
        retryAfterHeader: '-1',
        body:
            '{"error":"unsafe error with detail","retry_after_seconds":999999}',
      );

      expect(error.errorCode, 'api_error');
      // C5-04: an excessive delay is bounded to 24 h instead of being lost.
      expect(error.retryAfterSeconds, 86400);
    });

    test('ignore les délais illisibles', () {
      final ApiException error = ApiException.fromResponse(
        statusCode: 503,
        retryAfterHeader: 'later',
        body: '{"error":"server_error","retry_after_seconds":-5}',
      );

      expect(error.errorCode, 'server_error');
      expect(error.retryAfterSeconds, isNull);
    });
  });

  group('ApiErrorMessages', () {
    test('produit un contrat localisable pour les erreurs connues', () {
      final ApiErrorMessage message = ApiErrorMessages.fromFailure(
        const ApiException(
          statusCode: 409,
          errorCode: 'device_location_locked',
        ),
      );

      expect(message.titleKey, 'notice.api.title');
      expect(message.messageKey, 'notice.api.message');
      expect(message.arguments['code'], 'device_location_locked');
      expect(message.diagnosticCode, 'API-HTTP-409 · device_location_locked');
    });

    test('inclut le cooldown uniquement lorsqu il est fourni', () {
      final ApiErrorMessage message = ApiErrorMessages.fromFailure(
        const ApiException(
          statusCode: 429,
          errorCode: 'rate_limited',
          retryAfterSeconds: 12,
        ),
      );

      expect(message.messageKey, 'notice.retryAfter');
      expect(message.arguments['seconds'], 12);
      expect(message.retryAfterSeconds, 12);
      expect(message.diagnosticCode, 'API-HTTP-429 · rate_limited');
    });

    test('sans délai, une limite atteinte n annonce une longue attente que '
        'là où elle peut durer', () {
      ApiErrorMessage message(String code, {bool longLimit = false}) =>
          ApiErrorMessages.fromFailure(
            ApiException(statusCode: 429, errorCode: code),
            longLimit: longLimit,
          );
      for (final (bool longLimit, String key) in const <(bool, String)>[
        (true, 'notice.tooManyAttempts'),
        (false, 'notice.retryLater'),
      ]) {
        final ApiErrorMessage limited = message(
          'rate_limited',
          longLimit: longLimit,
        );
        expect(limited.messageKey, key);
        expect(limited.arguments['code'], 'rate_limited');
        expect(limited.arguments, isNot(contains('seconds')));
        expect(limited.diagnosticCode, 'API-HTTP-429 · rate_limited');
      }
      // Le renvoi d'un e-mail n'attend qu'une minute.
      expect(
        message('verification_email_cooldown', longLimit: true).messageKey,
        'notice.retryLater',
      );
      // Le délai du serveur l'emporte.
      expect(
        ApiErrorMessages.fromFailure(
          const ApiException(
            statusCode: 429,
            errorCode: 'rate_limited',
            retryAfterSeconds: 40,
          ),
          longLimit: true,
        ).messageKey,
        'notice.retryAfter',
      );
    });

    test('un achat déjà payé renvoie à l e-mail reçu', () {
      final ApiErrorMessage message = ApiErrorMessages.fromFailure(
        const ApiException(statusCode: 409, errorCode: 'guest_claim_pending'),
      );
      expect(message.titleKey, 'billing.title');
      expect(message.messageKey, 'notice.claimPending');
      expect(message.diagnosticCode, 'API-HTTP-409 · guest_claim_pending');
    });

    test('un achat en cours ne confirme ni paiement ni envoi d’e-mail', () {
      final ApiErrorMessage message = ApiErrorMessages.fromFailure(
        const ApiException(
          statusCode: 409,
          errorCode: 'guest_checkout_pending',
        ),
      );
      expect(message.titleKey, 'billing.title');
      expect(message.messageKey, 'notice.checkoutPending');
      expect(message.diagnosticCode, 'API-HTTP-409 · guest_checkout_pending');
    });

    test('un pays manquant est une information à corriger', () {
      final ApiErrorMessage message = ApiErrorMessages.fromFailure(
        const ApiException(statusCode: 409, errorCode: 'country_required'),
      );
      expect(message.arguments['code'], 'invalid_registration');
      expect(message.diagnosticCode, 'API-HTTP-409 · country_required');
    });

    test('un compte occupé par une autre demande invite à réessayer', () {
      final ApiErrorMessage message = ApiErrorMessages.fromFailure(
        const ApiException(
          statusCode: 409,
          errorCode: 'account_changed_concurrently',
        ),
      );

      expect(message.messageKey, 'notice.retryLater');
      expect(
        message.diagnosticCode,
        'API-HTTP-409 · account_changed_concurrently',
      );
    });

    test('normalise les alias sans perdre le code diagnostic original', () {
      final ApiErrorMessage message = ApiErrorMessages.fromFailure(
        const ApiNetworkException(code: 'network_timeout'),
      );

      expect(message.arguments['code'], 'network_unavailable');
      expect(message.diagnosticCode, 'API-NETWORK · network_timeout');
    });

    test('ajoute la couche réseau au seul code diagnostic', () {
      final ApiErrorMessage plain = ApiErrorMessages.fromFailure(
        const ApiNetworkException(),
      );
      final ApiErrorMessage message = ApiErrorMessages.fromFailure(
        const ApiNetworkException(stage: 'tls', family: 'ipv6'),
      );
      expect(plain.diagnosticCode, 'API-NETWORK · network_unavailable');
      expect(
        message.diagnosticCode,
        'API-NETWORK · network_unavailable/tls/ipv6',
      );
      expect(message.titleKey, plain.titleKey);
      expect(message.messageKey, plain.messageKey);
      expect(message.arguments, plain.arguments);
      expect(message.machineCode, 'network_unavailable');
      expect(message.httpStatus, isNull);
    });

    test('ne met pas une erreur du client sur le compte du réseau', () {
      const ApiNetworkException defect = ApiNetworkException(stage: 'client');
      for (final NetworkReachability? reachability in <NetworkReachability?>[
        null,
        ...NetworkReachability.values,
      ]) {
        final ApiErrorMessage message = ApiErrorMessages.fromFailure(
          defect,
          reachability: reachability,
          suggestStealth: true,
        );
        expect(message.titleKey, 'notice.api.title');
        expect(message.messageKey, 'notice.generic.message');
        expect(message.arguments['code'], isNot(contains('network')));
        // Support still reads what failed.
        expect(
          message.diagnosticCode,
          'API-NETWORK · network_unavailable/client',
        );
        expect(message.machineCode, 'network_unavailable');
        expect(message.httpStatus, isNull);
      }
      expect(ApiErrorMessages.networkFailure(defect), isFalse);
      for (final String? stage in <String?>[
        null,
        'dns',
        'connect',
        'tls',
        'http',
      ]) {
        expect(
          ApiErrorMessages.networkFailure(ApiNetworkException(stage: stage)),
          isTrue,
          reason: '$stage',
        );
      }
    });
  });
}
