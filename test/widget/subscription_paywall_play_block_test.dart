// H-R13-01-01 and A07-billing-02 on the Premium page: a signed-in account
// whose Play account holds a blocking receipt gets one explanation and the
// Play management action, never an enabled purchase that Play refuses.
import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/app_controller.dart';
import 'package:fuzevpn_android/billing_controller.dart';
import 'package:fuzevpn_android/core/api_exception.dart';
import 'package:fuzevpn_android/core/device_profile.dart';
import 'package:fuzevpn_android/core/models.dart';
import 'package:fuzevpn_android/core/play_billing.dart';
import 'package:fuzevpn_android/core/public_links.dart';
import 'package:fuzevpn_android/features/billing/subscription_card.dart';
import 'package:fuzevpn_android/l10n/app_copy.dart';
import 'package:fuzevpn_android/l10n/app_languages.dart';
import 'package:fuzevpn_android/l10n/app_localization_delegates.dart';

const _owner = 'opaque-owner';
const _plan = PlaySubscriptionPlan(
  productId: 'premium',
  basePlanId: 'monthly',
  offerToken: 'fixture-monthly',
  formattedPrice: '4,79 €',
  currencyCode: 'EUR',
  billingPeriod: 'P1M',
  priceAmountMicros: 4790000,
);

PlayPurchase _receipt({String? owner, bool suspended = false}) => PlayPurchase(
  productId: 'premium',
  purchaseToken: 'blocking-token',
  state: 'purchased',
  obfuscatedAccountId: owner,
  acknowledged: true,
  suspended: suspended,
);

