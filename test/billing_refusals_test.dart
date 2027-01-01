// What the subscription screens say when nothing can be bought, or when the
// account could not be read: the message always follows the answer of the
// server, whichever button asked for it.
import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/billing_controller.dart';
import 'package:fuzevpn_android/core/api_exception.dart';
import 'package:fuzevpn_android/core/play_billing.dart';

const _owner = 'opaque-account-a';
const _plan = PlaySubscriptionPlan(
  productId: 'premium',
  basePlanId: 'monthly',
  offerToken: 'synthetic-offer',
  formattedPrice: '4,99 EUR',
  currencyCode: 'EUR',
  billingPeriod: 'P1M',
  priceAmountMicros: 4990000,
);
const _none = BillingSubscription(status: 'inactive', hasAccess: false);

BillingSubscription _subscription(Map<String, Object?> fields) =>
    BillingSubscription.fromJson(<String, dynamic>{
      'status': 'canceled',
      'has_access': false,
      'provider': 'google_play',
      ...fields,
    });

/// Every button that reads the account, and the automatic reading.
final _operations = <String, Future<void> Function(_Fixture)>{
  'the plans': (f) => f.controller.loadPlans(),
  'Refresh': (f) => f.controller.refreshSubscription(),
  'the visit of the account tab': (f) =>
      f.controller.refreshSubscriptionIfStale(),
  'Continue': (f) => f.controller.purchase(_plan),
  'Restore': (f) => f.controller.restorePurchases(),
  'the return to the app': (f) => f.controller.onAppResumed(),
};

const _failures = <(String, Object, String)>[
  (
    'too many requests',
    ApiException(statusCode: 429, errorCode: 'rate_limited'),
    'billing.readError',
  ),
  (
    'a server error',
    ApiException(statusCode: 500, errorCode: 'server_error'),
    'billing.readError',
  ),
  (
    'Google Play out of reach for the server',
    ApiException(statusCode: 503, errorCode: 'google_play_unavailable'),
    'billing.readError',
  ),
  (
    'an account changed meanwhile',
    ApiException(statusCode: 409, errorCode: 'account_changed_concurrently'),
    'billing.readError',
  ),
  (
    'an absent route',
    ApiException(statusCode: 404, errorCode: 'not_found'),
    'billing.readError',
  ),
  ('an unreadable answer', ApiProtocolException(), 'billing.readError'),
  ('no network answer', ApiNetworkException(), 'billing.readError'),
  (
    'an expired access',
    ApiException(statusCode: 401, errorCode: 'unauthorized'),
    'notice.sessionExpired.message',
  ),
];

