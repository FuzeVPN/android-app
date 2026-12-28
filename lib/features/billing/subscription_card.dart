import 'dart:async';

import 'package:flutter/material.dart';

import '../../app_controller.dart';
import '../../app_theme.dart';
import '../../billing_controller.dart';
import '../../core/device_profile.dart';
import '../../core/play_billing.dart';
import '../../core/public_links.dart';
import '../../l10n/app_copy.dart';
import '../../l10n/app_formats.dart';
import '../../widgets/external_link.dart';
import '../../widgets/fuze_brand.dart';
import '../../widgets/fuze_design.dart';
import '../../widgets/notice_card.dart';
import '../../widgets/page_messages.dart';
import '../auth/auth_page.dart';
import '../auth/guest_claim_page.dart';
import 'premium_offer_widgets.dart';

/// Billing listens to its own state, independently of tunnel traffic updates.
/// What became of an action ([BillingController.outcomeMessageKey]) is for the
/// page around this card to tell: here, it would push the button away.
class SubscriptionCard extends StatelessWidget {
  const SubscriptionCard({
    super.key,
    required this.controller,
    this.appController,
  });

  final BillingController controller;
  final VpnAppController? appController;

  @override
  Widget build(BuildContext context) => AnimatedBuilder(
    animation: controller,
    builder: (context, _) {
      final subscription = controller.subscription;
      final hasAccess = subscription?.hasAccess ?? false;
      final scheme = Theme.of(context).colorScheme;
      return Card(
        key: const ValueKey('account-subscription'),
        clipBehavior: Clip.antiAlias,
        child: Padding(
          padding: const EdgeInsets.all(20),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: <Widget>[
              const FuzeEyebrow('FuzeVPN'),
              const SizedBox(height: 12),
              Text(
                context.copy(hasAccess ? 'billing.active' : 'billing.title'),
                style: Theme.of(context).textTheme.titleLarge,
              ),
              const SizedBox(height: 8),
              DefaultTextStyle.merge(
                style: Theme.of(context).textTheme.bodyMedium?.copyWith(
                  color: scheme.onSurfaceVariant,
                ),
                child: Stack(
                  children: <Widget>[
                    // Keeps its height: the button just pressed stays in place.
                    Visibility(
                      visible: !controller.isCheckingAccess,
                      maintainSize: true,
                      maintainAnimation: true,
                      maintainState: true,
                      child: Text(
                        context.copy(
                          hasAccess
                              ? BillingController.managementMessageKey(
                                  subscription,
                                )
                              : controller.supportsPlay
                              ? 'billing.subtitle'
                              : 'billing.otherStore',
                        ),
                      ),
                    ),
                    if (controller.isCheckingAccess)
                      Text(context.copy('billing.checkingAccess')),
                  ],
                ),
              ),
              if (hasAccess && subscription?.expiresAt != null) ...<Widget>[
                const SizedBox(height: 8),
                Text(
                  context.copy(
                    'billing.accessUntil',
                    arguments: <String, Object?>{
                      'date': _subscriptionDate(
                        context,
                        subscription!.expiresAt!,
                      ),
                    },
                  ),
                  style: Theme.of(context).textTheme.bodySmall,
                ),
              ],
              const SizedBox(height: 20),
              // Play refuses a checkout while a premium receipt exists; offer
              // its management instead of a purchase that must fail.
              if (!hasAccess &&
                  controller.supportsPlay &&
                  !controller.playCheckoutBlocked)
                FilledButton.icon(
                  key: const ValueKey('subscription-open'),
                  onPressed: controller.isBusy
                      ? null
                      : () => appController == null
                            ? _showSubscriptionSelection(context, controller)
                            : Navigator.of(context).push<void>(
                                MaterialPageRoute<void>(
                                  builder: (_) => SubscriptionPaywallPage(
                                    controller: appController!,
                                  ),
                                ),
                              ),
                  icon: const Icon(Icons.workspace_premium_outlined),
                  label: Text(
                    context.copy('billing.subscribe'),
                    textAlign: TextAlign.center,
                  ),
                )
              else if (controller.canManagePlaySubscription)
                FilledButton.icon(
                  key: const ValueKey('subscription-manage'),
                  onPressed: controller.isBusy
                      ? null
                      : () => _manageSubscription(context, controller),
                  icon: const Icon(Icons.open_in_new),
                  label: Text(
                    context.copy('billing.manage'),
                    textAlign: TextAlign.center,
                  ),
                ),
              const SizedBox(height: 8),
              Wrap(
                spacing: 8,
                runSpacing: 4,
                alignment: WrapAlignment.center,
                children: <Widget>[
                  if (controller.supportsPlay)
                    TextButton(
                      key: const ValueKey('subscription-restore'),
                      onPressed: controller.isBusy
                          ? null
                          : controller.restorePurchases,
                      child: Text(
                        context.copy(
                          controller.isRestoring
                              ? 'billing.restoring'
                              : 'billing.restore',
                        ),
                        textAlign: TextAlign.center,
                      ),
                    ),
                  TextButton(
                    key: const ValueKey('subscription-refresh'),
                    onPressed: controller.isBusy
                        ? null
                        : controller.refreshSubscription,
                    child: Text(
                      context.copy('billing.refresh'),
                      textAlign: TextAlign.center,
                    ),
                  ),
                ],
              ),
              // Below the buttons, which stay in place when it leaves.
              if (controller.foundMessageKey case final String key) ...<Widget>[
                const SizedBox(height: 16),
                BillingMessage(messageKey: key),
              ] else if (controller.playCheckoutBlockedMessageKey
                  case final String blockKey
                  when blockKey != controller.messageKey) ...<Widget>[
                const SizedBox(height: 16),
                BillingMessage(
                  key: const ValueKey('subscription-play-block'),
                  messageKey: blockKey,
                ),
              ],
            ],
          ),
        ),
      );
    },
  );
}

