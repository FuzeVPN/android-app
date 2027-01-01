import 'dart:async';
import 'package:flutter/foundation.dart';
import 'core/api_exception.dart';
import 'core/play_billing.dart';

class BillingAccount {
  const BillingAccount({
    required this.userId,
    required this.accessToken,
    required this.scope,
    this.allowAutoRestore = true,
    this.addressUnconfirmed = false,
  });
  final String userId, accessToken;
  final Object scope;
  final bool allowAutoRestore;

  /// The profile says that the e-mail address still has to be confirmed: the
  /// server sells nothing to such an account.
  final bool addressUnconfirmed;
}

/// What settles a [PurchaseBlock]: the button a screen offers beside it.
enum PurchaseRemedy {
  /// Restoring the purchases, which every screen already offers.
  restore,

  /// The subscriptions of Google Play.
  managePlay,

  /// Confirming the e-mail address, then asking the server again.
  confirmAddress,

  /// Asking the server again.
  retry,
}

/// Why an account without access is offered no purchase, with the message that
/// says so and the button that helps. The only table from the answers of the
/// server to what the screens show: they choose neither.
class PurchaseBlock {
  const PurchaseBlock(this.messageKey, this.remedy);

  final String messageKey;
  final PurchaseRemedy remedy;

  /// The server could not be read, for now.
  static const unread = PurchaseBlock(
    'billing.readError',
    PurchaseRemedy.retry,
  );
  static const sessionExpired = PurchaseBlock(
    'notice.sessionExpired.message',
    PurchaseRemedy.retry,
  );

  /// The server allows no purchase and does not say why: a payment or a refund
  /// in progress, an incomplete profile, or sales that are closed.
  static const refused = PurchaseBlock(
    'billing.purchaseRefused',
    PurchaseRemedy.retry,
  );
  static const addressUnconfirmed = PurchaseBlock(
    'verification.message',
    PurchaseRemedy.confirmAddress,
  );
  static const paymentIssue = PurchaseBlock(
    'billing.playOnHold',
    PurchaseRemedy.managePlay,
  );
  static const existingReceipt = PurchaseBlock(
    'billing.playReceiptUnlinked',
    PurchaseRemedy.managePlay,
  );
  static const paymentPending = PurchaseBlock(
    'billing.pending',
    PurchaseRemedy.restore,
  );
  static const processing = PurchaseBlock(
    'billing.verifying',
    PurchaseRemedy.restore,
  );
  static const unverified = PurchaseBlock(
    'billing.verificationError',
    PurchaseRemedy.restore,
  );

  /// The answers that name their reason, by code (docs/PLAY_BILLING.md). Any
  /// other failure is a passing one. The Google Play codes are final for this
  /// account as things stand.
  static const Map<String, PurchaseBlock> _byCode = {
    'unauthorized': sessionExpired,
    'google_play_purchase_invalid': existingReceipt,
    'google_play_purchase_unsupported': existingReceipt,
    'google_play_account_mismatch': existingReceipt,
    'google_play_test_purchase_not_allowed': existingReceipt,
  };

  /// Null for a passing failure: each request has its own words for it.
  static PurchaseBlock? _named(Object? error) => switch (error) {
    ApiFailure(statusCode: 401) => sessionExpired,
    ApiFailure(:final code) => _byCode[code],
    _ => null,
  };
}

/// The verification in flight for one purchase token, shared by every caller
/// that asks for that token meanwhile.
class _BillingVerificationRequest {
  _BillingVerificationRequest(this.purchaseState);

  /// Play state of the purchase whose verification started this request.
  final String purchaseState;
  int? sequence;
  late final Future<BillingVerification> result;
}

/// A purchase that the server is still processing. Each one keeps the delay of
/// its own answer and its own retries.
class _ProcessingPurchase {
  _ProcessingPurchase(this.purchase);

  PlayPurchase purchase;

  /// The valid `Retry-After` of its last answer; else the local delays apply.
  Duration? serverDelay;

  /// Retries already started since its last restoration.
  int attempts = 0;
  Timer? timer;

  /// Its delay has elapsed: verified as soon as the controller is free.
  bool due = false;

  void stop() {
    timer?.cancel();
    timer = null;
    due = false;
  }
}

/// The purchase context of the current account, with when it was read and the
/// entitlement applied at that time.
class _PurchaseContextRead {
  const _PurchaseContextRead(
    this.context,
    this.readAt,
    this.entitlementSequence,
  );
  final BillingPurchaseContext? context;
  final DateTime readAt;
  final int entitlementSequence;
}

/// An operation started by the application or the user. Each one starts only
/// while the controller is not busy, so at most one runs at a time. The
/// verification of a Play event is not one of them: it may overlap any.
enum _BillingOperation {
  loadingCatalog,
  checkingAccess,
  purchasing,
  restoring,
  retryingProcessing,
}

/// Who asks for a restoration, which decides what it says.
enum _RestoreOrigin {
  /// An account was opened or the app came back: nobody asked, so only what
  /// changed is said and the outcome of the user's last action stays.
  automatic,

  /// The user, or a checkout that Play refused because the purchase exists:
  /// the outcome is always said.
  requested,
}

/// Why Google Play refuses a new checkout for the current account.
enum PlayCheckoutBlock {
  none,

  /// The account's Play subscription is on hold or paused (payment issue).
  paymentIssue,

  /// A premium receipt exists on the device's Play account but gives this
  /// FuzeVPN account no access: unknown owner, another owner, inactive, or
  /// refused for good by the server.
  existingReceipt,
}

/// The server entitlement observed together with a Play receipt read.
typedef _EntitlementBasis = ({
  String status,
  bool hasAccess,
  String? provider,
  DateTime? expiresAt,
  bool heldInPlay,
});

/// What the latest read of the device's Play receipts found for this scope.
sealed class _PlayReceipts {
  const _PlayReceipts();
}

/// No read yet, or the linked receipt it found has lapsed since.
final class _UnknownReceipts extends _PlayReceipts {
  const _UnknownReceipts();
}

final class _NoReceipts extends _PlayReceipts {
  const _NoReceipts();
}

/// Only receipts of other owners or refused by the server for this account.
final class _UnlinkedReceipts extends _PlayReceipts {
  const _UnlinkedReceipts();
}

/// A receipt of this account.
final class _LinkedReceipt extends _PlayReceipts {
  const _LinkedReceipt({
    required this.suspended,
    required this.foreign,
    required this.basis,
  });

  /// On hold or paused in Play.
  final bool suspended;

  /// A receipt of another owner, or refused by the server, was seen as well.
  final bool foreign;

  /// The server entitlement observed with that read.
  final _EntitlementBasis? basis;
}

/// The current restoration and callbacks received while it runs.
final class _PlayRestore {
  _PlayRestore({required this.requested});

  final bool requested;

  /// Only this account's receipts may enter verification. For other owners,
  /// only their presence matters.
  final updates = <String, PlayPurchase>{};
  bool foreign = false;
}

