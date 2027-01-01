import 'dart:async';
import 'dart:convert';
import 'dart:math';

import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/core/api_exception.dart';
import 'package:fuzevpn_android/core/google_auth.dart';
import 'package:fuzevpn_android/core/google_credentials.dart';
import 'package:fuzevpn_android/core/models.dart';
import 'package:fuzevpn_android/core/security_challenge.dart';
import 'package:fuzevpn_android/google_auth_controller.dart';

final _expiry = DateTime.utc(2099);
final _browser = GoogleBrowserContext(
  browserContextToken: 'browser-fixture',
  authGeneration: 3,
  expiresAt: _expiry,
);
final _challenge = GoogleAuthChallenge(
  challengeId: 'challenge-fixture',
  nonce: 'exact-server-nonce',
  contextToken: 'initial-ticket-fixture',
  expiresAt: _expiry,
);
final _authenticated = GoogleAuthenticatedResult(
  session: AuthSession(accessToken: 'final-fuze-fixture', expiresAt: _expiry),
);

void main() {
  _claimRetryCorrectionTests();
  _resumedTicketAnchorTests();
  _settledRotatedIntentTests();
  _phoneNetworkTests();
  _serverRefusalTests();
  test(
    'constructing Google controller does not read accounts or create intent',
    () {
      final h = _Harness();
      addTearDown(h.close);
      expect(h.api.created, 0);
      expect(h.gateway.capabilityCalls, 0);
      expect(h.gateway.selections, 0);
      expect(h.store.writes, isEmpty);
    },
  );

  test(
    'only explicit picker uses exact nonce after encrypted ticket commit',
    () async {
      final h = _Harness();
      addTearDown(h.close);
      h.gateway.beforeSelection = () {
        expect(h.store.payload, isNotNull);
        final saved = jsonDecode(h.store.payload!) as Map<String, dynamic>;
        expect(saved['ticket'], 'initial-ticket-fixture');
        expect(saved['context'], 'browser-fixture');
        expect(saved.keys, isNot(contains('credential')));
        expect(saved.keys, isNot(contains('nonce')));
      };
      await h.controller.begin(GoogleAuthPurpose.authenticate);
      expect(h.gateway.nonce, 'exact-server-nonce');
      expect(h.gateway.clientId, GoogleAuthController.serverClientId);
      expect(h.api.credentials, ['google-jwt-fixture']);
      expect(h.admissions, 0);
      expect(h.controller.state.step, GoogleAuthStep.registrationRequired);
      expect(h.store.payload, isNot(contains('google-jwt-fixture')));
    },
  );

  test('unavailable Google stops before server or storage intent', () async {
    final h = _Harness();
    addTearDown(h.close);
    h.gateway.supported = false;
    await h.controller.begin(GoogleAuthPurpose.authenticate);
    expect(h.api.created, 0);
    expect(h.store.payload, isNull);
    expect(h.controller.state.messageKey, 'google.unavailable');
  });

  test(
    'failure to persist private challenge prevents native selection',
    () async {
      final h = _Harness();
      addTearDown(h.close);
      h.store.failWrite = true;
      await h.controller.begin(GoogleAuthPurpose.authenticate);
      expect(h.gateway.selections, 0);
      expect(h.admissions, 0);
      expect(h.controller.hasPendingIntent, isTrue);
      expect(await h.controller.cancel(), isTrue);
      expect(h.api.cancellations, 1);
    },
  );

  test('registration needs explicit country and both consents', () async {
    final h = _Harness();
    addTearDown(h.close);
    await h.controller.begin(GoogleAuthPurpose.authenticate);
    await h.controller.completeProfile(
      countryCode: 'FR',
      termsAccepted: true,
      privacyAccepted: false,
    );
    expect(h.api.registrations, 0);
    expect(h.controller.state.step, GoogleAuthStep.registrationRequired);
    expect(h.controller.state.messageKey, 'google.consentRequired');
    await h.controller.completeProfile(
      countryCode: 'FR',
      termsAccepted: true,
      privacyAccepted: true,
    );
    expect(h.api.registrations, 1);
    expect(h.admissions, 1);
    expect(h.controller.state.step, GoogleAuthStep.authenticated);
    expect(h.store.payload, isNull);
  });

  test(
    'Turnstile refusal blocks unchanged payload retries and preserves context',
    () async {
      final h = _Harness();
      addTearDown(h.close);
      h.api.registrationFailure = const ApiException(
        statusCode: 403,
        errorCode: 'turnstile_required',
      );
      await h.controller.begin(GoogleAuthPurpose.authenticate);
      await h.controller.completeProfile(
        countryCode: 'FR',
        termsAccepted: true,
        privacyAccepted: true,
      );
      expect(h.admissions, 0);
      expect(h.controller.state.step, GoogleAuthStep.uncertain);
      expect(h.controller.state.block, GoogleAuthBlock.securityChallenge);
      expect(h.controller.state.messageKey, 'google.challengeRequired');
      expect(h.controller.state.context, isNotNull);
      expect(h.store.payload, isNotNull);
      final saved = h.store.payload;
      await h.controller.resume();
      await h.controller.completeProfile(
        countryCode: 'FR',
        termsAccepted: true,
        privacyAccepted: true,
      );
      expect(h.api.registrations, 1);
      expect(h.controller.state.block, GoogleAuthBlock.securityChallenge);
      expect(h.store.payload, saved);
      expect(await h.controller.cancel(), isTrue);
    },
  );

  test(
    'guest flow never registers a new identity and admits unchanged bearer',
    () async {
      final h = _Harness(guest: true);
      addTearDown(h.close);
      await h.controller.begin(GoogleAuthPurpose.claim);
      expect(h.api.challengeToken, 'guest-bearer-fixture');
      expect(h.controller.state.step, GoogleAuthStep.guestClaimRequired);
      h.claimed = true;
      await h.controller.completeProfile(
        countryCode: 'FR',
        termsAccepted: true,
        privacyAccepted: true,
      );
      expect(h.api.registrations, 0);
      expect(h.api.claims, 1);
      expect(h.admissions, 0);
      expect(h.controller.state.step, GoogleAuthStep.authenticated);
    },
  );

  test('lost claim response recovers only from initiating profile', () async {
    final h = _Harness(guest: true);
    addTearDown(h.close);
    await h.controller.begin(GoogleAuthPurpose.claim);
    h.api.claimFailure = const ApiNetworkException(code: 'network_timeout');
    h.claimed = true;
    await h.controller.completeProfile(
      countryCode: 'FR',
      termsAccepted: true,
      privacyAccepted: true,
    );
    expect(h.controller.state.step, GoogleAuthStep.authenticated);
    expect(h.admissions, 0);
    expect(h.store.payload, isNull);
  });

  test(
    'Google identity conflict keeps guest conversion form and private intent',
    () async {
      final h = _Harness(guest: true);
      addTearDown(h.close);
      await h.controller.begin(GoogleAuthPurpose.claim);
      h.api.claimFailure = const ApiException(
        statusCode: 409,
        errorCode: 'google_identity_conflict',
      );
      await h.controller.completeProfile(
        countryCode: 'FR',
        termsAccepted: true,
        privacyAccepted: true,
      );
      expect(h.controller.state.step, GoogleAuthStep.guestClaimRequired);
      expect(h.controller.state.messageKey, 'google.conflict');
      expect(h.store.payload, isNotNull);
      expect(h.api.registrations, 0);
      expect(h.admissions, 0);
    },
  );

  test(
    'process restart resumes continuation without selecting Google again',
    () async {
      final h = _Harness();
      addTearDown(h.close);
      await h.controller.begin(GoogleAuthPurpose.authenticate);
      final saved = h.store.payload;
      final other = _Harness();
      addTearDown(other.close);
      other.store.payload = saved;
      await other.controller.begin(GoogleAuthPurpose.authenticate);
      expect(other.gateway.selections, 0);
      expect(other.api.created, 0);
      expect(other.controller.state.step, GoogleAuthStep.registrationRequired);
    },
  );

  test(
    'uncertain verify response cannot begin a concurrent purchase or identity',
    () async {
      final h = _Harness();
      addTearDown(h.close);
      h.api.verifyFailure = const ApiNetworkException();
      await h.controller.begin(GoogleAuthPurpose.authenticate);
      expect(h.controller.state.step, GoogleAuthStep.uncertain);
      await h.controller.begin(GoogleAuthPurpose.authenticate);
      expect(h.gateway.selections, 1);
      expect(h.api.created, 1);
      expect(h.admissions, 0);
      expect(await h.controller.cancel(), isTrue);
      expect(h.api.cancelChallengeId, 'challenge-fixture');
    },
  );

  test('Back ends the pause before a refused request is sent again', () async {
    var pauses = 0;
    Future<T> resend<T>(
      Future<T> Function() send, {
      required void Function() check,
      required Future<void>? until,
      required bool harmless,
    }) async {
      try {
        return await send();
      } on ApiException {
        pauses++;
        await until;
        check();
        return send();
      }
    }

    final h = _Harness(resend: resend);
    addTearDown(h.close);
    h.api.challengeFailure = const ApiException(
      statusCode: 429,
      errorCode: 'rate_limited',
      retryAfterSeconds: 5,
    );
    final begin = h.controller.begin(GoogleAuthPurpose.authenticate);
    await _until(() => pauses == 1);
    expect(await h.controller.cancel(), isTrue);
    await begin;
    expect(h.api.created, 1);
    expect(h.gateway.selections, 0);
    expect(h.controller.hasPendingIntent, isFalse);
  });

  test(
    'Back during selection rejects late Google token before API exchange',
    () async {
      final h = _Harness();
      addTearDown(h.close);
      final selected = Completer<GoogleCredentialResult>();
      h.gateway.selection = selected.future;
      final begin = h.controller.begin(GoogleAuthPurpose.authenticate);
      await _until(() => h.gateway.selections == 1);
      final cancelled = h.controller.cancel();
      selected.complete(
        const GoogleCredentialResult(
          requestId: 'late-fixture',
          idToken: 'late-google-fixture',
        ),
      );
      await begin;
      expect(await cancelled, isTrue);
      expect(h.api.credentials, isEmpty);
      expect(h.admissions, 0);
      expect(h.store.payload, isNull);
    },
  );

  test(
    'Back during challenge cancels returned intent without opening picker',
    () async {
      final h = _Harness();
      addTearDown(h.close);
      final response = Completer<GoogleAuthChallenge>();
      h.api.challengeResponse = response.future;
      final begin = h.controller.begin(GoogleAuthPurpose.authenticate);
      await _until(() => h.api.created == 1);
      final cancelled = h.controller.cancel();
      response.complete(_challenge);
      await begin;
      expect(await cancelled, isTrue);
      expect(h.api.cancellations, 1);
      expect(h.gateway.selections, 0);
    },
  );

  test(
    'late final verification never admits after explicit cancellation',
    () async {
      final h = _Harness();
      addTearDown(h.close);
      final response = Completer<GoogleAuthResult>();
      h.api.verifyResponse = response.future;
      final begin = h.controller.begin(GoogleAuthPurpose.authenticate);
      await _until(() => h.api.credentials.isNotEmpty);
      final cancelled = h.controller.cancel();
      response.complete(_authenticated);
      await begin;
      expect(await cancelled, isTrue);
      expect(h.admissions, 0);
      expect(h.api.cancellations, 1);
    },
  );

  test(
    'cancellation outage retains encrypted ticket and reports retry',
    () async {
      final h = _Harness();
      addTearDown(h.close);
      await h.controller.begin(GoogleAuthPurpose.authenticate);
      h.api.cancelFailure = const ApiNetworkException();
      expect(await h.controller.cancel(), isFalse);
      expect(h.store.payload, isNotNull);
      expect(h.controller.state.messageKey, 'google.cancelFailed');
      h.api.cancelFailure = null;
      expect(await h.controller.cancel(), isTrue);
      expect(h.store.payload, isNull);
    },
  );

  test(
    'successful claim recovery on Back never revokes promoted guest',
    () async {
      final h = _Harness(guest: true);
      addTearDown(h.close);
      await h.controller.begin(GoogleAuthPurpose.claim);
      h.claimed = true;
      expect(await h.controller.cancel(), isTrue);
      expect(h.api.cancellations, 0);
      expect(h.controller.state.step, GoogleAuthStep.authenticated);
    },
  );

  test(
    'cleanup failure cannot revoke the authenticated account on Back',
    () async {
      final h = _Harness();
      addTearDown(h.close);
      h.api.verifyResult = _authenticated;
      h.store.failClear = true;
      await h.controller.begin(GoogleAuthPurpose.authenticate);
      expect(h.admissions, 1);
      expect(h.controller.state.step, GoogleAuthStep.authenticated);
      expect(await h.controller.cancel(), isTrue);
      expect(h.api.cancellations, 0);
    },
  );
  test('resume keeps rotated memory ticket after failed disk commit', () async {
    final h = _Harness();
    addTearDown(h.close);
    h.store.failWriteNumber = 2;
    await h.controller.begin(GoogleAuthPurpose.authenticate);
    expect(h.controller.state.step, GoogleAuthStep.uncertain);
    expect(h.store.payload, contains('initial-ticket-fixture'));
    h.store.failWriteNumber = null;
    await h.controller.resume();
    expect(h.store.payload, contains('rotated-ticket-fixture'));
    expect(h.api.inspectedTicket, 'rotated-ticket-fixture');
    expect(h.controller.state.step, GoogleAuthStep.registrationRequired);
    expect(h.gateway.selections, 1);
  });
  test(
    'claim Back still cancels if initiating profile is unavailable',
    () async {
      final h = _Harness(guest: true);
      addTearDown(h.close);
      await h.controller.begin(GoogleAuthPurpose.claim);
      h.claimReadFailure = const ApiException(
        statusCode: 503,
        errorCode: 'api_error',
      );
      expect(await h.controller.cancel(), isTrue);
      expect(h.api.cancellations, 1);
      expect(h.store.payload, isNull);
      expect(h.admissions, 0);
    },
  );
  test(
    'claim context remains inspectable when old bearer has expired',
    () async {
      final h = _Harness(guest: true);
      addTearDown(h.close);
      await h.controller.begin(GoogleAuthPurpose.claim);
      h.claimReadFailure = const ApiException(
        statusCode: 401,
        errorCode: 'unauthorized',
      );
      await h.controller.resume();
      expect(h.controller.state.step, GoogleAuthStep.guestClaimRequired);
      expect(h.api.inspectedTicket, 'rotated-ticket-fixture');
      expect(h.admissions, 0);
    },
  );

  for (final previousPurpose in [
    GoogleAuthPurpose.authenticate,
    GoogleAuthPurpose.claim,
  ]) {
    test(
      'persisted ${previousPurpose.name} cannot resume as another guest intent',
      () async {
        final first = _Harness(guest: true);
        first.api.purpose = previousPurpose.name;
        await first.controller.begin(previousPurpose);
        final saved = first.store.payload;
        first.close();

        final restored = _Harness(guest: true);
        addTearDown(restored.close);
        restored.api.purpose = previousPurpose.name;
        restored.store.payload = saved;
        final requested = previousPurpose == GoogleAuthPurpose.claim
            ? GoogleAuthPurpose.authenticate
            : GoogleAuthPurpose.claim;
        await restored.controller.begin(requested);
        expect(restored.controller.state.block, GoogleAuthBlock.intentMismatch);
        expect(restored.controller.state.messageKey, 'google.intentMismatch');
        expect(restored.controller.state.context, isNull);
        expect(restored.controller.hasPendingIntent, isTrue);
        await restored.controller.resume();
        await restored.controller.completeProfile(
          countryCode: 'FR',
          termsAccepted: true,
          privacyAccepted: true,
        );
        await restored.controller.linkWithPassword('fixture-password');
        await restored.controller.confirmEmailLink('fixture-code');
        await restored.controller.requestEmailLink();
        expect(restored.api.contextReads, 0);
        expect(restored.api.created, 0);
        expect(restored.api.registrations, 0);
        expect(restored.api.claims, 0);
        expect(restored.admissions, 0);
        expect(restored.gateway.selections, 0);
        expect(restored.store.payload, saved);

        restored.api.cancelFailure = const ApiNetworkException();
        expect(await restored.controller.cancel(), isFalse);
        expect(restored.store.payload, saved);
        expect(restored.controller.state.block, GoogleAuthBlock.intentMismatch);
        restored.api.cancelFailure = null;
        expect(await restored.controller.cancel(), isTrue);
        expect(restored.store.payload, isNull);
        restored.api.purpose = requested.name;
        await restored.controller.begin(requested);
        expect(restored.controller.state.block, isNull);
        expect(restored.gateway.selections, 1);
        expect(restored.controller.state.context?.purpose, requested.name);
      },
    );
  }

  test(
    'an in-memory intent cannot be reopened under another purpose',
    () async {
      final h = _Harness(guest: true);
      addTearDown(h.close);
      h.api.purpose = 'authenticate';
      await h.controller.begin(GoogleAuthPurpose.authenticate);
      final saved = h.store.payload;
      await h.controller.begin(GoogleAuthPurpose.claim);
      await h.controller.resume();
      expect(h.controller.state.block, GoogleAuthBlock.intentMismatch);
      expect(h.store.payload, saved);
      expect(h.gateway.selections, 1);
      expect(h.api.contextReads, 1);
    },
  );

  for (final guest in [false, true]) {
    test(
      'Retry-After blocks ${guest ? 'claim' : 'register'} through resume until expiry',
      () async {
        var now = DateTime.utc(2026, 10, 19);
        final h = _Harness(guest: guest, now: () => now);
        addTearDown(h.close);
        await h.controller.begin(
          guest ? GoogleAuthPurpose.claim : GoogleAuthPurpose.authenticate,
        );
        const limited = ApiException(
          statusCode: 429,
          errorCode: 'rate_limited',
          retryAfterSeconds: 120,
        );
        if (guest) {
          h.api.claimFailure = limited;
        } else {
          h.api.registrationFailure = limited;
        }
        Future<void> submit() => h.controller.completeProfile(
          countryCode: 'FR',
          termsAccepted: true,
          privacyAccepted: true,
        );
        await submit();
        final deadline = now.add(const Duration(seconds: 120));
        expect(h.controller.state.retryAfter, deadline);
        await h.controller.resume();
        expect(h.controller.state.retryAfter, deadline);
        await submit();
        expect(guest ? h.api.claims : h.api.registrations, 1);
        now = deadline.subtract(const Duration(microseconds: 1));
        await submit();
        expect(guest ? h.api.claims : h.api.registrations, 1);
        now = deadline;
        await submit();
        expect(guest ? h.api.claims : h.api.registrations, 2);
      },
    );
  }

  test('Retry-After longer than one hour is preserved in full', () async {
    final now = DateTime.utc(2026, 10, 19);
    final h = _Harness(now: () => now);
    addTearDown(h.close);
    await h.controller.begin(GoogleAuthPurpose.authenticate);
    h.api.registrationFailure = const ApiException(
      statusCode: 429,
      errorCode: 'rate_limited',
      retryAfterSeconds: 7200,
    );
    await h.controller.completeProfile(
      countryCode: 'FR',
      termsAccepted: true,
      privacyAccepted: true,
    );
    expect(h.controller.state.retryAfter, now.add(const Duration(hours: 2)));
  });

  for (final proof in ['password', 'email']) {
    test('Retry-After blocks $proof proof and resend until expiry', () async {
      var now = DateTime.utc(2026, 10, 19);
      final h = _Harness(now: () => now);
      addTearDown(h.close);
      h.api.continuationStatus = 'link_required';
      await h.controller.begin(GoogleAuthPurpose.authenticate);
      h.api.linkFailure = const ApiException(
        statusCode: 429,
        errorCode: 'rate_limited',
        retryAfterSeconds: 120,
      );
      Future<void> submit() => proof == 'password'
          ? h.controller.linkWithPassword('fixture-password')
          : h.controller.confirmEmailLink('fixture-code');
      await submit();
      final deadline = now.add(const Duration(seconds: 120));
      await h.controller.resume();
      await submit();
      await h.controller.requestEmailLink();
      expect(h.api.linkCalls, 1);
      expect(h.api.emailRequests, 0);
      expect(h.controller.state.retryAfter, deadline);
      now = deadline;
      await submit();
      expect(h.api.linkCalls, 2);
    });
  }

  test(
    'email resend cooldown allows immediate confirmation and survives resume',
    () async {
      var now = DateTime.utc(2026, 10, 19);
      final h = _Harness(now: () => now);
      addTearDown(h.close);
      h.api.continuationStatus = 'link_required';
      await h.controller.begin(GoogleAuthPurpose.authenticate);
      await h.controller.requestEmailLink();
      final deadline = now.add(const Duration(seconds: 60));
      expect(h.controller.state.retryAfter, isNull);
      expect(h.controller.state.emailRetryAfter, deadline);
      await h.controller.resume();
      expect(h.controller.state.emailRequested, isTrue);
      expect(h.controller.state.emailRetryAfter, deadline);
      await h.controller.requestEmailLink();
      expect(h.api.emailRequests, 1);
      h.api.linkFailure = const ApiException(
        statusCode: 400,
        errorCode: 'google_invalid_email_code',
      );
      await h.controller.confirmEmailLink('fixture-code');
      expect(h.api.linkCalls, 1);
      now = deadline;
      await h.controller.requestEmailLink();
      expect(h.api.emailRequests, 2);
    },
  );
  test('a requested email proof survives a refused cancellation', () async {
    final now = DateTime.utc(2026, 10, 19);
    final h = _Harness(now: () => now);
    addTearDown(h.close);
    h.api.continuationStatus = 'link_required';
    await h.controller.begin(GoogleAuthPurpose.authenticate);
    await h.controller.requestEmailLink();
    h.api.cancelFailure = const ApiNetworkException();
    expect(await h.controller.cancel(), isFalse);
    expect(h.controller.state.messageKey, 'google.cancelFailed');
    expect(h.controller.canResume, isTrue);
    await h.controller.resume();
    expect(h.controller.state.step, GoogleAuthStep.linkRequired);
    expect(h.controller.state.emailRequested, isTrue);
    await h.controller.confirmEmailLink('fixture-code');
    expect(h.api.linkCalls, 1);
    expect(h.admissions, 1);
  });

  test('an email proof sent as Back is refused is still offered', () async {
    final now = DateTime.utc(2026, 10, 19);
    final h = _Harness(now: () => now);
    addTearDown(h.close);
    h.api.continuationStatus = 'link_required';
    await h.controller.begin(GoogleAuthPurpose.authenticate);
    final sent = h.api.emailReply = Completer<void>();
    final requesting = h.controller.requestEmailLink();
    await _until(() => h.api.emailRequests == 1);
    h.api.cancelFailure = const ApiNetworkException();
    final cancelling = h.controller.cancel();
    sent.complete();
    await requesting;
    expect(await cancelling, isFalse);
    await h.controller.resume();
    expect(h.controller.state.step, GoogleAuthStep.linkRequired);
    expect(h.controller.state.emailRequested, isTrue);
    expect(
      h.controller.state.emailRetryAfter,
      now.add(const Duration(seconds: 60)),
    );
  });

  test('a cancelled email proof is not offered to the next attempt', () async {
    final h = _Harness();
    addTearDown(h.close);
    h.api.continuationStatus = 'link_required';
    await h.controller.begin(GoogleAuthPurpose.authenticate);
    await h.controller.requestEmailLink();
    expect(await h.controller.cancel(), isTrue);
    await h.controller.begin(GoogleAuthPurpose.authenticate);
    expect(h.controller.state.step, GoogleAuthStep.linkRequired);
    expect(h.controller.state.emailRequested, isFalse);
    expect(h.controller.state.emailRetryAfter, isNull);
  });

  group('an attempt is offered for checking only while it can be', () {
    test('not when the Google choice never reached the server', () async {
      final h = _Harness();
      addTearDown(h.close);
      final selection = Completer<GoogleCredentialResult>();
      h.gateway.selection = selection.future;
      final begin = h.controller.begin(GoogleAuthPurpose.authenticate);
      await _until(() => h.gateway.selections == 1);
      selection.completeError(GoogleCredentialException('no_credential'));
      await begin;
      expect(h.controller.state.step, GoogleAuthStep.uncertain);
      expect(h.controller.state.messageKey, 'google.unavailable');
      expect(h.controller.canResume, isFalse);
      // Opening the page again promises no check either.
      await h.controller.begin(GoogleAuthPurpose.authenticate);
      expect(h.controller.state.messageKey, 'google.error');
      expect(h.controller.canResume, isFalse);
      expect(h.gateway.selections, 1);
    });

    test('not when the answer to the Google proof was lost', () async {
      final h = _Harness();
      addTearDown(h.close);
      h.api.verifyFailure = const ApiNetworkException();
      await h.controller.begin(GoogleAuthPurpose.authenticate);
      expect(h.controller.state.step, GoogleAuthStep.uncertain);
      expect(h.controller.state.messageKey, 'google.error');
      expect(h.controller.canResume, isFalse);
    });

    test('until its ticket expires', () async {
      var now = DateTime.utc(2026, 10, 19);
      final h = _Harness(now: () => now);
      addTearDown(h.close);
      await h.controller.begin(GoogleAuthPurpose.authenticate);
      h.api.cancelFailure = const ApiNetworkException();
      expect(await h.controller.cancel(), isFalse);
      expect(h.controller.canResume, isTrue);
      now = DateTime.utc(2100);
      expect(h.controller.canResume, isFalse);
      await h.controller.begin(GoogleAuthPurpose.authenticate);
      expect(h.controller.state.messageKey, 'google.expired');
    });

    for (final (code, message) in [
      ('google_context_expired', 'google.expired'),
      ('google_context_consumed', 'google.error'),
    ]) {
      test('nor once the server answered $code', () async {
        final h = _Harness();
        addTearDown(h.close);
        await h.controller.begin(GoogleAuthPurpose.authenticate);
        h.api.cancelFailure = const ApiNetworkException();
        expect(await h.controller.cancel(), isFalse);
        h.api.contextFailure = ApiException(statusCode: 410, errorCode: code);
        await h.controller.resume();
        expect(h.controller.state.messageKey, message);
        expect(h.controller.canResume, isFalse);
        // Cancelled, it leaves nothing behind for the next attempt.
        h.api
          ..cancelFailure = null
          ..contextFailure = null;
        expect(await h.controller.cancel(), isTrue);
        await h.controller.begin(GoogleAuthPurpose.authenticate);
        expect(h.controller.state.step, GoogleAuthStep.registrationRequired);
        expect(h.controller.canResume, isTrue);
      });
    }

    test('nor when it belongs to another session', () async {
      final h = _Harness(guest: true);
      addTearDown(h.close);
      await h.controller.begin(GoogleAuthPurpose.claim);
      h.api.cancelFailure = const ApiNetworkException();
      expect(await h.controller.cancel(), isFalse);
      expect(h.controller.canResume, isTrue);
      h.identityCurrent = false;
      expect(h.controller.canResume, isFalse);
    });
  });

  for (final guest in [false, true]) {
    for (final (status, code, message) in [
      (410, 'google_context_expired', 'google.expired'),
      (409, 'google_context_consumed', 'google.error'),
    ]) {
      test(
        '$code ends a ${guest ? 'claim' : 'registration'} after a solved challenge',
        () async {
          final h = await _challengeHarness(guest: guest);
          addTearDown(h.close);
          Future<void> solve() => h.controller.solveSecurityChallenge(
            title: 'Security',
            cancelLabel: 'Cancel',
          );
          await solve();
          expect(h.controller.state.challengeExpiresAt, isNotNull);
          final refusal = ApiException(statusCode: status, errorCode: code);
          h.api
            ..registrationFailure = refusal
            ..claimFailure = refusal;
          await h.controller.completeProfile(
            countryCode: 'FR',
            termsAccepted: true,
            privacyAccepted: true,
          );
          expect(h.api.challengeTokens, [null, 'security-proof-fixture']);
          expect(h.controller.state.step, GoogleAuthStep.uncertain);
          expect(h.controller.state.messageKey, message);
          expect(h.controller.state.context, isNull);
          expect(h.controller.state.block, isNull);
          expect(h.controller.state.securityChallengeRequired, isFalse);
          expect(h.controller.state.challengeExpiresAt, isNull);
          expect(h.controller.canResume, isFalse);
          await h.controller.resume();
          await solve();
          expect(h.api.contextReads, 1);
          expect(h.securityGateway.requestIds, hasLength(1));
          expect(h.controller.state.messageKey, message);
          h.api.cancelFailure = refusal;
          expect(await h.controller.cancel(), isTrue);
          await h.controller.begin(
            guest ? GoogleAuthPurpose.claim : GoogleAuthPurpose.authenticate,
          );
          expect(h.gateway.selections, 2);
          expect(h.controller.canResume, isTrue);
          expect(h.controller.state.block, isNull);
        },
      );
    }

    test(
      'security proof for ${guest ? 'claim' : 'register'} needs a second manual submit',
      () async {
        final h = await _challengeHarness(guest: guest);
        addTearDown(h.close);
        final saved = h.store.payload;
        await h.controller.solveSecurityChallenge(
          title: 'Security',
          cancelLabel: 'Cancel',
        );
        expect(h.securityGateway.requestIds, hasLength(1));
        expect(h.controller.state.challengeExpiresAt, isNotNull);
        expect(h.controller.state.block, isNull);
        expect(h.controller.state.messageKey, 'google.challengeReady');
        expect(h.api.challengeTokens, [null]);
        expect(h.admissions, 0);
        expect(h.store.payload, saved);
        expect(
          h.store.writes.join(),
          isNot(contains('security-proof-fixture')),
        );
        h.claimed = guest;
        await h.controller.completeProfile(
          countryCode: 'FR',
          termsAccepted: true,
          privacyAccepted: true,
        );
        expect(h.api.challengeTokens, [null, 'security-proof-fixture']);
        expect(h.controller.state.step, GoogleAuthStep.authenticated);
        expect(h.controller.state.challengeExpiresAt, isNull);
        expect(h.controller.state.securityChallengeRequired, isFalse);
      },
    );

    test(
      'a ${guest ? 'claim' : 'register'} proof is consumed on error and cannot be replayed',
      () async {
        final h = await _challengeHarness(guest: guest);
        addTearDown(h.close);
        await h.controller.solveSecurityChallenge(
          title: 'Security',
          cancelLabel: 'Cancel',
        );
        if (guest) {
          h.api.claimFailure = const ApiNetworkException();
        } else {
          h.api.registrationFailure = const ApiNetworkException();
        }
        Future<void> submit() => h.controller.completeProfile(
          countryCode: 'FR',
          termsAccepted: true,
          privacyAccepted: true,
        );
        await submit();
        expect(h.controller.state.challengeExpiresAt, isNull);
        expect(h.controller.state.block, GoogleAuthBlock.securityChallenge);
        await submit();
        expect(h.api.challengeTokens, [null, 'security-proof-fixture']);
        await h.controller.solveSecurityChallenge(
          title: 'Security',
          cancelLabel: 'Cancel',
        );
        expect(h.securityGateway.requestIds.toSet(), hasLength(2));
        await submit();
        expect(h.api.challengeTokens, [
          null,
          'security-proof-fixture',
          'security-proof-fixture',
        ]);
      },
    );
  }

  test('a claim proof is not replayed after the guest was renewed', () async {
    const refused = ApiException(statusCode: 401, errorCode: 'unauthorized');
    const first = GoogleIdentitySnapshot(
      userId: 'guest-fixture',
      accessToken: 'first-bearer',
      isGuest: true,
    );
    var session = first;
    var expired = false;
    final api = _Api()..purpose = 'claim';
    final c = GoogleAuthController(
      api: api,
      gateway: _Gateway(),
      pendingStore: _Store(),
      challengeGateway: _SecurityGateway(),
      identity: () => session,
      identityMatches: (before) => identical(before, session),
      admitClaim: (before, _) async =>
          expired && identical(before, first) ? throw refused : false,
      renewGuest: (_) async {
        session = const GoogleIdentitySnapshot(
          userId: 'guest-fixture',
          accessToken: 'renewed-bearer',
          isGuest: true,
        );
        return true;
      },
    );
    addTearDown(c.dispose);
    Future<void> submit() => c.completeProfile(
      countryCode: 'FR',
      termsAccepted: true,
      privacyAccepted: true,
    );
    await c.begin(GoogleAuthPurpose.claim);
    api.claimFailure = const ApiException(
      statusCode: 403,
      errorCode: 'turnstile_required',
    );
    await submit();
    await c.solveSecurityChallenge(title: 'Security', cancelLabel: 'Cancel');
    expired = true;
    api.claimFailure = refused;
    await submit();
    expect(session, isNot(same(first)));
    expect(api.challengeTokens, [null, 'security-proof-fixture']);
    expect(c.state.block, GoogleAuthBlock.securityChallenge);
    // Solved again, the same ticket is sent with its own proof.
    api.claimFailure = null;
    await c.solveSecurityChallenge(title: 'Security', cancelLabel: 'Cancel');
    await submit();
    expect(api.claims, 3);
  });

  test(
    'security proof expires four minutes from start, including time in the native view',
    () async {
      var now = DateTime.utc(2026, 10, 19);
      final h = await _challengeHarness(now: () => now);
      addTearDown(h.close);
      h.securityGateway.action = (id) async {
        now = now.add(const Duration(minutes: 4));
        return SecurityChallengeResult(
          requestId: id,
          token: 'slow-proof-fixture',
        );
      };
      await h.controller.solveSecurityChallenge(
        title: 'Security',
        cancelLabel: 'Cancel',
      );
      expect(h.controller.state.messageKey, 'google.challengeExpired');
      expect(h.controller.state.challengeExpiresAt, isNull);
      h.securityGateway.action = null;
      await h.controller.solveSecurityChallenge(
        title: 'Security',
        cancelLabel: 'Cancel',
      );
      expect(
        h.controller.state.challengeExpiresAt,
        now.add(const Duration(minutes: 4)),
      );
      now = now.add(const Duration(minutes: 4));
      h.controller.expireSecurityChallenge();
      await h.controller.completeProfile(
        countryCode: 'FR',
        termsAccepted: true,
        privacyAccepted: true,
      );
      expect(h.controller.state.messageKey, 'google.challengeExpired');
      expect(h.controller.state.challengeExpiresAt, isNull);
      expect(h.api.challengeTokens, [null]);
    },
  );

  for (final guest in [false, true]) {
    test('a phone whose clock is ahead still passes the challenge '
        '(${guest ? 'guest' : 'registration'})', () async {
      // The server set the deadline a quarter of an hour from its own clock.
      final h = await _challengeHarness(
        guest: guest,
        now: () => _expiry.add(const Duration(minutes: 5)),
      );
      addTearDown(h.close);
      expect(h.controller.state.messageKey, 'google.challengeRequired');
      expect(h.controller.state.block, GoogleAuthBlock.securityChallenge);
      await h.controller.solveSecurityChallenge(
        title: 'Security',
        cancelLabel: 'Cancel',
      );
      expect(h.controller.state.messageKey, 'google.challengeReady');
      if (guest) h.claimed = true;
      await h.controller.completeProfile(
        countryCode: 'FR',
        termsAccepted: true,
        privacyAccepted: true,
      );
      expect(h.controller.state.step, GoogleAuthStep.authenticated);
    });
  }

  test(
    'a loaded form cannot open a challenge at the ticket deadline',
    () async {
      var now = _expiry.subtract(const Duration(seconds: 30));
      final h = await _challengeHarness(now: () => now);
      addTearDown(h.close);
      expect(h.controller.state.context, isNotNull);
      expect(h.controller.state.securityChallengeRequired, isTrue);
      now = _expiry;
      await h.controller.solveSecurityChallenge(
        title: 'Security',
        cancelLabel: 'Cancel',
      );
      expect(h.securityGateway.requestIds, isEmpty);
      expect(h.controller.state.messageKey, 'google.expired');
      expect(h.controller.state.block, isNull);
      expect(h.controller.state.context, isNull);
      expect(h.controller.state.securityChallengeRequired, isFalse);
      expect(h.controller.canResume, isFalse);
      expect(h.api.contextReads, 1);
    },
  );

  test('a fresh proof cannot finalize an expired guest claim', () async {
    var now = _expiry.subtract(const Duration(seconds: 30));
    final h = await _challengeHarness(guest: true, now: () => now);
    addTearDown(h.close);
    await h.controller.solveSecurityChallenge(
      title: 'Security',
      cancelLabel: 'Cancel',
    );
    expect(h.controller.state.challengeExpiresAt!.isAfter(_expiry), isTrue);
    now = _expiry;
    await h.controller.completeProfile(
      countryCode: 'FR',
      termsAccepted: true,
      privacyAccepted: true,
    );
    expect(h.api.challengeTokens, [null]);
    expect(h.controller.state.messageKey, 'google.expired');
    expect(h.controller.state.challengeExpiresAt, isNull);
    expect(h.controller.state.securityChallengeRequired, isFalse);
    expect(h.controller.state.context, isNull);
    expect(h.controller.state.block, isNull);
    expect(h.store.payload, isNotNull);
    expect(await h.controller.cancel(), isTrue);
    expect(h.store.payload, isNull);
  });

  for (final cancelled in [false, true]) {
    test(
      'expiry during a challenge ignores a late ${cancelled ? 'cancellation' : 'proof'}',
      () async {
        var now = _expiry.subtract(const Duration(seconds: 30));
        final h = await _challengeHarness(now: () => now);
        addTearDown(h.close);
        final response = Completer<SecurityChallengeResult>();
        h.securityGateway.action = (_) => response.future;
        final solving = h.controller.solveSecurityChallenge(
          title: 'Security',
          cancelLabel: 'Cancel',
        );
        await _until(() => h.securityGateway.requestIds.isNotEmpty);
        final id = h.securityGateway.requestIds.single;
        now = _expiry;
        h.controller.expireSecurityChallenge();
        expect(h.securityGateway.cancelled, [id]);
        if (cancelled) {
          response.completeError(SecurityChallengeException('cancelled'));
        } else {
          response.complete(
            SecurityChallengeResult(requestId: id, token: 'late-proof-fixture'),
          );
        }
        await solving;
        expect(h.controller.isBusy, isFalse);
        expect(h.controller.state.messageKey, 'google.expired');
        expect(h.controller.state.challengeExpiresAt, isNull);
        expect(h.controller.state.securityChallengeRequired, isFalse);
        expect(h.controller.state.block, isNull);
        expect(h.api.challengeTokens, [null]);
        expect(h.controller.canResume, isFalse);
      },
    );
  }

  test('late security callback cannot authorize after cancellation', () async {
    final h = await _challengeHarness();
    addTearDown(h.close);
    final response = Completer<SecurityChallengeResult>();
    h.securityGateway.action = (_) => response.future;
    final solving = h.controller.solveSecurityChallenge(
      title: 'Security',
      cancelLabel: 'Cancel',
    );
    await _until(() => h.securityGateway.requestIds.isNotEmpty);
    final id = h.securityGateway.requestIds.single;
    final cancelling = h.controller.cancel();
    response.complete(
      SecurityChallengeResult(requestId: id, token: 'late-proof-fixture'),
    );
    await solving;
    expect(await cancelling, isTrue);
    expect(h.securityGateway.cancelled, [id]);
    expect(h.controller.state.challengeExpiresAt, isNull);
    expect(h.api.challengeTokens, [null]);
    expect(h.store.payload, isNull);
    expect(h.admissions, 0);
  });

  test(
    'mismatched request and changed identity cannot admit security callbacks',
    () async {
      final h = await _challengeHarness();
      addTearDown(h.close);
      h.securityGateway.action = (_) async => const SecurityChallengeResult(
        requestId: 'other-request-fixture',
        token: 'wrong-owner-proof',
      );
      await h.controller.solveSecurityChallenge(
        title: 'Security',
        cancelLabel: 'Cancel',
      );
      expect(h.controller.state.messageKey, 'google.challengeFailed');
      expect(h.controller.state.challengeExpiresAt, isNull);
      h.securityGateway.action = (id) async {
        h.identityCurrent = false;
        return SecurityChallengeResult(
          requestId: id,
          token: 'changed-identity-proof',
        );
      };
      await h.controller.solveSecurityChallenge(
        title: 'Security',
        cancelLabel: 'Cancel',
      );
      expect(h.controller.state.messageKey, 'google.accountChanged');
      expect(h.controller.state.challengeExpiresAt, isNull);
      expect(h.api.challengeTokens, [null]);
    },
  );

  for (final code in ['cancelled', 'unavailable', 'provider_error']) {
    test('security $code keeps the same intent without submitting', () async {
      final h = await _challengeHarness();
      addTearDown(h.close);
      final saved = h.store.payload;
      h.securityGateway.action = (_) async =>
          throw SecurityChallengeException(code);
      await h.controller.solveSecurityChallenge(
        title: 'Security',
        cancelLabel: 'Cancel',
      );
      expect(h.controller.state.block, GoogleAuthBlock.securityChallenge);
      expect(h.controller.state.challengeExpiresAt, isNull);
      expect(h.store.payload, saved);
      expect(h.api.challengeTokens, [null]);
      expect(h.admissions, 0);
    });
  }

  test(
    'security resolution respects server Retry-After and intent mismatch',
    () async {
      var now = DateTime.utc(2026, 10, 19);
      final h = await _challengeHarness(guest: true, now: () => now);
      addTearDown(h.close);
      h.api.claimFailure = const ApiException(
        statusCode: 503,
        errorCode: 'turnstile_unavailable',
        retryAfterSeconds: 30,
      );
      // Existing required challenge prevents unchanged finalization; simulate its
      // resolution before a provider outage on the next manual submission.
      await h.controller.solveSecurityChallenge(
        title: 'Security',
        cancelLabel: 'Cancel',
      );
      await h.controller.completeProfile(
        countryCode: 'FR',
        termsAccepted: true,
        privacyAccepted: true,
      );
      await h.controller.solveSecurityChallenge(
        title: 'Security',
        cancelLabel: 'Cancel',
      );
      expect(h.securityGateway.requestIds, hasLength(1));
      now = now.add(const Duration(seconds: 30));
      await h.controller.solveSecurityChallenge(
        title: 'Security',
        cancelLabel: 'Cancel',
      );
      expect(h.securityGateway.requestIds, hasLength(2));
      await h.controller.begin(GoogleAuthPurpose.authenticate);
      await h.controller.solveSecurityChallenge(
        title: 'Security',
        cancelLabel: 'Cancel',
      );
      expect(h.securityGateway.requestIds, hasLength(2));
      expect(h.controller.state.block, GoogleAuthBlock.intentMismatch);
    },
  );
  test('unexpected Turnstile on linking never becomes registration', () async {
    final h = _Harness();
    addTearDown(h.close);
    h.api.continuationStatus = 'link_required';
    await h.controller.begin(GoogleAuthPurpose.authenticate);
    h.api.linkFailure = const ApiException(
      statusCode: 403,
      errorCode: 'turnstile_required',
    );
    await h.controller.linkWithPassword('fixture-password');
    await h.controller.solveSecurityChallenge(
      title: 'Security',
      cancelLabel: 'Cancel',
    );
    await h.controller.completeProfile(
      countryCode: 'FR',
      termsAccepted: true,
      privacyAccepted: true,
    );
    expect(h.controller.state.messageKey, 'google.invalidResponse');
    expect(h.securityGateway.requestIds, isEmpty);
    expect(h.api.registrations, 0);
    expect(h.api.claims, 0);
    expect(h.admissions, 0);
  });

  test(
    'disposal invalidates a pending security result without persisting its token',
    () async {
      final h = await _challengeHarness();
      final response = Completer<SecurityChallengeResult>();
      h.securityGateway.action = (_) => response.future;
      final solving = h.controller.solveSecurityChallenge(
        title: 'Security',
        cancelLabel: 'Cancel',
      );
      await _until(() => h.securityGateway.requestIds.isNotEmpty);
      final id = h.securityGateway.requestIds.single;
      h.close();
      response.complete(
        SecurityChallengeResult(requestId: id, token: 'disposed-proof-fixture'),
      );
      await solving;
      expect(h.securityGateway.cancelled, [id]);
      expect(h.controller.state.challengeExpiresAt, isNull);
      expect(h.store.writes.join(), isNot(contains('disposed-proof-fixture')));
      expect(h.api.challengeTokens, [null]);
    },
  );
}