void main() {
  for (final (name, failure, message) in _failures) {
    for (final MapEntry(key: action, value: run) in _operations.entries) {
      for (final step in _Step.values) {
        test('$name says so ($action, ${step.name})', () async {
          final f = _Fixture()..api.failure = (step, failure);
          addTearDown(f.dispose);
          await f.controller.loadPlans();
          f.controller.messageKey = null;
          await run(f);
          await pumpEventQueue();
          expect(f.controller.messageKey, message);
          expect(f.controller.purchaseBlockedMessageKey, message);
          expect(f.controller.purchaseAllowed, isFalse);
          expect(f.controller.isBusy, isFalse);
          expect(f.gateway.launches, 0);
        });
      }
    }
  }

  group('a purchase the server does not allow', () {
    for (final MapEntry(key: action, value: run) in _operations.entries) {
      test('is not announced as a coming sale ($action)', () async {
        final f = _Fixture()..api.allowed = false;
        addTearDown(f.dispose);
        await f.controller.loadPlans();
        await run(f);
        expect(
          f.controller.purchaseBlockedMessageKey,
          'billing.purchaseRefused',
        );
        // The refusal has its own place: the message only answers the action.
        expect(f.controller.messageKey, switch (action) {
          'Continue' => 'billing.purchaseRefused',
          'Restore' => 'billing.restoreEmpty',
          _ => isNull,
        });
        expect(f.gateway.launches, 0);
      });
    }

    test('is explained when Continue meets the refusal', () async {
      final f = _Fixture();
      addTearDown(f.dispose);
      await f.controller.loadPlans();
      f.api.allowed = false;
      await f.controller.purchase(_plan);
      expect(f.controller.messageKey, 'billing.purchaseRefused');
      expect(f.gateway.launches, 0);
    });
  });

  group('a Play subscription on hold or paused, on a device whose Play '
      'account does not hold it', () {
    // What the server projects from Google's ON_HOLD and PAUSED states.
    final held = _subscription({
      'cancel_at_period_end': false,
      'expires_at': '2026-12-20T00:00:00Z',
    });

    for (final MapEntry(key: action, value: run) in _operations.entries) {
      test('asks to settle it in Google Play ($action)', () async {
        final f = _Fixture()
          ..api.server = held
          ..api.allowed = false;
        addTearDown(f.dispose);
        await f.controller.loadPlans();
        // This Play account holds no receipt.
        await f.controller.restorePurchases();
        await run(f);
        expect(
          f.controller.purchaseBlockedMessageKey,
          BillingController.playPaymentIssueMessageKey,
        );
        expect(f.controller.playCheckoutBlock, PlayCheckoutBlock.paymentIssue);
        expect(f.controller.canManagePlaySubscription, isTrue);
        expect(f.gateway.launches, 0);
      });
    }

    test('no longer does once the server allows a purchase', () async {
      final f = _Fixture()..api.server = held;
      addTearDown(f.dispose);
      await f.controller.restorePurchases();
      expect(f.controller.playCheckoutBlock, PlayCheckoutBlock.none);
      expect(f.controller.purchaseAllowed, isTrue);
    });

    for (final (state, fields) in <(String, Map<String, Object?>)>[
      ('cancelled by the user', {'cancel_at_period_end': true}),
      ('expired', {'status': 'expired', 'cancel_at_period_end': false}),
      (
        'managed on the website',
        {'provider': 'sumup', 'cancel_at_period_end': false},
      ),
      // An API that does not send the field says nothing of a hold.
      ('of an unknown renewal', const <String, Object?>{}),
    ]) {
      test('is not taken for one $state', () async {
        final f = _Fixture()
          ..api.server = _subscription(fields)
          ..api.allowed = false;
        addTearDown(f.dispose);
        await f.controller.loadPlans();
        expect(f.controller.playCheckoutBlock, PlayCheckoutBlock.none);
        expect(
          f.controller.purchaseBlockedMessageKey,
          'billing.purchaseRefused',
        );
      });
    }
  });

  group('the catalogue', () {
    for (final (code, message) in const [
      ('unavailable', 'billing.storeUnavailable'),
      ('other_store', 'billing.otherStore'),
      ('network', 'billing.catalogError'),
      ('invalid_response', 'billing.catalogError'),
      ('timeout', 'billing.catalogError'),
    ]) {
      test('says why it is missing ($code)', () async {
        final f = _Fixture()..gateway.plansFailure = PlayBillingException(code);
        addTearDown(f.dispose);
        await f.controller.loadPlans();
        expect(f.controller.messageKey, message);
        expect(f.controller.plans, isEmpty);
      });
    }
  });

  group('Continue with an access already paid for', () {
    for (final (provider, message) in const <(String?, String)>[
      ('google_play', 'billing.playManaged'),
      ('sumup', 'billing.webManaged'),
      ('paypal', 'billing.webManaged'),
      ('nowpayments', 'billing.webManaged'),
      ('a_future_provider', 'billing.webManaged'),
      ('app_store', 'billing.active'),
      ('admin', 'billing.active'),
      (null, 'billing.active'),
    ]) {
      test('says where it is managed ($provider)', () async {
        final f = _Fixture();
        addTearDown(f.dispose);
        await f.controller.loadPlans();
        f.api.server = BillingSubscription(
          status: 'active',
          hasAccess: true,
          provider: provider,
        );
        await f.controller.purchase(_plan);
        expect(f.controller.messageKey, message);
        expect(f.gateway.launches, 0);
      });
    }
  });
}

/// The request that fails.
enum _Step { subscription, context }

class _Fixture {
  _Fixture() {
    controller = BillingController(
      gateway: gateway,
      api: api,
      currentAccount: () => account,
    );
  }

  final api = _Api();
  final gateway = _Gateway();
  BillingAccount? account = BillingAccount(
    userId: 'user-a',
    accessToken: 'session-a',
    scope: Object(),
  );
  late final BillingController controller;
  void dispose() => controller.dispose();
}

class _Api implements BillingApiRepository {
  BillingSubscription server = _none;
  bool allowed = true;
  (_Step, Object)? failure;

  void _answer(_Step step) {
    if (failure case (final failing, final Object error) when failing == step) {
      throw error;
    }
  }

  @override
  Future<BillingSubscription> getSubscription(String token) async {
    _answer(_Step.subscription);
    return server;
  }

  @override
  Future<BillingPurchaseContext> getPurchaseContext(String token) async {
    _answer(_Step.context);
    return BillingPurchaseContext(
      obfuscatedAccountId: _owner,
      purchaseAllowed: allowed,
    );
  }

  @override
  Future<BillingVerification> verifyPurchase({
    required String token,
    required String purchaseToken,
  }) async =>
      BillingVerification(purchaseStatus: 'verified', subscription: server);
}

class _Gateway implements PlayBillingGateway {
  final _events = StreamController<PlayBillingEvent>.broadcast(sync: true);
  PlayBillingException? plansFailure;
  int launches = 0;

  @override
  Stream<PlayBillingEvent> get events => _events.stream;

  @override
  Future<List<PlaySubscriptionPlan>> queryPlans() async =>
      plansFailure == null ? const [_plan] : throw plansFailure!;

  @override
  Future<void> launchSubscription({
    required PlaySubscriptionPlan plan,
    required String obfuscatedAccountId,
  }) async => launches++;

  @override
  Future<List<PlayPurchase>> queryOwnedPurchases() async => const [];

  @override
  Future<void> openSubscriptionManagement() async {}

  @override
  void dispose() => unawaited(_events.close());
}