/// Purchase tokens stay in memory. Only the authenticated API grants access.
class BillingController extends ChangeNotifier {
  BillingController({
    required this._gateway,
    required this._api,
    required this._currentAccount,
    this._autoRestore = false,
    this._networkMessage,
    List<Duration> processingRetryDelays = const [
      Duration(seconds: 2),
      Duration(seconds: 4),
      Duration(seconds: 8),
      Duration(seconds: 12),
      Duration(seconds: 16),
    ],
  }) : _processingRetryDelays = List.unmodifiable(processingRetryDelays) {
    if (processingRetryDelays.length > 5 ||
        processingRetryDelays.any((delay) => delay.isNegative)) {
      throw ArgumentError('invalid_processing_retry_delays');
    }
    syncAccount();
    _events = _gateway.events.listen(
      (event) {
        syncAccount();
        final revision = accountRevision;
        _eventQueue = _eventQueue
            .then((_) async {
              if (_current(revision)) await _handleEvent(event);
            })
            .catchError((Object _) {});
      },
      onError: (Object _) {
        if (!_disposed && _waitingOwner != null) {
          _waitingOwner = null;
          messageKey = 'billing.purchaseError';
          _emit();
        }
      },
    );
  }
  final PlayBillingGateway _gateway;
  final BillingApiRepository _api;
  final BillingAccount? Function() _currentAccount;
  final bool _autoRestore;

  /// The message that says what the phone's network shows after a failure
  /// that may come from it, or null (no future) when it cannot say more.
  final Future<String?>? Function(Object error)? _networkMessage;
  final List<Duration> _processingRetryDelays;
  late final StreamSubscription<PlayBillingEvent> _events;
  Future<void> _eventQueue = Future.value();
  Future<void> _entitlementQueue = Future.value();
  int _entitlementSequence = 0;
  int _appliedEntitlementSequence = 0;
  BillingAccount? _account;
  // The purchase context last read successfully for this account. A new read
  // or an account change drops it, so it never describes another account.
  _PurchaseContextRead? _contextRead;
  BillingPurchaseContext? get _context => _contextRead?.context;
  BillingSubscription? subscription;
  List<PlaySubscriptionPlan> plans = const [];
  int accountRevision = 0;
  int _subscriptionReadRevision = 0;
  int _appliedContextReadRevision = 0;
  Future<Object?>? _newestContextRead;
  // Why the purchase context is missing, until a read succeeds.
  PurchaseBlock? _contextFailure;
  bool catalogLoaded = false;
  _BillingOperation? _operation;
  bool _eventWorking = false;
  // Each purchase that waits for its confirmation, with what to say of it.
  final Map<String, PurchaseBlock> _unsettledTokens = {};
  // Refused for good by the server; a restoration submits them again.
  final Set<String> _refusedTokens = {};
  final Map<String, _ProcessingPurchase> _processingPurchases = {};
  _PlayRestore? _activeRestore;
  // Asked while another operation ran: started once the controller is free.
  _RestoreOrigin? _deferredRestore;
  Completer<void>? _deferredCatalog;
  Future<void> _catalogLoad = Future.value();
  Timer? _deferredWork;
  bool _foreground = true;
  bool get _unsettledPurchase => _unsettledTokens.isNotEmpty;
  bool _disposed = false;
  bool _activated = false;
  String? _waitingOwner;
  // Play's sheet was opened after its native check found no premium receipt:
  // a purchase verified since then comes from this checkout.
  bool _checkoutOpened = false;

  /// Changes when the user gives up the purchase being prepared. Whoever
  /// prepares one compares it before asking Play for its sheet.
  int purchasePreparation = 0;

  /// The server confirmed access for the purchase of this account's last
  /// checkout. Unlike [messageKey], no later operation takes it back.
  bool purchaseActivated = false;
  String? _messageKey;
  int _messageRevision = 0;
  int _foundRevision = -1;
  _PlayReceipts _playReceipts = const _UnknownReceipts();
  final Map<String, _BillingVerificationRequest> _verificationInFlight = {};

  static const playPaymentIssueMessageKey = 'billing.playOnHold';
  static const playExistingReceiptMessageKey = 'billing.playReceiptUnlinked';

  /// Where the subscription that gives the access is managed: in Google Play,
  /// or on the website for every other payment, whatever its provider. An
  /// access that was offered, or paid on the App Store, is managed in neither.
  static String managementMessageKey(BillingSubscription? subscription) =>
      switch (subscription?.provider) {
        'google_play' => 'billing.playManaged',
        null || 'admin' || 'app_store' => 'billing.active',
        _ => 'billing.webManaged',
      };

  /// Outcomes of the user's own action, which an automatic restoration leaves
  /// on screen. The other messages describe a state that it reads again.
  static const _actionOutcomes = {
    'billing.cancelled',
    'billing.purchaseError',
    'billing.offerChanged',
    'billing.managementError',
    'billing.restoreEmpty',
    'billing.unavailable',
    'billing.storeUnavailable',
    'billing.catalogError',
  };

  /// Outcomes that also stay, as long as the account has access.
  static const _accessOutcomes = {
    'billing.success',
    'billing.restored',
    'billing.playManaged',
    'billing.webManaged',
  };

  String? get messageKey => _messageKey;
  set messageKey(String? value) {
    _messageKey = value;
    _messageRevision++;
  }

  /// The part of [messageKey] that a reading nobody asked for has found: the
  /// subscription card says it in its place.
  String? get foundMessageKey =>
      _foundRevision == _messageRevision ? _messageKey : null;

  /// The part of [messageKey] that answers an action: for the page around the
  /// card to tell, wherever it is scrolled.
  String? get outcomeMessageKey =>
      _foundRevision == _messageRevision ? null : _messageKey;

  /// Also true while a requested catalogue waits for another operation.
  bool get isLoadingCatalog =>
      _operation == _BillingOperation.loadingCatalog ||
      _deferredCatalog != null;
  bool get isRestoring => _operation == _BillingOperation.restoring;
  bool get isCheckingAccess => _operation == _BillingOperation.checkingAccess;

  /// Fire TV and Amazon Appstore installs can read the common entitlement,
  /// but cannot query receipts, open Play or sell a subscription.
  bool get supportsPlay =>
      _gateway is! UnavailablePlayBillingGateway ||
      _gateway.code != UnavailablePlayBillingGateway.otherStoreCode;

  bool get isBusy =>
      _operation != null || _eventWorking || _waitingOwner != null;

  /// Ends [operation] if it is the one running: an operation never ends
  /// another one.
  void _endOperation(_BillingOperation operation) {
    if (_operation == operation) _operation = null;
  }

  /// Whether the UI may offer a purchase. Play itself still decides.
  bool get purchaseAllowed => _purchaseAllowedByServer && !playCheckoutBlocked;

  /// A purchase of this account waits for its confirmation (pending,
  /// processing or not verified yet): no other purchase is offered meanwhile.
  bool get hasUnsettledPurchase => _account != null && _unsettledPurchase;