void main() {
  for (final (label, server, receipt)
      in <(String, BillingSubscription, PlayPurchase)>[
        (
          'H-R13-01-01 receipt without owner',
          const BillingSubscription(status: 'inactive', hasAccess: false),
          _receipt(),
        ),
        (
          'A07-billing-02 suspended Play subscription',
          const BillingSubscription(
            status: 'past_due',
            hasAccess: false,
            provider: 'google_play',
          ),
          _receipt(owner: _owner, suspended: true),
        ),
      ]) {
    testWidgets('$label: Premium page explains once and offers management', (
      tester,
    ) async {
      final store = _Store()..owned = [receipt];
      final billing = BillingController(
        gateway: store,
        api: _Api(server),
        currentAccount: () => _account,
      );
      final app = _PaywallController(billing);
      addTearDown(app.dispose);
      await tester.pumpWidget(_page(app));
      await tester.pumpAndSettle();
      await billing.restorePurchases();
      // The guest flow relays the billing message (app_controller_guest).
      app.guestMessageKey = billing.messageKey;
      app.notify();
      await tester.pumpAndSettle();
      final context = tester.element(find.byType(SubscriptionPaywallPage));
      final message = billing.messageKey!;
      expect(message, isNot('billing.restoreEmpty'));
      expect(message, isNot('billing.inactive'));
      expect(find.text(context.copy(message)), findsOneWidget);
      await tester.tap(find.byKey(const ValueKey('subscription-plan-monthly')));
      await tester.pumpAndSettle();
      final proceed = tester.widget<FilledButton>(
        find.byKey(const ValueKey('subscription-continue')),
      );
      expect(proceed.onPressed, isNull);
      final manage = find.byKey(const ValueKey('subscription-paywall-manage'));
      await tester.ensureVisible(manage);
      await tester.tap(manage);
      await tester.pumpAndSettle();
      expect(store.managementRequests, 1);
      expect(store.launches, isEmpty);
      // Without the relayed guest message, the block reason stays visible.
      app.guestMessageKey = null;
      await billing.loadPlans();
      await tester.pumpAndSettle();
      expect(
        find.descendant(
          of: find.byKey(const ValueKey('subscription-play-block')),
          matching: find.text(context.copy(message)),
        ),
        findsOneWidget,
      );
      expect(tester.takeException(), isNull);
    });
  }

  testWidgets('a purchase waiting for confirmation says why Continue is '
      'disabled', (tester) async {
    final store = _Store()..owned = [_receipt(owner: _owner)];
    final api = _Api(
      const BillingSubscription(status: 'inactive', hasAccess: false),
    )..purchaseStatus = 'pending';
    final billing = BillingController(
      gateway: store,
      api: api,
      currentAccount: () => _account,
    );
    final app = _PaywallController(billing);
    addTearDown(app.dispose);
    await tester.pumpWidget(_page(app));
    await tester.pumpAndSettle();
    await billing.restorePurchases();
    // A later read clears the restore's message; the purchase still waits.
    await billing.loadPlans();
    await tester.pumpAndSettle();
    expect(billing.messageKey, isNull);
    expect(billing.hasUnsettledPurchase, isTrue);
    await tester.tap(find.byKey(const ValueKey('subscription-plan-monthly')));
    await tester.pumpAndSettle();
    final proceed = tester.widget<FilledButton>(
      find.byKey(const ValueKey('subscription-continue')),
    );
    expect(proceed.onPressed, isNull);
    final context = tester.element(find.byType(SubscriptionPaywallPage));
    expect(
      find.descendant(
        of: find.byKey(const ValueKey('subscription-unsettled')),
        matching: find.text(context.copy('billing.pending')),
      ),
      findsOneWidget,
    );
    // The guest flow relaying the same reason shows it once.
    app.guestMessageKey = 'billing.pending';
    app.notify();
    await tester.pumpAndSettle();
    expect(find.byKey(const ValueKey('subscription-unsettled')), findsNothing);
    expect(find.text(context.copy('billing.pending')), findsOneWidget);
    expect(tester.takeException(), isNull);
  });

  // The card stays built under the page, as on the account tab.
  Future<(_PaywallController, _Store, _Api)> open(
    WidgetTester tester, {
    DeviceProfile device = DeviceProfile.handheld,
    bool purchaseAllowed = true,
  }) async {
    final store = _Store();
    final api = _Api(
      const BillingSubscription(status: 'inactive', hasAccess: false),
    )..purchaseAllowed = purchaseAllowed;
    final billing = BillingController(
      gateway: store,
      api: api,
      currentAccount: () => _account,
    );
    final app = _PaywallController(billing);
    addTearDown(app.dispose);
    await tester.pumpWidget(
      DeviceProfileScope(
        profile: device,
        child: _page(
          app,
          home: Scaffold(
            body: SubscriptionCard(controller: billing, appController: app),
          ),
        ),
      ),
    );
    await tester.tap(find.byKey(const ValueKey('subscription-open')));
    await tester.pumpAndSettle();
    expect(find.byType(SubscriptionPaywallPage), findsOneWidget);
    return (app, store, api);
  }

  Finder message(WidgetTester tester, String key) =>
      find.text(tester.element(find.byType(SubscriptionPaywallPage)).copy(key));

  FilledButton proceed(WidgetTester tester) => tester.widget<FilledButton>(
    find.byKey(const ValueKey('subscription-continue')),
  );

  Future<void> tap(WidgetTester tester, String key) async {
    final target = find.byKey(ValueKey(key));
    await tester.ensureVisible(target);
    await tester.tap(target);
    await tester.pump();
  }

  testWidgets('opening Premium from the account card notifies nobody while '
      'the page is being built', (tester) async {
    await open(tester);
    expect(tester.takeException(), isNull);
    expect(
      find.byKey(const ValueKey('subscription-plan-monthly')),
      findsOneWidget,
    );
  });

  testWidgets('an account that changes under the page gets its plans', (
    tester,
  ) async {
    BillingAccount? account;
    final store = _Store();
    final billing = BillingController(
      gateway: store,
      api: _Api(
        const BillingSubscription(status: 'inactive', hasAccess: false),
      ),
      currentAccount: () => account,
    );
    final app = _PaywallController(billing);
    addTearDown(app.dispose);
    await tester.pumpWidget(_page(app));
    await tester.pumpAndSettle();
    account = _account;
    billing.syncAccount();
    expect(billing.plans, isEmpty);
    await tester.pumpAndSettle();
    expect(message(tester, 'billing.unavailable'), findsNothing);
    expect(
      find.byKey(const ValueKey('subscription-plan-monthly')),
      findsOneWidget,
    );
    expect(billing.purchaseAllowed, isTrue);
  });

  testWidgets('a purchase that the server does not allow is explained and can '
      'be asked again', (tester) async {
    final (app, _, api) = await open(tester, purchaseAllowed: false);
    await tap(tester, 'subscription-plan-monthly');
    expect(proceed(tester).onPressed, isNull);
    expect(message(tester, 'billing.comingSoon'), findsOneWidget);

    // The outcome of an action does not hide the reason.
    await app.billing.restorePurchases();
    await tester.pumpAndSettle();
    expect(message(tester, 'billing.restoreEmpty'), findsOneWidget);
    expect(message(tester, 'billing.comingSoon'), findsOneWidget);

    api.purchaseAllowed = true;
    await tap(tester, 'subscription-retry-plans');
    await tester.pumpAndSettle();
    expect(message(tester, 'billing.comingSoon'), findsNothing);
    expect(
      find.byKey(const ValueKey('subscription-retry-plans')),
      findsNothing,
    );
    await tap(tester, 'subscription-plan-monthly');
    expect(proceed(tester).onPressed, isNotNull);
    expect(tester.takeException(), isNull);
  });

  testWidgets('a purchase refused for good offers Play management at the next '
      'visit, not a payment to wait for', (tester) async {
    final (app, store, api) = await open(tester);
    store.owned = [_receipt(owner: _owner)];
    api.verifyFailure = const ApiException(
      statusCode: 409,
      errorCode: 'google_play_purchase_unsupported',
    );
    await app.billing.restorePurchases();
    await app.billing.loadPlans();
    await tester.pumpAndSettle();
    expect(message(tester, 'billing.pending'), findsNothing);
    expect(message(tester, 'billing.playReceiptUnlinked'), findsOneWidget);
    expect(proceed(tester).onPressed, isNull);
    await tap(tester, 'subscription-paywall-manage');
    expect(store.managementRequests, 1);
  });

  testWidgets('on a TV, Premium gives the address and the QR code of Play '
      'management', (tester) async {
    final (app, store, _) = await open(
      tester,
      device: const DeviceProfile(television: true),
    );
    store.owned = [_receipt()];
    await app.billing.restorePurchases();
    await tester.pumpAndSettle();
    await tap(tester, 'subscription-paywall-manage');
    await tester.pumpAndSettle();
    expect(find.byKey(const ValueKey('external-link-qr')), findsOneWidget);
    expect(
      find.widgetWithText(
        SelectableText,
        PublicLinks.playSubscriptions.toString(),
      ),
      findsOneWidget,
    );
    expect(store.managementRequests, 0);
    expect(tester.takeException(), isNull);
  });

  testWidgets('leaving Premium while the server is asked never opens Play', (
    tester,
  ) async {
    final (app, store, api) = await open(tester);
    await tap(tester, 'subscription-plan-monthly');
    final held = api.heldContext = Completer<void>();
    await tap(tester, 'subscription-continue');
    expect(app.billing.isBusy, isTrue);
    await tester.binding.handlePopRoute();
    // Before the end of the transition that removes the page.
    held.complete();
    await tester.pumpAndSettle();
    expect(find.byType(SubscriptionPaywallPage), findsNothing);
    expect(store.launches, isEmpty);
    expect(app.billing.isBusy, isFalse);
    expect(tester.takeException(), isNull);

    // Coming back starts a purchase as usual.
    api.heldContext = null;
    await tap(tester, 'subscription-open');
    await tester.pumpAndSettle();
    await tap(tester, 'subscription-plan-monthly');
    await tap(tester, 'subscription-continue');
    expect(store.launches, [_owner]);
  });

  testWidgets('leaving Premium while Play prepares its sheet asks it to stop, '
      'and an open sheet keeps its outcome', (tester) async {
    final (app, store, api) = await open(tester);
    final before = store.invalidations;
    await tap(tester, 'subscription-plan-monthly');
    final preparing = store.heldLaunch = Completer<void>();
    await tap(tester, 'subscription-continue');
    expect(store.launches, [_owner]);
    await tester.binding.handlePopRoute();
    await tester.pump();
    expect(store.invalidations, before + 1);
    // What the native preparation answers once it is cancelled.
    preparing.completeError(const PlayBillingException('cancelled'));
    await tester.pumpAndSettle();
    expect(app.billing.messageKey, 'billing.cancelled');
    expect(app.billing.isBusy, isFalse);

    store.heldLaunch = null;
    await tap(tester, 'subscription-open');
    await tester.pumpAndSettle();
    await tap(tester, 'subscription-plan-monthly');
    await tap(tester, 'subscription-continue');
    expect(store.launches, hasLength(2));
    await tester.binding.handlePopRoute();
    await tester.pump(const Duration(seconds: 1));
    expect(store.invalidations, before + 1);
    api.server = const BillingSubscription(
      status: 'active',
      hasAccess: true,
      provider: 'google_play',
    );
    store.emit([_receipt(owner: _owner)]);
    await tester.pumpAndSettle();
    expect(app.billing.subscription?.hasAccess, isTrue);
    expect(app.billing.messageKey, 'billing.success');
    expect(tester.takeException(), isNull);
  });

  testWidgets('witness: without a receipt the signed-in purchase stays '
      'available', (tester) async {
    final store = _Store();
    final billing = BillingController(
      gateway: store,
      api: _Api(
        const BillingSubscription(status: 'inactive', hasAccess: false),
      ),
      currentAccount: () => _account,
    );
    final app = _PaywallController(billing);
    addTearDown(app.dispose);
    await tester.pumpWidget(_page(app));
    await tester.pumpAndSettle();
    await billing.restorePurchases();
    await tester.pumpAndSettle();
    await tester.tap(find.byKey(const ValueKey('subscription-plan-monthly')));
    await tester.pumpAndSettle();
    final proceed = tester.widget<FilledButton>(
      find.byKey(const ValueKey('subscription-continue')),
    );
    expect(proceed.onPressed, isNotNull);
    expect(
      find.byKey(const ValueKey('subscription-paywall-manage')),
      findsNothing,
    );
    expect(find.byKey(const ValueKey('subscription-play-block')), findsNothing);
  });
}