Future<_Harness> _challengeHarness({
  bool guest = false,
  DateTime Function()? now,
}) async {
  final h = _Harness(guest: guest, now: now);
  await h.controller.begin(
    guest ? GoogleAuthPurpose.claim : GoogleAuthPurpose.authenticate,
  );
  const required = ApiException(
    statusCode: 403,
    errorCode: 'turnstile_required',
  );
  if (guest) {
    h.api.claimFailure = required;
  } else {
    h.api.registrationFailure = required;
  }
  await h.controller.completeProfile(
    countryCode: 'FR',
    termsAccepted: true,
    privacyAccepted: true,
  );
  h.api.claimFailure = null;
  h.api.registrationFailure = null;
  return h;
}

Future<void> _until(bool Function() ready) async {
  for (var i = 0; i < 30 && !ready(); i++) {
    await Future<void>.delayed(Duration.zero);
  }
  expect(ready(), isTrue);
}

class _Harness {
  _Harness({
    bool guest = false,
    DateTime Function()? now,
    GoogleNetworkMessage? networkMessage,
    GoogleApiResend? resend,
  }) {
    final identity = GoogleIdentitySnapshot(
      userId: guest ? 'guest-fixture' : null,
      accessToken: guest ? 'guest-bearer-fixture' : null,
      isGuest: guest,
    );
    api.purpose = guest ? 'claim' : 'authenticate';
    controller = GoogleAuthController(
      api: api,
      gateway: gateway,
      pendingStore: store,
      challengeGateway: securityGateway,
      now: now,
      networkMessage: networkMessage,
      resend: resend,
      identity: () => identity,
      identityMatches: (_) => identityCurrent,
      admitSession: (result, before, isCurrent) async {
        expect(isCurrent(), isTrue);
        expect(result.session.accessToken, 'final-fuze-fixture');
        admissions++;
        return true;
      },
      admitClaim: (before, isCurrent) async {
        if (claimRead != null) return claimRead!();
        if (claimReadFailure != null) throw claimReadFailure!;
        expect(before.userId, 'guest-fixture');
        expect(before.accessToken, 'guest-bearer-fixture');
        return isCurrent() && claimed;
      },
    );
  }
  final api = _Api();
  final gateway = _Gateway();
  final store = _Store();
  final securityGateway = _SecurityGateway();
  late final GoogleAuthController controller;
  bool claimed = false;
  bool identityCurrent = true;
  Object? claimReadFailure;
  Future<bool> Function()? claimRead;
  int admissions = 0;
  void close() => controller.dispose();
}