  /// The guest page relays this even after a refresh clears [messageKey].
  String? get unsettledMessageKey => _unsettledBlock?.messageKey;

  bool get _purchaseAllowedByServer =>
      supportsPlay &&
      !_unsettledPurchase &&
      _account != null &&
      _context?.purchaseAllowed == true &&
      subscription?.hasAccess == false;

  /// Why this account, without access, is offered no purchase; null when one
  /// is offered, or while the server's answer is being read again.
  PurchaseBlock? get purchaseBlock =>
      !supportsPlay || _account == null || subscription?.hasAccess == true
      ? null
      : _receiptBlock ?? (isBusy ? null : _serverBlock);

  String? get purchaseBlockedMessageKey => purchaseBlock?.messageKey;

  /// A pending payment takes precedence, then a verification with retries
  /// left. Once neither remains, the user can restart verification manually.
  /// A different receipt's last response cannot settle any of these.
  PurchaseBlock? get _unsettledBlock {
    if (!hasUnsettledPurchase) return null;
    if (_unsettledTokens.containsValue(PurchaseBlock.paymentPending)) {
      return PurchaseBlock.paymentPending;
    }
    if (_unsettledTokens.containsValue(PurchaseBlock.processing)) {
      return PurchaseBlock.processing;
    }
    return PurchaseBlock.unverified;
  }

  PurchaseBlock? get _receiptBlock =>
      _unsettledBlock ??
      switch (playCheckoutBlock) {
        PlayCheckoutBlock.none => null,
        PlayCheckoutBlock.paymentIssue => PurchaseBlock.paymentIssue,
        PlayCheckoutBlock.existingReceipt => PurchaseBlock.existingReceipt,
      };

  /// Why the last answer of the server allows no purchase. It only sends its
  /// refusal: the profile tells the reason this account can settle by itself.
  PurchaseBlock? get _serverBlock => switch (_context?.purchaseAllowed) {
    null => _contextFailure,
    true => null,
    false =>
      _account?.addressUnconfirmed == true
          ? PurchaseBlock.addressUnconfirmed
          : PurchaseBlock.refused,
  };

  /// Play refuses a new checkout while any premium receipt exists on the
  /// device's Play account (`already_owned`), whatever its owner or
  /// suspension. The latest receipt read of this scope decides. The server
  /// refuses one too while the account's subscription is on hold: its answer is
  /// the only evidence before any read, and on a device whose Play account does
  /// not hold that subscription.
  PlayCheckoutBlock get playCheckoutBlock {
    final current = subscription;
    final receipts = _playReceipts;
    if (!supportsPlay ||
        _account == null ||
        current?.hasAccess == true ||
        _unsettledPurchase) {
      return PlayCheckoutBlock.none;
    }
    final serverHold =
        current?.heldInPlay == true &&
        (receipts is! _NoReceipts || _context?.purchaseAllowed != true);
    if (serverHold || (receipts is _LinkedReceipt && receipts.suspended)) {
      return PlayCheckoutBlock.paymentIssue;
    }
    return switch (receipts) {
      _UnknownReceipts() || _NoReceipts() => PlayCheckoutBlock.none,
      _UnlinkedReceipts() ||
      _LinkedReceipt() => PlayCheckoutBlock.existingReceipt,
    };
  }

  bool get playCheckoutBlocked => playCheckoutBlock != PlayCheckoutBlock.none;

  /// The latest Play read found receipts, none of them for this account, and
  /// no purchase of this account is being verified or awaits confirmation.
  bool get holdsOnlyForeignReceipts =>
      _playReceipts is _UnlinkedReceipts &&
      _verificationInFlight.isEmpty &&
      !_unsettledPurchase;

  String? get playCheckoutBlockedMessageKey => switch (playCheckoutBlock) {
    PlayCheckoutBlock.none => null,
    PlayCheckoutBlock.paymentIssue => playPaymentIssueMessageKey,
    PlayCheckoutBlock.existingReceipt => playExistingReceiptMessageKey,
  };

  /// Play management resolves a hold or shows the receipt that blocks
  /// checkout, even without access.
  bool get canManagePlaySubscription =>
      supportsPlay &&
      _account != null &&
      (subscription?.provider == 'google_play' || playCheckoutBlocked);

  void syncAccount() {
    if (_disposed) return;
    final next = _currentAccount();
    if (next?.userId == _account?.userId &&
        identical(next?.scope, _account?.scope)) {
      final renewed = next?.accessToken != _account?.accessToken;
      _account = next;
      // Read with a guest token refused while the one that replaces it was
      // being stored: nothing else would ask this scope again.
      if (renewed && _activated && subscription == null) {
        _scheduleRestore(_RestoreOrigin.automatic);
      }
      return;
    }
    // The same account under a renewed session: the restoration its user asked
    // for goes on with it, and says what it finds.
    final resumesRestore =
        next != null &&
        next.userId == _account?.userId &&
        (_activeRestore?.requested == true ||
            _deferredRestore == _RestoreOrigin.requested);
    _account = next;
    accountRevision++;
    // New-session events must not wait for an old session's network request.
    // The abandoned queue still checks accountRevision before applying results.
    _eventQueue = Future.value();
    _entitlementQueue = Future.value();
    _entitlementSequence = 0;
    _appliedEntitlementSequence = 0;
    _subscriptionReadRevision = 0;
    _appliedContextReadRevision = 0;
    _newestContextRead = null;
    _contextFailure = null;
    _invalidateNativePreparation();
    _contextRead = null;
    subscription = null;
    plans = const [];
    catalogLoaded = false;
    _operation = null;
    _eventWorking = false;
    _stopProcessingRetries();
    _processingPurchases.clear();
    _deferredRestore = null;
    _activeRestore = null;
    _unsettledTokens.clear();
    _refusedTokens.clear();
    _playReceipts = const _UnknownReceipts();
    _activated = false;
    _waitingOwner = null;
    _checkoutOpened = false;
    purchaseActivated = false;
    messageKey = null;
    _verificationInFlight.clear();
    _emit();
    _scheduleRestore(
      resumesRestore ? _RestoreOrigin.requested : _RestoreOrigin.automatic,
    );
  }

  void _scheduleRestore(_RestoreOrigin origin) {
    if (!_autoRestore ||
        (origin == _RestoreOrigin.automatic &&
            _account?.allowAutoRestore != true)) {
      return;
    }
    final revision = accountRevision;
    scheduleMicrotask(() {
      if (_current(revision)) unawaited(_restoreWhenFree(origin));
    });
  }

  /// Stops a checkout that Play's sheet does not show yet. An open sheet is
  /// not affected.
  void _invalidateNativePreparation() {
    final gateway = _gateway;
    if (gateway is BillingSessionGateway) {
      unawaited(
        (gateway as BillingSessionGateway).invalidateAccount().catchError(
          (Object _) {},
        ),
      );
    }
  }