/// A real page can present Play plans before a Fuze identity exists.
class SubscriptionPaywallPage extends StatefulWidget {
  const SubscriptionPaywallPage({super.key, required this.controller});
  final VpnAppController controller;

  @override
  State<SubscriptionPaywallPage> createState() =>
      _SubscriptionPaywallPageState();
}

class _SubscriptionPaywallPageState extends State<SubscriptionPaywallPage>
    with _PurchaseScreen<SubscriptionPaywallPage> {
  PlaySubscriptionPlan? _selectedOffer;
  bool _purchaseRequested = false;
  // The account whose catalogue this page has requested.
  int? _requestedRevision;

  @override
  BillingController get _billing => widget.controller.billing;

  @override
  void initState() {
    super.initState();
    _billing.addListener(_onBillingChanged);
    _requestPlans();
  }

  /// Loading tells its listeners at once, among them the account card under
  /// this page: never while the page is being built.
  void _requestPlans() {
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted) return;
      final first = _requestedRevision == null;
      _requestedRevision = _billing.accountRevision;
      if (first ||
          (!_billing.catalogLoaded &&
              _billing.subscription?.hasAccess != true)) {
        unawaited(_billing.loadPlans());
      }
    });
  }

  void _onBillingChanged() {
    if (_offerWithdrawn(_billing, _selectedOffer)) _selectedOffer = null;
    // A new account, such as a recovered guest, drops the catalogue.
    final requested = _requestedRevision;
    if (requested != null && requested != _billing.accountRevision) {
      _requestPlans();
    }
  }

  @override
  void didUpdateWidget(SubscriptionPaywallPage oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.controller != widget.controller) {
      oldWidget.controller.billing.removeListener(_onBillingChanged);
      widget.controller.billing.addListener(_onBillingChanged);
      _selectedOffer = null;
      _requestedRevision = null;
      _requestPlans();
    }
  }

  @override
  void dispose() {
    _billing.removeListener(_onBillingChanged);
    super.dispose();
  }

  Future<void> _purchase(PlaySubscriptionPlan plan) async {
    setState(() => _purchaseRequested = true);
    if (!widget.controller.isSignedIn ||
        widget.controller.profile?.isGuest == true) {
      await widget.controller.beginGuestPurchase(plan);
    } else {
      await widget.controller.billing.purchase(plan);
    }
  }

  Future<void> _restorePurchases() async {
    final controller = widget.controller;
    // A guest never activated may give way to the receipt of another one.
    if (controller.canShowHome) {
      await controller.billing.restorePurchases();
      return;
    }
    setState(() => _purchaseRequested = false);
    final restored = await controller.restoreGuestPurchases();
    if (!mounted || !restored || controller.profile?.canUseVpn != true) {
      return;
    }
    Navigator.of(context).popUntil((route) => route.isFirst);
  }

  void _askAgain() {
    // Confirmed in a browser or on another device: the profile says so.
    if (_billing.purchaseBlock?.remedy == PurchaseRemedy.confirmAddress) {
      unawaited(widget.controller.refreshGuestAccount());
    }
    unawaited(_billing.loadPlans());
  }

  void _signIn() => Navigator.of(context).push<void>(
    MaterialPageRoute<void>(
      builder: (_) =>
          AuthenticationPage(controller: widget.controller, loginOnly: true),
    ),
  );

  @override
  Widget build(BuildContext context) =>
      leavingCancelsPreparation(_page(context));

  Widget _page(BuildContext context) => AnimatedBuilder(
    animation: Listenable.merge([widget.controller, widget.controller.billing]),
    builder: (context, _) {
      final controller = widget.controller;
      final billing = controller.billing;
      final profile = controller.profile;
      final hasAccess = billing.subscription?.hasAccess == true;
      final activated =
          _purchaseRequested &&
          billing.purchaseActivated &&
          profile?.isGuest == true &&
          profile?.canUseVpn == true &&
          hasAccess;
      final busy = controller.isGuestActionBusy || billing.isBusy;
      final loadingPlans =
          billing.isLoadingCatalog || _requestedRevision == null;
      final blockedReason = hasAccess
          ? null
          : _blockedReason(
              context,
              billing,
              relayed: controller.guestMessageKey,
            );
      final selected = _offeredPlan(billing, _selectedOffer);
      final canPurchase =
          !busy &&
          !hasAccess &&
          selected != null &&
          (!controller.isSignedIn || billing.purchaseAllowed);
      return Scaffold(
        key: const ValueKey('subscription-paywall-page'),
        appBar: AppBar(title: const FuzeBrand(emblemSize: 28)),
        body: SafeArea(
          child: PageMessages(
            margin: 20,
            maxWidth: 1120,
            others: [
              if (!activated) ...[
                if (controller.guestMessageKey case final String key)
                  BillingMessage(messageKey: key),
                // The guest flow may relay the same message.
                if (billing.messageKey case final String key
                    when !_sameText(context, key, controller.guestMessageKey))
                  BillingMessage(key: ValueKey(key), messageKey: key),
              ],
            ],
            child: SingleChildScrollView(
              key: const ValueKey('subscription-selection'),
              padding: const EdgeInsets.fromLTRB(20, 16, 20, 28),
              child: Center(
                child: ConstrainedBox(
                  constraints: BoxConstraints(maxWidth: activated ? 560 : 1120),
                  child: activated
                      ? Column(
                          crossAxisAlignment: CrossAxisAlignment.stretch,
                          children: _activation(context),
                        )
                      : PremiumOfferLayout(
                          introduction: PremiumIntroduction(
                            hasTrial: selected != null
                                ? selected.freeTrialDays != null
                                : billing.plans.any(
                                    (plan) => plan.freeTrialDays != null,
                                  ),
                            active: hasAccess,
                            showNoAccount:
                                !controller.isSignedIn ||
                                profile?.isGuest == true,
                          ),
                          checkout: Column(
                            crossAxisAlignment: CrossAxisAlignment.stretch,
                            children: [
                              if (loadingPlans)
                                _BillingProgress(
                                  label: context.copy('billing.loadingPlans'),
                                )
                              else if (!hasAccess)
                                PremiumPlanChoices(
                                  plans: billing.plans,
                                  selected: selected,
                                  onSelected: busy
                                      ? null
                                      : (plan) => setState(
                                          () => _selectedOffer = plan,
                                        ),
                                ),
                              if (hasAccess && profile?.canUseVpn != true) ...[
                                BillingMessage(
                                  messageKey: 'billing.checkingAccess',
                                ),
                                const SizedBox(height: 12),
                                OutlinedButton.icon(
                                  key: const ValueKey(
                                    'subscription-access-refresh',
                                  ),
                                  onPressed: busy
                                      ? null
                                      : controller.refreshGuestAccount,
                                  icon: const Icon(Icons.refresh),
                                  label: Text(context.copy('billing.refresh')),
                                ),
                              ],
                              if (blockedReason != null) ...[
                                const SizedBox(height: 12),
                                blockedReason,
                              ] else if (billing.messageKey == null &&
                                  !loadingPlans &&
                                  billing.catalogLoaded &&
                                  !hasAccess &&
                                  billing.plans.isEmpty)
                                const BillingMessage(
                                  messageKey: 'billing.unavailable',
                                ),
                              if (billing.purchaseBlock?.remedy ==
                                  PurchaseRemedy.confirmAddress) ...[
                                const SizedBox(height: 12),
                                _ConfirmAddress(controller: controller),
                              ],
                              if (billing.supportsPlay &&
                                  !loadingPlans &&
                                  !hasAccess &&
                                  (billing.plans.isEmpty ||
                                      _refusedByServer(billing))) ...[
                                const SizedBox(height: 12),
                                OutlinedButton.icon(
                                  key: const ValueKey(
                                    'subscription-retry-plans',
                                  ),
                                  onPressed: busy ? null : _askAgain,
                                  icon: const Icon(Icons.refresh),
                                  label: Text(context.copy('action.retry')),
                                ),
                              ],
                              if (busy && !loadingPlans) ...[
                                const SizedBox(height: 16),
                                _BillingProgress(
                                  label: context.copy(
                                    billing.isRestoring
                                        ? 'billing.restoring'
                                        : 'billing.verifying',
                                  ),
                                ),
                              ],
                              if (!hasAccess && billing.plans.isNotEmpty) ...[
                                const SizedBox(height: 16),
                                PremiumCheckoutSummary(plan: selected),
                                const SizedBox(height: 16),
                                const PremiumLegalLinks(),
                                const SizedBox(height: 20),
                                FilledButton(
                                  key: const ValueKey('subscription-continue'),
                                  onPressed: canPurchase
                                      ? () => _purchase(selected)
                                      : null,
                                  child: Text(
                                    context.copy(
                                      selected?.freeTrialDays != null
                                          ? 'billing.trialStart'
                                          : 'billing.continue',
                                    ),
                                    textAlign: TextAlign.center,
                                  ),
                                ),
                              ],
                              if (hasAccess && profile?.canUseVpn == true) ...[
                                const SizedBox(height: 16),
                                FilledButton(
                                  key: const ValueKey('subscription-use-vpn'),
                                  onPressed: busy
                                      ? null
                                      : () => Navigator.of(
                                          context,
                                        ).popUntil((route) => route.isFirst),
                                  child: Text(
                                    context.copy('guest.useVpn'),
                                    textAlign: TextAlign.center,
                                  ),
                                ),
                              ],
                              const SizedBox(height: 8),
                              if (billing.supportsPlay)
                                TextButton(
                                  key: const ValueKey(
                                    'subscription-selection-restore',
                                  ),
                                  onPressed: busy ? null : _restorePurchases,
                                  child: Text(
                                    context.copy('billing.restore'),
                                    textAlign: TextAlign.center,
                                  ),
                                ),
                              if (controller.guestMessageKey ==
                                      'guest.loginRequired' ||
                                  (!billing.supportsPlay &&
                                      !controller.isSignedIn))
                                OutlinedButton(
                                  key: const ValueKey('subscription-sign-in'),
                                  onPressed: busy ? null : _signIn,
                                  child: Text(
                                    context.copy('action.login'),
                                    textAlign: TextAlign.center,
                                  ),
                                ),
                              if (billing.supportsPlay &&
                                  ((hasAccess &&
                                          _isGooglePlay(
                                            billing.subscription,
                                          )) ||
                                      billing.playCheckoutBlocked))
                                OutlinedButton(
                                  key: const ValueKey(
                                    'subscription-paywall-manage',
                                  ),
                                  onPressed: busy
                                      ? null
                                      : () => _manageSubscription(
                                          context,
                                          billing,
                                        ),
                                  child: Text(
                                    context.copy('billing.manage'),
                                    textAlign: TextAlign.center,
                                  ),
                                ),
                            ],
                          ),
                        ),
                ),
              ),
            ),
          ),
        ),
      );
    },
  );

  List<Widget> _activation(BuildContext context) => [
    const SizedBox(height: 24),
    Center(
      child: Container(
        padding: const EdgeInsets.all(28),
        decoration: const BoxDecoration(
          color: FuzeVpnTheme.signal,
          shape: BoxShape.circle,
        ),
        child: const FuzeEmblem(size: 72, color: FuzeVpnTheme.ink),
      ),
    ),
    const SizedBox(height: 32),
    FuzePageHeader(
      key: const ValueKey('guest-activation'),
      title: context.copy('guest.activationTitle'),
      description: context.copy('guest.activationDescription'),
    ),
    FilledButton(
      key: const ValueKey('guest-activation-use-vpn'),
      onPressed: () => Navigator.of(context).popUntil((route) => route.isFirst),
      child: Text(context.copy('guest.useVpn'), textAlign: TextAlign.center),
    ),
    if (widget.controller.profile?.canClaimAccount == true) ...[
      const SizedBox(height: 12),
      OutlinedButton(
        key: const ValueKey('guest-activation-create-account'),
        onPressed: () => Navigator.of(context).push<void>(
          MaterialPageRoute<void>(
            builder: (_) => GuestClaimPage(controller: widget.controller),
          ),
        ),
        child: Text(
          context.copy('action.createMyAccount'),
          textAlign: TextAlign.center,
        ),
      ),
    ],
  ];
}

