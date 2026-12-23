// A subscription bought in the account screen: SmartDNS, read again as soon as
// Google Play gives the screen back, is read once more when the service has
// confirmed the purchase. Its card then no longer contradicts the
// subscription's.
import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/app_controller.dart';
import 'package:fuzevpn_android/app_theme.dart';
import 'package:fuzevpn_android/core/device_profile.dart';
import 'package:fuzevpn_android/core/play_billing.dart';
import 'package:fuzevpn_android/core/repositories.dart';
import 'package:fuzevpn_android/core/smart_dns.dart';
import 'package:fuzevpn_android/features/home/home_shell.dart';
import 'package:fuzevpn_android/l10n/app_languages.dart';
import 'package:fuzevpn_android/l10n/app_localization_delegates.dart';

import '../session/support/session_harness.dart';

const _inactive = 'Aucun abonnement actif.';
const _noIp = 'Aucune adresse autorisée pour le moment.';

const _none = BillingSubscription(status: 'inactive', hasAccess: false);
const _active = BillingSubscription(
  status: 'active',
  hasAccess: true,
  provider: 'google_play',
);

/// The service: the account is subscribed once the purchase is verified, and
/// SmartDNS says so from then on.
class _Api extends SessionApi implements BillingApiRepository {
  BillingSubscription subscription = _none;
  final verification = Completer<void>();

  /// SmartDNS reads answer what they saw when they left, once this completes.
  Completer<void>? readsHeld;

  @override
  Future<SmartDnsStatus> smartDns(String token) async {
    smartDnsCalls.add(('GET', token));
    final seen = SmartDnsStatus(
      available: true,
      eligible: subscription.hasAccess,
      dnsServers: const <String>['51.15.0.10'],
      currentIp: smartDnsCallerIp,
      changesLeft: 3,
    );
    await readsHeld?.future;
    return seen;
  }

  @override
  Future<BillingSubscription> getSubscription(String token) async =>
      subscription;

  @override
  Future<BillingPurchaseContext> getPurchaseContext(String token) async =>
      BillingPurchaseContext(
        obfuscatedAccountId: 'owner-fixture',
        purchaseAllowed: !subscription.hasAccess,
      );

  @override
  Future<BillingVerification> verifyPurchase({
    required String token,
    required String purchaseToken,
  }) async {
    await verification.future;
    subscription = _active;
    return const BillingVerification(
      purchaseStatus: 'verified',
      subscription: _active,
    );
  }
}

class _Play extends Fake implements PlayBillingGateway {
  final controller = StreamController<PlayBillingEvent>.broadcast();

  @override
  Stream<PlayBillingEvent> get events => controller.stream;

  @override
  Future<List<PlaySubscriptionPlan>> queryPlans() async => const [];

  @override
  Future<List<PlayPurchase>> queryOwnedPurchases() async => const [];

  @override
  void dispose() => unawaited(controller.close());
}

String? _cardStatus(WidgetTester tester) => tester
    .widgetList<Text>(
      find.byKey(const ValueKey('smart-dns-status'), skipOffstage: false),
    )
    .map((Text text) => text.data)
    .firstOrNull;

/// The account tab of an account without a subscription, tall enough to show
/// both cards.
Future<(_Api, _Play, VpnAppController)> _accountTab(WidgetTester tester) async {
  tester.view.physicalSize = const Size(700, 5000);
  tester.view.devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  final api = _Api();
  final play = _Play();
  final tunnel = SessionTunnel()
    ..state = const VpnRuntimeState(phase: VpnRuntimePhase.idle);
  final controller = VpnAppController(
    api: api,
    sessionStore: SessionStore(tunnel, nativeModel: true)
      ..activeUser = 'registered-b'
      ..accountSessions['registered-b'] = session('token-b')
      ..deviceIds['registered-b'] = 'device-a',
    preferences: SessionPreferences(),
    tunnel: tunnel,
    billingGateway: play,
  );
  addTearDown(() async {
    controller.dispose();
    await tunnel.close();
  });
  await controller.initialize();
  await tester.pumpWidget(
    AnimatedBuilder(
      animation: controller,
      builder: (_, _) => MaterialApp(
        locale: const Locale('fr'),
        supportedLocales: AppLanguages.supportedLocales,
        localeListResolutionCallback: AppLanguages.resolve,
        localizationsDelegates: AppLocalizationDelegates.all,
        theme: FuzeVpnTheme.light(),
        builder: (_, Widget? child) =>
            DeviceProfileScope(profile: DeviceProfile.handheld, child: child!),
        home: HomeShell(controller: controller),
      ),
    ),
  );
  await tester.pumpAndSettle();
  await tester.tap(find.text('Compte').last);
  await tester.pumpAndSettle();
  expect(controller.billing.subscription?.hasAccess, isFalse);
  expect(_cardStatus(tester), _inactive);
  return (api, play, controller);
}

/// Google Play's sheet covered the app, and gives the purchase back.
Future<void> _returnFromPlay(
  WidgetTester tester,
  _Play play,
  VpnAppController controller,
) async {
  tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
  controller.onAppPaused(hidden: false);
  tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
  play.controller.add(
    const PlayBillingEvent(
      type: 'purchases',
      obfuscatedAccountId: 'owner-fixture',
      purchases: <PlayPurchase>[
        PlayPurchase(
          productId: 'premium',
          purchaseToken: 'purchase-fixture',
          state: 'purchased',
          obfuscatedAccountId: 'owner-fixture',
          acknowledged: false,
        ),
      ],
    ),
  );
  unawaited(controller.onAppResumed());
  await tester.pump(const Duration(milliseconds: 300));
}

void main() {
  testWidgets('achat confirmé : la carte SmartDNS suit l’abonnement', (
    tester,
  ) async {
    final (api, play, controller) = await _accountTab(tester);
    await _returnFromPlay(tester, play, controller);
    // Read on the return, before the confirmation.
    expect(_cardStatus(tester), _inactive);
    final int before = api.smartDnsCalls.length;
    api.verification.complete();
    await tester.pumpAndSettle();
    expect(controller.billing.subscription?.hasAccess, isTrue);
    expect(_cardStatus(tester), _noIp);
    expect(api.smartDnsCalls, hasLength(before + 1));

    // Later notifications of the same subscription ask for nothing more.
    await controller.billing.refreshSubscription();
    await tester.pumpAndSettle();
    expect(api.smartDnsCalls, hasLength(before + 1));
    expect(tester.takeException(), isNull);
  });

  testWidgets('achat confirmé pendant la relecture du retour : relu après '
      'elle', (tester) async {
    final (api, play, controller) = await _accountTab(tester);
    final Completer<void> release = api.readsHeld = Completer<void>();
    await _returnFromPlay(tester, play, controller);
    expect(controller.smartDnsBusy, isTrue);
    api.verification.complete();
    await tester.pump(const Duration(milliseconds: 300));
    expect(controller.billing.subscription?.hasAccess, isTrue);
    // The read under way left before the confirmation.
    release.complete();
    await tester.pumpAndSettle();
    expect(_cardStatus(tester), _noIp);
  });

  testWidgets('abonnement terminé : la carte SmartDNS le dit aussi', (
    tester,
  ) async {
    final (api, play, controller) = await _accountTab(tester);
    await _returnFromPlay(tester, play, controller);
    api.verification.complete();
    await tester.pumpAndSettle();
    expect(_cardStatus(tester), _noIp);
    api.subscription = _none;
    await controller.billing.refreshSubscription();
    await tester.pumpAndSettle();
    expect(controller.billing.subscription?.hasAccess, isFalse);
    expect(_cardStatus(tester), _inactive);
  });
}