  bool _current(int revision) {
    syncAccount();
    return !_disposed && revision == accountRevision && _account != null;
  }

  bool _catalogCurrent(int revision) {
    syncAccount();
    return !_disposed && revision == accountRevision;
  }

  /// Anonymous recovery only discovers receipts. The guest endpoint verifies
  /// ownership before the application adopts a session or grants any access.
  Future<List<PlayPurchase>> queryRecoveryPurchases() async {
    final purchases = await _gateway.queryOwnedPurchases();
    return purchases.where((p) => p.productId == 'premium').toList();
  }

  void acceptRecoveredSubscription({
    required BillingSubscription recovered,
    required String purchaseStatus,
    required PlayPurchase purchase,
  }) {
    syncAccount();
    if (_disposed || _account == null) return;
    // This response was already verified by the recovery endpoint. Older
    // requests admitted in this scope must not undo that server snapshot.
    _appliedEntitlementSequence = ++_entitlementSequence;
    subscription = recovered;
    _activeRestore?.updates[purchase.purchaseToken] = purchase;
    _rememberLinkedReceipt(suspended: purchase.suspended, foreign: false);
    _activated = true;
    if (purchaseStatus == 'pending') {
      _unsettledTokens[purchase.purchaseToken] = PurchaseBlock.paymentPending;
      messageKey = 'billing.pending';
    } else {
      messageKey = recovered.hasAccess
          ? 'billing.restored'
          : purchase.suspended
          ? playPaymentIssueMessageKey
          : 'billing.inactive';
    }
    _emit();
  }

  void _emit() {
    if (_disposed) return;
    notifyListeners();
    _scheduleDeferredWork();
  }

  Iterable<_ProcessingPurchase> get _dueRetries =>
      _processingPurchases.values.where((processing) => processing.due);

  /// Every release of the controller comes through here. The work starts one
  /// turn of the event loop later: the caller of the operation that has just
  /// ended may start its next one first, as a guest purchase does.
  void _scheduleDeferredWork() {
    final waiting =
        _deferredCatalog != null ||
        (_foreground && (_deferredRestore != null || _dueRetries.isNotEmpty));
    if (_disposed || isBusy || !waiting || _deferredWork != null) return;
    _deferredWork = Timer(Duration.zero, () {
      _deferredWork = null;
      _startDeferredWork();
    });
  }

  /// Starts one of the waiting operations; its end schedules the next one.
  void _startDeferredWork() {
    syncAccount();
    if (_disposed || isBusy) return;
    if (_foreground && _dueRetries.isNotEmpty) {
      unawaited(_retryProcessing(accountRevision));
    } else if (_foreground && _deferredRestore == _RestoreOrigin.requested) {
      unawaited(_restore(_RestoreOrigin.requested));
    } else if (_deferredCatalog != null) {
      unawaited(loadPlans());
    } else if (_foreground && _deferredRestore != null) {
      _deferredRestore = null;
      if (!_retriesOwnVerification) {
        unawaited(_restore(_RestoreOrigin.automatic));
      }
    }
  }

  static _EntitlementBasis? _basisOf(BillingSubscription? value) =>
      value == null
      ? null
      : (
          status: value.status,
          hasAccess: value.hasAccess,
          provider: value.provider,
          expiresAt: value.expiresAt,
          heldInPlay: value.heldInPlay,
        );

  /// Remembers a receipt of this account with the entitlement now applied.
  void _rememberLinkedReceipt({
    required bool suspended,
    required bool foreign,
  }) {
    _playReceipts = _LinkedReceipt(
      suspended: suspended,
      foreign: foreign,
      basis: _basisOf(subscription),
    );
  }

  bool get _foreignReceiptSeen => switch (_playReceipts) {
    _UnlinkedReceipts() => true,
    _LinkedReceipt(:final foreign) => foreign,
    _ => false,
  };

  /// Remembers the [receipts] of this account's owner, once submitted. One
  /// that the server refuses is not this account's subscription: like the
  /// receipt of another owner, it blocks checkout until the next read.
  void _rememberReceipts(
    Iterable<PlayPurchase> receipts, {
    required bool foreign,
  }) {
    final linked = receipts
        .where((p) => !_refusedTokens.contains(p.purchaseToken))
        .toList();
    final unlinked = foreign || linked.length < receipts.length;
    if (linked.isNotEmpty) {
      _rememberLinkedReceipt(
        suspended: linked.any((p) => p.suspended),
        foreign: unlinked,
      );
    } else {
      _playReceipts = unlinked
          ? const _UnlinkedReceipts()
          : const _NoReceipts();
    }
  }

  /// A linked receipt is this account's own subscription. Once a newer server
  /// entitlement differs from the one observed with that read (expiry, refund,
  /// end of a hold), Play may no longer hold it: forget it until the next
  /// read. A receipt of another owner seen in the same read still blocks.
  void _forgetLapsedLinkedReceipt() {
    final receipts = _playReceipts;
    if (receipts is! _LinkedReceipt ||
        _basisOf(subscription) == receipts.basis) {
      return;
    }
    _playReceipts = receipts.foreign
        ? const _UnlinkedReceipts()
        : const _UnknownReceipts();
  }

  /// H-R11-01-01: an operation's late outcome never replaces a message
  /// published after it started, such as a newer Play event verification.
  /// Returns the revision to compare for the same operation's next outcome.
  int _publishOutcome(int since, String key, {bool found = false}) {
    if (since != _messageRevision) return -1;
    messageKey = key;
    if (found) _foundRevision = _messageRevision;
    return _messageRevision;
  }

  bool _hasRetriesLeft(_ProcessingPurchase processing) =>
      processing.attempts < _processingRetryDelays.length;

  /// The processing retries own the verification while their budget lasts.
  bool get _retriesOwnVerification =>
      _processingPurchases.isNotEmpty &&
      _processingPurchases.values.every(_hasRetriesLeft);

  void _stopProcessingRetries() {
    for (final processing in _processingPurchases.values) {
      processing.stop();
    }
  }

  void _settleProcessing(String purchaseToken) =>
      _processingPurchases.remove(purchaseToken)?.stop();

  void _scheduleProcessingRetry(_ProcessingPurchase processing, int revision) {
    if (!_current(revision) ||
        !_foreground ||
        processing.timer != null ||
        processing.due ||
        !_hasRetriesLeft(processing)) {
      return;
    }
    processing.timer = Timer(
      processing.serverDelay ?? _processingRetryDelays[processing.attempts],
      () {
        processing
          ..timer = null
          ..due = true;
        _startDeferredWork();
      },
    );
  }

  void _scheduleProcessingRetries(int revision) {
    for (final processing in _processingPurchases.values.toList()) {
      _scheduleProcessingRetry(processing, revision);
    }
  }