// The paywall page and the selection sheet follow the same rules for the
// selected offer, a refused purchase, Play management and leaving: these are
// shared, the rest of each screen is its own.

/// Leaving a screen that sells a plan, by Back or by its removal, gives up the
/// purchase that Play does not show yet.
mixin _PurchaseScreen<T extends StatefulWidget> on State<T> {
  bool _left = false;

  BillingController get _billing;

  // Once: a later purchase, on another screen, is not this one's to cancel.
  void _leave() {
    if (_left) return;
    _left = true;
    _billing.cancelPurchasePreparation();
  }

  /// Back counts at once, without waiting for the end of the transition.
  Widget leavingCancelsPreparation(Widget child) => PopScope<Object?>(
    onPopInvokedWithResult: (didPop, _) {
      if (didPop) _leave();
    },
    child: child,
  );

  @override
  void dispose() {
    _leave();
    super.dispose();
  }
}

/// Two messages can say the same thing under different keys: it is shown once.
bool _sameText(BuildContext context, String? first, String? second) =>
    first == second ||
    (first != null &&
        second != null &&
        context.copy(first) == context.copy(second));

/// Why Continue stays disabled, or null when the purchase is offered or when
/// the message on screen, or the one [relayed] by the guest flow, says it.
Widget? _blockedReason(
  BuildContext context,
  BillingController billing, {
  String? relayed,
}) {
  final block = billing.purchaseBlock;
  final shown = {billing.messageKey, relayed};
  if (block == null ||
      shown.any((key) => _sameText(context, key, block.messageKey)) ||
      shown.contains('billing.verifying')) {
    return null;
  }
  return BillingMessage(
    key: ValueKey(switch (block.remedy) {
      PurchaseRemedy.managePlay => 'subscription-play-block',
      PurchaseRemedy.restore => 'subscription-unsettled',
      PurchaseRemedy.confirmAddress ||
      PurchaseRemedy.retry => 'subscription-blocked',
    }),
    messageKey: block.messageKey,
  );
}

