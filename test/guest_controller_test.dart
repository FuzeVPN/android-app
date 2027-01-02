import 'dart:async';
import 'dart:convert';

import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/app_controller.dart';
import 'package:fuzevpn_android/billing_controller.dart';
import 'package:fuzevpn_android/core/api_client.dart'
    show ApiHttpRequest, ApiHttpResponse, ApiHttpTransport;
import 'package:fuzevpn_android/core/api_exception.dart';
import 'package:fuzevpn_android/core/diagnostics.dart';
import 'package:fuzevpn_android/core/guest_accounts.dart';
import 'package:fuzevpn_android/core/models.dart';
import 'package:fuzevpn_android/core/play_billing.dart';
import 'package:fuzevpn_android/core/repositories.dart';
import 'package:fuzevpn_android/core/stealth.dart';
import 'package:fuzevpn_android/native_vpn_bridge.dart';

const _monthly = PlaySubscriptionPlan(
  productId: 'premium',
  basePlanId: 'monthly',
  offerToken: 'offer-fixture',
  formattedPrice: '4,99 €',
  currencyCode: 'EUR',
  billingPeriod: 'P1M',
  priceAmountMicros: 4990000,
);
const _inactive = BillingSubscription(status: 'inactive', hasAccess: false);
const _active = BillingSubscription(
  status: 'active',
  hasAccess: true,
  provider: 'google_play',
);
const _purchase = PlayPurchase(
  productId: 'premium',
  purchaseToken: 'purchase-fixture',
  state: 'purchased',
  obfuscatedAccountId: 'owner-fixture',
  acknowledged: false,
);
const _location = Location(
  id: 'frankfurt-01',
  city: 'Frankfurt',
  countryCode: 'DE',
  displayName: 'Frankfurt 1',
  supportedProtocols: <VpnProtocol>{VpnProtocol.wireGuard},
);
// The destination of a location migration.
const _target = Location(
  id: 'frankfurt-02',
  city: 'Frankfurt',
  countryCode: 'DE',
  displayName: 'Frankfurt 2',
  supportedProtocols: <VpnProtocol>{VpnProtocol.openVpn},
);
const _wireGuardPublicKey = 'AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=';
const _device = VpnDevice(
  deviceId: 'device-fixture',
  name: 'FuzeVPN Android',
  location: _location,
  createdAt: null,
);
const _deviceConfiguration = DeviceConfiguration(
  deviceId: 'device-fixture',
  address: '10.8.0.2/32',
  dns: <String>['1.1.1.1'],
  serverPublicKey: 'AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI=',
  endpoint: '192.0.2.1:51820',
  allowedIps: <String>['0.0.0.0/0'],
);

final _credential = base64Url
    .encode(List<int>.generate(32, (i) => i))
    .replaceAll('=', '');
AuthSession _session(String token) =>
    AuthSession(accessToken: token, expiresAt: DateTime.utc(2099));
UserProfile _guest({String userId = 'guest-fixture'}) => UserProfile(
  userId: userId,
  identityKind: 'guest',
  profileRedacted: true,
  canManageAccount: false,
  canClaimAccount: true,
  canUseVpn: true,
);
UserProfile _claimed({bool redacted = false}) => UserProfile(
  userId: 'guest-fixture',
  identityKind: 'registered',
  email: redacted ? '' : 'new@example.test',
  profileRedacted: redacted,
  canManageAccount: !redacted,
  canClaimAccount: false,
  canUseVpn: true,
  emailVerified: redacted ? null : false,
);
const _separateAccount = UserProfile(
  userId: 'registered-fixture',
  email: 'existing@example.test',
  emailVerified: true,
);