  Future<void> _retryProcessing(int revision) async {
    final due = _dueRetries.toList();
    for (final processing in due) {
      processing
        ..due = false
        ..attempts += 1;
    }
    _operation = _BillingOperation.retryingProcessing;
    _emit();
    try {
      final purchases = [for (final processing in due) processing.purchase];
      await _verify(purchases, revision);
      if (_current(revision) &&
          purchases.any((p) => _refusedTokens.contains(p.purchaseToken))) {
        _rememberReceipts(purchases, foreign: _foreignReceiptSeen);
      }
    } finally {
      if (_current(revision)) {
        _endOperation(_BillingOperation.retryingProcessing);
        _scheduleProcessingRetries(revision);
        _emit();
      }
    }
  }

  /// What the phone's network shows after [error], when the request may
  /// have failed on it: the operation then says that rather than its own
  /// message. Null (no future) without an error or a probe.
  Future<String?>? _networkFailure(Object? error) {
    if (error == null) return null;
    return _networkMessage
        ?.call(error)
        ?.then<String?>((String? key) => key, onError: (Object _) => null);
  }

  /// Says why the purchase context could not be read, and remembers it as the
  /// reason why no purchase is offered. An [automatic] read, which nobody
  /// asked for, only replaces the reason of a previous failure.
  Future<int> _reportContextFailure(
    int revision,
    int since,
    Object? failure, {
    bool automatic = false,
  }) async {
    final Future<String?>? network = _networkFailure(failure);
    final String? networkKey = network == null ? null : await network;
    if (!_current(revision)) return -1;
    final block = networkKey == null
        ? PurchaseBlock._named(failure) ?? PurchaseBlock.unread
        : PurchaseBlock(networkKey, PurchaseRemedy.retry);
    final previous = _contextFailure?.messageKey;
    if (_contextRead == null) _contextFailure = block;
    if (automatic && messageKey != null && messageKey != previous) return since;
    return _publishOutcome(since, block.messageKey, found: automatic);
  }

  /// Whether [key], a message of this controller that another screen relays,
  /// told of a failed reading that a later one has made good.
  bool hasRecoveredFrom(String? key) => switch (key) {
    'billing.readError' ||
    'network.offline' ||
    'network.captivePortal' ||
    'network.unvalidated' ||
    'network.apiUnreachable' ||
    'network.cutByUpdate' => _contextRead != null,
    'billing.catalogError' || 'billing.storeUnavailable' => plans.isNotEmpty,
    _ => false,
  };

  /// [onFailure] receives the error of a request that failed.
  ///
  /// A purchase may overlap the read that an event of Play needs. Its caller
  /// then waits for the newest one, so that only the current answer of the
  /// server can authorise a launch; a newest read that fails leaves the last
  /// valid answer.
  Future<bool> _refreshContext(
    int revision, {
    void Function(Object error)? onFailure,
  }) async {
    _contextRead = null;
    Future<Object?>? read;
    Object? failure;
    var newest = _readContext(revision, ++_subscriptionReadRevision);
    _newestContextRead = newest;
    while (!identical(read, newest)) {
      read = newest;
      failure = await read;
      if (!_current(revision)) return false;
      newest = _newestContextRead!;
    }
    if (_contextRead != null) return true;
    if (failure != null) onFailure?.call(failure);
    return false;
  }

  /// Reads the entitlement then the purchase context, and publishes each one
  /// unless a newer read already did. Returns the error of a request that
  /// failed.
  Future<Object?> _readContext(int revision, int readRevision) async {
    try {
      final read = _queueEntitlement(revision, () async {
        final sequence = ++_entitlementSequence;
        final subscriptionResult = await _api.getSubscription(
          _account!.accessToken,
        );
        if (!_current(revision)) return false;
        // Recovery can publish an already verified snapshot outside this queue.
        if (sequence > _appliedEntitlementSequence) {
          subscription = subscriptionResult;
          _appliedEntitlementSequence = sequence;
          _forgetLapsedLinkedReceipt();
        }
        return true;
      });
      if (!await read || !_current(revision)) return null;
      BillingPurchaseContext? contextResult;
      if (supportsPlay) {
        contextResult = await _api.getPurchaseContext(_account!.accessToken);
        if (!_current(revision) ||
            !validBillingAccountId(contextResult.obfuscatedAccountId)) {
          return null;
        }
      }
      if (readRevision > _appliedContextReadRevision) {
        _appliedContextReadRevision = readRevision;
        _contextFailure = null;
        _contextRead = _PurchaseContextRead(
          contextResult,
          DateTime.now(),
          _appliedEntitlementSequence,
        );
      }
      return null;
    } catch (error) {
      return error;
    }
  }

  /// The returned future completes with the catalogue: with the load that
  /// already runs, or with the one that follows another operation.
  Future<void> loadPlans() {
    syncAccount();
    if (_disposed) return Future.value();
    if (_operation == _BillingOperation.loadingCatalog) return _catalogLoad;
    if (isBusy) {
      final waiting = _deferredCatalog ??= Completer<void>();
      _emit();
      return waiting.future;
    }
    final waiting = _deferredCatalog;
    _deferredCatalog = null;
    _catalogLoad = _loadPlans();
    waiting?.complete(_catalogLoad);
    return _catalogLoad;
  }

  Future<void> _loadPlans() async {
    _activated = true;
    final revision = accountRevision;
    _operation = _BillingOperation.loadingCatalog;
    messageKey = null;
    var messageRevision = _messageRevision;
    _emit();
    try {
      final result = await _gateway.queryPlans();
      if (!_catalogCurrent(revision)) return;
      // Validate even injected gateways; keep the SDK's exact display text.
      if (result.any(
            (p) =>
                p.productId != 'premium' ||
                !const ['monthly', 'yearly'].contains(p.basePlanId),
          ) ||
          result.map((p) => p.basePlanId).toSet().length != result.length) {
        throw const PlayBillingException('invalid_response');
      }
      plans = List.unmodifiable(result);
      catalogLoaded = true;
      Object? failure;
      if (_account != null &&
          !await _refreshContext(
            revision,
            onFailure: (Object error) => failure = error,
          )) {
        messageRevision = await _reportContextFailure(
          revision,
          messageRevision,
          failure,
        );
      }
      if (_catalogCurrent(revision) && plans.isEmpty) {
        _publishOutcome(messageRevision, 'billing.unavailable');
      }
    } catch (error) {
      if (_catalogCurrent(revision)) {
        plans = const [];
        catalogLoaded = true;
        _publishOutcome(messageRevision, switch (error) {
          PlayBillingException(
            code: UnavailablePlayBillingGateway.otherStoreCode,
          ) =>
            'billing.otherStore',
          PlayBillingException(code: 'unavailable') =>
            'billing.storeUnavailable',
          _ => 'billing.catalogError',
        });
      }
    } finally {
      if (_catalogCurrent(revision)) {
        _endOperation(_BillingOperation.loadingCatalog);
        _emit();
      }
    }
  }