/// The answer of the server, or its absence, is all that prevents the purchase:
/// loading the plans again asks for a new one.
bool _refusedByServer(BillingController billing) =>
    switch (billing.purchaseBlock?.remedy) {
      PurchaseRemedy.confirmAddress || PurchaseRemedy.retry => true,
      PurchaseRemedy.managePlay || PurchaseRemedy.restore || null => false,
    };

/// A subscription is managed on a phone or a computer, not on a TV: like for
/// every other link, a TV gets the address and its QR code.
Future<void> _manageSubscription(
  BuildContext context,
  BillingController billing,
) => DeviceProfile.of(context).television
    ? openExternalLink(context, PublicLinks.playSubscriptions)
    : billing.openManagement();

/// The catalogue's current plan for the selected [offer], or null when it is
/// not sold any more.
PlaySubscriptionPlan? _offeredPlan(
  BillingController billing,
  PlaySubscriptionPlan? offer,
) => billing.plans.where((plan) => offer?.sameOffer(plan) == true).firstOrNull;

/// Whether the selection of [offer] must be dropped: the catalogue is empty,
/// Play reported a changed offer, or the catalogue no longer contains it.
bool _offerWithdrawn(BillingController billing, PlaySubscriptionPlan? offer) =>
    billing.plans.isEmpty ||
    billing.messageKey == 'billing.offerChanged' ||
    !billing.plans.any((plan) => offer?.sameOffer(plan) == true);