void main() {
  _guestAdmissionCorrectionTests();
  _reauditFinalGuestTests();
  test(
    'anonymous catalogue inspection creates no guest or recovery credential',
    () async {
      final h = _Harness();
      addTearDown(h.close);
      await h.controller.initialize();
      await h.controller.billing.loadPlans();
      expect(h.controller.billing.plans, <PlaySubscriptionPlan>[_monthly]);
      expect(h.api.createdCredentials, isEmpty);
      expect(h.api.billingContextTokens, isEmpty);
      expect(h.store.credential, isNull);
      expect(h.store.pendingCredential, isNull);
      expect(h.store.sessionWrites, isEmpty);
      expect(h.gateway.openedOwners, isEmpty);
      expect(h.controller.isSignedIn, isFalse);
    },
  );

  test('a new guest account starts without a stored automatic diagnostics '
      'consent', () async {
    final preferences = _DiagnosticPreferences()..owner = 'previous-account';
    final h = _Harness(
      preferences: preferences,
      diagnostics: DiagnosticService(
        transport: _NoDiagnosticTransport(),
        baseUri: Uri.parse('https://synthetic.invalid/'),
        scheduleRetries: false,
      ),
    );
    addTearDown(h.close);
    await h.controller.initialize();
    await pumpEventQueue();
    // Nothing is authorized until an account has been verified.
    expect(h.controller.automaticDiagnostics, isFalse);
    expect(preferences.owner, 'previous-account');
    await h.controller.billing.loadPlans();
    h.api.onCreate = (_) async => GuestSessionResult(
      session: _session('guest-token'),
      userId: 'guest-fixture',
    );
    await h.controller.beginGuestPurchase(_monthly);
    await pumpEventQueue();
    expect(h.controller.profile?.isGuest, isTrue);
    expect(h.controller.automaticDiagnostics, isFalse);
    expect(preferences.owner, isNull);
  });

  group('automatic diagnostics consent of a guest', () {
    DiagnosticService service() => DiagnosticService(
      transport: _NoDiagnosticTransport(),
      baseUri: Uri.parse('https://synthetic.invalid/'),
      scheduleRetries: false,
    );

    test('a consent saved while the session is renewed shows on the '
        'switch', () async {
      final preferences = _DiagnosticPreferences();
      final h = await _signedInGuest(
        preferences: preferences,
        diagnostics: service(),
      );
      addTearDown(h.close);
      final reply = preferences.writeReply = Completer<void>();
      _renewRefusedGuestToken(h);
      final saving = h.controller.setAutomaticDiagnostics(true);
      await pumpEventQueue();
      expect(preferences.owner, 'guest-fixture');
      await h.controller.refreshGuestAccount();
      expect(h.controller.token, 'renewed-token');
      expect(h.controller.diagnosticsBusy, isTrue);
      reply.complete();
      await saving;
      expect(h.controller.automaticDiagnostics, isTrue);
      expect(h.controller.diagnosticsBusy, isFalse);
      expect(h.controller.diagnosticsPreferenceFailed, isFalse);
    });

    test('a stored consent read while the session is renewed shows on the '
        'switch', () async {
      final preferences = _DiagnosticPreferences()..owner = 'guest-fixture';
      final reply = preferences.readReply = Completer<void>();
      final h = await _signedInGuest(
        preferences: preferences,
        diagnostics: service(),
      );
      addTearDown(h.close);
      expect(h.controller.automaticDiagnostics, isFalse);
      _renewRefusedGuestToken(h);
      await h.controller.refreshGuestAccount();
      expect(h.controller.token, 'renewed-token');
      reply.complete();
      await pumpEventQueue();
      expect(h.controller.automaticDiagnostics, isTrue);
    });

    test('a report prepared while the session is renewed is still '
        'shown', () async {
      final tunnel = _DiagnosticTunnel();
      final h = await _signedInGuest(diagnostics: service(), tunnel: tunnel);
      addTearDown(h.close);
      final reply = tunnel.metadataReply = Completer<void>();
      _renewRefusedGuestToken(h);
      final preparing = h.controller.runDiagnostics(sendReport: false);
      await pumpEventQueue();
      await h.controller.refreshGuestAccount();
      expect(h.controller.token, 'renewed-token');
      expect(h.controller.diagnosticReport, isNull);
      reply.complete();
      await preparing;
      expect(h.controller.diagnosticReport, isNotNull);
      expect(h.controller.diagnosticsPreparationFailed, isFalse);
    });

    test('a consent refused again during the renewal stays refused', () async {
      final preferences = _DiagnosticPreferences();
      final h = await _signedInGuest(
        preferences: preferences,
        diagnostics: service(),
      );
      addTearDown(h.close);
      final reply = preferences.writeReply = Completer<void>();
      _renewRefusedGuestToken(h);
      final saving = h.controller.setAutomaticDiagnostics(true);
      await pumpEventQueue();
      await h.controller.refreshGuestAccount();
      expect(h.controller.token, 'renewed-token');
      final refusing = h.controller.setAutomaticDiagnostics(false);
      reply.complete();
      await Future.wait([saving, refusing]);
      expect(h.controller.automaticDiagnostics, isFalse);
      expect(preferences.owner, isNull);
    });

    test('a consent saved as the session ends authorizes nothing', () async {
      final preferences = _DiagnosticPreferences();
      final h = await _signedInGuest(
        preferences: preferences,
        diagnostics: service(),
      );
      addTearDown(h.close);
      final reply = preferences.writeReply = Completer<void>();
      final saving = h.controller.setAutomaticDiagnostics(true);
      await pumpEventQueue();
      final leaving = h.controller.signOut();
      reply.complete();
      await Future.wait([saving, leaving]);
      expect(h.controller.isSignedIn, isFalse);
      expect(h.controller.automaticDiagnostics, isFalse);
    });
  });

  group('a subscription read while the renewed token is being stored', () {
    for (final (String name, bool answeredLate) in <(String, bool)>[
      ('refused before the new token', false),
      ('refused after it', true),
    ]) {
      test('$name: read again with that token', () async {
        final h = await _signedInGuest();
        addTearDown(h.close);
        await pumpEventQueue();
        expect(h.controller.billing.subscription?.hasAccess, isTrue);
        _renewRefusedGuestToken(h);
        final entered = Completer<void>();
        final stored = Completer<void>();
        h.store.onReplace = () {
          entered.complete();
          return stored.future;
        };
        final renewing = h.controller.refreshGuestAccount();
        await entered.future;
        expect(h.controller.token, 'guest-token');
        final answer = Completer<void>();
        h.api.onSubscription = (token) async {
          if (token != 'guest-token') return;
          await answer.future;
          throw const ApiException(statusCode: 401, errorCode: 'unauthorized');
        };
        final opened = h.controller.billing.refreshSubscriptionIfStale();
        await pumpEventQueue();
        if (!answeredLate) answer.complete();
        await pumpEventQueue();
        stored.complete();
        await renewing;
        await pumpEventQueue();
        if (answeredLate) answer.complete();
        await opened;
        await Future<void>.delayed(const Duration(milliseconds: 5));
        await pumpEventQueue();
        expect(h.controller.token, 'renewed-token');
        expect(h.controller.billing.subscription?.hasAccess, isTrue);
        expect(h.controller.billing.messageKey, isNull);
        expect(h.api.createdCredentials, hasLength(1));
      });
    }
  });

  test(
    'the recovery credential is durable before guest HTTP and payment acceptance grants no local access',
    () async {
      final h = _Harness();
      addTearDown(h.close);
      await h.controller.initialize();
      await h.controller.billing.loadPlans();
      h.api.onCreate = (credential) async {
        expect(h.store.credential, credential);
        expect(h.store.pendingCredential, isNull);
        expect(
          h.events.indexOf('store.promote'),
          lessThan(h.events.indexOf('api.create')),
        );
        return GuestSessionResult(
          session: _session('guest-token'),
          userId: 'guest-fixture',
        );
      };
      await h.controller.beginGuestPurchase(_monthly);
      expect(h.api.createdCredentials, hasLength(1));
      final created = h.api.createdCredentials.single;
      expect(base64Url.decode('$created='), hasLength(32));
      expect(h.store.credential, created);
      expect(h.store.pendingCredential, isNull);
      expect(h.controller.profile?.isGuest, isTrue);
      expect(h.controller.profile?.email, isEmpty);
      expect(h.controller.billing.subscription?.hasAccess, isFalse);
      expect(h.gateway.openedOwners, <String>['owner-fixture']);
      expect(h.gateway.ownedQueries, 1);
      expect(h.gateway.accountInvalidations, 1);
      expect(h.api.createConsents.single, (true, true));
    },
  );

  test(
    'a lost creation response reuses the same durable credential on retry',
    () async {
      final h = _Harness();
      addTearDown(h.close);
      await h.controller.initialize();
      await h.controller.billing.loadPlans();
      h.api.onCreate = (_) async => throw const ApiNetworkException();
      await h.controller.beginGuestPurchase(_monthly);
      final credential = h.store.credential;
      expect(credential, isNotNull);
      expect(h.controller.isSignedIn, isFalse);
      expect(h.gateway.openedOwners, isEmpty);
      h.api.onCreate = (_) async => GuestSessionResult(
        session: _session('guest-token'),
        userId: 'guest-fixture',
      );
      await h.controller.beginGuestPurchase(_monthly);
      expect(h.api.createdCredentials, <String>[credential!, credential]);
      expect(h.store.credential, credential);
      expect(h.store.pendingCredential, isNull);
      expect(h.gateway.openedOwners, hasLength(1));
    },
  );

  for (final (String change, List<PlaySubscriptionPlan> plans, String key)
      in <(String, List<PlaySubscriptionPlan>, String)>[
        (
          'a new price',
          const <PlaySubscriptionPlan>[
            PlaySubscriptionPlan(
              productId: 'premium',
              basePlanId: 'monthly',
              offerToken: 'offer-dearer',
              formattedPrice: '5,99 €',
              currencyCode: 'EUR',
              billingPeriod: 'P1M',
              priceAmountMicros: 5990000,
            ),
          ],
          'billing.offerChanged',
        ),
        (
          'no plan left',
          const <PlaySubscriptionPlan>[],
          'billing.unavailable',
        ),
      ]) {
    test('a guest checkout whose offer changed meanwhile ($change) says so, '
        'not that Google Play is missing', () async {
      final h = _Harness();
      addTearDown(h.close);
      await h.controller.initialize();
      await h.controller.billing.loadPlans();
      h.gateway.plans = plans;
      expect(await h.controller.beginGuestPurchase(_monthly), isFalse);
      expect(h.controller.guestMessageKey, key);
      expect(h.controller.billing.plans, plans);
      expect(h.gateway.openedOwners, isEmpty);
    });
  }

  for (final (String code, String key) in const <(String, String)>[
    ('unavailable', 'billing.storeUnavailable'),
    ('network', 'billing.catalogError'),
  ]) {
    test('a guest checkout whose catalogue cannot be read ($code) says why, '
        'until it can', () async {
      final h = _Harness();
      addTearDown(h.close);
      await h.controller.initialize();
      await h.controller.billing.loadPlans();
      h.gateway.plansFailure = PlayBillingException(code);
      expect(await h.controller.beginGuestPurchase(_monthly), isFalse);
      expect(h.controller.guestMessageKey, key);
      expect(h.gateway.openedOwners, isEmpty);

      h.gateway.plansFailure = null;
      await h.controller.billing.loadPlans();
      expect(h.controller.billing.plans, <PlaySubscriptionPlan>[_monthly]);
      expect(h.controller.guestMessageKey, isNull);
    });
  }

  test(
    'email_exists preserves the guest token, premium access, device and connected VPN',
    () async {
      final h = await _signedInGuest();
      addTearDown(h.close);
      h.api.onClaim = (_, _, _) async =>
          throw const ApiException(statusCode: 409, errorCode: 'email_exists');
      expect(
        await h.controller.claimGuestAccount(
          email: 'existing@example.test',
          password: 'fixture-password',
        ),
        isFalse,
      );
      expect(h.controller.profile?.isGuest, isTrue);
      expect(h.controller.token, 'guest-token');
      expect(h.controller.currentDeviceId, 'device-fixture');
      expect(h.controller.tunnelState.phase, VpnRuntimePhase.connected);
      expect(h.controller.billing.subscription?.hasAccess, isTrue);
      expect(h.store.sessionWrites, isEmpty);
      expect(h.store.replacements, isEmpty);
      expect(h.store.clearCalls, 0);
      expect(h.tunnel.disconnectCalls, 0);
      expect(h.tunnel.clearedIdentities, isEmpty);
      expect(h.controller.guestMessageKey, 'guest.emailExists');
    },
  );

  test(
    'claim success adopts personal permissions without changing the token or native session',
    () async {
      final h = await _signedInGuest();
      addTearDown(h.close);
      h.api.onClaim = (_, _, _) async {
        h.api.profiles['guest-token'] = _claimed();
        return const GuestClaimResult(
          emailVerified: false,
          verificationEmailSent: true,
        );
      };
      expect(
        await h.controller.claimGuestAccount(
          email: 'new@example.test',
          password: 'fixture-password',
        ),
        isTrue,
      );
      expect(h.controller.profile?.isGuest, isFalse);
      expect(h.controller.profile?.profileRedacted, isFalse);
      expect(h.controller.profile?.canManageAccount, isTrue);
      expect(h.controller.token, 'guest-token');
      expect(h.controller.currentDeviceId, 'device-fixture');
      expect(h.controller.tunnelState.phase, VpnRuntimePhase.connected);
      expect(h.store.sessionWrites, isEmpty);
      expect(h.store.replacements, isEmpty);
      expect(h.store.clearCalls, 0);
      expect(h.tunnel.disconnectCalls, 0);
      expect(h.tunnel.clearedIdentities, isEmpty);
    },
  );

  test(
    'another guest session observing a claim keeps redacted permissions and VPN access',
    () async {
      final h = await _signedInGuest();
      addTearDown(h.close);
      h.api.profiles['guest-token'] = _claimed(redacted: true);
      await h.controller.refreshGuestAccount();
      expect(h.controller.profile?.isGuest, isFalse);
      expect(h.controller.profile?.profileRedacted, isTrue);
      expect(h.controller.profile?.canManageAccount, isFalse);
      expect(h.controller.profile?.canClaimAccount, isFalse);
      expect(h.controller.profile?.email, isEmpty);
      expect(h.controller.token, 'guest-token');
      expect(h.controller.tunnelState.phase, VpnRuntimePhase.connected);
      expect(h.store.sessionWrites, isEmpty);
      expect(h.store.replacements, isEmpty);
      expect(h.store.clearCalls, 0);
      expect(h.tunnel.disconnectCalls, 0);
    },
  );

  test(
    'GET me reconciles a successful claim when the HTTP response was lost',
    () async {
      final h = await _signedInGuest();
      addTearDown(h.close);
      h.api.onClaim = (_, _, _) async {
        h.api.profiles['guest-token'] = _claimed();
        throw const ApiNetworkException();
      };
      final beforeMe = h.api.meTokens.length;
      expect(
        await h.controller.claimGuestAccount(
          email: 'new@example.test',
          password: 'fixture-password',
        ),
        isTrue,
      );
      expect(h.api.claimCalls, 1);
      expect(h.api.meTokens.length, greaterThan(beforeMe));
      expect(h.controller.profile?.isGuest, isFalse);
      expect(h.controller.token, 'guest-token');
      expect(h.controller.currentDeviceId, 'device-fixture');
      expect(h.controller.tunnelState.phase, VpnRuntimePhase.connected);
      expect(h.store.sessionWrites, isEmpty);
      expect(h.store.replacements, isEmpty);
      expect(h.store.clearCalls, 0);
      expect(h.tunnel.disconnectCalls, 0);
    },
  );

  test(
    'a pending restored receipt never unlocks premium or opens another checkout',
    () async {
      final h = _Harness();
      addTearDown(h.close);
      h.gateway.owned = <PlayPurchase>[
        const PlayPurchase(
          productId: 'premium',
          purchaseToken: 'pending-fixture',
          state: 'pending',
          obfuscatedAccountId: 'owner-fixture',
          acknowledged: false,
        ),
      ];
      h.api.onRestore = (_, credential) async {
        expect(h.store.pendingCredential, credential);
        return GuestRestoreResult(
          session: _session('guest-token'),
          userId: 'guest-fixture',
          purchaseStatus: 'pending',
          subscription: _inactive,
        );
      };
      await h.controller.initialize();
      await h.controller.restoreGuestPurchases();
      expect(h.api.restoredTokens, <String>['pending-fixture']);
      expect(h.controller.billing.subscription?.hasAccess, isFalse);
      expect(h.controller.billing.purchaseAllowed, isFalse);
      expect(h.gateway.openedOwners, isEmpty);
      expect(h.controller.profile?.isGuest, isTrue);

      // After recovery the paywall is signed in. Further restores run on
      // Billing directly and must retire the guest's pending explanation.
      expect(h.controller.guestMessageKey, 'billing.pending');
      h.api.subscription = _active;
      h.gateway.owned = const [
        PlayPurchase(
          productId: 'premium',
          purchaseToken: 'pending-fixture',
          state: 'purchased',
          obfuscatedAccountId: 'owner-fixture',
          acknowledged: true,
        ),
      ];
      await h.controller.billing.restorePurchases();
      expect(h.controller.billing.hasUnsettledPurchase, isFalse);
      expect(h.controller.billing.messageKey, 'billing.restored');
      expect(h.controller.guestMessageKey, isNull);
    },
  );

  testWidgets('the guest relay asks to restore once processing retries end', (
    tester,
  ) async {
    final h = await _signedInGuest(
      tunnelState: const VpnRuntimeState(phase: VpnRuntimePhase.idle),
    );
    addTearDown(h.close);
    await tester.pump();
    h.api.subscription = _inactive;
    h.api.verificationStatus = 'processing';
    h.gateway.owned = [_purchase];
    await h.controller.restoreGuestPurchases();
    expect(h.controller.guestMessageKey, 'billing.verifying');
    for (final seconds in [2, 4, 8, 12, 16]) {
      await tester.pump(Duration(seconds: seconds));
    }
    expect(h.api.verifiedTokens, hasLength(6));
    expect(h.controller.guestMessageKey, 'billing.verificationError');
    expect(h.controller.billing.hasUnsettledPurchase, isTrue);
    await h.close();
  });

  for (final pending in [true, false]) {
    for (final remainingFirst in [true, false]) {
      testWidgets(
        'the guest still sees the ${pending ? 'pending' : 'unverified'} '
        'receipt when another settles (remainingFirst=$remainingFirst)',
        (tester) async {
          final h = await _signedInGuest(
            tunnelState: const VpnRuntimeState(phase: VpnRuntimePhase.idle),
          );
          addTearDown(h.close);
          await tester.pump();
          h.api.subscription = _inactive;
          final remaining = PlayPurchase(
            productId: 'premium',
            purchaseToken: 'remaining',
            state: pending ? 'pending' : 'purchased',
            obfuscatedAccountId: 'owner-fixture',
            acknowledged: false,
          );
          h.gateway.owned = remainingFirst
              ? [remaining, _purchase]
              : [_purchase, remaining];
          int checks(String token) =>
              h.api.verifiedTokens.where((id) => id == token).length;
          h.api.verificationFor = (token) {
            final isRemaining = token == remaining.purchaseToken;
            if (isRemaining && pending) {
              return const BillingVerification(
                purchaseStatus: 'pending',
                subscription: _inactive,
              );
            }
            if (!isRemaining && checks(token) == 4) {
              return const BillingVerification(
                purchaseStatus: 'verified',
                subscription: _inactive,
              );
            }
            return BillingVerification(
              purchaseStatus: 'processing',
              subscription: _inactive,
              retryAfter: Duration(seconds: isRemaining ? 1 : 3),
            );
          };

          final billing = h.controller.billing;
          await h.controller.restoreGuestPurchases();
          // At 5 s the remaining receipt has spent its retries, unless pending.
          // The other still has a verification due at 9 s.
          for (final seconds in [0, 3, 2, 1]) {
            await tester.pump(Duration(seconds: seconds));
            expect(
              h.controller.guestMessageKey,
              pending ? 'billing.pending' : 'billing.verifying',
            );
          }
          final block = pending
              ? PurchaseBlock.paymentPending
              : PurchaseBlock.unverified;
          for (final seconds in [3, 171]) {
            await tester.pump(Duration(seconds: seconds));
            expect(checks(remaining.purchaseToken), pending ? 1 : 6);
            expect(checks(_purchase.purchaseToken), 4);
            expect(billing.isBusy, isFalse);
            expect(billing.purchaseAllowed, isFalse);
            expect(billing.purchaseBlock, block);
            expect(billing.messageKey, block.messageKey);
            expect(h.controller.guestMessageKey, block.messageKey);
          }

          await billing.loadPlans();
          expect(billing.messageKey, isNull);
          expect(h.controller.guestMessageKey, block.messageKey);
          h.gateway.owned = const [];
          await billing.restorePurchases();
          expect(h.controller.guestMessageKey, isNull);
          expect(billing.hasUnsettledPurchase, isFalse);
          await h.close();
        },
      );
    }
  }

  test('a failed verification of another receipt keeps the pending payment '
      'visible after a guest restore', () async {
    final h = await _signedInGuest();
    addTearDown(h.close);
    h.api.subscription = _inactive;
    const pending = PlayPurchase(
      productId: 'premium',
      purchaseToken: 'pending',
      state: 'pending',
      obfuscatedAccountId: 'owner-fixture',
      acknowledged: false,
    );
    h.gateway.owned = const [pending, _purchase];
    h.api.verificationFor = (token) {
      if (token == _purchase.purchaseToken) throw const ApiNetworkException();
      return const BillingVerification(
        purchaseStatus: 'pending',
        subscription: _inactive,
      );
    };

    final billing = h.controller.billing;
    await h.controller.restoreGuestPurchases();
    expect(
      h.api.verifiedTokens,
      containsAllInOrder([pending.purchaseToken, _purchase.purchaseToken]),
    );
    expect(billing.purchaseBlock, PurchaseBlock.paymentPending);
    expect(billing.messageKey, 'billing.pending');
    expect(h.controller.guestMessageKey, 'billing.pending');
    expect(billing.purchaseAllowed, isFalse);

    // The failed verification still needs a restore once the payment leaves.
    h.gateway.owned = const [_purchase];
    await h.controller.restoreGuestPurchases();
    expect(billing.purchaseBlock, PurchaseBlock.unverified);
    expect(billing.messageKey, 'billing.verificationError');
    expect(h.controller.guestMessageKey, 'billing.verificationError');
    expect(billing.purchaseAllowed, isFalse);
  });

  for (final (String relayed, bool suspended, String? refusal)
      in const <(String, bool, String?)>[
        ('billing.playOnHold', true, null),
        ('billing.inactive', false, null),
        (
          'billing.playReceiptUnlinked',
          false,
          'google_play_purchase_unsupported',
        ),
        ('billing.verificationError', false, 'google_play_unavailable'),
      ]) {
    test('a guest no longer reads "$relayed" once access is back', () async {
      final h = await _signedInGuest();
      addTearDown(h.close);
      h.api.subscription = BillingSubscription(
        status: suspended ? 'past_due' : 'inactive',
        hasAccess: false,
        provider: 'google_play',
      );
      h.gateway.owned = <PlayPurchase>[
        PlayPurchase(
          productId: 'premium',
          purchaseToken: 'purchase-fixture',
          state: 'purchased',
          obfuscatedAccountId: 'owner-fixture',
          acknowledged: true,
          suspended: suspended,
        ),
      ];
      h.api.verifyFailure = refusal == null
          ? null
          : ApiException(
              statusCode: refusal.endsWith('unavailable') ? 503 : 409,
              errorCode: refusal,
            );
      await h.controller.restoreGuestPurchases();
      expect(h.controller.guestMessageKey, relayed);
      // Nothing changed yet: the explanation stays.
      await h.controller.billing.refreshSubscription();
      expect(h.controller.guestMessageKey, relayed);

      // Paid again in Play: the next restore finds the access.
      h.api.subscription = _active;
      h.api.verifyFailure = null;
      h.gateway.owned = <PlayPurchase>[_purchase];
      await h.controller.billing.restorePurchases();
      expect(h.controller.billing.subscription?.hasAccess, isTrue);
      expect(h.controller.guestMessageKey, isNull);
    });
  }

  for (final (String relayed, NetworkReachability? reachability)
      in const <(String, NetworkReachability?)>[
        ('billing.readError', null),
        ('network.offline', NetworkReachability.offline),
        ('network.apiUnreachable', NetworkReachability.online),
      ]) {
    test('a guest no longer reads "$relayed" once the purchases can be read '
        'again', () async {
      final h = _Harness(
        tunnel: reachability == null ? null : _ReachabilityTunnel(reachability),
      );
      addTearDown(h.close);
      h.store.storedSession = _session('guest-token');
      h.store.credential = _credential;
      await h.controller.initialize();
      await pumpEventQueue();
      h.api.subscriptionFailure = const ApiNetworkException(stage: 'connect');
      await h.controller.restoreGuestPurchases();
      expect(h.controller.guestMessageKey, relayed);
      // Still out of reach: the explanation stays.
      await h.controller.billing.refreshSubscription();
      expect(h.controller.guestMessageKey, relayed);

      h.api.subscriptionFailure = null;
      await h.controller.billing.loadPlans();
      expect(h.controller.billing.purchaseAllowed, isTrue);
      expect(h.controller.guestMessageKey, isNull);
    });
  }

  for (final buys in <bool>[false, true]) {
    test('a guest no longer reads that its '
        '${buys ? 'purchase' : 'restoration'} failed once access is back',
        () async {
      final h = _Harness();
      addTearDown(h.close);
      h.store.storedSession = _session('guest-token');
      h.store.credential = _credential;
      h.api.onMe = (_) async => throw const ApiNetworkException();
      await h.controller.initialize();
      await pumpEventQueue();
      expect(h.controller.isSignedIn, isFalse);
      h.gateway.owned = <PlayPurchase>[_purchase];
      h.api
        ..onRestore = ((_, _) async => throw const ApiNetworkException())
        ..onCreate = ((_) async => throw const ApiNetworkException());
      if (buys) {
        await h.controller.beginGuestPurchase(_monthly);
      } else {
        await h.controller.restoreGuestPurchases();
      }
      expect(
        h.controller.guestMessageKey,
        buys ? 'billing.purchaseError' : 'guest.restoreError',
      );
      h.api
        ..onMe = null
        ..onRestore = null
        ..onCreate = null
        ..subscription = _active;
      await h.controller.retryAccountRestoration();
      await pumpEventQueue();
      await h.controller.billing.onAppResumed();
      await pumpEventQueue();
      expect(h.controller.billing.subscription?.hasAccess, isTrue);
      expect(h.controller.guestMessageKey, isNull);
    });
  }

  test('a guest with an access still reads that its account was not created',
      () async {
    final h = await _signedInGuest();
    addTearDown(h.close);
    h.api.subscription = _active;
    await h.controller.billing.onAppResumed();
    h.api.onClaim = (_, _, _) async => throw const ApiException(
      statusCode: 503,
      errorCode: 'server_busy',
    );
    await h.controller.claimGuestAccount(
      email: 'new@example.test',
      password: 'fixture-password',
    );
    await h.controller.billing.onAppResumed();
    await pumpEventQueue();
    expect(h.controller.billing.subscription?.hasAccess, isTrue);
    expect(h.controller.guestMessageKey, 'guest.serviceUnavailable');
  });

  test('a guest no longer reads that there is nothing to restore once access '
      'is back, nor that it was restored once it has ended', () async {
    final h = _Harness();
    addTearDown(h.close);
    h.store.storedSession = _session('guest-token');
    h.store.credential = _credential;
    await h.controller.initialize();
    await pumpEventQueue();
    await h.controller.restoreGuestPurchases();
    expect(h.controller.guestMessageKey, 'billing.restoreEmpty');
    await h.controller.billing.loadPlans();
    expect(h.controller.guestMessageKey, 'billing.restoreEmpty');

    h.gateway.owned = <PlayPurchase>[_purchase];
    h.api.subscription = _active;
    await h.controller.billing.onAppResumed();
    expect(h.controller.billing.subscription?.hasAccess, isTrue);
    expect(h.controller.guestMessageKey, isNull);

    await h.controller.restoreGuestPurchases();
    expect(h.controller.guestMessageKey, 'billing.restored');
    h.api.subscription = _inactive;
    await h.controller.billing.refreshSubscription();
    expect(h.controller.guestMessageKey, isNull);
  });

  test('a guest no longer reads that the offer has changed once access is '
      'back', () async {
    final h = await _signedInGuest();
    addTearDown(h.close);
    h.api.subscription = _inactive;
    await h.controller.billing.refreshSubscription();
    // The price shown to the guest is no longer the one Play sells.
    await h.controller.beginGuestPurchase(
      const PlaySubscriptionPlan(
        productId: 'premium',
        basePlanId: 'monthly',
        offerToken: 'former-offer',
        formattedPrice: '3,99',
        currencyCode: 'EUR',
        billingPeriod: 'P1M',
        priceAmountMicros: 3990000,
      ),
    );
    expect(h.gateway.openedOwners, isEmpty);
    expect(h.controller.guestMessageKey, 'billing.offerChanged');
    await h.controller.billing.refreshSubscription();
    expect(h.controller.guestMessageKey, 'billing.offerChanged');

    h.api.subscription = _active;
    await h.controller.billing.refreshSubscription();
    expect(h.controller.guestMessageKey, isNull);
  });

  test(
    'registered-owner restoration refusal preserves the cached session and credentials without fallback',
    () async {
      final h = _Harness();
      addTearDown(h.close);
      final cachedSession = _session('cached-token');
      h.store.storedSession = cachedSession;
      h.store.credential = _credential;
      h.store.deviceIds['guest-fixture'] = 'device-fixture';
      h.tunnel.state = const VpnRuntimeState(
        phase: VpnRuntimePhase.connected,
        protocol: VpnProtocol.wireGuard,
      );
      h.api.onMe = (_) async => throw const ApiNetworkException();
      h.gateway.owned = <PlayPurchase>[_purchase];
      h.api.onRestore = (_, credential) async {
        expect(h.store.pendingCredential, _credential);
        expect(credential, _credential);
        throw const ApiException(
          statusCode: 409,
          errorCode: 'account_login_required',
        );
      };
      await h.controller.initialize();
      h.store.sessionWrites.clear();
      await h.controller.restoreGuestPurchases();
      expect(h.api.restoredTokens, <String>['purchase-fixture']);
      expect(h.api.restoredCredentials, <String>[_credential]);
      expect(h.controller.token, 'cached-token');
      expect(h.store.storedSession, same(cachedSession));
      expect(h.controller.isSignedIn, isFalse);
      expect(h.store.credential, _credential);
      expect(h.store.pendingCredential, _credential);
      expect(h.store.deviceIds['guest-fixture'], 'device-fixture');
      expect(h.store.clearCalls, 0);
      expect(h.store.sessionWrites, isEmpty);
      expect(h.tunnel.disconnectCalls, 0);
      expect(h.tunnel.clearedIdentities, isEmpty);
      expect(h.tunnel.state.phase, VpnRuntimePhase.connected);
      expect(h.tunnel.wireGuardKeys['guest-fixture'], _wireGuardPublicKey);
      expect(h.gateway.openedOwners, isEmpty);
      expect(h.controller.guestMessageKey, 'guest.loginRequired');
    },
  );

  test(
    'signed-in receipt verification conflict does not wipe premium rights or the connected guest',
    () async {
      final h = await _signedInGuest();
      addTearDown(h.close);
      h.gateway.owned = <PlayPurchase>[_purchase];
      h.api.verifyFailure = const ApiException(
        statusCode: 409,
        errorCode: 'google_play_account_mismatch',
      );
      await h.controller.restoreGuestPurchases();
      expect(h.api.verifiedTokens, <String>['purchase-fixture']);
      expect(h.controller.token, 'guest-token');
      expect(h.controller.profile?.isGuest, isTrue);
      expect(h.controller.currentDeviceId, 'device-fixture');
      expect(h.controller.tunnelState.phase, VpnRuntimePhase.connected);
      expect(h.controller.billing.subscription?.hasAccess, isTrue);
      expect(h.store.credential, _credential);
      expect(h.store.clearCalls, 0);
      expect(h.store.sessionWrites, isEmpty);
      expect(h.tunnel.disconnectCalls, 0);
      expect(h.tunnel.clearedIdentities, isEmpty);
      expect(h.gateway.openedOwners, isEmpty);
    },
  );

  test('a stalled profile read cannot hold the next account', () async {
    final h = await _signedInGuest();
    addTearDown(h.close);
    await pumpEventQueue();
    final pending = Completer<UserProfile>();
    h.api.onMe = (_) => pending.future;
    final oldRead = h.controller.refreshGuestAccount();
    await pumpEventQueue();
    h.api.onMe = null;
    await h.controller.signOut();
    expect(
      await h.controller.signIn(
        email: 'existing@example.test',
        password: 'fixture-password',
      ),
      isTrue,
    );
    await pumpEventQueue();
    h.api.meTokens.clear();
    final nextRead = h.controller.refreshGuestAccount();
    await pumpEventQueue();
    expect(h.api.meTokens, ['registered-token']);
    pending.complete(_guest());
    expect(await oldRead, isFalse);
    expect(await nextRead, isTrue);
    expect(h.controller.token, 'registered-token');
    expect(h.api.meTokens, ['registered-token']);
  });

  test(
    'confirmed voluntary logout disables automatic guest recovery and retains its credential',
    () async {
      final h = await _signedInGuest();
      addTearDown(h.close);
      h.events.clear();
      await h.controller.signOut();
      expect(h.events, contains('store.clearSession'));
      expect(h.store.autoResume, isFalse);
      expect(h.store.credential, _credential);
      expect(h.controller.isSignedIn, isFalse);
      await h.controller.onAppResumed();
      expect(h.api.createdCredentials, isEmpty);
      expect(h.controller.isSignedIn, isFalse);
    },
  );

  test(
    'a rejected separate login preserves the subscribed guest and connected VPN',
    () async {
      final h = await _signedInGuest();
      addTearDown(h.close);
      h.api.onLogin = (_, _) async => throw const ApiException(
        statusCode: 401,
        errorCode: 'invalid_credentials',
      );
      expect(
        await h.controller.signIn(
          email: 'existing@example.test',
          password: 'incorrect-fixture',
        ),
        isFalse,
      );
      _expectSeparateLoginPreservedGuest(h);
      expect(h.api.loginCalls, 1);
      expect(h.api.meTokens, isNot(contains('registered-token')));
      expect(h.controller.notice, isNotNull);
      expect(h.controller.isAuthenticating, isFalse);
    },
  );

  test(
    'a refused candidate profile preserves the subscribed guest and connected VPN',
    () async {
      final h = await _signedInGuest();
      addTearDown(h.close);
      h.api.onMe = (token) async {
        if (token == 'registered-token') {
          throw const ApiException(statusCode: 403, errorCode: 'forbidden');
        }
        return h.api.profiles[token]!;
      };
      expect(
        await h.controller.signIn(
          email: 'existing@example.test',
          password: 'fixture-password',
        ),
        isFalse,
      );
      _expectSeparateLoginPreservedGuest(h);
      expect(h.api.meTokens, contains('registered-token'));
      expect(h.controller.notice, isNotNull);
    },
  );

  for (final candidate in <UserProfile>[
    _guest(userId: 'registered-fixture'),
    const UserProfile(
      userId: 'registered-fixture',
      profileRedacted: true,
      canManageAccount: false,
    ),
    const UserProfile(userId: 'registered-fixture', canManageAccount: false),
  ]) {
    test(
      'a restricted separate profile preserves the guest (${candidate.identityKind}/${candidate.profileRedacted}/${candidate.canManageAccount})',
      () async {
        final h = await _signedInGuest();
        addTearDown(h.close);
        h.api.profiles['registered-token'] = candidate;
        expect(
          await h.controller.signIn(
            email: 'existing@example.test',
            password: 'fixture-password',
          ),
          isFalse,
        );
        _expectSeparateLoginPreservedGuest(h);
      },
    );
  }

  test(
    'a proven separate account replaces the guest without claiming or transferring its purchase and device',
    () async {
      final h = await _signedInGuest();
      addTearDown(h.close);
      final ownedQueries = h.gateway.ownedQueries;
      expect(
        await h.controller.signIn(
          email: 'existing@example.test',
          password: 'fixture-password',
        ),
        isTrue,
      );
      expect(h.controller.profile?.userId, 'registered-fixture');
      expect(h.controller.profile?.isGuest, isFalse);
      expect(h.controller.token, 'registered-token');
      expect(h.store.storedSession?.accessToken, 'registered-token');
      expect(h.controller.currentDeviceId, isNull);
      expect(h.store.sessionWrites, <String?>[null, 'registered-fixture']);
      expect(h.store.autoResume, isFalse);
      expect(h.store.clearCalls, 1);
      expect(h.tunnel.disconnectCalls, 1);
      expect(h.controller.tunnelState.phase, VpnRuntimePhase.idle);
      expect(h.api.logoutTokens, <String>['guest-token']);
      expect(
        h.events.indexOf('api.me:registered-token'),
        lessThan(h.events.indexOf('store.clearSession')),
      );
      expect(h.store.credential, _credential);
      expect(h.store.deviceIds['guest-fixture'], 'device-fixture');
      expect(h.store.deviceIds.containsKey('registered-fixture'), isFalse);
      expect(h.tunnel.wireGuardKeys['guest-fixture'], _wireGuardPublicKey);
      expect(h.tunnel.wireGuardKeys.containsKey('registered-fixture'), isFalse);
      expect(h.tunnel.clearedIdentities, isEmpty);
      expect(h.api.claimCalls, 0);
      expect(h.api.restoredTokens, isEmpty);
      expect(h.api.verifiedTokens, isEmpty);
      expect(h.api.registeredKeys, isEmpty);
      expect(h.store.replacements, isEmpty);
      expect(h.gateway.ownedQueries, ownedQueries);
      expect(h.gateway.openedOwners, isEmpty);
      expect(h.controller.isAuthenticating, isFalse);
    },
  );

  // Audit of 9/12/2026, B9: the form offers its credentials to the password
  // manager when the controller says the server accepted them, and drops
  // them whenever it goes away. A separate login ends the guest session, and
  // with it the whole screen, before it returns: it says so before that end.
  test('an accepted separate login tells the form before the guest session '
      'ends', () async {
    final h = await _signedInGuest();
    addTearDown(h.close);
    var guestShown = false;
    expect(
      await h.controller.signIn(
        email: 'existing@example.test',
        password: 'fixture-password',
        onCredentialsAccepted: () {
          h.events.add('form.accepted');
          guestShown =
              h.controller.profile?.isGuest == true &&
              h.controller.sessionTermination == null;
        },
      ),
      isTrue,
    );
    expect(h.events.where((event) => event == 'form.accepted'), hasLength(1));
    expect(
      h.events.indexOf('api.me:registered-token'),
      lessThan(h.events.indexOf('form.accepted')),
    );
    expect(
      h.events.indexOf('form.accepted'),
      lessThan(h.events.indexOf('store.clearSession')),
    );
    expect(guestShown, isTrue);
  });

  for (final (String refusal, void Function(_Harness) arrange)
      in <(String, void Function(_Harness))>[
        (
          'invalid credentials',
          (h) => h.api.onLogin = (_, _) async => throw const ApiException(
            statusCode: 401,
            errorCode: 'invalid_credentials',
          ),
        ),
        (
          'too many attempts',
          (h) => h.api.onLogin = (_, _) async => throw const ApiException(
            statusCode: 429,
            errorCode: 'rate_limited',
          ),
        ),
        (
          'a restricted account',
          (h) => h.api.profiles['registered-token'] = const UserProfile(
            userId: 'registered-fixture',
            profileRedacted: true,
            canManageAccount: false,
          ),
        ),
      ]) {
    test('a separate login refused ($refusal) never tells the form', () async {
      final h = await _signedInGuest();
      addTearDown(h.close);
      arrange(h);
      var accepted = 0;
      expect(
        await h.controller.signIn(
          email: 'existing@example.test',
          password: 'fixture-password',
          onCredentialsAccepted: () => accepted++,
        ),
        isFalse,
      );
      expect(accepted, 0);
      expect(
        h.controller.notice?.messageKey == 'notice.tooManyAttempts',
        refusal == 'too many attempts',
      );
      _expectSeparateLoginPreservedGuest(h);
    });
  }

  test('a sign-in without a session tells the form once accepted, before its '
      'session is written', () async {
    final h = _Harness();
    addTearDown(h.close);
    await h.controller.initialize();
    final writesAtAcceptance = <String?>[];
    var accepted = 0;
    expect(
      await h.controller.signIn(
        email: 'existing@example.test',
        password: 'fixture-password',
        onCredentialsAccepted: () {
          accepted++;
          writesAtAcceptance.addAll(h.store.sessionWrites);
        },
      ),
      isTrue,
    );
    expect(accepted, 1);
    expect(writesAtAcceptance, isEmpty);
    expect(h.store.sessionWrites, isNotEmpty);
    expect(h.controller.profile?.userId, 'registered-fixture');
  });

  test('a sign-in without a session refused for its credentials never tells '
      'the form', () async {
    final h = _Harness();
    addTearDown(h.close);
    await h.controller.initialize();
    h.api.onLogin = (_, _) async => throw const ApiException(
      statusCode: 401,
      errorCode: 'invalid_credentials',
    );
    var accepted = 0;
    expect(
      await h.controller.signIn(
        email: 'existing@example.test',
        password: 'incorrect-fixture',
        onCredentialsAccepted: () => accepted++,
      ),
      isFalse,
    );
    expect(accepted, 0);
    expect(h.api.loginCalls, 1);
    expect(h.store.sessionWrites, isEmpty);
    expect(h.controller.notice, isNotNull);
  });

  for (final refused in [false, true]) {
    test('a delayed guest profile cannot undo a successful claim '
        '(refused: $refused)', () async {
      final h = await _signedInGuest();
      addTearDown(h.close);
      await pumpEventQueue();
      final entered = Completer<void>();
      final delayed = Completer<UserProfile>();
      h.api.onMe = (token) async {
        if (!entered.isCompleted) {
          entered.complete();
          return delayed.future;
        }
        return h.api.profiles[token]!;
      };
      final resume = h.controller.onAppResumed();
      await entered.future;
      expect(h.controller.isGuestActionBusy, isFalse);
      h.api.onClaim = (_, _, _) async {
        h.api.profiles['guest-token'] = _claimed();
        return const GuestClaimResult(
          emailVerified: false,
          verificationEmailSent: true,
        );
      };
      expect(
        await h.controller.claimGuestAccount(
          email: 'new@example.test',
          password: 'fixture-password',
        ),
        isTrue,
      );
      expect(h.controller.profile?.isGuest, isFalse);
      expect(h.store.credential, isNull);
      if (refused) {
        delayed.completeError(
          const ApiException(statusCode: 401, errorCode: 'unauthorized'),
        );
      } else {
        delayed.complete(_guest());
      }
      await resume;
      await pumpEventQueue();
      expect(h.controller.profile?.isGuest, isFalse);
      expect(h.controller.profile?.canManageAccount, isTrue);
      expect(h.controller.token, 'guest-token');
      expect(h.controller.mayNeedEmailVerification, isTrue);
      expect(h.store.clearCalls, 0);
    });
  }

  test('a claim tells the form once the account holds its credentials, '
      'before the claim shows that account', () async {
    final h = await _signedInGuest();
    addTearDown(h.close);
    // Another guest refresh may show the claimed account first (the claim
    // page keeps its form until the claim answers): let the one this setup
    // started end before claiming.
    await pumpEventQueue();
    h.api.onClaim = (_, _, _) async {
      h.api.profiles['guest-token'] = _claimed();
      return const GuestClaimResult(
        emailVerified: false,
        verificationEmailSent: true,
      );
    };
    // Whether the profile each notification shows is a guest's.
    final shown = <bool?>[];
    void listener() => shown.add(h.controller.profile?.isGuest);
    h.controller.addListener(listener);
    List<bool?>? shownAtAcceptance;
    String? credentialAtAcceptance;
    var accepted = 0;
    expect(
      await h.controller.claimGuestAccount(
        email: 'new@example.test',
        password: 'fixture-password',
        onCredentialsAccepted: () {
          accepted++;
          shownAtAcceptance = List<bool?>.of(shown);
          credentialAtAcceptance = h.store.credential;
        },
      ),
      isTrue,
    );
    h.controller.removeListener(listener);
    expect(accepted, 1);
    expect(shownAtAcceptance, isNot(contains(false)));
    expect(shown, contains(false));
    expect(credentialAtAcceptance, _credential);
  });

  for (final (
        String refusal,
        String messageKey,
        void Function(_Harness) arrange,
      )
      in <(String, String, void Function(_Harness))>[
        (
          'an existing email',
          'guest.emailExists',
          (h) => h.api.onClaim = (_, _, _) async => throw const ApiException(
            statusCode: 409,
            errorCode: 'email_exists',
          ),
        ),
        (
          'a web checkout awaiting payment confirmation',
          'notice.checkoutPending',
          (h) => h.api.onClaim = (_, _, _) async => throw const ApiException(
            statusCode: 409,
            errorCode: 'guest_checkout_pending',
          ),
        ),
        (
          'a paid web purchase awaiting a claim',
          'notice.claimPending',
          (h) => h.api.onClaim = (_, _, _) async => throw const ApiException(
            statusCode: 409,
            errorCode: 'guest_claim_pending',
          ),
        ),
        (
          'an account to sign in to',
          'guest.loginRequired',
          (h) => h.api.onClaim = (_, _, _) async {
            h.api.profiles['guest-token'] = _claimed(redacted: true);
            throw const ApiException(
              statusCode: 409,
              errorCode: 'account_login_required',
            );
          },
        ),
      ]) {
    test('a claim refused ($refusal) never tells the form', () async {
      final h = await _signedInGuest();
      addTearDown(h.close);
      arrange(h);
      var accepted = 0;
      expect(
        await h.controller.claimGuestAccount(
          email: 'new@example.test',
          password: 'fixture-password',
          onCredentialsAccepted: () => accepted++,
        ),
        isFalse,
      );
      expect(accepted, 0);
      expect(h.controller.guestMessageKey, messageKey);
      expect(h.controller.token, 'guest-token');
      expect(h.controller.tunnelState.phase, VpnRuntimePhase.connected);
      expect(h.tunnel.disconnectCalls, 0);
    });
  }

  group('a claim sent with a token the server refuses', () {
    test('renews the guest session, then creates the account once', () async {
      final h = await _signedInGuest();
      addTearDown(h.close);
      await pumpEventQueue();
      _renewRefusedGuestToken(h);
      final claims = <String>[];
      h.api.onClaim = (token, _, _) async {
        claims.add(token);
        if (token == 'guest-token') {
          throw const ApiException(statusCode: 401, errorCode: 'unauthorized');
        }
        h.api.onMe = (_) async => _claimed();
        return const GuestClaimResult(
          emailVerified: false,
          verificationEmailSent: true,
        );
      };
      var accepted = 0;
      expect(
        await h.controller.claimGuestAccount(
          email: 'new@example.test',
          password: 'fixture-password',
          onCredentialsAccepted: () => accepted++,
        ),
        isTrue,
      );
      expect(claims, <String>['guest-token', 'renewed-token']);
      expect(accepted, 1);
      expect(h.api.createdCredentials, <String>[_credential]);
      expect(h.store.replacements, <String>['renewed-token']);
      expect(h.controller.profile?.canManageAccount, isTrue);
      expect(h.controller.guestMessageKey, 'guest.claimSuccess');
      expect(h.controller.isGuestActionBusy, isFalse);
      // The renewal and the conversion keep the device and its live tunnel.
      expect(h.controller.currentDeviceId, 'device-fixture');
      expect(h.controller.tunnelState.phase, VpnRuntimePhase.connected);
      expect(h.store.clearCalls, 0);
      expect(h.tunnel.disconnectCalls, 0);
    });

    test('never renews twice', () async {
      final h = await _signedInGuest();
      addTearDown(h.close);
      await pumpEventQueue();
      _renewRefusedGuestToken(h);
      var renewedReads = 0;
      h.api.onMe = (token) async {
        // The renewal verifies its new token once; it is refused afterwards.
        if (token == 'renewed-token' && ++renewedReads == 1) return _guest();
        throw const ApiException(statusCode: 401, errorCode: 'unauthorized');
      };
      h.api.onClaim = (_, _, _) async =>
          throw const ApiException(statusCode: 401, errorCode: 'unauthorized');
      expect(
        await h.controller.claimGuestAccount(
          email: 'new@example.test',
          password: 'fixture-password',
        ),
        isFalse,
      );
      expect(h.api.claimCalls, 2);
      expect(h.api.createdCredentials, hasLength(1));
      expect(h.controller.guestMessageKey, 'guest.serviceUnavailable');
      expect(h.controller.isGuestActionBusy, isFalse);
      expect(h.store.clearCalls, 0);
      expect(h.tunnel.disconnectCalls, 0);
    });

    test('keeps the guest when the renewal cannot run now', () async {
      final h = await _signedInGuest();
      addTearDown(h.close);
      await pumpEventQueue();
      _renewRefusedGuestToken(h);
      h.api.onClaim = (_, _, _) async =>
          throw const ApiException(statusCode: 401, errorCode: 'unauthorized');
      h.api.onCreate = (_) async => throw const ApiNetworkException();
      expect(
        await h.controller.claimGuestAccount(
          email: 'new@example.test',
          password: 'fixture-password',
        ),
        isFalse,
      );
      expect(h.api.claimCalls, 1);
      expect(h.controller.guestMessageKey, 'guest.serviceUnavailable');
      expect(h.controller.token, 'guest-token');
      expect(h.controller.profile?.isGuest, isTrue);
      expect(h.controller.tunnelState.phase, VpnRuntimePhase.connected);
      expect(h.store.clearCalls, 0);
    });

    test('ends the guest session once its credential is refused too', () async {
      final h = await _signedInGuest();
      addTearDown(h.close);
      await pumpEventQueue();
      _renewRefusedGuestToken(h);
      h.api.onClaim = (_, _, _) async =>
          throw const ApiException(statusCode: 401, errorCode: 'unauthorized');
      h.api.onCreate = (_) async =>
          throw const ApiException(statusCode: 401, errorCode: 'unauthorized');
      expect(
        await h.controller.claimGuestAccount(
          email: 'new@example.test',
          password: 'fixture-password',
        ),
        isFalse,
      );
      expect(h.api.claimCalls, 1);
      expect(h.controller.isSignedIn, isFalse);
      expect(h.store.clearCalls, 1);
      expect(h.controller.notice?.arguments['code'], 'unauthorized');
    });
  });

  group('a claim the server accepted, whose profile could not be read', () {
    Future<_Harness> acceptedUnread({
      bool emailSent = true,
      List<int>? accepted,
    }) async {
      final h = await _signedInGuest();
      addTearDown(h.close);
      await pumpEventQueue();
      h.api.onClaim = (_, _, _) async => GuestClaimResult(
        emailVerified: false,
        verificationEmailSent: emailSent,
      );
      h.api.onMe = (_) async => throw const ApiNetworkException(stage: 'http');
      expect(
        await h.controller.claimGuestAccount(
          email: 'new@example.test',
          password: 'fixture-password',
          onCredentialsAccepted: () => accepted?.add(1),
        ),
        isTrue,
      );
      await pumpEventQueue();
      return h;
    }

    test('is a created account, completed by the first personal profile',
        () async {
      final accepted = <int>[];
      final h = await acceptedUnread(accepted: accepted);
      expect(accepted, hasLength(1));
      expect(h.controller.guestMessageKey, 'guest.claimSuccess');
      // Nothing proves the personal permissions yet: the home screen says that
      // the account exists.
      expect(h.controller.profile?.isGuest, isTrue);
      expect(h.controller.notice?.messageKey, 'guest.claimSuccess');
      expect(h.controller.notice?.kind, AppNoticeKind.success);
      h.api.onMe = (_) async => _claimed();
      await h.controller.onAppResumed();
      await pumpEventQueue();
      expect(h.controller.profile?.canManageAccount, isTrue);
      expect(h.controller.mayNeedEmailVerification, isTrue);
      expect(h.controller.guestMessageKey, 'guest.claimSuccess');
      expect(h.controller.notice, isNull);
      expect(h.store.credential, isNull);
      expect(h.store.autoResume, isFalse);
      expect(h.controller.token, 'guest-token');
      expect(h.controller.isConnected, isTrue);
      expect(h.api.claimCalls, 1);
    });

    test('is read again by a visit of the account tab', () async {
      final h = await acceptedUnread();
      h.api.onMe = (_) async => _claimed();
      await h.controller.billing.refreshSubscriptionIfStale();
      await pumpEventQueue();
      expect(h.controller.profile?.canManageAccount, isTrue);
      expect(h.store.credential, isNull);
    });

    test('is not sent again by a second attempt', () async {
      final accepted = <int>[];
      final h = await acceptedUnread(accepted: accepted);
      h.api.onMe = (_) async => _claimed();
      expect(
        await h.controller.claimGuestAccount(
          email: 'other@example.test',
          password: 'other-password',
          onCredentialsAccepted: () => accepted.add(2),
        ),
        isTrue,
      );
      expect(h.api.claimCalls, 1);
      // The account does not hold these other credentials.
      expect(accepted, <int>[1]);
      expect(h.controller.profile?.email, 'new@example.test');
      expect(h.store.credential, isNull);
    });

    test('stays created when a late guest profile answers', () async {
      final h = await acceptedUnread();
      h.api.onMe = (_) async => _guest();
      await h.controller.onAppResumed();
      await pumpEventQueue();
      expect(h.controller.profile?.isGuest, isTrue);
      expect(h.controller.guestMessageKey, 'guest.claimSuccess');
      h.api.onMe = (_) async => _claimed();
      await h.controller.onAppResumed();
      await pumpEventQueue();
      expect(h.controller.profile?.canManageAccount, isTrue);
      expect(h.controller.mayNeedEmailVerification, isTrue);
    });

    test('still says that the confirmation e-mail was not sent', () async {
      final h = await acceptedUnread(emailSent: false);
      expect(
        h.controller.notice?.arguments['code'],
        'account_created_email_unavailable',
      );
      h.api.onMe = (_) async => _claimed();
      await h.controller.onAppResumed();
      await pumpEventQueue();
      expect(
        h.controller.notice?.arguments['code'],
        'account_created_email_unavailable',
      );
    });

    test('is not confirmed by a redacted profile', () async {
      final h = await acceptedUnread();
      h.api.onMe = (_) async => _claimed(redacted: true);
      await h.controller.onAppResumed();
      await pumpEventQueue();
      expect(h.controller.profile?.profileRedacted, isTrue);
      expect(h.store.credential, _credential);
    });
  });

  test('a personal profile read after a claim lost both its answers completes '
      'the conversion', () async {
    final h = await _signedInGuest();
    addTearDown(h.close);
    await pumpEventQueue();
    h.api.onClaim = (_, _, _) async => throw const ApiNetworkException();
    h.api.onMe = (_) async => throw const ApiNetworkException();
    expect(
      await h.controller.claimGuestAccount(
        email: 'new@example.test',
        password: 'fixture-password',
      ),
      isFalse,
    );
    expect(h.controller.guestMessageKey, 'guest.claimError');
    h.api.onMe = (_) async => _claimed();
    await h.controller.onAppResumed();
    await pumpEventQueue();
    expect(h.controller.profile?.canManageAccount, isTrue);
    expect(h.controller.guestMessageKey, 'guest.claimSuccess');
    expect(h.controller.mayNeedEmailVerification, isTrue);
    expect(h.store.credential, isNull);
    expect(h.store.autoResume, isFalse);
  });

  test('a claim whose profile does not say whether its address is confirmed '
      'keeps the reminder', () async {
    final h = await _signedInGuest();
    addTearDown(h.close);
    await pumpEventQueue();
    h.api.onClaim = (_, _, _) async => throw const ApiNetworkException();
    h.api.onMe = (_) async => const UserProfile(
      userId: 'guest-fixture',
      identityKind: 'registered',
      email: 'new@example.test',
      canUseVpn: true,
    );
    expect(
      await h.controller.claimGuestAccount(
        email: 'new@example.test',
        password: 'fixture-password',
      ),
      isTrue,
    );
    expect(h.controller.mayNeedEmailVerification, isTrue);
  });

  test('an account shown while a lost claim asks what the network is stays '
      'created', () async {
    final tunnel = _ReachabilityTunnel(NetworkReachability.offline);
    final h = await _signedInGuest(
      tunnel: tunnel,
      tunnelState: const VpnRuntimeState(phase: VpnRuntimePhase.idle),
    );
    addTearDown(h.close);
    await pumpEventQueue();
    final probed = Completer<void>();
    final answer = Completer<void>();
    tunnel.onProbe = () {
      probed.complete();
      return answer.future;
    };
    h.api.onClaim = (_, _, _) async => throw const ApiNetworkException();
    h.api.onMe = (_) async => throw const ApiNetworkException();
    final claiming = h.controller.claimGuestAccount(
      email: 'new@example.test',
      password: 'fixture-password',
    );
    await probed.future;
    h.api.onMe = (_) async => _claimed();
    expect(await h.controller.refreshGuestAccount(), isTrue);
    answer.complete();
    expect(await claiming, isTrue);
    expect(h.controller.guestMessageKey, 'guest.claimSuccess');
    expect(h.controller.profile?.canManageAccount, isTrue);
  });

  for (final emailSent in <bool>[true, false]) {
    test('a claim says whether its confirmation e-mail was sent '
        '(sent: $emailSent)', () async {
      final h = await _signedInGuest();
      addTearDown(h.close);
      await pumpEventQueue();
      h.controller.clearNotice();
      h.api.onClaim = (_, _, _) async {
        h.api.profiles['guest-token'] = _claimed();
        return GuestClaimResult(
          emailVerified: false,
          verificationEmailSent: emailSent,
        );
      };
      expect(
        await h.controller.claimGuestAccount(
          email: 'new@example.test',
          password: 'fixture-password',
        ),
        isTrue,
      );
      expect(h.controller.guestMessageKey, 'guest.claimSuccess');
      expect(h.controller.mayNeedEmailVerification, isTrue);
      expect(
        h.controller.notice?.arguments['code'],
        emailSent ? isNull : 'account_created_email_unavailable',
      );
    });
  }

  test('an older guest profile read by a claim cannot undo the claimed '
      'account another read has shown', () async {
    final h = await _signedInGuest();
    addTearDown(h.close);
    await pumpEventQueue();
    final entered = Completer<void>();
    final delayed = Completer<UserProfile>();
    h.api.onClaim = (_, _, _) async => throw const ApiNetworkException();
    h.api.onMe = (_) async {
      if (!entered.isCompleted) {
        entered.complete();
        return delayed.future;
      }
      return _claimed();
    };
    final claiming = h.controller.claimGuestAccount(
      email: 'new@example.test',
      password: 'fixture-password',
    );
    await entered.future;
    await h.controller.onAppResumed();
    await pumpEventQueue();
    expect(h.controller.profile?.canManageAccount, isTrue);
    delayed.complete(_guest());
    expect(await claiming, isTrue);
    await pumpEventQueue();
    expect(h.controller.profile?.isGuest, isFalse);
    expect(h.controller.profile?.canManageAccount, isTrue);
    expect(h.controller.guestMessageKey, 'guest.claimSuccess');
    expect(h.store.credential, isNull);
  });

  test(
    'separate login remains locked while its candidate session write is pending',
    () async {
      final h = await _signedInGuest();
      addTearDown(h.close);
      final entered = Completer<void>();
      final reply = Completer<void>();
      h.store.onWrite = (_, userId) async {
        if (userId == null && !entered.isCompleted) {
          entered.complete();
          await reply.future;
        }
      };
      final switching = h.controller.signIn(
        email: 'existing@example.test',
        password: 'fixture-password',
      );
      await entered.future;
      expect(h.controller.isAuthenticating, isTrue);
      expect(h.controller.token, isNull);
      expect(
        await h.controller.signIn(
          email: 'third@example.test',
          password: 'fixture-password',
        ),
        isFalse,
      );
      expect(h.api.loginCalls, 1);
      expect(h.controller.isAuthenticating, isTrue);
      reply.complete();
      expect(await switching, isTrue);
      expect(h.controller.profile?.userId, 'registered-fixture');
      expect(h.store.storedSession?.accessToken, 'registered-token');
      expect(h.controller.isAuthenticating, isFalse);
    },
  );

  test(
    'logout drains a cancelled separate session write before admitting another account',
    () async {
      final h = await _signedInGuest();
      addTearDown(h.close);
      final entered = Completer<void>();
      final reply = Completer<void>();
      h.store.onWrite = (_, _) {
        entered.complete();
        return reply.future;
      };
      final switching = h.controller.signIn(
        email: 'existing@example.test',
        password: 'fixture-password',
      );
      await entered.future;
      final leaving = h.controller.signOut();
      await Future<void>.value();
      expect(h.controller.sessionTermination?.inProgress, isTrue);
      expect(
        await h.controller.signIn(
          email: 'third@example.test',
          password: 'fixture-password',
        ),
        isFalse,
      );
      reply.complete();
      expect(await switching, isFalse);
      await leaving;
      expect(h.store.storedSession, isNull);
      expect(h.controller.token, isNull);
      expect(h.controller.profile, isNull);
      expect(h.store.clearCalls, 2);
      expect(h.controller.isAuthenticating, isFalse);
      h.store.onWrite = null;
      expect(
        await h.controller.signIn(
          email: 'third@example.test',
          password: 'fixture-password',
        ),
        isTrue,
      );
      expect(h.store.clearCalls, 2);
      expect(h.controller.isAuthenticating, isFalse);
    },
  );

  test(
    'a reentrant login at guest termination cannot replace the pending candidate',
    () async {
      final h = await _signedInGuest();
      addTearDown(h.close);
      Future<bool>? reentrant;
      var triggered = false;
      h.controller.addListener(() {
        if (!triggered &&
            h.controller.token == null &&
            h.controller.sessionTermination == null) {
          triggered = true;
          expect(h.controller.isAuthenticating, isTrue);
          reentrant = h.controller.signIn(
            email: 'third@example.test',
            password: 'fixture-password',
          );
        }
      });
      expect(
        await h.controller.signIn(
          email: 'existing@example.test',
          password: 'fixture-password',
        ),
        isTrue,
      );
      expect(triggered, isTrue);
      expect(await reentrant!, isFalse);
      expect(h.api.loginCalls, 1);
      expect(h.controller.profile?.userId, 'registered-fixture');
      expect(h.api.logoutTokens, <String>['guest-token']);
      expect(h.store.clearCalls, 1);
      expect(h.controller.isAuthenticating, isFalse);
    },
  );

  test(
    'registered email login disables retained guest recovery across expiration and restart',
    () async {
      final h = _Harness();
      addTearDown(h.close);
      await h.controller.initialize();
      await h.controller.billing.loadPlans();
      h.api.onCreate = (_) async => throw const ApiNetworkException();
      expect(await h.controller.beginGuestPurchase(_monthly), isFalse);
      expect(h.controller.token, isNull);
      expect(h.store.autoResume, isTrue);
      final retainedCredential = h.store.credential;
      expect(retainedCredential, isNotNull);
      h.api.onCreate = null;
      expect(
        await h.controller.signIn(
          email: 'existing@example.test',
          password: 'fixture-password',
        ),
        isTrue,
      );
      expect(h.controller.profile?.userId, 'registered-fixture');
      expect(h.store.autoResume, isFalse);
      expect(h.store.credential, retainedCredential);

      final expired = _Harness();
      addTearDown(expired.close);
      expired.store.credential = h.store.credential;
      expired.store.autoResume = h.store.autoResume;
      expired.store.storedSession = AuthSession(
        accessToken: 'registered-token',
        expiresAt: DateTime.utc(2000),
      );
      await expired.controller.initialize();
      expect(expired.controller.isSignedIn, isFalse);
      expect(expired.store.storedSession, isNull);
      expect(expired.api.createdCredentials, isEmpty);
      expect(expired.store.autoResume, isFalse);

      final restarted = _Harness();
      addTearDown(restarted.close);
      restarted.store.credential = expired.store.credential;
      restarted.store.autoResume = expired.store.autoResume;
      await restarted.controller.initialize();
      expect(restarted.controller.isSignedIn, isFalse);
      expect(restarted.api.createdCredentials, isEmpty);
      expect(restarted.store.credential, retainedCredential);
    },
  );

  test(
    'registered admission waits for durable guest recovery opt-out and can retry its failure',
    () async {
      final h = _Harness();
      addTearDown(h.close);
      await h.controller.initialize();
      h.store.credential = _credential;
      h.store.autoResume = true;
      h.store.autoResumeWriteFailure = const NativeVpnException(
        'secure_storage_write_failed',
      );
      expect(
        await h.controller.signIn(
          email: 'existing@example.test',
          password: 'fixture-password',
        ),
        isFalse,
      );
      expect(h.controller.profile, isNull);
      expect(h.controller.canShowHome, isFalse);
      expect(h.controller.hasPendingAccountRestoration, isTrue);
      expect(h.store.autoResume, isTrue);
      expect(h.store.credential, _credential);
      h.store.autoResumeWriteFailure = null;
      await h.controller.retryAccountRestoration();
      expect(h.controller.profile?.userId, 'registered-fixture');
      expect(h.controller.canShowHome, isTrue);
      expect(h.store.autoResume, isFalse);
      expect(h.store.credential, _credential);
    },
  );

  test(
    'email and registration cannot overlap an automatic guest recovery already in flight',
    () async {
      final h = _Harness();
      addTearDown(h.close);
      await h.controller.initialize();
      h.store.credential = _credential;
      h.store.autoResume = true;
      final entered = Completer<void>();
      final reply = Completer<UserProfile>();
      h.api.onMe = (_) async {
        if (!entered.isCompleted) {
          entered.complete();
          return reply.future;
        }
        return _guest();
      };
      final resuming = h.controller.onAppResumed();
      await entered.future;
      expect(h.controller.isGuestActionBusy, isTrue);
      expect(
        await h.controller.signIn(
          email: 'existing@example.test',
          password: 'fixture-password',
        ),
        isFalse,
      );
      expect(
        await h.controller.register(
          const RegisterAccountRequest(
            email: 'new@example.test',
            password: 'fixture-password',
            firstName: '',
            lastName: '',
            phone: '',
            addressLine1: '',
            postalCode: '',
            city: '',
            countryCode: 'FR',
            termsAccepted: true,
            privacyAccepted: true,
          ),
        ),
        isFalse,
      );
      expect(h.api.loginCalls, 0);
      expect(h.store.sessionWrites, isEmpty);
      reply.complete(_guest());
      await resuming;
      expect(h.controller.profile?.isGuest, isTrue);
      expect(h.controller.isGuestActionBusy, isFalse);
    },
  );

  for (final loginSucceeds in <bool>[true, false]) {
    test(
      'foreground resume during email authentication cannot recover a guest when login succeeds=$loginSucceeds',
      () async {
        final h = _Harness();
        addTearDown(h.close);
        await h.controller.initialize();
        h.store.credential = _credential;
        h.store.autoResume = true;
        final reply = Completer<AuthSession>();
        h.api.onLogin = (_, _) => reply.future;
        final signingIn = h.controller.signIn(
          email: 'existing@example.test',
          password: 'fixture-password',
        );
        await h.controller.onAppResumed();
        expect(h.controller.isAuthenticating, isTrue);
        expect(h.api.createdCredentials, isEmpty);
        if (loginSucceeds) {
          reply.complete(_session('registered-token'));
        } else {
          reply.completeError(const ApiNetworkException());
        }
        expect(await signingIn, loginSucceeds);
        expect(
          h.controller.profile?.userId,
          loginSucceeds ? 'registered-fixture' : null,
        );
        expect(h.api.createdCredentials, isEmpty);
        expect(h.store.credential, _credential);
      },
    );

    for (final resumeBeforeLogin in <bool>[true, false]) {
      test(
        'delayed resume snapshot cannot recover an old guest after email authentication (resume first=$resumeBeforeLogin, succeeds=$loginSucceeds)',
        () async {
          final h = _Harness();
          addTearDown(h.close);
          await h.controller.initialize();
          h.store.credential = _credential;
          h.store.autoResume = true;
          final snapshot = Completer<VpnRuntimeState>();
          final snapshotEntered = Completer<void>();
          h.tunnel.onGetState = () {
            snapshotEntered.complete();
            return snapshot.future;
          };
          final loginReply = Completer<AuthSession>();
          h.api.onLogin = (_, _) => loginReply.future;
          Future<bool> signIn() => h.controller.signIn(
            email: 'existing@example.test',
            password: 'fixture-password',
          );
          final Future<void> resuming;
          final Future<bool> signingIn;
          if (resumeBeforeLogin) {
            resuming = h.controller.onAppResumed();
            await snapshotEntered.future;
            signingIn = signIn();
          } else {
            signingIn = signIn();
            resuming = h.controller.onAppResumed();
            await snapshotEntered.future;
          }
          if (loginSucceeds) {
            loginReply.complete(_session('registered-token'));
          } else {
            loginReply.completeError(const ApiNetworkException());
          }
          expect(await signingIn, loginSucceeds);
          snapshot.complete(h.tunnel.state);
          await resuming;
          expect(h.api.createdCredentials, isEmpty);
          expect(
            h.controller.profile?.userId,
            loginSucceeds ? 'registered-fixture' : null,
          );
          expect(h.store.credential, _credential);
          expect(h.controller.isAuthenticating, isFalse);
        },
      );
    }
  }

  for (final holdProfile in [false, true]) {
    for (final pauseAgain in [false, true]) {
      for (final processing in [false, true]) {
        testWidgets('only the current resume restarts Play after a held '
            '${holdProfile ? 'profile' : 'tunnel'} read '
            '(pauseAgain=$pauseAgain, processing=$processing)', (tester) async {
          final h = await _signedInGuest(
            tunnelState: const VpnRuntimeState(phase: VpnRuntimePhase.idle),
          );
          addTearDown(h.close);
          await tester.pump();
          h.gateway.owned = [_purchase];
          if (processing) {
            h.api.verificationStatus = 'processing';
            await h.controller.billing.restorePurchases();
            expect(h.controller.billing.hasUnsettledPurchase, isTrue);
            h.api.verificationStatus = 'verified';
          }
          final contexts = h.api.billingContextTokens.length;
          final queries = h.gateway.ownedQueries;
          final checks = h.api.verifiedTokens.length;
          final entered = Completer<void>();
          final release = Completer<void>();
          Future<void> waitForRead() {
            if (!entered.isCompleted) entered.complete();
            return release.future;
          }

          if (holdProfile) {
            h.api.onMe = (_) async {
              await waitForRead();
              return _guest();
            };
          } else {
            h.tunnel.onGetState = () async {
              await waitForRead();
              return h.tunnel.state;
            };
          }
          h.controller.onAppPaused();
          final resuming = h.controller.onAppResumed();
          await tester.pump();
          expect(entered.isCompleted, isTrue);
          if (pauseAgain) h.controller.onAppPaused();
          expect(h.gateway.ownedQueries, queries);
          release.complete();
          await resuming;
          await tester.pump();
          final restores = processing || pauseAgain ? 0 : 1;
          expect(h.api.billingContextTokens, hasLength(contexts + restores));
          expect(h.gateway.ownedQueries, queries + restores);
          expect(h.api.verifiedTokens, hasLength(checks + restores));
          await tester.pump(const Duration(seconds: 2));
          expect(
            h.api.verifiedTokens,
            hasLength(checks + (pauseAgain ? 0 : 1)),
          );
          await h.close();
        });
      }
    }
  }

  test(
    'a completed password reset invalidates automatic guest recovery from an older resume snapshot',
    () async {
      final h = _Harness();
      addTearDown(h.close);
      await h.controller.initialize();
      h.store.credential = _credential;
      h.store.autoResume = true;
      final snapshot = Completer<VpnRuntimeState>();
      final entered = Completer<void>();
      h.tunnel.onGetState = () {
        entered.complete();
        return snapshot.future;
      };
      final resuming = h.controller.onAppResumed();
      await entered.future;
      expect(
        await h.controller.requestPasswordReset('existing@example.test'),
        isTrue,
      );
      expect(h.controller.isAuthenticating, isFalse);
      snapshot.complete(h.tunnel.state);
      await resuming;
      expect(h.api.createdCredentials, isEmpty);
      expect(h.controller.profile, isNull);
      expect(h.controller.notice?.arguments['code'], 'password_reset_sent');
    },
  );

  test(
    'logout detaches an old guest lookup and its late result cannot replace a new email session',
    () async {
      final h = _Harness();
      addTearDown(h.close);
      await h.controller.initialize();
      h.store.credential = _credential;
      h.store.autoResume = true;
      final entered = Completer<void>();
      final reply = Completer<UserProfile>();
      h.api.onMe = (token) async {
        if (token == 'guest-token') {
          entered.complete();
          return reply.future;
        }
        return _separateAccount;
      };
      final resuming = h.controller.onAppResumed();
      await entered.future;
      await h.controller.signOut();
      expect(h.controller.isGuestActionBusy, isFalse);
      expect(
        await h.controller.signIn(
          email: 'existing@example.test',
          password: 'fixture-password',
        ),
        isTrue,
      );
      final admittedWrites = h.store.sessionWrites.length;
      reply.complete(_guest());
      await resuming;
      expect(h.controller.profile?.userId, 'registered-fixture');
      expect(h.store.storedSession?.accessToken, 'registered-token');
      expect(h.store.sessionWrites, hasLength(admittedWrites));
      expect(h.store.clearCalls, 1);
      expect(h.controller.isGuestActionBusy, isFalse);
    },
  );

  test(
    'an interrupted first separate-account write clears candidate material and permits another login',
    () async {
      final h = await _signedInGuest();
      addTearDown(h.close);
      h.store.onWrite = (session, userId) async {
        expect(session.accessToken, 'registered-token');
        expect(userId, isNull);
        expect(h.store.storedSession, same(session));
        throw const NativeVpnException('secure_storage_write_failed');
      };
      expect(
        await h.controller.signIn(
          email: 'existing@example.test',
          password: 'fixture-password',
        ),
        isFalse,
      );
      expect(h.controller.isSignedIn, isFalse);
      expect(h.controller.token, isNull);
      expect(h.controller.profile, isNull);
      expect(h.store.storedSession, isNull);
      expect(h.store.clearCalls, 2);
      expect(h.tunnel.disconnectCalls, 2);
      expect(h.controller.sessionTermination, isNull);
      expect(h.controller.isAuthenticating, isFalse);
      expect(
        h.controller.notice?.arguments['code'],
        'secure_storage_write_failed',
      );
      expect(h.store.autoResume, isFalse);
      expect(h.store.deviceIds['guest-fixture'], 'device-fixture');
      expect(h.api.claimCalls, 0);
      expect(h.api.restoredTokens, isEmpty);
      h.store.onWrite = null;
      expect(
        await h.controller.signIn(
          email: 'existing@example.test',
          password: 'fixture-password',
        ),
        isTrue,
      );
      expect(h.controller.token, 'registered-token');
      expect(h.controller.profile?.userId, 'registered-fixture');
    },
  );

  test(
    'a late native failure cannot start another cleanup after separate admission loses its session scope',
    () async {
      final h = await _signedInGuest();
      addTearDown(h.close);
      final entered = Completer<void>();
      final reply = Completer<void>();
      h.store.onWrite = (_, _) {
        entered.complete();
        return reply.future;
      };
      final switching = h.controller.signIn(
        email: 'existing@example.test',
        password: 'fixture-password',
      );
      await entered.future;
      final leaving = h.controller.signOut();
      await Future<void>.value();
      expect(h.controller.sessionTermination?.inProgress, isTrue);
      reply.completeError(
        const NativeVpnException('secure_storage_write_failed'),
      );
      expect(await switching, isFalse);
      await leaving;
      // One cleanup ends the guest; the explicit logout owns the second.
      // The late failed admission must not create a third cleanup.
      expect(h.store.clearCalls, 2);
      expect(h.tunnel.disconnectCalls, 2);
      expect(h.store.storedSession, isNull);
      expect(h.controller.token, isNull);
      expect(h.controller.profile, isNull);
      expect(h.controller.notice, isNull);
      expect(h.controller.sessionTermination, isNull);
      h.store.onWrite = null;
      expect(
        await h.controller.signIn(
          email: 'existing@example.test',
          password: 'fixture-password',
        ),
        isTrue,
      );
      expect(h.controller.token, 'registered-token');
      expect(h.store.clearCalls, 2);
    },
  );

  test(
    'an expired guest session resumes with its credential without wiping the device',
    () async {
      final h = _Harness();
      addTearDown(h.close);
      h.store.storedSession = AuthSession(
        accessToken: 'expired-token',
        expiresAt: DateTime.utc(2020),
      );
      h.store.credential = _credential;
      h.store.autoResume = true;
      h.store.deviceIds['guest-fixture'] = 'device-fixture';
      await h.controller.initialize();
      expect(h.api.createdCredentials, <String>[_credential]);
      expect(h.controller.token, 'guest-token');
      expect(h.controller.profile?.isGuest, isTrue);
      expect(h.controller.currentDeviceId, 'device-fixture');
      expect(h.store.clearCalls, 0);
      expect(h.tunnel.clearedIdentities, isEmpty);
      expect(h.tunnel.disconnectCalls, 0);
    },
  );

  test(
    'automatic recovery remains disabled across restart after voluntary logout',
    () async {
      final h = _Harness();
      addTearDown(h.close);
      h.store.credential = _credential;
      h.store.autoResume = false;
      await h.controller.initialize();
      await h.controller.onAppResumed();
      expect(h.api.createdCredentials, isEmpty);
      expect(h.controller.isSignedIn, isFalse);
      expect(h.store.credential, _credential);
    },
  );

  test(
    'a late 401 from the old token cannot terminate the renewed guest session',
    () async {
      final h = await _signedInGuest();
      addTearDown(h.close);
      final oldEntered = Completer<void>();
      final oldResult = Completer<DeviceList>();
      h.api.onDevices = (token) {
        if (token == 'guest-token') {
          if (!oldEntered.isCompleted) oldEntered.complete();
          return oldResult.future;
        }
        return Future<DeviceList>.value(
          const DeviceList(limit: 2, devices: <VpnDevice>[]),
        );
      };
      final oldRefresh = h.controller.refreshDevices();
      await oldEntered.future;
      h.api.onMe = (token) async {
        if (token == 'guest-token') {
          throw const ApiException(statusCode: 401, errorCode: 'unauthorized');
        }
        return _guest();
      };
      h.api.onCreate = (_) async => GuestSessionResult(
        session: _session('renewed-token'),
        userId: 'guest-fixture',
      );
      await h.controller.refreshGuestAccount();
      expect(h.controller.token, 'renewed-token');
      oldResult.completeError(
        const ApiException(statusCode: 401, errorCode: 'unauthorized'),
      );
      await oldRefresh;
      expect(h.controller.token, 'renewed-token');
      expect(h.controller.profile?.isGuest, isTrue);
      expect(h.controller.currentDeviceId, 'device-fixture');
      expect(h.controller.tunnelState.phase, VpnRuntimePhase.connected);
      expect(h.store.replacements, <String>['renewed-token']);
      expect(h.store.clearCalls, 0);
      expect(h.tunnel.disconnectCalls, 0);
      expect(h.tunnel.clearedIdentities, isEmpty);
    },
  );

  test(
    'concurrent 401 responses share one renewal and preserve the live guest tunnel',
    () async {
      final h = await _signedInGuest();
      addTearDown(h.close);
      final requests = <Completer<DeviceList>>[];
      final bothEntered = Completer<void>();
      h.api.onDevices = (token) {
        expect(token, 'guest-token');
        final response = Completer<DeviceList>();
        requests.add(response);
        if (requests.length == 2) bothEntered.complete();
        return response.future;
      };
      final first = h.controller.refreshDevices();
      final second = h.controller.refreshDevices();
      await bothEntered.future;
      final renewalEntered = Completer<void>();
      final renewalResponse = Completer<GuestSessionResult>();
      h.api.onCreate = (_) {
        if (!renewalEntered.isCompleted) renewalEntered.complete();
        return renewalResponse.future;
      };
      for (final request in requests) {
        request.completeError(
          const ApiException(statusCode: 401, errorCode: 'unauthorized'),
        );
      }
      await renewalEntered.future;
      // Keep HTTP pending long enough for both independent API failures to join
      // the same renewal, rather than letting a fast first response hide a race.
      await Future<void>.delayed(Duration.zero);
      expect(h.api.createdCredentials, <String>[_credential]);
      expect(h.store.clearCalls, 0);
      expect(h.tunnel.disconnectCalls, 0);
      renewalResponse.complete(
        GuestSessionResult(
          session: _session('renewed-token'),
          userId: 'guest-fixture',
        ),
      );
      await Future.wait(<Future<void>>[first, second]);
      expect(h.controller.token, 'renewed-token');
      expect(h.controller.currentDeviceId, 'device-fixture');
      expect(h.controller.tunnelState.phase, VpnRuntimePhase.connected);
      expect(h.store.replacements, <String>['renewed-token']);
      expect(h.store.clearCalls, 0);
      expect(h.tunnel.disconnectCalls, 0);
      expect(h.tunnel.clearedIdentities, isEmpty);
    },
  );

  test(
    'a renewed guest token keeps a running tunnel beside a pending location '
    'migration',
    () async {
      // The tunnel runs although the migration is pending: the quick tile
      // started it without reading the migration. Neither the restoration
      // nor the renewal stops it; « Reprendre » does.
      const pending = DeviceLocationMigration(
        migrationId: 'migration-fixture',
        deviceId: 'device-fixture',
        sourceLocationId: 'frankfurt-01',
        targetLocationId: 'frankfurt-02',
        status: LocationMigrationStatus.draining,
      );
      final h = await _signedInGuest(migration: pending);
      addTearDown(h.close);
      expect(h.controller.locationMigration, same(pending));
      expect(h.tunnel.disconnectCalls, 0);
      h.api.onMe = (token) async {
        if (token == 'guest-token') {
          throw const ApiException(statusCode: 401, errorCode: 'unauthorized');
        }
        return _guest();
      };
      h.api.onCreate = (_) async => GuestSessionResult(
        session: _session('renewed-token'),
        userId: 'guest-fixture',
      );
      await h.controller.refreshGuestAccount();
      await pumpEventQueue();
      expect(h.controller.token, 'renewed-token');
      expect(h.store.replacements, <String>['renewed-token']);
      expect(h.controller.tunnelState.phase, VpnRuntimePhase.connected);
      expect(h.tunnel.disconnectCalls, 0);
      expect(h.controller.isConnecting, isFalse);
      expect(h.controller.locationMigration, same(pending));
      expect(h.store.clearCalls, 0);
    },
  );

  test(
    'a renewed guest token follows a pending location migration once an '
    'OpenVPN error left no tunnel beside the VPN host native code keeps',
    () async {
      // The restoration followed the migration, no tunnel running, but could
      // not write its record: still pending, no follow held. The quick tile's
      // OpenVPN attempt then failed, as in the VM campaign of 11/12/2026: no
      // tunnel left, while native code keeps its VPN host without one
      // (Android 10+). Nothing runs: the renewal follows the migration, whose
      // stop first (A09-01) cuts nothing.
      const pending = DeviceLocationMigration(
        migrationId: 'migration-fixture',
        deviceId: 'device-fixture',
        sourceLocationId: 'frankfurt-01',
        targetLocationId: 'frankfurt-02',
        status: LocationMigrationStatus.draining,
      );
      final h = await _signedInGuest(
        migration: pending,
        tunnelState: const VpnRuntimeState(phase: VpnRuntimePhase.idle),
        migrationWriteFailure: const NativeVpnException(
          'secure_storage_write_failed',
        ),
        migrationDelay: (_) async {},
      );
      addTearDown(h.close);
      await pumpEventQueue();
      // Written again after each pause, then given up.
      expect(h.store.migrationWrites, 4);
      expect(h.api.migrationPolls, 0);
      expect(h.controller.locationMigration, same(pending));
      h.tunnel.emit(
        const VpnRuntimeState(
          phase: VpnRuntimePhase.error,
          protocol: VpnProtocol.openVpn,
          messageCode: 'openvpn_auth_failed',
          noTunnelLeft: true,
          hostWithoutTunnel: true,
        ),
      );
      await pumpEventQueue();
      expect(h.tunnel.disconnectCalls, 0);
      expect(h.api.migrationPolls, 0);
      expect(h.controller.locationMigration, same(pending));
      h.api.migrationPoll = _readyMigration;
      h.api.onDevices = (_) async => _devicesAtTarget;
      _renewRefusedGuestToken(h);
      await h.controller.refreshGuestAccount();
      await pumpEventQueue();
      expect(h.controller.token, 'renewed-token');
      expect(h.store.replacements, <String>['renewed-token']);
      expect(h.tunnel.disconnectCalls, 1);
      expect(h.api.migrationPolls, 1);
      expect(h.controller.locationMigration, isNull);
      expect(h.store.migration, isNull);
      expect(h.controller.currentDevice?.location?.id, _target.id);
      expect(h.controller.tunnelState.phase, VpnRuntimePhase.idle);
      expect(h.controller.isConnecting, isFalse);
      expect(h.tunnel.connectedDeviceIds, isEmpty);
      expect(h.store.clearCalls, 0);
    },
  );

  test(
    'a renewed guest token holds the follow of a pending location migration '
    'while a tunnel runs, and follows it once that tunnel failed',
    () async {
      // The tile's OpenVPN tunnel ran through the restoration and the renewal:
      // both kept it and held the follow. It then failed, as in the VM
      // campaign of 11/12/2026: no tunnel left, while native code keeps its
      // VPN host without one (Android 10+). The follow the renewal held
      // starts by itself, once; its stop first (A09-01) cuts nothing.
      const pending = DeviceLocationMigration(
        migrationId: 'migration-fixture',
        deviceId: 'device-fixture',
        sourceLocationId: 'frankfurt-01',
        targetLocationId: 'frankfurt-02',
        status: LocationMigrationStatus.draining,
      );
      final h = await _signedInGuest(
        migration: pending,
        tunnelState: const VpnRuntimeState(
          phase: VpnRuntimePhase.connected,
          protocol: VpnProtocol.openVpn,
        ),
      );
      addTearDown(h.close);
      _renewRefusedGuestToken(h);
      await h.controller.refreshGuestAccount();
      await pumpEventQueue();
      expect(h.controller.token, 'renewed-token');
      expect(h.store.replacements, <String>['renewed-token']);
      expect(h.controller.tunnelState.phase, VpnRuntimePhase.connected);
      expect(h.tunnel.disconnectCalls, 0);
      expect(h.api.migrationPolls, 0);
      expect(h.controller.locationMigration, same(pending));

      h.api.migrationPoll = _readyMigration;
      h.api.onDevices = (_) async => _devicesAtTarget;
      h.tunnel.emit(
        const VpnRuntimeState(
          phase: VpnRuntimePhase.error,
          protocol: VpnProtocol.openVpn,
          messageCode: 'openvpn_auth_failed',
          noTunnelLeft: true,
          hostWithoutTunnel: true,
        ),
      );
      await pumpEventQueue();
      expect(h.tunnel.disconnectCalls, 1);
      expect(h.api.migrationPolls, 1);
      expect(h.controller.locationMigration, isNull);
      expect(h.store.migration, isNull);
      expect(h.controller.currentDevice?.location?.id, _target.id);
      expect(h.controller.tunnelState.phase, VpnRuntimePhase.idle);
      expect(h.controller.isConnecting, isFalse);
      expect(h.tunnel.connectedDeviceIds, isEmpty);
      expect(h.store.clearCalls, 0);

      // A completed migration is not followed again.
      h.tunnel.emit(const VpnRuntimeState(phase: VpnRuntimePhase.idle));
      await pumpEventQueue();
      expect(h.tunnel.disconnectCalls, 1);
      expect(h.api.migrationPolls, 1);
    },
  );

  test(
    'a claimed guest account keeps the follow a running tunnel held, and '
    'follows the migration once that tunnel stopped',
    () async {
      // The claim keeps the session, the account and its device: the follow
      // the restoration held is still this account's, and starts by itself
      // once the tile's tunnel stopped.
      const pending = DeviceLocationMigration(
        migrationId: 'migration-fixture',
        deviceId: 'device-fixture',
        sourceLocationId: 'frankfurt-01',
        targetLocationId: 'frankfurt-02',
        status: LocationMigrationStatus.draining,
      );
      final h = await _signedInGuest(migration: pending);
      addTearDown(h.close);
      h.api.onClaim = (_, _, _) async {
        h.api.profiles['guest-token'] = _claimed();
        return const GuestClaimResult(
          emailVerified: false,
          verificationEmailSent: true,
        );
      };
      expect(
        await h.controller.claimGuestAccount(
          email: 'new@example.test',
          password: 'fixture-password',
        ),
        isTrue,
      );
      expect(h.controller.profile?.isGuest, isFalse);
      expect(h.controller.tunnelState.phase, VpnRuntimePhase.connected);
      expect(h.api.migrationPolls, 0);
      expect(h.controller.locationMigration, same(pending));

      h.api.migrationPoll = _readyMigration;
      h.api.onDevices = (_) async => _devicesAtTarget;
      h.tunnel.emit(const VpnRuntimeState(phase: VpnRuntimePhase.idle));
      await pumpEventQueue();
      expect(h.tunnel.disconnectCalls, 0);
      expect(h.api.migrationPolls, 1);
      expect(h.controller.locationMigration, isNull);
      expect(h.store.migration, isNull);
      expect(h.controller.currentDevice?.location?.id, _target.id);
      expect(h.controller.isConnecting, isFalse);
      expect(h.tunnel.connectedDeviceIds, isEmpty);
      expect(h.store.clearCalls, 0);
    },
  );

  test(
    'explicit Continue can reopen the retained guest after voluntary logout',
    () async {
      final h = await _signedInGuest();
      addTearDown(h.close);
      await h.controller.signOut();
      expect(h.store.autoResume, isFalse);
      expect(h.controller.isSignedIn, isFalse);
      h.api.subscription = _inactive;
      await h.controller.billing.loadPlans();
      expect(await h.controller.beginGuestPurchase(_monthly), isTrue);
      expect(h.api.createdCredentials, <String>[_credential]);
      expect(h.store.credential, _credential);
      expect(h.store.autoResume, isTrue);
      expect(h.controller.profile?.isGuest, isTrue);
      expect(h.controller.token, 'guest-token');
      expect(h.gateway.openedOwners, <String>['owner-fixture']);
      expect(h.store.clearCalls, 1);
      expect(h.tunnel.clearedIdentities, isEmpty);
    },
  );

  test(
    'restoration after logout reuses the same guest credential device and WireGuard key',
    () async {
      final h = await _signedInGuest();
      addTearDown(h.close);
      await h.controller.signOut();
      expect(h.store.pendingCredential, isNull);
      h.gateway.owned = <PlayPurchase>[_purchase];
      h.api.subscription = _active;
      String? recoveredCredential;
      h.api.onRestore = (_, credential) async {
        recoveredCredential = credential;
        expect(h.store.pendingCredential, credential);
        expect(credential, _credential);
        expect(h.store.credential, _credential);
        expect(
          h.events.indexOf('store.pending'),
          lessThan(h.events.indexOf('api.restore')),
        );
        return GuestRestoreResult(
          session: _session('restored-token'),
          userId: 'guest-fixture',
          purchaseStatus: 'verified',
          subscription: _active,
        );
      };
      h.api.onDevices = (_) async =>
          const DeviceList(limit: 2, devices: <VpnDevice>[_device]);
      h.api.onRegister = (token, publicKey) async {
        expect(token, 'restored-token');
        expect(recoveredCredential, _credential);
        expect(publicKey, _wireGuardPublicKey);
        return _deviceConfiguration;
      };
      expect(await h.controller.restoreGuestPurchases(), isTrue);
      expect(recoveredCredential, _credential);
      expect(h.api.restoredCredentials, <String>[_credential]);
      expect(h.store.credential, _credential);
      expect(h.store.pendingCredential, isNull);
      expect(h.store.autoResume, isTrue);
      expect(h.controller.token, 'restored-token');
      expect(h.controller.profile?.isGuest, isTrue);
      expect(h.controller.currentDeviceId, 'device-fixture');
      expect(h.controller.billing.subscription?.hasAccess, isTrue);
      expect(h.store.clearCalls, 1);
      expect(h.gateway.openedOwners, isEmpty);
      expect(h.tunnel.clearedIdentities, isEmpty);
      await h.controller.connect();
      expect(h.api.registeredKeys, <String>[_wireGuardPublicKey]);
      expect(h.tunnel.connectedDeviceIds, <String>['device-fixture']);
      expect(h.controller.currentDeviceId, 'device-fixture');
      expect(h.tunnel.wireGuardKeys['guest-fixture'], _wireGuardPublicKey);
      expect(h.tunnel.keyCreations, 0);
      expect(h.tunnel.clearedIdentities, isEmpty);
    },
  );

  test(
    'an explicit credential ownership conflict persists a fresh pending value before its one retry',
    () async {
      final h = _Harness();
      addTearDown(h.close);
      h.store.credential = _credential;
      h.gateway.owned = <PlayPurchase>[_purchase];
      h.api.profiles['other-guest-token'] = _guest(
        userId: 'other-guest-fixture',
      );
      String? retryCredential;
      h.api.onRestore = (_, credential) async {
        expect(h.store.credential, _credential);
        expect(h.store.pendingCredential, credential);
        if (h.api.restoredCredentials.length == 1) {
          expect(credential, _credential);
          throw const ApiException(
            statusCode: 409,
            errorCode: 'guest_credential_conflict',
          );
        }
        retryCredential = credential;
        expect(credential, isNot(_credential));
        expect(base64Url.decode('$credential='), hasLength(32));
        expect(
          h.events.lastIndexOf('store.pending'),
          lessThan(h.events.lastIndexOf('api.restore')),
        );
        expect(h.store.sessionWrites, isEmpty);
        return GuestRestoreResult(
          session: _session('other-guest-token'),
          userId: 'other-guest-fixture',
          purchaseStatus: 'verified',
          subscription: _active,
        );
      };
      await h.controller.initialize();
      expect(await h.controller.restoreGuestPurchases(), isTrue);
      expect(h.api.restoredTokens, <String>[
        'purchase-fixture',
        'purchase-fixture',
      ]);
      expect(h.api.restoredCredentials, <String>[
        _credential,
        retryCredential!,
      ]);
      expect(h.store.credential, retryCredential);
      expect(h.store.pendingCredential, isNull);
      expect(h.controller.profile?.userId, 'other-guest-fixture');
      expect(h.controller.token, 'other-guest-token');
      expect(h.store.clearCalls, 0);
      expect(h.tunnel.clearedIdentities, isEmpty);
      expect(h.tunnel.wireGuardKeys['guest-fixture'], _wireGuardPublicKey);
    },
  );

  test(
    'a second credential conflict does not rotate again or loop restoration',
    () async {
      final h = _Harness();
      addTearDown(h.close);
      h.store.credential = _credential;
      h.gateway.owned = <PlayPurchase>[_purchase];
      h.api.onRestore = (_, credential) async {
        expect(h.store.pendingCredential, credential);
        expect(h.store.credential, _credential);
        throw const ApiException(
          statusCode: 409,
          errorCode: 'guest_credential_conflict',
        );
      };
      await h.controller.initialize();
      expect(await h.controller.restoreGuestPurchases(), isFalse);
      expect(h.api.restoredCredentials, hasLength(2));
      expect(h.api.restoredCredentials.first, _credential);
      expect(h.api.restoredCredentials.last, isNot(_credential));
      expect(h.store.pendingCredential, h.api.restoredCredentials.last);
      expect(h.store.credential, _credential);
      expect(h.events.where((event) => event == 'store.pending'), hasLength(2));
      expect(h.store.sessionWrites, isEmpty);
      expect(h.store.clearCalls, 0);
      expect(h.controller.profile, isNull);
      expect(h.controller.guestMessageKey, 'guest.restoreError');
    },
  );

  testWidgets(
    'a restore 503 keeps the credential pair and retries the same owner after its delay',
    (tester) async {
      final h = _Harness();
      addTearDown(h.close);
      h.store.credential = _credential;
      h.store.deviceIds['guest-fixture'] = 'device-fixture';
      h.gateway.owned = <PlayPurchase>[_purchase];
      h.api.onRestore = (_, credential) async {
        expectSync(credential, _credential);
        expectSync(h.store.credential, _credential);
        expectSync(h.store.pendingCredential, _credential);
        // Asked again twice after its short delay, then said.
        if (h.api.restoredCredentials.length <= 3) {
          throw const ApiException(
            statusCode: 503,
            errorCode: 'google_play_unavailable',
            retryAfterSeconds: 1,
          );
        }
        return GuestRestoreResult(
          session: _session('restored-token'),
          userId: 'guest-fixture',
          purchaseStatus: 'verified',
          subscription: _active,
        );
      };
      await h.controller.initialize();
      final restoring = h.controller.restoreGuestPurchases();
      await tester.pump(const Duration(seconds: 2));
      expect(await restoring, isFalse);
      expect(h.api.restoredCredentials, List.filled(3, _credential));
      expect(h.store.pendingCredential, _credential);
      expect(h.store.credential, _credential);
      expect(h.store.deviceIds['guest-fixture'], 'device-fixture');
      expect(h.tunnel.wireGuardKeys['guest-fixture'], _wireGuardPublicKey);
      expect(h.store.sessionWrites, isEmpty);
      expect(h.store.clearCalls, 0);
      expect(h.controller.guestMessageKey, 'guest.serviceUnavailable');
      expect(await h.controller.restoreGuestPurchases(), isFalse);
      expect(h.api.restoredCredentials, hasLength(3));
      await tester.pump(const Duration(seconds: 1));
      expect(await h.controller.restoreGuestPurchases(), isTrue);
      expect(h.api.restoredCredentials, List.filled(4, _credential));
      expect(h.events.where((event) => event == 'store.pending'), hasLength(1));
      expect(h.store.credential, _credential);
      expect(h.store.pendingCredential, isNull);
      expect(h.controller.currentDeviceId, 'device-fixture');
      expect(h.store.clearCalls, 0);
      expect(h.tunnel.clearedIdentities, isEmpty);
      await h.close();
    },
  );

  test(
    'an existing pending restore credential is reused instead of the active credential',
    () async {
      final h = _Harness();
      addTearDown(h.close);
      final pending = base64Url
          .encode(List<int>.filled(32, 7))
          .replaceAll('=', '');
      h.store.credential = _credential;
      h.store.pendingCredential = pending;
      h.gateway.owned = <PlayPurchase>[_purchase];
      h.api.onRestore = (_, credential) async {
        expect(credential, pending);
        expect(h.store.pendingCredential, pending);
        expect(h.store.credential, _credential);
        throw const ApiNetworkException();
      };
      await h.controller.initialize();
      expect(await h.controller.restoreGuestPurchases(), isFalse);
      expect(await h.controller.restoreGuestPurchases(), isFalse);
      expect(h.api.restoredCredentials, <String>[pending, pending]);
      expect(h.store.pendingCredential, pending);
      expect(h.store.credential, _credential);
      expect(h.events.where((event) => event == 'store.pending'), isEmpty);
      expect(h.store.sessionWrites, isEmpty);
      expect(h.store.clearCalls, 0);
    },
  );

  for (final (String slot, void Function(_Store, Object) lose)
      in <(String, void Function(_Store, Object))>[
        ('active', (store, error) => store.credentialReadFailure = error),
        ('pending', (store, error) => store.pendingReadFailure = error),
      ]) {
    test('a $slot guest credential lost with its Keystore key does not block '
        'a restoration', () async {
      final h = _Harness();
      addTearDown(h.close);
      h.api.subscription = _active;
      h.gateway.owned = <PlayPurchase>[_purchase];
      await h.controller.initialize();
      lose(h.store, const NativeVpnException('secure_storage_corrupt'));
      expect(await h.controller.restoreGuestPurchases(), isTrue);
      final fresh = h.api.restoredCredentials.single;
      expect(base64Url.decode('$fresh='), hasLength(32));
      // Durable before the request, promoted once the server has answered.
      expect(
        h.events.indexOf('store.pending'),
        lessThan(h.events.indexOf('api.restore')),
      );
      expect(h.store.credential, fresh);
      expect(h.store.pendingCredential, isNull);
      expect(h.store.autoResume, isTrue);
      expect(h.controller.profile?.isGuest, isTrue);
    });

    test('a $slot guest credential unreadable for now is never replaced',
        () async {
      final h = _Harness();
      addTearDown(h.close);
      h.store.credential = _credential;
      h.gateway.owned = <PlayPurchase>[_purchase];
      await h.controller.initialize();
      lose(h.store, const NativeVpnException('secure_storage_read_failed'));
      expect(await h.controller.restoreGuestPurchases(), isFalse);
      expect(h.controller.guestMessageKey, 'guest.secureStorageError');
      expect(h.api.restoredTokens, isEmpty);
      expect(h.events, isNot(contains('store.pending')));
      expect(h.store.credential, _credential);
    });
  }

  test('a guest credential lost with its Keystore key does not block a '
      'purchase', () async {
    final h = _Harness();
    addTearDown(h.close);
    await h.controller.initialize();
    await h.controller.billing.loadPlans();
    h.store.credentialReadFailure = const NativeVpnException(
      'secure_storage_corrupt',
    );
    expect(await h.controller.beginGuestPurchase(_monthly), isTrue);
    expect(h.api.createdCredentials, <String?>[h.store.credential]);
    expect(h.gateway.openedOwners, hasLength(1));
  });

  test('a guest credential unreadable for now is not replaced by a purchase',
      () async {
    final h = _Harness();
    addTearDown(h.close);
    h.store.credential = _credential;
    await h.controller.initialize();
    await h.controller.billing.loadPlans();
    h.store.credentialReadFailure = const NativeVpnException(
      'secure_storage_read_failed',
    );
    expect(await h.controller.beginGuestPurchase(_monthly), isFalse);
    expect(h.controller.guestMessageKey, 'guest.secureStorageError');
    expect(h.store.credential, _credential);
    expect(h.api.createdCredentials, isEmpty);
    expect(h.gateway.openedOwners, isEmpty);
  });

  testWidgets(
    'startup 503 retains recovery and device material while withholding a usable account until retry',
    (tester) async {
      final h = _Harness();
      addTearDown(h.close);
      final expired = AuthSession(
        accessToken: 'expired-token',
        expiresAt: DateTime.utc(2020),
      );
      h.store.storedSession = expired;
      h.store.credential = _credential;
      h.store.autoResume = true;
      h.store.deviceIds['guest-fixture'] = 'device-fixture';
      h.tunnel.state = const VpnRuntimeState(
        phase: VpnRuntimePhase.connected,
        protocol: VpnProtocol.wireGuard,
      );
      h.api.onCreate = (_) async => throw const ApiException(
        statusCode: 503,
        errorCode: 'google_play_unavailable',
        retryAfterSeconds: 1,
      );
      // Asked again twice after its short delay, then said.
      final initializing = h.controller.initialize();
      await tester.pump(const Duration(seconds: 2));
      await initializing;
      expect(h.api.createdCredentials, hasLength(3));
      expect(h.store.storedSession, same(expired));
      expect(h.store.credential, _credential);
      expect(h.store.deviceIds['guest-fixture'], 'device-fixture');
      expect(h.store.clearCalls, 0);
      expect(h.store.replacements, isEmpty);
      expect(h.store.sessionWrites, isEmpty);
      expect(h.controller.profile, isNull);
      expect(h.controller.isSignedIn, isFalse);
      expect(h.controller.billing.subscription?.hasAccess == true, isFalse);
      expect(h.controller.guestMessageKey, 'guest.serviceUnavailable');
      expect(h.tunnel.disconnectCalls, 0);
      expect(h.tunnel.clearedIdentities, isEmpty);
      await h.controller.onAppResumed();
      expect(h.api.createdCredentials, hasLength(3));
      await tester.pump(const Duration(seconds: 1));
      h.api.onCreate = (_) async => GuestSessionResult(
        session: _session('recovered-token'),
        userId: 'guest-fixture',
      );
      await h.controller.onAppResumed();
      expect(h.api.createdCredentials, List.filled(4, _credential));
      expect(h.controller.token, 'recovered-token');
      expect(h.controller.profile?.isGuest, isTrue);
      expect(h.controller.currentDeviceId, 'device-fixture');
      expect(h.store.clearCalls, 0);
      expect(h.store.replacements, <String>['recovered-token']);
      expect(h.tunnel.disconnectCalls, 0);
      expect(h.tunnel.clearedIdentities, isEmpty);
      await h.close();
    },
  );

  testWidgets(
    'startup 503 api_error with Retry-After defers resume and keeps session, device and tunnel',
    (tester) async {
      // A04-transport-01: ApiClient keeps the status and Retry-After of a 5xx
      // whose body is not UTF-8, not valid gzip or above 1 MiB, as this
      // generic api_error. It is a temporary unavailability, never an end.
      final h = _Harness();
      addTearDown(h.close);
      final expired = AuthSession(
        accessToken: 'expired-token',
        expiresAt: DateTime.utc(2020),
      );
      h.store.storedSession = expired;
      h.store.credential = _credential;
      h.store.autoResume = true;
      h.store.deviceIds['guest-fixture'] = 'device-fixture';
      h.tunnel.state = const VpnRuntimeState(
        phase: VpnRuntimePhase.connected,
        protocol: VpnProtocol.wireGuard,
      );
      h.api.onCreate = (_) async => throw const ApiException(
        statusCode: 503,
        errorCode: 'api_error',
        retryAfterSeconds: 30,
      );
      await h.controller.initialize();
      expect(h.store.storedSession, same(expired));
      expect(h.store.credential, _credential);
      expect(h.store.autoResume, isTrue);
      expect(h.store.deviceIds['guest-fixture'], 'device-fixture');
      expect(h.store.clearCalls, 0);
      expect(h.store.replacements, isEmpty);
      expect(h.store.sessionWrites, isEmpty);
      expect(h.controller.hasPendingAccountRestoration, isTrue);
      expect(h.controller.guestMessageKey, 'guest.serviceUnavailable');
      expect(h.controller.isGuestActionBusy, isTrue);
      expect(h.tunnel.disconnectCalls, 0);
      expect(h.tunnel.clearedIdentities, isEmpty);

      // The server's delay is honoured: no new request before 30 seconds.
      await tester.pump(const Duration(seconds: 29));
      await h.controller.onAppResumed();
      expect(h.api.createdCredentials, hasLength(1));
      expect(h.controller.hasPendingAccountRestoration, isTrue);
      await tester.pump(const Duration(seconds: 1));
      expect(h.controller.isGuestActionBusy, isFalse);
      h.api.onCreate = (_) async => GuestSessionResult(
        session: _session('recovered-token'),
        userId: 'guest-fixture',
      );
      await h.controller.onAppResumed();
      expect(h.api.createdCredentials, <String>[_credential, _credential]);
      expect(h.controller.token, 'recovered-token');
      expect(h.controller.profile?.isGuest, isTrue);
      expect(h.controller.currentDeviceId, 'device-fixture');
      expect(h.store.clearCalls, 0);
      expect(h.store.replacements, <String>['recovered-token']);
      expect(h.tunnel.disconnectCalls, 0);
      expect(h.tunnel.clearedIdentities, isEmpty);
      await h.close();
    },
  );

  testWidgets('a renewal delay longer than a minute is respected, without '
      'holding other actions as long', (tester) async {
    final h = _Harness();
    addTearDown(h.close);
    h.store.storedSession = AuthSession(
      accessToken: 'expired-token',
      expiresAt: DateTime.utc(2020),
    );
    h.store.credential = _credential;
    h.store.autoResume = true;
    h.api.onCreate = (_) async => throw const ApiException(
      statusCode: 503,
      errorCode: 'service_unavailable',
      retryAfterSeconds: 120,
    );
    await h.controller.initialize();
    expect(h.controller.hasPendingAccountRestoration, isTrue);
    expect(h.controller.isGuestActionBusy, isTrue);
    final deadline = h.controller.guestRetryAfter!;
    expect(
      deadline.difference(DateTime.now()).inSeconds,
      inInclusiveRange(115, 120),
    );
    await tester.pump(const Duration(seconds: 61));
    // Only the renewal still waits: the retry of the restoration, and the
    // automatic one in the foreground.
    expect(h.controller.isGuestActionBusy, isFalse);
    expect(h.controller.guestRetryAfter, deadline);
    expect(h.controller.notice?.messageKey, 'guest.serviceUnavailable');
    await h.controller.retryAccountRestoration();
    expect(h.controller.notice?.messageKey, 'guest.serviceUnavailable');
    // Nothing was attempted: a notice the user closed does not come back.
    h.controller.clearNotice();
    await h.controller.onAppResumed();
    expect(h.controller.notice, isNull);
    expect(h.api.createdCredentials, hasLength(1));
    expect(h.controller.hasPendingAccountRestoration, isTrue);
    await tester.pump(const Duration(seconds: 60));
    expect(h.controller.guestRetryAfter, isNull);
    h.api.onCreate = null;
    await h.controller.retryAccountRestoration();
    expect(h.api.createdCredentials, hasLength(2));
    expect(h.controller.profile?.isGuest, isTrue);
    await h.close();
  });

  testWidgets('a renewal delay longer than a minute holds the next 401 too, '
      'and a purchase restoration keeps its one-minute limit', (tester) async {
    final h = await _signedInGuest();
    addTearDown(h.close);
    _renewRefusedGuestToken(h);
    h.api.onCreate = (_) async => throw const ApiException(
      statusCode: 429,
      errorCode: 'rate_limited',
      retryAfterSeconds: 300,
    );
    await h.controller.refreshGuestAccount();
    expect(h.api.createdCredentials, hasLength(1));
    await tester.pump(const Duration(seconds: 61));
    await h.controller.refreshGuestAccount();
    expect(h.api.createdCredentials, hasLength(1));
    expect(h.controller.token, 'guest-token');
    expect(h.controller.notice?.messageKey, 'guest.serviceUnavailable');
    expect(h.store.clearCalls, 0);
    await h.controller.signOut();
    // The guest is left: its renewal no longer concerns anyone.
    expect(h.controller.guestRetryAfter, isNull);
    h.api.onMe = null;
    h.gateway.owned = <PlayPurchase>[_purchase];
    h.api.onRestore = (_, _) async => throw const ApiException(
      statusCode: 503,
      errorCode: 'google_play_unavailable',
      retryAfterSeconds: 300,
    );
    expect(await h.controller.restoreGuestPurchases(), isFalse);
    expect(h.controller.isGuestActionBusy, isTrue);
    await tester.pump(const Duration(seconds: 61));
    h.api.onRestore = null;
    expect(await h.controller.restoreGuestPurchases(), isTrue);
    await h.close();
  });

  testWidgets('a renewal delay longer than a minute also holds the resume of '
      'a guest recovered meanwhile, then lets it go', (tester) async {
    final h = _Harness();
    addTearDown(h.close);
    await h.controller.initialize();
    await h.controller.billing.loadPlans();
    expect(await h.controller.beginGuestPurchase(_monthly), isTrue);
    h.gateway.emit(
      const PlayBillingEvent(
        type: 'cancelled',
        obfuscatedAccountId: 'owner-fixture',
      ),
    );
    await tester.pump();
    h.api.onMe = (token) async => token == 'guest-token'
        ? throw const ApiException(statusCode: 401, errorCode: 'unauthorized')
        : throw const ApiNetworkException();
    h.api.onCreate = (_) async => throw const ApiException(
      statusCode: 429,
      errorCode: 'rate_limited',
      retryAfterSeconds: 3600,
    );
    await h.controller.refreshGuestAccount();
    expect(h.api.createdCredentials, hasLength(2));
    await tester.pump(const Duration(seconds: 61));
    // The guest that paid is recovered, but its profile cannot be read.
    h.gateway.owned = <PlayPurchase>[_otherGuestPurchase];
    h.api.onRestore = (_, _) async => GuestRestoreResult(
      session: _session('other-token'),
      userId: 'other-guest',
      purchaseStatus: 'verified',
      subscription: _active,
    );
    expect(await h.controller.restoreGuestPurchases(), isFalse);
    expect(h.api.restoredTokens, <String>['other-guest-purchase']);
    expect(h.controller.isSignedIn, isFalse);
    expect(h.controller.isGuestActionBusy, isFalse);
    h.api.onMe = null;
    h.api.profiles['other-token'] = _guest(userId: 'other-guest');
    h.api.onCreate = (_) async => GuestSessionResult(
      session: _session('other-token'),
      userId: 'other-guest',
    );
    await h.controller.onAppResumed();
    expect(h.api.createdCredentials, hasLength(2));
    await tester.pump(const Duration(seconds: 3600));
    await h.controller.onAppResumed();
    expect(h.api.createdCredentials, hasLength(3));
    expect(h.api.createdCredentials.last, h.api.restoredCredentials.last);
    expect(h.controller.profile?.userId, 'other-guest');
    await h.close();
  });

  testWidgets('a renewal delay longer than a minute ends with the sign-out: '
      'the next guest is resumed at once', (tester) async {
    final h = await _signedInGuest();
    addTearDown(h.close);
    _renewRefusedGuestToken(h);
    h.api.onCreate = (_) async => throw const ApiException(
      statusCode: 429,
      errorCode: 'rate_limited',
      retryAfterSeconds: 300,
    );
    await h.controller.refreshGuestAccount();
    await tester.pump(const Duration(seconds: 61));
    await h.controller.signOut();
    h.api.onMe = null;
    await h.controller.billing.loadPlans();
    // The answer of its creation is lost.
    h.api.onCreate = (_) async => throw const ApiNetworkException();
    expect(await h.controller.beginGuestPurchase(_monthly), isFalse);
    expect(h.controller.isSignedIn, isFalse);
    expect(h.api.createdCredentials, hasLength(2));
    h.api.onCreate = null;
    await h.controller.onAppResumed();
    expect(h.api.createdCredentials, hasLength(3));
    expect(h.controller.profile?.isGuest, isTrue);
    await h.close();
  });

  testWidgets(
    'disposing during provider Retry-After cancels its pending timer',
    (tester) async {
      final h = _Harness();
      addTearDown(h.close);
      await h.controller.initialize();
      await h.controller.billing.loadPlans();
      h.api.onCreate = (_) async => throw const ApiException(
        statusCode: 503,
        errorCode: 'google_play_unavailable',
        retryAfterSeconds: 60,
      );
      await h.controller.beginGuestPurchase(_monthly);
      expect(h.controller.isGuestActionBusy, isTrue);
      expect(h.controller.guestMessageKey, 'guest.serviceUnavailable');
      expect(h.api.createdCredentials, hasLength(1));
      await h.close();
      await tester.pump();
      expect(tester.takeException(), isNull);
      // Flutter's test binding additionally rejects any uncancelled timer at
      // test completion, before the sixty-second deadline can hide the leak.
    },
  );
}