  /// For a visit of the account tab: a subscription read in the last minute
  /// for this account is kept, so the tab does not show its check every time,
  /// unless an entitlement change (purchase, recovery) was applied since: only
  /// a fresh server context may then allow checkout again. The refresh button
  /// still reads it every time.
  Future<void> refreshSubscriptionIfStale() {
    syncAccount();
    final read = _contextRead;
    if (read != null &&
        read.entitlementSequence == _appliedEntitlementSequence &&
        DateTime.now().difference(read.readAt) < const Duration(minutes: 1)) {
      // Only the read is skipped: a visit still clears the previous message,
      // as a refresh does (an automatic restore may have published one).
      if (!isBusy) {
        messageKey = null;
        _emit();
      }
      return Future<void>.value();
    }
    return refreshSubscription(automatic: true);
  }

  Future<void> refreshSubscription({bool automatic = false}) async {
    syncAccount();
    if (isBusy || _account == null) return;
    _activated = true;
    final revision = accountRevision;
    _operation = _BillingOperation.checkingAccess;
    messageKey = null;
    final messageRevision = _messageRevision;
    _emit();
    Object? failure;
    if (!await _refreshContext(
      revision,
      onFailure: (Object error) => failure = error,
    )) {
      await _reportContextFailure(
        revision,
        messageRevision,
        failure,
        automatic: automatic,
      );
    }
    if (!_current(revision)) return;
    _endOperation(_BillingOperation.checkingAccess);
    _emit();
  }

  Future<void> purchase(PlaySubscriptionPlan plan) async {
    syncAccount();
    if (isBusy || _account == null || !plans.any((p) => p.sameOffer(plan))) {
      return;
    }
    final revision = accountRevision;
    final preparation = purchasePreparation;
    _operation = _BillingOperation.purchasing;
    _checkoutOpened = false;
    purchaseActivated = false;
    messageKey = null;
    final messageRevision = _messageRevision;
    _emit();
    try {
      Object? failure;
      final available = await _refreshContext(
        revision,
        onFailure: (Object error) => failure = error,
      );
      if (!_current(revision)) return;
      if (preparation != purchasePreparation) {
        _publishOutcome(messageRevision, 'billing.cancelled');
        return;
      }
      if (!available) {
        await _reportContextFailure(revision, messageRevision, failure);
        return;
      }
      // A known Play receipt does not refuse locally: it may be stale, and
      // the native pre-check reads the receipts again before any payment.
      // An answer older than the last verified purchase allows nothing.
      if (!_purchaseAllowedByServer ||
          _contextRead!.entitlementSequence != _appliedEntitlementSequence) {
        _publishOutcome(
          messageRevision,
          subscription?.hasAccess == true && !_unsettledPurchase
              ? managementMessageKey(subscription)
              : (_receiptBlock ?? _serverBlock ?? PurchaseBlock.unread)
                    .messageKey,
        );
        return;
      }
      _checkoutOpened = true;
      _waitingOwner = _context!.obfuscatedAccountId;
      await _gateway.launchSubscription(
        plan: plan,
        obfuscatedAccountId: _waitingOwner!,
      );
      // Acceptance of the Play sheet does not prove payment or entitlement.
    } on PlayBillingException catch (error) {
      if (!_current(revision)) return;
      _waitingOwner = null;
      _checkoutOpened = false;
      if (error.code == 'already_owned') {
        // The purchase ends here and hands over to a restore, which only
        // starts while the controller is not busy.
        _endOperation(_BillingOperation.purchasing);
        await _restoreWhenFree(_RestoreOrigin.requested);
        return;
      }
      _publishOutcome(messageRevision, switch (error.code) {
        'cancelled' => 'billing.cancelled',
        'price_changed' => 'billing.offerChanged',
        _ => 'billing.purchaseError',
      });
      if (error.code == 'price_changed') {
        plans = const [];
        catalogLoaded = false;
      }
    } catch (error) {
      final Future<String?>? network = _networkFailure(error);
      final String? networkMessage = network == null ? null : await network;
      if (_current(revision)) {
        _waitingOwner = null;
        _checkoutOpened = false;
        _publishOutcome(
          messageRevision,
          networkMessage ?? 'billing.purchaseError',
        );
      }
    } finally {
      if (_current(revision)) {
        _endOperation(_BillingOperation.purchasing);
        _emit();
      }
    }
  }

  /// The user left before Play's sheet opened: the purchase being prepared
  /// must not open it any more. An open sheet keeps its own outcome. Nothing
  /// is notified here: a page calls it while it is being removed.
  void cancelPurchasePreparation() {
    purchasePreparation++;
    if (!_disposed && _operation == _BillingOperation.purchasing) {
      _invalidateNativePreparation();
    }
  }

  Future<void> _handleEvent(PlayBillingEvent event) async {
    syncAccount();
    if (_disposed || _account == null) return;
    final revision = accountRevision;
    if (event.type != 'purchases') {
      if (_waitingOwner == null || event.obfuscatedAccountId != _waitingOwner) {
        return;
      }
      _waitingOwner = null;
      if (event.code == 'already_owned') {
        // As when Play refuses the launch itself. Later events must not wait
        // for this restore: they bring it newer evidence.
        _checkoutOpened = false;
        _deferredRestore = _RestoreOrigin.requested;
      } else if (event.type == 'cancelled') {
        _checkoutOpened = false;
        messageKey = 'billing.cancelled';
      } else {
        messageKey = 'billing.purchaseError';
      }
      _emit();
      return;
    }
    if (_context == null && !await _refreshContext(revision)) return;
    if (!_current(revision)) return;
    final owned = <PlayPurchase>[];
    var foreign = false;
    for (final purchase in event.purchases) {
      if (purchase.productId != 'premium') continue;
      if (purchase.obfuscatedAccountId != _context!.obfuscatedAccountId) {
        foreign = true;
        _activeRestore?.foreign = true;
        continue;
      }
      final token = purchase.purchaseToken;
      final processing = _processingPurchases[token];
      // Even a duplicate confirms that Play still holds this purchase. Once
      // retries are spent, a fresh restore owns the next verification.
      if (processing == null || _hasRetriesLeft(processing)) {
        _activeRestore?.updates[token] = purchase;
      }
      if (processing == null) owned.add(purchase);
    }
    if (owned.isEmpty) {
      // A callback adds evidence, unlike a fresh read of all Play receipts.
      // Keep any linked receipt until its own entitlement changes.
      final changed = foreign && !_foreignReceiptSeen;
      if (changed) {
        final current = _playReceipts;
        _playReceipts = current is _LinkedReceipt
            ? _LinkedReceipt(
                suspended: current.suspended,
                foreign: true,
                basis: current.basis,
              )
            : const _UnlinkedReceipts();
      }
      // Recovery identifies the completed flow independently of receipts held
      // by other accounts. Those receipts remain excluded from verification.
      final released =
          _waitingOwner != null && event.obfuscatedAccountId == _waitingOwner;
      if (released) _waitingOwner = null;
      if (released || changed) _emit();
      return;
    }
    _waitingOwner = null;
    _eventWorking = true;
    messageKey = 'billing.verifying';
    _emit();
    try {
      await _verify(owned, revision);
      // Play may have finished a full read during verification. Merge this
      // event with the receipts known now, including any change of owner.
      if (_current(revision)) {
        _rememberReceipts(owned, foreign: foreign || _foreignReceiptSeen);
      }
    } finally {
      if (_current(revision)) {
        _eventWorking = false;
        _emit();
      }
    }
  }

