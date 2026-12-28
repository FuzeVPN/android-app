// H-R13-01-01 and A07-billing-02 on the Premium page: a signed-in account
// whose Play account holds a blocking receipt gets one explanation and the
// Play management action, never an enabled purchase that Play refuses.
import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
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
import 'package:fuzevpn_android/widgets/television_remote.dart';

import '../support/television_reading.dart';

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
          television: device.television,
          home: Scaffold(
            body: SingleChildScrollView(
              child: SubscriptionCard(controller: billing, appController: app),
            ),
          ),
        ),
      ),
    );
    await tester.ensureVisible(find.byKey(const ValueKey('subscription-open')));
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
    expect(message(tester, 'billing.purchaseRefused'), findsOneWidget);

    // The outcome of an action does not hide the reason.
    await app.billing.restorePurchases();
    await tester.pumpAndSettle();
    expect(message(tester, 'billing.restoreEmpty'), findsOneWidget);
    expect(message(tester, 'billing.purchaseRefused'), findsOneWidget);

    api.purchaseAllowed = true;
    await tap(tester, 'subscription-retry-plans');
    await tester.pumpAndSettle();
    expect(message(tester, 'billing.purchaseRefused'), findsNothing);
    expect(
      find.byKey(const ValueKey('subscription-retry-plans')),
      findsNothing,
    );
    await tap(tester, 'subscription-plan-monthly');
    expect(proceed(tester).onPressed, isNotNull);
    expect(tester.takeException(), isNull);
  });

  testWidgets('an unconfirmed address is explained, with the e-mail to send '
      'again and what became of it', (tester) async {
    _account = _accountFor(addressUnconfirmed: true);
    addTearDown(() => _account = _accountFor());
    for (final (kind, notice) in const <(AppNoticeKind, String)>[
      (AppNoticeKind.success, 'guest.verifyEmailReminder'),
      (AppNoticeKind.error, 'notice.tooManyAttempts'),
    ]) {
      final (app, _, api) = await open(tester, purchaseAllowed: false);
      // A notice of another page is not this page's to show.
      app.notice = const AppNotice(
        titleKey: 'billing.title',
        messageKey: 'guest.claimSuccess',
      );
      app.notify();
      await tester.pumpAndSettle();
      expect(message(tester, 'verification.message'), findsOneWidget);
      expect(message(tester, 'billing.purchaseRefused'), findsNothing);
      expect(message(tester, 'guest.claimSuccess'), findsNothing);

      app.resendOutcome = AppNotice(
        titleKey: 'notice.emailVerification.title',
        messageKey: notice,
        kind: kind,
      );
      final sending = app.heldResend = Completer<void>();
      await tap(tester, 'subscription-resend-verification');
      await tester.pump();
      expect(app.resends, 1);
      final resend = tester.widget<OutlinedButton>(
        find.byKey(const ValueKey('subscription-resend-verification')),
      );
      expect(resend.onPressed, isNull);
      sending.complete();
      await tester.pumpAndSettle();
      expect(message(tester, notice), findsOneWidget);

      // Confirmed in a browser: asking again reads the account too.
      _account = _accountFor();
      api.purchaseAllowed = true;
      await tap(tester, 'subscription-retry-plans');
      await tester.pumpAndSettle();
      expect(app.profileReads, 1);
      expect(message(tester, 'verification.message'), findsNothing);
      expect(
        find.byKey(const ValueKey('subscription-resend-verification')),
        findsNothing,
      );
      expect(app.billing.purchaseAllowed, isTrue);
      expect(tester.takeException(), isNull);
      await tester.pumpWidget(const SizedBox());
      _account = _accountFor(addressUnconfirmed: true);
    }
  });

  void showOn(WidgetTester tester, Size size, double scale) {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = size;
    tester.platformDispatcher.textScaleFactorTestValue = scale;
    addTearDown(tester.view.reset);
    addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
  }

  testWidgets('the outcome of a restoration shows under a longer message of '
      'the guest flow', (tester) async {
    showOn(tester, const Size(360, 640), 2);
    final (app, _, _) = await open(tester);
    app.guestMessageKey = 'billing.playReceiptUnlinked';
    app.notify();
    await tester.pumpAndSettle();
    await app.billing.restorePurchases();
    await tester.pumpAndSettle();
    expect(app.billing.messageKey, 'billing.restoreEmpty');
    expect(
      message(tester, 'billing.restoreEmpty').hitTestable(),
      findsOneWidget,
    );
  });

  testWidgets('the e-mail that confirms an address can be sent again on a '
      'small screen with large text', (tester) async {
    showOn(tester, const Size(320, 640), 2);
    _account = _accountFor(addressUnconfirmed: true);
    addTearDown(() => _account = _accountFor());
    final (app, _, _) = await open(tester, purchaseAllowed: false);
    app.resendOutcome = const AppNotice(
      titleKey: 'notice.emailVerification.title',
      messageKey: 'guest.verifyEmailReminder',
      kind: AppNoticeKind.success,
    );
    await tap(tester, 'subscription-resend-verification');
    await tester.pumpAndSettle();
    expect(app.resends, 1);
    // Both do not fit: the page shows the answer from its beginning.
    expect(
      find
          .byKey(const ValueKey('subscription-resend-verification'))
          .hitTestable(),
      findsOneWidget,
    );
    expect(message(tester, 'notice.emailVerification.title'), findsOneWidget);
    expect(
      tester.getRect(message(tester, 'notice.emailVerification.title')).bottom,
      lessThanOrEqualTo(640),
    );
    expect(tester.takeException(), isNull);
  });

  for (final scale in const <double>[1, 1.3, 2]) {
    testWidgets('a remote sends the e-mail that confirms an address again, and '
        'reads what became of it (text x$scale)', (tester) async {
      showOn(tester, const Size(960, 540), scale);
      _account = _accountFor(addressUnconfirmed: true);
      addTearDown(() => _account = _accountFor());
      final (app, _, _) = await open(
        tester,
        device: const DeviceProfile(television: true),
        purchaseAllowed: false,
      );
      final resend = find.byKey(
        const ValueKey('subscription-resend-verification'),
      );
      await RemoteReader(tester, const <Finder>[]).pressTo(resend);
      for (final outcome in const <AppNotice>[
        AppNotice(
          titleKey: 'notice.emailVerification.title',
          messageKey: 'guest.verifyEmailReminder',
          kind: AppNoticeKind.success,
        ),
        AppNotice(
          titleKey: 'notice.api.title',
          messageKey: 'notice.tooManyAttempts',
          arguments: <String, Object?>{'code': 'rate_limited'},
          diagnosticCode: 'API-HTTP-429 · rate_limited',
        ),
      ]) {
        app.resendOutcome = outcome;
        final sending = app.heldResend = Completer<void>();
        await tester.sendKeyEvent(LogicalKeyboardKey.select);
        await tester.pumpAndSettle();
        expect(focusIsIn(resend), isTrue);
        sending.complete();
        await tester.pumpAndSettle();
        final said = message(tester, outcome.messageKey);
        final shown = shownArea(tester, tester.element(said));
        for (final part in <Finder>[resend, said]) {
          final rect = tester.getRect(part);
          expect(rect.top, greaterThanOrEqualTo(shown.top - 0.5));
          expect(rect.bottom, lessThanOrEqualTo(shown.bottom + 0.5));
        }
        // Another press acts on the same button.
        expect(focusIsIn(resend), isTrue);
      }
      expect(app.resends, 2);
      expect(tester.takeException(), isNull);
    });
  }

  testWidgets('a subscription on hold in Google Play, seen from a device '
      'without its receipt, offers its management', (tester) async {
    final (app, store, api) = await open(tester, purchaseAllowed: false);
    api.server = const BillingSubscription(
      status: 'canceled',
      hasAccess: false,
      provider: 'google_play',
      cancelAtPeriodEnd: false,
    );
    await tap(tester, 'subscription-retry-plans');
    await tester.pumpAndSettle();
    expect(message(tester, 'billing.playOnHold'), findsOneWidget);
    expect(message(tester, 'billing.purchaseRefused'), findsNothing);
    // Play has nothing on this device: the hold is still the reason.
    await app.billing.restorePurchases();
    await tester.pumpAndSettle();
    expect(message(tester, 'billing.playOnHold'), findsOneWidget);
    expect(message(tester, 'billing.restoreEmpty'), findsNothing);
    await tap(tester, 'subscription-paywall-manage');
    expect(store.managementRequests, 1);
    expect(tester.takeException(), isNull);
  });

  testWidgets('a server that cannot be read is told once, with a way to ask '
      'again', (tester) async {
    final (app, _, api) = await open(tester);
    api.contextFailure = const ApiException(
      statusCode: 503,
      errorCode: 'server_error',
    );
    await app.billing.loadPlans();
    // The guest flow may have met the same failure, under its own key.
    for (final relayed in [
      null,
      'billing.readError',
      'guest.serviceUnavailable',
    ]) {
      app.guestMessageKey = relayed;
      app.notify();
      await tester.pumpAndSettle();
      expect(
        message(tester, 'billing.readError'),
        findsOneWidget,
        reason: relayed,
      );
    }
    app.guestMessageKey = null;
    api.contextFailure = null;
    await tap(tester, 'subscription-retry-plans');
    await tester.pumpAndSettle();
    expect(message(tester, 'billing.readError'), findsNothing);
    expect(app.billing.purchaseAllowed, isTrue);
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

final _scope = Object();
BillingAccount _accountFor({bool addressUnconfirmed = false}) => BillingAccount(
  userId: 'registered-fixture',
  accessToken: 'session-fixture',
  scope: _scope,
  addressUnconfirmed: addressUnconfirmed,
);
BillingAccount _account = _accountFor();

/// On a [television], the arrows and the margins of the app surround the page.
Widget _page(
  VpnAppController controller, {
  Widget? home,
  bool television = false,
}) => MaterialApp(
  builder: television
      ? (context, child) => Padding(
          padding: const EdgeInsets.symmetric(horizontal: 48, vertical: 27),
          child: TelevisionRemote(child: child!),
        )
      : null,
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

  @override
  AppNotice? notice;
  @override
  void clearNotice() => notice = null;

  int resends = 0;
  Completer<void>? heldResend;
  AppNotice? resendOutcome;
  @override
  bool isResendingVerification = false;
  @override
  Future<void> resendVerification() async {
    resends++;
    isResendingVerification = true;
    notice = null;
    notifyListeners();
    await heldResend?.future;
    isResendingVerification = false;
    notice = resendOutcome;
    notifyListeners();
  }

  int profileReads = 0;
  @override
  Future<bool> refreshGuestAccount() async {
    profileReads++;
    return true;
  }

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
  ApiException? contextFailure;

  @override
  Future<BillingSubscription> getSubscription(String token) async => server;

  @override
  Future<BillingPurchaseContext> getPurchaseContext(String token) async {
    await heldContext?.future;
    final failure = contextFailure;
    if (failure != null) throw failure;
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