Future<_Harness> _signedInGuest({
  DeviceLocationMigration? migration,
  VpnRuntimeState tunnelState = const VpnRuntimeState(
    phase: VpnRuntimePhase.connected,
    protocol: VpnProtocol.wireGuard,
  ),
  Object? migrationWriteFailure,
  Future<void> Function(Duration)? migrationDelay,
  AppPreferenceStore? preferences,
  DiagnosticService? diagnostics,
  _Tunnel? tunnel,
}) async {
  final h = _Harness(
    preferences: preferences,
    diagnostics: diagnostics,
    tunnel: tunnel,
    migrationDelay: migrationDelay,
  );
  h.store.storedSession = _session('guest-token');
  h.store.credential = _credential;
  h.store.autoResume = true;
  h.store.deviceIds['guest-fixture'] = 'device-fixture';
  h.store.migration = migration;
  h.store.migrationWriteFailure = migrationWriteFailure;
  h.tunnel.state = tunnelState;
  h.api.subscription = _active;
  await h.controller.initialize();
  await h.controller.billing.refreshSubscription();
  expect(h.controller.isSignedIn, isTrue);
  h.store.sessionWrites.clear();
  h.events.clear();
  return h;
}

// The server's answer once the location migration is done.
const _readyMigration = DeviceLocationMigration(
  migrationId: 'migration-fixture',
  deviceId: 'device-fixture',
  sourceLocationId: 'frankfurt-01',
  targetLocationId: 'frankfurt-02',
  status: LocationMigrationStatus.ready,
);