bool _isGooglePlay(BillingSubscription? subscription) =>
    subscription?.provider == 'google_play';

// A16-01: like the trial date, the financial date follows the real system
// region (en-GB, fr-CA...) and spells out the month to avoid ambiguity.
String _subscriptionDate(BuildContext context, DateTime date) =>
    AppFormats.longDate(context, date.toLocal());

Future<void> _showSubscriptionSelection(
  BuildContext context,
  BillingController controller,
) async {
  controller.syncAccount();
  final revision = controller.accountRevision;
  unawaited(controller.loadPlans());
  final content = _SubscriptionSelection(
    controller: controller,
    accountRevision: revision,
  );
  if (MediaQuery.sizeOf(context).width >= 600) {
    await showDialog<void>(
      context: context,
      builder: (context) => Dialog(
        clipBehavior: Clip.antiAlias,
        insetPadding: const EdgeInsets.all(24),
        child: ConstrainedBox(
          constraints: BoxConstraints(
            maxWidth: 560,
            maxHeight: MediaQuery.sizeOf(context).height * .88,
          ),
          child: content,
        ),
      ),
    );
  } else {
    await showModalBottomSheet<void>(
      context: context,
      isScrollControlled: true,
      useSafeArea: true,
      showDragHandle: true,
      builder: (context) => ConstrainedBox(
        constraints: BoxConstraints(
          maxHeight: MediaQuery.sizeOf(context).height * .9,
        ),
        child: content,
      ),
    );
  }
}