final _account = BillingAccount(
  userId: 'registered-fixture',
  accessToken: 'session-fixture',
  scope: Object(),
);

Widget _page(VpnAppController controller, {Widget? home}) => MaterialApp(
  debugShowCheckedModeBanner: false,
  locale: const Locale('fr'),
  supportedLocales: AppLanguages.supportedLocales,
  localeListResolutionCallback: AppLanguages.resolve,
  localizationsDelegates: AppLocalizationDelegates.all,
  home: home ?? SubscriptionPaywallPage(controller: controller),
);

class _PaywallController extends ChangeNotifier implements VpnAppController {
  _PaywallController(this.billing);

  @override
  final BillingController billing;
  @override
  UserProfile? profile = UserProfile(
    userId: 'registered-fixture',
    identityKind: 'registered',
    profileRedacted: false,
    canManageAccount: true,
    canClaimAccount: false,
    canUseVpn: false,
    email: 'registered@example.invalid',
    firstName: 'Fixture',
  );
  @override
  bool isGuestActionBusy = false;
  @override
  String? guestMessageKey;
  @override
  bool get isSignedIn => true;
  @override
  bool get canShowHome => isSignedIn;

  void notify() => notifyListeners();

  @override
  void dispose() {
    billing.dispose();
    super.dispose();
  }

  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

class _Api implements BillingApiRepository {
  _Api(this.server);
  BillingSubscription server;
  String purchaseStatus = 'verified';
  bool purchaseAllowed = true;
  Completer<void>? heldContext;
  ApiException? verifyFailure;