// The devices once that migration moved this one to its target.
const _devicesAtTarget = DeviceList(
  limit: 2,
  devices: <VpnDevice>[
    VpnDevice(
      deviceId: 'device-fixture',
      name: 'FuzeVPN Android',
      location: _target,
      createdAt: null,
    ),
  ],
);

// The server refuses the guest token (401); the renewal that follows gets
// 'renewed-token'.
void _renewRefusedGuestToken(_Harness h) {
  h.api.onMe = (token) async {
    if (token == 'guest-token') {
      throw const ApiException(statusCode: 401, errorCode: 'unauthorized');
    }
    return _guest();
  };
  h.api.onCreate = (_) async => GuestSessionResult(
    session: _session('renewed-token'),
    userId: 'guest-fixture',
  );
}

void _expectSeparateLoginPreservedGuest(_Harness h) {
  expect(h.controller.profile?.isGuest, isTrue);
  expect(h.controller.profile?.userId, 'guest-fixture');
  expect(h.controller.token, 'guest-token');
  expect(h.store.storedSession?.accessToken, 'guest-token');
  expect(h.controller.currentDeviceId, 'device-fixture');
  expect(h.controller.tunnelState.phase, VpnRuntimePhase.connected);
  expect(h.controller.billing.subscription?.hasAccess, isTrue);
  expect(h.store.autoResume, isTrue);
  expect(h.store.credential, _credential);
  expect(h.store.deviceIds['guest-fixture'], 'device-fixture');
  expect(h.tunnel.wireGuardKeys['guest-fixture'], _wireGuardPublicKey);
  expect(h.store.sessionWrites, isEmpty);
  expect(h.store.replacements, isEmpty);
  expect(h.store.clearCalls, 0);
  expect(h.tunnel.disconnectCalls, 0);
  expect(h.tunnel.clearedIdentities, isEmpty);
  // The candidate's session, if the server opened one, is the only one ended.
  expect(h.api.logoutTokens, [
    if (h.api.meTokens.contains('registered-token')) 'registered-token',
  ]);
  expect(h.api.claimCalls, 0);
  expect(h.api.restoredTokens, isEmpty);
  expect(h.api.verifiedTokens, isEmpty);
  expect(h.gateway.openedOwners, isEmpty);
}