class _Store implements GooglePendingAuthStore {
  String? payload;
  bool failWrite = false;
  int? failWriteNumber;
  int writeCalls = 0;
  bool failClear = false;
  final writes = <String>[];
  @override
  Future<String?> readPendingAuthentication() async => payload;
  @override
  Future<void> writePendingAuthentication(String value) async {
    writeCalls++;
    if (failWrite || writeCalls == failWriteNumber) {
      throw GoogleCredentialException('secure_storage_failed');
    }
    writes.add(value);
    payload = value;
  }

  @override
  Future<void> clearPendingAuthentication() async {
    if (failClear) throw GoogleCredentialException('secure_storage_failed');
    payload = null;
  }
}

class _Gateway implements GoogleCredentialGateway {
  bool supported = true;
  int capabilityCalls = 0;
  int selections = 0;
  String? nonce;
  String? clientId;
  void Function()? beforeSelection;
  Future<GoogleCredentialResult>? selection;
  @override
  Future<GoogleCredentialCapabilities> getCapabilities() async {
    capabilityCalls++;
    return GoogleCredentialCapabilities(supported: supported);
  }

  @override
  Future<GoogleCredentialResult> signIn({
    required String requestId,
    required String serverClientId,
    required String nonce,
  }) async {
    this.nonce = nonce;
    clientId = serverClientId;
    beforeSelection?.call();
    selections++;
    return selection ??
        GoogleCredentialResult(
          requestId: requestId,
          idToken: 'google-jwt-fixture',
        );
  }