  @override
  Future<BillingSubscription> getSubscription(String token) async => server;

  @override
  Future<BillingPurchaseContext> getPurchaseContext(String token) async {
    await heldContext?.future;
    return BillingPurchaseContext(
      obfuscatedAccountId: _owner,
      purchaseAllowed: purchaseAllowed,
    );
  }

  @override
  Future<BillingVerification> verifyPurchase({
    required String token,
    required String purchaseToken,
  }) async {
    final failure = verifyFailure;
    if (failure != null) throw failure;
    return BillingVerification(
      purchaseStatus: purchaseStatus,
      subscription: server,
    );
  }
}

class _Store implements PlayBillingGateway, BillingSessionGateway {
  final _events = StreamController<PlayBillingEvent>.broadcast();
  List<PlayPurchase> owned = const <PlayPurchase>[];
  final launches = <String>[];
  int managementRequests = 0;
  int invalidations = 0;
  Completer<void>? heldLaunch;

  @override
  Stream<PlayBillingEvent> get events => _events.stream;

  void emit(List<PlayPurchase> purchases) =>
      _events.add(PlayBillingEvent(type: 'purchases', purchases: purchases));

  @override
  Future<void> invalidateAccount() async => invalidations++;

  @override
  Future<List<PlaySubscriptionPlan>> queryPlans() async => const [_plan];

  @override
  Future<void> launchSubscription({
    required PlaySubscriptionPlan plan,
    required String obfuscatedAccountId,
  }) async {
    launches.add(obfuscatedAccountId);
    await heldLaunch?.future;
  }

  @override
  Future<List<PlayPurchase>> queryOwnedPurchases() async => List.of(owned);

  @override
  Future<void> openSubscriptionManagement() async => managementRequests++;

  @override
  void dispose() => unawaited(_events.close());
}