class _Harness {
  _Harness({
    AppPreferenceStore? preferences,
    DiagnosticService? diagnostics,
    _Tunnel? tunnel,
    Future<void> Function(Duration)? migrationDelay,
    _Api Function(List<String> events) api = _Api.new,
  }) : tunnel = tunnel ?? _Tunnel() {
    store = _Store(events, this.tunnel);
    this.api = api(events);
    controller = VpnAppController(
      api: this.api,
      sessionStore: store,
      preferences: preferences ?? _Preferences(),
      tunnel: this.tunnel,
      billingGateway: gateway,
      billingApi: this.api,
      diagnostics: diagnostics,
      migrationDelay: migrationDelay,
    );
  }
  final events = <String>[];
  final _Tunnel tunnel;
  final gateway = _Gateway();
  late final _Store store;
  late final _Api api;
  late final VpnAppController controller;
  bool _closed = false;
  Future<void> close() async {
    if (_closed) return;
    _closed = true;
    controller.dispose();
    await tunnel.close();
  }
}

enum _BillingRequest { subscription, context, verification }

class _Api extends Fake
    implements VpnApiRepository, GuestApiRepository, BillingApiRepository {
  _Api(this.events);
  final List<String> events;
  final createdCredentials = <String>[];
  final restoredTokens = <String>[];
  final restoredCredentials = <String>[];
  final registeredKeys = <String>[];
  final createConsents = <(bool, bool)>[];
  final billingContextTokens = <String>[];
  final meTokens = <String>[];
  final verifiedTokens = <String>[];
  final logoutTokens = <String>[];
  final profiles = <String, UserProfile>{
    'guest-token': _guest(),
    'registered-token': _separateAccount,
  };
  int resetCalls = 0;
  Future<void> Function()? onReset;
  int loginCalls = 0;
  int claimCalls = 0;
  BillingSubscription subscription = _inactive;
  Future<GuestSessionResult> Function(String)? onCreate;
  Future<GuestRestoreResult> Function(String, String)? onRestore;
  Future<GuestClaimResult> Function(String, String, String)? onClaim;
  Future<UserProfile> Function(String)? onMe;
  Future<DeviceList> Function(String)? onDevices;
  Future<DeviceConfiguration> Function(String, String)? onRegister;
  Future<AuthSession> Function(String, String)? onLogin;
  Future<void> Function()? onVerify;
  BillingVerification Function(String token)? verificationFor;
  Object? verifyFailure;
  String verificationStatus = 'verified';

  @override
  Future<AuthSession> login({
    required String email,
    required String password,
  }) async {
    loginCalls++;
    return onLogin != null
        ? await onLogin!(email, password)
        : _session('registered-token');
  }

  @override
  Future<void> requestPasswordReset(String email) async {
    resetCalls++;
    if (onReset != null) await onReset!();
  }

  @override
  Future<GuestSessionResult> createGuestSession({
    required String guestCredential,
    bool termsAccepted = false,
    bool privacyAccepted = false,
  }) async {
    events.add('api.create');
    createdCredentials.add(guestCredential);
    createConsents.add((termsAccepted, privacyAccepted));
    return onCreate != null
        ? await onCreate!(guestCredential)
        : GuestSessionResult(
            session: _session('guest-token'),
            userId: 'guest-fixture',
          );
  }

  @override
  Future<GuestRestoreResult> restoreGuestSession({
    required String purchaseToken,
    required String guestCredential,
  }) async {
    events.add('api.restore');
    restoredTokens.add(purchaseToken);
    restoredCredentials.add(guestCredential);
    return onRestore != null
        ? await onRestore!(purchaseToken, guestCredential)
        : GuestRestoreResult(
            session: _session('guest-token'),
            userId: 'guest-fixture',
            purchaseStatus: 'verified',
            subscription: subscription,
          );
  }

  @override
  Future<GuestClaimResult> claimGuestAccount({
    required String token,
    required String email,
    required String password,
  }) async {
    claimCalls++;
    return onClaim != null
        ? await onClaim!(token, email, password)
        : const GuestClaimResult(
            emailVerified: false,
            verificationEmailSent: true,
          );
  }

  @override
  Future<UserProfile> me(String token) async {
    events.add('api.me:$token');
    meTokens.add(token);
    return onMe != null ? await onMe!(token) : profiles[token] ?? _guest();
  }

  @override
  Future<List<Location>> locations() async => const <Location>[_location];

  /// The server's answer to a location migration's poll, counted in
  /// [migrationPolls].
  DeviceLocationMigration? migrationPoll;
  int migrationPolls = 0;
  @override
  Future<DeviceLocationMigration> getLocationMigration({
    required String token,
    required String deviceId,
    required String migrationId,
  }) async {
    migrationPolls++;
    return migrationPoll!;
  }

  @override
  Future<DeviceList> listDevices(String token) async => onDevices != null
      ? await onDevices!(token)
      : const DeviceList(limit: 2, devices: <VpnDevice>[]);
  @override
  Future<DeviceConfiguration> registerDevice({
    required String token,
    required String name,
    required String publicKey,
    required String locationId,
    bool requestIpv6 = false,
  }) async {
    registeredKeys.add(publicKey);
    return onRegister != null
        ? await onRegister!(token, publicKey)
        : _deviceConfiguration;
  }

  @override
  Future<void> logout(String token) async {
    logoutTokens.add(token);
    events.add('api.logout');
  }

  Object? subscriptionFailure;
  Future<void> Function(String)? onSubscription;

  /// The server's answer to a purchase; by default, refused with an access.
  bool? allowPurchase;

  /// Called with each billing request and its access token; may throw.
  void Function(_BillingRequest, String)? onBilling;
  @override
  Future<BillingSubscription> getSubscription(String token) async {
    onBilling?.call(_BillingRequest.subscription, token);
    if (onSubscription != null) await onSubscription!(token);
    if (subscriptionFailure != null) throw subscriptionFailure!;
    return subscription;
  }
  @override
  Future<BillingPurchaseContext> getPurchaseContext(String token) async {
    onBilling?.call(_BillingRequest.context, token);
    billingContextTokens.add(token);
    return BillingPurchaseContext(
      obfuscatedAccountId: 'owner-fixture',
      purchaseAllowed: allowPurchase ?? !subscription.hasAccess,
    );
  }

  @override
  Future<BillingVerification> verifyPurchase({
    required String token,
    required String purchaseToken,
  }) async {
    onBilling?.call(_BillingRequest.verification, token);
    verifiedTokens.add(purchaseToken);
    if (onVerify != null) await onVerify!();
    if (verifyFailure != null) throw verifyFailure!;
    if (verificationFor case final verify?) return verify(purchaseToken);
    return BillingVerification(
      purchaseStatus: verificationStatus,
      subscription: subscription,
    );
  }
}

/// The rules of the real server: a guest credential is bound to the first
/// device it registers, for good; a removed key is refused as revoked, and any
/// other key of a bound credential as not found.
class _BindingApi extends _Api {
  _BindingApi(super.events);
  final credentials = <String, String>{'guest-token': _credential};
  final bound = <String, String>{_credential: _device.deviceId};
  final keys = <String, String>{_wireGuardPublicKey: _device.deviceId};
  final retired = <String>{};
  bool revocationAnswerLost = false;

  /// The session belongs to a claimed account, no longer limited to a device.
  bool accountSession = false;

  /// Devices no list shows this session hold every place of the account.
  bool placesTaken = false;
  String purchaseOwner = 'guest-fixture';
  ApiException? restoreFailure;
  Future<void> Function()? onRestoring;
  int _registered = 0;

  @override
  Future<DeviceList> listDevices(String token) async {
    final id = bound[credentials[token]];
    return DeviceList(
      limit: 5,
      devices: <VpnDevice>[
        if (id != null && keys.containsValue(id) && !retired.contains(id))
          VpnDevice(
            deviceId: id,
            name: 'FuzeVPN — Android',
            location: _location,
            createdAt: null,
          ),
      ],
    );
  }

  @override
  Future<void> revokeDevice({
    required String token,
    required String deviceId,
  }) async {
    retired.add(deviceId);
    if (revocationAnswerLost) throw const ApiNetworkException();
  }

  @override
  Future<DeviceConfiguration> registerDevice({
    required String token,
    required String name,
    required String publicKey,
    required String locationId,
    bool requestIpv6 = false,
  }) async {
    registeredKeys.add(publicKey);
    final known = keys[publicKey];
    if (retired.contains(known)) {
      throw const ApiException(
        statusCode: 409,
        errorCode: 'device_identity_revoked',
      );
    }
    final credential = credentials[token];
    final own = bound[credential];
    if (!accountSession && (known == null ? own != null : own != known)) {
      throw const ApiException(statusCode: 404, errorCode: 'not_found');
    }
    if (known == null && placesTaken) {
      throw const ApiException(statusCode: 409, errorCode: 'device_limit');
    }
    final id = keys[publicKey] = known ?? 'device-${++_registered}';
    if (credential != null) bound.putIfAbsent(credential, () => id);
    return DeviceConfiguration(
      deviceId: id,
      address: _deviceConfiguration.address,
      dns: _deviceConfiguration.dns,
      serverPublicKey: _deviceConfiguration.serverPublicKey,
      endpoint: _deviceConfiguration.endpoint,
      allowedIps: _deviceConfiguration.allowedIps,
    );
  }

  @override
  Future<GuestRestoreResult> restoreGuestSession({
    required String purchaseToken,
    required String guestCredential,
  }) async {
    events.add('api.restore');
    restoredTokens.add(purchaseToken);
    restoredCredentials.add(guestCredential);
    if (onRestoring case final wait?) {
      onRestoring = null;
      await wait();
    }
    if (restoreFailure case final failure?) throw failure;
    final token = 'restored-${restoredCredentials.length}';
    credentials[token] = guestCredential;
    profiles[token] = _guest(userId: purchaseOwner);
    return GuestRestoreResult(
      session: _session(token),
      userId: purchaseOwner,
      purchaseStatus: 'verified',
      subscription: subscription,
    );
  }
}

class _Store extends Fake
    implements
        SecureSessionStore,
        GuestCredentialStore,
        GuestSessionRenewalStore {
  _Store(this.events, this.tunnel);
  final List<String> events;
  final _Tunnel tunnel;
  AuthSession? storedSession;
  String? credential, pendingCredential;
  bool autoResume = false;
  int clearCalls = 0;
  final deviceIds = <String, String>{};
  final sessionWrites = <String?>[];
  final replacements = <String>[];
  Future<void> Function(AuthSession, String?)? onWrite;
  Future<void> Function()? onReplace;
  Future<void> Function()? onClear;
  bool clearFails = false;
  Object? autoResumeWriteFailure;
  @override
  Future<AuthSession?> readSession() async => storedSession;
  @override
  Future<void> writeSession(AuthSession session, {String? userId}) async {
    storedSession = session;
    sessionWrites.add(userId);
    if (onWrite != null) await onWrite!(session, userId);
  }

  @override
  Future<void> replaceGuestSession(
    AuthSession session, {
    required String userId,
  }) async {
    replacements.add(session.accessToken);
    storedSession = session;
    if (onReplace != null) await onReplace!();
  }

  @override
  Future<SessionTerminationResult> clearSession({bool expired = false}) async {
    events.add('store.clearSession');
    clearCalls++;
    if (onClear != null) await onClear!();
    if (clearFails) {
      return SessionTerminationResult(
        tunnelStopped: true,
        sessionCleared: false,
        sessionExpired: expired,
        storageError: 'secure_storage_write_failed',
      );
    }
    storedSession = null;
    if (!expired) autoResume = false;
    await tunnel.disconnect();
    return SessionTerminationResult(
      tunnelStopped: true,
      sessionCleared: true,
      sessionExpired: expired,
    );
  }

  /// What reading each credential slot throws, until it is written again.
  Object? credentialReadFailure, pendingReadFailure;
  @override
  Future<String?> readGuestCredential() async =>
      credentialReadFailure == null ? credential : throw credentialReadFailure!;
  @override
  Future<void> writeGuestCredential(String value) async {
    events.add('store.promote');
    credential = value;
    pendingCredential = null;
    credentialReadFailure = pendingReadFailure = null;
  }

  @override
  Future<String?> readPendingGuestCredential() async =>
      pendingReadFailure == null
      ? pendingCredential
      : throw pendingReadFailure!;
  @override
  Future<void> writePendingGuestCredential(String value) async {
    events.add('store.pending');
    pendingCredential = value;
    pendingReadFailure = null;
  }

  @override
  Future<void> clearGuestCredentials() async {
    credential = pendingCredential = null;
    autoResume = false;
  }

  @override
  Future<bool> readGuestAutoResume() async => autoResume;
  @override
  Future<void> writeGuestAutoResume(bool enabled) async {
    events.add('store.auto:$enabled');
    if (autoResumeWriteFailure != null) throw autoResumeWriteFailure!;
    autoResume = enabled;
  }

  @override
  Future<String?> readCurrentDeviceId({required String userId}) async =>
      deviceIds[userId];
  @override
  Future<void> writeCurrentDeviceId({
    required String userId,
    required String deviceId,
  }) async => deviceIds[userId] = deviceId;
  @override
  Future<void> clearCurrentDeviceId({required String userId}) async =>
      deviceIds.remove(userId);
  /// The location migration stored for its device, if any.
  DeviceLocationMigration? migration;
  @override
  Future<DeviceLocationMigration?> readLocationMigration({
    required String userId,
    required String deviceId,
  }) async => migration?.deviceId == deviceId ? migration : null;
  @override
  Future<void> clearLocationMigration({
    required String userId,
    required String deviceId,
  }) async {
    if (migration?.deviceId == deviceId) migration = null;
  }

  /// What writing the location migration record throws, if anything.
  Object? migrationWriteFailure;
  int migrationWrites = 0;
  @override
  Future<void> writeLocationMigration({
    required String userId,
    required DeviceLocationMigration migration,
  }) async {
    migrationWrites++;
    final Object? failure = migrationWriteFailure;
    if (failure != null) throw failure;
    this.migration = migration;
  }
}

class _AppRequestTunnel extends _Tunnel implements VpnAppRequestGateway {
  final appRequests = <bool>[];
  @override
  Future<void> setAppRequest({required bool pending}) async =>
      appRequests.add(pending);
}

class _Tunnel extends Fake implements VpnTunnelGateway {
  final _states = StreamController<VpnRuntimeState>.broadcast();
  VpnRuntimeState state = const VpnRuntimeState(phase: VpnRuntimePhase.idle);
  int disconnectCalls = 0;
  final clearedIdentities = <String>[];
  final wireGuardKeys = <String, String>{'guest-fixture': _wireGuardPublicKey};
  final connectedDeviceIds = <String>[];
  int keyCreations = 0;
  Future<VpnRuntimeState> Function()? onGetState;

  /// Publishes [next] as native code does.
  void emit(VpnRuntimeState next) {
    state = next;
    _states.add(next);
  }

  @override
  Stream<VpnRuntimeState> get states => _states.stream;
  @override
  Future<VpnRuntimeState> getState() async =>
      onGetState == null ? state : await onGetState!();
  @override
  Future<bool> requestVpnPermission() async => true;
  @override
  Future<String> getOrCreateWireGuardPublicKey({
    required String accountId,
  }) async {
    return wireGuardKeys.putIfAbsent(accountId, () {
      keyCreations++;
      return 'AwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwM=';
    });
  }

  @override
  Future<void> connectWireGuard({
    required String accountId,
    required DeviceConfiguration configuration,
    required Location location,
  }) async {
    connectedDeviceIds.add(configuration.deviceId);
    state = const VpnRuntimeState(
      phase: VpnRuntimePhase.connected,
      protocol: VpnProtocol.wireGuard,
    );
    _states.add(state);
  }

  @override
  Future<void> disconnect() async {
    disconnectCalls++;
    state = const VpnRuntimeState(phase: VpnRuntimePhase.idle);
  }

  @override
  Future<OpenVpnRevocationResult?> getOpenVpnRevocation({
    required String accountId,
    required String deviceId,
  }) async => null;
  @override
  Future<void> clearAccountIdentity({
    required String accountId,
    required String? expectedDeviceId,
  }) async {
    clearedIdentities.add(accountId);
    wireGuardKeys.remove(accountId);
  }

  Future<void> close() => _states.close();
}

/// Creates another key each time the previous one was erased.
class _FreshKeyTunnel extends _Tunnel {
  @override
  Future<String> getOrCreateWireGuardPublicKey({
    required String accountId,
  }) async => wireGuardKeys.putIfAbsent(
    accountId,
    () => base64Encode(List<int>.filled(32, 10 + ++keyCreations)),
  );
}

/// Says what native code sees of the physical networks (stealth contract
/// §3.3).
class _ReachabilityTunnel extends _Tunnel
    implements NetworkReachabilityProbe, UpdateNetworkProbe {
  _ReachabilityTunnel(this.reachability, {this.networkCut = false});

  NetworkReachability reachability;
  bool networkCut;
  @override
  Future<bool> networkCutByUpdate() async => networkCut;
  int probes = 0;
  Future<void> Function()? onProbe;

  @override
  Future<NetworkReachability> networkReachability() async {
    probes++;
    await onProbe?.call();
    return reachability;
  }
}

class _Preferences extends Fake implements AppPreferenceStore {
  @override
  Future<String?> readThemeMode() async => null;
  @override
  Future<String?> readLocale() async => null;
  @override
  Future<String?> readSelectedProtocol() async => 'wireguard';
  @override
  Future<String?> readSelectedLocation() async => _location.id;
  @override
  Future<bool?> readVerificationNeeded({required String userId}) async => false;
  @override
  Future<void> writeVerificationNeeded({
    required String userId,
    required bool value,
  }) async {}
}

class _DiagnosticPreferences extends _Preferences
    implements DiagnosticPreferenceStore {
  String? owner;
  Completer<void>? readReply;
  Completer<void>? writeReply;
  @override
  Future<bool> readAutomaticDiagnostics({required String userId}) async {
    await readReply?.future;
    return userId == owner;
  }

  @override
  Future<void> writeAutomaticDiagnostics(String? userId) async {
    owner = userId;
    await writeReply?.future;
  }
}

class _DiagnosticTunnel extends _Tunnel implements DiagnosticPlatformGateway {
  Completer<void>? metadataReply;
  @override
  Future<Map<String, Object?>> diagnosticMetadata() async {
    await metadataReply?.future;
    return const <String, Object?>{'app_version': '1.0.0', 'app_build': '1'};
  }

  @override
  Future<VpnRuntimeState> diagnosticSnapshot() async => state;
}

class _NoDiagnosticTransport extends ApiHttpTransport {
  @override
  Future<ApiHttpResponse> send(ApiHttpRequest request) async =>
      throw StateError('This test must not submit a diagnostic');
}

class _Gateway extends Fake
    implements PlayBillingGateway, BillingSessionGateway {
  List<PlayPurchase> owned = const <PlayPurchase>[];
  PlayBillingException? ownedFailure;
  final openedOwners = <String>[];
  int ownedQueries = 0;
  int accountInvalidations = 0;
  @override
  Future<void> invalidateAccount() async {
    accountInvalidations++;
  }

  final _events = StreamController<PlayBillingEvent>.broadcast();
  void emit(PlayBillingEvent event) => _events.add(event);
  @override
  Stream<PlayBillingEvent> get events => _events.stream;
  List<PlaySubscriptionPlan> plans = const <PlaySubscriptionPlan>[_monthly];
  Object? plansFailure;
  @override
  Future<List<PlaySubscriptionPlan>> queryPlans() async =>
      plansFailure == null ? plans : throw plansFailure!;
  @override
  Future<List<PlayPurchase>> queryOwnedPurchases() async {
    ownedQueries++;
    if (ownedFailure case final failure?) throw failure;
    return owned;
  }

  @override
  Future<void> launchSubscription({
    required PlaySubscriptionPlan plan,
    required String obfuscatedAccountId,
  }) async => openedOwners.add(obfuscatedAccountId);
  @override
  void dispose() {}
}