  @override
  Future<void> cancelSignIn({required String requestId}) async {}
  @override
  Future<void> clearCredentialState() async {}
}

class _Api implements GoogleAuthApiRepository {
  String purpose = 'authenticate';
  int created = 0;
  int registrations = 0;
  int claims = 0;
  int cancellations = 0;
  int contextReads = 0;
  int linkCalls = 0;
  int emailRequests = 0;
  String? continuationStatus;
  String? challengeToken;
  String? cancelChallengeId;
  String? inspectedTicket;
  final credentials = <String>[];
  final challengeTokens = <String?>[];
  Object? verifyFailure;
  Object? registrationFailure;
  Object? claimFailure;
  Object? cancelFailure;
  Object? linkFailure;
  Object? challengeFailure;
  Object? contextFailure;
  Completer<void>? emailReply;
  GoogleAuthResult? verifyResult;
  Future<GoogleAuthResult>? verifyResponse;
  Future<GoogleAuthChallenge>? challengeResponse;
  @override
  Future<GoogleBrowserContext> createGoogleBrowserContext({
    String? token,
    String? browserContextToken,
  }) async => _browser;
  @override
  Future<GoogleAuthChallenge> createGoogleChallenge({
    required GoogleBrowserContext browserContext,
    required String purpose,
    String? token,
  }) async {
    created++;
    challengeToken = token;
    if (challengeFailure != null) throw challengeFailure!;
    return challengeResponse ?? _challenge;
  }