  Future<T> _queueEntitlement<T>(int revision, Future<T> Function() operation) {
    // Reads and every purchase token share one server entitlement. Keep both
    // request execution and snapshot application in this scope's queue.
    final result = _entitlementQueue.then((_) {
      if (!_current(revision)) {
        throw const PlayBillingException('cancelled');
      }
      return operation();
    });
    _entitlementQueue = result.then<void>((_) {}, onError: (Object _) {});
    return result;
  }

  _BillingVerificationRequest _queueVerification(
    PlayPurchase purchase,
    int revision,
  ) {
    final request = _BillingVerificationRequest(purchase.state);
    request.result = _queueEntitlement(revision, () async {
      // Order by actual server invocation, including a queued request emitted
      // after an accepted recovery response.
      request.sequence = ++_entitlementSequence;
      final result = await _api.verifyPurchase(
        token: _account!.accessToken,
        purchaseToken: purchase.purchaseToken,
      );
      if (!_current(revision)) return result;
      if (!const [
        'verified',
        'pending',
        'processing',
      ].contains(result.purchaseStatus)) {
        throw const FormatException('invalid_verification');
      }
      final sequence = request.sequence!;
      if (sequence >= _appliedEntitlementSequence) {
        _appliedEntitlementSequence = sequence;
        // Apply before resolving this future or admitting a later read/write.
        // A shared waiter must never reapply this snapshot after a newer one.
        subscription = result.subscription;
        _forgetLapsedLinkedReceipt();
      }
      return result;
    });
    return request;
  }

  /// The verification in flight for this purchase token, started if there is
  /// none.
  _BillingVerificationRequest _sharedVerification(
    PlayPurchase purchase,
    int revision,
  ) => _verificationInFlight.putIfAbsent(
    purchase.purchaseToken,
    () => _queueVerification(purchase, revision),
  );

  /// Forgets [verification] if it is still the one in flight for its token.
  void _releaseVerification(
    String purchaseToken,
    _BillingVerificationRequest? verification,
  ) {
    if (!identical(_verificationInFlight[purchaseToken], verification)) return;
    _verificationInFlight.remove(purchaseToken)?.result.ignore();
  }

  /// The last three parameters are the messages for a purchase that gives
  /// access, one that gives none and one refused to an account that has access;
  /// null leaves the message on screen.
  Future<void> _verify(
    List<PlayPurchase> purchases,
    int revision, {
    String? accessMessage = 'billing.success',
    String? inactiveMessage = 'billing.inactive',
    String? uselessMessage = 'billing.restoreEmpty',
  }) async {
    // A concurrent catalog refresh can temporarily clear _context while this
    // batch waits for the server. Its admitted owner still belongs to the scope.
    final batchOwner = _context?.obfuscatedAccountId;
    for (final purchase in purchases) {
      if (!_current(revision)) return;
      // A failed context refresh must not discard the account binding already
      // established for a processing token in this session's memory.
      final expectedOwner =
          batchOwner ??
          _processingPurchases[purchase.purchaseToken]
              ?.purchase
              .obfuscatedAccountId;
      if (purchase.productId != 'premium' ||
          expectedOwner == null ||
          purchase.obfuscatedAccountId != expectedOwner) {
        continue;
      }
      _BillingVerificationRequest? verification;
      try {
        verification = _sharedVerification(purchase, revision);
        final initialState = verification.purchaseState;
        var result = await verification.result;
        if (!_current(revision)) return;
        // A purchased callback must not be consumed by an older pending lookup.
        // Start one fresh lookup after the shared request, never concurrently.
        if (initialState == 'pending' &&
            purchase.state == 'purchased' &&
            result.purchaseStatus == 'pending') {
          _releaseVerification(purchase.purchaseToken, verification);
          verification = _sharedVerification(purchase, revision);
          result = await verification.result;
        }
        if (!_current(revision)) return;
        // A shared same-token waiter can resume after another token's result.
        // Keep its token bookkeeping without rolling back the common entitlement.
        final sequence = verification.sequence!;
        final latestResult = sequence >= _appliedEntitlementSequence;
        _refusedTokens.remove(purchase.purchaseToken);
        if (result.purchaseStatus == 'verified') {
          _settleProcessing(purchase.purchaseToken);
          _unsettledTokens.remove(purchase.purchaseToken);
          if (latestResult) {
            final outcome = !result.subscription.hasAccess
                ? unsettledMessageKey ??
                      (purchase.suspended
                          ? playPaymentIssueMessageKey
                          : inactiveMessage)
                : _checkoutOpened
                ? 'billing.success'
                : accessMessage;
            if (outcome != null) messageKey = outcome;
            if (outcome == 'billing.success') {
              _checkoutOpened = false;
              purchaseActivated = true;
            }
          }
        } else {
          var block = PurchaseBlock.paymentPending;
          _ProcessingPurchase? retry;
          if (result.purchaseStatus == 'processing') {
            final delay = result.retryAfter;
            final processing =
                _processingPurchases.putIfAbsent(
                    purchase.purchaseToken,
                    () => _ProcessingPurchase(purchase),
                  )
                  ..stop()
                  ..purchase = purchase
                  ..serverDelay =
                      delay != null &&
                          delay >= const Duration(seconds: 1) &&
                          delay <= const Duration(seconds: 60)
                      ? delay
                      : null;
            if (_hasRetriesLeft(processing)) {
              block = PurchaseBlock.processing;
              retry = processing;
            } else {
              // Keep the receipt and explain how to restart verification,
              // including after a refresh clears the current message.
              block = PurchaseBlock.unverified;
            }
          } else {
            _settleProcessing(purchase.purchaseToken);
          }
          _unsettledTokens[purchase.purchaseToken] = block;
          if (retry != null) _scheduleProcessingRetry(retry, revision);
          if (latestResult) messageKey = unsettledMessageKey;
        }
      } catch (error) {
        if (_current(revision)) {
          _settleProcessing(purchase.purchaseToken);
          final named = PurchaseBlock._named(error);
          // Play keeps this receipt and refuses a second purchase, but there
          // is no confirmation to wait for.
          final refused =
              named == PurchaseBlock.existingReceipt &&
              error is ApiException &&
              (error.statusCode == 400 || error.statusCode == 409);
          if (refused) {
            _unsettledTokens.remove(purchase.purchaseToken);
            _refusedTokens.add(purchase.purchaseToken);
          } else {
            _refusedTokens.remove(purchase.purchaseToken);
            _unsettledTokens[purchase.purchaseToken] = PurchaseBlock.unverified;
          }
          final sequence = verification?.sequence;
          if (sequence == null || sequence >= _appliedEntitlementSequence) {
            if (sequence != null) {
              _appliedEntitlementSequence = sequence;
            }
            final outcome = named == PurchaseBlock.sessionExpired
                ? PurchaseBlock.sessionExpired.messageKey
                // As for the receipt of another owner: with an access of its
                // own, this account has nothing to manage in Play.
                : refused && subscription?.hasAccess == true
                ? uselessMessage
                : unsettledMessageKey ?? playExistingReceiptMessageKey;
            if (outcome != null) messageKey = outcome;
          }
        }
      } finally {
        if (_current(revision)) {
          _releaseVerification(purchase.purchaseToken, verification);
        }
      }
    }
  }