// Regressions adapted from reaudit-20261028/checks/06; real controller imports.
void _guestAdmissionCorrectionTests() {
  group('a guest session whose device the server retired', () {
    Future<_Harness> opened() async {
      final h = _Harness(tunnel: _FreshKeyTunnel(), api: _BindingApi.new);
      addTearDown(h.close);
      h.api.subscription = _active;
      h.gateway.owned = const <PlayPurchase>[_purchase];
      h.store.storedSession = _session('guest-token');
      h.store.credential = _credential;
      h.store.autoResume = true;
      h.store.deviceIds['guest-fixture'] = _device.deviceId;
      await h.controller.initialize();
      await pumpEventQueue();
      expect(h.controller.currentDevice?.deviceId, _device.deviceId);
      expect(h.controller.billing.subscription?.hasAccess, isTrue);
      return h;
    }

    Future<void> connect(_Harness h) async {
      await h.controller.connect();
      await pumpEventQueue();
    }

    void expectAccountAsked(_Harness h) {
      expect(h.tunnel.connectedDeviceIds, isEmpty);
      expect(h.controller.isConnecting, isFalse);
      expect(h.controller.notice?.messageKey, 'guest.deviceBlocked');
      expect(h.controller.deviceNeedsAccount, isTrue);
    }

    test('removed here, it registers again with a credential of its own', () async {
      final h = await opened();
      expect(
        await h.controller.revokeDevice(h.controller.currentDevice!),
        isTrue,
      );
      await connect(h);
      expect(h.tunnel.connectedDeviceIds, <String>['device-1']);
      expect(h.controller.notice, isNull);
      expect(h.controller.deviceNeedsAccount, isFalse);
      // The same guest, whose own purchase opened a session bound to nothing.
      expect(h.controller.profile?.userId, 'guest-fixture');
      expect(h.api.restoredTokens, <String>[_purchase.purchaseToken]);
      final fresh = h.api.restoredCredentials.single;
      expect(fresh, isNot(_credential));
      expect(h.store.credential, fresh);
      expect(h.store.pendingCredential, isNull);
      expect(h.store.autoResume, isTrue);
      expect(h.store.storedSession?.accessToken, 'restored-1');
      expect(h.controller.token, 'restored-1');
      // Durable before the server knows it, and before the session it opens.
      expect(
        h.events.indexOf('store.pending'),
        lessThan(h.events.indexOf('api.restore')),
      );
      expect(h.store.clearCalls, 0);
    });

    test('removed although its answer was lost, it registers again', () async {
      final h = await opened();
      (h.api as _BindingApi).revocationAnswerLost = true;
      await h.controller.revokeDevice(h.controller.currentDevice!);
      await connect(h);
      expect(h.tunnel.connectedDeviceIds, <String>['device-1']);
      expect(h.api.restoredCredentials, hasLength(1));
    });

    test('left, then restored with its former credential', () async {
      final h = await opened();
      await h.controller.revokeDevice(h.controller.currentDevice!);
      await h.controller.signOut();
      await pumpEventQueue();
      expect(await h.controller.restoreGuestPurchases(), isTrue);
      expect(h.api.restoredCredentials.single, _credential);
      await connect(h);
      expect(h.tunnel.connectedDeviceIds, <String>['device-1']);
      expect(h.api.restoredCredentials.last, isNot(_credential));
    });

    test('restored with a fresh credential beside a former key', () async {
      final h = _Harness(tunnel: _FreshKeyTunnel(), api: _BindingApi.new);
      addTearDown(h.close);
      h.api.subscription = _active;
      h.gateway.owned = const <PlayPurchase>[_purchase];
      h.store.deviceIds['guest-fixture'] = _device.deviceId;
      await h.controller.initialize();
      expect(await h.controller.restoreGuestPurchases(), isTrue);
      expect(h.api.restoredCredentials, hasLength(1));
      await connect(h);
      expect(h.tunnel.connectedDeviceIds, <String>['device-1']);
      expect(h.api.registeredKeys.first, _wireGuardPublicKey);
      expect(h.api.registeredKeys.last, isNot(_wireGuardPublicKey));
      // A new key was enough.
      expect(h.api.restoredCredentials, hasLength(1));
    });

    for (final (String name, void Function(_Harness) setUp)
        in <(String, void Function(_Harness))>[
          (
            'without its purchase on this phone',
            (h) => h.gateway.owned = const <PlayPurchase>[],
          ),
          (
            'with two purchases on this phone',
            (h) => h.gateway.owned = const <PlayPurchase>[
              _purchase,
              _otherGuestPurchase,
            ],
          ),
          (
            'with the purchase of another guest',
            (h) => (h.api as _BindingApi).purchaseOwner = 'other-guest',
          ),
          (
            'with a purchase a registered account owns',
            (h) => (h.api as _BindingApi).restoreFailure = const ApiException(
              statusCode: 409,
              errorCode: 'account_login_required',
            ),
          ),
        ]) {
      test('$name, it asks for an account, which then connects', () async {
        final h = await opened();
        setUp(h);
        await h.controller.revokeDevice(h.controller.currentDevice!);
        await connect(h);
        expectAccountAsked(h);
        expect(h.controller.token, 'guest-token');
        expect(h.controller.profile?.userId, 'guest-fixture');
        expect(h.store.credential, _credential);
        expect(h.store.replacements, isEmpty);
        expect(h.store.clearCalls, 0);
        h.api.onClaim = (_, _, _) async {
          (h.api as _BindingApi).accountSession = true;
          h.api.profiles['guest-token'] = _claimed();
          return const GuestClaimResult(
            emailVerified: false,
            verificationEmailSent: true,
          );
        };
        expect(
          await h.controller.claimGuestAccount(
            email: 'new@example.test',
            password: 'fixture-password',
          ),
          isTrue,
        );
        // What asked for an account is no longer said.
        expect(h.controller.notice, isNull);
        expect(h.controller.deviceNeedsAccount, isFalse);
        await connect(h);
        expect(h.tunnel.connectedDeviceIds, <String>['device-1']);
      });
    }

    test('a service down for now is not a refusal, and keeps the credential '
        'already sent', () async {
      final h = await opened();
      await h.controller.revokeDevice(h.controller.currentDevice!);
      (h.api as _BindingApi).restoreFailure = const ApiException(
        statusCode: 503,
        errorCode: 'service_unavailable',
        retryAfterSeconds: 1,
      );
      await connect(h);
      expect(h.tunnel.connectedDeviceIds, isEmpty);
      expect(h.controller.notice?.messageKey, 'guest.serviceUnavailable');
      expect(h.controller.deviceNeedsAccount, isFalse);
      expect(h.controller.isSignedIn, isTrue);
      final pending = h.store.pendingCredential;
      // Asked again twice after its short delay, then said.
      expect(h.api.restoredCredentials, List.filled(3, pending));
      (h.api as _BindingApi).restoreFailure = null;
      await Future<void>.delayed(const Duration(milliseconds: 1100));
      await connect(h);
      expect(h.api.restoredCredentials, List.filled(4, pending));
      expect(h.tunnel.connectedDeviceIds, <String>['device-1']);
    });

    // Google Play off, absent or without an account, or an app installed from
    // elsewhere: this phone gives no purchase, today as at the next tap.
    for (final code in ['unavailable', 'other_store']) {
      test('without a usable Google Play ($code), it asks for an account', () async {
        final h = await opened();
        await h.controller.revokeDevice(h.controller.currentDevice!);
        h.gateway.ownedFailure = PlayBillingException(code);
        for (var tap = 0; tap < 2; tap++) {
          await connect(h);
          expectAccountAsked(h);
          expect(h.controller.noticeNeedsAccount, isTrue);
          expect(h.controller.guestMessageKey, isNull);
          expect(h.controller.token, 'guest-token');
          expect(h.store.credential, _credential);
          expect(h.api.restoredCredentials, isEmpty);
        }
        // Nothing is given up: it is read again at each tap.
        h.gateway.ownedFailure = null;
        await connect(h);
        expect(h.tunnel.connectedDeviceIds, <String>['device-1']);
        expect(h.controller.deviceNeedsAccount, isFalse);
      });
    }

    for (final code in ['network', 'busy']) {
      test('a Google Play that fails for now ($code) refuses nothing', () async {
        final h = await opened();
        await h.controller.revokeDevice(h.controller.currentDevice!);
        h.gateway.ownedFailure = PlayBillingException(code);
        await connect(h);
        expect(h.controller.notice?.messageKey, 'guest.serviceUnavailable');
        expect(h.controller.deviceNeedsAccount, isFalse);
        h.gateway.ownedFailure = null;
        await connect(h);
        expect(h.tunnel.connectedDeviceIds, <String>['device-1']);
      });
    }

    test('an app stopped between the two writes goes on with the credential '
        'it kept', () async {
      final h = await opened();
      await h.controller.revokeDevice(h.controller.currentDevice!);
      h.store.onReplace = () => Completer<void>().future;
      unawaited(h.controller.connect());
      await pumpEventQueue();
      final kept = h.api.restoredCredentials.single;
      expect(h.store.credential, kept);
      final next = _Harness(tunnel: _FreshKeyTunnel(), api: _BindingApi.new);
      addTearDown(next.close);
      final server = h.api as _BindingApi;
      (next.api as _BindingApi)
        ..subscription = _active
        ..credentials.addAll(server.credentials)
        ..bound.addAll(server.bound)
        ..keys.addAll(server.keys)
        ..retired.addAll(server.retired);
      next.gateway.owned = const <PlayPurchase>[_purchase];
      next.store
        ..storedSession = _session('guest-token')
        ..credential = kept
        ..autoResume = true;
      await next.controller.initialize();
      await pumpEventQueue();
      await connect(next);
      expect(next.tunnel.connectedDeviceIds, hasLength(1));
      expect(next.controller.profile?.userId, 'guest-fixture');
    });

    test('cancelled while the purchase is checked, nothing connects', () async {
      final h = await opened();
      await h.controller.revokeDevice(h.controller.currentDevice!);
      final entered = Completer<void>();
      final reply = Completer<void>();
      (h.api as _BindingApi).onRestoring = () {
        entered.complete();
        return reply.future;
      };
      final connecting = h.controller.connect();
      await entered.future;
      await h.controller.disconnect();
      reply.complete();
      await connecting;
      await pumpEventQueue();
      expect(h.tunnel.connectedDeviceIds, isEmpty);
      expect(h.controller.isConnecting, isFalse);
      expect(h.controller.notice?.messageKey, isNot('guest.deviceBlocked'));
      // The next tap goes on from there.
      await connect(h);
      expect(h.tunnel.connectedDeviceIds, hasLength(1));
    });

    test('claimed on another phone, it is told to sign in and restores '
        'nothing', () async {
      final h = await opened();
      h.api.profiles['guest-token'] = _claimed(redacted: true);
      await h.controller.refreshGuestAccount();
      expect(h.controller.profile?.isGuest, isFalse);
      (h.api as _BindingApi).retired.add(_device.deviceId);
      await connect(h);
      expectAccountAsked(h);
      expect(h.api.restoredTokens, isEmpty);
      expect(h.controller.isSignedIn, isTrue);
      expect(h.store.clearCalls, 0);
    });

    test('claimed on another phone, then removed here, it needs its account '
        'at once', () async {
      final h = await opened();
      h.api.profiles['guest-token'] = _claimed(redacted: true);
      await h.controller.refreshGuestAccount();
      expect(
        await h.controller.revokeDevice(h.controller.currentDevice!),
        isTrue,
      );
      expect(h.controller.deviceNeedsAccount, isTrue);
    });

    test('places taken by former installations are not called a list to '
        'empty', () async {
      final h = _Harness(tunnel: _FreshKeyTunnel(), api: _BindingApi.new);
      addTearDown(h.close);
      h.api.subscription = _active;
      h.gateway.owned = const <PlayPurchase>[_purchase];
      (h.api as _BindingApi).placesTaken = true;
      await h.controller.initialize();
      expect(await h.controller.restoreGuestPurchases(), isTrue);
      await connect(h);
      expect(h.tunnel.connectedDeviceIds, isEmpty);
      expect(h.controller.notice?.titleKey, 'notice.deviceLimit.title');
      expect(h.controller.notice?.messageKey, 'guest.deviceLimit');
      expect(h.controller.notice?.diagnosticCode, isNotNull);
    });

    test('a former key replaced at the limit says the same', () async {
      final h = await opened();
      (h.api as _BindingApi)
        ..retired.add(_device.deviceId)
        ..bound.remove(_credential)
        ..placesTaken = true;
      await connect(h);
      expect(h.controller.notice?.messageKey, 'guest.deviceLimit');
    });

    test('an account keeps its own words at the limit', () async {
      final h = await opened();
      h.api.profiles['guest-token'] = _claimed();
      await h.controller.refreshGuestAccount();
      (h.api as _BindingApi)
        ..accountSession = true
        ..placesTaken = true;
      await h.controller.revokeDevice(h.controller.currentDevice!);
      await connect(h);
      expect(h.controller.notice?.titleKey, 'notice.api.title');
      expect(h.controller.notice?.arguments['code'], 'device_limit');
    });
  });

  group('guest network messages (stealth contract §3.3)', () {
    Future<_Harness> resumeWithoutApi(NetworkReachability reachability) async {
      final h = _Harness(tunnel: _ReachabilityTunnel(reachability));
      h.store.storedSession = AuthSession(
        accessToken: 'expired-token',
        expiresAt: DateTime.utc(2020),
      );
      h.store.credential = _credential;
      h.store.autoResume = true;
      h.store.deviceIds['guest-fixture'] = 'device-fixture';
      // Its device is still on the account: only the network is told about.
      h.api.onDevices = (_) async =>
          const DeviceList(limit: 2, devices: <VpnDevice>[_device]);
      h.api.onCreate = (_) async =>
          throw const ApiNetworkException(stage: 'dns');
      await h.controller.initialize();
      return h;
    }

    test('no Internet: the guest is told so, recovery stays deferred', () async {
      final h = await resumeWithoutApi(NetworkReachability.offline);
      addTearDown(h.close);
      expect(h.controller.guestMessageKey, 'guest.networkOffline');
      expect(h.controller.notice?.messageKey, 'guest.networkOffline');
      expect((h.tunnel as _ReachabilityTunnel).probes, 1);
      expect(h.store.credential, _credential);
      expect(h.store.autoResume, isTrue);
      expect(h.store.clearCalls, 0);
    });

    for (final foreground in <bool>[false, true]) {
      test('a recovery attempted again (${foreground ? 'foreground' : 'retry'}) '
          'says what this attempt met', () async {
        final h = await resumeWithoutApi(NetworkReachability.offline);
        addTearDown(h.close);
        final tunnel = h.tunnel as _ReachabilityTunnel;
        Future<void> again() => foreground
            ? h.controller.onAppResumed()
            : h.controller.retryAccountRestoration();
        tunnel.reachability = NetworkReachability.captive;
        await again();
        await pumpEventQueue();
        expect(h.api.createdCredentials, hasLength(2));
        expect(h.controller.hasPendingAccountRestoration, isTrue);
        expect(h.controller.guestMessageKey, 'guest.captivePortal');
        expect(h.controller.notice?.messageKey, 'guest.captivePortal');
        tunnel.reachability = NetworkReachability.online;
        h.api.onCreate = null;
        await again();
        await pumpEventQueue();
        expect(h.controller.isSignedIn, isTrue);
        expect(h.controller.guestMessageKey, isNull);
        expect(h.controller.notice, isNull);
      });
    }

    test('a recovery that succeeds keeps the notice of something else',
        () async {
      final h = await resumeWithoutApi(NetworkReachability.offline);
      addTearDown(h.close);
      h.api.onCreate = null;
      h.api.onDevices = (_) async => throw const ApiException(
        statusCode: 503,
        errorCode: 'server_error',
      );
      await h.controller.onAppResumed();
      await pumpEventQueue();
      expect(h.controller.isSignedIn, isTrue);
      expect(h.controller.guestMessageKey, isNull);
      expect(h.controller.notice, isNotNull);
      expect(h.controller.notice?.messageKey, isNot('guest.networkOffline'));
    });

    test('a captive portal answering for the API never ends a guest whose '
        'recovery is retried', () async {
      final h = await resumeWithoutApi(NetworkReachability.offline);
      addTearDown(h.close);
      (h.tunnel as _ReachabilityTunnel).reachability =
          NetworkReachability.captive;
      h.api.onCreate = (_) async =>
          throw const ApiException(statusCode: 302, errorCode: 'api_error');
      await h.controller.retryAccountRestoration();
      expect(h.controller.hasPendingAccountRestoration, isTrue);
      expect(h.controller.notice?.messageKey, 'guest.captivePortal');
      expect(h.store.clearCalls, 0);
    });

    test('a retry whose credential the server refuses ends the expired '
        'session', () async {
      final h = await resumeWithoutApi(NetworkReachability.offline);
      addTearDown(h.close);
      h.api.onCreate = (_) async =>
          throw const ApiException(statusCode: 401, errorCode: 'unauthorized');
      await h.controller.retryAccountRestoration();
      expect(h.controller.hasPendingAccountRestoration, isFalse);
      expect(h.controller.notice?.arguments['code'], 'unauthorized');
      expect(h.store.clearCalls, 1);
    });

    test('a refusal met in the foreground is said and ends nothing unasked',
        () async {
      final h = await resumeWithoutApi(NetworkReachability.offline);
      addTearDown(h.close);
      h.api.onCreate = (_) async =>
          throw const ApiException(statusCode: 401, errorCode: 'unauthorized');
      await h.controller.onAppResumed();
      expect(h.controller.hasPendingAccountRestoration, isTrue);
      expect(h.controller.notice?.arguments['code'], 'unauthorized');
      expect(h.store.clearCalls, 0);
      expect(h.tunnel.disconnectCalls, 0);
      // The user's own retry asks the server again before it ends anything.
      await h.controller.retryAccountRestoration();
      expect(h.api.createdCredentials, hasLength(3));
      expect(h.controller.hasPendingAccountRestoration, isFalse);
      expect(h.controller.notice?.arguments['code'], 'unauthorized');
      expect(h.store.clearCalls, 1);
    });

    test('a retry whose credential the server refuses says so and never stops '
        'a running tunnel', () async {
      final h = await resumeWithoutApi(NetworkReachability.offline);
      addTearDown(h.close);
      h.tunnel.emit(
        const VpnRuntimeState(
          phase: VpnRuntimePhase.connected,
          protocol: VpnProtocol.wireGuard,
        ),
      );
      await pumpEventQueue();
      h.api.onCreate = (_) async =>
          throw const ApiException(statusCode: 401, errorCode: 'unauthorized');
      await h.controller.retryAccountRestoration();
      expect(h.controller.notice?.arguments['code'], 'unauthorized');
      expect(h.controller.hasPendingAccountRestoration, isTrue);
      expect(h.controller.tunnelState.phase, VpnRuntimePhase.connected);
      expect(h.tunnel.disconnectCalls, 0);
      expect(h.store.clearCalls, 0);
      // Once the user has disconnected, the same retry ends the session.
      await h.controller.requestUserDisconnect();
      h.tunnel.emit(const VpnRuntimeState(phase: VpnRuntimePhase.idle));
      await pumpEventQueue();
      await h.controller.retryAccountRestoration();
      expect(h.controller.hasPendingAccountRestoration, isFalse);
      expect(h.controller.notice?.arguments['code'], 'unauthorized');
      expect(h.store.clearCalls, 1);
    });

    test('a refusal met in the foreground is cleared by the recovery that '
        'follows', () async {
      final h = await resumeWithoutApi(NetworkReachability.offline);
      addTearDown(h.close);
      h.api.onCreate = (_) async =>
          throw const ApiException(statusCode: 401, errorCode: 'unauthorized');
      await h.controller.onAppResumed();
      expect(h.controller.notice?.arguments['code'], 'unauthorized');
      h.api.onCreate = null;
      await h.controller.onAppResumed();
      await pumpEventQueue();
      expect(h.controller.isSignedIn, isTrue);
      expect(h.controller.notice, isNull);
    });

    test('a renewal that succeeds clears the notice of the one that failed',
        () async {
      final h = await _signedInGuest();
      addTearDown(h.close);
      _renewRefusedGuestToken(h);
      h.api.onCreate = (_) async => throw const ApiNetworkException();
      await h.controller.refreshGuestAccount();
      expect(h.controller.notice?.messageKey, 'guest.serviceUnavailable');
      expect(h.controller.guestMessageKey, 'guest.serviceUnavailable');
      _renewRefusedGuestToken(h);
      await h.controller.refreshGuestAccount();
      expect(h.controller.token, 'renewed-token');
      expect(h.controller.notice, isNull);
      expect(h.controller.guestMessageKey, isNull);
    });

    test('a captive portal answering for the API does not end a guest whose '
        'token is renewed', () async {
      final h = await _signedInGuest();
      addTearDown(h.close);
      _renewRefusedGuestToken(h);
      h.api.onCreate = (_) async =>
          throw const ApiException(statusCode: 302, errorCode: 'api_error');
      await h.controller.refreshGuestAccount();
      expect(h.api.createdCredentials, hasLength(1));
      expect(h.controller.isSignedIn, isTrue);
      expect(h.controller.token, 'guest-token');
      expect(h.controller.tunnelState.phase, VpnRuntimePhase.connected);
      expect(h.store.clearCalls, 0);
    });

    test('a captive portal asks to sign in to the network; a network '
        'Android could not validate is present, the API does not answer '
        'from it', () async {
      for (final (reachability, key) in [
        (NetworkReachability.captive, 'guest.captivePortal'),
        (NetworkReachability.unvalidated, 'guest.apiUnreachable'),
      ]) {
        final h = await resumeWithoutApi(reachability);
        expect(h.controller.guestMessageKey, key, reason: '$reachability');
        expect(h.controller.notice?.messageKey, key, reason: '$reachability');
        await h.close();
      }
    });

    test('a location change near the expiry names the network that keeps '
        'the token from renewing', () async {
      for (final (reachability, key) in [
        (NetworkReachability.offline, 'guest.networkOffline'),
        (NetworkReachability.captive, 'guest.captivePortal'),
        (NetworkReachability.online, 'guest.apiUnreachable'),
      ]) {
        final h = _Harness(tunnel: _ReachabilityTunnel(reachability));
        h.store.credential = _credential;
        h.store.autoResume = true;
        h.store.storedSession = AuthSession(
          accessToken: 'guest-token',
          expiresAt: DateTime.now().add(const Duration(minutes: 1)),
        );
        await h.controller.initialize();
        expect(h.controller.canChangeLocation, isTrue);
        h.api.onCreate = (_) async =>
            throw const ApiNetworkException(stage: 'dns');
        await h.controller.changeLocationAndConnect(_location);
        expect(h.api.createdCredentials, <String>[_credential]);
        expect(h.controller.notice?.titleKey, 'billing.title');
        expect(h.controller.notice?.messageKey, key, reason: '$reachability');
        expect(h.tunnel.connectedDeviceIds, isEmpty);
        expect(h.controller.token, 'guest-token');
        await h.close();
      }
    });

    test('a network Android keeps from the app since its update is told in '
        'place of what the networks show', () async {
      const failure = ApiNetworkException(stage: 'connect');
      Future<_Harness> guest() async {
        final h = _Harness(
          tunnel: _ReachabilityTunnel(
            NetworkReachability.online,
            networkCut: true,
          ),
        );
        addTearDown(h.close);
        h.store.storedSession = _session('guest-token');
        h.store.credential = _credential;
        h.store.autoResume = true;
        await h.controller.initialize();
        await pumpEventQueue();
        return h;
      }

      var h = await guest();
      h.api.onClaim = (_, _, _) async => throw failure;
      h.api.onMe = (_) async => throw failure;
      expect(
        await h.controller.claimGuestAccount(
          email: 'new@example.test',
          password: 'fixture-password',
        ),
        isFalse,
      );
      expect(h.controller.guestMessageKey, 'network.cutByUpdate');
      // What the networks show is still read: a guest near the end of its
      // session connects from its cache with it.
      expect((h.tunnel as _ReachabilityTunnel).probes, greaterThan(0));

      h = await guest();
      h.api.subscriptionFailure = failure;
      await h.controller.billing.refreshSubscription();
      expect(h.controller.billing.messageKey, 'network.cutByUpdate');
      await h.controller.restoreGuestPurchases();
      expect(h.controller.guestMessageKey, 'network.cutByUpdate');
      // It answers after all: nothing says so any more.
      h.api.subscriptionFailure = null;
      await h.controller.billing.loadPlans();
      expect(h.controller.billing.messageKey, isNull);
      expect(h.controller.guestMessageKey, isNull);
    });

    test('a location change that renews the session once its tunnel is '
        'stopped is one request for the VPN service', () async {
      final tunnel = _AppRequestTunnel();
      final h = _Harness(tunnel: tunnel);
      addTearDown(h.close);
      h.store.credential = _credential;
      h.store.autoResume = true;
      h.store.deviceIds['guest-fixture'] = 'device-fixture';
      h.store.storedSession = AuthSession(
        accessToken: 'guest-token',
        expiresAt: DateTime.now().add(const Duration(minutes: 1)),
      );
      // A tunnel that carries nothing: the session is renewed without it.
      tunnel.state = const VpnRuntimeState(
        phase: VpnRuntimePhase.connecting,
        protocol: VpnProtocol.wireGuard,
        locationId: 'frankfurt-02',
        messageCode: 'wireguard_waiting_network',
      );
      h.api.onDevices = (_) async =>
          const DeviceList(limit: 2, devices: <VpnDevice>[_device]);
      h.api.onRegister = (_, _) async => _deviceConfiguration;
      h.api.onCreate = (_) async => GuestSessionResult(
        session: _session('renewed-token'),
        userId: 'guest-fixture',
      );
      await h.controller.initialize();
      await pumpEventQueue();
      tunnel.appRequests.clear();
      await h.controller.changeLocationAndConnect(_location);
      expect(h.controller.token, 'renewed-token');
      expect(tunnel.disconnectCalls, 1);
      expect(tunnel.connectedDeviceIds, <String>['device-fixture']);
      // Ended in between, native code would stop the service and its
      // notification, then start them again.
      expect(tunnel.appRequests, <bool>[true, false]);
    });

    test('a refused renewal for a server answer keeps its message on a '
        'location change', () async {
      final h = _Harness(
        tunnel: _ReachabilityTunnel(NetworkReachability.offline),
      );
      addTearDown(h.close);
      h.store.credential = _credential;
      h.store.autoResume = true;
      h.store.storedSession = AuthSession(
        accessToken: 'guest-token',
        expiresAt: DateTime.now().add(const Duration(minutes: 1)),
      );
      await h.controller.initialize();
      h.api.onCreate = (_) async =>
          throw const ApiException(statusCode: 503, errorCode: 'server_error');
      await h.controller.changeLocationAndConnect(_location);
      expect((h.tunnel as _ReachabilityTunnel).probes, 0);
      expect(h.controller.notice?.messageKey, 'guest.serviceUnavailable');
    });

    test('an account creation that cannot reach the API says what the '
        'network shows', () async {
      for (final (reachability, key) in [
        (NetworkReachability.offline, 'guest.networkOffline'),
        (NetworkReachability.captive, 'guest.captivePortal'),
        (NetworkReachability.unvalidated, 'guest.apiUnreachable'),
        (NetworkReachability.online, 'guest.apiUnreachable'),
        (NetworkReachability.unknown, 'guest.claimError'),
      ]) {
        final h = _Harness(tunnel: _ReachabilityTunnel(reachability));
        h.store.storedSession = _session('guest-token');
        h.store.credential = _credential;
        h.store.autoResume = true;
        await h.controller.initialize();
        expect(h.controller.profile?.canClaimAccount, isTrue);
        h.api.onClaim = (_, _, _) async =>
            throw const ApiNetworkException(stage: 'connect');
        h.api.onMe = (_) async =>
            throw const ApiNetworkException(stage: 'connect');
        expect(
          await h.controller.claimGuestAccount(
            email: 'new@example.test',
            password: 'fixture-password',
          ),
          isFalse,
        );
        expect(h.controller.guestMessageKey, key, reason: '$reachability');
        expect(h.controller.profile?.isGuest, isTrue);
        await h.close();
      }
    });

    test('a subscription check that cannot reach the API says what the '
        'network shows', () async {
      for (final (reachability, key) in [
        (NetworkReachability.offline, 'network.offline'),
        (NetworkReachability.captive, 'network.captivePortal'),
        (NetworkReachability.unvalidated, 'network.unvalidated'),
        (NetworkReachability.online, 'network.apiUnreachable'),
        (NetworkReachability.unknown, 'billing.readError'),
      ]) {
        final h = _Harness(tunnel: _ReachabilityTunnel(reachability));
        h.store.storedSession = _session('guest-token');
        h.store.credential = _credential;
        h.store.autoResume = true;
        await h.controller.initialize();
        h.api.subscriptionFailure = const ApiNetworkException(stage: 'tls');
        await h.controller.billing.refreshSubscription();
        expect(
          h.controller.billing.messageKey,
          key,
          reason: '$reachability',
        );
        await h.close();
      }
    });

    test('a subscription refused by the API, or checked through the tunnel, '
        'is never probed', () async {
      final h = _Harness(
        tunnel: _ReachabilityTunnel(NetworkReachability.offline),
      );
      addTearDown(h.close);
      h.store.storedSession = _session('guest-token');
      h.store.credential = _credential;
      h.store.autoResume = true;
      await h.controller.initialize();
      final int before = (h.tunnel as _ReachabilityTunnel).probes;
      h.api.subscriptionFailure = const ApiException(
        statusCode: 503,
        errorCode: 'server_error',
      );
      await h.controller.billing.refreshSubscription();
      expect(h.controller.billing.messageKey, 'billing.readError');
      h.tunnel.state = const VpnRuntimeState(
        phase: VpnRuntimePhase.connected,
        protocol: VpnProtocol.wireGuard,
      );
      h.controller.tunnelState = h.tunnel.state;
      h.api.subscriptionFailure = const ApiNetworkException(stage: 'tls');
      await h.controller.billing.refreshSubscription();
      expect(h.controller.billing.messageKey, 'billing.readError');
      expect((h.tunnel as _ReachabilityTunnel).probes, before);
    });

    test('an account creation refused by the API keeps its message', () async {
      final h = _Harness(
        tunnel: _ReachabilityTunnel(NetworkReachability.offline),
      );
      addTearDown(h.close);
      h.store.storedSession = _session('guest-token');
      h.store.credential = _credential;
      h.store.autoResume = true;
      await h.controller.initialize();
      h.api.onClaim = (_, _, _) async =>
          throw const ApiException(statusCode: 409, errorCode: 'email_exists');
      h.api.onMe = (_) async =>
          throw const ApiNetworkException(stage: 'connect');
      await h.controller.claimGuestAccount(
        email: 'existing@example.test',
        password: 'fixture-password',
      );
      expect((h.tunnel as _ReachabilityTunnel).probes, 0);
      expect(h.controller.guestMessageKey, 'guest.emailExists');
    });

    test('a present network without the API says the API does not answer',
        () async {
      final h = await resumeWithoutApi(NetworkReachability.online);
      addTearDown(h.close);
      expect(h.controller.guestMessageKey, 'guest.apiUnreachable');
      expect(h.controller.notice?.messageKey, 'guest.apiUnreachable');
    });

    test('an unknown network keeps the current message', () async {
      final h = await resumeWithoutApi(NetworkReachability.unknown);
      addTearDown(h.close);
      expect(h.controller.guestMessageKey, 'guest.serviceUnavailable');
      expect(h.controller.notice?.messageKey, 'guest.serviceUnavailable');
    });

    test('a server answer is never probed', () async {
      final h = _Harness(
        tunnel: _ReachabilityTunnel(NetworkReachability.offline),
      );
      addTearDown(h.close);
      h.store.storedSession = AuthSession(
        accessToken: 'expired-token',
        expiresAt: DateTime.utc(2020),
      );
      h.store.credential = _credential;
      h.store.autoResume = true;
      h.api.onCreate = (_) async => throw const ApiException(
        statusCode: 503,
        errorCode: 'server_error',
      );
      await h.controller.initialize();
      expect((h.tunnel as _ReachabilityTunnel).probes, 0);
      expect(h.controller.guestMessageKey, 'guest.serviceUnavailable');
    });
  });

  group('guest admission correction 2026-10-28', () {
    test(
      'a partial native write failure is reconciled while authorization is still current',
      () async {
        final h = _Harness();
        addTearDown(h.close);
        await h.controller.initialize();
        h.store.credential = _credential;
        h.store.autoResume = true;
        h.store.onWrite = (_, __) async =>
            throw const NativeVpnException('secure_storage_write_failed');
        await h.controller.onAppResumed();
        expect(h.store.storedSession, isNull);
        expect(h.controller.token, isNull);
        expect(h.controller.profile, isNull);
        expect(h.controller.hasPendingAccountRestoration, isFalse);
        expect(h.store.clearCalls, 1);
        expect(h.store.credential, _credential);
        expect(h.controller.sessionTermination, isNull);
        // Recovery and its message survive the purge (A02-guest-01).
        expect(h.store.autoResume, isTrue);
        expect(h.controller.guestMessageKey, 'guest.storageFull');
        h.store.onWrite = null;
        expect(
          await h.controller.signIn(
            email: 'existing@example.test',
            password: 'fixture',
          ),
          isTrue,
        );
        expect(h.controller.token, 'registered-token');
        expect(h.store.storedSession?.accessToken, 'registered-token');
      },
    );

    test(
      'logout owns cleanup of a late failed guest write before a newer admission',
      () async {
        final h = _Harness();
        addTearDown(h.close);
        await h.controller.initialize();
        h.store.credential = _credential;
        h.store.autoResume = true;
        final entered = Completer<void>();
        final release = Completer<void>();
        h.store.onWrite = (_, __) async {
          entered.complete();
          await release.future;
          throw const NativeVpnException('secure_storage_write_failed');
        };
        final resuming = h.controller.onAppResumed();
        await entered.future;
        final leaving = h.controller.signOut();
        release.complete();
        await leaving;
        await resuming;
        expect(h.store.clearCalls, 1);
        expect(h.store.credential, _credential);
        h.store.onWrite = null;
        expect(
          await h.controller.signIn(
            email: 'existing@example.test',
            password: 'fixture',
          ),
          isTrue,
        );
        expect(h.controller.token, 'registered-token');
        expect(h.store.storedSession?.accessToken, 'registered-token');
        expect(h.store.clearCalls, 1);
      },
    );

    for (final replacingExpired in [false, true]) {
      test(
        'late native write failure after authorization revocation is reconciled (expired=$replacingExpired)',
        () async {
          final h = _Harness();
          addTearDown(h.close);
          if (!replacingExpired) await h.controller.initialize();
          h.store.credential = _credential;
          h.store.autoResume = true;
          final entered = Completer<void>();
          final release = Completer<void>();
          Future<void> lateFailure() async {
            entered.complete();
            await release.future;
            throw const NativeVpnException('secure_storage_write_failed');
          }

          if (replacingExpired) {
            h.store.storedSession = AuthSession(
              accessToken: 'expired-token',
              expiresAt: DateTime.utc(2000),
            );
            h.store.onReplace = lateFailure;
          } else {
            h.store.onWrite = (_, __) => lateFailure();
          }
          final recovering = replacingExpired
              ? h.controller.initialize()
              : h.controller.onAppResumed();
          await entered.future;
          h.controller.isAuthenticating = true;
          release.complete();
          await recovering;
          expect(h.store.storedSession, isNull);
          expect(h.controller.token, isNull);
          expect(h.controller.profile, isNull);
          expect(h.controller.hasPendingAccountRestoration, isFalse);
          expect(h.store.clearCalls, 1);
          expect(h.store.credential, _credential);
          // An abandoned automatic admission is not a logout (A02-guest-01).
          expect(h.store.autoResume, isTrue);
          expect(h.controller.sessionTermination, isNull);
        },
      );
    }

    test(
      'an in-flight reset excludes renewal of a near-expiry guest',
      () async {
        final h = _Harness();
        addTearDown(h.close);
        h.store.credential = _credential;
        h.store.autoResume = true;
        h.store.storedSession = AuthSession(
          accessToken: 'guest-token',
          expiresAt: DateTime.now().add(const Duration(minutes: 1)),
        );
        await h.controller.initialize();
        final release = Completer<void>();
        h.api.onReset = () => release.future;
        final resetting = h.controller.requestPasswordReset(
          'existing@example.test',
        );
        await h.controller.connect();
        expect(h.api.createdCredentials, isEmpty);
        expect(h.store.replacements, isEmpty);
        expect(h.controller.isAuthenticating, isTrue);
        release.complete();
        expect(await resetting, isTrue);
        await h.controller.connect();
        expect(h.store.replacements, ['guest-token']);
        expect(h.controller.token, h.store.storedSession?.accessToken);
      },
    );

    test(
      'a reset cannot interrupt an already submitted guest renewal',
      () async {
        final h = _Harness();
        addTearDown(h.close);
        h.store.credential = _credential;
        h.store.autoResume = true;
        h.store.storedSession = AuthSession(
          accessToken: 'guest-token',
          expiresAt: DateTime.now().add(const Duration(minutes: 1)),
        );
        await h.controller.initialize();
        final entered = Completer<void>();
        final release = Completer<void>();
        h.store.onReplace = () {
          entered.complete();
          return release.future;
        };
        final connecting = h.controller.connect();
        await entered.future;
        final reset = await h.controller.requestPasswordReset(
          'existing@example.test',
        );
        release.complete();
        await connecting;
        expect(reset, isFalse);
        expect(h.api.resetCalls, 0);
        expect(h.controller.token, h.store.storedSession?.accessToken);
        expect(h.controller.profile?.userId, 'guest-fixture');
        expect(h.store.clearCalls, 0);
      },
    );

    test('a renewal whose session cannot be stored is a storage incident, '
        'not an expiry', () async {
      final h = _Harness();
      addTearDown(h.close);
      h.store.credential = _credential;
      h.store.autoResume = true;
      h.store.storedSession = AuthSession(
        accessToken: 'guest-token',
        expiresAt: DateTime.now().add(const Duration(minutes: 1)),
      );
      h.api.subscription = _active;
      // The renewal ahead of the end finds no network.
      h.api.onCreate = (_) async => throw const ApiNetworkException();
      await h.controller.initialize();
      await pumpEventQueue();
      expect(h.store.replacements, isEmpty);
      h.api.onCreate = (_) async => GuestSessionResult(
        session: _session('renewed-token'),
        userId: 'guest-fixture',
      );
      h.store.onReplace = () async =>
          throw const NativeVpnException('secure_storage_write_failed');
      h.api.createdCredentials.clear();
      await h.controller.connect();
      await pumpEventQueue();
      // One session, whose write is asked again before it is given up.
      expect(h.api.createdCredentials, hasLength(1));
      expect(h.store.replacements, List.filled(4, 'renewed-token'));
      // The uncertain write is erased; recovery and its message are kept.
      expect(h.store.clearCalls, 1);
      expect(h.store.storedSession, isNull);
      expect(h.store.autoResume, isTrue);
      expect(h.controller.sessionTermination, isNull);
      expect(h.controller.guestMessageKey, 'guest.storageFull');
      expect(h.controller.notice, isNull);
      h.store.onReplace = null;
      h.api.onCreate = null;
      await h.controller.onAppResumed();
      expect(h.controller.isSignedIn, isTrue);
      expect(h.controller.guestMessageKey, isNull);
    });

    test(
      'cancelled expired-session replacement clears partial state but preserves recovery',
      () async {
        final h = _Harness();
        addTearDown(h.close);
        h.store.credential = _credential;
        h.store.autoResume = true;
        h.store.storedSession = AuthSession(
          accessToken: 'expired-token',
          expiresAt: DateTime.utc(2000),
        );
        final entered = Completer<void>();
        final release = Completer<void>();
        h.store.onReplace = () {
          entered.complete();
          return release.future;
        };
        final initializing = h.controller.initialize();
        await entered.future;
        h.controller.isAuthenticating = true;
        release.complete();
        await initializing;
        expect(h.store.clearCalls, 1);
        expect(h.store.storedSession, isNull);
        expect(h.controller.token, isNull);
        expect(h.controller.profile, isNull);
        expect(h.controller.hasPendingAccountRestoration, isFalse);
        expect(h.controller.sessionTermination, isNull);
        expect(h.store.credential, _credential);
        expect(h.store.autoResume, isTrue);
      },
    );

    for (final boundary in ['first native write', 'profile restoration']) {
      test(
        'reset is refused during $boundary and guest admission stays coherent',
        () async {
          final h = _Harness();
          addTearDown(h.close);
          await h.controller.initialize();
          h.store.credential = _credential;
          h.store.autoResume = true;
          final entered = Completer<void>();
          final release = Completer<void>();
          if (boundary == 'first native write') {
            h.store.onWrite = (_, __) async {
              if (!entered.isCompleted) {
                entered.complete();
                await release.future;
              }
            };
          } else {
            var reads = 0;
            h.api.onMe = (_) async {
              if (++reads == 2) {
                entered.complete();
                await release.future;
              }
              return _guest();
            };
          }
          final resuming = h.controller.onAppResumed();
          await entered.future;
          final busy = h.controller.isGuestActionBusy;
          final reset = await h.controller.requestPasswordReset(
            'existing@example.test',
          );
          release.complete();
          await resuming;
          expect(busy, isTrue);
          expect(reset, isFalse);
          expect(h.api.resetCalls, 0);
          expect(h.controller.token, 'guest-token');
          expect(h.controller.profile?.userId, 'guest-fixture');
          expect(h.store.storedSession?.accessToken, h.controller.token);
          expect(h.controller.hasPendingAccountRestoration, isFalse);
          expect(h.controller.isGuestActionBusy, isFalse);
          expect(h.controller.isAuthenticating, isFalse);
          expect(h.store.clearCalls, 0);
          expect(
            await h.controller.requestPasswordReset('existing@example.test'),
            isTrue,
          );
          expect(h.api.resetCalls, 1);
        },
      );

      test(
        'revoked authorization after $boundary reconciles its own committed candidate',
        () async {
          final h = _Harness();
          addTearDown(h.close);
          await h.controller.initialize();
          h.store.credential = _credential;
          h.store.autoResume = true;
          final entered = Completer<void>();
          final release = Completer<void>();
          if (boundary == 'first native write') {
            h.store.onWrite = (_, __) async {
              if (!entered.isCompleted) {
                entered.complete();
                await release.future;
              }
            };
          } else {
            var reads = 0;
            h.api.onMe = (_) async {
              if (++reads == 2) {
                entered.complete();
                await release.future;
              }
              return _guest();
            };
          }
          final resuming = h.controller.onAppResumed();
          await entered.future;
          // Revoke admission through the controller's public busy state. This
          // exercises rollback independently of the reset entry guard.
          h.controller.isAuthenticating = true;
          release.complete();
          await resuming;
          expect(h.controller.token, isNull);
          expect(h.controller.profile, isNull);
          expect(h.store.storedSession, isNull);
          expect(h.store.clearCalls, 1);
          expect(h.controller.sessionTermination, isNull);
          expect(h.controller.hasPendingAccountRestoration, isFalse);
          expect(h.controller.isGuestActionBusy, isFalse);
          expect(h.controller.isAuthenticating, isFalse);
          expect(h.store.credential, _credential);
          // Reconciliation purges the candidate but keeps automatic recovery
          // (A02-guest-01, H-RA-A06-01-02).
          expect(h.store.autoResume, isTrue);
          expect(
            await h.controller.signIn(
              email: 'existing@example.test',
              password: 'fixture',
            ),
            isTrue,
          );
          expect(h.controller.token, 'registered-token');
        },
      );
    }

    test(
      'reset already in flight excludes guest recovery until a new resume',
      () async {
        final h = _Harness();
        addTearDown(h.close);
        await h.controller.initialize();
        h.store.credential = _credential;
        h.store.autoResume = true;
        final release = Completer<void>();
        h.api.onReset = () => release.future;
        final resetting = h.controller.requestPasswordReset(
          'existing@example.test',
        );
        await h.controller.onAppResumed();
        expect(h.controller.isAuthenticating, isTrue);
        expect(h.api.createdCredentials, isEmpty);
        expect(h.store.sessionWrites, isEmpty);
        release.complete();
        expect(await resetting, isTrue);
        await h.controller.onAppResumed();
        expect(h.controller.profile?.userId, 'guest-fixture');
        expect(h.store.storedSession?.accessToken, h.controller.token);
      },
    );

    test(
      'logout during a submitted guest write drains before admitting a newer account',
      () async {
        final h = _Harness();
        addTearDown(h.close);
        await h.controller.initialize();
        h.store.credential = _credential;
        h.store.autoResume = true;
        final entered = Completer<void>();
        final release = Completer<void>();
        h.store.onWrite = (_, __) async {
          if (!entered.isCompleted) {
            entered.complete();
            await release.future;
          }
        };
        final resuming = h.controller.onAppResumed();
        await entered.future;
        final leaving = h.controller.signOut();
        expect(h.controller.sessionTermination?.inProgress, isTrue);
        expect(
          await h.controller.signIn(
            email: 'existing@example.test',
            password: 'fixture',
          ),
          isFalse,
        );
        release.complete();
        await leaving;
        await resuming;
        expect(h.store.storedSession, isNull);
        expect(h.store.clearCalls, 1);
        h.store.onWrite = null;
        expect(
          await h.controller.signIn(
            email: 'existing@example.test',
            password: 'fixture',
          ),
          isTrue,
        );
        expect(h.controller.token, 'registered-token');
        expect(h.store.storedSession?.accessToken, 'registered-token');
      },
    );
  });
}