  @override
  Future<GoogleAuthResult> verifyGoogleCredential({
    required GoogleBrowserContext browserContext,
    required String contextToken,
    required String challengeId,
    required String credential,
  }) async {
    credentials.add(credential);
    if (verifyFailure != null) throw verifyFailure!;
    return verifyResponse ??
        verifyResult ??
        GoogleContinuationResult(
          status:
              continuationStatus ??
              (purpose == 'claim'
                  ? 'guest_claim_required'
                  : 'registration_required'),
          contextToken: 'rotated-ticket-fixture',
          expiresAt: _expiry,
        );
  }

  @override
  Future<GoogleAuthContext> getGoogleContext({
    required GoogleBrowserContext browserContext,
    required String contextToken,
  }) async {
    contextReads++;
    inspectedTicket = contextToken;
    if (contextFailure != null) throw contextFailure!;
    return GoogleAuthContext(
      status:
          continuationStatus ??
          (purpose == 'claim'
              ? 'guest_claim_required'
              : 'registration_required'),
      purpose: purpose,
      expiresAt: _expiry,
      email: 'identity@example.test',
    );
  }

  @override
  Future<GoogleAuthenticatedResult> registerGoogleAccount({
    required GoogleBrowserContext browserContext,
    required String contextToken,
    required String countryCode,
    required bool termsAccepted,
    required bool privacyAccepted,
    String? turnstileToken,
  }) async {
    registrations++;
    challengeTokens.add(turnstileToken);
    if (registrationFailure != null) throw registrationFailure!;
    return _authenticated;
  }