  Future<void> restorePurchases() async {
    syncAccount();
    if (isBusy) return;
    await _restore(_RestoreOrigin.requested);
  }

  /// Starts a restoration that the user did not ask with the button, now or
  /// once the operation that runs has ended.
  Future<void> _restoreWhenFree(_RestoreOrigin origin) async {
    if (isBusy) {
      if (_deferredRestore != _RestoreOrigin.requested) {
        _deferredRestore = origin;
      }
      return;
    }
    await _restore(origin);
  }

  Future<void> _restore(_RestoreOrigin origin) async {
    // This restoration also answers the one that waited.
    final automatic =
        origin == _RestoreOrigin.automatic &&
        _deferredRestore != _RestoreOrigin.requested;
    _deferredRestore = null;
    if (_account == null) return;
    if (!supportsPlay) return refreshSubscription(automatic: automatic);
    _activated = true;
    final revision = accountRevision;
    final restore = _PlayRestore(requested: !automatic);
    _activeRestore = restore;
    _operation = _BillingOperation.restoring;
    final before = subscription;
    if (!automatic) messageKey = null;
    final messageRevision = _messageRevision;
    _emit();
    try {
      Object? failure;
      if (!await _refreshContext(
        revision,
        onFailure: (Object error) => failure = error,
      )) {
        await _reportContextFailure(
          revision,
          messageRevision,
          failure,
          automatic: automatic,
        );
        return;
      }
      final hadAccess = (before ?? subscription)?.hasAccess == true;
      final purchases = await _gateway.queryOwnedPurchases();
      if (!_current(revision)) return;
      final updates = restore.updates;
      final premium = purchases.where((p) => p.productId == 'premium').toList();
      final owned = premium
          .where((p) => p.obfuscatedAccountId == _context!.obfuscatedAccountId)
          .toList();
      final foreign = premium.length > owned.length;
      final held = {for (final p in owned) p.purchaseToken: p};
      // Only a successful Play read replaces the previous retry budget.
      // An older read cannot drop a callback's token or reverify it early,
      // and an automatic one leaves the running retries their delay.
      _processingPurchases.removeWhere((token, processing) {
        final kept =
            updates.containsKey(token) ||
            (automatic &&
                held.containsKey(token) &&
                _hasRetriesLeft(processing));
        if (!kept) processing.stop();
        return !kept;
      });
      bool listed(String token) =>
          held.containsKey(token) || updates.containsKey(token);
      _unsettledTokens.removeWhere((token, _) => !listed(token));
      _refusedTokens.removeWhere((token) => !listed(token));
      if (owned.isNotEmpty || updates.isNotEmpty) {
        final toVerify = owned.where((purchase) {
          final update = updates[purchase.purchaseToken];
          // A purchased state advances a pending callback even if its query
          // started earlier. Processing still owns its scheduled retries.
          return !_processingPurchases.containsKey(purchase.purchaseToken) &&
              (update == null ||
                  (update.state == 'pending' && purchase.state == 'purchased'));
        }).toList();
        if (toVerify.isNotEmpty) {
          await _verify(
            toVerify,
            revision,
            accessMessage: automatic && hadAccess ? null : 'billing.restored',
            inactiveMessage: automatic ? null : 'billing.inactive',
            uselessMessage: automatic ? null : 'billing.restoreEmpty',
          );
        }
        if (!_current(revision)) return;
      }
      // The read is remembered with the entitlement its verification set. Any
      // premium receipt makes the native pre-check refuse a checkout.
      _rememberReceipts(
        {...held, ...updates}.values,
        foreign: foreign || restore.foreign,
      );
      if (automatic) {
        _settleAutomaticRestore(messageRevision);
      } else if (owned.isEmpty && updates.isEmpty) {
        // A receipt of another owner that blocks checkout is explained with
        // the card's own reason, never as "none". With access, it blocks
        // nothing this account would buy: the baseline result stays.
        _publishOutcome(
          messageRevision,
          playCheckoutBlockedMessageKey ?? 'billing.restoreEmpty',
        );
      }
    } catch (error) {
      final Future<String?>? network = _networkFailure(error);
      final String? networkMessage = network == null ? null : await network;
      if (_current(revision) && !automatic) {
        _publishOutcome(
          messageRevision,
          networkMessage ?? 'billing.restoreError',
        );
      }
    } finally {
      if (_current(revision)) {
        _activeRestore = null;
        _endOperation(_BillingOperation.restoring);
        _emit();
      }
    }
  }

  /// An automatic restoration that had nothing new to say keeps the outcome of
  /// the user's last action, unless a receipt now blocks the purchase, and
  /// drops a state that is no longer the current one.
  void _settleAutomaticRestore(int since) {
    final current = messageKey;
    final kept =
        _actionOutcomes.contains(current) ||
        (subscription?.hasAccess == true && _accessOutcomes.contains(current));
    final next = playCheckoutBlockedMessageKey ?? (kept ? current : null);
    if (since == _messageRevision && next != current) {
      messageKey = next;
      _foundRevision = _messageRevision;
    }
  }

  Future<void> openManagement() async {
    syncAccount();
    if (isBusy || !canManagePlaySubscription) return;
    final revision = accountRevision;
    try {
      await _gateway.openSubscriptionManagement();
    } catch (_) {
      if (_current(revision)) {
        messageKey = 'billing.managementError';
        _emit();
      }
    }
  }

  Future<void> onAppResumed() async {
    syncAccount();
    _foreground = true;
    _scheduleProcessingRetries(accountRevision);
    // A purchase still processing after its last retry is restored, and so
    // verified again, like any other purchase still unsettled.
    if (_activated && _account != null && !_retriesOwnVerification) {
      await _restoreWhenFree(_RestoreOrigin.automatic);
    } else {
      _scheduleDeferredWork();
    }
  }

  void onAppPaused() {
    _foreground = false;
    _stopProcessingRetries();
  }

  @override
  void dispose() {
    _disposed = true;
    _stopProcessingRetries();
    _deferredWork?.cancel();
    _deferredCatalog?.complete();
    _deferredCatalog = null;
    _events.cancel();
    _gateway.dispose();
    _verificationInFlight.clear();
    _processingPurchases.clear();
    _unsettledTokens.clear();
    super.dispose();
  }
}