// Passe finale du réaudit (30/10/2026), avec le vrai VpnAppController.
void _reauditFinalGuestTests() {
  test(
    'A01-auth-01 a deferral for the absence of a session never resumes a '
    'guest admitted since without signIn',
    () async {
      final h = _Harness();
      addTearDown(h.close);
      h.store.credential = _credential;
      h.store.autoResume = true;
      var creations = 0;
      h.api.onCreate = (_) async {
        if (++creations == 1) throw const ApiNetworkException();
        return GuestSessionResult(
          session: _session('guest-token'),
          userId: 'guest-fixture',
        );
      };
      var guestReads = 0;
      h.api.onMe = (token) async {
        if (token == 'guest-token' && ++guestReads == 2) {
          throw const ApiNetworkException();
        }
        return h.api.profiles[token] ?? _guest();
      };
      // The startup resume is deferred for the absence of a session.
      await h.controller.initialize();
      expect(h.controller.token, isNull);
      // An explicit purchase admits G without _setSession, so nothing resets
      // that deferral: only its identity binding keeps it away from G.
      await h.controller.beginGuestPurchase(_monthly);
      expect(h.controller.token, 'guest-token');
      expect(h.controller.hasPendingAccountRestoration, isTrue);
      await h.controller.onAppResumed();
      await pumpEventQueue();
      expect(h.api.createdCredentials, hasLength(2));
      expect(h.store.replacements, isEmpty);
      expect(h.controller.token, 'guest-token');
    },
  );

  test(
    'H-R13-01-01 G5 a signed-in guest checkout blocked by an ownerless Play '
    'receipt relays the billing message',
    () async {
      final h = await _signedInGuest();
      addTearDown(h.close);
      expect(h.controller.profile?.isGuest, isTrue);
      // The paywall state when the plan is tapped: no access, plans loaded.
      h.api.subscription = _inactive;
      await h.controller.billing.refreshSubscription();
      await h.controller.billing.loadPlans();
      h.gateway.owned = const <PlayPurchase>[
        PlayPurchase(
          productId: 'premium',
          purchaseToken: 'ownerless-fixture',
          state: 'purchased',
          obfuscatedAccountId: null,
          acknowledged: true,
        ),
      ];
      final launched = await h.controller.beginGuestPurchase(_monthly);
      expect(launched, isFalse);
      expect(
        h.controller.guestMessageKey,
        BillingController.playExistingReceiptMessageKey,
      );
      expect(h.api.verifiedTokens, isEmpty);
      expect(h.api.restoredTokens, isEmpty);
      expect(h.gateway.openedOwners, isEmpty);
      expect(h.controller.billing.canManagePlaySubscription, isTrue);
    },
  );

  _technicalGuestRestoreTests();
  _paidProfileTests();
  _refusedBillingAccessTests();
  _overloadedServerTests();

  for (final failedOptOut in [false, true]) {
    test(
      'a guest checkout whose answer was lost after a sign-out is resumed '
      '(failed opt-out before the sign-out=$failedOptOut)',
      () async {
        final h = _Harness();
        addTearDown(h.close);
        await h.controller.initialize();
        await h.controller.billing.loadPlans();
        h.store.credential = _credential;
        h.store.autoResume = true;
        // An e-mail session the server refuses. When its opt-out cannot be
        // written either, automatic guest recovery is blocked behind it.
        if (failedOptOut) {
          h.store.autoResumeWriteFailure = const NativeVpnException(
            'secure_storage_write_failed',
          );
        }
        h.api.onMe = (token) async => token == 'registered-token'
            ? throw const ApiException(
                statusCode: 401,
                errorCode: 'unauthorized',
              )
            : _guest();
        expect(
          await h.controller.signIn(
            email: 'existing@example.test',
            password: 'fixture-password',
          ),
          isFalse,
        );
        expect(h.controller.hasPendingAccountRestoration, failedOptOut);
        expect(h.store.autoResume, failedOptOut);
        expect(h.api.createdCredentials, isEmpty);
        // The sign-out revokes recovery itself, with the session purge.
        h.store.autoResumeWriteFailure = null;
        await h.controller.signOut();
        expect(h.controller.sessionTermination, isNull);
        expect(h.store.autoResume, isFalse);
        // A guest checkout whose creation answer is lost keeps its durable
        // credential and recovery marker: the next resume admits that guest.
        h.api.onMe = null;
        h.api.onCreate = (_) async => throw const ApiNetworkException();
        expect(await h.controller.beginGuestPurchase(_monthly), isFalse);
        expect(h.store.autoResume, isTrue);
        expect(h.controller.isSignedIn, isFalse);
        h.api.onCreate = null;
        await h.controller.onAppResumed();
        expect(h.api.createdCredentials, <String>[_credential, _credential]);
        expect(h.controller.profile?.isGuest, isTrue);
        expect(h.controller.token, 'guest-token');
      },
    );
  }
}

/// The receipt of a subscription another guest paid on this Play account.
const _otherGuestPurchase = PlayPurchase(
  productId: 'premium',
  purchaseToken: 'other-guest-purchase',
  state: 'purchased',
  obfuscatedAccountId: 'other-owner',
  acknowledged: true,
);

/// An abandoned checkout left its technical guest signed in: never activated,
/// the app shows the welcome page. The Play account of the phone holds the
/// subscription another guest paid.
Future<_Harness> _technicalGuest({bool activated = false}) async {
  final h = activated ? await _signedInGuest() : _Harness();
  addTearDown(h.close);
  if (activated) {
    h.api.subscription = _inactive;
    await h.controller.billing.refreshSubscription();
    await h.controller.billing.loadPlans();
  } else {
    await h.controller.initialize();
    await h.controller.billing.loadPlans();
    expect(await h.controller.beginGuestPurchase(_monthly), isTrue);
    // Play closed its window: the next action finds the app idle.
    h.gateway.emit(
      const PlayBillingEvent(
        type: 'cancelled',
        obfuscatedAccountId: 'owner-fixture',
      ),
    );
    await pumpEventQueue();
  }
  expect(h.controller.isSignedIn, isTrue);
  expect(h.controller.canShowHome, activated);
  h.gateway.owned = <PlayPurchase>[_otherGuestPurchase];
  h.gateway.openedOwners.clear();
  h.events.clear();
  h.api.profiles['other-token'] = _guest(userId: 'other-guest');
  h.api.onRestore = (_, _) async {
    h.api.subscription = _active;
    return GuestRestoreResult(
      session: _session('other-token'),
      userId: 'other-guest',
      purchaseStatus: 'verified',
      subscription: _active,
    );
  };
  return h;
}

void _technicalGuestRestoreTests() {
  group('a guest never activated (abandoned checkout)', () {
    for (final (String action, Future<bool> Function(_Harness) run)
        in <(String, Future<bool> Function(_Harness))>[
          (
            '« Already purchased? »',
            (h) => h.controller.restoreGuestPurchases(),
          ),
          ('Continue', (h) => h.controller.beginGuestPurchase(_monthly)),
        ]) {
      test('$action has the server verify the receipt of another guest and '
          'recovers it', () async {
        final h = await _technicalGuest();
        expect(await run(h), isTrue);
        expect(h.api.restoredTokens, <String>['other-guest-purchase']);
        expect(h.controller.profile?.userId, 'other-guest');
        expect(h.controller.token, 'other-token');
        expect(h.controller.canShowHome, isTrue);
        expect(h.controller.billing.subscription?.hasAccess, isTrue);
        expect(h.controller.guestMessageKey, 'billing.restored');
        expect(h.controller.isGuestActionBusy, isFalse);
        expect(h.controller.sessionTermination, isNull);
        // The technical session leaves only after the server's answer, as an
        // abandoned admission: neither an expiry nor a logout.
        expect(
          h.events.indexOf('api.restore'),
          lessThan(h.events.indexOf('store.clearSession')),
        );
        expect(h.store.clearCalls, 1);
        expect(h.controller.notice, isNull);
        expect(h.store.storedSession?.accessToken, 'other-token');
        expect(h.store.credential, h.api.restoredCredentials.single);
        expect(h.store.pendingCredential, isNull);
        expect(h.store.autoResume, isTrue);
        // Nothing resumes the session it left, which is closed at the server.
        expect(h.api.logoutTokens, ['guest-token']);
        expect(h.gateway.openedOwners, isEmpty);
        expect(h.api.verifiedTokens, isEmpty);
      });
    }

    test('proposes a fresh credential once the server says that its own '
        'belongs to another owner', () async {
      final h = await _technicalGuest();
      final technical = h.store.credential;
      final recovered = h.api.onRestore!;
      h.api.onRestore = (token, credential) async => credential == technical
          ? throw const ApiException(
              statusCode: 409,
              errorCode: 'guest_credential_conflict',
            )
          : await recovered(token, credential);
      expect(await h.controller.restoreGuestPurchases(), isTrue);
      expect(h.api.restoredCredentials, hasLength(2));
      expect(h.store.credential, h.api.restoredCredentials.last);
      expect(h.store.credential, isNot(technical));
      expect(h.controller.profile?.userId, 'other-guest');
    });

    for (final (String answer, Object error, String key)
        in <(String, Object, String)>[
          (
            'an account to sign in to',
            const ApiException(
              statusCode: 409,
              errorCode: 'account_login_required',
            ),
            'guest.loginRequired',
          ),
          (
            'a refused receipt',
            const ApiException(
              statusCode: 422,
              errorCode: 'google_play_purchase_invalid',
            ),
            'guest.restoreError',
          ),
          (
            'no answer',
            const ApiNetworkException(),
            'guest.restoreError',
          ),
        ]) {
      test('stays signed in when the server gives $answer', () async {
        final h = await _technicalGuest();
        final session = h.store.storedSession;
        final credential = h.store.credential;
        h.api.onRestore = (_, _) async => throw error;
        expect(await h.controller.restoreGuestPurchases(), isFalse);
        expect(h.controller.guestMessageKey, key);
        expect(h.controller.profile?.userId, 'guest-fixture');
        expect(h.store.storedSession, same(session));
        expect(h.store.credential, credential);
        expect(h.store.clearCalls, 0);
        expect(h.controller.isGuestActionBusy, isFalse);
      });
    }

    test('is not left while it holds an access, or while a tunnel runs',
        () async {
      for (final running in <bool>[false, true]) {
        final h = await _technicalGuest();
        if (running) {
          h.tunnel.emit(
            const VpnRuntimeState(
              phase: VpnRuntimePhase.connected,
              protocol: VpnProtocol.wireGuard,
            ),
          );
        } else {
          // Paid and verified: only its VPN permission is still awaited.
          h.api.subscription = _active;
          h.api.profiles['guest-token'] = const UserProfile(
            userId: 'guest-fixture',
            identityKind: 'guest',
            profileRedacted: true,
            canManageAccount: false,
            canClaimAccount: true,
            canUseVpn: false,
          );
          await h.controller.refreshGuestAccount();
        }
        await pumpEventQueue();
        expect(h.controller.canShowHome, isFalse);
        expect(await h.controller.restoreGuestPurchases(), isFalse);
        expect(h.api.restoredTokens, isEmpty);
        expect(h.controller.profile?.userId, 'guest-fixture');
        expect(h.store.clearCalls, 0);
        expect(h.tunnel.disconnectCalls, 0);
      }
    });

    for (final (String change, Future<void> Function(_Harness) arrange)
        in <(String, Future<void> Function(_Harness))>[
          (
            'its own purchase is verified',
            (h) async {
              h.api.subscription = _active;
              h.gateway.emit(
                const PlayBillingEvent(
                  type: 'purchases',
                  purchases: <PlayPurchase>[_purchase],
                ),
              );
            },
          ),
          (
            'its own purchase is pending',
            (h) async {
              h.api.verificationStatus = 'pending';
              h.gateway.emit(
                const PlayBillingEvent(
                  type: 'purchases',
                  purchases: <PlayPurchase>[_purchase],
                ),
              );
            },
          ),
          (
            'a tunnel starts',
            (h) async => h.tunnel.emit(
              const VpnRuntimeState(
                phase: VpnRuntimePhase.connected,
                protocol: VpnProtocol.wireGuard,
              ),
            ),
          ),
        ]) {
      test('is not left once $change while the server answers', () async {
        final h = await _technicalGuest();
        final session = h.store.storedSession;
        final credential = h.store.credential;
        h.api.onRestore = (_, _) async {
          await arrange(h);
          await pumpEventQueue();
          return GuestRestoreResult(
            session: _session('other-token'),
            userId: 'other-guest',
            purchaseStatus: 'verified',
            subscription: _active,
          );
        };
        await h.controller.restoreGuestPurchases();
        await pumpEventQueue();
        expect(h.api.restoredTokens, <String>['other-guest-purchase']);
        expect(h.controller.profile?.userId, 'guest-fixture');
        expect(h.controller.sessionTermination, isNull);
        expect(h.store.storedSession, same(session));
        expect(h.store.credential, credential);
        expect(h.store.clearCalls, 0);
        expect(h.tunnel.disconnectCalls, 0);
        expect(h.controller.isGuestActionBusy, isFalse);
        expect(h.controller.guestMessageKey, h.controller.billing.messageKey);
        expect(h.controller.guestMessageKey, isNot('billing.verifying'));
      });
    }

    test('is not left while its own purchase is being verified, which then '
        'activates it', () async {
      final h = await _technicalGuest();
      final credential = h.store.credential;
      final verified = Completer<void>();
      h.api.onVerify = () => verified.future;
      h.api.onRestore = (_, _) async {
        h.gateway.emit(
          const PlayBillingEvent(
            type: 'purchases',
            purchases: <PlayPurchase>[_purchase],
          ),
        );
        await pumpEventQueue();
        return GuestRestoreResult(
          session: _session('other-token'),
          userId: 'other-guest',
          purchaseStatus: 'verified',
          subscription: _active,
        );
      };
      expect(await h.controller.restoreGuestPurchases(), isFalse);
      expect(h.api.verifiedTokens, <String>['purchase-fixture']);
      expect(h.controller.guestMessageKey, 'billing.verifying');
      h.api.subscription = _active;
      verified.complete();
      await pumpEventQueue();
      expect(h.controller.canShowHome, isTrue);
      expect(h.controller.profile?.userId, 'guest-fixture');
      expect(h.controller.guestMessageKey, isNull);
      expect(h.store.credential, credential);
      expect(h.store.clearCalls, 0);
    });

    test('keeps its own receipt when there is one', () async {
      final h = await _technicalGuest();
      h.gateway.owned = <PlayPurchase>[_purchase];
      h.api.subscription = _active;
      expect(await h.controller.restoreGuestPurchases(), isTrue);
      expect(h.api.verifiedTokens, <String>['purchase-fixture']);
      expect(h.api.restoredTokens, isEmpty);
      expect(h.controller.profile?.userId, 'guest-fixture');
      expect(h.store.clearCalls, 0);
    });

    test('is resumed as the guest that paid when only its adoption fails',
        () async {
      final h = await _technicalGuest();
      h.api.onMe = (token) async => token == 'other-token'
          ? throw const ApiNetworkException()
          : _guest();
      expect(await h.controller.restoreGuestPurchases(), isFalse);
      expect(h.controller.isSignedIn, isFalse);
      expect(h.controller.guestMessageKey, 'guest.restoreError');
      expect(h.controller.isGuestActionBusy, isFalse);
      expect(h.store.credential, h.api.restoredCredentials.single);
      h.api.onMe = null;
      h.api.onCreate = (_) async => GuestSessionResult(
        session: _session('other-token'),
        userId: 'other-guest',
      );
      await h.controller.onAppResumed();
      expect(h.api.createdCredentials.last, h.store.credential);
      expect(h.controller.profile?.userId, 'other-guest');
    });

    test('a sign-out while its session gives way is not undone', () async {
      final h = await _technicalGuest();
      final entered = Completer<void>();
      final release = Completer<void>();
      h.store.onClear = () async {
        if (!entered.isCompleted) entered.complete();
        await release.future;
      };
      final restoring = h.controller.restoreGuestPurchases();
      await entered.future;
      expect(h.controller.sessionTermination?.inProgress, isTrue);
      final leaving = h.controller.signOut();
      release.complete();
      await leaving;
      expect(await restoring, isFalse);
      expect(h.controller.isSignedIn, isFalse);
      expect(h.store.storedSession, isNull);
      expect(h.controller.guestMessageKey, isNull);
      expect(h.controller.isGuestActionBusy, isFalse);
    });

    test('a session that could not be ended leaves the recovery to a retry',
        () async {
      final h = await _technicalGuest();
      h.store.clearFails = true;
      expect(await h.controller.restoreGuestPurchases(), isFalse);
      expect(h.controller.sessionTermination, isNotNull);
      expect(h.controller.isSignedIn, isFalse);
      expect(h.store.pendingCredential, h.api.restoredCredentials.single);
      expect(h.controller.guestMessageKey, 'guest.restoreError');
      h.store.clearFails = false;
      await h.controller.retrySessionTermination();
      expect(h.controller.sessionTermination, isNull);
      expect(await h.controller.restoreGuestPurchases(), isTrue);
      expect(h.api.restoredCredentials.toSet(), hasLength(1));
      expect(h.controller.profile?.userId, 'other-guest');
    });
  });

  test('an activated guest is never replaced by the receipt of another one',
      () async {
    final h = await _technicalGuest(activated: true);
    expect(await h.controller.restoreGuestPurchases(), isFalse);
    expect(await h.controller.beginGuestPurchase(_monthly), isFalse);
    expect(h.api.restoredTokens, isEmpty);
    expect(h.controller.profile?.userId, 'guest-fixture');
    expect(
      h.controller.guestMessageKey,
      BillingController.playExistingReceiptMessageKey,
    );
    expect(h.store.clearCalls, 0);
    expect(h.tunnel.disconnectCalls, 0);
  });
}