  @override
  Future<GoogleGuestClaimResult> claimGuestWithGoogle({
    required GoogleBrowserContext browserContext,
    required String contextToken,
    required String countryCode,
    required bool termsAccepted,
    required bool privacyAccepted,
    String? turnstileToken,
  }) async {
    claims++;
    challengeTokens.add(turnstileToken);
    if (claimFailure != null) throw claimFailure!;
    return const GoogleGuestClaimResult(
      userId: 'guest-fixture',
      identityKind: 'registered',
      emailVerified: true,
      verificationEmailSent: false,
    );
  }

  @override
  Future<void> cancelGoogleAuth({
    required GoogleBrowserContext browserContext,
    required String contextToken,
    String? challengeId,
  }) async {
    cancellations++;
    cancelChallengeId = challengeId;
    if (cancelFailure != null) throw cancelFailure!;
  }

  @override
  Future<GoogleAuthenticatedResult> linkGoogleWithPassword({
    required GoogleBrowserContext browserContext,
    required String contextToken,
    required String currentPassword,
  }) async {
    linkCalls++;
    if (linkFailure != null) throw linkFailure!;
    return _authenticated;
  }

  @override
  Future<GoogleAuthenticatedResult> confirmGoogleLinkEmail({
    required GoogleBrowserContext browserContext,
    required String contextToken,
    required String code,
  }) async {
    linkCalls++;
    if (linkFailure != null) throw linkFailure!;
    return _authenticated;
  }

  @override
  Future<void> requestGoogleLinkEmail({
    required GoogleBrowserContext browserContext,
    required String contextToken,
  }) async {
    emailRequests++;
    await emailReply?.future;
  }

  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

class _SecurityGateway implements SecurityChallengeGateway {
  final requestIds = <String>[];
  final cancelled = <String>[];
  Future<SecurityChallengeResult> Function(String)? action;
  @override
  Future<SecurityChallengeResult> solve({
    required String requestId,
    required String title,
    required String cancelLabel,
  }) async {
    requestIds.add(requestId);
    return action != null
        ? action!(requestId)
        : SecurityChallengeResult(
            requestId: requestId,
            token: 'security-proof-fixture',
          );
  }