class _SubscriptionSelection extends StatefulWidget {
  const _SubscriptionSelection({
    required this.controller,
    required this.accountRevision,
  });

  final BillingController controller;
  final int accountRevision;

  @override
  State<_SubscriptionSelection> createState() => _SubscriptionSelectionState();
}

class _SubscriptionSelectionState extends State<_SubscriptionSelection>
    with _PurchaseScreen<_SubscriptionSelection> {
  PlaySubscriptionPlan? _selectedOffer;
  bool _closing = false;

  @override
  BillingController get _billing => widget.controller;

  bool get _currentAccount =>
      widget.accountRevision == widget.controller.accountRevision;

  @override
  void initState() {
    super.initState();
    widget.controller.addListener(_onBillingChanged);
  }

  void _onBillingChanged() {
    if (_offerWithdrawn(widget.controller, _selectedOffer)) {
      _selectedOffer = null;
    }
    if (_currentAccount || _closing || !mounted) return;
    _closing = true;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted) return;
      final route = ModalRoute.of(context);
      if (route != null && route.isActive) {
        Navigator.of(context).removeRoute(route);
      }
    });
  }

  @override
  void dispose() {
    widget.controller.removeListener(_onBillingChanged);
    super.dispose();
  }

  @override
  Widget build(BuildContext context) =>
      leavingCancelsPreparation(_selection(context));

  Widget _selection(BuildContext context) => AnimatedBuilder(
    animation: widget.controller,
    builder: (context, _) {
      final controller = widget.controller;
      final hasAccess = controller.subscription?.hasAccess ?? false;
      final plans = controller.plans;
      final blockedReason = hasAccess || controller.isLoadingCatalog
          ? null
          : _blockedReason(context, controller);
      final selected = _offeredPlan(controller, _selectedOffer);
      final canPurchase =
          _currentAccount &&
          controller.purchaseAllowed &&
          !controller.isBusy &&
          !hasAccess &&
          selected != null;
      return SafeArea(
        top: false,
        child: SingleChildScrollView(
          key: const ValueKey('subscription-selection'),
          padding: const EdgeInsets.fromLTRB(20, 12, 20, 24),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: <Widget>[
              Row(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: <Widget>[
                  Expanded(
                    child: Text(
                      context.copy('billing.title'),
                      style: Theme.of(context).textTheme.headlineSmall,
                    ),
                  ),
                  IconButton(
                    tooltip: context.copy('action.cancel'),
                    onPressed: () => Navigator.of(context).pop(),
                    icon: const Icon(Icons.close),
                  ),
                ],
              ),
              const SizedBox(height: 12),
              PremiumIntroduction(
                hasTrial: selected != null
                    ? selected.freeTrialDays != null
                    : plans.any((plan) => plan.freeTrialDays != null),
                active: hasAccess,
                compact: true,
              ),
              const SizedBox(height: 20),
              if (controller.isLoadingCatalog)
                _BillingProgress(label: context.copy('billing.loadingPlans'))
              else if (hasAccess)
                BillingMessage(
                  messageKey: BillingController.managementMessageKey(
                    controller.subscription,
                  ),
                )
              else if (plans.isNotEmpty)
                PremiumPlanChoices(
                  plans: plans,
                  selected: selected,
                  onSelected: controller.isBusy || !_currentAccount
                      ? null
                      : (plan) => setState(() => _selectedOffer = plan),
                )
              else if (controller.catalogLoaded &&
                  controller.messageKey == null &&
                  blockedReason == null)
                const BillingMessage(messageKey: 'billing.unavailable'),
              if (blockedReason != null) ...<Widget>[
                const SizedBox(height: 8),
                blockedReason,
              ],
              if (controller.messageKey != null) ...<Widget>[
                const SizedBox(height: 8),
                BillingMessage(messageKey: controller.messageKey!),
              ],
              if (!controller.isLoadingCatalog &&
                  !hasAccess &&
                  (plans.isEmpty
                      ? controller.catalogLoaded ||
                            controller.messageKey != null
                      : _refusedByServer(controller)))
                Padding(
                  padding: const EdgeInsets.only(top: 12),
                  child: OutlinedButton.icon(
                    key: const ValueKey('subscription-retry-plans'),
                    onPressed: controller.isBusy || !_currentAccount
                        ? null
                        : controller.loadPlans,
                    icon: const Icon(Icons.refresh),
                    label: Text(context.copy('action.retry')),
                  ),
                ),
              if (controller.isBusy &&
                  !controller.isLoadingCatalog) ...<Widget>[
                const SizedBox(height: 16),
                _BillingProgress(
                  label: context.copy(
                    controller.isRestoring
                        ? 'billing.restoring'
                        : controller.isCheckingAccess
                        ? 'billing.checkingAccess'
                        : 'billing.verifying',
                  ),
                ),
              ],
              if (!hasAccess && plans.isNotEmpty) ...<Widget>[
                const SizedBox(height: 12),
                PremiumCheckoutSummary(plan: selected),
                const SizedBox(height: 16),
                const PremiumLegalLinks(),
                const SizedBox(height: 20),
                FilledButton(
                  key: const ValueKey('subscription-continue'),
                  onPressed: canPurchase
                      ? () {
                          if (_currentAccount) controller.purchase(selected);
                        }
                      : null,
                  child: Text(
                    context.copy(
                      selected?.freeTrialDays != null
                          ? 'billing.trialStart'
                          : 'billing.continue',
                    ),
                    textAlign: TextAlign.center,
                  ),
                ),
              ],
              const SizedBox(height: 8),
              TextButton(
                key: const ValueKey('subscription-selection-restore'),
                onPressed: controller.isBusy || !_currentAccount
                    ? null
                    : controller.restorePurchases,
                child: Text(
                  context.copy('billing.restore'),
                  textAlign: TextAlign.center,
                ),
              ),
              if ((hasAccess && _isGooglePlay(controller.subscription)) ||
                  controller.playCheckoutBlocked)
                OutlinedButton(
                  key: const ValueKey('subscription-selection-manage'),
                  onPressed: controller.isBusy || !_currentAccount
                      ? null
                      : () => _manageSubscription(context, controller),
                  child: Text(
                    context.copy('billing.manage'),
                    textAlign: TextAlign.center,
                  ),
                ),
            ],
          ),
        ),
      );
    },
  );
}