UserProfile _personal({
  required bool canUseVpn,
  bool emailVerified = true,
}) => UserProfile(
  userId: 'registered-fixture',
  email: 'existing@example.test',
  emailVerified: emailVerified,
  canUseVpn: canUseVpn,
);

void _paidProfileTests() {
  group('a personal account whose purchase was verified', () {
    /// The server opened the access, but the profile read that follows fails
    /// or still denies the VPN.
    Future<_Harness> paid({required bool readFails}) async {
      final h = _Harness();
      addTearDown(h.close);
      h.api.profiles['registered-token'] = _personal(canUseVpn: false);
      await h.controller.initialize();
      expect(
        await h.controller.signIn(
          email: 'existing@example.test',
          password: 'fixture-password',
        ),
        isTrue,
      );
      await h.controller.billing.refreshSubscription();
      await pumpEventQueue();
      expect(h.controller.profile?.canUseVpn, isFalse);
      if (readFails) {
        h.api.onMe = (_) async => throw const ApiNetworkException();
      }
      h.api.subscription = _active;
      await h.controller.billing.refreshSubscription();
      await pumpEventQueue();
      expect(h.controller.billing.subscription?.hasAccess, isTrue);
      expect(h.controller.profile?.canUseVpn, isFalse);
      h.api.onMe = null;
      h.api.profiles['registered-token'] = _personal(canUseVpn: true);
      h.api.meTokens.clear();
      return h;
    }

    for (final readFails in <bool>[true, false]) {
      final state = readFails ? 'unread' : 'late';
      test('reads its $state profile again in the foreground', () async {
        final h = await paid(readFails: readFails);
        h.controller.onAppPaused();
        await h.controller.onAppResumed();
        await pumpEventQueue();
        expect(h.controller.profile?.canUseVpn, isTrue);
        expect(h.api.meTokens, <String>['registered-token']);
      });

      test('reads its $state profile again with « Refresh access » or a '
          'visit of the account tab', () async {
        for (final visit in <bool>[false, true]) {
          final h = await paid(readFails: readFails);
          await (visit
              ? h.controller.billing.refreshSubscriptionIfStale()
              : h.controller.billing.refreshSubscription());
          await pumpEventQueue();
          expect(h.controller.profile?.canUseVpn, isTrue);
          expect(h.api.meTokens, <String>['registered-token']);
        }
      });

      test('is not asked to subscribe again by a connection ($state profile)',
          () async {
        final h = await paid(readFails: readFails);
        await h.controller.connect();
        expect(
          h.controller.notice?.messageKey,
          isNot('guest.premiumRequired'),
        );
        await pumpEventQueue();
        expect(h.controller.profile?.canUseVpn, isTrue);
        expect(h.controller.notice, isNull);
        await h.controller.connect();
        expect(h.tunnel.connectedDeviceIds, hasLength(1));
      });
    }

    test('a connection says that the access still cannot be checked', () async {
      final h = await paid(readFails: true);
      h.api.onMe = (_) async => throw const ApiNetworkException();
      await h.controller.connect();
      expect(h.controller.notice?.messageKey, 'billing.checkingAccess');
      expect(h.controller.notice?.kind, AppNoticeKind.information);
      await pumpEventQueue();
      expect(h.controller.notice?.messageKey, 'guest.serviceUnavailable');
      expect(h.controller.notice?.kind, AppNoticeKind.error);
      expect(h.tunnel.connectedDeviceIds, isEmpty);
    });

    test('a connection asks to confirm the address the VPN waits for', () async {
      final h = await paid(readFails: false);
      h.api.profiles['registered-token'] = _personal(
        canUseVpn: false,
        emailVerified: false,
      );
      await h.controller.connect();
      expect(h.controller.notice?.messageKey, 'billing.checkingAccess');
      await pumpEventQueue();
      expect(
        h.controller.notice?.arguments['code'],
        'email_verification_required',
      );
      expect(h.controller.mayNeedEmailVerification, isTrue);
      expect(h.tunnel.connectedDeviceIds, isEmpty);
    });

    test('what a connection said of its late profile ends once it is read',
        () async {
      for (final unconfirmed in <bool>[false, true]) {
        final h = await paid(readFails: false);
        if (unconfirmed) {
          h.api.profiles['registered-token'] = _personal(
            canUseVpn: false,
            emailVerified: false,
          );
        } else {
          h.api.onMe = (_) async => throw const ApiNetworkException();
        }
        await h.controller.connect();
        await pumpEventQueue();
        expect(h.controller.notice?.kind, AppNoticeKind.error);
        expect(h.controller.connectionFailure, same(h.controller.notice));
        h.api.onMe = null;
        h.api.profiles['registered-token'] = _personal(canUseVpn: true);
        h.controller.onAppPaused();
        await h.controller.onAppResumed();
        await pumpEventQueue();
        expect(h.controller.profile?.canUseVpn, isTrue);
        expect(h.controller.notice, isNull, reason: 'address: $unconfirmed');
      }
    });

    test('reads its profile once per action while it stays denied', () async {
      final h = await paid(readFails: false);
      h.api.profiles['registered-token'] = _personal(canUseVpn: false);
      await h.controller.billing.refreshSubscription();
      await pumpEventQueue();
      expect(h.api.meTokens, hasLength(1));
      await h.controller.billing.refreshSubscription();
      await pumpEventQueue();
      expect(h.api.meTokens, hasLength(2));
    });

    test('reads nothing more once its profile allows the VPN', () async {
      final h = await paid(readFails: false);
      await h.controller.onAppResumed();
      await pumpEventQueue();
      h.api.meTokens.clear();
      await h.controller.billing.refreshSubscription();
      await h.controller.onAppResumed();
      await pumpEventQueue();
      expect(h.api.meTokens, isEmpty);
    });
  });

  test('a personal account without a subscription is still asked for one',
      () async {
    final h = _Harness();
    addTearDown(h.close);
    h.api.profiles['registered-token'] = _personal(canUseVpn: false);
    await h.controller.initialize();
    await h.controller.signIn(
      email: 'existing@example.test',
      password: 'fixture-password',
    );
    await h.controller.billing.refreshSubscription();
    await pumpEventQueue();
    await h.controller.connect();
    await pumpEventQueue();
    expect(h.controller.notice?.messageKey, 'guest.premiumRequired');
  });

  group('a connection refused for want of a subscription', () {
    Future<_Harness> refused({
      required String token,
      required UserProfile account,
    }) async {
      final h = token == 'guest-token' ? await _signedInGuest() : _Harness();
      addTearDown(h.close);
      h.api.subscription = _inactive;
      h.api.profiles[token] = account;
      if (token == 'guest-token') {
        h.tunnel.emit(const VpnRuntimeState(phase: VpnRuntimePhase.idle));
      } else {
        await h.controller.initialize();
        await h.controller.signIn(
          email: 'existing@example.test',
          password: 'fixture-password',
        );
      }
      await h.controller.billing.refreshSubscription();
      await h.controller.refreshGuestAccount();
      await pumpEventQueue();
      expect(h.controller.profile?.canUseVpn, isFalse);
      await h.controller.connect();
      await pumpEventQueue();
      expect(
        h.controller.connectionFailure?.messageKey,
        'guest.premiumRequired',
      );
      return h;
    }

    for (final readFails in <bool>[false, true]) {
      test('no longer asks for the one bought since (profile '
          '${readFails ? 'still unread' : 'read'})', () async {
        final h = await refused(
          token: 'registered-token',
          account: _personal(canUseVpn: false),
        );
        h.api.subscription = _active;
        if (readFails) {
          h.api.onMe = (_) async => throw const ApiNetworkException();
        } else {
          h.api.profiles['registered-token'] = _personal(canUseVpn: true);
        }
        var told = 0;
        h.controller.addListener(() {
          if (h.controller.notice == null) told++;
        });
        await h.controller.billing.refreshSubscription();
        await pumpEventQueue();
        expect(h.controller.billing.subscription?.hasAccess, isTrue);
        expect(h.controller.profile?.canUseVpn, !readFails);
        expect(h.controller.notice, isNull);
        expect(told, isPositive);
      });
    }

    test('no longer asks for the one the account it became already has',
        () async {
      final h = await refused(
        token: 'guest-token',
        account: const UserProfile(
          userId: 'guest-fixture',
          identityKind: 'guest',
          profileRedacted: true,
          canManageAccount: false,
          canClaimAccount: true,
          canUseVpn: false,
        ),
      );
      h.api.onClaim = (_, _, _) async {
        h.api.profiles['guest-token'] = _claimed();
        return const GuestClaimResult(
          emailVerified: false,
          verificationEmailSent: true,
        );
      };
      expect(
        await h.controller.claimGuestAccount(
          email: 'new@example.test',
          password: 'fixture-password',
        ),
        isTrue,
      );
      expect(h.controller.profile?.canUseVpn, isTrue);
      expect(h.controller.notice, isNull);
    });

    test('still asks for it while a new read of the account lacks it',
        () async {
      final h = await refused(
        token: 'registered-token',
        account: _personal(canUseVpn: false),
      );
      final reason = h.controller.connectionFailure;
      await h.controller.billing.refreshSubscription();
      await h.controller.refreshGuestAccount();
      await pumpEventQueue();
      expect(h.controller.connectionFailure, same(reason));
    });
  });
}

/// The access of a signed-in guest is refused to [requests], and to its
/// profile, until it is renewed. The reads of the opening end first: a profile
/// refused meanwhile would renew the access in the place of billing.
Future<void> _refuseGuestAccess(
  _Harness h,
  Set<_BillingRequest> requests,
) async {
  await pumpEventQueue();
  _renewRefusedGuestToken(h);
  h.api.onBilling = (request, token) {
    if (token == 'guest-token' && requests.contains(request)) {
      throw const ApiException(statusCode: 401, errorCode: 'unauthorized');
    }
  };
}

void _refusedBillingAccessTests() {
  group('a guest whose access is refused to a billing request', () {
    final actions = <String, Future<void> Function(_Harness)>{
      'Refresh': (h) => h.controller.billing.refreshSubscription(),
      'Restore': (h) => h.controller.billing.restorePurchases(),
      'the plans': (h) => h.controller.billing.loadPlans(),
      'a return to the app': (h) => h.controller.billing.onAppResumed(),
      'a guest restoration': (h) => h.controller.restoreGuestPurchases(),
    };
    for (final MapEntry(key: action, value: run) in actions.entries) {
      for (final request in _BillingRequest.values) {
        // The plans never submit a receipt.
        if (request == _BillingRequest.verification &&
            (action == 'Refresh' || action == 'the plans')) {
          continue;
        }
        test('has it renewed and is answered ($action, ${request.name})',
            () async {
          final h = await _signedInGuest();
          addTearDown(h.close);
          h.gateway.owned = const <PlayPurchase>[_purchase];
          await _refuseGuestAccess(h, {request});
          final notice = h.controller.notice;
          await run(h);
          await pumpEventQueue();
          expect(h.api.createdCredentials, <String>[_credential]);
          expect(h.controller.token, 'renewed-token');
          expect(h.controller.profile?.userId, 'guest-fixture');
          expect(h.controller.billing.subscription?.hasAccess, isTrue);
          expect(h.controller.billing.isBusy, isFalse);
          expect(
            h.controller.billing.messageKey,
            anyOf(isNull, 'billing.restored'),
          );
          expect(h.controller.guestMessageKey, isNull);
          // Nothing is left of the profile read refused at the same time.
          expect(h.controller.notice, anyOf(isNull, same(notice)));
          expect(h.controller.isGuestActionBusy, isFalse);
          expect(h.store.clearCalls, 0);
          expect(h.tunnel.disconnectCalls, 0);
        });
      }
    }

    test('is told what the restoration it asked for has found', () async {
      for (final (List<PlayPurchase> owned, String outcome) in [
        (const <PlayPurchase>[], 'billing.restoreEmpty'),
        (const <PlayPurchase>[_purchase], 'billing.restored'),
      ]) {
        final h = await _signedInGuest();
        h.gateway.owned = owned;
        await _refuseGuestAccess(h, {_BillingRequest.subscription});
        await h.controller.billing.restorePurchases();
        await pumpEventQueue();
        expect(h.controller.token, 'renewed-token');
        expect(h.controller.billing.messageKey, outcome);
        await h.close();
      }
    });

    test('is asked to try the purchase again, which then opens Play', () async {
      final h = await _signedInGuest();
      addTearDown(h.close);
      h.api.subscription = _inactive;
      await h.controller.billing.loadPlans();
      await _refuseGuestAccess(h, {_BillingRequest.subscription});
      expect(await h.controller.beginGuestPurchase(_monthly), isFalse);
      expect(h.gateway.openedOwners, isEmpty);
      expect(h.controller.token, 'renewed-token');
      expect(h.controller.guestMessageKey, 'guest.serviceUnavailable');
      expect(h.controller.isGuestActionBusy, isFalse);

      await h.controller.billing.loadPlans();
      expect(await h.controller.beginGuestPurchase(_monthly), isTrue);
      expect(h.gateway.openedOwners, <String>['owner-fixture']);
      expect(h.controller.guestMessageKey, isNull);
    });

    // Without a tunnel, the network is asked what it shows: it is never blamed
    // for an answer of the server.
    Future<_Harness> guestOn(NetworkReachability? network) => _signedInGuest(
      tunnel: network == null ? null : _ReachabilityTunnel(network),
      tunnelState: const VpnRuntimeState(phase: VpnRuntimePhase.idle),
    );
    const networks = <NetworkReachability?>[
      null,
      NetworkReachability.online,
      NetworkReachability.unvalidated,
    ];

    for (final requests in <Set<_BillingRequest>>[
      _BillingRequest.values.toSet(),
      for (final request in _BillingRequest.values) {request},
    ]) {
      final names = requests.map((request) => request.name).join(', ');
      test('renews it once when the new one is refused too ($names)', () async {
        for (final network in networks) {
          final h = await guestOn(network);
          addTearDown(h.close);
          h.gateway.owned = const <PlayPurchase>[_purchase];
          await _refuseGuestAccess(h, requests);
          final refusedAtFirst = h.api.onBilling!;
          final renew = h.api.onCreate!;
          h.api.onCreate = (credential) async =>
              h.api.createdCredentials.length > 5
              ? throw StateError('renewed without end')
              : renew(credential);
          h.api.onBilling = (request, token) {
            if (requests.contains(request)) {
              throw const ApiException(
                statusCode: 401,
                errorCode: 'unauthorized',
              );
            }
          };
          for (var attempt = 0; attempt < 2; attempt++) {
            await h.controller.billing.restorePurchases();
            await pumpEventQueue();
            expect(h.api.createdCredentials, hasLength(1));
            expect(h.controller.isSignedIn, isTrue);
            expect(h.controller.token, 'renewed-token');
            expect(
              h.controller.billing.messageKey,
              requests.length == 1 &&
                      requests.contains(_BillingRequest.verification)
                  ? 'billing.verificationError'
                  : 'billing.readError',
              reason: '$network',
            );
          }

          // Accepted again, then refused much later: that is another expiry.
          h.api.onBilling = refusedAtFirst;
          await h.controller.billing.restorePurchases();
          expect(h.controller.billing.messageKey, 'billing.restored');
          h.api.onBilling = (request, token) {
            if (token == 'renewed-token') refusedAtFirst(request, 'guest-token');
          };
          h.api.onCreate = (_) async => GuestSessionResult(
            session: _session('next-token'),
            userId: 'guest-fixture',
          );
          await h.controller.billing.restorePurchases();
          await pumpEventQueue();
          expect(h.api.createdCredentials, hasLength(2));
          expect(h.controller.token, 'next-token');
          expect(h.controller.billing.messageKey, 'billing.restored');
          await h.close();
        }
      });
    }

    test('keeps its session while it cannot be renewed, and is told what '
        'prevents it', () async {
      for (final network in networks) {
        for (final failure in const <ApiFailure>[
          ApiNetworkException(stage: 'dns'),
          ApiException(statusCode: 429, errorCode: 'rate_limited'),
          ApiException(statusCode: 503, errorCode: 'server_error'),
        ]) {
          final h = await guestOn(network);
          addTearDown(h.close);
          await _refuseGuestAccess(h, {_BillingRequest.subscription});
          h.api.onCreate = (_) async => throw failure;
          final (String own, String relayed) = switch ((failure, network)) {
            (ApiNetworkException(), NetworkReachability.online) => (
              'network.apiUnreachable',
              'guest.apiUnreachable',
            ),
            (ApiNetworkException(), NetworkReachability.unvalidated) => (
              'network.unvalidated',
              'guest.apiUnreachable',
            ),
            _ => ('billing.readError', 'guest.serviceUnavailable'),
          };
          // The second one meets the delay before the next renewal.
          for (var attempt = 0; attempt < 2; attempt++) {
            await h.controller.billing.refreshSubscription();
            await pumpEventQueue();
            final reason = '$network, $failure';
            expect(h.controller.token, 'guest-token', reason: reason);
            expect(h.controller.billing.messageKey, own, reason: reason);
            expect(h.controller.guestMessageKey, relayed, reason: reason);
          }
          expect(h.store.clearCalls, 0);
          expect(h.tunnel.disconnectCalls, 0);
          await h.close();
        }
      }
    });

    test('is not told of a network failure that is over', () async {
      final h = await guestOn(NetworkReachability.online);
      addTearDown(h.close);
      await _refuseGuestAccess(h, {_BillingRequest.subscription});
      h.api.onCreate = (_) async => throw const ApiNetworkException();
      await h.controller.billing.refreshSubscription();
      expect(h.controller.billing.messageKey, 'network.apiUnreachable');

      // The server answers another action, and holds the next renewal.
      h.api.onMe = (_) async => _guest();
      h.api.onClaim = (_, _, _) async =>
          throw const ApiException(statusCode: 503, errorCode: 'server_error');
      await h.controller.claimGuestAccount(
        email: 'new@example.test',
        password: 'fixture-password',
      );
      final renewals = h.api.createdCredentials.length;
      await h.controller.billing.refreshSubscription();
      expect(h.api.createdCredentials, hasLength(renewals));
      expect(h.controller.billing.messageKey, 'billing.readError');
    });

    test('is signed out, as by any other request, once its credential is '
        'refused too', () async {
      final h = await _signedInGuest();
      addTearDown(h.close);
      await _refuseGuestAccess(h, {_BillingRequest.subscription});
      h.api.onCreate = (_) async =>
          throw const ApiException(statusCode: 401, errorCode: 'unauthorized');
      await h.controller.billing.refreshSubscription();
      await pumpEventQueue();
      expect(h.controller.isSignedIn, isFalse);
      expect(h.controller.notice?.arguments['code'], 'unauthorized');
      expect(h.store.clearCalls, 1);
    });
  });

  test('an account without a confirmed address is told so instead of a '
      'refused purchase', () async {
    final h = _Harness();
    addTearDown(h.close);
    h.api.profiles['registered-token'] = _personal(
      canUseVpn: false,
      emailVerified: false,
    );
    h.api.allowPurchase = false;
    await h.controller.initialize();
    await h.controller.signIn(
      email: 'existing@example.test',
      password: 'fixture-password',
    );
    await h.controller.billing.loadPlans();
    expect(
      h.controller.billing.purchaseBlockedMessageKey,
      'verification.message',
    );

    // Confirmed elsewhere: only another reason can still refuse the purchase.
    h.api.profiles['registered-token'] = _personal(canUseVpn: false);
    await h.controller.refreshGuestAccount();
    expect(
      h.controller.billing.purchaseBlockedMessageKey,
      'billing.purchaseRefused',
    );
    h.api.allowPurchase = null;
    await h.controller.billing.loadPlans();
    expect(h.controller.billing.purchaseAllowed, isTrue);
    expect(h.controller.billing.purchaseBlockedMessageKey, isNull);
  });
}

void _overloadedServerTests() {
  const failures = <ApiException>[
    ApiException(statusCode: 429, errorCode: 'rate_limited'),
    ApiException(statusCode: 500, errorCode: 'server_error'),
    ApiException(statusCode: 502, errorCode: 'api_error'),
    ApiException(statusCode: 503, errorCode: 'google_play_unavailable'),
    ApiException(statusCode: 504, errorCode: 'api_error'),
  ];
  for (final failure in failures) {
    final status = failure.statusCode;
    // The server limits a new guest or a new account for up to an hour, and
    // gives no delay: only a restoration can be tried again a minute later.
    final expected = status == 429
        ? 'notice.tooManyAttempts'
        : 'guest.serviceUnavailable';
    test('a guest restoration met by an overloaded server ($status) does not '
        'blame the Google Play account', () async {
      final h = _Harness();
      addTearDown(h.close);
      h.gateway.owned = const <PlayPurchase>[_purchase];
      h.api.onRestore = (_, _) async => throw failure;
      await h.controller.initialize();
      expect(await h.controller.restoreGuestPurchases(), isFalse);
      expect(h.controller.guestMessageKey, 'guest.serviceUnavailable');
    });

    test('a guest purchase met by an overloaded server ($status) says so',
        () async {
      final h = _Harness();
      addTearDown(h.close);
      h.api.onCreate = (_) async => throw failure;
      await h.controller.initialize();
      await h.controller.billing.loadPlans();
      expect(await h.controller.beginGuestPurchase(_monthly), isFalse);
      expect(h.controller.guestMessageKey, expected);
    });

    // The other requests of a purchase are not limited for that long: the
    // receipt it looks up first is the request of a restoration.
    for (final (String request, Future<_Harness> Function() open)
        in <(String, Future<_Harness> Function())>[
          (
            'the receipt of a phone without a session',
            () async {
              final h = _Harness();
              addTearDown(h.close);
              h.gateway.owned = const <PlayPurchase>[_purchase];
              await h.controller.initialize();
              await h.controller.billing.loadPlans();
              return h;
            },
          ),
          ('the receipt another guest paid', _technicalGuest),
          (
            'the profile of the new guest',
            () async {
              final h = _Harness();
              addTearDown(h.close);
              await h.controller.initialize();
              await h.controller.billing.loadPlans();
              h.api.onMe = (_) async => throw failure;
              return h;
            },
          ),
        ]) {
      test('a guest purchase met by an overloaded server ($status) for '
          '$request announces no long wait', () async {
        final h = await open();
        h.api.onRestore = (_, _) async => throw failure;
        h.events.clear();
        expect(await h.controller.beginGuestPurchase(_monthly), isFalse);
        expect(h.controller.guestMessageKey, 'guest.serviceUnavailable');
        expect(
          h.events.contains('api.restore'),
          !h.events.contains('api.create'),
        );
      });
    }

    test('a claim met by an overloaded server ($status) says so', () async {
      final h = await _signedInGuest();
      addTearDown(h.close);
      h.api.onClaim = (_, _, _) async => throw failure;
      expect(
        await h.controller.claimGuestAccount(
          email: 'new@example.test',
          password: 'fixture-password',
        ),
        isFalse,
      );
      expect(h.controller.guestMessageKey, expected);
    });
  }

  test('a limit reached that gives its delay announces a long wait only when '
      'it is one', () async {
    for (final (int seconds, String message) in const <(int, String)>[
      (60, 'guest.serviceUnavailable'),
      (900, 'notice.tooManyAttempts'),
    ]) {
      final h = await _signedInGuest();
      h.api.onClaim = (_, _, _) async => throw ApiException(
        statusCode: 429,
        errorCode: 'rate_limited',
        retryAfterSeconds: seconds,
      );
      await h.controller.claimGuestAccount(
        email: 'new@example.test',
        password: 'fixture-password',
      );
      expect(h.controller.guestMessageKey, message);
      await h.close();
    }
  });

  test('a refusal, or a network that answers for the API, keeps the advice '
      'of a restoration', () async {
    for (final failure in const <ApiException>[
      ApiException(statusCode: 422, errorCode: 'google_play_purchase_invalid'),
      ApiException(statusCode: 511, errorCode: 'api_error'),
    ]) {
      final h = _Harness();
      h.gateway.owned = const <PlayPurchase>[_purchase];
      h.api.onRestore = (_, _) async => throw failure;
      await h.controller.initialize();
      expect(await h.controller.restoreGuestPurchases(), isFalse);
      expect(
        h.controller.guestMessageKey,
        'guest.restoreError',
        reason: '$failure',
      );
      await h.close();
    }
  });
}