  @override
  Future<void> cancel({required String requestId}) async {
    cancelled.add(requestId);
  }
}

// Regressions adapted from reaudit-20261028/checks/08; no live provider.
/// The phone's network, not Google, keeps the API from answering (stealth
/// contract §3.3).
void _phoneNetworkTests() {
  group('the phone network', () {
    test('an API that cannot be reached says what the network shows', () async {
      final probed = <Object>[];
      final h = _Harness(
        networkMessage: (error) {
          probed.add(error);
          return Future<String?>.value('network.offline');
        },
      );
      addTearDown(h.close);
      h.api.challengeFailure = const ApiNetworkException(stage: 'dns');
      await h.controller.begin(GoogleAuthPurpose.authenticate);
      await pumpEventQueue();
      expect(probed, <Object>[h.api.challengeFailure!]);
      expect(h.controller.state.step, GoogleAuthStep.failure);
      expect(h.controller.state.messageKey, 'network.offline');
      expect(h.gateway.selections, 0);
    });

    test('Google stays unavailable when the network cannot say more', () async {
      for (final GoogleNetworkMessage probe in <GoogleNetworkMessage>[
        (_) => null,
        (_) => Future<String?>.value(),
        (_) => Future<String?>.error(StateError('probe')),
      ]) {
        final h = _Harness(networkMessage: probe);
        h.api.challengeFailure = const ApiNetworkException(stage: 'dns');
        await h.controller.begin(GoogleAuthPurpose.authenticate);
        await pumpEventQueue();
        expect(h.controller.state.messageKey, 'google.unavailable');
        h.close();
      }
    });

    test('a later state is never replaced by a late answer', () async {
      final answer = Completer<String?>();
      final h = _Harness(networkMessage: (_) => answer.future);
      addTearDown(h.close);
      h.api.challengeFailure = const ApiNetworkException(stage: 'dns');
      await h.controller.begin(GoogleAuthPurpose.authenticate);
      expect(h.controller.state.messageKey, 'google.unavailable');
      h.gateway.supported = false;
      h.api.challengeFailure = null;
      await h.controller.begin(GoogleAuthPurpose.authenticate);
      final GoogleAuthState later = h.controller.state;
      answer.complete('network.offline');
      await pumpEventQueue();
      expect(h.controller.state, same(later));
    });

    test(
      'the network answer keeps a delay only while it is in force',
      () async {
        for (final (int waited, Matcher delay) in <(int, Matcher)>[
          (10, isNotNull),
          (60, isNull),
        ]) {
          DateTime clock = DateTime.utc(2026, 12, 30);
          final answer = Completer<String?>();
          final h = _Harness(
            now: () => clock,
            networkMessage: (_) => answer.future,
          );
          h.api.challengeFailure = const ApiException(
            statusCode: 503,
            errorCode: 'service_unavailable',
            retryAfterSeconds: 60,
          );
          await h.controller.begin(GoogleAuthPurpose.authenticate);
          expect(h.controller.state.messageKey, 'google.unavailable');
          clock = clock.add(Duration(seconds: waited));
          answer.complete('network.offline');
          await pumpEventQueue();
          expect(h.controller.state.step, GoogleAuthStep.failure);
          expect(h.controller.state.messageKey, 'network.offline');
          expect(h.controller.state.retryAfter, delay, reason: '$waited s');
          h.close();
        }
      },
    );

    test('an uncertain intent keeps its own message', () async {
      final probed = <Object>[];
      final h = _Harness(
        networkMessage: (error) {
          probed.add(error);
          return Future<String?>.value('network.offline');
        },
      );
      addTearDown(h.close);
      h.api.registrationFailure = const ApiNetworkException();
      await h.controller.begin(GoogleAuthPurpose.authenticate);
      await h.controller.completeProfile(
        countryCode: 'BE',
        termsAccepted: true,
        privacyAccepted: true,
      );
      await pumpEventQueue();
      expect(h.controller.state.step, GoogleAuthStep.uncertain);
      expect(h.controller.state.messageKey, 'google.uncertain');
      expect(probed, isEmpty);

      // Its Google proof lost, an intent is retained but cannot be checked.
      expect(await h.controller.cancel(), isTrue);
      h.api.verifyFailure = const ApiNetworkException();
      await h.controller.begin(GoogleAuthPurpose.authenticate);
      await pumpEventQueue();
      expect(h.controller.state.step, GoogleAuthStep.uncertain);
      expect(h.controller.state.messageKey, 'google.error');
      expect(probed, isEmpty);
    });
  });
}

/// A refusal is an answer: it says what to do, and only an attempt whose
/// result is not known, or which can go on, is offered to be checked.
void _serverRefusalTests() {
  // Status, code, message, and what the attempt becomes.
  const answers = <(int, String, String, GoogleAuthStep?, bool)>[
    (409, 'guest_claim_pending', 'notice.claimPending', null, false),
    (409, 'guest_checkout_pending', 'notice.checkoutPending', null, false),
    (409, 'country_required', 'google.invalidRegistration', _form, true),
    (400, 'invalid_registration', 'google.invalidRegistration', _form, true),
    (409, 'google_identity_conflict', 'google.conflict', _form, true),
    (409, 'account_context_changed', 'google.accountChanged', null, false),
    (409, 'account_login_required', 'google.accountChanged', null, false),
    (410, 'google_context_expired', 'google.expired', null, false),
    (409, 'google_context_consumed', 'google.error', null, false),
    (401, 'google_invalid_identity', 'google.error', null, false),
    (400, 'api_error', 'google.error', null, false),
    (409, 'api_error', 'google.error', null, false),
    (429, 'rate_limited', 'notice.tooManyAttempts', _form, true),
    (503, 'google_unavailable', 'google.unavailable', null, true),
    // Nothing tells whether the account was created.
    (408, 'api_error', 'google.uncertain', null, true),
    (500, 'api_error', 'google.uncertain', null, true),
    (504, 'api_error', 'google.uncertain', null, true),
  ];
  for (final purpose in [
    GoogleAuthPurpose.authenticate,
    GoogleAuthPurpose.claim,
  ]) {
    for (final (status, code, message, step, resumable) in answers) {
      test('$status $code to a ${purpose.name} says "$message"', () async {
        final claim = purpose == GoogleAuthPurpose.claim;
        final h = _Harness(guest: claim);
        addTearDown(h.close);
        final failure = ApiException(statusCode: status, errorCode: code);
        h.api
          ..registrationFailure = failure
          ..claimFailure = failure;
        await h.controller.begin(purpose);
        await h.controller.completeProfile(
          countryCode: 'FR',
          termsAccepted: true,
          privacyAccepted: true,
        );
        expect(h.controller.state.messageKey, message);
        expect(
          h.controller.state.step,
          step != _form
              ? GoogleAuthStep.uncertain
              : claim
              ? GoogleAuthStep.guestClaimRequired
              : GoogleAuthStep.registrationRequired,
        );
        expect(h.controller.canResume, resumable);

        // Whatever it was, another attempt can start.
        h.api
          ..registrationFailure = null
          ..claimFailure = null;
        expect(await h.controller.cancel(), isTrue);
        await h.controller.begin(purpose);
        expect(h.controller.canResume, isTrue);
        expect(h.controller.state.messageKey, isNull);
      });
    }
  }

  for (final (code, message, readFailure) in [
    (
      'guest_checkout_pending',
      'notice.checkoutPending',
      const ApiNetworkException(),
    ),
    (
      'guest_claim_pending',
      'notice.claimPending',
      const ApiException(
        statusCode: 503,
        errorCode: 'server_error',
        retryAfterSeconds: 30,
      ),
    ),
  ]) {
    test('$code survives an unavailable guest profile', () async {
      final now = DateTime.utc(2026, 12, 28);
      final h = _Harness(guest: true, now: () => now);
      addTearDown(h.close);
      await h.controller.begin(GoogleAuthPurpose.claim);
      h.api.claimFailure = ApiException(statusCode: 409, errorCode: code);
      h.claimReadFailure = readFailure;
      await h.controller.completeProfile(
        countryCode: 'FR',
        termsAccepted: true,
        privacyAccepted: true,
      );
      expect(h.controller.state.messageKey, message);
      if (readFailure.retryAfterSeconds case final int seconds) {
        expect(
          h.controller.state.retryAfter,
          now.add(Duration(seconds: seconds)),
        );
      }
      expect(h.controller.canResume, isFalse);
      expect(h.api.claims, 1);
      expect(h.controller.hasPendingIntent, isTrue);
    });
  }

  // Only a server which holds nothing any more has nothing to cancel.
  for (final (status, code, _, _, _) in answers) {
    final settled = const {
      'google_context_expired',
      'google_context_consumed',
      'google_invalid_identity',
    }.contains(code);
    test('$status $code to a cancellation '
        '${settled ? 'ends the attempt' : 'keeps the ticket'}', () async {
      final h = _Harness();
      addTearDown(h.close);
      await h.controller.begin(GoogleAuthPurpose.authenticate);
      h.api.cancelFailure = ApiException(statusCode: status, errorCode: code);
      expect(await h.controller.cancel(), settled);
      expect(h.controller.hasPendingIntent, !settled);
      expect(h.store.payload, settled ? isNull : isNotNull);
      h.api.cancelFailure = null;
      expect(await h.controller.cancel(), isTrue);
      expect(h.store.payload, isNull);
    });
  }

  // Android checks the stored ticket on each write and read
  // (GooglePendingAuthStorageTest); this is the typed reading of what it gives.
  test('a stored ticket outside its schema is dropped unused', () async {
    const ticket = <String, Object?>{
      'version': 1,
      'request_id': 'request-fixture',
      'purpose': 'authenticate',
      'stage': 'continuation',
      'ticket': 'private-api-ticket-fixture',
      'context': 'private-browser-context-fixture',
      'expires_at': '2099-01-01T00:00:00Z',
      'generation': 1,
      'challenge_id': 'challenge-fixture',
    };
    final valid = _Harness();
    addTearDown(valid.close);
    valid.store.payload = jsonEncode(ticket);
    await valid.controller.begin(GoogleAuthPurpose.authenticate);
    expect(valid.api.contextReads, 1);
    expect(valid.store.payload, isNotNull);

    for (final payload in <String>[
      for (final overrides in <Map<String, Object?>>[
        for (final key in const <String>[
          'idToken',
          'id_token',
          'credential',
          'jwt',
          'email',
          'name',
          'nonce',
        ])
          {key: 'fixture.header.signature'},
        {
          'context': {'email': 'person@example.test'},
        },
        {'version': '1'},
        {'purpose': 'purchase'},
        {'stage': 'authenticated'},
        {'generation': 0},
        {'generation': 1.5},
        {'ticket': 't' * 8193},
        {'ticket': 'private\nticket'},
        {'user_id': null},
      ])
        jsonEncode({...ticket, ...overrides}),
      '${' ' * 16384}${jsonEncode(ticket)}',
      '{private-corrupt-fixture}',
    ]) {
      final h = _Harness();
      addTearDown(h.close);
      h.store.payload = payload;
      await h.controller.begin(GoogleAuthPurpose.authenticate);
      expect(h.controller.state.messageKey, 'google.error', reason: payload);
      expect(h.controller.hasPendingIntent, isFalse, reason: payload);
      expect(h.store.payload, isNull, reason: payload);
      expect(h.api.contextReads, 0, reason: payload);
      expect(h.gateway.selections, 0, reason: payload);
    }
  });

  // The server forgets an attempt 24 h after its expiry: the app, closed in the
  // middle of one and opened again days later, must not stay locked on it.
  test('a ticket the server has forgotten does not lock Google', () async {
    final h = _Harness(now: () => DateTime.utc(2026, 12, 26, 12));
    addTearDown(h.close);
    h.store.payload = jsonEncode(<String, Object?>{
      'version': 1,
      'request_id': 'req-forgotten',
      'purpose': 'authenticate',
      'stage': 'continuation',
      'ticket': 'gct_forgotten',
      'context': 'bct_forgotten',
      'expires_at': '2026-12-24T12:00:00.000Z',
      'generation': 1,
      'challenge_id': 'challenge-forgotten',
    });
    h.api.cancelFailure = const ApiException(
      statusCode: 401,
      errorCode: 'google_invalid_identity',
    );
    await h.controller.begin(GoogleAuthPurpose.authenticate);
    expect(h.controller.state.messageKey, 'google.expired');
    expect(await h.controller.cancel(), isTrue);
    expect(h.store.payload, isNull);
    h.api.cancelFailure = null;
    await h.controller.begin(GoogleAuthPurpose.authenticate);
    expect(h.api.created, 1);
    expect(h.controller.state.step, GoogleAuthStep.registrationRequired);
  });
}

const _form = GoogleAuthStep.registrationRequired;

void _claimRetryCorrectionTests() {
  group('claim retry correction 2026-10-28', () {
    for (final readFailure in <ApiFailure>[
      const ApiNetworkException(code: 'network_timeout'),
      const ApiException(statusCode: 401, errorCode: 'unauthorized'),
    ]) {
      test(
        'claim429 survives ${readFailure.code} reconciliation and blocks until exact expiry',
        () async {
          var now = DateTime.utc(2026, 10, 28, 12);
          final h = _Harness(guest: true, now: () => now);
          addTearDown(h.close);
          await h.controller.begin(GoogleAuthPurpose.claim);
          h.api.claimFailure = const ApiException(
            statusCode: 429,
            errorCode: 'rate_limited',
            retryAfterSeconds: 120,
          );
          h.claimReadFailure = readFailure;
          Future<void> submit() => h.controller.completeProfile(
            countryCode: 'FR',
            termsAccepted: true,
            privacyAccepted: true,
          );
          await submit();
          final deadline = now.add(const Duration(seconds: 120));
          expect(h.controller.state.retryAfter, deadline);
          expect(h.controller.state.step, GoogleAuthStep.uncertain);
          expect(h.controller.state.messageKey, 'google.uncertain');
          h.claimReadFailure = null;
          await h.controller.resume();
          expect(h.controller.state.step, GoogleAuthStep.guestClaimRequired);
          await submit();
          expect(h.api.claims, 1);
          now = deadline.subtract(const Duration(microseconds: 1));
          await submit();
          expect(h.api.claims, 1);
          now = deadline;
          h.claimed = true;
          h.api.claimFailure = null;
          await submit();
          expect(h.api.claims, 2);
          expect(h.controller.state.step, GoogleAuthStep.authenticated);
          expect(h.controller.state.retryAfter, isNull);
          expect(h.store.payload, isNull);
        },
      );
    }

    for (final readThrows in [false, true]) {
      test(
        'claim429 deadline starts before a delayed reconciliation throws=$readThrows',
        () async {
          var now = DateTime.utc(2026, 10, 28, 12);
          final deadline = now.add(const Duration(seconds: 120));
          final h = _Harness(guest: true, now: () => now);
          addTearDown(h.close);
          await h.controller.begin(GoogleAuthPurpose.claim);
          h.api.claimFailure = const ApiException(
            statusCode: 429,
            errorCode: 'rate_limited',
            retryAfterSeconds: 120,
          );
          final entered = Completer<void>();
          final reply = Completer<bool>();
          h.claimRead = () {
            entered.complete();
            return reply.future;
          };
          final submitting = h.controller.completeProfile(
            countryCode: 'FR',
            termsAccepted: true,
            privacyAccepted: true,
          );
          await entered.future;
          now = now.add(const Duration(seconds: 30));
          if (readThrows) {
            reply.completeError(
              const ApiNetworkException(code: 'network_timeout'),
            );
          } else {
            reply.complete(false);
          }
          await submitting;
          expect(h.controller.state.retryAfter, deadline);
          expect(
            h.controller.state.messageKey,
            readThrows ? 'google.uncertain' : 'google.rateLimited',
          );
          expect(h.api.claims, 1);
        },
      );
    }

    // H-RA-A08-01-03: each order is pinned, so a "last deadline wins" rule
    // fails at least one of these cases.
    for (final (first, second) in [(120, 10), (10, 120), (120, 120)]) {
      test(
        'claim429 $first s then reconciliation 429 $second s keeps the longest deadline',
        () async {
          var now = DateTime.utc(2026, 10, 28, 12);
          final h = _Harness(guest: true, now: () => now);
          addTearDown(h.close);
          await h.controller.begin(GoogleAuthPurpose.claim);
          h.api.claimFailure = ApiException(
            statusCode: 429,
            errorCode: 'rate_limited',
            retryAfterSeconds: first,
          );
          h.claimReadFailure = ApiException(
            statusCode: 429,
            errorCode: 'rate_limited',
            retryAfterSeconds: second,
          );
          Future<void> submit() => h.controller.completeProfile(
            countryCode: 'FR',
            termsAccepted: true,
            privacyAccepted: true,
          );
          await submit();
          final shorter = now.add(Duration(seconds: min(first, second)));
          final longest = now.add(Duration(seconds: max(first, second)));
          expect(h.controller.state.retryAfter, longest);
          h.claimReadFailure = null;
          await h.controller.resume();
          expect(h.controller.state.retryAfter, longest);
          now = shorter;
          if (shorter != longest) {
            await submit();
            expect(h.api.claims, 1);
            now = longest.subtract(const Duration(microseconds: 1));
            await submit();
            expect(h.api.claims, 1);
          }
          now = longest;
          h.claimed = true;
          h.api.claimFailure = null;
          await submit();
          expect(h.api.claims, 2);
          expect(h.controller.state.step, GoogleAuthStep.authenticated);
        },
      );
    }

    test(
      'a longer reconciliation RetryAfter extends the original deadline',
      () async {
        final now = DateTime.utc(2026, 10, 28, 12);
        final h = _Harness(guest: true, now: () => now);
        addTearDown(h.close);
        await h.controller.begin(GoogleAuthPurpose.claim);
        h.api.claimFailure = const ApiException(
          statusCode: 429,
          errorCode: 'rate_limited',
          retryAfterSeconds: 120,
        );
        h.claimReadFailure = const ApiException(
          statusCode: 429,
          errorCode: 'rate_limited',
          retryAfterSeconds: 300,
        );
        await h.controller.completeProfile(
          countryCode: 'FR',
          termsAccepted: true,
          privacyAccepted: true,
        );
        expect(
          h.controller.state.retryAfter,
          now.add(const Duration(seconds: 300)),
        );
      },
    );

    test(
      'successful reconciliation still recovers a claim despite its failed response',
      () async {
        final now = DateTime.utc(2026, 10, 28, 12);
        final h = _Harness(guest: true, now: () => now);
        addTearDown(h.close);
        await h.controller.begin(GoogleAuthPurpose.claim);
        h.api.claimFailure = const ApiException(
          statusCode: 429,
          errorCode: 'rate_limited',
          retryAfterSeconds: 120,
        );
        h.claimed = true;
        await h.controller.completeProfile(
          countryCode: 'FR',
          termsAccepted: true,
          privacyAccepted: true,
        );
        expect(h.api.claims, 1);
        expect(h.controller.state.step, GoogleAuthStep.authenticated);
        expect(h.controller.state.retryAfter, isNull);
        expect(h.store.payload, isNull);
        expect(h.admissions, 0);
      },
    );
  });
}

/// A ticket that resume() loads from the store is anchored to the session of
/// that moment, as in a new process and as when Cancel loads it, never to the
/// anchor of an opening whose read of that ticket a session change aborted.
void _resumedTicketAnchorTests() {
  group('A ticket loaded by resume gets its own anchor', () {
    const first = GoogleIdentitySnapshot(
      userId: 'guest-fixture',
      accessToken: 'guest-bearer-fixture',
      isGuest: true,
    );
    const renewed = GoogleIdentitySnapshot(
      userId: 'guest-fixture',
      accessToken: 'renewed-bearer-fixture',
      isGuest: true,
    );

    /// A guest claim controller over [store]; `renew` replaces the guest
    /// bearer, as the account layer does when it renews it.
    ({
      GoogleAuthController c,
      _Api api,
      List<String?> claimBearers,
      void Function() renew,
    })
    build(_Store store) {
      var session = first;
      final api = _Api()..purpose = 'claim';
      final claimBearers = <String?>[];
      final c = GoogleAuthController(
        api: api,
        gateway: _Gateway(),
        pendingStore: store,
        challengeGateway: _SecurityGateway(),
        identity: () => session,
        identityMatches: (before) => identical(before, session),
        admitClaim: (before, isCurrent) async {
          claimBearers.add(before.accessToken);
          return false;
        },
      );
      addTearDown(c.dispose);
      return (
        c: c,
        api: api,
        claimBearers: claimBearers,
        renew: () => session = renewed,
      );
    }

    test('a bearer renewed while the opening reads a persisted claim does '
        'not make every resume fail', () async {
      final earlier = _Harness(guest: true);
      await earlier.controller.begin(GoogleAuthPurpose.claim);
      earlier.close();
      final h = build(_Store()..payload = earlier.store.payload);
      final opening = h.c.begin(GoogleAuthPurpose.claim);
      // The opening anchored the session and now waits for the store.
      expect(h.c.state.step, GoogleAuthStep.selectingAccount);
      h.renew();
      await opening;
      expect(h.c.state.messageKey, 'google.accountChanged');
      expect(h.c.hasPendingIntent, isFalse);

      await h.c.resume();
      expect(h.claimBearers, ['renewed-bearer-fixture']);
      expect(h.api.inspectedTicket, 'rotated-ticket-fixture');
      expect(h.c.state.step, GoogleAuthStep.guestClaimRequired);
      expect(h.c.hasPendingIntent, isTrue);
    });

    test('control: an intent held in memory keeps the anchor of its '
        'attempt', () async {
      final h = build(_Store());
      await h.c.begin(GoogleAuthPurpose.claim);
      expect(h.c.state.step, GoogleAuthStep.guestClaimRequired);
      h.renew();
      await h.c.resume();
      expect(h.c.state.messageKey, 'google.accountChanged');
      expect(h.claimBearers, isEmpty);
      expect(h.api.contextReads, 1);
      expect(h.c.hasPendingIntent, isTrue);
    });
  });
}

/// The write of a rotated ticket failed, so the disk still holds the ticket
/// of the same intent from before the rotation. Once that intent is settled
/// in this process while its local removal also fails, that older copy is
/// recognised like the rotated one: only its removal is retried.
void _settledRotatedIntentTests() {
  group('A settled intent is recognised from its pre-rotation copy', () {
    test('cancelled: Back and resume ask the server nothing more', () async {
      final h = _Harness();
      addTearDown(h.close);
      h.store.failWriteNumber = 2;
      await h.controller.begin(GoogleAuthPurpose.authenticate);
      expect(h.controller.state.step, GoogleAuthStep.uncertain);
      expect(h.store.payload, contains('initial-ticket-fixture'));
      h.store.failClear = true;
      expect(await h.controller.cancel(), isTrue);
      expect(h.api.cancellations, 1);
      expect(h.api.cancelChallengeId, isNull);
      expect(h.store.payload, contains('initial-ticket-fixture'));

      // The reply to a second cancellation of that intent is unspecified.
      h.api.cancelFailure = const ApiException(
        statusCode: 404,
        errorCode: 'api_error',
      );
      expect(await h.controller.cancel(), isTrue);
      await h.controller.resume();
      expect(h.api.cancellations, 1);
      expect(h.api.contextReads, 0);
      expect(h.controller.state.step, GoogleAuthStep.idle);
      expect(h.controller.hasPendingIntent, isFalse);
      h.store.failClear = false;
      expect(await h.controller.cancel(), isTrue);
      expect(h.store.payload, isNull);
      expect(h.api.cancellations, 1);
    });

    test('admitted: the old claim ticket is not reconciled again', () async {
      final h = _Harness(guest: true);
      addTearDown(h.close);
      var claimReads = 0;
      h.claimRead = () async {
        claimReads++;
        return h.claimed;
      };
      h.store.failWriteNumber = 2;
      await h.controller.begin(GoogleAuthPurpose.claim);
      expect(h.controller.state.step, GoogleAuthStep.uncertain);
      expect(h.store.payload, contains('initial-ticket-fixture'));
      // Back finds the conversion committed through /me.
      h.claimed = true;
      h.store.failClear = true;
      expect(await h.controller.cancel(), isTrue);
      expect(h.controller.state.step, GoogleAuthStep.authenticated);
      expect(claimReads, 1);
      expect(h.store.payload, contains('initial-ticket-fixture'));

      await h.controller.resume();
      expect(claimReads, 1);
      h.store.failClear = false;
      await h.controller.resume();
      expect(h.store.payload, isNull);
      expect(claimReads, 1);
      expect(h.api.cancellations, 0);
      expect(h.api.contextReads, 0);
      expect(h.controller.state.step, GoogleAuthStep.authenticated);
    });
  });
}