/// Sends the e-mail that confirms the address again, and says what became of
/// it: that answer is otherwise only shown on the pages behind this one.
class _ConfirmAddress extends StatefulWidget {
  const _ConfirmAddress({required this.controller});
  final VpnAppController controller;

  @override
  State<_ConfirmAddress> createState() => _ConfirmAddressState();
}

class _ConfirmAddressState extends State<_ConfirmAddress> {
  bool _requested = false;

  /// The answer opens below the button, which a remote then never loses, and
  /// the page scrolls just enough to show both.
  Future<void> _resend() async {
    setState(() => _requested = true);
    await widget.controller.resendVerification();
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (mounted) context.findRenderObject()!.showOnScreen();
    });
  }

  @override
  Widget build(BuildContext context) {
    final controller = widget.controller;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        OutlinedButton.icon(
          key: const ValueKey('subscription-resend-verification'),
          onPressed: controller.isResendingVerification ? null : _resend,
          icon: const Icon(Icons.send_outlined),
          label: Text(
            context.copy('verification.resend'),
            textAlign: TextAlign.center,
          ),
        ),
        if (_requested && controller.notice != null) ...[
          const SizedBox(height: 12),
          NoticeCard(
            notice: controller.notice,
            onDismiss: controller.clearNotice,
          ),
        ],
      ],
    );
  }
}

class BillingMessage extends StatelessWidget {
  const BillingMessage({super.key, required this.messageKey});
  final String messageKey;

  @override
  Widget build(BuildContext context) => Semantics(
    liveRegion: true,
    child: FuzePanel(
      tone: FuzePanelTone.wash,
      padding: const EdgeInsets.all(14),
      child: Text(
        context.copy(messageKey),
        style: Theme.of(context).textTheme.bodyMedium,
      ),
    ),
  );
}

class _BillingProgress extends StatelessWidget {
  const _BillingProgress({required this.label});
  final String label;

  @override
  Widget build(BuildContext context) => Semantics(
    liveRegion: true,
    child: Row(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: <Widget>[
        const SizedBox(
          width: 20,
          height: 20,
          child: CircularProgressIndicator(strokeWidth: 2),
        ),
        const SizedBox(width: 12),
        Expanded(child: Text(label)),
      ],
    ),
  );
}
